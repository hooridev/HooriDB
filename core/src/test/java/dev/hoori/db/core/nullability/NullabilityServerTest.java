package dev.hoori.db.core.nullability;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.hoori.db.core.TestServer;
import dev.hoori.db.core.catalog.Container;
import dev.hoori.db.core.catalog.Database;
import dev.hoori.db.core.catalog.Schema;
import dev.hoori.db.core.connect.Connector;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.definition.Sql;
import dev.hoori.db.core.log.Purpose;
import dev.hoori.db.core.query.QueryException;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Verifies {@link Nullability} against real PostgreSQL, MariaDB, and MySQL {@link TestServer}
 * containers: catalog filtering (domains, generated columns, views, partitions, SET NULL FKs,
 * usable vs invalid/invisible/partial/expression/hash indexes), statistics exclusion and override,
 * probe vs single-pass scan, empty tables, and per-statement server timeouts.
 */
class NullabilityServerTest {

  private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);

  private static String suffix() {
    return UUID.randomUUID().toString().substring(0, 8);
  }

  private static void execute(Connection connection, String... statements) throws SQLException {
    try (var statement = connection.createStatement()) {
      for (var sql : statements) {
        statement.execute(sql);
      }
    }
  }

  private static TableCandidate candidate(List<TableCandidate> list, String name) {
    return list.stream()
        .filter(t -> t.table().name().equals(name))
        .findFirst()
        .orElseThrow(() -> new AssertionError(name + " not in " + list));
  }

  private static ColumnInfo column(TableCandidate table, String name) {
    return table.columns().stream()
        .filter(c -> c.name().equals(name))
        .findFirst()
        .orElseThrow(() -> new AssertionError(name + " not in " + table.columns()));
  }

  private static Verdict verdict(TableOutcome outcome, String columnName) {
    return outcome.results().stream()
        .filter(r -> r.column().name().equals(columnName))
        .map(TableOutcome.ColumnResult::verdict)
        .findFirst()
        .orElseThrow(() -> new AssertionError(columnName + " not in " + outcome.results()));
  }

  @Test
  void postgreSqlChecksCatalogIndexesStatsProbeScanAndTimeout() throws Exception {
    var server = TestServer.of(Provider.POSTGRESQL);
    var provider = Provider.POSTGRESQL;
    var schema = new Schema(new Database(TestServer.DATABASE, false), "nulls_" + suffix(), false);
    var q = provider.quote(schema.name());
    try (var conn = Connector.open(
            server.profile(), TestServer.password(), server.driver(), CONNECT_TIMEOUT)
        .connection()) {
      execute(
          conn,
          "CREATE SCHEMA " + q,
          "CREATE DOMAIN " + q + ".req_text AS text NOT NULL",
          "CREATE TABLE " + q + ".parents (id int PRIMARY KEY)",
          "INSERT INTO " + q + ".parents VALUES (1)",
          "CREATE TABLE " + q + ".items ("
              + " id int PRIMARY KEY,"
              + " domain_nn " + q + ".req_text,"
              + " gen_col int GENERATED ALWAYS AS (id * 2) STORED,"
              + " parent_id int REFERENCES " + q + ".parents(id) ON DELETE SET NULL,"
              + " idx_clean text DEFAULT 'ok',"
              + " idx_dirty text,"
              + " partial_col text,"
              + " hash_col text,"
              + " expr_col text,"
              + " stats_col text,"
              + " probe_dirty text,"
              + " last_row_null text,"
              + " clean_scan text)",
          "CREATE INDEX ON " + q + ".items (idx_clean)",
          "CREATE INDEX ON " + q + ".items (idx_dirty)",
          "CREATE INDEX ON " + q + ".items (partial_col) WHERE partial_col IS NOT NULL",
          "CREATE INDEX ON " + q + ".items USING hash (hash_col)",
          "CREATE INDEX ON " + q + ".items ((lower(expr_col)))",
          "INSERT INTO " + q + ".items (id, domain_nn, parent_id, idx_clean, idx_dirty,"
              + " partial_col, hash_col, expr_col, stats_col, probe_dirty, last_row_null,"
              + " clean_scan) VALUES"
              + " (1, 'a', 1, 'a', 'a', 'a', 'a', 'a', NULL, 'a', 'a', 'a'),"
              + " (2, 'b', 1, 'b', 'b', 'b', 'b', 'b', 'b', 'b', 'b', 'b'),"
              + " (3, 'c', 1, 'c', 'c', 'c', 'c', 'c', 'c', 'c', 'c', 'c'),"
              + " (4, 'd', 1, 'd', 'd', 'd', 'd', 'd', 'd', 'd', 'd', 'd'),"
              + " (5, 'e', 1, 'e', 'e', 'e', 'e', 'e', 'e', 'e', 'e', 'e'),"
              + " (6, 'f', 1, 'f', 'f', 'f', 'f', 'f', 'f', 'f', 'f', 'f')",
          "ANALYZE " + q + ".items",
          // Introduce NULLs after ANALYZE so statistics only know about stats_col:
          // - probe_dirty is NULL in 4 of 7 rows, so any LIMIT 3 sample is guaranteed to hit one
          // - idx_dirty is caught via its B-tree index
          // - last_row_null is appended last, beyond LIMIT 3, so only the single-pass scan catches
          // it
          "UPDATE " + q + ".items SET probe_dirty = NULL WHERE id IN (1, 2, 3, 4)",
          "UPDATE " + q + ".items SET idx_dirty = NULL WHERE id = 2",
          "INSERT INTO " + q + ".items (id, domain_nn, parent_id, idx_clean, idx_dirty,"
              + " partial_col, hash_col, expr_col, stats_col, probe_dirty, last_row_null,"
              + " clean_scan) VALUES"
              + " (7, 'g', 1, 'g', 'g', 'g', 'g', 'g', 'g', 'g', NULL, 'g')",
          "CREATE TABLE " + q + ".empty_tbl (id int PRIMARY KEY, a text, b text)",
          "CREATE INDEX ON " + q + ".empty_tbl (a)",
          "CREATE VIEW " + q + ".items_view AS SELECT id, clean_scan FROM " + q + ".items",
          "CREATE TABLE " + q + ".events (id int NOT NULL, tag text) PARTITION BY RANGE (id)",
          "CREATE TABLE " + q + ".events_p1 PARTITION OF " + q
              + ".events FOR VALUES FROM (1) TO (10)",
          // A partition that is partitioned itself: its rows live one level further down.
          "CREATE TABLE " + q + ".events_p2 PARTITION OF " + q
              + ".events FOR VALUES FROM (10) TO (20) PARTITION BY RANGE (id)",
          "CREATE TABLE " + q + ".events_p2a PARTITION OF " + q
              + ".events_p2 FOR VALUES FROM (10) TO (20)",
          "INSERT INTO " + q + ".events VALUES (1, 'x'), (2, 'y'), (11, 'z')",
          "ANALYZE " + q + ".events");
      try {
        var tables = Nullability.list(conn, provider, schema, Optional.empty());
        var items = candidate(tables, "items");
        assertPostgreSqlCatalog(tables, items);

        // Check with probeLimit = 3 so probe sees rows 1..3 (catches probe_dirty) while
        // last_row_null (NULL only in row 7) must be caught by the single-pass scan.
        var options = new CheckOptions(Duration.ofSeconds(10), false, 3);
        assertPostgreSqlVerdicts(Nullability.check(conn, provider, items, options));

        // Backfill stats_col without re-running ANALYZE: ignoreStatistics = true proves NOT NULL.
        execute(conn, "UPDATE " + q + ".items SET stats_col = 'filled' WHERE stats_col IS NULL");
        var rechecked = Nullability.check(
            conn, provider, items, new CheckOptions(Duration.ofSeconds(10), true, 3));
        assertEquals(
            new Verdict.CouldBeNotNull(Verdict.CouldBeNotNull.Source.SCAN, OptionalLong.of(7)),
            verdict(rechecked, "stats_col"));

        // Empty table (with and without index) must report EmptyTable, never CouldBeNotNull.
        var emptyOutcome =
            Nullability.check(conn, provider, candidate(tables, "empty_tbl"), CheckOptions.DEFAULT);
        assertInstanceOf(Verdict.EmptyTable.class, verdict(emptyOutcome, "a"));
        assertInstanceOf(Verdict.EmptyTable.class, verdict(emptyOutcome, "b"));

        // A partitioned table is checked once, its estimates of its leaves at any depth; the
        // probe reads all 3 rows (< probeLimit) and proves SCAN.
        var events = candidate(tables, "events");
        assertEquals(OptionalLong.of(3), events.estimatedRows());
        assertTrue(events.estimatedBytes().orElse(0) > 0, events.toString());
        var eventsOutcome = Nullability.check(conn, provider, events, CheckOptions.DEFAULT);
        assertEquals(
            new Verdict.CouldBeNotNull(Verdict.CouldBeNotNull.Source.SCAN, OptionalLong.of(3)),
            verdict(eventsOutcome, "tag"));

        assertPostgreSqlTimeout(conn, provider);
      } finally {
        execute(conn, "DROP SCHEMA " + q + " CASCADE");
      }
    }
  }

  private static void assertPostgreSqlCatalog(List<TableCandidate> tables, TableCandidate items) {
    assertEquals(
        List.of("empty_tbl", "events", "items", "parents"),
        tables.stream().map(t -> t.table().name()).toList());
    var colNames = items.columns().stream().map(ColumnInfo::name).toList();
    assertFalse(colNames.contains("id"));
    assertFalse(colNames.contains("domain_nn"));
    assertFalse(colNames.contains("gen_col"));

    assertTrue(column(items, "parent_id").blockedByForeignKey());
    assertTrue(column(items, "idx_clean").hasUsableIndex());
    assertEquals(Optional.of("'ok'::text"), column(items, "idx_clean").defaultValue());
    assertTrue(column(items, "idx_dirty").hasUsableIndex());
    assertFalse(column(items, "partial_col").hasUsableIndex());
    assertFalse(column(items, "hash_col").hasUsableIndex());
    assertFalse(column(items, "expr_col").hasUsableIndex());
    assertTrue(column(items, "stats_col").statsNulls().isPresent());
  }

  private static void assertPostgreSqlVerdicts(TableOutcome outcome) {
    assertTrue(outcome.error().isEmpty());
    assertInstanceOf(Verdict.BlockedByForeignKey.class, verdict(outcome, "parent_id"));
    assertEquals(
        new Verdict.CouldBeNotNull(Verdict.CouldBeNotNull.Source.INDEX, OptionalLong.empty()),
        verdict(outcome, "idx_clean"));
    assertEquals(
        Verdict.HasNulls.Evidence.INDEX,
        assertInstanceOf(Verdict.HasNulls.class, verdict(outcome, "idx_dirty")).evidence());
    var statsVerdict = assertInstanceOf(Verdict.HasNulls.class, verdict(outcome, "stats_col"));
    assertEquals(Verdict.HasNulls.Evidence.STATISTICS, statsVerdict.evidence());
    assertTrue(statsVerdict.analyzedAt().isPresent());
    assertEquals(
        Verdict.HasNulls.Evidence.PROBE,
        assertInstanceOf(Verdict.HasNulls.class, verdict(outcome, "probe_dirty"))
            .evidence());
    var lastNull = assertInstanceOf(Verdict.HasNulls.class, verdict(outcome, "last_row_null"));
    assertEquals(Verdict.HasNulls.Evidence.SCAN, lastNull.evidence());
    assertEquals(OptionalLong.of(1), lastNull.nullCount());
    assertEquals(
        new Verdict.CouldBeNotNull(Verdict.CouldBeNotNull.Source.SCAN, OptionalLong.of(7)),
        verdict(outcome, "clean_scan"));
  }

  // The per-statement time limit ends a statement, and the next one runs without it.
  private static void assertPostgreSqlTimeout(Connection conn, Provider provider)
      throws QueryException {
    var sql = new Sql(conn, provider, Purpose.SEARCH);
    var nullability = provider.dialect().nullability();
    var timedOut = assertThrows(
        QueryException.class,
        () -> nullability.queryWithTimeout(
            sql, "SELECT pg_sleep(5)", Duration.ofMillis(100), rs -> rs.getObject(1)));
    assertTrue(Nullability.isTimeout(provider, timedOut));
    assertEquals(
        List.of(1),
        nullability.queryWithTimeout(sql, "SELECT 1", Duration.ZERO, rs -> rs.getInt(1)));
  }

  @Test
  void mySqlChecksCatalogVisibleIndexesHistogramsProbeScanAndTimeout() throws Exception {
    mySqlFamily(Provider.MYSQL);
  }

  @Test
  void mariaDbChecksCatalogIgnoredIndexesProbeScanAndTimeout() throws Exception {
    mySqlFamily(Provider.MARIADB);
  }

  private static void mySqlFamily(Provider provider) throws Exception {
    var server = TestServer.of(provider);
    var name = "nulls_" + suffix();
    Container database = new Database(name, false);
    var q = provider.quote(name);
    var root = server.profile().withUser("root");
    boolean isMySql = provider == Provider.MYSQL;
    try (var conn = Connector.open(
            root, ("root-" + TestServer.PASSWORD).toCharArray(), server.driver(), CONNECT_TIMEOUT)
        .connection()) {
      execute(
          conn,
          "CREATE DATABASE " + q,
          "CREATE TABLE " + q + ".parents (id int PRIMARY KEY)",
          "INSERT INTO " + q + ".parents VALUES (1)",
          "CREATE TABLE " + q + ".items ("
              + " id int PRIMARY KEY,"
              + " gen_col int GENERATED ALWAYS AS (id * 2) STORED,"
              + " parent_id int,"
              + " idx_clean varchar(20) DEFAULT 'ok',"
              + " idx_dirty varchar(20),"
              + " hidden_idx varchar(20),"
              + " hist_col varchar(20),"
              + " probe_dirty varchar(20),"
              + " last_row_null varchar(20),"
              + " clean_scan varchar(20),"
              // An expression default, which MySQL marks DEFAULT_GENERATED, is no generated column.
              + " stamped timestamp NULL DEFAULT CURRENT_TIMESTAMP,"
              + " CONSTRAINT fk_parent FOREIGN KEY (parent_id) REFERENCES "
              + q
              + ".parents(id) ON DELETE SET NULL)",
          "CREATE INDEX idx_c ON " + q + ".items (idx_clean)",
          "CREATE INDEX idx_d ON " + q + ".items (idx_dirty)",
          isMySql
              ? "CREATE INDEX idx_h ON " + q + ".items (hidden_idx) INVISIBLE"
              : "CREATE INDEX idx_h ON " + q + ".items (hidden_idx) IGNORED",
          "INSERT INTO " + q + ".items (id, parent_id, idx_clean, idx_dirty, hidden_idx,"
              + " hist_col, probe_dirty, last_row_null, clean_scan) VALUES"
              + " (1, 1, 'a', 'a', 'a', NULL, NULL, 'a', 'a'),"
              + " (2, 1, 'b', NULL, 'b', 'b', 'b', 'b', 'b'),"
              + " (3, 1, 'c', 'c', 'c', 'c', 'c', 'c', 'c'),"
              + " (4, 1, 'd', 'd', 'd', 'd', 'd', 'd', 'd'),"
              + " (5, 1, 'e', 'e', 'e', 'e', 'e', 'e', 'e'),"
              + " (6, 1, 'f', 'f', 'f', 'f', 'f', NULL, 'f')",
          "CREATE TABLE " + q + ".empty_tbl (id int PRIMARY KEY, a varchar(20), b varchar(20))",
          "CREATE INDEX idx_empty ON " + q + ".empty_tbl (a)",
          "CREATE VIEW " + q + ".items_view AS SELECT id, clean_scan FROM " + q + ".items");
      if (isMySql) {
        execute(conn, "ANALYZE TABLE " + q + ".items UPDATE HISTOGRAM ON hist_col");
      } else {
        execute(conn, "CREATE SEQUENCE " + q + ".seq_one");
      }
      try {
        var tables = Nullability.list(conn, provider, database, Optional.empty());
        assertEquals(
            List.of("empty_tbl", "items", "parents"),
            tables.stream().map(t -> t.table().name()).toList());

        var items = candidate(tables, "items");
        var colNames = items.columns().stream().map(ColumnInfo::name).toList();
        assertFalse(colNames.contains("id"));
        assertFalse(colNames.contains("gen_col"));

        assertTrue(column(items, "parent_id").blockedByForeignKey());
        assertTrue(column(items, "idx_clean").hasUsableIndex());
        assertTrue(column(items, "idx_dirty").hasUsableIndex());
        // Invisible (MySQL) / Ignored (MariaDB) index must NOT be treated as usable.
        assertFalse(column(items, "hidden_idx").hasUsableIndex());
        assertTrue(column(items, "idx_clean").defaultValue().isPresent());
        assertTrue(column(items, "clean_scan").defaultValue().isEmpty());
        assertTrue(column(items, "stamped").defaultValue().isPresent());
        if (isMySql) {
          assertTrue(column(items, "hist_col").statsNulls().isPresent());
        }

        var options = new CheckOptions(Duration.ofSeconds(10), false, 3);
        var outcome = Nullability.check(conn, provider, items, options);
        assertTrue(outcome.error().isEmpty());
        assertInstanceOf(Verdict.BlockedByForeignKey.class, verdict(outcome, "parent_id"));
        assertEquals(
            new Verdict.CouldBeNotNull(Verdict.CouldBeNotNull.Source.INDEX, OptionalLong.empty()),
            verdict(outcome, "idx_clean"));
        assertEquals(
            Verdict.HasNulls.Evidence.INDEX,
            assertInstanceOf(Verdict.HasNulls.class, verdict(outcome, "idx_dirty"))
                .evidence());
        assertEquals(
            new Verdict.CouldBeNotNull(Verdict.CouldBeNotNull.Source.SCAN, OptionalLong.of(6)),
            verdict(outcome, "hidden_idx"));
        assertEquals(
            Verdict.HasNulls.Evidence.PROBE,
            assertInstanceOf(Verdict.HasNulls.class, verdict(outcome, "probe_dirty"))
                .evidence());
        var lastNull = assertInstanceOf(Verdict.HasNulls.class, verdict(outcome, "last_row_null"));
        assertEquals(Verdict.HasNulls.Evidence.SCAN, lastNull.evidence());
        assertEquals(OptionalLong.of(1), lastNull.nullCount());
        assertEquals(
            new Verdict.CouldBeNotNull(Verdict.CouldBeNotNull.Source.SCAN, OptionalLong.of(6)),
            verdict(outcome, "clean_scan"));
        assertEquals(
            new Verdict.CouldBeNotNull(Verdict.CouldBeNotNull.Source.SCAN, OptionalLong.of(6)),
            verdict(outcome, "stamped"));

        if (isMySql) {
          var histVerdict = assertInstanceOf(Verdict.HasNulls.class, verdict(outcome, "hist_col"));
          assertEquals(Verdict.HasNulls.Evidence.STATISTICS, histVerdict.evidence());
          execute(conn, "UPDATE " + q + ".items SET hist_col = 'filled' WHERE hist_col IS NULL");
          var rechecked = Nullability.check(
              conn, provider, items, new CheckOptions(Duration.ofSeconds(10), true, 3));
          assertEquals(
              new Verdict.CouldBeNotNull(Verdict.CouldBeNotNull.Source.SCAN, OptionalLong.of(6)),
              verdict(rechecked, "hist_col"));
        }

        // Empty table reports EmptyTable.
        var emptyOutcome =
            Nullability.check(conn, provider, candidate(tables, "empty_tbl"), CheckOptions.DEFAULT);
        assertInstanceOf(Verdict.EmptyTable.class, verdict(emptyOutcome, "a"));
        assertInstanceOf(Verdict.EmptyTable.class, verdict(emptyOutcome, "b"));

        // Per-statement server timeout works without mutating session state.
        var sql = new Sql(conn, provider, Purpose.SEARCH);
        var timedOut = assertThrows(
            QueryException.class,
            () -> provider
                .dialect()
                .nullability()
                .queryWithTimeout(
                    sql,
                    "SELECT SLEEP(5) FROM " + q + ".items",
                    Duration.ofMillis(100),
                    rs -> rs.getInt(1)));
        assertTrue(Nullability.isTimeout(provider, timedOut));
      } finally {
        execute(conn, "DROP DATABASE " + q);
      }
    }
  }
}
