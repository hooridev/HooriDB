package dev.hoori.db.core.data;

import dev.hoori.db.core.catalog.Column;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.log.Purpose;
import java.sql.Connection;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;

/** Common JDBC reads and writes for transactional tables without inheritance. */
abstract class EmbeddedRows extends RowsDialect {
  @Override
  List<String> afterWrites(Provider provider, Table table) {
    return List.of();
  }

  @Override
  OptionalLong estimate(
      Connection connection, Provider provider, Table table, String select, boolean narrowed) {
    return OptionalLong.empty();
  }

  @Override
  String count() {
    return "count(*)";
  }

  @Override
  Rows.Described describe(
      Connection connection, Provider provider, Table table, List<Column> columns, boolean whole) {
    return new Rows.Described(
        columns.stream().map(c -> read(Rows.source(provider, c, whole))).toList(), 0);
  }

  @Override
  boolean witness() {
    return true;
  }

  @Override
  List<Field> witnessed(
      List<Column> columns, List<Rows.Read> reads, ResultSetMetaData metadata, int selected)
      throws SQLException {
    return sameColumns(columns, metadata, selected)
        ? reads.stream().map(Rows.Read::field).toList()
        : null;
  }

  private static boolean sameColumns(List<Column> columns, ResultSetMetaData metadata, int selected)
      throws SQLException {
    if (metadata.getColumnCount() != selected + columns.size()) return false;
    for (int i = 0; i < columns.size(); i++) {
      if (!columns.get(i).name().equals(metadata.getColumnLabel(selected + i + 1))) return false;
    }
    return true;
  }

  @Override
  List<String> places(Table table) {
    return List.of();
  }

  @Override
  boolean children(Connection connection, Provider provider, long table) {
    return false;
  }

  abstract Rows.Read read(Rows.Source source);

  @Override
  final Rows.Read read(Rows.Source source, ResultSetMetaData metadata, int column) {
    return read(source);
  }

  // A result label alone does not establish a permanent base table.
  @Override
  Origin origin(ResultSetMetaData metadata, int column) {
    return null;
  }

  @Override
  boolean temporaryTablesShadow() {
    return true;
  }

  @Override
  Optional<Resolved> resolve(Connection connection, Provider provider, Origin sample) {
    return Optional.empty();
  }

  @Override
  String defaults(String table, String firstColumn) {
    return "INSERT INTO " + table + " DEFAULT VALUES";
  }

  @Override
  boolean changeable(Connection connection, Provider provider, Table table, List<Object> values) {
    return true;
  }

  @Override
  Set<OffsetDateTime> shifted(
      Connection connection,
      Provider provider,
      Purpose purpose,
      Collection<OffsetDateTime> moments) {
    return Set.of();
  }

  @Override
  boolean transactional(Connection connection, Provider provider, Table table, Purpose purpose) {
    return true;
  }
}
