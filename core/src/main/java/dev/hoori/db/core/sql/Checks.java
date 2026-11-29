package dev.hoori.db.core.sql;

import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.sql.Statements.Piece;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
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

  /** Severity of a live finding. */
  public enum Level {
    ERROR,
    WARNING
  }

  /** One finding on a span of the input text. */
  public record Finding(int start, int end, Level level, String message) {}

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
   * statement, and only that one is checked against the catalog again. The caller empties it where
   * the columns or the provider change.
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
    for (var stmt : split.statements()) {
      var sql = text.substring(stmt.start(), stmt.end());
      checkEveryRow(sql, stmt.start(), provider, findings);
      // shortcut: long statements go unchecked, as each qualified column parses its statement
      // again. Upgrade to one parse per statement where long ones need the check.
      if (cachedColumns != null && !hasUnclosed && sql.length() <= COLUMNS_MAX_LENGTH) {
        var columns = known.computeIfAbsent(sql, one -> {
          var found = new ArrayList<Finding>();
          checkUnknownColumns(one, 0, provider, cachedColumns, found);
          return List.copyOf(found);
        });
        for (var f : columns) {
          findings.add(new Finding(
              f.start() + stmt.start(), f.end() + stmt.start(), f.level(), f.message()));
        }
      }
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
        into.add(new Finding(
            offset + token.start(),
            offset + token.end(),
            Level.WARNING,
            verb + " without WHERE affects every row"));
        return;
      }
    }
  }

  private static void checkUnknownColumns(
      String sql,
      int offset,
      Provider provider,
      Function<Context.Reference, List<String>> cachedColumns,
      List<Finding> into) {
    var syntax = provider.dialect().syntax();
    boolean exact = syntax.caseSensitiveNames();
    boolean folds = syntax.foldsNamesToLowerCase();
    var reading = Tokens.readings(provider).getFirst();
    var tokens = Tokens.of(sql, provider, reading);
    for (int i = 1; i + 1 < tokens.size(); i++) {
      if (!qualifiedName(tokens, i)) {
        continue;
      }
      var right = tokens.get(i + 1);
      var ref = memberOf(sql, provider, right.start(), exact);
      if (ref == null) {
        continue;
      }
      var cols = cachedColumns.apply(ref);
      if (cols == null || cols.isEmpty()) {
        continue;
      }
      var colName = unquote(right.text(), folds);
      boolean found =
          cols.stream().anyMatch(c -> exact ? c.equals(colName) : c.equalsIgnoreCase(colName));
      if (!found) {
        into.add(new Finding(
            offset + right.start(),
            offset + right.end(),
            Level.WARNING,
            "Unknown column '" + colName + "' in '" + ref.name() + "'"));
      }
    }
  }

  /** Whether the token at {@code i} is the dot of a two-part name, as {@code t.c}. */
  private static boolean qualifiedName(List<Tokens.Token> tokens, int i) {
    if (!tokens.get(i).text().equals(".") || tokens.get(i).ident()) {
      return false;
    }
    var left = tokens.get(i - 1);
    var right = tokens.get(i + 1);
    if (!left.name() || !right.name()) {
      return false;
    }
    // Skip 3-part names (schema.table.col handled on the right dot; skip left dot) and function
    // calls like pg_catalog.count().
    if (i - 2 >= 0 && tokens.get(i - 2).text().equals(".") && !tokens.get(i - 2).ident()) {
      return false;
    }
    if (i + 2 < tokens.size()) {
      var after = tokens.get(i + 2);
      return after.ident() || !after.text().equals(".") && !after.text().equals("(");
    }
    return true;
  }

  /** The table, not a CTE or derived table, whose member the name at {@code at} is, if any. */
  private static Context.Reference memberOf(String sql, Provider provider, int at, boolean exact) {
    var context = Context.at(sql, provider, at);
    if (context.asked() != Context.Asked.MEMBER || context.path().size() != 1) {
      return null;
    }
    var qual = context.path().getFirst();
    var ref = resolveReference(context, qual, exact);
    return ref == null || isVirtual(context, ref, exact) ? null : ref;
  }

  private static Context.Reference resolveReference(Context context, String qual, boolean exact) {
    for (var ref : context.tables()) {
      var target = ref.alias() != null ? ref.alias() : ref.name();
      if (exact ? target.equals(qual) : target.equalsIgnoreCase(qual)) {
        return ref;
      }
    }
    return null;
  }

  private static boolean isVirtual(Context context, Context.Reference ref, boolean exact) {
    if (ref.schema() != null) {
      return false;
    }
    for (var v : context.virtuals()) {
      if (exact ? v.name().equals(ref.name()) : v.name().equalsIgnoreCase(ref.name())) {
        return true;
      }
    }
    return false;
  }

  private static String unquote(String raw, boolean folds) {
    if (raw.length() >= 2
        && (raw.startsWith("\"") && raw.endsWith("\"")
            || raw.startsWith("`") && raw.endsWith("`"))) {
      var q = raw.substring(0, 1);
      return raw.substring(1, raw.length() - 1).replace(q + q, q);
    }
    return folds ? raw.toLowerCase(Locale.ROOT) : raw;
  }
}
