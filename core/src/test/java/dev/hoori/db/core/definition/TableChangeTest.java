package dev.hoori.db.core.definition;

import static org.junit.jupiter.api.Assertions.*;

import dev.hoori.db.core.TestServer;
import dev.hoori.db.core.catalog.Column;
import dev.hoori.db.core.catalog.Database;
import dev.hoori.db.core.catalog.ForeignKey;
import dev.hoori.db.core.catalog.ForeignKey.Rule;
import dev.hoori.db.core.catalog.Index;
import dev.hoori.db.core.catalog.Schema;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.connect.Connector;
import dev.hoori.db.core.connection.ConnectionProfile;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.data.Rows;
import dev.hoori.db.core.definition.TableChange.Edit;
import dev.hoori.db.core.definition.TableDefinition.Field;
import dev.hoori.db.core.definition.TableKey.Kind;
import dev.hoori.db.core.definition.TableKey.Reference;
import dev.hoori.db.core.log.Journal;
import dev.hoori.db.core.log.Sent;
import dev.hoori.db.core.query.QueryException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

class TableChangeTest {
  @TempDir
  Path dir;

  private static final Database MAIN = new Database("main", false);
  private static final Database DB = new Database(TestServer.DATABASE, false);
  private static final Schema PUBLIC = new Schema(DB, "public", false);
  private static final Table ORDERS = new Table(PUBLIC, "orders", Table.Kind.TABLE);
  private static final Field NAME = new Field(new Column(ORDERS, "name", "text", true, 0), false);
  private static final TableDefinition BEFORE =
      new TableDefinition(Provider.POSTGRESQL, ORDERS, List.of(NAME), "1", List.of(), List.of());

  @Test
  void previewQuotesNamesAndKeepsCommasInsideTypesAndLiterals() {
    var change = new TableChange(
        BEFORE,
        List.of(
            new Edit(NAME, "full \"name", "varchar(80)", false, "'a,b'", false),
            new Edit(null, "total", "numeric(12,2)", true, "", false)));
    assertEquals("""
        ALTER TABLE "public"."orders"
          ALTER COLUMN "name" TYPE varchar(80),
          ALTER COLUMN "name" SET DEFAULT 'a,b',
          ALTER COLUMN "name" SET NOT NULL,
          ADD COLUMN "total" numeric(12,2);
        ALTER TABLE "public"."orders"
          RENAME COLUMN "name" TO "full ""name";""", change.sql());
    assertTrue(change.transaction());
  }

  @Test
  void noImplicitDropsOrExtraStatementsOrActions() {
    for (var edit : List.of(
        Edit.of(NAME),
        new Edit(null, "name", "text", true, "", false),
        new Edit(null, " ", "text", true, "", false),
        new Edit(null, "new", "", true, "", false),
        new Edit(NAME, "name", "text", true, "", true),
        new Edit(NAME, "name", "int, DROP COLUMN id", true, "", false),
        new Edit(NAME, "name", "int /*", true, "", false),
        new Edit(NAME, "name", "text", true, "0, DROP COLUMN id", false),
        new Edit(NAME, "name", "text", true, "1 --", false),
        new Edit(NAME, "name", "text", true, "1; SELECT 2", false))) {
      var edits = List.of(edit);
      assertThrows(
          IllegalArgumentException.class, () -> new TableChange(BEFORE, edits), edit.toString());
    }
    var view = new Table(PUBLIC, "orders", Table.Kind.VIEW);
    var fields = List.<Field>of();
    var indexes = List.<Index>of();
    var keys = List.<ForeignKey>of();
    assertThrows(
        IllegalArgumentException.class,
        () -> new TableDefinition(Provider.POSTGRESQL, view, fields, "", indexes, keys));
  }

  @Test
  void readOnlyRefusesBeforeEvenAskingForAConnection() {
    var change =
        new TableChange(BEFORE, List.of(new Edit(null, "total", "bigint", true, "", false)));
    var refused =
        assertThrows(QueryException.class, () -> change.apply(null, Provider.POSTGRESQL, true));
    assertEquals(QueryException.Failure.ACCESS_DENIED, refused.failure());
  }

  static List<Provider> databases() {
    return Provider.SQL;
  }

  private Connection open(Provider provider) throws Exception {
    if (provider == Provider.H2) {
      return Connector.open(
              ConnectionProfile.of(provider).withHost("mem:edits"),
              new char[0],
              TestServer.driver(provider),
              Duration.ofSeconds(10))
          .connection();
    }
    var profile = provider.fileBased()
        ? ConnectionProfile.of(provider)
            .withHost(Files.createFile(dir.resolve("example.db")).toString())
        : TestServer.of(provider).profile();
    return Connector.open(
            profile, TestServer.password(), TestServer.driver(provider), Duration.ofSeconds(10))
        .connection();
  }

  private static dev.hoori.db.core.catalog.Container container(Provider provider) {
    return switch (provider) {
      case POSTGRESQL -> PUBLIC;
      case SQLITE -> MAIN;
      case H2 -> new Schema(new Database("EDITS", false), "PUBLIC", false);
      default -> DB;
    };
  }

  @ParameterizedTest
  @MethodSource("databases")
  void onlyTheApprovedDdlRunsAndAStalePreviewIsRefused(Provider provider) throws Exception {
    var table = new Table(container(provider), "edit_" + UUID.randomUUID(), Table.Kind.TABLE);
    var name = Rows.qualified(provider, table);
    try (var connection = open(provider);
        var statement = connection.createStatement()) {
      var mysql = provider == Provider.MYSQL || provider == Provider.MARIADB;
      var attributes = mysql
          ? " CHARACTER SET utf8mb4 COLLATE utf8mb4_bin DEFAULT 'old, value' COMMENT 'kept, too'"
          : " DEFAULT 'old, value'";
      statement.execute("CREATE TABLE " + name
          + " (%s INT PRIMARY KEY, %s VARCHAR(20)"
              .formatted(provider.quote("id"), provider.quote("label"))
          + attributes + ", %s INT)".formatted(provider.quote("unused")));
      try {
        statement.execute(
            "INSERT INTO " + name + " (%s) VALUES (1)".formatted(provider.quote("id")));
        var read = TableDefinition.read(connection, provider, table);
        var id = read.fields().getFirst();
        var dropPrimary = List.of(new Edit(id, "id", "", false, "", true));
        assertThrows(IllegalArgumentException.class, () -> new TableChange(read, dropPrimary));
        var label = read.fields().get(1);
        assertFalse(label.fixed(), read.toString());
        var type = provider.fileBased() ? label.column().type() : "varchar(80)";
        var value = provider.fileBased() ? label.defaultSql() : "'edited'";
        var change = new TableChange(
            read,
            List.of(
                new Edit(label, "title", type, false, value, false),
                new Edit(read.fields().get(2), "unused", "", false, "", true),
                new Edit(null, "total", "numeric(12,2)", false, "1", false)));
        if (mysql) {
          assertEquals(1, change.statements().size());
          assertTrue(change.sql().contains("COMMENT 'kept, too'"), change.sql());
          assertTrue(change.sql().contains("COLLATE utf8mb4_bin"), change.sql());
        }
        var sent = new ArrayList<Sent>();
        Journal.recording(sent::add, () -> {
          change.apply(connection, provider, false);
          return true;
        });
        assertEquals(
            change.statements(),
            sent.stream()
                .map(Sent::text)
                .filter(t -> t.startsWith("ALTER TABLE"))
                .toList());
        var after = TableDefinition.read(connection, provider, table);
        assertEquals(
            List.of("id", "title", "total"),
            after.fields().stream().map(f -> f.column().name()).toList());
        assertFalse(after.fields().get(1).column().nullable());
        statement.execute(
            "INSERT INTO " + name + " (%s) VALUES (2)".formatted(provider.quote("id")));
        try (var result = statement.executeQuery(
            "SELECT %s,%s FROM ".formatted(provider.quote("title"), provider.quote("total"))
                + name
                + " ORDER BY %s".formatted(provider.quote("id")))) {
          assertTrue(result.next());
          assertEquals("old, value", result.getString(1));
          assertEquals(1, result.getInt(2));
          assertTrue(result.next());
          assertEquals(provider.fileBased() ? "old, value" : "edited", result.getString(1));
        }
        assertEquals(
            QueryException.Failure.COLUMNS_CHANGED,
            assertThrows(QueryException.class, () -> change.apply(connection, provider, false))
                .failure());
      } finally {
        statement.execute("DROP TABLE " + name);
      }
    }
  }

  @ParameterizedTest
  @MethodSource("databases")
  void createsAnIndexUniqueKeyAndReferenceWithColumnEdits(Provider provider) throws Exception {
    var table = new Table(container(provider), "keys_" + UUID.randomUUID(), Table.Kind.TABLE);
    var parent = new Table(table.container(), "parent_" + UUID.randomUUID(), Table.Kind.TABLE);
    var name = Rows.qualified(provider, table);
    var target = Rows.qualified(provider, parent);
    try (var connection = open(provider);
        var statement = connection.createStatement()) {
      statement.execute(
          "CREATE TABLE " + target + " (%s INT PRIMARY KEY)".formatted(provider.quote("id")));
      try {
        statement.execute("CREATE TABLE " + name
            + " (%s INT PRIMARY KEY, %s VARCHAR(20))"
                .formatted(provider.quote("id"), provider.quote("label")));
        try {
          var read = TableDefinition.read(connection, provider, table);
          var label = read.fields().get(1);
          var edits = List.of(
              new Edit(label, "title", label.column().type(), true, label.defaultSql(), false),
              new Edit(null, "parent_id", "int", true, "", false));
          var keys = List.of(
              new TableKey(Kind.INDEX, "ix title", List.of("title", "id"), null),
              new TableKey(Kind.UNIQUE, "uq parent", List.of("parent_id", "title"), null),
              new TableKey(
                  Kind.FOREIGN,
                  "fk parent",
                  List.of("parent_id"),
                  new Reference(parent, List.of("id"), Rule.CASCADE, Rule.SET_NULL)));
          var change = new TableChange(read, edits, keys);
          if (provider == Provider.H2) assertFalse(change.transaction());
          else if (!change.transaction()) assertEquals(1, change.statements().size());
          change.apply(connection, provider, false);
          var after = TableDefinition.read(connection, provider, table);
          assertTrue(
              after.indexes().stream()
                  .anyMatch(i -> i.name().equals("ix title")
                      && !i.unique()
                      && i.columns().equals(List.of("title", "id"))),
              change.sql());
          assertTrue(
              after.indexes().stream()
                  .anyMatch(i -> i.name().equals("uq parent")
                      && i.unique()
                      && i.columns().equals(List.of("parent_id", "title"))),
              change.sql());
          if (provider == Provider.H2) {
            // A standalone unique index cannot be referenced by an H2 foreign key.
            statement.execute("CREATE TABLE dependent(pid INT, title VARCHAR(20),"
                + " FOREIGN KEY(pid, title) REFERENCES " + name + " (\"parent_id\", \"title\"))");
            statement.execute("DROP TABLE dependent");
          }
          var fk = after.foreignKeys().getFirst();
          assertEquals(parent, fk.referenced());
          assertEquals(List.of("parent_id"), fk.columns());
          assertEquals(List.of("id"), fk.referencedColumns());
          assertEquals(Rule.CASCADE, fk.onUpdate());
          assertEquals(Rule.SET_NULL, fk.onDelete());
          assertThrows(
              IllegalArgumentException.class, () -> new TableChange(after, List.of(), keys));
          var purelyIndex = new TableChange(
              after,
              List.of(),
              List.of(new TableKey(Kind.INDEX, "index2", List.of("id", "title"), null)));
          purelyIndex.apply(connection, provider, false);
          assertThrows(QueryException.class, () -> purelyIndex.apply(connection, provider, false));
        } finally {
          statement.execute("DROP TABLE " + name);
        }
      } finally {
        statement.execute("DROP TABLE " + target);
      }
    }
  }

  @Test
  void keysRequireDistinctCurrentColumnsAndMatchingPairs() {
    var repeated = List.of("name", "name");
    assertThrows(
        IllegalArgumentException.class, () -> new TableKey(Kind.UNIQUE, "dup", repeated, null));
    var local = List.of("name");
    var target = new Reference(ORDERS, List.of("a", "b"), Rule.CASCADE, Rule.SET_NULL);
    assertThrows(
        IllegalArgumentException.class, () -> new TableKey(Kind.FOREIGN, "fk", local, target));
    var oldName = List.of(new TableKey(Kind.INDEX, "ix", local, null));
    var rename = List.of(new Edit(NAME, "title", "text", true, "", false));
    assertThrows(IllegalArgumentException.class, () -> new TableChange(BEFORE, rename, oldName));
  }

  @ParameterizedTest
  @MethodSource("databases")
  void compositeSelfReferencePairsColumnsInTheChosenOrder(Provider provider) throws Exception {
    var table = new Table(container(provider), "tree_" + UUID.randomUUID(), Table.Kind.TABLE);
    var name = Rows.qualified(provider, table);
    try (var connection = open(provider);
        var statement = connection.createStatement()) {
      statement.execute("CREATE TABLE " + name
          + " (%s INT, %s INT, %s INT, %s INT, PRIMARY KEY (%s,%s))"
              .formatted(
                  provider.quote("tenant"),
                  provider.quote("id"),
                  provider.quote("parent_id"),
                  provider.quote("parent_tenant"),
                  provider.quote("tenant"),
                  provider.quote("id")));
      try {
        var read = TableDefinition.read(connection, provider, table);
        var fk = new TableKey(
            Kind.FOREIGN,
            "tree_parent",
            List.of("parent_tenant", "parent_id"),
            new Reference(table, List.of("tenant", "id"), Rule.CASCADE, Rule.NO_ACTION));
        var edits = List.<Edit>of();
        var keys = List.of(fk);
        if (provider.fileBased()) {
          assertThrows(IllegalArgumentException.class, () -> new TableChange(read, edits, keys));
          return;
        }
        new TableChange(read, edits, keys).apply(connection, provider, false);
        var stored =
            TableDefinition.read(connection, provider, table).foreignKeys().getFirst();
        assertEquals(fk.columns(), stored.columns());
        assertEquals(fk.reference().columns(), stored.referencedColumns());
      } finally {
        statement.execute("DROP TABLE " + name);
      }
    }
  }

  @Test
  void mariaDbDoesNotRestateColumnsWhenShowCreateOmitsAttributes() throws Exception {
    var provider = Provider.MARIADB;
    var table = new Table(DB, "mode_" + UUID.randomUUID(), Table.Kind.TABLE);
    var name = Rows.qualified(provider, table);
    try (var connection = open(provider);
        var statement = connection.createStatement()) {
      statement.execute("CREATE TABLE " + name + " (label varchar(20))");
      try {
        statement.execute("SET SESSION sql_mode = 'NO_FIELD_OPTIONS'");
        var read = TableDefinition.read(connection, provider, table);
        assertTrue(read.fields().getFirst().fixed());
      } finally {
        statement.execute("DROP TABLE " + name);
      }
    }
  }

  @Test
  void sqliteRefusesAnInvalidReferenceBeforeCommittingTheNewColumn() throws Exception {
    var provider = Provider.SQLITE;
    var table = new Table(MAIN, "items", Table.Kind.TABLE);
    try (var connection = open(provider);
        var statement = connection.createStatement()) {
      statement.execute("CREATE TABLE items (id INT, label TEXT)");
      var read = TableDefinition.read(connection, provider, table);
      var reference = new TableKey(
          Kind.FOREIGN,
          "parent",
          List.of("parent_id"),
          new Reference(table, List.of("id"), Rule.NO_ACTION, Rule.NO_ACTION));
      var edits = List.of(new Edit(null, "parent_id", "int", true, "", false));
      var change = new TableChange(read, edits, List.of(reference));
      assertThrows(QueryException.class, () -> change.apply(connection, provider, false));
      assertEquals(read, TableDefinition.read(connection, provider, table));
      var unique = new TableKey(Kind.UNIQUE, "uq_id", List.of("id"), null);
      new TableChange(read, edits, List.of(reference, unique)).apply(connection, provider, false);
      assertEquals(
          1, TableDefinition.read(connection, provider, table).foreignKeys().size());
    }
  }

  @Test
  void sqliteChecksTheParentCollationBeforeCommittingTheReference() throws Exception {
    var provider = Provider.SQLITE;
    var table = new Table(MAIN, "child", Table.Kind.TABLE);
    var parent = new Table(MAIN, "parent", Table.Kind.TABLE);
    try (var connection = open(provider);
        var statement = connection.createStatement()) {
      statement.execute("CREATE TABLE parent (id TEXT)");
      statement.execute("CREATE UNIQUE INDEX uq_id ON parent (id COLLATE NOCASE)");
      statement.execute("CREATE TABLE child (label TEXT)");
      var read = TableDefinition.read(connection, provider, table);
      var reference = new TableKey(
          Kind.FOREIGN,
          "fk",
          List.of("parent_id"),
          new Reference(parent, List.of("id"), Rule.NO_ACTION, Rule.NO_ACTION));
      var change = new TableChange(
          read, List.of(new Edit(null, "parent_id", "text", true, "", false)), List.of(reference));
      var failure =
          assertThrows(QueryException.class, () -> change.apply(connection, provider, false));
      assertTrue(failure.detail().contains("foreign key mismatch"), failure::getMessage);
      assertEquals(read, TableDefinition.read(connection, provider, table));
      statement.execute("DROP INDEX uq_id");
      statement.execute("CREATE UNIQUE INDEX uq_id ON parent (id)");
      change.apply(connection, provider, false);
      try (var result = statement.executeQuery("SELECT count(*) FROM child")) {
        assertTrue(result.next());
        assertEquals(0, result.getInt(1));
      }
    }
  }

  @Test
  void sqliteCanReplaceTheOnlyColumnWithoutLosingRows() throws Exception {
    var provider = Provider.SQLITE;
    var table = new Table(MAIN, "items", Table.Kind.TABLE);
    try (var connection = open(provider);
        var statement = connection.createStatement()) {
      statement.execute("CREATE TABLE items (label TEXT)");
      statement.execute("INSERT INTO items VALUES ('old')");
      var read = TableDefinition.read(connection, provider, table);
      var change = new TableChange(
          read,
          List.of(
              new Edit(read.fields().getFirst(), "label", "", false, "", true),
              new Edit(null, "title", "text", false, "'new'", false)));
      change.apply(connection, provider, false);
      try (var result = statement.executeQuery("SELECT * FROM items")) {
        assertEquals(1, result.getMetaData().getColumnCount());
        assertTrue(result.next());
        assertEquals("new", result.getString("title"));
      }
    }
  }

  @Test
  void sqliteRollsBackEarlierActionsAndKeepsUnsupportedPropertiesReadOnly() throws Exception {
    var provider = Provider.SQLITE;
    var table = new Table(MAIN, "items", Table.Kind.TABLE);
    try (var connection = open(provider);
        var statement = connection.createStatement()) {
      statement.execute(
          "CREATE TABLE items (id INTEGER PRIMARY KEY, label TEXT, doubled AS (id*2))");
      statement.execute("INSERT INTO items (id) VALUES (1)");
      var read = TableDefinition.read(connection, provider, table);
      assertTrue(read.fields().getLast().fixed());
      var label = read.fields().get(1);
      var retype = List.of(new Edit(label, "label", "int", true, "", false));
      assertThrows(IllegalArgumentException.class, () -> new TableChange(read, retype));
      var change = new TableChange(
          read,
          List.of(
              new Edit(null, "extra", "text", true, "", false),
              new Edit(label, "label", "TEXT", false, "", false)));
      assertThrows(QueryException.class, () -> change.apply(connection, provider, false));
      assertEquals(read, TableDefinition.read(connection, provider, table));
      assertTrue(connection.getAutoCommit());
    }
  }
}
