package dev.hoori.db.core.sql;

import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.sql.Statements.Piece;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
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
    return names(sql, provider, quoting(provider));
  }

  /** As {@link #names(String, Provider)}, for a session that reads strings and names so. */
  public static List<String> names(String sql, Provider provider, Quoting quoting) {
    var names = new LinkedHashSet<String>();
    for (var occ : find(sql, provider, quoting)) {
      names.add(occ.name());
    }
    return List.copyOf(names);
  }

  /**
   * The names of the parameters that may give a password, as {@link Secrets} would mask the strings
   * in their place: those that stand after the first word a password follows, as {@code :p} in
   * {@code ALTER ROLE r PASSWORD :p}.
   */
  public static Set<String> secret(String sql, Provider provider) {
    return secret(sql, provider, quoting(provider));
  }

  /** As {@link #secret(String, Provider)}, for a session that reads strings and names so. */
  public static Set<String> secret(String sql, Provider provider, Quoting quoting) {
    var found = find(sql, provider, quoting);
    if (found.isEmpty() || provider == null) {
      return Set.of();
    }
    int from = Secrets.passwordFrom(sql, provider);
    var names = new LinkedHashSet<String>();
    for (var occ : found) {
      if (occ.end() > from) { // also :password, whose name is the word itself
        names.add(occ.name());
      }
    }
    return Set.copyOf(names);
  }

  /** All parameter occurrences in {@code sql}, in ascending offset order. */
  public static List<Occurrence> find(String sql, Provider provider) {
    return find(sql, provider, quoting(provider));
  }

  private static List<Occurrence> find(String sql, Provider provider, Quoting quoting) {
    if (sql == null || sql.isEmpty()) {
      return List.of();
    }
    var pieces = provider == null
        ? Statements.pieces(sql, dev.hoori.db.core.dialect.SyntaxDialect.STANDARD)
        : Statements.pieces(sql, provider, quoting);
    if (provider != null
        && !provider.keepsDocuments()
        && provider.dialect().syntax().nativeParameters()) {
      return nativeBinds(sql, pieces);
    }
    var found = new ArrayList<Occurrence>();
    // Whether each bracket open is an array's subscript, as vals[…], not a constructor's.
    var brackets = new ArrayDeque<Boolean>();
    int n = pieces.size();
    int i = 0;
    while (i < n) {
      var piece = pieces.get(i);
      if (piece.kind() != Piece.Kind.CODE) {
        i++;
        continue;
      }
      i = switch (sql.charAt(piece.start())) {
        case ':' -> colonParameter(sql, pieces, i, found, Boolean.TRUE.equals(brackets.peek()));
        case '$' -> braceParameter(sql, pieces, i, found);
        case '[' -> {
          brackets.push(subscript(sql, pieces, i));
          yield i + 1;
        }
        case ']' -> {
          brackets.poll();
          yield i + 1;
        }
        default -> i + 1;
      };
    }
    return List.copyOf(found);
  }

  // SQLite numbers slots from 1. A repeated name reuses its slot and ?NNN can refer
  // back to it. An anonymous ? gets the next slot above the highest number used so far.
  private static List<Occurrence> nativeBinds(String sql, List<Piece> pieces) {
    var found = new ArrayList<Occurrence>();
    var slots = new Slots();
    for (int i = 0; i < pieces.size(); i++) {
      var piece = pieces.get(i);
      if (piece.kind() != Piece.Kind.CODE) continue;
      int pos = piece.start();
      if (sql.charAt(pos) == '?') {
        int end = digits(sql, pos + 1);
        found.add(new Occurrence(slots.numbered(sql, pos + 1, end), pos, end));
      } else {
        var bind = namedBind(sql, pieces, i);
        if (bind != null) {
          slots.register(bind.name());
          found.add(bind);
          i += bind.end() - pos - 1;
        }
      }
    }
    return List.copyOf(found);
  }

  private static final class Slots {
    private final Map<Integer, String> slots = new HashMap<>();
    private final Set<String> names = new HashSet<>();
    private int highest;

    void register(String name) {
      if (names.add(name)) slots.put(++highest, name);
    }

    String numbered(String sql, int start, int end) {
      int slot = highest + 1;
      if (start < end) {
        try {
          slot = Integer.parseInt(sql, start, end, 10);
        } catch (NumberFormatException _) {
          // A malformed number in a draft shouldn't break the editor.
        }
      }
      highest = Math.max(slot, highest);
      return slots.computeIfAbsent(slot, k -> "?" + k);
    }
  }

  private static int digits(String sql, int at) {
    int end = at;
    while (end < sql.length() && sql.charAt(end) >= '0' && sql.charAt(end) <= '9') end++;
    return end;
  }

  private static Occurrence namedBind(String sql, List<Piece> pieces, int i) {
    int pos = pieces.get(i).start();
    if (":@$".indexOf(sql.charAt(pos)) < 0) return null;
    if (sql.startsWith("${", pos)) {
      var result = new ArrayList<Occurrence>();
      braceParameter(sql, pieces, i, result);
      return result.isEmpty() ? null : result.getFirst();
    }
    if (pos > 0 && isIdentChar(sql.charAt(pos - 1))) return null;
    int end = pos + 1;
    while (end < sql.length() && isIdentChar(sql.charAt(end))) end++;
    if (end == pos + 1) return null;
    return new Occurrence(sql.substring(sql.charAt(pos) == ':' ? pos + 1 : pos, end), pos, end);
  }

  /**
   * Adds the {@code :name} whose colon is the piece at {@code i}, if it is one: the index of the
   * piece after it, or after the colon.
   */
  private static int colonParameter(
      String sql, List<Piece> pieces, int i, List<Occurrence> found, boolean inSubscript) {
    int pos = pieces.get(i).start();
    // Ignore PostgreSQL ::type casts, array slices as [:n] or [1 :n], and words immediately
    // before ':'.
    boolean precededByColon = pos > 0 && sql.charAt(pos - 1) == ':';
    boolean followedByColon = pos + 1 < sql.length() && sql.charAt(pos + 1) == ':';
    boolean precededByWord = pos > 0 && isIdentChar(sql.charAt(pos - 1));
    boolean slice = inSubscript && sliceBefore(sql, pieces, i);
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
    return bind(sql, provider, values, quoting(provider));
  }

  /**
   * As {@link #bind(String, Provider, Map)}, for a session that reads strings and names as {@link
   * Statements#quotingAt} tells from the statements before: whether a backslash in a plain string
   * escapes, as MariaDB's and MySQL's {@code NO_BACKSLASH_ESCAPES} and PostgreSQL's {@code
   * standard_conforming_strings} say, and whether brackets quote a name.
   */
  public static String bind(
      String sql, Provider provider, Map<String, String> values, Quoting quoting) {
    boolean escapes = quoting.escapes();
    var occurrences = find(sql, provider, quoting);
    if (occurrences.isEmpty()) {
      return sql;
    }
    var out = new StringBuilder(sql.length() + 32);
    int cursor = 0;
    for (var occ : occurrences) {
      out.append(sql, cursor, occ.start());
      out.append(literal(values.get(occ.name()), provider, escapes));
      cursor = occ.end();
    }
    out.append(sql, cursor, sql.length());
    return out.toString();
  }

  /**
   * The offset in {@code sql} of an offset in its text as {@link #bind(String, Provider, Map,
   * Quoting)} binds the values with the same {@code quoting}: one
   * within a value's literal stands for its parameter, the start of its name for a range's start
   * and its end for a range's end, as the server's place of a failure in the text sent is shown in
   * the text it was bound from.
   */
  public static int unbound(
      String sql,
      Provider provider,
      Map<String, String> values,
      Quoting quoting,
      int at,
      boolean end) {
    int shift = 0; // how much longer the bound text is than sql, before the parameter
    for (var occ : find(sql, provider, quoting)) {
      int from = occ.start() + shift;
      int to =
          from + literal(values.get(occ.name()), provider, quoting.escapes()).length();
      if (at <= from) {
        return at - shift;
      }
      if (at < to) {
        return end ? occ.end() : occ.start();
      }
      shift = to - occ.end();
    }
    return at - shift;
  }

  /** Formats a user-entered parameter value as a SQL literal. */
  public static String literal(String raw, Provider provider) {
    return literal(raw, provider, quoting(provider).escapes());
  }

  private static String literal(String raw, Provider provider, boolean escapes) {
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
    if (oneLiteral(trimmed, provider, escapes)) {
      return trimmed;
    }
    var escaped = escapes ? raw.replace("\\", "\\\\") : raw;
    return "'" + escaped.replace("'", "''") + "'";
  }

  // As the dialect reads strings and names by default.
  private static Quoting quoting(Provider provider) {
    return provider == null || provider.keepsDocuments()
        ? new Quoting(false, false)
        : provider.dialect().syntax().quoting();
  }

  /**
   * Whether what comes before a colon at {@code i} in a subscript makes it a slice's: the opening
   * bracket, or a lower bound that ends in a number, a parenthesis, a bracket, a brace, a string or
   * a quoted name, as in {@code [:n]}, {@code [1 :n]} or {@code [(a) :n]}; never a word, which may
   * be a keyword, as {@code WHEN :flag}.
   */
  private static boolean sliceBefore(String sql, List<Piece> pieces, int i) {
    int k = previous(sql, pieces, i);
    if (k < 0) {
      return false;
    }
    if (pieces.get(k).kind() != Piece.Kind.CODE) {
      return true;
    }
    char c = sql.charAt(pieces.get(k).start());
    return c == '[' || c == ')' || c == ']' || c == '}' || Character.isDigit(c);
  }

  /**
   * Whether the bracket at {@code i} opens a subscript, after the end of an expression: not that of
   * {@code ARRAY[…]}, nor one of a constructor's elements, as in {@code ARRAY[[1, 2], [3, 4]]}.
   */
  private static boolean subscript(String sql, List<Piece> pieces, int i) {
    int k = previous(sql, pieces, i);
    if (k < 0) {
      return false;
    }
    var piece = pieces.get(k);
    if (piece.kind() != Piece.Kind.CODE) {
      return piece.kind() == Piece.Kind.QUOTED;
    }
    char c = sql.charAt(piece.start());
    if (isIdentChar(c)) {
      return !afterArray(sql, piece.end());
    }
    return c == ')' || c == ']';
  }

  // The index of the last piece before i that is neither a comment nor white space, or -1.
  private static int previous(String sql, List<Piece> pieces, int i) {
    int k = i - 1;
    while (k >= 0 && blank(sql, pieces.get(k))) {
      k--;
    }
    return k;
  }

  private static boolean blank(String sql, Piece piece) {
    return piece.kind() == Piece.Kind.COMMENT
        || piece.kind() == Piece.Kind.CODE && Character.isWhitespace(sql.charAt(piece.start()));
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
  private static boolean oneLiteral(String text, Provider provider, boolean escapes) {
    if (text.length() < 2 || text.charAt(0) != '\'') {
      return false;
    }
    var pieces = provider == null
        ? Statements.pieces(text, dev.hoori.db.core.dialect.SyntaxDialect.STANDARD)
        : Statements.pieces(text, provider, escapes);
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
