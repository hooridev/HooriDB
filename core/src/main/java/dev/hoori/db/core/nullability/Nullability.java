package dev.hoori.db.core.nullability;

import dev.hoori.db.core.catalog.Container;
import dev.hoori.db.core.catalog.Database;
import dev.hoori.db.core.catalog.Schema;
import dev.hoori.db.core.connection.Capability;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.connection.ServerVersion;
import dev.hoori.db.core.data.Rows;
import dev.hoori.db.core.definition.Sql;
import dev.hoori.db.core.dialect.ErrorDialect.Condition;
import dev.hoori.db.core.log.Purpose;
import dev.hoori.db.core.query.QueryException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * Finds nullable columns of SQL tables that hold no {@code NULL} values, using a read-only
 * auto-commit session and progressing from cheap metadata checks to at most one full scan per
 * table:
 *
 * <ol>
 *   <li>Catalog metadata ({@link #list}): nullable non-generated columns, defaults, {@code SET
 *       NULL} foreign keys, valid visible non-partial B-tree indexes, and server statistics.
 *   <li>Index checks: {@code EXISTS (SELECT 1 FROM t WHERE c IS NULL)} for columns leading a usable
 *       B-tree index (distinguishing empty tables from populated ones).
 *   <li>Sample probe: one query over the first {@code probeLimit} rows projecting only nullness
 *       flags so wide {@code TEXT}/{@code JSON}/{@code BLOB} values are never materialized.
 *   <li>Single-pass scan: one {@code SELECT COUNT(*), COUNT(c1), COUNT(c2), … FROM t} covering all
 *       remaining open columns in one pass per table.
 * </ol>
 */
public final class Nullability {

  // Upper bound on columns per single SELECT to stay well below server target-list limits.
  static final int SCAN_CHUNK_SIZE = 500;

  private Nullability() {}

  /**
   * Reads candidate tables and their nullable columns with metadata (foreign keys, usable indexes,
   * statistics) from the catalog. Reads no table rows.
   *
   * @throws IllegalArgumentException if {@code provider} is a document database or {@code
   *     container} does not match the provider's schema capability
   */
  public static List<TableCandidate> list(
      Connection connection, Provider provider, Container container, Optional<String> table)
      throws QueryException {
    Objects.requireNonNull(connection, "connection");
    Objects.requireNonNull(provider, "provider");
    Objects.requireNonNull(container, "container");
    Objects.requireNonNull(table, "table");
    validateScope(provider, container);
    var sql = new Sql(connection, provider, Purpose.SEARCH);
    return provider.dialect().nullability().list(sql, container, table);
  }

  /**
   * Checks one candidate table using the progressive pipeline (FK blockers → statistics of columns
   * without a usable index → usable indexes → sample probe → single-pass scan). Every statement runs in auto-commit through {@link
   * dev.hoori.db.core.log.Journal} as {@link Purpose#SEARCH}.
   *
   * <p>A per-statement timeout records {@link Verdict.NotChecked.Reason#TIMED_OUT} for remaining
   * open columns and returns normally so the caller can continue with other tables. An interrupt
   * ({@link QueryException.Failure#CANCELLED}) or broken connection is thrown immediately.
   */
  public static TableOutcome check(
      Connection connection, Provider provider, TableCandidate candidate, CheckOptions options)
      throws QueryException {
    Objects.requireNonNull(connection, "connection");
    Objects.requireNonNull(provider, "provider");
    Objects.requireNonNull(candidate, "candidate");
    Objects.requireNonNull(options, "options");
    if (provider.keepsDocuments()) {
      throw new IllegalArgumentException(provider.displayName() + " has no fixed SQL columns");
    }
    var verdicts = new HashMap<String, Verdict>();
    var open = settleFromMetadata(candidate.columns(), options, verdicts);
    if (open.isEmpty()) {
      return buildOutcome(candidate, verdicts, Optional.empty());
    }
    var sql = new Sql(connection, provider, Purpose.SEARCH);
    var dialect = provider.dialect().nullability();
    var qualified = Rows.qualified(provider, candidate.table());
    try {
      open = checkIndexed(sql, dialect, provider, qualified, open, options, verdicts);
      if (!open.isEmpty()) {
        open = runProbe(sql, dialect, provider, qualified, open, options, verdicts);
      }
      if (!open.isEmpty()) {
        runFullScan(sql, dialect, provider, qualified, open, options, verdicts);
      }
      return buildOutcome(candidate, verdicts, Optional.empty());
    } catch (QueryException e) {
      if (isTimeout(provider, e)) {
        markUnsettled(
            candidate.columns(), verdicts, Verdict.NotChecked.Reason.TIMED_OUT, e.detail());
        return buildOutcome(candidate, verdicts, Optional.of(timeoutMessage(options)));
      }
      if (NullabilityDialect.fatal(e)) {
        throw e;
      }
      markUnsettled(candidate.columns(), verdicts, Verdict.NotChecked.Reason.FAILED, e.detail());
      return buildOutcome(candidate, verdicts, Optional.of(e.detail()));
    }
  }

  private static void validateScope(Provider provider, Container container) {
    if (provider.keepsDocuments()) {
      throw new IllegalArgumentException(provider.displayName() + " has no fixed SQL columns");
    }
    boolean schemas = provider.supports(Capability.SCHEMAS, ServerVersion.UNKNOWN);
    if (schemas != container instanceof Schema) {
      throw new IllegalArgumentException(provider.displayName() + " holds no tables in a "
          + (container instanceof Database ? "database" : "schema"));
    }
  }

  private static List<ColumnInfo> settleFromMetadata(
      List<ColumnInfo> columns, CheckOptions options, Map<String, Verdict> verdicts) {
    var open = new ArrayList<ColumnInfo>();
    for (var column : columns) {
      if (column.blockedByForeignKey()) {
        verdicts.put(column.name(), new Verdict.BlockedByForeignKey());
      } else if (!options.ignoreStatistics()
          && !column.hasUsableIndex()
          && column.statsNulls().isPresent()) {
        // An index answers exactly and at once, where statistics may be stale.
        verdicts.put(
            column.name(),
            new Verdict.HasNulls(
                Verdict.HasNulls.Evidence.STATISTICS,
                OptionalLong.empty(),
                column.statsNulls().get().analyzedAt()));
      } else {
        open.add(column);
      }
    }
    return open;
  }

  private static List<ColumnInfo> checkIndexed(
      Sql sql,
      NullabilityDialect dialect,
      Provider provider,
      String qualified,
      List<ColumnInfo> open,
      CheckOptions options,
      Map<String, Verdict> verdicts)
      throws QueryException {
    var indexed = new ArrayList<ColumnInfo>();
    var unindexed = new ArrayList<ColumnInfo>();
    for (var column : open) {
      if (column.hasUsableIndex()) {
        indexed.add(column);
      } else {
        unindexed.add(column);
      }
    }
    if (indexed.isEmpty()) {
      return unindexed;
    }
    boolean hasAnyRow =
        queryExists(sql, dialect, "SELECT EXISTS (SELECT 1 FROM " + qualified + ")", options);
    if (!hasAnyRow) {
      var empty = new Verdict.EmptyTable();
      for (var column : open) {
        verdicts.put(column.name(), empty);
      }
      return List.of();
    }
    for (var column : indexed) {
      String col = provider.quote(column.name());
      String query = "SELECT EXISTS (SELECT 1 FROM " + qualified + " WHERE " + col + " IS NULL)";
      boolean hasNull = queryExists(sql, dialect, query, options);
      verdicts.put(
          column.name(),
          hasNull
              ? new Verdict.HasNulls(
                  Verdict.HasNulls.Evidence.INDEX, OptionalLong.empty(), Optional.empty())
              : new Verdict.CouldBeNotNull(
                  Verdict.CouldBeNotNull.Source.INDEX, OptionalLong.empty()));
    }
    return unindexed;
  }

  private static boolean queryExists(
      Sql sql, NullabilityDialect dialect, String query, CheckOptions options)
      throws QueryException {
    var rows = dialect.queryWithTimeout(sql, query, options.timeout(), rs -> rs.getBoolean(1));
    return !rows.isEmpty() && rows.getFirst();
  }

  private static List<ColumnInfo> runProbe(
      Sql sql,
      NullabilityDialect dialect,
      Provider provider,
      String qualified,
      List<ColumnInfo> open,
      CheckOptions options,
      Map<String, Verdict> verdicts)
      throws QueryException {
    int limit = options.probeLimit();
    if (limit <= 0) {
      return open;
    }
    var remaining = new ArrayList<ColumnInfo>();
    for (int start = 0; start < open.size(); start += SCAN_CHUNK_SIZE) {
      var chunk = open.subList(start, Math.min(start + SCAN_CHUNK_SIZE, open.size()));
      var query = probeQuery(provider, qualified, chunk, limit);
      long[] counts = queryCounts(sql, dialect, query, chunk.size(), options);
      long total = counts[0];
      if (total == 0) {
        markAllEmpty(open, verdicts);
        return List.of();
      }
      boolean readWholeTable = total < limit;
      settleProbeChunk(chunk, counts, total, readWholeTable, verdicts, remaining);
    }
    return remaining;
  }

  private static void settleProbeChunk(
      List<ColumnInfo> chunk,
      long[] counts,
      long total,
      boolean readWholeTable,
      Map<String, Verdict> verdicts,
      List<ColumnInfo> remaining) {
    for (int i = 0; i < chunk.size(); i++) {
      long nulls = total - counts[i + 1];
      var name = chunk.get(i).name();
      if (readWholeTable) {
        verdicts.put(name, scanVerdict(total, nulls));
      } else if (nulls > 0) {
        verdicts.put(
            name,
            new Verdict.HasNulls(
                Verdict.HasNulls.Evidence.PROBE, OptionalLong.empty(), Optional.empty()));
      } else {
        remaining.add(chunk.get(i));
      }
    }
  }

  private static void runFullScan(
      Sql sql,
      NullabilityDialect dialect,
      Provider provider,
      String qualified,
      List<ColumnInfo> open,
      CheckOptions options,
      Map<String, Verdict> verdicts)
      throws QueryException {
    for (int start = 0; start < open.size(); start += SCAN_CHUNK_SIZE) {
      var chunk = open.subList(start, Math.min(start + SCAN_CHUNK_SIZE, open.size()));
      var query = scanQuery(provider, qualified, chunk);
      long[] counts = queryCounts(sql, dialect, query, chunk.size(), options);
      long total = counts[0];
      if (total == 0) {
        markAllEmpty(open, verdicts);
        return;
      }
      for (int i = 0; i < chunk.size(); i++) {
        long nulls = total - counts[i + 1];
        verdicts.put(chunk.get(i).name(), scanVerdict(total, nulls));
      }
    }
  }

  /**
   * Builds the sample probe query projecting only lightweight nullness flags in the inner subquery
   * so large {@code TEXT}/{@code JSON}/{@code BLOB} column payloads are never materialized.
   */
  static String probeQuery(
      Provider provider, String qualifiedTable, List<ColumnInfo> columns, int limit) {
    var outer = new StringBuilder("SELECT COUNT(*)");
    var inner = new StringBuilder("SELECT ");
    for (int i = 0; i < columns.size(); i++) {
      String alias = "n" + i;
      outer.append(", COUNT(").append(alias).append(')');
      if (i > 0) {
        inner.append(", ");
      }
      inner
          .append("CASE WHEN ")
          .append(provider.quote(columns.get(i).name()))
          .append(" IS NULL THEN NULL ELSE 1 END AS ")
          .append(alias);
    }
    return outer
        + " FROM ("
        + inner
        + " FROM "
        + qualifiedTable
        + " LIMIT "
        + limit
        + ") AS hooridb_probe";
  }

  /** Builds the single-pass full scan query for all open columns in a chunk. */
  static String scanQuery(Provider provider, String qualifiedTable, List<ColumnInfo> columns) {
    var sql = new StringBuilder("SELECT COUNT(*)");
    for (var column : columns) {
      sql.append(", COUNT(").append(provider.quote(column.name())).append(')');
    }
    sql.append(" FROM ").append(qualifiedTable);
    return sql.toString();
  }

  private static long[] queryCounts(
      Sql sql, NullabilityDialect dialect, String query, int columnCount, CheckOptions options)
      throws QueryException {
    var rows = dialect.queryWithTimeout(sql, query, options.timeout(), rs -> {
      var values = new long[columnCount + 1];
      for (int i = 0; i <= columnCount; i++) {
        values[i] = rs.getLong(i + 1);
      }
      return values;
    });
    if (rows.isEmpty()) {
      return new long[columnCount + 1];
    }
    return rows.getFirst();
  }

  private static Verdict scanVerdict(long total, long nulls) {
    return nulls == 0
        ? new Verdict.CouldBeNotNull(Verdict.CouldBeNotNull.Source.SCAN, OptionalLong.of(total))
        : new Verdict.HasNulls(
            Verdict.HasNulls.Evidence.SCAN, OptionalLong.of(nulls), Optional.empty());
  }

  private static void markAllEmpty(List<ColumnInfo> columns, Map<String, Verdict> verdicts) {
    var empty = new Verdict.EmptyTable();
    for (var column : columns) {
      verdicts.putIfAbsent(column.name(), empty);
    }
  }

  private static void markUnsettled(
      List<ColumnInfo> columns,
      Map<String, Verdict> verdicts,
      Verdict.NotChecked.Reason reason,
      String detail) {
    var notChecked = new Verdict.NotChecked(reason, detail);
    for (var column : columns) {
      verdicts.putIfAbsent(column.name(), notChecked);
    }
  }

  private static TableOutcome buildOutcome(
      TableCandidate candidate, Map<String, Verdict> verdicts, Optional<String> error) {
    var results = new ArrayList<TableOutcome.ColumnResult>(candidate.columns().size());
    for (var column : candidate.columns()) {
      var verdict = verdicts.getOrDefault(
          column.name(), new Verdict.NotChecked(Verdict.NotChecked.Reason.UNCHECKED, ""));
      results.add(new TableOutcome.ColumnResult(candidate.table(), column, verdict));
    }
    return new TableOutcome(candidate.table(), results, error);
  }

  static boolean isTimeout(Provider provider, QueryException e) {
    if (Thread.currentThread().isInterrupted()) {
      return false;
    }
    if (e.getCause() instanceof SQLException sql) {
      var state = sql.getSQLState() == null ? "" : sql.getSQLState();
      return Condition.TIMEOUT.in(provider, state, sql.getErrorCode());
    }
    return false;
  }

  private static String timeoutMessage(CheckOptions options) {
    long seconds = options.timeout().toSeconds();
    return seconds > 0
        ? "Timed out after " + seconds + " s"
        : "Timed out after " + options.timeout().toMillis() + " ms";
  }
}
