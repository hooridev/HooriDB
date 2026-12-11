package dev.hoori.db.core.sql;

import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.dialect.SyntaxDialect;
import dev.hoori.db.core.sql.Statements.Piece;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.BiPredicate;
import java.util.function.Function;

/**
 * What a caret in a statement asks for, the active SQL clause, and the tables and virtual sources
 * (CTEs and derived tables) visible in the caret's query scope, read from its words by the lexical
 * rules of a provider's server.
 *
 * @param asked what kind of name fits at the caret
 * @param clause the active SQL clause at the caret within the innermost query scope
 * @param path for {@link Asked#MEMBER}, the names before the dot, such as {@code [public]} after
 *     {@code public.} or {@code [o]} after {@code o.}; else empty
 * @param typed the part of the word before the caret, as written
 * @param tables the tables named in the caret's query scope (followed by outer scopes' tables for
 *     correlated subqueries), also after the caret, but not the word typed where a JOIN asks for a
 *     table
 * @param own the tables of {@code tables} that the caret's own query scope names, without those
 *     of the outer scopes
 * @param left the tables of the FROM item the caret is in, named before its word: those a JOIN
 *     there joins to, the last of them the one an ON there joins; not one whose column alias list
 *     renames its columns, nor one in a parenthesized join that carries an alias
 * @param parenthesized the alias of each parenthesized FROM item that carries one (with null
 *     {@code schema} and {@code name}) and the tables right after the opening parenthesis of such
 *     an item or of a group within it, which its alias hides, kept out of {@code tables} so that
 *     only alias generation sees them
 * @param virtuals CTEs and derived tables visible in the caret's scope, with their projected
 *     columns and any wildcard source tables
 * @param usedColumns for {@link Clause#INSERT_COLUMNS}, column names already listed in the
 *     parenthesized column list
 * @param selectAliases aliases defined in the active scope's {@code SELECT} list (for {@code ORDER
 *     BY}, {@code GROUP BY}, and {@code HAVING})
 * @param bare whether a column at the caret goes in without its table, as SQL wants it in the list
 *     of a join's {@code USING} or of {@code ON CONFLICT}, and in a target of {@code UPDATE}'s
 *     {@code SET} where the server takes no table there
 * @param unnamed whether the caret's query scope reads a subquery without an alias, as PostgreSQL
 *     16 allows, whose columns a bare star takes beside those of {@code own}
 */
public record Context(
    Asked asked,
    Clause clause,
    List<String> path,
    String typed,
    List<Reference> tables,
    List<Reference> own,
    List<Reference> left,
    List<Reference> parenthesized,
    List<Virtual> virtuals,
    Set<String> usedColumns,
    List<String> selectAliases,
    boolean bare,
    boolean unnamed) {

  /** What kind of name fits at the caret. */
  public enum Asked {
    /** None: the caret is in a string, a comment or a quoted name. */
    NOTHING,
    /** A keyword, a schema, a table, a function or a column. */
    ANY,
    /**
     * A table or a schema: after {@code FROM}, {@code INTO}, {@code UPDATE}, {@code CROSS JOIN},
     * or {@code NATURAL […] JOIN}.
     */
    TABLE,
    /**
     * A table after a conditional {@code JOIN}, one that takes an {@code ON} condition, which has
     * none yet.
     */
    JOIN,
    /** Right after the {@code ON} of a conditional {@code JOIN}, where no condition follows. */
    ON,
    /** What is in the thing the path names: a schema's tables, or a table's or alias's columns. */
    MEMBER,
    /** A SQL data type: after PostgreSQL {@code ::} or inside {@code CAST(… AS …)}. */
    TYPE,
    /** A stored procedure or schema: right after {@code CALL}. */
    PROCEDURE
  }

  /** The active SQL clause at the caret within the innermost query scope. */
  public enum Clause {
    NONE,
    SELECT,
    FROM,
    WHERE,
    GROUP_BY,
    HAVING,
    ORDER_BY,
    SET,
    INSERT_COLUMNS,
    CALL
  }

  /**
   * A table the statement names after {@code FROM}, {@code JOIN}, {@code INTO} or {@code UPDATE},
   * with its schema and alias where it has them, else null; in {@link Context#parenthesized()}, a
   * parenthesized group's alias has null {@code schema} and {@code name}. Names are as the server
   * takes them: a quoted one as quoted, an unquoted one on PostgreSQL in lower case. It is
   * {@code derived} where its columns are a derived {@link Virtual}'s of its alias (or name): a
   * derived table's, or those a column alias list gives a table, as in {@code orders AS o(n)}.
   */
  public record Reference(String schema, String name, String alias, boolean derived) {
    public Reference(String schema, String name, String alias) {
      this(schema, name, alias, false);
    }
  }

  /**
   * A CTE or derived table visible in the current scope: its name (or derived-table alias), its
   * explicitly named or projected output columns, and any table references expanded via {@code *}
   * or {@code alias.*} in its SELECT list; a star over an earlier CTE takes that CTE's columns
   * and references instead. A derived table is the source of its own FROM item alone. It is
   * {@code ordered} where its columns, then those of its wildcards' tables, are all of its output
   * in order: not where an item has no name, two have one, or a star covers a join's merged
   * columns ({@code USING}, {@code NATURAL}). A table's column alias list, as in {@code orders AS
   * o(n)}, {@code renames} the first columns of its one wildcard's table, which its own columns
   * replace; else it is 0.
   */
  public record Virtual(
      String name,
      List<String> columns,
      List<Reference> wildcards,
      boolean derived,
      boolean ordered,
      int renames) {
    public Virtual(
        String name,
        List<String> columns,
        List<Reference> wildcards,
        boolean derived,
        boolean ordered) {
      this(name, columns, wildcards, derived, ordered, 0);
    }
  }

  /**
   * The identifier at an offset in a statement, with any dot-separated qualifiers before it,
   * whether it is quoted, whether it stands where a table is named, whether a dot follows it,
   * whether an opening parenthesis follows it, as a call's, the tables the statement names in the
   * offset's scope, those of them that its own query scope names ({@link Context#own()}), and the
   * CTEs and derived tables visible there.
   */
  public record Symbol(
      List<String> path,
      String name,
      boolean quoted,
      boolean table,
      boolean qualifier,
      boolean call,
      List<Reference> tables,
      List<Reference> own,
      List<Virtual> virtuals) {

    /** The CTE or derived table that a reference names, as {@link Context#virtual} finds it. */
    public Optional<Virtual> virtual(Reference reference, BiPredicate<String, String> same) {
      return Context.virtual(virtuals, reference, same);
    }
  }

  private static final String SELECT = "SELECT";
  private static final String WHERE = "WHERE";
  private static final String GROUP = "GROUP";
  private static final String ORDER = "ORDER";
  private static final String HAVING = "HAVING";
  private static final String LIMIT = "LIMIT";
  private static final String UNION = "UNION";
  private static final String EXCEPT = "EXCEPT";
  private static final String INTERSECT = "INTERSECT";
  private static final String WINDOW = "WINDOW";
  private static final String LATERAL = "LATERAL";
  private static final String FETCH = "FETCH";
  private static final String UPDATE = "UPDATE";
  private static final String VALUES = "VALUES";
  private static final String USING = "USING";
  private static final String NATURAL = "NATURAL";
  private static final String RETURNING = "RETURNING";
  // What may follow a parenthesized query within its group: a set operation, what orders and
  // limits the group's result, or a locking clause (FOR UPDATE, MySQL's LOCK IN SHARE MODE).
  private static final Set<String> QUERY_GOES_ON =
      Set.of(UNION, EXCEPT, INTERSECT, ORDER, LIMIT, "OFFSET", FETCH, "FOR", "LOCK");
  // Words that start a clause, so they are not taken for an alias without AS, nor for a condition
  // after ON.
  private static final Set<String> CLAUSES = Set.of(
      WHERE,
      "JOIN",
      "INNER",
      "LEFT",
      "RIGHT",
      "FULL",
      "CROSS",
      NATURAL,
      "OUTER",
      "ON",
      USING,
      GROUP,
      ORDER,
      HAVING,
      LIMIT,
      "OFFSET",
      UNION,
      EXCEPT,
      INTERSECT,
      WINDOW,
      "FOR",
      "SET",
      VALUES,
      RETURNING,
      LATERAL,
      "STRAIGHT_JOIN",
      FETCH,
      SELECT,
      "PARTITION",
      "TABLESAMPLE",
      "DEFAULT",
      "LOCK",
      "INTO",
      "WITH",
      "AS");
  // Top-level words that end a FROM clause, so commas after them (as in GROUP BY or ORDER BY)
  // are not read as FROM-list items; only where the server reserves them, as a column may be named
  // LOCK, or on MySQL OFFSET or RETURNING.
  private static final Set<String> FROM_ENDERS = Set.of(
      WHERE, GROUP, ORDER, HAVING, LIMIT, UNION, EXCEPT, INTERSECT, WINDOW, "FOR", RETURNING, FETCH,
      SELECT, "INTO");
  private static final Set<String> SELECT_ENDERS = Set.of(
      "FROM", WHERE, GROUP, ORDER, HAVING, LIMIT, UNION, EXCEPT, INTERSECT, WINDOW, "FOR", FETCH,
      "INTO");
  private static final Set<String> INTRODUCERS = Set.of("FROM", "JOIN", "INTO", UPDATE);
  // Calls whose arguments a FROM separates: EXTRACT(YEAR FROM d), SUBSTRING(s FROM 2),
  // TRIM(BOTH FROM s), OVERLAY(s PLACING r FROM 2); SUBSTR and MID are SUBSTRING on MySQL and
  // MariaDB, and TRIM_ORACLE is a TRIM of MariaDB's.
  private static final Set<String> FROM_CALLS =
      Set.of("EXTRACT", "SUBSTRING", "SUBSTR", "MID", "TRIM", "TRIM_ORACLE", "OVERLAY");
  private static final Context NOTHING = new Context(
      Asked.NOTHING,
      Clause.NONE,
      List.of(),
      "",
      List.of(),
      List.of(),
      List.of(),
      List.of(),
      List.of(),
      Set.of(),
      List.of(),
      false,
      false);

  /**
   * What the caret, an offset in the statement's text, asks for. The text may hold comments
   * around the statement, and may be cut anywhere, as while it is typed.
   */
  public static Context at(String statement, Provider provider, int caret) {
    return at(statement, provider.dialect().syntax(), caret);
  }

  /** As {@link #at(String, Provider, int)}, by the lexical rules of {@code syntax}. */
  public static Context at(String statement, SyntaxDialect syntax, int caret) {
    int at = Math.clamp(caret, 0, statement.length());
    var pieces = Statements.pieces(statement, syntax);
    if (pieces.stream().anyMatch(piece -> piece.kind() != Piece.Kind.CODE && piece.holds(at))) {
      return NOTHING;
    }
    var tokens = tokens(statement, pieces, syntax);
    int from = wordStart(statement, at);
    var typed = statement.substring(from, at);
    // The tokens before the word that is typed.
    int n = 0;
    while (n < tokens.size() && tokens.get(n).end() <= from) {
      n++;
    }
    int cursor = n;
    // After the tokens before the caret are counted, as the ")" stands right at it.
    tokens = closeCall(tokens, at);
    var path = new ArrayList<String>();
    while (n >= 2 && tokens.get(n - 1).kind() == Kind.DOT && tokens.get(n - 2).name()) {
      path.addFirst(tokens.get(n - 2).identifier());
      n -= 2;
    }
    var reserved = syntax.reservedWords();
    int skip = path.isEmpty() && !typed.isEmpty() && asked(tokens, syntax, n, false) == Asked.JOIN
        ? cursor
        : -1;
    var resolved = resolveScope(statement, tokens, syntax, null, cursor, skip);
    var clauseInfo = activeClause(tokens, resolved.scopeStart, resolved.scopeEnd, cursor);
    var aliases = aliasClause(clauseInfo.clause, syntax)
        ? selectAliases(tokens, resolved.scopeStart, resolved.scopeEnd, reserved)
        : List.<String>of();
    boolean bare =
        bareAt(tokens, resolved.scopeStart, resolved.scopeEnd, cursor, clauseInfo, syntax);
    if (!path.isEmpty()) {
      return new Context(
          Asked.MEMBER,
          clauseInfo.clause,
          List.copyOf(path),
          typed,
          resolved.tables,
          resolved.own,
          resolved.left,
          resolved.parenthesized,
          resolved.virtuals,
          clauseInfo.usedColumns,
          aliases,
          bare,
          resolved.unnamed);
    }
    var asked = asked(tokens, syntax, n, resolved.joinOn && free(statement, tokens, at));
    return new Context(
        asked,
        clauseInfo.clause,
        List.of(),
        typed,
        resolved.tables,
        resolved.own,
        resolved.left,
        resolved.parenthesized,
        resolved.virtuals,
        clauseInfo.usedColumns,
        aliases,
        bare,
        resolved.unnamed);
  }

  private static boolean aliasClause(Clause clause, SyntaxDialect syntax) {
    return clause == Clause.ORDER_BY
        || clause == Clause.GROUP_BY
        || clause == Clause.HAVING && syntax.aliasesInHaving();
  }

  // What the word after the n tokens asks for, where no dot comes before it.
  private static Asked asked(List<Token> tokens, SyntaxDialect syntax, int n, boolean on) {
    if (isTypeContext(tokens, n, syntax)) {
      return Asked.TYPE;
    }
    if (n > 0 && word(tokens, n - 1, "CALL")) {
      return Asked.PROCEDURE;
    }
    if (n > 0 && introduces(tokens, n - 1)) {
      return conditionalJoin(tokens, n - 1) && !conditioned(tokens, syntax.reservedWords(), n)
          ? Asked.JOIN
          : Asked.TABLE;
    }
    return on ? Asked.ON : Asked.ANY;
  }

  // Right after "::" (on dialects that support it) or after "AS" inside CAST(… AS …).
  private static boolean isTypeContext(List<Token> tokens, int n, SyntaxDialect syntax) {
    if (syntax.doubleColonCast()
        && n >= 2
        && tokens.get(n - 1).text().equals(":")
        && tokens.get(n - 2).text().equals(":")
        && tokens.get(n - 2).end() == tokens.get(n - 1).start()) {
      return true;
    }
    if (n < 3 || !word(tokens, n - 1, "AS")) {
      return false;
    }
    int depth = 0;
    for (int i = n - 2; i >= 0; i--) {
      var tok = tokens.get(i);
      if (tok.text().equals(")")) {
        depth++;
      } else if (tok.kind() == Kind.OPEN) {
        if (depth == 0) {
          return i > 0 && word(tokens, i - 1, "CAST");
        }
        depth--;
      }
    }
    return false;
  }

  // Whether the table named at the index already has its alias, ON or USING, or a leading ONLY,
  // as while one is replaced; a word the server reserves is not read as a table name.
  private static boolean conditioned(List<Token> tokens, Set<String> reserved, int i) {
    if (condition(tokens, i) || onlyBeforeTable(tokens, reserved, i)) {
      return true;
    }
    if (i >= tokens.size()
        || !tokens.get(i).name()
        || tokens.get(i).kind() == Kind.WORD && reserved.contains(tokens.get(i).upper())) {
      return false;
    }
    var parsed = reference(tokens, reserved, i, tokens.size(), null, false);
    return parsed != null
        && (parsed.reference().alias() != null || condition(tokens, parsed.end()));
  }

  // Whether the token begins a join's condition.
  private static boolean condition(List<Token> tokens, int i) {
    return word(tokens, i, "ON") || word(tokens, i, USING);
  }

  // Whether no condition follows the caret: nothing, a clause (not the function LEFT() or
  // RIGHT()), a comma, a closing parenthesis or the statement's end; and no word goes on from the
  // caret.
  private static boolean free(String statement, List<Token> tokens, int at) {
    if (at < statement.length() && word(statement.codePointAt(at))) {
      return false;
    }
    for (int i = 0; i < tokens.size(); i++) {
      var token = tokens.get(i);
      if (token.start() >= at) {
        boolean call = (word(tokens, i, "LEFT") || word(tokens, i, "RIGHT"))
            && i + 1 < tokens.size()
            && tokens.get(i + 1).kind() == Kind.OPEN;
        boolean clause = token.kind() == Kind.WORD && CLAUSES.contains(token.upper()) && !call;
        return clause
            || token.kind() == Kind.COMMA
            || token.text().equals(")")
            || token.text().equals(";");
      }
    }
    return true;
  }

  // Where the word that ends at the offset begins.
  private static int wordStart(String statement, int at) {
    int from = at;
    while (from > 0 && word(statement.codePointBefore(from))) {
      from -= Character.charCount(statement.codePointBefore(from));
    }
    return from;
  }

  /**
   * The CTE or derived table that a reference of {@link #tables()} names, if any: a derived one
   * for a derived reference alone, a CTE for a reference without a schema that has its name, the
   * innermost first.
   *
   * @param same whether two names are the same as the server compares them
   */
  public Optional<Virtual> virtual(Reference reference, BiPredicate<String, String> same) {
    return virtual(virtuals, reference, same);
  }

  private static Optional<Virtual> virtual(
      List<Virtual> virtuals, Reference reference, BiPredicate<String, String> same) {
    if (reference.derived()) {
      var name = reference.alias() != null ? reference.alias() : reference.name();
      return virtuals.stream()
          .filter(v -> v.derived() && same.test(v.name(), name))
          .findFirst();
    }
    if (reference.schema() != null) {
      return Optional.empty();
    }
    return virtuals.stream()
        .filter(v -> !v.derived() && same.test(v.name(), reference.name()))
        .findFirst();
  }

  /** The tables the statement's top-level query names, in order. */
  public static List<Reference> tables(String statement, Provider provider) {
    var syntax = provider.dialect().syntax();
    var tokens = tokens(statement, Statements.pieces(statement, provider), syntax);
    var resolved = resolveScope(statement, tokens, syntax, null, -1, -1);
    return resolved.tables;
  }

  /**
   * The identifier at the character {@code offset} in the statement, or empty where the offset
   * lies outside an identifier (such as in whitespace, punctuation, a number, a comment or a
   * string) or in a word that is a keyword where it stands, though the server does not reserve it:
   * the field of {@code EXTRACT(YEAR FROM d)} and the {@code FIRST} of {@code NTH_VALUE(…) FROM
   * FIRST}.
   */
  public static Optional<Symbol> symbol(String statement, Provider provider, int offset) {
    if (offset < 0 || offset >= statement.length()) {
      return Optional.empty();
    }
    var pieces = Statements.pieces(statement, provider);
    var tokens = tokens(statement, pieces, provider.dialect().syntax());
    int index = tokenAt(tokens, offset);
    if (index < 0) {
      return Optional.empty();
    }
    var token = tokens.get(index);
    if (!token.name()
        || token.kind() == Kind.WORD && Character.isDigit(token.text().charAt(0))
        || keyword(tokens, index)) {
      return Optional.empty();
    }
    var tableTokens = new HashSet<Integer>();
    var syntax = provider.dialect().syntax();
    var resolved = resolveScope(statement, tokens, syntax, tableTokens, index, -1);
    var path = new ArrayList<String>();
    int left = index;
    while (left >= 2
        && tokens.get(left - 1).kind() == Kind.DOT
        && tokens.get(left - 2).name()) {
      path.addFirst(tokens.get(left - 2).identifier());
      left -= 2;
    }
    boolean qualifier = index + 1 < tokens.size() && tokens.get(index + 1).kind() == Kind.DOT;
    boolean call = index + 1 < tokens.size() && tokens.get(index + 1).kind() == Kind.OPEN;
    boolean table =
        tableTokens.contains(index) || !qualifier && left > 0 && introduces(tokens, left - 1);
    return Optional.of(new Symbol(
        List.copyOf(path),
        token.identifier(),
        token.kind() == Kind.QUOTED,
        table,
        qualifier,
        call,
        resolved.tables,
        resolved.own,
        resolved.virtuals));
  }

  // Scope resolution: CTEs, nested subqueries, and derived tables.

  private record CteDef(String name, List<String> explicitColumns, int bodyStart, int bodyEnd) {}

  private record CteBlock(List<CteDef> ctes, boolean recursive, int after) {}

  private record Resolved(
      int scopeStart,
      int scopeEnd,
      List<Reference> tables,
      List<Reference> own,
      List<Reference> left,
      List<Reference> parenthesized,
      List<Virtual> virtuals,
      boolean joinOn,
      boolean unnamed) {}

  private static Resolved resolveScope(
      String statement,
      List<Token> tokens,
      SyntaxDialect syntax,
      Set<Integer> tableTokens,
      int cursor,
      int skip) {
    var ctes = new Ctes(List.of(), statement, syntax);
    return resolveIn(
        tokens,
        syntax.reservedWords(),
        tableTokens,
        0,
        tokens.size(),
        cursor,
        skip,
        List.of(),
        ctes);
  }

  // The CTEs visible in a scope, the latest last, with the statement and the rules its server
  // reads it by: whether names tell case apart, and how a VALUES list names its columns.
  private record Ctes(List<Virtual> visible, String statement, SyntaxDialect syntax) {
    Ctes with(List<Virtual> others) {
      return new Ctes(others, statement, syntax);
    }

    // The CTE of the name that is the innermost and latest of those visible, or null.
    Virtual latest(String name) {
      for (var virtual : visible.reversed()) {
        if (!virtual.derived() && same(virtual.name(), name)) {
          return virtual;
        }
      }
      return null;
    }

    boolean same(String a, String b) {
      return syntax.caseSensitiveNames() ? a.equals(b) : a.equalsIgnoreCase(b);
    }

    // The text of the tokens from a to b, as the statement writes it.
    String text(List<Token> tokens, int a, int b) {
      return a < b
          ? statement.substring(tokens.get(a).start(), tokens.get(b - 1).end())
          : "";
    }
  }

  private static Resolved resolveIn(
      List<Token> tokens,
      Set<String> reserved,
      Set<Integer> tableTokens,
      int start,
      int end,
      int cursor,
      int skip,
      List<Reference> outerTables,
      Ctes outer) {
    var visibleVirtuals = new ArrayList<>(outer.visible());
    int queryStart = start;

    // 1. Parse leading WITH [RECURSIVE] CTEs in this scope.
    if (start < end && word(tokens, start, "WITH")) {
      var block = parseCtes(tokens, start, end);
      for (int i = 0; i < block.ctes.size(); i++) {
        var cte = block.ctes.get(i);
        if (cursor >= 0 && cursor >= cte.bodyStart && cursor <= cte.bodyEnd) {
          return resolveIn(
              tokens,
              reserved,
              tableTokens,
              cte.bodyStart,
              cte.bodyEnd,
              cursor,
              skip,
              outerTables,
              cteScope(tokens, reserved, outer.with(visibleVirtuals), block.recursive, cte));
        }
        visibleVirtuals.add(toVirtual(tokens, cte, reserved, outer.with(visibleVirtuals)));
      }
      queryStart = Math.min(block.after, end);
    }

    // 2. If the cursor lies inside a parenthesized subquery (SELECT … / WITH …) within
    // [queryStart, end), scan this scope for outer tables and descend into the subquery.
    if (cursor >= queryStart && cursor <= end) {
      var sub = enclosingSubquery(tokens, queryStart, end, cursor);
      if (sub.length == 2) {
        // Of the outer scope's arm the caret is in, without the derived table whose body holds it.
        var bounds = arm(tokens, queryStart, end, cursor);
        var outerScan = scan(tokens, reserved, null, bounds[0], bounds[1], cursor, sub[0] - 1);
        var nextOuter = new ArrayList<Reference>(outerScan.tables.size() + outerTables.size());
        nextOuter.addAll(outerScan.tables);
        nextOuter.addAll(outerTables);
        var nextVirtuals = new ArrayList<>(visibleVirtuals);
        nextVirtuals.addAll(outerScan.derived(outer.with(visibleVirtuals)));
        return resolveIn(
            tokens,
            reserved,
            tableTokens,
            sub[0],
            sub[1],
            cursor,
            skip,
            nextOuter,
            outer.with(nextVirtuals));
      }
    }

    // 3. Scan the innermost active scope [queryStart, end).
    var scan = scan(tokens, reserved, tableTokens, queryStart, end, cursor, skip);
    var arm = ownArm(tokens, reserved, queryStart, end, cursor, scan);
    var tables = new ArrayList<Reference>(scan.tables.size() + outerTables.size());
    tables.addAll(scan.tables);
    tables.addAll(outerTables);
    var virtuals = new ArrayList<Virtual>(visibleVirtuals.size() + scan.derived.size());
    var ctes = outer.with(visibleVirtuals);
    // The caret's own arm's derived sources first, as its aliases name them.
    if (arm != scan) {
      virtuals.addAll(arm.derived(ctes));
    }
    virtuals.addAll(scan.derived(ctes));
    // The innermost and latest first, as a name finds them.
    virtuals.addAll(visibleVirtuals.reversed());
    return new Resolved(
        queryStart,
        end,
        List.copyOf(tables),
        arm.tables,
        scan.left,
        scan.parenthesized,
        List.copyOf(virtuals),
        scan.joinOn,
        unnamed(tokens, reserved, queryStart, end, cursor));
  }

  // What a CTE's body sees: the CTEs before it, and itself where they are recursive, with the
  // columns of its first arm.
  private static Ctes cteScope(
      List<Token> tokens, Set<String> reserved, Ctes before, boolean recursive, CteDef cte) {
    var visible = new ArrayList<>(before.visible());
    if (recursive) {
      visible.add(toVirtual(tokens, cte, reserved, before));
    }
    return before.with(visible);
  }

  // The tables of the arm of a UNION, EXCEPT or INTERSECT that the cursor is in, else all.
  private static Scan ownArm(
      List<Token> tokens, Set<String> reserved, int start, int end, int cursor, Scan all) {
    if (cursor < start || !setOperation(tokens, start, end)) {
      return all;
    }
    var arm = arm(tokens, start, end, cursor);
    return scan(tokens, reserved, null, arm[0], arm[1], cursor, -1);
  }

  // Where the arm of a UNION, EXCEPT or INTERSECT that the cursor is in begins and ends.
  private static int[] arm(List<Token> tokens, int start, int end, int cursor) {
    int from = start;
    int to = end;
    int depth = 0;
    for (int k = start; k < end; k++) {
      if (depth == 0 && setOperator(tokens, k)) {
        if (k >= cursor) {
          to = k;
          break;
        }
        from = k + 1;
      }
      depth = Math.max(0, depth + nesting(tokens.get(k)));
    }
    return new int[] {from, to};
  }

  // Parses "WITH [RECURSIVE] name [(col, …)] AS [[NOT] MATERIALIZED] (body), …" starting at start.
  private static CteBlock parseCtes(List<Token> tokens, int start, int end) {
    var ctes = new ArrayList<CteDef>();
    int i = start + 1;
    boolean recursive = i < end && word(tokens, i, "RECURSIVE");
    if (recursive) {
      i++;
    }
    while (i < end) {
      int close = parseCte(tokens, i, end, ctes);
      if (close < 0) {
        break;
      }
      i = close;
      if (i < end && tokens.get(i).kind() == Kind.COMMA) {
        i++;
      } else {
        break;
      }
    }
    return new CteBlock(ctes, recursive, i);
  }

  // Parses "name [(col, …)] AS [[NOT] MATERIALIZED] (body)" at i into ctes: the index after it, or
  // -1 where there is none.
  private static int parseCte(List<Token> tokens, int i, int end, List<CteDef> ctes) {
    if (!tokens.get(i).name()) {
      return -1;
    }
    var name = tokens.get(i).identifier();
    int next = i + 1;
    List<String> explicitCols = List.of();
    if (next < end && tokens.get(next).kind() == Kind.OPEN) {
      int close = skipParens(tokens, next, end);
      explicitCols = namesBetween(tokens, next + 1, close - 1);
      next = close;
    }
    if (next >= end || !word(tokens, next, "AS")) {
      return -1;
    }
    next++;
    if (next < end && word(tokens, next, "NOT")) {
      next++;
    }
    if (next < end && word(tokens, next, "MATERIALIZED")) {
      next++;
    }
    if (next >= end || tokens.get(next).kind() != Kind.OPEN) {
      return -1;
    }
    int bodyStart = next + 1;
    int close = skipParens(tokens, next, end);
    int bodyEnd = close > bodyStart && tokens.get(close - 1).text().equals(")")
        ? close - 1
        : Math.min(close, end);
    ctes.add(new CteDef(name, List.copyOf(explicitCols), bodyStart, bodyEnd));
    return close;
  }

  // The names among the tokens from from to before to.
  private static List<String> namesBetween(List<Token> tokens, int from, int to) {
    var names = new ArrayList<String>();
    for (int k = from; k < to; k++) {
      if (tokens.get(k).name()) {
        names.add(tokens.get(k).identifier());
      }
    }
    return names;
  }

  private static Virtual toVirtual(
      List<Token> tokens, CteDef cte, Set<String> reserved, Ctes visible) {
    var body =
        extractVirtual(tokens, cte.name, cte.bodyStart, cte.bodyEnd, reserved, visible, false);
    if (cte.explicitColumns.isEmpty()) {
      return body;
    }
    if (!body.ordered()) {
      // The body's columns are not known by their place: the list alone names them.
      return new Virtual(cte.name, cte.explicitColumns, List.of(), false, true);
    }
    // Its list renames the body's first columns; on PostgreSQL the list may name fewer.
    var named = renamed(body, cte.explicitColumns);
    return new Virtual(
        cte.name, named.columns(), named.wildcards(), false, named.ordered(), named.renames());
  }

  // Finds the outermost parenthesized subquery (starting with SELECT or WITH) inside [start, end)
  // that encloses cursor (even when still unclosed while typing).
  private static int[] enclosingSubquery(List<Token> tokens, int start, int end, int cursor) {
    int i = start;
    while (i < end && i < cursor) {
      if (tokens.get(i).kind() == Kind.OPEN) {
        int close = skipParens(tokens, i, end);
        int innerEnd = close > i + 1 && tokens.get(close - 1).text().equals(")")
            ? close - 1
            : Math.min(close, end);
        if (cursor >= i + 1 && cursor <= innerEnd && startsQuery(tokens, i + 1, innerEnd)) {
          return new int[] {i + 1, innerEnd};
        }
        if (cursor >= close) {
          i = close;
          continue;
        }
      }
      i++;
    }
    return new int[0];
  }

  // Whether the tokens at from (ignoring nested opening parentheses) begin a query: a SELECT, a
  // WITH, or a VALUES list, whose rows a derived table may be made of too. A group whose first
  // parenthesized query is joined to more is a parenthesized join, as in
  // ((VALUES (1)) AS v CROSS JOIN orders), not a query.
  private static boolean startsQuery(List<Token> tokens, int from, int end) {
    int i = from;
    while (i < end && tokens.get(i).kind() == Kind.OPEN) {
      i++;
    }
    return i < end && opensQuery(tokens, i, end) && (i == from || !joins(tokens, from, end));
  }

  // Whether the word at i opens a query: a SELECT, a WITH, or a VALUES before its first row, as
  // PostgreSQL's (…) and MySQL's ROW(…) are, where a column named values is none.
  private static boolean opensQuery(List<Token> tokens, int i, int end) {
    if (word(tokens, i, SELECT) || word(tokens, i, "WITH")) {
      return true;
    }
    return word(tokens, i, VALUES)
        && i + 1 < end
        && (tokens.get(i + 1).kind() == Kind.OPEN || word(tokens, i + 1, "ROW"));
  }

  // Whether the parenthesized query at from goes on after its close with more than the close of its
  // group, a set operation or what orders and limits it: a join.
  private static boolean joins(List<Token> tokens, int from, int end) {
    int after = skipParens(tokens, from, end);
    if (after >= end) {
      return false;
    }
    var next = tokens.get(after);
    return !next.text().equals(")") && !QUERY_GOES_ON.contains(next.upper());
  }

  // A SELECT list's item: a column's name, or a star with its qualifier, null for a bare one.
  private record Projected(String name, boolean star) {}

  // Extracts projected column names and wildcard source references from a SELECT / WITH body, of
  // its first arm alone, which names the columns of a UNION; a star over a CTE of those visible
  // takes its columns and references.
  private static Virtual extractVirtual(
      List<Token> tokens,
      String name,
      int from,
      int to,
      Set<String> reserved,
      Ctes visible,
      boolean derived) {
    int start = from;
    var seen = visible;
    if (start < to && word(tokens, start, "WITH")) {
      var block = parseCtes(tokens, start, to);
      seen = withCtes(tokens, reserved, visible, block);
      start = Math.min(block.after, to);
    }
    while (start < to && tokens.get(start).kind() == Kind.OPEN) {
      start++;
    }
    if (start < to && word(tokens, start, VALUES)) {
      return valuesList(tokens, name, start + 1, to, seen, derived);
    }
    if (start >= to || !word(tokens, start, SELECT)) {
      return new Virtual(name, List.of(), List.of(), derived, false);
    }
    return projected(tokens, name, start, armEnd(tokens, start, to), reserved, seen, derived);
  }

  // The columns of a VALUES list whose first row begins at from, as its server names them from
  // that row; none known where the dialect does not say.
  private static Virtual valuesList(
      List<Token> tokens, String name, int from, int to, Ctes seen, boolean derived) {
    int open = word(tokens, from, "ROW") ? from + 1 : from;
    var row = open < to && tokens.get(open).kind() == Kind.OPEN
        ? firstRow(tokens, open + 1, to, seen)
        : List.<String>of();
    var names = seen.syntax().valuesColumns(row);
    var columns = List.copyOf(new LinkedHashSet<>(names));
    boolean ordered = !names.isEmpty() && columns.size() == names.size();
    return new Virtual(name, columns, List.of(), derived, ordered);
  }

  // The values of a VALUES list's first row, from its first token, as the statement writes them;
  // none where one expands to several columns, as PostgreSQL's (ROW(1, 2)).* does.
  private static List<String> firstRow(List<Token> tokens, int from, int to, Ctes seen) {
    var row = new ArrayList<String>();
    int item = from;
    int depth = 0;
    for (int k = from; k < to && depth >= 0; k++) {
      var token = tokens.get(k);
      depth += nesting(token);
      if (depth < 0 || depth == 0 && token.kind() == Kind.COMMA) {
        if (k > item && tokens.get(k - 1).text().equals("*")) {
          return List.of();
        }
        row.add(seen.text(tokens, item, k));
        item = k + 1;
      }
    }
    return row;
  }

  // The columns and wildcard sources of the SELECT at start, to its arm's end.
  private static Virtual projected(
      List<Token> tokens,
      String name,
      int start,
      int end,
      Set<String> reserved,
      Ctes seen,
      boolean derived) {
    var items = new ArrayList<Projected>();
    readProjection(tokens, selectListStart(tokens, start + 1, end), end, items);
    boolean stars = items.stream().anyMatch(Projected::star);
    var scanned = stars ? scan(tokens, reserved, null, start, end, -1, -1) : null;
    var inner = scanned == null ? List.<Reference>of() : scanned.tables;
    var sources = scanned == null ? List.<Virtual>of() : scanned.derived(seen);
    // A subquery without an alias, as PostgreSQL 16 allows, gives a bare star columns unknown.
    boolean anonymous = stars && anonymous(tokens, reserved, start, end);
    var lone = lone(items, inner, sources, seen, anonymous);
    if (lone != null && items.size() == 1) {
      // A star alone over one derived source takes it whole, the columns it renames too.
      return new Virtual(
          name, lone.columns(), lone.wildcards(), derived, lone.ordered(), lone.renames());
    }
    var columns = new LinkedHashSet<String>();
    var wildcards = new LinkedHashSet<Reference>();
    boolean ordered = !stars || !mergesColumns(tokens, start, end);
    for (var item : items) {
      if (item.star()) {
        ordered &= (item.name() != null || !anonymous)
            && starred(inner, sources, item.name(), seen, columns, wildcards);
      } else {
        ordered &= item.name() != null && columns.add(item.name());
      }
    }
    // The table under the only star keeps the first columns that its source renames.
    int renames = lone == null ? 0 : lone.renames();
    return new Virtual(
        name, List.copyOf(columns), List.copyOf(wildcards), derived, ordered, renames);
  }

  // The derived source or CTE that a SELECT's only star covers alone, else null.
  private static Virtual lone(
      List<Projected> items,
      List<Reference> inner,
      List<Virtual> sources,
      Ctes visible,
      boolean anonymous) {
    var stars = items.stream().filter(Projected::star).toList();
    if (stars.size() != 1) {
      return null;
    }
    var qualifier = stars.getFirst().name();
    if (qualifier == null && anonymous) {
      return null;
    }
    var covered = inner.stream()
        .filter(ref -> qualifier == null || visible.same(qualifier, sourceName(ref)))
        .toList();
    if (covered.size() != 1) {
      return null;
    }
    var ref = covered.getFirst();
    if (ref.derived()) {
      return derivedOf(sources, sourceName(ref), visible);
    }
    return ref.schema() == null ? visible.latest(ref.name()) : null;
  }

  // The name a reference goes by: its alias where it has one, else its table's.
  private static String sourceName(Reference ref) {
    return ref.alias() != null ? ref.alias() : ref.name();
  }

  // Whether the arm the cursor is in of the query from start to end reads a subquery without an
  // alias.
  private static boolean unnamed(
      List<Token> tokens, Set<String> reserved, int start, int end, int cursor) {
    var arm = arm(tokens, start, end, cursor);
    return anonymous(tokens, reserved, arm[0], arm[1]);
  }

  // Whether a FROM item of the query from start to end, or of a parenthesized join in it, is a
  // subquery without an alias.
  private static boolean anonymous(List<Token> tokens, Set<String> reserved, int start, int end) {
    int depth = 0;
    boolean inFrom = false;
    boolean item = false; // whether a FROM item begins after the token before
    int i = start;
    while (i < end) {
      if (opensSubquery(tokens, i, end)) {
        i = skipParens(tokens, i, end);
        item = false;
      } else {
        depth = Math.max(0, depth + nesting(tokens.get(i)));
        inFrom = inFrom(tokens, reserved, i, depth, inFrom);
        boolean group = item && tokens.get(i).kind() == Kind.OPEN;
        item = group || startsItem(tokens, i, depth, inFrom);
        if (item && unaliased(tokens, reserved, i + 1, end)) {
          return true;
        }
        i++;
      }
    }
    return false;
  }

  // Whether a subquery without an alias, LATERAL or not, begins at j.
  private static boolean unaliased(List<Token> tokens, Set<String> reserved, int j, int end) {
    int at = word(tokens, j, LATERAL) ? j + 1 : j;
    return at < end
        && opensSubquery(tokens, at, end)
        && aliasAfter(tokens, reserved, skipParens(tokens, at, end), end) < 0;
  }

  // A derived table's columns as its column alias list, if any, renames the first of them: kept
  // in order where they are all known, else the list's names beside all of its own, in no order.
  private static Virtual renamed(Virtual inner, List<String> names) {
    if (names == null) {
      return inner;
    }
    var own = inner.columns();
    if (inner.ordered() && inner.wildcards().size() == 1 && own.size() == inner.renames()) {
      // Over one table, whose first columns it may rename already: the list renames them anew.
      var renamed = new ArrayList<>(names);
      renamed.addAll(own.subList(Math.min(names.size(), own.size()), own.size()));
      int renames = Math.max(names.size(), own.size());
      return new Virtual(
          inner.name(), List.copyOf(renamed), inner.wildcards(), true, true, renames);
    }
    var columns = new LinkedHashSet<>(names);
    boolean known = inner.ordered() && inner.wildcards().isEmpty();
    columns.addAll(known ? own.subList(Math.min(names.size(), own.size()), own.size()) : own);
    boolean ordered = known && columns.size() == Math.max(names.size(), own.size());
    return new Virtual(inner.name(), List.copyOf(columns), inner.wildcards(), true, ordered);
  }

  // A table's or CTE's columns, the first of them renamed by a column alias list: the list's
  // names, then the table's columns after as many of its first, in order; a CTE's as renamed
  // above.
  private static Virtual renamed(Reference table, List<String> names, Ctes visible) {
    var cte = table.schema() == null ? visible.latest(table.name()) : null;
    var inner = cte == null
        ? new Virtual(
            table.alias(),
            List.of(),
            List.of(new Reference(table.schema(), table.name(), null)),
            true,
            true)
        : new Virtual(
            table.alias(), cte.columns(), cte.wildcards(), true, cte.ordered(), cte.renames());
    return renamed(inner, names);
  }

  // The CTEs that a body's own WITH adds to those visible, each seeing those before it.
  private static Ctes withCtes(
      List<Token> tokens, Set<String> reserved, Ctes visible, CteBlock block) {
    var seen = new ArrayList<>(visible.visible());
    for (var cte : block.ctes) {
      seen.add(toVirtual(tokens, cte, reserved, visible.with(seen)));
    }
    return visible.with(seen);
  }

  // Whether a query from start to end joins with USING or NATURAL, whose columns a star gives once.
  private static boolean mergesColumns(List<Token> tokens, int start, int end) {
    for (int k = start; k < end; k++) {
      if (word(tokens, k, USING) || word(tokens, k, NATURAL)) {
        return true;
      }
    }
    return false;
  }

  // Where the first arm of the query at start ends: at its UNION, EXCEPT or INTERSECT, or where
  // the parentheses around it close.
  private static int armEnd(List<Token> tokens, int start, int to) {
    int depth = 0;
    for (int k = start; k < to; k++) {
      depth += nesting(tokens.get(k));
      if (depth < 0 || depth == 0 && setOperator(tokens, k)) {
        return k;
      }
    }
    return to;
  }

  // Whether the token at k is a UNION, EXCEPT or INTERSECT.
  private static boolean setOperator(List<Token> tokens, int k) {
    return word(tokens, k, UNION) || word(tokens, k, EXCEPT) || word(tokens, k, INTERSECT);
  }

  // What a star takes of each table it covers, all of them for a bare one: the columns and
  // references of the body's derived source of its name for a derived one, else of a CTE of its
  // name where one is visible, else the table. Whether what it adds keeps its order, each once.
  private static boolean starred(
      List<Reference> inner,
      List<Virtual> sources,
      String qualifier,
      Ctes visible,
      Set<String> columns,
      Set<Reference> wildcards) {
    boolean ordered = true;
    boolean covers = false;
    for (var ref : inner) {
      var named = sourceName(ref);
      if (qualifier == null || visible.same(qualifier, named)) {
        covers = true;
        ordered &= ref.derived()
            ? starred(derivedOf(sources, named, visible), columns, wildcards)
            : starred(ref, visible, columns, wildcards);
      }
    }
    return ordered && covers;
  }

  // The derived source of the name among a body's, or null.
  private static Virtual derivedOf(List<Virtual> sources, String name, Ctes visible) {
    return sources.stream()
        .filter(v -> v.derived() && visible.same(v.name(), name))
        .findFirst()
        .orElse(null);
  }

  // Adds what a star over a derived source gives, and whether that keeps the order: not where it
  // is unknown, or renames its table's first columns, which a body's columns cannot say.
  private static boolean starred(Virtual source, Set<String> columns, Set<Reference> wildcards) {
    if (source == null) {
      return false;
    }
    int before = columns.size() + wildcards.size();
    columns.addAll(source.columns());
    wildcards.addAll(source.wildcards());
    return source.ordered()
        && source.renames() == 0
        && columns.size() + wildcards.size()
            == before + source.columns().size() + source.wildcards().size();
  }

  // Adds what a star over the table or CTE gives, and whether that keeps the order: not where the
  // CTE renames its table's first columns, as for a derived source.
  private static boolean starred(
      Reference ref, Ctes visible, Set<String> columns, Set<Reference> wildcards) {
    var cte = ref.schema() == null ? visible.latest(ref.name()) : null;
    var columnsOf = cte == null ? List.<String>of() : cte.columns();
    var tables = cte == null ? List.of(ref) : cte.wildcards();
    int before = columns.size() + wildcards.size();
    columns.addAll(columnsOf);
    wildcards.addAll(tables);
    return (cte == null || cte.ordered() && cte.renames() == 0)
        && columns.size() + wildcards.size() == before + columnsOf.size() + tables.size();
  }

  // Where a SELECT's list starts after its word at i - 1: past DISTINCT [ON (…)] or ALL.
  private static int selectListStart(List<Token> tokens, int i, int to) {
    if (i < to && word(tokens, i, "DISTINCT")) {
      i++;
      if (i < to && word(tokens, i, "ON") && i + 1 < to && tokens.get(i + 1).kind() == Kind.OPEN) {
        i = skipParens(tokens, i + 1, to);
      }
    } else if (i < to && word(tokens, i, "ALL")) {
      i++;
    }
    return i;
  }

  // Reads a SELECT's list from i into its items, in their order.
  private static void readProjection(List<Token> tokens, int i, int to, List<Projected> items) {
    int itemStart = i;
    int depth = 0;
    int selectEnd = to;
    for (int k = i; k < to; k++) {
      var token = tokens.get(k);
      int n = nesting(token);
      if (depth == 0 && (token.kind() == Kind.COMMA || isSelectEnder(tokens, k))) {
        collectProjectionItem(tokens, itemStart, k, items);
        if (token.kind() == Kind.COMMA) {
          itemStart = k + 1;
        } else {
          selectEnd = k;
          break;
        }
      } else {
        depth = Math.max(0, depth + n);
      }
    }
    if (selectEnd == to && itemStart < to) {
      collectProjectionItem(tokens, itemStart, to, items);
    }
  }

  // Whether the token at k ends a SELECT's list: not a FROM that names no table, as that of
  // a IS DISTINCT FROM b or of NTH_VALUE(…) FROM FIRST.
  private static boolean isSelectEnder(List<Token> tokens, int k) {
    var token = tokens.get(k);
    return token.text().equals(";")
        || token.kind() == Kind.WORD
            && SELECT_ENDERS.contains(token.upper())
            && (!token.upper().equals("FROM") || introduces(tokens, k));
  }

  // The item from a to b, of a null name where the server makes one up for it.
  private static void collectProjectionItem(
      List<Token> tokens, int a, int b, List<Projected> items) {
    if (a >= b) {
      return;
    }
    if (tokens.get(b - 1).text().equals("*")) {
      items.add(star(tokens, a, b));
    } else {
      items.add(new Projected(itemName(tokens, a, b), false));
    }
  }

  // The name of a column item from a to b, or null.
  private static String itemName(List<Token> tokens, int a, int b) {
    // Explicit "AS alias".
    if (b >= a + 2 && word(tokens, b - 2, "AS") && tokens.get(b - 1).name()) {
      return tokens.get(b - 1).identifier();
    }
    var last = tokens.get(b - 1);
    if (!last.name() || !columnName(last)) {
      return null;
    }
    // Bare identifier or qualified "t.col" (not a keyword like TRUE/NULL unless alone).
    if (b == a + 1 || (b >= a + 2 && tokens.get(b - 2).kind() == Kind.DOT)) {
      return last.identifier();
    }
    // Implicit alias "expr alias" (e.g. "sum(total) rev" or "count(*) cnt").
    var prev = tokens.get(b - 2);
    boolean prevEndsExpr = prev.name() || prev.text().equals(")") || prev.text().equals("]");
    return prevEndsExpr ? last.identifier() : null;
  }

  // The star of a "*" or "t.*" item from a to b, or an item of no name for another.
  private static Projected star(List<Token> tokens, int a, int b) {
    if (b == a + 1) {
      return new Projected(null, true);
    }
    if (b >= a + 3 && tokens.get(b - 2).kind() == Kind.DOT && tokens.get(b - 3).name()) {
      return new Projected(tokens.get(b - 3).identifier(), true);
    }
    return new Projected(null, false);
  }

  // Aliases defined in the SELECT list of [from, to): explicit "AS alias" or implicit "expr alias"
  // (excluding bare column references and reserved-word tails like CASE…END, IS NULL, NOT flag).
  private static List<String> selectAliases(
      List<Token> tokens, int from, int to, Set<String> reserved) {
    int start = from;
    while (start < to && tokens.get(start).kind() == Kind.OPEN) {
      start++;
    }
    if (start >= to || !word(tokens, start, SELECT)) {
      return List.of();
    }
    var aliases = new LinkedHashSet<String>();
    forEachProjectionItem(
        tokens,
        selectListStart(tokens, start + 1, to),
        to,
        (a, b) -> collectSelectAlias(tokens, a, b, reserved, aliases));
    return List.copyOf(aliases);
  }

  private static void forEachProjectionItem(
      List<Token> tokens, int i, int to, BiConsumer<Integer, Integer> item) {
    int itemStart = i;
    int depth = 0;
    for (int k = i; k < to; k++) {
      var token = tokens.get(k);
      if (depth == 0 && (token.kind() == Kind.COMMA || isSelectEnder(tokens, k))) {
        item.accept(itemStart, k);
        if (token.kind() != Kind.COMMA) {
          return;
        }
        itemStart = k + 1;
      } else {
        depth = Math.max(0, depth + nesting(token));
      }
    }
    if (itemStart < to) {
      item.accept(itemStart, to);
    }
  }

  private static void collectSelectAlias(
      List<Token> tokens, int a, int b, Set<String> reserved, Set<String> aliases) {
    if (b < a + 2) {
      return;
    }
    var last = tokens.get(b - 1);
    if (!last.name()) {
      return;
    }
    if (word(tokens, b - 2, "AS")) {
      if (last.kind() == Kind.QUOTED || !reserved.contains(last.upper())) {
        aliases.add(last.identifier());
      }
      return;
    }
    var prev = tokens.get(b - 2);
    boolean prevWord = prev.kind() == Kind.WORD;
    if (prev.kind() != Kind.DOT
        && (prev.name() || prev.text().equals(")") || prev.text().equals("]"))
        && !(prevWord && (reserved.contains(prev.upper()) || CLAUSES.contains(prev.upper())))
        && (last.kind() == Kind.QUOTED || !reserved.contains(last.upper()) && columnName(last))) {
      aliases.add(last.identifier());
    }
  }

  // Whether a name that ends an item names its column: a quoted one, or a word no clause starts by.
  private static boolean columnName(Token last) {
    return last.kind() == Kind.QUOTED || !CLAUSES.contains(last.upper());
  }

  // Active clause detection inside the innermost scope [start, end).

  private record ClauseInfo(Clause clause, Set<String> usedColumns) {}

  private static ClauseInfo activeClause(List<Token> tokens, int start, int end, int cursor) {
    if (cursor < start) {
      return new ClauseInfo(Clause.NONE, Set.of());
    }
    int limit = Math.min(cursor, end);
    var clause = Clause.NONE;
    boolean sawInsert = false;
    boolean sawUpdate = false;
    int insertOpen = -1;
    int depth = 0;
    for (int i = start; i < limit; i++) {
      var token = tokens.get(i);
      if (depth == 0 && token.kind() == Kind.WORD) {
        var upper = token.upper();
        clause = clauseAt(tokens, i, limit, clause, sawUpdate);
        sawUpdate |= upper.equals(UPDATE) && introduces(tokens, i);
        sawInsert = insertsAfter(upper, sawInsert);
      }
      int n = nesting(token);
      if (n > 0 && depth == 0 && sawInsert && token.kind() == Kind.OPEN) {
        insertOpen = i;
      }
      depth = Math.max(0, depth + n);
      if (n < 0 && depth == 0 && insertOpen >= 0) {
        insertOpen = -1;
        sawInsert = false;
      }
    }
    if (depth == 1 && insertOpen >= 0) {
      return insertColumns(tokens, insertOpen, end, cursor);
    }
    return new ClauseInfo(clause, Set.of());
  }

  // The clause a word at the top level starts, or else the one it stays in.
  private static Clause clauseAt(
      List<Token> tokens, int i, int limit, Clause current, boolean sawUpdate) {
    return switch (tokens.get(i).upper()) {
      case SELECT -> Clause.SELECT;
      case "FROM" -> introduces(tokens, i) ? Clause.FROM : current;
      case WHERE -> Clause.WHERE;
      case HAVING -> Clause.HAVING;
      case GROUP -> i + 1 >= limit || word(tokens, i + 1, "BY") ? Clause.GROUP_BY : current;
      case ORDER -> i + 1 >= limit || word(tokens, i + 1, "BY") ? Clause.ORDER_BY : current;
      case "INSERT", VALUES -> Clause.NONE;
      case UPDATE -> introduces(tokens, i) ? Clause.FROM : current;
      case "SET" -> sawUpdate ? Clause.SET : current;
      case "CALL" -> Clause.CALL;
      default -> current;
    };
  }

  // Whether a column at the cursor goes in without its table: in the list of a join's USING or
  // of ON CONFLICT, in a target of SET where the server takes no table there, and in the ORDER BY
  // of a UNION, EXCEPT or INTERSECT, which sorts by the result's own column names.
  private static boolean bareAt(
      List<Token> tokens,
      int start,
      int end,
      int cursor,
      ClauseInfo clauseInfo,
      SyntaxDialect syntax) {
    int limit = Math.min(cursor, end);
    int open = innermostOpen(tokens, start, limit);
    if (open > 0 && (word(tokens, open - 1, USING) || word(tokens, open - 1, "CONFLICT"))) {
      return true;
    }
    return switch (clauseInfo.clause) {
      case SET -> !syntax.qualifiedSetTargets() && setTarget(tokens, start, limit);
      case ORDER_BY -> setOperation(tokens, start, limit);
      default -> false;
    };
  }

  // Whether a UNION, EXCEPT or INTERSECT comes before limit at the top of the scope.
  private static boolean setOperation(List<Token> tokens, int start, int limit) {
    int depth = 0;
    for (int i = start; i < limit; i++) {
      if (depth == 0 && setOperator(tokens, i)) {
        return true;
      }
      depth = Math.max(0, depth + nesting(tokens.get(i)));
    }
    return false;
  }

  // The index of the parenthesis from start that is still open at limit, the innermost, or -1.
  private static int innermostOpen(List<Token> tokens, int start, int limit) {
    var open = new ArrayDeque<Integer>();
    for (int i = start; i < limit; i++) {
      int n = nesting(tokens.get(i));
      if (n > 0) {
        open.push(i);
      } else if (n < 0 && !open.isEmpty()) {
        open.pop();
      }
    }
    return open.isEmpty() ? -1 : open.peek();
  }

  // Whether limit is where SET names a column it assigns: after SET or a comma of its list and
  // before the =, or in PostgreSQL's parenthesized list of them, as in SET (a, b) = (1, 2).
  private static boolean setTarget(List<Token> tokens, int start, int limit) {
    boolean target = false;
    boolean listed = false; // whether the parenthesis open at depth 1 holds targets
    int depth = 0;
    for (int i = start; i < limit; i++) {
      var token = tokens.get(i);
      if (depth == 0) {
        if (word(tokens, i, RETURNING)) {
          return false;
        }
        if (token.kind() == Kind.COMMA || word(tokens, i, "SET")) {
          target = true;
        } else if (token.text().equals("=")) {
          target = false;
        }
        listed = target && token.kind() == Kind.OPEN; // not a subscript, as a[i]
      }
      depth = Math.max(0, depth + nesting(token));
    }
    return depth == 0 ? target : depth == 1 && listed;
  }

  // Whether an INSERT's column list may still come after the word: from INSERT until its source,
  // VALUES or a SELECT, whose parentheses are no column list.
  private static boolean insertsAfter(String upper, boolean before) {
    return upper.equals("INSERT") || before && !upper.equals(VALUES) && !upper.equals(SELECT);
  }

  // The columns an INSERT's list, open at insertOpen, already names, but the one at the cursor.
  private static ClauseInfo insertColumns(List<Token> tokens, int insertOpen, int end, int cursor) {
    int close = skipParens(tokens, insertOpen, end);
    var used = new HashSet<String>();
    for (int k = insertOpen + 1; k < close && k < end; k++) {
      if (k != cursor && tokens.get(k).name()) {
        used.add(tokens.get(k).identifier());
      }
    }
    return new ClauseInfo(Clause.INSERT_COLUMNS, Set.copyOf(used));
  }

  // Whether the token names a table after it: not the FROM of IS [NOT] DISTINCT FROM, of a call
  // such as EXTRACT(YEAR FROM d) or of NTH_VALUE(…) FROM FIRST, nor the UPDATE of FOR UPDATE or ON
  // UPDATE.
  private static boolean introduces(List<Token> tokens, int i) {
    var upper = tokens.get(i).upper();
    if (!INTRODUCERS.contains(upper)) {
      return false;
    }
    if (upper.equals(UPDATE) && (word(tokens, i - 1, "FOR") || word(tokens, i - 1, "ON"))) {
      return false;
    }
    if (!upper.equals("FROM")) {
      return true;
    }
    boolean distinct = word(tokens, i - 1, "DISTINCT")
        && (word(tokens, i - 2, "IS") || word(tokens, i - 2, "NOT") && word(tokens, i - 3, "IS"));
    return !distinct && fromCall(tokens, i) < 0 && !afterNthValue(tokens, i);
  }

  // Whether the name at i is a keyword where it stands: the field of EXTRACT(YEAR FROM d), quoted
  // too as PostgreSQL takes it, or the FIRST or LAST after the FROM of NTH_VALUE(…) FROM FIRST.
  private static boolean keyword(List<Token> tokens, int i) {
    boolean field = word(tokens, i - 2, "EXTRACT")
        && tokens.get(i - 1).kind() == Kind.OPEN
        && word(tokens, i + 1, "FROM");
    boolean end = word(tokens, i, "FIRST") || word(tokens, i, "LAST");
    return field || end && word(tokens, i - 1, "FROM") && afterNthValue(tokens, i - 1);
  }

  // Whether the FROM at i follows the closing parenthesis of an NTH_VALUE call: its FROM FIRST or
  // FROM LAST, as no table can follow the call, which an OVER must; a function of a schema's that
  // is named so, as app.nth_value(…), is no such call.
  private static boolean afterNthValue(List<Token> tokens, int i) {
    if (i == 0 || !tokens.get(i - 1).text().equals(")")) {
      return false;
    }
    int depth = 0;
    for (int k = i - 1; k >= 0; k--) {
      depth += nesting(tokens.get(k));
      if (depth == 0) {
        return word(tokens, k - 1, "NTH_VALUE")
            && (k < 2 || !tokens.get(k - 2).text().equals("."));
      }
    }
    return false;
  }

  // The index of the innermost parenthesis open before i where it holds the arguments of one of
  // FROM_CALLS, else -1; not where it holds a query, as in INSERT INTO trim (SELECT …).
  private static int fromCall(List<Token> tokens, int i) {
    int depth = 0;
    for (int k = i - 1; k >= 0; k--) {
      int n = nesting(tokens.get(k));
      if (n > 0 && depth == 0) {
        boolean call = tokens.get(k).kind() == Kind.OPEN
            && k > 0
            && FROM_CALLS.contains(tokens.get(k - 1).upper())
            && !word(tokens, k + 1, SELECT)
            && !word(tokens, k + 1, "WITH");
        return call ? k : -1;
      }
      depth -= n;
    }
    return -1;
  }

  // The tokens with a ")" at the caret where the innermost parenthesis open there holds the
  // arguments of one of FROM_CALLS and nothing closes it, as while the call is typed before the
  // statement's FROM in SELECT TRIM(o.| FROM orders o: its arguments end at the caret.
  private static List<Token> closeCall(List<Token> tokens, int at) {
    int caret = 0;
    while (caret < tokens.size() && tokens.get(caret).start() < at) {
      caret++;
    }
    int depth = 1;
    for (int k = caret; k < tokens.size() && depth > 0; k++) {
      depth += nesting(tokens.get(k));
    }
    if (depth == 0 || fromCall(tokens, caret) < 0) {
      return tokens;
    }
    var closed = new ArrayList<>(tokens);
    closed.add(caret, new Token(Kind.OTHER, ")", null, at, at));
    return closed;
  }

  // Whether the token is a JOIN that takes an ON condition (not CROSS JOIN or NATURAL […] JOIN).
  private static boolean conditionalJoin(List<Token> tokens, int i) {
    if (!word(tokens, i, "JOIN") || word(tokens, i - 1, "CROSS")) {
      return false;
    }
    int k = i - 1;
    if (word(tokens, k, "OUTER")) {
      k--;
    }
    if (word(tokens, k, "INNER")
        || word(tokens, k, "LEFT")
        || word(tokens, k, "RIGHT")
        || word(tokens, k, "FULL")) {
      k--;
    }
    return !word(tokens, k, NATURAL);
  }

  private static boolean word(List<Token> tokens, int i, String upper) {
    return i >= 0 && i < tokens.size() && tokens.get(i).upper().equals(upper);
  }

  // The index of the token the offset is in, or -1 for none.
  private static int tokenAt(List<Token> tokens, int offset) {
    for (int i = 0; i < tokens.size(); i++) {
      if (tokens.get(i).start() <= offset && offset < tokens.get(i).end()) {
        return i;
      }
    }
    return -1;
  }

  // The index of the last FROM, or comma between the items of its list, or of the "(" still open
  // before the cursor within [start, cursor), or of the last comma within it: what a JOIN at the
  // cursor joins comes after it.
  private static int item(List<Token> tokens, Set<String> reserved, int start, int cursor) {
    int item = start - 1;
    int depth = 0;
    boolean inFrom = false;
    var open = new ArrayDeque<Integer>();
    for (int i = start; i < cursor; i++) {
      var token = tokens.get(i);
      int nesting = nesting(token);
      bound(token, i, nesting, open);
      depth = Math.max(0, depth + nesting);
      if (token.upper().equals("FROM") && introduces(tokens, i) && depth == 0) {
        item = i;
        inFrom = true;
      } else if (depth == 0 && inFrom) {
        if (token.kind() == Kind.COMMA) {
          item = i;
        } else if (endsFrom(tokens, reserved, i)) {
          inFrom = false;
        }
      }
    }
    return open.isEmpty() ? item : Math.max(item, open.peek());
  }

  // Keeps, per open parenthesis or bracket, where its last item begins: at itself, or at a comma of
  // a group's own list, as MySQL's (a, b JOIN c ON …).
  private static void bound(Token token, int i, int nesting, Deque<Integer> open) {
    if (nesting > 0) {
      open.push(i);
    } else if (nesting < 0 && !open.isEmpty()) {
      open.pop();
    } else if (token.kind() == Kind.COMMA && !open.isEmpty()) {
      open.pop();
      open.push(i);
    }
  }

  private static boolean endsFrom(List<Token> tokens, Set<String> reserved, int i) {
    var token = tokens.get(i);
    if (token.text().equals(";")) {
      return true;
    }
    return token.kind() == Kind.WORD
        && FROM_ENDERS.contains(token.upper())
        && reserved.contains(token.upper())
        && (i == 0 || tokens.get(i - 1).kind() != Kind.DOT);
  }

  // How the token changes the depth of parentheses and brackets.
  private static int nesting(Token token) {
    if (token.kind() == Kind.OPEN || token.text().equals("[")) {
      return 1;
    }
    return token.text().equals(")") || token.text().equals("]") ? -1 : 0;
  }

  // The derived sources come as what makes them from the CTEs that their scope sees.
  private record Scan(
      List<Reference> tables,
      List<Reference> left,
      List<Reference> parenthesized,
      List<Function<Ctes, Virtual>> derived,
      boolean joinOn) {
    List<Virtual> derived(Ctes visible) {
      return derived.stream().map(source -> source.apply(visible)).toList();
    }
  }

  // Where a table is named: the index of its introducer, of its first token, of the next, and
  // whether its columns are not the table's: renamed by a column alias list, or those of a call.
  private record Span(int introducer, int start, int end, boolean hidesColumns) {}

  // A table's reference, the names its column alias list gives its columns, else null, and
  // whether it is a call, as of a function that returns a table.
  private record Parsed(
      Reference reference, int end, boolean hidesColumns, List<String> renamed, boolean call) {}

  private static Scan scan(
      List<Token> tokens,
      Set<String> reserved,
      Set<Integer> tableTokens,
      int start,
      int end,
      int cursor,
      int skip) {
    var found = new ArrayList<Reference>();
    var spans = new ArrayList<Span>();
    var parenthesized = new ArrayList<Reference>();
    var derived = new ArrayList<Function<Ctes, Virtual>>();
    named(
        tokens,
        reserved,
        start,
        end,
        skip,
        new Found(found, spans, parenthesized, derived, tableTokens, cursor));
    int item = cursor >= start ? item(tokens, reserved, start, cursor) : start - 1;
    var hidden =
        cursor > start ? aliasedGroups(tokens, reserved, start, cursor, end) : List.<int[]>of();
    // In the order they are named, as a group's own list is read ahead of its JOINs.
    var order = new ArrayList<Integer>();
    for (int k = 0; k < found.size(); k++) {
      order.add(k);
    }
    order.sort(Comparator.comparingInt(k -> spans.get(k).start()));
    var tables = new ArrayList<Reference>(found.size());
    var left = new ArrayList<Reference>();
    boolean joinOn = false;
    for (int k : order) {
      var span = spans.get(k);
      tables.add(found.get(k));
      boolean usable = !span.hidesColumns() && !inside(hidden, span);
      if (cursor >= start && usable && span.start > item && span.end <= cursor) {
        left.add(found.get(k));
      }
      joinOn |= usable
          && span.end == cursor - 1
          && word(tokens, span.end, "ON")
          && conditionalJoin(tokens, span.introducer);
    }
    return new Scan(
        List.copyOf(tables),
        List.copyOf(left),
        List.copyOf(parenthesized),
        List.copyOf(derived),
        joinOn);
  }

  // Reads the tables named after each introducer and FROM-list comma within [start, end). A
  // nested subquery is jumped over, as its tables are not this scope's; an aliased derived table
  // is kept with its columns instead of read as a name.
  private static void named(
      List<Token> tokens, Set<String> reserved, int start, int end, int skip, Found into) {
    int depth = 0; // of parentheses and brackets, from start
    boolean inFrom = false; // in a FROM list at depth 0, where a comma starts another table
    var hiding = new ArrayDeque<Boolean>(); // per open parenthesis, whether an alias hides it
    int i = start;
    while (i < end) {
      if (opensSubquery(tokens, i, end)) {
        i = skipParens(tokens, i, end);
        continue;
      }
      hide(tokens, reserved, i, end, into.caret, hiding);
      depth = Math.max(0, depth + nesting(tokens.get(i)));
      inFrom = inFrom(tokens, reserved, i, depth, inFrom);
      if (startsItem(tokens, i, depth, inFrom)
          && !skipped(tokens, i + 1, skip)
          && !tryDerived(tokens, reserved, i + 1, end, i, into.tables, into.spans, into.derived)) {
        var parsed = readTable(
            tokens, reserved, i + 1, end, i, skip, into.tables, into.spans, into.tableTokens);
        if (parsed != null) {
          source(parsed, into.derived);
        }
        readParen(tokens, reserved, i + 1, end, skip, Boolean.TRUE.equals(hiding.peek()), into);
      }
      i++;
    }
  }

  // Keeps, per open parenthesis, whether its group's alias, or that of a group around it, hides
  // what it holds from a caret outside it.
  private static void hide(
      List<Token> tokens, Set<String> reserved, int i, int end, int caret, Deque<Boolean> hiding) {
    var token = tokens.get(i);
    if (token.kind() == Kind.OPEN) {
      int close = skipParens(tokens, i, end);
      boolean hides =
          aliasAfter(tokens, reserved, close, end) >= 0 && (caret <= i || caret >= close);
      hiding.push(hides || Boolean.TRUE.equals(hiding.peek()));
    } else if (token.text().equals(")") && !hiding.isEmpty()) {
      hiding.pop();
    }
  }

  // Adds the source of its own that a FROM item's call or column alias list makes.
  private static void source(Parsed parsed, List<Function<Ctes, Virtual>> derived) {
    var ref = parsed.reference();
    if (parsed.call()) {
      // A call's columns are its list's names, the first of its result's, which it may have more
      // of: in no order.
      var names = parsed.renamed() == null ? List.<String>of() : parsed.renamed();
      var call = new Virtual(sourceName(ref), names, List.of(), true, false);
      derived.add(_ -> call);
    } else if (parsed.renamed() != null) {
      derived.add(visible -> renamed(ref, parsed.renamed(), visible));
    }
  }

  // Whether the token opens a parenthesized subquery.
  private static boolean opensSubquery(List<Token> tokens, int i, int end) {
    return tokens.get(i).kind() == Kind.OPEN && startsQuery(tokens, i + 1, end);
  }

  // Whether a FROM list goes on after the token: a FROM at depth 0 begins one, and a clause after
  // it at depth 0 ends it.
  private static boolean inFrom(
      List<Token> tokens, Set<String> reserved, int i, int depth, boolean before) {
    if (depth != 0) {
      return before;
    }
    if (isFrom(tokens, i)) {
      return true;
    }
    return before && !endsFrom(tokens, reserved, i);
  }

  // Whether the token is a FROM that names a table after it.
  private static boolean isFrom(List<Token> tokens, int i) {
    return introduces(tokens, i) && tokens.get(i).upper().equals("FROM");
  }

  // Whether the FROM item at j, past a LATERAL, begins at skip, as the subquery whose body holds
  // the caret, which is no source within itself.
  private static boolean skipped(List<Token> tokens, int j, int skip) {
    return skip >= 0 && (word(tokens, j, LATERAL) ? j + 1 : j) == skip;
  }

  // Whether a table may follow the token: it introduces one, or is a comma of a FROM list.
  private static boolean startsItem(List<Token> tokens, int i, int depth, boolean inFrom) {
    return introduces(tokens, i) || depth == 0 && inFrom && tokens.get(i).kind() == Kind.COMMA;
  }

  // Handles derived tables "FROM [LATERAL] (SELECT …) [AS] alias" in FROM/JOIN positions.
  private static boolean tryDerived(
      List<Token> tokens,
      Set<String> reserved,
      int from,
      int end,
      int introducer,
      List<Reference> found,
      List<Span> spans,
      List<Function<Ctes, Virtual>> derived) {
    int j = from;
    if (j < end && word(tokens, j, LATERAL)) {
      j++;
    }
    if (j >= end || tokens.get(j).kind() != Kind.OPEN || !startsQuery(tokens, j + 1, end)) {
      return false;
    }
    int close = skipParens(tokens, j, end);
    int innerEnd = close > j + 1 && tokens.get(close - 1).text().equals(")")
        ? close - 1
        : Math.min(close, end);
    int after = aliasAfter(tokens, reserved, close, end);
    if (after >= 0) {
      var alias = tokens.get(after - 1).identifier();
      var renamed = after < end && tokens.get(after).kind() == Kind.OPEN
          ? namesBetween(tokens, after + 1, skipParens(tokens, after, end))
          : null;
      int body = j + 1;
      derived.add(visible ->
          renamed(extractVirtual(tokens, alias, body, innerEnd, reserved, visible, true), renamed));
      found.add(new Reference(null, alias, null, true));
      spans.add(new Span(introducer, j, after, true));
    }
    return true;
  }

  // What a scan reads into: the tables with where each is named, the names of parenthesized joins
  // for alias generation alone, the derived sources, and the tokens that name tables; and the
  // caret, inside whose group that group's alias hides nothing.
  private record Found(
      List<Reference> tables,
      List<Span> spans,
      List<Reference> parenthesized,
      List<Function<Ctes, Virtual>> derived,
      Set<Integer> tableTokens,
      int caret) {}

  // Reads what a parenthesized FROM item at from names that no introducer comes before: the table
  // or derived table after its opening parentheses and after each comma of a group's own list, as
  // MySQL's (a, b). Where a group around them carries an alias, which hides them outside it, they
  // go to alias generation alone, as each group's alias does.
  private static void readParen(
      List<Token> tokens,
      Set<String> reserved,
      int from,
      int end,
      int skip,
      boolean hidden,
      Found into) {
    int j = from;
    boolean inside = hidden;
    while (j < end && tokens.get(j).kind() == Kind.OPEN && !startsQuery(tokens, j + 1, end)) {
      int close = skipParens(tokens, j, end);
      int after = aliasAfter(tokens, reserved, close, end);
      if (after >= 0) {
        into.parenthesized.add(new Reference(null, null, tokens.get(after - 1).identifier()));
        inside |= into.caret <= j || into.caret >= close;
      }
      int depth = 0;
      for (int k = j + 1; k < close && k < end; k++) {
        depth += nesting(tokens.get(k));
        if (depth == 0 && tokens.get(k).kind() == Kind.COMMA) {
          readFirst(tokens, reserved, k + 1, end, skip, inside, into);
          readParen(tokens, reserved, k + 1, end, skip, inside, into);
        }
      }
      j++;
    }
    if (j > from) {
      readFirst(tokens, reserved, j, end, skip, inside, into);
    }
  }

  // Reads the table or derived table at j of a parenthesized join, as a source unless hidden.
  private static void readFirst(
      List<Token> tokens,
      Set<String> reserved,
      int j,
      int end,
      int skip,
      boolean hidden,
      Found into) {
    if (hidden) {
      readTable(tokens, reserved, j, end, j - 1, skip, into.parenthesized, new ArrayList<>(), null);
      return;
    }
    if (skipped(tokens, j, skip)
        || tryDerived(tokens, reserved, j, end, j - 1, into.tables, into.spans, into.derived)) {
      return;
    }
    var parsed =
        readTable(tokens, reserved, j, end, j - 1, skip, into.tables, into.spans, into.tableTokens);
    if (parsed != null) {
      source(parsed, into.derived);
    }
  }

  // Reads the table reference after an introducer or FROM-list comma, but not the one at skip.
  private static Parsed readTable(
      List<Token> tokens,
      Set<String> reserved,
      int j,
      int end,
      int introducer,
      int skip,
      List<Reference> found,
      List<Span> spans,
      Set<Integer> tableTokens) {
    if (j >= end || j == skip || !tokens.get(j).name()) {
      return null;
    }
    // LATERAL comes before a subquery, which is not read here, or a call.
    boolean lateral = word(tokens, j, LATERAL);
    int at = lateral ? j + 1 : j;
    if (at >= end || !tokens.get(at).name()) {
      return null;
    }
    boolean into = word(tokens, introducer, "INTO");
    var parsed = reference(tokens, reserved, at, end, tableTokens, into);
    if (lateral && parsed != null && !parsed.call()) {
      return null;
    }
    if (parsed != null && parsed.renamed() != null && into) {
      // An INSERT's list names the columns it fills, not new names of the table's.
      var ref = parsed.reference();
      var target = new Reference(ref.schema(), ref.name(), ref.alias());
      parsed = new Parsed(target, parsed.end(), parsed.hidesColumns(), null, false);
    }
    if (parsed != null) {
      found.add(parsed.reference());
      spans.add(new Span(introducer, j, parsed.end(), parsed.hidesColumns()));
    }
    return parsed;
  }

  // Parenthesized groups closed before the cursor that carry an alias (") AS j" or ") j"), whose
  // inner tables are hidden behind that alias.
  private static List<int[]> aliasedGroups(
      List<Token> tokens, Set<String> reserved, int start, int cursor, int end) {
    var open = new ArrayDeque<Integer>();
    var hidden = new ArrayList<int[]>();
    for (int i = start; i < cursor && i < end; i++) {
      var token = tokens.get(i);
      if (token.kind() == Kind.OPEN) {
        open.push(i);
      } else if (token.text().equals(")") && !open.isEmpty()) {
        int groupStart = open.pop();
        if (aliasAfter(tokens, reserved, i + 1, end) >= 0) {
          hidden.add(new int[] {groupStart, i});
        }
      }
    }
    return hidden;
  }

  private static boolean inside(List<int[]> hidden, Span span) {
    for (var group : hidden) {
      if (group[0] < span.start && span.end <= group[1]) {
        return true;
      }
    }
    return false;
  }

  // The index after an optional [AS] alias starting at j, or -1 for none: after AS, any name the
  // server does not reserve is an alias; without AS, words that start a clause are not.
  private static int aliasAfter(List<Token> tokens, Set<String> reserved, int j, int end) {
    boolean explicit = j < end && tokens.get(j).upper().equals("AS");
    if (explicit) {
      j++;
    }
    if (j < end
        && tokens.get(j).name()
        && (tokens.get(j).kind() == Kind.QUOTED
            || !(explicit ? reserved : CLAUSES).contains(tokens.get(j).upper()))) {
      return j + 1;
    }
    return -1;
  }

  // Whether the token is a leading ONLY modifier (where the server reserves it) before a table.
  private static boolean onlyBeforeTable(List<Token> tokens, Set<String> reserved, int i) {
    return word(tokens, i, "ONLY")
        && reserved.contains("ONLY")
        && i + 1 < tokens.size()
        && tokens.get(i + 1).name()
        && !reserved.contains(tokens.get(i + 1).upper());
  }

  // The index after the balanced parenthesized group starting at from, or end if unclosed.
  private static int skipParens(List<Token> tokens, int from, int end) {
    int depth = 0;
    int j = from;
    while (j < end) {
      var token = tokens.get(j++);
      if (token.kind() == Kind.OPEN) {
        depth++;
      } else if (token.text().equals(")")) {
        depth--;
        if (depth <= 0) {
          return j;
        }
      }
    }
    return j;
  }

  // The table named at the index (skipping PostgreSQL's leading ONLY and trailing * modifiers),
  // with its alias and optional column alias list; null for a name still being written, such as
  // "public." before the caret.
  private static Parsed reference(
      List<Token> tokens,
      Set<String> reserved,
      int from,
      int end,
      Set<Integer> tableTokens,
      boolean into) {
    var names = new ArrayList<String>();
    int j = from;
    if (onlyBeforeTable(tokens, reserved, j)) {
      j++;
    }
    if (j >= end) {
      return null;
    }
    names.add(tokens.get(j++).identifier());
    while (j + 1 < end && tokens.get(j).kind() == Kind.DOT && tokens.get(j + 1).name()) {
      names.add(tokens.get(j + 1).identifier());
      j += 2;
    }
    if (j < end && tokens.get(j).kind() == Kind.DOT) {
      return null;
    }
    if (tableTokens != null) {
      tableTokens.add(j - 1);
    }
    if (j < end && tokens.get(j).text().equals("*")) {
      j++;
    }
    var name = names.getLast();
    var schema = names.size() > 1 ? names.get(names.size() - 2) : null;
    // A call, as of a function that returns a table, customers() AS c; an INSERT's list names
    // the columns it fills.
    boolean call = !into && j < end && tokens.get(j).kind() == Kind.OPEN;
    return suffix(tokens, reserved, j, end, new Reference(schema, name, null), call);
  }

  // Reads what follows a table's or a call's name at from: a call's arguments with WITH
  // ORDINALITY, an alias and its column list.
  private static Parsed suffix(
      List<Token> tokens, Set<String> reserved, int from, int end, Reference named, boolean call) {
    int j = from;
    if (call) {
      j = skipParens(tokens, j, end);
      if (j + 1 < end && word(tokens, j, "WITH") && word(tokens, j + 1, "ORDINALITY")) {
        j += 2;
      }
    }
    String alias = null;
    int afterAlias = aliasAfter(tokens, reserved, j, end);
    if (afterAlias >= 0) {
      alias = tokens.get(afterAlias - 1).identifier();
      j = afterAlias;
    }
    List<String> renamed = null;
    if (alias != null && j < end && tokens.get(j).kind() == Kind.OPEN) {
      int close = skipParens(tokens, j, end);
      renamed = itemNames(tokens, j + 1, close);
      j = close;
    }
    // A call or a column alias list names a source of its own, not a table.
    boolean own = call || renamed != null;
    var reference = new Reference(named.schema(), named.name(), alias, own);
    return new Parsed(reference, j, own, renamed, call);
  }

  // The first name of each item of a list from from to before to, without its type, as of a
  // call's column definitions: id integer, total numeric(10, 2).
  private static List<String> itemNames(List<Token> tokens, int from, int to) {
    var names = new ArrayList<String>();
    boolean first = true;
    int depth = 0;
    for (int k = from; k < to; k++) {
      var token = tokens.get(k);
      if (depth == 0 && token.kind() == Kind.COMMA) {
        first = true;
      } else if (depth == 0 && first && token.name()) {
        names.add(token.identifier());
        first = false;
      }
      depth += nesting(token);
    }
    return names;
  }

  /** Whether the code point belongs to a word as the kit's completion takes it. */
  static boolean word(int c) {
    return Character.isLetterOrDigit(c) || c == '_';
  }

  private enum Kind {
    WORD,
    QUOTED,
    DOT,
    COMMA,
    OPEN,
    OTHER
  }

  /**
   * A token of code: a word, a quoted name, or a character. {@code identifier} is what the server
   * takes a word or a quoted name for, null for a name whose closing quote is missing.
   */
  private record Token(Kind kind, String text, String identifier, int start, int end) {
    boolean name() {
      return identifier != null;
    }

    String upper() {
      return kind == Kind.WORD ? text.toUpperCase(Locale.ROOT) : "";
    }
  }

  // The statement's tokens from its pieces, by the server's lexical rules; comments and strings
  // are left out, or kept as OTHER where they stand between tokens.
  private static List<Token> tokens(String text, List<Piece> pieces, SyntaxDialect syntax) {
    var tokens = new ArrayList<Token>();
    boolean folds = syntax.foldsNamesToLowerCase();
    int k = 0;
    while (k < pieces.size()) {
      var piece = pieces.get(k);
      int next = k + 1;
      switch (piece.kind()) {
        case COMMENT -> {
          // left out
        }
        case STRING, PARAMETER ->
          tokens.add(new Token(Kind.OTHER, "", null, piece.start(), piece.end()));
        case QUOTED -> tokens.add(quoted(text, piece));
        case CODE -> {
          char c = text.charAt(piece.start());
          if (part(c)) {
            next = wordEnd(text, pieces, k);
            int end = pieces.get(next - 1).end();
            var word = text.substring(piece.start(), end);
            var name = folds ? word.toLowerCase(Locale.ROOT) : word;
            tokens.add(new Token(Kind.WORD, word, name, piece.start(), end));
          } else {
            tokens.add(new Token(kind(c), String.valueOf(c), null, piece.start(), piece.end()));
          }
        }
      }
      k = next;
    }
    return tokens;
  }

  private static Token quoted(String text, Piece piece) {
    var quoted = text.substring(piece.start(), piece.end());
    String name = null;
    if (!piece.open() && quoted.length() >= 2) {
      var quote = quoted.substring(0, 1);
      name = quoted.substring(1, quoted.length() - 1).replace(quote + quote, quote);
    }
    return new Token(Kind.QUOTED, quoted, name, piece.start(), piece.end());
  }

  // The index after the last piece of the word that begins at piece k: the characters of code
  // that follow each other without a gap.
  private static int wordEnd(String text, List<Piece> pieces, int k) {
    int last = k;
    while (last + 1 < pieces.size()
        && pieces.get(last + 1).kind() == Piece.Kind.CODE
        && pieces.get(last + 1).start() == pieces.get(last).end()
        && part(text.charAt(pieces.get(last).end()))) {
      last++;
    }
    return last + 1;
  }

  private static Kind kind(char c) {
    return switch (c) {
      case '.' -> Kind.DOT;
      case ',' -> Kind.COMMA;
      case '(' -> Kind.OPEN;
      default -> Kind.OTHER;
    };
  }

  // A character of a word or a name: letters, digits, "_", "$", and both halves of a character
  // beyond the BMP.
  private static boolean part(char c) {
    return Character.isLetterOrDigit(c) || c == '_' || c == '$' || Character.isSurrogate(c);
  }
}
