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
import org.junit.jupiter.api.AutoClose;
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

  @AutoClose
  private CatalogRig c;

  @BeforeEach
  void setUp() throws Exception {
    c = new CatalogRig(dir);
    c.servers.sessions(
        PG,
        session("101", "ada", "SELECT pg_sleep(60)"),
        session("102", "bob", ""),
        session("103", "eve", "SELECT 'the key is " + PASSWORD + "'"));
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
    var tree = app.tree().dump();
    assertTrue(tree.contains("label=\"" + TAB + "\""), tree);
    assertTrue(tree.contains("Select one session"), tree);
    var selected = c.view(app, pick(1));
    assertTrue(selected.contains("SELECT pg_sleep(60)"), selected);
    assertTrue(selected.contains("psql (10.0.0.101:5000)"), selected);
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
    CatalogRig.eventually(() -> !app.state().notices.isEmpty());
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
    var againTree = c.view(app, "press role=menuitem label=\"Server monitor\"\nframe\n" + SETTLE);
    assertTrue(againTree.contains("label=\"" + TAB + "\""), againTree);
    // A second time it goes to the tab it has.
    c.run(
        app,
        "press #main-menu\nframe\nadvance 1\nframe\npress role=menuitem label=\"File\"\nframe\nadvance 1\nframe\n");
    var tree = c.view(app, "press role=menuitem label=\"Server monitor\"\nframe\n" + SETTLE);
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
    var everyTree = c.view(app, "press label=\"Every 1 s\"\nframe\nadvance 1\nframe\n");
    assertTrue(everyTree.contains("\"Every 1 s\""), everyTree);
    // What the step's time began has come in.
    c.run(app, "await\nframe\n");
    long first = reads();
    c.run(app, after(1) + after(1));
    assertEquals(first + 2, reads());
  }

  @Test
  void pausedItReadsOnlyByHandAndResumedAtOnce() throws Exception {
    var app = monitor();
    var tree = c.view(app, "press #pause\nframe\n");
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
    c.run(app, pick(1));
    int closed = c.servers.closed.size();
    var disconnectedTree = c.view(app, menu("shop-prod", "Disconnect") + SETTLE);
    // The tree closes its connection on a separate thread that the UI does not await.
    CatalogRig.eventually(() -> c.servers.closed.size() >= closed + 2);
    assertEquals(closed + 2, c.servers.closed.size(), c.servers.closed.toString());
    var tree = disconnectedTree;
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
    var connectedTree = c.view(app, open("shop-prod") + SETTLE + SETTLE);
    assertTrue(connectedTree.contains("label=\"shop-prod\""), connectedTree);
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
    var asked = c.view(app, pick(1) + "press #cancel-statement\n" + SHOWN);
    assertTrue(asked.contains("Cancel the statement?"), asked);
    assertTrue(asked.contains("Session 101 of ada, from psql (10.0.0.101:5000), runs:"), asked);
    assertTrue(asked.contains("SELECT pg_sleep(60)"), asked);
    long first = reads();
    var cancelledTree = c.view(app, "press #question-go\n" + SHOWN + SETTLE);
    assertTrue(c.servers.linked.contains("2 cancel " + PG + " 101"), c.servers.linked.toString());
    assertTrue(reads() > first);
    var tree = cancelledTree;
    assertTrue(tree.contains("\"Cancel requested for session 101\""), tree);
    assertFalse(tree.contains("SELECT pg_sleep(60)"), tree);
    // The session stays selected, and runs nothing now.
    assertTrue(line(tree, "#cancel-statement").contains("disabled"), tree);
  }

  @Test
  void declinedNothingIsSent() throws Exception {
    var app = monitor();
    c.run(app, pick(1) + "press #cancel-statement\n" + SHOWN);
    var keptTree = c.view(app, "press #question-keep\n" + SHOWN + SETTLE);
    assertFalse(c.servers.calls.stream().anyMatch(k -> k.startsWith("cancel ")));
    assertFalse(keptTree.contains("Cancel the statement?"), keptTree);
  }

  @Test
  void endAsksFirstThenTheSessionIsGone() throws Exception {
    var app = monitor();
    var asked = c.view(app, pick(2) + "press #end-session\n" + SHOWN);
    assertTrue(asked.contains("End the session?"), asked);
    assertTrue(asked.contains("Session 102 of bob, from psql (10.0.0.102:5000), idle."), asked);
    var endedTree = c.view(app, "press #question-go\n" + SHOWN + SETTLE);
    assertTrue(c.servers.calls.contains("end " + PG + " 102"), c.servers.calls.toString());
    var tree = endedTree;
    assertTrue(tree.contains("\"End requested for session 102\""), tree);
    assertTrue(tree.contains("\"3 sessions\""), tree);
  }

  @Test
  void theContextMenuAsksToo() throws Exception {
    var app = monitor();
    var menu = c.view(app, pick(1) + "press #cell-1-1 right\n" + SHOWN);
    assertFalse(line(menu, "label=\"Cancel statement…\"").contains("disabled"), menu);
    var askedTree = c.view(app, "press role=menuitem label=\"End session…\"\n" + SHOWN);
    assertTrue(askedTree.contains("End the session?"), askedTree);
  }

  @Test
  void theMonitorsOwnSessionCannotBeEndedOrCancelled() throws Exception {
    var app = monitor();
    var tree = c.view(app, pick(0));
    assertTrue(line(tree, "#end-session").contains("disabled"), tree);
    assertTrue(line(tree, "#cancel-statement").contains("disabled"), tree);
    var menu = c.view(app, "press #cell-0-1 right\n" + SHOWN);
    assertTrue(line(menu, "label=\"End session…\"").contains("disabled"), menu);
    assertTrue(line(menu, "label=\"Cancel statement…\"").contains("disabled"), menu);
  }

  @Test
  void aSessionThatEndedMeanwhileIsSaidSo() throws Exception {
    var app = monitor();
    c.run(app, pick(2) + "press #end-session\n" + SHOWN);
    c.servers.sessions(PG, session("101", "ada", "SELECT pg_sleep(60)"));
    var goneTree = c.view(app, "press #question-go\n" + SHOWN + SETTLE);
    // The read after the answer shows it gone: nothing is sent.
    assertTrue(goneTree.contains("\"Session 102 has ended\""), goneTree);
    assertFalse(c.servers.calls.stream().anyMatch(k -> k.startsWith("end ")));
  }

  @Test
  void aRefusalShowsTheServersWords() throws Exception {
    var app = monitor();
    c.servers.fail(
        "end " + PG + " 102", FakeServers.queryFailure(QueryException.Failure.ACCESS_DENIED));
    c.run(app, pick(2) + "press #end-session\n" + SHOWN);
    var tree = c.view(app, "press #question-go\n" + SHOWN + SETTLE);
    assertTrue(tree.contains("Not ended"), tree);
    assertTrue(tree.contains("The server does not let this user do that to session 102."), tree);
    var dismissedTree = c.view(app, "press #close in #refused\n" + SHOWN);
    assertFalse(dismissedTree.contains("Not ended"), dismissedTree);
  }

  @Test
  void theVariablesAreReadWhenShownAndByRefreshAndFiltered() throws Exception {
    c.servers.variables(
        PG,
        new ServerVariable("max_connections", "100", "configuration file"),
        new ServerVariable("work_mem", "4MB", "default"),
        new ServerVariable("shared_buffers", "128MB", "configuration file"));
    var app = monitor();
    var tree = c.view(app, "press role=radio label=\"Variables\"\n" + SHOWN + SETTLE);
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
    var filtered = c.view(app, "press #cell-0-2\nframe\n" + filter("config"));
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
    var tree = c.view(app, "press role=radio label=\"Status\"\n" + SHOWN + SETTLE);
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
    var tree = c.view(
        app, "press #group-active\nframe\npress role=radio label=\"Locks\"\n" + SHOWN + SETTLE);
    assertTrue(tree.contains("\"public.orders\"") && tree.contains("\"ShareLock\""), tree);
    assertTrue(tree.contains("\"1 wait\""), tree);
    var blocker = c.view(app, "press #cell-0-1 clicks 2\n" + SHOWN + SETTLE);
    assertTrue(line(blocker, "role=radio label=\"Sessions\"").contains("checked"), blocker);
    // Go to the idle blocker even though the session filter had hidden it.
    assertTrue(line(blocker, "#group-all").endsWith("checked"), blocker);
    assertTrue(blocker.contains("Session 102"), blocker);
    assertTrue(row(blocker, 2).contains("selected"), row(blocker, 2));
    assertFalse(line(blocker, "#end-session").contains("disabled"), blocker);
  }

  @Test
  void aReadAtTheIntervalIsQuietUntilItTakesLong() throws Exception {
    var app = monitor();
    var held = c.servers.hold(READ);
    var quiet = c.view(app, "advance 5\nframe\nframe\n");
    var monitor = app.state().monitors(null).getFirst();
    assertTrue(monitor.reading != null);
    assertFalse(monitor.busy());
    assertFalse(line(quiet, "role=tab label=\"" + TAB).contains("busy"), quiet);
    assertFalse(line(quiet, "#refresh").contains("busy"), quiet);
    assertTrue(quiet.contains("\"Updated "), quiet);
    var slowTree = c.view(app, "advance 1\nframe\nframe\n");
    assertTrue(monitor.busy());
    assertTrue(line(slowTree, "#refresh").contains("busy"), slowTree);
    held.countDown();
    c.run(app, "await\nframe\n");
    assertFalse(monitor.busy());
  }

  @Test
  void aLostConnectionStaysSaidAcrossViewsAndTryAgainOpensItAnew() throws Exception {
    var app = monitor();
    c.servers.fail(READ, FakeServers.queryFailure(QueryException.Failure.CONNECTION_LOST));
    var lostTree = c.view(app, after(5));
    assertTrue(lostTree.contains("\"Try again\""), lostTree);
    var switched = c.view(app, "press role=radio label=\"Status\"\n" + SHOWN + SETTLE);
    assertTrue(switched.contains("\"Try again\""), switched);
    assertTrue(line(switched, "#interval").contains("disabled"), switched);
    c.servers.heal(READ);
    long status = c.servers.calls.stream().filter(("status " + PG)::equals).count();
    var againTree = c.view(app, "press role=button label=\"Try again\"\n" + SHOWN + SETTLE);
    assertEquals(
        status + 1, c.servers.calls.stream().filter(("status " + PG)::equals).count());
    assertFalse(againTree.contains("\"Try again\""), againTree);
  }

  @Test
  void aViewTheServerRefusesIsReadAgainOnlyByHand() throws Exception {
    var key = "status " + PG;
    c.servers.fail(key, FakeServers.queryFailure(QueryException.Failure.ACCESS_DENIED));
    var app = monitor();
    var denied = c.view(app, "press role=radio label=\"Status\"\n" + SHOWN + SETTLE);
    assertTrue(denied.contains("Access denied"), denied);
    long first = c.servers.calls.stream().filter(key::equals).count();
    var laterTree = c.view(app, after(5) + after(5));
    assertEquals(first, c.servers.calls.stream().filter(key::equals).count());
    assertFalse(laterTree.contains("Reading the status counters"), laterTree);
    // Its interval does nothing, until a read by hand gets through.
    assertTrue(line(laterTree, "#interval").contains("disabled"), laterTree);
    assertTrue(line(laterTree, "#pause role=button").contains("disabled"), laterTree);
    // Shown again, it is not read by itself.
    c.run(app, "press role=radio label=\"Sessions\"\n" + SHOWN + SETTLE);
    var backTree = c.view(app, "press role=radio label=\"Status\"\n" + SHOWN + SETTLE);
    assertEquals(first, c.servers.calls.stream().filter(key::equals).count());
    assertTrue(backTree.contains("Access denied"), backTree);
    c.servers.heal(key);
    var readTree = c.view(app, "press role=button label=\"Try again\"\n" + SHOWN + SETTLE);
    assertEquals(first + 1, c.servers.calls.stream().filter(key::equals).count());
    assertFalse(line(readTree, "#interval").contains("disabled"), readTree);
  }

  @Test
  void unsupportedLocksStopPollingUntilRefreshFindsSupport() throws Exception {
    c.servers.locks(PG, (Block[]) null);
    var app = monitor();
    var locksTree = c.view(app, "press role=radio label=\"Locks\"\n" + SHOWN + SETTLE);
    assertTrue(locksTree.contains("The server does not tell who holds a lock."), locksTree);
    long first = c.servers.calls.stream().filter(("locks " + PG)::equals).count();
    var laterTree = c.view(app, after(5) + after(5));
    assertEquals(first, c.servers.calls.stream().filter(("locks " + PG)::equals).count());
    assertTrue(line(laterTree, "#pause").contains("disabled"), laterTree);

    c.servers.locks(PG);
    var supported = c.view(app, "press #refresh\n" + SHOWN + SETTLE);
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
    var reading = c.view(app, "press role=button label=\"Try again\"\n" + SHOWN);
    assertTrue(line(reading, "#cancel-statement").contains("disabled"), reading);
    assertTrue(line(reading, "#end-session").contains("disabled"), reading);
    // What the session before read is gone.
    assertFalse(reading.contains("SELECT pg_sleep(60)"), reading);
    held.countDown();
    var readTree = c.view(app, SETTLE + pick(1));
    assertFalse(line(readTree, "#cancel-statement").contains("disabled"), readTree);
  }

  @Test
  void withTwoSessionsSelectedNoActionRuns() throws Exception {
    var app = monitor();
    var two = c.view(app, pick(1) + "press #cell-2-1 shift\nframe\n");
    assertTrue(row(two, 1).contains("selected") && row(two, 2).contains("selected"), two);
    assertTrue(line(two, "#cancel-statement").contains("disabled"), two);
    assertTrue(line(two, "#end-session").contains("disabled"), two);
    var menu = c.view(app, "press #cell-1-1 right\n" + SHOWN);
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
    var other = c.view(app, "press #question-go\n" + SHOWN + SETTLE);
    assertTrue(other.contains("\"Session 101 has ended\""), other);
    assertFalse(c.servers.calls.stream().anyMatch(k -> k.startsWith("cancel ")));
    assertFalse(other.contains("#copy-statement"), other);
    var replacement = c.view(app, pick(1));
    assertTrue(replacement.contains("SELECT pg_sleep(60)"), replacement);
  }

  @Test
  void theLocksSelectionGoesWhereAnotherWaitTakesItsRow() throws Exception {
    c.servers.locks(
        PG,
        new Block("101", "102", "public.orders", "ShareLock"),
        new Block("103", "102", "public.items", "ShareLock"));
    var app = monitor();
    c.run(app, "press role=radio label=\"Locks\"\n" + SHOWN + SETTLE);
    var pickedTree = c.view(app, "press #cell-1-2\nframe\n");
    assertTrue(row(pickedTree, 1).contains("selected"), pickedTree);
    // The same again keeps it.
    var sameTree = c.view(app, after(5));
    assertTrue(row(sameTree, 1).contains("selected"), sameTree);
    // A wait on another object is another wait.
    c.servers.locks(
        PG,
        new Block("101", "102", "public.orders", "ShareLock"),
        new Block("103", "102", "public.lines", "ShareLock"));
    var otherTree = c.view(app, after(5));
    assertFalse(row(otherTree, 1).contains("selected"), otherTree);
    c.run(app, "press #cell-1-2\nframe\n");
    c.servers.locks(
        PG,
        new Block("101", "102", "public.orders", "ShareLock"),
        new Block("104", "101", "public.items", "ShareLock"));
    var changedTree = c.view(app, after(5));
    assertFalse(row(changedTree, 1).contains("selected"), changedTree);
    // The context menu goes to the session that blocks.
    c.run(app, "press #cell-0-2\nframe\npress #cell-0-2 right\n" + SHOWN + "snap menu\n");
    c.run(app, "press role=menuitem label=\"Go to blocking session\"\n" + SHOWN + SETTLE);
    var blocker = app.tree().dump();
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
    var closed = c.view(app, "await\nframe\n" + SHOWN);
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
    var waiting = c.view(app, "press #question-go\n" + SHOWN);
    // Only the action that runs is busy; the other is off meanwhile.
    assertTrue(line(waiting, "#cancel-statement").contains("busy"), waiting);
    assertFalse(line(waiting, "#end-session").contains("busy"), waiting);
    assertTrue(line(waiting, "#end-session").contains("disabled"), waiting);
    held.countDown();
    var checkedTree = c.view(app, "await\nframe\n" + SETTLE);
    assertFalse(c.servers.calls.stream().anyMatch(k -> k.startsWith("cancel ")));
    assertTrue(checkedTree.contains("\"Session 101 runs something else now\""), checkedTree);
  }

  @Test
  void anAnswerGivenWhileTheSessionsAreReadGoesOutWhereTheyShowItUnchanged() throws Exception {
    var app = monitor();
    var held = heldRead(app);
    c.run(app, "press #end-session\n" + SHOWN + "press #question-go\n" + SHOWN);
    assertFalse(c.servers.calls.stream().anyMatch(k -> k.startsWith("end ")));
    held.countDown();
    var endedTree = c.view(app, "await\nframe\n" + SETTLE);
    assertTrue(c.servers.calls.contains("end " + PG + " 101"), c.servers.calls.toString());
    assertTrue(endedTree.contains("\"End requested for session 101\""), endedTree);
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
    var again = c.view(app, after(5));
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
    var anewTree = c.view(app, "press role=button label=\"Try again\"\n" + SHOWN + SETTLE);
    assertTrue(monitor.refused == null);
    assertFalse(anewTree.contains("Not ended"), anewTree);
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
    var failedTree = c.view(app, "press role=radio label=\"Status\"\n" + SHOWN + SETTLE);
    assertTrue(failedTree.contains("Could not be read"), failedTree);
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
    var shownTree = c.view(app, "press #refresh\nframe\n");
    assertTrue(monitor.busy());
    assertTrue(line(shownTree, "#refresh").contains("busy"), shownTree);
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
    var beforeTree = app.tree().dump();
    var grid = line(beforeTree, "#sessions ");
    c.servers.fail(READ, FakeServers.queryFailure(QueryException.Failure.OTHER));
    var failed = c.view(app, after(5));
    assertTrue(
        failed.contains("#read-problem") && failed.contains("\"Could not be read\""), failed);
    assertTrue(failed.contains("#try-again"), failed);
    assertFalse(failed.contains("#read-status"), failed);
    // No callout above it: the grid is where it was.
    assertEquals(grid, line(failed, "#sessions "));
    c.servers.heal(READ);
    var againTree = c.view(app, "advance 1\nframe\npress #try-again\n" + SHOWN + SETTLE);
    assertFalse(againTree.contains("#read-problem"), againTree);
    // A refusal stays a callout.
    c.servers.fail(READ, FakeServers.queryFailure(QueryException.Failure.ACCESS_DENIED));
    var denied = c.view(app, after(5));
    assertTrue(denied.contains("Access denied") && !denied.contains("#read-problem"), denied);
  }

  @Test
  void theTimeOfTheLastReadKeepsItsWidth() throws Exception {
    var app = monitor();
    var timeTree = app.tree().dump();
    var status = line(timeTree, "#read-status");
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
    var awayTree = c.view(app, "press role=radio label=\"Status\"\n" + SHOWN + SETTLE);
    assertFalse(monitor.busy());
    assertTrue(awayTree.contains("\"Cancel not sent: the view changed\""), awayTree);
    held.countDown();
    c.run(app, "press role=radio label=\"Sessions\"\n" + SHOWN + SETTLE + after(5));
    assertFalse(c.servers.calls.stream().anyMatch(k -> k.startsWith("cancel ")));
  }

  @Test
  void aDisconnectTakesAPassingFailureAndItsTryAgainAway() throws Exception {
    var app = monitor();
    c.servers.fail(READ, FakeServers.queryFailure(QueryException.Failure.OTHER));
    var failedTree = c.view(app, after(5));
    assertTrue(failedTree.contains("#try-again"), failedTree);
    var disconnected = c.view(app, menu("shop-prod", "Disconnect") + SETTLE);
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
    var asked = c.view(app, "press #end-session\n" + SHOWN);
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
            + CatalogRig.menuPath("Server tools", "Server monitor") + SETTLE);
    var maskedTree = c.view(app, pick(1));
    // Masked as core masks it, the statement does not show its value.
    assertTrue(maskedTree.contains(Credentials.REDACTED), maskedTree);
    assertFalse(maskedTree.contains("'one'"), maskedTree);
    // Another statement that reads alike once masked comes in while the question is open.
    var held = c.servers.hold(key);
    c.run(app, "advance 5\nframe\nframe\npress #cancel-statement\n" + SHOWN);
    c.servers.sessions(MYSQL, session("101", "ada", "SET PASSWORD = 'two'"));
    held.countDown();
    var cancel = c.view(app, "await\nframe\n" + SHOWN);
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
    var back = c.view(app, "press role=radio label=\"Variables\"\n" + SHOWN + SETTLE);
    assertTrue(back.contains("#read-problem") && back.contains("#try-again"), back);
    c.servers.heal(key);
    var readTree = c.view(app, "press #refresh\nframe\nawait\nframe\n" + SHOWN);
    assertFalse(readTree.contains("#read-problem"), readTree);
  }

  @Test
  void aCancelWhoseSessionWentIdleSaysItRunsNothing() throws Exception {
    var app = monitor();
    var held = heldRead(app);
    c.run(app, "press #cancel-statement\n" + SHOWN);
    c.servers.sessions(PG, session("101", "ada", ""), session("102", "bob", ""));
    held.countDown();
    var idleTree = c.view(app, "await\nframe\n" + SHOWN);
    assertTrue(idleTree.contains("\"Session 101 runs nothing now\""), idleTree);
  }

  @Test
  void aBlockerTheUserCannotSeeIsSaidSo() throws Exception {
    c.servers.locks(PG, new Block("101", "93", "public.orders", "ShareLock"));
    var app = monitor();
    c.run(app, "press role=radio label=\"Locks\"\n" + SHOWN + SETTLE);
    var blocker = c.view(app, "press #cell-0-1 clicks 2\n" + SHOWN + SETTLE);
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
    var readingTree = c.view(app, "advance 1\nframe\npress #refresh\nframe\nframe\n");
    assertTrue(line(readingTree, "#try-again").contains("disabled"), readingTree);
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
    var answeredTree = c.view(app, "press #question-go\n" + SHOWN + SETTLE);
    assertTrue(reads() > first);
    assertFalse(c.servers.calls.stream().anyMatch(k -> k.startsWith("cancel ")));
    assertTrue(answeredTree.contains("\"Session 101 runs something else now\""), answeredTree);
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
    var sorted = c.view(app, "press role=columnheader label=\"Value\"\nframe\n");
    // Signed numbers and decimals sort numerically. Text follows, including an empty counter.
    assertTrue(row(sorted, 0).contains("\"-12\""), sorted);
    assertTrue(row(sorted, 1).contains("\"rollbacks\""), sorted);
    assertTrue(row(sorted, 2).contains("\"12.5\""), sorted);
    assertTrue(row(sorted, 3).contains("\"1,284,711\""), sorted);
    assertTrue(row(sorted, 4).contains("\"missing\""), sorted);
    assertTrue(row(sorted, 5).contains("\"ON\""), sorted);
    // A value is filtered by its text, as shown.
    var filtered = c.view(app, "press #cell-5-1\nframe\n" + filter("on"));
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
    var refreshed = c.view(app, "press #refresh\nframe\nawait\nframe\n" + SHOWN);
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
    var blocker = c.view(
        app,
        "press role=radio label=\"Locks\"\n" + SHOWN + SETTLE + "press #cell-0-1 clicks 2\n" + SHOWN
            + SETTLE);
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
    var arranged = c.view(app, "press #cell-0-1\nframe\n" + filter("ada") + pick(1));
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
    var refreshed = c.view(app, "press #refresh\nframe\nawait\nframe\n" + SHOWN);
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
  void aGroupKeepsTheInspectedSessionUntilItLeavesTheGroup() throws Exception {
    var app = monitor();
    var monitor = app.state().monitors(null).getFirst();
    var active = c.view(app, pick(3) + "press #group-active\nframe\nframe\n");
    assertEquals("103", monitor.chosen().id());
    assertTrue(active.contains("Session 103") && active.contains("3 of 4 sessions"), active);
    c.servers.sessions(
        PG,
        session("101", "ada", "SELECT 1"),
        session("103", "eve", ""),
        session("104", "fred", "SELECT 2"));
    var later = c.view(app, after(5));
    assertTrue(monitor.sessions.selection.isEmpty(), later);
    assertFalse(later.contains("#copy-statement"), later);
    assertTrue(line(later, "#end-session").contains("disabled"), later);
    var idle = c.view(app, "press #group-idle\nframe\n" + pick(0));
    assertTrue(idle.contains("Session 103") && idle.contains("No statement reported"), idle);
    assertTrue(line(idle, "#cancel-statement").contains("disabled"), idle);
    assertFalse(line(idle, "#end-session").contains("disabled"), idle);
  }

  @Test
  void waitingUsesTheReportedWaitAndWorksWithColumnFilters() throws Exception {
    c.servers.sessions(
        PG,
        session("101", "ada", "SELECT 1"),
        session(
            "102",
            "ada",
            "active",
            "psql",
            "UPDATE inventory SET quantity = 0",
            14,
            "Lock: transactionid"),
        session("103", "bob", "active", "psql", "SELECT 2", 5, "IO: DataFileRead"));
    var app = monitor();
    var tree = c.view(app, pick(1) + filter("ada") + "press #group-waiting\nframe\n" + pick(0));
    assertTrue(tree.contains("1 of 4 sessions") && tree.contains("Session 102"), tree);
    assertTrue(tree.contains("Lock: transactionid"), tree);
    assertFalse(tree.contains("DataFileRead"), tree);
    var hidden = c.view(app, "press #group-active\nframe\nframe\n");
    assertFalse(hidden.contains("Session 102"), hidden);
    assertTrue(line(hidden, "#cancel-statement").contains("disabled"), hidden);
    assertTrue(line(hidden, "#end-session").contains("disabled"), hidden);
  }

  @Test
  void emptyAndProviderSpecificStatesStayInspectable() throws Exception {
    c.servers.sessions(
        PG,
        session("101", "ada", "Sleep", "localhost", "", 2, ""),
        session("102", "bob", "idle in transaction", "psql", "SELECT 1", 5, ""),
        session("103", "", "", "", "", 3, ""));
    var app = monitor();
    var empty = c.view(app, "press #group-waiting\nframe\n");
    assertTrue(empty.contains("No matching sessions"), empty);
    var idle = c.view(app, "press #group-idle\nframe\n" + pick(1));
    assertTrue(idle.contains("2 of 4 sessions") && idle.contains("Session 102"), idle);
    assertTrue(idle.contains("Sleep") && idle.contains("idle in transaction"), idle);
    var other = c.view(app, "press #group-other\nframe\n" + pick(0));
    assertTrue(other.contains("1 of 4 sessions") && other.contains("Session 103"), other);
  }

  @Test
  void aSmallTabCopiesTheWholeStatementAndKeepsTheSelectionOnResize() throws Exception {
    var sql = "SELECT 1\n" + "UNION ALL SELECT 2\n".repeat(80);
    c.servers.sessions(PG, session("101", "ada", sql));
    var app = monitor();
    var tree =
        c.view(app, pick(1) + "size 880 620\nframe\n" + SHOWN + "press #copy-statement\nframe\n");
    assertEquals(sql, app.clipboard().read());
    assertTrue(tree.contains("Session 101"), tree);
    var wide = c.view(app, "size 1280 800\nframe\nframe\n");
    assertTrue(wide.contains("Session 101"), wide);
    assertFalse(line(wide, "#cancel-statement").contains("disabled"), wide);
  }

  @Test
  void theConnectionsPasswordInAStatementNeverReachesTheTree() throws Exception {
    var app = monitor();
    var tree = c.view(app, pick(3) + SHOWN + "press #copy-statement\nframe\n");
    assertFalse(tree.contains(PASSWORD), tree);
    assertTrue(tree.contains("the key is •••"), tree);
    assertEquals("SELECT 'the key is •••'", app.clipboard().read());
  }

  /** A new server monitor starts at the interval configured in settings. */
  @Test
  void aNewMonitorStartsAtTheConfiguredInterval() throws Exception {
    var app = c.app(SHOP);
    c.ready(app, SHOP);
    c.run(app, START + open("shop-prod") + SETTLE);
    app.post(() -> app.state().choose(Settings.DEFAULT.withMonitorInterval(10)));
    var tenTree = c.view(
        app, "await\nframe\n" + menu("shop-prod", "Server tools", "Server monitor") + SETTLE);
    assertTrue(tenTree.contains("\"Every 10 s\""), tenTree);
    long first = reads();
    c.run(app, after(5));
    assertEquals(first, reads(), "does not read at the 5 s default");
    c.run(app, after(5));
    assertEquals(first + 1, reads(), "reads at 10 s");
  }
}
