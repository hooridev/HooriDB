package dev.hoori.db.core.data;

import static dev.hoori.db.core.data.Rows.ALIAS;

import dev.hoori.db.core.catalog.Column;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.data.Rows.Filter;
import dev.hoori.db.core.data.Rows.Read;
import dev.hoori.db.core.query.QueryException;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.StringJoiner;

/**
 * Maps table columns to SQL expressions and back to row values. A single column can use several
 * expressions. When the driver supplies a witness, its metadata follows all those expressions,
 * including on exports that select only some columns or change their order.
 */
final class RowProjection {
  private static final String WITNESS = "w";

  private final Provider provider;
  private final RowsDialect dialect;
  private final Table table;
  private final List<Column> columns;
  private final Rows.Described description;
  private final List<Integer> chosen;
  private final List<Read> picked;
  private final List<String> expressions;

  /** A page includes every column. An export supplies the desired order. */
  RowProjection(Provider provider, Table table, List<Column> columns, Rows.Described description) {
    this(provider, table, columns, description, List.of());
  }

  RowProjection(
      Provider provider,
      Table table,
      List<Column> columns,
      Rows.Described description,
      List<Integer> chosen) {
    this.provider = provider;
    this.dialect = provider.dialect().rows();
    this.table = table;
    this.columns = columns;
    this.description = description;
    this.chosen = List.copyOf(chosen);
    picked = chosen.isEmpty()
        ? description.reads()
        : this.chosen.stream().map(description.reads()::get).toList();
    expressions = picked.stream().flatMap(r -> r.sql().stream()).toList();
  }

  String exportSql() {
    return select(Rows.qualified(provider, table) + " AS " + ALIAS, expressions);
  }

  private String select(String source, List<String> items) {
    var selected = new StringJoiner(", ");
    items.forEach(selected::add);
    if (dialect.witness()) {
      selected.add(WITNESS + ".*");
      source += " LEFT JOIN (SELECT * FROM " + Rows.qualified(provider, table) + " LIMIT 0) AS "
          + WITNESS + " ON FALSE";
    }
    return "SELECT " + selected + " FROM " + source;
  }

  /** User clauses run inside the derived table so unqualified names never resolve to the witness. */
  String pageSql(Connection connection, Filter filter, Rows.Range range) throws QueryException {
    var source = Rows.qualified(provider, table) + " AS " + ALIAS + Rows.where(filter);
    var named = orderColumn();
    var limit = " LIMIT " + range.size() + " OFFSET " + range.from();
    List<String> order = new ArrayList<>();
    if (filter.hasOrder()) {
      // Not in parentheses, as "(a DESC, b)" is no order; on lines of its own, bounded by Clauses.
      order.add("\n" + filter.order() + "\n");
    }
    order.addAll(orderTerms(connection));
    var rest = limit;
    if (dialect.witness() && filter.hasOrder()) {
      var by = String.join(", ", order);
      var numbered = provider.quote(named);
      var ordered = derived(ALIAS + ".* FROM " + source + " ORDER BY " + by + limit);
      source = derived(ALIAS + ".*, ROW_NUMBER() OVER (ORDER BY " + by + ") AS " + numbered
          + " FROM " + ordered);
      order = List.of(ALIAS + "." + numbered);
      rest = "";
    } else if (dialect.witness() && filter.hasWhere()) {
      source = derived(ALIAS + ".* FROM " + source);
    }
    var items = filter.hasOrder() && !dialect.witness() ? aliased(named) : expressions;
    return select(source, items)
        + (order.isEmpty() ? "" : " ORDER BY " + String.join(", ", order))
        + rest;
  }

  private static String derived(String query) {
    return "(SELECT " + query + ") AS " + ALIAS;
  }

  // A bare name in ORDER BY can resolve to an output first. Give expressions distinct names.
  private List<String> aliased(String prefix) {
    var items = new ArrayList<String>(expressions.size());
    for (int i = 0; i < expressions.size(); i++) {
      items.add(expressions.get(i) + " AS " + provider.quote(prefix + i));
    }
    return items;
  }

  // A name for the rows' number that begins none of the table's columns' names, as the server
  // compares names, so that it also names the select list's expressions with a number after it.
  private String orderColumn() {
    var name = new StringBuilder("__hoori_order");
    while (columns.stream()
        .anyMatch(
            column -> column.name().regionMatches(true, 0, name.toString(), 0, name.length()))) {
      name.append('_');
    }
    return name.toString();
  }

  private List<String> orderTerms(Connection connection) throws QueryException {
    var places = dialect.places(table);
    var order = new ArrayList<>(columns.stream()
        .filter(column -> column.keyPosition() > 0)
        .sorted(Comparator.comparingInt(Column::keyPosition))
        .map(column -> Rows.column(provider, column.name()))
        .toList());
    // Only inherited keys may repeat. Asking for row locations on other keyed tables
    // would defeat index ordering on deep pages.
    if (!places.isEmpty()
        && (order.isEmpty() || dialect.children(connection, provider, description.table()))) {
      order.addAll(places);
    } else if (order.isEmpty() && places.isEmpty()) {
      for (var read : description.reads()) {
        if (read.field().kind() != Kind.OTHER && read.field().kind() != Kind.JSON) {
          order.add(read.column());
        }
      }
      description.reads().stream().map(Read::bytes).filter(Objects::nonNull).forEach(order::add);
    }
    return order;
  }

  Optional<List<Field>> fields(ResultSet result) throws SQLException {
    var reads = description.reads();
    var all = dialect.witness()
        ? dialect.witnessed(columns, reads, result.getMetaData(), expressions.size())
        : Optional.of(reads.stream().map(Read::field).toList());
    return chosen.isEmpty()
        ? all
        : all.map(list -> chosen.stream().map(list::get).toList());
  }

  Optional<Page> page(ResultSet result) throws SQLException {
    var shown = fields(result);
    if (shown.isEmpty()) {
      return Optional.empty();
    }
    var rows = new ArrayList<List<Object>>();
    while (result.next()) {
      rows.add(row(result));
    }
    return Optional.of(new Page(shown.get(), List.copyOf(rows)));
  }

  // The values of the row the result is on, read in projection order, each from its first column.
  List<Object> row(ResultSet result) throws SQLException {
    var values = new Object[picked.size()];
    var index = 1;
    for (var i = 0; i < values.length; i++) {
      values[i] = picked.get(i).value().read(result, index);
      index += picked.get(i).sql().size();
    }
    return Collections.unmodifiableList(Arrays.asList(values));
  }
}
