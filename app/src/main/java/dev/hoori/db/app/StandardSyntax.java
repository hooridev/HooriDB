package dev.hoori.db.app;

import com.rethinkj.ui.Highlighter;
import com.rethinkj.ui.Spans;
import com.rethinkj.ui.kit.Theme;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.dialect.SyntaxDialect;
import dev.hoori.db.core.sql.Functions;
import dev.hoori.db.core.sql.Quoting;
import dev.hoori.db.core.sql.Statements;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/** Line-oriented SQL highlighting using the same lexical rules as the statement splitter. */
record StandardSyntax(Theme.Code colors, SyntaxDialect syntax, Set<String> functions)
    implements Highlighter {

  StandardSyntax(Theme.Code colors, SyntaxDialect syntax) {
    this(colors, syntax, Set.of());
  }

  StandardSyntax(Theme.Code colors, Provider provider) {
    this(
        colors,
        provider.dialect().syntax(),
        Functions.of(provider).stream()
            .map(f -> f.name().toUpperCase(Locale.ROOT))
            .collect(Collectors.toUnmodifiableSet()));
  }

  StandardSyntax(Theme.Code colors) {
    this(colors, SyntaxDialect.STANDARD);
  }

  private static final String OPERATORS = "+-*/%<>=!~^&|#@:;,.()[]{}";
  private static final String BRACKETS = "()[]{}";

  /** The quote still open at the line end. A block comment carries its depth instead. */
  private enum Open {
    STRING(1),
    BLOB(2),
    QUOTED(1),
    BACKTICK(1),
    BRACKET(1),
    DOLLAR(2);

    final int opening; // the length of what opens it

    Open(int opening) {
      this.opening = opening;
    }
  }

  /** The colors of the theme in use; called in a view. */
  static StandardSyntax of() {
    return new StandardSyntax(Theme.CURRENT.get().code());
  }

  @Override
  public Object line(String line, Object state, Spans out) {
    int i = 0;
    while (i < line.length()) {
      var token = state == null ? opens(line, i) : state;
      switch (token) {
        case null -> i = code(line, i, out);
        case Integer depth -> {
          var block = comment(line, i, depth);
          out.color(i, block.end(), colors.comment());
          if (block.depth() > 0) return block.depth();
          i = block.end();
        }
        case Open open -> {
          int end = quoted(line, i, state != null, open, out);
          if (end < 0) return open;
          i = end;
        }
        default -> throw new IllegalArgumentException("Invalid highlighting state");
      }
      state = null;
    }
    return state;
  }

  private int quoted(String line, int start, boolean continued, Open open, Spans out) {
    int end = close(line, continued ? start : start + open.opening, open);
    color(out, start, end < 0 ? line.length() : end, open);
    return end;
  }

  private record Block(int end, int depth) {}

  private Block comment(String line, int i, int depth) {
    if (depth == 0) {
      depth++;
      i += 2;
    }
    while (i < line.length() && depth > 0) {
      if (line.startsWith("*/", i)) {
        depth--;
        i += 2;
      } else if (syntax.nestedComments() && line.startsWith("/*", i)) {
        depth++;
        i += 2;
      } else i++;
    }
    return new Block(i, depth);
  }

  // What starts at the offset and may go on over lines; null for anything else.
  private Object opens(String line, int at) {
    if (line.startsWith("/*", at)) return 0;
    char c = line.charAt(at);
    if (c == '\'') {
      return Open.STRING;
    } else if (c == '"') {
      return Open.QUOTED;
    }
    if (syntax.hexLiterals() && (c == 'x' || c == 'X') && line.startsWith("'", at + 1))
      return Open.BLOB;
    if (c == '[' && syntax.extraIdentifierQuotes()) return Open.BRACKET;
    if (c == '`' && syntax.backtickNames()) return Open.BACKTICK;
    if (c == '$' && syntax.dollarQuotedStrings() && line.startsWith("$$", at)) return Open.DOLLAR;
    return null;
  }

  // A quoted identifier keeps the text's color.
  private void color(Spans out, int from, int to, Open open) {
    switch (open) {
      case STRING, BLOB, DOLLAR -> out.color(from, to, colors.string());
      case QUOTED, BACKTICK, BRACKET -> {
        // the text's color
      }
    }
  }

  // The token of code at the offset colored; the offset after it.
  private int code(String line, int at, Spans out) {
    int n = line.length();
    char c = line.charAt(at);
    char next = at + 1 < n ? line.charAt(at + 1) : 0;
    if (c == '-' && next == '-' || c == '/' && next == '/' && syntax.slashComments()) {
      out.color(at, n, colors.comment());
      return n;
    }
    int end = numericEnd(line, at, c, next);
    if (end > at) {
      out.color(at, end, colors.number());
      return end;
    }
    if (Character.isLetter(c) || c == '_') {
      return word(line, at, out);
    }
    if (OPERATORS.indexOf(c) >= 0) {
      out.color(at, at + 1, colors.operator());
      if (BRACKETS.indexOf(c) >= 0) {
        out.bracket(at);
      }
    }
    return at + 1;
  }

  private int word(String line, int at, Spans out) {
    int n = line.length();
    int end = at + 1;
    while (end < n
        && (Character.isLetterOrDigit(line.charAt(end))
            || line.charAt(end) == '_'
            || syntax.dollarQuotedStrings() && line.charAt(end) == '$')) {
      end++;
    }
    var word = line.substring(at, end).toUpperCase(Locale.ROOT);
    if (syntax.offeredWords().contains(word)
        || end < n && line.charAt(end) == '(' && functions.contains(word)) {
      out.color(at, end, colors.keyword());
    }
    return end;
  }

  /** The end of what is open, after its closing quote, or -1 for none here. */
  private static int close(String line, int from, Open open) {
    if (open == Open.DOLLAR) {
      int end = line.indexOf("$$", from);
      return end < 0 ? -1 : end + 2;
    }
    char quote = switch (open) {
      case STRING, BLOB -> '\'';
      case BACKTICK -> '`';
      case BRACKET -> ']';
      default -> '"';
    };
    // SQLite closes a bracketed name at the first ], even with another ] right after it.
    int end = open == Open.BRACKET
        ? line.indexOf(quote, from)
        : Quoting.closingQuote(line, from, line.length(), quote, false);
    return end < 0 || end == line.length() ? -1 : end + 1;
  }

  private int numericEnd(String line, int at, char c, char next) {
    var parameter = Statements.parameter(line, at, syntax);
    if (parameter != null) {
      return parameter.end();
    }
    if (syntax.hexLiterals() && c == '0' && (next == 'x' || next == 'X')) {
      int end = at + 2;
      while (end < line.length()
          && (Character.digit(line.charAt(end), 16) >= 0 || line.charAt(end) == '_')) {
        end++;
      }
      return end;
    }
    return Character.isDigit(c) || c == '.' && Character.isDigit(next) ? number(line, at) : at;
  }

  /** The end of a number at {@code at}: digits, a fraction and an exponent. */
  private static int number(String line, int at) {
    int n = line.length();
    int i = digits(line, at);
    if (i < n && line.charAt(i) == '.') {
      i = digits(line, i + 1);
    }
    if (i < n && (line.charAt(i) == 'e' || line.charAt(i) == 'E')) {
      int e = i + 1 < n && (line.charAt(i + 1) == '+' || line.charAt(i + 1) == '-') ? i + 2 : i + 1;
      if (e < n && Character.isDigit(line.charAt(e))) {
        i = digits(line, e);
      }
    }
    return i;
  }

  private static int digits(String line, int at) {
    int i = at;
    while (i < line.length() && Character.isDigit(line.charAt(i))) {
      i++;
    }
    return i;
  }

  @Override
  public boolean marksBrackets() {
    return true;
  }

  @Override
  public String lineComment() {
    return "--";
  }
}
