package dev.hoori.db.app;

import static dev.hoori.db.app.CatalogRig.LEGACY;
import static dev.hoori.db.app.CatalogRig.MYSQL;
import static dev.hoori.db.app.CatalogRig.PG;
import static dev.hoori.db.app.CatalogRig.SETTLE;
import static dev.hoori.db.app.CatalogRig.SHOP;
import static dev.hoori.db.app.CatalogRig.START;
import static dev.hoori.db.app.CatalogRig.menu;
import static dev.hoori.db.app.CatalogRig.open;
import static dev.hoori.db.app.MonitorTabTest.line;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rethinkj.ui.App;
import dev.hoori.db.core.catalog.Database;
import dev.hoori.db.core.catalog.Schema;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.definition.Item;
import dev.hoori.db.core.definition.Listed;
import dev.hoori.db.core.dump.Dump;
import dev.hoori.db.core.execution.Failure;
import dev.hoori.db.core.query.QueryException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.OptionalLong;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Export to SQL: a schema's or database's objects, checked, written to a file chosen. */
class ExportDialogTest {

  static final String LIST = "export list " + PG + "/shop.public";
  static final String EXPORT = "export " + PG + "/shop";
  static final Schema PUBLIC = new Schema(new Database("shop", false), "public", false);

  @TempDir
  Path dir;

  @AutoClose
  private CatalogRig c;

  @BeforeEach
  void setUp() throws Exception {
    c = new CatalogRig(dir);
    c.servers
        .rows(PG + "/shop.public.orders", 1200, OptionalLong.of(1000))
        .objects(
            PG,
            Listed.of(new Item(PUBLIC, Item.Kind.FUNCTION, "total_of", "integer", "")),
            Listed.of(new Item(PUBLIC, Item.Kind.TRIGGER, "stamp", "", "orders")));
  }

  /** The app with shop-prod connected, its database open, and the dialog of public open. */
  App<State> opened() throws Exception {
    var app = c.app(SHOP);
    c.ready(app, SHOP);
    c.run(app, START + open("shop-prod") + SETTLE + open("shop") + SETTLE);
    c.run(app, menu("public", "Data", "Export to SQL…") + SETTLE);
    return app;
  }

  static String choose(Path file) {
    return "dialog \"" + file.toString().replace("\\", "\\\\") + "\"\n"
        + "press role=button label=\"Choose the file\"\nframe\nawait\nframe\n";
  }

  static final String NEXT = "press #export-next\nframe\nadvance 1\nframe\n";
  private static final String BACK = "press #export-back\nframe\nadvance 1\nframe\n";
  private static final String NONE = "press #export-none\nframe\n";
  private static final String DATA = "press role=radio label=\"Data only\"\nframe\n";
  static final String EXPORT_IT = "press role=button label=\"Export\"\nframe\n";

  @Test
  void aSchemasMenuListsItsObjectsAllCheckedOnASessionOfItsOwn() throws Exception {
    var app = opened();
    var tree = app.tree().dump();
    assertTrue(tree.contains("\"Export shop.public to SQL\""), tree);
    for (var name : List.of("customers", "orders", "order_totals", "total_of(integer)")) {
      assertTrue(line(tree, "role=checkbox label=\"" + name + "\"").contains("checked"), name);
      assertFalse(line(tree, "role=checkbox label=\"" + name + "\"").contains("checked=false"));
    }
    assertTrue(tree.contains("stamp on orders"), tree);
    // The tables' estimates, beside them and in all.
    assertTrue(tree.contains("\"1,000\""), tree);
    assertTrue(line(tree, "#export-summary").contains("5 of 5 selected · 2 tables"), tree);
    assertFalse(tree.contains("#export-go"), tree);
    tree = c.view(app, NEXT);
    // No file chosen yet: Export waits for one.
    assertTrue(line(tree, "role=button label=\"Export\"").contains("disabled"), tree);
    // Read on a connection of its own, behind the tree's, read-only at the server, so that what
    // the export reads, as a view or function that writes, cannot change it.
    assertTrue(c.servers.linked.contains("2 " + LIST), c.servers.linked.toString());
    assertTrue(c.servers.readOnly(2));
  }

  @Test
  void theCheckedObjectsGoToTheFileChosenAsChosen() throws Exception {
    var app = opened();
    var file = dir.resolve("public.sql");
    c.run(
        app,
        "press role=checkbox label=\"customers\"\nframe\n"
            + NEXT
            + "press role=radio label=\"Structure only\"\nframe\n"
            + "press role=checkbox label=\"Drop each object first\"\nframe\n"
            + choose(file) + "snap chosen\n");
    var chosen = c.tree("chosen");
    assertTrue(line(chosen, "#export-summary").contains("4 of 5 selected · 1 table"));
    assertFalse(line(chosen, "role=button label=\"Export\"").contains("disabled"), chosen);
    c.run(app, EXPORT_IT + SETTLE + "snap done\n");
    var choice = c.servers.exported.getLast();
    assertEquals(Dump.Content.STRUCTURE, choice.content());
    assertTrue(choice.options().drop());
    assertEquals(
        List.of("orders", "order_totals", "total_of", "stamp"),
        choice.items().stream().map(Item::name).toList());
    assertTrue(Files.readString(file).contains("TABLE orders"), Files.readString(file));
    var done = c.tree("done");
    assertTrue(line(done, "#export-done").contains("Exported"), done);
    assertTrue(TreeText.message(done).contains("Exported 4 objects to public.sql"), done);
  }

  @Test
  void allAndNoneCheckWhatTheFilterShowsAndExportWaitsForAnObject() throws Exception {
    var app = opened();
    var none = c.view(app, NONE);
    assertTrue(line(none, "#export-summary").contains("0 of 5 selected"), none);
    assertTrue(line(none, "#export-next").contains("disabled"), none);
    assertTrue(line(none, "#export-options").contains("disabled"), none);
    var filtered = c.view(app, """
        press role=textbox label="Filter by name"
        type "ord"
        frame
        press #export-all
        frame
        """);
    assertFalse(filtered.contains("role=checkbox label=\"customers\""), filtered);
    assertTrue(line(filtered, "#export-summary").contains("2 of 5 selected · 1 table"));
  }

  @Test
  void filtersAndBackKeepTheSelectionAndTheChosenFile() throws Exception {
    var app = opened();
    var tables = c.view(app, """
        press role=option label="Tables"
        frame
        press role=checkbox label="customers"
        frame
        press #export-selected
        frame
        """);
    assertFalse(tables.contains("role=checkbox label=\"customers\""), tables);
    assertFalse(tables.contains("role=checkbox label=\"order_totals\""), tables);
    assertTrue(tables.contains("role=checkbox label=\"orders\""), tables);
    var file = dir.resolve("selected.sql");
    var back = c.view(app, NEXT + choose(file) + DATA + BACK);
    assertFalse(line(back, "#export-selected").contains("checked=false"), back);
    assertTrue(line(back, "role=option label=\"Tables\"").contains("selected"), back);
    var empty = c.view(app, NONE);
    assertTrue(empty.contains("No matching objects"), empty);
    assertTrue(line(empty, "#export-summary").contains("3 of 5 selected"), empty);
    var options = c.view(app, "press #export-options\nframe\nadvance 1\nframe\n");
    assertTrue(options.contains("#export-no-data"), options);
    assertTrue(line(options, "#export-file").contains("selected.sql"), options);
    c.run(app, "press role=radio label=\"Structure only\"\nframe\n" + EXPORT_IT + SETTLE);
    assertEquals(
        List.of("order_totals", "total_of", "stamp"),
        c.servers.exported.getLast().items().stream().map(Item::name).toList());
  }

  @Test
  void theKeyboardMovesFromTheFilterToScriptContentsWithoutStartingAnExport() throws Exception {
    var app = opened();
    var options = c.view(app, """
        press #export-filter
        type "ORD"
        frame
        key Enter
        frame
        advance 1
        frame
        key End
        frame
        """);
    assertFalse(line(options, "role=radio label=\"Data only\"").contains("checked=false"), options);
    assertTrue(line(options, "#export-drop").contains("disabled"), options);
    var file = dir.resolve("keyboard.sql");
    var back = c.view(app, choose(file) + "key Home\nframe\nkey Enter\nframe\n" + BACK);
    assertFalse(back.contains("role=checkbox label=\"customers\""), back);
    assertTrue(back.contains("role=checkbox label=\"orders\""), back);
    assertTrue(line(back, "#export-summary").contains("5 of 5 selected"), back);
    assertFalse(c.servers.calls.contains(EXPORT));
    assertFalse(Files.exists(file));
  }

  @Test
  void databaseExportsKeepBulkActionsScopedToTheFilteredSchema() throws Exception {
    var app = c.app(SHOP);
    c.ready(app, SHOP);
    c.run(
        app, START + open("shop-prod") + SETTLE + menu("shop", "Data", "Export to SQL…") + SETTLE);
    c.run(app, """
        press role=option label="Tables"
        frame
        press role=button label="Check none of public"
        frame
        """ + NEXT + choose(dir.resolve("shop.sql")) + EXPORT_IT + SETTLE);
    assertEquals(
        List.of("order_totals", "total_of", "stamp", "invoices"),
        c.servers.exported.getLast().items().stream().map(Item::name).toList());
  }

  @Test
  void aCancelledExportLeavesNoFileAndItsSessionClosesWithTheDialog() throws Exception {
    var app = opened();
    var file = dir.resolve("cancelled.sql");
    var gate = c.servers.hold(EXPORT);
    var running = c.view(app, NEXT + choose(file) + EXPORT_IT + "advance 1\nframe\n");
    assertTrue(line(running, "role=button label=\"Cancel\"").contains("button"), running);
    assertTrue(line(running, "role=button label=\"Export\"").contains("busy"), running);
    assertTrue(line(running, "#export-selection").contains("disabled"), running);
    assertFalse(running.contains("#export-back"), running);
    assertTrue(line(running, "#export-choose").contains("disabled"), running);
    // Cancelled where it reached the server, not while it waits for the lane.
    CatalogRig.eventually(() -> c.servers.calls.contains(EXPORT));
    var cancelledTree = c.view(app, "press role=button label=\"Cancel\"\nframe\n" + SETTLE);
    CatalogRig.eventually(() -> c.servers.interrupted.contains(EXPORT));
    gate.countDown();
    var cancelled = cancelledTree;
    assertTrue(line(cancelled, "#export-cancelled").contains("Cancelled"), cancelled);
    assertFalse(Files.exists(file));
    var closedTree = c.view(app, "press #export-close\nframe\n" + SETTLE);
    assertFalse(closedTree.contains("export-dialog"), closedTree);
    CatalogRig.eventually(
        () -> c.servers.closed.stream().filter((PG + "/shop")::equals).count() >= 1);
  }

  @Test
  void aCancelThatGivesUpTheSessionLeavesTheNextExportANewOne() throws Exception {
    var app = opened();
    var file = dir.resolve("again.sql");
    // The cancel ends as core's does where it had to give up the connection.
    c.servers.fail(EXPORT, FakeServers.queryFailure(QueryException.Failure.ABORTED));
    var gate = c.servers.hold(EXPORT);
    c.run(app, NEXT + choose(file) + EXPORT_IT + "advance 1\nframe\n");
    CatalogRig.eventually(() -> c.servers.calls.contains(EXPORT));
    c.run(app, "press role=button label=\"Cancel\"\nframe\n" + SETTLE);
    CatalogRig.eventually(() -> c.servers.interrupted.contains(EXPORT));
    gate.countDown();
    c.servers.heal(EXPORT);
    var again = c.view(app, "frame\n" + EXPORT_IT + SETTLE);
    assertTrue(line(again, "#export-done").contains("Exported"), again);
    assertTrue(Files.exists(file));
    // On a session of its own again, the third connection, as the second was given up.
    assertTrue(c.servers.linked.contains("3 " + EXPORT), c.servers.linked.toString());
    CatalogRig.eventually(() -> c.servers.closed.contains(PG + "/shop"));
  }

  @Test
  void aNameWithoutExtensionAsksBeforeTheFileOfItWithSqlIsReplaced() throws Exception {
    var app = opened();
    Files.writeString(dir.resolve("backup.sql"), "before");
    // The look for the file runs once the system's dialog has answered.
    c.run(
        app, NEXT + choose(dir.resolve("backup")) + "await\nframe\nadvance 1\nframe\nsnap asked\n");
    var asked = c.tree("asked");
    assertTrue(asked.contains("backup.sql exists already"), asked);
    assertTrue(line(asked, "role=button label=\"Export\"").contains("disabled"), asked);
    c.run(app, "press role=button label=\"Replace it\"\nframe\nadvance 1\nframe\nsnap let\n");
    var let = c.tree("let");
    assertFalse(let.contains("exists already"), let);
    assertFalse(line(let, "role=button label=\"Export\"").contains("disabled"), let);
    c.run(app, EXPORT_IT + SETTLE);
    assertTrue(Files.readString(dir.resolve("backup.sql")).startsWith("-- A made-up export"));
    // One that does not exist goes without a question.
    c.run(app, choose(dir.resolve("fresh")) + "await\nframe\nadvance 1\nframe\nsnap fresh\n");
    var fresh = c.tree("fresh");
    assertFalse(fresh.contains("exists already"), fresh);
    assertTrue(line(fresh, "#export-file").contains("fresh.sql"), fresh);
    assertFalse(line(fresh, "role=button label=\"Export\"").contains("disabled"), fresh);
  }

  @Test
  void dataOnlyWaitsForATableAndTheCalloutTellsWhatTheExportWrote() throws Exception {
    // A view that is not materialized has no data, unlike one that is, whose refresh goes.
    var none = OptionalLong.empty();
    c.servers.objects(
        PG,
        Listed.of(new Item(PUBLIC, Item.Kind.FUNCTION, "total_of", "integer", "")),
        Listed.of(Item.of(PUBLIC, Item.Kind.VIEW, "plain_totals")),
        new Listed(Item.of(PUBLIC, Item.Kind.VIEW, "kept_totals"), none, none, true, true));
    var app = opened();
    var nothing = c.view(
        app,
        NEXT + choose(dir.resolve("data.sql")) + EXPORT_IT + SETTLE
            + DATA + BACK + NONE
            + "press role=checkbox label=\"total_of(integer)\"\nframe\n"
            + "press role=checkbox label=\"plain_totals\"\nframe\n" + NEXT);
    assertTrue(line(nothing, "role=button label=\"Export\"").contains("disabled"), nothing);
    assertTrue(nothing.contains("none of them is checked"), nothing);
    var kept = c.view(app, BACK + "press role=checkbox label=\"kept_totals\"\nframe\n" + NEXT);
    assertFalse(line(kept, "role=button label=\"Export\"").contains("disabled"), kept);
    assertFalse(kept.contains("none of them is checked"), kept);
    var structure =
        c.view(app, "press role=radio label=\"Structure only\"\nframe\nadvance 1\nframe\n");
    assertFalse(structure.contains("none of them is checked"), structure);
    // The export that ran wrote rows, whatever is chosen since.
    assertTrue(structure.contains(" rows to "), structure);
  }

  @Test
  void aSessionWhoseClosingFailsSaysSoInTheNotices() throws Exception {
    var app = opened();
    c.servers.failsAtClose(
        PG + "/shop", FakeServers.serverError(Failure.Kind.CONNECTION_LOST, "it did not end"));
    c.run(app, "press #export-close\nframe\n" + SETTLE + "snap closed\n");
    CatalogRig.eventually(() -> !app.state().notices.isEmpty());
    var notice = app.state().notices.getFirst();
    assertEquals("shop-prod", notice.connection());
    assertTrue(notice.what().contains("Closing the export's session failed: it did not end"));
    assertTrue(notice.failure());
  }

  @Test
  void theFileMenuExportsTheSchemaOfAnyNodeUnderIt() throws Exception {
    c.servers.serve(PG, Provider.POSTGRESQL, "16.4", CatalogRig.INDEX_OUTLINE);
    var app = c.app(SHOP);
    c.ready(app, SHOP);
    c.run(
        app,
        START
            + open("shop-prod")
            + SETTLE
            + open("shop")
            + SETTLE
            + open("public")
            + SETTLE
            + open("orders")
            + SETTLE
            + open("Indexes")
            + SETTLE);
    var indexTree = c.view(
        app,
        "press role=treeitem label=\"orders_pkey\"\nframe\n"
            + "press #main-menu\nframe\nadvance 1\nframe\npress role=menuitem label=\"File\"\nframe\nadvance 1\nframe\n"
            + "press role=menuitem label=\"Export to SQL…\"\nframe\n" + SETTLE);
    assertTrue(indexTree.contains("\"Export shop.public to SQL\""), indexTree);
  }

  @Test
  void theFileMenuExportsTheDatabaseOfWhatIsSelected() throws Exception {
    var legacy = new Database("legacy", false);
    c.servers.objects(
        MYSQL, Listed.of(new Item(legacy, Item.Kind.TRIGGER, "audited", "", "accounts")));
    var app = c.app(LEGACY);
    c.ready(app, LEGACY);
    // The connection's row, then its database's of the same name below it.
    c.run(app, START + open("legacy") + SETTLE + "key ArrowDown\nkey ArrowRight\nframe\n" + SETTLE);
    var tree = c.view(
        app,
        "press role=treeitem label=\"accounts\"\nframe\n"
            + "press #main-menu\nframe\nadvance 1\nframe\npress role=menuitem label=\"File\"\nframe\nadvance 1\nframe\n"
            + "press role=menuitem label=\"Export to SQL…\"\nframe\n" + SETTLE);
    assertTrue(tree.contains("\"Export legacy to SQL\""), tree);
    tree = c.view(app, NEXT);
    assertTrue(tree.contains("role=checkbox label=\"Create the database\""), tree);
    // MariaDB and MySQL can check no foreign keys while the rows go.
    assertTrue(tree.contains("FOREIGN_KEY_CHECKS = 0"), tree);
    // Nor can they keep a table's triggers from firing for the data alone, which wait for it to
    // go with its structure, or not at all.
    var triggered = c.view(app, choose(dir.resolve("legacy.sql")) + DATA);
    assertTrue(triggered.contains("#export-triggered"), triggered);
    assertTrue(triggered.contains("cannot keep the triggers of accounts from firing"), triggered);
    assertTrue(line(triggered, "role=button label=\"Export\"").contains("disabled"), triggered);
    var unchecked = c.view(app, BACK + "press role=checkbox label=\"accounts\"\nframe\n" + NEXT);
    assertFalse(unchecked.contains("export-triggered"), unchecked);
    // It was the only table, so that only the trigger is checked now, which has no rows.
    assertTrue(unchecked.contains("#export-no-data"), unchecked);
    assertTrue(
        c.servers.calls.contains("export list " + MYSQL + "/legacy"), c.servers.calls.toString());
  }
}
