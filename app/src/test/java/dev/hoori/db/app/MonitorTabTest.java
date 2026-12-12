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
import static dev.hoori.db.app.FakeServers.session;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rethinkj.ui.App;
import com.rethinkj.ui.kit.Theme;
import dev.hoori.db.core.connection.Settings;
import dev.hoori.db.core.execution.Failure;
import dev.hoori.db.core.monitor.Block;
import dev.hoori.db.core.monitor.Counter;
import dev.hoori.db.core.monitor.Credentials;
import dev.hoori.db.core.monitor.ServerVariable;
import dev.hoori.db.core.query.QueryException;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The server monitor: a connection's sessions in a tab, read on a session of its own. */
class MonitorTabTest {

  static final String READ = "sessions " + PG;
  static final String TAB = "shop-prod: Server monitor";

  /** Lets the time pass, and what it read in. */
  static String after(int seconds) {
    return "advance " + seconds + "\nframe\nawait\nframe\n";
  }

  @TempDir
  Path dir;

  final CatalogTreeTest c = new CatalogTreeTest();

  @BeforeEach
  void setUp() throws Exception {
    c.dir = dir;
    c.setUp();
    c.servers.sessions(
        PG,
        session("101", "ada", "SELECT pg_sleep(60)"),
        session("102", "bob", ""),
        session("103", "eve", "SELECT 'the key is " + PASSWORD + "'"));
  }

  @AfterEach
  void tearDown() throws Exception {
    c.tearDown();
  }

  /** The app with shop-prod connected and its monitor open from its menu. */
  App<State> monitor() throws Exception {
    var app = c.app(SHOP);
    c.ready(app, SHOP);
    c.run(
        app,
        START
            + open("shop-prod")
            + SETTLE
            + menu("shop-prod", "Server tools", "Server monitor")
            + SETTLE);
    return app;
  }

  long reads() {
    return c.servers.calls.stream().filter(READ::equals).count();
  }

  /** The line of the tree with the text. */
  static String line(String tree, String text) {
    return tree.lines()
        .filter(l -> l.contains(text))
        .findFirst()
        .orElseThrow(() -> new AssertionError(text + " in\n" + tree))
        .strip();
  }

  /** The lines of the grid's row, counted from 0. */
  static String row(String tree, int row) {
    int from = tree.indexOf("#row-" + row + " role=row");
    int to = tree.indexOf("#row-" + (row + 1) + " role=row");
    return tree.substring(from, to < 0 ? tree.length() : to);
  }

  @Test
  void theConnectionsMenuOpensTheSessionsOnASessionOfTheMonitorsOwn() throws Exception {
    var app = monitor();
    c.run(app, "snap monitor\n");
    var tree = c.tree("monitor");
    assertTrue(tree.contains("label=\"" + TAB + "\""), tree);
    assertTrue(tree.contains("SELECT pg_sleep(60)"), tree);
    assertTrue(tree.contains("\"4 sessions\""), tree);
    // The monitor's own session, first, is marked.
    assertTrue(row(tree, 0).contains("label=\"person\""), row(tree, 0));
    assertFalse(row(tree, 1).contains("label=\"person\""), row(tree, 1));
    // Its own connection, behind the tree's: the second link that was opened.
    assertTrue(c.servers.linked.contains("2 " + READ), c.servers.linked.toString());
    assertFalse(c.servers.linked.contains("1 " + READ), c.servers.linked.toString());
  }

  @Test
  void aSessionWhoseClosingFailsSaysSoInTheNotices() throws Exception {
    var app = monitor();
    c.servers.failsAtClose(
        PG, FakeServers.serverError(Failure.Kind.CONNECTION_LOST, "it did not end"));
    c.run(app, "key W control\nframe\nadvance 1\nframe\n" + SETTLE);
    CatalogTreeTest.eventually(() -> !app.state().notices.isEmpty());
    var notice = app.state().notices.getFirst();
    assertTrue(notice.what().contains("Closing the monitor's session failed: it did not end"));
    assertTrue(notice.failure());
  }

  @Test
  void theFileMenuOpensItOnceAConnectionIsSelected() throws Exception {
    var app = monitor();
    c.run(app, "key W control\nframe\nadvance 1\nframe\n" + SETTLE);
    c.run(app, "press role=treeitem label=\"shop-prod\"\nframe\n");
    c.run(
        app,
        "press #main-menu\nframe\nadvance 1\nframe\npress role=menuitem label=\"File\"\nframe\nadvance 1\nframe\n");
    c.run(app, "press role=menuitem label=\"Server monitor\"\nframe\n" + SETTLE + "snap again\n");
    assertTrue(c.tree("again").contains("label=\"" + TAB + "\""), c.tree("again"));
    // A second time it goes to the tab it has.
    c.run(
        app,
        "press #main-menu\nframe\nadvance 1\nframe\npress role=menuitem label=\"File\"\nframe\nadvance 1\nframe\n");
    c.run(app, "press role=menuitem label=\"Server monitor\"\nframe\n" + SETTLE + "snap once\n");
    var tree = c.tree("once");
    assertEquals(1, tree.split("role=tab label=\"" + TAB, -1).length - 1, tree);
  }

  @Test
  void itReadsAgainAtTheInterval() throws Exception {
    var app = monitor();
    long first = reads();
    c.run(app, after(5));
    assertEquals(first + 1, reads());
    // The next interval counts from the read's end.
    c.run(app, after(4));
    assertEquals(first + 1, reads());
    c.run(app, after(1));
    assertEquals(first + 2, reads());
  }

  @Test
  void theIntervalCanBeChanged() throws Exception {
    var app = monitor();
    c.run(app, "press #interval\nframe\nadvance 1\nframe\nsnap intervals\n");
    c.run(app, "press label=\"Every 1 s\"\nframe\nadvance 1\nframe\nsnap every\n");
    assertTrue(c.tree("every").contains("\"Every 1 s\""), c.tree("every"));
    // What the step's time began has come in.
    c.run(app, "await\nframe\n");
    long first = reads();
    c.run(app, after(1) + after(1));
    assertEquals(first + 2, reads());
  }

  @Test
  void pausedItReadsOnlyByHandAndResumedAtOnce() throws Exception {
    var app = monitor();
    c.run(app, "press #pause\nframe\nsnap paused\n");
    var tree = c.tree("paused");
    // The toggle says what it does now, beside a badge that says it is paused.
    assertTrue(
        tree.contains("#pause role=button label=\"Resume\" ")
            && line(tree, "#pause role=button").endsWith(" checked"),
        tree);
    assertTrue(tree.contains("#paused") && tree.contains("\"Paused\""), tree);
    long first = reads();
    c.run(app, after(30) + after(30));
    assertEquals(first, reads());
    c.run(app, "press #refresh\nframe\nawait\nframe\n");
    assertEquals(first + 1, reads());
    c.run(app, after(30));
    assertEquals(first + 1, reads());
    c.run(app, "press #pause\nframe\nawait\nframe\n");
    assertEquals(first + 2, reads());
  }

  @Test
  void aHiddenTabDoesNotReadUntilItIsShownAgain() throws Exception {
    var app = monitor();
    // A console in front of it.
    c.run(app, "key N control\nframe\nadvance 1\nframe\n" + SETTLE);
    long first = reads();
    c.run(app, after(30) + after(30));
    assertEquals(first, reads());
    c.run(app, "press role=tab label=\"" + TAB + "\"\nframe\nawait\nframe\n");
    assertEquals(first + 1, reads());
  }

  @Test
  void closingTheTabEndsItsSession() throws Exception {
    var app = monitor();
    int closed = c.servers.closed.size();
    c.run(app, "key W control\nframe\nadvance 1\nframe\n" + SETTLE);
    assertEquals(closed + 1, c.servers.closed.size(), c.servers.closed.toString());
    long first = reads();
    c.run(app, after(30));
    assertEquals(first, reads());
  }

  @Test
  void disconnectingEndsItsSessionAndConnectingOpensItAnew() throws Exception {
    var app = monitor();
    int closed = c.servers.closed.size();
    c.run(app, menu("shop-prod", "Disconnect") + SETTLE + "snap disconnected\n");
    // The tree's connection and the monitor's.
    assertEquals(closed + 2, c.servers.closed.size(), c.servers.closed.toString());
    var tree = c.tree("disconnected");
    assertTrue(tree.contains("\"Disconnected\""), tree);
    // What was read stays.
    assertTrue(tree.contains("SELECT pg_sleep(60)"), tree);
    long first = reads();
    c.run(app, "press role=button label=\"Connect\"\nframe\n" + SETTLE + SETTLE);
    assertEquals(first + 1, reads());
  }

  @Test
  void aHiddenTabConnectedAnewReadsOnlyOnceShown() throws Exception {
    var app = monitor();
    c.run(app, "key N control\nframe\nadvance 1\nframe\n" + SETTLE);
    c.run(app, menu("shop-prod", "Disconnect") + SETTLE);
    long first = reads();
    c.run(app, open("shop-prod") + SETTLE + SETTLE + "snap connected\n");
    assertTrue(c.tree("connected").contains("label=\"shop-prod\""), c.tree("connected"));
    assertEquals(first, reads());
    c.run(app, "press role=tab label=\"" + TAB + "\"\nframe\nawait\nframe\n");
    assertEquals(first + 1, reads());
  }

  @Test
  void theVariablesOfTheServerBeforeAreReadAgainOnceConnectedAnew() throws Exception {
    var key = "variables " + PG;
    var app = monitor();
    c.run(app, "press role=radio label=\"Variables\"\n" + SHOWN + SETTLE);
    c.run(app, "press role=radio label=\"Sessions\"\n" + SHOWN + SETTLE);
    c.run(app, menu("shop-prod", "Disconnect") + SETTLE);
    c.run(app, "press role=button label=\"Connect\"\nframe\n" + SETTLE + SETTLE);
    long first = c.servers.calls.stream().filter(key::equals).count();
    assertEquals(1, first);
    c.run(app, "press role=radio label=\"Variables\"\n" + SHOWN + SETTLE);
    assertEquals(first + 1, c.servers.calls.stream().filter(key::equals).count());
  }

  /** Selects the session of the row, counted from 0, the monitor's own first. */
  static String pick(int row) {
    return "press #cell-" + row + "-1\nframe\n";
  }

  static final String SHOWN = "frame\nadvance 1\nframe\n";

  @Test
  void cancelAsksFirstNamingTheSessionThenReadsAgain() throws Exception {
    var app = monitor();
    c.run(app, pick(1) + "press #cancel-statement\n" + SHOWN + "snap asked\n");
    var asked = c.tree("asked");
    assertTrue(asked.contains("Cancel the statement?"), asked);
    assertTrue(asked.contains("Session 101 of ada, from psql (10.0.0.101:5000), runs:"), asked);
    assertTrue(asked.contains("SELECT pg_sleep(60)"), asked);
    long first = reads();
    c.run(app, "press #question-go\n" + SHOWN + SETTLE + "snap cancelled\n");
    assertTrue(c.servers.linked.contains("2 cancel " + PG + " 101"), c.servers.linked.toString());
    assertTrue(reads() > first);
    var tree = c.tree("cancelled");
    assertTrue(tree.contains("\"Cancel requested for session 101\""), tree);
    assertFalse(tree.contains("SELECT pg_sleep(60)"), tree);
    // The session stays selected, and runs nothing now.
    assertTrue(line(tree, "#cancel-statement").contains("disabled"), tree);
  }

  @Test
  void declinedNothingIsSent() throws Exception {
    var app = monitor();
    c.run(app, pick(1) + "press #cancel-statement\n" + SHOWN);
    c.run(app, "press #question-keep\n" + SHOWN + SETTLE + "snap kept\n");
    assertFalse(c.servers.calls.stream().anyMatch(k -> k.startsWith("cancel ")));
    assertFalse(c.tree("kept").contains("Cancel the statement?"), c.tree("kept"));
  }

  @Test
  void endAsksFirstThenTheSessionIsGone() throws Exception {
    var app = monitor();
    c.run(app, pick(2) + "press #end-session\n" + SHOWN + "snap asked\n");
    var asked = c.tree("asked");
    assertTrue(asked.contains("End the session?"), asked);
    assertTrue(asked.contains("Session 102 of bob, from psql (10.0.0.102:5000), idle."), asked);
    c.run(app, "press #question-go\n" + SHOWN + SETTLE + "snap ended\n");
    assertTrue(c.servers.calls.contains("end " + PG + " 102"), c.servers.calls.toString());
    var tree = c.tree("ended");
    assertTrue(tree.contains("\"End requested for session 102\""), tree);
    assertTrue(tree.contains("\"3 sessions\""), tree);
  }

  @Test
  void theContextMenuAsksToo() throws Exception {
    var app = monitor();
    c.run(app, pick(1) + "press #cell-1-1 right\n" + SHOWN + "snap menu\n");
    var menu = c.tree("menu");
    assertFalse(line(menu, "label=\"Cancel statement…\"").contains("disabled"), menu);
    c.run(app, "press role=menuitem label=\"End session…\"\n" + SHOWN + "snap asked\n");
    assertTrue(c.tree("asked").contains("End the session?"), c.tree("asked"));
  }

  @Test
  void theMonitorsOwnSessionCannotBeEndedOrCancelled() throws Exception {
    var app = monitor();
    c.run(app, pick(0) + "snap own\n");
    var tree = c.tree("own");
    assertTrue(line(tree, "#end-session").contains("disabled"), tree);
    assertTrue(line(tree, "#cancel-statement").contains("disabled"), tree);
    c.run(app, "press #cell-0-1 right\n" + SHOWN + "snap menu\n");
    var menu = c.tree("menu");
    assertTrue(line(menu, "label=\"End session…\"").contains("disabled"), menu);
    assertTrue(line(menu, "label=\"Cancel statement…\"").contains("disabled"), menu);
  }

  @Test
  void aSessionThatEndedMeanwhileIsSaidSo() throws Exception {
    var app = monitor();
    c.run(app, pick(2) + "press #end-session\n" + SHOWN);
    c.servers.sessions(PG, session("101", "ada", "SELECT pg_sleep(60)"));
    c.run(app, "press #question-go\n" + SHOWN + SETTLE + "snap gone\n");
    // The read after the answer shows it gone: nothing is sent.
    assertTrue(c.tree("gone").contains("\"Session 102 has ended\""), c.tree("gone"));
    assertFalse(c.servers.calls.stream().anyMatch(k -> k.startsWith("end ")));
  }

  @Test
  void aRefusalShowsTheServersWords() throws Exception {
    var app = monitor();
    c.servers.fail(
        "end " + PG + " 102", FakeServers.queryFailure(QueryException.Failure.ACCESS_DENIED));
    c.run(app, pick(2) + "press #end-session\n" + SHOWN);
    c.run(app, "press #question-go\n" + SHOWN + SETTLE + "snap refused\n");
    var tree = c.tree("refused");
    assertTrue(tree.contains("Not ended"), tree);
    assertTrue(tree.contains("The server does not let this user do that to session 102."), tree);
    c.run(app, "press #close in #refused\n" + SHOWN + "snap dismissed\n");
    assertFalse(c.tree("dismissed").contains("Not ended"), c.tree("dismissed"));
  }

  @Test
  void theVariablesAreReadWhenShownAndByRefreshAndFiltered() throws Exception {
    c.servers.variables(
        PG,
        new ServerVariable("max_connections", "100", "configuration file"),
        new ServerVariable("work_mem", "4MB", "default"),
        new ServerVariable("shared_buffers", "128MB", "configuration file"));
    var app = monitor();
    c.run(app, "press role=radio label=\"Variables\"\n" + SHOWN + SETTLE + "snap variables\n");
    var tree = c.tree("variables");
    assertTrue(tree.contains("\"work_mem\"") && tree.contains("\"4MB\""), tree);
    assertTrue(tree.contains("\"3 variables\""), tree);
    // Read by Refresh alone, it has no interval to choose.
    assertTrue(line(tree, "#interval").contains("disabled"), tree);
    assertTrue(line(tree, "#pause").contains("disabled"), tree);
    assertTrue(c.servers.linked.contains("2 variables " + PG), c.servers.linked.toString());
    long read = c.servers.calls.stream().filter(("variables " + PG)::equals).count();
    c.run(app, after(30) + after(30));
    assertEquals(
        read, c.servers.calls.stream().filter(("variables " + PG)::equals).count());
    c.run(app, "press #cell-0-2\nframe\n" + filter("config") + "snap filtered\n");
    var filtered = c.tree("filtered");
    assertTrue(filtered.contains("\"2 of 3 variables\""), filtered);
    assertFalse(filtered.contains("\"work_mem\""), filtered);
    c.run(app, "press #refresh\nframe\nawait\nframe\n");
    assertEquals(
        read + 1, c.servers.calls.stream().filter(("variables " + PG)::equals).count());
  }

  @Test
  void theStatusIsReadAtTheIntervalWhileShown() throws Exception {
    c.servers.counters(PG, new Counter("commits", "42"), new Counter("rollbacks", "3"));
    var app = monitor();
    c.run(app, "press role=radio label=\"Status\"\n" + SHOWN + SETTLE + "snap status\n");
    var tree = c.tree("status");
    assertTrue(tree.contains("\"commits\"") && tree.contains("\"42\""), tree);
    assertTrue(tree.contains("\"2 counters\""), tree);
    long status = c.servers.calls.stream().filter(("status " + PG)::equals).count();
    long sessions = reads();
    c.run(app, after(5));
    assertEquals(
        status + 1, c.servers.calls.stream().filter(("status " + PG)::equals).count());
    // Only the view shown is read.
    assertEquals(sessions, reads());
  }

  @Test
  void theLocksLeadToTheSessionThatBlocks() throws Exception {
    c.servers.locks(PG, new Block("101", "102", "public.orders", "ShareLock"));
    var app = monitor();
    c.run(app, "press role=radio label=\"Locks\"\n" + SHOWN + SETTLE + "snap locks\n");
    var tree = c.tree("locks");
    assertTrue(tree.contains("\"public.orders\"") && tree.contains("\"ShareLock\""), tree);
    assertTrue(tree.contains("\"1 wait\""), tree);
    c.run(app, "press #cell-0-1 clicks 2\n" + SHOWN + SETTLE + "snap blocker\n");
    var blocker = c.tree("blocker");
    assertTrue(line(blocker, "role=radio label=\"Sessions\"").contains("checked"), blocker);
    // The session that blocks is selected, to be ended.
    assertTrue(row(blocker, 2).contains("selected"), row(blocker, 2));
    assertFalse(line(blocker, "#end-session").contains("disabled"), blocker);
  }

  @Test
  void aReadAtTheIntervalIsQuietUntilItTakesLong() throws Exception {
    var app = monitor();
    var held = c.servers.hold(READ);
    c.run(app, "advance 5\nframe\nframe\nsnap quiet\n");
    var quiet = c.tree("quiet");
    var monitor = app.state().monitors(null).getFirst();
    assertTrue(monitor.reading != null);
    assertFalse(monitor.busy());
    assertFalse(line(quiet, "role=tab label=\"" + TAB).contains("busy"), quiet);
    assertFalse(line(quiet, "#refresh").contains("busy"), quiet);
    assertTrue(quiet.contains("\"Updated "), quiet);
    c.run(app, "advance 1\nframe\nframe\nsnap slow\n");
    assertTrue(monitor.busy());
    assertTrue(line(c.tree("slow"), "#refresh").contains("busy"), c.tree("slow"));
    held.countDown();
    c.run(app, "await\nframe\n");
    assertFalse(monitor.busy());
  }

  @Test
  void aLostConnectionStaysSaidAcrossViewsAndTryAgainOpensItAnew() throws Exception {
    var app = monitor();
    c.servers.fail(READ, FakeServers.queryFailure(QueryException.Failure.CONNECTION_LOST));
    c.run(app, after(5) + "snap lost\n");
    assertTrue(c.tree("lost").contains("\"Try again\""), c.tree("lost"));
    c.run(app, "press role=radio label=\"Status\"\n" + SHOWN + SETTLE + "snap switched\n");
    var switched = c.tree("switched");
    assertTrue(switched.contains("\"Try again\""), switched);
    assertTrue(line(switched, "#interval").contains("disabled"), switched);
    c.servers.heal(READ);
    long status = c.servers.calls.stream().filter(("status " + PG)::equals).count();
    c.run(app, "press role=button label=\"Try again\"\n" + SHOWN + SETTLE + "snap again\n");
    assertEquals(
        status + 1, c.servers.calls.stream().filter(("status " + PG)::equals).count());
    assertFalse(c.tree("again").contains("\"Try again\""), c.tree("again"));
  }

  @Test
  void aViewTheServerRefusesIsReadAgainOnlyByHand() throws Exception {
    var key = "status " + PG;
    c.servers.fail(key, FakeServers.queryFailure(QueryException.Failure.ACCESS_DENIED));
    var app = monitor();
    c.run(app, "press role=radio label=\"Status\"\n" + SHOWN + SETTLE + "snap denied\n");
    var denied = c.tree("denied");
    assertTrue(denied.contains("Access denied"), denied);
    long first = c.servers.calls.stream().filter(key::equals).count();
    c.run(app, after(5) + after(5) + "snap later\n");
    assertEquals(first, c.servers.calls.stream().filter(key::equals).count());
    assertFalse(c.tree("later").contains("Reading the status counters"), c.tree("later"));
    // Its interval does nothing, until a read by hand gets through.
    assertTrue(line(c.tree("later"), "#interval").contains("disabled"), c.tree("later"));
    assertTrue(line(c.tree("later"), "#pause role=button").contains("disabled"), c.tree("later"));
    // Shown again, it is not read by itself.
    c.run(app, "press role=radio label=\"Sessions\"\n" + SHOWN + SETTLE);
    c.run(app, "press role=radio label=\"Status\"\n" + SHOWN + SETTLE + "snap back\n");
    assertEquals(first, c.servers.calls.stream().filter(key::equals).count());
    assertTrue(c.tree("back").contains("Access denied"), c.tree("back"));
    c.servers.heal(key);
    c.run(app, "press role=button label=\"Try again\"\n" + SHOWN + SETTLE + "snap read\n");
    assertEquals(first + 1, c.servers.calls.stream().filter(key::equals).count());
    assertFalse(line(c.tree("read"), "#interval").contains("disabled"), c.tree("read"));
  }

  @Test
  void unsupportedLocksStopPollingUntilRefreshFindsSupport() throws Exception {
    c.servers.locks(PG, (Block[]) null);
    var app = monitor();
    c.run(app, "press role=radio label=\"Locks\"\n" + SHOWN + SETTLE + "snap locks\n");
    assertTrue(
        c.tree("locks").contains("The server does not tell who holds a lock."), c.tree("locks"));
    long first = c.servers.calls.stream().filter(("locks " + PG)::equals).count();
    c.run(app, after(5) + after(5) + "snap later\n");
    assertEquals(first, c.servers.calls.stream().filter(("locks " + PG)::equals).count());
    assertTrue(line(c.tree("later"), "#pause").contains("disabled"), c.tree("later"));

    c.servers.locks(PG);
    c.run(app, "press #refresh\n" + SHOWN + SETTLE + "snap supported\n");
    var supported = c.tree("supported");
    assertTrue(supported.contains("No session waits for a lock"), supported);
    assertFalse(line(supported, "#pause").contains("disabled"), supported);
    c.run(app, after(5));
    assertEquals(
        first + 2, c.servers.calls.stream().filter(("locks " + PG)::equals).count());
  }

  @Test
  void theActionsWaitForTheSessionsOfANewSession() throws Exception {
    var app = monitor();
    c.run(app, pick(1));
    c.servers.fail(READ, FakeServers.queryFailure(QueryException.Failure.CONNECTION_LOST));
    c.run(app, after(5));
    c.servers.heal(READ);
    var held = c.servers.hold(READ);
    c.run(app, "press role=button label=\"Try again\"\n" + SHOWN + "snap reading\n");
    var reading = c.tree("reading");
    assertTrue(line(reading, "#cancel-statement").contains("disabled"), reading);
    assertTrue(line(reading, "#end-session").contains("disabled"), reading);
    // What the session before read is gone.
    assertFalse(reading.contains("SELECT pg_sleep(60)"), reading);
    held.countDown();
    c.run(app, SETTLE + pick(1) + "snap read\n");
    assertFalse(line(c.tree("read"), "#cancel-statement").contains("disabled"), c.tree("read"));
  }

  @Test
  void withTwoSessionsSelectedNoActionRuns() throws Exception {
    var app = monitor();
    c.run(app, pick(1) + "press #cell-2-1 shift\nframe\nsnap two\n");
    var two = c.tree("two");
    assertTrue(row(two, 1).contains("selected") && row(two, 2).contains("selected"), two);
    assertTrue(line(two, "#cancel-statement").contains("disabled"), two);
    assertTrue(line(two, "#end-session").contains("disabled"), two);
    c.run(app, "press #cell-1-1 right\n" + SHOWN + "snap menu\n");
    var menu = c.tree("menu");
    assertTrue(line(menu, "label=\"End session…\"").contains("disabled"), menu);
  }

  @Test
  void anActionReachesOnlyTheSessionAsAskedAndNothingIsReadMeanwhile() throws Exception {
    var app = monitor();
    c.run(app, pick(1) + "press #cancel-statement\n" + SHOWN);
    long first = reads();
    c.run(app, after(30));
    assertEquals(first, reads());
    // Session 101 ended and another began under its id.
    c.servers.sessions(PG, session("101", "ada", "SELECT pg_sleep(60)", "a later start"));
    c.run(app, "press #question-go\n" + SHOWN + SETTLE + "snap other\n");
    var other = c.tree("other");
    assertTrue(other.contains("\"Session 101 has ended\""), other);
    assertFalse(c.servers.calls.stream().anyMatch(k -> k.startsWith("cancel ")));
    assertTrue(other.contains("SELECT pg_sleep(60)"), other);
  }

  @Test
  void theLocksSelectionGoesWhereAnotherWaitTakesItsRow() throws Exception {
    c.servers.locks(
        PG,
        new Block("101", "102", "public.orders", "ShareLock"),
        new Block("103", "102", "public.items", "ShareLock"));
    var app = monitor();
    c.run(app, "press role=radio label=\"Locks\"\n" + SHOWN + SETTLE);
    c.run(app, "press #cell-1-2\nframe\nsnap picked\n");
    assertTrue(row(c.tree("picked"), 1).contains("selected"), c.tree("picked"));
    // The same again keeps it.
    c.run(app, after(5) + "snap same\n");
    assertTrue(row(c.tree("same"), 1).contains("selected"), c.tree("same"));
    // A wait on another object is another wait.
    c.servers.locks(
        PG,
        new Block("101", "102", "public.orders", "ShareLock"),
        new Block("103", "102", "public.lines", "ShareLock"));
    c.run(app, after(5) + "snap other\n");
    assertFalse(row(c.tree("other"), 1).contains("selected"), c.tree("other"));
    c.run(app, "press #cell-1-2\nframe\n");
    c.servers.locks(
        PG,
        new Block("101", "102", "public.orders", "ShareLock"),
        new Block("104", "101", "public.items", "ShareLock"));
    c.run(app, after(5) + "snap changed\n");
    assertFalse(row(c.tree("changed"), 1).contains("selected"), c.tree("changed"));
    // The context menu goes to the session that blocks.
    c.run(app, "press #cell-0-2\nframe\npress #cell-0-2 right\n" + SHOWN + "snap menu\n");
    c.run(app, "press role=menuitem label=\"Go to blocking session\"\n" + SHOWN + SETTLE);
    c.run(app, "snap blocker\n");
    var blocker = c.tree("blocker");
    assertTrue(line(blocker, "role=radio label=\"Sessions\"").contains("checked"), blocker);
    assertTrue(row(blocker, 2).contains("selected"), row(blocker, 2));
  }

  /** Starts a read at the interval, held at its gate, with the session of row 1 selected. */
  CountDownLatch heldRead(App<State> app) throws Exception {
    c.run(app, pick(1));
    var held = c.servers.hold(READ);
    c.run(app, "advance 5\nframe\nframe\n");
    return held;
  }

  @Test
  void aReadThatShowsTheSessionRunningAnotherStatementClosesTheQuestion() throws Exception {
    var app = monitor();
    var held = heldRead(app);
    c.run(app, "press #cancel-statement\n" + SHOWN);
    c.servers.sessions(PG, session("101", "ada", "SELECT 2"), session("102", "bob", ""));
    held.countDown();
    c.run(app, "await\nframe\n" + SHOWN + "snap closed\n");
    var closed = c.tree("closed");
    assertFalse(closed.contains("Cancel the statement?"), closed);
    assertTrue(closed.contains("\"Session 101 runs something else now\""), closed);
    assertFalse(c.servers.calls.stream().anyMatch(k -> k.startsWith("cancel ")));
  }

  @Test
  void anAnswerGivenWhileTheSessionsAreReadWaitsForThemAndIsCheckedAgainstThem() throws Exception {
    var app = monitor();
    var held = heldRead(app);
    c.run(app, "press #cancel-statement\n" + SHOWN);
    c.servers.sessions(PG, session("101", "ada", "SELECT 2"), session("102", "bob", ""));
    c.run(app, "press #question-go\n" + SHOWN + "snap waiting\n");
    var waiting = c.tree("waiting");
    // Only the action that runs is busy; the other is off meanwhile.
    assertTrue(line(waiting, "#cancel-statement").contains("busy"), waiting);
    assertFalse(line(waiting, "#end-session").contains("busy"), waiting);
    assertTrue(line(waiting, "#end-session").contains("disabled"), waiting);
    held.countDown();
    c.run(app, "await\nframe\n" + SETTLE + "snap checked\n");
    assertFalse(c.servers.calls.stream().anyMatch(k -> k.startsWith("cancel ")));
    assertTrue(
        c.tree("checked").contains("\"Session 101 runs something else now\""), c.tree("checked"));
  }

  @Test
  void anAnswerGivenWhileTheSessionsAreReadGoesOutWhereTheyShowItUnchanged() throws Exception {
    var app = monitor();
    var held = heldRead(app);
    c.run(app, "press #end-session\n" + SHOWN + "press #question-go\n" + SHOWN);
    assertFalse(c.servers.calls.stream().anyMatch(k -> k.startsWith("end ")));
    held.countDown();
    c.run(app, "await\nframe\n" + SETTLE + "snap ended\n");
    assertTrue(c.servers.calls.contains("end " + PG + " 101"), c.servers.calls.toString());
    assertTrue(c.tree("ended").contains("\"End requested for session 101\""), c.tree("ended"));
  }

  @Test
  void aSessionWhoseIdCameBackWithAnotherStartIsNoLongerSelected() throws Exception {
    var app = monitor();
    c.run(app, pick(1));
    c.servers.sessions(
        PG,
        session("101", "ada", "SELECT pg_sleep(60)", "a later start"),
        session("102", "bob", ""),
        session("103", "eve", "SELECT 1"));
    c.run(app, after(5) + "snap again\n");
    var again = c.tree("again");
    assertFalse(row(again, 1).contains("selected"), row(again, 1));
    assertTrue(line(again, "#cancel-statement").contains("disabled"), again);
  }

  @Test
  void theVariablesSelectionFollowsItsItemsWhereAReadMovesOrDropsThem() throws Exception {
    c.servers.variables(
        PG,
        new ServerVariable("a_setting", "1", "default"),
        new ServerVariable("b_setting", "2", "default"),
        new ServerVariable("c_setting", "3", "default"));
    var app = monitor();
    c.run(app, "press role=radio label=\"Variables\"\n" + SHOWN + SETTLE);
    // Rows 0 and 1, the cursor on row 1.
    c.run(app, "press #cell-0-0\nframe\npress #cell-1-0 shift\nframe\n");
    var monitor = app.state().monitors(null).getFirst();
    assertEquals(2, monitor.variables.selection.rowCount());
    c.run(app, "press #refresh\nframe\nawait\nframe\n");
    assertEquals(2, monitor.variables.selection.rowCount());
    c.servers.variables(
        PG,
        new ServerVariable("0_new", "0", "default"),
        new ServerVariable("1_new", "1", "default"),
        new ServerVariable("b_setting", "2", "default"),
        new ServerVariable("c_setting", "3", "default"));
    // a_setting is gone and b_setting moved down a row: the selection stays on b_setting.
    c.run(app, "press #refresh\nframe\nawait\nframe\n");
    assertEquals(1, monitor.variables.selection.rowCount(), monitor.variables.selection.toString());
    assertEquals(2, monitor.variables.selection.row());
  }

  @Test
  void aNewSessionOfTheMonitorClearsWhatTheOldOneSelectedAndWasRefused() throws Exception {
    var app = monitor();
    c.servers.fail(
        "end " + PG + " 102", FakeServers.queryFailure(QueryException.Failure.ACCESS_DENIED));
    c.run(app, pick(2) + "press #end-session\n" + SHOWN + "press #question-go\n" + SHOWN + SETTLE);
    var monitor = app.state().monitors(null).getFirst();
    assertTrue(monitor.refused != null);
    monitor.variables.selection.select(0, 0);
    monitor.status.selection.select(0, 0);
    monitor.locks.selection.select(0, 0);
    c.servers.fail(READ, FakeServers.queryFailure(QueryException.Failure.CONNECTION_LOST));
    c.run(app, after(5));
    c.servers.heal(READ);
    c.run(app, "press role=button label=\"Try again\"\n" + SHOWN + SETTLE + "snap anew\n");
    assertTrue(monitor.refused == null);
    assertFalse(c.tree("anew").contains("Not ended"), c.tree("anew"));
    assertTrue(monitor.variables.selection.isEmpty());
    assertTrue(monitor.status.selection.isEmpty());
    assertTrue(monitor.locks.selection.isEmpty());
  }

  @Test
  void aReadWhenTheTabIsShownAgainOrAfterAFailedFirstReadIsQuiet() throws Exception {
    var status = "status " + PG;
    c.servers.fail(status, FakeServers.queryFailure(QueryException.Failure.OTHER));
    var app = monitor();
    var monitor = app.state().monitors(null).getFirst();
    c.run(app, "press role=radio label=\"Status\"\n" + SHOWN + SETTLE + "snap failed\n");
    assertTrue(c.tree("failed").contains("Could not be read"), c.tree("failed"));
    c.servers.heal(status);
    var held = c.servers.hold(status);
    c.run(app, "advance 5\nframe\nframe\n");
    assertTrue(monitor.reading != null);
    assertFalse(monitor.busy());
    held.countDown();
    c.run(app, "await\nframe\n");
    // Behind a console, a tick comes; shown again, it reads quietly.
    c.run(app, "key N control\nframe\nadvance 1\nframe\n" + SETTLE + after(5));
    assertTrue(monitor.due());
    held = c.servers.hold(status);
    c.run(app, "press role=tab label=\"" + TAB + "\"\nframe\nframe\n");
    assertTrue(monitor.reading != null);
    assertFalse(monitor.busy());
    // Refresh while it runs shows it.
    c.run(app, "press #refresh\nframe\nsnap shown\n");
    assertTrue(monitor.busy());
    assertTrue(line(c.tree("shown"), "#refresh").contains("busy"), c.tree("shown"));
    held.countDown();
    c.run(app, "await\nframe\n");
    assertFalse(monitor.busy());
  }

  @Test
  void tryAgainIsNotQuiet() throws Exception {
    var app = monitor();
    var monitor = app.state().monitors(null).getFirst();
    c.servers.fail(READ, FakeServers.queryFailure(QueryException.Failure.CONNECTION_LOST));
    c.run(app, after(5));
    c.servers.heal(READ);
    var held = c.servers.hold(READ);
    c.run(app, "press role=button label=\"Try again\"\nframe\nframe\n");
    assertTrue(monitor.busy());
    held.countDown();
    c.run(app, "await\nframe\n");
  }

  @Test
  void aPassingFailureWithRowsShowsInTheStatusLineAndTheGridStays() throws Exception {
    var app = monitor();
    c.run(app, "snap before\n");
    var grid = line(c.tree("before"), "#sessions ");
    c.servers.fail(READ, FakeServers.queryFailure(QueryException.Failure.OTHER));
    c.run(app, after(5) + "snap failed\n");
    var failed = c.tree("failed");
    assertTrue(
        failed.contains("#read-problem") && failed.contains("\"Could not be read\""), failed);
    assertTrue(failed.contains("#try-again"), failed);
    assertFalse(failed.contains("#read-status"), failed);
    // No callout above it: the grid is where it was.
    assertEquals(grid, line(failed, "#sessions "));
    c.servers.heal(READ);
    c.run(app, "advance 1\nframe\npress #try-again\n" + SHOWN + SETTLE + "snap again\n");
    assertFalse(c.tree("again").contains("#read-problem"), c.tree("again"));
    // A refusal stays a callout.
    c.servers.fail(READ, FakeServers.queryFailure(QueryException.Failure.ACCESS_DENIED));
    c.run(app, after(5) + "snap denied\n");
    var denied = c.tree("denied");
    assertTrue(denied.contains("Access denied") && !denied.contains("#read-problem"), denied);
  }

  @Test
  void theTimeOfTheLastReadKeepsItsWidth() throws Exception {
    var app = monitor();
    c.run(app, "snap time\n");
    var status = line(c.tree("time"), "#read-status");
    float width = Theme.DARK.size().control() * 5;
    assertTrue(status.contains(" " + Math.round(width) + "x"), status + " " + width);
  }

  @Test
  void anAnswerWaitingForAReadThatIsGivenUpIsNotSent() throws Exception {
    var app = monitor();
    var monitor = app.state().monitors(null).getFirst();
    var held = heldRead(app);
    c.run(app, "press #cancel-statement\n" + SHOWN + "press #question-go\n" + SHOWN);
    assertTrue(monitor.busy());
    c.run(app, "press role=radio label=\"Status\"\n" + SHOWN + SETTLE + "snap away\n");
    assertFalse(monitor.busy());
    assertTrue(c.tree("away").contains("\"Cancel not sent: the view changed\""), c.tree("away"));
    held.countDown();
    c.run(app, "press role=radio label=\"Sessions\"\n" + SHOWN + SETTLE + after(5));
    assertFalse(c.servers.calls.stream().anyMatch(k -> k.startsWith("cancel ")));
  }

  @Test
  void aDisconnectTakesAPassingFailureAndItsTryAgainAway() throws Exception {
    var app = monitor();
    c.servers.fail(READ, FakeServers.queryFailure(QueryException.Failure.OTHER));
    c.run(app, after(5) + "snap failed\n");
    assertTrue(c.tree("failed").contains("#try-again"), c.tree("failed"));
    c.run(app, menu("shop-prod", "Disconnect") + SETTLE + "snap disconnected\n");
    var disconnected = c.tree("disconnected");
    assertFalse(disconnected.contains("#try-again"), disconnected);
    assertFalse(disconnected.contains("#read-problem"), disconnected);
    assertTrue(app.state().monitors(null).getFirst().problem() == null);
  }

  @Test
  void theActionsTakeTheOneSelectedRowNotTheCursor() throws Exception {
    var app = monitor();
    // 101, then 103 added and taken away again: the cursor stays on 103.
    c.run(app, pick(1) + "press #cell-3-1 control\nframe\npress #cell-3-1 control\nframe\n");
    var monitor = app.state().monitors(null).getFirst();
    assertEquals(1, monitor.sessions.selection.rowCount(), monitor.sessions.selection.toString());
    c.run(app, "press #end-session\n" + SHOWN + "snap asked\n");
    var asked = c.tree("asked");
    assertTrue(asked.contains("Session 101 of ada"), asked);
    // It stays the target across a read.
    c.run(app, "press #question-keep\n" + SHOWN + after(5) + "snap read\n");
    assertEquals("101", monitor.chosen().id());
  }

  @Test
  void theSelectedSessionStaysHighlightedWhenItMovesOntoTheCursor() throws Exception {
    var app = monitor();
    // 103, then 102 added and taken away again: the cursor stays on 102's row.
    c.run(app, pick(3) + "press #cell-2-1 control\nframe\npress #cell-2-1 control\nframe\n");
    var monitor = app.state().monitors(null).getFirst();
    // 102 ends, so 103 moves onto the cursor's row.
    c.servers.sessions(
        PG, session("101", "ada", "SELECT pg_sleep(60)"), session("103", "eve", "SELECT 1"));
    c.run(app, after(5));
    assertEquals("103", monitor.chosen().id());
    assertEquals(1, monitor.sessions.selection.rowCount(), monitor.sessions.selection.toString());
    assertTrue(monitor.sessions.selection.isRowSelected(2), monitor.sessions.selection.toString());
  }

  @Test
  void aCancelTellsMaskedStatementsApartByWhatTheyRanNotHowTheyRead() throws Exception {
    var key = "sessions " + MYSQL;
    c.servers.sessions(MYSQL, session("101", "ada", "SET PASSWORD = 'one'"));
    var app = c.app(LEGACY);
    c.ready(app, LEGACY);
    c.run(
        app,
        START + open("legacy") + SETTLE
            + "press role=treeitem label=\"legacy\" level=1 right\nframe\nadvance 1\nframe\n"
            + CatalogTreeTest.menuPath("Server tools", "Server monitor") + SETTLE);
    c.run(app, pick(1) + "snap masked\n");
    // Masked as core masks it, the statement does not show its value.
    assertTrue(c.tree("masked").contains(Credentials.REDACTED), c.tree("masked"));
    assertFalse(c.tree("masked").contains("'one'"), c.tree("masked"));
    // Another statement that reads alike once masked comes in while the question is open.
    var held = c.servers.hold(key);
    c.run(app, "advance 5\nframe\nframe\npress #cancel-statement\n" + SHOWN);
    c.servers.sessions(MYSQL, session("101", "ada", "SET PASSWORD = 'two'"));
    held.countDown();
    c.run(app, "await\nframe\n" + SHOWN + "snap cancel\n");
    var cancel = c.tree("cancel");
    assertFalse(cancel.contains("Cancel the statement?"), cancel);
    assertTrue(cancel.contains("\"Session 101 runs something else now\""), cancel);
    // The same statement still is: the cancel goes out.
    c.run(app, "press #cancel-statement\n" + SHOWN + "press #question-go\n" + SHOWN + SETTLE);
    assertTrue(c.servers.calls.contains("cancel " + MYSQL + " 101"), c.servers.calls.toString());
  }

  @Test
  void aViewKeepsItsFailureWhenShownAgain() throws Exception {
    var key = "variables " + PG;
    var app = monitor();
    c.run(app, "press role=radio label=\"Variables\"\n" + SHOWN + SETTLE);
    c.servers.fail(key, FakeServers.queryFailure(QueryException.Failure.OTHER));
    c.run(app, "press #refresh\nframe\nawait\nframe\n");
    c.run(app, "press role=radio label=\"Sessions\"\n" + SHOWN + SETTLE);
    c.run(app, "press role=radio label=\"Variables\"\n" + SHOWN + SETTLE + "snap back\n");
    var back = c.tree("back");
    assertTrue(back.contains("#read-problem") && back.contains("#try-again"), back);
    c.servers.heal(key);
    c.run(app, "press #refresh\nframe\nawait\nframe\n" + SHOWN + "snap read\n");
    assertFalse(c.tree("read").contains("#read-problem"), c.tree("read"));
  }

  @Test
  void aCancelWhoseSessionWentIdleSaysItRunsNothing() throws Exception {
    var app = monitor();
    var held = heldRead(app);
    c.run(app, "press #cancel-statement\n" + SHOWN);
    c.servers.sessions(PG, session("101", "ada", ""), session("102", "bob", ""));
    held.countDown();
    c.run(app, "await\nframe\n" + SHOWN + "snap idle\n");
    assertTrue(c.tree("idle").contains("\"Session 101 runs nothing now\""), c.tree("idle"));
  }

  @Test
  void aBlockerTheUserCannotSeeIsSaidSo() throws Exception {
    c.servers.locks(PG, new Block("101", "93", "public.orders", "ShareLock"));
    var app = monitor();
    c.run(app, "press role=radio label=\"Locks\"\n" + SHOWN + SETTLE);
    c.run(app, "press #cell-0-1 clicks 2\n" + SHOWN + SETTLE + "snap blocker\n");
    var blocker = c.tree("blocker");
    assertTrue(
        blocker.contains("\"Session 93 has ended or is not among the sessions this user can see\""),
        blocker);
  }

  @Test
  void tryAgainInTheStatusLineIsOffWhileAReadShows() throws Exception {
    var app = monitor();
    c.servers.fail(READ, FakeServers.queryFailure(QueryException.Failure.OTHER));
    c.run(app, after(5));
    c.servers.heal(READ);
    var held = c.servers.hold(READ);
    c.run(app, "advance 1\nframe\npress #refresh\nframe\nframe\nsnap reading\n");
    assertTrue(line(c.tree("reading"), "#try-again").contains("disabled"), c.tree("reading"));
    held.countDown();
    c.run(app, "await\nframe\n");
  }

  @Test
  void anAnswerIsCheckedAgainstAReadOfTheSessionsAfterIt() throws Exception {
    var app = monitor();
    c.run(app, pick(1) + "press #cancel-statement\n" + SHOWN);
    long first = reads();
    // Since the question opened, 101 runs another statement.
    c.servers.sessions(PG, session("101", "ada", "SELECT 2"), session("102", "bob", ""));
    c.run(app, "press #question-go\n" + SHOWN + SETTLE + "snap answered\n");
    assertTrue(reads() > first);
    assertFalse(c.servers.calls.stream().anyMatch(k -> k.startsWith("cancel ")));
    assertTrue(
        c.tree("answered").contains("\"Session 101 runs something else now\""), c.tree("answered"));
  }

  @Test
  void severalSelectedSessionsAreClearedWhereAnyOfThemChanged() throws Exception {
    var app = monitor();
    var monitor = app.state().monitors(null).getFirst();
    c.run(app, pick(1) + "press #cell-2-1 shift\nframe\n");
    assertEquals(2, monitor.sessions.selection.rowCount());
    c.run(app, after(5));
    assertEquals(2, monitor.sessions.selection.rowCount());
    // 101 is gone: 102 and 103 move up a row.
    c.servers.sessions(PG, session("102", "bob", ""), session("103", "eve", "SELECT 1"));
    c.run(app, after(5));
    assertTrue(monitor.sessions.selection.isEmpty(), monitor.sessions.selection.toString());
  }

  @Test
  void theStatusSortsByAValueAsANumberShownAsTheServerTellsIt() throws Exception {
    c.servers.counters(
        PG,
        new Counter("commits", "1284711"),
        new Counter("rollbacks", "3"),
        new Counter("ssl", "ON"),
        new Counter("delta", "-12"),
        new Counter("ratio", "12.5"),
        new Counter("missing", ""));
    var app = monitor();
    c.run(app, "press role=radio label=\"Status\"\n" + SHOWN + SETTLE);
    c.run(app, "press role=columnheader label=\"Value\"\nframe\nsnap sorted\n");
    var sorted = c.tree("sorted");
    // Signed numbers and decimals sort numerically. Text follows, including an empty counter.
    assertTrue(row(sorted, 0).contains("\"-12\""), sorted);
    assertTrue(row(sorted, 1).contains("\"rollbacks\""), sorted);
    assertTrue(row(sorted, 2).contains("\"12.5\""), sorted);
    assertTrue(row(sorted, 3).contains("\"1,284,711\""), sorted);
    assertTrue(row(sorted, 4).contains("\"missing\""), sorted);
    assertTrue(row(sorted, 5).contains("\"ON\""), sorted);
    // A value is filtered by its text, as shown.
    c.run(app, "press #cell-5-1\nframe\n" + filter("on") + "snap filtered\n");
    var filtered = c.tree("filtered");
    assertTrue(filtered.contains("\"1 of 6 counters\""), filtered);
    assertTrue(row(filtered, 0).contains("\"ssl\""), filtered);
  }

  /** Filters the column of the cell selected by its text. */
  static String filter(String text) {
    return "key ArrowDown alt\nframe\nadvance 1\nframe\ntype \""
        + text
        + "\"\nframe\nkey Enter\nframe\n"
        + SHOWN;
  }

  @Test
  void aSessionThatAFilterHidesAfterARefreshIsLetGoNotAnotherSelected() throws Exception {
    c.servers.sessions(
        PG,
        session("101", "ada", "SELECT 1"),
        session("102", "bob", ""),
        session("103", "eve", "SELECT 2"));
    var app = monitor();
    var monitor = app.state().monitors(null).getFirst();
    // The active ones alone: the monitor's own, 101 and 103.
    c.run(app, "press #cell-0-2\nframe\n" + filter("active") + pick(1));
    assertEquals("101", monitor.chosen().id());
    // 101 is idle now, which the filter hides: Cancel and End act on no other session.
    c.servers.sessions(
        PG,
        session("101", "ada", ""),
        session("102", "bob", ""),
        session("103", "eve", "SELECT 2"));
    c.run(app, "press #refresh\nframe\nawait\nframe\n" + SHOWN + "snap refreshed\n");
    var refreshed = c.tree("refreshed");
    assertEquals(null, monitor.chosen());
    assertTrue(line(refreshed, "#end-session").contains("disabled"), refreshed);
    assertTrue(line(refreshed, "#cancel-statement").contains("disabled"), refreshed);
  }

  @Test
  void theSessionThatBlocksIsShownWhereAFilterHidesItInTheReadAfter() throws Exception {
    c.servers.sessions(
        PG,
        session("101", "ada", "SELECT 1"),
        session("102", "bob", "SELECT 2"),
        session("103", "eve", "SELECT 3"));
    c.servers.locks(PG, new Block("102", "101", "public.orders", "ShareLock"));
    var app = monitor();
    var monitor = app.state().monitors(null).getFirst();
    c.run(app, "press #cell-0-2\nframe\n" + filter("active"));
    // 101 is idle in the read that going to it starts, which the filter would hide.
    c.servers.sessions(
        PG,
        session("101", "ada", ""),
        session("102", "bob", "SELECT 2"),
        session("103", "eve", "SELECT 3"));
    c.run(
        app,
        "press role=radio label=\"Locks\"\n" + SHOWN + SETTLE + "press #cell-0-1 clicks 2\n" + SHOWN
            + SETTLE + "snap blocker\n");
    var blocker = c.tree("blocker");
    assertEquals("101", monitor.chosen().id());
    assertTrue(blocker.contains("\"4 sessions\""), blocker);
    assertTrue(row(blocker, 1).contains("\"101\"") && row(blocker, 1).contains("selected"));
  }

  @Test
  void theSessionsSortedByTimeAndFilteredByUserStaySoAcrossARefresh() throws Exception {
    c.servers.sessions(
        PG,
        session("101", "ada", "SELECT 1"),
        session("102", "bob", ""),
        session("103", "ada", ""));
    var app = monitor();
    var monitor = app.state().monitors(null).getFirst();
    // The longest first, of ada's alone; each session's time is its id in seconds.
    c.run(app, "press role=columnheader label=\"Time\"\nframe\n".repeat(2));
    c.run(app, "press #cell-0-1\nframe\n" + filter("ada") + pick(1) + "snap arranged\n");
    var arranged = c.tree("arranged");
    assertTrue(line(arranged, "role=columnheader label=\"Time\"").contains("descending"), arranged);
    assertTrue(row(arranged, 0).contains("\"103\""), arranged);
    assertTrue(row(arranged, 1).contains("\"101\"") && row(arranged, 1).contains("selected"));
    assertTrue(arranged.contains("\"2 of 4 sessions\""), arranged);
    assertFalse(arranged.contains("\"bob\""), arranged);
    // 103 ends, and two sessions of ada's that ran longer come.
    c.servers.sessions(
        PG,
        session("101", "ada", "SELECT 1"),
        session("102", "bob", ""),
        session("104", "ada", ""),
        session("105", "ada", "SELECT 2"));
    c.run(app, "press #refresh\nframe\nawait\nframe\n" + SHOWN + "snap refreshed\n");
    var refreshed = c.tree("refreshed");
    assertTrue(line(refreshed, "role=columnheader label=\"Time\"").contains("descending"));
    assertTrue(row(refreshed, 0).contains("\"105\""), refreshed);
    assertTrue(row(refreshed, 1).contains("\"104\""), refreshed);
    // The selection follows its session by its key.
    assertTrue(row(refreshed, 2).contains("\"101\"") && row(refreshed, 2).contains("selected"));
    assertEquals("101", monitor.chosen().id());
    assertTrue(refreshed.contains("\"3 of 5 sessions\""), refreshed);
    assertFalse(refreshed.contains("\"bob\""), refreshed);
  }

  @Test
  void theConnectionsPasswordInAStatementNeverReachesTheTree() throws Exception {
    var app = monitor();
    c.run(app, "snap monitor\n");
    var tree = c.tree("monitor");
    assertFalse(tree.contains(PASSWORD), tree);
    assertTrue(tree.contains("the key is •••"), tree);
  }

  /** A new server monitor starts at the interval configured in settings. */
  @Test
  void aNewMonitorStartsAtTheConfiguredInterval() throws Exception {
    var app = c.app(SHOP);
    c.ready(app, SHOP);
    c.run(app, START + open("shop-prod") + SETTLE);
    app.post(() -> app.state().choose(Settings.DEFAULT.withMonitorInterval(10)));
    c.run(
        app,
        "await\nframe\n" + menu("shop-prod", "Server tools", "Server monitor") + SETTLE
            + "snap ten\n");
    assertTrue(c.tree("ten").contains("\"Every 10 s\""), c.tree("ten"));
    long first = reads();
    c.run(app, after(5));
    assertEquals(first, reads(), "does not read at the 5 s default");
    c.run(app, after(5));
    assertEquals(first + 1, reads(), "reads at 10 s");
  }
}
