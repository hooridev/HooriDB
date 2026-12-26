package dev.hoori.db.core.sql;

import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.sql.Statements.Piece;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BiPredicate;
import java.util.function.Function;

/**
 * Live client-side checks on a SQL script, run without talking to the server: unclosed strings,
 * quoted identifiers or block comments, unmatched parentheses, {@code UPDATE}/{@code DELETE}
 * statements without a {@code WHERE} clause, and unknown qualified column names on tables whose
 * columns are already cached.
 */
public final class Checks {

  /** Maximum script length checked live so huge pasted files stay instant. */
  public static final int MAX_LENGTH = 65_536;

  // The longest statement whose qualified columns are checked against the catalog.
  private static final int COLUMNS_MAX_LENGTH = 2_048;

  // MAX_LENGTH bounds the current statements. Limit the older revisions separately.
  private static final int COLUMN_HISTORY_LIMIT = 256;

  /** Severity of a live finding. */
  public enum Level {
    ERROR,
    WARNING
  }

  /** One quick fix that replaces {@code [from, to)} with {@code text}. */
  public record Fix(String label, int from, int to, String text) {
    private Fix shifted(int offset) {
      return new Fix(label, from + offset, to + offset, text);
    }
  }

  /** One finding on a span of the input text, with optional quick fixes. */
  public record Finding(int start, int end, Level level, String message, List<Fix> fixes) {
    public Finding {
      fixes = fixes == null ? List.of() : List.copyOf(fixes);
    }

    public Finding(int start, int end, Level level, String message) {
      this(start, end, level, message, List.of());
    }

    private Finding shifted(int offset) {
      return new Finding(
          start + offset,
          end + offset,
          level,
          message,
          fixes.stream().map(fix -> fix.shifted(offset)).toList());
    }
  }

  private Checks() {}

  /**
   * Checks {@code text} under {@code provider}'s SQL rules. {@code cachedColumns} may be null, or
   * return null for any table whose columns are not yet loaded (never triggering network reads).
   */
  public static List<Finding> check(
      String text, Provider provider, Function<Context.Reference, List<String>> cachedColumns) {
    return check(text, provider, cachedColumns, new HashMap<>());
  }

  /**
   * As {@link #check(String, Provider, Function)}, with {@code known} the unknown-column findings
   * of each statement's text, from its start, that an earlier check found: typing changes one
   * statement, and only that one is checked against the catalog again. Once the map grows past the
   * history limit, the next column check keeps only the current statements. The caller empties it
   * where the columns or the provider change.
   */
  public static List<Finding> check(
      String text,
      Provider provider,
      Function<Context.Reference, List<String>> cachedColumns,
      Map<String, List<Finding>> known) {
    if (text == null || text.isEmpty() || provider == null || text.length() > MAX_LENGTH) {
      return List.of();
    }
    var findings = new ArrayList<Finding>();
    var pieces = Statements.pieces(text, provider);
    boolean hasUnclosed = checkUnclosed(text, pieces, findings);
    if (!hasUnclosed) {
      checkParens(text, pieces, findings);
    }
    var split = Statements.of(text, provider);
    boolean checkColumns = cachedColumns != null && !hasUnclosed;
    var current =
        checkColumns && known.size() > COLUMN_HISTORY_LIMIT ? new HashSet<String>() : null;
    for (var stmt : split.statements()) {
      var sql = text.substring(stmt.start(), stmt.end());
      checkEveryRow(sql, stmt.start(), provider, findings);
      // shortcut: long statements go unchecked, as each qualified column parses its statement
      // again. Upgrade to one parse per statement where long ones need the check.
      if (!checkColumns || sql.length() > COLUMNS_MAX_LENGTH) {
        continue;
      }
      if (current != null) {
        current.add(sql);
      }
      var columns = known.computeIfAbsent(sql, one -> unknownColumns(one, provider, cachedColumns));
      for (var finding : columns) {
        findings.add(finding.shifted(stmt.start()));
      }
    }
    if (current != null) {
      known.keySet().retainAll(current);
    }
    return List.copyOf(findings);
  }

  private static boolean checkUnclosed(String text, List<Piece> pieces, List<Finding> into) {
    boolean found = false;
    for (var piece : pieces) {
      // A line comment ends with the text; only a block comment can be left open.
      if (!piece.open()
          || piece.kind() == Piece.Kind.COMMENT && !text.startsWith("/*", piece.start())) {
        continue;
      }
      found = true;
      var message = switch (piece.kind()) {
        case STRING -> "Unclosed string literal";
        case QUOTED -> "Unclosed quoted identifier";
        case COMMENT -> "Unclosed block comment";
        case PARAMETER -> "Incomplete parameter";
        case CODE -> "Unclosed token";
      };
      int end = firstLineEnd(text, piece.start(), piece.end());
      into.add(new Finding(piece.start(), Math.max(piece.start() + 1, end), Level.ERROR, message));
    }
    return found;
  }

  private static int firstLineEnd(String text, int start, int maxEnd) {
    int nl = text.indexOf('\n', start);
    int end = nl >= 0 ? Math.min(nl, maxEnd) : maxEnd;
    return Math.min(end, Math.min(text.length(), start + 32));
  }

  private static void checkParens(String text, List<Piece> pieces, List<Finding> into) {
    var open = new ArrayDeque<Integer>();
    for (var piece : pieces) {
      if (piece.kind() != Piece.Kind.CODE) {
        continue;
      }
      char c = text.charAt(piece.start());
      if (c == '(') {
        open.push(piece.start());
      } else if (c == ')') {
        if (open.isEmpty()) {
          into.add(new Finding(
              piece.start(), piece.end(), Level.ERROR, "Unmatched closing parenthesis"));
        } else {
          open.pop();
        }
      }
    }
    while (!open.isEmpty()) {
      int pos = open.pop();
      into.add(new Finding(pos, pos + 1, Level.ERROR, "Unclosed parenthesis"));
    }
  }

  private static void checkEveryRow(String sql, int offset, Provider provider, List<Finding> into) {
    var every = EveryRow.of(sql, provider);
    if (every.isEmpty() || !every.get().certain()) {
      return;
    }
    var verb = every.get().verb();
    var reading = Tokens.readings(provider).getFirst();
    var tokens = Tokens.of(sql, provider, reading);
    for (var token : tokens) {
      if (token.depth() == 0 && token.is(verb)) {
        var fix = addWhereFix(tokens, sql.length(), offset);
        into.add(new Finding(
            offset + token.start(),
            offset + token.end(),
            Level.WARNING,
            verb + " without WHERE affects every row",
            List.of(fix)));
        return;
      }
    }
  }

  private static Fix addWhereFix(List<Tokens.Token> tokens, int length, int offset) {
    for (int i = 0; i < tokens.size(); i++) {
      var token = tokens.get(i);
      if (token.depth() == 0 && endsWhereSlot(token)) {
        int pos = i > 0 ? tokens.get(i - 1).end() : token.start();
        return new Fix("Add WHERE clause", offset + pos, offset + pos, " WHERE");
      }
    }
    return new Fix("Add WHERE clause", offset + length, offset + length, " WHERE ");
  }

  private static boolean endsWhereSlot(Tokens.Token token) {
    return token.is("RETURNING") || token.is("ORDER") || token.is("LIMIT");
  }

  // Cached spans are relative to the statement, even after earlier statements change length.
  private static List<Finding> unknownColumns(
      String sql, Provider provider, Function<Context.Reference, List<String>> cachedColumns) {
    var findings = new ArrayList<Finding>();
    var tokens = Tokens.of(sql, provider, Tokens.readings(provider).getFirst());
    for (int i = 1; i + 1 < tokens.size(); i++) {
      if (qualifiedName(tokens, i)) {
        checkMember(sql, provider, cachedColumns, tokens.get(i + 1), findings);
      }
    }
    return List.copyOf(findings);
  }

  private static void checkMember(
      String sql,
      Provider provider,
      Function<Context.Reference, List<String>> cachedColumns,
      Tokens.Token right,
      List<Finding> findings) {
    boolean exact = provider.dialect().syntax().caseSensitiveNames();
    var ref = memberOf(sql, provider, right.start(), exact);
    if (ref == null) {
      return;
    }
    var columns = cachedColumns.apply(ref);
    if (columns == null || columns.isEmpty()) {
      return;
    }
    var name = unquote(right.text(), provider);
    if (columns.stream().noneMatch(c -> exact ? c.equals(name) : c.equalsIgnoreCase(name))) {
      findings.add(new Finding(
          right.start(),
          right.end(),
          Level.WARNING,
          "Unknown column '" + name + "' in '" + ref.name() + "'",
          suggestColumnFixes(name, columns, provider, right.start(), right.end())));
    }
  }

  private static List<Fix> suggestColumnFixes(
      String wrong, List<String> columns, Provider provider, int from, int to) {
    int maxDist = wrong.length() <= 3 ? 1 : Math.min(3, (wrong.length() + 1) / 3);
    var lowerWrong = wrong.toLowerCase(Locale.ROOT);
    record Scored(String name, int distance) {}
    var matches = new ArrayList<Scored>();
    for (var col : columns) {
      int dist = editDistance(lowerWrong, col.toLowerCase(Locale.ROOT), maxDist);
      if (dist <= maxDist) {
        matches.add(new Scored(col, dist));
      }
    }
    matches.sort(Comparator.comparingInt(Scored::distance)
        .thenComparing(Scored::name, String.CASE_INSENSITIVE_ORDER));
    var fixes = new ArrayList<Fix>(Math.min(3, matches.size()));
    for (int i = 0; i < matches.size() && i < 3; i++) {
      var col = matches.get(i).name();
      fixes.add(new Fix("Replace with '" + col + "'", from, to, Names.quoted(col, provider)));
    }
    return List.copyOf(fixes);
  }

  /** Bounded Levenshtein distance, returning {@code limit + 1} as soon as the minimum exceeds it. */
  private static int editDistance(String a, String b, int limit) {
    int n = a.length();
    int m = b.length();
    if (Math.abs(n - m) > limit) {
      return limit + 1;
    }
    int[] prev = new int[m + 1];
    int[] curr = new int[m + 1];
    for (int j = 0; j <= m; j++) {
      prev[j] = j;
    }
    for (int i = 1; i <= n; i++) {
      curr[0] = i;
      int rowMin = curr[0];
      char ca = a.charAt(i - 1);
      for (int j = 1; j <= m; j++) {
        int cost = ca == b.charAt(j - 1) ? 0 : 1;
        curr[j] = Math.min(Math.min(prev[j] + 1, curr[j - 1] + 1), prev[j - 1] + cost);
        rowMin = Math.min(rowMin, curr[j]);
      }
      if (rowMin > limit) {
        return limit + 1;
      }
      int[] swap = prev;
      prev = curr;
      curr = swap;
    }
    return prev[m];
  }

  /**
   * Whether the token at {@code i} is the dot before the column of a name, as {@code t.c} or
   * {@code s.t.c}.
   */
  private static boolean qualifiedName(List<Tokens.Token> tokens, int i) {
    if (!dot(tokens.get(i))) {
      return false;
    }
    var left = tokens.get(i - 1);
    var right = tokens.get(i + 1);
    if (!left.name() || !right.name()) {
      return false;
    }
    // A schema's dot in s.t.c is none, nor are those of a name of four parts.
    if (i >= 3 && dot(tokens.get(i - 2))) {
      if (!tokens.get(i - 3).name() || i >= 4 && dot(tokens.get(i - 4))) {
        return false;
      }
    } else if (i >= 2 && dot(tokens.get(i - 2))) {
      return false;
    }
    // Nor that of a call like pg_catalog.count().
    if (i + 2 < tokens.size()) {
      var after = tokens.get(i + 2);
      return after.ident() || !after.text().equals(".") && !after.text().equals("(");
    }
    return true;
  }

  private static boolean dot(Tokens.Token token) {
    return token.text().equals(".") && !token.ident();
  }

  /**
   * The table, not a CTE or derived table, whose member the name at {@code at} is, if any: not a
   * table that a schema of the same name holds, as in {@code FROM orders.orders}.
   */
  private static Context.Reference memberOf(String sql, Provider provider, int at, boolean exact) {
    var context = Context.at(sql, provider, at);
    var path = context.path();
    if (context.asked() != Context.Asked.MEMBER || path.isEmpty() || path.size() > 2) {
      return null;
    }
    BiPredicate<String, String> same = (a, b) -> exact ? a.equals(b) : a.equalsIgnoreCase(b);
    var ref = path.size() == 1
        ? resolveReference(context, path.getFirst(), same)
        : schemaTable(context, path, same);
    if (ref == null || ref.derived() || context.virtual(ref, same).isPresent()) {
      return null;
    }
    var symbol = Context.symbol(sql, provider, at);
    return symbol.isPresent() && symbol.get().table() ? null : ref;
  }

  private static Context.Reference resolveReference(
      Context context, String qual, BiPredicate<String, String> same) {
    for (var ref : context.tables()) {
      if (same.test(ref.alias() != null ? ref.alias() : ref.name(), qual)) {
        return ref;
      }
    }
    return null;
  }

  // The table that a name of a schema and a table refers to: one named so without an alias.
  private static Context.Reference schemaTable(
      Context context, List<String> path, BiPredicate<String, String> same) {
    for (var ref : context.tables()) {
      if (ref.alias() == null
          && ref.schema() != null
          && same.test(ref.schema(), path.getFirst())
          && same.test(ref.name(), path.getLast())) {
        return ref;
      }
    }
    return null;
  }

  private static String unquote(String raw, Provider provider) {
    if (raw.length() >= 2
        && (raw.startsWith("\"") && raw.endsWith("\"")
            || raw.startsWith("`") && raw.endsWith("`"))) {
      return Names.unquote(raw, provider.dialect().syntax());
    }
    return provider.dialect().syntax().foldName(raw);
  }
}
