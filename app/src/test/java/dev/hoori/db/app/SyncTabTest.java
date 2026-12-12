package dev.hoori.db.app;

import static dev.hoori.db.app.CatalogRig.SETTLE;
import static dev.hoori.db.app.CatalogRig.START;
import static dev.hoori.db.app.CatalogRig.menu;
import static dev.hoori.db.app.CatalogRig.open;
import static dev.hoori.db.app.MonitorTabTest.line;
import static dev.hoori.db.app.TableRig.cell;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rethinkj.ui.App;
import dev.hoori.db.core.connect.ConnectionException;
import dev.hoori.db.core.connection.ConnectionProfile;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.execution.Failure;
import dev.hoori.db.core.query.QueryException;
import dev.hoori.db.core.sync.Pairing;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Compare data: a table's rows compared with another's on sessions of the comparison's own, and
 * the target made equal to the source.
 */
class SyncTabTest {

  static final String HOST = "sync.example.com";
  static final String ORDERS = HOST + "/shop.public.orders";
  static final String COPY = HOST + "/shop.public.orders_copy";

  static final String OUTLINE = """
      shop
        public
          orders
            *id: bigint
            status: text
            total: numeric(12,2)
            note: text
          orders_copy
            *id: bigint
            status: text
            total: numeric(14,3)
            kept: text
          unkeyed
            id: bigint
            status: text
      """;

  static final ConnectionProfile SHOP = ConnectionProfile.of(Provider.POSTGRESQL)
      .withName("store")
      .withHost(HOST)
      .withDatabase("shop")
      .withUser("shop_app");

  static final String TAB = "Compare orders";

  @TempDir
  Path dir;

  @AutoClose
  private CatalogRig c;

  @BeforeEach
  void setUp() throws Exception {
    c = new CatalogRig(dir);
    c.servers.serve(HOST, Provider.POSTGRESQL, "16.4", OUTLINE);
    c.servers.values(
        ORDERS,
        List.of(
            row(1L, "new", "10.00", "a"),
            row(2L, "paid", "20.00", "b"),
            row(3L, "paid", "30.00", "c"),
            row(4L, "sent", "40.00", "d")));
    c.servers.values(
        COPY,
        List.of(
            row(2L, "paid", "20.000", "x"),
            row(3L, "new", "30.000", "y"),
            row(4L, "sent", "40", "z"),
            row(5L, "gone", "50.000", "w")));
  }

  private static List<Object> row(long id, String status, String total, String text) {
    return Arrays.asList(id, status, new BigDecimal(total), text);
  }

  /** The app with the store connected, its public schema read, and orders compared with its copy. */
  App<State> compared(ConnectionProfile... profiles) throws Exception {
    var app = c.app(profiles);
    c.ready(app, profiles);
    c.run(app, START + open("store") + SETTLE + open("shop") + SETTLE + open("public") + SETTLE);
    c.run(app, menu("orders", "Data", SyncTab.COMPARE_DATA) + SETTLE);
    c.run(app, choose("store · shop.public.orders_copy") + SETTLE);
    return app;
  }

  static String choose(String target) {
    return """
        press role=combobox label="Target table"
        frame
        advance 1
        frame
        press role=option label="%s"
        frame
        advance 1
        frame
        """.formatted(target);
  }

  static final String COMPARE = "press role=button label=\"Compare\"\nframe\n" + SETTLE;

  @Test
  void aTablesMenuComparesItWithAnotherByTheKeyBothShare() throws Exception {
    var app = compared(SHOP);
    var paired = app.tree().dump();
    assertTrue(paired.contains("label=\"" + TAB + "\""), paired);
    assertTrue(
        paired.contains("Rows are paired by the primary key (id), and 3 columns of the same name"
            + " are compared. Only in the source, left out: note. Only in the target, kept as"
            + " they are: kept."),
        paired);

    var tree = c.view(app, COMPARE + "frame\nframe\n");
    assertTrue(tree.contains("1 row only in the source"), tree);
    assertTrue(tree.contains("1 row only in the target"), tree);
    assertTrue(tree.contains("1 row different"), tree);
    // 20.00 and 20.000, 40.00 and 40 are the same number.
    assertTrue(tree.contains("2 rows equal"), tree);
    assertTrue(tree.contains("label=\"Differences\""), tree);
    assertTrue(cell(tree, 0, 1).contains("Insert"), tree);
    assertTrue(cell(tree, 2, 1).contains("Delete"), tree);
    assertTrue(tree.contains("4 rows in the source, 4 rows in the target"), tree);
    // One row per change, with the key and just the columns changed by updates.
    assertTrue(line(tree, "#row-0 role=row").contains("value=\"new\""), tree);
    assertTrue(line(tree, "#row-1 role=row").contains("value=\"changed\""), tree);
    assertTrue(line(tree, "#cell-1-3 ").contains("value=\"changed\""), tree);
    assertFalse(tree.contains("#cell-1-4 "), tree);
    assertTrue(line(tree, "#row-2 role=row").contains("value=\"deleted\""), tree);

    // Both read on read-only sessions of the comparison's own, never the tree's first one.
    var scans = c.servers.linked.stream().filter(l -> l.contains(" scan ")).toList();
    assertFalse(scans.isEmpty());
    for (var scan : scans) {
      int link = Integer.parseInt(scan.substring(0, scan.indexOf(' ')));
      assertTrue(link > 1, scans.toString());
      assertTrue(c.servers.readOnly(link), scan);
    }
  }

  @Test
  void switchingTargetValuesKeepsTheInspectorAndRowChoices() throws Exception {
    var app = compared(SHOP);
    var tree = c.view(app, COMPARE + "press #cell-1-3\nframe\n");
    assertTrue(cell(tree, 1, 3).contains("\"paid\""), tree);
    assertTrue(tree.contains("orders / id 3"), tree);
    assertTrue(tree.contains("All 3 columns"), tree);
    var before = c.view(app, "press role=radio label=\"Current\"\nframe\n");
    assertTrue(cell(before, 1, 3).contains("\"new\""), before);
    assertTrue(cell(before, 1, 3).contains("selected current"), before);
    assertTrue(cell(before, 0, 3).contains("\"—\""), before);
    assertTrue(cell(before, 2, 3).contains("\"gone\""), before);
    var all = c.view(
        app,
        "advance 1\nframe\npress #toggle-fields\nframe\n"
            + TransferTabTest.choose("Columns", "All columns"));
    assertTrue(all.contains("Changed fields"), all);
    assertTrue(all.contains("orders / id 3"), all);
    assertFalse(line(all, "#cell-1-4 ").contains("value=\"changed\""), all);
    var excluded = c.view(app, """
        press role=radio label="New"
        frame
        press role=checkbox label="Apply id 3"
        frame
        """);
    assertTrue(cell(excluded, 1, 3).contains("\"new\""), excluded);
    assertTrue(excluded.contains("Excluded"), excluded);
    assertTrue(excluded.contains("2 selected"), excluded);
    assertTrue(cell(excluded, 2, 3).contains("\"—\""), excluded);
  }

  @Test
  void filteringChangesOnlyTheRowsShownAndReviewStillCoversTheWholeSelection() throws Exception {
    var app = compared(SHOP);
    var tree = c.view(app, COMPARE + "press role=button label=\"Updates\"\nframe\n");
    assertTrue(tree.contains("3 selected"), tree);
    assertTrue(tree.contains("Across all changes"), tree);
    assertTrue(tree.contains("Apply id 3"), tree);
    assertFalse(tree.contains("Apply id 1"), tree);
    assertFalse(tree.contains("Apply id 5"), tree);
    var preview = c.view(app, """
        press role=checkbox label="Apply id 3"
        frame
        press #apply
        frame
        advance 1
        frame
        """);
    assertTrue(preview.contains("2 changes will be written"), preview);
    assertTrue(preview.contains("INSERT INTO"), preview);
    assertTrue(preview.contains("DELETE FROM"), preview);
    assertFalse(preview.contains("UPDATE"), preview);
  }

  @Test
  void aShortTabKeepsTheGridAndOpensDetailsAndFiltersOnDemand() throws Exception {
    var app = compared(SHOP);
    var shown = c.view(app, COMPARE + """
        size 750 520
        frame
        advance 1
        frame
        frame
        press #cell-1-3
        frame
        press #inspect
        frame
        advance 1
        frame
        """);
    assertTrue(shown.contains("orders / id 3"), shown);
    var filtered = c.view(app, """
        key Escape
        frame
        advance 1
        frame
        press #changes
        frame
        advance 1
        frame
        press role=button label="Deletes"
        frame
        advance 1
        frame
        """);
    assertTrue(filtered.contains("Apply id 5"), filtered);
    assertFalse(filtered.contains("Apply id 3"), filtered);
    assertTrue(filtered.contains("3 selected"), filtered);
  }

  @Test
  void targetAndConditionCanBeChangedFromTheResults() throws Exception {
    var app = compared(SHOP);
    var narrowed =
        c.view(app, COMPARE + "press #filter-condition\nframe\n" + where("id = 3") + COMPARE);
    assertTrue(narrowed.contains("1 row different"), narrowed);
    assertTrue(c.servers.calls.contains("scan " + COPY + " WHERE id = 3"), narrowed);
    var next = c.view(app, """
        press #change-target
        frame
        advance 1
        frame
        press role=option label="store · shop.public.unkeyed"
        frame
        """ + SETTLE);
    assertTrue(next.contains("These tables cannot be compared"), next);
    assertFalse(next.contains("#differences-grid"), next);
  }

  @Test
  void thePaletteComparesTheTableSelectedInTheTree() throws Exception {
    var app = c.app(SHOP);
    c.ready(app, SHOP);
    c.run(app, START + open("store") + SETTLE + open("shop") + SETTLE + open("public") + SETTLE);
    c.run(app, "press role=treeitem label=\"orders\"\nframe\n");
    var tree = c.view(
        app, PaletteTest.PALETTE + "type \"compare d\"\nframe\nkey Enter\n" + PaletteTest.SHOWN);
    assertTrue(tree.contains("label=\"" + TAB + "\""), tree);
    assertTrue(tree.contains("Choose the table to compare orders with."), tree);
  }

  @Test
  void applyingWritesTheChosenChangesInOneTransactionAndComparesAgain() throws Exception {
    var app = compared(SHOP);
    c.run(app, COMPARE);
    // Without deleting the row only in the target.
    c.run(app, "press role=checkbox label=\"Delete rows only in the target\"\nframe\n");
    var preview = c.view(app, "press role=button label=\"Review SQL…\"\nframe\nadvance 1\nframe\n");
    assertTrue(preview.contains("2 changes will be written to orders_copy"), preview);
    assertTrue(preview.contains("UPDATE"), preview);
    assertTrue(preview.contains("INSERT INTO"), preview);
    assertFalse(preview.contains("DELETE FROM"), preview);

    c.run(app, "press role=button label=\"Apply\"\nframe\nadvance 1\nframe\n" + SETTLE);
    var tree = c.view(app, "frame\nframe\n");
    assertTrue(tree.contains("Wrote 2 changes to orders_copy."), tree);
    assertTrue(tree.contains("1 row only in the target"), tree);
    assertTrue(tree.contains("4 rows equal"), tree);
    var rows = c.servers.rowsOf(COPY);
    assertEquals(5, rows.size());
    assertTrue(
        rows.contains(Arrays.asList(1L, "new", new BigDecimal("10.00"), null)), rows.toString());
    assertTrue(rows.contains(row(3L, "paid", "30.000", "y")), rows.toString());
    // Written on a session of its own, in one transaction: a batch of each kind, the update
    // before the new row.
    var writes = c.servers.linked.stream()
        .filter(l -> l.contains(" writer ") || l.contains(" batch ") || l.contains(" commit "))
        .toList();
    assertEquals(4, writes.size(), writes.toString());
    var link = writes.getFirst().substring(0, writes.getFirst().indexOf(' '));
    assertTrue(writes.stream().allMatch(w -> w.startsWith(link + " ")), writes.toString());
    assertFalse(c.servers.readOnly(Integer.parseInt(link)));
  }

  @Test
  void theTargetsOpenTabReadsWhatWasWritten() throws Exception {
    var app = compared(SHOP);
    c.run(app, "press role=treeitem label=\"orders_copy\"\nkey Enter\nframe\n" + SETTLE);
    assertEquals(1, app.state().tables(SHOP.id()).size());
    c.run(app, "key PageUp control\nframe\nadvance 1\nframe\n" + COMPARE);
    long reads =
        c.servers.calls.stream().filter(x -> x.startsWith("read " + COPY + " ")).count();
    c.run(app, "press role=button label=\"Review SQL…\"\nframe\nadvance 1\nframe\n");
    c.run(app, "press role=button label=\"Apply\"\nframe\nadvance 1\nframe\n" + SETTLE);
    c.run(app, "frame\nframe\n" + SETTLE);
    assertTrue(
        c.servers.calls.stream().filter(x -> x.startsWith("read " + COPY + " ")).count() > reads,
        c.servers.calls.toString());
  }

  @Test
  void aReadOnlyTargetIsComparedButNotChanged() throws Exception {
    var app = compared(SHOP.withReadOnly(true));
    var tree = c.view(app, COMPARE);
    assertTrue(tree.contains("1 row different"), tree);
    assertTrue(line(tree, "label=\"Review SQL…\"").endsWith("disabled"), tree);
    assertTrue(c.servers.linked.stream().noneMatch(l -> l.contains(" writer ")));
  }

  // Until they share one: Compare pairs them anew, as a key may have been added meanwhile.
  @Test
  void tablesWithoutAKeyBothShareCannotBeCompared() throws Exception {
    var app = compared(SHOP);
    var tree = c.view(app, choose("store · shop.public.unkeyed") + SETTLE);
    assertTrue(tree.contains("These tables cannot be compared"), tree);
    assertFalse(line(tree, "label=\"Compare\"").endsWith("disabled"), tree);

    var keyedOutline = OUTLINE.replace("unkeyed\n      id:", "unkeyed\n      *id:");
    assertNotEquals(OUTLINE, keyedOutline);
    c.servers.serve(HOST, Provider.POSTGRESQL, "16.4", keyedOutline);
    c.servers.values(HOST + "/shop.public.unkeyed", List.of(Arrays.asList(1L, "new")));
    var keyed = c.view(app, COMPARE + "frame\nframe\n");
    assertFalse(keyed.contains("These tables cannot be compared"), keyed);
    assertTrue(keyed.contains("3 rows only in the source"), keyed);
    assertTrue(keyed.contains("1 row equal"), keyed);
  }

  // A copy of the table on another server has the same database, schema and name, and pairs with
  // it. Where that connection moves to another server, the comparison forgets it and what was
  // found, a preview of it too, but not where it only connects anew; where the source's moves,
  // the comparison closes.
  @Test
  void theSameTableOnAnotherServerPairsUntilItsConnectionMoves() throws Exception {
    var host = "mirror.example.com";
    c.servers.serve(host, Provider.POSTGRESQL, "16.4", OUTLINE);
    c.servers.values(
        host + "/shop.public.orders",
        List.of(row(1L, "new", "10.00", "a"), row(2L, "paid", "25.00", "b")));
    var mirror = ConnectionProfile.of(Provider.POSTGRESQL)
        .withName("mirror")
        .withHost(host)
        .withDatabase("shop")
        .withUser("shop_app");
    var app = compared(SHOP, mirror);
    c.run(app, open("mirror") + SETTLE);
    var s = app.state();
    var tab = s.syncs(null).getFirst();
    app.post(() -> tab.choose(s, new SyncTab.Target(mirror.id(), tab.table)));
    var mirrored = c.view(app, "await\nframe\n" + SETTLE + COMPARE + "frame\nframe\n");
    assertTrue(mirrored.contains("Rows are paired by the primary key (id)"), mirrored);
    assertTrue(mirrored.contains("2 rows only in the source"), mirrored);
    assertTrue(mirrored.contains("1 row different"), mirrored);
    assertTrue(mirrored.contains("1 row equal"), mirrored);

    c.run(app, "press role=button label=\"Review SQL…\"\nframe\nadvance 1\nframe\n");
    app.post(() -> s.put(s.profile(mirror.id()).withUser("mirror_app")));
    var anew = c.view(app, "await\nframe\n" + SETTLE);
    assertTrue(anew.contains("1 row equal"), anew);
    assertTrue(anew.contains("will be written to orders"), anew);

    app.post(() -> s.put(s.profile(mirror.id()).withHost("elsewhere.example.com")));
    var moved = c.view(app, "await\nframe\n" + SETTLE);
    assertFalse(moved.contains("1 row equal"), moved);
    assertFalse(moved.contains("will be written to"), moved);
    assertTrue(moved.contains("Choose a target"), moved);
    var again = c.view(app, choose("store · shop.public.orders_copy") + SETTLE + COMPARE);
    assertTrue(again.contains("1 row only in the target"), again);
    assertFalse(again.contains("will be written to"), again);

    app.post(() -> s.put(s.profile(SHOP.id()).withHost("elsewhere.example.com")));
    var closedTree = c.view(app, "await\nframe\n" + SETTLE);
    assertEquals(List.of(), s.syncs(null));
    assertFalse(closedTree.contains("label=\"" + TAB + "\""), closedTree);
  }

  @Test
  void theChangesCanBeSavedAsAScriptInstead() throws Exception {
    var app = compared(SHOP);
    c.run(app, COMPARE);
    var file = dir.resolve("orders.sql");
    Files.writeString(file, "-- an older script\n"); // which it takes the place of
    c.run(
        app,
        "dialog \"" + file.toString().replace('\\', '/') + "\"\n"
            + "press role=button label=\"Save as script…\"\nframe\n" + SETTLE + "snap saved\n");
    assertTrue(c.tree("saved").contains("Saved the script to orders.sql."), c.tree("saved"));
    var script = Files.readString(file);
    assertTrue(script.startsWith("-- Makes the rows of \"public\".\"orders_copy\" equal"), script);
    assertTrue(script.contains("START TRANSACTION;\n"), script);
    // In the order that applying writes them: deletions, updates, new rows.
    int delete = script.indexOf("DELETE FROM \"public\".\"orders_copy\"");
    int update = script.indexOf("UPDATE \"public\".\"orders_copy\"");
    int insert = script.indexOf("INSERT INTO \"public\".\"orders_copy\"");
    assertTrue(0 < delete && delete < update && update < insert, script);
    assertTrue(script.endsWith("COMMIT;\n"), script);
    // Nothing was written to the table.
    assertEquals(4, c.servers.rowsOf(COPY).size());
  }

  static final String APPLY = """
      press role=button label="Review SQL…"
      frame
      advance 1
      frame
      press role=button label="Apply"
      frame
      advance 1
      frame
      """;

  // The changes written once the source compared again: orders' rows in orders_copy.
  private void assertApplied() {
    var rows = c.servers.rowsOf(COPY);
    assertEquals(4, rows.size(), rows.toString());
    assertTrue(rows.contains(row(3L, "paid", "30.000", "y")), rows.toString());
    assertFalse(rows.stream().anyMatch(r -> r.getFirst().equals(5L)), rows.toString());
  }

  // A cancel that comes as the commit has begun cannot stop it: what came of it shows.
  @Test
  void aCancelAsTheChangesAreCommittedLeavesTheCommitToSayWhatCameOfIt() throws Exception {
    var app = compared(SHOP);
    c.run(app, COMPARE);
    var gate = c.servers.hold("commit " + COPY);
    c.run(app, APPLY);
    CatalogRig.eventually(() -> c.servers.calls.contains("commit " + COPY));
    // Pressed in a frame built before the commit began, or after, where it is disabled.
    var pressed = c.view(app, "frame\npress role=button label=\"Cancel\"\nframe\n");
    assertFalse(pressed.contains("was cancelled"), pressed);
    assertTrue(
        pressed.contains("The changes are being committed")
            || line(pressed, "label=\"Cancel\"").endsWith("disabled"),
        pressed);
    gate.countDown();
    var tree = c.view(app, SETTLE + "frame\nframe\n");
    assertTrue(tree.contains("Wrote 3 changes to orders_copy."), tree);
    assertTrue(tree.contains("4 rows equal"), tree);
    assertApplied();
  }

  // Disconnecting, as Exit ends the connections too, closes the writer's session behind the
  // commit, which says what came of it; nothing compares again on the connection that ended.
  @Test
  void aCommitThatAConnectionsEndMeetsStillSaysWhatCameOfIt() throws Exception {
    var app = compared(SHOP);
    c.run(app, COMPARE);
    var gate = c.servers.hold("commit " + COPY);
    c.run(app, APPLY);
    CatalogRig.eventually(() -> c.servers.calls.contains("commit " + COPY));
    var scans = c.servers.calls.stream().filter(l -> l.startsWith("scan ")).count();
    c.run(app, "frame\n" + menu("store", "Disconnect"));
    gate.countDown();
    var tree = c.view(app, SETTLE + "frame\nframe\n");
    assertTrue(tree.contains("Wrote 3 changes to orders_copy."), tree);
    assertFalse(tree.contains("A connection of the comparison ended."), tree);
    assertEquals(
        scans, c.servers.calls.stream().filter(l -> l.startsWith("scan ")).count());
    assertApplied();
  }

  // A tab closed as its changes are committed leaves the commit to tell the main window.
  @Test
  void aCommitOfATabClosedMeanwhileGoesToTheNotices() throws Exception {
    var app = compared(SHOP);
    c.run(app, COMPARE);
    var gate = c.servers.hold("commit " + COPY);
    c.run(app, APPLY);
    CatalogRig.eventually(() -> c.servers.calls.contains("commit " + COPY));
    c.run(app, "frame\nkey W control\nframe\nadvance 1\nframe\n");
    gate.countDown();
    c.run(app, SETTLE);
    var notices = app.state().notices;
    assertEquals(1, notices.size(), notices.toString());
    assertEquals("store", notices.getFirst().connection());
    assertEquals(
        "Wrote 3 changes to orders_copy after its comparison closed.",
        notices.getFirst().what());
    assertFalse(notices.getFirst().failure());
    assertApplied();
  }

  @Test
  void aRowChangedMeanwhileRollsAllBack() throws Exception {
    var app = compared(SHOP);
    c.run(app, COMPARE);
    var gate = c.servers.hold("scan " + ORDERS);
    c.run(app, APPLY);
    // The writing has begun and the source is read again: a row of the target changes before
    // the target is.
    CatalogRig.eventually(
        () -> c.servers.calls.stream().filter(l -> l.equals("scan " + ORDERS)).count() == 2);
    var changed = List.of(
        row(2L, "paid", "20.000", "x"),
        row(3L, "lost", "30.000", "y"),
        row(4L, "sent", "40", "z"),
        row(5L, "gone", "50.000", "w"));
    c.servers.values(COPY, changed);
    gate.countDown();
    var tree = c.view(app, SETTLE);
    assertTrue(tree.contains("Nothing was written"), tree);
    assertTrue(tree.contains("changed while the changes were written"), tree);
    assertEquals(changed, c.servers.rowsOf(COPY));
    assertTrue(c.servers.calls.stream().noneMatch(l -> l.startsWith("commit ")));
  }

  @Test
  void aTargetThatTakesNoTransactionIsNotChanged() throws Exception {
    var app = compared(SHOP);
    c.run(app, COMPARE);
    c.servers.refuses(COPY);
    var tree = c.view(app, APPLY + SETTLE);
    assertTrue(tree.contains("cannot take the changes all or nothing"), tree);
    assertEquals(4, c.servers.rowsOf(COPY).size());
  }

  @Test
  void aStatementThatFailsInABatchRollsAllBack() throws Exception {
    var app = compared(SHOP);
    c.run(app, COMPARE);
    c.servers.fail("batch " + COPY, FakeServers.queryFailure(QueryException.Failure.OTHER));
    var tree = c.view(app, APPLY + SETTLE);
    assertTrue(tree.contains("It failed"), tree);
    assertTrue(tree.contains("the server's words for OTHER"), tree);
    assertEquals(4, c.servers.rowsOf(COPY).size());
    assertTrue(c.servers.calls.stream().noneMatch(l -> l.startsWith("commit ")));
  }

  // A failure of the source's server is checked against the source's password too, where the
  // target is of another connection with a password of its own.
  @Test
  void aFailureOfEitherSideWithholdsItsPassword() throws Exception {
    var vault = "vault.example.com";
    c.servers.serve(vault, Provider.POSTGRESQL, "16.4", """
        vault
          archive
            orders_copy
              *id: bigint
              status: text
              total: numeric(14,3)
              kept: text
        """);
    var backup = ConnectionProfile.of(Provider.POSTGRESQL)
        .withName("backup")
        .withHost(vault)
        .withDatabase("vault")
        .withUser("backup_app");
    var app = c.app(SHOP, backup);
    c.ready(app, SHOP, backup);
    app.state().rememberPassword(backup.id(), "an0ther-secret".toCharArray());
    c.run(app, START + open("store") + SETTLE + open("shop") + SETTLE + open("public") + SETTLE);
    c.run(app, open("backup") + SETTLE + open("vault") + SETTLE + open("archive") + SETTLE);
    c.run(app, menu("orders", "Data", SyncTab.COMPARE_DATA) + SETTLE);
    c.run(app, choose("backup · vault.archive.orders_copy") + SETTLE);
    c.servers.fail(
        "scan " + ORDERS,
        QueryException.of(
            QueryException.Failure.OTHER, "role shop_app with " + FakeSecrets.PASSWORD));
    var tree = c.view(app, COMPARE);
    assertTrue(tree.contains(ConnectionException.WITHHELD), tree);
    assertFalse(tree.contains(FakeSecrets.PASSWORD), tree);
  }

  // More changes than a batch holds, and more differences than are kept to show.
  @Test
  void manyChangesGoInBatchesAndTheFirstDifferencesShow() throws Exception {
    var many = new ArrayList<List<Object>>();
    for (long id = 1; id <= 1_200; id++) {
      many.add(row(id, "new", "1.00", "n"));
    }
    c.servers.values(ORDERS, many);
    c.servers.values(COPY, List.of());
    var app = compared(SHOP);
    var tree = c.view(app, COMPARE);
    assertTrue(tree.contains("1,200 rows only in the source"), tree);
    assertTrue(tree.contains("showing the first 1,000 differences of 1,200"), tree);
    var preview = c.view(app, "press role=button label=\"Review SQL…\"\nframe\nadvance 1\nframe\n");
    assertTrue(preview.contains("1,200 changes will be written to orders_copy"), preview);
    assertTrue(preview.contains("Those of the first 1,000 differences are shown."), preview);
    c.run(app, "press role=button label=\"Apply\"\nframe\nadvance 1\nframe\n" + SETTLE);
    assertEquals(1_200, c.servers.rowsOf(COPY).size());
    var batches = c.servers.linked.stream().filter(l -> l.contains(" batch ")).count();
    assertEquals(3, batches);
  }

  // A key that is not unique stops the comparison; what giving up the read said is noticed.
  @Test
  void aRepeatedKeyStopsTheComparisonAndTheReadsGiveUpIsNoticed() throws Exception {
    var many = new ArrayList<List<Object>>();
    many.add(row(1L, "new", "1.00", "n"));
    for (long id = 1; id <= 600; id++) {
      many.add(row(id, "new", "1.00", "n"));
    }
    c.servers.values(ORDERS, many);
    c.servers.failsAtGiveUp(
        "scan " + ORDERS, FakeServers.serverError(Failure.Kind.OTHER, "could not end the read"));
    var app = compared(SHOP);
    var tree = c.view(app, COMPARE);
    assertTrue(tree.contains("The rows cannot be paired"), tree);
    assertTrue(tree.contains("The key (id) is not unique in the source"), tree);
    // Told from the lane as the read is given up, behind the failure.
    CatalogRig.eventually(() -> c.servers.calls.contains("close scan " + ORDERS));
    var notices = app.state().notices;
    for (int i = 0; i < 50 && notices.isEmpty(); i++) {
      java.util.concurrent.locks.LockSupport.parkNanos(20_000_000);
      c.run(app, "await\nframe\n");
    }
    assertEquals(1, notices.size(), notices.toString());
    assertTrue(
        notices.getFirst().what().startsWith(Sync.GAVE_UP + "could not end the read"),
        notices.getFirst().what());
    assertTrue(notices.getFirst().failure());
  }

  @Test
  void cancellingTheWritingLeavesTheTargetAsItWas() throws Exception {
    var app = compared(SHOP);
    c.run(app, COMPARE);
    var gate = c.servers.hold("batch " + COPY);
    c.run(app, "press role=button label=\"Review SQL…\"\nframe\nadvance 1\nframe\n");
    c.run(app, "press role=button label=\"Apply\"\nframe\nadvance 1\nframe\n");
    CatalogRig.eventually(() -> c.servers.calls.contains("batch " + COPY));
    var cancelledTree = c.view(app, "frame\npress role=button label=\"Cancel\"\nframe\n" + SETTLE);
    gate.countDown();
    var tree = cancelledTree;
    assertTrue(tree.contains("Writing the changes was cancelled."), tree);
    assertEquals(4, c.servers.rowsOf(COPY).size());
    assertTrue(c.servers.calls.stream().noneMatch(l -> l.startsWith("commit ")));
  }

  static String where(String condition) {
    return """
        press role=textbox label="Where"
        frame
        clipboard "%s"
        key V control
        frame
        key Escape
        frame
        """.formatted(condition);
  }

  // The condition limits the rows of both tables that are read, compared and written: a row of
  // the target it leaves out is not deleted, and the script says it.
  @Test
  void aConditionLimitsTheRowsComparedAndWritten() throws Exception {
    c.servers.values(
        ORDERS + " WHERE id <= 2",
        List.of(row(1L, "new", "10.00", "a"), row(2L, "paid", "20.00", "b")));
    c.servers.values(COPY + " WHERE id <= 2", List.of(row(2L, "paid", "20.000", "x")));
    var app = compared(SHOP);
    c.run(
        app,
        where("id <= 2") + "press role=textbox label=\"Where\"\nkey Enter\nframe\n" + SETTLE
            + "frame\nframe\nsnap filtered\n");
    var tree = c.tree("filtered");
    assertTrue(tree.contains("1 row only in the source"), tree);
    assertTrue(tree.contains("0 rows only in the target"), tree);
    assertTrue(tree.contains("1 row equal"), tree);
    assertTrue(
        tree.contains("2 rows in the source, 1 row in the target where the condition holds"), tree);
    assertTrue(
        c.servers.calls.contains("scan " + ORDERS + " WHERE id <= 2"), c.servers.calls.toString());
    assertTrue(
        c.servers.calls.contains("scan " + COPY + " WHERE id <= 2"), c.servers.calls.toString());

    var file = dir.resolve("filtered.sql");
    c.run(
        app,
        "dialog \"" + file.toString().replace('\\', '/') + "\"\n"
            + "press role=button label=\"Save as script…\"\nframe\n" + SETTLE);
    var script = Files.readString(file);
    assertTrue(script.contains("-- Of their rows where id <= 2\n"), script);
    assertTrue(script.contains("INSERT INTO"), script);
    assertFalse(script.contains("DELETE FROM"), script);

    // A condition typed since is not the one applied: what was compared is.
    c.run(app, where(" AND false") + "snap typed\n");
    assertTrue(c.tree("typed").contains("Compare to take this condition"), c.tree("typed"));
    c.run(app, APPLY + SETTLE + "frame\nframe\n");
    var rows = c.servers.rowsOf(COPY);
    assertEquals(5, rows.size(), rows.toString());
    assertTrue(rows.stream().anyMatch(r -> r.getFirst().equals(1L)), rows.toString());
    assertTrue(rows.stream().anyMatch(r -> r.getFirst().equals(5L)), rows.toString());
    assertTrue(
        c.servers.calls.stream().noneMatch(l -> l.contains("AND false")),
        c.servers.calls.toString());
  }

  // A condition that would run more than a condition is refused before anything is sent.
  @Test
  void aConditionOfMoreThanOneStatementIsNotSent() throws Exception {
    var app = compared(SHOP);
    var tree = c.view(app, where("id = 1; DELETE FROM orders") + COMPARE);
    assertTrue(tree.contains("The condition was not sent"), tree);
    assertTrue(
        c.servers.calls.stream().noneMatch(l -> l.startsWith("scan ")), c.servers.calls.toString());
  }

  // The target's server makes a column's values itself: it is neither compared nor written.
  @Test
  void aColumnTheTargetGeneratesIsLeftOut() throws Exception {
    c.servers.generated(COPY, java.util.Set.of("status"), java.util.Set.of());
    var app = compared(SHOP);
    var tree = c.view(app, COMPARE + "frame\nframe\n");
    // The tree keeps the start of a long text, the note's whole is the tab's.
    var tab = app.state().syncs(null).getFirst();
    var paired = assertInstanceOf(Pairing.Paired.class, tab.found).pairing();
    assertEquals(List.of("status"), paired.generated());
    assertTrue(tree.contains("2 columns of the same name are compared"), tree);
    // Row 3 differs only in its status, which is not compared.
    assertTrue(tree.contains("0 rows different"), tree);
    assertTrue(tree.contains("3 rows equal"), tree);
    var preview = c.view(app, "press role=button label=\"Review SQL…\"\nframe\nadvance 1\nframe\n");
    assertTrue(preview.contains("INSERT INTO"), preview);
    assertFalse(preview.contains("\\\"status\\\""), preview);
  }

  // Differences beyond the first page are read anew a page at a time, and rows are chosen one by
  // one, on any page, for what is applied.
  @Test
  void pagesOfDifferencesAndRowsChosenOneByOne() throws Exception {
    var many = new ArrayList<List<Object>>();
    for (long id = 1; id <= 2_500; id++) {
      many.add(row(id, "new", "1.00", "n"));
    }
    c.servers.values(ORDERS, many);
    c.servers.values(COPY, List.of());
    var app = compared(SHOP);
    var first = c.view(app, COMPARE);
    assertTrue(first.contains("showing the first 1,000 differences of 2,500"), first);
    assertTrue(line(first, "label=\"Previous page\"").endsWith("disabled"), first);
    long scans =
        c.servers.calls.stream().filter(l -> l.equals("scan " + ORDERS)).count();

    var second =
        c.view(app, "press role=button label=\"Next page\"\nframe\n" + SETTLE + "frame\nframe\n");
    assertTrue(second.contains("showing differences 1,001 to 2,000 of 2,500"), second);
    assertEquals(
        scans + 1,
        c.servers.calls.stream().filter(l -> l.equals("scan " + ORDERS)).count());
    assertFalse(
        line(second, "role=checkbox label=\"Apply id 1001\"").contains("checked=false"), second);
    var uncheckedTree = c.view(app, "press role=checkbox label=\"Apply id 1001\"\nframe\n");
    assertTrue(
        line(uncheckedTree, "role=checkbox label=\"Apply id 1001\"").contains("checked=false"),
        uncheckedTree);

    var third =
        c.view(app, "press role=button label=\"Next page\"\nframe\n" + SETTLE + "frame\nframe\n");
    assertTrue(third.contains("showing differences 2,001 to 2,500 of 2,500"), third);
    assertTrue(line(third, "label=\"Next page\"").endsWith("disabled"), third);
    var back = c.view(
        app, "press role=button label=\"Previous page\"\nframe\n" + SETTLE + "frame\nframe\n");
    assertTrue(back.contains("showing differences 1,001 to 2,000 of 2,500"), back);
    assertTrue(line(back, "role=checkbox label=\"Apply id 1001\"").contains("checked=false"), back);

    var preview = c.view(app, "press role=button label=\"Review SQL…\"\nframe\nadvance 1\nframe\n");
    assertTrue(preview.contains("2,499 changes will be written to orders_copy"), preview);
    assertTrue(preview.contains("Those of the differences shown are shown."), preview);
    c.run(app, "press role=button label=\"Apply\"\nframe\nadvance 1\nframe\n" + SETTLE);
    var rows = c.servers.rowsOf(COPY);
    assertEquals(2_499, rows.size());
    assertFalse(rows.stream().anyMatch(r -> r.getFirst().equals(1_001L)));
  }

  // None, and one row chosen alone: that row alone is written.
  @Test
  void noneAndOneRowChosenWritesThatRowAlone() throws Exception {
    var app = compared(SHOP);
    var none = c.view(app, COMPARE + "press role=button label=\"Choose none\"\nframe\n");
    assertTrue(line(none, "label=\"Review SQL…\"").endsWith("disabled"), none);
    assertTrue(line(none, "role=checkbox label=\"Apply id 5\"").contains("checked=false"), none);
    c.run(app, "press role=checkbox label=\"Apply id 5\"\nframe\n" + APPLY + SETTLE);
    var rows = c.servers.rowsOf(COPY);
    assertEquals(3, rows.size(), rows.toString());
    assertFalse(rows.stream().anyMatch(r -> r.getFirst().equals(5L)), rows.toString());
    assertTrue(rows.contains(row(3L, "new", "30.000", "y")), rows.toString());
  }

  // A change that breaks a key of the target rolls all back and says what may cause it.
  @Test
  void aBrokenKeyRollsAllBackAndSaysWhy() throws Exception {
    var app = compared(SHOP);
    c.run(app, COMPARE);
    var connection = (java.sql.Connection) java.lang.reflect.Proxy.newProxyInstance(
        getClass().getClassLoader(),
        new Class<?>[] {java.sql.Connection.class},
        (proxy, method, args) -> method.getName().equals("isClosed") ? false : null);
    c.servers.fail(
        "batch " + COPY,
        dev.hoori.db.core.query.Query.failure(
            connection,
            Provider.POSTGRESQL,
            new java.sql.SQLException("duplicate key value violates unique constraint", "23505")));
    var tree = c.view(app, APPLY + SETTLE);
    assertTrue(tree.contains("A change broke a key or constraint of orders_copy"), tree);
    assertTrue(
        app.state().syncs(null).getFirst().problem.text().contains("swap a unique value"), tree);
    assertEquals(4, c.servers.rowsOf(COPY).size());
  }

  @Test
  void whereFieldCompletesFunctionAtFieldOffsetWithoutOverflow() throws Exception {
    var app = compared(SHOP);
    c.run(app, """
        press role=textbox label="Where"
        frame
        type "low"
        frame
        advance 1
        frame
        key Enter
        frame
        """);
    var tab = app.state().syncs(null).getFirst();
    assertEquals("lower()", tab.where);
    assertEquals("lower(".length(), tab.whereCaret);
  }
}
