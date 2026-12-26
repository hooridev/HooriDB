package dev.hoori.db.app;

import static dev.hoori.db.app.CatalogRig.INVENTORY;
import static dev.hoori.db.app.CatalogRig.LEGACY;
import static dev.hoori.db.app.CatalogRig.MARIA;
import static dev.hoori.db.app.CatalogRig.PG;
import static dev.hoori.db.app.CatalogRig.SETTLE;
import static dev.hoori.db.app.CatalogRig.SHOP;
import static dev.hoori.db.app.CatalogRig.START;
import static dev.hoori.db.app.CatalogRig.menu;
import static dev.hoori.db.app.CatalogRig.open;
import static dev.hoori.db.app.ConsoleRig.COUNT;
import static dev.hoori.db.app.ConsoleRig.ORDERS;
import static dev.hoori.db.app.ConsoleRig.PAY;
import static dev.hoori.db.app.ConsoleRig.type;
import static dev.hoori.db.app.ConsoleTransactions.MANUAL;
import static dev.hoori.db.app.ConsoleTransactions.OPENED;
import static dev.hoori.db.app.FoldersTest.DELETE_CONTENTS;
import static dev.hoori.db.app.FoldersTest.SHOWN;
import static dev.hoori.db.app.FoldersTest.add;
import static dev.hoori.db.app.FoldersTest.drag;
import static dev.hoori.db.app.FoldersTest.folder;
import static dev.hoori.db.app.FoldersTest.into;
import static dev.hoori.db.app.FoldersTest.moveTo;
import static dev.hoori.db.app.TableRig.tabs;
import static dev.hoori.db.app.TreeText.line;
import static dev.hoori.db.app.TreeText.rows;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rethinkj.ui.kit.Symbol;
import dev.hoori.db.core.connection.Color;
import dev.hoori.db.core.connection.ConnectionProfile;
import dev.hoori.db.core.connection.ConsoleStore;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.connection.StoredConsole;
import dev.hoori.db.core.connection.Workspace;
import dev.hoori.db.core.connection.WorkspaceStore;
import dev.hoori.db.core.execution.Result;
import dev.hoori.db.core.execution.Transaction;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Workspace queries: created, organized, edited with autosave, and run across targets. */
class WorkspaceQueriesTest {

  static final String SAVE_TO_WORKSPACE = "press role=button label=\"Save to workspace\"\n" + SHOWN;

  @TempDir
  Path dir;

  @AutoClose
  private ConsoleRig k;

  CatalogRig c;

  @BeforeEach
  void setUp() throws Exception {
    k = new ConsoleRig(dir);
    c = k.c;
    k.servers.statement(
        "SELECT count(*) FROM items", List.of(FakeServers.made(1, "count: bigint")));
    k.servers.statement("UPDATE items SET stock = 0 WHERE id = 1", List.of(new Result.Count(1)));
  }

  Workspace saved() throws IOException {
    return new WorkspaceStore(dir.resolve("config")).load();
  }

  static Workspace.Query query(String name, String text, Workspace.Language language) {
    return new Workspace.Query(UUID.randomUUID(), name, text, language);
  }

  static String nameQuery(String name) {
    return "press #query-name\nkey A control\nkey Delete\ntype \"" + name + "\"\nframe\n"
        + "key Enter\n" + SHOWN;
  }

  @Test
  void aQueryShowsItsLanguageAndASchemaIsNoFolder() throws Exception {
    var sql = query("Orders", COUNT, Workspace.Language.SQL);
    var shell = query("Carts", "db.carts.find()", Workspace.Language.SHELL);
    var app = c.app(new Workspace(List.of(SHOP, folder("Reports", true, sql, shell))));
    c.ready(app, SHOP);
    var icons = c.view(
        app,
        START + open("shop-prod") + SETTLE + open("shop") + SETTLE
            + "press role=treeitem label=\"Orders\"\nkey Enter\nframe\nframe\n");
    assertTrue(
        TreeText.row(icons, "Orders").contains("label=\"" + Symbol.DOCUMENT_TABLE.label() + "\""),
        icons);
    assertTrue(TreeText.row(icons, "Carts").contains("label=\"MongoDB query\""), icons);
    assertTrue(TreeText.row(icons, "public").contains("label=\"schema\""), icons);
  }

  @Test
  void aQueryIsCreatedOpenedAutosavedRenamedDuplicatedMovedAndDeleted() throws Exception {
    var reports = folder("Reports", true);
    var app = c.app(new Workspace(List.of(SHOP, reports)));
    c.trees(
        app,
        START + "press role=treeitem label=\"Reports\"\nframe\n" + add("New query…")
            + "snap asked\n" + nameQuery("Daily orders") + SETTLE + "snap created\n");
    var asked = c.tree("asked");
    assertTrue(line(asked, "role=dialog").contains("label=\"New query\""), asked);
    assertEquals(List.of("shop-prod", "Reports", "  Daily orders"), rows(c.tree("created")));
    var created = saved().queries().getFirst();
    assertEquals("Daily orders", created.name());
    assertEquals("", created.text());
    assertEquals(Workspace.Language.SQL, created.language());

    // Open by Enter, edit text, autosave after pause; opening again raises the single tab.
    c.trees(
        app,
        "press role=treeitem label=\"Daily orders\"\nkey Enter\nframe\n" + type(COUNT)
            + "advance 1.5\nframe\n" + SETTLE + "snap edited\n"
            + "press role=treeitem label=\"Daily orders\"\nkey Enter\nframe\nsnap again\n");
    assertEquals("Daily orders", tabs(c.tree("edited")));
    assertEquals("Daily orders", tabs(c.tree("again")), "one tab per query");
    assertEquals(COUNT, saved().query(created.id()).text());

    // Rename updates both the tree and the open tab's title.
    var renamedTree =
        c.view(app, menu("Daily orders", "Rename…") + nameQuery("Order count") + SETTLE);
    assertEquals("Order count", tabs(renamedTree));
    assertEquals("Order count", saved().query(created.id()).name());

    // Duplicate goes right after original, Move to moves to top level, Delete closes its tab.
    c.trees(
        app,
        menu("Order count", "Duplicate") + SETTLE + "snap dup\n"
            + moveTo("Order count (copy)", "Top level") + SETTLE + "snap moved\n"
            + menu("Order count", "Delete…") + "snap deleting\n"
            + "press role=button label=\"Delete\"\n" + SHOWN + SETTLE + "snap deleted\n");
    assertEquals(
        List.of("shop-prod", "Reports", "  Order count", "  Order count (copy)"),
        rows(c.tree("dup")));
    assertEquals(
        List.of("shop-prod", "Reports", "  Order count", "Order count (copy)"),
        rows(c.tree("moved")));
    assertTrue(c.tree("deleting").contains("Its open tab closes."), c.tree("deleting"));
    assertEquals("", tabs(c.tree("deleted")));
    assertEquals(List.of("shop-prod", "Reports", "Order count (copy)"), rows(c.tree("deleted")));
    assertEquals(1, saved().queries().size());
  }

  @Test
  void firstRunAsksSilentRerunWithOneConnectedAndChooserReturnsWithTwoConnected() throws Exception {
    var shop = SHOP.withColor(Color.RED);
    var inv = INVENTORY.withColor(Color.GREEN).withReadOnly(true);
    var mongo = ConnectionProfile.of(Provider.MONGODB)
        .withName("docs")
        .withHost("mongo.example")
        .withDatabase("shop");
    var prod = folder("Production", true, shop);
    var staging = folder("Staging", true, inv);
    var q = query("Orders", COUNT, Workspace.Language.SQL);
    var app = c.app(new Workspace(List.of(prod, staging, mongo, q)));
    c.ready(app, shop, inv);
    // Connect only shop first.
    var first = c.view(
        app,
        START + open("shop-prod") + SETTLE
            + "press role=treeitem label=\"Orders\"\nkey Enter\nframe\n" + "key Enter control\n"
            + SHOWN);
    assertTrue(first.contains("role=menu label=\"Run on\""), first);
    // SQL connections only (no MongoDB); connected first, color mark, folder path, read-only badge.
    assertEquals(List.of("shop-prod", "inventory"), items(first), first);
    assertTrue(item(first, "shop-prod").contains("value=\"red\""), first);
    assertTrue(item(first, "shop-prod").contains("\"Production\""), first);
    assertTrue(item(first, "inventory").contains("\"Staging · Read-only · Not connected\""), first);

    // Escape closes the chooser and runs nothing.
    var escapedTree = c.view(app, "key Escape\n" + SHOWN);
    assertFalse(escapedTree.contains("role=menu label=\"Run on\""), escapedTree);
    assertFalse(k.servers.calls.contains("run " + PG + " " + COUNT), k.servers.calls.toString());

    // Open chooser again and press Enter to run on shop-prod (first item).
    var ran1 = c.view(
        app, "press #sql\nframe\nkey Enter control\n" + SHOWN + "key Enter\n" + SHOWN + SETTLE);
    assertFalse(ran1.contains("role=menu label=\"Run on\""), ran1);
    assertTrue(line(ran1, "role=tab label=\"Orders\"").contains("value=\"red\""), ran1);
    assertEquals(
        1,
        k.servers.calls.stream()
            .filter(s -> s.equals("run " + PG + " " + COUNT))
            .count());

    // Second run with only shop-prod connected: runs silently without opening chooser!
    var silentTree = c.view(app, "press #sql\nframe\nkey Enter control\nframe\n" + SETTLE);
    assertFalse(silentTree.contains("role=menu label=\"Run on\""), silentTree);
    assertEquals(
        2,
        k.servers.calls.stream()
            .filter(s -> s.equals("run " + PG + " " + COUNT))
            .count());

    // Connect a second SQL connection: chooser opens again with last target (shop-prod) selected.
    var two =
        c.view(app, open("inventory") + SETTLE + "press #sql\nframe\nkey Enter control\n" + SHOWN);
    assertTrue(two.contains("role=menu label=\"Run on\""), two);
    assertEquals(List.of("shop-prod", "inventory"), items(two), two);
    assertTrue(line(two, "role=menuitem label=\"shop-prod\"").contains("checked"), two);

    // The last target disconnects: it stays first, so Enter does not move the query to inventory.
    var gone = c.view(
        app,
        "key Escape\n" + SHOWN + menu("shop-prod", "Disconnect") + SHOWN + SETTLE
            + "press #sql\nframe\nkey Enter control\n" + SHOWN);
    assertEquals(List.of("shop-prod", "inventory"), items(gone), gone);
    assertTrue(item(gone, "shop-prod").contains("Not connected"), gone);
  }

  @Test
  void aDisconnectedLastTargetPrecedesTheConnectedGroupAndItsDivider() throws Exception {
    var docs = ConnectionProfile.of(Provider.MONGODB).withHost("docs.example");
    var eu = folder("EU", false, INVENTORY.withReadOnly(true), docs);
    var app = c.app(new Workspace(List.of(folder("Test", false, eu), SHOP, LEGACY)));
    c.ready(app, SHOP);
    c.run(app, START + open("shop-prod") + SETTLE);

    var sql = TargetChooser.items(app.state(), Workspace.Language.SQL, LEGACY.id(), _ -> {});
    assertEquals(
        List.of("legacy", "shop-prod", "|", "inventory"),
        sql.stream().map(i -> i.isSeparator() ? "|" : i.label()).toList());
    assertTrue(sql.getFirst().checked());
    assertEquals("Not connected", sql.getFirst().shortcut());
    assertNull(sql.get(1).shortcut());
    assertEquals("Test / EU · Read-only · Not connected", sql.getLast().shortcut());

    var shell = TargetChooser.items(app.state(), Workspace.Language.SHELL, LEGACY.id(), _ -> {});
    assertEquals(1, shell.size());
    assertEquals("docs.example", shell.getFirst().label());
    assertFalse(shell.getFirst().checked());
  }

  @Test
  void aMarkerRunsNothingWhereTheChosenDialectStartsNoStatement() throws Exception {
    var q = query("Notes", "# Report notes;\nSELECT 2;", Workspace.Language.SQL);
    var app = c.app(new Workspace(List.of(INVENTORY, q)));
    c.ready(app, INVENTORY);
    // Before a target the markers split by standard SQL; on MariaDB the first line is a comment.
    c.trees(
        app,
        START + open("inventory") + SETTLE
            + "press role=treeitem label=\"Notes\"\nkey Enter\nframe\nframe\n"
            + "press #marker-1 in #line-0\n" + SHOWN + "snap target\nkey Enter\n" + SHOWN + SETTLE);
    // The first marker opens the chooser, but the comment runs nothing and SELECT 2 stays unsent.
    assertTrue(c.tree("target").contains("role=menu label=\"Run on\""), c.tree("target"));
    assertFalse(
        k.servers.calls.stream().anyMatch(s -> s.startsWith("run " + MARIA)),
        k.servers.calls.toString());
  }

  @Test
  void anUntargetedQueryIsNotLaidOutByAnotherServersRules() throws Exception {
    // On MariaDB the WHERE is in a comment; PostgreSQL's layout would move it out of it.
    var q = query("Notes", "SELECT 1 FROM t # WHERE 1=0", Workspace.Language.SQL);
    var app = c.app(new Workspace(List.of(SHOP, q)));
    var keptTree = c.view(
        app,
        START + "press role=treeitem label=\"Notes\"\nkey Enter\nframe\nframe\n"
            + "press #sql\nkey L control alt\nframe\n");
    assertTrue(line(keptTree, "#sql").contains("SELECT 1 FROM t # WHERE 1=0"), keptTree);
  }

  @Test
  void choosingADisconnectedTargetConnectsItThenRuns() throws Exception {
    var shop = SHOP.withColor(Color.RED);
    var q = query("Orders", COUNT, Workspace.Language.SQL);
    var app = c.app(new Workspace(List.of(shop, q)));
    c.ready(app, shop);
    c.trees(
        app,
        START + "press role=treeitem label=\"Orders\"\nkey Enter\nframe\n"
            + "press role=button label=\"Run\"\n" + SHOWN + "snap ask\n"
            + "key Enter\n" + SHOWN + SETTLE + "snap ran\n");
    assertTrue(c.tree("ask").contains("role=menu label=\"Run on\""), c.tree("ask"));
    assertTrue(app.state().catalog.connected(shop.id()));
    assertTrue(k.servers.calls.contains("run " + PG + " " + COUNT), k.servers.calls.toString());
    assertTrue(tabs(c.tree("ran")).contains("Result 1"), tabs(c.tree("ran")));
  }

  @Test
  void switchingTargetAsksWithOpenTransactionClearsPinnedResultsAndResetsDatabase()
      throws Exception {
    var shop = SHOP.withColor(Color.RED);
    var inv = INVENTORY.withColor(Color.GREEN);
    var q = query("Work", COUNT + ";\n" + PAY + ";", Workspace.Language.SQL);
    var app = c.app(new Workspace(List.of(shop, inv, q)));
    c.ready(app, shop, inv);
    // Connect both so chooser asks on each run, open query, switch to Manual, run COUNT and pin it,
    // then run PAY to open a transaction on shop-prod.
    c.trees(
        app,
        START + open("shop-prod") + SETTLE + open("inventory") + SETTLE
            + "press role=treeitem label=\"Work\"\nkey Enter\nframe\n"
            + MANUAL
            + "press #sql\nkey Home control\nkey Enter control\n" + SHOWN
            + "key Enter\n" + SHOWN + SETTLE
            + "press #pin\nframe\n"
            + "press #sql\nkey End control\nkey Enter control\n" + SHOWN
            + "key Enter\n" + SHOWN + SETTLE + "snap openTx\n");
    var tab = app.state().queryTab(q.id());
    assertNotNull(tab);
    assertEquals(shop.id(), tab.id);
    assertEquals("shop", tab.database);
    assertEquals(Transaction.OPEN, tab.transaction);
    assertEquals(2, tab.outputs.size(), "pinned Result 1 and Result 2");
    assertTrue(tab.outputs.getFirst().pinned);

    // Move caret back to COUNT, trigger Run, pick inventory (ArrowDown + Enter) -> Guard asks!
    var guard = c.view(
        app,
        "press #sql\nkey Home control\nkey Enter control\n" + SHOWN
            + "key ArrowDown\nframe\nkey Enter\n" + SHOWN + OPENED);
    assertTrue(guard.contains("Commit the transaction?"), guard);
    assertTrue(guard.contains("before it switches to inventory"), guard);

    // Cancel keeps old target, old session, and pinned result!
    c.run(app, "press #answer-cancel\n" + SHOWN + SETTLE);
    assertEquals(shop.id(), tab.id);
    assertEquals(Transaction.OPEN, tab.transaction);
    assertEquals(2, tab.outputs.size());

    // Now switch again and Rollback -> old session ends, ALL results (pinned too) cleared,
    // database resets to inventory's default, and COUNT runs on inventory!
    var switchedTree = c.view(
        app,
        "press #sql\nkey Home control\nkey Enter control\n" + SHOWN
            + "key ArrowDown\nframe\nkey Enter\n" + SHOWN + OPENED
            + "press #answer-rollback\n" + SHOWN + SETTLE);
    assertEquals(inv.id(), tab.id);
    assertEquals("inventory", tab.database);
    assertEquals(1, tab.outputs.size(), "pinned result from shop-prod was cleared");
    assertFalse(tab.outputs.getFirst().pinned);
    assertTrue(k.servers.calls.contains("run " + MARIA + " " + COUNT), k.servers.calls.toString());
    var switched = switchedTree;
    assertTrue(line(switched, "role=tab label=\"Work\"").contains("value=\"green\""), switched);
    // History entries stayed tied to the connection each statement ran on.
    assertTrue(app.state().keeping.history.stream()
        .anyMatch(e -> e.connection().equals(shop.id()) && e.statement().equals(PAY)));
    assertTrue(app.state().keeping.history.stream()
        .anyMatch(e -> e.connection().equals(inv.id()) && e.statement().equals(COUNT)));
  }

  @Test
  void saveToWorkspaceCreatesAQueryInTheConnectionsFolder() throws Exception {
    var prod = folder("Production", true, SHOP);
    var app = c.app(new Workspace(List.of(prod)));
    c.ready(app, SHOP);
    c.trees(
        app,
        START + menu("shop-prod", "New console") + SETTLE + type(ORDERS) + SAVE_TO_WORKSPACE
            + "snap asked\n" + nameQuery("All orders") + SETTLE + "snap saved\n");
    var asked = c.tree("asked");
    assertTrue(line(asked, "role=dialog").contains("label=\"Save to workspace\""), asked);
    assertTrue(line(asked, "#query-name").contains(ORDERS), asked);
    var ws = saved();
    var p = (Workspace.Folder) ws.entries().getFirst();
    assertEquals(1, p.queries().size());
    assertEquals("All orders", p.queries().getFirst().name());
    assertEquals(ORDERS, p.queries().getFirst().text());
    assertEquals(Workspace.Language.SQL, p.queries().getFirst().language());
    assertEquals(List.of("Production", "  shop-prod", "  All orders"), rows(c.tree("saved")));
  }

  @Test
  void deletingAFolderCountsItsQueriesAndClosesTheirTabs() throws Exception {
    var q = query("Report", COUNT, Workspace.Language.SQL);
    var reports = folder("Reports", true, SHOP, q);
    var app = c.app(new Workspace(List.of(reports)));
    c.trees(
        app,
        START + "press role=treeitem label=\"Report\"\nkey Enter\nframe\n"
            + menu("Reports", "Delete…") + "snap asked\n" + DELETE_CONTENTS + SETTLE
            + "snap end\n");
    var asked = c.tree("asked");
    assertTrue(asked.contains("It holds 1 connection and 1 query, its folders included."), asked);
    assertEquals("", tabs(c.tree("end")));
    assertNull(app.state().queryTab(q.id()));
    assertEquals(Workspace.EMPTY, saved());
  }

  @Test
  void gutterMarkerAsksAndDragMovesQuery() throws Exception {
    var shop = SHOP.withColor(Color.RED);
    var inv = INVENTORY.withColor(Color.GREEN);
    var prod = folder("Production", true, shop);
    var staging = folder("Staging", true, inv);
    var q = query("Checks", COUNT, Workspace.Language.SQL);
    var app = c.app(new Workspace(List.of(prod, staging, q)));
    c.ready(app, shop, inv);
    // Drag query into Staging, open it, trigger via gutter marker, run on the first.
    c.run(
        app,
        START + drag("Checks", into("Staging"), "dragging") + "snap dragged\n"
            + "press role=treeitem label=\"Checks\"\nkey Enter\nframe\n"
            + "press role=button label=\"Run statement\"\n" + SHOWN + "snap gutter\n"
            + "key Enter\n" + SHOWN + SETTLE + "snap ran\n");
    assertEquals(
        List.of("Production", "  shop-prod", "Staging", "  inventory", "  Checks"),
        rows(c.tree("dragged")));
    assertTrue(c.tree("gutter").contains("role=menu label=\"Run on\""), c.tree("gutter"));
    assertEquals(List.of("shop-prod", "inventory"), items(c.tree("gutter")), c.tree("gutter"));
    assertEquals(shop.id(), app.state().queryTab(q.id()).id);
    assertTrue(k.servers.calls.contains("run " + PG + " " + COUNT), k.servers.calls.toString());

    // Deleting the target connection keeps the query tab open, detaches its target, clears results.
    c.run(
        app,
        menu("shop-prod", "Delete…") + "press role=button label=\"Disconnect\"\n" + SHOWN + SETTLE
            + "press role=button label=\"Delete\"\n" + SHOWN + SETTLE + "snap detached\n");
    var tab = app.state().queryTab(q.id());
    assertNotNull(tab, "query tab stays open when target connection is deleted");
    assertNull(tab.id);
    assertEquals("", tab.database);
    assertTrue(tab.outputs.isEmpty());
  }

  @Test
  void openQueryTabsReopenAtTheNextStartUnconnectedWithTheirLastTarget() throws Exception {
    var shop = SHOP.withColor(Color.RED);
    var inv = INVENTORY.withColor(Color.GREEN);
    var draft = query("Draft", "SELECT 1;", Workspace.Language.SQL);
    var orders = query("Orders", COUNT, Workspace.Language.SQL);
    var app = c.app(new Workspace(List.of(shop, inv, draft, orders)));
    c.ready(app, shop, inv);
    // Open Draft (untargeted) and Orders (run on shop-prod).
    c.run(
        app,
        START + open("shop-prod") + SETTLE
            + "press role=treeitem label=\"Draft\"\nkey Enter\nframe\n" + SETTLE
            + "press role=treeitem label=\"Orders\"\nkey Enter\nframe\n"
            + "key Enter control\n" + SHOWN + "key Enter\n" + SHOWN + SETTLE);
    var store = new ConsoleStore(dir.resolve("config"));
    assertEquals(
        List.of(
            StoredConsole.ofQuery(draft.id(), null), StoredConsole.ofQuery(orders.id(), shop.id())),
        store.load());

    // Restart: both query tabs reopen unconnected, Orders remembers shop-prod for Run on.
    var callsBefore = k.servers.calls.size();
    var again = c.restarted();
    var reopened = c.view(again, START);
    assertEquals("Draft,Orders", tabs(reopened));
    assertTrue(line(reopened, "role=tab label=\"Orders\"").contains("value=\"red\""), reopened);
    assertEquals(callsBefore, k.servers.calls.size(), "nothing connects at start");
    assertFalse(again.state().catalog.connected(shop.id()));
    var draftTab = again.state().queryTab(draft.id());
    var ordersTab = again.state().queryTab(orders.id());
    assertNotNull(draftTab);
    assertNotNull(ordersTab);
    assertNull(draftTab.id);
    assertEquals("SELECT 1;", draftTab.text);
    assertEquals(shop.id(), ordersTab.id);
    assertEquals(COUNT, ordersTab.text);
    var runOn = c.view(again, "press #sql\nframe\nkey Enter control\n" + SHOWN);
    assertTrue(runOn.contains("role=menu label=\"Run on\""), runOn);
    assertEquals(List.of("shop-prod", "inventory"), items(runOn), runOn);
    assertTrue(line(runOn, "role=menuitem label=\"shop-prod\"").contains("checked"), runOn);

    // Closing a query tab removes it from consoles.json.
    c.run(again, "key Escape\n" + SHOWN + "key W control\nframe\n" + SETTLE);
    assertEquals(List.of(StoredConsole.ofQuery(draft.id(), null)), store.load());

    // A stored tab for a deleted query is dropped; one with a deleted target reopens untargeted.
    store.save(List.of(
        StoredConsole.ofQuery(UUID.randomUUID(), shop.id()),
        StoredConsole.ofQuery(orders.id(), UUID.randomUUID())));
    var third = c.restarted();
    var thirdTree = c.view(third, START);
    assertEquals("Orders", tabs(thirdTree));
    var untargeted = third.state().queryTab(orders.id());
    assertNotNull(untargeted);
    assertNull(untargeted.id);
    assertEquals("", untargeted.database);
    assertEquals(List.of(StoredConsole.ofQuery(orders.id(), null)), store.load());
  }

  @Test
  void anUntargetedSqlQuerySplitsNeutrallyAndRescansOnceTargeted() throws Exception {
    var pgOnly = "SELECT $$a;b$$;\nSELECT 2;";
    var sql = query("Dollar", pgOnly, Workspace.Language.SQL);
    var shell = query("Docs", "db.orders.find({});\ndb.items.find({});", Workspace.Language.SHELL);
    var app = c.app(new Workspace(List.of(SHOP, sql, shell)));
    c.ready(app, SHOP);
    k.servers.statement("SELECT $$a;b$$", List.of(FakeServers.made(1, "v: text")));
    c.trees(
        app,
        START + open("shop-prod") + SETTLE
            + "press role=treeitem label=\"Dollar\"\nkey Enter\nframe\nframe\nsnap untargeted\n");
    var sqlTab = app.state().queryTab(sql.id());
    assertNotNull(sqlTab);
    // Before targeting, standard SQL does not treat $$…$$ as dollar-quoted: 3 statements, not 2.
    assertEquals(
        3, sqlTab.statements(sqlTab.language(app.state()), null).statements().size());
    // Before a target, completion offers the key words all servers share.
    var typedTree =
        c.view(app, "press #sql\nkey Home control\ntype \"sel\"\nframe\nadvance 1\nframe\n");
    assertEquals(List.of("SELECT"), ConsoleEditorTest.options(typedTree), typedTree);
    // Not in a comment, where Enter goes on to the next line.
    var commentTree = c.view(app, "key Escape\nframe\ntype \" -- sel\"\nframe\nadvance 1\nframe\n");
    assertEquals(List.of(), ConsoleEditorTest.options(commentTree), commentTree);
    c.run(app, "key Escape\nframe\n" + "key Backspace\n".repeat(10) + "frame\n");
    // Once run on PostgreSQL, it rescans with PostgreSQL's rules (2 statements).
    c.trees(
        app,
        "press #sql\nkey Home control\nkey Enter control\n" + SHOWN + "key Enter\n" + SHOWN + SETTLE
            + "frame\nsnap targeted\n");
    assertEquals(
        2,
        sqlTab
            .statements(sqlTab.language(app.state()), Provider.POSTGRESQL)
            .statements()
            .size());

    // An untargeted MongoDB shell query splits and marks statements without naming a provider.
    var shellTree = c.view(app, "press role=treeitem label=\"Docs\"\nkey Enter\nframe\nframe\n");
    var shellTab = app.state().queryTab(shell.id());
    assertNotNull(shellTab);
    assertEquals(
        2,
        shellTab.statements(shellTab.language(app.state()), null).statements().size());
    assertEquals(
        2, shellTree.lines().filter(l -> l.contains("label=\"Run statement\"")).count(), shellTree);
  }

  private static final Pattern MENU_ITEM = Pattern.compile("role=menuitem label=\"([^\"]*)\"");

  private static List<String> items(String tree) {
    var menu = TreeText.after(tree, "role=menu label=\"Run on\"");
    return MENU_ITEM.matcher(menu).results().map(item -> item.group(1)).toList();
  }

  /** The lines of the menu item with the label, to the next item. */
  private static String item(String tree, String label) {
    return TreeText.after(tree, "role=menuitem label=\"" + label + "\"");
  }
}
