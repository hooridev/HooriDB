package dev.hoori.db.core.sql;

import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.dialect.SyntaxDialect;

/** Names as they are written into SQL: quoted where the server would not take them as they are. */
public final class Names {

  private Names() {}

  /** H2 folds backtick names like bare names. Its double quotes preserve case. */
  static String unquote(String text, SyntaxDialect syntax) {
    var quote = text.substring(0, 1);
    var name = text.substring(1, text.length() - 1).replace(quote + quote, quote);
    return quote.equals("`") && syntax.backtickNames() ? syntax.foldName(name) : name;
  }

  /**
   * The name as it is written for the provider's server: as it is where the server takes it so,
   * else in the dialect's identifier quotes. Quote a reserved word, a name with anything but
   * ASCII letters, digits and {@code _} or that begins with a digit, and a name the server
   * would fold to another spelling.
   */
  public static String quoted(String name, Provider provider) {
    var syntax = provider.dialect().syntax();
    boolean plain = !name.isEmpty() && !Character.isDigit(name.charAt(0));
    for (int i = 0; plain && i < name.length(); i++) {
      char c = name.charAt(i);
      plain = c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '_' || c >= 'A' && c <= 'Z';
    }
    plain &= name.equals(syntax.foldName(name)) && !Keywords.isReserved(name, provider);
    if (plain) {
      return name;
    }
    var quote = String.valueOf(syntax.identifierQuote());
    return quote + name.replace(quote, quote + quote) + quote;
  }
}
