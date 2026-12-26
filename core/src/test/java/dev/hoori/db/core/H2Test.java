package dev.hoori.db.core;

import static dev.hoori.db.core.connection.Provider.H2;
import static org.junit.jupiter.api.Assertions.*;

import dev.hoori.db.core.catalog.Catalog;
import dev.hoori.db.core.catalog.Column;
import dev.hoori.db.core.catalog.Database;
import dev.hoori.db.core.catalog.Schema;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.connect.ConnectionException;
import dev.hoori.db.core.connect.Connector;
import dev.hoori.db.core.connection.ConnectionProfile;
import dev.hoori.db.core.connection.ServerVersion;
import dev.hoori.db.core.data.Binary;
import dev.hoori.db.core.data.Changes;
import dev.hoori.db.core.data.Export;
import dev.hoori.db.core.data.Rows;
import dev.hoori.db.core.execution.Execution;
import dev.hoori.db.core.execution.Failure;
import dev.hoori.db.core.execution.Plan;
import dev.hoori.db.core.execution.Result;
import dev.hoori.db.core.execution.Status;
import dev.hoori.db.core.execution.Transaction;
import dev.hoori.db.core.find.Finder;
import dev.hoori.db.core.find.Search;
import dev.hoori.db.core.sql.Checks;
import dev.hoori.db.core.sql.Context;
import dev.hoori.db.core.sql.Functions;
import dev.hoori.db.core.sql.Layout;
import dev.hoori.db.core.sql.Names;
import dev.hoori.db.core.sql.Parameters;
import dev.hoori.db.core.sql.Secrets;
import dev.hoori.db.core.sql.Statements;
import dev.hoori.db.core.sql.TransactionControl;
import dev.hoori.db.core.types.Types;
import dev.hoori.db.core.types.ValueType;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class H2Test {
  private static final Duration TIMEOUT = Duration.ofSeconds(10);
  private static final ConnectionProfile MEMORY =
      ConnectionProfile.of(H2).withHost("jdbc:h2:mem:shop");
  private static final Database SHOP = new Database("SHOP", false);
  private static final Schema PUBLIC = new Schema(SHOP, "PUBLIC", false);

  private static Connection open(ConnectionProfile profile) throws Exception {
    return Connector.open(profile, "example".toCharArray(), TestServer.driver(H2), TIMEOUT)
        .connection();
  }

  private static Result run(Connection c, String sql) {
    try (var execution = new Execution(c, H2, sql, false)) {
      var portion = execution.next(50);
      assertFalse(portion.more());
      assertEquals(1, portion.results().size(), portion::toString);
      return portion.results().getFirst();
    }
  }

  private static void execute(Connection c, String sql) {
    var result = run(c, sql);
    assertInstanceOf(Result.Count.class, result, result::toString);
  }

  private static List<List<Object>> rows(Connection c, String sql) {
    var result = run(c, sql);
    return assertInstanceOf(Result.Rows.class, result, result::toString).rows();
  }

  @Test
  void onlyNamedAddressesWithoutUrlSettingsAreAccepted() throws Exception {
    for (var address : List.of(
        "",
        "mem:",
        "jdbc:h2:mem:",
        "mem:demo;USER=another",
        "file:relative",
        "tcp://localhost:65536/shop",
        "ssl://user@localhost/shop",
        "jdbc:other:mem:data")) {
      assertThrows(
          ConnectionProfile.UnfitException.class,
          () -> H2.parameters(MEMORY.withHost(address)),
          address);
    }
    assertFalse(MEMORY.withReadOnly(true).problems().isEmpty());
    var remote = MEMORY.withHost("ssl://[::1]:9092/~/shop");
    assertEquals("jdbc:h2:ssl://[::1]:9092/~/shop", H2.parameters(remote).url());
    assertFalse(remote.withReadOnly(true).problems().isEmpty());
    assertEquals(H2.parameters(MEMORY), H2.parameters(MEMORY.withDatabase("SHOP")));
  }

  @Test
  void fileSelectionLoginAndReadOnlyAreEnforced(@TempDir Path folder) throws Exception {
    var base = folder.resolve("sample store");
    var file = Path.of(base + ".mv.db");
    var saved = MEMORY.withHost(file.toString()).withUser("owner");
    assertThrows(ConnectionException.class, () -> open(saved));
    assertFalse(Files.exists(file));
    try (var c = open(saved.withHost(base.toString()))) {
      execute(c, "CREATE TABLE items(id INT PRIMARY KEY)");
      execute(c, "INSERT INTO items VALUES (1)");
      assertThrows(ConnectionException.class, () -> open(saved.withReadOnly(true)));
    }
    assertTrue(Files.exists(file));
    var refused = assertThrows(
        ConnectionException.class,
        () -> Connector.test(saved, new char[0], TestServer.driver(H2), TIMEOUT));
    assertEquals(ConnectionException.Failure.LOGIN_REFUSED, refused.failure());
    try (var c = open(saved.withReadOnly(true))) {
      assertTrue(c.isReadOnly());
      assertEquals(List.of(List.of(1L)), rows(c, "SELECT * FROM items"));
      assertInstanceOf(Failure.class, run(c, "DELETE FROM items"));
    }
  }

  @Test
  void anotherSessionCanReachTheSameDatabaseOverTcp() throws Exception {
    var type =
        TestServer.driver(H2).driver().getClass().getClassLoader().loadClass("org.h2.tools.Server");
    var server = type.getMethod("createTcpServer", String[].class)
        .invoke(null, (Object) new String[] {"-tcpPort", "0", "-tcpDaemon"});
    try (var c = open(MEMORY)) {
      execute(c, "CREATE TABLE shared(id INT)");
      type.getMethod("start").invoke(server);
      var port = type.getMethod("getPort").invoke(server);
      try (var other = open(MEMORY.withHost("tcp://localhost:" + port + "/mem:shop"))) {
        execute(other, "INSERT INTO shared VALUES(7)");
        assertEquals(List.of(List.of(7L)), rows(c, "TABLE shared"));
      }
    } finally {
      type.getMethod("stop").invoke(server);
    }
  }

  @Test
  void schemasKeysIndexesViewsAndSearch() throws Exception {
    try (var c = open(MEMORY)) {
      execute(c, "CREATE SCHEMA inventory");
      execute(c, "CREATE TABLE inventory.stock(a INTEGER,b VARCHAR(24),PRIMARY KEY(b,a))");
      execute(
          c,
          "CREATE TABLE sales(id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,x VARCHAR(24),y INTEGER, CONSTRAINT stock_fk FOREIGN KEY(x,y) REFERENCES inventory.stock(b,a) ON DELETE CASCADE)");
      execute(c, "CREATE VIEW listed AS SELECT x FROM sales");
      execute(c, "INSERT INTO inventory.stock VALUES (1,'Stock Item')");
      assertEquals(List.of(SHOP), Catalog.databases(c, H2));
      var inventory = new Schema(SHOP, "INVENTORY", false);
      assertEquals(
          List.of(inventory, PUBLIC, new Schema(SHOP, "INFORMATION_SCHEMA", true)),
          Catalog.schemas(c, H2, SHOP));
      var stock = new Table(inventory, "STOCK", Table.Kind.TABLE);
      var sales = new Table(PUBLIC, "SALES", Table.Kind.TABLE);
      var view = new Table(PUBLIC, "LISTED", Table.Kind.VIEW);
      assertEquals(List.of(view, sales), Catalog.tables(c, H2, PUBLIC));
      assertEquals(List.of(stock, view, sales), Catalog.allTables(c, H2, SHOP));
      var fields = Catalog.columns(c, H2, stock);
      assertEquals(2, fields.getFirst().keyPosition());
      assertEquals("CHARACTER VARYING(24)", fields.getLast().type());
      assertEquals(fields, Catalog.columns(c, H2, inventory, List.of(stock)).get("STOCK"));
      assertEquals(
          List.of("B", "A"),
          Catalog.indexes(c, H2, inventory, List.of(stock))
              .get("STOCK")
              .getFirst()
              .columns());
      var fk = Catalog.foreignKeys(c, H2, stock).getFirst();
      assertEquals(List.of("X", "Y"), fk.columns());
      assertEquals(List.of("B", "A"), fk.referencedColumns());
      assertEquals(
          List.of(fk), Catalog.outgoingKeys(c, H2, PUBLIC, List.of(sales)).get("SALES"));
      assertEquals(2, Types.read(c, H2, PUBLIC, Optional.empty()).size());
      assertEquals(ValueType.Basic.BIG_INTEGER, H2.dialect().types().type("BIGINT"));
      var objects = Finder.objects(c, H2, SHOP, new Search("sales", Search.Match.CONTAINS, false));
      assertTrue(objects.stream().anyMatch(f -> f.name().equals("LISTED") && f.inDefinition()));
      var item = Finder.candidates(c, H2, inventory).getFirst();
      var search = new Search("stock", Search.Match.CONTAINS, false);
      assertEquals(
          1, Finder.search(c, H2, item, search, false).columns().getFirst().rows());
    }
  }

  @Test
  void columnReadsMatchPrimaryKeysBySchemaTableAndColumn() throws Exception {
    try (var c = open(MEMORY)) {
      execute(c, "CREATE SCHEMA inventory");
      execute(c, """
          CREATE TABLE inventory."Stock item"("Item id" INT CONSTRAINT item_key PRIMARY KEY)
          """);
      execute(c, """
          CREATE TABLE "Stock item"("Item id" INT, code VARCHAR(12), PRIMARY KEY(code,"Item id"))
          """);
      execute(c, """
          CREATE TABLE notes("Item id" INT CONSTRAINT item_key UNIQUE, label VARCHAR(24) DEFAULT 'new')
          """);
      var stock = new Table(PUBLIC, "Stock item", Table.Kind.TABLE);
      var notes = new Table(PUBLIC, "NOTES", Table.Kind.TABLE);
      var tables = List.of(stock, notes);
      var expected = Map.of(
          stock.name(),
          List.of(
              new Column(stock, "Item id", "INTEGER", false, 2),
              new Column(stock, "CODE", "CHARACTER VARYING(12)", false, 1)),
          notes.name(),
          List.of(
              new Column(notes, "Item id", "INTEGER", true, 0),
              new Column(notes, "LABEL", "CHARACTER VARYING(24)", true, 0, "'new'")));
      assertEquals(expected, Catalog.columns(c, H2, PUBLIC, tables));
      for (var table : tables) {
        assertEquals(expected.get(table.name()), Catalog.columns(c, H2, table));
      }
    }
  }

  @Test
  void gridReadsAndWritesTypedValues() throws Exception {
    try (var c = open(MEMORY)) {
      execute(
          c,
          "CREATE TABLE items(id INTEGER GENERATED ALWAYS AS IDENTITY PRIMARY KEY,label VARCHAR(60) DEFAULT 'new', price NUMERIC(8,2), available BOOLEAN, day_added DATE, data VARBINARY, doc JSON)");
      execute(
          c,
          "INSERT INTO items(label,price,available,day_added,data,doc) VALUES('box',2.50,TRUE,DATE '2025-01-02',X'00FF',JSON '{\"id\":1}')");
      var table = Catalog.tables(c, H2, PUBLIC).getFirst();
      var columns = Catalog.columns(c, H2, table);
      var row = Rows.read(c, H2, table, columns, 0, 10).rows().getFirst();
      assertEquals(
          List.of(
              1L,
              "box",
              new BigDecimal("2.50"),
              true,
              LocalDate.of(2025, 1, 2),
              new Binary(new byte[] {0, -1}, 2),
              "{\"id\":1}"),
          row);
      var changes = Changes.of(table, columns)
          .orElseThrow()
          .edit(row, 1, "it's blue")
          .edit(row, 6, "[2,3]")
          .insert(Map.of());
      assertInstanceOf(Changes.Outcome.Committed.class, changes.write(c, H2));
      assertEquals(2, Rows.count(c, H2, table));
      assertEquals(
          List.of(List.of("it's blue", "[2,3]")),
          rows(c, "SELECT label,doc FROM items WHERE id=1"));
      assertEquals(
          "new", Rows.read(c, H2, table, columns, 1, 2).rows().getFirst().get(1));
    }
  }

  @Test
  void copiedInsertsPreserveJsonAndOrdinaryTextInTablesAndQueryResults() throws Exception {
    try (var c = open(MEMORY)) {
      execute(c, "CREATE TABLE items(id INT PRIMARY KEY, doc JSON, label VARCHAR)");
      execute(c, """
          INSERT INTO items VALUES
            (1, JSON '{"name":"O''Brien"}', '{"id":1}'),
            (2, JSON '[1,2]', 'plain'),
            (3, JSON '"text"', NULL),
            (4, JSON 'null', 'null'),
            (5, NULL, 'none')
          """);
      var table = Catalog.tables(c, H2, PUBLIC).getFirst();
      var page = Rows.read(c, H2, table, Catalog.columns(c, H2, table), 0, 10);
      var query = assertInstanceOf(Result.Rows.class, run(c, "SELECT * FROM items ORDER BY id"));
      var fromTable =
          Export.sqlInsertsForFields("items", H2, page.fields(), page.rows(), Object::toString);
      var fromQuery =
          Export.sqlInsertsForFields("items", H2, query.fields(), query.rows(), Object::toString);
      assertEquals(fromTable, fromQuery);
      execute(c, "DELETE FROM items");
      for (var insert : fromTable.lines().toList()) execute(c, insert);
      assertEquals(query.rows(), rows(c, "SELECT * FROM items ORDER BY id"));
    }
  }

  @Test
  void transactionsAndPlans() throws Exception {
    try (var c = open(MEMORY)) {
      execute(c, "CREATE TABLE items(id INTEGER PRIMARY KEY)");
      execute(c, "BEGIN");
      assertEquals(new Status(Transaction.OPEN, false), Status.of(c, H2));
      execute(c, "INSERT INTO items VALUES (1)");
      execute(c, "ROLLBACK");
      assertEquals(new Status(Transaction.NONE, true), Status.of(c, H2));
      assertTrue(rows(c, "TABLE items").isEmpty());
      execute(c, "INSERT INTO items VALUES (1)");
      assertEquals(
          Failure.Kind.CONSTRAINT,
          assertInstanceOf(Failure.class, run(c, "INSERT INTO items VALUES (1)"))
              .kind());
      assertTrue(Plan.text(c, H2, ServerVersion.UNKNOWN, "SHOP", "SELECT * FROM items", false)
          .contains("ITEMS"));
      assertTrue(Plan.analyze(c, H2, "SHOP", "DELETE FROM items", false).contains("ITEMS"));
      assertEquals(List.of(List.of(1L)), rows(c, "TABLE items"));
      assertTrue(TransactionControl.in("SET AUTOCOMMIT OFF", H2));
      assertTrue(TransactionControl.commits("ALTER TABLE items ADD COLUMN x INT", H2));
    }
  }

  @Test
  void syntaxErrorMarksTheFailingTokenInTheOriginalStatement() throws Exception {
    try (var c = open(MEMORY)) {
      var sql = "SELECT\n '😀\\b', \"a\" + FROM t";
      var failure = assertInstanceOf(Failure.class, run(c, sql));
      assertEquals(Failure.Kind.INVALID, failure.kind());
      var place = failure.place(sql, H2).orElseThrow();
      assertEquals("FROM", sql.substring(place.start(), place.end()));
      assertEquals(
          0, assertInstanceOf(Failure.class, run(c, "SELECT '[*]' + FROM t")).position());
    }
  }

  @Test
  void positionalParametersReuseNumbersAndLeaveSessionVariablesAlone() throws Exception {
    var sql = "SELECT ?1, $2, $1, :id::INTEGER, @var, $$?3$$, 'a$4' // ?5";
    assertEquals(List.of("?1", "?2", "id"), Parameters.names(sql, H2));
    assertEquals(List.of("?1", "?2"), Parameters.names("SELECT ?, ?", H2));
    assertTrue(Parameters.names("SELECT item$2 FROM items", H2).isEmpty());
    var formatted = Layout.of(sql, H2);
    assertEquals(Parameters.names(sql, H2), Parameters.names(formatted, H2));
    try (var c = open(MEMORY)) {
      execute(c, "SET @var = 42");
      var bound = Parameters.bind(formatted, H2, Map.of("?1", "3", "?2", "4", "id", "5"));
      assertEquals(List.of(List.of(3L, 4L, 3L, 5L, 42L, "?3", "a$4")), rows(c, bound));
    }
  }

  @Test
  void completionChecksAndFormattingUseH2LexicalRules() throws Exception {
    var sql = """
        CREATE ALIAS demo AS $$ String f() { return ";:ignored"; } $$;
        // :hidden ;
        SELECT :id::INTEGER, $$a;b$$, ARRAY[1, 2][1] /* outer /* :more */ ; */;
        """;
    assertEquals(2, Statements.split(sql, H2).size());
    assertEquals(List.of("id"), Parameters.names(sql, H2));
    var formatted = Layout.of(sql, H2);
    assertEquals(2, Statements.split(formatted, H2).size());
    assertEquals(List.of("id"), Parameters.names(formatted, H2));
    assertEquals("ITEMS", Names.quoted("ITEMS", H2));
    assertEquals("\"Mixed\"", Names.quoted("Mixed", H2));
    assertEquals("\"VALUE\"", Names.quoted("VALUE", H2));
    assertEquals("ITEMS", Context.tables("SELECT * FROM items", H2).getFirst().name());
    assertEquals("ITEMS", Context.tables("SELECT * FROM `items`", H2).getFirst().name());
    assertEquals(
        "items", Context.tables("SELECT * FROM \"items\"", H2).getFirst().name());
    assertTrue(Checks.check("SELECT t.id FROM items t", H2, _ -> List.of("ID")).isEmpty());
    assertTrue(Functions.of(H2).stream().anyMatch(f -> f.name().equals("random_uuid")));
    assertEquals(
        "ALTER USER owner SET PASSWORD '***'",
        Secrets.masked("ALTER USER owner SET PASSWORD 'example'", H2));
    try (var c = open(MEMORY)) {
      var query = formatted.substring(Statements.split(formatted, H2).getLast().start());
      assertEquals(
          List.of(List.of(4L, "a;b", 1L)), rows(c, Parameters.bind(query, H2, Map.of("id", "4"))));
    }
  }
}
