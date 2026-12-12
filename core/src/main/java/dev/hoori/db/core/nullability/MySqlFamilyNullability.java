package dev.hoori.db.core.nullability;

import dev.hoori.db.core.catalog.Container;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.definition.Sql;
import dev.hoori.db.core.query.QueryException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * MariaDB's and MySQL's nullability metadata and per-statement timeout handling: excludes views,
 * sequences, and generated columns; detects {@code SET NULL} foreign keys, visible/non-ignored
 * leading B-tree indexes, MySQL histograms ({@code information_schema.COLUMN_STATISTICS}), and
 * MariaDB column stats ({@code mysql.column_stats}).
 */
public final class MySqlFamilyNullability extends NullabilityDialect {

  private static final String FILTER_TABLE_PLAIN = " AND TABLE_NAME = CAST(? AS BINARY)";
  private static final String FILTER_TABLE_COL = " AND c.TABLE_NAME = CAST(? AS BINARY)";
  // Each table's columns together, also of names that the collation takes as equal.
  private static final String ORDER_COLUMNS =
      " ORDER BY c.TABLE_NAME, CAST(c.TABLE_NAME AS BINARY), c.ORDINAL_POSITION";
  private static final String FILTER_TABLE_FK = " AND k.TABLE_NAME = CAST(? AS BINARY)";

  private static final String TABLES = """
      SELECT TABLE_NAME, TABLE_ROWS, DATA_LENGTH
      FROM information_schema.TABLES
      WHERE TABLE_SCHEMA = CAST(? AS BINARY)
        AND TABLE_TYPE = 'BASE TABLE'""";

  private static final String COLUMNS = """
      SELECT c.TABLE_NAME, c.COLUMN_NAME, c.COLUMN_TYPE, c.COLUMN_DEFAULT
      FROM information_schema.COLUMNS c
      JOIN information_schema.TABLES t
        ON t.TABLE_SCHEMA = CAST(c.TABLE_SCHEMA AS BINARY)
        AND t.TABLE_NAME = CAST(c.TABLE_NAME AS BINARY)
      WHERE c.TABLE_SCHEMA = CAST(? AS BINARY)
        AND t.TABLE_TYPE = 'BASE TABLE'
        AND c.IS_NULLABLE = 'YES'
        AND COALESCE(c.GENERATION_EXPRESSION, '') = ''""";

  private static final String SET_NULL_FKS = """
      SELECT DISTINCT k.TABLE_NAME, k.COLUMN_NAME
      FROM information_schema.REFERENTIAL_CONSTRAINTS r
      JOIN information_schema.KEY_COLUMN_USAGE k
        ON k.CONSTRAINT_SCHEMA = CAST(r.CONSTRAINT_SCHEMA AS BINARY)
        AND k.TABLE_NAME = CAST(r.TABLE_NAME AS BINARY)
        AND k.CONSTRAINT_NAME = CAST(r.CONSTRAINT_NAME AS BINARY)
      WHERE r.CONSTRAINT_SCHEMA = CAST(? AS BINARY)
        AND (r.DELETE_RULE = 'SET NULL' OR r.UPDATE_RULE = 'SET NULL')""";

  private static final String MYSQL_USABLE_INDEXES = """
      SELECT DISTINCT TABLE_NAME, COLUMN_NAME
      FROM information_schema.STATISTICS
      WHERE TABLE_SCHEMA = CAST(? AS BINARY)
        AND SEQ_IN_INDEX = 1
        AND INDEX_TYPE = 'BTREE'
        AND COLUMN_NAME IS NOT NULL
        AND IS_VISIBLE = 'YES'""";

  private static final String MARIADB_USABLE_INDEXES = """
      SELECT DISTINCT TABLE_NAME, COLUMN_NAME
      FROM information_schema.STATISTICS
      WHERE TABLE_SCHEMA = CAST(? AS BINARY)
        AND SEQ_IN_INDEX = 1
        AND INDEX_TYPE = 'BTREE'
        AND COLUMN_NAME IS NOT NULL
        AND IGNORED = 'NO'""";

  private static final String MYSQL_STATS = """
      SELECT TABLE_NAME, COLUMN_NAME,
        JSON_UNQUOTE(JSON_EXTRACT(HISTOGRAM, '$."last-updated"'))
      FROM information_schema.COLUMN_STATISTICS
      WHERE SCHEMA_NAME = CAST(? AS BINARY)
        AND CAST(JSON_EXTRACT(HISTOGRAM, '$."null-values"') AS DOUBLE) > 0""";

  private static final String MARIADB_STATS = """
      SELECT table_name, column_name, NULL
      FROM mysql.column_stats
      WHERE db_name = ?
        AND nulls_ratio > 0""";

  private static final DateTimeFormatter MYSQL_HISTOGRAM_TIME =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSSSSS", Locale.ROOT);

  private final boolean useMariaDbSyntax;

  private MySqlFamilyNullability(boolean useMariaDbSyntax) {
    this.useMariaDbSyntax = useMariaDbSyntax;
  }

  /** Nullability dialect for MySQL. */
  public static MySqlFamilyNullability mysql() {
    return new MySqlFamilyNullability(false);
  }

  /** Nullability dialect for MariaDB. */
  public static MySqlFamilyNullability mariadb() {
    return new MySqlFamilyNullability(true);
  }

  @Override
  public List<TableCandidate> list(Sql sql, Container container, Optional<String> table)
      throws QueryException {
    var params = params(container, table);
    var tables = tables(
        sql.rows(
            TABLES
                + (table.isPresent() ? FILTER_TABLE_PLAIN : "")
                + " ORDER BY TABLE_NAME, CAST(TABLE_NAME AS BINARY)",
            rows -> new TableMeta(
                new Table(container, rows.getString(1), Table.Kind.TABLE),
                optionalLong(rows, 2),
                optionalLong(rows, 3)),
            params),
        container,
        table);
    if (tables.isEmpty()) {
      return List.of();
    }
    var metadata = new Metadata(
        pairs(sql, SET_NULL_FKS + (table.isPresent() ? FILTER_TABLE_FK : ""), params),
        pairsIfReadable(
            sql,
            (useMariaDbSyntax ? MARIADB_USABLE_INDEXES : MYSQL_USABLE_INDEXES)
                + (table.isPresent() ? FILTER_TABLE_PLAIN : ""),
            params),
        readStats(sql, table, params));
    return candidates(
        tables,
        columns(
            sql,
            COLUMNS + (table.isPresent() ? FILTER_TABLE_COL : "") + ORDER_COLUMNS,
            params,
            metadata,
            this::normalizeDefault));
  }

  @Override
  public <T> List<T> queryWithTimeout(Sql sql, String query, Duration timeout, Sql.Row<T> row)
      throws QueryException {
    if (timeout.isZero()) {
      return sql.rows(query, row);
    }
    String limited = applyTimeout(query, timeout);
    return sql.rows(limited, row);
  }

  /** Wraps a {@code SELECT} statement with the provider's per-statement execution timeout. */
  String applyTimeout(String query, Duration timeout) {
    long millis = Math.max(1L, timeout.toMillis());
    if (useMariaDbSyntax) {
      double seconds = millis / 1000.0;
      String formatted = millis % 1000 == 0
          ? Long.toString(millis / 1000)
          : String.format(Locale.ROOT, "%.3f", seconds);
      return "SET STATEMENT max_statement_time = " + formatted + " FOR " + query;
    }
    return query.replaceFirst(
        "(?i)^SELECT\\s+", "SELECT /*+ MAX_EXECUTION_TIME(" + millis + ") */ ");
  }

  // MariaDB reports a column with no explicit default as the literal text "NULL".
  private Optional<String> normalizeDefault(String raw) {
    if (raw == null || (useMariaDbSyntax && "NULL".equals(raw))) {
      return Optional.empty();
    }
    return Optional.of(raw);
  }

  private Map<ColumnKey, ColumnInfo.StatsEvidence> readStats(
      Sql sql, Optional<String> table, String[] params) throws QueryException {
    var base = useMariaDbSyntax ? MARIADB_STATS : MYSQL_STATS;
    var filter = useMariaDbSyntax ? " AND table_name = ?" : FILTER_TABLE_PLAIN;
    return stats(
        sql,
        base + (table.isPresent() ? filter : ""),
        params,
        rows -> parseHistogramTime(rows.getString(3)));
  }

  static Optional<Instant> parseHistogramTime(String raw) {
    if (raw == null || raw.isBlank()) {
      return Optional.empty();
    }
    try {
      return Optional.of(
          LocalDateTime.parse(raw.strip(), MYSQL_HISTOGRAM_TIME).toInstant(ZoneOffset.UTC));
    } catch (DateTimeParseException _) {
      return Optional.empty();
    }
  }
}
