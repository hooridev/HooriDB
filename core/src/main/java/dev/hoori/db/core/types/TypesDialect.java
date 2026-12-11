package dev.hoori.db.core.types;

import dev.hoori.db.core.catalog.Column;
import dev.hoori.db.core.catalog.Container;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.definition.Sql;
import dev.hoori.db.core.query.QueryException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * How a provider of SQL tells the types of its tables' and views' columns: it reads them with the
 * comments of both, in one query of its catalog, and names the {@link ValueType} of each type its
 * server names. A provider's dialect hands one out, {@code provider.dialect().types()}; what it
 * sends goes through the {@link Sql} its caller gives.
 */
public abstract sealed class TypesDialect permits PostgreSqlTypes, MySqlFamilyTypes, SqliteTypes {

  TypesDialect() {}

  /**
   * The tables and views of the schema, or of the database where the provider has no schemas, by
   * name, or the one of them named; each with its columns in their order, as the catalog reads
   * them, and their types.
   *
   * @throws QueryException {@link QueryException.Failure#NOT_FOUND} where the table named is not
   *     there
   */
  public abstract List<TableType> read(Sql sql, Container container, Optional<String> table)
      throws QueryException;

  /**
   * The values of a column whose type the server names so, as the catalog reads it, such as
   * {@code character varying(100)} or {@code decimal(12,2)}; {@link ValueType.Unknown} for one
   * the dialect does not know.
   */
  public abstract ValueType type(String type);

  /** A row of a dialect's query: a table, and one of its columns or none. */
  record Row(
      String table,
      Table.Kind kind,
      String tableComment,
      String column,
      String type,
      boolean nullable,
      int keyPosition,
      String comment) {}

  /**
   * The tables of the rows, which come by table and then by column, each with its columns typed
   * as the function says.
   */
  static List<TableType> tables(
      Container container, List<Row> rows, java.util.function.Function<String, ValueType> typed) {
    var tables = new ArrayList<TableType>();
    Table table = null;
    String comment = "";
    var fields = new ArrayList<TableType.Field>();
    for (var row : rows) {
      if (table == null || !table.name().equals(row.table())) {
        if (table != null) {
          tables.add(new TableType(table, comment, fields));
        }
        table = new Table(container, row.table(), row.kind());
        comment = Objects.requireNonNullElse(row.tableComment(), "");
        fields = new ArrayList<>();
      }
      if (row.column() != null) {
        var column = new Column(table, row.column(), row.type(), row.nullable(), row.keyPosition());
        fields.add(new TableType.Field(
            column, typed.apply(row.type()), Objects.requireNonNullElse(row.comment(), "")));
      }
    }
    if (table != null) {
      tables.add(new TableType(table, comment, fields));
    }
    return List.copyOf(tables);
  }

  /** The type's name without what parentheses hold, in lower case, its spaces single. */
  static String bare(String type) {
    var out = new StringBuilder(type.length());
    int depth = 0;
    for (int i = 0; i < type.length(); i++) {
      char c = type.charAt(i);
      if (c == '(') {
        depth++;
      } else if (c == ')') {
        depth = Math.max(0, depth - 1);
      } else if (depth == 0) {
        out.append(Character.toLowerCase(c));
      }
    }
    return out.toString().strip().replaceAll("\\s+", " ");
  }
}
