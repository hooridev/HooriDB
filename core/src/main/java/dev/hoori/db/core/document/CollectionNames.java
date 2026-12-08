package dev.hoori.db.core.document;

import java.util.List;

/**
 * The collection that a statement of the shell names, found from its {@link Lexer} tokens of
 * code, without comments: {@code db.orders}, {@code db.system.users} up to its method, or {@code
 * db.getCollection('orders')}.
 */
public final class CollectionNames {

  // A collection that tokens name, and the index of the token after the name.
  private record Named(String name, int next) {}

  private CollectionNames() {}

  /** Whether the code ends in a collection's name and a dot, as {@code db.orders.}. */
  public static boolean endsWithDot(String text, List<Lexer.Token> code) {
    for (int k = 0; k < code.size(); k++) {
      var named = collection(text, code, k);
      if (named != null && named.next() == code.size() - 1) {
        return true;
      }
    }
    return false;
  }

  /** The first collection that the code names, or null. */
  public static String first(String text, List<Lexer.Token> code) {
    for (int k = 0; k < code.size(); k++) {
      var named = collection(text, code, k);
      if (named != null) {
        return named.name();
      }
    }
    return null;
  }

  /**
   * The collection that the code names at the offset in the text, as the {@code orders} of {@code
   * db.orders} or the {@code getCollection('orders')} of {@code db.getCollection('orders')}; null
   * for none, as for the method of db that {@code db.stats()} calls.
   */
  public static String at(String text, List<Lexer.Token> code, int offset) {
    for (int k = 0; k < code.size() && code.get(k).start() <= offset; k++) {
      var named = collection(text, code, k);
      if (named != null
          && !is(text, code, named.next(), "(")
          && code.get(k + 2).start() <= offset
          && offset < code.get(named.next() - 1).end()) {
        return named.name();
      }
    }
    return null;
  }

  // The collection that the code from the token at k names, or null for none.
  private static Named collection(String text, List<Lexer.Token> code, int k) {
    if (!is(text, code, k, "db") || !is(text, code, k + 1, ".") || k + 2 >= code.size()) {
      return null;
    }
    var name = code.get(k + 2);
    if (name.kind() != Lexer.Kind.NAME) {
      return null;
    }
    if (is(text, code, k + 2, "getCollection")
        && is(text, code, k + 3, "(")
        && k + 5 < code.size()
        && code.get(k + 4).kind() == Lexer.Kind.STRING
        && !code.get(k + 4).open()) {
      var quoted = code.get(k + 4);
      int close = is(text, code, k + 5, ",") ? k + 6 : k + 5; // a comma may end its arguments
      if (is(text, code, close, ")")
          && name(text.substring(quoted.start(), quoted.end())) instanceof String named) {
        return new Named(named, close + 1);
      }
    }
    // shortcut: a name with dots is the collection's up to a name called after it.
    var dotted = new StringBuilder(text.substring(name.start(), name.end()));
    int j = k + 3;
    while (is(text, code, j, ".")
        && j + 1 < code.size()
        && code.get(j + 1).kind() == Lexer.Kind.NAME
        && !is(text, code, j + 2, "(")) {
      var part = code.get(j + 1);
      dotted.append('.').append(text, part.start(), part.end());
      j += 2;
    }
    return new Named(dotted.toString(), j);
  }

  // The string a closed string token holds, its escapes read, or null where it reads as none.
  private static Object name(String quoted) {
    try {
      return Shell.parse(quoted);
    } catch (SyntaxException _) {
      return null;
    }
  }

  // Whether the token at k is there and is the text.
  private static boolean is(String text, List<Lexer.Token> code, int k, String what) {
    if (k < 0 || k >= code.size()) {
      return false;
    }
    var token = code.get(k);
    return token.end() - token.start() == what.length() && text.startsWith(what, token.start());
  }
}
