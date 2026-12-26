package dev.hoori.db.app;

import static dev.hoori.db.app.CatalogRig.PG;
import static dev.hoori.db.app.CatalogRig.SETTLE;
import static dev.hoori.db.app.CatalogRig.SHOP;
import static dev.hoori.db.app.CatalogRig.START;
import static dev.hoori.db.app.CatalogRig.eventually;
import static dev.hoori.db.app.CatalogRig.menu;
import static dev.hoori.db.app.CatalogRig.open;
import static dev.hoori.db.app.ConsoleTransactions.OPENED;
import static dev.hoori.db.app.TableRig.BIG;
import static dev.hoori.db.app.TableRig.KINDS;
import static dev.hoori.db.app.TableRig.cell;
import static dev.hoori.db.app.TableRig.scroll;
import static dev.hoori.db.app.TableRig.table;
import static dev.hoori.db.app.TreeText.line;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rethinkj.ui.App;
import com.rethinkj.ui.kit.DataGrid;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.data.Binary;
import dev.hoori.db.core.data.Cut;
import dev.hoori.db.core.query.QueryException;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.OptionalLong;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Editing cells in a table tab: DML Preview, Commit, Revert, dropped pages, guards and reasons. */
class TableTabEditTest {

  private static final String CUSTOMERS = PG + "/shop.public.customers";
  private static final String ITEMS = PG + "/shop.public.items";
  private static final String LOGS = PG + "/shop.public.logs";
  private static final String WRITE_CUSTOMERS = "write " + CUSTOMERS;
  private static final String WRITE_BIG = "write " + BIG;

  @TempDir
  Path dir;

  @AutoClose
  private TableRig t;

  private CatalogRig c;
  private FakeServers servers;

  @BeforeEach
  void setUp() throws Exception {
    t = new TableRig(dir);
    c = t.c;
    servers = t.servers;
    String outline = TableRig.OUTLINE.replace("    logs\n      name: text\n", """
            logs
              name: text
            secret
              name: text
              #secret_pkey (id) primary
            items
              *id: integer
              name: text
              note: text
            @active_customers
              id: integer
              name: text
        """);
    assertTrue(outline.contains("@active_customers"), outline);
    servers.serve(PG, Provider.POSTGRESQL, "16.4", outline);
    servers.values(
        CUSTOMERS, List.of(List.of(1L, "Alice"), List.of(2L, "Bob"), List.of(3L, "Carol")));
    servers.values(
        ITEMS,
        List.of(
            List.of(1L, "Alice", "vip"), List.of(2L, "Bob", "trial"), List.of(3L, "Carol", "std")));
  }

  private App<State> openCustomers() throws Exception {
    var app = t.shop();
    c.run(app, table("customers") + SETTLE);
    return app;
  }

  private static String clause(String label, String text) {
    return "press role=textbox label=\""
        + label
        + "\"\nkey A control\n"
        + (text.isEmpty()
            ? "key Backspace\n"
            : "clipboard \"" + text.replace("\"", "\\\"") + "\"\nkey V control\n")
        + "frame\n";
  }

  @Test
  void editPreviewAndCommitUpdatesFakeServerAndShowsHint() throws Exception {
    var app = openCustomers();
    // Edit row 0, name: "Alice" -> "Alicia".
    String edited = c.view(app, "press #cell-0-1\ntype \"Alicia\"\nkey Enter\nframe\n");
    assertTrue(line(edited, "#row-0 role=row").contains("value=\"changed\""), edited);
    assertTrue(line(edited, "#cell-0-1 ").contains("value=\"changed\""), edited);
    assertTrue(line(edited, "#pending-changes").contains("1 change"), edited);
    assertFalse(line(edited, "#commit-changes").contains("disabled"), edited);
    assertTrue(line(edited, "#uncommitted").contains("1 table has uncommitted changes"), edited);

    // Commit… opens the DML Preview dialog with the UPDATE statement.
    String preview = c.view(app, "press #commit-changes\nframe\n" + OPENED);
    assertTrue(preview.contains("role=dialog label=\"DML Preview\""), preview);
    assertTrue(
        line(preview, "#preview-target").contains("shop-prod · shop · public.customers"), preview);
    assertTrue(line(preview, "#preview-row-0 ").contains("Update id = 1"), preview);
    assertTrue(preview.contains("name · Changed from Alice to Alicia"), preview);

    var sql = c.view(app, "press #preview-show-sql\nframe\n");
    assertTrue(
        sql.contains("UPDATE \\\"public\\\".\\\"customers\\\" SET \\\"name\\\" = 'Alicia'"), sql);
    assertTrue(sql.contains("WHERE \\\"id\\\" = 1;"), sql);

    // Cancel in DML Preview sends nothing and keeps the pending change.
    var cancelledTree = c.view(app, "press #preview-cancel\nframe\n" + OPENED + SETTLE);
    assertEquals(0, servers.writeCount(), servers.calls.toString());
    assertEquals("Alice", servers.rowsOf(CUSTOMERS).get(0).get(1));
    assertTrue(line(cancelledTree, "#pending-changes").contains("1 change"));

    // Open preview again and Commit: writes to FakeServers, keeps new value, shows hint.
    var committedTree = c.view(
        app,
        "press #commit-changes\nframe\n" + OPENED + "press #preview-commit\nframe\n" + OPENED
            + SETTLE);
    assertEquals(1, servers.writeCount(), servers.calls.toString());
    assertTrue(servers.calls.contains(WRITE_CUSTOMERS), servers.calls.toString());
    assertEquals("Alicia", servers.rowsOf(CUSTOMERS).get(0).get(1));
    String committed = committedTree;
    assertTrue(cell(committed, 0, 1).contains("\"Alicia\""), committed);
    assertFalse(committed.contains("#pending-changes"), committed);
    assertTrue(
        line(committed, "#edit-status").contains(ResultEdits.TABLE_COMMITTED_HINT), committed);

    // Refresh asks nothing and reads the committed value back.
    var refreshedTree =
        c.view(app, "press role=button label=\"Refresh\" in #table-actions\nframe\n" + SETTLE);
    assertFalse(refreshedTree.contains("role=dialog"), refreshedTree);
    assertTrue(cell(refreshedTree, 0, 1).contains("\"Alicia\""), refreshedTree);
  }

  @Test
  void previewKeepsMultilineCellsOnOneLineAndShowsEveryFieldInTheDetail() throws Exception {
    servers.values(ITEMS, List.of(List.of(1L, "a\r\nb\nc\td", "NULL")));
    var app = t.shop();
    var preview = c.view(app, table("items") + SETTLE + """
        press #cell-0-0
        clipboard "10\\tnew"
        key V control
        frame
        press #cell-0-2
        key 0 control
        frame
        press #commit-changes
        frame
        """ + OPENED);
    assertTrue(line(preview, "#preview-row-0 ").contains("Update id = 1"), preview);
    assertTrue(preview.contains("Changed from a⏎b⏎c⇥d to new"), preview);
    assertTrue(preview.contains("+ 1 more column"), preview);
    var detail = c.view(app, "press #preview-row-0\nframe\n");
    assertTrue(detail.contains("id · Changed from 1 to 10"), detail);
    assertTrue(detail.contains("note · Changed from 'NULL' to NULL"), detail);
    assertEquals(0, servers.writeCount());
  }

  @Test
  void reviewingOneStatementOnTheSecondPageStillCommitsTheEntireBatch() throws Exception {
    var app = openBig(8);
    var first = c.view(app, """
        press #cell-0-1
        clipboard "a\\nb\\nc\\nd\\ne\\nf\\ng\\nh"
        key V control
        frame
        press #commit-changes
        frame
        """ + OPENED);
    assertTrue(line(first, "#preview-commit").contains("Commit all 8"), first);
    assertTrue(first.contains("#preview-row-5 "), first);
    assertFalse(first.contains("#preview-row-6 "), first);
    var last = c.view(app, """
        press role=button label="Next page"
        frame
        press #preview-row-7
        frame
        press #preview-copy
        frame
        """);
    assertTrue(last.contains("8 of 8"), last);
    String single = app.clipboard().read();
    assertTrue(single.contains("'h' WHERE \"id\" = 8;"), single);
    var back = c.view(app, """
        press #preview-previous
        frame
        press #preview-previous
        frame
        press #preview-all
        frame
        """);
    assertTrue(back.contains("#preview-row-5 "), back);
    assertFalse(back.contains("#preview-row-6 "), back);
    c.run(app, "press #preview-show-sql\nframe\npress #preview-copy\nframe\n");
    String all = app.clipboard().read();
    assertEquals(8, all.lines().count(), all);
    assertTrue(all.endsWith(single), all);
    assertEquals(0, servers.writeCount());
    c.run(
        app,
        "press #preview-changes\nframe\npress #preview-row-5\nframe\n"
            + "press #preview-commit\nframe\n" + OPENED + SETTLE);
    assertEquals(1, servers.writeCount());
    assertEquals("a", servers.rowsOf(BIG).getFirst().get(1));
    assertEquals("h", servers.rowsOf(BIG).getLast().get(1));
  }

  @Test
  void aTableWithoutAKeyNamesARowByAllItsValues() throws Exception {
    servers.values(
        LOGS,
        Arrays.asList(List.of("a"), Arrays.asList((Object) null), List.of("b"), List.of("b")));
    var app = t.shop();
    c.run(app, table("logs") + SETTLE);
    String preview = c.view(
        app,
        "press #cell-0-0\ntype \"z\"\nkey Enter\nframe\npress #cell-1-0\ntype \"n\"\nkey Enter\n"
            + "frame\npress #commit-changes\nframe\n" + OPENED);
    assertTrue(line(preview, "#preview-row-0 ").contains("All columns"), preview);
    var sql = c.view(app, "press #preview-show-sql\nframe\n");
    assertTrue(sql.contains("WHERE \\\"name\\\" = 'a';"), sql);
    assertTrue(sql.contains("WHERE \\\"name\\\" IS NULL;"), sql);
    c.run(app, "press #preview-commit\nframe\n" + OPENED + SETTLE);
    assertEquals(
        Arrays.asList(List.of("z"), List.of("n"), List.of("b"), List.of("b")),
        servers.rowsOf(LOGS));

    // One of two equal rows: the commit meets both, and writes nothing.
    String missed = c.view(
        app,
        "press #cell-2-0\ntype \"c\"\nkey Enter\nframe\npress #commit-changes\nframe\n" + OPENED
            + "press #preview-commit\nframe\n" + OPENED + SETTLE);
    assertTrue(
        missed.contains("The row's original values matched more than one row on the server."),
        missed);
    assertEquals(List.of("b"), servers.rowsOf(LOGS).get(2));

    // Both of them changed: refused before the preview.
    String twice = c.view(app, """
        press #cell-3-0
        type "d"
        key Enter
        frame
        press #commit-changes
        frame
        """);
    assertTrue(line(twice, "#write-problem").contains("Identical rows"), twice);
    assertFalse(twice.contains("role=dialog label=\"DML Preview\""), twice);
  }

  @Test
  void aHiddenColumnLeavesEditsAndRevertsOnTheColumnsShown() throws Exception {
    var app = openCustomers();
    // The change to id belongs to the same row, but stays outside the visible selection.
    c.run(app, "press #cell-0-0\ntype \"42\"\nkey Enter\nframe\n");
    // With id hidden, name shows first.
    String edited = c.view(app, TableRig.header(0, "Column layout", "Hide column") + """
        press #cell-0-0
        type "Alicia"
        key Enter
        frame
        """);
    assertTrue(cell(edited, 0, 0).contains("\"Alicia\""), edited);
    assertTrue(line(edited, "#pending-changes").contains("1 change"), edited);
    c.run(app, "press #cell-0-0\nkey A control\nframe\npress #revert-selection\nframe\n");
    String reverted = app.tree().dump();
    assertTrue(cell(reverted, 0, 0).contains("\"Alice\""), reverted);
    assertTrue(line(reverted, "#pending-changes").contains("1 change"), reverted);
    assertTrue(line(reverted, "#revert-selection").contains("disabled"), reverted);
    assertEquals("42", t.tab(app).edits.changes.cell(0, 0));
  }

  @Test
  void revertSelectionAndRevertAllSendNothing() throws Exception {
    revertCustomerEdits(c, openCustomers());
    assertEquals(0, servers.writeCount(), servers.calls.toString());
  }

  static void revertCustomerEdits(CatalogRig c, App<State> app) throws IOException {
    c.run(app, """
        press #cell-0-1
        type "Alicia"
        key Enter
        frame
        press #cell-1-1
        type "Bobby"
        key Enter
        frame
        """);
    String two = app.tree().dump();
    assertTrue(line(two, "#pending-changes").contains("2 changes"), two);

    c.run(app, "press #cell-0-1\nframe\npress #revert-selection\nframe\n");
    String one = app.tree().dump();
    assertTrue(cell(one, 0, 1).contains("\"Alice\""), one);
    assertTrue(cell(one, 1, 1).contains("\"Bobby\""), one);
    assertTrue(line(one, "#pending-changes").contains("1 change"), one);
    assertTrue(line(one, "#revert-selection").contains("disabled"), one);
    assertFalse(line(one, "#revert-all").contains("disabled"), one);

    c.run(app, "press #revert-all\nframe\n");
    String armed = app.tree().dump();
    assertTrue(line(armed, "#revert-all").contains("label=\"Confirm Revert all\""), armed);
    assertTrue(cell(armed, 1, 1).contains("\"Bobby\""), armed);
    c.run(app, "press #revert-all\nframe\n");
    String none = app.tree().dump();
    assertTrue(cell(none, 1, 1).contains("\"Bob\""), none);
    assertFalse(none.contains("#pending-changes"), none);
  }

  @Test
  void refreshAndChangedClausesAskBeforeDiscarding() throws Exception {
    servers.values(CUSTOMERS + " WHERE id > 1", List.of(List.of(2L, "Bob"), List.of(3L, "Carol")));
    servers.values(
        CUSTOMERS + " WHERE id > 1 ORDER BY id DESC",
        List.of(List.of(3L, "Carol"), List.of(2L, "Bob")));
    var app = openCustomers();
    c.run(app, "press #cell-0-1\ntype \"Alicia\"\nkey Enter\nframe\n");

    // 1. Refresh asks "Discard 1 change?"; Cancel keeps changes, Discard refreshes with no write.
    int beforeRefresh = servers.calls.size();
    String refreshAsked =
        c.view(app, "press role=button label=\"Refresh\" in #table-actions\nframe\n" + OPENED);
    assertTrue(refreshAsked.contains("role=dialog label=\"Discard 1 change?\""), refreshAsked);
    c.run(app, "press #answer-cancel\nframe\n" + OPENED + SETTLE);
    assertEquals(1, t.tab(app).pendingChanges());
    assertEquals(beforeRefresh, servers.calls.size(), "Cancel must not refresh");
    c.run(
        app,
        "press role=button label=\"Refresh\" in #table-actions\nframe\n" + OPENED
            + "press #answer-discard\nframe\n" + OPENED + SETTLE);
    assertEquals(0, t.tab(app).pendingChanges());
    assertEquals(0, servers.writeCount());
    assertTrue(cell(app.tree().dump(), 0, 1).contains("\"Alice\""));

    // 2. Changed WHERE asks "Discard 1 change?"; Cancel keeps changes, Discard applies WHERE.
    c.run(app, "press #cell-0-1\ntype \"Alicia\"\nkey Enter\nframe\n");
    String whereAsked = c.view(app, clause("WHERE", "id > 1") + "key Enter\nframe\n" + OPENED);
    assertTrue(whereAsked.contains("role=dialog label=\"Discard 1 change?\""), whereAsked);
    c.run(app, "press #answer-cancel\nframe\n" + OPENED + SETTLE);
    assertEquals(1, t.tab(app).pendingChanges());
    assertEquals("", t.tab(app).filter.where(), "Cancel must not apply WHERE");
    var filteredTree = c.view(
        app,
        "press role=textbox label=\"WHERE\"\nkey Enter\nframe\n" + OPENED
            + "press #answer-discard\nframe\n" + OPENED + SETTLE);
    assertEquals(0, t.tab(app).pendingChanges());
    assertEquals("id > 1", t.tab(app).filter.where());
    assertTrue(cell(filteredTree, 0, 1).contains("\"Bob\""), filteredTree);
    assertEquals(0, servers.writeCount());

    // 3. Pressing Enter with unchanged WHERE does not ask.
    c.run(app, "press #cell-0-1\ntype \"Bobby\"\nkey Enter\nframe\n");
    c.run(app, "press role=textbox label=\"WHERE\"\nkey Enter\nframe\n" + OPENED);
    assertFalse(app.tree().dump().contains("role=dialog"));
    assertEquals(1, t.tab(app).pendingChanges());

    // 4. Changed ORDER BY asks "Discard 1 change?" and Discard applies it.
    var orderAsked = c.view(app, clause("ORDER BY", "id DESC") + "key Enter\nframe\n" + OPENED);
    assertTrue(orderAsked.contains("Discard 1 change?"), orderAsked);
    var orderedTree = c.view(app, "press #answer-discard\nframe\n" + OPENED + SETTLE);
    assertEquals(0, t.tab(app).pendingChanges());
    assertEquals("id DESC", t.tab(app).filter.order());
    assertTrue(cell(orderedTree, 0, 1).contains("\"Carol\""), orderedTree);
    assertEquals(0, servers.writeCount());
  }

  @Test
  void headerSortAsksBeforeDiscardingAndIgnoresPressWhilePreviewIsOpen() throws Exception {
    servers.values(
        CUSTOMERS + " ORDER BY \"name\" ASC",
        List.of(List.of(1L, "Alice"), List.of(2L, "Bob"), List.of(3L, "Carol")));
    servers.values(
        CUSTOMERS + " ORDER BY \"name\" DESC",
        List.of(List.of(3L, "Carol"), List.of(2L, "Bob"), List.of(1L, "Alice")));
    var app = openCustomers();
    c.run(app, "press role=columnheader label=\"name text\"\nframe\n" + SETTLE);
    assertEquals("\"name\" ASC", t.tab(app).filter.order());

    // Stage a pending edit, then press the name header: Guard asks before discarding.
    c.run(app, "press #cell-0-1\ntype \"Alicia\"\nkey Enter\nframe\n");
    int before = servers.calls.size();
    var sortAsked = c.view(app, "press role=columnheader label=\"name text\"\nframe\n" + OPENED);
    assertTrue(sortAsked.contains("Discard 1 change?"), sortAsked);

    // Cancel keeps the edit, applied ORDER BY, and ascending sort arrow.
    String cancelled = c.view(app, "press #answer-cancel\nframe\n" + OPENED + SETTLE);
    assertEquals(1, t.tab(app).pendingChanges());
    assertEquals("\"name\" ASC", t.tab(app).filter.order());
    assertTrue(line(cancelled, "#column-1").contains("sort=ascending"), cancelled);
    assertEquals(before, servers.calls.size(), "Cancel must not re-read");

    // While DML Preview is open, its dialog keeps the headers out of reach.
    c.run(app, "press #commit-changes\nframe\n" + OPENED);
    assertTrue(t.tab(app).preview != null);
    assertThrows(
        Exception.class, () -> c.run(app, "press role=columnheader label=\"name text\"\nframe\n"));
    assertEquals("\"name\" ASC", t.tab(app).filter.order());
    assertEquals(1, t.tab(app).pendingChanges());
    assertEquals(before, servers.calls.size(), "A press under Preview must not read");
    c.run(app, "press #preview-cancel\nframe\n" + OPENED);

    // Pressing the header again and choosing Discard applies the descending sort.
    String discarded = c.view(
        app,
        "press role=columnheader label=\"name text\"\nframe\n"
            + OPENED
            + "press #answer-discard\nframe\n"
            + OPENED
            + SETTLE);
    assertEquals(0, t.tab(app).pendingChanges());
    assertEquals("\"name\" DESC", t.tab(app).filter.order());
    assertTrue(line(discarded, "#column-1").contains("sort=descending"), discarded);
    assertTrue(cell(discarded, 0, 1).contains("\"Carol\""), discarded);
    assertEquals(0, servers.writeCount());
  }

  @Test
  void headerFilterAsksBeforeDiscardingPendingEdits() throws Exception {
    var where = "\"name\" ILIKE '%bob%' ESCAPE '!'";
    servers.values(CUSTOMERS + " WHERE " + where, List.of(List.of(2L, "Bob")));
    var app = openCustomers();
    c.run(app, "press #cell-0-1\ntype \"Alicia\"\nkey Enter\nframe\n");

    int before = servers.calls.size();
    var filterAsked = c.view(
        app,
        "press #cell-0-1\nframe\nkey ArrowDown alt\nframe\nadvance 1\nframe\n"
            + "type \"bob\"\nframe\nkey Enter\nframe\n"
            + OPENED);
    assertTrue(filterAsked.contains("Discard 1 change?"), filterAsked);

    // Cancel keeps the pending edit, leaves WHERE empty, and shows no chips.
    var filterCancelled = c.view(app, "press #answer-cancel\nframe\n" + OPENED + SETTLE);
    assertEquals(1, t.tab(app).pendingChanges());
    assertEquals("", t.tab(app).filter.where());
    assertFalse(filterCancelled.contains("#filters "), filterCancelled);
    assertEquals(before, servers.calls.size(), "Cancel must not re-read");

    // Re-applying and choosing Discard drops the edit, applies WHERE, and shows the chip.
    String discarded = c.view(
        app,
        "press #cell-0-1\nframe\nkey ArrowDown alt\nframe\nadvance 1\nframe\n"
            + "type \"bob\"\nframe\nkey Enter\nframe\n"
            + OPENED
            + "press #answer-discard\nframe\n"
            + OPENED
            + SETTLE);
    assertEquals(0, t.tab(app).pendingChanges());
    assertEquals(where, t.tab(app).filter.where());
    assertTrue(discarded.contains("#filters role=list label=\"Filters\""), discarded);
    assertTrue(cell(discarded, 0, 1).contains("\"Bob\""), discarded);
    assertEquals(0, servers.writeCount());
  }

  /** A narrow footer keeps its paging inside while a commit runs and a page is read. */
  private void bigRows(int count) {
    var rows = new ArrayList<List<Object>>(count);
    for (long i = 1; i <= count; i++) {
      rows.add(List.of(i, "name " + i));
    }
    servers.values(BIG, rows);
  }

  private App<State> openBig(int count) throws Exception {
    bigRows(count);
    var app = t.shop();
    c.run(app, table("big") + SETTLE);
    return app;
  }

  private void removeFirstRow() {
    var rows = servers.rowsOf(BIG);
    servers.values(BIG, rows.subList(1, rows.size()));
  }

  private void scrollPastCache(App<State> app) throws Exception {
    for (long row : new long[] {600, 1000, 1400, 1800, 2200, 2600}) {
      c.run(app, scroll(row) + SETTLE);
    }
  }

  @Test
  void aNarrowFooterKeepsThePagingWhileCommittingAndReading() throws Exception {
    bigRows(3_000);
    var app = t.shop();
    t.narrow(app, "press #cell-0-1\ntype \"Edited 1\"\nkey Enter\nframe\n");
    var write = servers.hold(WRITE_BIG);
    var read = servers.hold("read " + BIG + " 1000-1200");
    c.run(
        app,
        "press #commit-changes\nframe\n" + OPENED + "press #preview-commit\nframe\n" + OPENED
            + "frame\n");
    eventually(() -> servers.calls.contains(WRITE_BIG));
    String both = c.view(app, scroll(1100) + "advance 1\nframe\n");
    assertTrue(line(both, "#edit-status ").contains("\"Committing…\""), both);
    assertTrue(line(both, "#read-status ").contains("\"Reading rows…\""), both);
    assertTrue(TableRig.end(both, "#value-toggle ") <= TableRig.end(both, "#grid "), both);
    write.countDown();
    read.countDown();
    c.run(app, SETTLE);
  }

  @Test
  void editedRowsPageStaysAndCommitsRightRow() throws Exception {
    var app = openBig(3_000);
    var tab = t.tab(app);

    // Edit row 0 (id = 1).
    c.run(app, "press #cell-0-1\ntype \"Edited 1\"\nkey Enter\nframe\n");
    assertEquals(1, tab.pendingChanges());

    // Scroll far enough through distinct pages that keep() would drop page 0: it holds an edit.
    scrollPastCache(app);
    assertTrue(tab.pages.numbers().contains(0L), tab.pages.numbers().toString());
    assertEquals(1, tab.pendingChanges());

    // Scroll back to row 0: the edited row still shows its edit, then commits the right row.
    String back = c.view(app, scroll(0) + SETTLE);
    assertTrue(line(back, "#row-0 role=row").contains("value=\"changed\""), back);
    assertTrue(cell(back, 0, 1).contains("\"Edited 1\""), back);

    c.run(
        app,
        "press #commit-changes\nframe\n" + OPENED + "press #preview-commit\nframe\n" + OPENED
            + SETTLE);
    assertEquals(1, servers.writeCount(), servers.calls.toString());
    assertTrue(servers.calls.contains(WRITE_BIG), servers.calls.toString());
    assertEquals("Edited 1", servers.rowsOf(BIG).get(0).get(1));
    assertEquals("name 2", servers.rowsOf(BIG).get(1).get(1));

    // A row the server changed since it was read is missed, not overwritten.
    c.run(app, "press #cell-1-1\ntype \"Edited 2\"\nkey Enter\nframe\n");
    var mutated = new ArrayList<>(servers.rowsOf(BIG));
    mutated.set(1, List.of(2L, "ServerChanged"));
    servers.values(BIG, mutated);
    scrollPastCache(app);
    c.run(app, scroll(0) + SETTLE);
    String missed = c.view(
        app,
        "press #commit-changes\nframe\n" + OPENED + "press #preview-commit\nframe\n" + OPENED
            + SETTLE);
    assertTrue(line(missed, "#write-problem").contains("Changes not committed"), missed);
    assertEquals("ServerChanged", servers.rowsOf(BIG).get(1).get(1));
  }

  @Test
  void redoWritesTheRowItWasMadeOn() throws Exception {
    var app = openBig(3_000);
    var tab = t.tab(app);

    // Edit id 1, undo it, and let the server delete id 1: page 0, with undo history, stays.
    c.run(app, "press #cell-0-1\ntype \"Edited 1\"\nkey Enter\nframe\nkey Z control\nframe\n");
    assertEquals(0, tab.pendingChanges());
    scrollPastCache(app);
    assertTrue(tab.pages.numbers().contains(0L), tab.pages.numbers().toString());
    removeFirstRow();
    var backTree = c.view(app, scroll(0) + SETTLE);
    assertTrue(cell(backTree, 0, 1).contains("\"name 1\""), backTree);

    // Redo stages the edit on id 1 again, not on id 2: the write misses.
    var redoneTree = c.view(
        app,
        "key Y control\nframe\npress #commit-changes\nframe\n" + OPENED
            + "press #preview-commit\nframe\n" + OPENED + SETTLE);
    assertTrue(line(redoneTree, "#write-problem").contains("Changes not committed"));
    assertEquals("name 2", servers.rowsOf(BIG).get(0).get(1));
  }

  @ParameterizedTest(name = "revert before the page is replaced: {0}")
  @ValueSource(booleans = {true, false})
  void undoCannotReplayAnEditOnTheRowThatReplacedIt(boolean revertFirst) throws Exception {
    var app = openBig(1_000);
    var tab = t.tab(app);
    c.run(app, "press #cell-0-1\ntype \"Edited 1\"\nkey Enter\nframe\n");
    String revert = """
        press #cell-0-1
        frame
        press #revert-selection
        frame
        """;
    if (revertFirst) {
      c.run(app, revert);
      assertEquals(0, tab.pendingChanges());
    }

    // Id 2 takes the place of id 1 while the first page is away.
    removeFirstRow();
    tab.pages.discard(0L);
    c.run(app, scroll(0) + SETTLE);
    if (!revertFirst) {
      c.run(app, revert);
    }
    var back = app.tree().dump();
    assertTrue(cell(back, 0, 1).contains("\"name 2\""), back);

    c.run(app, """
        press #cell-0-1
        type "Fresh"
        key Enter
        frame
        key Z control
        frame
        key Z control
        frame
        """);
    assertEquals(0, tab.pendingChanges());
    assertTrue(cell(app.tree().dump(), 0, 1).contains("\"name 2\""));
  }

  @ParameterizedTest(name = "empty on reread: {0}")
  @ValueSource(booleans = {true, false})
  void aDraftWhoseRowWentIsCancelledWhenItsPageComesBack(boolean empty) throws Exception {
    var app = openBig(1_000);
    var tab = t.tab(app);

    // The draft's row disappears while its page is away.
    c.run(app, "press #cell-0-1\ntype \"Draft\"\nframe\n");
    assertTrue(tab.selection.isEditing());
    if (empty) {
      bigRows(0);
    } else {
      removeFirstRow();
    }
    tab.pages.discard(0L);
    c.run(app, scroll(0) + SETTLE);
    assertEquals(!empty, tab.pages.numbers().contains(0L), tab.pages.numbers().toString());
    assertEquals(empty, tab.rows == 0);
    assertFalse(tab.selection.isEditing());
    assertTrue(app.tree().dump().contains("the edit was cancelled"), app.tree().dump());
    assertEquals(0, tab.pendingChanges());
  }

  @Test
  void aCommitThatChangesAKeyReadsTheRowsAnew() throws Exception {
    var app = openCustomers();
    c.run(app, "press #cell-0-0\ntype \"10\"\nkey Enter\nframe\n");
    long reads =
        servers.calls.stream().filter(x -> x.startsWith("read " + CUSTOMERS)).count();
    c.run(
        app,
        "press #commit-changes\nframe\n" + OPENED + "press #preview-commit\nframe\n" + OPENED
            + SETTLE + "snap rekeyed\n");
    assertEquals(10L, servers.rowsOf(CUSTOMERS).get(0).get(0));
    // The rows' places may have changed with their keys: they are read as the server holds them.
    assertTrue(
        servers.calls.stream().filter(x -> x.startsWith("read " + CUSTOMERS)).count() > reads,
        servers.calls.toString());
    assertEquals(0, t.tab(app).pendingChanges());
  }

  @Test
  void pagesWithEditsLeaveRoomForThoseInView() throws Exception {
    var app = openBig(3_000);
    var tab = t.tab(app);

    // One edit on each of as many pages as are kept.
    for (int page = 0; page < TablePages.KEPT; page++) {
      int row = page * TablePages.PAGE;
      c.run(
          app, scroll(row) + SETTLE + "press #cell-" + row + "-1\ntype \"E\"\nkey Enter\nframe\n");
    }
    assertEquals(TablePages.KEPT, tab.pendingChanges());

    var farTree = c.view(app, scroll(2_600) + SETTLE);
    assertTrue(cell(farTree, 2_600, 1).contains("\"name 2601\""), farTree);
  }

  @Test
  void editsOutliveALostConnectionAndReadsGoOnOnceConnected() throws Exception {
    var app = openBig(1_000);
    c.run(app, "press #cell-0-1\ntype \"Edited 1\"\nkey Enter\nframe\n");
    var key = "read " + BIG + " 600-800";
    servers.fail(key, FakeServers.queryFailure(QueryException.Failure.CONNECTION_LOST));
    var lostTree = c.view(app, scroll(600) + SETTLE + "advance 1\nframe\n");
    assertTrue(lostTree.contains("role=note label=\"Disconnected\""), lostTree);

    servers.heal(key);
    String again = c.view(app, "press role=button label=\"Connect\"\nframe\n" + SETTLE + "frame\n");
    assertFalse(again.contains("role=note"), again);
    assertTrue(cell(again, 600, 1).contains("\"name 601\""), again);
    assertEquals(1, t.tab(app).pendingChanges());
    c.run(
        app,
        scroll(0) + SETTLE + "press #commit-changes\nframe\n" + OPENED
            + "press #preview-commit\nframe\n" + OPENED + SETTLE);
    assertEquals("Edited 1", servers.rowsOf(BIG).get(0).get(1));
  }

  @Test
  void openEditorKeepsItsPageWhileScrolledAway() throws Exception {
    var app = openBig(3_000);
    var tab = t.tab(app);

    // A draft typed into row 0, not staged yet.
    c.run(app, "press #cell-0-1\ntype \"Draft\"\nframe\n");
    assertTrue(tab.selection.isEditing());
    scrollPastCache(app);
    assertTrue(tab.pages.numbers().contains(0L), tab.pages.numbers().toString());
    assertEquals(1, tab.pendingChanges());
  }

  @Test
  void readOnlyReasonsShowForViewNoPrimaryKeyReadOnlyConnectionAndCells() throws Exception {
    var app = t.shop();

    // 1. View.
    String view = c.view(app, table("active_customers") + SETTLE);
    assertTrue(line(view, "#edit-status").contains(ResultEdits.VIEW_READ_ONLY), view);
    assertFalse(view.contains("#commit-changes"), view);

    // 2. Table whose primary key's columns cannot be read.
    String noPk = c.view(app, table("secret") + SETTLE);
    assertTrue(line(noPk, "#edit-status").contains(ResultEdits.HIDDEN_PRIMARY_KEY), noPk);
    assertFalse(noPk.contains("#commit-changes"), noPk);

    // 3. Per-cell read-only reasons: cut value and binary value in an editable table.
    servers.values(
        KINDS,
        List.of(Arrays.asList(
            1L,
            null,
            null,
            new Cut("x".repeat(1024), OptionalLong.of(5_000)),
            "ok",
            true,
            null,
            null,
            null,
            null,
            new Binary(new byte[] {1, 2}, 2),
            null)));
    c.run(app, "size 2600 760\nframe\n" + table("kinds") + SETTLE);
    var cutCell = c.view(app, "press #cell-0-3\nframe\n");
    assertTrue(line(cutCell, "#edit-status").contains("cut short"), cutCell);
    var binaryCell = c.view(app, "press #cell-0-10\nframe\n");
    assertTrue(line(binaryCell, "#edit-status").contains("binary"), binaryCell);

    // 4. Read-only connection.
    var roProfile = SHOP.withReadOnly(true);
    var roApp = c.app(roProfile);
    c.ready(roApp, roProfile);
    String ro = c.view(
        roApp,
        START
            + open("shop-prod")
            + SETTLE
            + open("shop")
            + SETTLE
            + open("public")
            + SETTLE
            + table("customers")
            + SETTLE);
    assertTrue(line(ro, "#edit-status").contains(ResultEdits.READ_ONLY_CONNECTION), ro);
    assertFalse(ro.contains("#commit-changes"), ro);

    // 5. MongoDB collection has no editing controls or read-only status.
    servers.serve(DocumentConsoleTest.MONGO, Provider.MONGODB, "8.0.4", """
        shop
          orders
            _id: ObjectId
            total: Int32
        """);
    var mongoApp = c.app(DocumentConsoleTest.DOCS);
    c.ready(mongoApp, DocumentConsoleTest.DOCS);
    String mongo = c.view(
        mongoApp, START + open("docs") + SETTLE + open("shop") + SETTLE + table("orders") + SETTLE);
    assertFalse(mongo.contains("#edit-status"), mongo);
    assertFalse(mongo.contains("#commit-changes"), mongo);
  }

  @Test
  void missedRefusedFailureAndCancelWriteKeepChanges() throws Exception {
    var app = openCustomers();
    c.run(app, "press #cell-0-1\ntype \"Alicia\"\nkey Enter\nframe\n");

    // 1. Missed: another session changed the row before Commit.
    servers.values(
        CUSTOMERS,
        List.of(List.of(1L, "ChangedElsewhere"), List.of(2L, "Bob"), List.of(3L, "Carol")));
    String missed = c.view(
        app,
        "press #commit-changes\nframe\n" + OPENED + "press #preview-commit\nframe\n" + OPENED
            + SETTLE);
    assertTrue(line(missed, "#row-0 role=row").contains("value=\"error\""), missed);
    assertTrue(line(missed, "#cell-0-1 ").contains("invalid"), missed);
    assertTrue(line(missed, "#write-problem").contains("Changes not committed"), missed);
    assertTrue(line(missed, "#pending-changes").contains("1 change"), missed);
    assertEquals("ChangedElsewhere", servers.rowsOf(CUSTOMERS).get(0).get(1));

    // Restore server value for the remaining checks.
    servers.values(
        CUSTOMERS, List.of(List.of(1L, "Alice"), List.of(2L, "Bob"), List.of(3L, "Carol")));

    // 2. Refused.
    servers.refuse(WRITE_CUSTOMERS);
    var refusedTree = c.view(
        app,
        "press #commit-changes\nframe\n" + OPENED + "press #preview-commit\nframe\n" + OPENED
            + SETTLE);
    assertTrue(line(refusedTree, "#write-problem").contains("Changes refused"), refusedTree);
    assertTrue(line(refusedTree, "#pending-changes").contains("1 change"));
    servers.allow(WRITE_CUSTOMERS);

    // 3. Server error.
    servers.fail(
        WRITE_CUSTOMERS, QueryException.of(QueryException.Failure.OTHER, "check violation"));
    var failedTree = c.view(
        app,
        "press #commit-changes\nframe\n" + OPENED + "press #preview-commit\nframe\n" + OPENED
            + SETTLE);
    assertTrue(line(failedTree, "#write-problem").contains("Commit failed"), failedTree);
    assertTrue(failedTree.contains("check violation"), failedTree);
    servers.heal(WRITE_CUSTOMERS);

    // 4. Cancel in-flight write marks outcome unknown and keeps changes.
    var gate = servers.hold(WRITE_CUSTOMERS);
    long writes = servers.writeCount();
    c.run(
        app,
        "press #commit-changes\nframe\n" + OPENED + "press #preview-commit\nframe\n" + OPENED
            + "frame\n");
    eventually(() -> servers.writeCount() > writes);
    var writingTree = c.view(app, "frame\n");
    assertTrue(writingTree.contains("#cancel-write"), writingTree);
    var cancelWrite = c.view(app, "press #cancel-write\nframe\n" + OPENED);
    eventually(() -> servers.interrupted.contains(WRITE_CUSTOMERS));
    assertTrue(line(cancelWrite, "#write-problem").contains(ConsoleTab.UNSURE), cancelWrite);
    assertTrue(line(cancelWrite, "#pending-changes").contains("1 change"));
    gate.countDown();
    c.run(app, SETTLE);
  }

  @Test
  void guardQuestionsProtectCloseDisconnectDeleteEditAndExit() throws Exception {
    var app = openCustomers();
    c.run(app, "press #cell-0-1\ntype \"Alicia\"\nkey Enter\nframe\n");

    // 1. Closing tab asks; Cancel keeps tab, Discard closes it.
    c.run(app, "press #close-0\nframe\n" + OPENED + "snap close-asked\n");
    assertTrue(c.tree("close-asked").contains("Discard 1 change?"), c.tree("close-asked"));
    c.run(app, "press #answer-cancel\nframe\n" + OPENED);
    assertEquals(1, app.state().tables(null).size());

    // 2. Disconnect asks; Cancel stays connected.
    c.run(app, menu("shop-prod", "Disconnect") + OPENED + "snap disc-asked\n");
    assertTrue(c.tree("disc-asked").contains("Discard 1 change?"), c.tree("disc-asked"));
    c.run(app, "press #answer-cancel\nframe\n" + OPENED);
    assertTrue(app.state().catalog.connected(SHOP.id()));

    // 3. Edit connection asks; Cancel keeps dialog closed.
    c.run(
        app,
        menu("shop-prod", "Profile", "Edit…") + "press role=button label=\"Disconnect\"\nframe\n"
            + OPENED + "snap edit-asked\n");
    assertTrue(c.tree("edit-asked").contains("Discard 1 change?"), c.tree("edit-asked"));
    c.run(app, "press #answer-cancel\nframe\n" + OPENED);
    assertEquals(null, app.state().dialogs.dialog);

    // 4. Delete connection asks; Cancel keeps dialog closed.
    c.run(
        app,
        menu("shop-prod", "Delete…") + "press role=button label=\"Disconnect\"\nframe\n" + OPENED
            + "snap del-asked\n");
    assertTrue(c.tree("del-asked").contains("Discard 1 change?"), c.tree("del-asked"));
    c.run(app, "press #answer-cancel\nframe\n" + OPENED);
    assertEquals(null, app.state().dialogs.deleting);

    // 5. Cancelling an in-flight write in the Disconnect question keeps changes and asks about
    // them.
    var gate = servers.hold(WRITE_CUSTOMERS);
    c.run(
        app,
        "press #commit-changes\nframe\n" + OPENED + "press #preview-commit\nframe\n" + OPENED
            + "frame\n");
    eventually(() -> servers.calls.contains(WRITE_CUSTOMERS));
    c.run(app, menu("shop-prod", "Disconnect") + OPENED + "snap waiting\n");
    assertTrue(c.tree("waiting").contains("#answer-cancel-commit"), c.tree("waiting"));
    c.run(app, "press #answer-cancel-commit\nframe\n" + OPENED + "snap after-cancel-commit\n");
    eventually(() -> servers.interrupted.contains(WRITE_CUSTOMERS));
    assertTrue(
        c.tree("after-cancel-commit").contains("Discard 1 change?"), c.tree("after-cancel-commit"));
    assertEquals(1, t.tab(app).pendingChanges());
    gate.countDown();
    c.run(app, "press #answer-cancel\nframe\n" + OPENED + SETTLE);

    // 6. Exit asks; Cancel stays open, Discard exits.
    String exit =
        "press #main-menu\nframe\nadvance 1\nframe\npress role=menuitem label=\"File\"\nframe\nadvance 1\nframe\n"
            + "press role=menuitem label=\"Exit\"\nframe\n" + OPENED;
    c.run(app, exit + "snap exit-asked\n");
    assertTrue(c.tree("exit-asked").contains("Discard 1 change?"), c.tree("exit-asked"));
    c.run(app, "press #answer-cancel\nframe\n" + OPENED + SETTLE);
    assertFalse(app.windows().all().isEmpty());
    c.run(app, exit + "press #answer-discard\nframe\n" + OPENED + SETTLE);
    assertTrue(app.windows().all().isEmpty());
  }

  @Test
  void deleteFolderAsksBeforeDiscardingTableTabChanges() throws Exception {
    var app = openCustomers();
    // Put shop-prod into a new folder, then edit a cell in its open table tab.
    c.run(
        app,
        "press #main-menu\nframe\nadvance 1\nframe\npress role=menuitem label=\"File\"\nframe\nadvance 1\nframe\n"
            + "press role=menuitem label=\"New folder…\"\nframe\n" + OPENED
            + "type \"Work\"\nkey Enter\nframe\n" + OPENED + SETTLE);
    var folderId = app.state().workspace().entries().stream()
        .filter(dev.hoori.db.core.connection.Workspace.Folder.class::isInstance)
        .map(dev.hoori.db.core.connection.Workspace.Entry::id)
        .findFirst()
        .orElseThrow();
    app.post(() -> app.state()
        .move(
            new Node.Connection(SHOP.id()),
            new Node.Folder(folderId),
            dev.hoori.db.core.connection.Workspace.Place.INTO));
    c.run(app, SETTLE);
    c.run(app, "press #cell-0-1\ntype \"Alicia\"\nkey Enter\nframe\n");
    var folderAsked = c.view(
        app,
        menu("Work", "Delete…") + "press role=button label=\"Delete contents\"\nframe\n" + OPENED);
    assertTrue(folderAsked.contains("Discard 1 change?"), folderAsked);
    c.run(app, "press #answer-cancel\nframe\n" + OPENED + SETTLE);
    assertEquals(1, t.tab(app).pendingChanges());
    assertTrue(app.state().folder(folderId) != null);
    assertEquals(0, servers.writeCount());
  }

  @Test
  void clearingAcrossUnloadedPagesIsRefused() throws Exception {
    servers.rows(BIG, 1_000, OptionalLong.of(1_000));
    var app = t.shop();
    c.run(app, table("big") + SETTLE);
    // Page 0 and 1 (400 rows) are loaded; rows 400..999 are unloaded. Ctrl+A -> Delete is refused.
    c.run(app, "press #cell-0-1\nkey A control\nframe\nkey Delete\nframe\n");
    String refused = app.tree().dump();
    assertTrue(line(refused, "#edit-status").contains(GridInput.UNLOADED_PASTE), refused);
    assertEquals(0, t.tab(app).pendingChanges());
  }

  @Test
  void insertUpdateAndDeletePreviewCancelAndCommitTogether() throws Exception {
    var app = t.shop();
    c.run(app, table("items") + SETTLE);

    // 1. Update row 0 (id=1): "Alice" -> "Alicia".
    c.run(app, "press #cell-0-1\ntype \"Alicia\"\nkey Enter\nframe\n");

    // 2. Insert a new row after row 0: leave id at DEFAULT, type name "Dave", set note to NULL.
    String inserted = c.view(app, """
        press #cell-0-1
        frame
        key Insert
        frame
        type "Dave"
        key Enter
        frame
        press #cell-1-2
        frame
        key 0 control
        frame
        """);
    assertTrue(line(inserted, "#row-1 role=row").contains("value=\"new\""), inserted);
    assertTrue(cell(inserted, 1, 0).contains("\"DEFAULT\""), inserted);
    assertTrue(cell(inserted, 1, 1).contains("\"Dave\""), inserted);
    assertTrue(cell(inserted, 1, 2).contains("\"NULL\""), inserted);
    assertTrue(line(inserted, "#pending-changes").contains("2 changes"), inserted);

    // 3. Mark grid row 2 (original row 1, id=2, shifted below the new row) for deletion.
    String deleted = c.view(app, "press #cell-2-1\nframe\nkey - control\nframe\n");
    assertTrue(line(deleted, "#row-2 role=row").contains("value=\"deleted\""), deleted);
    assertTrue(line(deleted, "#pending-changes").contains("3 changes"), deleted);
    assertTrue(line(deleted, "#edit-status").contains("marked for deletion"), deleted);
    // Cells of a deleted row cannot be edited.
    c.run(app, "type \"Ignored\"\nframe\n");
    assertFalse(t.tab(app).selection.isEditing());

    // 4. Commit… opens DML Preview with UPDATE, DELETE, and INSERT (leaving DEFAULT id out).
    assertMixedChangePreview(app);

    // 5. Cancel sends nothing and keeps all 3 changes.
    c.run(app, "press #preview-cancel\nframe\n" + OPENED + SETTLE);
    assertEquals(0, servers.writeCount(), servers.calls.toString());
    assertEquals(3, servers.rowsOf(ITEMS).size());
    assertEquals("Alice", servers.rowsOf(ITEMS).get(0).get(1));
    assertEquals(3, t.tab(app).pendingChanges());

    // 6. Commit writes once, FakeServers holds the result, and the table is read anew.
    long readsBefore =
        servers.calls.stream().filter(x -> x.startsWith("read " + ITEMS)).count();
    var afterCommit = c.view(
        app,
        "press #commit-changes\nframe\n" + OPENED + "press #preview-commit\nframe\n" + OPENED
            + SETTLE);
    assertEquals(1, servers.writeCount(), servers.calls.toString());
    var stored = servers.rowsOf(ITEMS);
    assertEquals(3, stored.size(), stored.toString());
    assertEquals(List.of(1L, "Alicia", "vip"), stored.get(0));
    assertEquals(List.of(3L, "Carol", "std"), stored.get(1));
    assertEquals(Arrays.asList(null, "Dave", null), stored.get(2));
    assertTrue(
        servers.calls.stream().filter(x -> x.startsWith("read " + ITEMS)).count() > readsBefore,
        servers.calls.toString());
    String after = afterCommit;
    assertTrue(cell(after, 0, 1).contains("\"Alicia\""), after);
    assertTrue(cell(after, 1, 1).contains("\"Carol\""), after);
    assertTrue(cell(after, 2, 1).contains("\"Dave\""), after);
  }

  private void assertMixedChangePreview(App<State> app) throws IOException {
    var overview = c.view(app, "press #commit-changes\nframe\n" + OPENED);
    assertTrue(overview.contains("Changed from Alice to Alicia"), overview);
    assertTrue(line(overview, "#preview-row-1 ").contains("Delete id = 2"), overview);
    assertTrue(line(overview, "#preview-row-2 ").contains("Insert id = DEFAULT"), overview);
    var removed = c.view(app, "press #preview-row-1\nframe\n");
    assertTrue(removed.contains("Removed: 2"), removed);
    assertTrue(removed.contains("Removed: Bob"), removed);
    var added = c.view(app, "press #preview-next\nframe\n");
    assertTrue(added.contains("Inserted: Dave"), added);
    assertTrue(added.contains("Inserted: NULL"), added);
    var preview = c.view(app, "press #preview-show-sql\nframe\n");
    assertTrue(
        preview.contains(
            "UPDATE \\\"public\\\".\\\"items\\\" SET \\\"name\\\" = 'Alicia' WHERE \\\"id\\\" = 1;"),
        preview);
    assertTrue(
        preview.contains("DELETE FROM \\\"public\\\".\\\"items\\\" WHERE \\\"id\\\" = 2;"),
        preview);
    assertTrue(
        preview.contains(
            "INSERT INTO \\\"public\\\".\\\"items\\\" (\\\"name\\\", \\\"note\\\") VALUES ('Dave', NULL);"),
        preview);
  }

  @Test
  void revertingAMixedRangeRestoresCellsBeforeRemovingNewRows() throws Exception {
    var app = openCustomers();
    var tab = t.tab(app);
    var changes = tab.edits.changes;
    app.clipboard().write("Alicia\nBobby\nCaroline");
    c.run(app, "press #cell-0-1\nkey V control\nframe\n");
    GridInput.deleteRows(tab, List.of(new DataGrid.Range(1, 0, 1, DataGrid.Range.ALL)));
    GridInput.insertRow(tab, -1);
    GridInput.commitCell(app.state(), tab, 0, 1, "Dave");

    // The new row, Alice and the deletion of Bob. His edit predates the deletion.
    tab.selection.select(0, 1);
    tab.selection.extend(2, 1);
    ResultEdits.revertSelection(app.state(), tab);
    assertEquals(3, changes.rowCount());
    assertEquals("Alice", changes.cell(0, 1));
    assertEquals("Bobby", changes.cell(1, 1));
    assertEquals(DataGrid.Status.CHANGED, changes.rowStatus(1));
    assertEquals("Caroline", changes.cell(2, 1));

    changes.undo();
    tab.afterChange();
    assertEquals("Dave", changes.cell(0, 1));
    assertEquals("Alice", changes.cell(1, 1));
    assertEquals(DataGrid.Status.DELETED, changes.rowStatus(2));
    changes.undo();
    tab.afterChange();
    assertEquals("Alicia", changes.cell(1, 1));
  }

  @Test
  void revertSelectionRemovesNewRowAndUnmarksDeletedRow() throws Exception {
    var app = openCustomers();
    // Stage an update on row 0, a new row at grid row 1, and a delete on grid row 2 (id=2).
    String staged = c.view(app, """
        press #cell-0-1
        type "Alicia"
        key Enter
        frame
        press #cell-0-1
        frame
        key Insert
        frame
        type "Dave"
        key Enter
        frame
        press #cell-2-1
        frame
        key - control
        frame
        """);
    assertTrue(line(staged, "#pending-changes").contains("3 changes"), staged);
    assertTrue(line(staged, "#row-1 role=row").contains("value=\"new\""), staged);
    assertTrue(line(staged, "#row-2 role=row").contains("value=\"deleted\""), staged);

    // Revert selection on the new row removes it; row 1 is now id=2 (still deleted).
    String afterNew = c.view(app, "press #cell-1-1\nframe\npress #revert-selection\nframe\n");
    assertTrue(line(afterNew, "#pending-changes").contains("2 changes"), afterNew);
    assertTrue(line(afterNew, "#row-1 role=row").contains("value=\"deleted\""), afterNew);
    assertTrue(cell(afterNew, 1, 1).contains("\"Bob\""), afterNew);

    // Revert selection on the deleted row unmarks it; row 0 update stays.
    String afterDel = c.view(app, "press #cell-1-0\nframe\npress #revert-selection\nframe\n");
    assertTrue(line(afterDel, "#pending-changes").contains("1 change"), afterDel);
    assertFalse(line(afterDel, "#row-1 role=row").contains("value=\"deleted\""), afterDel);
    assertTrue(line(afterDel, "#row-0 role=row").contains("value=\"changed\""), afterDel);
    assertEquals(0, servers.writeCount());
  }

  @Test
  void deleteOverUnloadedRowsIsRefused() throws Exception {
    servers.rows(BIG, 1_000, OptionalLong.of(1_000));
    var app = t.shop();
    c.run(app, table("big") + SETTLE);
    // Page 0 and 1 (400 rows) are loaded; rows 400..999 are unloaded. Ctrl+A -> Ctrl+- is refused.
    String refused = c.view(app, "press #cell-0-1\nkey A control\nframe\nkey - control\nframe\n");
    assertTrue(line(refused, "#edit-status").contains(GridInput.UNLOADED_DELETE), refused);
    assertEquals(0, t.tab(app).pendingChanges());
  }

  @Test
  void missedDeleteKeepsMarkedRowAndReportsProblem() throws Exception {
    var app = openCustomers();
    c.run(app, "press #cell-1-1\nframe\nkey - control\nframe\n");
    // Another session deleted id=2 before Commit.
    servers.values(CUSTOMERS, List.of(List.of(1L, "Alice"), List.of(3L, "Carol")));
    String missed = c.view(
        app,
        "press #commit-changes\nframe\n" + OPENED + "press #preview-commit\nframe\n" + OPENED
            + SETTLE);
    assertTrue(line(missed, "#write-problem").contains("Changes not committed"), missed);
    assertTrue(line(missed, "#row-1 role=row").contains("value=\"deleted\""), missed);
    assertTrue(line(missed, "#pending-changes").contains("1 change"), missed);
  }

  @Test
  void anUntouchedEditorOnAnEmptyNewCellKeepsDefaultAndThePanelShowsIt() throws Exception {
    var app = openCustomers();
    // F2 and Enter change nothing, also on the integer key, whose empty text would be NULL.
    String tree = c.view(app, """
        press #cell-0-1
        frame
        key Insert
        frame
        press #cell-1-0
        frame
        key F2
        frame
        key Enter
        frame
        press #cell-1-1
        frame
        key F2
        frame
        key Enter
        frame
        press #cell-1-0
        frame
        key Enter shift
        advance 1
        frame
        """);
    assertFalse(t.tab(app).selection.isEditing(), tree);
    assertTrue(cell(tree, 1, 0).contains("DEFAULT"), tree);
    assertTrue(cell(tree, 1, 1).contains("DEFAULT"), tree);
    // The two cells and the value panel.
    assertEquals(3, tree.lines().filter(l -> l.contains("\"DEFAULT\"")).count(), tree);
    var untouchedPreview = c.view(app, "press #commit-changes\nframe\n" + OPENED);
    assertTrue(untouchedPreview.contains("DEFAULT VALUES"), untouchedPreview);
    var detail = c.view(app, "press #preview-row-0\nframe\n");
    assertTrue(detail.contains("(\\\"id\\\") VALUES (DEFAULT)"), detail);
  }

  @Test
  void forgettingTheHistoryKeepsNewRowsAndEditsUnderDeletionMarks() throws Exception {
    var app = openBig(1_000);
    var tab = t.tab(app);

    // Id 6 edited and then marked for deletion, a new row after id 11, and id 1 edited and
    // reverted, which undo could bring back.
    c.run(app, """
        press #cell-5-1
        type "Edited 6"
        key Enter
        frame
        press #cell-5-1
        frame
        key - control
        frame
        press #cell-10-1
        frame
        key Insert
        frame
        type "New"
        key Enter
        frame
        press #cell-0-1
        type "Edited 1"
        key Enter
        frame
        press #cell-0-1
        frame
        press #revert-selection
        frame
        """);
    assertEquals(2, tab.pendingChanges());

    // Page 0 comes back where undo history was: the history is forgotten.
    tab.pages.discard(0L);
    c.run(app, scroll(300) + SETTLE + scroll(0) + SETTLE);
    assertFalse(tab.edits.changes.canUndo());
    assertFalse(tab.edits.changes.canRedo());

    // Unmarking id 6 shows its edit again; undo takes back only the unmarking.
    String unmarked = c.view(app, "press #cell-5-1\nframe\nkey - control\nframe\n");
    assertTrue(tab.edits.changes.canUndo(), "undoable after unmark");
    assertTrue(cell(unmarked, 5, 1).contains("\"Edited 6\""), unmarked);
    assertTrue(cell(unmarked, 11, 1).contains("\"New\""), unmarked);
    String undone = c.view(app, "key Z control\nframe\nkey Z control\nframe\n");
    assertTrue(line(undone, "#row-5 role=row").contains("value=\"deleted\""), undone);
    assertTrue(line(undone, "#row-11 role=row").contains("value=\"new\""), undone);
    assertTrue(cell(undone, 0, 1).contains("\"name 1\""), undone);
    assertEquals(2, tab.pendingChanges());
  }

  @Test
  void aCommitOfNewRowsAfterAnUnknownOutcomeWarnsInThePreview() throws Exception {
    var app = openCustomers();
    c.run(app, "press #cell-0-1\nframe\nkey Insert\nframe\ntype \"Dave\"\nkey Enter\nframe\n");
    t.tab(app).edits.unknown = true; // as after a cancelled or lost commit
    var unsurePreview = c.view(app, "press #commit-changes\nframe\n" + OPENED);
    assertTrue(
        unsurePreview.contains("new rows it sent may be in the table already"), unsurePreview);
    // Enter does not commit them: Commit must be pressed.
    c.run(app, "key Enter\nframe\n" + SETTLE);
    assertEquals(0, servers.writeCount(), servers.calls.toString());
  }
}
