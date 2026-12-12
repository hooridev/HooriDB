package dev.hoori.db.core.sql;

import dev.hoori.db.core.connection.Provider;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Whether a SQL clause typed by the user, such as a {@code WHERE} or {@code ORDER BY} clause, stays
 * in its place when embedded in a statement: by every way the server may read its text, as {@link
 * EveryRow} and {@link ReadWrite} read it, it holds at most one statement without a semicolon,
 * leaves no string, quoted name or block comment open, has balanced parentheses, and on a read-only
 * connection holds nothing that {@link ReadWrite} refuses.
 */
public final class Clauses {

  // The words after an ORDER BY item's expression: its direction, and on PostgreSQL its NULLS
  // FIRST or LAST and its USING operator.
  private static final Set<String> DIRECTIONS = Set.of("ASC", "DESC", "NULLS", "USING");

  // What may stand before a number that the servers still read as a position: parentheses, and on
  // MariaDB and MySQL a unary plus; a minus makes no order either way.
  private static final Set<String> BEFORE = Set.of("(", "+", "-");

  // A whole number as the servers write one, PostgreSQL since 16 also in hex, octal and binary and
  // with underscores, which on MariaDB and MySQL are a string or a name.
  private static final Pattern INTEGER = Pattern.compile("\\d[\\d_]*|0[xXoObB][0-9a-fA-F_]+");

  private Clauses() {}

  /** Why a clause is refused before anything is sent. */
  public enum Problem {
    /** More than one statement, or a semicolon outside strings, quoted names and comments. */
    MULTIPLE,
    /**
     * A string, quoted identifier or block comment is not closed before the end of the clause, or
     * an executable comment, which the server may read in part, is in it.
     */
    UNCLOSED,
    /** A closing parenthesis without an opening one, or an opening one never closed. */
    PARENTHESES,
    /** On a read-only connection, what {@link ReadWrite} refuses. */
    READ_ONLY,
    /**
     * Of an {@code ORDER BY} clause, a number as an item, which a server takes for a position in
     * the select list of the statement around the clause, not among the table's columns.
     */
    POSITION,
    /** Of an {@code ORDER BY} clause, a locking clause after it, as {@code FOR UPDATE}. */
    LOCKING
  }

  /**
   * The first problem that refuses the clause for the provider, or empty where it is safe to embed;
   * a blank clause has none.
   */
  public static Optional<Problem> problem(String clause, Provider provider, boolean readOnly) {
    if (clause == null || clause.isBlank()) {
      return Optional.empty();
    }
    if (Statements.split(clause, provider).size() > 1) {
      return Optional.of(Problem.MULTIPLE);
    }
    for (var reading : Tokens.readings(provider)) {
      var problem = unclosed(clause, provider, reading)
          ? Problem.UNCLOSED
          : outside(Tokens.of(clause, provider, reading));
      if (problem != null) {
        return Optional.of(problem);
      }
    }
    // Prefixed with SELECT so that a clause starting with the word SHOW is checked all the same.
    if (readOnly && ReadWrite.in("SELECT " + clause, provider)) {
      return Optional.of(Problem.READ_ONLY);
    }
    return Optional.empty();
  }

  // A column type or default must not introduce another column, constraint or ALTER action.
  private static final Set<String> COLUMN_OPTIONS = Set.of(
      ",",
      "PRIMARY",
      "UNIQUE",
      "REFERENCES",
      "CHECK",
      "CONSTRAINT",
      "DEFAULT",
      "NOT",
      "GENERATED",
      "AUTO_INCREMENT",
      "COMMENT",
      "COLLATE",
      "AFTER",
      "FIRST",
      "ON");

  /** One type or default expression, with no trailing comment hiding the next clause. */
  public static boolean columnFragment(String text, Provider provider) {
    if (text.isBlank()
        || text.indexOf('\0') >= 0
        || problem(text, provider, false).isPresent()) {
      return false;
    }
    for (var reading : Tokens.readings(provider)) {
      if (Statements.pieces(text, provider, reading.quoting()).stream()
              .anyMatch(p -> p.kind() == Statements.Piece.Kind.COMMENT)
          || Tokens.of(text, provider, reading).stream()
              .anyMatch(t -> t.depth() == 0
                  && !t.ident()
                  && COLUMN_OPTIONS.contains(Tokens.keyword(t.text())))) {
        return false;
      }
    }
    return true;
  }

  /**
   * As {@link #problem}, of the expressions of an {@code ORDER BY} clause, which also may not hold
   * an item that is a number, read by any reading of the text, nor a locking clause.
   */
  public static Optional<Problem> orderProblem(String clause, Provider provider, boolean readOnly) {
    var problem = problem(clause, provider, readOnly);
    if (problem.isPresent() || clause == null || clause.isBlank()) {
      return problem;
    }
    for (var reading : Tokens.readings(provider)) {
      var found = order(withStrings(clause, provider, reading));
      if (found != null) {
        return Optional.of(found);
      }
    }
    return Optional.empty();
  }

  // The tokens of the code, with each string among them as a token of its own, which is no word.
  private static List<Tokens.Token> withStrings(
      String clause, Provider provider, Tokens.Reading reading) {
    var tokens = new ArrayList<>(Tokens.of(clause, provider, reading));
    for (var piece : Statements.pieces(clause, provider, reading.quoting())) {
      if (piece.kind() == Statements.Piece.Kind.STRING) {
        tokens.add(new Tokens.Token(
            clause.substring(piece.start(), piece.end()), piece.start(), piece.end(), 0, true));
      }
    }
    tokens.sort(Comparator.comparingInt(Tokens.Token::start));
    return tokens;
  }

  // A number alone as an item of the order, or a FOR that begins a locking clause after it; null
  // where neither.
  private static Problem order(List<Tokens.Token> tokens) {
    var item = new ArrayList<Tokens.Token>(); // the tokens of the item's expression
    var directed = false; // past its expression
    var brackets = 0; // of an array, whose commas part no items
    for (var token : tokens) {
      brackets += bracket(token);
      var top = token.depth() == 0 && brackets == 0;
      if (top && token.is(",")) {
        if (position(item)) {
          return Problem.POSITION;
        }
        item.clear();
        directed = false;
      } else if (top && token.is("FOR")) {
        return Problem.LOCKING;
      } else if (top && DIRECTIONS.stream().anyMatch(token::is)) {
        directed = true;
      } else if (!directed) {
        item.add(token);
      }
    }
    return position(item) ? Problem.POSITION : null;
  }

  private static int bracket(Tokens.Token token) {
    if (token.is("[")) {
      return 1;
    }
    return token.is("]") ? -1 : 0;
  }

  // Whether the expression is a whole number, in parentheses or after a sign, which the servers
  // take for a position.
  private static boolean position(List<Tokens.Token> expression) {
    int at = 0;
    while (at < expression.size() && BEFORE.contains(expression.get(at).text())) {
      at++;
    }
    return at < expression.size()
        && INTEGER.matcher(expression.get(at).text()).matches()
        && expression.subList(at + 1, expression.size()).stream().allMatch(t -> t.is(")"));
  }

  // A semicolon, or parentheses that do not balance, among the tokens; null where neither.
  private static Problem outside(List<Tokens.Token> tokens) {
    int depth = 0;
    for (var token : tokens) {
      if (token.is(";")) {
        return Problem.MULTIPLE;
      } else if (token.is("(")) {
        depth++;
      } else if (token.is(")")) {
        depth--;
      }
      if (depth < 0) {
        return Problem.PARENTHESES;
      }
    }
    return depth == 0 ? null : Problem.PARENTHESES;
  }

  // Whether the clause leaves a string, quoted name or block comment open, or holds an executable
  // comment, whose code the server may run in part, by its version.
  private static boolean unclosed(String sql, Provider provider, Tokens.Reading reading) {
    for (var piece : Statements.pieces(sql, provider, reading.quoting())) {
      var comment = piece.kind() == Statements.Piece.Kind.COMMENT;
      // A line comment is open at the end of the text, and ends at the line break after it.
      if (piece.open() && (!comment || sql.startsWith("/*", piece.start()))
          || comment && ReadWrite.executable(sql, piece, provider)) {
        return true;
      }
    }
    return false;
  }
}
