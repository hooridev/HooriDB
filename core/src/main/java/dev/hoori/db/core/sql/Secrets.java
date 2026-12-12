package dev.hoori.db.core.sql;

import dev.hoori.db.core.connection.Provider;
import java.util.BitSet;
import java.util.List;
import java.util.Set;
import java.util.function.IntPredicate;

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
    var hidden = new BitSet();
    for (var reading : Tokens.readings(provider)) {
      var pieces = Statements.pieces(sql, provider, reading.quoting());
      var tokens = Tokens.of(sql, provider, reading, pieces);
      int from = passwordStart(sql, tokens, words);
      hideNumbers(tokens, words, from, hidden);
      hideStrings(sql, pieces, words, from, reading.escapes(), hidden);
    }
    return hidden.isEmpty() ? sql : replaced(sql, hidden);
  }

  private static void hideStrings(
      String sql,
      List<Statements.Piece> pieces,
      Set<String> words,
      int from,
      boolean escapes,
      BitSet hidden) {
    for (var piece : pieces) {
      switch (piece.kind()) {
        case STRING -> {
          if (piece.start() >= from || containsPassword(sql, piece, words)) {
            hidden.set(piece.start(), piece.end());
          }
        }
        case COMMENT -> {
          // MySQL and MariaDB can execute a comment. Mask quoted values from the first
          // password keyword, or throughout the comment if it contains its own assignment.
          int start =
              containsPassword(sql, piece, words) ? piece.start() : Math.max(from, piece.start());
          hideQuoted(sql, hidden, start, piece.end(), escapes);
        }
        default -> {
          // Unquoted numbers are handled separately using their preceding token.
        }
      }
    }
  }

  private static boolean containsPassword(String sql, Statements.Piece piece, Set<String> words) {
    var text = sql.substring(piece.start(), piece.end());
    return givesUriPassword(text) || containsWord(text, words, end -> assignmentAt(text, end));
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
      from = Math.min(from, passwordStart(sql, Tokens.of(sql, provider, reading), words));
    }
    return from;
  }

  // A number where a password stands, unquoted after PASSWORD, BY or =, as a server may refuse it
  // and a log would keep it.
  private static void hideNumbers(
      List<Tokens.Token> tokens, Set<String> words, int from, BitSet hidden) {
    for (int i = 1; i < tokens.size(); i++) {
      var token = tokens.get(i);
      if (token.start() > from && number(token) && takesPassword(tokens.get(i - 1), words)) {
        hidden.set(token.start(), token.end());
      }
    }
  }

  private static boolean takesPassword(Tokens.Token token, Set<String> words) {
    return words.stream().anyMatch(token::is) || token.is("BY") || token.text().equals("=");
  }

  private static boolean number(Tokens.Token token) {
    return !token.ident() && Character.isDigit(token.text().charAt(0));
  }

  // Where the first word a password follows starts, as the text is read so.
  private static int passwordStart(String sql, List<Tokens.Token> tokens, Set<String> words) {
    for (var token : tokens) {
      if (words.stream().anyMatch(token::is) || namesOption(sql, token, words)) {
        return token.start();
      }
    }
    return Integer.MAX_VALUE;
  }

  // Whether a word is in the text, in any case, wherever it stands.
  private static boolean mentions(String text, Set<String> words) {
    return containsWord(text, words, _ -> true);
  }

  private static boolean containsWord(String text, Set<String> words, IntPredicate followedBy) {
    for (var word : words) {
      for (int i = 0; i + word.length() <= text.length(); i++) {
        if (text.regionMatches(true, i, word, 0, word.length())
            && followedBy.test(i + word.length())) {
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
    int i = skipSpace(sql, token.end());
    if (i < sql.length() - 1 && (sql.charAt(i) == 'E' || sql.charAt(i) == 'e')) {
      i++;
    }
    // A string, or a parameter that gives one: OPTIONS ("password" :p).
    return i < sql.length() && "'$:".indexOf(sql.charAt(i)) >= 0;
  }

  private static int skipSpace(String text, int at) {
    while (at < text.length() && Character.isWhitespace(text.charAt(at))) {
      at++;
    }
    return at;
  }

  private static boolean assignmentAt(String text, int end) {
    int at = skipSpace(text, end);
    return at < text.length() && (text.charAt(at) == '=' || text.charAt(at) == ':');
  }

  // Whether the text holds a URI with a user and a password before its host, as
  // scheme://user:secret@host does; in one pass over the text, however long it is.
  private static boolean givesUriPassword(String text) {
    for (int at = text.indexOf("://"); at >= 0; at = text.indexOf("://", at + 3)) {
      if (at > 0 && scheme(text.charAt(at - 1)) && hasUserInfo(text, at + 3)) {
        return true;
      }
    }
    return false;
  }

  private static boolean hasUserInfo(String text, int from) {
    boolean colon = false;
    for (int i = from; i < text.length(); i++) {
      char c = text.charAt(i);
      if (c == '@') {
        return colon;
      }
      if (Character.isWhitespace(c) || "/?#'\"".indexOf(c) >= 0) {
        return false;
      }
      colon |= c == ':';
    }
    return false;
  }

  private static boolean scheme(char c) {
    return (c < 128 && Character.isLetterOrDigit(c)) || c == '+' || c == '.' || c == '-';
  }

  // Mask quoted runs in a comment without reading past its end.
  private static void hideQuoted(String sql, BitSet hidden, int from, int to, boolean escapes) {
    int at = from;
    while (at < to) {
      char quote = sql.charAt(at);
      if (quote == '\'' || quote == '"') {
        int close = Quoting.closingQuote(sql, at + 1, to, quote, escapes);
        int next = close == to ? to : close + 1;
        hidden.set(at, next);
        at = next;
      } else {
        at++;
      }
    }
  }

  // Several readings can overlap. Emit exactly one mask for each contiguous range.
  private static String replaced(String sql, BitSet hidden) {
    var out = new StringBuilder(sql.length());
    int at = 0;
    for (int start = hidden.nextSetBit(0); start >= 0; start = hidden.nextSetBit(at)) {
      out.append(sql, at, start).append(MASK);
      at = hidden.nextClearBit(start);
    }
    return out.append(sql, at, sql.length()).toString();
  }
}
