package dev.hoori.db.core.nullability;

import dev.hoori.db.core.catalog.Container;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.definition.Sql;
import dev.hoori.db.core.query.QueryException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.function.Function;

/**
 * What a provider of SQL does its own way to find nullable columns that hold no {@code NULL}: its
 * catalog queries (regular and partitioned tables, nullable non-generated columns with defaults,
 * {@code SET NULL} foreign keys, valid visible non-partial B-tree indexes, and column statistics)
 * and how it applies a per-statement time limit.
 */
public abstract class NullabilityDialect {

  /** A column of a table, as the catalog queries name both. */
  record ColumnKey(String table, String column) {}

  /** A table with the server's estimates of its rows and size. */
  record TableMeta(Table table, OptionalLong rows, OptionalLong bytes) {}

  /** What the catalog says of the columns beyond their own rows. */
  record Metadata(
      Set<ColumnKey> blocked,
      Set<ColumnKey> indexed,
      Map<ColumnKey, ColumnInfo.StatsEvidence> stats) {}

  /**
   * Lists regular and partitioned tables in {@code container} (or only {@code table} when present)
   * with their estimated row counts, sizes, and nullable non-generated columns with metadata from
   * foreign keys, indexes, and statistics. Reads no table rows.
   *
   * @throws QueryException {@link QueryException.Failure#NOT_FOUND} when {@code table} is present
   *     and does not exist as a regular or partitioned table in {@code container}
   */
  public abstract List<TableCandidate> list(Sql sql, Container container, Optional<String> table)
      throws QueryException;

  /**
   * Runs a read-only {@code SELECT} query with an optional per-statement server time limit,
   * returning all read rows. When {@code timeout} is {@link Duration#ZERO}, no limit is applied.
   */
  public abstract <T> List<T> queryWithTimeout(
      Sql sql, String query, Duration timeout, Sql.Row<T> row) throws QueryException;

  /** Whether {@code failure} is fatal and must not be swallowed during optional metadata reads. */
  protected static boolean fatal(QueryException failure) {
    return switch (failure.failure()) {
      case CONNECTION_LOST, CANCELLED, ABORTED -> true;
      case NOT_FOUND, ACCESS_DENIED, COLUMNS_CHANGED, CLAUSE_REFUSED, OTHER -> false;
    };
  }

  /** The parameters of the catalog queries: the container's name, then the table's if named. */
  static String[] params(Container container, Optional<String> table) {
    return table.isPresent()
        ? new String[] {container.name(), table.get()}
        : new String[] {container.name()};
  }

  /** The tables listed, by name, or a failure where the one named is not among them. */
  static Map<String, TableMeta> tables(
      List<TableMeta> listed, Container container, Optional<String> table) throws QueryException {
    if (table.isPresent() && listed.isEmpty()) {
      throw QueryException.of(
          QueryException.Failure.NOT_FOUND, table.get() + " is not in " + container.name());
    }
    var map = new LinkedHashMap<String, TableMeta>();
    for (var meta : listed) {
      map.put(meta.table().name(), meta);
    }
    return map;
  }

  /** The (table, column) pairs the query gives. */
  static Set<ColumnKey> pairs(Sql sql, String query, String[] params) throws QueryException {
    return new HashSet<>(
        sql.rows(query, rows -> new ColumnKey(rows.getString(1), rows.getString(2)), params));
  }

  /**
   * The pairs the query gives, or none where the server cannot answer it, as an older version
   * without the column the query asks for: a column left out goes on to the probe and the scan.
   */
  static Set<ColumnKey> pairsIfReadable(Sql sql, String query, String[] params)
      throws QueryException {
    try {
      return pairs(sql, query, params);
    } catch (QueryException e) {
      if (fatal(e)) {
        throw e;
      }
      return Set.of();
    }
  }

  /**
   * The columns that statistics say held {@code NULL}s, from a query of (table, column, …), with
   * when they were gathered as the function reads it; none where the statistics cannot be read.
   */
  static Map<ColumnKey, ColumnInfo.StatsEvidence> stats(
      Sql sql, String query, String[] params, Sql.Row<Optional<Instant>> analyzedAt)
      throws QueryException {
    try {
      var map = new HashMap<ColumnKey, ColumnInfo.StatsEvidence>();
      for (var entry : sql.rows(
          query,
          rows -> Map.entry(
              new ColumnKey(rows.getString(1), rows.getString(2)),
              new ColumnInfo.StatsEvidence(analyzedAt.read(rows))),
          params)) {
        map.put(entry.getKey(), entry.getValue());
      }
      return map;
    } catch (QueryException e) {
      if (fatal(e)) {
        throw e;
      }
      return Map.of();
    }
  }

  /**
   * The nullable columns of each table, from a query of (table, column, type, default) in the
   * tables' and columns' order, each default as the function reads the catalog's text.
   */
  static Map<String, List<ColumnInfo>> columns(
      Sql sql,
      String query,
      String[] params,
      Metadata metadata,
      Function<String, Optional<String>> defaults)
      throws QueryException {
    record Raw(String table, String name, String type, String defaultValue) {}
    var byTable = new HashMap<String, List<ColumnInfo>>();
    for (var raw : sql.rows(
        query,
        rows -> new Raw(rows.getString(1), rows.getString(2), rows.getString(3), rows.getString(4)),
        params)) {
      var key = new ColumnKey(raw.table(), raw.name());
      byTable
          .computeIfAbsent(raw.table(), _ -> new ArrayList<>())
          .add(new ColumnInfo(
              raw.name(),
              raw.type(),
              defaults.apply(raw.defaultValue()),
              metadata.blocked().contains(key),
              metadata.indexed().contains(key),
              Optional.ofNullable(metadata.stats().get(key))));
    }
    return byTable;
  }

  /** The candidates of the tables in their order, each with its nullable columns. */
  static List<TableCandidate> candidates(
      Map<String, TableMeta> tables, Map<String, List<ColumnInfo>> columns) {
    var result = new ArrayList<TableCandidate>(tables.size());
    for (var entry : tables.entrySet()) {
      var meta = entry.getValue();
      result.add(new TableCandidate(
          meta.table(),
          meta.rows(),
          meta.bytes(),
          columns.getOrDefault(entry.getKey(), List.of())));
    }
    return List.copyOf(result);
  }

  /** The column's estimate, empty where the server has none. */
  static OptionalLong optionalLong(ResultSet rows, int index) throws SQLException {
    long value = rows.getLong(index);
    return rows.wasNull() || value < 0 ? OptionalLong.empty() : OptionalLong.of(value);
  }
}
