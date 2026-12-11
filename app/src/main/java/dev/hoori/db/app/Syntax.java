package dev.hoori.db.app;

import com.rethinkj.ui.Highlighter;
import com.rethinkj.ui.kit.Theme;
import com.rethinkj.ui.sql.Sql;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.sql.Quoting;

/** The syntax colors of a provider's statements: its SQL, or the shell's of a server of documents. */
final class Syntax {

  private Syntax() {}

  static Highlighter of(Provider provider) {
    return of(provider, null);
  }

  /**
   * As {@link #of(Provider)}, laid out for a session that reads strings and names as the quoting
   * says, or as the dialect does by default where it is null.
   */
  static Highlighter of(Provider provider, Quoting quoting) {
    return switch (provider) {
      case POSTGRESQL -> new SqlSyntax(Sql.of(Sql.Dialect.POSTGRES), provider, quoting);
      case MARIADB, MYSQL -> new SqlSyntax(Sql.of(Sql.Dialect.MYSQL), provider, quoting);
      case SQLITE ->
        new SqlSyntax(
            new StandardSyntax(Theme.CURRENT.get().code(), provider.dialect().syntax()),
            provider,
            quoting);
      case MONGODB -> ShellSyntax.of();
    };
  }

  /** The dialect-neutral syntax colors of a language, before a target connection is chosen. */
  static Highlighter of(Language language) {
    return switch (language) {
      case Language.Sql _ -> StandardSyntax.of();
      case Language.Shell _ -> ShellSyntax.of();
    };
  }
}
