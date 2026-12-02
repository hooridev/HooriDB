package dev.hoori.db.core.types;

import dev.hoori.db.core.catalog.Column;
import dev.hoori.db.core.catalog.Table;
import java.util.List;
import java.util.Objects;

/**
 * A table or view as a {@link Generator} declares it: its columns in their order, each with the
 * type of its values, and the comments the server keeps of them; or a collection of documents,
 * with the fields its documents have, as {@link DocumentTypes} infers them.
 *
 * @param comment of the table or view, empty where it has none
 */
public record TableType(Table table, String comment, List<TableType.Field> columns) {

  public TableType {
    Objects.requireNonNull(table, "table");
    Objects.requireNonNull(comment, "comment");
    columns = List.copyOf(columns);
  }

  /**
   * A column, as the catalog reads it, with the type of its values.
   *
   * @param comment of the column, empty where it has none
   * @param optional whether some rows lack it, as documents may lack a field; never a column of
   *     SQL, which every row has
   */
  public record Field(Column column, ValueType type, String comment, boolean optional) {

    public Field {
      Objects.requireNonNull(column, "column");
      Objects.requireNonNull(type, "type");
      Objects.requireNonNull(comment, "comment");
    }

    /** A column that every row has. */
    public Field(Column column, ValueType type, String comment) {
      this(column, type, comment, false);
    }
  }
}
