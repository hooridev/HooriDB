package dev.hoori.db.core.nullability;

import dev.hoori.db.core.catalog.Table;
import java.util.List;
import java.util.Objects;
import java.util.OptionalLong;

/**
 * A regular or partitioned SQL table with its server-estimated size and its nullable,
 * non-generated columns, ready for nullability checking.
 *
 * @param estimatedRows estimated row count, or empty where unknown
 * @param estimatedBytes estimated table size in bytes, or empty where unknown
 * @param columns nullable, non-generated columns in table order
 */
public record TableCandidate(
    Table table,
    OptionalLong estimatedRows,
    OptionalLong estimatedBytes,
    List<ColumnInfo> columns) {

  public TableCandidate {
    Objects.requireNonNull(table, "table");
    Objects.requireNonNull(estimatedRows, "estimatedRows");
    Objects.requireNonNull(estimatedBytes, "estimatedBytes");
    columns = List.copyOf(columns);
  }
}
