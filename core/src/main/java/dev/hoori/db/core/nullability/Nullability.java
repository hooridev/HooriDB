package dev.hoori.db.core.nullability;

import dev.hoori.db.core.catalog.Container;
import dev.hoori.db.core.catalog.Database;
import dev.hoori.db.core.catalog.Schema;
import dev.hoori.db.core.connection.Capability;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.connection.ServerVersion;
import dev.hoori.db.core.definition.Sql;
import dev.hoori.db.core.dialect.ErrorDialect.Condition;
import dev.hoori.db.core.log.Purpose;
import dev.hoori.db.core.query.QueryException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Finds nullable columns of SQL tables that hold no {@code NULL} values, using a read-only
 * auto-commit session and progressing from cheap metadata checks to a full scan per group
 * of up to 500 remaining columns.
 *
 * <ol>
 *   <li>Catalog metadata ({@link #list}): nullable non-generated columns, defaults, {@code SET
 *       NULL} foreign keys, valid visible non-partial B-tree indexes, and server statistics.
 *   <li>Index checks: {@code EXISTS (SELECT 1 FROM t WHERE c IS NULL)} for columns leading a usable
 *       B-tree index (distinguishing empty tables from populated ones).
 *   <li>Sample probe: one query over the first {@code probeLimit} rows projecting only nullness
 *       flags so wide {@code TEXT}/{@code JSON}/{@code BLOB} values are never materialized.
 *   <li>Single-pass scan: one {@code SELECT COUNT(*), COUNT(c1), COUNT(c2), … FROM t} covering all
 *       remaining open columns in a group.
 * </ol>
 */
public final class Nullability {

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
    return new TableCheck(new Sql(connection, provider, Purpose.SEARCH), candidate, options).run();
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
}
