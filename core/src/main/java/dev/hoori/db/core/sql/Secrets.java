package dev.hoori.db.core.sql;

import dev.hoori.db.core.connection.Provider;
import java.util.Set;

/**
 * A statement's text with the passwords it carries masked, before it goes where a statement's
 * text is kept, as the statement log. Which keywords a password follows is the dialect's {@link
 * dev.hoori.db.core.dialect.SyntaxDialect#passwordWords}: after the first of them, as in {@code
 * CREATE ROLE r PASSWORD 'secret'} or {@code ALTER USER u IDENTIFIED BY 'secret'}, every string is
 * masked, also one that is not the password, such as a user's name in {@code SET PASSWORD FOR
 * 'u'@'h' = '…'}; and so is every string that names a password itself, as a connection string's
 * {@code password=…} does, or a URI's user and password, as {@code postgresql://u:secret@h}.
 *
 * <p>A string is masked wherever the server could read one: by each way of reading backslashes, and
 * within comments, which MariaDB and MySQL may run.
 */
public final class Secrets {

  /** What a masked string becomes. */
  public static final String MASK = "'***'";

  private Secrets() {}

  /** The text with its passwords masked; the text itself where it carries none. */
  public static String masked(String sql, Provider provider) {
    if (provider.keepsDocuments()) {
      return sql;
    }
    var words = provider.dialect().syntax().passwordWords();
    if (!givesUriPassword(sql) && (words.isEmpty() || !mentions(sql, words))) {
      return sql;
    }
    var hidden = new boolean[sql.length()];
    boolean any = false;
    for (var reading : Tokens.readings(provider)) {
      int after = after(sql, provider, reading, words);
      any |= hideNumbers(sql, provider, reading, words, after, hidden);
      for (var piece : Statements.pieces(sql, provider, reading.escapes())) {
        var text = sql.substring(piece.start(), piece.end());
        if (piece.kind() == Statements.Piece.Kind.STRING
            && (piece.start() >= after || namesPassword(text, words) || givesUriPassword(text))) {
          any |= hide(hidden, piece.start(), piece.end());
        } else if (piece.kind() == Statements.Piece.Kind.COMMENT) {
          // A comment that gives a password itself, as a URI in one the server runs, is hidden
          // whole; another from the first word a password follows.
          int from = givesUriPassword(text) || namesPassword(text, words)
              ? piece.start()
              : Math.max(after, piece.start());
          if (piece.end() > from) {
            any |= hideQuoted(sql, hidden, from, piece.end(), reading.escapes());
          }
        }
      }
    }
    return any ? replaced(sql, hidden) : sql;
  }

  /**
   * Where the first word that a password follows starts, by any way of reading the text, as
   * {@link #masked} goes by it; {@link Integer#MAX_VALUE} where there is none.
   */
  static int passwordFrom(String sql, Provider provider) {
    if (provider.keepsDocuments()) {
      return Integer.MAX_VALUE;
    }
    var words = provider.dialect().syntax().passwordWords();
    if (words.isEmpty() || !mentions(sql, words)) {
      return Integer.MAX_VALUE;
    }
    int from = Integer.MAX_VALUE;
    for (var reading : Tokens.readings(provider)) {
      from = Math.min(from, after(sql, provider, reading, words));
    }
    return from;
  }

  // A number where a password stands, unquoted after PASSWORD, BY or =, as a server may refuse it
  // and a log would keep it.
  private static boolean hideNumbers(
      String sql,
      Provider provider,
      Tokens.Reading reading,
      Set<String> words,
      int after,
      boolean[] hidden) {
    boolean any = false;
    Tokens.Token before = null;
    for (var token : Tokens.of(sql, provider, reading)) {
      if (before != null
          && token.start() > after
          && number(token)
          && takesPassword(before, words)) {
        any |= hide(hidden, token.start(), token.end());
      }
      before = token;
    }
    return any;
  }

  private static boolean takesPassword(Tokens.Token token, Set<String> words) {
    return words.stream().anyMatch(token::is) || token.is("BY") || token.text().equals("=");
  }

  private static boolean number(Tokens.Token token) {
    return !token.ident() && Character.isDigit(token.text().charAt(0));
  }

  // Where the first word a password follows starts, as the text is read so.
  private static int after(
      String sql, Provider provider, Tokens.Reading reading, Set<String> words) {
    for (var token : Tokens.of(sql, provider, reading)) {
      if (words.stream().anyMatch(token::is) || namesOption(sql, token, words)) {
        return token.start();
      }
    }
    return Integer.MAX_VALUE;
  }

  // Whether a word is in the text, in any case, wherever it stands.
  private static boolean mentions(String text, Set<String> words) {
    for (var word : words) {
      for (int i = 0; i + word.length() <= text.length(); i++) {
        if (text.regionMatches(true, i, word, 0, word.length())) {
          return true;
        }
      }
    }
    return false;
  }

  // Whether the token is a quoted name of a password that a string follows, as an option of a
  // user mapping is in OPTIONS ("password" '…'); a column of that name is not.
  private static boolean namesOption(String sql, Tokens.Token token, Set<String> words) {
    if (!token.ident() || token.text().length() < 3) {
      return false;
    }
    var name = token.text().substring(1, token.text().length() - 1);
    if (words.stream().noneMatch(name::equalsIgnoreCase)) {
      return false;
    }
    int i = token.end();
    while (i < sql.length() && Character.isWhitespace(sql.charAt(i))) {
      i++;
    }
    if (i < sql.length() - 1 && (sql.charAt(i) == 'E' || sql.charAt(i) == 'e')) {
      i++;
    }
    // A string, or a parameter that gives one: OPTIONS ("password" :p).
    return i < sql.length() && "'$:".indexOf(sql.charAt(i)) >= 0;
  }

  // Whether a string names a password and gives it, as password=secret in a connection string.
  private static boolean namesPassword(String text, Set<String> words) {
    for (var word : words) {
      for (int i = 0; i + word.length() <= text.length(); i++) {
        if (text.regionMatches(true, i, word, 0, word.length())) {
          int j = i + word.length();
          while (j < text.length() && Character.isWhitespace(text.charAt(j))) {
            j++;
          }
          if (j < text.length() && (text.charAt(j) == '=' || text.charAt(j) == ':')) {
            return true;
          }
        }
      }
    }
    return false;
  }

  // Whether the text holds a URI with a user and a password before its host, as
  // scheme://user:secret@host does; in one pass over the text, however long it is.
  private static boolean givesUriPassword(String text) {
    for (int at = text.indexOf("://"); at >= 0; at = text.indexOf("://", at + 3)) {
      if (at == 0 || !scheme(text.charAt(at - 1))) {
        continue;
      }
      boolean colon = false;
      for (int i = at + 3; i < text.length(); i++) {
        char c = text.charAt(i);
        if (c == '@') {
          if (colon) {
            return true;
          }
          break;
        } else if (c == ':') {
          colon = true;
        } else if (Character.isWhitespace(c) || "/?#'\"".indexOf(c) >= 0) {
          break;
        }
      }
    }
    return false;
  }

  private static boolean scheme(char c) {
    return (c < 128 && Character.isLetterOrDigit(c)) || c == '+' || c == '.' || c == '-';
  }

  private static boolean hide(boolean[] hidden, int from, int to) {
    for (int i = from; i < to; i++) {
      hidden[i] = true;
    }
    return to > from;
  }

  // The quoted runs between the offsets, as a comment that the server may run holds them, each up
  // to its closing quote or the end, with a backslash escaping where it does.
  private static boolean hideQuoted(
      String sql, boolean[] hidden, int from, int to, boolean escapes) {
    boolean any = false;
    for (int i = from; i < to; i++) {
      char quote = sql.charAt(i);
      if (quote != '\'' && quote != '"') {
        continue;
      }
      int end = i + 1;
      while (end < to) {
        char c = sql.charAt(end);
        if (escapes && c == '\\' && end + 1 < to) {
          end += 2;
        } else if (c == quote && end + 1 < to && sql.charAt(end + 1) == quote) {
          end += 2;
        } else if (c == quote) {
          end++;
          break;
        } else {
          end++;
        }
      }
      any |= hide(hidden, i, end);
      i = end - 1;
    }
    return any;
  }

  // The text with each run of hidden characters replaced by the mask.
  private static String replaced(String sql, boolean[] hidden) {
    var out = new StringBuilder(sql.length());
    for (int i = 0; i < sql.length(); i++) {
      if (!hidden[i]) {
        out.append(sql.charAt(i));
      } else if (i == 0 || !hidden[i - 1]) {
        out.append(MASK);
      }
    }
    return out.toString();
  }
}
