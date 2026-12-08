package dev.hoori.db.core.sql;

import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.sql.Statements.Piece;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Named query parameters in SQL statements ({@code :name} and {@code ${name}}), ignored inside
 * strings, quoted identifiers, comments and PostgreSQL {@code ::type} casts.
 */
public final class Parameters {

  private static final Pattern NUMBER =
      Pattern.compile("^[+-]?(?:\\d+(?:\\.\\d+)?|\\.\\d+)(?:[eE][+-]?\\d+)?$");

  /** One parameter occurrence in a SQL text. */
  public record Occurrence(String name, int start, int end) {}

  private Parameters() {}

  /** Unique parameter names in order of first appearance. */
  public static List<String> names(String sql, Provider provider) {
    var names = new LinkedHashSet<String>();
    for (var occ : find(sql, provider)) {
      names.add(occ.name());
    }
    return List.copyOf(names);
  }

  /** All parameter occurrences in {@code sql}, in ascending offset order. */
  public static List<Occurrence> find(String sql, Provider provider) {
    if (sql == null || sql.isEmpty()) {
      return List.of();
    }
    var pieces = provider == null
        ? Statements.pieces(sql, dev.hoori.db.core.dialect.SyntaxDialect.STANDARD)
        : Statements.pieces(sql, provider);
    var found = new ArrayList<Occurrence>();
    int n = pieces.size();
    int i = 0;
    while (i < n) {
      var piece = pieces.get(i);
      if (piece.kind() != Piece.Kind.CODE) {
        i++;
        continue;
      }
      i = switch (sql.charAt(piece.start())) {
        case ':' -> colonParameter(sql, pieces, i, found);
        case '$' -> braceParameter(sql, pieces, i, found);
        default -> i + 1;
      };
    }
    return List.copyOf(found);
  }

  /**
   * Adds the {@code :name} whose colon is the piece at {@code i}, if it is one: the index of the
   * piece after it, or after the colon.
   */
  private static int colonParameter(String sql, List<Piece> pieces, int i, List<Occurrence> found) {
    int pos = pieces.get(i).start();
    // Ignore PostgreSQL ::type casts, array slices as [:n] or [1 :n], and words immediately
    // before ':'.
    boolean precededByColon = pos > 0 && sql.charAt(pos - 1) == ':';
    boolean followedByColon = pos + 1 < sql.length() && sql.charAt(pos + 1) == ':';
    boolean precededByWord = pos > 0 && isIdentChar(sql.charAt(pos - 1));
    int back = pos;
    while (back > 0 && Character.isWhitespace(sql.charAt(back - 1))) {
      back--;
    }
    boolean slice = back > 0
        && (sql.charAt(back - 1) == '[' && !afterArray(sql, back - 1)
            || endsOperand(sql.charAt(back - 1)) && inSubscript(sql, pieces, i));
    if (!precededByColon && !followedByColon && !precededByWord && !slice) {
      int end = readIdent(sql, pieces, i + 1);
      if (end > i + 1) {
        int endOffset = pieces.get(end - 1).end();
        found.add(new Occurrence(sql.substring(pos + 1, endOffset), pos, endOffset));
        return end;
      }
    }
    return i + 1;
  }

  /**
   * Adds the {@code ${name}} whose dollar is the piece at {@code i}, if it is one: the index of the
   * piece after it, or after the dollar.
   */
  private static int braceParameter(String sql, List<Piece> pieces, int i, List<Occurrence> found) {
    int n = pieces.size();
    int pos = pieces.get(i).start();
    if (!(i + 2 < n
        && pieces.get(i + 1).kind() == Piece.Kind.CODE
        && pieces.get(i + 1).start() == pos + 1
        && sql.charAt(pos + 1) == '{')) {
      return i + 1;
    }
    int nameEnd = readIdent(sql, pieces, i + 2);
    if (nameEnd > i + 2
        && nameEnd < n
        && pieces.get(nameEnd).kind() == Piece.Kind.CODE
        && pieces.get(nameEnd).start() == pieces.get(nameEnd - 1).end()
        && sql.charAt(pieces.get(nameEnd).start()) == '}') {
      int closeEnd = pieces.get(nameEnd).end();
      var name = sql.substring(pos + 2, closeEnd - 1);
      found.add(new Occurrence(name, pos, closeEnd));
      return nameEnd + 1;
    }
    return i + 1;
  }

  /**
   * Substitutes every parameter in {@code sql} using {@code values}: {@code NULL}, {@code true},
   * {@code false} and numbers are emitted unquoted (signed ones in parentheses), one single-quoted
   * string literal is kept as-is, and all other inputs are quoted as SQL string literals for {@code
   * provider}.
   */
  public static String bind(String sql, Provider provider, Map<String, String> values) {
    var occurrences = find(sql, provider);
    if (occurrences.isEmpty()) {
      return sql;
    }
    var out = new StringBuilder(sql.length() + 32);
    int cursor = 0;
    for (var occ : occurrences) {
      out.append(sql, cursor, occ.start());
      out.append(literal(values.get(occ.name()), provider));
      cursor = occ.end();
    }
    out.append(sql, cursor, sql.length());
    return out.toString();
  }

  /** Formats a user-entered parameter value as a SQL literal. */
  public static String literal(String raw, Provider provider) {
    if (raw == null) {
      return "NULL";
    }
    var trimmed = raw.trim();
    if (trimmed.isEmpty() || trimmed.equalsIgnoreCase("null")) {
      return "NULL";
    }
    if (trimmed.equalsIgnoreCase("true") || trimmed.equalsIgnoreCase("false")) {
      return trimmed.toUpperCase(Locale.ROOT);
    }
    if (NUMBER.matcher(trimmed).matches()) {
      // A sign after an operator would make "100-:n" with -3 a comment: "100--3".
      return trimmed.charAt(0) == '-' || trimmed.charAt(0) == '+' ? "(" + trimmed + ")" : trimmed;
    }
    if (oneLiteral(trimmed, provider)) {
      return trimmed;
    }
    boolean escapeBackslash = provider != null && provider.dialect().syntax().backslashEscapes();
    var escaped = escapeBackslash ? raw.replace("\\", "\\\\") : raw;
    return "'" + escaped.replace("'", "''") + "'";
  }

  /** Whether the character ends an operand, as a slice's lower bound does: {@code 1}, {@code lo}. */
  private static boolean endsOperand(char c) {
    return isIdentChar(c) || c == ')' || c == ']' || c == '\'' || c == '"';
  }

  /**
   * Whether the piece at {@code i} stands within the brackets of an array subscript, as in {@code
   * vals[1 :upper]}, not those of an {@code ARRAY[…]} constructor, in its statement.
   */
  private static boolean inSubscript(String sql, List<Piece> pieces, int i) {
    int depth = 0;
    for (int k = i - 1; k >= 0; k--) {
      var piece = pieces.get(k);
      char c = piece.kind() == Piece.Kind.CODE ? sql.charAt(piece.start()) : ' ';
      if (c == ';') {
        return false;
      }
      if (c == '[' && depth == 0) {
        return !afterArray(sql, piece.start());
      }
      depth += switch (c) {
        case ']' -> 1;
        case '[' -> -1;
        default -> 0;
      };
    }
    return false;
  }

  /** Whether the {@code [} at {@code bracket} opens an {@code ARRAY[…]} constructor. */
  private static boolean afterArray(String sql, int bracket) {
    int end = bracket;
    while (end > 0 && Character.isWhitespace(sql.charAt(end - 1))) {
      end--;
    }
    int start = end;
    while (start > 0 && isIdentChar(sql.charAt(start - 1))) {
      start--;
    }
    return sql.substring(start, end).equalsIgnoreCase("ARRAY");
  }

  /** Whether {@code text} is a single string literal, as {@code 'it''s'}, and nothing more. */
  private static boolean oneLiteral(String text, Provider provider) {
    if (text.length() < 2 || text.charAt(0) != '\'') {
      return false;
    }
    var pieces = provider == null
        ? Statements.pieces(text, dev.hoori.db.core.dialect.SyntaxDialect.STANDARD)
        : Statements.pieces(text, provider);
    return pieces.size() == 1
        && pieces.getFirst().kind() == Piece.Kind.STRING
        && !pieces.getFirst().open();
  }

  private static int readIdent(String sql, List<Piece> pieces, int startIndex) {
    int n = pieces.size();
    if (startIndex >= n) {
      return startIndex;
    }
    var first = pieces.get(startIndex);
    if (first.kind() != Piece.Kind.CODE) {
      return startIndex;
    }
    int pos = first.start();
    if (pos == 0 || first.start() != pieces.get(startIndex - 1).end()) {
      return startIndex;
    }
    char c = sql.charAt(pos);
    if (!Character.isLetter(c) && c != '_') {
      return startIndex;
    }
    int k = startIndex + 1;
    while (k < n) {
      var p = pieces.get(k);
      if (p.kind() != Piece.Kind.CODE || p.start() != pieces.get(k - 1).end()) {
        break;
      }
      if (!isIdentChar(sql.charAt(p.start()))) {
        break;
      }
      k++;
    }
    return k;
  }

  private static boolean isIdentChar(char c) {
    return Character.isLetterOrDigit(c) || c == '_';
  }
}
