package dev.hoori.db.core.sql;

import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.sql.Statements.Piece;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.BiFunction;

/**
 * Client-side inline inlay hints for SQL scripts: column names before {@code INSERT … VALUES}
 * expressions, and parameter names for multi-argument function or routine calls.
 */
public final class Hints {

  /** Maximum script length scanned for inlay hints so large pasted files stay instant. */
  public static final int MAX_LENGTH = 32_768;

  /** Keywords that can be followed by {@code (…)} without being a function call. */
  private static final Set<String> NON_CALLS = Set.of(
      "VALUES",
      "VALUE",
      "IN",
      "NOT",
      "EXISTS",
      "ON",
      "USING",
      "OVER",
      "FILTER",
      "WITHIN",
      "CHECK",
      "UNIQUE",
      "PRIMARY",
      "FOREIGN",
      "REFERENCES",
      "KEY",
      "INDEX",
      "TABLE",
      "VIEW",
      "AS",
      "FROM",
      "JOIN",
      "WHERE",
      "HAVING",
      "AND",
      "OR",
      "WHEN",
      "THEN",
      "ELSE",
      "CASE",
      "SELECT",
      "WITH",
      "UNION",
      "EXCEPT",
      "INTERSECT",
      "GROUP",
      "ORDER",
      "PARTITION",
      "RETURNING",
      "SET",
      "INTO",
      "CAST",
      "EXTRACT");

  /** Words right before a name + {@code (} that declare or reference a table rather than call it. */
  private static final Set<String> DECLARATIONS = Set.of(
      "FUNCTION",
      "PROCEDURE",
      "TABLE",
      "VIEW",
      "TYPE",
      "DOMAIN",
      "INDEX",
      "TRIGGER",
      "INTO",
      "FROM",
      "JOIN",
      "UPDATE");

  /** One inline hint anchored before character {@code at} in the script. */
  public record Hint(int at, String label) {}

  private enum Kind {
    WORD,
    QUOTED,
    STRING,
    OPEN,
    CLOSE,
    COMMA,
    DOT,
    OTHER
  }

  private record Tok(Kind kind, String text, String name, int start, int end) {
    boolean isWord(String upper) {
      return kind == Kind.WORD && text.equalsIgnoreCase(upper);
    }

    boolean isName() {
      return name != null;
    }
  }

  private record Arg(int firstIndex, int lastIndex) {}

  private Hints() {}

  /**
   * Computes inlay hints for {@code text} under {@code provider}'s SQL rules. {@code
   * routineParameters} may be null, or return parameter names for a user-defined routine given its
   * name and argument count (never triggering network reads); built-in functions from {@link
   * Functions} are resolved as fallback.
   */
  public static List<Hint> of(
      String text, Provider provider, BiFunction<String, Integer, List<String>> routineParameters) {
    if (text == null || text.isEmpty() || provider == null || text.length() > MAX_LENGTH) {
      return List.of();
    }
    var hints = new ArrayList<Hint>();
    var split = Statements.of(text, provider);
    for (var stmt : split.statements()) {
      var sql = text.substring(stmt.start(), stmt.end());
      var tokens = tokenize(sql, provider);
      collectInsertHints(tokens, stmt.start(), hints);
      collectCallHints(tokens, stmt.start(), provider, routineParameters, hints);
    }
    hints.sort(Comparator.comparingInt(Hint::at));
    return List.copyOf(hints);
  }

  private static void collectInsertHints(List<Tok> tokens, int offset, List<Hint> into) {
    int insert = findTopLevelInsert(tokens);
    if (insert < 0) {
      return;
    }
    int i = insert + 1;
    if (i < tokens.size() && tokens.get(i).isWord("INTO")) {
      i++;
    }
    i = skipTableName(tokens, i);
    if (i >= tokens.size() || tokens.get(i).kind() != Kind.OPEN) {
      return;
    }
    int colClose = matchingClose(tokens, i);
    if (colClose < 0) {
      return;
    }
    var columns = extractColumnList(tokens, i + 1, colClose);
    int v = colClose + 1;
    if (columns.size() >= 2 && isValuesWord(tokens, v)) {
      collectValuesTuples(tokens, v + 1, columns, offset, into);
    }
  }

  private static int findTopLevelInsert(List<Tok> tokens) {
    int depth = 0;
    for (int i = 0; i < tokens.size(); i++) {
      var tok = tokens.get(i);
      if (depth == 0 && tok.isWord("INSERT")) {
        return i;
      }
      if (tok.kind() == Kind.OPEN) {
        depth++;
      } else if (tok.kind() == Kind.CLOSE) {
        depth = Math.max(0, depth - 1);
      }
    }
    return -1;
  }

  private static boolean isValuesWord(List<Tok> tokens, int i) {
    return i < tokens.size() && (tokens.get(i).isWord("VALUES") || tokens.get(i).isWord("VALUE"));
  }

  private static int skipTableName(List<Tok> tokens, int i) {
    int n = tokens.size();
    if (i >= n || !tokens.get(i).isName()) {
      return n;
    }
    i++;
    while (i + 1 < n && tokens.get(i).kind() == Kind.DOT && tokens.get(i + 1).isName()) {
      i += 2;
    }
    return i;
  }

  private static List<String> extractColumnList(List<Tok> tokens, int from, int to) {
    var cols = new ArrayList<String>();
    var args = splitArgs(tokens, from, to);
    for (var arg : args) {
      if (arg.firstIndex() != arg.lastIndex() || !tokens.get(arg.firstIndex()).isName()) {
        return List.of();
      }
      cols.add(tokens.get(arg.firstIndex()).name());
    }
    return cols;
  }

  private static void collectValuesTuples(
      List<Tok> tokens, int from, List<String> columns, int offset, List<Hint> into) {
    int n = tokens.size();
    int i = from;
    while (i < n && tokens.get(i).kind() == Kind.OPEN) {
      int close = matchingClose(tokens, i);
      if (close < 0) {
        return;
      }
      addTupleHints(tokens, i + 1, close, columns, offset, into);
      i = close + 1;
      if (i < n && tokens.get(i).kind() == Kind.COMMA) {
        i++;
      } else {
        return;
      }
    }
  }

  private static void addTupleHints(
      List<Tok> tokens, int from, int to, List<String> labels, int offset, List<Hint> into) {
    var args = splitArgs(tokens, from, to);
    int count = Math.min(labels.size(), args.size());
    for (int k = 0; k < count; k++) {
      var label = labels.get(k);
      var arg = args.get(k);
      if (!label.isEmpty() && !sameIdentifier(tokens, arg, label)) {
        into.add(new Hint(offset + tokens.get(arg.firstIndex()).start(), label + ":"));
      }
    }
  }

  private static void collectCallHints(
      List<Tok> tokens,
      int offset,
      Provider provider,
      BiFunction<String, Integer, List<String>> routineParameters,
      List<Hint> into) {
    int n = tokens.size();
    for (int i = 0; i + 1 < n; i++) {
      collectCallHintAt(tokens, i, offset, provider, routineParameters, into);
    }
  }

  private static void collectCallHintAt(
      List<Tok> tokens,
      int i,
      int offset,
      Provider provider,
      BiFunction<String, Integer, List<String>> routineParameters,
      List<Hint> into) {
    var tok = tokens.get(i);
    if (!isCallName(tokens, i, tok)) {
      return;
    }
    int close = matchingClose(tokens, i + 1);
    if (close < 0) {
      return;
    }
    var args = splitArgs(tokens, i + 2, close);
    if (args.size() < 2) {
      return;
    }
    var params = resolveParameters(provider, tok.name(), args.size(), routineParameters);
    if (params.size() >= 2) {
      addTupleHints(tokens, i + 2, close, params, offset, into);
    }
  }

  private static boolean isCallName(List<Tok> tokens, int i, Tok tok) {
    if (!tok.isName() || tokens.get(i + 1).kind() != Kind.OPEN) {
      return false;
    }
    if (tok.kind() == Kind.WORD && NON_CALLS.contains(tok.text().toUpperCase(Locale.ROOT))) {
      return false;
    }
    int head = i;
    while (head >= 2
        && tokens.get(head - 1).kind() == Kind.DOT
        && tokens.get(head - 2).isName()) {
      head -= 2;
    }
    if (head > 0 && tokens.get(head - 1).kind() == Kind.WORD) {
      var prev = tokens.get(head - 1).text().toUpperCase(Locale.ROOT);
      if (DECLARATIONS.contains(prev)) {
        return false;
      }
    }
    return true;
  }

  private static List<String> resolveParameters(
      Provider provider,
      String name,
      int argCount,
      BiFunction<String, Integer, List<String>> routineParameters) {
    if (routineParameters != null) {
      var found = routineParameters.apply(name, argCount);
      if (found != null && !found.isEmpty()) {
        return found;
      }
    }
    return Functions.parameterNames(provider, name);
  }

  private static boolean sameIdentifier(List<Tok> tokens, Arg arg, String label) {
    var last = tokens.get(arg.lastIndex());
    if (!last.isName() || !last.name().equalsIgnoreCase(label)) {
      return false;
    }
    if (arg.firstIndex() == arg.lastIndex()) {
      return true;
    }
    return arg.lastIndex() - arg.firstIndex() == 2
        && tokens.get(arg.firstIndex()).isName()
        && tokens.get(arg.firstIndex() + 1).kind() == Kind.DOT;
  }

  private static int matchingClose(List<Tok> tokens, int openIndex) {
    int depth = 0;
    for (int i = openIndex; i < tokens.size(); i++) {
      var kind = tokens.get(i).kind();
      if (kind == Kind.OPEN) {
        depth++;
      } else if (kind == Kind.CLOSE) {
        depth--;
        if (depth == 0) {
          return i;
        }
      }
    }
    return -1;
  }

  private static List<Arg> splitArgs(List<Tok> tokens, int from, int to) {
    var args = new ArrayList<Arg>();
    int start = from;
    int depth = 0;
    for (int i = from; i < to; i++) {
      var kind = tokens.get(i).kind();
      if (kind == Kind.OPEN) {
        depth++;
      } else if (kind == Kind.CLOSE) {
        depth = Math.max(0, depth - 1);
      } else if (depth == 0 && kind == Kind.COMMA) {
        if (i > start) {
          args.add(new Arg(start, i - 1));
        }
        start = i + 1;
      }
    }
    if (to > start) {
      args.add(new Arg(start, to - 1));
    }
    return args;
  }

  private static List<Tok> tokenize(String sql, Provider provider) {
    var pieces = Statements.pieces(sql, provider);
    var tokens = new ArrayList<Tok>();
    int k = 0;
    while (k < pieces.size()) {
      var piece = pieces.get(k);
      int next = k + 1;
      switch (piece.kind()) {
        case COMMENT -> {
          // ignored
        }
        case STRING, PARAMETER ->
          tokens.add(new Tok(
              piece.kind() == Piece.Kind.STRING ? Kind.STRING : Kind.OTHER,
              sql.substring(piece.start(), piece.end()),
              null,
              piece.start(),
              piece.end()));
        case QUOTED -> {
          var raw = sql.substring(piece.start(), piece.end());
          var unquoted = unquote(raw, piece.open());
          tokens.add(new Tok(Kind.QUOTED, raw, unquoted, piece.start(), piece.end()));
        }
        case CODE -> next = readCode(sql, pieces, k, tokens);
      }
      k = next;
    }
    return tokens;
  }

  private static int readCode(String sql, List<Piece> pieces, int k, List<Tok> tokens) {
    var piece = pieces.get(k);
    char c = sql.charAt(piece.start());
    if (isWordChar(c)) {
      int last = k;
      while (last + 1 < pieces.size()
          && pieces.get(last + 1).kind() == Piece.Kind.CODE
          && pieces.get(last + 1).start() == pieces.get(last).end()
          && isWordChar(sql.charAt(pieces.get(last + 1).start()))) {
        last++;
      }
      int end = pieces.get(last).end();
      var word = sql.substring(piece.start(), end);
      var name = Character.isDigit(c) ? null : word;
      tokens.add(new Tok(Kind.WORD, word, name, piece.start(), end));
      return last + 1;
    }
    var kind = switch (c) {
      case '(' -> Kind.OPEN;
      case ')' -> Kind.CLOSE;
      case ',' -> Kind.COMMA;
      case '.' -> Kind.DOT;
      default -> Kind.OTHER;
    };
    tokens.add(new Tok(kind, String.valueOf(c), null, piece.start(), piece.end()));
    return k + 1;
  }

  private static boolean isWordChar(char c) {
    return Character.isLetterOrDigit(c) || c == '_' || c == '$';
  }

  private static String unquote(String raw, boolean open) {
    if (open || raw.length() < 2) {
      return null;
    }
    var q = raw.substring(0, 1);
    return raw.substring(1, raw.length() - 1).replace(q + q, q);
  }
}
