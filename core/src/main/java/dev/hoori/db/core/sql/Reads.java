package dev.hoori.db.core.sql;

import dev.hoori.db.core.connection.Provider;
import java.util.List;
import java.util.Set;

/**
 * Whether a SQL statement is a plain read: a {@code SELECT}, {@code SHOW}, {@code VALUES}, {@code
 * TABLE} or a {@code WITH} whose common table expressions and main statement are plain reads, with
 * no {@code INTO} and no second statement, by every way the server may read its text ({@link
 * Tokens#readings}). Only ever conservative: a statement taken for a change that is none costs a
 * needless caution.
 */
public final class Reads {

  // First words of statements that only read, the same on every provider; anything else may change
  // data or the transaction, by itself, inside or with an implicit commit, and is treated as such.
  // SELECT reads, but for what a function it calls does, which no word tells, and INTO, below.
  // SHOW reads settings and the catalog, on PostgreSQL, MariaDB and MySQL alike. VALUES and TABLE
  // are a SELECT's own forms. EXPLAIN is not on it: its options, ANALYZE however spelled, run what
  // it explains; nor DESCRIBE and DESC, the same statement on MariaDB and MySQL.
  private static final String SELECT_WORD = "SELECT";

  private static final Set<String> TOP = Set.of(SELECT_WORD, "SHOW", "VALUES", "TABLE");

  // Queries that may stand in a WITH's body, after a WITH, or in parentheses.
  private static final Set<String> QUERY_STARTS = Set.of(SELECT_WORD, "VALUES", "TABLE");

  // Words after FOR that make a SELECT lock what it reads: FOR UPDATE, FOR SHARE, FOR NO KEY UPDATE
  // and FOR KEY SHARE on PostgreSQL, FOR UPDATE and FOR SHARE on MariaDB and MySQL.
  private static final Set<String> LOCK_WORDS = Set.of("UPDATE", "SHARE", "NO", "KEY");

  private Reads() {}

  /** Whether the statement is a plain read on the provider. */
  public static boolean plain(String sql, Provider provider) {
    if (provider.keepsDocuments()) {
      return false;
    }
    for (var reading : Tokens.readings(provider)) {
      if (!plain(Tokens.of(sql, provider, reading))) {
        return false;
      }
    }
    return true;
  }

  /**
   * Whether the statement is a plain read that is a {@code SELECT} itself, with its joins,
   * subqueries and set operations, by every way the server may read it: not one that begins with
   * {@code WITH}, {@code SHOW}, {@code VALUES}, {@code TABLE} or a parenthesis, and never one with
   * {@code INTO}, a locking clause ({@code FOR UPDATE}, {@code FOR SHARE}, {@code LOCK IN SHARE
   * MODE}), an assignment to a variable or a second statement. What an agent's YOLO approves
   * without asking.
   */
  public static boolean select(String sql, Provider provider) {
    if (!plain(sql, provider) || !single(sql, provider) || assigns(sql, provider)) {
      return false;
    }
    for (var reading : Tokens.readings(provider)) {
      if (!select(Tokens.of(sql, provider, reading))) {
        return false;
      }
    }
    return true;
  }

  private static boolean select(List<Tokens.Token> tokens) {
    if (tokens.isEmpty() || !tokens.getFirst().is(SELECT_WORD)) {
      return false;
    }
    for (int k = 0; k + 1 < tokens.size(); k++) {
      if (locks(tokens.get(k), tokens.get(k + 1))) {
        return false;
      }
    }
    return true;
  }

  // A keyword cannot be quoted, so no spelling hides one; a word after a period is taken for it
  // too, as in 1.FOR UPDATE, which MariaDB and MySQL read as a number and a locking clause.
  private static boolean locks(Tokens.Token token, Tokens.Token next) {
    var word = Tokens.keyword(token.text());
    var after = Tokens.keyword(next.text());
    return word.equals("FOR") && LOCK_WORDS.contains(after)
        || word.equals("LOCK") && after.equals("IN");
  }

  /**
   * Whether the text is at most one statement, with no semicolon before its last token, by every
   * way the server may read it.
   */
  public static boolean single(String sql, Provider provider) {
    for (var reading : Tokens.readings(provider)) {
      var tokens = Tokens.of(sql, provider, reading);
      for (int k = 0; k < tokens.size() - 1; k++) {
        if (tokens.get(k).is(";")) {
          return false;
        }
      }
    }
    return true;
  }

  /**
   * Whether the statement starts with an unquoted {@code USE} keyword, or runs one after {@code SET
   * STATEMENT … FOR}, by any way the server may read its text.
   */
  public static boolean uses(String sql, Provider provider) {
    for (var reading : Tokens.readings(provider)) {
      var tokens = Tokens.of(sql, provider, reading);
      int start = body(tokens);
      if (start < tokens.size() && tokens.get(start).is("USE")) {
        return true;
      }
    }
    return false;
  }

  // Where the statement that runs begins: after the first FOR outside parentheses of MariaDB's SET
  // STATEMENT var = value[, …] FOR <statement>, which runs it as if sent alone; else at 0.
  private static int body(List<Tokens.Token> tokens) {
    int start = 0;
    while (start + 1 < tokens.size()
        && tokens.get(start).is("SET")
        && tokens.get(start + 1).is("STATEMENT")) {
      int depth = tokens.get(start).depth();
      int k = start + 2;
      while (k < tokens.size()
          && !(tokens.get(k).depth() == depth && tokens.get(k).is("FOR"))) {
        k++;
      }
      if (k >= tokens.size()) {
        return start;
      }
      start = k + 1;
    }
    return start;
  }

  /** Whether the text holds no SQL tokens under any reading (only whitespace or comments). */
  public static boolean empty(String sql, Provider provider) {
    for (var reading : Tokens.readings(provider)) {
      if (!Tokens.of(sql, provider, reading).isEmpty()) {
        return false;
      }
    }
    return true;
  }

  private static boolean plain(List<Tokens.Token> tokens) {
    int n = tokens.size();
    if (n == 0) {
      return false;
    }
    // A trailing semicolon ends the statement; any earlier one begins another statement.
    if (tokens.getLast().is(";")) {
      n--;
    }
    if (n == 0) {
      return false;
    }
    for (int k = 0; k < n; k++) {
      var token = tokens.get(k);
      // SELECT … INTO makes a table on PostgreSQL and sets variables or writes a file on MariaDB
      // and MySQL. A keyword cannot be quoted, so no spelling hides it; one after a period is
      // taken for it too, as in 1. INTO t, a needless caution for a column t.into.
      if (Tokens.keyword(token.text()).equals("INTO") || token.is(";")) {
        return false;
      }
    }
    return query(tokens, 0, n, true);
  }

  /**
   * Whether the statement holds {@code :=} outside quotes and comments, by any way the server may
   * read it: an assignment to a user variable on MariaDB and MySQL, which outlives the statement.
   */
  public static boolean assigns(String sql, Provider provider) {
    for (var reading : Tokens.readings(provider)) {
      var tokens = Tokens.of(sql, provider, reading);
      for (int k = 0; k < tokens.size(); k++) {
        if (assigns(tokens, k)) {
          return true;
        }
      }
    }
    return false;
  }

  private static boolean assigns(List<Tokens.Token> tokens, int k) {
    var token = tokens.get(k);
    return token.is(":=")
        || (token.is(":") && k + 1 < tokens.size() && tokens.get(k + 1).is("="));
  }

  // Whether the span [from, to) is a plain read; top allows SHOW as well as queries.
  private static boolean query(List<Tokens.Token> tokens, int from, int to, boolean top) {
    if (from >= to) {
      return false;
    }
    var first = tokens.get(from);
    if (first.is("(")) {
      int close = match(tokens, from, to);
      return close >= 0 && query(tokens, from + 1, close, false);
    }
    if (first.is("WITH")) {
      return with(tokens, from, to);
    }
    if (first.ident()) {
      return false;
    }
    var word = Tokens.keyword(first.text());
    return top ? TOP.contains(word) : QUERY_STARTS.contains(word);
  }

  // Whether a WITH at from has only plain-read CTE bodies and leads into a plain read.
  private static boolean with(List<Tokens.Token> tokens, int from, int to) {
    int base = tokens.get(from).depth();
    int k = from + 1;
    if (k < to && tokens.get(k).is("RECURSIVE")) {
      k++;
    }
    while (true) {
      k = cte(tokens, k, to, base);
      if (k < 0 || k >= to) {
        return false;
      }
      if (!tokens.get(k).is(",")) {
        return query(tokens, k, to, false);
      }
      k++;
    }
  }

  // Past one common table expression from its name, if its body is a plain read: the index after
  // its closing parenthesis, or -1.
  private static int cte(List<Tokens.Token> tokens, int from, int to, int base) {
    // Past the CTE's name and optional column list to its AS.
    int as = atDepth(tokens, from, to, base, "AS");
    if (as <= from) {
      return -1;
    }
    int k = as + 1;
    while (k < to && (tokens.get(k).is("NOT") || tokens.get(k).is("MATERIALIZED"))) {
      k++;
    }
    if (k >= to || !tokens.get(k).is("(")) {
      return -1;
    }
    int close = match(tokens, k, to);
    return close >= 0 && query(tokens, k + 1, close, false) ? close + 1 : -1;
  }

  // The matching closing parenthesis at the same depth as the opening one at open, or -1.
  private static int match(List<Tokens.Token> tokens, int open, int to) {
    return atDepth(tokens, open + 1, to, tokens.get(open).depth(), ")");
  }

  // The first token in [from, to) at depth that is word, or -1.
  private static int atDepth(List<Tokens.Token> tokens, int from, int to, int depth, String word) {
    for (int k = from; k < to; k++) {
      var token = tokens.get(k);
      if (token.depth() == depth && token.is(word)) {
        return k;
      }
    }
    return -1;
  }
}
