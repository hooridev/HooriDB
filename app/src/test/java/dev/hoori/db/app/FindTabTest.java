package dev.hoori.db.app;

import static dev.hoori.db.app.CatalogRig.LEGACY;
import static dev.hoori.db.app.CatalogRig.MYSQL;
import static dev.hoori.db.app.CatalogRig.PG;
import static dev.hoori.db.app.CatalogRig.SETTLE;
import static dev.hoori.db.app.CatalogRig.SHOP;
import static dev.hoori.db.app.CatalogRig.START;
import static dev.hoori.db.app.CatalogRig.menu;
import static dev.hoori.db.app.CatalogRig.open;
import static dev.hoori.db.app.FakeSecrets.PASSWORD;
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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Find: a search of a schema's or database's objects and data, on a session of its own. */
class FindTabTest {

  private static final String SEARCH_FIELD = "role=textbox label=\"Search names and definitions\"";
  static final String TAB = "shop-prod: Find in shop.public";
  static final Schema PUBLIC = new Schema(new Database("shop", false), "public", false);

  @TempDir
  Path dir;

  @AutoClose
  private CatalogRig c;

  @BeforeEach
  void setUp() throws Exception {
    c = new CatalogRig(dir);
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

  /** The app with shop-prod connected and Find open from the menu of its schema public. */
  App<State> find() throws Exception {
    var app = c.app(SHOP);
    c.ready(app, SHOP);
    c.run(app, START + open("shop-prod") + SETTLE + open("shop") + SETTLE);
    c.run(app, menu("public", "Find…") + SETTLE);
    return app;
  }

  /** The object list or data grid, from its start. */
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
    var tree = c.view(app, search("cust"));
    assertTrue(tree.contains("label=\"" + TAB + "\""), tree);
    // The table and two columns by name, the view by its definition.
    assertTrue(tree.contains("\"4 objects\""), tree);
    var found = results(tree);
    assertTrue(line(found, "#object-0 ").contains("customers"), found);
    assertTrue(found.contains("Table   ·   public"), found);
    assertTrue(line(found, "#object-1 ").contains("customer_id"), found);
    assertTrue(found.contains("Column   ·   public.orders"), found);
    assertTrue(line(found, "#object-3 ").contains("order_totals"), found);
    assertTrue(found.contains("View   ·   public"), found);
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
  void filteringAndOpeningUseTheResultInTheInspector() throws Exception {
    var app = find();
    var tree = c.view(app, search("cust") + "press #definitions\nframe\nadvance 1\nframe\n");
    assertTrue(tree.contains("\"1 of 1\""), tree);
    assertTrue(line(tree, "label=\"Definition preview\"").contains("readonly"), tree);
    c.run(app, "press #copy-definition\nframe\n");
    var sql = " SELECT customer_id, sum(total) AS total FROM orders GROUP BY customer_id";
    assertEquals(sql, app.clipboard().read());
    c.run(app, "press #object-0\nframe\nkey Enter\nframe\n" + SETTLE);
    assertEquals(sql, app.state().consoles(null).getFirst().text);
  }

  @Test
  void navigatingFilteringAndCopyingKeepTheCurrentObject() throws Exception {
    var app = find();
    var names = c.view(
        app,
        search("cust") + "press #names\nframe\npress #object-0\nframe\nkey ArrowDown\nframe\n");
    assertTrue(names.contains("\"2 of 3\""), names);
    assertTrue(line(names, "#object-1 ").contains("selected"), names);
    assertTrue(names.contains("\"Location\""), names);
    c.run(app, "key ArrowDown shift\nframe\nkey C control\nframe\n");
    assertEquals(
        "customer_id\tColumn\torders\tName\ncustomer_id\tColumn\torder_totals\tName",
        app.clipboard().read());
    var all = c.view(app, "press #all\nframe\n");
    assertTrue(all.contains("\"3 of 4\""), all);
    var preview = c.view(
        app, "press label=\"Next result\"\nframe\nadvance 1\nframe\nfocus #definition\nframe\n");
    assertTrue(preview.contains("\"Matched in definition\""), preview);
    assertTrue(
        line(preview, "label=\"Definition preview\"").contains("caret 8 (1:9) anchor 12"), preview);
    var before = c.view(app, "press label=\"Previous result\"\nframe\nadvance 1\nframe\n");
    assertTrue(before.contains("\"3 of 4\""), before);
    assertFalse(before.contains("label=\"Definition preview\""), before);
  }

  @Test
  void aNarrowerTabKeepsTheMatchedLineInView() throws Exception {
    var app = find();
    String sql = "SELECT\n" + "    'a',\n".repeat(90) + "    'customer';";
    c.servers.defined(
        PG, new FakeServers.Defined(Found.Kind.FUNCTION, PUBLIC, null, "last_result", sql));
    var tree = c.view(
        app,
        search("cust")
            + "press #object-0\nframe\nkey End\nframe\nadvance 1\nframe\nsize 640 400\nframe\n");
    assertTrue(line(tree, "#object-3 ").contains("selected"), tree);
    assertTrue(line(tree, "label=\"Definition preview\"").contains("-92/92"), tree);
    c.run(app, "advance 1\nframe\npress #copy-definition\nframe\n");
    assertEquals(sql, app.clipboard().read());
  }

  @Test
  void aNewSearchResetsTheFilterEvenWhenTheNameHasADefinition() throws Exception {
    var app = find();
    var tree = c.view(
        app,
        search("cust") + "press #definitions\nframe\npress #find-text\nkey A control\n"
            + "type \"total_of\"\nkey Enter\nframe\n" + SETTLE);
    assertTrue(line(tree, "#all ").contains("selected"), tree);
    assertTrue(tree.contains("\"Matched in name\""), tree);
    assertTrue(tree.contains("label=\"Definition preview\""), tree);
    assertTrue(line(tree, "#definitions ").contains("disabled"), tree);
    var empty = c.view(
        app, "press #find-text\nkey A control\ntype \"missing\"\nkey Enter\nframe\n" + SETTLE);
    assertTrue(empty.contains("No matches for “missing”"), empty);
    assertFalse(empty.contains("label=\"Definition preview\""), empty);
    var cleared = c.view(app, "press #clear-empty\nframe\n");
    assertTrue(cleared.contains("Find objects by name or definition"), cleared);
    assertFalse(line(cleared, SEARCH_FIELD).contains("missing"), cleared);
  }

  @Test
  void openingATableOrAColumnSelectsItInTheTree() throws Exception {
    var app = find();
    var tableTree = c.view(app, search("cust") + "press #object-0 clicks 2\nframe\n" + SETTLE);
    assertTrue(line(tableTree, "role=treeitem label=\"customers\"").contains("selected"));
    // A column: its table opens, and once its columns are read the column is selected.
    var tree = c.view(app, "press #object-1 clicks 2\nframe\n" + SETTLE);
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
        CatalogRig.PG_OUTLINE.replace(
            "\n    orders\n", "\n    archive\n      *id: integer\n    orders\n"));
    var tree = c.view(app, search("archive") + "press #object-0 clicks 2\nframe\n" + SETTLE);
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
    var tree = c.view(app, search("city") + "press #object-0 clicks 2\nframe\n" + SETTLE);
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
    var tree = c.view(app, search("cust") + "press #object-0 clicks 2\nframe\n" + SETTLE);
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
    var foundTree = c.view(app, search("needle"));
    var found = results(foundTree);
    assertTrue(found.contains("Function   ·   public"), found);
    assertTrue(found.contains("Matched in definition"), found);
    var tree = c.view(app, "press #object-0 clicks 2\nframe\n" + SETTLE);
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
    var ranTree = app.tree().dump();
    assertTrue(ranTree.contains("A definition to read is not run"), ranTree);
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
    var viewTree = app.tree().dump();
    var view = results(viewTree);
    assertTrue(line(view, "#object-0 ").contains("order_totals"), view);
    assertTrue(view.contains("View   ·   public"), view);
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
    var hitsTree = c.view(app, "press role=radio label=\"Data\"\nframe\n" + SETTLE + search("2"));
    var hits = results(hitsTree);
    assertTrue(row(hits, 0).contains("\"name\""), hits);
    // Opened, the hit applies the filter that counted it, as text where the sample held text,
    // not one made anew that would find a number 2 too.
    c.run(app, "press text=\"name\" clicks 2\nframe\n" + SETTLE + "frame\n" + SETTLE);
    var rows = app.tree().dump();
    var filter = line(rows, "role=textbox label=\"Filter\"");
    assertTrue(filter.contains("{ name: { $regex: '2' } }"), rows);
    assertFalse(filter.contains("Long("), filter);
  }

  @Test
  void reopeningADetachedSearchRaisesItsWindowAndOpensDefinitionsBesideIt() throws Exception {
    var app = find();
    c.run(app, """
        press #tab-0 right
        frame
        advance 1
        frame
        press role=menuitem label="Move to new window"
        frame
        advance 1
        frame
        """);
    var s = app.state();
    var group = s.tabs.groupOf(s.finds(null).getFirst());
    assertNotNull(group.window(), "The search is in a window of its own");
    s.raise(s.tabs.main().active());
    c.run(app, menu("public", "Find…") + SETTLE + "snap reopened\n");
    var windows = Files.readString(dir.resolve("out/reopened.windows.txt"));
    assertTrue(windows.startsWith("\"" + TAB + "\" "), windows);
    assertEquals(1, s.finds(null).size());

    c.run(
        app,
        "window \"" + TAB + "\"\n" + search("needle") + "press #object-0 clicks 2\nframe\n"
            + SETTLE);
    var consoles = s.consoles(null);
    assertEquals(1, consoles.size(), consoles.toString());
    assertSame(group, s.tabs.groupOf(consoles.getFirst()));
    assertTrue(group.activeTab() instanceof ConsoleTab, String.valueOf(group.activeTab()));
  }

  @Test
  void dataShowsTheTablesAndTheirSizeThenSearchesEachInTurn() throws Exception {
    var app = find();
    var tables = c.view(app, "press role=radio label=\"Data\"\nframe\n" + SETTLE);
    // The tables are chosen, the view not.
    assertTrue(tables.contains("2 of 3 tables chosen, about 6 rows in 16 kB"), tables);
    // A table's checkbox in the grid chooses it or not.
    assertTrue(
        List.of(line(tables, "label=\"Search customers\"").split(" ")).contains("checked"), tables);
    var oneTree = c.view(app, "press label=\"Search customers\"\nframe\n");
    assertTrue(oneTree.contains("1 of 3 tables chosen"), oneTree);
    c.run(app, "press label=\"Search customers\"\nframe\n");
    var hits = c.view(app, search("name 2"));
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
    var rows = app.tree().dump();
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
    var running =
        c.view(app, "press #find-text\ntype \"42\"\nkey Enter\nframe\nadvance 1\nframe\n");
    assertTrue(running.contains("role=progressbar label=\"Searching customers\""), running);
    assertTrue(running.contains("value=\"0%\""), running);
    // Once the search has its call, which a cancel before it would take off the lane unrun.
    CatalogRig.eventually(() -> c.servers.calls.contains(key));
    c.run(app, "press role=button label=\"Cancel\"\nframe\n");
    gate.countDown();
    var cancelled = c.view(app, SETTLE);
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
    var skipped = c.view(app, search("name 2"));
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
    CatalogRig.eventually(() -> c.servers.calls.contains(key));
    c.run(app, "press role=button label=\"Cancel\"\nframe\n");
    gate.countDown();
    var data = c.view(app, SETTLE + "press role=radio label=\"Data\"\nframe\nadvance 1\nframe\n");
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
    var objectsTree = app.tree().dump();
    assertFalse(line(objectsTree, "label=\"Match case\"").contains("disabled"));
    var data = c.view(app, "press role=radio label=\"Data\"\nframe\n" + SETTLE);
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
    var tree = c.view(app, "press role=menuitem label=\"Find…\"\nframe\n" + SETTLE);
    assertEquals(1, tree.split("role=tab label=\"" + TAB, -1).length - 1, tree);
  }

  /** Selects the connection inventory, connected and of no database: no scope of its own. */
  static final String INVENTORY_ROW = "press role=treeitem level=1 label=\"inventory\"\nframe\n";

  /** The app with shop-prod's schema public and inventory read in the tree. */
  private App<State> both() throws Exception {
    var app = c.app(SHOP, CatalogRig.INVENTORY);
    c.ready(app, SHOP, CatalogRig.INVENTORY);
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
    var tree = c.view(app, "key F control shift\nframe\n" + SETTLE);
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
    var typed = c.view(
        app,
        "press role=treeitem label=\"public\"\nframe\n" + PaletteTest.PALETTE
            + "type \"cust\"\nframe\n");
    var options = PaletteTest.options(typed);
    var entry = "Find “cust” in shop.public";
    // After the tables, under a heading of its own.
    assertEquals(entry, options.getLast(), typed);
    assertTrue(options.indexOf("customers") < options.indexOf(entry), typed);
    assertTrue(typed.contains("role=group label=\"" + FindIn.GROUP + "\""), typed);
    assertTrue(PaletteTest.option(typed, entry).contains("\"shop-prod\""), typed);
    var found =
        c.view(app, "press role=option label=\"" + entry + "\"\n" + PaletteTest.SHOWN + SETTLE);
    assertTrue(found.contains("role=tab label=\"" + TAB + "\""), found);
    assertTrue(line(found, SEARCH_FIELD).contains("\"cust\""), found);
    assertTrue(found.contains("\"4 objects\""), found);
    assertTrue(
        c.servers.calls.contains("objects " + PG + "/shop.public"), c.servers.calls.toString());
    // Again, from the Find tab itself: the same tab searches the new text.
    var again = c.view(
        app,
        PaletteTest.PALETTE + "type \"order_t\"\nframe\n"
            + "press role=option label=\"Find “order_t” in shop.public\"\n" + PaletteTest.SHOWN
            + SETTLE);
    assertEquals(1, again.split("role=tab label=\"" + TAB, -1).length - 1, again);
    assertTrue(line(again, SEARCH_FIELD).contains("\"order_t\""), again);
    assertFalse(again.contains("\"4 objects\""), again);
  }

  @Test
  void thePalettesSearchWaitsWhileItsTabSearches() throws Exception {
    var app = both();
    var gate = c.servers.hold("objects " + PG + "/shop.public");
    var busy = c.view(
        app,
        "press role=treeitem label=\"public\"\nframe\n" + PaletteTest.PALETTE
            + "type \"cust\"\nframe\npress role=option label=\"Find “cust” in shop.public\"\n"
            + PaletteTest.SHOWN + PaletteTest.PALETTE + "type \"order_t\"\nframe\n");
    var entry = "Find “order_t” in shop.public";
    assertTrue(line(busy, "role=option label=\"" + entry + "\"").contains("disabled"), busy);
    assertTrue(PaletteTest.option(busy, entry).contains("\"" + FindIn.BUSY + "\""), busy);
    gate.countDown();
    var idle = c.view(
        app,
        "key Escape\n" + PaletteTest.SHOWN + SETTLE + PaletteTest.PALETTE
            + "type \"order_t\"\nframe\n");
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
