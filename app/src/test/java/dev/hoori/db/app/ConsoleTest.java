package dev.hoori.db.app;

import static dev.hoori.db.app.CatalogTreeTest.INVENTORY;
import static dev.hoori.db.app.CatalogTreeTest.MARIA;
import static dev.hoori.db.app.CatalogTreeTest.MARIA_OUTLINE;
import static dev.hoori.db.app.CatalogTreeTest.PG;
import static dev.hoori.db.app.CatalogTreeTest.SETTLE;
import static dev.hoori.db.app.CatalogTreeTest.SHOP;
import static dev.hoori.db.app.CatalogTreeTest.START;
import static dev.hoori.db.app.CatalogTreeTest.eventually;
import static dev.hoori.db.app.CatalogTreeTest.menu;
import static dev.hoori.db.app.CatalogTreeTest.open;
import static dev.hoori.db.app.ConnectionsTest.PASSWORD;
import static dev.hoori.db.app.ConnectionsTest.line;
import static dev.hoori.db.app.TableTabTest.cell;
import static dev.hoori.db.app.TableTabTest.tabs;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.rethinkj.ui.App;
import com.rethinkj.ui.Script;
import dev.hoori.db.core.connect.ConnectionException;
import dev.hoori.db.core.connection.Color;
import dev.hoori.db.core.connection.ConnectionProfile;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.connection.Settings;
import dev.hoori.db.core.connection.SettingsStore;
import dev.hoori.db.core.data.Kind;
import dev.hoori.db.core.execution.Failure;
import dev.hoori.db.core.execution.Message;
import dev.hoori.db.core.execution.Result;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** A console: statements written, run on a connection of its own, and what they gave. */
class ConsoleTest {

  static final String COUNT = "SELECT count(*) FROM orders";
  static final String ORDERS = "SELECT * FROM orders";
  static final String PAY = "UPDATE orders SET paid = true WHERE id < 4";
  static final String MISSING = "SELECT * FROM missing";
  static final String NAMES = "SELECT name FROM customers";
  static final ConnectionProfile RED = SHOP.withColor(Color.RED);

  @TempDir
  Path dir;

  final CatalogTreeTest c = new CatalogTreeTest();
  FakeServers servers;

  @BeforeEach
  void setUp() throws Exception {
    c.dir = dir;
    c.setUp();
    servers = c.servers
        .statement(COUNT, List.of(FakeServers.made(1, "count: bigint")))
        .statement(ORDERS, List.of(FakeServers.made(1000, "id: bigint", "total: numeric(12,2)")))
        .statement(
            PAY, List.of(new Result.Count(3)), new Message("3 rows already paid", "01000", 0))
        .statement(
            MISSING,
            List.of(FakeServers.serverError(
                Failure.Kind.INVALID, "relation \"missing\" does not exist")));
  }

  @AfterEach
  void tearDown() throws Exception {
    c.tearDown();
  }

  /** The app with a console open on the connection, which is not connected yet. */
  App<State> console(ConnectionProfile profile) throws Exception {
    var app = c.app(profile);
    c.ready(app, profile);
    c.run(app, START + menu(profile.name(), "New console") + SETTLE);
    return app;
  }

  /**
   * Puts the text into the editor at its caret as it is, in one edit, as a paste does: typed, its
   * words would open completions that a later Enter takes. A backslash is the caller's to escape.
   */
  static String type(String text) {
    return "press #sql\nclipboard \"" + text.replace("\"", "\\\"").replace("\n", "\\n")
        + "\"\nkey V control\n";
  }

  static final String RUN = "key Enter control\n" + SETTLE;
  static final String RUN_ALL = "key Enter control shift\n" + SETTLE;

  ConsoleTab tab(App<State> app) {
    return app.state().consoles(null).getFirst();
  }

  @Test
  void movingTheTabStripKeepsConnectionColorAndKeyboardFocus() throws Exception {
    var app = console(RED);
    c.run(app, menu(SHOP.name(), "New console") + SETTLE);
    var group = app.state().tabs.main().active();
    int red =
        app.state().theme.withAccent(ConnectionColors.hue(Color.RED)).accent().edge();
    assertEquals(red, Frame.find(app.tree(), "hue-1").fill());
    app.focus(Frame.find(app.tree(), "tablist"));
    c.run(app, "frame\nsize 760 640\nframe\nkey ArrowLeft\nframe\n");
    assertEquals(0, group.active());
    assertEquals(red, Frame.find(Frame.find(app.tree(), "tab-0"), "indicator").fill());
    // Selecting a console focuses its editor. Return to the strip before resizing back.
    app.focus(Frame.find(app.tree(), "tablist"));
    c.run(app, "frame\nsize 1200 760\nframe\nkey ArrowRight\nframe\n");
    assertEquals(1, group.active());
    assertEquals(red, Frame.find(app.tree(), "hue-1").fill());
  }

  @Test
  void aNarrowWindowMovesWhatDoesNotFitIntoMoreButKeepsRun() throws Exception {
    var app = console(SHOP);
    c.run(app, "snap wide\n");
    var wide = c.tree("wide");
    assertTrue(Frame.find(app.tree(), "tablist").width() > 0, wide);
    assertNull(Frame.find(Frame.find(app.tree(), "tabs"), "tablist"), wide);
    assertTrue(wide.contains("role=button label=\"History\""), wide);
    assertFalse(wide.contains("label=\"More\""), wide);
    c.run(app, """
        size 640 760
        frame
        frame
        advance 1
        frame
        press role=button label="More" in #console-actions
        frame
        advance 1
        frame
        snap narrow
        """);
    var narrow = c.tree("narrow");
    assertTrue(Frame.find(Frame.find(app.tree(), "tabs"), "tablist").width() > 0, narrow);
    assertTrue(narrow.contains("role=menuitem label=\"History\""), narrow);
    assertFalse(narrow.contains("role=button label=\"History\""), narrow);
    assertTrue(narrow.contains("role=button label=\"Run\""), narrow);
  }

  /** The line with the text, and the seven after it, as of an element and its children. */
  static String near(String tree, String text) {
    var lines = tree.lines().toList();
    for (int i = 0; i < lines.size(); i++) {
      if (lines.get(i).contains(text)) {
        return String.join("\n", lines.subList(i, Math.min(lines.size(), i + 8)));
      }
    }
    throw new AssertionError("No " + text + " in\n" + tree);
  }

  /** Where the element with the key is, as its line in the tree says: "x,y wxh". */
  static String place(String tree, String key) {
    var m =
        java.util.regex.Pattern.compile(" (\\d+,\\d+ \\d+x\\d+)").matcher(line(tree, key + " "));
    assertTrue(m.find(), tree);
    return m.group(1);
  }

  static String status(String tree) {
    return near(tree, "#run-status");
  }

  @Test
  void aConsolesTabIsBusyWhileItsStatementRunsAlsoBehindAnotherTab() throws Exception {
    var app = console(SHOP);
    var held = servers.hold("run " + PG + " " + ORDERS);
    c.run(
        app,
        type(ORDERS) + "key Enter control\nframe\n" + menu(SHOP.name(), "New console")
            + "frame\nsnap behind\n");
    String behind = c.tree("behind");
    assertTrue(line(behind, "role=tab label=\"shop-prod: shop (1)\"").contains("busy"), behind);
    assertFalse(line(behind, "role=tab label=\"shop-prod: shop (1)\"").contains("selected"));
    assertFalse(line(behind, "role=tab label=\"shop-prod: shop (2)\"").contains("busy"), behind);
    held.countDown();
    c.run(app, SETTLE + "snap done\n");
    assertFalse(line(c.tree("done"), "role=tab label=\"shop-prod: shop (1)\"").contains("busy"));
  }

  @Test
  void theStatusLineSumsTheSelectedNumbersOfAResult() throws Exception {
    servers.statement(NAMES, List.of(FakeServers.made(3, "name: text")));
    var app = console(SHOP);
    // Totals 0.99, 2.24 and 3.49 in the first three rows.
    c.run(app, type(ORDERS) + RUN + "press #cell-0-1\nframe\nsnap one\n");
    assertFalse(c.tree("one").contains("role=group label=\"Count\""), c.tree("one"));
    c.run(app, "key ArrowDown shift\nkey ArrowDown shift\nframe\nsnap totals\n");
    String totals = c.tree("totals");
    assertTrue(totals.contains("role=group label=\"Count\""), totals);
    for (var text : List.of("Count 3", "Sum 6.72", "Avg 2.24", "Min 0.99", "Max 3.49")) {
      assertTrue(totals.contains("\"" + text + "\""), text + " in\n" + totals);
    }
    // Every cell of the rows read, the row that asks for more left out.
    c.run(app, "key A control\nframe\nsnap all\n");
    var count = java.util.regex.Pattern.compile("\"Count (\\d+)\"").matcher(c.tree("all"));
    assertTrue(count.find(), c.tree("all"));
    var o = tab(app).outputs.getFirst();
    assertTrue(o.more, "the cursor is open");
    assertTrue(o.selection.contains(o.rows.size(), 1), "the loading row is selected");
    assertEquals(2 * o.rows.size(), Integer.parseInt(count.group(1)));
    c.run(
        app,
        menu(SHOP.name(), "New console") + SETTLE + type(NAMES) + RUN
            + "press #cell-0-0\nkey ArrowDown shift\nkey ArrowDown shift\nframe\nsnap names\n");
    String names = c.tree("names");
    assertTrue(cell(names, 0, 0).contains("\"name 1\""), names);
    assertFalse(names.contains("role=group label=\"Count\""), names);
  }

  @Test
  void controlEnterRunsTheStatementAtTheCaretAlone() throws Exception {
    var app = console(RED);
    c.run(app, "snap empty\n");
    String empty = c.tree("empty");
    assertTrue(line(empty, "role=tab label=\"shop-prod: shop\"").contains("value=\"red\""), empty);
    assertTrue(line(empty, "#sql").contains("focused"), empty);
    assertTrue(near(empty, "#database").contains("\"shop\""), empty);
    assertTrue(empty.contains("label=\"Nothing run yet\""), empty);
    assertTrue(status(empty).contains("\"Not connected\""), empty);
    // The caret in the middle of the first statement's line: that statement runs, and only it.
    c.run(
        app,
        type(COUNT + ";\n" + ORDERS + ";") + "key ArrowUp\nkey ArrowLeft\n" + RUN + "snap one\n");
    String one = c.tree("one");
    assertTrue(servers.calls.contains("run " + PG + " " + COUNT), servers.calls.toString());
    assertFalse(servers.calls.contains("run " + PG + " " + ORDERS), servers.calls.toString());
    assertTrue(tabs(one).startsWith("shop-prod: shop,Result 1,Messages"), tabs(one));
    assertTrue(line(one, "#column-0").contains("label=\"count bigint\""), one);
    assertTrue(cell(one, 0, 0).contains("\"1\""), one);
    assertTrue(status(one).contains("\"Ran in 4.0 ms · 1 row\""), one);
    // Its own connection and the planner's, opened behind the tree's, which the status bar counts
    // alone.
    assertEquals(
        3, servers.calls.stream().filter(k -> k.equals("open " + PG + "/shop")).count());
    String connections = line(one, "#connected");
    assertTrue(
        connections.contains("label=\"1 connected\"") && connections.contains("value=\"ok\""), one);
    // Run, with the second line selected: the selection runs.
    c.run(
        app,
        "key ArrowDown\nkey End\nkey Home shift\npress role=button label=\"Run\"\nframe\n" + SETTLE
            + "snap selected\n");
    String selected = c.tree("selected");
    assertTrue(servers.calls.contains("run " + PG + " " + ORDERS), servers.calls.toString());
    assertTrue(line(selected, "#column-1").contains("label=\"total numeric(12,2)\""), selected);
    assertTrue(line(selected, "#sql").contains("focused"), "Run leaves the focus: " + selected);
    assertFalse(servers.overlapped, "two calls ran at once on one connection");
  }

  @Test
  void runAllRunsEachStatementToTheFirstErrorWithAResultEach() throws Exception {
    var app = console(SHOP);
    var text = String.join(";\n", COUNT, ORDERS, PAY, MISSING, "SELECT never") + ";";
    c.run(app, type(text) + RUN_ALL + "snap all\n");
    String all = c.tree("all");
    assertTrue(tabs(all).endsWith("Result 1,Result 2,Result 3,Messages"), tabs(all));
    assertFalse(servers.calls.contains("run " + PG + " SELECT never"), servers.calls.toString());
    // The rows of the second were left as the third ran: the connection was the next one's.
    assertTrue(servers.calls.contains("close " + PG + " " + ORDERS), servers.calls.toString());
    assertTrue(line(all, "role=note").contains("label=\"The statement is not valid\""), all);
    assertTrue(all.contains("\"relation \\\"missing\\\" does not exist\""), all);
    assertTrue(status(all).contains("\"Ran 4 statements in 16 ms, the last failed"), all);
    // A change without rows says how many it changed.
    c.run(app, "press role=tab label=\"Result 3\"\nframe\nsnap changed\n");
    String changed = c.tree("changed");
    assertTrue(changed.contains("label=\"3 rows changed\""), changed);
    c.run(app, "press role=tab label=\"Result 2\"\nframe\nsnap cut\n");
    assertTrue(
        line(c.tree("cut"), "#result-status").contains("the first 200 rows; the rest was not read"),
        c.tree("cut"));
    // And nothing of what it changed, if it did, which it does not know.
    assertFalse(line(c.tree("cut"), "#result-status").contains("chang"), c.tree("cut"));
    // Messages: each statement, its time and what it gave, the server's warning and the error.
    c.run(app, "press role=tab label=\"Messages\"\nframe\nsnap messages\n");
    String messages = c.tree("messages");
    assertTrue(cell(messages, 0, 0).contains("\"" + COUNT + "\""), messages);
    assertTrue(cell(messages, 0, 1).contains("\"4.0 ms\""), messages);
    assertTrue(cell(messages, 1, 2).contains("\"200 rows so far\""), messages);
    assertTrue(cell(messages, 2, 2).contains("\"3 rows changed\""), messages);
    assertTrue(cell(messages, 3, 2).contains("\"3 rows already paid (01000)\""), messages);
    assertTrue(cell(messages, 4, 2).contains("relation \\\"missing\\\" does not exist"), messages);
    assertTrue(cell(messages, 4, 2).contains("label=\"error_circle\""), messages);
  }

  @Test
  void chartFollowsTheVisiblePortionAndSelectsTheMeasureWithoutReadingMore() throws Exception {
    var app = console(SHOP);
    c.run(app, type(ORDERS) + RUN);
    var calls = List.copyOf(servers.calls);
    var result = tab(app).shown;
    c.run(app, """
        press #chart-toggle
        frame
        frame
        advance 1
        frame
        press #bar-2-0
        frame
        snap picked
        """);
    assertTrue(line(c.tree("picked"), "#bar-2-0 ").contains("selected"), c.tree("picked"));
    assertEquals(2, result.selection.row());
    assertEquals(1, result.selection.column());
    c.run(app, "focus #chart-bars\nkey ArrowRight\nframe\n");
    assertEquals(3, result.selection.row());
    c.run(app, """
        press #cell-1-1
        frame
        snap from-grid
        scroll #grid row 75
        frame
        frame
        advance 1
        frame
        press #bar-1-0
        frame
        snap scrolled
        """);
    assertTrue(line(c.tree("from-grid"), "#bar-1-0 ").contains("selected"), c.tree("from-grid"));
    assertEquals(76, result.selection.row(), c.tree("scrolled"));
    assertTrue(line(c.tree("scrolled"), "#chart-range").contains("Rows 76–"));
    c.run(app, TableTabTest.header(0, "Hide column") + "press #bar-2-0\nframe\n" + SETTLE);
    assertEquals(77, result.selection.row());
    assertEquals(0, result.selection.column());
    assertEquals(1, result.layout.column(0));
    assertEquals(calls, servers.calls);
    assertEquals(200, result.rows.size());
  }

  @Test
  void chartKeepsItsChoicesWithItsPinnedResultAndLeavesRoomForTheValuePanel() throws Exception {
    var app = console(SHOP);
    servers.statement(ORDERS, List.of(DocsShotsTest.revenue()));
    c.run(app, type(ORDERS) + RUN + """
        press #chart-toggle
        frame
        frame
        press #chart-measure
        frame
        advance 1
        frame
        press role=menuitem label="orders"
        frame
        advance 1
        frame
        press #pin
        frame
        """ + type(";\n" + COUNT) + RUN + "snap new\n");
    assertFalse(c.tree("new").contains("#result-chart"));
    c.run(app, """
        press role=tab label="Result 1"
        frame
        frame
        advance 1
        frame
        press #bar-1-0
        frame
        snap back
        size 640 400
        frame
        frame
        snap small
        press #chart-close
        frame
        snap closed
        """);
    assertEquals(1, tab(app).shown.selection.column());
    assertTrue(c.tree("back").contains("1207"), c.tree("back"));
    assertTrue(c.tree("small").contains("#chart-bars"));
    assertFalse(c.tree("small").contains("#sql "));
    assertTrue(c.tree("closed").contains("#sql "));
    assertFalse(c.tree("small").contains("#cell-0-0 "));
    assertTrue(c.tree("closed").contains("#grid "));
    c.run(
        app,
        "size 1200 760\nframe\npress #chart-toggle\nframe\npress #value-toggle\nframe\nsnap value\n");
    assertFalse(c.tree("value").contains("#result-chart"));
    assertTrue(c.tree("value").contains("#value-close"));
  }

  @Test
  void chartsSkipMissingAndNonFiniteValuesButKeepTheOriginalRowIndexes() throws Exception {
    servers.statement(
        ORDERS,
        List.of(DocsShotsTest.rows(
            "name: text, total: numeric",
            List.of(
                List.of("first", -2L),
                Arrays.asList("absent", null),
                List.of("nan", Double.NaN),
                List.of("zero", 0L)))));
    servers.statement(NAMES, List.of(FakeServers.made(1, "name: text")));
    var app = console(SHOP);
    c.run(
        app,
        type(ORDERS) + RUN + "press #chart-toggle\nframe\nframe\nsnap bars\n"
            + "focus #chart-bars\nkey End\nframe\n");
    String bars = c.tree("bars");
    assertTrue(bars.contains("#bar-0-0 ") && bars.contains("#bar-3-0 "), bars);
    assertFalse(bars.contains("#bar-1-0 ") || bars.contains("#bar-2-0 "), bars);
    assertEquals(3, tab(app).shown.selection.row());
    c.run(app, type(";\n" + NAMES) + RUN + "snap text-only\n");
    assertFalse(c.tree("text-only").contains("#chart-toggle"));
  }

  @Test
  void rowsAreReadAPortionAtATimeAsTheGridScrolls() throws Exception {
    var app = console(SHOP);
    c.run(app, type(ORDERS) + RUN + "snap first\n");
    assertTrue(status(c.tree("first")).contains("200 rows so far"), c.tree("first"));
    var next = "next " + PG + " " + ORDERS + " 200";
    assertFalse(servers.calls.contains(next), servers.calls.toString());
    c.run(app, "scroll #grid row 180\nframe\nframe\n" + SETTLE + "snap more\n");
    assertTrue(servers.calls.contains(next), servers.calls.toString());
    assertTrue(status(c.tree("more")).contains("400 rows so far"), c.tree("more"));
    c.run(app, "scroll #grid row 300\nframe\nframe\nsnap later\n");
    assertTrue(cell(c.tree("later"), 300, 0).contains("\"301\""), c.tree("later"));
  }

  @Test
  void findSearchesAgainWhenTheLastRowIsReadInPlaceOfItsLoadingRow() throws Exception {
    var last = "SELECT * FROM last";
    servers.statement(last, List.of(FakeServers.made(201, "id: bigint")));
    var app = console(SHOP);
    // Ids 20, 120 and 200 are read; 201 is the loading row after them, at the same count.
    c.run(app, type(last) + RUN + """
        press #cell-0-0
        key F control
        frame
        advance 1
        frame
        type "20"
        frame
        snap found
        """);
    assertTrue(line(c.tree("found"), "#count").contains("\"1 of 3+\""), c.tree("found"));
    c.run(app, "scroll #grid row 180\nframe\nframe\n" + SETTLE + "frame\nsnap all\n");
    String all = c.tree("all");
    assertTrue(line(all, "#count").contains("\"1 of 4\""), all);
  }

  @Test
  void aFailedContinuationMarksTheRowsReadAsPartial() throws Exception {
    var partial = "SELECT * FROM partial";
    servers.statement(
        partial,
        List.of(
            FakeServers.made(250, "id: bigint"),
            FakeServers.serverError(Failure.Kind.OTHER, "read failed midway")));
    var app = console(SHOP);
    c.run(app, type(partial) + RUN + "snap first\n");
    assertTrue(
        near(c.tree("first"), "#result-status").contains("200 rows so far"), c.tree("first"));
    c.run(app, "scroll #grid row 180\nframe\nframe\n" + SETTLE + "snap failed\n");
    String failed = c.tree("failed");
    assertTrue(near(failed, "#problem").contains("read failed midway"), failed);
    assertTrue(
        near(failed, "#result-status").contains("the first 250 rows; the rest was not read"),
        failed);
    var output = tab(app).outputs.getFirst();
    assertFalse(output.more);
    assertTrue(output.cut);
  }

  @Test
  void eachResultFitsItsColumnsToItsFirstRows() throws Exception {
    var app = console(SHOP);
    c.run(app, type(ORDERS) + RUN);
    var first = tab(app).shown;
    assertFalse(first.fit.isPending());
    var grid = app.state().theme.grid();
    float guessed = Cells.width(Kind.INTEGER) * app.state().theme.size().control();
    assertTrue(first.widths[0] != guessed, Arrays.toString(first.widths));
    for (float width : first.widths) {
      assertTrue(
          width >= grid.minColumn() && width <= grid.maxColumn(), Arrays.toString(first.widths));
    }
    // Rows read later as the grid scrolls leave the widths.
    float[] fitted = first.widths.clone();
    c.run(app, "scroll #grid row 180\nframe\nframe\n" + SETTLE);
    assertTrue(Arrays.equals(fitted, first.widths), Arrays.toString(first.widths));
    // The next run is a new result, fitted on its own.
    c.run(app, "press #sql\n" + RUN);
    assertTrue(tab(app).shown != first);
    assertFalse(tab(app).shown.fit.isPending());
  }

  @Test
  void aPinnedResultStaysThroughTheNextRun() throws Exception {
    var app = console(SHOP);
    c.run(app, type(COUNT) + RUN + "press #pin\nframe\n" + type(";\n" + PAY) + RUN + "snap two\n");
    String two = c.tree("two");
    assertTrue(tabs(two).endsWith("Result 1,Result 2,Messages"), tabs(two));
    assertFalse(line(two, "role=tab label=\"Result 1\"").contains("selected"), two);
    assertTrue(two.contains("label=\"3 rows changed\""), two);
    assertTrue(status(two).contains("\"Ran in 4.0 ms · 3 rows changed\""), two);
    // Unpinned, the next run replaces it.
    c.run(
        app,
        "press role=tab label=\"Result 1\"\nframe\npress #pin\nframe\npress #sql\n" + RUN
            + "snap three\n");
    assertTrue(tabs(c.tree("three")).endsWith("Result 3,Messages"), tabs(c.tree("three")));
  }

  @Test
  void runAllOffersCancelHalfASecondAfterItStartedNotAfterEachStatement() throws Exception {
    var app = console(SHOP);
    c.run(app, type(COUNT + ";") + RUN); // connected
    var count = "run " + PG + " " + COUNT;
    var orders = "run " + PG + " " + ORDERS;
    var first = servers.hold(count);
    var second = servers.hold(orders);
    c.run(app, type("\n" + ORDERS + ";") + "key Enter control shift\nframe\n");
    eventually(() -> Collections.frequency(servers.calls, count) == 2);
    c.run(app, "advance 0.3\nframe\n");
    first.countDown();
    c.run(app, "await\nframe\nframe\n"); // its outcome sends the second, which is held
    eventually(() -> servers.calls.contains(orders));
    assertTrue(servers.calls.contains(orders), servers.calls.toString());
    c.run(app, "advance 0.3\nframe\nsnap second\n");
    String later = c.tree("second");
    assertTrue(later.contains("#cancel "), "0.6 s into the run: " + later);
    second.countDown();
    c.run(app, SETTLE);
  }

  @Test
  void runPressedByKeyHandsItsFocusToCancelAndBack() throws Exception {
    var app = console(SHOP);
    c.run(app, type(COUNT + ";") + RUN); // connected
    var key = "run " + PG + " " + ORDERS;
    var gate = servers.hold(key);
    c.run(
        app,
        type("\n" + ORDERS) + "focus #run\nkey Enter\nframe\nadvance 0.5\nframe\nadvance 1\nframe\n"
            + "snap cancelling\n");
    eventually(() -> servers.calls.contains(key));
    String cancelling = c.tree("cancelling");
    assertTrue(line(cancelling, "#cancel").contains("focused"), cancelling);
    gate.countDown();
    c.run(app, SETTLE + "snap ran\n");
    String ran = c.tree("ran");
    assertTrue(line(ran, "#run ").contains("focused"), ran);
  }

  @Test
  void cancelStopsTheStatementAndTheFocusStaysInTheEditor() throws Exception {
    var app = console(SHOP);
    c.run(app, type(COUNT + ";") + RUN);
    var key = "run " + PG + " " + ORDERS;
    var gate = servers.hold(key);
    c.run(app, type("\n" + ORDERS) + "key Enter control\nframe\nframe\nsnap running\n");
    eventually(() -> servers.calls.contains(key));
    String running = c.tree("running");
    assertTrue(line(running, "#run ").contains("busy"), running);
    assertTrue(line(running, "#run ").contains("label=\"Run\""), "not Cancel at once: " + running);
    assertTrue(status(running).contains("\"Running…\""), running);
    // Run turns into Cancel once the statement has run for a while.
    c.run(app, "advance 0.5\nframe\nsnap turning\nadvance 1\nframe\nsnap stoppable\n");
    String turning = c.tree("turning");
    assertEquals(place(running, "#run"), place(turning, "#cancel"), "in Run's place");
    assertEquals(place(running, "#mode"), place(turning, "#mode"), "nothing moves");
    String stoppable = c.tree("stoppable");
    assertFalse(line(stoppable, "#cancel").contains("disabled"), stoppable);
    assertFalse(stoppable.contains("#run "), stoppable);
    c.run(app, "press role=button label=\"Cancel\"\nframe\nframe\nsnap cancelled\n");
    eventually(() -> servers.interrupted.contains(key));
    String cancelled = c.tree("cancelled");
    assertTrue(line(cancelled, "#run ").contains("label=\"Run\""), cancelled);
    assertFalse(line(cancelled, "#run ").contains("busy"), cancelled);
    assertTrue(line(cancelled, "#sql").contains("focused"), cancelled);
    assertTrue(status(cancelled).contains("\"Cancelled\""), cancelled);
    // The connection serves the next statement.
    gate.countDown();
    c.run(app, "await\nframe\n" + RUN + "snap again\n");
    assertTrue(status(c.tree("again")).contains("200 rows so far"), c.tree("again"));
  }

  @Test
  void closingTheTabWhileAPlainReadRunsCancelsItAndEndsItsConnection() throws Exception {
    var app = console(SHOP);
    c.run(app, type(COUNT + ";") + RUN);
    var key = "run " + PG + " " + ORDERS;
    servers.hold(key);
    c.run(app, type("\n" + ORDERS) + "key Enter control\nframe\nframe\n");
    eventually(() -> servers.calls.contains(key));
    // A plain read changes nothing: closing asks nothing.
    c.run(app, "press #close-0\nframe\nframe\nsnap closed\n");
    assertFalse(c.tree("closed").contains("role=dialog"), c.tree("closed"));
    eventually(() -> servers.interrupted.contains(key));
    // The console's connection closes; the tree's stays.
    eventually(() -> servers.closed.contains(PG + "/shop"));
    assertEquals(1, servers.closed.size(), servers.closed.toString());
    assertTrue(app.state().consoles(null).isEmpty());
    assertTrue(app.state().catalog.connected(SHOP.id()));
  }

  @Test
  void aConsoleTornOffKeepsItsTextCaretAndUndo() throws Exception {
    var app = console(SHOP);
    c.run(app, type(COUNT + ";\n" + ORDERS) + "key ArrowUp\nkey End\nframe\n");
    var tab = tab(app);
    int caret = tab.editor.caret();
    c.run(app, """
            press #tab-0 right
            frame
            advance 1
            frame
            press role=menuitem label="Move to new window"
            frame
            advance 1
            frame
            snap torn
            """);
    assertEquals(caret, tab.editor.caret());
    String window = c.tree("shop-prod-shop-torn"); // the window's title, as a file name
    assertTrue(line(window, "#sql").contains(COUNT + ";\\n" + ORDERS), window);
    assertTrue(line(window, "#sql").contains("caret 28 (1:29)"), window);
    c.run(app, "window \"shop-prod: shop\"\nkey Z control\nframe\nsnap undone\n");
    assertFalse(tab.text.contains(ORDERS), tab.text);
  }

  /** The footer: Ready while the tree is connected, Not connected once it was disconnected. */
  @Test
  void theFooterSaysReadyOnAConnectedTreeAndNotConnectedAfterADisconnect() throws Exception {
    var app = c.app(SHOP);
    c.ready(app, SHOP);
    c.run(
        app,
        START + open("shop-prod") + SETTLE + menu(SHOP.name(), "New console") + SETTLE
            + "snap ready\n");
    String ready = c.tree("ready");
    assertTrue(line(ready, "#run-status").contains("\"Ready\""), ready);
    c.run(app, type(COUNT) + RUN + "snap ran\n");
    String ran = c.tree("ran");
    assertTrue(line(ran, "#run-status").contains("\"Ran in 4.0 ms · 1 row\""), ran);
    c.run(app, menu(SHOP.name(), "Disconnect") + SETTLE + "snap gone\n");
    String gone = c.tree("gone");
    assertTrue(line(gone, "#run-status").contains("\"Not connected\""), gone);
  }

  /** Two consoles, the second with a result. */
  static final String TWO = menu(SHOP.name(), "New console") + SETTLE + type(COUNT) + RUN;

  /** Back to the second console, the focus on its result's first cell. */
  static final String RESULTS =
      "press role=tab label=\"shop-prod: shop (2)\"\nframe\npress #cell-0-0\nframe\n";

  /** The window's tab keys, each from the results of the second console; snaps their trees. */
  static final String KEYS = RESULTS + "snap results\nkey Tab control\nframe\nsnap tab\n"
      + RESULTS + "key PageDown control\nframe\nsnap down\n"
      + RESULTS + "key PageUp control\nframe\nsnap up\n";

  @Test
  void theWindowsTabKeysSwitchItsTabsAlsoFromAConsolesResults() throws Exception {
    var app = console(SHOP);
    c.run(app, TWO + KEYS);
    var results = c.tree("results");
    assertTrue(PaletteTest.focused(results).contains("role=grid"), PaletteTest.focused(results));
    for (var snap : List.of("tab", "down", "up")) {
      assertEquals("shop-prod: shop (1)", PaletteTest.active(c.tree(snap)), c.tree(snap));
    }
  }

  @Test
  void theTabKeysSwitchATornOffWindowsTabsAlsoFromAConsolesResults() throws Exception {
    var app = console(SHOP);
    c.run(
        app,
        "press #tab-0 right\nframe\nadvance 1\nframe\n"
            + "press role=menuitem label=\"Move to new window\"\nframe\nadvance 1\nframe\n"
            + "window \"shop-prod: shop\"\nkey N control\nframe\n" + SETTLE + type(COUNT) + RUN
            + KEYS);
    for (var snap : List.of("tab", "down", "up")) {
      var window = c.tree("shop-prod-shop-" + snap);
      assertEquals("shop-prod: shop (1)", PaletteTest.active(window), window);
    }
  }

  /**
   * The Edit menu, from the palette, acts on the editor of the console in front, also in a window
   * of its own, whose app holds the editor.
   */
  @Test
  void theEditMenuUndoesInTheEditorOfTheConsoleInFront() throws Exception {
    var app = console(SHOP);
    var window = "shop-prod: shop";
    c.run(
        app,
        ConsoleTransactions.tearOff(window) + ConsoleTransactions.in(window) + "press #sql\n"
            + type(COUNT) + PaletteTest.PALETTE + "type \"undo\"\nframe\nsnap undo\nkey Enter\n"
            + PaletteTest.SHOWN + "snap undone\n");
    var undo = c.tree("shop-prod-shop-undo");
    assertEquals("Edit: Undo", PaletteTest.options(undo).getFirst(), undo);
    var undone = c.tree("shop-prod-shop-undone");
    assertFalse(line(undone, "#sql").contains("count"), undone);
  }

  @Test
  void findAndReplaceWorkInTheEditor() throws Exception {
    var app = console(SHOP);
    c.run(
        app,
        type(COUNT + ";\n" + ORDERS + ";") + "key H control\nframe\nadvance 1\nframe\n"
            + "type \"orders\"\nframe\npress role=textbox label=\"Replace\"\ntype \"sales\"\n"
            + "key Enter control alt\nframe\nsnap replaced\n");
    String replaced = c.tree("replaced");
    assertTrue(line(replaced, "#sql").contains("FROM sales;\\nSELECT * FROM sales;"), replaced);
  }

  @Test
  void theDatabaseSwitchesByWhatTheServerCanDo() throws Exception {
    // PostgreSQL connects anew to another database.
    var app = console(SHOP);
    c.run(app, type(COUNT) + RUN + "press #database\nframe\nadvance 1\nframe\nsnap databases\n");
    String databases = c.tree("databases");
    assertTrue(databases.contains("label=\"analytics\""), databases);
    c.run(
        app,
        "press role=menuitem label=\"analytics\"\nframe\nadvance 1\nframe\npress #sql\n" + RUN
            + "snap analytics\n");
    String analytics = c.tree("analytics");
    assertTrue(tabs(analytics).startsWith("shop-prod: analytics,"), analytics);
    assertTrue(servers.calls.contains("open " + PG + "/analytics"), servers.calls.toString());
    // The connection to shop closes on a thread of its own, which nothing in the script awaits.
    eventually(() -> servers.closed.contains(PG + "/shop"));
  }

  /** MariaDB with a second database of the user's, so that a console takes none by itself. */
  static void twoDatabases(FakeServers servers) {
    servers.serve(MARIA, Provider.MARIADB, "11.4.2-MariaDB", MARIA_OUTLINE + "archive\n");
  }

  @Test
  void aConsoleOpensOnTheDatabaseSelectedInTheTree() throws Exception {
    var app = c.app(SHOP);
    c.ready(app, SHOP);
    c.run(
        app,
        START + open("shop-prod") + SETTLE + "press role=treeitem label=\"analytics\"\n"
            + "key N control\nframe\nadvance 1\nframe\n" + SETTLE + "snap opened\n");
    String opened = c.tree("opened");
    assertTrue(near(opened, "#database").contains("\"analytics\""), opened);
    assertTrue(tabs(opened).startsWith("shop-prod: analytics"), opened);
  }

  @Test
  void aConsoleTakesTheOneDatabaseOfTheUsersWhereTheProfileNamesNone() throws Exception {
    // Run before the tree connected: the console waits for its databases, then takes inventory.
    var app = console(INVENTORY);
    c.run(app, type(COUNT) + RUN + "snap ran\n");
    String ran = c.tree("ran");
    assertTrue(near(ran, "#database").contains("\"inventory\""), ran);
    assertTrue(tabs(ran).startsWith("inventory: inventory"), ran);
    // Opened once the tree read them, it shows that one before anything runs.
    c.run(app, "key N control\nframe\nadvance 1\nframe\nsnap second\n");
    String second = c.tree("second");
    assertTrue(near(second, "#database").contains("\"inventory\""), second);
    assertEquals("inventory", app.state().consoles(null).getLast().database);
  }

  @Test
  void mariaDbSwitchesTheDatabaseOnItsConnection() throws Exception {
    twoDatabases(servers);
    var app = console(INVENTORY);
    c.run(app, "snap none\n");
    assertTrue(near(c.tree("none"), "#database").contains("\"No database\""), c.tree("none"));
    // Of two databases of the user's, the console takes neither by itself.
    c.run(app, type(COUNT) + RUN + "snap ran\n");
    assertTrue(near(c.tree("ran"), "#database").contains("\"No database\""), c.tree("ran"));
    c.run(
        app,
        "press #database\nframe\nadvance 1\nframe\n"
            + "press role=menuitem label=\"inventory\"\nframe\nadvance 1\nframe\n" + SETTLE
            + "snap inventory\n");
    assertTrue(servers.calls.contains("use " + MARIA + " inventory"), servers.calls.toString());
    assertEquals(
        3, servers.calls.stream().filter(k -> k.equals("open " + MARIA)).count());
    assertTrue(tabs(c.tree("inventory")).startsWith("inventory: inventory,"));
  }

  @Test
  void theServersWordsKeepThePasswordOut() throws Exception {
    servers.statement(
        "SELECT secret",
        // Positioned, so that the editor marks it too.
        List.of(new Failure(
            Failure.Kind.OTHER,
            "no such user " + PASSWORD,
            "",
            0,
            "SELECT ".length() + 1,
            "",
            0,
            0,
            "",
            "",
            "try " + PASSWORD,
            "")),
        new Message("a note on " + PASSWORD, "01000", 0),
        new Message("a note", PASSWORD, 0)); // a state of the server's choosing
    var app = console(SHOP);
    c.run(
        app,
        type("SELECT secret") + RUN + "snap error\npress role=tab label=\"Messages\"\n"
            + "frame\nsnap messages\n");
    c.noPassword();
    assertTrue(c.tree("error").contains(ConnectionException.WITHHELD), c.tree("error"));
  }

  @Test
  void aConsoleTornOffSaysWhyItCouldNotConnectAndTriesAgainItself() throws Exception {
    servers.serve(PG, Provider.POSTGRESQL, "16.4", CatalogTreeTest.PG_OUTLINE, "another");
    var app = console(SHOP);
    c.run(
        app,
        "press #tab-0 right\nframe\nadvance 1\nframe\n"
            + "press role=menuitem label=\"Move to new window\"\nframe\nadvance 1\nframe\n"
            + "window \"shop-prod: shop\"\n" + type(COUNT) + RUN + "snap refused\n");
    String window = c.tree("shop-prod-shop-refused");
    assertTrue(line(window, "#unconnected").contains("label=\"Login refused\""), window);
    assertTrue(window.contains("role=button label=\"Enter password…\""), window);
    assertFalse(line(window, "#run ").contains("busy"), window);
    assertTrue(line(window, "#run ").contains("label=\"Run\""), window);
    assertFalse(status(window).contains("Ran"), window);
    // Its window says it: the tree's callout does not say it again.
    c.run(app, """
            window main
            press role=treeitem label="shop-prod"
            frame
            advance 1
            frame
            snap main
            """);
    String main = c.tree("main");
    assertTrue(line(main, "role=treeitem").contains("selected"), main);
    assertFalse(main.contains("role=note label=\"Login refused\""), main);
    servers.serve(PG, Provider.POSTGRESQL, "16.4", CatalogTreeTest.PG_OUTLINE, PASSWORD);
    c.run(
        app,
        "window \"shop-prod: shop\"\npress role=button label=\"Try again\"\nframe\n" + SETTLE
            + "snap ran\n");
    window = c.tree("shop-prod-shop-ran");
    assertTrue(status(window).contains("\"Ran in 4.0 ms · 1 row\""), window);
    assertFalse(window.contains("#unconnected"), window);
  }

  @Test
  void aTornOffConsoleAsksForThePasswordInItsOwnWindow() throws Exception {
    servers.serve(PG, Provider.POSTGRESQL, "16.4", CatalogTreeTest.PG_OUTLINE, "another");
    var app = console(SHOP);
    c.run(
        app,
        "press #tab-0 right\nframe\nadvance 1\nframe\n"
            + "press role=menuitem label=\"Move to new window\"\nframe\nadvance 1\nframe\n"
            + "window \"shop-prod: shop\"\n" + type(COUNT) + RUN
            + "press role=button label=\"Enter password…\"\nframe\nadvance 1\nframe\nsnap asked\n");
    String window = c.tree("shop-prod-shop-asked");
    assertTrue(window.contains("role=dialog label=\"Password for shop-prod\""), window);
    assertFalse(c.tree("asked").contains("role=dialog"), c.tree("asked"));
    c.run(
        app,
        "window \"shop-prod: shop\"\npress #password\ntype \"another\"\n"
            + "press role=button label=\"Connect\"\nframe\nadvance 1\nframe\n" + SETTLE
            + "snap ran\n");
    window = c.tree("shop-prod-shop-ran");
    assertTrue(status(window).contains("\"Ran in 4.0 ms · 1 row\""), window);
  }

  @Test
  void thePasswordAskedInAWindowThatClosesIsAskedInTheMainOne() throws Exception {
    servers.serve(PG, Provider.POSTGRESQL, "16.4", CatalogTreeTest.PG_OUTLINE, "another");
    var app = console(SHOP);
    c.run(
        app,
        "press #tab-0 right\nframe\nadvance 1\nframe\n"
            + "press role=menuitem label=\"Move to new window\"\nframe\nadvance 1\nframe\n"
            + "window \"shop-prod: shop\"\n" + type(COUNT) + RUN
            + "press role=button label=\"Enter password…\"\nframe\nadvance 1\nframe\n"
            + "close\nframe\nwindow main\nframe\nadvance 1\nframe\nsnap main\n");
    assertEquals(1, app.windows().all().size());
    String main = c.tree("main");
    assertTrue(main.contains("role=dialog label=\"Password for shop-prod\""), main);
  }

  @Test
  void aCancelledSwitchLeavesTheDatabaseTheConnectionIsOn() throws Exception {
    twoDatabases(servers);
    var app = console(INVENTORY);
    c.run(app, type(COUNT) + RUN);
    var key = "use " + MARIA + " inventory";
    servers.hold(key);
    c.run(app, """
            press #database
            frame
            advance 1
            frame
            press role=menuitem label="inventory"
            frame
            advance 1
            frame
            snap switching
            """);
    eventually(() -> servers.calls.contains(key));
    String switching = c.tree("switching");
    assertTrue(status(switching).contains("\"Switching to inventory…\""), switching);
    assertTrue(near(switching, "#database").contains("\"No database\""), switching);
    c.run(
        app,
        "advance 0.5\nframe\nadvance 1\nframe\npress role=button label=\"Cancel\"\nframe\nframe\nsnap cancelled\n");
    eventually(() -> servers.interrupted.contains(key));
    String cancelled = c.tree("cancelled");
    assertTrue(near(cancelled, "#database").contains("\"No database\""), cancelled);
    assertEquals("", tab(app).database);
    // Whether the switch took effect is not known: the next statement runs on a new connection.
    eventually(() -> servers.closed.contains(MARIA));
    c.run(app, "press #sql\n" + RUN);
    assertEquals(
        4, servers.calls.stream().filter(k -> k.equals("open " + MARIA)).count());
  }

  @Test
  void aStatementWhosePortionCameAfterCancelIsClosed() throws Exception {
    var app = console(SHOP);
    c.run(app, type(COUNT + ";") + RUN);
    var key = "run " + PG + " " + ORDERS;
    var gate = servers.hold(key);
    c.run(app, type("\n" + ORDERS) + "key Enter control\nframe\nframe\n");
    eventually(() -> servers.calls.contains(key));
    // Its first portion is read, with more to come, but not delivered before Cancel.
    gate.countDown();
    eventually(() -> servers.done.contains(key));
    c.run(
        app,
        "advance 0.5\nframe\nadvance 1\nframe\npress role=button label=\"Cancel\"\nframe\n" + SETTLE
            + "snap cancelled\n");
    assertTrue(status(c.tree("cancelled")).contains("\"Cancelled\""), c.tree("cancelled"));
    eventually(() -> servers.calls.contains("close " + PG + " " + ORDERS));
  }

  @Test
  void aResultThatEndsAsTheNextOfItsStatementComesHasNoLoadingRow() throws Exception {
    var both = "CALL report()"; // one statement, whose procedure gives rows, then a count
    servers.statement(both, List.of(FakeServers.made(250, "id: bigint"), new Result.Count(5)));
    var app = console(SHOP);
    c.run(app, type(both) + RUN + "scroll #grid row 180\nframe\nframe\n" + SETTLE + "snap ended\n");
    String ended = c.tree("ended");
    assertTrue(tabs(ended).endsWith("Result 1,Result 2,Messages"), tabs(ended));
    assertTrue(near(ended, "#result-status").contains("\"250 rows ·"), ended);
    // Not a plain read, it was read to its end: two portions' time.
    assertTrue(status(ended).contains("\"Ran in 8.0 ms · 250 rows · 5 rows changed\""), ended);
  }

  @Test
  void aConsoleWaitsForItsConnectionAndSaysWhyItCouldNot() throws Exception {
    var app = c.app(SHOP);
    c.ready(app, SHOP);
    servers.fail(
        "open " + PG + "/shop", FakeServers.notConnected(ConnectionException.Failure.UNREACHABLE));
    c.run(
        app,
        START + menu("shop-prod", "New console") + SETTLE + type(COUNT) + RUN + "snap failed\n");
    String failed = c.tree("failed");
    assertTrue(line(failed, "role=note").contains("label=\""), failed);
    assertTrue(failed.contains("label=\"Try again\""), failed);
    servers.heal("open " + PG + "/shop");
    c.run(app, "press #try-again\nframe\n" + SETTLE + "snap ran\n");
    assertTrue(status(c.tree("ran")).contains("\"Ran in 4.0 ms · 1 row\""), c.tree("ran"));
  }

  /** A change of the connect timeout while the console connects leaves what its failure names. */
  @Test
  void aConsolesTimeoutNamesTheTimeItsAttemptWasGiven() throws Exception {
    new SettingsStore(dir.resolve("config"))
        .save(Settings.DEFAULT.withConnectTimeout(Duration.ofSeconds(1)));
    var app = c.app(SHOP);
    c.ready(app, SHOP);
    var key = "open " + PG + "/shop";
    servers.hold(key, 1); // the tree's opening passes, the console's is held until it times out
    c.run(
        app,
        START + open("shop-prod") + SETTLE + menu("shop-prod", "New console") + SETTLE + type(COUNT)
            + "key Enter control\nframe\n");
    eventually(() -> servers.calls.stream().filter(key::equals).count() >= 2);
    app.post(
        () -> app.state().choose(app.state().settings.withConnectTimeout(Duration.ofSeconds(30))));
    c.run(app, SETTLE + "snap failed\n");
    String failed = c.tree("failed");
    assertTrue(failed.contains("did not answer on port 5432 within 1 second."), failed);
    assertEquals(Duration.ofSeconds(30), app.state().settings.connectTimeout());
  }

  @Test
  void aConsolesFailureToConnectIsSaidInTheConsoleAloneWhileItIsShown() throws Exception {
    var app = c.app(SHOP);
    c.ready(app, SHOP);
    servers.fail(
        "open " + PG + "/shop", FakeServers.notConnected(ConnectionException.Failure.UNREACHABLE));
    c.run(
        app,
        START + menu("shop-prod", "New console") + SETTLE + type(COUNT) + RUN
            + "press role=treeitem label=\"shop-prod\"\nframe\nadvance 1\nframe\nsnap failed\n");
    String failed = c.tree("failed");
    assertTrue(line(failed, "#unconnected").contains("\"The server cannot be reached\""), failed);
    assertTrue(line(failed, "role=treeitem").contains("selected"), failed);
    assertEquals(1, notes(failed), failed);
    // Another tab in front: the tree's callout says it again.
    c.run(app, menu("shop-prod", "New console") + SETTLE + "snap behind\n");
    String behind = c.tree("behind");
    assertFalse(behind.contains("#unconnected"), behind);
    assertEquals(1, notes(behind), behind);
  }

  @Test
  void anOpenReadShowsItsCursorAndStopsAfterBeingIdle() throws Exception {
    var app = console(SHOP);
    c.run(app, type(ORDERS) + RUN + "snap open\n");
    String open = c.tree("open");
    assertTrue(near(open, "#result-status").contains("200 rows so far · cursor open"), open);
    assertTrue(open.contains("role=button label=\"Stop reading\""), open);
    var output = tab(app).outputs.getFirst();
    assertTrue(output.more);
    assertFalse(output.cut);

    c.run(app, "advance " + ConsoleTab.IDLE_SECONDS + "\nframe\n" + SETTLE + "snap idle\n");
    assertTrue(servers.calls.contains("close " + PG + " " + ORDERS), servers.calls.toString());
    assertFalse(output.more);
    assertTrue(output.cut);
    assertEquals(200, output.rows.size());
    String idle = c.tree("idle");
    assertTrue(
        near(idle, "#result-status")
            .contains("the first 200 rows; reading stopped after being idle"),
        idle);
    assertFalse(idle.contains("role=button label=\"Stop reading\""), idle);
    assertTrue(tab(app).connected());
    assertTrue(servers.closed.isEmpty(), servers.closed.toString());

    // Scrolling past the loaded rows reads nothing more.
    c.run(app, "scroll #grid row 180\nframe\nframe\n" + SETTLE);
    assertFalse(
        servers.calls.contains("next " + PG + " " + ORDERS + " 200"), servers.calls.toString());
    assertEquals(200, output.rows.size());
  }

  @Test
  void readingAnotherPortionRestartsTheIdleBoundAndStopReadingGivesUpAtOnce() throws Exception {
    var app = console(SHOP);
    c.run(app, type(ORDERS) + RUN);
    var output = tab(app).outputs.getFirst();
    c.run(app, "advance 20\nframe\n");
    assertFalse(servers.calls.contains("close " + PG + " " + ORDERS), servers.calls.toString());
    assertTrue(output.more);

    // While a portion is being read, Stop reading is not offered.
    var next = "next " + PG + " " + ORDERS + " 200";
    var gate = servers.hold(next);
    try {
      c.run(app, "scroll #grid row 180\nframe\nframe\n");
      eventually(() -> servers.calls.contains(next));
      c.run(app, "advance 1\nframe\nsnap reading\n");
      assertFalse(
          c.tree("reading").contains("role=button label=\"Stop reading\""), c.tree("reading"));
    } finally {
      gate.countDown();
    }
    c.run(app, SETTLE + "snap more\n");
    assertEquals(400, output.rows.size());
    assertTrue(c.tree("more").contains("role=button label=\"Stop reading\""), c.tree("more"));

    // 20 s more (40 s since the first portion, 20 s since the second): still open.
    c.run(app, "advance 20\nframe\n");
    assertFalse(servers.calls.contains("close " + PG + " " + ORDERS), servers.calls.toString());
    assertTrue(output.more);

    // Stop reading gives it up at once without closing the session.
    c.run(app, "press role=button label=\"Stop reading\"\nframe\n" + SETTLE + "snap stopped\n");
    assertTrue(servers.calls.contains("close " + PG + " " + ORDERS), servers.calls.toString());
    assertFalse(output.more);
    assertTrue(output.cut);
    assertEquals(400, output.rows.size());
    String stopped = c.tree("stopped");
    assertTrue(
        near(stopped, "#result-status").contains("the first 400 rows; reading stopped"), stopped);
    assertFalse(stopped.contains("role=button label=\"Stop reading\""), stopped);
    assertTrue(tab(app).connected());
    assertTrue(servers.closed.isEmpty(), servers.closed.toString());

    // Scrolling reads nothing more, and the next statement runs on the same session.
    c.run(app, "scroll #grid row 380\nframe\nframe\n" + SETTLE);
    assertFalse(
        servers.calls.contains("next " + PG + " " + ORDERS + " 400"), servers.calls.toString());
    c.run(app, "press #sql\nkey A control\nkey Delete\n" + type(COUNT) + RUN + "snap next\n");
    assertTrue(status(c.tree("next")).contains("\"Ran in 4.0 ms · 1 row\""), c.tree("next"));
    // The tree's, the console's and the estimates' connection: the session is the same.
    assertEquals(
        3, servers.calls.stream().filter(k -> k.equals("open " + PG + "/shop")).count());
  }

  @Test
  void controlAltLFormatsSqlOrMarksAnUnclosedConstruct() throws Exception {
    var app = console(SHOP);
    c.run(
        app,
        type("SELECT id, total FROM orders WHERE paid = true AND total > 10 ORDER BY id DESC;")
            + "key L control alt\nframe\nsnap formatted\n");
    var expected = """
        SELECT id,
               total
        FROM orders
        WHERE paid = true
          AND total > 10
        ORDER BY id DESC;""";
    assertEquals(expected, tab(app).text);
    assertTrue(
        line(c.tree("formatted"), "#sql").contains("SELECT id,\\n       total\\nFROM orders"),
        c.tree("formatted"));

    c.run(
        app,
        "key A control\nkey Delete\n" + type("SELECT 'open")
            + "key L control alt\nframe\nsnap unclosed\n");
    assertEquals("SELECT 'open", tab(app).text);
    assertTrue(
        c.tree("unclosed").contains("A string without its closing quote"), c.tree("unclosed"));
  }

  @Test
  void theSessionsSqlModeSetsHowItsTextIsRead() throws Exception {
    servers.sqlMode(MARIA, "PIPES_AS_CONCAT,ANSI_QUOTES,IGNORE_SPACE,MSSQL,NO_KEY_OPTIONS");
    var app = console(INVENTORY);
    // Before the session opens, the dialect's default takes the quote for a string's.
    var text = "SELECT 1 AS [O'Brien];   SELECT 2;";
    c.run(app, type(text) + "key L control alt\nframe\n");
    assertEquals(text, tab(app).text);
    assertEquals(1, tab(app).statements(Provider.MARIADB).statements().size());
    // Once it opened, the brackets quote a name, as its mode says.
    c.run(app, "key A control\nkey Delete\n" + type(COUNT) + RUN);
    assertTrue(servers.calls.contains("quoting " + MARIA), servers.calls.toString());
    c.run(app, "key A control\nkey Delete\n" + type(text) + "key L control alt\nframe\n");
    assertEquals("SELECT 1 AS [O'Brien];\n\nSELECT 2;", tab(app).text);
    assertEquals(2, tab(app).statements(Provider.MARIADB).statements().size());
  }

  @Test
  void aLazyReadStopsAndIsGivenUpAtKeptRows() throws Exception {
    ConsoleTab.kept = 400;
    try {
      var app = console(SHOP);
      c.run(app, type(ORDERS) + RUN);
      var output = tab(app).outputs.getFirst();
      assertTrue(output.more);
      assertEquals(200, output.rows.size());

      // Second portion reaches the limit; a second SETTLE waits for the give-up it starts.
      c.run(app, "scroll #grid row 180\nframe\nframe\n" + SETTLE + SETTLE + "snap capped\n");
      assertEquals(400, output.rows.size());
      assertFalse(output.more);
      assertTrue(output.cut);
      assertTrue(servers.calls.contains("close " + PG + " " + ORDERS), servers.calls.toString());
      String capped = c.tree("capped");
      assertTrue(
          near(capped, "#result-status")
              .contains("the first 400 rows; limit reached, the rest was not read"),
          capped);
      assertFalse(capped.contains("role=button label=\"Stop reading\""), capped);

      c.run(app, "scroll #grid row 380\nframe\nframe\n" + SETTLE);
      assertFalse(
          servers.calls.contains("next " + PG + " " + ORDERS + " 400"), servers.calls.toString());
    } finally {
      ConsoleTab.kept = ConsoleTab.KEPT;
    }
  }

  /** The callouts that say the server cannot be reached. */
  private static long notes(String tree) {
    return tree.lines()
        .filter(l -> l.contains("role=note label=\"The server cannot be reached\""))
        .count();
  }

  @Test
  void namedParametersExplainPlanAndResultExportWorkInConsole() throws Exception {
    var bound = "SELECT id, status FROM orders WHERE customer_id = 42 AND status = 'paid'";
    var planJson = """
        [
          {
            "Plan": {
              "Node Type": "Seq Scan",
              "Relation Name": "orders",
              "Total Cost": 420.5,
              "Plan Rows": 12000
            },
            "Planning Time": 0.35
          }
        ]""";
    servers
        .statement(
            bound,
            List.of(new Result.Rows(
                List.of(
                    new dev.hoori.db.core.data.Field(
                        "id", "bigint", dev.hoori.db.core.data.Kind.INTEGER),
                    new dev.hoori.db.core.data.Field(
                        "status", "text", dev.hoori.db.core.data.Kind.TEXT)),
                0,
                List.of(List.of(101L, "paid"), List.of(102L, "paid")))))
        .explains(bound, planJson);

    var app = console(SHOP);
    // 1. Named parameters open the parameter dialog, bind values and remember them.
    c.run(
        app,
        type("SELECT id, status FROM orders WHERE customer_id = :cid AND status = :status")
            + "key Enter control\nframe\nadvance 1\nframe\nsnap params\n");
    assertTrue(c.tree("params").contains("#parameters-dialog"), c.tree("params"));
    c.run(
        app,
        "press #param-cid\nframe\ntype \"42\"\nframe\n"
            + "press #param-status\nframe\ntype \"paid\"\nframe\n"
            + "press #parameters-run\nframe\nadvance 1\nframe\n"
            + SETTLE
            + "snap ran\n");
    assertEquals(2, tab(app).outputs.getFirst().rows.size());
    assertEquals("42", tab(app).lastParameters.get("cid"));
    assertEquals("paid", tab(app).lastParameters.get("status"));

    // 2. Result export copies CSV to the clipboard.
    c.run(app, """
        press #export
        frame
        advance 1
        frame
        press role=menuitem label="Copy as CSV"
        frame
        """);
    assertEquals("id,status\n101,paid\n102,paid", app.clipboard().read());

    // 3. Explain asks the planner with remembered parameters and shows the Plan tree.
    c.run(
        app,
        "press role=button label=\"Explain\" in #console-actions\nframe\nadvance 1\nframe\n"
            + "press #parameters-run\nframe\nadvance 1\nframe\n"
            + SETTLE
            + "snap plan\n");
    var planTree = c.tree("plan");
    assertTrue(planTree.contains("#plan-tree"), planTree);
    assertTrue(planTree.contains("#plan-inspector"), planTree);
    assertTrue(planTree.contains("#plan-share"), planTree);
    assertTrue(planTree.contains("Seq Scan on orders"), planTree);
    assertTrue(planTree.contains("1 full scan"), planTree);
    assertTrue(planTree.contains("Full table scan"), planTree);
    // Switch to Text and Raw views and copy the plan.
    c.run(app, """
            press role=radio label="Text"
            frame
            advance 1
            frame
            snap plan-text
            press #copy-plan
            frame
            """);
    assertTrue(c.tree("plan-text").contains("#plan-text"), c.tree("plan-text"));
    assertTrue(
        app.clipboard().read().contains("Seq Scan on orders"), app.clipboard().read());
    c.run(app, """
            press role=radio label="Raw"
            frame
            advance 1
            frame
            snap plan-raw
            press #copy-plan
            frame
            """);
    assertTrue(c.tree("plan-raw").contains("#plan-raw"), c.tree("plan-raw"));
    assertTrue(app.clipboard().read().contains("\"Node Type\""), app.clipboard().read());
    // On the planner's link, not the console's session, which ran the statement itself.
    var explained = servers.linked.stream()
        .filter(k -> k.endsWith(" explain " + PG + " " + bound))
        .findFirst()
        .orElseThrow();
    var ran = servers.linked.stream()
        .filter(k -> k.endsWith(" run " + PG + " " + bound))
        .findFirst()
        .orElseThrow();
    assertNotEquals(ran.split(" ")[0], explained.split(" ")[0], servers.linked.toString());
  }

  /** An explained UPDATE is planned, never run: its gutter marker still offers to run it. */
  @Test
  void anExplainedUpdateStaysUnrun() throws Exception {
    var update = "UPDATE orders SET status = 'paid'";
    var app = console(SHOP);
    c.run(
        app,
        open(SHOP.name()) + SETTLE + type(update)
            + "press role=button label=\"Explain\" in #console-actions\nframe\n" + SETTLE
            + "snap explained\n");
    assertTrue(servers.calls.contains("explain " + PG + " " + update), servers.calls.toString());
    assertFalse(
        servers.calls.stream().anyMatch(k -> k.startsWith("run ")), servers.calls.toString());
    var tree = c.tree("explained");
    assertTrue(
        ConsoleEditorTest.gutterLine(tree, 0).contains("role=button label=\"Run statement\""),
        tree);
  }

  /** Explain on a console whose connection is not open opens it and then asks for the plan. */
  @Test
  void anExplainWaitsForTheConnection() throws Exception {
    var app = console(SHOP);
    c.run(
        app,
        type(COUNT) + "press role=button label=\"Explain\" in #console-actions\nframe\n" + SETTLE
            + SETTLE + "snap waited\n");
    assertTrue(servers.calls.contains("explain " + PG + " " + COUNT), servers.calls.toString());
  }

  /** Explain shows Explaining while in flight and can be cancelled after STOP_AFTER. */
  @Test
  void anExplainShowsProgressAndCanBeCancelled() throws Exception {
    var app = console(SHOP);
    var held = servers.hold("explain " + PG + " " + COUNT);
    c.run(
        app,
        open(SHOP.name()) + SETTLE + type(COUNT)
            + "press role=button label=\"Explain\" in #console-actions\nframe\nadvance 1\nframe\nsnap explaining\n");
    var tree = c.tree("explaining");
    assertTrue(tree.contains("Explaining…"), tree);
    assertTrue(tree.contains("#cancel"), tree);
    c.run(app, "advance 1\nframe\npress #cancel\nframe\n");
    held.countDown();
    c.run(app, SETTLE + "snap cancelled\n");
    assertTrue(c.tree("cancelled").contains("Cancelled"), c.tree("cancelled"));
  }

  /**
   * Explain Analyze executes reads immediately with Analyzed badge, confirms write statements and
   * marks them Rolled back, and regular Run auto-upgrades manual EXPLAIN output into PlanView.
   */
  @Test
  void explainAnalyzeAndManualExplainDetection() throws Exception {
    var analyzedJson = """
        [
          {
            "Plan": {
              "Node Type": "Seq Scan",
              "Relation Name": "orders",
              "Total Cost": 220.0,
              "Plan Rows": 1500,
              "Actual Total Time": 4.25,
              "Actual Rows": 1500,
              "Actual Loops": 1
            },
            "Planning Time": 0.2,
            "Execution Time": 4.25
          }
        ]""";
    var update = "UPDATE orders SET status = 'paid' WHERE id = 1";
    var manualExplain = "EXPLAIN (ANALYZE, FORMAT JSON) SELECT * FROM orders";
    servers
        .analyzes(COUNT, analyzedJson)
        .analyzes(update, analyzedJson)
        .statement(
            manualExplain,
            List.of(new Result.Rows(
                List.of(new dev.hoori.db.core.data.Field(
                    "QUERY PLAN", "text", dev.hoori.db.core.data.Kind.TEXT)),
                0,
                List.of(List.of(analyzedJson)))));

    var app = console(SHOP);
    // 1. Explain Analyze on a plain SELECT runs directly via Ctrl+Shift+A.
    c.run(
        app,
        open(SHOP.name())
            + SETTLE
            + type(COUNT)
            + "key A control shift\nframe\n"
            + SETTLE
            + "snap analyzed\n");
    var analyzedTree = c.tree("analyzed");
    assertTrue(servers.calls.contains("analyze " + PG + " " + COUNT), servers.calls.toString());
    assertTrue(analyzedTree.contains("#plan-analyzed"), analyzedTree);
    assertFalse(analyzedTree.contains("#plan-rolled-back"), analyzedTree);

    // 2. Explain Analyze on an UPDATE asks confirmation first, then shows Rolled back badge.
    c.run(
        app,
        "key A control\nkey Backspace\n"
            + type(update)
            + "key A control shift\nframe\nadvance 1\nframe\nsnap confirm\n");
    assertTrue(c.tree("confirm").contains("#run-question"), c.tree("confirm"));
    c.run(app, "press #confirm-run\nframe\n" + SETTLE + "snap rolled\n");
    var rolledTree = c.tree("rolled");
    assertTrue(servers.calls.contains("analyze " + PG + " " + update), servers.calls.toString());
    assertTrue(rolledTree.contains("#plan-rolled-back"), rolledTree);

    // 3. Manual EXPLAIN executed with normal Ctrl+Enter auto-upgrades to PlanView.
    c.run(
        app,
        "key A control\nkey Backspace\n"
            + type(manualExplain)
            + "key Enter control\nframe\n"
            + SETTLE
            + "snap manual\n");
    var manualTree = c.tree("manual");
    assertTrue(manualTree.contains("#plan-tree"), manualTree);
    assertTrue(manualTree.contains("#plan-inspector"), manualTree);
    assertTrue(manualTree.contains("#plan-analyzed"), manualTree);
  }

  /**
   * Explain Analyze runs no write that the rollback may not undo: none on MariaDB, whose ROLLBACK
   * leaves a MyISAM table's rows written, and none that a server may read as two statements.
   */
  @Test
  void explainAnalyzeRefusesWritesItCannotRollBack() throws Exception {
    var maria = console(INVENTORY);
    c.run(
        maria,
        type("UPDATE stock SET qty = 0 WHERE id = 1")
            + "key A control shift\nframe\nadvance 1\nframe\nsnap maria\n");
    var refused = c.tree("maria");
    assertFalse(refused.contains("#run-question"), refused);
    assertTrue(refused.contains("Cannot analyze write statements on this server"), refused);
    // One statement where a backslash does not escape, an UPDATE and a COMMIT where it does.
    var twice = "UPDATE orders SET status = 'x\\' WHERE '; COMMIT; --'";
    var pg = console(SHOP);
    c.run(
        pg,
        open(SHOP.name()) + SETTLE + type(twice.replace("\\", "\\\\"))
            + "key A control shift\nframe\nadvance 1\nframe\nsnap pg\n");
    var split = c.tree("pg");
    assertFalse(split.contains("#run-question"), split);
    assertTrue(split.contains("Cannot analyze: more than one statement"), split);
    assertTrue(
        servers.calls.stream().noneMatch(k -> k.startsWith("analyze ")), servers.calls.toString());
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
    var app = console(SHOP.withColor(Color.TEAL));
    app.state().theme = look.equals("dark") ? Keeping.DARK : Keeping.LIGHT;
    var multi = "SELECT id, total\nFROM orders\nWHERE total > 10";
    servers.statement(multi, List.of(FakeServers.made(1000, "id: bigint", "total: numeric(12,2)")));
    var held = servers.hold("run " + PG + " " + multi);
    // The caret on the middle line of the statement that Control+Enter runs.
    Script.run(
        type(COUNT + ";\n" + multi + ";")
            + "key ArrowUp\nframe\nadvance 1\nframe\nsnap console-marked-" + look
            + "\nkey Enter control\nframe\n" + menu(SHOP.name(), "New console")
            + "frame\nadvance 1\nframe\nsnap console-busy-" + look + "\n",
        app,
        out);
    held.countDown();
    c.run(app, SETTLE);
  }
}
