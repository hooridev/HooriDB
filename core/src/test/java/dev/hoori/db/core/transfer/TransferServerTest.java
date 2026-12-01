package dev.hoori.db.core.transfer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import dev.hoori.db.core.TestServer;
import dev.hoori.db.core.catalog.Catalog;
import dev.hoori.db.core.catalog.Container;
import dev.hoori.db.core.catalog.Database;
import dev.hoori.db.core.catalog.Schema;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.connect.Connector;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.connection.ServerVersion;
import dev.hoori.db.core.log.Journal;
import dev.hoori.db.core.log.Outcome;
import dev.hoori.db.core.log.Purpose;
import dev.hoori.db.core.log.Sent;
import dev.hoori.db.core.transfer.Report.Stage;
import dev.hoori.db.core.transfer.Report.State;
import dev.hoori.db.core.transfer.Transfer.Commit;
import dev.hoori.db.core.transfer.Transfer.Copy;
import dev.hoori.db.core.transfer.Transfer.Existing;
import dev.hoori.db.core.transfer.Transfer.OnError;
import dev.hoori.db.core.transfer.Transfer.Tables;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Copying tables between two databases of each real server of SQL, from {@link
 * TestServer#DATABASE} into {@link TestServer#SPACED_DATABASE}, on a connection to each, in tables
 * of each test's own, which it drops.
 */
class TransferServerTest {

  private static final Duration TIMEOUT = Duration.ofSeconds(10);
  private static final String TYPES = "dev.hoori.db.core.TestServer#sql";

  @ParameterizedTest
  @MethodSource(TYPES)
  void copiesEveryValueAsItWasInBatchesByTheKey(Provider provider) throws Exception {
    var pg = provider == Provider.POSTGRESQL;
    var name = unique("transfer_types");
    var columns = pg
        ? "id integer, k varchar(10), t text, n numeric(30, 10), f double precision, r real,"
            + " b boolean, d date, ts timestamp(6), tz timestamptz, tm time, j jsonb, js json,"
            + " u uuid, a integer[], bin bytea, iv interval, PRIMARY KEY (k, id)"
        : "id int, k varchar(10), t text, n decimal(30, 10), f double, r float, ti tinyint(1),"
            + " bi bigint unsigned, d date, dt datetime(6), ts timestamp(3) NULL, tm time,"
            + " y year, j json, bin varbinary(10), bl blob, bt bit(5), en enum('a', 'b'),"
            + " st set('x', 'y'), p point, PRIMARY KEY (k, id)";
    var values = IntStream.range(0, 23)
        .mapToObj(i -> pg
            ? "(" + i + ", 'k" + (i % 3) + "', 'täxt '' " + i + "', 12345678901234567890." + i
                + ", 'NaN', 1.25, " + (i % 2 == 0) + ", '2024-02-29', 'infinity',"
                + " '2024-03-31 02:30:00.123456+02', '24:00:00', '{\"a\": [1, " + i + "]}',"
                + " '{\"b\" :  1}', 'a0eebc99-9c0b-4ef8-bb6d-6bb9bd380a11', '{1,NULL," + i + "}',"
                + " '\\x00ff" + String.format("%02x", i) + "', '1 day 02:03:04')"
            : "(" + i + ", 'k" + (i % 3) + "', 'täxt '' " + i + "', 12345678901234567890." + i
                + ", 1.5e300, 1.25, " + (i % 3) + ", 18446744073709551615, '2024-02-29',"
                + " '2024-10-27 02:30:00.123456', '2024-03-31 02:30:00.123', '-838:59:59',"
                + " 2024, '{\"a\": [1, " + i + "]}', X'00FF" + String.format("%02X", i) + "',"
                + " X'01', b'10101', 'b', 'x,y', ST_GeomFromText('POINT(1 2)'))")
        .collect(Collectors.joining(", "));
    try (var from = open(provider, TestServer.DATABASE);
        var into = open(provider, TestServer.SPACED_DATABASE)) {
      execute(from, "CREATE TABLE " + qualified(provider, name) + " (" + columns + ")");
      execute(into, "CREATE TABLE " + qualified(provider, name) + " (" + columns + ")");
      try {
        execute(from, "INSERT INTO " + qualified(provider, name) + " VALUES " + values);
        // A row of NULLs, but for the key.
        execute(from, "INSERT INTO " + qualified(provider, name) + " (id, k) VALUES (99, 'k9')");
        var sent = new CopyOnWriteArrayList<Sent>();
        var report = Journal.recording(
            sent::add,
            () -> Copier.run(
                new Transfer(
                    List.of(
                        new Copy(source(provider, name), target(provider, name), Existing.STOP)),
                    Commit.TABLE,
                    OnError.STOP,
                    5),
                new SqlSource(from, provider),
                new SqlTarget(into, provider, version(into), false),
                told -> {}));

        assertEquals(Stage.DONE, report.stage(), report.toString());
        var copied = report.tables().getFirst();
        assertEquals(State.COPIED, copied.state());
        assertEquals(24, copied.written());
        assertEquals(24, copied.kept());
        assertEquals(24, copied.total().getAsLong());
        assertEquals(
            text(from, provider, source(provider, name)),
            text(into, provider, target(provider, name)));
        // Read in one statement in the key's order, written in batches of 5 as one statement each.
        assertEquals(
            1,
            sent.stream()
                .filter(s -> s.purpose() == Purpose.TRANSFER && s.text().startsWith("SELECT"))
                .filter(s -> s.text()
                    .endsWith("ORDER BY r." + provider.quote("k") + ", r." + provider.quote("id")))
                .count(),
            sent.toString());
        assertEquals(
            List.of(5L, 5L, 5L, 5L, 4L),
            sent.stream()
                .filter(s -> s.text().startsWith("INSERT"))
                .map(s -> ((Outcome.Changed) s.outcome()).count())
                .toList());
      } finally {
        execute(from, "DROP TABLE " + qualified(provider, name));
        execute(into, "DROP TABLE " + qualified(provider, name));
      }
    }
  }

  @ParameterizedTest
  @MethodSource(TYPES)
  void copiesATableWithoutKey(Provider provider) throws Exception {
    var name = unique("transfer_keyless");
    try (var from = open(provider, TestServer.DATABASE);
        var into = open(provider, TestServer.SPACED_DATABASE)) {
      execute(from, "CREATE TABLE " + qualified(provider, name) + " (v integer, w varchar(5))");
      execute(into, "CREATE TABLE " + qualified(provider, name) + " (v integer, w varchar(5))");
      try {
        execute(
            from,
            "INSERT INTO " + qualified(provider, name) + " VALUES "
                + IntStream.range(0, 17)
                    .mapToObj(i -> "(" + (i % 4) + ", 'x')")
                    .collect(Collectors.joining(", ")));
        var report = run(provider, from, into, Existing.STOP, Commit.BATCH, 4, name);
        assertEquals(Stage.DONE, report.stage(), report.toString());
        assertEquals(
            text(from, provider, source(provider, name)),
            text(into, provider, target(provider, name)));
      } finally {
        execute(from, "DROP TABLE " + qualified(provider, name));
        execute(into, "DROP TABLE " + qualified(provider, name));
      }
    }
  }

  @ParameterizedTest
  @MethodSource(TYPES)
  void stopsAtRowsEmptiesOrAppends(Provider provider) throws Exception {
    var name = unique("transfer_existing");
    try (var from = open(provider, TestServer.DATABASE);
        var into = open(provider, TestServer.SPACED_DATABASE)) {
      execute(from, "CREATE TABLE " + qualified(provider, name) + " (id integer PRIMARY KEY)");
      execute(into, "CREATE TABLE " + qualified(provider, name) + " (id integer PRIMARY KEY)");
      try {
        execute(from, "INSERT INTO " + qualified(provider, name) + " VALUES (1), (2)");
        execute(into, "INSERT INTO " + qualified(provider, name) + " VALUES (7)");

        var stopped = run(provider, from, into, Existing.STOP, Commit.TABLE, 10, name);
        assertEquals(Stage.STOPPED, stopped.stage());
        assertEquals(State.FAILED, stopped.tables().getFirst().state());
        assertTrue(stopped.tables().getFirst().problem().contains("has rows"));
        assertEquals("7", text(into, provider, target(provider, name)));

        assertEquals(
            Stage.DONE,
            run(provider, from, into, Existing.APPEND, Commit.TABLE, 10, name).stage());
        assertEquals("1\n2\n7", text(into, provider, target(provider, name)));

        assertEquals(
            Stage.DONE,
            run(provider, from, into, Existing.EMPTY, Commit.TABLE, 10, name).stage());
        assertEquals("1\n2", text(into, provider, target(provider, name)));

        // The same rows again fail on the key; the table is left as it was.
        var failed = run(provider, from, into, Existing.APPEND, Commit.TABLE, 10, name);
        assertEquals(Stage.STOPPED, failed.stage());
        assertEquals(State.FAILED, failed.tables().getFirst().state());
        assertEquals(0, failed.tables().getFirst().kept());
        assertEquals("1\n2", text(into, provider, target(provider, name)));
      } finally {
        execute(from, "DROP TABLE " + qualified(provider, name));
        execute(into, "DROP TABLE " + qualified(provider, name));
      }
    }
  }

  @ParameterizedTest
  @MethodSource(TYPES)
  void aBatchCommittedStaysWhereALaterOneFails(Provider provider) throws Exception {
    var name = unique("transfer_batches");
    var key = provider == Provider.POSTGRESQL
        ? "id integer GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY"
        : "id integer AUTO_INCREMENT PRIMARY KEY";
    try (var from = open(provider, TestServer.DATABASE);
        var into = open(provider, TestServer.SPACED_DATABASE)) {
      execute(from, "CREATE TABLE " + qualified(provider, name) + " (id integer PRIMARY KEY)");
      execute(into, "CREATE TABLE " + qualified(provider, name) + " (" + key + ")");
      try {
        execute(
            from,
            "INSERT INTO " + qualified(provider, name) + " VALUES "
                + IntStream.rangeClosed(1, 12)
                    .mapToObj(i -> "(" + i + ")")
                    .collect(Collectors.joining(", ")));
        execute(into, "INSERT INTO " + qualified(provider, name) + " VALUES (8)");
        var failed = run(provider, from, into, Existing.APPEND, Commit.BATCH, 5, name);
        assertEquals(State.FAILED, failed.tables().getFirst().state());
        assertEquals(5, failed.tables().getFirst().kept());
        assertEquals("1\n2\n3\n4\n5\n8", text(into, provider, target(provider, name)));
        // The rows kept moved the sequence on, so that a new row does not take one of their keys.
        execute(into, insertDefault(provider, name));
        assertEquals("1\n2\n3\n4\n5\n8\n9", text(into, provider, target(provider, name)));
      } finally {
        execute(from, "DROP TABLE " + qualified(provider, name));
        execute(into, "DROP TABLE " + qualified(provider, name));
      }
    }
  }

  @ParameterizedTest
  @MethodSource(TYPES)
  void ordersByForeignKeysAndLeavesGeneratedColumnsToTheServer(Provider provider) throws Exception {
    var pg = provider == Provider.POSTGRESQL;
    var parent = unique("transfer_parent");
    var child = unique("transfer_child");
    var parentColumns = pg
        ? "id integer GENERATED ALWAYS AS IDENTITY PRIMARY KEY, v integer,"
            + " twice integer GENERATED ALWAYS AS (v * 2) STORED"
        : "id integer AUTO_INCREMENT PRIMARY KEY, v integer,"
            + " twice integer GENERATED ALWAYS AS (v * 2) STORED";
    var childColumns =
        "id integer PRIMARY KEY, parent integer, FOREIGN KEY (parent) REFERENCES %s (id)";
    try (var from = open(provider, TestServer.DATABASE);
        var into = open(provider, TestServer.SPACED_DATABASE)) {
      for (var connection : List.of(from, into)) {
        execute(
            connection, "CREATE TABLE " + qualified(provider, parent) + " (" + parentColumns + ")");
        execute(
            connection,
            "CREATE TABLE " + qualified(provider, child) + " ("
                + childColumns.formatted(qualified(provider, parent)) + ")");
      }
      try {
        execute(
            from,
            "INSERT INTO " + qualified(provider, parent) + " (v) VALUES (1), (2), (3)",
            "DELETE FROM " + qualified(provider, parent) + " WHERE v = 1",
            "INSERT INTO " + qualified(provider, child) + " VALUES (1, 2), (2, 3)");
        var report = Copier.run(
            new Transfer(
                List.of(
                    new Copy(source(provider, child), target(provider, child), Existing.STOP),
                    new Copy(source(provider, parent), target(provider, parent), Existing.STOP)),
                Commit.TABLE,
                OnError.STOP,
                10),
            new SqlSource(from, provider),
            new SqlTarget(into, provider, version(into), false),
            told -> {});

        assertEquals(Stage.DONE, report.stage(), report.toString());
        assertEquals(
            List.of(parent, child),
            report.tables().stream().map(t -> t.copy().to().name()).toList());
        assertEquals("2\t2\t4\n3\t3\t6", text(into, provider, target(provider, parent)));
        // A new row takes the next value after those copied.
        execute(into, "INSERT INTO " + qualified(provider, parent) + " (v) VALUES (4)");
        assertEquals("2\t2\t4\n3\t3\t6\n4\t4\t8", text(into, provider, target(provider, parent)));
      } finally {
        for (var connection : List.of(from, into)) {
          execute(
              connection,
              "DROP TABLE " + qualified(provider, child),
              "DROP TABLE " + qualified(provider, parent));
        }
      }
    }
  }

  @ParameterizedTest
  @MethodSource(TYPES)
  void aMissingColumnFailsBeforeAnythingIsWrittenAndAMissingTableIsCreated(Provider provider)
      throws Exception {
    var kept = unique("transfer_kept");
    var gone = unique("transfer_gone");
    var narrow = unique("transfer_narrow");
    try (var from = open(provider, TestServer.DATABASE);
        var into = open(provider, TestServer.SPACED_DATABASE)) {
      for (var table : List.of(kept, gone, narrow)) {
        execute(
            from, "CREATE TABLE " + qualified(provider, table) + " (id integer, extra integer)");
        execute(from, "INSERT INTO " + qualified(provider, table) + " VALUES (1, 2)");
      }
      execute(into, "CREATE TABLE " + qualified(provider, kept) + " (id integer, extra integer)");
      execute(into, "CREATE TABLE " + qualified(provider, narrow) + " (id integer)");
      try {
        var copies = List.of(
            new Copy(source(provider, kept), target(provider, kept), Existing.APPEND),
            new Copy(source(provider, gone), target(provider, gone), Existing.APPEND),
            new Copy(source(provider, narrow), target(provider, narrow), Existing.APPEND));
        var stopped = Copier.run(
            new Transfer(copies, Commit.TABLE, OnError.STOP, 10),
            new SqlSource(from, provider),
            new SqlTarget(into, provider, version(into), false),
            told -> {});
        assertEquals(Stage.STOPPED, stopped.stage());
        assertEquals(
            List.of(State.SKIPPED, State.SKIPPED, State.FAILED),
            stopped.tables().stream().map(Report.Entry::state).toList());
        assertTrue(Catalog.tables(into, provider, target(provider, gone).container()).stream()
            .noneMatch(t -> t.name().equals(gone)));
        assertTrue(
            stopped.tables().get(2).problem().contains("no column extra"), stopped.toString());
        assertEquals("", text(into, provider, target(provider, kept)));

        var skipped = Copier.run(
            new Transfer(copies, Commit.TABLE, OnError.SKIP, 10),
            new SqlSource(from, provider),
            new SqlTarget(into, provider, version(into), false),
            told -> {});
        assertEquals(Stage.DONE, skipped.stage());
        assertEquals(State.COPIED, skipped.tables().getFirst().state());
        assertEquals("1\t2", text(into, provider, target(provider, kept)));
        assertEquals("1\t2", text(into, provider, target(provider, gone)));
      } finally {
        for (var table : List.of(kept, gone, narrow)) {
          execute(from, "DROP TABLE " + qualified(provider, table));
        }
        execute(
            into,
            "DROP TABLE " + qualified(provider, kept),
            "DROP TABLE IF EXISTS " + qualified(provider, gone),
            "DROP TABLE " + qualified(provider, narrow));
      }
    }
  }

  @ParameterizedTest
  @MethodSource(TYPES)
  void aReadOnlyTargetIsRefused(Provider provider) throws Exception {
    try (var from = open(provider, TestServer.DATABASE);
        var into = open(provider, TestServer.SPACED_DATABASE)) {
      var sent = new CopyOnWriteArrayList<Sent>();
      var report = Journal.recording(
          sent::add,
          () -> Copier.run(
              new Transfer(
                  List.of(new Copy(source(provider, "x"), target(provider, "x"), Existing.STOP)),
                  Commit.TABLE,
                  OnError.STOP,
                  10),
              new SqlSource(from, provider),
              new SqlTarget(into, provider, version(into), true),
              told -> {}));
      assertEquals(Stage.REFUSED, report.stage());
      assertEquals(List.of(), sent);
    }
  }

  @ParameterizedTest
  @MethodSource(TYPES)
  @Timeout(120)
  void copiesFloatingPointValuesExactlyAlsoInAKey(Provider provider) throws Exception {
    var pg = provider == Provider.POSTGRESQL;
    var name = unique("transfer_floats");
    var columns = pg ? "r real PRIMARY KEY, f double precision" : "r float PRIMARY KEY, f double";
    try (var from = open(provider, TestServer.DATABASE);
        var into = open(provider, TestServer.SPACED_DATABASE)) {
      execute(from, "CREATE TABLE " + qualified(provider, name) + " (" + columns + ")");
      execute(into, "CREATE TABLE " + qualified(provider, name) + " (" + columns + ")");
      try {
        // 16777217 is kept as 16777216, and 1.23456789 as 1.2345678806..., past the six digits
        // the servers may write a float with.
        execute(
            from,
            "INSERT INTO " + qualified(provider, name) + " VALUES (16777217, 0.30000000000000004),"
                + " (16777218, 1.5e300), (1.23456789, 1e-300), (1.2345681, -1.2345678901234567)");
        var report = run(provider, from, into, Existing.STOP, Commit.TABLE, 1, name);
        assertEquals(Stage.DONE, report.stage(), report.toString());
        assertEquals(4, report.tables().getFirst().kept());
        if (pg) {
          var exact = "SELECT CAST(r AS double precision), f FROM " + qualified(provider, name)
              + " ORDER BY r";
          assertEquals(strings(from, exact), strings(into, exact));
        } else {
          // Compared on the server, bit for bit.
          var a = provider.quote(TestServer.DATABASE) + "." + provider.quote(name);
          var b = provider.quote(TestServer.SPACED_DATABASE) + "." + provider.quote(name);
          assertEquals(
              List.of("4"),
              strings(
                  from,
                  "SELECT count(*) FROM " + a + " x JOIN " + b + " y ON x.r = y.r AND x.f = y.f"));
        }
      } finally {
        execute(from, "DROP TABLE " + qualified(provider, name));
        execute(into, "DROP TABLE " + qualified(provider, name));
      }
    }
  }

  @ParameterizedTest
  @MethodSource(TYPES)
  void copiesATableWithoutKeyWhoseRowsTieInOneStatement(Provider provider) throws Exception {
    var name = unique("transfer_ties");
    // 'a' and 'A' are equal in a collation that ignores case, and so have no order of their own.
    var lower = provider == Provider.POSTGRESQL ? "v = 'a'" : "CAST(v AS BINARY) = 'a'";
    try (var from = open(provider, TestServer.DATABASE);
        var into = open(provider, TestServer.SPACED_DATABASE)) {
      execute(from, "CREATE TABLE " + qualified(provider, name) + " (v varchar(5))");
      execute(into, "CREATE TABLE " + qualified(provider, name) + " (v varchar(5))");
      try {
        execute(
            from,
            "INSERT INTO " + qualified(provider, name) + " VALUES "
                + IntStream.range(0, 3000)
                    .mapToObj(i -> i % 2 == 0 ? "('a')" : "('A')")
                    .collect(Collectors.joining(", ")));
        var sent = new CopyOnWriteArrayList<Sent>();
        var report = Journal.recording(
            sent::add, () -> run(provider, from, into, Existing.STOP, Commit.BATCH, 100, name));
        assertEquals(Stage.DONE, report.stage(), report.toString());
        var count = "SELECT count(*) FROM " + qualified(provider, name);
        assertEquals(List.of("3000"), strings(into, count));
        assertEquals(List.of("1500"), strings(into, count + " WHERE " + lower));
        // Its rows are read in one statement, in batches of 100.
        assertEquals(
            1,
            sent.stream()
                .filter(s -> s.purpose() == Purpose.TRANSFER && s.text().startsWith("SELECT"))
                .filter(s -> s.text().contains(name) && s.text().endsWith(" r"))
                .count(),
            sent.toString());
        assertEquals(
            30, sent.stream().filter(s -> s.text().startsWith("INSERT")).count(), sent.toString());
      } finally {
        execute(from, "DROP TABLE " + qualified(provider, name));
        execute(into, "DROP TABLE " + qualified(provider, name));
      }
    }
  }

  @ParameterizedTest
  @MethodSource(TYPES)
  @Timeout(120)
  void copiesAnEnumKeyInTheOrderOfItsValues(Provider provider) throws Exception {
    assumeTrue(provider != Provider.POSTGRESQL, "an enum of PostgreSQL is a type of its own");
    var name = unique("transfer_enum");
    var columns = "e enum('b', 'a', 'c') PRIMARY KEY, n integer";
    try (var from = open(provider, TestServer.DATABASE);
        var into = open(provider, TestServer.SPACED_DATABASE)) {
      execute(from, "CREATE TABLE " + qualified(provider, name) + " (" + columns + ")");
      execute(into, "CREATE TABLE " + qualified(provider, name) + " (" + columns + ")");
      try {
        execute(
            from,
            "INSERT INTO " + qualified(provider, name) + " VALUES ('a', 1), ('b', 2), ('c', 3)");
        var report = run(provider, from, into, Existing.STOP, Commit.TABLE, 1, name);
        assertEquals(Stage.DONE, report.stage(), report.toString());
        var all = "SELECT e, n FROM " + qualified(provider, name) + " ORDER BY n";
        assertEquals(List.of("a\t1", "b\t2", "c\t3"), strings(into, all));
      } finally {
        execute(from, "DROP TABLE " + qualified(provider, name));
        execute(into, "DROP TABLE " + qualified(provider, name));
      }
    }
  }

  @ParameterizedTest
  @MethodSource(TYPES)
  void largeValuesAreWrittenFewAtATimeFromTheFirstBatchOn(Provider provider) throws Exception {
    var pg = provider == Provider.POSTGRESQL;
    var name = unique("transfer_large");
    var columns = "id integer PRIMARY KEY, t " + (pg ? "text" : "longtext");
    try (var from = open(provider, TestServer.DATABASE);
        var into = open(provider, TestServer.SPACED_DATABASE)) {
      execute(from, "CREATE TABLE " + qualified(provider, name) + " (" + columns + ")");
      execute(into, "CREATE TABLE " + qualified(provider, name) + " (" + columns + ")");
      try {
        for (var i = 0; i < 12; i++) {
          execute(
              from,
              "INSERT INTO " + qualified(provider, name) + " VALUES (" + i + ", repeat('x', "
                  + 1024 * 1024 + "))");
        }
        var sent = new CopyOnWriteArrayList<Sent>();
        var report = Journal.recording(
            sent::add, () -> run(provider, from, into, Existing.STOP, Commit.TABLE, 100, name));
        assertEquals(Stage.DONE, report.stage(), report.toString());
        // 2 MB a row, as it is counted, of which three fit the budget of 8 MB.
        assertEquals(
            List.of(3L, 3L, 3L, 3L),
            sent.stream()
                .filter(s -> s.text().startsWith("INSERT"))
                .map(s -> ((Outcome.Changed) s.outcome()).count())
                .toList());
        var length = "SELECT sum(length(t)) FROM " + qualified(provider, name);
        assertEquals(List.of(String.valueOf(12L * 1024 * 1024)), strings(into, length));
      } finally {
        execute(from, "DROP TABLE " + qualified(provider, name));
        execute(into, "DROP TABLE " + qualified(provider, name));
      }
    }
  }

  @ParameterizedTest
  @MethodSource(TYPES)
  void aSequenceOnlyMovesForward(Provider provider) throws Exception {
    var pg = provider == Provider.POSTGRESQL;
    var name = unique("transfer_sequence");
    var key = pg
        ? "id integer GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY"
        : "id integer AUTO_INCREMENT PRIMARY KEY";
    try (var from = open(provider, TestServer.DATABASE);
        var into = open(provider, TestServer.SPACED_DATABASE)) {
      execute(from, "CREATE TABLE " + qualified(provider, name) + " (id integer PRIMARY KEY)");
      execute(into, "CREATE TABLE " + qualified(provider, name) + " (" + key + ")");
      try {
        // Keys below the sequence's least value leave it where it is.
        execute(from, "INSERT INTO " + qualified(provider, name) + " VALUES (-5), (-3)");
        var below = run(provider, from, into, Existing.STOP, Commit.TABLE, 10, name);
        assertEquals(Stage.DONE, below.stage(), below.toString());
        execute(into, insertDefault(provider, name));
        assertEquals("-5\n-3\n1", text(into, provider, target(provider, name)));

        // Keys behind the sequence do not move it back.
        execute(
            from,
            "DELETE FROM " + qualified(provider, name),
            "INSERT INTO " + qualified(provider, name) + " VALUES (2)");
        execute(
            into,
            pg
                ? "SELECT pg_catalog.setval(pg_catalog.pg_get_serial_sequence('"
                    + qualified(provider, name) + "', 'id'), 100)"
                : "ALTER TABLE " + qualified(provider, name) + " AUTO_INCREMENT = 101");
        var behind = run(provider, from, into, Existing.APPEND, Commit.TABLE, 10, name);
        assertEquals(Stage.DONE, behind.stage(), behind.toString());
        execute(into, insertDefault(provider, name));
        assertEquals("-5\n-3\n1\n2\n101", text(into, provider, target(provider, name)));
      } finally {
        execute(from, "DROP TABLE " + qualified(provider, name));
        execute(into, "DROP TABLE " + qualified(provider, name));
      }
    }
  }

  @ParameterizedTest
  @MethodSource(TYPES)
  void aSequenceThatCountsDownMovesDown(Provider provider) throws Exception {
    assumeTrue(provider == Provider.POSTGRESQL, "an auto-increment only counts up");
    var name = unique("transfer_down");
    try (var from = open(provider, TestServer.DATABASE);
        var into = open(provider, TestServer.SPACED_DATABASE)) {
      execute(from, "CREATE TABLE " + qualified(provider, name) + " (id integer PRIMARY KEY)");
      execute(
          into,
          "CREATE TABLE " + qualified(provider, name)
              + " (id integer GENERATED BY DEFAULT AS IDENTITY (INCREMENT BY -1) PRIMARY KEY)");
      try {
        execute(from, "INSERT INTO " + qualified(provider, name) + " VALUES (-1), (-2), (-3)");
        var copied = run(provider, from, into, Existing.STOP, Commit.TABLE, 10, name);
        assertEquals(Stage.DONE, copied.stage(), copied.toString());
        execute(into, insertDefault(provider, name));
        assertEquals("-4\n-3\n-2\n-1", text(into, provider, target(provider, name)));

        // Keys behind the sequence do not move it back.
        execute(
            from,
            "DELETE FROM " + qualified(provider, name),
            "INSERT INTO " + qualified(provider, name) + " VALUES (-5)");
        execute(
            into,
            "SELECT pg_catalog.setval(pg_catalog.pg_get_serial_sequence('"
                + qualified(provider, name) + "', 'id'), -100)");
        var behind = run(provider, from, into, Existing.APPEND, Commit.TABLE, 10, name);
        assertEquals(Stage.DONE, behind.stage(), behind.toString());
        execute(into, insertDefault(provider, name));
        assertEquals("-101\n-5\n-4\n-3\n-2\n-1", text(into, provider, target(provider, name)));
      } finally {
        execute(from, "DROP TABLE " + qualified(provider, name));
        execute(into, "DROP TABLE " + qualified(provider, name));
      }
    }
  }

  @ParameterizedTest
  @MethodSource(TYPES)
  void aZeroOfAnAutoIncrementIsCopiedAsZero(Provider provider) throws Exception {
    assumeTrue(provider != Provider.POSTGRESQL, "a sequence of PostgreSQL takes a zero as it is");
    var name = unique("transfer_zero");
    try (var from = open(provider, TestServer.DATABASE);
        var into = open(provider, TestServer.SPACED_DATABASE)) {
      execute(from, "CREATE TABLE " + qualified(provider, name) + " (id integer PRIMARY KEY)");
      execute(
          into,
          "CREATE TABLE " + qualified(provider, name) + " (id integer AUTO_INCREMENT PRIMARY KEY)");
      try {
        execute(from, "INSERT INTO " + qualified(provider, name) + " VALUES (0), (1), (2)");
        var report = run(provider, from, into, Existing.STOP, Commit.TABLE, 10, name);
        assertEquals(Stage.DONE, report.stage(), report.toString());
        assertEquals("0\n1\n2", text(into, provider, target(provider, name)));
        // The session's other modes stay.
        assertTrue(
            strings(into, "SELECT @@SESSION.sql_mode").getFirst().contains("STRICT_TRANS_TABLES"),
            strings(into, "SELECT @@SESSION.sql_mode").toString());
      } finally {
        execute(from, "DROP TABLE " + qualified(provider, name));
        execute(into, "DROP TABLE " + qualified(provider, name));
      }
    }
  }

  @ParameterizedTest
  @MethodSource(TYPES)
  void copiesMoneyWhateverMonetaryLocaleTheSessionsHad(Provider provider) throws Exception {
    assumeTrue(provider == Provider.POSTGRESQL, "money is PostgreSQL's");
    var name = unique("transfer_money");
    try (var from = open(provider, TestServer.DATABASE);
        var into = open(provider, TestServer.SPACED_DATABASE)) {
      var columns = " (id integer PRIMARY KEY, m money)";
      execute(from, "CREATE TABLE " + qualified(provider, name) + columns);
      execute(into, "CREATE TABLE " + qualified(provider, name) + columns);
      try {
        execute(
            from,
            "INSERT INTO " + qualified(provider, name)
                + " VALUES (1, '1234567.89'), (2, '-0.01'), (3, NULL)",
            "SET lc_monetary = 'en_US.utf8'");
        execute(into, "SET lc_monetary = 'en_US.utf8'");
        var report = run(provider, from, into, Existing.STOP, Commit.TABLE, 10, name);
        assertEquals(Stage.DONE, report.stage(), report.toString());
        // Both sessions write and read money in one locale, which each server has.
        assertEquals(List.of("C"), strings(from, "SHOW lc_monetary"));
        assertEquals(List.of("C"), strings(into, "SHOW lc_monetary"));
        var exact =
            "SELECT id, CAST(m AS numeric) FROM " + qualified(provider, name) + " ORDER BY id";
        assertEquals(List.of("1\t1234567.89", "2\t-0.01", "3\tnull"), strings(into, exact));
      } finally {
        execute(from, "DROP TABLE " + qualified(provider, name));
        execute(into, "DROP TABLE " + qualified(provider, name));
      }
    }
  }

  @ParameterizedTest
  @MethodSource(TYPES)
  void aTableIsNotEmptiedWhereAKeyOfATableNotCopiedWouldDeleteRowsWithIt(Provider provider)
      throws Exception {
    var parent = unique("transfer_cascaded");
    var child = unique("transfer_cascading");
    try (var from = open(provider, TestServer.DATABASE);
        var into = open(provider, TestServer.SPACED_DATABASE)) {
      for (var connection : List.of(from, into)) {
        execute(
            connection,
            "CREATE TABLE " + qualified(provider, parent) + " (id integer PRIMARY KEY)");
      }
      execute(
          into,
          "CREATE TABLE " + qualified(provider, child) + " (id integer PRIMARY KEY, parent integer,"
              + " FOREIGN KEY (parent) REFERENCES " + qualified(provider, parent)
              + " (id) ON DELETE CASCADE)");
      try {
        execute(from, "INSERT INTO " + qualified(provider, parent) + " VALUES (1)");
        execute(
            into,
            "INSERT INTO " + qualified(provider, parent) + " VALUES (7)",
            "INSERT INTO " + qualified(provider, child) + " VALUES (1, 7)");
        var report = run(provider, from, into, Existing.EMPTY, Commit.TABLE, 10, parent);
        var entry = report.tables().getFirst();
        assertEquals(State.FAILED, entry.state(), report.toString());
        assertTrue(entry.problem().contains("delete rows of " + child), entry.problem());
        assertEquals("7", text(into, provider, target(provider, parent)));
        assertEquals("1\t7", text(into, provider, target(provider, child)));
      } finally {
        execute(into, "DROP TABLE " + qualified(provider, child));
        for (var connection : List.of(from, into)) {
          execute(connection, "DROP TABLE " + qualified(provider, parent));
        }
      }
    }
  }

  @ParameterizedTest
  @MethodSource(TYPES)
  void aFailedCopyKeepsTheRowsItWasToDelete(Provider provider) throws Exception {
    var name = unique("transfer_kept_rows");
    try (var from = open(provider, TestServer.DATABASE);
        var into = open(provider, TestServer.SPACED_DATABASE)) {
      execute(
          from,
          "CREATE TABLE " + qualified(provider, name) + " (id integer PRIMARY KEY, v varchar(20))");
      execute(
          into,
          "CREATE TABLE " + qualified(provider, name) + " (id integer PRIMARY KEY, v varchar(2))");
      try {
        execute(from, "INSERT INTO " + qualified(provider, name) + " VALUES (1, 'far too long')");
        execute(into, "INSERT INTO " + qualified(provider, name) + " VALUES (7, 'ok')");
        for (var commit : Commit.values()) {
          var failed = run(provider, from, into, Existing.EMPTY, commit, 10, name);
          assertEquals(State.FAILED, failed.tables().getFirst().state(), failed.toString());
          assertEquals("7\tok", text(into, provider, target(provider, name)), commit.name());
        }
      } finally {
        execute(from, "DROP TABLE " + qualified(provider, name));
        execute(into, "DROP TABLE " + qualified(provider, name));
      }
    }
  }

  @ParameterizedTest
  @MethodSource(TYPES)
  void aTableThatRefersToItselfIsCopiedInTheOrderOfItsKey(Provider provider) throws Exception {
    var name = unique("transfer_self");
    var columns = "id integer PRIMARY KEY, parent integer, FOREIGN KEY (parent) REFERENCES "
        + qualified(provider, name) + " (id)";
    try (var from = open(provider, TestServer.DATABASE);
        var into = open(provider, TestServer.SPACED_DATABASE)) {
      execute(from, "CREATE TABLE " + qualified(provider, name) + " (" + columns + ")");
      execute(into, "CREATE TABLE " + qualified(provider, name) + " (" + columns + ")");
      try {
        execute(
            from, "INSERT INTO " + qualified(provider, name) + " VALUES (1, NULL), (2, 1), (3, 2)");
        var copied = run(provider, from, into, Existing.STOP, Commit.TABLE, 1, name);
        assertEquals(Stage.DONE, copied.stage(), copied.toString());
        assertEquals("1\tnull\n2\t1\n3\t2", text(into, provider, target(provider, name)));

        // A row that refers to one after it in the key's order fails, and the failure says why.
        execute(
            from,
            "INSERT INTO " + qualified(provider, name) + " VALUES (9, NULL)",
            "UPDATE " + qualified(provider, name) + " SET parent = 9 WHERE id = 1");
        execute(
            into,
            "DELETE FROM " + qualified(provider, name) + " WHERE id = 3",
            "DELETE FROM " + qualified(provider, name) + " WHERE id = 2",
            "DELETE FROM " + qualified(provider, name) + " WHERE id = 1");
        // A batch of one row, as PostgreSQL checks the key once a statement's rows are in.
        var failed = run(provider, from, into, Existing.STOP, Commit.TABLE, 1, name);
        var entry = failed.tables().getFirst();
        if (provider == Provider.POSTGRESQL) {
          assertEquals(State.FAILED, entry.state(), failed.toString());
          assertTrue(entry.problem().contains("refer to rows of their own table"), entry.problem());
        } else {
          // Written with the session's checks of keys off, which are on again after it.
          assertEquals(State.COPIED, entry.state(), failed.toString());
          assertEquals("1\t9\n2\t1\n3\t2\n9\tnull", text(into, provider, target(provider, name)));
          assertEquals(List.of("1"), strings(into, "SELECT @@SESSION.foreign_key_checks"));
        }
      } finally {
        execute(from, "DROP TABLE " + qualified(provider, name));
        execute(into, "DROP TABLE " + qualified(provider, name));
      }
    }
  }

  @ParameterizedTest
  @MethodSource(TYPES)
  void aTableIsNotCopiedIntoItself(Provider provider) throws Exception {
    var name = unique("transfer_itself");
    try (var from = open(provider, TestServer.DATABASE);
        var into = open(provider, TestServer.DATABASE)) {
      execute(from, "CREATE TABLE " + qualified(provider, name) + " (id integer PRIMARY KEY)");
      try {
        execute(from, "INSERT INTO " + qualified(provider, name) + " VALUES (1), (2)");
        var report = Copier.run(
            new Transfer(
                List.of(new Copy(source(provider, name), source(provider, name), Existing.EMPTY)),
                Commit.TABLE,
                OnError.STOP,
                10),
            new SqlSource(from, provider),
            new SqlTarget(into, provider, version(into), false),
            told -> {});
        assertEquals(Stage.STOPPED, report.stage(), report.toString());
        var entry = report.tables().getFirst();
        assertEquals(State.FAILED, entry.state());
        assertTrue(entry.problem().contains("the same table"), entry.problem());
        assertEquals("1\n2", text(from, provider, source(provider, name)));
      } finally {
        execute(from, "DROP TABLE " + qualified(provider, name));
      }
    }
  }

  @ParameterizedTest
  @MethodSource(TYPES)
  void createsMissingTablesAndAddsTheirKeysAndIndexesAfterTheRows(Provider provider)
      throws Exception {
    var pg = provider == Provider.POSTGRESQL;
    var parent = unique("transfer_made_parent");
    var child = unique("transfer_made_child");
    try (var from = open(provider, TestServer.DATABASE);
        var into = open(provider, TestServer.SPACED_DATABASE)) {
      execute(
          from,
          "CREATE TABLE " + qualified(provider, parent) + " ("
              + (pg
                  ? "id integer GENERATED ALWAYS AS IDENTITY PRIMARY KEY,"
                  : "id int AUTO_INCREMENT PRIMARY KEY,")
              + " name varchar(20) NOT NULL DEFAULT 'none', CONSTRAINT "
              + provider.quote(parent + "_name") + " UNIQUE (name),"
              + " CHECK (char_length(name) > 0))",
          "CREATE TABLE " + qualified(provider, child) + " ("
              + (pg ? "id serial PRIMARY KEY," : "id int AUTO_INCREMENT PRIMARY KEY,")
              + " parent_id integer, note varchar(30),"
              + " FOREIGN KEY (parent_id) REFERENCES " + qualified(provider, parent) + " (id))",
          "CREATE INDEX " + provider.quote(child + "_note") + " ON " + qualified(provider, child)
              + " (note)",
          "INSERT INTO " + qualified(provider, parent) + " (name) VALUES ('a'), ('b'), ('c')",
          "INSERT INTO " + qualified(provider, child) + " (parent_id, note)"
              + " VALUES (1, 'x'), (3, 'y'), (3, NULL)");
      try {
        var sent = new CopyOnWriteArrayList<Sent>();
        var report = Journal.recording(
            sent::add,
            () -> Copier.run(
                new Transfer(
                    // The table that refers to the other first: its key comes after both's rows.
                    List.of(
                        new Copy(source(provider, child), target(provider, child), Existing.STOP),
                        new Copy(
                            source(provider, parent), target(provider, parent), Existing.STOP)),
                    Commit.TABLE,
                    OnError.STOP,
                    2),
                new SqlSource(from, provider),
                new SqlTarget(into, provider, version(into), false),
                told -> {}));

        assertEquals(Stage.DONE, report.stage(), report.toString());
        assertTrue(report.tables().stream().allMatch(Report.Entry::created), report.toString());
        for (var name : List.of(parent, child)) {
          assertEquals(
              text(from, provider, source(provider, name)),
              text(into, provider, target(provider, name)));
        }
        // Its key refers to the target's table, and its index is there, both added after the rows.
        var keys = Catalog.foreignKeys(into, provider, target(provider, child));
        assertEquals(1, keys.size(), keys.toString());
        assertEquals(parent, keys.getFirst().referenced().name());
        assertEquals(
            TestServer.SPACED_DATABASE,
            keys.getFirst().referenced().container().database().name());
        var indexes = Catalog.indexes(into, provider, target(provider, child));
        assertTrue(
            indexes.stream().anyMatch(i -> i.columns().equals(List.of("note"))),
            indexes.toString());
        var texts = sent.stream().map(Sent::text).toList();
        var lastInsert =
            texts.stream().filter(t -> t.startsWith("INSERT")).toList().getLast();
        assertTrue(
            texts.indexOf(lastInsert)
                < texts.indexOf(texts.stream()
                    .filter(t -> t.startsWith("ALTER TABLE") && t.contains("FOREIGN KEY"))
                    .findFirst()
                    .orElseThrow()),
            texts.toString());
        // Its default and its constraints came with it, and its counter goes on past the rows.
        execute(
            into,
            insertDefault(provider, child),
            pg
                ? "INSERT INTO " + qualified(provider, parent) + " DEFAULT VALUES"
                : "INSERT INTO " + qualified(provider, parent) + " () VALUES ()");
        assertEquals(
            List.of("4\tnone"),
            strings(into, "SELECT id, name FROM " + qualified(provider, parent) + " WHERE id > 3"));
        assertEquals(
            List.of("4"),
            strings(into, "SELECT id FROM " + qualified(provider, child) + " WHERE id > 3"));
        assertThrows(
            SQLException.class,
            () -> execute(
                into, "INSERT INTO " + qualified(provider, parent) + " (name) VALUES ('a')"));
        assertThrows(
            SQLException.class,
            () -> execute(
                into, "INSERT INTO " + qualified(provider, child) + " (parent_id) VALUES (99)"));
      } finally {
        execute(from, "DROP TABLE " + qualified(provider, child));
        execute(from, "DROP TABLE " + qualified(provider, parent));
        execute(into, "DROP TABLE IF EXISTS " + qualified(provider, child));
        execute(into, "DROP TABLE IF EXISTS " + qualified(provider, parent));
      }
    }
  }

  @ParameterizedTest
  @MethodSource(TYPES)
  void createsATableWithAQuestionMarkButNotAPartitionedOne(Provider provider) throws Exception {
    assumeTrue(provider == Provider.POSTGRESQL, "the operator and the refusal are PostgreSQL's");
    var asked = unique("transfer_asked");
    var parted = unique("transfer_parted");
    try (var from = open(provider, TestServer.DATABASE);
        var into = open(provider, TestServer.SPACED_DATABASE)) {
      execute(
          from,
          "CREATE TABLE " + qualified(provider, asked) + " (id integer PRIMARY KEY,"
              + " data jsonb CHECK (data ? 'k'))",
          "INSERT INTO " + qualified(provider, asked) + " VALUES (1, '{\"k\": 1}')",
          "CREATE TABLE " + qualified(provider, parted) + " (id integer) PARTITION BY RANGE (id)");
      try {
        var report = Copier.run(
            new Transfer(
                List.of(
                    new Copy(source(provider, asked), target(provider, asked), Existing.STOP),
                    new Copy(source(provider, parted), target(provider, parted), Existing.STOP)),
                Commit.TABLE,
                OnError.SKIP,
                10),
            new SqlSource(from, provider),
            new SqlTarget(into, provider, version(into), false),
            told -> {});

        assertEquals(Stage.DONE, report.stage(), report.toString());
        assertEquals(State.COPIED, report.tables().getFirst().state(), report.toString());
        assertEquals("1\t{\"k\": 1}", text(into, provider, target(provider, asked)));
        var refused = report.tables().get(1);
        assertEquals(State.FAILED, refused.state());
        assertTrue(refused.problem().contains(parted + " is partitioned"), refused.problem());
      } finally {
        execute(from, "DROP TABLE " + qualified(provider, asked));
        execute(from, "DROP TABLE " + qualified(provider, parted));
        execute(into, "DROP TABLE IF EXISTS " + qualified(provider, asked));
      }
    }
  }

  @ParameterizedTest
  @MethodSource(TYPES)
  void tablesThatReferToEachOtherInACircleAreCopiedWhereTheServerLetsThem(Provider provider)
      throws Exception {
    var a = unique("transfer_circle_a");
    var b = unique("transfer_circle_b");
    var statements = List.of(
        "CREATE TABLE " + qualified(provider, a) + " (id integer PRIMARY KEY, b_id integer)",
        "CREATE TABLE " + qualified(provider, b) + " (id integer PRIMARY KEY, a_id integer"
            + ", FOREIGN KEY (a_id) REFERENCES " + qualified(provider, a) + " (id))",
        "ALTER TABLE " + qualified(provider, a) + " ADD FOREIGN KEY (b_id) REFERENCES "
            + qualified(provider, b) + " (id)");
    try (var from = open(provider, TestServer.DATABASE);
        var into = open(provider, TestServer.SPACED_DATABASE)) {
      for (var sql : statements) {
        execute(from, sql);
        execute(into, sql);
      }
      try {
        execute(
            from,
            "INSERT INTO " + qualified(provider, a) + " VALUES (1, NULL)",
            "INSERT INTO " + qualified(provider, b) + " VALUES (1, 1)",
            "UPDATE " + qualified(provider, a) + " SET b_id = 1");

        var report = Copier.run(
            new Transfer(
                List.of(
                    new Copy(source(provider, a), target(provider, a), Existing.STOP),
                    new Copy(source(provider, b), target(provider, b), Existing.STOP)),
                Commit.TABLE,
                OnError.STOP,
                10),
            new SqlSource(from, provider),
            new SqlTarget(into, provider, version(into), false),
            told -> {});

        if (provider == Provider.POSTGRESQL) {
          // No order serves them, and the server has no switch for its checks: the failure says so.
          assertEquals(Stage.STOPPED, report.stage(), report.toString());
          var failed = report.in(State.FAILED).getFirst();
          assertTrue(failed.problem().endsWith(Copier.CIRCLE), failed.problem());
        } else {
          assertEquals(Stage.DONE, report.stage(), report.toString());
          assertEquals("1\t1", text(into, provider, target(provider, a)));
          assertEquals("1\t1", text(into, provider, target(provider, b)));
          assertEquals(List.of("1"), strings(into, "SELECT @@SESSION.foreign_key_checks"));
        }
      } finally {
        for (var connection : List.of(from, into)) {
          execute(
              connection,
              "ALTER TABLE " + qualified(provider, a) + " DROP "
                  + (provider == Provider.POSTGRESQL ? "CONSTRAINT " : "FOREIGN KEY ")
                  + provider.quote(constraint(connection, provider, a)));
          execute(connection, "DROP TABLE " + qualified(provider, b));
          execute(connection, "DROP TABLE " + qualified(provider, a));
        }
      }
    }
  }

  @ParameterizedTest
  @MethodSource(TYPES)
  void tablesInACircleOrReferringToThemselvesAreEmptiedAndCopiedAgain(Provider provider)
      throws Exception {
    assumeTrue(provider != Provider.POSTGRESQL, "only MySQL and MariaDB turn their checks off");
    var a = unique("transfer_again_a");
    var b = unique("transfer_again_b");
    var self = unique("transfer_again_self");
    var outside = unique("transfer_again_outside");
    var statements = List.of(
        "CREATE TABLE " + qualified(provider, a) + " (id integer PRIMARY KEY, b_id integer)",
        "CREATE TABLE " + qualified(provider, b) + " (id integer PRIMARY KEY, a_id integer"
            + ", FOREIGN KEY (a_id) REFERENCES " + qualified(provider, a) + " (id))",
        "ALTER TABLE " + qualified(provider, a) + " ADD CONSTRAINT " + provider.quote(a + "_b")
            + " FOREIGN KEY (b_id) REFERENCES " + qualified(provider, b) + " (id)",
        "CREATE TABLE " + qualified(provider, self) + " (id integer PRIMARY KEY,"
            + " parent_id integer, FOREIGN KEY (parent_id) REFERENCES "
            + qualified(provider, self) + " (id))");
    try (var from = open(provider, TestServer.DATABASE);
        var into = open(provider, TestServer.SPACED_DATABASE)) {
      for (var sql : statements) {
        execute(from, sql);
        execute(into, sql);
      }
      try {
        execute(
            from,
            "INSERT INTO " + qualified(provider, a) + " VALUES (1, NULL), (2, NULL)",
            "INSERT INTO " + qualified(provider, b) + " VALUES (1, 1), (2, 2)",
            "UPDATE " + qualified(provider, a) + " SET b_id = 1",
            "INSERT INTO " + qualified(provider, self) + " VALUES (1, NULL), (2, 1), (3, 2)");
        var transfer = new Transfer(
            List.of(
                new Copy(source(provider, a), target(provider, a), Existing.EMPTY),
                new Copy(source(provider, b), target(provider, b), Existing.EMPTY),
                new Copy(source(provider, self), target(provider, self), Existing.EMPTY)),
            Commit.TABLE,
            OnError.STOP,
            10);

        // The second time, each table has rows that the others' and its own rows refer to.
        for (var time = 1; time <= 2; time++) {
          var report = Copier.run(
              transfer,
              new SqlSource(from, provider),
              new SqlTarget(into, provider, version(into), false),
              told -> {});

          assertEquals(Stage.DONE, report.stage(), report.toString());
          assertEquals(null, report.problem(), report.toString());
          assertEquals("1\t1\n2\t1", text(into, provider, target(provider, a)));
          assertEquals("1\t1\n2\t2", text(into, provider, target(provider, b)));
          assertEquals("1\tnull\n2\t1\n3\t2", text(into, provider, target(provider, self)));
          assertEquals(List.of("1"), strings(into, "SELECT @@SESSION.foreign_key_checks"));
        }

        // A table of the target outside the copy refers to a row of a that the source lacks:
        // emptying a fails, as the server would refuse it, and all rows stay.
        execute(
            into,
            "CREATE TABLE " + qualified(provider, outside) + " (id integer PRIMARY KEY,"
                + " a_id integer, FOREIGN KEY (a_id) REFERENCES " + qualified(provider, a)
                + " (id))",
            "INSERT INTO " + qualified(provider, outside) + " VALUES (1, 2)");
        execute(
            from,
            "UPDATE " + qualified(provider, b) + " SET a_id = 1",
            "DELETE FROM " + qualified(provider, a) + " WHERE id = 2");

        var report = Copier.run(
            transfer,
            new SqlSource(from, provider),
            new SqlTarget(into, provider, version(into), false),
            told -> {});

        assertEquals(Stage.STOPPED, report.stage(), report.toString());
        var failed = report.in(State.FAILED).getFirst();
        assertTrue(
            failed.problem().contains("1 rows of " + outside + " refer by its foreign key"),
            failed.problem());
        assertEquals("1\t1\n2\t1", text(into, provider, target(provider, a)));
        assertEquals("1\t1\n2\t2", text(into, provider, target(provider, b)));
        assertEquals(List.of("1"), strings(into, "SELECT @@SESSION.foreign_key_checks"));
      } finally {
        execute(into, "DROP TABLE IF EXISTS " + qualified(provider, outside));
        for (var connection : List.of(from, into)) {
          execute(
              connection,
              "ALTER TABLE " + qualified(provider, a) + " DROP FOREIGN KEY "
                  + provider.quote(a + "_b"));
          execute(connection, "DROP TABLE " + qualified(provider, b));
          execute(connection, "DROP TABLE " + qualified(provider, a));
          execute(connection, "DROP TABLE " + qualified(provider, self));
        }
      }
    }
  }

  @ParameterizedTest
  @MethodSource(TYPES)
  void aRunTurnsOnTheChecksOfKeysThatTheTargetsSessionHadOff(Provider provider) throws Exception {
    assumeTrue(provider != Provider.POSTGRESQL, "only MySQL and MariaDB turn their checks off");
    var name = unique("transfer_checks");
    try (var from = open(provider, TestServer.DATABASE);
        var into = open(provider, TestServer.SPACED_DATABASE)) {
      for (var connection : List.of(from, into)) {
        execute(connection, "CREATE TABLE " + qualified(provider, name) + " (id integer)");
      }
      try {
        // As a run before that could not turn them on again would have left them.
        execute(into, "SET SESSION foreign_key_checks = 0");

        var report = run(provider, from, into, Existing.STOP, Commit.TABLE, 10, name);

        assertEquals(Stage.DONE, report.stage(), report.toString());
        assertEquals(List.of("1"), strings(into, "SELECT @@SESSION.foreign_key_checks"));
      } finally {
        for (var connection : List.of(from, into)) {
          execute(connection, "DROP TABLE " + qualified(provider, name));
        }
      }
    }
  }

  // The name of the table's one foreign key.
  private static String constraint(Connection connection, Provider provider, String table)
      throws Exception {
    var container = container(provider, connection.getCatalog());
    return Catalog.foreignKeys(connection, provider, new Table(container, table, Table.Kind.TABLE))
        .stream()
        .filter(key -> key.table().name().equals(table))
        .findFirst()
        .orElseThrow()
        .name();
  }

  @ParameterizedTest
  @MethodSource(TYPES)
  void dropsAndCreatesATableOfOtherColumns(Provider provider) throws Exception {
    var name = unique("transfer_anew");
    try (var from = open(provider, TestServer.DATABASE);
        var into = open(provider, TestServer.SPACED_DATABASE)) {
      execute(
          from,
          "CREATE TABLE " + qualified(provider, name) + " (id integer PRIMARY KEY, v varchar(5))",
          "INSERT INTO " + qualified(provider, name) + " VALUES (1, 'a'), (2, 'b')");
      execute(
          into,
          "CREATE TABLE " + qualified(provider, name) + " (other integer)",
          "INSERT INTO " + qualified(provider, name) + " VALUES (7)");
      try {
        var report = Copier.run(
            new Transfer(
                List.of(new Copy(source(provider, name), target(provider, name), Existing.STOP)),
                Tables.DROP_AND_CREATE,
                Commit.TABLE,
                OnError.STOP,
                10),
            new SqlSource(from, provider),
            new SqlTarget(into, provider, version(into), false),
            told -> {});

        assertEquals(Stage.DONE, report.stage(), report.toString());
        assertEquals("1\ta\n2\tb", text(into, provider, target(provider, name)));
      } finally {
        execute(from, "DROP TABLE " + qualified(provider, name));
        execute(into, "DROP TABLE IF EXISTS " + qualified(provider, name));
      }
    }
  }

  @ParameterizedTest
  @MethodSource(TYPES)
  void copiesTablesUnderOtherNamesBesideThemselves(Provider provider) throws Exception {
    var parent = unique("transfer_named_parent");
    var child = unique("transfer_named_child");
    var parentCopy = parent + "_copy";
    var childCopy = child + "_copy";
    try (var from = open(provider, TestServer.DATABASE);
        var into = open(provider, TestServer.DATABASE)) {
      execute(
          from,
          "CREATE TABLE " + qualified(provider, parent) + " (id integer PRIMARY KEY,"
              + " code varchar(5), CONSTRAINT " + provider.quote(parent + "_code")
              + " UNIQUE (code))",
          "CREATE TABLE " + qualified(provider, child) + " (id integer PRIMARY KEY,"
              + " parent_id integer, CONSTRAINT " + provider.quote(child + "_parent")
              + " FOREIGN KEY (parent_id) REFERENCES " + qualified(provider, parent) + " (id))",
          "CREATE INDEX " + provider.quote(child + "_by_parent") + " ON "
              + qualified(provider, child) + " (parent_id)",
          "INSERT INTO " + qualified(provider, parent) + " VALUES (1, 'a'), (2, 'b')",
          "INSERT INTO " + qualified(provider, child) + " VALUES (10, 2)");
      try {
        // On the same server and database: the names of their constraints and indexes are taken.
        var report = Copier.run(
            new Transfer(
                List.of(
                    new Copy(source(provider, parent), source(provider, parentCopy), Existing.STOP),
                    new Copy(source(provider, child), source(provider, childCopy), Existing.STOP)),
                Commit.TABLE,
                OnError.STOP,
                10),
            new SqlSource(from, provider),
            new SqlTarget(into, provider, version(into), false),
            told -> {});

        assertEquals(Stage.DONE, report.stage(), report.toString());
        assertEquals("10\t2", text(into, provider, source(provider, childCopy)));
        var keys = Catalog.foreignKeys(into, provider, source(provider, childCopy));
        assertEquals(
            List.of(parentCopy),
            keys.stream()
                .filter(k -> k.table().name().equals(childCopy))
                .map(k -> k.referenced().name())
                .toList());
        assertThrows(
            SQLException.class,
            () -> execute(
                into, "INSERT INTO " + qualified(provider, parentCopy) + " VALUES (3, 'a')"));
      } finally {
        for (var table : List.of(childCopy, child, parentCopy, parent)) {
          execute(from, "DROP TABLE IF EXISTS " + qualified(provider, table));
        }
      }
    }
  }

  @ParameterizedTest
  @MethodSource(TYPES)
  void skipsTheRowsTheTargetRefusesAndListsThem(Provider provider) throws Exception {
    var name = unique("transfer_rows");
    try (var from = open(provider, TestServer.DATABASE);
        var into = open(provider, TestServer.SPACED_DATABASE)) {
      execute(from, "CREATE TABLE " + qualified(provider, name) + " (id integer PRIMARY KEY)");
      execute(into, "CREATE TABLE " + qualified(provider, name) + " (id integer PRIMARY KEY)");
      try {
        execute(
            from,
            "INSERT INTO " + qualified(provider, name)
                + " VALUES (1), (2), (3), (4), (5), (6), (7)");
        execute(into, "INSERT INTO " + qualified(provider, name) + " VALUES (3), (6)");

        var report = Copier.run(
            new Transfer(
                List.of(new Copy(source(provider, name), target(provider, name), Existing.APPEND)),
                Commit.TABLE,
                OnError.SKIP_ROW,
                4),
            new SqlSource(from, provider),
            new SqlTarget(into, provider, version(into), false),
            told -> {});

        assertEquals(Stage.DONE, report.stage(), report.toString());
        var table = report.tables().getFirst();
        assertEquals(State.COPIED, table.state());
        assertEquals(5, table.kept());
        assertEquals(2, table.skipped());
        assertEquals(
            List.of("3 id = 3", "6 id = 6"),
            report.skipped().stream().map(r -> r.row() + " " + r.key()).toList());
        assertTrue(!report.skipped().getFirst().message().isBlank());
        assertEquals("1\n2\n3\n4\n5\n6\n7", text(into, provider, target(provider, name)));
      } finally {
        execute(from, "DROP TABLE " + qualified(provider, name));
        execute(into, "DROP TABLE " + qualified(provider, name));
      }
    }
  }

  @ParameterizedTest
  @MethodSource(TYPES)
  void aConstraintOrIndexWhoseNameTheTargetHoldsTakesANameOfTheServers(Provider provider)
      throws Exception {
    var pg = provider == Provider.POSTGRESQL;
    var parent = unique("transfer_named_parent");
    var child = unique("transfer_named_child");
    var other = unique("transfer_named_other");
    var key = child + "_fk";
    var index = child + "_ix";
    var single = child + "_u";
    try (var from = open(provider, TestServer.DATABASE);
        var into = open(provider, TestServer.SPACED_DATABASE)) {
      execute(
          from,
          "CREATE TABLE " + qualified(provider, parent) + " (id integer PRIMARY KEY)",
          "CREATE TABLE " + qualified(provider, child) + " (id integer PRIMARY KEY,"
              + " parent_id integer, note varchar(20), CONSTRAINT " + provider.quote(single)
              + " UNIQUE (note), CONSTRAINT " + provider.quote(key)
              + " FOREIGN KEY (parent_id) REFERENCES " + qualified(provider, parent) + " (id))",
          "CREATE INDEX " + provider.quote(index) + " ON " + qualified(provider, child)
              + " (parent_id, note)",
          "INSERT INTO " + qualified(provider, parent) + " VALUES (1)",
          "INSERT INTO " + qualified(provider, child) + " VALUES (1, 1, 'a')");
      // Another table of the target holds the names: on PostgreSQL its indexes, which share the
      // schema's names, on MySQL and MariaDB its foreign key, whose name is the database's.
      execute(
          into,
          "CREATE TABLE " + qualified(provider, other) + " (id integer PRIMARY KEY, o integer"
              + (pg
                  ? ")"
                  : ", CONSTRAINT " + provider.quote(key) + " FOREIGN KEY (o) REFERENCES "
                      + qualified(provider, other) + " (id))"));
      if (pg) {
        execute(
            into,
            "CREATE INDEX " + provider.quote(index) + " ON " + qualified(provider, other) + " (o)",
            "CREATE INDEX " + provider.quote(single) + " ON " + qualified(provider, other)
                + " (id, o)");
      }
      try {
        var report = Copier.run(
            new Transfer(
                List.of(
                    new Copy(source(provider, child), target(provider, child), Existing.STOP),
                    new Copy(source(provider, parent), target(provider, parent), Existing.STOP)),
                Commit.TABLE,
                OnError.STOP,
                10),
            new SqlSource(from, provider),
            new SqlTarget(into, provider, version(into), false),
            told -> {});

        assertEquals(Stage.DONE, report.stage(), report.toString());
        assertEquals("1\t1\ta", text(into, provider, target(provider, child)));
        var keys = Catalog.foreignKeys(into, provider, target(provider, child)).stream()
            .filter(k -> k.table().name().equals(child))
            .toList();
        assertEquals(1, keys.size(), keys.toString());
        assertTrue(!pg || keys.getFirst().name().equals(key), keys.toString());
        assertTrue(pg || !keys.getFirst().name().equals(key), keys.toString());
        var indexes = Catalog.indexes(into, provider, target(provider, child));
        assertTrue(
            indexes.stream().anyMatch(i -> i.columns().equals(List.of("parent_id", "note"))),
            indexes.toString());
        assertThrows(
            SQLException.class,
            () ->
                execute(into, "INSERT INTO " + qualified(provider, child) + " VALUES (2, 1, 'a')"));
      } finally {
        execute(from, "DROP TABLE " + qualified(provider, child));
        execute(from, "DROP TABLE " + qualified(provider, parent));
        execute(into, "DROP TABLE IF EXISTS " + qualified(provider, child));
        execute(into, "DROP TABLE IF EXISTS " + qualified(provider, parent));
        execute(into, "DROP TABLE " + qualified(provider, other));
      }
    }
  }

  @ParameterizedTest
  @MethodSource(TYPES)
  void aTableCreatedKeepsItsSerialsNullsAndSequenceItsRowSecurityAndOddKeys(Provider provider)
      throws Exception {
    assumeTrue(provider == Provider.POSTGRESQL, "serial, row security and its writing of keys");
    var parent = unique("transfer_odd_parent");
    var name = unique("transfer_odd");
    // A column whose name holds what follows the column list of a key.
    var odd = "k) REFERENCES public." + parent + "(";
    try (var from = open(provider, TestServer.DATABASE);
        var into = open(provider, TestServer.SPACED_DATABASE)) {
      execute(
          from,
          "CREATE TABLE " + qualified(provider, parent) + " (id integer PRIMARY KEY)",
          "CREATE TABLE " + qualified(provider, name) + " (id integer PRIMARY KEY, n serial, "
              + provider.quote(odd) + " integer REFERENCES " + qualified(provider, parent)
              + " (id))",
          "ALTER TABLE " + qualified(provider, name) + " ALTER COLUMN n DROP NOT NULL",
          "ALTER SEQUENCE " + provider.quote(name + "_n_seq") + " INCREMENT BY 10",
          "ALTER TABLE " + qualified(provider, name) + " ENABLE ROW LEVEL SECURITY",
          "CREATE POLICY mine ON " + qualified(provider, name) + " USING (id > 0)",
          "INSERT INTO " + qualified(provider, parent) + " VALUES (1)",
          "INSERT INTO " + qualified(provider, name) + " VALUES (1, NULL, 1), (2, 5, NULL)");
      try {
        var sent = new CopyOnWriteArrayList<Sent>();
        var report = Journal.recording(
            sent::add,
            () -> Copier.run(
                new Transfer(
                    List.of(
                        new Copy(source(provider, name), target(provider, name), Existing.STOP),
                        new Copy(
                            source(provider, parent), target(provider, parent), Existing.STOP)),
                    Commit.TABLE,
                    OnError.STOP,
                    10),
                new SqlSource(from, provider),
                new SqlTarget(into, provider, version(into), false),
                told -> {}));

        assertEquals(Stage.DONE, report.stage(), report.toString());
        assertEquals(
            "1\t\\N\t1\n2\t5\t\\N",
            text(into, provider, target(provider, name)).replace("null", "\\N"));
        assertEquals(
            List.of("YES\t10"),
            strings(
                into,
                "SELECT c.is_nullable, s.seqincrement FROM information_schema.columns c,"
                    + " pg_catalog.pg_sequence s WHERE c.table_name = '" + name + "'"
                    + " AND c.column_name = 'n' AND s.seqrelid = pg_catalog.to_regclass("
                    + "pg_catalog.pg_get_serial_sequence('public." + provider.quote(name)
                    + "', 'n'))"));
        execute(into, "INSERT INTO " + qualified(provider, name) + " (id) VALUES (3)");
        assertEquals(
            List.of("15"),
            strings(into, "SELECT n FROM " + qualified(provider, name) + " WHERE id = 3"));
        var keys = Catalog.foreignKeys(into, provider, target(provider, name)).stream()
            .filter(k -> k.table().name().equals(name))
            .toList();
        assertEquals(List.of(odd), keys.getFirst().columns(), keys.toString());
        assertEquals(parent, keys.getFirst().referenced().name());
        assertEquals(
            List.of("t\t1"),
            strings(
                into,
                "SELECT c.relrowsecurity, (SELECT count(*) FROM pg_catalog.pg_policy p"
                    + " WHERE p.polrelid = c.oid) FROM pg_catalog.pg_class c"
                    + " WHERE c.oid = pg_catalog.to_regclass('public." + provider.quote(name)
                    + "')"));
        // Row security is on before the first row goes in.
        var texts = sent.stream().map(Sent::text).toList();
        var enabled = texts.indexOf(texts.stream()
            .filter(t -> t.contains("ENABLE ROW LEVEL SECURITY"))
            .findFirst()
            .orElseThrow());
        var inserted = texts.indexOf(
            texts.stream().filter(t -> t.startsWith("INSERT")).findFirst().orElseThrow());
        assertTrue(enabled < inserted, texts.toString());
      } finally {
        execute(from, "DROP TABLE " + qualified(provider, name));
        execute(from, "DROP TABLE " + qualified(provider, parent));
        execute(into, "DROP TABLE IF EXISTS " + qualified(provider, name));
        execute(into, "DROP TABLE IF EXISTS " + qualified(provider, parent));
      }
    }
  }

  @ParameterizedTest
  @MethodSource(TYPES)
  void rowsOfACircleWrittenWithoutChecksThatReferToNoRowFailTheirTable(Provider provider)
      throws Exception {
    assumeTrue(provider != Provider.POSTGRESQL, "only MySQL and MariaDB turn their checks off");
    var lookup = unique("transfer_lookup");
    var a = unique("transfer_unchecked_a");
    var b = unique("transfer_unchecked_b");
    var statements = List.of(
        "CREATE TABLE " + qualified(provider, lookup) + " (id integer PRIMARY KEY)",
        "CREATE TABLE " + qualified(provider, a) + " (id integer PRIMARY KEY, b_id integer,"
            + " l_id integer, FOREIGN KEY (l_id) REFERENCES " + qualified(provider, lookup)
            + " (id))",
        "CREATE TABLE " + qualified(provider, b) + " (id integer PRIMARY KEY, a_id integer"
            + ", FOREIGN KEY (a_id) REFERENCES " + qualified(provider, a) + " (id))",
        "ALTER TABLE " + qualified(provider, a) + " ADD CONSTRAINT " + provider.quote(a + "_b")
            + " FOREIGN KEY (b_id) REFERENCES " + qualified(provider, b) + " (id)");
    try (var from = open(provider, TestServer.DATABASE);
        var into = open(provider, TestServer.SPACED_DATABASE)) {
      for (var sql : statements) {
        execute(from, sql);
        execute(into, sql);
      }
      try {
        // The target's lookup table lacks the row that a's refers to.
        execute(
            from,
            "INSERT INTO " + qualified(provider, lookup) + " VALUES (1)",
            "INSERT INTO " + qualified(provider, a) + " VALUES (1, NULL, 1)",
            "INSERT INTO " + qualified(provider, b) + " VALUES (1, 1)",
            "UPDATE " + qualified(provider, a) + " SET b_id = 1");

        var report = Copier.run(
            new Transfer(
                List.of(
                    new Copy(source(provider, a), target(provider, a), Existing.STOP),
                    new Copy(source(provider, b), target(provider, b), Existing.STOP)),
                Commit.BATCH,
                OnError.SKIP,
                10),
            new SqlSource(from, provider),
            new SqlTarget(into, provider, version(into), false),
            told -> {});

        // a's row refers to no row of the lookup table, and b's then to no row of a's.
        assertEquals(
            List.of(State.FAILED, State.FAILED),
            report.tables().stream().map(Report.Entry::state).toList());
        for (var table : report.tables()) {
          assertTrue(table.problem().contains("refer by the foreign key"), table.problem());
          assertEquals("", text(into, provider, table.copy().to()));
        }
        assertEquals(List.of("1"), strings(into, "SELECT @@SESSION.foreign_key_checks"));
      } finally {
        for (var connection : List.of(from, into)) {
          execute(
              connection,
              "ALTER TABLE " + qualified(provider, a) + " DROP FOREIGN KEY "
                  + provider.quote(a + "_b"));
          execute(connection, "DROP TABLE " + qualified(provider, b));
          execute(connection, "DROP TABLE " + qualified(provider, a));
          execute(connection, "DROP TABLE " + qualified(provider, lookup));
        }
      }
    }
  }

  @ParameterizedTest
  @MethodSource(TYPES)
  void rowsSkippedOfATableWithoutTransactionsAreWrittenOneAtATime(Provider provider)
      throws Exception {
    assumeTrue(provider != Provider.POSTGRESQL, "MyISAM is MySQL's and MariaDB's");
    var name = unique("transfer_myisam");
    try (var from = open(provider, TestServer.DATABASE);
        var into = open(provider, TestServer.SPACED_DATABASE)) {
      execute(
          from,
          "CREATE TABLE " + qualified(provider, name) + " (id integer PRIMARY KEY, u integer)");
      execute(
          into,
          "CREATE TABLE " + qualified(provider, name) + " (id integer PRIMARY KEY, u integer,"
              + " UNIQUE (u)) ENGINE=MyISAM");
      try {
        execute(
            from,
            "INSERT INTO " + qualified(provider, name) + " VALUES (1, NULL), (2, 7), (3, NULL)");
        execute(into, "INSERT INTO " + qualified(provider, name) + " VALUES (9, 7)");

        var report = Copier.run(
            new Transfer(
                List.of(new Copy(source(provider, name), target(provider, name), Existing.APPEND)),
                Commit.TABLE,
                OnError.SKIP_ROW,
                10),
            new SqlSource(from, provider),
            new SqlTarget(into, provider, version(into), false),
            told -> {});

        assertEquals(Stage.DONE, report.stage(), report.toString());
        var table = report.tables().getFirst();
        assertEquals(2, table.kept());
        assertEquals(1, table.skipped());
        assertEquals(
            List.of("2 id = 2"),
            report.skipped().stream().map(r -> r.row() + " " + r.key()).toList());
        assertEquals(
            List.of("1", "3", "9"),
            strings(into, "SELECT id FROM " + qualified(provider, name) + " ORDER BY id"));
      } finally {
        execute(from, "DROP TABLE " + qualified(provider, name));
        execute(into, "DROP TABLE " + qualified(provider, name));
      }
    }
  }

  // A row that takes the key its sequence or auto-increment gives.
  private static String insertDefault(Provider provider, String name) {
    return "INSERT INTO " + qualified(provider, name)
        + (provider == Provider.POSTGRESQL ? " DEFAULT VALUES" : " () VALUES ()");
  }

  // The rows of the query, read as the driver gives each value's text, tabs between them.
  private static List<String> strings(Connection connection, String sql) throws SQLException {
    var lines = new ArrayList<String>();
    try (var statement = connection.createStatement();
        var rows = statement.executeQuery(sql)) {
      var columns = rows.getMetaData().getColumnCount();
      while (rows.next()) {
        var values = new ArrayList<String>();
        for (var i = 1; i <= columns; i++) {
          values.add(rows.getString(i));
        }
        lines.add(String.join("\t", values));
      }
    }
    return lines;
  }

  private static Report run(
      Provider provider,
      Connection from,
      Connection into,
      Existing existing,
      Commit commit,
      int batch,
      String name) {
    return Copier.run(
        new Transfer(
            List.of(new Copy(source(provider, name), target(provider, name), existing)),
            commit,
            OnError.STOP,
            batch),
        new SqlSource(from, provider),
        new SqlTarget(into, provider, version(into), false),
        told -> {});
  }

  // The rows of the table as the dialect reads them, in order, a line each, tabs between values.
  private static String text(Connection connection, Provider provider, Table table)
      throws Exception {
    var source = new SqlSource(connection, provider);
    source.prepare();
    var columns = Catalog.columns(connection, provider, table);
    var all = Selection.of(table, columns, columns);
    var lines = new ArrayList<String>();
    var reading = source.read(all);
    try {
      for (var more = true; more; ) {
        var batch = reading.next(1000, Copier.BUDGET);
        more = batch.more();
        for (var row : batch.rows()) {
          lines.add(row.stream()
              .map(v -> v instanceof byte[] b ? HexFormat.of().formatHex(b) : String.valueOf(v))
              .collect(Collectors.joining("\t")));
        }
      }
    } finally {
      reading.close();
    }
    if (all.key().isEmpty()) {
      lines.sort(null);
    }
    return String.join("\n", lines);
  }

  private static ServerVersion version(Connection connection) {
    try {
      return ServerVersion.parse(connection.getMetaData().getDatabaseProductVersion());
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    }
  }

  private static Table source(Provider provider, String name) {
    return new Table(container(provider, TestServer.DATABASE), name, Table.Kind.TABLE);
  }

  private static Table target(Provider provider, String name) {
    return new Table(container(provider, TestServer.SPACED_DATABASE), name, Table.Kind.TABLE);
  }

  private static Container container(Provider provider, String database) {
    var of = new Database(database, false);
    return provider == Provider.POSTGRESQL ? new Schema(of, "public", false) : of;
  }

  // The table in the connection's own database or schema.
  private static String qualified(Provider provider, String name) {
    return provider.quote(name);
  }

  private static Connection open(Provider provider, String database) throws Exception {
    var server = TestServer.of(provider);
    return Connector.open(
            server.profile().withDatabase(database),
            TestServer.password(),
            server.driver(),
            TIMEOUT)
        .connection();
  }

  private static void execute(Connection connection, String... statements) throws SQLException {
    try (var statement = connection.createStatement()) {
      statement.setEscapeProcessing(false);
      for (var sql : statements) {
        statement.execute(sql);
      }
    }
  }

  private static String unique(String name) {
    return name + "_" + UUID.randomUUID().toString().substring(0, 8);
  }
}
