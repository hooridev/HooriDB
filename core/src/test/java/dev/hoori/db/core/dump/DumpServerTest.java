package dev.hoori.db.core.dump;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import dev.hoori.db.core.TestServer;
import dev.hoori.db.core.catalog.Container;
import dev.hoori.db.core.catalog.Database;
import dev.hoori.db.core.catalog.Schema;
import dev.hoori.db.core.connect.ConnectionException;
import dev.hoori.db.core.connect.Connector;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.definition.Item;
import dev.hoori.db.core.definition.Listed;
import dev.hoori.db.core.query.QueryException;
import dev.hoori.db.core.sql.Statements;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * An export of each provider's real server, read back into an empty database statement by
 * statement as its text splits, gives the same objects, definitions and rows.
 */
class DumpServerTest {

  private static final Duration TIMEOUT = Duration.ofSeconds(10);

  // What PostgreSQL's catalog tells of the objects of public: relations, columns, indexes with
  // whether they are valid, constraints, views, routines, triggers and sequences.
  private static final List<String> POSTGRESQL_FACTS =
      List.of("""
      SELECT c.relname, c.relkind, c.relpersistence, c.relispartition,
        pg_catalog.pg_get_expr(c.relpartbound, c.oid), c.reloptions::text,
        pg_catalog.obj_description(c.oid, 'pg_class'), c.relrowsecurity, c.relforcerowsecurity,
        c.relispopulated
      FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
      WHERE n.nspname = 'public' AND c.relkind IN ('r', 'p', 'v', 'm', 'S') ORDER BY 1""", """
      SELECT c.relname, a.attname, pg_catalog.format_type(a.atttypid, a.atttypmod), a.attnotnull,
        pg_catalog.pg_get_expr(d.adbin, d.adrelid), a.attidentity, a.attgenerated, a.attislocal,
        a.attcollation, pg_catalog.col_description(c.oid, a.attnum)
      FROM pg_catalog.pg_attribute a JOIN pg_catalog.pg_class c ON c.oid = a.attrelid
      JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
      LEFT JOIN pg_catalog.pg_attrdef d ON d.adrelid = a.attrelid AND d.adnum = a.attnum
      WHERE n.nspname = 'public' AND c.relkind IN ('r', 'p', 'v', 'm') AND a.attnum > 0
      AND NOT a.attisdropped ORDER BY c.relname, a.attnum""", """
      SELECT t.relname, (SELECT pg_catalog.count(*) FROM pg_catalog.pg_index o
        WHERE o.indrelid = t.oid), ic.relname, i.indisvalid, i.indisunique, i.indisprimary,
        pg_catalog.pg_get_indexdef(i.indexrelid)
      FROM pg_catalog.pg_index i JOIN pg_catalog.pg_class ic ON ic.oid = i.indexrelid
      JOIN pg_catalog.pg_class t ON t.oid = i.indrelid
      JOIN pg_catalog.pg_namespace n ON n.oid = t.relnamespace
      WHERE n.nspname = 'public' ORDER BY 1, 3""", """
      SELECT t.relname, co.conname, co.contype, co.conislocal, co.coninhcount,
        co.convalidated, pg_catalog.pg_get_constraintdef(co.oid)
      FROM pg_catalog.pg_constraint co JOIN pg_catalog.pg_class t ON t.oid = co.conrelid
      JOIN pg_catalog.pg_namespace n ON n.oid = t.relnamespace
      WHERE n.nspname = 'public' AND (co.contype <> 'n' OR NOT co.convalidated)
      ORDER BY 1, 2""", """
      SELECT c.relname, pg_catalog.pg_get_viewdef(c.oid)
      FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
      WHERE n.nspname = 'public' AND c.relkind IN ('v', 'm') ORDER BY 1""", """
      SELECT p.proname, pg_catalog.pg_get_function_identity_arguments(p.oid),
        pg_catalog.pg_get_functiondef(p.oid), pg_catalog.obj_description(p.oid, 'pg_proc')
      FROM pg_catalog.pg_proc p JOIN pg_catalog.pg_namespace n ON n.oid = p.pronamespace
      WHERE n.nspname = 'public' ORDER BY 1, 2""", """
      SELECT c.relname, t.tgname, pg_catalog.pg_get_triggerdef(t.oid), t.tgenabled
      FROM pg_catalog.pg_trigger t JOIN pg_catalog.pg_class c ON c.oid = t.tgrelid
      JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
      WHERE n.nspname = 'public' AND NOT t.tgisinternal ORDER BY 1, 2""", """
      SELECT sequencename, data_type, start_value, min_value, max_value, increment_by, cycle,
        cache_size, last_value
      FROM pg_catalog.pg_sequences WHERE schemaname = 'public' ORDER BY 1""", """
      SELECT tablename, policyname, permissive, roles::text, cmd, qual, with_check
      FROM pg_catalog.pg_policies WHERE schemaname = 'public' ORDER BY 1, 2""");

  // What information_schema of MariaDB and MySQL tells of the objects of the database.
  private static final List<String> MYSQL_FACTS = List.of("""
      SELECT TABLE_NAME, TABLE_TYPE, ENGINE, TABLE_COLLATION, TABLE_COMMENT
      FROM information_schema.TABLES WHERE TABLE_SCHEMA = ? ORDER BY 1""", """
      SELECT TABLE_NAME, COLUMN_NAME, ORDINAL_POSITION, COLUMN_DEFAULT, IS_NULLABLE, COLUMN_TYPE,
        CHARACTER_SET_NAME, COLLATION_NAME, COLUMN_KEY, EXTRA, COLUMN_COMMENT,
        GENERATION_EXPRESSION
      FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = ? ORDER BY 1, 3""", """
      SELECT TABLE_NAME, INDEX_NAME, SEQ_IN_INDEX, COLUMN_NAME, NON_UNIQUE, INDEX_TYPE, SUB_PART,
        COLLATION, NULLABLE
      FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = ? ORDER BY 1, 2, 3""", """
      SELECT CONSTRAINT_NAME, TABLE_NAME, REFERENCED_TABLE_NAME, UPDATE_RULE, DELETE_RULE
      FROM information_schema.REFERENTIAL_CONSTRAINTS WHERE CONSTRAINT_SCHEMA = ? ORDER BY 1""", """
      SELECT TABLE_NAME, VIEW_DEFINITION, CHECK_OPTION, IS_UPDATABLE, SECURITY_TYPE
      FROM information_schema.VIEWS WHERE TABLE_SCHEMA = ? ORDER BY 1""", """
      SELECT ROUTINE_NAME, ROUTINE_TYPE, DTD_IDENTIFIER, ROUTINE_DEFINITION, IS_DETERMINISTIC,
        SQL_DATA_ACCESS, SECURITY_TYPE, SQL_MODE, ROUTINE_COMMENT
      FROM information_schema.ROUTINES WHERE ROUTINE_SCHEMA = ? ORDER BY 1""", """
      SELECT TRIGGER_NAME, EVENT_MANIPULATION, EVENT_OBJECT_TABLE, ACTION_ORDER, ACTION_STATEMENT,
        ACTION_TIMING, SQL_MODE
      FROM information_schema.TRIGGERS WHERE TRIGGER_SCHEMA = ? ORDER BY 1""");

  @TempDir
  Path folder;

  @ParameterizedTest
  @MethodSource("dev.hoori.db.core.TestServer#sql")
  void aDumpReadBackGivesTheSameObjectsDefinitionsAndRows(Provider provider) throws Exception {
    try (var databases = new Databases(provider)) {
      var file = folder.resolve("dump.sql");
      // With the keys checked, which tables that refer to each other drop despite.
      var options = new Dump.Options(true, false, 2, true, false, true);
      var written = export(databases, Dump.Content.STRUCTURE_AND_DATA, options, file, l -> true);
      assertTrue(written.rows() > 0, written.toString());
      var text = Files.readString(file);
      // MyISAM keeps no snapshot, which the heading says of its tables.
      var heading = text.lines().findFirst().orElseThrow();
      assertEquals(provider == Provider.POSTGRESQL, heading.endsWith(", in one snapshot"), heading);
      if (provider != Provider.POSTGRESQL) {
        assertTrue(
            heading.endsWith(
                " but for the rows of grouped, plain, whose engine keeps no transactions"),
            heading);
      }
      // Named without their database, so that it reads into another.
      assertFalse(
          text.lines().filter(l -> !l.startsWith("--")).anyMatch(l -> l.contains(databases.source)),
          text);
      // Twice, as what it drops goes first.
      databases.run(text);
      databases.run(text);
      databases.assertSame();
      try (var files = Files.list(folder)) {
        assertEquals(List.of(file), files.toList(), "Nothing else is left");
      }
    }
  }

  @ParameterizedTest
  @MethodSource("dev.hoori.db.core.TestServer#sql")
  void theServersOwnClientReadsItBackAlike(Provider provider) throws Exception {
    try (var databases = new Databases(provider)) {
      var file = folder.resolve("client.sql");
      // Keys right after the tables, but those of the circle of parent and child, which follow the
      // rows, checked.
      var options = new Dump.Options(false, false, 3, true, false, false);
      export(databases, Dump.Content.STRUCTURE_AND_DATA, options, file, l -> true);
      var ran = TestServer.of(provider).client(file, databases.target);
      assertEquals(0, ran.getExitCode(), ran.getStdout() + ran.getStderr());
      databases.assertSame();
    }
  }

  @ParameterizedTest
  @MethodSource("dev.hoori.db.core.TestServer#sql")
  void theStructureAndTheDataGoApartAndTogetherGiveTheSame(Provider provider) throws Exception {
    try (var databases = new Databases(provider)) {
      var structure = folder.resolve("structure.sql");
      var data = folder.resolve("data.sql");
      // Keys right after the tables, checked, with the rows in the order they refer to each other,
      // but those of the circle of parent and child, which no order suits.
      var options = new Dump.Options(false, false, 100, false, false, false);
      export(databases, Dump.Content.STRUCTURE, options, structure, l -> true);
      // MariaDB and MySQL cannot keep a trigger from firing for the rows, which a test below shows
      // the export refuse: the data alone go while the table has none, and it comes back after.
      var mysql = provider != Provider.POSTGRESQL;
      if (mysql) {
        databases.inSource("DROP TRIGGER parent_none");
      }
      export(databases, Dump.Content.DATA, options, data, l -> true);
      if (mysql) {
        databases.inSource(MYSQL_TRIGGER);
      }
      assertFalse(Files.readString(structure).contains("INSERT INTO"));
      assertFalse(Files.readString(data).contains("CREATE TABLE"));
      // Of the data alone, a materialized view's refresh goes where it holds rows, which the
      // listing tells as it does a table's and a sequence's.
      try (var connection = databases.open(databases.source)) {
        var withData = Dump.list(connection, provider, databases.container()).stream()
            .filter(Listed::data)
            .map(l -> l.item().name())
            .toList();
        assertTrue(withData.contains("parent"), withData.toString());
        assertFalse(withData.contains("z_base"), withData.toString());
        if (provider == Provider.POSTGRESQL) {
          assertTrue(withData.containsAll(List.of("counted", "counter")), withData.toString());
          assertFalse(withData.contains("never_read"), withData.toString());
        }
      }
      databases.run(Files.readString(structure));
      assertEquals(0, databases.rows(databases.target, "parent").size());
      databases.run(Files.readString(data));
      databases.assertSame();
    }
  }

  @ParameterizedTest
  @MethodSource("dev.hoori.db.core.TestServer#sql")
  void aGrandchildsValidatedCopyOfACheckNotEnforcedComesBackValidated(Provider provider)
      throws Exception {
    assumeTrue(provider == Provider.POSTGRESQL, "Only PostgreSQL has CHECKs not enforced");
    try (var databases = new Databases(provider)) {
      // A child's copy, enforced but not valid over a row it refuses, inherited now only from a
      // CHECK not enforced; and its child's copy, validated. Of the data alone, the child's copy
      // goes in again as its own.
      for (var sql : List.of(
          "CREATE TABLE lax_root (v integer CONSTRAINT lax_positive CHECK (v > 0) NOT ENFORCED)",
          "CREATE TABLE strict_root (v integer)",
          "CREATE TABLE loose_heir () INHERITS (strict_root)",
          "CREATE TABLE loose_heir_child () INHERITS (loose_heir)",
          "INSERT INTO loose_heir VALUES (-1)",
          "INSERT INTO loose_heir_child VALUES (1)",
          "ALTER TABLE strict_root ADD CONSTRAINT lax_positive CHECK (v > 0) NOT VALID",
          "ALTER TABLE loose_heir_child VALIDATE CONSTRAINT lax_positive",
          "ALTER TABLE loose_heir INHERIT lax_root",
          "ALTER TABLE loose_heir NO INHERIT strict_root")) {
        databases.inSource(sql);
      }
      var file = folder.resolve("dump.sql");
      var options = new Dump.Options(true, false, 2, true, false, true);
      export(databases, Dump.Content.STRUCTURE_AND_DATA, options, file, l -> true);
      databases.run(Files.readString(file));
      databases.assertSame();
    }
  }

  @ParameterizedTest
  @MethodSource("dev.hoori.db.core.TestServer#sql")
  void aChildExportedAloneKeepsTheChecksItEnforcesUnderAParentThatDoesNot(Provider provider)
      throws Exception {
    assumeTrue(provider == Provider.POSTGRESQL, "Only PostgreSQL has CHECKs not enforced");
    try (var databases = new Databases(provider)) {
      var parent = folder.resolve("parent.sql");
      var children = folder.resolve("children.sql");
      var options = new Dump.Options(true, false, 2, true, false, true);
      export(
          databases,
          Dump.Content.STRUCTURE_AND_DATA,
          options,
          parent,
          l -> l.item().name().equals("lax_parent"));
      export(
          databases,
          Dump.Content.STRUCTURE_AND_DATA,
          options,
          children,
          l -> l.item().name().startsWith("enforced_heir"));
      databases.run(Files.readString(parent));
      databases.run(Files.readString(children));
      // Of the data alone, the parent's CHECK not enforced stays, and its children's copies too.
      var data = folder.resolve("data.sql");
      export(
          databases, Dump.Content.DATA, options, data, l -> l.item().name().equals("lax_parent"));
      assertFalse(Files.readString(data).contains("enforced_heir"), Files.readString(data));
      var facts = """
          SELECT c.relname, a.attname, a.attislocal, a.attinhcount, co.conname, co.conislocal,
            co.coninhcount, co.convalidated, pg_catalog.pg_get_constraintdef(co.oid)
          FROM pg_catalog.pg_class c
          LEFT JOIN pg_catalog.pg_attribute a ON a.attrelid = c.oid AND a.attnum > 0
          LEFT JOIN pg_catalog.pg_constraint co
            ON co.conrelid = c.oid AND co.contype = 'c' AND co.conkey[1] = a.attnum
          WHERE c.relname LIKE 'enforced_heir%' AND c.relkind = 'r'
          AND c.relnamespace = 'public'::pg_catalog.regnamespace
          ORDER BY 1, 2, 5""";
      try (var from = databases.open(databases.source);
          var to = databases.open(databases.target)) {
        assertEquals(lines(from, facts), lines(to, facts));
        for (var table : List.of("enforced_heir", "enforced_heir_child")) {
          assertEquals(databases.rows(from, table), databases.rows(to, table));
        }
      }
    }
  }

  private static List<String> lines(Connection connection, String sql) throws SQLException {
    var lines = new ArrayList<String>();
    try (var statement = connection.createStatement();
        var rows = statement.executeQuery(sql)) {
      var columns = rows.getMetaData().getColumnCount();
      while (rows.next()) {
        var line = new StringBuilder();
        for (var i = 1; i <= columns; i++) {
          line.append(rows.getString(i)).append(' ');
        }
        lines.add(line.toString());
      }
    }
    return lines;
  }

  @ParameterizedTest
  @MethodSource("dev.hoori.db.core.TestServer#sql")
  void theDataAloneOfATableWithTriggersIsRefusedWhereTheyCannotBeKeptFromFiring(Provider provider)
      throws Exception {
    assumeTrue(provider != Provider.POSTGRESQL, "PostgreSQL turns them off for the rows");
    try (var databases = new Databases(provider)) {
      var file = folder.resolve("triggered.sql");
      var refused = assertThrows(
          QueryException.class,
          () -> export(databases, Dump.Content.DATA, Dump.Options.DEFAULT, file, l -> true));
      assertEquals(QueryException.Failure.OTHER, refused.failure());
      assertTrue(refused.detail().contains("parent"), refused.detail());
      assertFalse(Files.exists(file));
    }
  }

  @ParameterizedTest
  @MethodSource("dev.hoori.db.core.TestServer#sql")
  void aFailedOrCancelledDumpLeavesTheChosenFileAsItWas(Provider provider) throws Exception {
    try (var databases = new Databases(provider)) {
      var file = folder.resolve("kept.sql");
      Files.writeString(file, "before");
      var database = new Database(databases.source, false);
      var gone = Item.of(databases.container(), Item.Kind.TABLE, "no_such_table");
      var choice = new Dump.Choice(
          database, List.of(gone), Dump.Content.STRUCTURE_AND_DATA, Dump.Options.DEFAULT);
      try (var connection = databases.open(databases.source)) {
        var failed = assertThrows(
            QueryException.class,
            () -> Dump.write(connection, provider, choice, file, (item, rows) -> {}));
        assertEquals(QueryException.Failure.NOT_FOUND, failed.failure());
        var listed = Dump.list(connection, provider, databases.container());
        var all = new Dump.Choice(
            database,
            listed.stream().map(Listed::item).toList(),
            Dump.Content.STRUCTURE_AND_DATA,
            Dump.Options.DEFAULT);
        Thread.currentThread().interrupt();
        try {
          var cancelled = assertThrows(
              QueryException.class,
              () -> Dump.write(connection, provider, all, file, (item, rows) -> {}));
          assertEquals(QueryException.Failure.CANCELLED, cancelled.failure());
        } finally {
          Thread.interrupted();
        }
        // Whole, the file still waits to be let take the chosen one's place.
        var refused = assertThrows(
            QueryException.class,
            () -> Dump.write(connection, provider, all, file, new Dump.Progress() {
              @Override
              public void at(Item item, long rows) {
                // Nothing to show.
              }

              @Override
              public boolean replacing() {
                return false;
              }
            }));
        assertEquals(QueryException.Failure.CANCELLED, refused.failure());
      }
      assertEquals("before", Files.readString(file));
      try (var files = Files.list(folder)) {
        assertEquals(List.of(file), files.toList());
      }
    }
  }

  @ParameterizedTest
  @MethodSource("dev.hoori.db.core.TestServer#sql")
  void aSessionWithAnsiQuotesExportsAlikeAndKeepsItsMode(Provider provider) throws Exception {
    assumeTrue(provider != Provider.POSTGRESQL, "Only MariaDB and MySQL have ANSI_QUOTES");
    try (var databases = new Databases(provider)) {
      var file = folder.resolve("ansi.sql");
      var mode = new String[1];
      export(
          databases,
          Dump.Content.STRUCTURE_AND_DATA,
          Dump.Options.DEFAULT,
          file,
          l -> true,
          connection -> {
            execute(
                connection, "SET SESSION sql_mode = CONCAT(@@SESSION.sql_mode, ',ANSI_QUOTES')");
            mode[0] = sqlMode(connection);
          },
          connection -> assertEquals(mode[0], sqlMode(connection)));
      assertTrue(mode[0].contains("ANSI_QUOTES"), mode[0]);
      databases.run(Files.readString(file));
      databases.assertSame();
    }
  }

  private static String sqlMode(Connection connection) throws SQLException {
    try (var statement = connection.createStatement();
        var result = statement.executeQuery("SELECT @@SESSION.sql_mode")) {
      result.next();
      return result.getString(1);
    }
  }

  @ParameterizedTest
  @MethodSource("dev.hoori.db.core.TestServer#sql")
  void largeRowsGoInInsertsOfABoundedSize(Provider provider) throws Exception {
    try (var databases = new Databases(provider)) {
      try (var connection = databases.open(databases.source)) {
        var binary = provider == Provider.POSTGRESQL ? "bytea" : "longblob";
        execute(connection, "CREATE TABLE big (id integer PRIMARY KEY, b " + binary + ")");
        for (var id = 1; id <= 5; id++) {
          // 400 KB a row, written as twice as many hexadecimal digits.
          var bytes = "'00ff" + id + "00a'";
          execute(
              connection,
              provider == Provider.POSTGRESQL
                  ? "INSERT INTO big SELECT " + id + ", pg_catalog.decode(pg_catalog.repeat("
                      + bytes + ", 100000), 'hex')"
                  : "INSERT INTO big VALUES (" + id + ", REPEAT(UNHEX(" + bytes + "), 100000))");
        }
      }
      var file = folder.resolve("big.sql");
      export(
          databases,
          Dump.Content.STRUCTURE_AND_DATA,
          Dump.Options.DEFAULT,
          file,
          l -> l.item().name().equals("big"));
      var text = Files.readString(file);
      var inserts = Statements.split(text, provider).stream()
          .map(st -> text.substring(st.start(), st.end()))
          .filter(sql -> sql.startsWith("INSERT INTO"))
          .toList();
      // Each past the bound by its last row at most: two rows each, the last alone.
      assertEquals(
          3, inserts.size(), inserts.stream().map(String::length).toList().toString());
      for (var insert : inserts) {
        assertTrue(insert.length() < Dump.INSERT_SIZE + 900_000, String.valueOf(insert.length()));
      }
      databases.run(text);
      assertEquals(
          databases.rows(databases.source, "big"), databases.rows(databases.target, "big"));
    }
  }

  @ParameterizedTest
  @MethodSource("dev.hoori.db.core.TestServer#sql")
  void theTablesExportedCannotBeChangedByOthersUntilTheExportEnds(Provider provider)
      throws Exception {
    assumeTrue(provider == Provider.POSTGRESQL, "Only PostgreSQL's snapshot keeps DDL out");
    try (var databases = new Databases(provider);
        var other = databases.open(databases.source)) {
      execute(other, "SET lock_timeout = '200ms'");
      var refused = new ArrayList<String>();
      var file = folder.resolve("locked.sql");
      try (var connection = databases.open(databases.source)) {
        var listed = Dump.list(connection, provider, databases.container());
        var choice = new Dump.Choice(
            new Database(databases.source, false),
            listed.stream().map(Listed::item).toList(),
            Dump.Content.STRUCTURE_AND_DATA,
            Dump.Options.DEFAULT);
        Dump.write(connection, provider, choice, file, (item, rows) -> {
          if (refused.isEmpty()) {
            for (var sql :
                List.of("TRUNCATE child, parent", "ALTER TABLE typed ADD late integer")) {
              try {
                execute(other, sql);
              } catch (SQLException e) {
                refused.add(e.getSQLState());
              }
            }
          }
        });
      }
      assertEquals(List.of("55P03", "55P03"), refused);
      databases.run(Files.readString(file));
      databases.assertSame();
      // One that holds a table already makes the export fail, and says why, after a wait
      // shortened from the ten seconds the app ships.
      PostgreSqlDump.lockWait = Duration.ofSeconds(1);
      try {
        heldTableFailsTheExport(databases, other, provider, file);
      } finally {
        PostgreSqlDump.lockWait = PostgreSqlDump.LOCK_WAIT;
      }
    }
  }

  @ParameterizedTest
  @MethodSource("dev.hoori.db.core.TestServer#sql")
  void anExportWaitsForNoLockOnATableItDoesNotWrite(Provider provider) throws Exception {
    assumeTrue(provider == Provider.POSTGRESQL, "Only PostgreSQL's export locks its tables");
    try (var databases = new Databases(provider);
        var other = databases.open(databases.source);
        var executor = Executors.newSingleThreadExecutor()) {
      var file = folder.resolve("unlocked.sql");
      var choice = new Dump.Choice(
          new Database(databases.source, false),
          List.of(Item.of(databases.container(), Item.Kind.TABLE, "parent")),
          Dump.Content.STRUCTURE_AND_DATA,
          Dump.Options.DEFAULT);
      execute(other, "BEGIN");
      execute(other, "LOCK TABLE scratch IN ACCESS EXCLUSIVE MODE");
      try (var connection = databases.open(databases.source)) {
        var written = executor.submit(
            () -> Dump.write(connection, provider, choice, file, (item, rows) -> {}));
        try {
          assertEquals(3, written.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS).rows());
        } finally {
          execute(other, "ROLLBACK");
        }
      }
    }
  }

  private static void heldTableFailsTheExport(
      Databases databases, Connection other, Provider provider, Path file) throws Exception {
    execute(other, "BEGIN");
    execute(other, "LOCK TABLE parent IN ACCESS EXCLUSIVE MODE");
    try (var connection = databases.open(databases.source)) {
      var choice = new Dump.Choice(
          new Database(databases.source, false),
          List.of(Item.of(databases.container(), Item.Kind.TABLE, "parent")),
          Dump.Content.STRUCTURE_AND_DATA,
          Dump.Options.DEFAULT);
      var failed = assertThrows(
          QueryException.class,
          () -> Dump.write(connection, provider, choice, file, (item, rows) -> {}));
      assertTrue(failed.detail().contains("Another session"), failed.detail());
      assertTrue(failed.detail().contains("within 1 seconds"), failed.detail());
    } finally {
      execute(other, "ROLLBACK");
    }
  }

  @ParameterizedTest
  @MethodSource("dev.hoori.db.core.TestServer#sql")
  void aTableRefilledWhileTheExportWaitsForItGoesWithItsNewRows(Provider provider)
      throws Exception {
    assumeTrue(provider == Provider.POSTGRESQL, "Only PostgreSQL's export locks its tables");
    try (var databases = new Databases(provider);
        var other = databases.open(databases.source);
        var executor = Executors.newSingleThreadExecutor()) {
      var file = folder.resolve("refilled.sql");
      var choice = new Dump.Choice(
          new Database(databases.source, false),
          List.of(Item.of(databases.container(), Item.Kind.TABLE, "scratch")),
          Dump.Content.DATA,
          Dump.Options.DEFAULT);
      execute(other, "BEGIN");
      execute(other, "TRUNCATE scratch");
      execute(other, "INSERT INTO scratch VALUES ('refilled')");
      try (var connection = databases.open(databases.source)) {
        var written = executor.submit(
            () -> Dump.write(connection, provider, choice, file, (item, rows) -> {}));
        // Committed once the export waits for the table, before its snapshot; each look is a
        // round trip to the server.
        var until = System.nanoTime() + TIMEOUT.toNanos();
        while (!waitsForALock(other)) {
          assertTrue(System.nanoTime() < until, "The export never waited for the table");
        }
        execute(other, "COMMIT");
        assertEquals(1, written.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS).rows());
      }
      var text = Files.readString(file);
      assertTrue(text.contains("'refilled'"), text);
    }
  }

  private static boolean waitsForALock(Connection connection) throws SQLException {
    try (var statement = connection.createStatement();
        var result = statement.executeQuery("""
            SELECT count(*) FROM pg_catalog.pg_locks l JOIN pg_catalog.pg_database d
              ON d.oid = l.database
            WHERE NOT l.granted AND d.datname = pg_catalog.current_database()""")) {
      result.next();
      return result.getLong(1) > 0;
    }
  }

  /** What a test does with the connection that exports, before and after the export. */
  interface Session {
    void on(Connection connection) throws Exception;
  }

  private static Dump.Written export(
      Databases databases,
      Dump.Content content,
      Dump.Options options,
      Path file,
      Predicate<Listed> chosen)
      throws Exception {
    return export(databases, content, options, file, chosen, c -> {}, c -> {});
  }

  private static Dump.Written export(
      Databases databases,
      Dump.Content content,
      Dump.Options options,
      Path file,
      Predicate<Listed> chosen,
      Session before,
      Session after)
      throws Exception {
    try (var connection = databases.open(databases.source)) {
      before.on(connection);
      var listed = Dump.list(connection, databases.provider, databases.container());
      var kinds = listed.stream().map(l -> l.item().kind()).distinct().toList();
      // Of each kind, but triggers where the data alone go without them.
      var some = new ArrayList<>(
          List.of(Item.Kind.TABLE, Item.Kind.VIEW, Item.Kind.FUNCTION, Item.Kind.PROCEDURE));
      if (content.includesStructure()) {
        some.add(Item.Kind.TRIGGER);
      }
      assertTrue(kinds.containsAll(some), listed.toString());
      var items = listed.stream().filter(chosen).map(Listed::item).toList();
      var steps = new ArrayList<Item>();
      var choice = new Dump.Choice(new Database(databases.source, false), items, content, options);
      var written = Dump.write(connection, databases.provider, choice, file, (item, rows) -> {
        if (steps.isEmpty() || !steps.getLast().equals(item)) {
          steps.add(item);
        }
      });
      assertFalse(steps.isEmpty());
      after.on(connection);
      return written;
    }
  }

  // A database of objects and rows, and an empty one to read its export into, on the provider's
  // server, as a user who may create both and what goes into them; dropped at the end.
  private static final class Databases implements AutoCloseable {

    final Provider provider;
    final String source;
    final String target;
    private final TestServer server;

    Databases(Provider provider) throws Exception {
      this.provider = provider;
      this.server = TestServer.of(provider);
      var mark = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
      this.source = "dump_" + mark + "_from";
      this.target = "dump_" + mark + "_to";
      try {
        try (var admin = open(TestServer.DATABASE)) {
          execute(admin, "CREATE DATABASE " + provider.quote(source));
          execute(admin, "CREATE DATABASE " + provider.quote(target));
        }
        try (var connection = open(source)) {
          for (var sql : provider == Provider.POSTGRESQL ? postgresql() : mysql(provider)) {
            execute(connection, sql);
          }
        }
      } catch (Exception e) {
        try {
          close();
        } catch (Exception dropped) {
          e.addSuppressed(dropped);
        }
        throw e;
      }
    }

    // What holds the objects: PostgreSQL's schema public, the database itself elsewhere.
    Container container() {
      return container(source);
    }

    private Container container(String name) {
      var database = new Database(name, false);
      return provider == Provider.POSTGRESQL ? new Schema(database, "public", false) : database;
    }

    Connection open(String database) throws ConnectionException {
      var profile = server.profile().withDatabase(database);
      var password = TestServer.password();
      if (provider != Provider.POSTGRESQL) {
        profile = profile.withUser("root");
        password = ("root-" + TestServer.PASSWORD).toCharArray();
      }
      return Connector.open(profile, password, server.driver(), TIMEOUT).connection();
    }

    // The statement, on the database of the objects.
    void inSource(String sql) throws Exception {
      try (var connection = open(source)) {
        execute(connection, sql);
      }
    }

    // Each statement of the text, as it splits.
    void run(String text) throws Exception {
      try (var connection = open(target)) {
        for (var statement : Statements.split(text, provider)) {
          var sql = text.substring(statement.start(), statement.end());
          try {
            execute(connection, sql);
          } catch (SQLException e) {
            throw new AssertionError(e.getMessage() + " in:\n" + sql, e);
          }
        }
      }
    }

    // The same as the catalog of each server tells it, which the export does not read alike, then
    // as the export defines it, and the same rows, their values read exactly.
    void assertSame() throws Exception {
      try (var from = open(source);
          var to = open(target)) {
        assertEquals(facts(from, source), facts(to, target));
        var objects = objects(from, container());
        assertEquals(objects.keySet(), objects(to, container(target)).keySet());
        assertEquals(definitions(from, container()), definitions(to, container(target)));
        for (var item : objects.values()) {
          if (item.kind() == Item.Kind.TABLE) {
            var name = item.name();
            assertEquals(rows(from, name), rows(to, name), name);
          }
        }
      }
    }

    // What the server's catalog tells of the objects, a line each, with the database's own name
    // as <database>, so that the two databases' compare.
    private String facts(Connection connection, String database) throws SQLException {
      var lines = new ArrayList<String>();
      var postgresql = provider == Provider.POSTGRESQL;
      for (var sql : postgresql ? POSTGRESQL_FACTS : MYSQL_FACTS) {
        try (var statement = connection.prepareStatement(sql)) {
          if (!postgresql) {
            statement.setString(1, database);
          }
          try (var result = statement.executeQuery()) {
            var columns = result.getMetaData().getColumnCount();
            while (result.next()) {
              var line = new StringBuilder(sql.substring(0, sql.indexOf('\n')));
              for (var i = 1; i <= columns; i++) {
                line.append(" | ").append(result.getString(i));
              }
              lines.add(line.toString().replace(database, "<database>"));
            }
          }
        }
      }
      return String.join("\n", lines);
    }

    private Map<String, Item> objects(Connection connection, Container c) throws Exception {
      var objects = new TreeMap<String, Item>();
      for (var listed : Dump.list(connection, provider, c)) {
        objects.put(listed.item().shown(), listed.item());
      }
      return objects;
    }

    // What creates each object, by its name.
    private Map<String, List<String>> definitions(Connection connection, Container c)
        throws Exception {
      var items = Dump.list(connection, provider, c).stream().map(Listed::item).toList();
      var definitions = new TreeMap<String, List<String>>();
      for (var definition : Dump.definitions(connection, provider, items)) {
        var all = new ArrayList<>(definition.statements());
        all.addAll(definition.restore());
        definitions.put(definition.item().shown(), all);
      }
      return definitions;
    }

    List<List<String>> rows(String database, String table) throws Exception {
      try (var connection = open(database)) {
        return rows(connection, table);
      }
    }

    // The table's rows as the server writes them, by their first column; on MariaDB and MySQL a
    // float as a double, which these servers write rounded otherwise.
    private List<List<String>> rows(Connection connection, String table) throws SQLException {
      try (var statement = connection.createStatement()) {
        var qualified = provider == Provider.POSTGRESQL
            ? "public." + provider.quote(table)
            : provider.quote(table);
        // A constant after them, so that a table without columns has one to order by.
        var select = provider == Provider.POSTGRESQL ? "*, 0" : exactly(connection, table);
        try (var result =
            statement.executeQuery("SELECT " + select + " FROM " + qualified + " ORDER BY 1")) {
          var rows = new ArrayList<List<String>>();
          var columns = result.getMetaData().getColumnCount();
          while (result.next()) {
            var row = new ArrayList<String>();
            for (var i = 1; i <= columns; i++) {
              row.add(text(result, i));
            }
            rows.add(row);
          }
          return rows;
        }
      }
    }

    private String exactly(Connection connection, String table) throws SQLException {
      try (var statement = connection.prepareStatement("""
          SELECT COLUMN_NAME, DATA_TYPE FROM information_schema.COLUMNS
          WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? ORDER BY ORDINAL_POSITION""")) {
        statement.setString(1, table);
        var columns = new ArrayList<String>();
        try (var result = statement.executeQuery()) {
          while (result.next()) {
            var name = provider.quote(result.getString(1));
            columns.add(result.getString(2).equalsIgnoreCase("float") ? name + " + 0E0" : name);
          }
        }
        return String.join(", ", columns);
      }
    }

    // Binary data by its bytes, anything else as the driver writes it.
    private static String text(java.sql.ResultSet result, int column) throws SQLException {
      return switch (result.getMetaData().getColumnType(column)) {
        case Types.BINARY, Types.VARBINARY, Types.LONGVARBINARY, Types.BLOB -> {
          var bytes = result.getBytes(column);
          yield bytes == null ? null : HexFormat.of().formatHex(bytes);
        }
        default -> result.getString(column);
      };
    }

    @Override
    public void close() throws ConnectionException, SQLException {
      try (var admin = open(TestServer.DATABASE)) {
        var force = provider == Provider.POSTGRESQL ? " WITH (FORCE)" : "";
        // Each drop is tried, also where the other failed, and the first failure is thrown.
        SQLException failed = null;
        for (var name : List.of(source, target)) {
          try {
            execute(admin, "DROP DATABASE IF EXISTS " + provider.quote(name) + force);
          } catch (SQLException e) {
            if (failed == null) {
              failed = e;
            } else {
              failed.addSuppressed(e);
            }
          }
        }
        if (failed != null) {
          throw failed;
        }
      }
    }
  }

  private static void execute(Connection connection, String sql) throws SQLException {
    try (var statement = connection.createStatement()) {
      statement.setEscapeProcessing(false);
      statement.execute(sql);
    }
  }

  private static List<String> postgresql() {
    return List.of(
        "CREATE SEQUENCE counter START 5",
        "SELECT nextval('counter'), nextval('counter')",
        "CREATE TABLE parent (id integer GENERATED ALWAYS AS IDENTITY PRIMARY KEY,"
            + " name text NOT NULL DEFAULT 'x', child_id integer, made timestamptz DEFAULT now())",
        "CREATE TABLE child (id serial PRIMARY KEY, parent_id integer NOT NULL"
            + " REFERENCES parent (id), note text, CONSTRAINT short CHECK (length(note) < 100))",
        "ALTER TABLE parent ADD CONSTRAINT parent_child FOREIGN KEY (child_id) REFERENCES child (id)",
        "CREATE INDEX parent_name ON parent (lower(name))",
        "COMMENT ON TABLE parent IS 'The parents'' table'",
        "COMMENT ON COLUMN parent.name IS 'Its name'",
        "CREATE TABLE typed (id integer PRIMARY KEY, b bytea, n numeric, nan numeric,"
            + " f float8, r real, inf float8, bo boolean, d date, ts timestamp, tz timestamptz,"
            + " iv interval, j jsonb, arr integer[], u uuid, t text,"
            + " twice integer GENERATED ALWAYS AS (id * 2) STORED, c varchar(10) COLLATE \"C\")",
        "CREATE UNLOGGED TABLE scratch (k text)",
        // Its name breaks the lines of the comments that name it, which stay comments.
        "CREATE TABLE \"line\nbreak\" (k text)",
        "INSERT INTO \"line\nbreak\" VALUES ('x')",
        "CREATE TABLE measure (id integer, at date NOT NULL) PARTITION BY RANGE (at)",
        "CREATE TABLE measure_2024 PARTITION OF measure"
            + " FOR VALUES FROM ('2024-01-01') TO ('2025-01-01')",
        // An index of the partitioned table, which its partition's attaches to, and a default and
        // NOT NULL of the partition's own.
        "CREATE INDEX measure_id ON measure (id)",
        "ALTER TABLE measure_2024 ALTER COLUMN id SET DEFAULT 7",
        "ALTER TABLE measure_2024 ALTER COLUMN id SET NOT NULL",
        // A partition and a child with an expression of their own for the generated column they
        // inherit, which gives the rows other values than their table's would.
        "CREATE TABLE gauge (x integer, at date NOT NULL,"
            + " g integer GENERATED ALWAYS AS (x + 1) STORED) PARTITION BY RANGE (at)",
        "CREATE TABLE gauge_2024 PARTITION OF gauge (g GENERATED ALWAYS AS (x + 2) STORED)"
            + " FOR VALUES FROM ('2024-01-01') TO ('2025-01-01')",
        "INSERT INTO gauge (x, at) VALUES (3, '2024-05-01')",
        "CREATE TABLE gauge_base (x integer, g integer GENERATED ALWAYS AS (x * 2) STORED)",
        "CREATE TABLE gauge_child () INHERITS (gauge_base)",
        "ALTER TABLE ONLY gauge_child ALTER COLUMN g SET EXPRESSION AS (x * 3)",
        "INSERT INTO gauge_child (x) VALUES (3)",
        // A child with defaults and NOT NULL of its own on the columns it inherits.
        "CREATE TABLE base (id integer DEFAULT 0, note text DEFAULT 'b')",
        "CREATE TABLE derived (extra integer) INHERITS (base)",
        "ALTER TABLE ONLY derived ALTER COLUMN id DROP DEFAULT",
        "ALTER TABLE ONLY derived ALTER COLUMN note SET DEFAULT 'd'",
        "ALTER TABLE derived ALTER COLUMN id SET NOT NULL",
        "INSERT INTO base VALUES (1, 'in base')",
        "INSERT INTO derived (id, extra) VALUES (2, 5)",
        "CREATE FUNCTION twice(x integer) RETURNS integer LANGUAGE sql IMMUTABLE"
            + " AS $$ SELECT x * 2 $$",
        "CREATE FUNCTION twice(x text) RETURNS text LANGUAGE sql IMMUTABLE AS $$ SELECT x || x $$",
        "CREATE VIEW z_base AS SELECT id, name FROM parent",
        "CREATE VIEW a_top AS SELECT id, twice(id) AS t FROM z_base",
        // A default of a view that names a view that reads it: no order of the two creates the
        // default with the view, which follows once both are there.
        "ALTER VIEW z_base ALTER COLUMN name"
            + " SET DEFAULT pg_catalog.pg_relation_size('a_top'::pg_catalog.regclass)::text",
        "CREATE MATERIALIZED VIEW counted AS SELECT count(*) AS n FROM parent",
        "CREATE FUNCTION upper_name() RETURNS trigger LANGUAGE plpgsql"
            + " AS $$ BEGIN NEW.name := upper(NEW.name); RETURN NEW; END $$",
        "CREATE TRIGGER parent_upper BEFORE INSERT ON parent FOR EACH ROW"
            + " EXECUTE FUNCTION upper_name()",
        // Triggers in each mode but origin's.
        "CREATE FUNCTION kept() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RETURN NEW; END $$",
        "CREATE TRIGGER scratch_replica BEFORE INSERT ON scratch FOR EACH ROW EXECUTE FUNCTION kept()",
        "ALTER TABLE scratch ENABLE REPLICA TRIGGER scratch_replica",
        "CREATE TRIGGER scratch_always BEFORE UPDATE ON scratch FOR EACH ROW EXECUTE FUNCTION kept()",
        "ALTER TABLE scratch ENABLE ALWAYS TRIGGER scratch_always",
        "CREATE TRIGGER scratch_off BEFORE DELETE ON scratch FOR EACH ROW EXECUTE FUNCTION kept()",
        "ALTER TABLE scratch DISABLE TRIGGER scratch_off",
        "CREATE PROCEDURE touch() LANGUAGE plpgsql AS $$ BEGIN PERFORM 1; END $$",
        "INSERT INTO parent (name) VALUES ('ada'), ('it''s \\ quoted'), ('Grüße ✓')",
        "INSERT INTO child (parent_id, note) VALUES (1, 'first'), (2, NULL), (2, E'line\\nbreak')",
        "UPDATE parent SET child_id = 1 WHERE id = 2",
        "INSERT INTO typed (id, b, n, nan, f, r, inf, bo, d, ts, tz, iv, j, arr, u, t, c) VALUES"
            + " (1, '\\x00ff10', 12345678901234567890.123456789, 'NaN', 0.1, 1.5, 'Infinity',"
            + " true, '0044-03-15 BC', '2024-03-31 02:30:00.123456', '2024-03-31 02:30:00+02',"
            + " '1 year 2 mons 3 days 04:05:06.7', '{\"a\": [1, \"x\"]}', '{1,NULL,3}',"
            + " 'a0eebc99-9c0b-4ef8-bb6d-6bb9bd380a11', 'tab\there ''q'' \\ end', 'abc'),"
            + " (2, NULL, NULL, NULL, NULL, NULL, '-Infinity', false, NULL, NULL, NULL, NULL,"
            + " NULL, '{}', NULL, '', NULL)",
        "INSERT INTO scratch VALUES ('kept')",
        // A trigger of the partitioned table that changes the rows, which its partition's clone
        // must not change again as they are read back.
        "CREATE FUNCTION shifted() RETURNS trigger LANGUAGE plpgsql"
            + " AS $$ BEGIN NEW.id := NEW.id + 10; RETURN NEW; END $$",
        "CREATE TRIGGER measure_shift BEFORE INSERT ON measure FOR EACH ROW"
            + " EXECUTE FUNCTION shifted()",
        "INSERT INTO measure VALUES (1, '2024-05-01'), (2, '2024-06-01')",
        "REFRESH MATERIALIZED VIEW counted",
        // Never refreshed, which it stays.
        "CREATE MATERIALIZED VIEW never_read AS SELECT id FROM parent WITH NO DATA",
        // Row security with policies, which hide rows and refuse others.
        "CREATE TABLE tenant_rows (tenant text, v integer)",
        "INSERT INTO tenant_rows VALUES ('someone else', 1), (current_user, 2), ('nobody', -1)",
        "ALTER TABLE tenant_rows ENABLE ROW LEVEL SECURITY",
        "ALTER TABLE tenant_rows FORCE ROW LEVEL SECURITY",
        "CREATE POLICY own ON tenant_rows USING (tenant = current_user) WITH CHECK (v > 0)",
        "CREATE POLICY readable ON tenant_rows AS RESTRICTIVE FOR SELECT TO PUBLIC"
            + " USING (v >= 0)",
        // Tables without a column to write, whose rows go all the same.
        "CREATE TABLE no_columns ()",
        "INSERT INTO no_columns SELECT FROM pg_catalog.generate_series(1, 3)",
        "CREATE TABLE only_generated (g integer GENERATED ALWAYS AS (1) STORED)",
        "INSERT INTO only_generated DEFAULT VALUES",
        "INSERT INTO only_generated DEFAULT VALUES",
        // A trigger that changes the rows, which must not fire again as they are read back.
        "CREATE FUNCTION bumped() RETURNS trigger LANGUAGE plpgsql"
            + " AS $$ BEGIN NEW.v := NEW.v + 1; RETURN NEW; END $$",
        "CREATE TABLE bumps (v integer)",
        "CREATE TRIGGER bumps_bump BEFORE INSERT ON bumps FOR EACH ROW EXECUTE FUNCTION bumped()",
        "INSERT INTO bumps VALUES (1), (99)",
        // Constraints that rows already there break, which are not valid for them.
        "ALTER TABLE child ADD CONSTRAINT note_short CHECK (length(note) < 3) NOT VALID",
        "ALTER TABLE bumps ADD CONSTRAINT bumps_parent FOREIGN KEY (v) REFERENCES parent (id)"
            + " NOT VALID",
        // A NOT NULL that rows already there break, which is not valid for them.
        "CREATE TABLE loose (id integer, v integer)",
        "INSERT INTO loose VALUES (1, NULL), (2, 3)",
        "ALTER TABLE loose ADD CONSTRAINT loose_v_set NOT NULL v NOT VALID",
        // And of a partitioned table, which its partition's rows break.
        "CREATE TABLE lax (id integer, v integer, at date NOT NULL) PARTITION BY RANGE (at)",
        "CREATE TABLE lax_2024 PARTITION OF lax FOR VALUES FROM ('2024-01-01') TO ('2025-01-01')",
        "CREATE TABLE lax_2025 PARTITION OF lax FOR VALUES FROM ('2025-01-01') TO ('2026-01-01')",
        "CREATE TABLE lax_2027 PARTITION OF lax FOR VALUES FROM ('2027-01-01') TO ('2028-01-01')"
            + " PARTITION BY RANGE (at)",
        "CREATE TABLE lax_2027_h1 PARTITION OF lax_2027"
            + " FOR VALUES FROM ('2027-01-01') TO ('2027-07-01')",
        "INSERT INTO lax VALUES (1, NULL, '2024-05-01'), (2, 5, '2025-05-01'),"
            + " (4, 7, '2027-03-01')",
        "ALTER TABLE lax ADD CONSTRAINT lax_v_set NOT NULL v NOT VALID",
        // Whose copies partitions validated on their own, also of a partition of a partition, and
        // one attached with a NOT NULL of its own name.
        "ALTER TABLE lax_2025 VALIDATE CONSTRAINT lax_v_set",
        "ALTER TABLE lax_2027 VALIDATE CONSTRAINT lax_v_set",
        "CREATE TABLE lax_2026 (id integer, v integer CONSTRAINT lax_2026_v NOT NULL,"
            + " at date NOT NULL)",
        "INSERT INTO lax_2026 VALUES (3, 6, '2026-05-01')",
        "ALTER TABLE lax ATTACH PARTITION lax_2026 FOR VALUES FROM ('2026-01-01') TO ('2027-01-01')",
        // A child's and a grandchild's copy of two parents' NOT NULL, which take the name of the
        // first that reaches them, validated; a child's NOT NULL of its own that its parent's
        // merged with, also of a generated column; a child's copy of a CHECK, each validated
        // where the parent's is not; and a CHECK that is not inherited beside a copy of another
        // parent's of its name.
        "CREATE TABLE mother (v integer)",
        "CREATE TABLE father (v integer)",
        "CREATE TABLE twin () INHERITS (mother, father)",
        "CREATE TABLE twin_child () INHERITS (twin)",
        "INSERT INTO mother VALUES (NULL)",
        "INSERT INTO father VALUES (NULL)",
        "INSERT INTO twin VALUES (1)",
        "ALTER TABLE mother ADD CONSTRAINT mother_v NOT NULL v NOT VALID",
        "ALTER TABLE father ADD CONSTRAINT father_v NOT NULL v NOT VALID",
        "ALTER TABLE twin VALIDATE CONSTRAINT mother_v",
        "CREATE TABLE elder (v integer, w integer GENERATED ALWAYS AS (v) STORED)",
        "CREATE TABLE younger () INHERITS (elder)",
        "INSERT INTO elder VALUES (NULL)",
        "INSERT INTO younger VALUES (1)",
        "ALTER TABLE elder ADD CONSTRAINT elder_v NOT NULL v NOT VALID",
        "ALTER TABLE elder ADD CONSTRAINT elder_w NOT NULL w NOT VALID",
        "ALTER TABLE ONLY younger ALTER COLUMN v SET NOT NULL",
        "ALTER TABLE ONLY younger ALTER COLUMN w SET NOT NULL",
        "ALTER TABLE younger VALIDATE CONSTRAINT elder_v",
        "ALTER TABLE younger VALIDATE CONSTRAINT elder_w",
        "CREATE TABLE checked (v integer)",
        "CREATE TABLE checked_heir () INHERITS (checked)",
        "INSERT INTO checked VALUES (-1)",
        "INSERT INTO checked_heir VALUES (1)",
        "ALTER TABLE checked ADD CONSTRAINT checked_positive CHECK (v > 0) NOT VALID",
        "ALTER TABLE checked_heir VALIDATE CONSTRAINT checked_positive",
        "CREATE TABLE aunt (v integer)",
        "CREATE TABLE uncle (v integer)",
        "CREATE TABLE cousin () INHERITS (aunt, uncle)",
        "INSERT INTO aunt VALUES (-1)",
        "INSERT INTO uncle VALUES (-1)",
        "INSERT INTO cousin VALUES (1)",
        "ALTER TABLE aunt ADD CONSTRAINT kin_positive CHECK (v > 0) NO INHERIT NOT VALID",
        "ALTER TABLE uncle ADD CONSTRAINT kin_positive CHECK (v > 0) NOT VALID",
        "ALTER TABLE cousin VALIDATE CONSTRAINT kin_positive",
        // A partition's own CHECK, enforced, merged with its table's, which is not, also one not
        // valid over a row it refuses now; another partition's copy of the table's; and a foreign
        // key not enforced, to its own table, over a row it would refuse.
        "CREATE TABLE unenforced (v integer, at date NOT NULL) PARTITION BY RANGE (at)",
        "ALTER TABLE unenforced ADD CONSTRAINT unenforced_positive CHECK (v > 0) NOT ENFORCED",
        "CREATE TABLE unenforced_2023 PARTITION OF unenforced"
            + " FOR VALUES FROM ('2023-01-01') TO ('2024-01-01')",
        "CREATE TABLE unenforced_2024 (v integer CONSTRAINT unenforced_positive CHECK (v > 0),"
            + " at date NOT NULL)",
        "ALTER TABLE unenforced ATTACH PARTITION unenforced_2024"
            + " FOR VALUES FROM ('2024-01-01') TO ('2025-01-01')",
        "INSERT INTO unenforced VALUES (-1, '2023-05-01'), (1, '2024-05-01')",
        "CREATE TABLE unenforced_2022 (v integer, at date NOT NULL)",
        "INSERT INTO unenforced_2022 VALUES (-2, '2022-05-01')",
        "ALTER TABLE unenforced_2022 ADD CONSTRAINT unenforced_positive CHECK (v > 0) NOT VALID",
        "ALTER TABLE unenforced ATTACH PARTITION unenforced_2022"
            + " FOR VALUES FROM ('2022-01-01') TO ('2023-01-01')",
        "CREATE TABLE unbound (id integer PRIMARY KEY, up integer)",
        "INSERT INTO unbound VALUES (1, 2)",
        "ALTER TABLE unbound ADD CONSTRAINT unbound_up FOREIGN KEY (up) REFERENCES unbound (id)"
            + " NOT ENFORCED",
        // A child's CHECKs, one of a generated column, enforced as one parent's were, inherited
        // now only from a parent that does not enforce them, not its own; and its child's copies.
        "CREATE TABLE lax_parent (v integer CONSTRAINT kept CHECK (v > 0) NOT ENFORCED,"
            + " g integer GENERATED ALWAYS AS (v * 2) STORED"
            + " CONSTRAINT doubled CHECK (g > 0) NOT ENFORCED)",
        "CREATE TABLE strict_parent (v integer CONSTRAINT kept CHECK (v > 0),"
            + " g integer GENERATED ALWAYS AS (v * 2) STORED CONSTRAINT doubled CHECK (g > 0))",
        "CREATE TABLE enforced_heir (w integer) INHERITS (lax_parent, strict_parent)",
        "CREATE TABLE enforced_heir_child () INHERITS (enforced_heir)",
        "INSERT INTO enforced_heir (v, w) VALUES (1, 1)",
        "ALTER TABLE enforced_heir NO INHERIT strict_parent",
        // A circle of keys through a partitioned table, whose rows go in with its partition, after
        // those of the other table, which comes before the partition.
        "CREATE TABLE book (id integer, at date, entry_id integer, PRIMARY KEY (id, at))"
            + " PARTITION BY RANGE (at)",
        "CREATE TABLE z_book_2024 PARTITION OF book"
            + " FOR VALUES FROM ('2024-01-01') TO ('2025-01-01')",
        "CREATE TABLE book_entry (id integer PRIMARY KEY, book_id integer, book_at date)",
        "INSERT INTO book_entry VALUES (1, 1, '2024-05-01')",
        "INSERT INTO book VALUES (1, '2024-05-01', 1)",
        "ALTER TABLE book_entry ADD CONSTRAINT book_entry_book FOREIGN KEY (book_id, book_at)"
            + " REFERENCES book (id, at)",
        "ALTER TABLE book ADD CONSTRAINT book_entry FOREIGN KEY (entry_id)"
            + " REFERENCES book_entry (id)",
        // And without a circle, a table whose key refers to the partitioned table: its rows after
        // the partition's.
        "CREATE TABLE book_note (book_id integer, book_at date,"
            + " FOREIGN KEY (book_id, book_at) REFERENCES book (id, at))",
        "INSERT INTO book_note VALUES (1, '2024-05-01')",
        // A circle through what a table inherits: the heir's rows after those of the table it
        // inherits, whose key refers to the heir.
        "CREATE TABLE inherited (id integer PRIMARY KEY, heir_id integer)",
        "CREATE TABLE heir (note text) INHERITS (inherited)",
        "ALTER TABLE heir ADD PRIMARY KEY (id)",
        "ALTER TABLE inherited ADD CONSTRAINT inherited_heir FOREIGN KEY (heir_id)"
            + " REFERENCES heir (id)",
        "INSERT INTO heir (id, note) VALUES (1, 'heir')",
        "INSERT INTO inherited (id, heir_id) VALUES (2, 1)");
  }

  private static final String MYSQL_TRIGGER =
      "CREATE TRIGGER parent_none BEFORE INSERT ON parent FOR EACH ROW BEGIN"
          + " IF NEW.name = '' THEN SET NEW.name = 'none'; END IF; END";

  private static List<String> mysql(Provider provider) {
    var statements = new ArrayList<>(List.of(
        "CREATE TABLE parent (id integer AUTO_INCREMENT PRIMARY KEY, name varchar(50) NOT NULL"
            + " DEFAULT 'x' COMMENT 'Its name', child_id integer, KEY parent_name (name))"
            + " COMMENT 'The parents'' table'",
        "CREATE TABLE child (id integer AUTO_INCREMENT PRIMARY KEY, parent_id integer NOT NULL,"
            + " note text, CONSTRAINT child_parent FOREIGN KEY (parent_id) REFERENCES parent (id))",
        "ALTER TABLE parent ADD CONSTRAINT parent_child FOREIGN KEY (child_id) REFERENCES child"
            + " (id)",
        "CREATE TABLE typed (id integer PRIMARY KEY, bits bit(5), bl blob, d date,"
            + " dt datetime(3), ts timestamp(6) NULL, t time, y year, j json,"
            + " e enum('a', 'b'), s set('x', 'y'), f float, dbl double, amount decimal(30, 9),"
            + " u bigint unsigned, txt text, g geometry NULL,"
            + " twice integer GENERATED ALWAYS AS (id * 2) VIRTUAL,"
            + " FULLTEXT KEY typed_txt (txt))",
        "CREATE TABLE plain (k varchar(10)) ENGINE=MyISAM",
        "CREATE FUNCTION twice(x integer) RETURNS integer DETERMINISTIC RETURN x * 2",
        "CREATE VIEW z_base AS SELECT id, name FROM parent",
        "CREATE VIEW a_top AS SELECT id, twice(id) AS t FROM z_base",
        "CREATE PROCEDURE touch() BEGIN SELECT 1; SELECT 2; END",
        MYSQL_TRIGGER,
        "INSERT INTO parent (name) VALUES ('ada'), ('it''s \\\\ quoted'), ('Grüße ✓'), ('')",
        "INSERT INTO child (parent_id, note) VALUES (1, 'first'), (2, NULL),"
            + " (2, 'line\\nbreak and \\0 nul')",
        "UPDATE parent SET child_id = 1 WHERE id = 2",
        "DELETE FROM child WHERE id = 3",
        "INSERT INTO typed (id, bits, bl, d, dt, ts, t, y, j, e, s, f, dbl, amount, u, txt, g)"
            + " VALUES (1, b'10101', X'00ff10', '1815-12-10', '2024-03-31 02:30:00.123',"
            + " '2024-03-31 02:30:00.123456', '-838:59:59', 2024, '{\"a\": [1, \"x\"]}', 'b',"
            + " 'x,y', 0.1, 1e300, 12345678901234567890.123456789, 18446744073709551615,"
            + " 'tab\\there ''q'' \\\\ end', ST_GeomFromText('POINT(1 2)')),"
            + " (2, NULL, X'', NULL, NULL, NULL, NULL, NULL, NULL, NULL, '', NULL, NULL, NULL,"
            + " 0, '', NULL)",
        // A float of more digits than these servers write of one.
        "INSERT INTO typed (id, f) VALUES (3, 1.23456789)",
        "INSERT INTO plain VALUES ('kept')",
        // No column to write, whose rows go all the same.
        "CREATE TABLE only_generated (g integer GENERATED ALWAYS AS (1) VIRTUAL)",
        "INSERT INTO only_generated () VALUES (), ()",
        // A view that reads one whose column has its name, which it does not need for that.
        "CREATE VIEW z_alias AS SELECT id AS a_reader FROM parent",
        "CREATE VIEW a_reader AS SELECT a_reader FROM z_alias",
        // A name that breaks the line of SHOW CREATE TABLE.
        "CREATE TABLE wrapped_names (`first\nsecond` integer, k integer, KEY by_k (k))",
        "INSERT INTO wrapped_names VALUES (1, 2)",
        // Counting within a group, by an index with the counted column as its later part.
        "CREATE TABLE grouped (k char(1) NOT NULL, grp integer NOT NULL,"
            + " id integer NOT NULL AUTO_INCREMENT, KEY by_group (grp, id)) ENGINE=MyISAM",
        "INSERT INTO grouped (k, grp) VALUES ('a', 1), ('b', 1), ('c', 2)",
        // A routine whose text ends in a backslash, which its mode reads as no escape.
        "SET @mode = @@SESSION.sql_mode",
        "SET SESSION sql_mode = CONCAT_WS(',', NULLIF(@mode, ''), 'NO_BACKSLASH_ESCAPES')",
        "CREATE PROCEDURE slashed() SELECT 'ends in \\' AS t",
        "SET SESSION sql_mode = @mode"));
    if (provider == Provider.MARIADB) {
      statements.add("CREATE SEQUENCE counter START WITH 5");
      statements.add("SELECT NEXTVAL(counter), NEXTVAL(counter)");
      // A default of the sequence, which the server names with its database.
      statements.add("CREATE TABLE numbered (id integer NOT NULL DEFAULT nextval(counter),"
          + " k varchar(5))");
      statements.add("INSERT INTO numbered (k) VALUES ('a')");
    }
    return statements;
  }
}
