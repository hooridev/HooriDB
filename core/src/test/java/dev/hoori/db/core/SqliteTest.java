package dev.hoori.db.core;

import static dev.hoori.db.core.connection.Provider.SQLITE;
import static org.junit.jupiter.api.Assertions.*;

import dev.hoori.db.core.catalog.Catalog;
import dev.hoori.db.core.catalog.Database;
import dev.hoori.db.core.catalog.ForeignKey;
import dev.hoori.db.core.catalog.ForeignKey.Rule;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.connect.ConnectionException;
import dev.hoori.db.core.connect.Connector;
import dev.hoori.db.core.connection.ConnectionProfile;
import dev.hoori.db.core.connection.ServerVersion;
import dev.hoori.db.core.data.Binary;
import dev.hoori.db.core.data.Changes;
import dev.hoori.db.core.data.Field;
import dev.hoori.db.core.data.Inserts;
import dev.hoori.db.core.data.KeyedRead;
import dev.hoori.db.core.data.Keys;
import dev.hoori.db.core.data.Rows;
import dev.hoori.db.core.execution.Execution;
import dev.hoori.db.core.execution.Failure;
import dev.hoori.db.core.execution.Plan;
import dev.hoori.db.core.execution.Result;
import dev.hoori.db.core.execution.Status;
import dev.hoori.db.core.execution.Transaction;
import dev.hoori.db.core.find.Finder;
import dev.hoori.db.core.find.Search;
import dev.hoori.db.core.sql.EveryRow;
import dev.hoori.db.core.sql.Layout;
import dev.hoori.db.core.sql.Parameters;
import dev.hoori.db.core.sql.Statements;
import dev.hoori.db.core.types.Types;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SqliteTest {
  private static final Database MAIN = new Database("main", false);
  private static final Duration TIMEOUT = Duration.ofSeconds(10);
  private static final String READ = "SELECT * FROM items";

  @TempDir
  Path folder;

  private ConnectionProfile file() throws Exception {
    return ConnectionProfile.of(SQLITE)
        .withHost(Files.createFile(folder.resolve("Hôtel #1 50%.db")).toString());
  }

  private static Connection open(ConnectionProfile p) throws Exception {
    var opened = Connector.open(p, new char[0], TestServer.driver(SQLITE), TIMEOUT);
    assertEquals("main", opened.database());
    return opened.connection();
  }

  private static Result run(Connection c, String sql) {
    try (var execution = new Execution(c, SQLITE, sql, false)) {
      var portion = execution.next(50);
      assertFalse(portion.more());
      assertEquals(1, portion.results().size(), portion::toString);
      return portion.results().getFirst();
    }
  }

  private static void execute(Connection c, String sql) {
    assertInstanceOf(Result.Count.class, run(c, sql), sql);
  }

  @Test
  void fileIsOpenedWithoutCreatingOrReinterpretingIt() throws Exception {
    var missing = folder.resolve("missing.db");
    var p = ConnectionProfile.of(SQLITE).withHost(missing.toString());
    assertThrows(ConnectionException.class, () -> open(p));
    assertFalse(Files.exists(missing));
    Files.writeString(missing, "not a database".repeat(100));
    assertThrows(
        ConnectionException.class,
        () -> Connector.test(p, new char[0], TestServer.driver(SQLITE), TIMEOUT));
    assertFalse(ConnectionProfile.of(SQLITE).problems().isEmpty());
  }

  private static void createItems(Connection c) {
    execute(
        c,
        "CREATE TABLE items(id INTEGER PRIMARY KEY AUTOINCREMENT, label TEXT DEFAULT 'new', data, doubled AS (id*2))");
  }

  @Test
  void browserListsTablesViewsColumnsAndIndexes() throws Exception {
    try (var c = open(file())) {
      createItems(c);
      execute(c, "CREATE INDEX by_label ON items(label) WHERE label IS NOT NULL");
      execute(c, "CREATE VIEW [read me] AS " + READ);
      var table = new Table(MAIN, "items", Table.Kind.TABLE);
      assertEquals(List.of(MAIN), Catalog.databases(c, SQLITE));
      var tables = Catalog.tables(c, SQLITE, MAIN);
      assertEquals(List.of(table, new Table(MAIN, "read me", Table.Kind.VIEW)), tables);
      var columns = Catalog.columns(c, SQLITE, table);
      assertEquals(4, columns.size());
      assertEquals(1, columns.getFirst().keyPosition());
      assertFalse(columns.getFirst().nullable());
      assertEquals("'new'", columns.get(1).defaultValue());
      assertEquals(columns, Catalog.columns(c, SQLITE, MAIN, tables).get("items"));
      assertTrue(Catalog.indexes(c, SQLITE, table).getFirst().partial());
      assertEquals(2, Types.read(c, SQLITE, MAIN, Optional.empty()).size());
      assertTrue(
          Plan.text(c, SQLITE, ServerVersion.UNKNOWN, "main", READ, false).contains("SCAN"));
    }
  }

  @Test
  void gridEditsPersistWhenReopenedReadOnly() throws Exception {
    var p = file();
    try (var c = open(p)) {
      createItems(c);
      execute(
          c, "INSERT INTO items(label,data) VALUES ('one',42),('two',X'00FF'),('three','four')");
      var table = Catalog.tables(c, SQLITE, MAIN).getFirst();
      var columns = Catalog.columns(c, SQLITE, table);
      assertEquals(3, Rows.count(c, SQLITE, table));
      var page = Rows.read(c, SQLITE, table, columns, 0, 3);
      assertEquals(List.of(1L, "one", 42L, 2L), page.rows().getFirst());
      assertEquals(new Binary(new byte[] {0, -1}, 2), page.rows().get(1).get(2));
      assertEquals("four", page.rows().getLast().get(2));
      var edits = Changes.of(table, columns)
          .orElseThrow()
          .edit(page.rows().getFirst(), 1, "a'b")
          .insert(Map.of());
      assertInstanceOf(Changes.Outcome.Committed.class, edits.write(c, SQLITE));
    }
    try (var c = open(p.withReadOnly(true))) {
      var result = assertInstanceOf(Result.Rows.class, run(c, READ));
      assertEquals("a'b", result.rows().getFirst().get(1));
      assertEquals("new", result.rows().getLast().get(1));
      assertInstanceOf(Failure.class, run(c, "DELETE FROM items"));
    }
  }

  @Test
  void pagesAndStatementsPreviewBlobsButKeyedReadsKeepThemWhole() throws Exception {
    try (var c = open(file())) {
      execute(c, "CREATE TABLE items(id INTEGER PRIMARY KEY, data TEXT)");
      var text = "a".repeat(Rows.LIMIT) + "b";
      execute(c, "INSERT INTO items(data) VALUES ('" + text + "')");
      execute(c, "INSERT INTO items(data) SELECT CAST(data AS BLOB) FROM items");
      var table = Catalog.tables(c, SQLITE, MAIN).getFirst();
      var columns = Catalog.columns(c, SQLITE, table);
      var blob = new Binary(text.getBytes(StandardCharsets.UTF_8), text.length());
      var preview = blob.prefix(Rows.LIMIT);
      assertEquals(
          List.of(List.of(1L, Rows.shown(text)), List.of(2L, preview)),
          Rows.read(c, SQLITE, table, columns, 0, 2).rows());
      var result = assertInstanceOf(Result.Rows.class, run(c, READ + " ORDER BY id"));
      assertEquals(List.of(List.of(1L, text), List.of(2L, preview)), result.rows());
      var keyed = KeyedRead.of(c, SQLITE, table, columns, List.of(0));
      try (var execution = new Execution(c, SQLITE, keyed)) {
        var whole =
            assertInstanceOf(Result.Rows.class, execution.next(50).results().getFirst());
        assertEquals(List.of(List.of(1L, text), List.of(2L, blob)), whole.rows());
      }
    }
  }

  @Test
  void rowsWithNullPrimaryKeysCanBeEditedAndDeletedByTheirWholeValues() throws Exception {
    try (var c = open(file())) {
      execute(c, "CREATE TABLE items(k TEXT PRIMARY KEY, label TEXT)");
      execute(c, "INSERT INTO items VALUES(NULL,'one'),(NULL,'two')");
      var table = Catalog.tables(c, SQLITE, MAIN).getFirst();
      var columns = Catalog.columns(c, SQLITE, table);
      assertEquals(1, columns.getFirst().keyPosition());
      assertTrue(columns.getFirst().nullable());
      var naming = Keys.naming(columns, Catalog.indexes(c, SQLITE, table)).orElseThrow();
      assertFalse(Changes.keyed(naming));
      var rows = Rows.read(c, SQLITE, table, columns, 0, 2).rows();
      var edits = Changes.of(table, naming)
          .orElseThrow()
          .edit(rows.getFirst(), 1, "changed")
          .delete(rows.getLast());
      assertInstanceOf(Changes.Outcome.Committed.class, edits.write(c, SQLITE));
      assertEquals(
          List.of(List.of("changed")),
          assertInstanceOf(Result.Rows.class, run(c, "SELECT label FROM items")).rows());
    }
  }

  @Test
  void foreignKeysAndTransactions() throws Exception {
    try (var c = open(file())) {
      execute(c, "CREATE TABLE parent(a INTEGER,b TEXT,PRIMARY KEY(b,a)) WITHOUT ROWID");
      execute(
          c,
          "CREATE TABLE child(x TEXT,y INTEGER,FOREIGN KEY(x,y) REFERENCES parent ON DELETE CASCADE)");
      var tables = Catalog.tables(c, SQLITE, MAIN);
      var parent = tables.getLast();
      var key = Catalog.foreignKeys(c, SQLITE, parent).getFirst();
      assertEquals(List.of("x", "y"), key.columns());
      assertEquals(List.of("b", "a"), key.referencedColumns());
      assertEquals(List.of(key), Catalog.outgoingKeys(c, SQLITE, MAIN, tables).get("child"));
      assertEquals(
          List.of("b", "a"),
          Catalog.indexes(c, SQLITE, MAIN, tables).get("parent").getFirst().columns());
      assertEquals(
          Failure.Kind.CONSTRAINT,
          assertInstanceOf(Failure.class, run(c, "INSERT INTO child VALUES('x',1)"))
              .kind());
      execute(c, "BEGIN");
      execute(c, "INSERT INTO parent VALUES(1,'x')");
      execute(c, "ROLLBACK");
      assertEquals(0, Rows.count(c, SQLITE, parent));
    }
  }

  @Test
  void foreignKeysResolveParentNamesInMainOnEachRead() throws Exception {
    try (var c = open(file())) {
      execute(
          c,
          "CREATE TABLE [Parent Table]([Key Id] INTEGER PRIMARY KEY, up REFERENCES [parent table])");
      execute(
          c,
          "CREATE TABLE child(ref REFERENCES [PARENT TABLE]([key id]) ON UPDATE CASCADE ON DELETE SET NULL)");
      execute(c, "CREATE TEMP TABLE [Parent Table]([Key Id] INTEGER PRIMARY KEY)");
      var parent = new Table(MAIN, "Parent Table", Table.Kind.TABLE);
      var child = new Table(MAIN, "child", Table.Kind.TABLE);
      var self = new ForeignKey(
          "fk_Parent Table_0",
          parent,
          List.of("up"),
          parent,
          List.of("Key Id"),
          Rule.NO_ACTION,
          Rule.NO_ACTION);
      var incoming = new ForeignKey(
          "fk_child_0",
          child,
          List.of("ref"),
          parent,
          List.of("Key Id"),
          Rule.CASCADE,
          Rule.SET_NULL);
      assertEquals(List.of(self, incoming), Catalog.foreignKeys(c, SQLITE, parent));
      assertEquals(List.of(incoming), Catalog.foreignKeys(c, SQLITE, child));

      execute(c, "DROP TABLE main.[Parent Table]");
      assertEquals(List.of(), Catalog.foreignKeys(c, SQLITE, child));
    }
  }

  @Test
  void importAndExportKeepTheChosenColumnsAndWholeValues() throws Exception {
    try (var c = open(file())) {
      execute(c, "CREATE TABLE items(id INTEGER PRIMARY KEY, label TEXT)");
      var table = Catalog.tables(c, SQLITE, MAIN).getFirst();
      var columns = Catalog.columns(c, SQLITE, table);
      var text = "a'long".repeat(300);
      var rows = List.of(
              new Inserts.Row.Values(1, List.of("1", text)),
              new Inserts.Row.Values(2, List.of("2", "next")))
          .iterator();
      var report = Inserts.write(
          c,
          SQLITE,
          table,
          columns,
          List.of(0, 1),
          () -> rows.hasNext() ? rows.next() : null,
          Inserts.Options.DEFAULT,
          false,
          Inserts.Progress.NONE);
      assertEquals(2, report.count().committed(), report::toString);
      var values = new java.util.ArrayList<List<Object>>();
      assertEquals(2, Rows.each(c, SQLITE, table, columns, List.of(1), new Rows.Each() {
        public void fields(List<Field> fields) {
          assertEquals(List.of("label"), fields.stream().map(Field::name).toList());
        }

        public void row(List<Object> row) {
          values.add(row);
        }
      }));
      assertTrue(values.contains(List.of(text)));
    }
  }

  @Test
  void objectAndValueSearchUseTheMainSchema() throws Exception {
    try (var c = open(file())) {
      execute(c, "CREATE TABLE items(id INTEGER PRIMARY KEY, label TEXT)");
      execute(c, "CREATE VIEW listed AS " + READ);
      execute(c, "INSERT INTO items(label) VALUES ('ABC*'),('abc*'),('xyz')");
      var found =
          Finder.objects(c, SQLITE, MAIN, new Search("items", Search.Match.CONTAINS, false));
      assertTrue(found.stream().anyMatch(f -> f.name().equals("listed") && f.inDefinition()));
      var items = Finder.candidates(c, SQLITE, MAIN).getFirst();
      var search = new Search("BC*", Search.Match.CONTAINS, true);
      assertEquals(
          1, Finder.search(c, SQLITE, items, search, false).columns().getFirst().rows());
    }
  }

  @Test
  void aClosedConnectionHasNoKnownTransactionOrAutoCommitMode() throws Exception {
    var c = open(file());
    try (c) {
      assertEquals(new Status(Transaction.NONE, true), Status.of(c, SQLITE));
      c.setAutoCommit(false);
      assertEquals(new Status(Transaction.OPEN, false), Status.of(c, SQLITE));
    }
    assertEquals(new Status(Transaction.UNKNOWN, null), Status.of(c, SQLITE));
  }

  @Test
  void savepointsAndConflictRollbackLeaveTheRightSessionMode() throws Exception {
    try (var c = open(file())) {
      execute(c, "CREATE TABLE items (id INTEGER PRIMARY KEY)");
      execute(c, "SAVEPOINT outermost");
      execute(c, "SAVEPOINT nested");
      execute(c, "RELEASE nested");
      assertEquals(Transaction.OPEN, Transaction.of(c, SQLITE));
      execute(c, "ROLLBACK TO outermost");
      assertEquals(Transaction.OPEN, Transaction.of(c, SQLITE));
      execute(c, "RELEASE outermost");
      assertEquals(Transaction.NONE, Transaction.of(c, SQLITE));
      c.setAutoCommit(false);
      execute(c, "INSERT INTO items VALUES (1)");
      assertInstanceOf(Failure.class, run(c, "INSERT OR ROLLBACK INTO items VALUES (1)"));
      execute(c, "INSERT INTO items VALUES (2)");
      c.rollback();
      assertTrue(assertInstanceOf(Result.Rows.class, run(c, READ)).rows().isEmpty());
    }
  }

  @Test
  void manualCommitAndExplicitTransactionsKeepTheirBoundaries() throws Exception {
    var p = file();
    try (var c = open(p.withReadOnly(true))) {
      assertTrue(Catalog.tables(c, SQLITE, MAIN).isEmpty());
    }
    try (var c = open(p)) {
      execute(c, "CREATE TABLE items (id INTEGER PRIMARY KEY)");
      execute(c, "BEGIN IMMEDIATE");
      assertEquals(Transaction.OPEN, Transaction.of(c, SQLITE));
      execute(c, "INSERT INTO items VALUES (1)");
      execute(c, "ROLLBACK");
      assertEquals(Transaction.NONE, Transaction.of(c, SQLITE));
      c.setAutoCommit(false);
      execute(c, "INSERT INTO items VALUES (2)");
      execute(c, "COMMIT");
      execute(c, "INSERT INTO items VALUES (3)");
      execute(c, "ROLLBACK");
      execute(c, "INSERT INTO items VALUES (4)");
      c.rollback();
      c.setAutoCommit(true);
      assertEquals(
          List.of(List.of(2L)),
          assertInstanceOf(Result.Rows.class, run(c, READ)).rows());
    }
  }

  @Test
  void returningReadsAllPagesAndPersistsTheWrite() throws Exception {
    var p = file();
    try (var c = open(p)) {
      execute(c, "CREATE TABLE items(id INTEGER PRIMARY KEY)");
      try (var execution =
          new Execution(c, SQLITE, "INSERT INTO items VALUES (1),(2),(3) RETURNING id", false)) {
        assertTrue(execution.next(1).more());
        assertTrue(execution.next(1).more());
        assertFalse(execution.next(1).more());
      }
    }
    try (var c = open(p)) {
      assertEquals(3, assertInstanceOf(Result.Rows.class, run(c, READ)).rows().size());
    }
  }

  @Test
  void nativeParameterNamesStayWholeThroughFormattingAndBinding() throws Exception {
    String sql =
        "SELECT :a$b, $a::b(suffix), @n::x(a;?b), ?1, ?2, id$name FROM (SELECT 4 AS id$name)";
    var names = List.of("a$b", "$a::b(suffix)", "@n::x(a;?b)");
    assertEquals(names, Parameters.names(sql, SQLITE));
    assertEquals(1, Statements.split(sql, SQLITE).size());
    var formatted = Layout.of(sql, SQLITE);
    assertEquals(names, Parameters.names(formatted, SQLITE));
    var values = Map.of(names.get(0), "1", names.get(1), "2", names.get(2), "3");
    try (var c = open(file())) {
      var bound = Parameters.bind(formatted, SQLITE, values);
      assertEquals(
          List.of(1L, 2L, 3L, 1L, 2L, 4L),
          assertInstanceOf(Result.Rows.class, run(c, bound)).rows().getFirst());
    }
  }

  @Test
  void incompleteParameterSuffixIsNotPartiallyBound() {
    String sql = "SELECT ${n}, ?1, $a::b(unfinished?2";
    assertEquals(List.of("n"), Parameters.names(sql, SQLITE));
    assertEquals("SELECT 1, 1, $a::b(unfinished?2", Parameters.bind(sql, SQLITE, Map.of("n", "1")));
  }

  @Test
  void repeatedAndNumberedParametersReuseTheirSlots() throws Exception {
    String sql = "SELECT :n, :n, ?1, @n, $n, ?5, ?, ?2, '?', [a:b] FROM (SELECT 7 AS [a:b])";
    assertEquals(List.of("n", "@n", "$n", "?5", "?6"), Parameters.names(sql, SQLITE));
    var values = Map.of("n", "1", "@n", "2", "$n", "3", "?5", "5", "?6", "6");
    try (var c = open(file())) {
      var bound = Parameters.bind(Layout.of(sql, SQLITE), SQLITE, values);
      assertEquals(
          List.of(1L, 1L, 1L, 2L, 3L, 5L, 6L, 2L, "?", 7L),
          assertInstanceOf(Result.Rows.class, run(c, bound)).rows().getFirst());
    }
  }

  @Test
  void aTriggerIsOneStatementEvenWithCaseQuotedNamesAndComments() throws Exception {
    String script = """
        CREATE TABLE t([where;] TEXT, `by;name` INT);
        CREATE TEMP TRIGGER log AFTER INSERT ON t BEGIN
          UPDATE t SET `by;name`=CASE WHEN NEW.[where;]='a;''b' THEN 1 ELSE 2 END;
          UPDATE t SET [where;]='ok'; /* ; */ END;
        INSERT INTO t VALUES('abc',3);
        """;
    var split = Statements.split(script, SQLITE);
    assertEquals(3, split.size());
    var p = file();
    try (var c = open(p)) {
      for (var statement : split) execute(c, script.substring(statement.start(), statement.end()));
      assertEquals(
          List.of("ok", 2L),
          assertInstanceOf(Result.Rows.class, run(c, "SELECT * FROM t")).rows().getFirst());
    }
    String sql = "select [a;:n], `b;:x`, ':y', X'01', :p, @q, $r, ?4 --:z";
    assertEquals(List.of("p", "@q", "$r", "?4"), Parameters.names(sql, SQLITE));
    assertEquals(Parameters.names(sql, SQLITE), Parameters.names(Layout.of(sql, SQLITE), SQLITE));
    assertTrue(EveryRow.of("UPDATE t SET [where]=42", SQLITE).isPresent());
    try (var c = open(p)) {
      var select = Layout.of("SELECT [where;], `by;name`, X'01', 0xFE FROM t", SQLITE);
      assertEquals(
          List.of("ok", 2L, new Binary(new byte[] {1}, 1), 254L),
          assertInstanceOf(Result.Rows.class, run(c, select)).rows().getFirst());
    }
  }
}
