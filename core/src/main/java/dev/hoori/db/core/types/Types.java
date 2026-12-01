package dev.hoori.db.core.types;

import dev.hoori.db.core.catalog.Container;
import dev.hoori.db.core.catalog.Database;
import dev.hoori.db.core.catalog.Schema;
import dev.hoori.db.core.connection.Capability;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.connection.ServerVersion;
import dev.hoori.db.core.definition.Sql;
import dev.hoori.db.core.log.Purpose;
import dev.hoori.db.core.query.QueryException;
import java.sql.Connection;
import java.util.List;
import java.util.Optional;

/**
 * Reads the tables and views of a schema, or of a database where the provider has no schemas, with
 * their columns' types, as the provider's {@link TypesDialect} tells them, for a {@link Generator}
 * to declare. What it sends is recorded as a read of the catalog. Each call blocks, and an
 * interrupt ends it as {@link dev.hoori.db.core.query.Query} says.
 */
public final class Types {

  private Types() {}

  /**
   * The tables and views of the container, by name, or the one of them named.
   *
   * @throws IllegalArgumentException where the provider keeps documents, or the container is a
   *     database where the provider has schemas, or a schema where it has none
   * @throws QueryException {@link QueryException.Failure#NOT_FOUND} where the one named is not
   *     there
   */
  public static List<TableType> read(
      Connection connection, Provider provider, Container container, Optional<String> table)
      throws QueryException {
    if (provider.keepsDocuments()) {
      throw new IllegalArgumentException(provider.displayName() + " has no fixed columns");
    }
    boolean schemas = provider.supports(Capability.SCHEMAS, ServerVersion.UNKNOWN);
    if (schemas != container instanceof Schema) {
      throw new IllegalArgumentException(provider.displayName() + " holds no tables in a "
          + (container instanceof Database ? "database" : "schema"));
    }
    var sql = new Sql(connection, provider, Purpose.CATALOG);
    return provider.dialect().types().read(sql, container, table);
  }
}
