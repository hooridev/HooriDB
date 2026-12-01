package dev.hoori.db.core.sync;

import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.log.Journal;
import dev.hoori.db.core.log.Outcome;
import dev.hoori.db.core.log.Purpose;
import dev.hoori.db.core.query.Query;
import dev.hoori.db.core.query.QueryException;
import java.sql.Connection;
import java.util.HashSet;
import java.util.Set;

/**
 * The columns of a table whose values the server makes itself, by their names: those it computes
 * from the row's other values, as {@code GENERATED ALWAYS AS (…)} columns, which take no value at
 * all, and the identities it always generates, as PostgreSQL's {@code GENERATED ALWAYS AS
 * IDENTITY}, which a new row gives a value only as its {@code INSERT} overrides them, and an update
 * none.
 *
 * @param computed the names of the columns it computes
 * @param identities the names of the identity columns it always generates
 */
public record Generated(Set<String> computed, Set<String> identities) {

  /** A table whose columns all take the values given. */
  public static final Generated NONE = new Generated(Set.of(), Set.of());

  public Generated {
    computed = Set.copyOf(computed);
    identities = Set.copyOf(identities);
  }

  /** Whether the server makes the values of the column itself, in either way. */
  public boolean of(String column) {
    return computed.contains(column) || identities.contains(column);
  }

  /**
   * Reads them from the catalog, as the dialect's {@link
   * dev.hoori.db.core.dialect.TransferDialect#generated} and {@link
   * dev.hoori.db.core.dialect.TransferDialect#identities} ask for them.
   */
  public static Generated of(Connection connection, Provider provider, Table table)
      throws QueryException {
    var dialect = provider.dialect().transfer();
    var computed = names(connection, provider, table, dialect.generated());
    var identities = dialect.identities().isPresent()
        ? names(connection, provider, table, dialect.identities().get())
        : Set.<String>of();
    return new Generated(computed, identities);
  }

  private static Set<String> names(
      Connection connection, Provider provider, Table table, String sql) throws QueryException {
    return Journal.sql(
        provider,
        Purpose.CATALOG,
        sql,
        names -> Outcome.rows(names.size()),
        () -> Query.run(connection, provider, sql, statement -> {
          statement.setString(1, table.container().name());
          statement.setString(2, table.name());
          var names = new HashSet<String>();
          try (var rows = statement.executeQuery()) {
            while (rows.next()) {
              names.add(rows.getString(1));
            }
          }
          return names;
        }));
  }
}
