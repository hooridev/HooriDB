package dev.hoori.db.core.definition;

import dev.hoori.db.core.catalog.Catalog;
import dev.hoori.db.core.catalog.CatalogException;
import dev.hoori.db.core.catalog.Column;
import dev.hoori.db.core.catalog.ForeignKey;
import dev.hoori.db.core.catalog.Index;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.log.Purpose;
import dev.hoori.db.core.query.QueryException;
import java.sql.Connection;
import java.util.List;
import java.util.Objects;

/** The columns as read for an edit, with what the provider needs to retain when changing them. */
public record TableDefinition(
    Provider provider,
    Table table,
    List<Field> fields,
    String stamp,
    List<Index> indexes,
    List<ForeignKey> foreignKeys) {

  public TableDefinition {
    if (table.kind() != Table.Kind.TABLE || provider.keepsDocuments()) {
      throw new IllegalArgumentException("Only SQL tables have editable columns.");
    }
    fields = List.copyOf(fields);
    indexes = List.copyOf(indexes);
    foreignKeys = List.copyOf(foreignKeys);
    if (fields.stream().anyMatch(f -> !f.column().table().equals(table))) {
      throw new IllegalArgumentException("A column belongs to another table.");
    }
  }

  /**
   * The default in SQL, empty for none. A fixed definition, e.g. a computed column, can still be
   * renamed. Where a change must restate a column, keep its collation and trailing attributes.
   */
  public record Field(
      Column column, String defaultSql, boolean fixed, String collation, String extra) {
    public Field(Column column, boolean fixed) {
      this(column, Objects.requireNonNullElse(column.defaultValue(), ""), fixed, "", "");
    }
  }

  /** Reads the table afresh, including columns not yet expanded in the browser. */
  public static TableDefinition read(Connection connection, Provider provider, Table table)
      throws QueryException {
    if (table.kind() != Table.Kind.TABLE || provider.keepsDocuments()) {
      throw new IllegalArgumentException("Only SQL tables have editable columns.");
    }
    try {
      var columns = Catalog.columns(connection, provider, table);
      var structure = provider
          .dialect()
          .tables()
          .read(new Sql(connection, provider, Purpose.DEFINITION), table, columns);
      var indexes = Catalog.indexes(connection, provider, table);
      var keys = Catalog.outgoingKeys(connection, provider, table.container(), List.of(table));
      return new TableDefinition(
          provider, table, structure.fields(), structure.stamp(), indexes, keys.get(table.name()));
    } catch (CatalogException e) {
      var failure = switch (e.failure()) {
        case WRONG_DATABASE -> QueryException.Failure.OTHER;
        default -> QueryException.Failure.valueOf(e.failure().name());
      };
      throw QueryException.of(failure, e.getMessage());
    }
  }
}
