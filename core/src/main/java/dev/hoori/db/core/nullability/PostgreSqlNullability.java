package dev.hoori.db.core.nullability;

import dev.hoori.db.core.catalog.Container;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.definition.Sql;
import dev.hoori.db.core.query.QueryException;
import java.sql.SQLException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

/**
 * PostgreSQL's nullability metadata and timeout handling: excludes views, foreign tables, child
 * partitions, generated columns, and columns whose domain chain already requires {@code NOT NULL};
 * detects {@code SET NULL} foreign keys, valid ready non-partial non-expression B-tree indexes,
 * and {@code pg_stats.null_frac > 0} statistics.
 */
public final class PostgreSqlNullability extends NullabilityDialect {

  private static final String FILTER_TABLE = " AND c.relname OPERATOR(pg_catalog.=) ?";

  // A partitioned table's estimates are its leaf partitions' together, at any depth: its rows only
  // where every leaf has an estimate of its own.
  private static final String TABLES = """
      SELECT c.relname,
        CASE WHEN c.relkind OPERATOR(pg_catalog.=) 'p' THEN (
            SELECT CASE WHEN pg_catalog.bool_and(p.reltuples OPERATOR(pg_catalog.>=) 0
                AND p.relpages OPERATOR(pg_catalog.>) 0)
              THEN CAST(pg_catalog.sum(p.reltuples) AS pg_catalog.int8) END
            FROM pg_catalog.pg_partition_tree(c.oid) t
            JOIN pg_catalog.pg_class p ON p.oid OPERATOR(pg_catalog.=) t.relid
            WHERE t.isleaf)
          WHEN c.reltuples OPERATOR(pg_catalog.>=) 0 AND c.relpages OPERATOR(pg_catalog.>) 0
            THEN CAST(c.reltuples AS pg_catalog.int8) END,
        CASE WHEN c.relkind OPERATOR(pg_catalog.=) 'p' THEN (
            SELECT CAST(COALESCE(pg_catalog.sum(pg_catalog.pg_table_size(t.relid)), 0)
              AS pg_catalog.int8)
            FROM pg_catalog.pg_partition_tree(c.oid) t
            WHERE t.isleaf)
          ELSE pg_catalog.pg_table_size(c.oid) END
      FROM pg_catalog.pg_class c
      JOIN pg_catalog.pg_namespace n ON n.oid OPERATOR(pg_catalog.=) c.relnamespace
      WHERE n.nspname OPERATOR(pg_catalog.=) ?
        AND c.relkind OPERATOR(pg_catalog.=) ANY ('{r,p}'::pg_catalog."char"[])
        AND NOT c.relispartition""";

  private static final String COLUMNS = """
      SELECT c.relname, a.attname, pg_catalog.format_type(a.atttypid, a.atttypmod),
        pg_catalog.pg_get_expr(ad.adbin, ad.adrelid)
      FROM pg_catalog.pg_class c
      JOIN pg_catalog.pg_namespace n ON n.oid OPERATOR(pg_catalog.=) c.relnamespace
      JOIN pg_catalog.pg_attribute a ON a.attrelid OPERATOR(pg_catalog.=) c.oid
        AND a.attnum OPERATOR(pg_catalog.>) 0
        AND NOT a.attisdropped
        AND a.attgenerated OPERATOR(pg_catalog.=) ''
      LEFT JOIN pg_catalog.pg_attrdef ad ON ad.adrelid OPERATOR(pg_catalog.=) c.oid
        AND ad.adnum OPERATOR(pg_catalog.=) a.attnum
      WHERE n.nspname OPERATOR(pg_catalog.=) ?
        AND c.relkind OPERATOR(pg_catalog.=) ANY ('{r,p}'::pg_catalog."char"[])
        AND NOT c.relispartition
        AND NOT a.attnotnull
        AND NOT EXISTS (
          WITH RECURSIVE d (base, required) AS (
            SELECT t.typbasetype, t.typnotnull FROM pg_catalog.pg_type t
              WHERE t.oid OPERATOR(pg_catalog.=) a.atttypid
            UNION ALL SELECT t.typbasetype, t.typnotnull FROM pg_catalog.pg_type t
              JOIN d ON t.oid OPERATOR(pg_catalog.=) d.base)
          SELECT FROM d WHERE d.required)""";

  private static final String SET_NULL_FKS = """
      SELECT DISTINCT c.relname, a.attname
      FROM pg_catalog.pg_constraint con
      JOIN pg_catalog.pg_class c ON c.oid OPERATOR(pg_catalog.=) con.conrelid
      JOIN pg_catalog.pg_namespace n ON n.oid OPERATOR(pg_catalog.=) c.relnamespace
      JOIN pg_catalog.pg_attribute a ON a.attrelid OPERATOR(pg_catalog.=) c.oid
        AND a.attnum OPERATOR(pg_catalog.=) ANY (con.conkey)
      WHERE n.nspname OPERATOR(pg_catalog.=) ?
        AND c.relkind OPERATOR(pg_catalog.=) ANY ('{r,p}'::pg_catalog."char"[])
        AND NOT c.relispartition
        AND con.contype OPERATOR(pg_catalog.=) 'f'
        AND (con.confdeltype OPERATOR(pg_catalog.=) 'n'
          OR con.confupdtype OPERATOR(pg_catalog.=) 'n')""";

  private static final String USABLE_INDEXES = """
      SELECT DISTINCT c.relname, a.attname
      FROM pg_catalog.pg_index i
      JOIN pg_catalog.pg_class c ON c.oid OPERATOR(pg_catalog.=) i.indrelid
      JOIN pg_catalog.pg_namespace n ON n.oid OPERATOR(pg_catalog.=) c.relnamespace
      JOIN pg_catalog.pg_class ic ON ic.oid OPERATOR(pg_catalog.=) i.indexrelid
      JOIN pg_catalog.pg_am am ON am.oid OPERATOR(pg_catalog.=) ic.relam
      JOIN LATERAL pg_catalog.unnest(i.indkey) WITH ORDINALITY k (attnum, pos) ON true
      JOIN pg_catalog.pg_attribute a ON a.attrelid OPERATOR(pg_catalog.=) c.oid
        AND a.attnum OPERATOR(pg_catalog.=) k.attnum
      WHERE n.nspname OPERATOR(pg_catalog.=) ?
        AND c.relkind OPERATOR(pg_catalog.=) ANY ('{r,p}'::pg_catalog."char"[])
        AND NOT c.relispartition
        AND am.amname OPERATOR(pg_catalog.=) 'btree'
        AND i.indisvalid
        AND i.indisready
        AND i.indpred IS NULL
        AND i.indnkeyatts OPERATOR(pg_catalog.>=) 1
        AND k.pos OPERATOR(pg_catalog.=) 1
        AND k.attnum OPERATOR(pg_catalog.>) 0""";

  private static final String STATS = """
      SELECT s.tablename, s.attname,
        GREATEST(st.last_analyze, st.last_autoanalyze)
      FROM pg_catalog.pg_stats s
      JOIN pg_catalog.pg_class c ON c.relname OPERATOR(pg_catalog.=) s.tablename
      JOIN pg_catalog.pg_namespace n ON n.oid OPERATOR(pg_catalog.=) c.relnamespace
        AND n.nspname OPERATOR(pg_catalog.=) s.schemaname
      LEFT JOIN pg_catalog.pg_stat_user_tables st
        ON st.schemaname OPERATOR(pg_catalog.=) s.schemaname
        AND st.relname OPERATOR(pg_catalog.=) s.tablename
      WHERE s.schemaname OPERATOR(pg_catalog.=) ?
        AND c.relkind OPERATOR(pg_catalog.=) ANY ('{r,p}'::pg_catalog."char"[])
        AND NOT c.relispartition
        AND ((c.relkind OPERATOR(pg_catalog.=) 'p' AND s.inherited)
          OR (c.relkind OPERATOR(pg_catalog.=) 'r' AND NOT s.inherited))
        AND s.null_frac OPERATOR(pg_catalog.>) 0""";

  @Override
  public List<TableCandidate> list(Sql sql, Container container, Optional<String> table)
      throws QueryException {
    var params = params(container, table);
    var filter = table.isPresent() ? FILTER_TABLE : "";
    var tables = tables(
        sql.rows(
            TABLES + filter + " ORDER BY c.relname",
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
        pairs(sql, SET_NULL_FKS + filter, params),
        pairsIfReadable(sql, USABLE_INDEXES + filter, params),
        stats(
            sql,
            STATS + (table.isPresent() ? " AND s.tablename OPERATOR(pg_catalog.=) ?" : ""),
            params,
            rows -> Optional.ofNullable(rows.getObject(3, OffsetDateTime.class))
                .map(OffsetDateTime::toInstant)));
    return candidates(
        tables,
        columns(
            sql,
            COLUMNS + filter + " ORDER BY c.relname, a.attnum",
            params,
            metadata,
            Optional::ofNullable));
  }

  @Override
  public <T> List<T> queryWithTimeout(Sql sql, String query, Duration timeout, Sql.Row<T> row)
      throws QueryException {
    if (timeout.isZero()) {
      return sql.rows(query, row);
    }
    long millis = Math.max(1L, timeout.toMillis());
    sql.execute("SET statement_timeout = " + millis);
    try {
      return sql.rows(query, row);
    } finally {
      resetTimeout(sql);
    }
  }

  private static void resetTimeout(Sql sql) {
    try {
      if (!sql.connection().isClosed()) {
        sql.ending("RESET statement_timeout");
      }
    } catch (SQLException | QueryException _) {
      // Connection is closed or unusable; nothing to reset.
    }
  }
}
