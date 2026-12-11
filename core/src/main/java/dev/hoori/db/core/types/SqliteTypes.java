package dev.hoori.db.core.types;

import dev.hoori.db.core.catalog.Catalog;
import dev.hoori.db.core.catalog.CatalogException;
import dev.hoori.db.core.catalog.Container;
import dev.hoori.db.core.data.SqliteRows;
import dev.hoori.db.core.definition.Sql;
import dev.hoori.db.core.query.QueryException;
import java.util.List;
import java.util.Optional;

/** Declarations from the file's declared column types. */
public final class SqliteTypes extends TypesDialect {
  @Override
  public List<TableType> read(Sql sql, Container container, Optional<String> table)
      throws QueryException {
    try {
      var found = Catalog.tables(sql.connection(), sql.provider(), container).stream()
          .filter(t -> table.isEmpty() || table.get().equals(t.name()))
          .toList();
      if (table.isPresent() && found.isEmpty())
        throw QueryException.of(QueryException.Failure.NOT_FOUND, table.get());
      var columns = Catalog.columns(sql.connection(), sql.provider(), container, found);
      return found.stream()
          .map(t -> new TableType(
              t,
              "",
              columns.get(t.name()).stream()
                  .map(c -> new TableType.Field(c, type(c.type()), ""))
                  .toList()))
          .toList();
    } catch (CatalogException e) {
      throw QueryException.of(QueryException.Failure.OTHER, e.getMessage());
    }
  }

  @Override
  public ValueType type(String type) {
    if (type.isEmpty() || type.equalsIgnoreCase("ANY")) return new ValueType.Unknown(type);
    return switch (SqliteRows.kind(type)) {
      case INTEGER -> ValueType.Basic.BIG_INTEGER;
      case DECIMAL -> ValueType.Basic.FLOAT;
      case BINARY -> ValueType.Basic.BINARY;
      default -> ValueType.Basic.TEXT;
    };
  }
}
