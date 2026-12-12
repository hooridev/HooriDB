package dev.hoori.db.app;

import static dev.hoori.db.app.CatalogTreeTest.LEGACY;
import static dev.hoori.db.app.CatalogTreeTest.MYSQL;
import static dev.hoori.db.app.CatalogTreeTest.PG;
import static dev.hoori.db.app.CatalogTreeTest.SETTLE;
import static dev.hoori.db.app.CatalogTreeTest.SHOP;
import static dev.hoori.db.app.CatalogTreeTest.START;
import static dev.hoori.db.app.CatalogTreeTest.menu;
import static dev.hoori.db.app.CatalogTreeTest.open;
import static dev.hoori.db.app.ConnectionsTest.PASSWORD;
import static dev.hoori.db.app.MonitorTabTest.line;
import static dev.hoori.db.app.MonitorTabTest.row;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rethinkj.ui.App;
import dev.hoori.db.core.catalog.Database;
import dev.hoori.db.core.catalog.Schema;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.connect.ConnectionException;
import dev.hoori.db.core.connection.ConsoleStore;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.connection.Workspace;
import dev.hoori.db.core.execution.Failure;
import dev.hoori.db.core.find.Found;
import dev.hoori.db.core.query.QueryException;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Find: a search of a schema's or database's objects and data, on a session of its own. */
class FindTabTest {

  static final String TAB = "shop-prod: Find in shop.public";
  static final Schema PUBLIC = new Schema(new Database("shop", false), "public", false);

  @TempDir
  Path dir;

  final CatalogTreeTest c = new CatalogTreeTest();

  @BeforeEach
  void setUp() throws Exception {
    c.dir = dir;
    c.setUp();
    c.servers.defined(
        PG,
        new FakeServers.Defined(
            Found.Kind.FUNCTION,
            PUBLIC,
            null,
            "total_of",
            "CREATE FUNCTION public.total_of()\n RETURNS numeric\nAS $$ SELECT 1 /* a needle */ $$"),
        new FakeServers.Defined(
            Found.Kind.VIEW,
            PUBLIC,
            new Table(PUBLIC, "order_totals", Table.Kind.VIEW),
            "order_totals",
            " SELECT customer_id, sum(total) AS total FROM orders GROUP BY customer_id"));
  }

  @AfterEach
  void tearDown() throws Exception {
    c.tearDown();
  }

  /** The app with shop-prod connected and Find open from the menu of its schema public. */
  App<State> find() throws Exception {
    var app = c.app(SHOP);
    c.ready(app, SHOP);
    c.run(app, START + open("shop-prod") + SETTLE + open("shop") + SETTLE);
    c.run(app, menu("public", "Find…") + SETTLE);
    return app;
  }

  /** The lines of the results' grid, from its start. */
  static String results(String tree) {
    int at = tree.indexOf("label=\"Results\"");
    if (at < 0) {
      throw new AssertionError("No results in\n" + tree);
    }
    return tree.substring(at);
  }

  /** Types the text into the search's field and presses Enter. */
  static String search(String text) {
    return "press #find-text\ntype \"" + text + "\"\nkey Enter\nframe\n" + SETTLE;
  }

  @Test
  void aSchemasMenuOpensFindWhichFindsObjectsByNameOnASessionOfItsOwn() throws Exception {
    var app = find();
    c.run(app, search("cust") + "snap found\n");
    var tree = c.tree("found");
    assertTrue(tree.contains("label=\"" + TAB + "\""), tree);
    // The table and two columns by name, the view by its definition.
    assertTrue(tree.contains("\"4 objects\""), tree);
    var found = results(tree);
    assertTrue(row(found, 0).contains("\"customers\""), row(found, 0));
    assertTrue(row(found, 0).contains("\"Table\""), row(found, 0));
    assertTrue(row(found, 1).contains("\"customer_id\""), row(found, 1));
    assertTrue(row(found, 1).contains("\"orders\""), row(found, 1));
    assertTrue(row(found, 3).contains("\"order_totals\""), row(found, 3));
    assertTrue(row(found, 3).contains("Definition: SELECT customer_id"), row(found, 3));
    // Read anew on the second link, the search's own, not from what the tree read, which is
    // read-only, as the tree's is, so that a view whose function writes changes nothing.
    assertTrue(
        c.servers.linked.contains("2 objects " + PG + "/shop.public"), c.servers.linked.toString());
    assertTrue(c.servers.readOnly(2));
    assertFalse(c.servers.calls.contains("columns " + PG + "/shop.public.customers"));
    // It went to the statement log as a search.
    assertTrue(
        app.state().statements.entries().stream()
            .anyMatch(e -> e.sent().text().equals("objects " + PG + "/shop.public")),
        app.state().statements.entries().toString());
  }

  @Test
  void openingATableOrAColumnSelectsItInTheTree() throws Exception {
    var app = find();
    c.run(app, search("cust") + "press #cell-0-0 clicks 2\nframe\n" + SETTLE + "snap table\n");
    assertTrue(line(c.tree("table"), "role=treeitem label=\"customers\"").contains("selected"));
    // A column: its table opens, and once its columns are read the column is selected.
    c.run(app, "press #cell-1-0 clicks 2\nframe\n" + SETTLE + "snap column\n");
    var tree = c.tree("column");
    assertTrue(line(tree, "role=treeitem label=\"orders\"").contains("expanded"), tree);
    assertTrue(line(tree, "role=treeitem label=\"customer_id\"").contains("selected"), tree);
  }

  @Test
  void aTableMadeSinceItsSchemaWasReadIsReadAnewAndSelected() throws Exception {
    var app = find();
    c.run(app, open("public") + SETTLE);
    c.servers.serve(
        PG,
        Provider.POSTGRESQL,
        "16.4",
        CatalogTreeTest.PG_OUTLINE.replace(
            "\n    orders\n", "\n    archive\n      *id: integer\n    orders\n"));
    c.run(app, search("archive") + "press #cell-0-0 clicks 2\nframe\n" + SETTLE + "snap made\n");
    var tree = c.tree("made");
    assertTrue(line(tree, "role=treeitem label=\"archive\"").contains("selected"), tree);
  }

  @Test
  void aFieldOfADocumentSelectsTheFieldOfTheCollectionItIsIn() throws Exception {
    c.servers.serve(DocumentConsoleTest.MONGO, Provider.MONGODB, "8.0.4", """
        hoori
          customers
            _id: objectId
            name: string
            address: object
        """);
    var hoori = new Database("hoori", false);
    c.servers.defined(
        DocumentConsoleTest.MONGO,
        new FakeServers.Defined(
            Found.Kind.COLUMN,
            hoori,
            new Table(hoori, "customers", Table.Kind.TABLE),
            "address.city",
            null));
    var docs = DocumentConsoleTest.DOCS;
    var app = c.app(docs);
    c.ready(app, docs);
    c.run(app, START + open(docs.name()) + SETTLE + menu("hoori", "Find…") + SETTLE);
    c.run(app, search("city") + "press #cell-0-0 clicks 2\nframe\n" + SETTLE + "snap field\n");
    var tree = c.tree("field");
    assertTrue(line(tree, "role=treeitem label=\"customers\"").contains("expanded"), tree);
    assertTrue(line(tree, "role=treeitem label=\"address\"").contains("selected"), tree);
  }

  @Test
  void aTableInAClosedFolderOpensItsFolder() throws Exception {
    var team = new Workspace.Folder(UUID.randomUUID(), "team", true, List.of(SHOP));
    var app = c.app(new Workspace(List.of(team)));
    c.ready(app, SHOP);
    c.run(app, START + open("shop-prod") + SETTLE + open("shop") + SETTLE);
    c.run(app, menu("public", "Find…") + SETTLE);
    app.state().openFolder(team.id(), false);
    c.run(app, search("cust") + "press #cell-0-0 clicks 2\nframe\n" + SETTLE + "snap table\n");
    var tree = c.tree("table");
    assertTrue(line(tree, "role=treeitem label=\"team\"").contains("expanded"), tree);
    assertTrue(line(tree, "role=treeitem label=\"customers\"").contains("selected"), tree);
  }

  @Test
  void aSessionWhoseCloseFailsSaysSoInTheNotices() throws Exception {
    var app = find();
    c.run(app, search("cust"));
    c.servers.failsAtClose(
        PG, FakeServers.serverError(Failure.Kind.CONNECTION_LOST, "no answer to the close"));
    c.run(app, "key W control\nframe\nadvance 1\nframe\n" + SETTLE);
    var said = app.state().notices.stream()
        .filter(n -> n.what().startsWith("Closing the search's session failed: "))
        .toList();
    assertEquals(1, said.size(), app.state().notices.toString());
    assertEquals("shop-prod", said.getFirst().connection());
    assertTrue(said.getFirst().failure());
    assertTrue(
        said.getFirst().what().contains("no answer to the close"),
        said.getFirst().what());
  }

  @Test
  void anEndpointChangedClosesItsSearches() throws Exception {
    var app = find();
    app.state().put(SHOP.withHost(PG + "-replica"));
    c.run(app, "frame\n" + SETTLE);
    assertEquals(List.of(), app.state().finds(SHOP.id()));
  }

  @Test
  void aDefinitionOpensReadOnlyInAConsoleAtTheMatch() throws Exception {
    var app = find();
    c.run(app, search("needle") + "snap found\n");
    var found = results(c.tree("found"));
    assertTrue(row(found, 0).contains("\"Function\""), found);
    assertTrue(row(found, 0).contains("Definition: …"), row(found, 0));
    c.run(app, "press #cell-0-0 clicks 2\nframe\n" + SETTLE + "snap console\n");
    var tree = c.tree("console");
    assertTrue(tree.contains("label=\"shop-prod: shop\""), tree);
    var editor = line(tree, "role=textbox label=\"SQL\"");
    assertTrue(editor.contains("readonly"), editor);
    // The match selected.
    assertTrue(editor.endsWith("caret 71 (3:21) anchor 77"), editor);
    // It cannot run, not by its button nor by Control+Enter or Control+Shift+Enter.
    assertTrue(line(tree, "role=button label=\"Run\"").contains("disabled"), tree);
    assertTrue(line(tree, "role=button label=\"Run all\"").contains("disabled"), tree);
    assertTrue(line(tree, "role=button label=\"Explain\"").contains("disabled"), tree);
    c.run(app, "key Enter control\nframe\nkey Enter control shift\nframe\n" + SETTLE);
    c.run(app, "snap ran\n");
    assertTrue(c.tree("ran").contains("A definition to read is not run"), c.tree("ran"));
    assertFalse(
        c.servers.calls.stream().anyMatch(x -> x.startsWith("run ")), c.servers.calls.toString());
    // Nor is it kept for the next start.
    var s = app.state();
    s.keeping.persist(s.keeping.consolesKept);
    c.run(app, SETTLE);
    assertEquals(List.of(), new ConsoleStore(dir.resolve("config")).load());
    // Open in console, which reuses a console of the database, does not take the definition's.
    s.openInConsole(SHOP.id(), s.tabs.main().active(), "shop", "SELECT 1");
    var consoles = s.consoles(null);
    assertEquals(2, consoles.size(), consoles.toString());
    assertTrue(consoles.getFirst().text.startsWith("CREATE FUNCTION"), consoles.getFirst().text);
    assertEquals("SELECT 1", consoles.getLast().text);
    // The view's text is found too, where its name does not match.
    c.run(app, "press role=tab label=\"" + TAB + "\"\nframe\nadvance 1\nframe\n");
    c.run(app, "press #find-text\nkey A control\ntype \"sum(\"\nkey Enter\nframe\n" + SETTLE);
    c.run(app, "snap view\n");
    var view = results(c.tree("view"));
    assertTrue(row(view, 0).contains("\"order_totals\""), view);
    assertTrue(row(view, 0).contains("\"View\""), view);
  }

  @Test
  void aCollectionsHitOpensWithTheFilterThatCountedIt() throws Exception {
    c.servers.serve(DocumentConsoleTest.MONGO, Provider.MONGODB, "8.0.4", """
        hoori
          customers
            _id: objectId
            name: text
        """);
    var docs = DocumentConsoleTest.DOCS;
    var app = c.app(docs);
    c.ready(app, docs);
    c.run(app, START + open(docs.name()) + SETTLE + menu("hoori", "Find…") + SETTLE);
    c.run(app, "press role=radio label=\"Data\"\nframe\n" + SETTLE + search("2") + "snap hits\n");
    var hits = results(c.tree("hits"));
    assertTrue(row(hits, 0).contains("\"name\""), hits);
    // Opened, the hit applies the filter that counted it, as text where the sample held text,
    // not one made anew that would find a number 2 too.
    c.run(app, "press text=\"name\" clicks 2\nframe\n" + SETTLE + "frame\n" + SETTLE);
    c.run(app, "snap rows\n");
    var rows = c.tree("rows");
    var filter = line(rows, "role=textbox label=\"Filter\"");
    assertTrue(filter.contains("{ name: { $regex: '2' } }"), rows);
    assertFalse(filter.contains("Long("), filter);
  }

  @Test
  void aDefinitionFoundInAWindowOfItsOwnOpensBesideTheSearch() throws Exception {
    var app = find();
    c.run(
        app,
        "press #tab-0 right\nframe\nadvance 1\nframe\n"
            + "press role=menuitem label=\"Move to new window\"\nframe\nadvance 1\nframe\n"
            + "window \"" + TAB + "\"\n" + search("needle") + "press #cell-0-0 clicks 2\nframe\n"
            + SETTLE);
    var s = app.state();
    var group = s.tabs.groupOf(s.finds(null).getFirst());
    assertNotNull(group.window(), "The search is in a window of its own");
    var consoles = s.consoles(null);
    assertEquals(1, consoles.size(), consoles.toString());
    assertSame(group, s.tabs.groupOf(consoles.getFirst()));
    assertTrue(group.activeTab() instanceof ConsoleTab, String.valueOf(group.activeTab()));
  }

  @Test
  void dataShowsTheTablesAndTheirSizeThenSearchesEachInTurn() throws Exception {
    var app = find();
    c.run(app, "press role=radio label=\"Data\"\nframe\n" + SETTLE + "snap tables\n");
    var tables = c.tree("tables");
    // The tables are chosen, the view not.
    assertTrue(tables.contains("2 of 3 tables chosen, about 6 rows in 16 kB"), tables);
    // A table's checkbox in the grid chooses it or not.
    assertTrue(
        List.of(line(tables, "label=\"Search customers\"").split(" ")).contains("checked"), tables);
    c.run(app, "press label=\"Search customers\"\nframe\nsnap one\n");
    assertTrue(c.tree("one").contains("1 of 3 tables chosen"), c.tree("one"));
    c.run(app, "press label=\"Search customers\"\nframe\n");
    c.run(app, search("name 2") + "snap hits\n");
    var hits = c.tree("hits");
    assertTrue(hits.contains("\"1 column with hits, 2 of 2 tables searched\""), hits);
    var results = results(hits);
    assertTrue(row(results, 0).contains("\"customers\""), results);
    assertTrue(row(results, 0).contains("\"name\""), results);
    assertTrue(row(results, 0).contains("\"1\""), results);
    assertTrue(c.servers.linked.contains("2 search " + PG + "/shop.public.customers"));
    assertTrue(c.servers.linked.contains("2 search " + PG + "/shop.public.orders"));
    assertFalse(c.servers.calls.contains("search " + PG + "/shop.public.order_totals"));
    // A search of objects meanwhile leaves the hits with the search that found them.
    c.run(
        app,
        "press role=radio label=\"Objects\"\nframe\nadvance 1\nframe\n"
            + "press #find-text\nkey A control\ntype \"orders\"\nkey Enter\nframe\n" + SETTLE
            + "press role=radio label=\"Data\"\nframe\nadvance 1\nframe\n");
    // Opening a hit, the first row of the results below the tables, opens its table filtered
    // by the condition that counted it, in the tab's own filter.
    var where = "CAST(\"name\" AS pg_catalog.text) COLLATE pg_catalog.\"default\" ILIKE"
        + " '%name 2%' ESCAPE '!'";
    var customers = PG + "/shop.public.customers";
    c.servers.values(customers + " WHERE " + where, List.of(List.of(2L, "name 2", "e")));
    c.run(app, "press text=\"name\" clicks 2\nframe\n" + SETTLE + "frame\n" + SETTLE);
    c.run(app, "snap rows\n");
    var rows = c.tree("rows");
    assertTrue(rows.contains("role=tab label=\"customers\""), rows);
    assertTrue(
        c.servers.calls.contains("read " + customers + " 0-200 WHERE " + where),
        c.servers.calls.toString());
    assertTrue(line(rows, "role=textbox label=\"WHERE\"").contains("name 2"), rows);
    assertFalse(
        c.servers.calls.stream().anyMatch(x -> x.startsWith("run ")), c.servers.calls.toString());
  }

  @Test
  void aSearchInDataShowsItsProgressAndCanBeCancelled() throws Exception {
    var app = find();
    c.run(app, "press role=radio label=\"Data\"\nframe\n" + SETTLE);
    var key = "search " + PG + "/shop.public.customers";
    var gate = c.servers.hold(key);
    c.run(app, "press #find-text\ntype \"42\"\nkey Enter\nframe\nadvance 1\nframe\nsnap running\n");
    var running = c.tree("running");
    assertTrue(running.contains("role=progressbar label=\"Searching customers\""), running);
    assertTrue(running.contains("value=\"0%\""), running);
    // Once the search has its call, which a cancel before it would take off the lane unrun.
    CatalogTreeTest.eventually(() -> c.servers.calls.contains(key));
    c.run(app, "press role=button label=\"Cancel\"\nframe\n");
    gate.countDown();
    c.run(app, SETTLE + "snap cancelled\n");
    var cancelled = c.tree("cancelled");
    assertTrue(c.servers.interrupted.contains(key), c.servers.interrupted.toString());
    assertFalse(c.servers.calls.contains("search " + PG + "/shop.public.orders"));
    assertTrue(cancelled.contains("0 of 2 tables searched, cancelled"), cancelled);
    assertTrue(cancelled.contains("role=button label=\"Find\""), cancelled);
  }

  @Test
  void aTablePassedOverDoesNotShowThePasswordTheServerSaid() throws Exception {
    var app = find();
    c.run(app, "press role=radio label=\"Data\"\nframe\n" + SETTLE);
    c.servers.fail(
        "search " + PG + "/shop.public.customers",
        QueryException.of(QueryException.Failure.ACCESS_DENIED, "denied: " + PASSWORD));
    c.run(app, search("name 2") + "snap skipped\n");
    var skipped = c.tree("skipped");
    assertTrue(skipped.contains("Not searched: " + ConnectionException.WITHHELD), skipped);
    assertFalse(skipped.contains(PASSWORD), skipped);
  }

  @Test
  void aSearchInDataCancelledFromTheObjectsIsCancelledToo() throws Exception {
    var app = find();
    c.run(app, "press role=radio label=\"Data\"\nframe\n" + SETTLE);
    var key = "search " + PG + "/shop.public.customers";
    var gate = c.servers.hold(key);
    c.run(app, "press #find-text\ntype \"42\"\nkey Enter\nframe\nadvance 1\nframe\n");
    c.run(app, "press role=radio label=\"Objects\"\nframe\nadvance 1\nframe\n");
    CatalogTreeTest.eventually(() -> c.servers.calls.contains(key));
    c.run(app, "press role=button label=\"Cancel\"\nframe\n");
    gate.countDown();
    c.run(app, SETTLE + "press role=radio label=\"Data\"\nframe\nadvance 1\nframe\nsnap data\n");
    var data = c.tree("data");
    assertTrue(c.servers.interrupted.contains(key), c.servers.interrupted.toString());
    assertTrue(data.contains("0 of 2 tables searched, cancelled"), data);
  }

  @Test
  void onMySqlCaseCountsInDataToo() throws Exception {
    var app = c.app(LEGACY);
    c.ready(app, LEGACY);
    c.run(app, START + open("legacy") + SETTLE);
    c.run(
        app,
        "press role=treeitem level=2 label=\"legacy\" right\nframe\nadvance 1\nframe\n"
            + "press role=menuitem label=\"Find…\"\nframe\nadvance 1\nframe\n" + SETTLE);
    c.run(app, "snap objects\n");
    assertFalse(line(c.tree("objects"), "label=\"Match case\"").contains("disabled"));
    c.run(app, "press role=radio label=\"Data\"\nframe\n" + SETTLE + "snap data\n");
    var data = c.tree("data");
    assertFalse(line(data, "label=\"Match case\"").contains("disabled"), data);
    assertTrue(
        c.servers.calls.contains("candidates " + MYSQL + "/legacy"), c.servers.calls.toString());
  }

  @Test
  void theFileMenuFindsInTheSchemaOfTheNodeSelected() throws Exception {
    var app = find();
    c.run(app, "key W control\nframe\nadvance 1\nframe\n" + SETTLE);
    c.run(app, "press role=treeitem label=\"public\"\nframe\n");
    c.run(
        app,
        "press #main-menu\nframe\nadvance 1\nframe\npress role=menuitem label=\"File\"\nframe\nadvance 1\nframe\n");
    c.run(app, "press role=menuitem label=\"Find…\"\nframe\n" + SETTLE + "snap again\n");
    var tree = c.tree("again");
    assertEquals(1, tree.split("role=tab label=\"" + TAB, -1).length - 1, tree);
  }

  /** Selects the connection inventory, connected and of no database: no scope of its own. */
  static final String INVENTORY_ROW = "press role=treeitem level=1 label=\"inventory\"\nframe\n";

  /** The app with shop-prod's schema public and inventory read in the tree. */
  private App<State> both() throws Exception {
    var app = c.app(SHOP, CatalogTreeTest.INVENTORY);
    c.ready(app, SHOP, CatalogTreeTest.INVENTORY);
    c.run(
        app,
        START
            + open("shop-prod")
            + SETTLE
            + open("shop")
            + SETTLE
            + open("public")
            + SETTLE
            + open("inventory")
            + SETTLE);
    return app;
  }

  private static State.FindScope scope(App<State> app) {
    var s = app.state();
    return s.findScope(s.tabs.main().active()).orElse(null);
  }

  @Test
  void aConsoleFindsInItsDatabaseWhereTheTreeSelectsNoScope() throws Exception {
    var app = both();
    c.run(app, menu("shop-prod", "New console") + SETTLE + INVENTORY_ROW);
    // The console's database, as the tree read it: on PostgreSQL every schema of it.
    assertEquals(new State.FindScope(SHOP.id(), new Database("shop", false)), scope(app));
    c.run(app, "key F control shift\nframe\n" + SETTLE + "snap find\n");
    var tree = c.tree("find");
    assertTrue(tree.contains("role=tab label=\"shop-prod: Find in shop\""), tree);
    assertFalse(tree.contains("label=\"Command palette\""), tree);
  }

  @Test
  void aConnectionSelectedFindsInTheDatabaseItsProfileNames() throws Exception {
    var app = both();
    var row = "press role=treeitem level=1 label=\"shop-prod\"\nframe\n";
    c.run(app, row);
    assertEquals(new State.FindScope(SHOP.id(), new Database("shop", false)), scope(app));
    // A connection that names none has none, and no tab gives one.
    c.run(app, INVENTORY_ROW);
    assertNull(scope(app));
    // Nor one that is not connected.
    c.run(app, menu("shop-prod", "Disconnect") + SETTLE + row);
    assertNull(scope(app));
  }

  @Test
  void theTabsThatKnowADatabaseFindInIt() throws Exception {
    var app = both();
    var main = app.state().tabs.main();
    c.run(app, menu("shop-prod", "Server tools", "Server monitor") + SETTLE + INVENTORY_ROW);
    assertTrue(main.active().activeTab() instanceof MonitorTab);
    assertEquals(new State.FindScope(SHOP.id(), new Database("shop", false)), scope(app));
    c.run(app, menu("order_totals", "Definition") + SETTLE + INVENTORY_ROW);
    assertTrue(main.active().activeTab() instanceof ViewTab);
    assertEquals(new State.FindScope(SHOP.id(), PUBLIC), scope(app));
    c.run(app, menu("customers", "Data", SyncTab.COMPARE_DATA) + SETTLE + INVENTORY_ROW);
    assertTrue(main.active().activeTab() instanceof SyncTab);
    assertEquals(new State.FindScope(SHOP.id(), PUBLIC), scope(app));
    c.run(app, menu("shop", "Data", "Copy tables…") + SETTLE + INVENTORY_ROW);
    var copy = (TransferTab) main.active().activeTab();
    // The source's database, and the schema it took.
    var schema = new Schema(new Database("shop", false), copy.source.schema, false);
    assertEquals(new State.FindScope(SHOP.id(), schema), scope(app));
    c.run(app, menu("public", "Structure", TypesTabTest.TYPES) + SETTLE + INVENTORY_ROW);
    assertTrue(main.active().activeTab() instanceof TypesTab);
    assertEquals(new State.FindScope(SHOP.id(), PUBLIC), scope(app));
    // A connection that is not connected has none.
    c.run(app, menu("shop-prod", "Disconnect") + SETTLE + INVENTORY_ROW);
    assertTrue(main.active().activeTab() instanceof TypesTab);
    assertNull(scope(app));
  }

  @Test
  void thePalettesTextIsSearchedForInTheScopeAtOnceAndAgainInTheSameTab() throws Exception {
    var app = both();
    c.run(
        app,
        "press role=treeitem label=\"public\"\nframe\n" + PaletteTest.PALETTE
            + "type \"cust\"\nframe\nsnap typed\n");
    var typed = c.tree("typed");
    var options = PaletteTest.options(typed);
    var entry = "Find “cust” in shop.public";
    // After the tables, under a heading of its own.
    assertEquals(entry, options.getLast(), typed);
    assertTrue(options.indexOf("customers") < options.indexOf(entry), typed);
    assertTrue(typed.contains("role=group label=\"" + FindIn.GROUP + "\""), typed);
    assertTrue(PaletteTest.option(typed, entry).contains("\"shop-prod\""), typed);
    c.run(
        app,
        "press role=option label=\"" + entry + "\"\n" + PaletteTest.SHOWN + SETTLE
            + "snap found\n");
    var found = c.tree("found");
    assertTrue(found.contains("role=tab label=\"" + TAB + "\""), found);
    assertTrue(line(found, "role=textbox label=\"Find\"").contains("\"cust\""), found);
    assertTrue(found.contains("\"4 objects\""), found);
    assertTrue(
        c.servers.calls.contains("objects " + PG + "/shop.public"), c.servers.calls.toString());
    // Again, from the Find tab itself: the same tab searches the new text.
    c.run(
        app,
        PaletteTest.PALETTE + "type \"order_t\"\nframe\n"
            + "press role=option label=\"Find “order_t” in shop.public\"\n" + PaletteTest.SHOWN
            + SETTLE + "snap again\n");
    var again = c.tree("again");
    assertEquals(1, again.split("role=tab label=\"" + TAB, -1).length - 1, again);
    assertTrue(line(again, "role=textbox label=\"Find\"").contains("\"order_t\""), again);
    assertFalse(again.contains("\"4 objects\""), again);
  }

  @Test
  void thePalettesSearchWaitsWhileItsTabSearches() throws Exception {
    var app = both();
    var gate = c.servers.hold("objects " + PG + "/shop.public");
    c.run(
        app,
        "press role=treeitem label=\"public\"\nframe\n" + PaletteTest.PALETTE
            + "type \"cust\"\nframe\npress role=option label=\"Find “cust” in shop.public\"\n"
            + PaletteTest.SHOWN + PaletteTest.PALETTE + "type \"order_t\"\nframe\nsnap busy\n");
    var busy = c.tree("busy");
    var entry = "Find “order_t” in shop.public";
    assertTrue(line(busy, "role=option label=\"" + entry + "\"").contains("disabled"), busy);
    assertTrue(PaletteTest.option(busy, entry).contains("\"" + FindIn.BUSY + "\""), busy);
    gate.countDown();
    c.run(
        app,
        "key Escape\n" + PaletteTest.SHOWN + SETTLE + PaletteTest.PALETTE
            + "type \"order_t\"\nframe\nsnap idle\n");
    var idle = c.tree("idle");
    assertFalse(line(idle, "role=option label=\"" + entry + "\"").contains("disabled"), idle);
    assertTrue(PaletteTest.option(idle, entry).contains("\"shop-prod\""), idle);
  }

  @Test
  void afterAPrefixOrWithoutAScopeThePaletteOffersNoSearch() throws Exception {
    var app = both();
    c.run(
        app,
        "press role=treeitem label=\"public\"\nframe\n" + PaletteTest.PALETTE
            + "type \"@cust\"\nframe\nsnap at\n"
            + "key A control\ntype \">cust\"\nframe\nsnap commands\n"
            + "key Escape\n" + PaletteTest.SHOWN + INVENTORY_ROW + PaletteTest.PALETTE
            + "type \"cust\"\nframe\nsnap none\n");
    for (var snap : List.of("at", "commands", "none")) {
      var tree = c.tree(snap);
      assertFalse(
          PaletteTest.options(tree).stream().anyMatch(o -> o.startsWith("Find “")),
          snap + ": " + tree);
    }
    assertTrue(PaletteTest.options(c.tree("none")).contains("customers"), c.tree("none"));
  }
}
