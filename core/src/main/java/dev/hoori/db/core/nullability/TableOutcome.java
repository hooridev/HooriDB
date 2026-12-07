package dev.hoori.db.core.nullability;

import dev.hoori.db.core.catalog.Table;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * The outcome of checking one table: one verdict per nullable column in column order, and an
 * optional table-level error message (for example when the table timed out or failed).
 */
public record TableOutcome(Table table, List<ColumnResult> results, Optional<String> error) {

  public TableOutcome {
    Objects.requireNonNull(table, "table");
    results = List.copyOf(results);
    Objects.requireNonNull(error, "error");
  }

  /** One nullable column and its check verdict. */
  public record ColumnResult(Table table, ColumnInfo column, Verdict verdict) {

    public ColumnResult {
      Objects.requireNonNull(table, "table");
      Objects.requireNonNull(column, "column");
      Objects.requireNonNull(verdict, "verdict");
    }
  }
}
