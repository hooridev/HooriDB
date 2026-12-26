package dev.hoori.db.app;

import static dev.hoori.db.app.CatalogRig.INVENTORY;
import static dev.hoori.db.app.CatalogRig.PG;
import static dev.hoori.db.app.CatalogRig.SETTLE;
import static dev.hoori.db.app.CatalogRig.SHOP;
import static dev.hoori.db.app.CatalogRig.START;
import static dev.hoori.db.app.CatalogRig.menu;
import static dev.hoori.db.app.CatalogRig.open;
import static dev.hoori.db.app.FakeSecrets.PASSWORD;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rethinkj.ui.App;
import com.rethinkj.ui.kit.Menu;
import dev.hoori.db.core.connection.ConnectionProfile;
import dev.hoori.db.core.connection.Workspace;
import dev.hoori.db.core.execution.Failure;
import dev.hoori.db.core.execution.FileRun;
import dev.hoori.db.core.execution.Result;
import dev.hoori.db.core.log.Purpose;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Run SQL file: a file chosen, run on a session of its own, with its failures listed. */
class FileRunDialogTest {

  static final String OPENS = "frame\nadvance 1\nframe\n";

  @TempDir
  Path dir;

  @AutoClose
  private CatalogRig c;

  @BeforeEach
  void setUp() throws Exception {
    c = new CatalogRig(dir);
    c.servers.statement("INSERT INTO t VALUES (1)", List.of(new Result.Count(1)));
  }

  private Path file(String name, String text) throws Exception {
    var file = dir.resolve(name);
    Files.writeString(file, text);
    return file;
  }

  /** The app with shop-prod connected and Run SQL file open from its menu, the file chosen. */
  private App<State> chosen(Path file) throws Exception {
    return chosen(SHOP, file);
  }

  /** The app with the connection connected and Run SQL file open from its menu, the file chosen. */
  private App<State> chosen(ConnectionProfile profile, Path file) throws Exception {
    var app = c.app(profile);
    c.ready(app, profile);
    var name = profile.name();
    c.run(app, START + open(name) + SETTLE + menu(name, "Server tools", CatalogTree.FILE_RUN));
    choose(app, file);
    return app;
  }

  private void choose(App<State> app, Path file) throws Exception {
    c.run(
        app,
        "dialog \"" + file.toString().replace("\\", "\\\\") + "\"\n"
            + "press role=button label=\"Choose…\"\nframe\nawait\nframe\n");
  }

  @Test
  void h2WarnsAboutDdlAndIdentifiesTheImplicitCommitAfterAnError() throws Exception {
    var app = c.connectedH2("file_run");
    c.run(app, menu("local", CatalogTree.FILE_RUN));
    choose(app, file("run.sql", "CREATE TABLE t(id INT);\nINSERT INTO t VALUES (1);\nSELEC 1;"));
    var transaction = c.view(app, "press label=\"In one transaction\"\n" + OPENS);
    assertTrue(transaction.contains("H2 commits most DDL"), transaction);
    assertFalse(transaction.contains("LOCK TABLES"), transaction);
    var rolled = c.view(app, "press role=button label=\"Run\"\n" + SETTLE);
    assertTrue(rolled.contains("The statement on line 1 may have committed changes"), rolled);
  }

  @Test
  void aFileRunsOnASessionOfItsOwnAndListsWhatFailed() throws Exception {
    var file = file(
        "dump.sql",
        "INSERT INTO t VALUES (1);\n\nSELEC 2;\nCOPY t FROM stdin;\n1\tx\n\\.\n" + "SELECT '"
            + PASSWORD + "';\n");
    var app = chosen(file);
    c.run(app, "snap chosen\n");
    var chosen = c.tree("chosen");
    assertTrue(chosen.contains("role=dialog label=\"" + FileRunDialog.TITLE + "\""), chosen);
    assertTrue(chosen.contains("dump.sql"), chosen);
    c.run(
        app,
        "press label=\"Go on\"\n" + OPENS + "press role=button label=\"Run\"\n" + SETTLE
            + "snap ran\n");
    var ran = c.tree("ran");
    assertTrue(ran.contains("Completed with 2 errors"), ran);
    assertTrue(ran.contains("4 statements"), ran);
    assertTrue(TreeText.line(ran, "#failed-sql").contains("SELEC 2"), ran);
    assertTrue(ran.contains("Line 3"), ran);
    // Its own session: the second link that was opened, not the tree's.
    assertTrue(
        c.servers.linked.contains("2 run " + PG + " INSERT INTO t VALUES (1)"),
        c.servers.linked.toString());
    assertTrue(
        c.servers.calls.contains("copy " + PG + " COPY t FROM stdin 1\tx\n"),
        c.servers.calls.toString());
    // The password is masked in what failed.
    c.run(app, "press #failure-1\nframe\npress #copy-errors\nframe\nsnap second\n");
    assertTrue(TreeText.line(c.tree("second"), "#failed-sql").contains("SELECT"));
    assertTrue(app.clipboard().read().contains("SELEC 2"));
    assertTrue(app.clipboard().read().contains("SELECT"));
    assertFalse(app.clipboard().read().contains(PASSWORD));
    c.noPassword();
    // Nothing of it went into the history.
    assertTrue(
        app.state().keeping.history.isEmpty(), app.state().keeping.history.toString());
    c.run(app, "press role=button label=\"Close\"\n" + OPENS + "snap closed\n");
    assertFalse(c.tree("closed").contains("role=dialog"), c.tree("closed"));
  }

  @Test
  void selectingAnErrorShowsAndCopiesItsStatementAndDetail() throws Exception {
    var sql = "UPDATE products\nSET price = -1";
    var message = "constraint failed\nThe price must be positive.";
    c.servers.statement(sql, List.of(Failure.of(Failure.Kind.CONSTRAINT, message)));
    var app = chosen(file("prices.sql", "SELEC 1;\n" + sql + ";"));
    var second = c.view(
        app,
        "press label=\"Go on\"\n" + OPENS + "press #run\n" + SETTLE
            + "press #failure-0\nframe\nkey ArrowDown\nframe\n");
    assertTrue(TreeText.line(second, "#failure-1").contains("selected"), second);
    assertTrue(second.contains("The price must be positive."), second);
    c.run(app, "press #copy-statement\nframe\n");
    assertEquals(sql, app.clipboard().read());
    c.run(app, "press #copy-message\nframe\n");
    assertEquals(message, app.clipboard().read());
    c.run(app, "press #failure-0\nframe\nkey ArrowDown shift\nframe\nkey C control\nframe\n");
    assertTrue(app.clipboard().read().startsWith("1\tSELEC 1\t"));
    assertTrue(app.clipboard().read().contains("\n2\tUPDATE products …\tconstraint failed "));
  }

  @Test
  void anUnreadableFileHasAMessageWithoutAStatementOrLineZero() throws Exception {
    var file = file("removed.sql", "SELECT 1;");
    var app = chosen(file);
    Files.delete(file);
    var result = c.view(app, "press #run\n" + SETTLE);
    assertTrue(result.contains("The file cannot be read"), result);
    assertFalse(result.contains("Line 0"), result);
    assertFalse(result.contains("#copy-statement"), result);
    c.run(app, "press #copy-message\nframe\n");
    assertTrue(app.clipboard().read().contains("The file cannot be read"));
  }

  @Test
  void theLogKeepsTheStartOfALongStatement() throws Exception {
    // A dump's extended INSERT, which may run to megabytes, ending in a pair of surrogates cut
    // where the log cuts it.
    var head = "INSERT INTO t VALUES " + "(1),".repeat(Recorded.SHOWN);
    var sql =
        head.substring(0, Recorded.SHOWN - 1) + Character.toString(0x1F600) + "(2)".repeat(100_000);
    c.servers.statement(sql, List.of(new Result.Count(1)));
    var app = chosen(file("long.sql", sql + ";\n"));
    var ranTree = c.view(app, "press role=button label=\"Run\"\n" + SETTLE);
    assertTrue(ranTree.contains("Completed"), ranTree);
    assertFalse(ranTree.contains("#copy-errors"), ranTree);
    var logged = app.state().statements.entries().stream()
        .filter(e -> e.sent().purpose() == Purpose.FILE)
        .toList();
    assertEquals(1, logged.size(), logged.toString());
    var text = logged.getFirst().sent().text();
    assertEquals(
        sql.substring(0, Recorded.SHOWN - 1) + "\n/* … " + sql.length() + " characters in all. */",
        text);
  }

  @Test
  void aFailureStopsTheRunUnlessItGoesOn() throws Exception {
    var app = chosen(file("stop.sql", "SELEC 1;\nINSERT INTO t VALUES (1);\n"));
    var stopped = c.view(app, "press role=button label=\"Run\"\n" + SETTLE);
    assertTrue(stopped.contains("Stopped at line 1"), stopped);
    assertTrue(stopped.contains("1 statement"), stopped);
    assertFalse(stopped.contains("#failures "), stopped);
    assertTrue(TreeText.line(stopped, "#failed-sql").contains("SELEC 1"), stopped);
    // The file may have opened a transaction of its own.
    assertTrue(
        stopped.contains("Any open transaction is rolled back when the session closes.\""),
        stopped);
    assertFalse(c.servers.calls.contains("run " + PG + " INSERT INTO t VALUES (1)"));
  }

  @Test
  void aStopBeyondTheListedFailuresNamesNoLine() throws Exception {
    // The command it stops at comes after the failures the report lists.
    var app = chosen(file("many.sql", "SELEC 1;\n".repeat(FileRun.LISTED) + "\\connect x\n"));
    var stopped = c.view(
        app, "press label=\"Go on\"\n" + OPENS + "press role=button label=\"Run\"\n" + SETTLE);
    assertTrue(stopped.contains("Stopped at an error"), stopped);
    assertTrue(stopped.contains("1001 statements"), stopped);
    assertTrue(stopped.contains("Showing the first 1000 of 1001"), stopped);
    assertFalse(stopped.contains("Stopped at line"), stopped);
    var end = c.view(app, "press #failure-0\nframe\nkey End\nframe\n" + SETTLE);
    assertTrue(TreeText.line(end, "#failure-999 ").contains("selected"), end);
    assertFalse(end.contains("#failure-0 "), end);
    assertTrue(end.contains("Line 1000"), end);
    var narrow = c.view(app, "size 640 640\nframe\n" + SETTLE);
    assertTrue(TreeText.line(narrow, "#failure-999 ").contains("selected"), narrow);
    assertTrue(TreeText.line(narrow, "#failed-sql").contains("SELEC 1"), narrow);
  }

  @Test
  void theFileMenuWaitsForAQuestionOfTheMainWindow() throws Exception {
    var app = c.app(SHOP);
    c.ready(app, SHOP);
    c.run(app, START + open("shop-prod") + SETTLE + menu("shop-prod", "New console") + SETTLE);
    assertTrue(runFile(app).isEnabled());
    // Asked in the main window, which another window's File menu does not see.
    var askedTree = c.view(app, ConsoleRig.type(ConsoleConfirmationTest.WIPE) + ConsoleRig.RUN);
    assertTrue(askedTree.contains(ConsoleConfirmationTest.EVERY), askedTree);
    assertFalse(runFile(app).isEnabled());
  }

  // File, Run SQL file… as another window has it, with no dialog of its own open.
  private static Menu.Item runFile(App<State> app) {
    var file = Frame.menus(app.state(), app.state().tabs.main().active(), false).getFirst();
    return file.submenu().stream()
        .filter(item -> "Run SQL file…".equals(item.label()))
        .findFirst()
        .orElseThrow();
  }

  @Test
  void oneTransactionRollsBackAFailure() throws Exception {
    var app = chosen(file("tx.sql", "INSERT INTO t VALUES (1);\nSELEC 1;\n"));
    var transactionTree = c.view(app, "press label=\"In one transaction\"\n" + OPENS);
    // In a transaction an error always stops the run.
    assertTrue(transactionTree.contains("In one transaction an error stops the run"));
    var rolled = c.view(app, "press role=button label=\"Run\"\n" + SETTLE);
    assertTrue(rolled.contains("The transaction was rolled back."), rolled);
    assertTrue(c.servers.calls.contains("run " + PG + " ROLLBACK"), c.servers.calls.toString());
    assertTrue(c.servers.calls.contains("autocommit " + PG + " off"), c.servers.calls.toString());
  }

  @Test
  void aRollbackIdentifiesTheLastPossibleImplicitCommit() throws Exception {
    for (var sql : List.of("LOCK TABLES t WRITE", "UNLOCK TABLES")) {
      c.servers.statement(sql, List.of(new Result.Count(0)));
    }
    // Named apart from its database inventory, which the tree shows below it.
    var app = chosen(
        INVENTORY.withName("stock"),
        file(
            "dump.sql",
            "LOCK TABLES t WRITE;\nINSERT INTO t VALUES (1);\nUNLOCK TABLES;\nSELEC 1;\n"));
    var transaction = c.view(app, "press label=\"In one transaction\"\n" + OPENS);
    assertTrue(transaction.contains("LOCK TABLES, UNLOCK TABLES and GRANT"), transaction);
    var rolled = c.view(app, "press role=button label=\"Run\"\n" + SETTLE);
    assertTrue(rolled.contains("The statement on line 3 may have committed changes"), rolled);
  }

  @Test
  void aCallInOneTransactionStopsTheRunUnsentAndNothingIsKept() throws Exception {
    var app = chosen(
        INVENTORY.withName("stock"),
        file("called.sql", "INSERT INTO t VALUES (1);\nCALL commits();\nSELEC 1;\n"));
    c.run(app, "press label=\"In one transaction\"\n" + OPENS + "snap transaction\n");
    var rolled = c.view(app, "press role=button label=\"Run\"\n" + SETTLE);
    // The procedure, which could have committed the insert, was never called, so the rollback
    // undid all that ran.
    assertTrue(rolled.contains("The transaction was rolled back."), rolled);
    assertTrue(
        rolled.contains("A procedure, prepared statement or script can commit changes"), rolled);
    assertTrue(rolled.contains("Line 2"), rolled);
    assertFalse(
        c.servers.calls.stream().anyMatch(call -> call.endsWith("CALL commits()")),
        c.servers.calls.toString());
  }

  @Test
  void aRunCanBeHiddenAndCancelled() throws Exception {
    var held = c.servers.hold("run " + PG + " SELECT pg_sleep(60)");
    var app = chosen(file("sleep.sql", "SELECT pg_sleep(60);\nINSERT INTO t VALUES (1);\n"));
    var running = c.view(app, "press role=button label=\"Run\"\n" + OPENS);
    assertTrue(running.contains("role=progressbar"), running);
    assertTrue(running.contains("Runs on shop-prod, shop."), running);
    var hidden = c.view(app, "press role=button label=\"Hide\"\n" + OPENS);
    assertFalse(hidden.contains("role=dialog"), hidden);
    assertTrue(hidden.contains("Running sleep.sql…"), hidden);
    var cancelled = c.view(
        app,
        "press #file-run\n" + OPENS + "press role=button label=\"Cancel run\"\nframe\n" + SETTLE);
    assertTrue(cancelled.contains("Cancelled after 1 statement."), cancelled);
    assertTrue(
        c.servers.interrupted.toString().contains("SELECT pg_sleep(60)"),
        c.servers.interrupted.toString());
    assertFalse(c.servers.calls.contains("run " + PG + " INSERT INTO t VALUES (1)"));
    held.countDown();
  }

  @Test
  void disconnectingCancelsTheRun() throws Exception {
    var held = c.servers.hold("run " + PG + " SELECT pg_sleep(60)");
    var app = chosen(file("sleep.sql", "SELECT '" + PASSWORD + "';\nSELECT pg_sleep(60);\n"));
    c.run(
        app,
        "press label=\"Go on\"\n" + OPENS + "press role=button label=\"Run\"\n" + OPENS
            + "press role=button label=\"Hide\"\n" + OPENS);
    // The statement before has failed once the run holds at the next.
    CatalogRig.eventually(() -> c.servers.calls.contains("run " + PG + " SELECT pg_sleep(60)"));
    c.run(app, menu("shop-prod", "Disconnect") + SETTLE + "snap disconnected\n");
    // Ended hidden, it says so in a desktop notification, whose click shows the dialog.
    assertTrue(Files.readString(dir.resolve("out").resolve("disconnected.notifications.txt"))
        .contains("\"sleep.sql: Cancelled\""));
    assertFalse(c.tree("disconnected").contains("role=dialog"), c.tree("disconnected"));
    c.run(
        app,
        "notification click \"sleep.sql: Cancelled\"\nawait\nframe\n" + OPENS
            + "snap disconnected\n");
    var disconnected = c.tree("disconnected");
    assertTrue(disconnected.contains("Cancelled as its connection ended"), disconnected);
    // What failed is masked, though the session closed before the run said so.
    assertTrue(disconnected.contains("label=\"Failed statements\""), disconnected);
    c.noPassword();
    held.countDown();
  }

  /** A run in one transaction, hidden as it holds at its statement, on the second link. */
  private App<State> runningInOne() throws Exception {
    var app = chosen(file("sleep.sql", "SELECT pg_sleep(60);\n"));
    c.run(
        app,
        "press label=\"In one transaction\"\n" + OPENS + "press role=button label=\"Run\"\n" + OPENS
            + "press role=button label=\"Hide\"\n" + OPENS);
    CatalogRig.eventually(() -> c.servers.calls.contains("run " + PG + " SELECT pg_sleep(60)"));
    return app;
  }

  @Test
  void exitAsksBeforeItCancelsARunInOneTransaction() throws Exception {
    var held = c.servers.hold("run " + PG + " SELECT pg_sleep(60)");
    var app = runningInOne();
    c.run(app, "snap running\n");
    // The status line counts it as it counts a console's transaction.
    assertTrue(
        c.tree("running").contains("A file that runs in one transaction holds uncommitted work"),
        c.tree("running"));
    c.run(app, ConsoleTransactions.EXIT + OPENS + "snap asked\n");
    var asked = c.tree("asked");
    assertTrue(
        asked.contains("sleep.sql runs in one transaction on shop-prod, shop. Cancel it, which"
            + " rolls back what it ran, and HooriDB closes?"),
        asked);
    c.run(app, "press role=button label=\"Keep running\"\n" + OPENS + "snap kept\n");
    var kept = c.tree("kept");
    assertFalse(kept.contains("Cancel the run?"), kept);
    assertTrue(kept.contains("role=progressbar"), kept); // the dialog shows, as it asked there
    assertFalse(app.windows().all().isEmpty());
    assertFalse(c.servers.interrupted.toString().contains("pg_sleep"));
    c.run(
        app,
        "press role=button label=\"Hide\"\n" + OPENS + ConsoleTransactions.EXIT + OPENS
            + "press role=button label=\"Cancel the run\"\nframe\n" + SETTLE);
    assertTrue(app.windows().all().isEmpty(), "HooriDB closed");
    assertTrue(
        c.servers.interrupted.toString().contains("SELECT pg_sleep(60)"),
        c.servers.interrupted.toString());
    assertTrue(c.servers.calls.contains("run " + PG + " ROLLBACK"), c.servers.calls.toString());
    held.countDown();
  }

  @Test
  void disconnectingAsksBeforeItCancelsARunInOneTransaction() throws Exception {
    var held = c.servers.hold("run " + PG + " SELECT pg_sleep(60)");
    var app = runningInOne();
    var askedTree = c.view(app, menu("shop-prod", "Disconnect") + OPENS);
    assertTrue(askedTree.contains("and shop-prod disconnects?"), askedTree);
    // The press takes effect in the next frame, before the run can end.
    var cancelled = c.view(app, "press role=button label=\"Cancel the run\"\nframe\n" + SETTLE);
    assertTrue(cancelled.contains("Cancelled as its connection ended"), cancelled);
    assertTrue(cancelled.contains("The transaction was rolled back"), cancelled);
    assertFalse(app.state().catalog.connected(SHOP.id()));
    held.countDown();
  }

  @Test
  void aSessionThatFailsToCloseIsANoticeAndExitStays() throws Exception {
    // The run's own session is the second link.
    c.servers.failsAtClose(2, FakeServers.serverError(Failure.Kind.OTHER, "the socket broke"));
    var held = c.servers.hold("run " + PG + " SELECT pg_sleep(60)");
    var app = chosen(file("sleep.sql", "SELECT pg_sleep(60);\n"));
    c.run(
        app,
        "press role=button label=\"Run\"\n" + OPENS + "press role=button label=\"Hide\"\n" + OPENS);
    CatalogRig.eventually(() -> c.servers.calls.contains("run " + PG + " SELECT pg_sleep(60)"));
    c.run(app, ConsoleTransactions.EXIT + SETTLE + ConsoleNoticeTest.NOTICES + "snap stayed\n");
    var stayed = c.tree("stayed");
    assertFalse(app.windows().all().isEmpty(), "stayed open");
    assertTrue(
        ConsoleRig.near(stayed, "#notice-1")
            .contains("Closing the file's session failed: the socket broke"),
        stayed);
    assertTrue(stayed.contains("HooriDB stayed open"), stayed);
    held.countDown();
  }

  @Test
  void anEndInDoubtIsANotice() throws Exception {
    c.servers.statement(
        "ROLLBACK",
        List.of(FakeServers.serverError(Failure.Kind.CONNECTION_LOST, "the server went away")));
    var app = chosen(file("tx.sql", "INSERT INTO t VALUES (1);\nSELEC 1;\n"));
    var doubt = c.view(
        app,
        "press label=\"In one transaction\"\n" + OPENS + "press role=button label=\"Run\"\n"
            + SETTLE);
    assertTrue(doubt.contains("The transaction's end failed."), doubt);
    // The notices are in a panel of the main window, behind the dialog.
    var notices =
        c.view(app, "press role=button label=\"Close\"\n" + OPENS + ConsoleNoticeTest.NOTICES);
    assertTrue(
        ConsoleRig.near(notices, "#notice-1")
            .contains("The end of the file's transaction failed: the server went away"),
        notices);
  }

  @Test
  void cancelGivesUpARunWhoseSessionStillConnects() throws Exception {
    var app = chosen(file("one.sql", "INSERT INTO t VALUES (1);\n"));
    // The tree's link is open, the run's waits.
    var opening = c.servers.hold("open " + PG + "/shop");
    var given = c.view(
        app,
        "press role=button label=\"Run\"\n" + OPENS + "press role=button label=\"Cancel run\"\n"
            + "frame\n" + SETTLE);
    assertTrue(given.contains("The run was given up before it began."), given);
    opening.countDown();
    c.run(app, SETTLE);
    assertFalse(c.servers.calls.contains("run " + PG + " INSERT INTO t VALUES (1)"));
  }

  @Test
  void theConnectionsAreChosenAsAQuerysTarget() throws Exception {
    var stock = INVENTORY.withName("stock");
    var group = FoldersTest.folder("Test", false, stock);
    var app = c.app(new Workspace(List.of(group, SHOP)));
    c.ready(app, SHOP, stock);
    c.run(
        app,
        START
            + open("shop-prod")
            + SETTLE
            + menu("shop-prod", "Server tools", CatalogTree.FILE_RUN));
    var connections = c.view(app, "press #connection\n" + OPENS);
    // Every connection of SQL, the chosen one first, and one not connected marked so.
    assertEquals(List.of("shop-prod", "stock"), PaletteTest.options(connections), connections);
    assertTrue(connections.contains("Test · Not connected"), connections);

    c.run(app, "key Escape\n" + OPENS);
    app.post(() -> {
      app.state().renameFolder(group.id(), "Staging");
      app.state().discard(SHOP);
    });
    var deleted = c.view(app, SETTLE);
    assertTrue(deleted.contains("A deleted connection"), deleted);
    var reopened = c.view(app, "press #connection\n" + OPENS);
    assertEquals(List.of("A deleted connection", "stock"), PaletteTest.options(reopened), reopened);
    assertTrue(reopened.contains("Staging · Not connected"), reopened);
    c.run(app, "press role=option label=\"stock\"\n" + OPENS);
    assertEquals(stock.id(), app.state().dialogs.fileRun.id);
  }

  @Test
  void aDatabasesMenuRunsOnThatDatabase() throws Exception {
    var app = c.app(SHOP);
    c.ready(app, SHOP);
    var tree = c.view(app, START + open("shop-prod") + SETTLE + menu("shop", CatalogTree.FILE_RUN));
    assertTrue(tree.contains("role=dialog label=\"" + FileRunDialog.TITLE + "\""), tree);
    assertEquals("shop", app.state().dialogs.fileRun.database);
    // Run waits for a file.
    assertTrue(TreeText.line(tree, "label=\"Run\"").contains("disabled"), tree);
  }
}
