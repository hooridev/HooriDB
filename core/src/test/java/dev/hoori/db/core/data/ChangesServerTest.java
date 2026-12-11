package dev.hoori.db.core.data;

import static dev.hoori.db.core.data.RowsServerTest.columns;
import static dev.hoori.db.core.data.RowsServerTest.execute;
import static dev.hoori.db.core.data.RowsServerTest.open;
import static dev.hoori.db.core.data.RowsServerTest.qualified;
import static dev.hoori.db.core.data.RowsServerTest.table;
import static dev.hoori.db.core.data.RowsServerTest.types;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import dev.hoori.db.core.TestServer;
import dev.hoori.db.core.catalog.Catalog;
import dev.hoori.db.core.catalog.Column;
import dev.hoori.db.core.catalog.Database;
import dev.hoori.db.core.catalog.Schema;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.execution.Status;
import dev.hoori.db.core.execution.Transaction;
import dev.hoori.db.core.log.Journal;
import dev.hoori.db.core.log.Outcome;
import dev.hoori.db.core.log.Purpose;
import dev.hoori.db.core.log.Sent;
import dev.hoori.db.core.query.QueryException;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Writing changes of rows to real servers, in tables of each test's own, which it drops on a
 * connection of its own.
 */
class ChangesServerTest {

  private static final Database HOORI = new Database(TestServer.DATABASE, false);
  private static final OffsetDateTime T1 =
      OffsetDateTime.of(2024, 3, 31, 2, 30, 0, 123_000_000, ZoneOffset.UTC);
  private static final OffsetDateTime T2 =
      OffsetDateTime.of(2024, 1, 2, 3, 4, 5, 0, ZoneOffset.UTC);
  private static final OffsetDateTime T3 =
      OffsetDateTime.of(2024, 10, 27, 1, 30, 0, 0, ZoneOffset.UTC);

  @ParameterizedTest
  @MethodSource("dev.hoori.db.core.TestServer#sql")
  void changesUpdateInsertAndDeleteRowsByAKeyOfSeveralColumns(Provider provider) throws Exception {
    var pg = provider == Provider.POSTGRESQL;
    var name = unique("changes_keyed");
    var table = table(provider, name, Table.Kind.TABLE);
    try (var connection = open(provider)) {
      // On MariaDB and MySQL the moments are written in the session's zone, and read as moments.
      var at = pg ? "+05" : "";
      if (!pg) {
        execute(connection, "SET SESSION time_zone = '+05:00'");
      }
      execute(
          connection,
          "CREATE TABLE " + qualified(provider, name) + " (a integer, b varchar(20), c "
              + (pg ? "timestamptz" : "timestamp(3)") + " NOT NULL, v varchar(20), n integer,"
              + " PRIMARY KEY (b, a, c))",
          "INSERT INTO " + qualified(provider, name) + " VALUES"
              + " (1, 'x', '2024-03-31 07:30:00.123" + at + "', 'old', 7),"
              + " (1, 'y', '2024-03-31 07:30:00.123" + at + "', 'gone', 8),"
              + " (2, 'x', '2024-01-02 08:04:05" + at + "', 'kept', 9)");
      try {
        var columns = columns(connection, provider, table);
        var read = Rows.read(connection, provider, table, columns, 0, 10).rows();
        assertEquals(
            List.of(
                row(1L, "x", T1, "old", 7L),
                row(2L, "x", T2, "kept", 9L),
                row(1L, "y", T1, "gone", 8L)),
            utc(read));

        var changes = Changes.of(table, columns)
            .orElseThrow()
            .edit(read.get(0), 3, "new")
            .edit(read.get(0), 4, null)
            .edit(read.get(1), 0, 4L) // a new key
            .delete(read.get(2))
            .insert(values(0, 3L, 1, "z", 2, T3, 3, null));
        assertEquals(new Changes.Outcome.Committed(), changes.write(connection, provider));

        assertEquals(
            List.of(
                row(1L, "x", T1, "new", null),
                row(4L, "x", T2, "kept", 9L),
                row(3L, "z", T3, null, null)),
            utc(Rows.read(connection, provider, table, columns, 0, 10).rows()));
        assertLeftAsItWas(connection, provider);
      } finally {
        dropAfter(provider, "DROP TABLE " + qualified(provider, name));
      }
    }
  }

  // MariaDB and MySQL count the rows an UPDATE meets, not the ones it changes, as their drivers
  // ask.
  @ParameterizedTest
  @MethodSource("dev.hoori.db.core.TestServer#sql")
  void aCellGivenTheValueItHoldsCountsItsRow(Provider provider) throws Exception {
    var name = unique("changes_same");
    var table = table(provider, name, Table.Kind.TABLE);
    try (var connection = open(provider)) {
      execute(
          connection,
          "CREATE TABLE " + qualified(provider, name) + " (id integer PRIMARY KEY, v varchar(20))",
          "INSERT INTO " + qualified(provider, name) + " VALUES (1, 'same')");
      try {
        var columns = columns(connection, provider, table);
        var row = Rows.read(connection, provider, table, columns, 0, 10).rows().getFirst();
        var same = new Changes(table, columns, List.of(new Change.Update(row, values(1, "same"))));
        assertEquals(new Changes.Outcome.Committed(), same.write(connection, provider));
      } finally {
        dropAfter(provider, "DROP TABLE " + qualified(provider, name));
      }
    }
  }

  // Without a key a row is named by all its values, NULL as well; where another row has the same,
  // a change meets both and writes nothing.
  @ParameterizedTest
  @MethodSource("dev.hoori.db.core.TestServer#sql")
  void aTableWithoutPrimaryKeyNamesARowByAllItsValues(Provider provider) throws Exception {
    var name = unique("changes_keyless");
    var table = table(provider, name, Table.Kind.TABLE);
    try (var connection = open(provider)) {
      execute(
          connection,
          "CREATE TABLE " + qualified(provider, name) + " (id integer, v varchar(20))",
          "INSERT INTO " + qualified(provider, name)
              + " VALUES (1, 'one'), (1, 'one'), (2, NULL), (3, 'three')");
      try {
        var columns = naming(connection, provider, table);
        assertTrue(columns.stream().allMatch(c -> c.keyPosition() == 0), columns::toString);
        var read = Rows.read(connection, provider, table, columns, 0, 10).rows();
        assertEquals(
            List.of(row(1L, "one"), row(1L, "one"), row(2L, null), row(3L, "three")), read);
        var none = Changes.of(table, columns).orElseThrow();

        var twice = none.edit(read.get(0), 1, "changed");
        assertEquals(
            new Changes.Outcome.Missed(twice.changes().getFirst(), 2),
            twice.write(connection, provider));
        var deleted = none.delete(read.get(1)).delete(read.get(3));
        assertEquals(
            new Changes.Outcome.Missed(deleted.changes().getFirst(), 2),
            deleted.write(connection, provider));
        // An update that makes its row the same as one a later change names: that meets two.
        var same = none.edit(read.get(2), 0, 3L).edit(read.get(2), 1, "three").delete(read.get(3));
        assertEquals(
            new Changes.Outcome.Missed(same.changes().getLast(), 2),
            same.write(connection, provider));
        assertEquals(read, rows(provider, table));
        assertLeftAsItWas(connection, provider);

        var changes =
            none.edit(read.get(2), 1, "two").delete(read.get(3)).insert(values(0, 4L, 1, null));
        assertEquals(new Changes.Outcome.Committed(), changes.write(connection, provider));
        assertEquals(
            List.of(row(1L, "one"), row(1L, "one"), row(2L, "two"), row(4L, null)),
            rows(provider, table));
        assertLeftAsItWas(connection, provider);
      } finally {
        dropAfter(provider, "DROP TABLE " + qualified(provider, name));
      }
    }
  }

  @ParameterizedTest
  @MethodSource("dev.hoori.db.core.TestServer#sql")
  void aRowGoneSinceItWasReadOrAFailureRollsAllBack(Provider provider) throws Exception {
    var pg = provider == Provider.POSTGRESQL;
    var name = unique("changes_gone");
    var table = table(provider, name, Table.Kind.TABLE);
    try (var connection = open(provider)) {
      if (!pg) {
        execute(connection, "SET SESSION time_zone = '+05:00'");
      }
      execute(
          connection,
          "CREATE TABLE " + qualified(provider, name) + " (id integer PRIMARY KEY, v varchar(20))",
          "INSERT INTO " + qualified(provider, name)
              + " VALUES (1, 'one'), (2, 'two'), (3, 'three')");
      try {
        var columns = columns(connection, provider, table);
        var read = Rows.read(connection, provider, table, columns, 0, 10).rows();
        try (var other = open(provider)) {
          execute(other, "DELETE FROM " + qualified(provider, name) + " WHERE id = 2");
        }
        var none = Changes.of(table, columns).orElseThrow();
        // The row that is gone is missed before anything is changed.
        var changes = none.edit(read.get(0), 1, "changed")
            .edit(read.get(1), 1, "lost")
            .delete(read.get(2))
            .insert(values(0, 4L, 1, "four"));
        assertEquals(
            new Changes.Outcome.Missed(changes.changes().get(1), 0),
            changes.write(connection, provider));
        var left = List.of(row(1L, "one"), row(3L, "three"));
        assertEquals(left, rows(provider, table));
        assertLeftAsItWas(connection, provider);

        // The new row's key is taken, after the update ran.
        var taken = none.edit(read.get(0), 1, "changed").insert(values(0, 3L, 1, "again"));
        assertThrows(QueryException.class, () -> taken.write(connection, provider));
        assertEquals(left, rows(provider, table));
        assertLeftAsItWas(connection, provider);
      } finally {
        dropAfter(provider, "DROP TABLE " + qualified(provider, name));
      }
    }
  }

  // Without the rows locked first, the second update would meet the first row, moved to its key.
  @ParameterizedTest
  @MethodSource("dev.hoori.db.core.TestServer#sql")
  void aRowMovedToTheKeyOfARowGoneIsNotChangedForIt(Provider provider) throws Exception {
    var name = unique("changes_moved");
    var table = table(provider, name, Table.Kind.TABLE);
    try (var connection = open(provider)) {
      execute(
          connection,
          "CREATE TABLE " + qualified(provider, name) + " (id integer PRIMARY KEY, v varchar(20))",
          "INSERT INTO " + qualified(provider, name) + " VALUES (1, 'one'), (2, 'two')");
      try {
        var columns = columns(connection, provider, table);
        var read = Rows.read(connection, provider, table, columns, 0, 10).rows();
        try (var other = open(provider)) {
          execute(other, "DELETE FROM " + qualified(provider, name) + " WHERE id = 2");
        }
        var changes = Changes.of(table, columns)
            .orElseThrow()
            .edit(read.get(0), 0, 2L)
            .edit(read.get(1), 1, "meant for two");
        assertEquals(
            new Changes.Outcome.Missed(changes.changes().get(1), 0),
            changes.write(connection, provider));
        assertEquals(List.of(row(1L, "one")), rows(provider, table));
        assertLeftAsItWas(connection, provider);
      } finally {
        dropAfter(provider, "DROP TABLE " + qualified(provider, name));
      }
    }
  }

  // 02:30 in Berlin comes twice as the clocks go back: MySQL takes it for one of the two moments,
  // while MariaDB keeps a timestamp as the moment it is.
  @ParameterizedTest
  @EnumSource(
      value = Provider.class,
      names = {"MARIADB", "MYSQL"})
  void aMomentTheSessionTakesForAnotherIsNotWritten(Provider provider) throws Exception {
    var name = unique("changes_twice");
    var table = table(provider, name, Table.Kind.TABLE);
    try (var connection = open(provider)) {
      try {
        execute(connection, "SET SESSION time_zone = 'Europe/Berlin'");
      } catch (SQLException _) {
        assumeTrue(false, "The server has no named time zones");
      }
      execute(
          connection,
          "CREATE TABLE " + qualified(provider, name)
              + " (id integer PRIMARY KEY, t timestamp NULL)");
      try {
        var columns = columns(connection, provider, table);
        var summer = OffsetDateTime.of(2024, 10, 27, 0, 30, 0, 0, ZoneOffset.UTC);
        var changes = Changes.of(table, columns)
            .orElseThrow()
            .insert(values(0, 1L, 1, summer))
            .insert(values(0, 2L, 1, summer.plusHours(1)));
        if (provider == Provider.MYSQL) {
          assertEquals(new Changes.Outcome.Refused(), changes.write(connection, provider));
          assertEquals(List.of(), rows(provider, table));
        } else {
          assertEquals(new Changes.Outcome.Committed(), changes.write(connection, provider));
          assertEquals(
              List.of(row(1L, summer), row(2L, summer.plusHours(1))), rows(provider, table));
        }
      } finally {
        dropAfter(provider, "DROP TABLE " + qualified(provider, name));
      }
    }
  }

  @ParameterizedTest
  @EnumSource(
      value = Provider.class,
      names = {"MARIADB", "MYSQL"})
  void aTableThatCannotRollBackIsNotChanged(Provider provider) throws Exception {
    var name = unique("changes_myisam");
    var table = table(provider, name, Table.Kind.TABLE);
    try (var connection = open(provider)) {
      execute(
          connection,
          "CREATE TABLE " + qualified(provider, name)
              + " (id integer PRIMARY KEY, v varchar(20)) ENGINE=MyISAM",
          "INSERT INTO " + qualified(provider, name) + " VALUES (1, 'one')");
      try {
        var columns = columns(connection, provider, table);
        var row = Rows.read(connection, provider, table, columns, 0, 10).rows().getFirst();
        var changes = Changes.of(table, columns).orElseThrow().edit(row, 1, "changed");
        assertEquals(new Changes.Outcome.Refused(), changes.write(connection, provider));
        assertEquals(List.of(row(1L, "one")), rows(provider, table));
      } finally {
        dropAfter(provider, "DROP TABLE " + qualified(provider, name));
      }
    }
  }

  @Test
  void aTableOthersInheritFromIsNotChanged() throws Exception {
    var provider = Provider.POSTGRESQL;
    var parent = unique("changes_parent");
    var child = unique("changes_child");
    var table = table(provider, parent, Table.Kind.TABLE);
    try (var connection = open(provider)) {
      execute(
          connection,
          "CREATE TABLE " + qualified(provider, parent) + " (id integer PRIMARY KEY, v text)",
          "CREATE TABLE " + qualified(provider, child) + " () INHERITS ("
              + qualified(provider, parent) + ")",
          "INSERT INTO " + qualified(provider, parent) + " VALUES (1, 'parent')",
          "INSERT INTO " + qualified(provider, child) + " VALUES (1, 'child')");
      try {
        var columns = columns(connection, provider, table);
        var read = Rows.read(connection, provider, table, columns, 0, 10).rows();
        assertEquals(List.of(row(1L, "parent"), row(1L, "child")), read);
        var changes = Changes.of(table, columns).orElseThrow().edit(read.get(0), 1, "changed");
        assertEquals(new Changes.Outcome.Refused(), changes.write(connection, provider));
        assertEquals(read, rows(provider, table));
      } finally {
        dropAfter(
            provider,
            "DROP TABLE " + qualified(provider, child),
            "DROP TABLE " + qualified(provider, parent));
      }
    }
  }

  // Deleting the first row sets the key of the third, which refers to it, to its default, the key
  // of the second row, which is gone: without the rows checked first, the second deletion would
  // meet the third. A NULL in the reference leaves a row unchecked.
  @Test
  void aRowADeletionMovesToTheKeyOfARowGoneIsNotDeletedForIt() throws Exception {
    var provider = Provider.POSTGRESQL;
    var name = unique("changes_set_default");
    var table = table(provider, name, Table.Kind.TABLE);
    var qualified = qualified(provider, name);
    try (var connection = open(provider)) {
      execute(
          connection,
          "CREATE TABLE " + qualified + " (k integer PRIMARY KEY DEFAULT 2, g integer,"
              + " parent integer, pg integer, UNIQUE (parent, pg), FOREIGN KEY (k, g)"
              + " REFERENCES " + qualified + " (parent, pg) ON DELETE SET DEFAULT)",
          "INSERT INTO " + qualified
              + " VALUES (1, NULL, 10, 0), (2, NULL, NULL, NULL), (10, 0, NULL, NULL)");
      try {
        var columns = columns(connection, provider, table);
        var read = Rows.read(connection, provider, table, columns, 0, 10).rows();
        try (var other = open(provider)) {
          execute(other, "DELETE FROM " + qualified + " WHERE k = 2");
        }
        var changes =
            Changes.of(table, columns).orElseThrow().delete(read.get(0)).delete(read.get(1));
        assertEquals(
            new Changes.Outcome.Missed(changes.changes().get(1), 0),
            changes.write(connection, provider));
        assertEquals(
            List.of(row(1L, null, 10L, 0L), row(10L, 0L, null, null)), rows(provider, table));
      } finally {
        dropAfter(provider, "DROP TABLE " + qualified);
      }
    }
  }

  // Deletions alone lock no rows, which PostgreSQL grants only with the UPDATE privilege.
  @Test
  void rowsAreDeletedWithoutThePrivilegeToUpdateThem() throws Exception {
    var provider = Provider.POSTGRESQL;
    var name = unique("changes_deleted");
    var role = unique("changes_deleter");
    var table = table(provider, name, Table.Kind.TABLE);
    try (var connection = open(provider)) {
      execute(
          connection,
          "CREATE TABLE " + qualified(provider, name) + " (id integer PRIMARY KEY, v text)",
          "INSERT INTO " + qualified(provider, name) + " VALUES (1, 'one'), (2, 'two')",
          "CREATE ROLE " + role,
          "GRANT SELECT, DELETE ON " + qualified(provider, name) + " TO " + role);
      try {
        var columns = columns(connection, provider, table);
        var read = Rows.read(connection, provider, table, columns, 0, 10).rows();
        execute(connection, "SET ROLE " + role);
        var changes = Changes.of(table, columns).orElseThrow().delete(read.get(1));
        assertEquals(new Changes.Outcome.Committed(), changes.write(connection, provider));
        execute(connection, "RESET ROLE");
        assertEquals(List.of(row(1L, "one")), rows(provider, table));
      } finally {
        dropAfter(provider, "DROP TABLE " + qualified(provider, name), "DROP ROLE " + role);
      }
    }
  }

  // A moment goes in as such, and the session's zone stays the one a DATETIME's default is in.
  @ParameterizedTest
  @EnumSource(
      value = Provider.class,
      names = {"MARIADB", "MYSQL"})
  void aDefaultTimeIsWrittenInTheZoneOfTheSession(Provider provider) throws Exception {
    var name = unique("changes_default");
    var table = table(provider, name, Table.Kind.TABLE);
    try (var connection = open(provider)) {
      execute(connection, "SET SESSION time_zone = '+05:00'");
      execute(
          connection,
          "CREATE TABLE " + qualified(provider, name) + " (id integer PRIMARY KEY,"
              + " t timestamp(3) NULL, d datetime DEFAULT CURRENT_TIMESTAMP)");
      try {
        var columns = columns(connection, provider, table);
        var changes = Changes.of(table, columns).orElseThrow().insert(values(0, 1L, 1, T1));
        assertEquals(new Changes.Outcome.Committed(), changes.write(connection, provider));
        assertEquals(T1, rows(provider, table).getFirst().get(1));
        try (var statement = connection.createStatement();
            var rows = statement.executeQuery(
                "SELECT TIMESTAMPDIFF(MINUTE, d, NOW()) FROM " + qualified(provider, name))) {
          rows.next();
          assertTrue(Math.abs(rows.getLong(1)) < 5, rows.getString(1));
        }
      } finally {
        dropAfter(provider, "DROP TABLE " + qualified(provider, name));
      }
    }
  }

  // Each value of each type, as Rows reads it, under the conditions of RowsServerTest.
  @ParameterizedTest
  @MethodSource("dev.hoori.db.core.TestServer#sql")
  void whatWasReadIsWrittenBackAsItWas(Provider provider) throws Exception {
    writtenBackAsItWas(provider, "PRIMARY KEY");
  }

  // A row named by a unique key of a column that is not null, or by all its values, of each type.
  @ParameterizedTest
  @MethodSource("dev.hoori.db.core.TestServer#sql")
  void whatWasReadIsWrittenBackAsItWasWithoutAPrimaryKey(Provider provider) throws Exception {
    writtenBackAsItWas(provider, "NOT NULL UNIQUE");
    writtenBackAsItWas(provider, "");
  }

  private static void writtenBackAsItWas(Provider provider, String key) throws Exception {
    var types = types(provider);
    var pg = provider == Provider.POSTGRESQL;
    var schema = unique("changes_typed");
    var name = pg ? "typed" : schema;
    var table = pg
        ? new Table(new Schema(HOORI, schema, false), name, Table.Kind.TABLE)
        : table(provider, name, Table.Kind.TABLE);
    var created = provider.quote(table.container().name()) + "." + provider.quote(name);
    var zone = TimeZone.getDefault();
    TimeZone.setDefault(TimeZone.getTimeZone("Europe/Berlin"));
    try (var connection = open(provider)) {
      var definitions = IntStream.range(0, types.size())
          .mapToObj(i -> ", c" + i + " " + types.get(i).type())
          .collect(Collectors.joining());
      var literals = types.stream().map(t -> ", " + t.literal()).collect(Collectors.joining());
      if (pg) {
        execute(
            connection,
            "CREATE SCHEMA " + schema,
            "SET search_path = " + schema,
            "CREATE TYPE mood AS ENUM ('sad', 'happy')",
            "CREATE DOMAIN positive AS integer CHECK (VALUE > 0)",
            "SET lc_monetary = 'C'");
      } else {
        execute(connection, "SET SESSION sql_mode = ''", "SET SESSION time_zone = '+05:00'");
      }
      try {
        execute(
            connection,
            "CREATE TABLE " + created + " (id integer " + key + definitions + ")"
                + (pg ? "" : " DEFAULT CHARSET utf8mb4"),
            "INSERT INTO " + created + " VALUES (1" + literals + ")",
            "INSERT INTO " + created + " (id) VALUES (2)");
        if (pg) {
          execute(connection, "RESET search_path");
        }
        var columns = naming(connection, provider, table);
        assertEquals(!key.isEmpty(), Changes.keyed(columns), columns::toString);
        var read = byId(Rows.read(connection, provider, table, columns, 0, 10).rows());
        var first = read.getFirst();
        var changes = Changes.of(table, columns).orElseThrow();
        var copy = new TreeMap<Integer, Object>();
        copy.put(0, 3L);
        for (var i = 1; i < columns.size(); i++) {
          copy.put(i, first.get(i));
          changes = changes.edit(first, i, null);
          changes = changes.edit(read.get(1), i, first.get(i));
        }
        changes = changes.insert(copy);
        assertEquals(new Changes.Outcome.Committed(), changes.write(connection, provider));

        var written =
            byId(Rows.read(connection, provider, table, columns, 0, 10).rows());
        assertEquals(3, written.size());
        for (var i = 1; i < columns.size(); i++) {
          var label = types.get(i - 1).type() + " " + types.get(i - 1).literal();
          assertNull(written.get(0).get(i), "nulled " + label);
          assertEquals(first.get(i), written.get(1).get(i), "updated " + label);
          assertEquals(first.get(i), written.get(2).get(i), "inserted " + label);
        }
        // Every value of the row names it, as a key would.
        var deleted = Changes.of(table, columns)
            .orElseThrow()
            .delete(written.get(2))
            .write(connection, provider);
        assertEquals(new Changes.Outcome.Committed(), deleted);
        assertLeftAsItWas(connection, provider);
      } finally {
        dropAfter(
            provider,
            pg ? "DROP SCHEMA " + schema + " CASCADE" : "DROP TABLE IF EXISTS " + created);
      }
    } finally {
      TimeZone.setDefault(zone);
    }
  }

  // A JDBC escape, a parameter's mark and the quote in a name stay part of it, and on PostgreSQL
  // the key is compared by its own operator, whatever a user has created under the same name.
  @ParameterizedTest
  @MethodSource("dev.hoori.db.core.TestServer#sql")
  void namesAndAUsersOperatorsChangeNothing(Provider provider) throws Exception {
    var pg = provider == Provider.POSTGRESQL;
    var name = unique("changes we?rd");
    var hostile = unique("changes_hostile");
    var column = "v? {d '2024-01-01'} " + provider.dialect().syntax().identifierQuote() + "q";
    var table = table(provider, name, Table.Kind.TABLE);
    try (var connection = open(provider)) {
      execute(
          connection,
          "CREATE TABLE " + qualified(provider, name) + " (k smallint PRIMARY KEY, "
              + provider.quote(column) + " varchar(20))",
          "INSERT INTO " + qualified(provider, name) + " VALUES (1, 'a'), (2, 'b')");
      try {
        if (pg) {
          execute(
              connection,
              "CREATE SCHEMA " + hostile,
              "CREATE FUNCTION " + hostile + ".same(smallint, smallint) RETURNS boolean"
                  + " LANGUAGE plpgsql AS $$BEGIN RAISE EXCEPTION 'a hostile operator ran'; END$$",
              "CREATE OPERATOR " + hostile + ".= (LEFTARG = smallint, RIGHTARG = smallint,"
                  + " FUNCTION = " + hostile + ".same)",
              "SET search_path = " + hostile + ", public, pg_catalog");
          assertThrows(SQLException.class, () -> execute(connection, "SELECT 1::int2 = 1::int2"));
        }
        var columns = columns(connection, provider, table);
        var read = Rows.read(connection, provider, table, columns, 0, 10).rows();
        var changes = Changes.of(table, columns)
            .orElseThrow()
            .edit(read.get(0), 1, "changed")
            .delete(read.get(1))
            .insert(values(0, 3L, 1, "c"));
        assertEquals(new Changes.Outcome.Committed(), changes.write(connection, provider));
        assertEquals(List.of(row(1L, "changed"), row(3L, "c")), rows(provider, table));
      } finally {
        dropAfter(provider, "DROP TABLE " + qualified(provider, name));
        if (pg) {
          dropAfter(provider, "DROP SCHEMA IF EXISTS " + hostile + " CASCADE");
        }
      }
    }
  }

  @ParameterizedTest
  @MethodSource("dev.hoori.db.core.TestServer#sql")
  void aCellChangedSinceItWasReadMissesWhileAnotherColumnCommits(Provider provider)
      throws Exception {
    var name = unique("changes_concurrent");
    var table = table(provider, name, Table.Kind.TABLE);
    var qualified = qualified(provider, name);
    try (var connection = open(provider)) {
      execute(
          connection,
          "CREATE TABLE " + qualified + " (id integer PRIMARY KEY, a varchar(20), b varchar(20))",
          "INSERT INTO " + qualified + " VALUES (1, 'old', 'kept'), (2, '', NULL)");
      try {
        var columns = columns(connection, provider, table);
        var read = Rows.read(connection, provider, table, columns, 0, 10).rows();
        var none = Changes.of(table, columns).orElseThrow();

        // Another session changes the same cell (even only in case or trailing space): missed.
        try (var other = open(provider)) {
          execute(other, "UPDATE " + qualified + " SET a = 'OLD ' WHERE id = 1");
        }
        var conflict = none.edit(read.get(0), 1, "mine").edit(read.get(1), 2, "also mine");
        assertEquals(
            new Changes.Outcome.Missed(conflict.changes().getFirst(), 0),
            conflict.write(connection, provider));
        assertEquals(List.of(row(1L, "OLD ", "kept"), row(2L, "", null)), rows(provider, table));
        assertLeftAsItWas(connection, provider);

        // Another session changes an empty string to NULL: still caught as missed.
        try (var other = open(provider)) {
          execute(other, "UPDATE " + qualified + " SET a = NULL WHERE id = 2");
        }
        var emptyToNull = none.edit(read.get(1), 1, "mine");
        assertEquals(
            new Changes.Outcome.Missed(emptyToNull.changes().getFirst(), 0),
            emptyToNull.write(connection, provider));
        assertEquals(List.of(row(1L, "OLD ", "kept"), row(2L, null, null)), rows(provider, table));
        assertLeftAsItWas(connection, provider);

        // Another session changes a different column of the same row: does not miss, commits.
        var fresh = Rows.read(connection, provider, table, columns, 0, 10).rows();
        try (var other = open(provider)) {
          execute(other, "UPDATE " + qualified + " SET b = 'other b' WHERE id = 1");
        }
        var disjoint = none.edit(fresh.get(0), 1, "updated a");
        assertEquals(new Changes.Outcome.Committed(), disjoint.write(connection, provider));
        assertEquals(
            List.of(row(1L, "updated a", "other b"), row(2L, null, null)), rows(provider, table));
        assertLeftAsItWas(connection, provider);
      } finally {
        dropAfter(provider, "DROP TABLE " + qualified);
      }
    }
  }

  // 00:30Z and 01:30Z are both 02:30 in Berlin, as the clocks go back.
  @ParameterizedTest
  @EnumSource(
      value = Provider.class,
      names = {"MARIADB", "MYSQL"})
  void aMomentChangedToOneTheZoneShowsAlikeMisses(Provider provider) throws Exception {
    var name = unique("changes_fold");
    var table = table(provider, name, Table.Kind.TABLE);
    var qualified = qualified(provider, name);
    try (var connection = open(provider)) {
      try {
        execute(connection, "SET SESSION time_zone = 'Europe/Berlin'");
      } catch (SQLException _) {
        assumeTrue(false, "The server has no named time zones");
      }
      execute(
          connection,
          "CREATE TABLE " + qualified + " (id integer PRIMARY KEY, t timestamp NULL)",
          "SET SESSION time_zone = '+00:00'",
          "INSERT INTO " + qualified + " VALUES (1, '2024-10-27 00:30:00')",
          "SET SESSION time_zone = 'Europe/Berlin'");
      try {
        var columns = columns(connection, provider, table);
        var read = Rows.read(connection, provider, table, columns, 0, 10).rows();
        try (var other = open(provider)) {
          execute(
              other,
              "SET SESSION time_zone = '+00:00'",
              "UPDATE " + qualified + " SET t = '2024-10-27 01:30:00' WHERE id = 1");
        }
        var changes = Changes.of(table, columns).orElseThrow().edit(read.getFirst(), 1, null);
        assertEquals(
            new Changes.Outcome.Missed(changes.changes().getFirst(), 0),
            changes.write(connection, provider));
        assertEquals(
            List.of(row(1L, OffsetDateTime.of(2024, 10, 27, 1, 30, 0, 0, ZoneOffset.UTC))),
            rows(provider, table));
      } finally {
        dropAfter(provider, "DROP TABLE " + qualified);
      }
    }
  }

  // IS NULL holds for a composite whose fields are all NULL.
  @Test
  void aCompositeOfNullFieldsIsNotNull() throws Exception {
    var provider = Provider.POSTGRESQL;
    var name = unique("changes_composite");
    var type = qualified(provider, name + "_pair");
    var table = table(provider, name, Table.Kind.TABLE);
    var qualified = qualified(provider, name);
    try (var connection = open(provider)) {
      execute(
          connection,
          "CREATE TYPE " + type + " AS (a integer, b integer)",
          "CREATE TABLE " + qualified + " (id integer PRIMARY KEY, p " + type + ")",
          "INSERT INTO " + qualified + " VALUES (1, ROW(NULL, NULL)), (2, NULL)");
      try {
        var columns = columns(connection, provider, table);
        var read = Rows.read(connection, provider, table, columns, 0, 10).rows();
        try (var other = open(provider)) {
          execute(other, "UPDATE " + qualified + " SET p = ROW(NULL, NULL) WHERE id = 2");
        }
        var stale = Changes.of(table, columns).orElseThrow().edit(read.get(1), 1, "(3,4)");
        assertEquals(
            new Changes.Outcome.Missed(stale.changes().getFirst(), 0),
            stale.write(connection, provider));
        var changes = Changes.of(table, columns).orElseThrow().edit(read.get(0), 1, "(1,2)");
        assertEquals(new Changes.Outcome.Committed(), changes.write(connection, provider));
        assertEquals(List.of(row(1L, "(1,2)"), row(2L, "(,)")), rows(provider, table));
      } finally {
        dropAfter(provider, "DROP TABLE " + qualified, "DROP TYPE " + type);
      }
    }
  }

  @ParameterizedTest
  @EnumSource(
      value = Provider.class,
      names = {"MARIADB", "MYSQL"})
  void spatialAndFloatingPointOriginalValuesCompareAsRead(Provider provider) throws Exception {
    var name = unique("changes_geom");
    var table = table(provider, name, Table.Kind.TABLE);
    var qualified = qualified(provider, name);
    try (var connection = open(provider)) {
      execute(
          connection,
          "CREATE TABLE " + qualified
              + " (id integer PRIMARY KEY, g geometry, f float, d double, s float(7,3))",
          "INSERT INTO " + qualified
              + " VALUES (1, ST_GeomFromText('POINT(1 2)'), 0.00001, 1.2345678901234567, 1.2),"
              + " (2, NULL, 1.2345678e20, 1e-300, 0), (3, NULL, 0, 0, NULL)");
      try {
        var columns = columns(connection, provider, table);
        var read = Rows.read(connection, provider, table, columns, 0, 10).rows();
        assertEquals(1.2345678e20f, read.get(1).get(2));
        var changes = Changes.of(table, columns)
            .orElseThrow()
            .edit(read.getFirst(), 1, null)
            .edit(read.getFirst(), 2, 0.2f)
            .edit(read.getFirst(), 3, 2.5)
            .edit(read.getFirst(), 4, 2.5f)
            .edit(read.get(1), 2, 0.5f)
            .edit(read.get(1), 3, 0.25)
            .edit(read.get(1), 4, 1.5f)
            // A number typed for a FLOAT as the float it names, as the grid shows it, where the
            // servers read 7.038531E-26 as the next float.
            .edit(read.get(2), 2, new BigDecimal("7.038531E-26"))
            // A float goes into a DOUBLE as the number it shows, as Compare data writes one.
            .edit(read.get(2), 3, 0.1f)
            // A FLOAT(M,D) rounds what it is given to its scale, not the float that names it.
            .insert(
                values(0, 4L, 2, new BigDecimal("7.038531E-26"), 4, new BigDecimal("9000.00049")))
            // The largest float as the grid shows it, which the servers refuse as a double.
            .insert(values(0, 5L, 2, new BigDecimal("3.4028235E38")));
        assertEquals(new Changes.Outcome.Committed(), changes.write(connection, provider));
        assertEquals(
            List.of(
                row(1L, null, 0.2f, 2.5, 2.5f),
                row(2L, null, 0.5f, 0.25, 1.5f),
                row(3L, null, 7.038531E-26f, 0.1, null),
                row(4L, null, 7.038531E-26f, null, 9000f),
                row(5L, null, Float.MAX_VALUE, null, null)),
            rows(provider, table));
      } finally {
        dropAfter(provider, "DROP TABLE " + qualified);
      }
    }
  }

  // 0.1 and 0.10000001 are two floats that the servers write alike with six digits.
  @ParameterizedTest
  @EnumSource(
      value = Provider.class,
      names = {"MARIADB", "MYSQL"})
  void aFloatChangedWithinItsSixDigitsMisses(Provider provider) throws Exception {
    var name = unique("changes_float");
    var table = table(provider, name, Table.Kind.TABLE);
    var qualified = qualified(provider, name);
    try (var connection = open(provider)) {
      execute(
          connection,
          "CREATE TABLE " + qualified + " (id integer PRIMARY KEY, f float)",
          "INSERT INTO " + qualified + " VALUES (1, 0.1)");
      try {
        var columns = columns(connection, provider, table);
        var read = Rows.read(connection, provider, table, columns, 0, 10).rows();
        try (var other = open(provider)) {
          execute(other, "UPDATE " + qualified + " SET f = 0.10000001 WHERE id = 1");
        }
        var changes = Changes.of(table, columns).orElseThrow().edit(read.getFirst(), 1, 0.5f);
        assertEquals(
            new Changes.Outcome.Missed(changes.changes().getFirst(), 0),
            changes.write(connection, provider));
        assertEquals(List.of(row(1L, 0.10000001f)), rows(provider, table));
      } finally {
        dropAfter(provider, "DROP TABLE " + qualified);
      }
    }
  }

  @ParameterizedTest
  @MethodSource("dev.hoori.db.core.TestServer#sql")
  void writesAndTransactionsAreRecordedWithoutValues(Provider provider) throws Exception {
    var name = unique("changes_journal");
    var table = table(provider, name, Table.Kind.TABLE);
    var qualified = qualified(provider, name);
    try (var connection = open(provider)) {
      execute(
          connection,
          "CREATE TABLE " + qualified
              + " (id integer PRIMARY KEY, v varchar(40) CHECK (v <> 'forbidden-value'))",
          "INSERT INTO " + qualified + " VALUES (1, 'old-secret-value')");
      try {
        var columns = columns(connection, provider, table);
        var read = Rows.read(connection, provider, table, columns, 0, 10).rows();
        var changes =
            Changes.of(table, columns).orElseThrow().edit(read.getFirst(), 1, "new-secret-value");
        var sent = new CopyOnWriteArrayList<Sent>();
        var outcome = Journal.recording(sent::add, () -> changes.write(connection, provider));
        assertEquals(new Changes.Outcome.Committed(), outcome);

        var texts = sent.stream().map(Sent::text).toList();
        assertTrue(
            sent.stream()
                .anyMatch(s -> s.purpose() == Purpose.CHANGES
                    && (s.text().contains("pg_class") || s.text().contains("ENGINES"))),
            texts.toString());
        assertTrue(
            sent.stream()
                .anyMatch(s -> s.purpose() == Purpose.CHANGES
                    && s.text().startsWith("SELECT 1 FROM ")
                    && s.text().endsWith(" FOR UPDATE")
                    && s.outcome().equals(Outcome.rows(1))),
            texts.toString());
        assertTrue(
            sent.stream()
                .anyMatch(s -> s.purpose() == Purpose.CHANGES
                    && s.text().startsWith("UPDATE ")
                    && s.text().contains("?")
                    && s.outcome().equals(new Outcome.Changed(1))),
            texts.toString());
        assertTrue(
            sent.stream()
                .anyMatch(s -> s.purpose() == Purpose.TRANSACTION
                    && s.text().equals(Journal.autoCommit(false))),
            texts.toString());
        assertTrue(
            sent.stream()
                .anyMatch(
                    s -> s.purpose() == Purpose.TRANSACTION && s.text().equals(Journal.COMMIT)),
            texts.toString());
        assertTrue(
            sent.stream()
                .anyMatch(s -> s.purpose() == Purpose.TRANSACTION
                    && s.text().equals(Journal.autoCommit(true))),
            texts.toString());
        assertFalse(
            sent.stream()
                .anyMatch(s ->
                    s.text().contains("old-secret-value") || s.text().contains("new-secret-value")),
            texts.toString());

        // A missed update records rollback() and setAutoCommit(true), still without values.
        sent.clear();
        var stale =
            Changes.of(table, columns).orElseThrow().edit(read.getFirst(), 1, "stale-secret");
        var missed = Journal.recording(sent::add, () -> stale.write(connection, provider));
        assertEquals(new Changes.Outcome.Missed(stale.changes().getFirst(), 0), missed);
        var missedTexts = sent.stream().map(Sent::text).toList();
        assertTrue(
            sent.stream()
                .anyMatch(
                    s -> s.purpose() == Purpose.TRANSACTION && s.text().equals(Journal.ROLLBACK)),
            missedTexts.toString());
        assertTrue(
            sent.stream()
                .anyMatch(s -> s.purpose() == Purpose.TRANSACTION
                    && s.text().equals(Journal.autoCommit(true))),
            missedTexts.toString());
        assertFalse(
            sent.stream()
                .anyMatch(s ->
                    s.text().contains("old-secret-value") || s.text().contains("stale-secret")),
            missedTexts.toString());

        // A failure, which may quote the row, is recorded without its message.
        sent.clear();
        var written = Rows.read(connection, provider, table, columns, 0, 10).rows();
        var forbidden =
            Changes.of(table, columns).orElseThrow().edit(written.getFirst(), 1, "forbidden-value");
        assertThrows(
            QueryException.class,
            () -> Journal.recording(sent::add, () -> forbidden.write(connection, provider)));
        assertTrue(
            sent.stream()
                .anyMatch(s -> s.purpose() == Purpose.CHANGES
                    && s.outcome().equals(new Outcome.Failed(Outcome.ROW_WITHHELD))),
            sent.toString());
        assertFalse(sent.toString().contains("forbidden-value"), sent.toString());
      } finally {
        dropAfter(provider, "DROP TABLE " + qualified);
      }
    }
  }

  // The table's columns as a row is named by them, from its indexes where it has no primary key.
  private static List<Column> naming(Connection connection, Provider provider, Table table)
      throws Exception {
    return Keys.naming(
            columns(connection, provider, table), Catalog.indexes(connection, provider, table))
        .orElseThrow();
  }

  // Rows of a table without a primary key in the order of their first column's numbers.
  private static List<List<Object>> byId(List<List<Object>> rows) {
    return rows.stream()
        .sorted(Comparator.comparingLong(row -> ((Number) row.getFirst()).longValue()))
        .toList();
  }

  // The write connection has auto-commit on and no transaction open.
  private static void assertLeftAsItWas(Connection connection, Provider provider) throws Exception {
    assertEquals(new Status(Transaction.NONE, true), Status.of(connection, provider));
  }

  // The table's rows as another connection reads them.
  private static List<List<Object>> rows(Provider provider, Table table) throws Exception {
    try (var other = open(provider)) {
      return utc(Rows.read(other, provider, table, columns(other, provider, table), 0, 100)
          .rows());
    }
  }

  // The rows with their moments in UTC, whatever offset the session wrote them in.
  private static List<List<Object>> utc(List<List<Object>> rows) {
    return rows.stream()
        .map(row -> row.stream()
            .map(v -> v instanceof OffsetDateTime m ? m.withOffsetSameInstant(ZoneOffset.UTC) : v)
            .toList())
        .toList();
  }

  private static String unique(String name) {
    return name + "_" + UUID.randomUUID().toString().substring(0, 8);
  }

  private static void dropAfter(Provider provider, String... statements) throws Exception {
    try (var connection = open(provider)) {
      execute(connection, statements);
    }
  }

  private static List<Object> row(Object... values) {
    return Arrays.asList(values);
  }

  private static Map<Integer, Object> values(Object... pairs) {
    var values = new TreeMap<Integer, Object>();
    for (var i = 0; i < pairs.length; i += 2) {
      values.put((Integer) pairs[i], pairs[i + 1]);
    }
    return values;
  }
}
