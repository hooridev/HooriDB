package dev.hoori.db.app;

import static dev.hoori.db.app.CatalogTreeTest.INVENTORY;
import static dev.hoori.db.app.CatalogTreeTest.PG;
import static dev.hoori.db.app.CatalogTreeTest.SETTLE;
import static dev.hoori.db.app.CatalogTreeTest.SHOP;
import static dev.hoori.db.app.CatalogTreeTest.START;
import static dev.hoori.db.app.CatalogTreeTest.open;
import static dev.hoori.db.app.ConnectionsTest.line;
import static dev.hoori.db.app.FoldersTest.folder;
import static dev.hoori.db.app.TableTabTest.tabs;
import static dev.hoori.db.app.WorkspaceQueriesTest.query;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.rethinkj.ui.App;
import com.rethinkj.ui.Key;
import com.rethinkj.ui.Script;
import com.rethinkj.ui.kit.Menu;
import com.rethinkj.ui.window.Windows;
import dev.hoori.db.core.catalog.CatalogException;
import dev.hoori.db.core.catalog.Database;
import dev.hoori.db.core.catalog.Schema;
import dev.hoori.db.core.connection.Color;
import dev.hoori.db.core.connection.ConnectionProfile;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.connection.Workspace;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** The command palette, Go to table and the shortcuts: everything from the keyboard. */
class PaletteTest {

  private static final Pattern LABEL = Pattern.compile("label=\"([^\"]*)\"");

  @TempDir
  Path dir;

  final CatalogTreeTest c = new CatalogTreeTest();

  @BeforeEach
  void setUp() throws Exception {
    c.dir = dir;
    c.setUp();
  }

  @AfterEach
  void tearDown() throws Exception {
    c.tearDown();
  }

  /** After a key that opens or closes an overlay. */
  static final String SHOWN = "frame\nadvance 1\nframe\n";

  static final String PALETTE = "key P control shift\n" + SHOWN;
  static final String GO_TO = "key P control\n" + SHOWN;

  /** The app with shop's public schema and inventory's database read in the tree. */
  App<State> connected() throws Exception {
    return connected(SHOP, INVENTORY);
  }

  App<State> connected(ConnectionProfile shop, ConnectionProfile inventory) throws Exception {
    var app = c.app(shop, inventory);
    c.ready(app, shop, inventory);
    c.run(
        app,
        START + open("shop-prod") + SETTLE + open("shop") + SETTLE + open("public") + SETTLE
            + open("inventory") + SETTLE + "key ArrowDown\nkey ArrowRight\nframe\n" + SETTLE);
    return app;
  }

  /** The palette's options, in order. */
  static List<String> options(String tree) {
    return tree.lines()
        .filter(l -> l.contains("role=option"))
        .map(l -> LABEL.matcher(l).results().map(r -> r.group(1)).findFirst().orElse(l))
        .toList();
  }

  /** The lines of the option with the label, to the next option. */
  static String option(String tree, String label) {
    return ConnectionsTest.after(tree, "role=option label=\"" + label + "\"");
  }

  @Test
  void theRankPutsTheNameItsStartWordsInitialsAndTheRestInThatOrder() {
    assertEquals(0, GoTo.rank("orders", "orders"));
    assertEquals(1, GoTo.rank("orders", "ord"));
    assertEquals(2, GoTo.rank("order_items", "item"));
    assertEquals(2, GoTo.rank("OrderItems", "items"));
    assertEquals(3, GoTo.rank("order_items", "oi"));
    assertEquals(3, GoTo.rank("OrderItems", "oi"));
    assertEquals(4, GoTo.rank("customers", "tom"));
    assertEquals(-1, GoTo.rank("customers", "oi"));
    assertEquals(0, GoTo.rank("customers", ""));
    // Lower-casing İ makes two characters of one: positions are those of the name as it is.
    assertEquals(3, GoTo.rank("İ_Order", "io"));
    assertEquals(2, GoTo.rank("İ_Order", "ord"));
    assertEquals(1, GoTo.rank("İ_Order", "i"));
  }

  @Test
  void thePaletteListsTheMenusCommandsWithTheirShortcutsAndRunsOne() throws Exception {
    var app = c.app(SHOP);
    c.run(app, START + PALETTE + "snap open\n");
    var open = c.tree("open");
    assertTrue(line(open, "role=dialog").contains("label=\"Command palette\""), open);
    var all = options(open);
    assertTrue(
        all.containsAll(List.of(
            "File: New connection…",
            "File: New folder…",
            "File: New console",
            "File: Server monitor",
            "File: Export data…",
            "File: Import data…",
            "File: Copy tables…",
            "File: Run SQL file…",
            "File: Find…",
            // The rows that fit: the rest of File's, View's, Go's and Help's come after.
            "File: Export to SQL…")),
        all.toString());
    for (var removed : List.of(
        "View: System theme",
        "View: Light theme",
        "View: Dark theme",
        "Help: Stable updates",
        "Help: Nightly updates")) {
      assertFalse(all.contains(removed), all.toString());
    }
    // Disabled in the menu, disabled here: no tab is open, nothing is selected for a console, and
    // no connection is open to find in.
    assertTrue(line(open, "label=\"File: New console\"").contains("disabled"), open);
    assertTrue(line(open, "label=\"File: Server monitor\"").contains("disabled"), open);
    assertTrue(line(open, "label=\"File: Run SQL file…\"").contains("disabled"), open);
    assertTrue(line(open, "label=\"File: Find…\"").contains("disabled"), open);
    assertTrue(line(open, "label=\"File: Export to SQL…\"").contains("disabled"), open);
    c.run(
        app,
        "type \"theme\"\nframe\nsnap no-theme\n"
            + "key A control\ntype \"updates\"\nframe\nsnap no-updates\n"
            + "key A control\ntype \"go to table\"\nframe\nsnap go\n"
            + "key A control\ntype \"command pal\"\nframe\nsnap palette-row\n"
            + "key A control\ntype \"close tab\"\nframe\nsnap close-row\n"
            + "key A control\ntype \"settings\"\nframe\nsnap settings-row\n"
            + "key A control\ntype \"new view\"\nframe\nsnap new-view-row\n"
            + "key A control\ntype \"view definition\"\nframe\nsnap definition-row\n"
            + "key A control\ntype \"statement l\"\nframe\nsnap log\nkey Enter\n" + SHOWN
            + "snap ran\n");
    assertTrue(option(c.tree("go"), "Go: Go to table…").contains("\"Ctrl+P\""), c.tree("go"));
    assertTrue(
        option(c.tree("palette-row"), "View: Command palette…").contains("\"Ctrl+Shift+P\""),
        c.tree("palette-row"));
    assertTrue(
        option(c.tree("settings-row"), "File: Settings…").contains("\"Ctrl+,\""),
        c.tree("settings-row"));
    // Disabled in the menu, disabled here: no tab is open, and nothing is selected.
    assertTrue(
        line(c.tree("new-view-row"), "label=\"File: New view…\"").contains("disabled"),
        c.tree("new-view-row"));
    assertTrue(
        line(c.tree("definition-row"), "label=\"File: View definition\"").contains("disabled"),
        c.tree("definition-row"));
    assertTrue(
        line(c.tree("close-row"), "label=\"File: Close tab\"").contains("disabled"),
        c.tree("close-row"));
    assertFalse(
        line(c.tree("log"), "label=\"View: Statement log\"").contains("disabled"), c.tree("log"));
    assertEquals(List.of(), options(c.tree("no-theme")), c.tree("no-theme"));
    assertEquals(List.of(), options(c.tree("no-updates")), c.tree("no-updates"));
    assertTrue(app.state().statements.panel.open());
    assertFalse(c.tree("ran").contains("label=\"Command palette\""), c.tree("ran"));
  }

  @Test
  void theViewMenuOpensThePaletteAndShowsItsKeys() throws Exception {
    var app = c.app(SHOP);
    c.run(
        app,
        START + "press #main-menu\nframe\nadvance 1\nframe\npress role=menuitem label=\"Go\"\n"
            + SHOWN + "snap go\n"
            + "press role=menuitem label=\"View\"\n"
            + SHOWN
            + "press role=menuitem label=\"Command palette…\"\n" + SHOWN + "snap palette\n");
    var go = c.tree("go");
    assertTrue(line(go, "role=menuitem label=\"Next tab\"").contains("disabled"), go);
    // Of its two keys, the first shows, in the platform's words: "Ctrl+PgDn" on Windows.
    var next = ConnectionsTest.after(go, "role=menuitem label=\"Next tab\"");
    next = next.substring(0, next.indexOf("role=menuitem label=\"Previous tab\""));
    var pageDown = Menu.shortcutText(new Key("PageDown", Key.CONTROL, false));
    assertTrue(next.contains("\"" + pageDown + "\"") && !next.contains("Ctrl+Tab"), next);
    assertTrue(
        ConnectionsTest.after(go, "role=menuitem label=\"Workspace\"").contains("\"Ctrl+0\""), go);
    var palette = c.tree("palette");
    assertTrue(line(palette, "role=dialog").contains("label=\"Command palette\""), palette);
    assertTrue(line(palette, "role=textbox").contains("focused"), palette);
  }

  @Test
  void movingThroughPreviewsUsesOnlyColumnsAlreadyReadAndKeepsTheSearchFocused() throws Exception {
    var app = connected();
    c.run(app, TableTabTest.table("orders") + SETTLE);
    var before = List.copyOf(c.servers.calls);
    c.run(app, GO_TO + """
        type "ord"
        frame
        frame
        snap known
        key ArrowDown
        frame
        snap unknown
        size 480 400
        frame
        frame
        snap narrow
        key Escape
        frame
        """ + SETTLE);
    String known = c.tree("known");
    assertTrue(known.contains("#preview"), known);
    assertTrue(known.substring(known.indexOf("#preview")).contains("customer_id"), known);
    var unknown = c.tree("unknown");
    assertTrue(unknown.contains("Open to load columns"), unknown);
    assertTrue(focused(unknown).contains("role=textbox"));
    assertFalse(c.tree("narrow").contains("#preview"));
    assertEquals(before, c.servers.calls);
  }

  @Test
  void savedDiagramPreviewShowsTheTargetWithoutOpeningAConnection() throws Exception {
    var diagram = new Workspace.Diagram(
        java.util.UUID.randomUUID(),
        "Example",
        SHOP.id(),
        "shop",
        "public",
        "orders",
        1,
        java.util.Map.of(),
        Workspace.Diagram.Mode.ALL,
        java.util.Map.of());
    var app = c.app(new Workspace(List.of(SHOP, diagram)));
    c.run(app, START + GO_TO + "type \"Example\"\nframe\nframe\nsnap saved\n");
    var saved = c.tree("saved");
    assertTrue(saved.contains("shop.public.orders"), saved);
    assertTrue(saved.contains("Depth 1"), saved);
    assertTrue(c.servers.calls.isEmpty(), c.servers.calls.toString());
  }

  @Test
  void atOrdFindsOrdersFirstAndEnterOpensItsTab() throws Exception {
    var app = connected();
    c.run(
        app,
        GO_TO + "type \"ord\"\nframe\nsnap found\nkey Enter\n" + SHOWN + SETTLE + "snap end\n");
    var found = c.tree("found");
    assertEquals(List.of("orders", "order_totals"), options(found).subList(0, 2), found);
    assertTrue(option(found, "orders").contains("\"shop-prod · shop · public\""), found);
    assertTrue(line(found, "role=option label=\"orders\"").contains("selected"), found);
    assertEquals("orders", tabs(c.tree("end")));
    assertFalse(c.tree("end").contains("label=\"Command palette\""));
  }

  @Test
  void withoutAtTypingATableNameListsItAfterCommandsAndEnterOpensItsTab() throws Exception {
    var app = connected();
    c.run(
        app,
        PALETTE + "snap blank\ntype \"st\"\nframe\nsnap mixed\n"
            + "key A control\ntype \"orders\"\nframe\nsnap found\nkey Enter\n" + SHOWN + SETTLE
            + "snap end\n");
    var blank = c.tree("blank");
    assertFalse(options(blank).contains("orders"), blank);
    assertFalse(blank.contains(GoTo.GROUP), blank);
    var mixed = c.tree("mixed");
    var both = options(mixed);
    int command = both.indexOf("View: Statement log");
    int table = both.indexOf("stock");
    assertTrue(command >= 0 && table > command, mixed);
    assertTrue(mixed.contains("role=group label=\"" + GoTo.GROUP + "\""), mixed);
    assertFalse(mixed.contains(GoTo.UNREAD), mixed);
    var found = c.tree("found");
    // And after it a search for the text in the database selected in the tree.
    assertEquals(List.of("orders", "Find “orders” in inventory"), options(found), found);
    assertFalse(found.contains(GoTo.UNREAD), found);
    assertEquals("orders", tabs(c.tree("end")));
    assertFalse(c.tree("end").contains("label=\"Command palette\""));
  }

  @Test
  void aSecondConnectionsTableIsFoundAndOpened() throws Exception {
    var app = connected();
    c.run(app, GO_TO + "type \"st\"\nframe\nsnap found\n");
    var found = c.tree("found");
    var all = options(found);
    // Its start, then a word's start, then anywhere: of both connections.
    assertEquals("stock", all.get(0), found);
    assertEquals("low_stock", all.get(1), found);
    assertTrue(all.contains("customers"), found);
    assertTrue(option(found, "stock").contains("\"inventory · inventory\""), found);
    c.run(app, "key Enter\n" + SHOWN + SETTLE + "snap end\n");
    assertEquals("stock", tabs(c.tree("end")));
    assertEquals(INVENTORY.id(), app.state().tables(null).getFirst().id);
  }

  @Test
  void aDatabaseNotReadYetSaysSoAndIsReadWhenChosen() throws Exception {
    var app = connected();
    var held = c.servers.hold("all tables " + PG + "/analytics");
    c.run(app, GO_TO + "type \"ev\"\nframe\nsnap unread\n");
    var unread = c.tree("unread");
    assertTrue(unread.contains("role=group label=\"" + GoTo.UNREAD + "\""), unread);
    assertTrue(
        option(unread, "analytics").contains("\"shop-prod · choose to read its tables\""), unread);
    assertTrue(option(unread, "postgres").contains("choose to read its tables"), unread);
    assertFalse(options(unread).contains("events"), unread);
    // The system's databases need no word.
    assertFalse(options(unread).contains("template0"), unread);
    c.run(app, "press role=option label=\"analytics\"\n" + SHOWN + "snap reading\n");
    var reading = c.tree("reading");
    assertTrue(line(reading, "role=dialog").contains("label=\"Command palette\""), reading);
    assertTrue(option(reading, "analytics").contains("reading its tables…"), reading);
    assertTrue(option(reading, "analytics").contains("label=\"Reading\""), "it waits: " + reading);
    assertTrue(line(reading, "role=option label=\"analytics\"").contains("disabled"), reading);
    held.countDown();
    c.run(app, SETTLE + "snap read\n");
    var read = c.tree("read");
    assertEquals("events", options(read).getFirst(), read);
    assertTrue(option(read, "events").contains("\"shop-prod · analytics · tracking\""), read);
    assertFalse(options(read).contains("analytics"), read);
    // The tree did not open it.
    assertFalse(
        app.state().catalog.open.stream().anyMatch(n -> n.toString().contains("analytics")));
    c.run(app, "press role=option label=\"events\"\n" + SHOWN + SETTLE + "snap end\n");
    assertEquals("events", tabs(c.tree("end")));
  }

  @Test
  void aPressOnAnEntryThatKeepsThePaletteOpenLeavesTheKeysToItsFieldAndEscapeClosesIt()
      throws Exception {
    var app = connected();
    var held = c.servers.hold("all tables " + PG + "/analytics");
    c.run(
        app,
        GO_TO + "type \"ev\"\nframe\npress role=option label=\"analytics\"\n" + SHOWN
            + "snap pressed\nkey Escape\n" + SHOWN + "snap closed\n");
    var pressed = c.tree("pressed");
    assertTrue(option(pressed, "analytics").contains("reading its tables…"), pressed);
    assertTrue(focused(pressed).contains("role=textbox"), focused(pressed));
    assertFalse(c.tree("closed").contains("label=\"Command palette\""), c.tree("closed"));
    held.countDown();
    c.run(app, SETTLE);
  }

  @Test
  void withoutAnOpenConnectionThePaletteSaysWhereTablesComeFrom() throws Exception {
    var app = c.app(SHOP);
    c.run(app, START + GO_TO + "snap none\n");
    var none = c.tree("none");
    assertTrue(line(none, "label=\"No connection is open\"").contains("disabled"), none);
    assertTrue(none.contains("\"Open one in the tree to find its tables\""), none);
  }

  @Test
  void theShortcutsOpenCloseAndGoThroughTheTabsAndMoveTheFocus() throws Exception {
    var app = connected();
    c.run(
        app,
        "press role=treeitem label=\"shop-prod\"\nframe\nkey N control\nframe\nsnap console\n"
            + "key W control\nframe\nsnap closed\n"
            + GO_TO + "type \"orders\"\nframe\nkey Enter\n" + SHOWN + SETTLE
            + GO_TO + "type \"customers\"\nframe\nkey Enter\n" + SHOWN + SETTLE
            + GO_TO + "type \"items\"\nframe\nkey Enter\n" + SHOWN + SETTLE + "snap three\n"
            + "key PageDown control\nframe\nsnap next\n"
            + "key PageUp control\nframe\nsnap previous\n"
            + "key Tab control\nframe\nsnap tab\n"
            + "key 1 control\nframe\nsnap content\n"
            + "key 0 control\nframe\nsnap tree\n"
            + "key PageDown control\nframe\nsnap from-tree\n"
            + PALETTE + "type \"tab content\"\nframe\nkey Enter\n" + SHOWN + "snap from-palette\n");
    assertTrue(tabs(c.tree("console")).startsWith("shop-prod: shop"), c.tree("console"));
    assertEquals("", tabs(c.tree("closed")));
    assertEquals("orders,customers,items", tabs(c.tree("three")));
    assertEquals("items", active(c.tree("three")));
    assertEquals("orders", active(c.tree("next")));
    assertEquals("items", active(c.tree("previous")));
    assertEquals("orders", active(c.tree("tab")));
    var content = c.tree("content");
    assertTrue(
        focused(content).contains("#grid") || focused(content).contains("role=grid"),
        focused(content));
    var tree = c.tree("tree");
    assertTrue(focused(tree).contains("role=tree "), focused(tree));
    // From the tree too, once: the kit's tabs take the key before the menu's item.
    assertEquals("customers", active(c.tree("from-tree")));
    var fromPalette = c.tree("from-palette");
    assertTrue(focused(fromPalette).contains("role=grid"), focused(fromPalette));
  }

  @Test
  void controlOneGoesBackToWhereTheFocusWasInAConsole() throws Exception {
    var app = connected();
    c.run(
        app,
        "press role=treeitem label=\"shop-prod\"\nframe\nkey N control\nframe\n" + SETTLE
            + "snap new\nfocus role=button label=\"History\" in #console-actions\nframe\nkey 0 control\nframe\nsnap tree\n"
            + "key 1 control\nframe\nsnap back\n");
    assertTrue(focused(c.tree("new")).contains("#sql"), focused(c.tree("new")));
    assertTrue(focused(c.tree("tree")).contains("role=tree "), focused(c.tree("tree")));
    assertTrue(focused(c.tree("back")).contains("label=\"History\""), focused(c.tree("back")));
  }

  @Test
  void controlOneOnATableTabThatNeverHadTheFocusGoesToItsGrid() throws Exception {
    var app = connected();
    c.run(
        app,
        "press role=treeitem label=\"orders\"\nkey Enter\nframe\n" + SETTLE + "snap opened\n"
            + "key 1 control\nframe\nsnap content\n");
    assertTrue(focused(c.tree("opened")).contains("role=tree "), focused(c.tree("opened")));
    assertTrue(focused(c.tree("content")).contains("role=grid"), focused(c.tree("content")));
  }

  @Test
  void goToATableFromAnotherFocusesItsGridOnceItIsBuiltAndControlOneGoesBackToItsLastPlace()
      throws Exception {
    var app = connected();
    var columns = "columns " + PG + "/shop.public.customers";
    var held = c.servers.hold(columns);
    c.run(
        app,
        GO_TO + "type \"orders\"\nframe\nkey Enter\n" + SHOWN + SETTLE + "snap orders\n" + GO_TO
            + "type \"customers\"\nframe\nkey Enter\n" + SHOWN + "snap waiting\n");
    assertTrue(focused(c.tree("orders")).contains("role=grid"), focused(c.tree("orders")));
    var waiting = c.tree("waiting");
    assertEquals("customers", active(waiting));
    assertFalse(focused(waiting).contains("role=grid"), focused(waiting));
    // Control+1 while the grid is still missing: it takes the focus once it is built.
    c.run(app, "key 0 control\nframe\nkey 1 control\nframe\nsnap still\n");
    assertFalse(focused(c.tree("still")).contains("role=tree "), focused(c.tree("still")));
    held.countDown();
    c.run(app, SETTLE + "frame\nsnap built\n");
    var built = c.tree("built");
    assertTrue(line(built, "role=grid").contains("customers"), built);
    assertTrue(focused(built).contains("role=grid"), focused(built));
    // Where the focus was last in the tab, not its grid.
    c.run(app, """
            focus role=button label="Refresh"
            frame
            key 0 control
            frame
            snap tree
            key 1 control
            frame
            snap back
            """);
    assertTrue(focused(c.tree("tree")).contains("role=tree "), focused(c.tree("tree")));
    assertTrue(focused(c.tree("back")).contains("label=\"Refresh\""), focused(c.tree("back")));
  }

  @Test
  void goToATableOpenBehindAConsoleFocusesItsGrid() throws Exception {
    var app = connected();
    c.run(
        app,
        "press role=treeitem label=\"orders\"\nkey Enter\nframe\n" + SETTLE
            + "key N control\nframe\n" + SETTLE + "snap console\n"
            + GO_TO + "type \"orders\"\nframe\nkey Enter\n" + SHOWN + "snap end\n");
    assertTrue(focused(c.tree("console")).contains("#sql"), focused(c.tree("console")));
    var end = c.tree("end");
    assertEquals("orders", active(end));
    assertTrue(focused(end).contains("role=grid"), focused(end));
  }

  @Test
  void aTabsKeyClosesTheMenuOpenInTheBarAndThenActs() throws Exception {
    var app = connected();
    var go =
        "press #main-menu\nframe\nadvance 1\nframe\npress role=menuitem label=\"Go\"\n" + SHOWN;
    c.run(
        app,
        GO_TO + "type \"orders\"\nframe\nkey Enter\n" + SHOWN + SETTLE
            + GO_TO + "type \"customers\"\nframe\nkey Enter\n" + SHOWN + SETTLE
            + go + "snap open\nkey PageDown control\n" + SHOWN + "snap next\n"
            + go + "key W control\n" + SHOWN + SETTLE + "snap closed\n");
    assertTrue(c.tree("open").contains("role=menu "), c.tree("open"));
    var next = c.tree("next");
    assertEquals("orders", active(next));
    assertFalse(next.contains("role=menu "), next);
    assertFalse(focused(next).contains("role=menuitem"), focused(next));
    var closed = c.tree("closed");
    assertEquals("customers", tabs(closed));
    assertFalse(closed.contains("role=menu "), closed);
  }

  @Test
  void aPaletteClosedWhileItReadsAndOpenedWithOtherTextStartsAfresh() throws Exception {
    var app = connected();
    var key = "all tables " + PG + "/analytics";
    var held = c.servers.hold(key);
    c.run(app, GO_TO + "type \"ev\"\nframe\npress role=option label=\"analytics\"\n" + SHOWN);
    CatalogTreeTest.eventually(() -> c.servers.calls.contains(key));
    c.run(app, "key Escape\n" + SHOWN + GO_TO + "type \"ord\"\nframe\nsnap again\n");
    CatalogTreeTest.eventually(() -> c.servers.interrupted.contains(key));
    held.countDown();
    c.run(app, SETTLE + "snap after\n");
    for (var snap : List.of("again", "after")) {
      var tree = c.tree(snap);
      assertEquals(List.of("orders", "order_totals"), options(tree).subList(0, 2), tree);
      assertTrue(line(tree, "role=option label=\"orders\"").contains("selected"), tree);
      assertTrue(option(tree, "analytics").contains("choose to read its tables"), tree);
      assertFalse(options(tree).contains("events"), tree);
    }
  }

  @Test
  void aDialogOpeningOverThePaletteClosesItAndStopsItsRead() throws Exception {
    var app = torn();
    var key = "all tables " + PG + "/analytics";
    var held = c.servers.hold(key);
    c.run(
        app,
        "window main\n" + GO_TO + "type \"ev\"\nframe\npress role=option label=\"analytics\"\n"
            + SHOWN);
    CatalogTreeTest.eventually(() -> c.servers.calls.contains(key));
    c.run(
        app,
        "window \"customers\"\n" + PALETTE + "type \"new connection\"\nframe\nkey Enter\n" + SHOWN
            + "window main\nframe\n" + SHOWN + "snap main\n");
    var main = c.tree("main");
    assertTrue(main.contains("role=dialog label=\"New connection\""), main);
    assertFalse(app.state().palette(app.state().tabs.main().active()).isOpen());
    CatalogTreeTest.eventually(() -> c.servers.interrupted.contains(key));
    held.countDown();
    c.run(app, "key Escape\n" + SHOWN + SETTLE + GO_TO + "type \"ev\"\nframe\nsnap after\n");
    assertTrue(option(c.tree("after"), "analytics").contains("choose to read its tables"));
  }

  @Test
  void typingInTheTreeFindsANodeAndLeavesItsKeysAlone() throws Exception {
    var app = connected();
    c.run(
        app,
        "press role=treeitem label=\"shop-prod\"\nframe\ntype \"ord\"\nframe\nsnap ord\n"
            + "advance 2\ntype \"c\"\nframe\nsnap anew\n"
            + "advance 2\ntype \"ord\"\nframe\nkey Enter\n" + SETTLE + "snap opened\n"
            + "key F10 shift\n" + SHOWN + "snap menu\nkey Escape\n" + SHOWN
            + "key N control\nframe\n" + SETTLE + "snap console\n");
    var ord = c.tree("ord");
    assertTrue(line(ord, "role=treeitem label=\"orders\"").contains("selected"), ord);
    // A second later the search starts anew: c alone, not ordc.
    var anew = c.tree("anew");
    assertTrue(line(anew, "role=treeitem label=\"customers\"").contains("selected"), anew);
    // Enter still opens the node found, once; the context menu key and Control+N still act.
    assertEquals("orders", tabs(c.tree("opened")));
    assertTrue(focused(c.tree("opened")).contains("role=tree "), focused(c.tree("opened")));
    assertTrue(c.tree("menu").contains("role=menu"), c.tree("menu"));
    assertEquals(1, app.state().consoles(null).size());
  }

  @Test
  void thePaletteAndItsKeysInATornOffWindowActOnItsTabs() throws Exception {
    var app = connected();
    c.run(
        app,
        GO_TO + "type \"orders\"\nframe\nkey Enter\n" + SHOWN + SETTLE
            + GO_TO + "type \"customers\"\nframe\nkey Enter\n" + SHOWN + SETTLE
            + "press #tab-1 right\n" + SHOWN
            + "press role=menuitem label=\"Move to new window\"\n" + SHOWN
            + "window \"customers\"\n" + GO_TO + "type \"order_t\"\nframe\nkey Enter\n" + SHOWN
            + SETTLE + "snap torn\n");
    assertEquals("orders", tabs(c.tree("torn")));
    assertEquals("customers,order_totals", tabs(c.tree("customers-torn")));
    c.run(app, "key PageUp control\nframe\nsnap back\nkey Tab control\nframe\nsnap on\n");
    assertEquals("customers", active(c.tree("customers-back")));
    assertEquals("order_totals", active(c.tree("customers-on")));
    c.run(app, "key W control\nframe\n" + SETTLE + "snap closed\n");
    assertEquals("orders", tabs(c.tree("closed")));
    assertEquals("customers", tabs(c.tree("customers-closed")));
    // Go's Workspace comes after the rows that fit, so it is searched for.
    c.run(app, PALETTE + "type \"workspace\"\nframe\nsnap palette\n");
    var palette = c.tree("customers-palette");
    assertTrue(line(palette, "role=dialog").contains("label=\"Command palette\""), palette);
    assertTrue(line(palette, "label=\"Go: Workspace\"").contains("disabled"), palette);
    assertFalse(c.tree("palette").contains("label=\"Command palette\""), "not in the main window");
    c.run(
        app,
        "key Escape\n" + SHOWN + PALETTE + "type \"close tab\"\nframe\nkey Enter\n" + SHOWN
            + SETTLE);
    assertEquals(1, app.windows().all().size(), "its window closed with its last tab");
    assertEquals(
        List.of("orders"),
        app.state().tables(null).stream().map(x -> x.table.name()).toList());
  }

  /** Orders and customers open in the main window, customers then moved to a window of its own. */
  App<State> torn() throws Exception {
    var app = connected();
    c.run(
        app,
        GO_TO + "type \"orders\"\nframe\nkey Enter\n" + SHOWN + SETTLE
            + GO_TO + "type \"customers\"\nframe\nkey Enter\n" + SHOWN + SETTLE
            + "press #tab-1 right\n" + SHOWN
            + "press role=menuitem label=\"Move to new window\"\n" + SHOWN);
    return app;
  }

  @Test
  void aCommandThatOpensADialogWaitsForTheOneOpenInTheMainWindowFromEveryWindow() throws Exception {
    var app = torn();
    c.run(
        app,
        ConnectionsTest.ADD_CONNECTION + SHOWN
            + "press role=textbox label=\"Name\"\ntype \"half done\"\nframe\n"
            // About comes after the rows that fit: found by its name.
            + "window \"customers\"\n" + PALETTE + "type \"about\"\nframe\nsnap all\n"
            + "key A control\ntype \"new connection\"\nframe\n"
            + "snap asked\nkey Enter\n" + SHOWN + "window main\nframe\nsnap main\n");
    var dialog = app.state().dialogs.dialog;
    var asked = c.tree("customers-asked");
    assertTrue(line(asked, "label=\"File: New connection…\"").contains("disabled"), asked);
    var all = c.tree("customers-all");
    assertTrue(line(all, "label=\"Help: About HooriDB\"").contains("disabled"), all);
    assertTrue(c.tree("main").contains("\"half done\""), "the dialog is as it was");
    assertSame(dialog, app.state().dialogs.dialog);
  }

  @ParameterizedTest
  @ValueSource(strings = {"New connection", "About HooriDB"})
  void aDialogOfTheMainWindowChosenInAnotherBringsTheMainWindowForward(String title)
      throws Exception {
    var app = torn();
    var main = app.windows().of(app);
    c.run(app, "window \"customers\"\nframe\n");
    assertTrue(atTheOther(app) != main, "the other lies on top");
    c.run(
        app,
        PALETTE + "type \"" + title.toLowerCase(java.util.Locale.ROOT) + "\"\nframe\nkey Enter\n"
            + SHOWN + SETTLE + "window main\nframe\nsnap main\n");
    assertSame(main, atTheOther(app), "the main window is on top");
    var tree = c.tree("main");
    assertTrue(line(tree, "role=dialog").contains("label=\"" + title + "\""), tree);
  }

  @ParameterizedTest
  @ValueSource(strings = {"History", "Confirmation"})
  void whatTheMainWindowsConsoleAsksHoldsBackTheMainWindowsDialogsInAnother(String asking)
      throws Exception {
    var app = torn();
    c.run(
        app,
        CatalogTreeTest.menu("shop-prod", "New console") + SETTLE
            + (asking.equals("History")
                ? ConsoleHistoryTest.HISTORY
                : ConsoleTest.type(ConsoleConfirmationTest.WIPE) + ConsoleTest.RUN + SHOWN)
            + "window \"customers\"\n" + PALETTE + "snap palette\n"
            // About comes after the rows that fit: found by its name.
            + "type \"About\"\nframe\nsnap about\nwindow main\nframe\nsnap main\n");
    var palette = c.tree("customers-palette");
    assertTrue(line(palette, "label=\"File: New connection…\"").contains("disabled"), palette);
    var about = c.tree("customers-about");
    assertTrue(line(about, "label=\"Help: About HooriDB\"").contains("disabled"), about);
    var main = c.tree("main");
    assertTrue(
        line(main, "role=dialog")
            .contains(asking.equals("History") ? "History of shop-prod" : "Update every row?"),
        main);
  }

  @Test
  void twoConnectionsOfOneNameAreToldApartAndEnterOpensTheChosenOnesTable() throws Exception {
    var first = SHOP.withName("local");
    var second = ConnectionProfile.of(Provider.POSTGRESQL)
        .withName("local")
        .withHost(PG)
        .withDatabase("shop")
        .withUser("shop_app");
    var app = c.app(first, second);
    c.ready(app, first, second);
    c.run(app, START);
    var s = app.state();
    for (var p : List.of(first, second)) {
      var db = new Node.OfDatabase(p.id(), new Database("shop", false));
      s.catalog.toggle(s, new Node.Connection(p.id()), true);
      c.run(app, SETTLE);
      s.catalog.toggle(s, db, true);
      c.run(app, SETTLE);
      s.catalog.toggle(
          s, new Node.OfSchema(p.id(), new Schema(db.database(), "public", false)), true);
      c.run(app, SETTLE);
    }
    c.run(
        app,
        GO_TO + "type \"orders\"\nframe\nkey ArrowDown\nframe\nframe\nsnap chosen\n" + "key Enter\n"
            + SHOWN + SETTLE);
    var chosen = c.tree("chosen");
    var orders =
        chosen.lines().filter(l -> l.contains("role=option label=\"orders\"")).toList();
    assertEquals(2, orders.size(), chosen);
    assertTrue(orders.get(1).contains("selected"), "the second stays chosen: " + chosen);
    assertTrue(chosen.contains("\"local (1) · shop · public\""), chosen);
    assertTrue(chosen.contains("\"local (2) · shop · public\""), chosen);
    assertEquals(second.id(), s.tables(null).getFirst().id);
  }

  @Test
  void aConnectionIsCalledByItsServerWhereThatTellsItApart() {
    var here = SHOP.withName("local");
    var there = SHOP.withName("local").withHost("other.example.com");
    var alone = INVENTORY;
    var all = List.of(here, there, alone);
    assertEquals("local (shop_app@" + PG + ":5432)", GoTo.label(here, all));
    assertEquals("local (shop_app@other.example.com:5432)", GoTo.label(there, all));
    assertEquals("inventory", GoTo.label(alone, all));
  }

  @Test
  void closingThePaletteStopsWhatItBeganReadingAndLeavesTheTreesReads() throws Exception {
    var app = connected();
    var held = c.servers.hold("columns " + PG + "/shop.public.orders");
    c.run(app, open("orders"));
    CatalogTreeTest.eventually(
        () -> c.servers.calls.contains("columns " + PG + "/shop.public.orders"));
    // Shop's sales schema is not read: its scan waits behind the held read, on the same lane.
    c.run(
        app,
        GO_TO + "type \"inv\"\nframe\npress role=option label=\"shop\"\n" + SHOWN
            + "snap reading\nkey Escape\n" + SHOWN + open("customers"));
    assertTrue(option(c.tree("reading"), "shop").contains("reading its tables…"));
    held.countDown();
    c.run(app, SETTLE + GO_TO + "type \"inv\"\nframe\nsnap after\n");
    assertFalse(c.servers.calls.contains("all tables " + PG + "/shop"), c.servers.calls.toString());
    assertTrue(c.servers.done.contains("columns " + PG + "/shop.public.orders"));
    assertTrue(c.servers.done.contains("columns " + PG + "/shop.public.customers"));
    var after = c.tree("after");
    assertTrue(option(after, "shop").contains("choose to read its tables"), after);
    assertFalse(options(after).contains("invoices"), after);
  }

  @Test
  void whatThePaletteReadsWaitsBehindWhatTheTreeAsksFor() throws Exception {
    var app = torn();
    var held = c.servers.hold("columns " + PG + "/shop.public.orders");
    c.run(app, "window main\n" + open("orders"));
    CatalogTreeTest.eventually(
        () -> c.servers.calls.contains("columns " + PG + "/shop.public.orders"));
    // The palette of the other window stays open while the tree is used.
    c.run(
        app,
        "window \"customers\"\n" + GO_TO + "type \"inv\"\nframe\n"
            + "press role=option label=\"shop\"\n" + SHOWN + "window main\n"
            + open("order_totals"));
    held.countDown();
    c.run(app, SETTLE + "window \"customers\"\nframe\nsnap found\n");
    var calls = c.servers.calls;
    int tree = calls.indexOf("columns " + PG + "/shop.public.order_totals");
    int palette = calls.indexOf("all tables " + PG + "/shop");
    assertTrue(tree >= 0 && palette > tree, calls.toString());
    assertTrue(options(c.tree("customers-found")).contains("invoices"), c.tree("customers-found"));
  }

  @Test
  void aReadThePaletteBeganThatFailsSaysSoThereAndIsOfferedAgain() throws Exception {
    var app = connected();
    var key = "all tables " + PG + "/analytics";
    c.servers.fail(key, FakeServers.notRead(CatalogException.Failure.ACCESS_DENIED));
    c.run(
        app,
        GO_TO + "type \"ev\"\nframe\npress role=option label=\"analytics\"\n" + SHOWN + SETTLE
            + "snap failed\n");
    var failed = c.tree("failed");
    assertTrue(
        option(failed, "analytics").contains("\"shop-prod · Access denied, choose to try again\""),
        failed);
    assertFalse(line(failed, "role=option label=\"analytics\"").contains("disabled"), failed);
    // Not in the tree, whose node was never opened.
    assertFalse(CatalogTreeTest.rows(failed).contains("    tracking"), failed);
    c.servers.heal(key);
    c.run(app, "press role=option label=\"analytics\"\n" + SHOWN + SETTLE + "snap read\n");
    assertEquals("events", options(c.tree("read")).getFirst(), c.tree("read"));
  }

  @Test
  void aRefreshOrADisconnectStopsWhatThePaletteReads() throws Exception {
    var app = torn();
    var key = "all tables " + PG + "/shop";
    var held = c.servers.hold(key);
    var pick = "window \"customers\"\n" + GO_TO + "type \"inv\"\nframe\n"
        + "press role=option label=\"shop\"\n" + SHOWN;
    c.run(app, pick);
    CatalogTreeTest.eventually(() -> c.servers.calls.contains(key));
    c.run(app, "window main\n" + CatalogTreeTest.menu("shop-prod", "Refresh") + SETTLE);
    CatalogTreeTest.eventually(() -> c.servers.interrupted.contains(key));
    c.run(app, "window \"customers\"\nframe\nsnap refreshed\n");
    var refreshed = c.tree("customers-refreshed");
    assertTrue(option(refreshed, "shop").contains("choose to read its tables"), refreshed);
    assertFalse(options(refreshed).contains("invoices"), refreshed);
    c.servers.interrupted.clear();
    c.run(app, pick);
    CatalogTreeTest.eventually(() -> c.servers.interrupted.isEmpty()
        && c.servers.calls.stream().filter(key::equals).count() == 2);
    c.run(app, "window main\n" + CatalogTreeTest.menu("shop-prod", "Disconnect") + SETTLE);
    CatalogTreeTest.eventually(() -> c.servers.interrupted.contains(key));
    held.countDown();
    c.run(app, SETTLE);
    assertTrue(app.state().catalog.live(SHOP.id()) == null);
  }

  @Test
  void aRefreshNeverStartsThePalettesReadThatWaits() throws Exception {
    var app = torn();
    var columns = "columns " + PG + "/shop.public.orders";
    var held = c.servers.hold(columns);
    c.run(app, "window main\n" + open("orders"));
    CatalogTreeTest.eventually(() -> c.servers.calls.contains(columns));
    c.run(
        app,
        "window \"customers\"\n" + GO_TO + "type \"inv\"\nframe\n"
            + "press role=option label=\"shop\"\n" + SHOWN + "snap asked\nwindow main\n"
            + CatalogTreeTest.menu("shop", "Refresh"));
    var asked = c.tree("customers-asked");
    assertTrue(option(asked, "shop").contains("reading its tables…"), asked);
    // The tree's read that runs is interrupted, which lets the lane go on at once: the palette's
    // read behind it has left the lane by then.
    CatalogTreeTest.eventually(() -> c.servers.interrupted.contains(columns));
    held.countDown();
    c.run(app, SETTLE);
    assertFalse(c.servers.calls.contains("all tables " + PG + "/shop"), c.servers.calls.toString());
  }

  @Test
  void aClosedWindowsPaletteIsForgotten() throws Exception {
    var app = torn();
    c.run(
        app,
        "window \"customers\"\n" + PALETTE + "key Escape\n" + SHOWN + PALETTE
            + "type \"close tab\"\nframe\nkey Enter\n" + SHOWN + SETTLE);
    assertEquals(1, app.windows().all().size());
    var s = app.state();
    assertEquals(java.util.Set.of(s.tabs.main()), s.palettes.keySet());
  }

  // The window on top at the middle of the other window, wherever the framework opened it.
  private static Windows.Handle atTheOther(App<?> app) {
    var windows = app.windows();
    var main = windows.of(app);
    var other = windows.all().stream().filter(w -> w != main).findFirst().orElseThrow();
    float x = other.x() - main.x() + other.width() / 2;
    float y = other.y() - main.y() + other.height() / 2;
    return windows.place(app, x, y).window();
  }

  @Test
  void aTableOpenInTheMainWindowChosenInAnotherBringsTheMainWindowForwardWithTheFocusOnIt()
      throws Exception {
    var app = torn();
    var main = app.windows().of(app);
    c.run(app, "window \"customers\"\nframe\n");
    assertTrue(atTheOther(app) != main, "the other lies on top");
    c.run(
        app,
        GO_TO + "type \"orders\"\nframe\nkey Enter\n" + SHOWN + "frame\n"
            + "window main\nframe\nsnap main\n");
    assertSame(main, atTheOther(app), "the main window is on top");
    var tree = c.tree("main");
    assertEquals("orders", active(tree));
    assertTrue(focused(tree).contains("role=grid"), focused(tree));
  }

  @Test
  void tiesGoToTheShorterNameAndThenInTheOrderOfTheTree() throws Exception {
    var app = connected();
    c.run(app, GO_TO + "type \"o\"\nframe\nsnap ties\n");
    var all = options(c.tree("ties"));
    // Its start, then anywhere: stock before customers and low_stock, which are as long.
    assertEquals(
        List.of("orders", "order_totals", "stock", "customers", "low_stock"),
        all.subList(0, 5),
        c.tree("ties"));
  }

  @Test
  void atFindsWorkspaceQueriesByNameShowsTheirFolderPathAndOpensTheirTab() throws Exception {
    var summary = query("Order summary", "SELECT 1;", Workspace.Language.SQL);
    var quick = query("Quick check", "SELECT 2;", Workspace.Language.SQL);
    var reports = folder("Reports", true, folder("Monthly", true, summary));
    var app = c.app(new Workspace(List.of(SHOP, reports, quick)));
    c.ready(app, SHOP);

    // Works even with no connection open: top-level query shows Workspace and opens on Enter.
    c.run(
        app,
        START + GO_TO + "type \"quick\"\nframe\nsnap quick\nkey Enter\n" + SHOWN + SETTLE
            + "snap openedQuick\n");
    var quickTree = c.tree("quick");
    assertTrue(quickTree.contains("SELECT 2;"), quickTree);
    assertEquals("Quick check", options(quickTree).getFirst(), quickTree);
    assertTrue(option(quickTree, "Quick check").contains("\"Workspace\""), quickTree);
    assertEquals("Quick check", tabs(c.tree("openedQuick")));
    assertTrue(focused(c.tree("openedQuick")).contains("#sql"), focused(c.tree("openedQuick")));

    // With a connection open, tables and nested queries rank together; folder path shows as where.
    c.run(
        app,
        open("shop-prod") + SETTLE + open("shop") + SETTLE + open("public") + SETTLE + GO_TO
            + "type \"ord\"\nframe\nsnap ord\n"
            + "press role=option label=\"Order summary\"\n" + SHOWN + SETTLE
            + "snap openedSummary\n"
            + GO_TO + "type \"order summary\"\nframe\nkey Enter\n" + SHOWN + "snap again\n");
    var ord = c.tree("ord");
    assertEquals(
        List.of("orders", "order_totals", "Order summary"), options(ord).subList(0, 3), ord);
    assertTrue(option(ord, "Order summary").contains("\"Reports / Monthly\""), ord);
    assertEquals("Quick check,Order summary", tabs(c.tree("openedSummary")));
    assertEquals("Order summary", active(c.tree("openedSummary")));
    assertTrue(focused(c.tree("openedSummary")).contains("#sql"), focused(c.tree("openedSummary")));
    assertEquals("Quick check,Order summary", tabs(c.tree("again")), "one tab per query");
  }

  /** The active tab's label. */
  static String active(String tree) {
    return tree.lines()
        .filter(l -> l.contains("role=tab ") && l.contains(" selected"))
        .map(l -> LABEL.matcher(l).results().map(r -> r.group(1)).findFirst().orElse(l))
        .findFirst()
        .orElse("");
  }

  static String focused(String tree) {
    return tree.lines().filter(l -> l.contains(" focused")).findFirst().orElse("");
  }

  /**
   * The pictures for a review, light and dark, into the folder that {@code -Dreview=<folder>}
   * names; skipped without it.
   */
  @ParameterizedTest
  @ValueSource(strings = {"dark", "light"})
  void pictures(String look) throws Exception {
    var review = System.getProperty("review");
    assumeTrue(review != null, "-Dreview=<folder> asks for the pictures");
    var out = Files.createDirectories(Path.of(review));
    var app = connected(SHOP.withColor(Color.TEAL), INVENTORY.withColor(Color.ORANGE));
    app.state().theme = look.equals("dark") ? Keeping.DARK : Keeping.LIGHT;
    var held = c.servers.hold("schemas " + PG + "/analytics");
    var close = "key Escape\n" + SHOWN;
    Script.run(
        "frame\n" + PALETTE + "snap palette-commands-" + look + "\n" + close
            + GO_TO + "type \"st\"\nframe\nframe\nsnap palette-tables-" + look + "\n" + close
            + GO_TO + "type \"ev\"\nframe\npress role=option label=\"analytics\"\n" + SHOWN
            + "snap palette-unread-" + look + "\n",
        app,
        out);
    held.countDown();
    Script.run(
        SETTLE + "snap palette-read-" + look + "\n" + close + GO_TO
            + "type \"orders\"\nframe\nkey Enter\n" + SHOWN + SETTLE
            + GO_TO + "type \"stock\"\nframe\nkey Enter\n" + SHOWN + SETTLE
            + "press #main-menu\nframe\nadvance 1\nframe\npress role=menuitem label=\"Go\"\n"
            + SHOWN + "snap menu-go-" + look + "\n"
            + close + "press role=treeitem label=\"shop-prod\"\nframe\ntype \"ord\"\nframe\n"
            + "snap tree-find-" + look + "\n",
        app,
        out);
    // A table's tab that never had the focus, after Control+1.
    Script.run(
        "key Escape\npress role=treeitem label=\"customers\"\nkey Enter\nframe\n" + SETTLE
            + "key 1 control\nframe\nadvance 1\nframe\nsnap table-focus-" + look + "\n",
        app,
        out);
  }

  @Test
  void findWithoutAScopeAsksForAConnectionAndThenItsDatabaseOrSchema() throws Exception {
    var app = connected();
    c.run(app, FindTabTest.INVENTORY_ROW + PALETTE + "type \"file: find\"\nframe\nsnap command\n");
    var command = c.tree("command");
    assertFalse(line(command, "label=\"File: Find…\"").contains("disabled"), command);
    c.run(app, "press role=option label=\"File: Find…\"\n" + SHOWN + "snap connections\n");
    var connections = c.tree("connections");
    assertTrue(
        line(connections, "role=textbox").contains("label=\"" + FindIn.CONNECTION + "\""),
        connections);
    assertEquals(List.of("shop-prod", "inventory"), options(connections), connections);
    assertTrue(option(connections, "shop-prod").contains("\"PostgreSQL\""), connections);
    c.run(app, "type \"shop\"\nframe\nkey Enter\n" + SHOWN + "snap where\n");
    var where = c.tree("where");
    assertTrue(
        line(where, "role=textbox").contains("label=\"Database or schema of shop-prod to search\""),
        where);
    // What the tree read: the databases and the schemas of shop, the system's last; the
    // connection's own database highlighted first.
    assertEquals(
        List.of(
            "shop",
            "shop.public",
            "shop.sales",
            "analytics",
            "postgres",
            "shop.information_schema",
            "shop.pg_catalog",
            "shop.pg_toast",
            "template0",
            "template1"),
        options(where),
        where);
    assertTrue(line(where, "role=option label=\"shop\"").contains("selected"), where);
    c.run(app, "type \"sales\"\nframe\nkey Enter\n" + SHOWN + SETTLE + "snap opened\n");
    var opened = c.tree("opened");
    assertTrue(opened.contains("role=tab label=\"shop-prod: Find in shop.sales\""), opened);
    assertFalse(opened.contains("label=\"Command palette\""), opened);
  }

  @Test
  void findHighlightsTheDatabaseConnectedToWhereTheProfileNamesNone() throws Exception {
    // PostgreSQL connects to the database of the user's name, which is not the first.
    var app = connected(SHOP.withDatabase("").withUser("analytics"), INVENTORY);
    c.run(
        app,
        FindTabTest.INVENTORY_ROW + "key F control shift\n" + SHOWN
            + "type \"shop\"\nframe\nkey Enter\n" + SHOWN + "snap where\n");
    var where = c.tree("where");
    assertTrue(line(where, "role=option label=\"analytics\"").contains("selected"), where);
    assertFalse(line(where, "role=option label=\"shop\"").contains("selected"), where);
  }

  @Test
  void itsKeysWithoutAScopeOpenThePaletteAtItsFirstStep() throws Exception {
    var app = connected();
    c.run(
        app,
        FindTabTest.INVENTORY_ROW + "key F control shift\n" + SHOWN + "snap asked\n"
            + "type \"inv\"\nframe\nkey Enter\n" + SHOWN + "snap where\n");
    var asked = c.tree("asked");
    assertTrue(line(asked, "role=dialog").contains("label=\"Command palette\""), asked);
    assertTrue(line(asked, "role=textbox").contains("label=\"" + FindIn.CONNECTION + "\""), asked);
    var where = c.tree("where");
    assertTrue(
        line(where, "role=textbox").contains("label=\"Database of inventory to search\""), where);
    assertEquals(
        List.of("inventory", "information_schema", "mysql", "performance_schema"),
        options(where),
        where);
    c.run(app, "key Enter\n" + SHOWN + SETTLE + "snap opened\n");
    var opened = c.tree("opened");
    assertTrue(opened.contains("role=tab label=\"inventory: Find in inventory\""), opened);
  }

  @Test
  void aConnectionWhoseDatabasesTheTreeHasNotReadCannotBeChosen() throws Exception {
    var app = c.app(SHOP, INVENTORY);
    c.ready(app, SHOP, INVENTORY);
    c.servers.fail("databases " + PG, FakeServers.notRead(CatalogException.Failure.ACCESS_DENIED));
    c.run(
        app,
        START + open("inventory") + SETTLE + open("shop-prod") + SETTLE + FindTabTest.INVENTORY_ROW
            + "key F control shift\n" + SHOWN + "snap asked\n");
    var asked = c.tree("asked");
    assertTrue(line(asked, "role=option label=\"shop-prod\"").contains("disabled"), asked);
    assertTrue(option(asked, "shop-prod").contains("\"Its databases are not read\""), asked);
    assertFalse(line(asked, "role=option label=\"inventory\"").contains("disabled"), asked);
  }

  @Test
  void findIsDisabledWhileNoConnectionIsOpen() throws Exception {
    var app = c.app(SHOP, INVENTORY);
    c.run(app, START + "key F control shift\n" + SHOWN + "snap none\n");
    assertFalse(c.tree("none").contains("label=\"Command palette\""), c.tree("none"));
    assertTrue(app.state().finds(null).isEmpty());
  }
}
