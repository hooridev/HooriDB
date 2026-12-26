package dev.hoori.db.app;

import static dev.hoori.db.app.CatalogRig.INVENTORY;
import static dev.hoori.db.app.CatalogRig.MARIA;
import static dev.hoori.db.app.CatalogRig.PG;
import static dev.hoori.db.app.CatalogRig.SETTLE;
import static dev.hoori.db.app.CatalogRig.SHOP;
import static dev.hoori.db.app.CatalogRig.eventually;
import static dev.hoori.db.app.CatalogRig.menu;
import static dev.hoori.db.app.ConsoleRig.RUN;
import static dev.hoori.db.app.ConsoleRig.type;
import static dev.hoori.db.app.ConsoleTransactions.MANUAL;
import static dev.hoori.db.app.ConsoleTransactions.OPENED;
import static dev.hoori.db.app.LayoutTest.widthOf;
import static dev.hoori.db.app.TableRig.cell;
import static dev.hoori.db.app.TreeText.line;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rethinkj.ui.App;
import com.rethinkj.ui.kit.Split;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.data.Cut;
import dev.hoori.db.core.data.Field;
import dev.hoori.db.core.data.Kind;
import dev.hoori.db.core.execution.Result;
import dev.hoori.db.core.query.QueryException;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalLong;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Editing single-table SELECT results in an SQL console, DML Preview, Commit, Revert and guards. */
class ConsoleEditTest {

  private static final String CUSTOMERS_PATH = PG + "/shop.public.customers";
  private static final String NOON = "2026-01-15 12:00:00";
  private static final String WRITE_CUSTOMERS = "write " + CUSTOMERS_PATH;
  private static final String SELECT_CUSTOMERS =
      "SELECT id, name, email FROM customers WHERE id <= 2";

  @TempDir
  Path dir;

  @AutoClose
  private ConsoleRig k;

  private CatalogRig c;
  private FakeServers servers;

  @BeforeEach
  void setUp() throws Exception {
    k = new ConsoleRig(dir);
    c = k.c;
    servers = k.servers;
    servers.values(
        CUSTOMERS_PATH,
        List.of(
            List.of(1L, "Alice", "alice@example.com"),
            List.of(2L, "Bob", "bob@example.com"),
            List.of(3L, "Carol", "carol@example.com")));
    servers.statement(SELECT_CUSTOMERS, this::customersAnswer);
  }

  private FakeServers.Answer customersAnswer() {
    var fields = List.of(
        FakeServers.originField("id", "integer", "shop.public", "customers", "id"),
        FakeServers.originField("name", "text", "shop.public", "customers", "name"),
        FakeServers.originField(
            "email", "character varying(255)", "shop.public", "customers", "email"));
    var rows = servers.rowsOf(CUSTOMERS_PATH).stream()
        .filter(r -> ((Number) r.get(0)).longValue() <= 2)
        .toList();
    return new FakeServers.Answer(List.of(new Result.Rows(fields, 0, rows)), List.of());
  }

  // The toast of the connection that the first run opened lies over the edit bar till it goes.
  static final String TOAST_GONE = "advance 5\nframe\nadvance 1\nframe\n";

  private App<State> openCustomers() throws Exception {
    var app = k.console(SHOP);
    c.run(app, type(SELECT_CUSTOMERS) + RUN + SETTLE + TOAST_GONE);
    return app;
  }

  @Test
  void editPreviewAndCommitUpdatesFakeServerAndShowsHint() throws Exception {
    var projected = "SELECT name, id FROM customers WHERE id <= 2";
    servers.statement(projected, () -> {
      var rows = (Result.Rows) customersAnswer().results().getFirst();
      var fields = List.of(rows.fields().get(1), rows.fields().get(0));
      var values =
          rows.rows().stream().map(row -> List.of(row.get(1), row.get(0))).toList();
      return new FakeServers.Answer(List.of(new Result.Rows(fields, 0, values)), List.of());
    });
    var app = k.console(SHOP);
    c.run(app, type(projected) + RUN + SETTLE + TOAST_GONE);
    // Edit row 0, name: "Alice" -> "Alicia".
    c.run(app, "press #cell-0-0\ntype \"Alicia\"\nkey Enter\nframe\n");
    String edited = app.tree().dump();
    assertTrue(line(edited, "#row-0 role=row").contains("value=\"changed\""), edited);
    assertTrue(line(edited, "#cell-0-0 ").contains("value=\"changed\""), edited);
    assertTrue(line(edited, "#pending-changes").contains("1 change"), edited);
    assertFalse(line(edited, "#commit-changes").contains("disabled"), edited);
    assertTrue(
        line(edited, "#rollback").contains("disabled"),
        "pending changes must not enable Rollback: " + edited);
    assertTrue(
        line(edited, "#uncommitted").contains("1 console may hold uncommitted work"), edited);

    // Commit… opens the DML Preview dialog with the UPDATE statement.
    c.run(app, "press #commit-changes\nframe\n" + OPENED);
    assertTrue(app.tree().dump().contains("Changed from Alice to Alicia"));
    String preview = c.view(app, "press #preview-show-sql\nframe\n");
    assertTrue(preview.contains("role=dialog label=\"DML Preview\""), preview);
    assertTrue(
        preview.contains("UPDATE \\\"public\\\".\\\"customers\\\" SET \\\"name\\\" = 'Alicia'"),
        preview);
    assertTrue(preview.contains("WHERE \\\"id\\\" = 1;"), preview);

    // Cancel in DML Preview sends nothing and keeps the pending change.
    c.run(app, "press #preview-cancel\nframe\n" + OPENED + SETTLE);
    assertEquals(0, servers.writeCount(), servers.calls.toString());
    assertEquals("Alice", servers.rowsOf(CUSTOMERS_PATH).get(0).get(1));
    assertTrue(line(app.tree().dump(), "#pending-changes").contains("1 change"));

    // Open preview again and Commit: writes to FakeServers, keeps new value, shows hint.
    c.run(
        app,
        "press #commit-changes\nframe\n" + OPENED + "press #preview-commit\nframe\n" + OPENED
            + SETTLE);
    assertEquals(1, servers.writeCount(), servers.calls.toString());
    assertTrue(servers.calls.contains(WRITE_CUSTOMERS), servers.calls.toString());
    assertEquals("Alicia", servers.rowsOf(CUSTOMERS_PATH).get(0).get(1));
    String committed = app.tree().dump();
    assertTrue(cell(committed, 0, 0).contains("\"Alicia\""), committed);
    assertFalse(committed.contains("#pending-changes"), committed);
    assertTrue(line(committed, "#edit-status").contains(ResultEdits.COMMITTED_HINT), committed);

    // Re-running the SELECT asks nothing and reads the committed value back.
    c.run(app, "press #sql\n" + RUN + SETTLE);
    var rerun = app.tree().dump();
    assertFalse(rerun.contains("role=dialog"), rerun);
    assertTrue(cell(rerun, 0, 0).contains("\"Alicia\""), rerun);
  }

  @Test
  void chartPausesWhileItsRowsAreBeingEditedAndResumesOnRevert() throws Exception {
    var app = openCustomers();
    c.run(app, """
        press #chart-toggle
        frame
        frame
        snap before
        press #cell-0-1
        type "Alicia"
        key Enter
        frame
        snap pending
        press #revert-all
        frame
        press #revert-all
        frame
        snap reverted
        """);
    assertTrue(c.tree("before").contains("#chart-bars"));
    assertTrue(c.tree("pending").contains("Finish editing"), c.tree("pending"));
    assertFalse(c.tree("pending").contains("#chart-bars"));
    assertTrue(c.tree("reverted").contains("#chart-bars"));
    assertEquals(0, servers.writeCount());
  }

  @Test
  void revertSelectionAndRevertAllSendNothing() throws Exception {
    TableTabEditTest.revertCustomerEdits(c, openCustomers());
    assertEquals(0, servers.writeCount(), servers.calls.toString());
  }

  @Test
  void revertingPartOfAPasteIncludesFailedCellsAndKeepsTheRest() throws Exception {
    var app = openCustomers();
    app.clipboard().write("Alicia\ta@example.com\nRobert\tb@example.com");
    c.run(app, "press #cell-0-1\nkey V control\nframe\n");
    var o = k.tab(app).outputs.getFirst();
    var changes = o.edits.changes;
    changes.error(0, 1, "selected");
    changes.error(0, 2, "kept");
    o.selection.select(0, 1);
    o.selection.toggle(1, 2);
    ResultEdits.revertSelection(app.state(), o);

    assertEquals("Alice", changes.cell(0, 1));
    assertNull(changes.errorText(0, 1));
    assertEquals("a@example.com", changes.cell(0, 2));
    assertEquals("kept", changes.errorText(0, 2));
    assertEquals("Robert", changes.cell(1, 1));
    assertEquals("bob@example.com", changes.cell(1, 2));
    changes.undo();
    assertEquals("Alicia", changes.cell(0, 1));
    assertEquals("b@example.com", changes.cell(1, 2));
    changes.redo();
    assertEquals("Alice", changes.cell(0, 1));
    assertEquals("bob@example.com", changes.cell(1, 2));
  }

  @Test
  void discardQuestionsGuardEveryActionAndSendNothing() throws Exception {
    // 1. Running another statement asks; Cancel keeps changes, Discard runs it.
    var app = openCustomers();
    c.run(app, "press #cell-0-1\ntype \"Alicia\"\nkey Enter\nframe\n");
    var runAsked = c.view(app, "press #sql\nkey Enter control\nframe\n" + OPENED);
    assertTrue(runAsked.contains("role=dialog label=\"Discard 1 change?\""), runAsked);
    c.run(app, "press #answer-cancel\nframe\n" + OPENED);
    assertEquals(1, k.tab(app).pendingChanges(false));
    c.run(
        app,
        "press #sql\nkey Enter control\nframe\n" + OPENED + "press #answer-discard\nframe\n"
            + OPENED + SETTLE);
    assertEquals(0, k.tab(app).pendingChanges(false));
    assertEquals(0, servers.writeCount());

    // 1b. Pinning the result preserves its pending changes when running another statement.
    c.run(app, "press #cell-0-1\ntype \"Alicia\"\nkey Enter\nframe\npress #pin\nframe\n");
    var pinnedRun = c.view(app, "press #sql\n" + RUN + SETTLE);
    assertFalse(pinnedRun.contains("role=dialog"), pinnedRun);
    checkDraftBesidePinnedResult(app);

    // 2. Switching database asks; Cancel stays, Discard switches.
    app = openCustomers();
    c.run(app, "press #cell-0-1\ntype \"Alicia\"\nkey Enter\nframe\n");
    String chooseDb = "press #database\nframe\n" + OPENED
        + "press role=menuitem label=\"analytics\"\nframe\n" + OPENED;
    var dbAsked = c.view(app, chooseDb);
    assertTrue(dbAsked.contains("Discard 1 change?"), dbAsked);
    c.run(app, "press #answer-cancel\nframe\n" + OPENED);
    assertEquals("shop", k.tab(app).database);
    c.run(app, chooseDb + "press #answer-discard\nframe\n" + OPENED + SETTLE);
    assertEquals("analytics", k.tab(app).database);
    assertEquals(0, servers.writeCount());

    // 3. Switching mode (Auto -> Manual) asks; Cancel stays, Discard switches.
    app = openCustomers();
    c.run(app, "press #cell-0-1\ntype \"Alicia\"\nkey Enter\nframe\n");
    var modeAsked = c.view(app, "press role=radio label=\"Manual\"\nframe\n" + OPENED);
    assertTrue(modeAsked.contains("Discard 1 change?"), modeAsked);
    c.run(app, "press #answer-cancel\nframe\n" + OPENED);
    assertEquals(ConsoleTab.Mode.AUTO, k.tab(app).mode);
    c.run(
        app,
        "press role=radio label=\"Manual\"\nframe\n" + OPENED + "press #answer-discard\nframe\n"
            + OPENED + SETTLE);
    assertEquals(ConsoleTab.Mode.MANUAL, k.tab(app).mode);
    assertEquals(0, servers.writeCount());

    // 4. Closing tab asks; Cancel keeps tab, Discard closes it.
    app = openCustomers();
    c.run(app, "press #cell-0-1\ntype \"Alicia\"\nkey Enter\nframe\n");
    var closeAsked = c.view(app, "press #close-0\nframe\n" + OPENED);
    assertTrue(closeAsked.contains("Discard 1 change?"), closeAsked);
    c.run(app, "press #answer-cancel\nframe\n" + OPENED);
    assertEquals(1, app.state().consoles(null).size());
    c.run(
        app,
        "press #close-0\nframe\n" + OPENED + "press #answer-discard\nframe\n" + OPENED + SETTLE);
    assertTrue(app.state().consoles(null).isEmpty());
    assertEquals(0, servers.writeCount());
  }

  private void checkDraftBesidePinnedResult(App<State> app) throws Exception {
    var tab = k.tab(app);
    assertEquals(1, tab.pendingChanges(false));
    assertEquals(0, tab.pendingChanges(true));

    // The second result's draft needs a guard and an edit bar before it has a staged row.
    var draft = c.view(app, "press #cell-0-1\ntype \"Draft\"\nframe\n");
    assertTrue(draft.contains("#edit-bar"), draft);
    assertFalse(draft.contains("#pending-changes"), draft);
    assertTrue(tab.atStake(Guard.Scope.CHANGES));
    assertEquals(1, tab.pendingChanges(true));
    assertEquals(2, tab.pendingChanges(false));
    c.run(app, "key Escape\nframe\n");
    assertFalse(tab.atStake(Guard.Scope.CHANGES));
    assertTrue(tab.atStake(Guard.Scope.BOTH));
    assertEquals(0, tab.pendingChanges(true));
    assertEquals(0, servers.writeCount());
  }

  @Test
  void discardQuestionsGuardConnectionActsAndExit() throws Exception {
    // Disconnect, Edit connection, Delete connection, and Exit each ask.
    var app = openCustomers();
    c.run(app, "press #cell-0-1\ntype \"Alicia\"\nkey Enter\nframe\n");
    c.run(app, menu("shop-prod", "Disconnect") + OPENED + "snap disc-asked\n");
    assertTrue(c.tree("disc-asked").contains("Discard 1 change?"), c.tree("disc-asked"));
    c.run(app, "press #answer-cancel\nframe\n" + OPENED);
    assertTrue(app.state().catalog.connected(SHOP.id()));

    c.run(
        app,
        menu("shop-prod", "Profile", "Edit…") + "press role=button label=\"Disconnect\"\nframe\n"
            + OPENED + "snap edit-asked\n");
    assertTrue(c.tree("edit-asked").contains("Discard 1 change?"), c.tree("edit-asked"));
    c.run(app, "press #answer-cancel\nframe\n" + OPENED);
    assertEquals(null, app.state().dialogs.dialog);

    c.run(
        app,
        menu("shop-prod", "Delete…") + "press role=button label=\"Disconnect\"\nframe\n" + OPENED
            + "snap del-asked\n");
    assertTrue(c.tree("del-asked").contains("Discard 1 change?"), c.tree("del-asked"));
    c.run(app, "press #answer-cancel\nframe\n" + OPENED);
    assertEquals(null, app.state().dialogs.deleting);

    String exit =
        "press #main-menu\nframe\nadvance 1\nframe\npress role=menuitem label=\"File\"\nframe\nadvance 1\nframe\n"
            + "press role=menuitem label=\"Exit\"\nframe\n" + OPENED;
    c.run(app, exit + "snap exit-asked\n");
    assertTrue(c.tree("exit-asked").contains("Discard 1 change?"), c.tree("exit-asked"));
    c.run(app, "press #answer-cancel\nframe\n" + OPENED + SETTLE);
    assertFalse(app.windows().all().isEmpty());
    c.run(app, exit + "press #answer-discard\nframe\n" + OPENED + SETTLE);
    assertTrue(app.windows().all().isEmpty());
    assertEquals(0, servers.writeCount());
  }

  @Test
  void manualModeAsksTransactionQuestionBeforeDmlPreviewAndKeepsChanges() throws Exception {
    var app = k.console(SHOP);
    c.run(app, MANUAL + type(SELECT_CUSTOMERS) + RUN + SETTLE + TOAST_GONE);
    c.run(app, "press #cell-0-1\ntype \"Alicia\"\nkey Enter\nframe\n");

    // Commit… first asks the transaction question, without discarding edits.
    String txAsked = c.view(app, "press #commit-changes\nframe\n" + OPENED);
    assertTrue(txAsked.contains("role=dialog label=\"Commit the transaction?\""), txAsked);
    assertTrue(txAsked.contains("before the changes are committed."), txAsked);

    // Committing the console transaction proceeds directly to the DML Preview with edits intact.
    String preview = c.view(app, "press #answer-commit\nframe\n" + OPENED + SETTLE + OPENED);
    assertTrue(servers.calls.contains("run " + PG + " COMMIT"), servers.calls.toString());
    assertTrue(preview.contains("role=dialog label=\"DML Preview\""), preview);
    assertTrue(preview.contains("Alicia"), preview);

    // Confirming Commit in DML Preview writes the change.
    c.run(app, "press #preview-commit\nframe\n" + OPENED + SETTLE);
    assertEquals("Alicia", servers.rowsOf(CUSTOMERS_PATH).get(0).get(1));
  }

  @Test
  void missedRefusedFailureAndUnknownOutcomesKeepChangesAndNeverRetry() throws Exception {
    var app = openCustomers();
    c.run(app, "press #cell-0-1\ntype \"Alicia\"\nkey Enter\nframe\n");

    // 1. Missed: another session changed the row before Commit.
    servers.values(
        CUSTOMERS_PATH,
        List.of(
            List.of(1L, "ChangedElsewhere", "alice@example.com"),
            List.of(2L, "Bob", "bob@example.com"),
            List.of(3L, "Carol", "carol@example.com")));
    String missed = c.view(
        app,
        "press #commit-changes\nframe\n" + OPENED + "press #preview-commit\nframe\n" + OPENED
            + SETTLE);
    assertTrue(line(missed, "#row-0 role=row").contains("value=\"error\""), missed);
    assertTrue(line(missed, "#cell-0-1 ").contains("invalid"), missed);
    assertTrue(line(missed, "#write-problem").contains("Changes not committed"), missed);
    assertTrue(line(missed, "#pending-changes").contains("1 change"), missed);
    assertEquals("ChangedElsewhere", servers.rowsOf(CUSTOMERS_PATH).get(0).get(1));

    // Restore server value for the remaining outcome checks.
    servers.values(
        CUSTOMERS_PATH,
        List.of(
            List.of(1L, "Alice", "alice@example.com"),
            List.of(2L, "Bob", "bob@example.com"),
            List.of(3L, "Carol", "carol@example.com")));

    // 2. Refused.
    servers.refuse(WRITE_CUSTOMERS);
    var refusedTree = c.view(
        app,
        "press #commit-changes\nframe\n" + OPENED + "press #preview-commit\nframe\n" + OPENED
            + SETTLE);
    assertTrue(line(refusedTree, "#write-problem").contains("Changes refused"), refusedTree);
    assertTrue(line(refusedTree, "#pending-changes").contains("1 change"));
    servers.allow(WRITE_CUSTOMERS);

    // 3. Server failure (e.g. constraint error).
    servers.fail(
        WRITE_CUSTOMERS,
        QueryException.of(QueryException.Failure.OTHER, "violates check constraint"));
    String failed = c.view(
        app,
        "press #commit-changes\nframe\n" + OPENED + "press #preview-commit\nframe\n" + OPENED
            + SETTLE);
    assertTrue(line(failed, "#write-problem").contains("Commit failed"), failed);
    assertTrue(failed.contains("violates check constraint"), failed);
    assertTrue(line(failed, "#pending-changes").contains("1 change"));

    // 4. CONNECTION_LOST / ABORTED: says outcome is not known, keeps changes, never retries.
    long beforeLost = servers.writeCount();
    servers.fail(WRITE_CUSTOMERS, QueryException.of(QueryException.Failure.CONNECTION_LOST, "eof"));
    String lost = c.view(
        app,
        "press #commit-changes\nframe\n" + OPENED + "press #preview-commit\nframe\n" + OPENED
            + SETTLE);
    assertTrue(line(lost, "#write-problem").contains(ConsoleTab.UNSURE), lost);
    assertTrue(line(lost, "#pending-changes").contains("1 change"), lost);
    assertEquals(beforeLost + 1, servers.writeCount(), "must not retry automatically");
  }

  @Test
  void cancelInFlightWriteMarksOutcomeUnknownAndKeepsChanges() throws Exception {
    var app = openCustomers();
    c.run(app, "press #cell-0-1\ntype \"Alicia\"\nkey Enter\nframe\n");
    var gate = servers.hold(WRITE_CUSTOMERS);
    c.run(
        app,
        "press #commit-changes\nframe\n" + OPENED + "press #preview-commit\nframe\n" + OPENED
            + "frame\n");
    eventually(() -> servers.calls.contains(WRITE_CUSTOMERS));
    var writingTree = c.view(app, "frame\n");
    assertTrue(writingTree.contains("#cancel-write"), writingTree);
    var cancelledTree = c.view(app, "press #cancel-write\nframe\n" + OPENED);
    eventually(() -> servers.interrupted.contains(WRITE_CUSTOMERS));
    String cancelled = cancelledTree;
    assertTrue(line(cancelled, "#write-problem").contains(ConsoleTab.UNSURE), cancelled);
    assertTrue(line(cancelled, "#pending-changes").contains("1 change"), cancelled);
    gate.countDown();
    c.run(app, SETTLE);
  }

  @Test
  void cancellingTheCommitInTheQuestionKeepsChangesAndAsksAboutThem() throws Exception {
    var app = openCustomers();
    c.run(app, "press #cell-0-1\ntype \"Alicia\"\nkey Enter\nframe\n");
    var gate = servers.hold(WRITE_CUSTOMERS);
    c.run(
        app,
        "press #commit-changes\nframe\n" + OPENED + "press #preview-commit\nframe\n" + OPENED
            + "frame\n");
    eventually(() -> servers.calls.contains(WRITE_CUSTOMERS));
    var waitingTree = c.view(app, menu("shop-prod", "Disconnect") + OPENED);
    assertTrue(waitingTree.contains("#answer-cancel-commit"), waitingTree);
    var askedTree = c.view(app, "press #answer-cancel-commit\nframe\n" + OPENED);
    eventually(() -> servers.interrupted.contains(WRITE_CUSTOMERS));
    assertTrue(askedTree.contains("Discard 1 change?"), askedTree);
    assertEquals(1, k.tab(app).pendingChanges(false));
    assertTrue(app.state().catalog.connected(SHOP.id()));
    gate.countDown();
    c.run(app, "press #answer-cancel\nframe\n" + OPENED + SETTLE);
  }

  @Test
  void aResultOfAConnectionOpenedAgainIsReadOnly() throws Exception {
    var app = openCustomers();
    c.run(app, menu("shop-prod", "Disconnect") + OPENED + SETTLE);
    var againTree = c.view(app, CatalogRig.open("shop-prod") + SETTLE);
    assertTrue(app.state().catalog.connected(SHOP.id()));
    String again = againTree;
    assertTrue(line(again, "#edit-status").contains(ResultEdits.CONNECTION_CHANGED), again);
    assertFalse(again.contains("#commit-changes"), again);
    c.run(app, "press #cell-0-1\ntype \"Alicia\"\nkey Enter\nframe\n");
    assertEquals(0, k.tab(app).pendingChanges(false));
    assertEquals(0, servers.writeCount());
  }

  @Test
  void oneLongCellOfAnEditableResultCopiesWhole() throws Exception {
    var name = "n".repeat(3000);
    servers.values(
        CUSTOMERS_PATH,
        List.of(List.of(1L, name, "alice@example.com"), List.of(2L, "Bob", "bob@example.com")));
    var app = openCustomers();
    // A fresh grid takes keys before any cell is chosen.
    c.run(app, "focus #grid\nkey ArrowDown\nframe\npress #cell-0-1\nkey C control\nframe\n");
    assertEquals(name, app.clipboard().read());
  }

  @Test
  void aZonedTimeIsStagedAsOneMoment() {
    var field = new Field("at", "timestamptz", Kind.DATE_TIME_ZONED);
    var column = new dev.hoori.db.core.catalog.Column(null, "at", "timestamptz", true, 0);
    var york = java.time.ZoneId.of("America/New_York");
    // Skipped and repeated local times name no one moment.
    assertFalse(Cells.parse(field, column, "2026-03-08 02:30:00", null, york).valid());
    assertFalse(Cells.parse(field, column, "2026-11-01 01:30:00", null, york).valid());
    // A time without an offset is staged with the one it has now, so another zone keeps it.
    var parsed = Cells.parse(field, column, NOON, null, york);
    var staged = Cells.staged(field, parsed.value(), null, NOON, new Cells.Moments(york, false));
    var again = Cells.parse(field, column, staged, null, java.time.ZoneOffset.UTC);
    assertEquals(parsed.value(), again.value(), staged);
    // With the offset's minutes, which the grid's editor takes back (rethinkj/ui#510).
    assertEquals("2026-01-15 12:00:00-05:00", staged);
    var utc = Cells.staged(
        field, parsed.value(), null, "x", new Cells.Moments(java.time.ZoneOffset.UTC, false));
    assertEquals("2026-01-15 17:00:00+00:00", utc);
    // In database time too, as the server gave no text of it.
    assertEquals(
        staged, Cells.staged(field, parsed.value(), null, NOON, new Cells.Moments(york, true)));
  }

  @Test
  void aMomentEditedToItselfStaysAsTheServerGaveIt() {
    var field = new Field("at", "timestamptz", Kind.DATE_TIME_ZONED);
    var column = new dev.hoori.db.core.catalog.Column(null, "at", "timestamptz", true, 0);
    var york = java.time.ZoneId.of("America/New_York");
    // 12:00 in New York, as a server in +05:30 wrote it.
    var read = java.time.OffsetDateTime.of(
        2026, 1, 15, 22, 30, 0, 0, java.time.ZoneOffset.ofHoursMinutes(5, 30));
    var parsed = Cells.parse(field, column, NOON, read, york);
    assertSame(read, parsed.value());
    var local = new Cells.Moments(york, false);
    assertEquals(Cells.cell(read, local), Cells.staged(field, parsed.value(), read, NOON, local));
    // In database time, as the cell shows it: the server's text.
    var database = new Cells.Moments(york, true);
    assertEquals(
        "2026-01-15 22:30:00+05:30", Cells.staged(field, parsed.value(), read, NOON, database));
    // Another moment is one of its own.
    var other = Cells.parse(field, column, "2026-01-15 12:00:01", read, york);
    assertFalse(read.isEqual((java.time.OffsetDateTime) other.value()));
  }

  @Test
  void selectingWholeRowsFindsTheChangesInThem() throws Exception {
    var app = openCustomers();
    c.run(app, "press #cell-1-1\ntype \"Bobby\"\nkey Enter\nframe\n");
    // The first row whole, which reaches to the last column there is.
    var o = k.tab(app).outputs.getFirst();
    o.selection.selectAll(1);
    assertFalse(ResultEdits.hasSelectedChanges(o));
    var allTree = c.view(app, "press #cell-1-2\nkey A control\nframe\nframe\n");
    assertFalse(line(allTree, "#revert-selection").contains("disabled"), allTree);
  }

  @Test
  void aRowShownTwiceIsNotWrittenFromBothCopies() throws Exception {
    servers.serve(PG, Provider.POSTGRESQL, "16.4", """
        shop
          public
            events
              *started: timestamp with time zone
              name: text
        """);
    var twice = "SELECT started, name FROM events";
    var fields = List.of(
        FakeServers.originField(
            "started", "timestamp with time zone", "shop.public", "events", "started"),
        FakeServers.originField("name", "text", "shop.public", "events", "name"));
    var started = OffsetDateTime.parse("2026-03-01T10:00:00Z");
    var same = started.withOffsetSameInstant(ZoneOffset.ofHours(2));
    servers.statement(
        twice,
        List.of(new Result.Rows(
            fields, 0, List.of(List.of(started, "Alice"), List.of(same, "Alice")))));
    var app = k.console(SHOP);
    c.run(app, type(twice) + RUN + SETTLE + TOAST_GONE);
    c.run(
        app,
        "press #cell-0-1\ntype \"Alicia\"\nkey Enter\nframe\n"
            + "press #cell-1-1\ntype \"Ali\"\nkey Enter\nframe\n"
            + "press #commit-changes\nframe\n" + OPENED);
    String shown = app.tree().dump();
    assertFalse(shown.contains("DML Preview"), shown);
    assertTrue(line(shown, "#write-problem").contains("Row shown twice"), shown);
    assertEquals(0, servers.writeCount());
  }

  @Test
  void readOnlyReasonsShowInStatusLine() throws Exception {
    // 1. Read-only connection.
    var ro = SHOP.withReadOnly(true);
    var app = k.console(ro);
    String roTree = c.view(app, type(SELECT_CUSTOMERS) + RUN + SETTLE);
    assertTrue(line(roTree, "#edit-status").contains(ResultEdits.READ_ONLY_CONNECTION), roTree);
    assertFalse(roTree.contains("#commit-changes"), roTree);

    // 2. Non-single-table SELECT (JOIN).
    String join = "SELECT c.id, o.total FROM customers c JOIN orders o ON c.id = o.customer_id";
    servers.statement(join, List.of(FakeServers.made(1, "id: integer", "total: numeric(12,2)")));
    app = k.console(SHOP);
    var joinTree = c.view(app, type(join) + RUN + SETTLE);
    assertTrue(line(joinTree, "#edit-status").contains(ResultEdits.NOT_SINGLE_TABLE));

    // 3. Session created a temporary table on MariaDB -> read-only until reconnect.
    String createTemp = "CREATE TEMPORARY TABLE items (id int PRIMARY KEY, name varchar(50))";
    String selectItems = "SELECT id, name FROM items";
    servers.statement(createTemp, List.of(new Result.Count(0)));
    servers.statement(
        selectItems,
        List.of(new Result.Rows(
            List.of(
                FakeServers.originField("id", "int(11)", "inventory", "items", "id"),
                FakeServers.originField("name", "varchar(200)", "inventory", "items", "name")),
            0,
            List.of(List.of(1L, "Widget")))));
    app = k.console(INVENTORY);
    var tempTree =
        c.view(app, type(createTemp + ";\n" + selectItems) + "key Enter control shift\n" + SETTLE);
    assertTrue(line(tempTree, "#edit-status").contains(ResultEdits.TEMP_TABLE_SESSION), tempTree);

    // 4. Editable result with expression column, repeated column, and Cut cell.
    String mixed = "SELECT id, upper(name) AS up, name, name AS again, email FROM customers";
    servers.statement(
        mixed,
        List.of(new Result.Rows(
            List.of(
                FakeServers.originField("id", "integer", "shop.public", "customers", "id"),
                new Field("up", "text", Kind.TEXT),
                FakeServers.originField("name", "text", "shop.public", "customers", "name"),
                FakeServers.originField("again", "text", "shop.public", "customers", "name"),
                FakeServers.originField(
                    "email", "character varying(255)", "shop.public", "customers", "email")),
            0,
            List.of(List.of(
                1L, "ALICE", "Alice", "Alice", new Cut("short...", OptionalLong.empty()))))));
    app = k.console(SHOP);
    c.run(app, type(mixed) + RUN + SETTLE);
    var exprTree = c.view(app, "press #cell-0-1\nframe\n");
    assertTrue(line(exprTree, "#edit-status").contains("expression"), exprTree);
    var repeatedTree = c.view(app, "press #cell-0-2\nframe\n");
    assertTrue(line(repeatedTree, "#edit-status").contains("repeated column"), repeatedTree);
    var cutcellTree = c.view(app, "press #cell-0-4\nframe\n");
    assertTrue(line(cutcellTree, "#edit-status").contains("cut short"), cutcellTree);

    // 5. MariaDB timestamp column stays read-only inside an editable result.
    servers.serve(MARIA, Provider.MARIADB, "11.4.2-MariaDB", """
        inventory
          events
            *id: int(11)
            label: varchar(100)
            at: timestamp
        """);
    String selectEvents = "SELECT id, label, at FROM events";
    servers.statement(
        selectEvents,
        List.of(new Result.Rows(
            List.of(
                FakeServers.originField("id", "int(11)", "inventory", "events", "id"),
                FakeServers.originField("label", "varchar(100)", "inventory", "events", "label"),
                FakeServers.originField("at", "timestamp", "inventory", "events", "at")),
            0,
            List.of(List.of(1L, "ok", "2026-01-01 10:00:00")))));
    app = k.console(INVENTORY);
    var tsTree = c.view(app, type(selectEvents) + RUN + SETTLE + "press #cell-0-2\nframe\n");
    assertTrue(line(tsTree, "#edit-status").contains("timestamp"), tsTree);
  }

  @Test
  void pastingKeepsValidCellsAsOneUndoStep() throws Exception {
    var app = openCustomers();
    app.clipboard().write("bad\tAlicia\n+2\tRobert");
    c.run(app, "press #cell-0-0\nkey V control\nframe\n");
    var pasted = app.tree().dump();
    assertTrue(line(pasted, "#pending-changes").contains("2 changes"), pasted);
    assertTrue(cell(pasted, 0, 1).contains("Alicia"), pasted);
    assertTrue(cell(pasted, 1, 1).contains("Robert"), pasted);
    assertTrue(cell(pasted, 0, 0).contains("\"1\""), pasted);
    assertFalse(cell(pasted, 1, 0).contains("changed"), pasted);

    c.run(app, "key Z control\nframe\n");
    assertEquals(0, k.tab(app).pendingChanges(false));
    var redone = c.view(app, "key Y control\nframe\n");
    assertTrue(line(redone, "#pending-changes").contains("2 changes"), redone);
    var asked = c.view(app, "press #sql\n" + RUN + OPENED);
    assertTrue(asked.contains("Discard 2 changes?"), asked);
    assertEquals(0, servers.writeCount());
  }

  @Test
  void aPasteSpanningUnloadedRowsIsRefused() throws Exception {
    var fields = ((Result.Rows) customersAnswer().results().getFirst()).fields();
    var rows = new ArrayList<List<Object>>();
    for (long i = 1; i <= 250; i++) {
      rows.add(List.of(i, "Name " + i, "u" + i + "@example.com"));
    }
    String many = "SELECT id, name, email FROM customers";
    servers.values(CUSTOMERS_PATH, rows);
    servers.statement(many, List.of(new Result.Rows(fields, 0, rows)));
    var app = k.console(SHOP);
    c.run(app, type(many) + RUN + SETTLE);
    // A paste starting at a loaded cell extends into the loading row at 200.
    app.clipboard().write("new\n".repeat(205));
    c.run(app, "press #cell-0-1\nkey V control\nframe\n");
    String refused = app.tree().dump();
    assertTrue(line(refused, "#edit-status").contains(GridInput.UNLOADED_PASTE), refused);
    assertEquals(0, k.tab(app).pendingChanges(false));
  }

  /**
   * In a narrow editable result footer, with nothing to commit and so no edit actions, the status
   * line and the feedback both keep room, the status line showing the feedback on hover too, and
   * Pin stays inside the card.
   */
  @ParameterizedTest
  @ValueSource(ints = {0, 400})
  void aNarrowEditableResultFooterKeepsRoomForTheStatusLine(int sidebar) throws Exception {
    String mixed = "SELECT id, upper(name) AS up, name, email FROM customers";
    servers.statement(
        mixed,
        List.of(new Result.Rows(
            List.of(
                FakeServers.originField("id", "integer", "shop.public", "customers", "id"),
                new Field("up", "text", Kind.TEXT),
                FakeServers.originField("name", "text", "shop.public", "customers", "name"),
                FakeServers.originField(
                    "email", "character varying(255)", "shop.public", "customers", "email")),
            0,
            List.of(List.of(1L, "ALICE", "Alice", "alice@example.com")))));
    var app = k.console(SHOP);
    if (sidebar > 0) {
      app.state().sidebar = Split.Position.first(sidebar);
    }
    String tree = c.view(
        app, "size 841 760\nframe\n" + type(mixed) + RUN + SETTLE + "press #cell-0-1\nframe\n");
    assertTrue(line(tree, "#edit-status").contains("expression"), tree);
    assertFalse(tree.contains("#commit-changes"), tree);
    assertTrue(widthOf(tree, "#result-status ") >= 80, tree);
    assertTrue(widthOf(tree, "#edit-status ") >= 60, tree);
    assertTrue(TableRig.end(tree, "#pin ") <= TableRig.end(tree, "#grid "), tree);
    String tip = c.view(app, "move #result-status\nframe\nadvance 1\nframe\nframe\n");
    assertTrue(TreeText.line(tip, "role=tooltip").contains("expression"), tip);
  }
}
