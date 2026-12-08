package dev.hoori.db.core.execution;

import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.log.Journal;
import dev.hoori.db.core.log.Outcome;
import dev.hoori.db.core.log.Purpose;
import dev.hoori.db.core.query.Query;
import dev.hoori.db.core.query.QueryException;
import dev.hoori.db.core.sql.Quoting;
import java.sql.Connection;

/** How a connection's session reads strings and names, as it is set now. */
public final class SessionQuoting {

  private SessionQuoting() {}

  /**
   * Read by the dialect's {@link dev.hoori.db.core.dialect.SyntaxDialect#quotingQuery query}, as
   * MariaDB's and MySQL's {@code @@SESSION.sql_mode}, which starts no transaction; the dialect's
   * default where it has none, without a round trip.
   *
   * @throws QueryException as {@link Query} reports it, such as for a lost connection
   */
  public static Quoting of(Connection connection, Provider provider) throws QueryException {
    var syntax = provider.dialect().syntax();
    var query = syntax.quotingQuery();
    if (query.isEmpty()) {
      return syntax.quoting();
    }
    var sql = query.get();
    return Journal.sql(
        provider,
        Purpose.SESSION,
        sql,
        _ -> Outcome.DONE,
        () -> Query.run(connection, provider, sql, statement -> {
          try (var rows = statement.executeQuery()) {
            var setting = rows.next() ? rows.getString(1) : null;
            return setting == null ? syntax.quoting() : syntax.quotingOf(setting);
          }
        }));
  }
}
