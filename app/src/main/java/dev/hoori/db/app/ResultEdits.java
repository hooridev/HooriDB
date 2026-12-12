package dev.hoori.db.app;

import static com.rethinkj.ui.El.col;
import static com.rethinkj.ui.El.row;
import static com.rethinkj.ui.kit.Button.Variant.PRIMARY;
import static com.rethinkj.ui.kit.Button.Variant.SECONDARY;
import static com.rethinkj.ui.kit.Button.button;

import com.rethinkj.ui.App;
import com.rethinkj.ui.El;
import com.rethinkj.ui.Key;
import com.rethinkj.ui.Len;
import com.rethinkj.ui.Style;
import com.rethinkj.ui.editor.CodeEditor;
import com.rethinkj.ui.kit.Badge;
import com.rethinkj.ui.kit.Button;
import com.rethinkj.ui.kit.Callout;
import com.rethinkj.ui.kit.DataGrid;
import com.rethinkj.ui.kit.Dialog;
import com.rethinkj.ui.kit.Divider;
import com.rethinkj.ui.kit.GridChanges;
import com.rethinkj.ui.kit.Icon;
import com.rethinkj.ui.kit.Label;
import com.rethinkj.ui.kit.Progress;
import com.rethinkj.ui.kit.Properties;
import com.rethinkj.ui.kit.Symbol;
import com.rethinkj.ui.kit.Theme;
import com.rethinkj.ui.kit.Tooltip;
import com.rethinkj.ui.kit.ValueDiff;
import dev.hoori.db.core.connect.ConnectionException;
import dev.hoori.db.core.connection.ConnectionProfile;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.data.Change;
import dev.hoori.db.core.data.Changes;
import dev.hoori.db.core.data.Editable;
import dev.hoori.db.core.data.Field;
import dev.hoori.db.core.data.Keys;
import dev.hoori.db.core.data.Kind;
import dev.hoori.db.core.data.Missing;
import dev.hoori.db.core.data.Rows;
import dev.hoori.db.core.query.QueryException;
import dev.hoori.db.core.sql.EditableQuery;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

/**
 * Editing state of one grid ({@link ConsoleTab.Output} or {@link TableTab}): whether it is
 * editable, the staged {@link GridChanges}, the DML Preview dialog before committing, and writing
 * changes on the connection's dedicated write lane. Only the app's thread uses it.
 */
final class ResultEdits {

  static final String READ_ONLY_CONNECTION = "Read-only connection";
  static final String NOT_SINGLE_TABLE = "Read-only: not a single-table SELECT";
  static final String TEMP_TABLE_SESSION =
      "Read-only: session created a temporary table; reconnect to edit";
  static final String NOT_EDITABLE_RESULT =
      "Read-only: result needs one table with its primary key";
  static final String VIEW_READ_ONLY = "Read-only: views cannot be edited";
  static final String FOREIGN_TABLE_READ_ONLY = "Read-only: foreign tables cannot be edited";
  static final String HIDDEN_PRIMARY_KEY =
      "Read-only: the columns of the table's primary key cannot be read";
  static final String NO_COLUMNS = "Read-only: table has no columns";
  static final String NOT_CONNECTED = "Read-only: not connected";
  static final String CHECK_FAILED = "Read-only: could not check table";
  static final String COMMITTED_HINT =
      "Committed — run the statement again for the server's values";
  static final String TABLE_COMMITTED_HINT = "Committed — refresh for the server's values";
  static final String UNIQUE_KEY = "unique key";
  private static final String COMMIT_CHANGES = "Commit changes";
  static final String CONNECTION_CHANGED =
      "Read-only: the connection changed; run the statement again to edit";
  static final String TABLE_CONNECTION_CHANGED =
      "Read-only: the connection changed; refresh to edit";
  static final String INSERT_UNSURE = "Whether an earlier commit took effect is not known: new rows"
      + " it sent may be in the table already, and Commit would insert them again.";
  static final String REPEATED_ROW =
      "The same row shows more than once in the result; edit only one of its copies.";
  static final String IDENTICAL_ROWS =
      "Rows with the same values cannot be told apart without a key; they cannot be changed.";

  /**
   * One editable grid's rows, fields, selection, and hooks for keeping edited rows.
   *
   * <p>All row parameters and counts on this interface are base table or result positions ({@code
   * 0 .. rowCount() - 1}), excluding staged new rows. Grid row indices from {@link #selection()}
   * and {@link DataGrid} callbacks translate to positions via {@link GridChanges#key(int)}
   * (negative for staged new rows) and back via {@link GridChanges#rowOf(long)}.
   */
  interface Target {
    ResultEdits edits();

    DataGrid.Selection selection();

    /** The columns the grid shows, whose places the selection counts. */
    GridLayout layout();

    List<Field> fields();

    /** Total base rows (excluding staged new rows, including any loading row at the end). */
    int rowCount();

    /** Whether the base row at {@code position} is loaded (or kept) and available. */
    boolean rowLoaded(int position);

    /** The original row as read (or kept) at {@code position}, in field order; null if unloaded. */
    List<Object> rowAt(int position);

    /** Whether any base rows are not loaded (so paste, clear and delete must check their range). */
    boolean hasUnloaded();

    /** Whether any base position in {@code [topPosition, bottomPosition]} (inclusive) is unloaded. */
    boolean rangeUnloaded(int topPosition, int bottomPosition);

    /**
     * The base row at {@code position} in table-column order, padded with {@link Missing#FIELD}
     * for table columns absent from the grid, as core's {@link Changes} expects.
     */
    default List<Object> tableRow(int position) {
      return edits().editable.tableRow(rowAt(position));
    }

    default boolean rejectUnloadedKey(App<State> app, Key key) {
      return GridInput.rejectUnloadedKey(app, this, key);
    }

    /** Called before staging an edit or delete on base {@code position}, to keep its original row. */
    default void beforeStage(int position) {
      // A console result keeps every loaded row. Only a paged table needs to pin the original.
    }

    /** Called after staging, reverting, or undo/redo changed staged state. */
    default void afterChange() {
      // Only a paged grid has to keep originals in sync with undo and redo.
    }

    /** Called when all pending edits are discarded or cleared. */
    default void onCleared() {
      // There are no pinned pages to release in an in-memory result.
    }

    /**
     * Applies committed new values (keyed by base position) into the rows held for display.
     *
     * @param reload true when inserts or deletes were committed, so a table tab reads anew
     */
    void applyCommitted(Map<Integer, Map<Integer, Object>> applied, boolean reload);

    /** Whether the cell holds a value a commit wrote here rather than one the server gave. */
    default boolean written(int position, int column) {
      return false;
    }
  }

  /** The tab hosting an editable grid: owns the preview dialog, write outcomes, and guard state. */
  interface Host {
    UUID connectionId();

    Guard.Guarded guarded();

    boolean owns(Target target);

    Preview preview();

    void preview(Preview preview);

    String committedHint();

    String connectionChangedReason(State s);

    /** Optional pre-commit check (such as an open console transaction); true if waiting. */
    default boolean askBeforeCommit(State s, Target target, Runnable then) {
      return false;
    }

    /** Records a commit outcome where the host keeps a log (such as a console's Messages). */
    default void onLogged(ConsoleTab.Level level, String statement, String text) {
      // Table tabs have no separate Messages pane.
    }

    void say(State s, String text);

    void settledFromEdit(State s);
  }

  EditColumns editable; // null while checking or when not editable
  // What the key of the editable's columns is, as the user is told, where they have one.
  String keyName = Keys.PRIMARY_KEY;
  String readOnlyReason; // why the whole grid is read-only; null for MongoDB or editable grids
  Lane.Asked checking; // the in-flight Editable.of call on the write lane, or null
  GridChanges changes; // non-null once editable != null
  Lane.Asked writing; // the in-flight Changes.write call on the write lane, or null
  ConsoleTab.Problem writeProblem; // why the last commit did not succeed, or null
  boolean unknown; // whether a commit's outcome is not known, until one commits or all is dropped
  String committedHint; // shown after Committed until the next edit or refresh/run
  String pasteRefused; // why a paste/clear was refused, cleared on next edit
  Live live; // the tree's connection the rows were read on, which writes them
  String database; // the database then, whose write lane writes them
  final Button.Confirm revertConfirm = new Button.Confirm();

  /**
   * The DML Preview dialog shown before committing changes: the statements formatted in the
   * dialect's colors, the core {@link Changes} to write, and the mapping back to the grid's rows.
   */
  static final class Preview {
    final Target target;
    final Changes changes;
    final List<Changes.Statement> statements;
    final String sql;
    final CodeEditor.State editor = new CodeEditor.State().readOnly(true);
    final Map<List<Object>, List<Integer>> rowsByKey;
    final Map<Integer, Map<Integer, Object>> applied;
    final boolean structural;

    Preview(
        Target target,
        Changes changes,
        List<Changes.Statement> statements,
        Map<List<Object>, List<Integer>> rowsByKey,
        Map<Integer, Map<Integer, Object>> applied,
        boolean structural) {
      this.target = target;
      this.changes = changes;
      this.statements = statements;
      this.sql =
          statements.stream().map(st -> st.preview() + ";").collect(Collectors.joining("\n"));
      this.rowsByKey = rowsByKey;
      this.applied = applied;
      this.structural = structural;
    }

    private static final int LIMIT = 4;

    /** Keep the full SQL in view, even for a large paste. Follow its statement order. */
    El differences(Cells.Moments moments) {
      var items = new ArrayList<Properties.Property>();
      var keys = Changes.keyColumns(changes.columns());
      for (int i = 0; i < statements.size() && items.size() <= LIMIT; i++) {
        var change = statements.get(i).change();
        String number = "#" + (i + 1);
        switch (change) {
          case Change.Update(var row, var edits) -> {
            String name = number;
            if (keys.size() == 1 && Changes.keyed(changes.columns())) {
              int k = keys.getFirst();
              name = column(k) + " = " + text(row.get(k), moments);
            }
            values(items, name, edits, row, moments);
          }
          case Change.Insert(var inserted) -> values(items, number, inserted, null, moments);
          case Change.Delete(var row) -> removed(items, number, keys, row, moments);
        }
      }
      var list = Properties.properties(items.subList(0, Math.min(LIMIT, items.size())), null);
      if (items.size() > LIMIT) {
        list.child(
            Label.label(Label.Variant.MUTED, "More changes in the SQL below").wrapText());
      }
      return list.key("preview-differences");
    }

    private void values(
        List<Properties.Property> items,
        String name,
        Map<Integer, Object> values,
        List<Object> before,
        Cells.Moments moments) {
      if (values.isEmpty()) {
        items.add(Properties.property(name, ValueDiff.inserted("DEFAULT VALUES")));
      }
      for (var entry : values.entrySet()) {
        if (items.size() > LIMIT) {
          break;
        }
        int i = entry.getKey();
        var after = text(entry.getValue(), moments);
        var diff = before == null
            ? ValueDiff.inserted(after)
            : ValueDiff.changed(text(before.get(i), moments), after);
        items.add(Properties.property(name + " · " + column(i), diff));
      }
    }

    private void removed(
        List<Properties.Property> items,
        String number,
        List<Integer> keys,
        List<Object> row,
        Cells.Moments moments) {
      for (int i : keys) {
        if (items.size() > LIMIT) {
          break;
        }
        items.add(Properties.property(
            number + " · " + column(i), ValueDiff.removed(text(row.get(i), moments))));
      }
    }

    private String column(int i) {
      return changes.columns().get(i).name();
    }

    private static String text(Object value, Cells.Moments moments) {
      String shortText = Cells.cell(value, moments);
      return value instanceof String s && Cells.shortened(s) ? shortText + "…" : shortText;
    }
  }

  /** What a discard or cancel-commit question says and the action buttons it adds to Cancel. */
  record DiscardWording(String title, String text, List<El> buttons) {}

  /** Stops any in-flight editability check or write on the write lane. */
  void stop() {
    if (checking != null) {
      checking.cancel();
      checking = null;
    }
    if (writing != null) {
      writing.cancel();
      writing = null;
    }
  }

  /** Whether this grid has staged changes or a modified open cell editor. */
  boolean hasPending(Target t) {
    return changes != null && (!changes.isEmpty() || hasOpenEdit(t));
  }

  /** Number of pending row changes (counting a modified open cell editor as at least 1). */
  int pendingCount(Target t) {
    if (changes == null) {
      return 0;
    }
    int n = changes.count();
    return n == 0 && hasOpenEdit(t) ? 1 : n;
  }

  boolean hasOpenEdit(Target t) {
    var selection = t.selection();
    if (changes == null || !selection.isEditing()) {
      return false;
    }
    int r = selection.editingRow();
    int c = t.layout().column(selection.editingColumn());
    var fields = t.fields();
    if (fields == null || r < 0 || r >= changes.rowCount() || c < 0 || c >= fields.size()) {
      return false;
    }
    long key = changes.key(r);
    if (key >= 0 && !t.rowLoaded((int) key)) {
      return false;
    }
    return !Objects.equals(selection.draft(), changes.cell(r, c));
  }

  /** Discards every pending change, cancels any open editor, and clears write notes. */
  void discard(Target t) {
    t.selection().cancelEdit();
    if (changes != null) {
      changes.clear();
    }
    t.onCleared();
    clearNotes();
    unknown = false;
  }

  boolean acceptsInput() {
    return editable != null && writing == null;
  }

  void clearNotes() {
    writeProblem = null;
    committedHint = null;
    pasteRefused = null;
  }

  /**
   * Decides whether the SQL result {@code o} can be edited, checking cheap guards first and then
   * asking core's {@link Editable#of} on the connection's write lane.
   */
  static void check(State s, ConsoleTab tab, ConsoleTab.Output o) {
    var profile = s.profile(tab.id);
    if (profile == null || !(Language.of(profile.provider()) instanceof Language.Sql)) {
      return; // MongoDB and deleted connections stay as they were
    }
    if (profile.readOnly()) {
      o.edits.readOnlyReason = READ_ONLY_CONNECTION;
      return;
    }
    var provider = profile.provider();
    if (EditableQuery.singleTable(o.statement, provider).isEmpty()) {
      o.edits.readOnlyReason = NOT_SINGLE_TABLE;
      return;
    }
    boolean temp = tab.createdTemporaryTable;
    if (temp && Editable.temporaryTablesShadow(provider)) {
      o.edits.readOnlyReason = TEMP_TABLE_SESSION;
      return;
    }
    if (o.fields.stream().noneMatch(f -> f.origin() != null)) {
      o.edits.readOnlyReason = NOT_EDITABLE_RESULT;
      return;
    }
    // The result is of the session's connection and database, also when it is checked again.
    o.edits.live = tab.sessionLive;
    o.edits.database = tab.database;
    askEditable(s, tab, o, temp, true);
  }

  private static void askEditable(
      State s, ConsoleTab tab, ConsoleTab.Output o, boolean temp, boolean retry) {
    // A session that outlived the tree's connection may be on another server than its writer.
    if (!current(s, tab, o)) {
      o.edits.readOnlyReason = tab.connectionChangedReason(s);
      return;
    }
    var lane = s.catalog.writer(s, tab.id, o.edits.database);
    if (lane == null) {
      o.edits.readOnlyReason = NOT_CONNECTED;
      return;
    }
    var sql = o.statement;
    var fields = o.fields;
    o.edits.checking = lane.ask(
        s.app,
        "check whether result is editable",
        Lane.Priority.VIEW,
        link -> link.editable(sql, fields, temp),
        found -> {
          o.edits.checking = null;
          if (!tab.outputs.contains(o)) {
            return;
          }
          if (found.isEmpty()) {
            o.edits.readOnlyReason = NOT_EDITABLE_RESULT;
          } else {
            o.edits.enable(s, o, found.get());
          }
        },
        error -> {
          o.edits.checking = null;
          if (!tab.outputs.contains(o) || error instanceof InterruptedException) {
            return;
          }
          if (retry && lane.broken()) {
            askEditable(s, tab, o, temp, false);
          } else {
            o.edits.readOnlyReason = CHECK_FAILED;
          }
        });
  }

  /**
   * Whether the grid's connection is still the one it was opened on: one opened again, perhaps to
   * another server, must not take its changes.
   */
  static boolean current(State s, Host host, Target t) {
    // A lost connection keeps its Live until it connects anew, but has no writer meanwhile.
    return t.edits().live != null
        && s.catalog.live(host.connectionId()) == t.edits().live
        && s.catalog.connected(host.connectionId());
  }

  void enable(State s, Target target, Editable metadata) {
    editable = new EditColumns(metadata);
    readOnlyReason = null;
    changes = gridChanges(s, target);
  }

  /** GridChanges keyed by row position in the grid, never by primary key. */
  private static GridChanges gridChanges(State s, Target t) {
    return new GridChanges(new GridChanges.Rows() {
      @Override
      public int count() {
        return t.rowCount();
      }

      @Override
      public long key(int row) {
        return row;
      }

      @Override
      public int place(long key) {
        int total = count();
        return key >= 0 && key < total ? (int) key : -1;
      }

      @Override
      public String cell(int row, int column) {
        var values = t.rowAt(row);
        return values != null ? Cells.cell(values.get(column), Cells.Moments.of(s)) : null;
      }
    });
  }

  /** Base row position for a grid row, or -1 if it is a staged new row or out of range. */
  static int position(GridChanges changes, int gridRow) {
    if (gridRow < 0) {
      return -1;
    }
    if (changes == null) {
      return gridRow;
    }
    long key = changes.key(gridRow);
    return key < 0 ? -1 : (int) key;
  }

  /**
   * The table positions of the first and the last table row in grid rows {@code [top, bottom]},
   * or null where they hold only new rows.
   */
  static int[] positions(GridChanges changes, int top, int bottom) {
    int first = Math.max(0, top);
    int last = Math.min(bottom, changes.rowCount() - 1);
    while (first <= last && changes.key(first) < 0) {
      first++;
    }
    while (last >= first && changes.key(last) < 0) {
      last--;
    }
    return first > last ? null : new int[] {(int) changes.key(first), (int) changes.key(last)};
  }

  /** Whether any cell, new row, or deleted row in the current selection has a pending change. */
  static boolean hasSelectedChanges(Target t) {
    var changes = t.edits().changes;
    return changes != null && t.layout().hasChanges(changes, t.selection());
  }

  /** Reverts changed cells, unmarks deleted rows, and removes new rows in the current selection. */
  static void revertSelection(State s, Target t) {
    var edits = t.edits();
    if (edits.changes == null || edits.writing != null) {
      return;
    }
    t.selection().cancelEdit();
    var selected = t.layout().selected(t.selection());
    var rows = new ArrayList<DataGrid.Range>();
    var cells = new ArrayList<DataGrid.CellValue>();
    var moments = Cells.Moments.of(s);
    for (var change : edits.changes.changes()) {
      int row = edits.changes.rowOf(change.key());
      if (row < 0) {
        continue;
      }
      if (change.kind() == GridChanges.Kind.UPDATE) {
        originals(t, change, row, selected, moments, cells);
      } else if (selected.stream().anyMatch(r -> r.top() <= row && row <= r.bottom())) {
        rows.add(new DataGrid.Range(row, 0, row, DataGrid.Range.ALL));
      }
    }
    // A row revert removes an insert or unmarks a delete with its previous edits intact.
    // Restore only updated cells first, while their grid row numbers are still valid.
    if (!cells.isEmpty()) {
      edits.changes.set(cells);
    }
    if (!rows.isEmpty()) {
      edits.changes.delete(rows);
    }
    if (!cells.isEmpty() || !rows.isEmpty()) {
      t.afterChange();
      if (edits.changes.isEmpty()) {
        edits.writeProblem = null;
      }
    }
  }

  private static void originals(
      Target t,
      GridChanges.Change change,
      int row,
      List<DataGrid.Range> selected,
      Cells.Moments moments,
      List<DataGrid.CellValue> cells) {
    int position = (int) change.key();
    if (!t.rowLoaded(position)) {
      return;
    }
    for (int col : change.values().keySet()) {
      int at = t.layout().place(col);
      if (at >= 0 && selected.stream().anyMatch(r -> r.contains(row, at))) {
        var original = Cells.cell(t.rowAt(position).get(col), moments);
        cells.add(new DataGrid.CellValue(row, col, original));
      }
    }
  }

  /** Reverts all pending changes in this grid. */
  static void revertAll(Target t) {
    var edits = t.edits();
    if (edits.writing != null) {
      return;
    }
    edits.discard(t);
  }

  /**
   * Commit…: commits any open cell editor, runs any host pre-commit check (such as an open console
   * transaction), and then opens the DML Preview dialog.
   */
  static void askCommit(State s, Host host, Target t) {
    var edits = t.edits();
    if (edits.editable == null
        || edits.writing != null
        || s.guard.locked(host.guarded()) != null
        || !current(s, host, t)) {
      return;
    }
    if (!t.selection().commitEdit()) {
      return; // open cell editor rejected its value
    }
    if (edits.changes.isEmpty()) {
      return;
    }
    if (host.askBeforeCommit(s, t, () -> askCommit(s, host, t))) {
      return;
    }
    var profile = s.profile(host.connectionId());
    if (profile == null) {
      return;
    }
    var preview = buildPreview(s, t, profile.provider());
    if (preview == null) {
      return;
    }
    host.preview(preview);
  }

  /** Builds core's {@link Changes} and its {@link Changes.Statement} previews from staged edits. */
  private static Preview buildPreview(State s, Target t, Provider provider) {
    var edits = t.edits();
    var editable = edits.editable.metadata;
    var fields = t.fields();
    var list = new ArrayList<Change>();
    var rowsByKey = new HashMap<List<Object>, List<Integer>>();
    var applied = new LinkedHashMap<Integer, Map<Integer, Object>>();
    var keyCols = edits.editable.key.positions();
    boolean structural = false;
    for (var gc : edits.changes.changes()) {
      switch (gc.kind()) {
        case UPDATE -> {
          int pos = (int) gc.key();
          var padded = t.tableRow(pos);
          var key = keyCols.stream().map(padded::get).toList();
          var copies = rowsByKey.computeIfAbsent(key, k -> new ArrayList<>());
          if (!copies.isEmpty()) {
            edits.writeProblem = repeated(editable);
            return null;
          }
          copies.add(pos);
          var rowNew = new LinkedHashMap<Integer, Object>();
          var values = new TreeMap<Integer, Object>();
          var origRow = t.rowAt(pos);
          int gridRow = edits.changes.rowOf(gc.key());
          for (var entry : gc.values().entrySet()) {
            int resultCol = entry.getKey();
            var col = editable.edited().get(resultCol);
            int tableCol = edits.editable.tableIndex(resultCol);
            var original = origRow.get(resultCol);
            var parsed =
                Cells.parse(fields.get(resultCol), col, entry.getValue(), original, s.zone);
            if (!parsed.valid()) {
              edits.changes.error(gc, resultCol, parsed.error());
              edits.writeProblem =
                  new ConsoleTab.Problem("Invalid value", col.name() + ": " + parsed.error());
              if (gridRow >= 0) {
                t.selection().scrollToRow(gridRow);
              }
              return null;
            }
            if (!Objects.equals(parsed.value(), original)) {
              values.put(tableCol, parsed.value());
            }
            // As the column holds it, which the grid shows until the rows are read again.
            rowNew.put(
                resultCol, inZone(provider.dialect().rows().into(col, parsed.value()), s.zone));
          }
          applied.put(pos, rowNew);
          if (!values.isEmpty()) {
            list.add(new Change.Update(padded, values));
          }
        }
        case DELETE -> {
          int pos = (int) gc.key();
          var padded = t.tableRow(pos);
          var key = keyCols.stream().map(padded::get).toList();
          var copies = rowsByKey.computeIfAbsent(key, k -> new ArrayList<>());
          if (!copies.isEmpty()) {
            edits.writeProblem = repeated(editable);
            return null;
          }
          copies.add(pos);
          list.add(new Change.Delete(padded));
          structural = true;
        }
        case INSERT -> {
          var values = new TreeMap<Integer, Object>();
          int gridRow = edits.changes.rowOf(gc.key());
          for (var entry : gc.values().entrySet()) {
            int resultCol = entry.getKey();
            var col = editable.edited().get(resultCol);
            int tableCol = edits.editable.tableIndex(resultCol);
            var parsed = Cells.parse(fields.get(resultCol), col, entry.getValue(), null, s.zone);
            if (!parsed.valid()) {
              edits.changes.error(gc, resultCol, parsed.error());
              edits.writeProblem =
                  new ConsoleTab.Problem("Invalid value", col.name() + ": " + parsed.error());
              if (gridRow >= 0) {
                t.selection().scrollToRow(gridRow);
              }
              return null;
            }
            values.put(tableCol, parsed.value());
          }
          list.add(new Change.Insert(values));
          structural = true;
        }
      }
    }
    // One Changes for all, checked once, as a paste may stage thousands of rows.
    var core = new Changes(editable.table(), editable.columns(), list);
    var statements = core.statements(provider);
    if (statements.isEmpty()) {
      edits.changes.clear();
      t.onCleared();
      return null;
    }
    return new Preview(t, core, statements, rowsByKey, applied, structural);
  }

  /** The DML Preview dialog while open in the host's window, or null. */
  static El previewDialog(State s, Host host, App<State> app) {
    var p = host.preview();
    if (p == null) {
      return null;
    }
    Theme t = Theme.CURRENT.get();
    var profile = s.profile(host.connectionId());
    var provider = profile == null ? null : profile.provider();
    int n = p.statements.size();
    var table =
        provider == null ? p.changes.table().name() : Rows.qualified(provider, p.changes.table());
    var summary = (n == 1 ? "1 statement" : n + " statements") + " will run in one transaction on "
        + table + ".";
    // An update or delete checks its row again, a new row cannot: it may be there already.
    boolean unsure = p.target.edits().unknown
        && p.changes.changes().stream().anyMatch(Change.Insert.class::isInstance);
    if (unsure) {
      summary += " " + INSERT_UNSURE;
    }
    El code = CodeEditor.embedded(CodeEditor.codeEditor(
            app, p.sql, p.editor, provider == null ? null : Syntax.of(provider), null)
        .key("preview-sql")
        .label("SQL preview"));
    El content = col()
        // Statements are long and the editor does not wrap them.
        .w(2 * ConnectionDialog.width())
        .gap(t.space().m())
        .child(Label.label(
                Label.Variant.STRONG,
                connectionName(s, host) + " · "
                    + p.changes.table().container().database().name())
            .key("preview-target")
            .wrapText())
        .child(Label.label(summary).wrapText())
        .child(p.differences(Cells.Moments.of(s)))
        .child(code.h(Math.min(10, Math.max(3, n + 1)) * t.size().control()).wFull());
    content.style().maxWidth = Len.percent(1);
    El commit = button(PRIMARY, "Commit", () -> commitPreview(s, host)).key("preview-commit");
    El cancel =
        button(SECONDARY, ConsoleTab.CANCEL_BUTTON, () -> host.preview(null)).key("preview-cancel");
    return Dialog.dialog(
            "DML Preview",
            content,
            List.of(cancel, commit),
            () -> host.preview(null),
            // Where rows may be inserted twice, Enter does not commit: Commit is pressed.
            unsure ? Dialog.options() : Dialog.options().defaultButton(commit))
        .key("dml-preview");
  }

  /** Runs {@link Changes#write} on the write lane once the user confirms Commit in the preview. */
  static void commitPreview(State s, Host host) {
    var p = host.preview();
    if (p == null) {
      return;
    }
    host.preview(null);
    var t = p.target;
    var edits = t.edits();
    if (!host.owns(t) || edits.writing != null || !current(s, host, t)) {
      return;
    }
    var lane = s.catalog.writer(s, host.connectionId(), edits.database);
    if (lane == null) {
      edits.writeProblem = new ConsoleTab.Problem(
          "Not connected",
          "Reconnect " + connectionName(s, host) + " in Workspace before committing changes.");
      return;
    }
    edits.clearNotes();
    var changes = p.changes;
    var live = edits.live;
    edits.writing = lane.ask(
        s.app,
        "commit changes to " + changes.table().name(),
        Lane.Priority.VIEW,
        link -> link.write(changes),
        outcome -> {
          edits.writing = null;
          if (!host.owns(t)) {
            return;
          }
          handleOutcome(s, host, p, outcome);
          host.settledFromEdit(s);
        },
        error -> {
          edits.writing = null;
          if (!host.owns(t)) {
            return;
          }
          if (error instanceof InterruptedException) {
            // Only a lane that closed gives one up here; a cancel by the user delivers nothing.
            edits.unknown = true;
            edits.writeProblem = new ConsoleTab.Problem(
                ConsoleTab.UNSURE,
                "The commit was given up as its connection closed: whether the changes took"
                    + " effect is not known. Check the data; your changes are kept.");
          } else {
            handleFailure(s, host, t, live, lane, error);
          }
          host.settledFromEdit(s);
        });
  }

  private static void handleOutcome(State s, Host host, Preview p, Changes.Outcome outcome) {
    var t = p.target;
    var edits = t.edits();
    switch (outcome) {
      case Changes.Outcome.Committed committed -> {
        t.applyCommitted(p.applied, p.structural);
        edits.changes.clear();
        t.onCleared();
        edits.writeProblem = null;
        edits.unknown = false;
        edits.committedHint = host.committedHint();
        int n = p.statements.size();
        host.onLogged(
            ConsoleTab.Level.RAN,
            "Commit " + ConsoleTab.rows(n) + " to " + p.changes.table().name(),
            ConsoleTab.rows(n) + ConsoleTab.CHANGED);
        host.say(s, "Committed");
      }
      case Changes.Outcome.Missed(var change, var rows) -> {
        String why = missed(edits, p.changes, rows);
        markMissed(t, p, change, why);
        edits.writeProblem = new ConsoleTab.Problem(
            "Changes not committed", why + ". Nothing was written; your changes are kept.");
        host.onLogged(
            ConsoleTab.Level.ERROR,
            "Commit to " + p.changes.table().name(),
            "Not committed: " + why);
      }
      case Changes.Outcome.Refused refused -> {
        String why = "The changes could not be written safely in one transaction (for example, a"
            + " non-transactional table engine, inherited tables, or a timestamp in a repeated"
            + " hour). Nothing was written; your changes are kept.";
        edits.writeProblem = new ConsoleTab.Problem("Changes refused", why);
        host.onLogged(ConsoleTab.Level.ERROR, "Commit to " + p.changes.table().name(), "Refused");
      }
    }
  }

  // Why two staged rows are refused: one row shown twice, or rows that only a key could tell apart.
  private static ConsoleTab.Problem repeated(Editable editable) {
    return Changes.keyed(editable.columns())
        ? new ConsoleTab.Problem("Row shown twice", REPEATED_ROW)
        : new ConsoleTab.Problem("Identical rows", IDENTICAL_ROWS);
  }

  // Why a change met not exactly one row.
  private static String missed(ResultEdits edits, Changes changes, long rows) {
    if (rows == 0) {
      return "Row changed or was deleted on the server since it was read";
    }
    if (!Changes.keyed(changes.columns())) {
      return "The row's original values matched more than one row on the server";
    }
    var name = edits.keyName;
    return Character.toUpperCase(name.charAt(0)) + name.substring(1)
        + " matched more than one row on the server";
  }

  private static void markMissed(Target t, Preview p, Change change, String message) {
    List<Object> row;
    boolean update;
    switch (change) {
      case Change.Update(var r, var _) -> {
        row = r;
        update = true;
      }
      case Change.Delete(var r) -> {
        row = r;
        update = false;
      }
      case Change.Insert _ -> {
        return;
      }
    }
    var edits = t.edits();
    var key = Changes.keyColumns(p.changes.columns()).stream().map(row::get).toList();
    var positions = p.rowsByKey.getOrDefault(key, List.of());
    int first = -1;
    for (int pos : positions) {
      int gridRow = edits.changes.rowOf(pos);
      if (gridRow < 0) {
        continue;
      }
      if (first < 0) {
        first = gridRow;
      }
      if (update) {
        var editedCols = p.applied.getOrDefault(pos, Map.of());
        for (int col : editedCols.keySet()) {
          edits.changes.error(gridRow, col, message);
        }
      }
    }
    if (first >= 0) {
      t.selection().scrollToRow(first);
    }
  }

  // A moment the server gave no text of, in the zone, so that database time shows it there too.
  private static Object inZone(Object value, ZoneId zone) {
    return value instanceof OffsetDateTime moment
        ? moment.atZoneSameInstant(zone).toOffsetDateTime()
        : value;
  }

  private static void handleFailure(
      State s, Host host, Target t, Live live, Lane lane, Exception error) {
    var edits = t.edits();
    if (error instanceof QueryException qe && qe.connectionLost()) {
      String detail = scrubbed(live, qe.detail());
      String body = "The connection was lost while committing changes: whether the commit took"
          + " effect is not known. Check the data before committing again; your changes are kept.";
      if (!detail.isEmpty()) {
        body += "\n" + detail;
      }
      edits.unknown = true;
      edits.writeProblem = new ConsoleTab.Problem(ConsoleTab.UNSURE, body);
      host.onLogged(ConsoleTab.Level.ERROR, COMMIT_CHANGES, "Outcome not known: connection lost");
      return;
    }
    String title;
    String detail;
    if (error instanceof QueryException qe) {
      title = switch (qe.failure()) {
        case ACCESS_DENIED -> "Access denied";
        case NOT_FOUND -> "Table not found";
        case CANCELLED -> ConsoleTab.CANCELLED_TEXT;
        default -> "Commit failed";
      };
      detail = scrubbed(live, qe.detail());
    } else if (error instanceof ConnectionException ce) {
      var profile = s.profile(host.connectionId());
      title = Words.title(ce.failure());
      detail = profile == null
          ? scrubbed(live, ce.detail())
          : Words.note(ce.failure(), profile, true, lane.connectTimeout());
    } else {
      title = "Commit failed";
      detail = scrubbed(live, State.messageOf(error));
    }
    String text = detail.isEmpty()
        ? "Nothing was written; your changes are kept."
        : detail + "\nNothing was written; your changes are kept.";
    edits.writeProblem = new ConsoleTab.Problem(title, text);
    host.onLogged(ConsoleTab.Level.ERROR, COMMIT_CHANGES, title);
  }

  /** Cancels an in-flight write on the write lane; changes stay and outcome is marked unknown. */
  static void cancelWrite(State s, Host host, Target t) {
    var edits = t.edits();
    if (edits.writing == null) {
      return;
    }
    edits.writing.cancel();
    edits.writing = null;
    edits.unknown = true;
    edits.writeProblem = new ConsoleTab.Problem(
        ConsoleTab.UNSURE,
        "The commit was cancelled: if the server had already begun committing, whether the changes"
            + " took effect is not known. Check the data; your changes are kept.");
    host.onLogged(ConsoleTab.Level.WARNING, COMMIT_CHANGES, ConsoleTab.CANCELLED_TEXT);
    host.settledFromEdit(s);
  }

  // Shared UI helpers for ResultsArea, TableTab, and ConsoleView

  /** Callout showing why the last commit did not succeed, with Dismiss; null when none. */
  static El writeProblemCallout(ResultEdits edits) {
    if (edits.writeProblem == null) {
      return null;
    }
    Theme t = Theme.CURRENT.get();
    return col()
        .padding(t.space().s())
        .shrink(0)
        .child(Callout.callout(
                Callout.Kind.DANGER,
                edits.writeProblem.title(),
                Callout.options()
                    .text(edits.writeProblem.text())
                    .onClose(() -> edits.writeProblem = null))
            .key("write-problem"));
  }

  /**
   * Whether a grid's edit actions take a line of their own: while there is something to commit,
   * an open cell editor's text too, as a status line has no room for them beside its texts.
   */
  boolean barShown(Target t) {
    return pendingCount(t) > 0 || writing != null;
  }

  /** Adds the edit actions to {@code content} on their line, above its footer. */
  static void addBar(El content, List<El> actions) {
    Theme t = Theme.CURRENT.get();
    content
        .child(Divider.divider())
        .child(row()
            .key("edit-bar")
            .padding(t.space().s(), t.space().xl())
            .gap(t.space().s())
            .align(Style.Align.CENTER)
            .shrink(0)
            .children(actions.toArray(El[]::new)));
  }

  /**
   * Edit status, pending count badge, Revert and Commit… controls for an editable SQL grid: the
   * status, as why a cell is read-only, goes to {@code status}; the pending
   * count, the buttons and a running commit's progress go to {@code actions}, which may be the same
   * list, or null for none.
   */
  static void editControls(State s, Host host, Target target, List<El> status, List<El> actions) {
    var edits = target.edits();
    if (edits.writing != null) {
      // Beside Cancel where the actions have a line of their own: a narrow status line has no
      // room for it beside the paging and a read's progress.
      var line = actions != null ? actions : status;
      line.add(Progress.spinner().label("Committing"));
      line.add(Label.label(Label.Variant.MUTED, "Committing…").key("edit-status"));
      if (actions != null) {
        actions.add(button(
                SECONDARY,
                ConsoleTab.CANCEL_BUTTON,
                () -> cancelWrite(s, host, target),
                Button.options().tone(Button.Tone.DANGER))
            .key("cancel-write"));
      }
      return;
    }
    boolean current = current(s, host, target);
    String why = edits.editable != null && !current
        ? host.connectionChangedReason(s)
        : editStatus(s, host, target);
    if (why != null) {
      // The line is short; the whole reason, as how to add an offset, shows on hover.
      status.add(Tooltip.whenShortened(
          Label.label(Label.Variant.MUTED, why).key("edit-status").ellipsis(), why));
    }
    if (edits.editable == null || actions == null) {
      return;
    }
    int count = edits.changes.count();
    if (count > 0) {
      actions.add(Badge.badge(
              count == 1 ? "1 change" : count + " changes",
              Badge.options().toolbar().kind(Badge.Kind.WARNING))
          .key("pending-changes"));
    }
    boolean locked = s.guard.locked(host.guarded()) != null;
    boolean selectedChanges = count > 0 && hasSelectedChanges(target);
    actions.add(Button.icon(
            SECONDARY,
            Symbol.ARROW_UNDO,
            "Revert selection",
            selectedChanges && !locked ? () -> revertSelection(s, target) : null)
        .key("revert-selection"));
    actions.add(Tooltip.tooltip(
        button(
                SECONDARY,
                "Revert all",
                (count > 0 || edits.hasOpenEdit(target)) && !locked
                    ? () -> revertAll(target)
                    : null,
                Button.options().confirm(edits.revertConfirm, "Revert all?"))
            .key("revert-all"),
        "Revert all pending changes"));
    boolean canCommit = (count > 0 || target.selection().isEditing()) && !locked && current;
    actions.add(button(PRIMARY, "Commit…", canCommit ? () -> askCommit(s, host, target) : null)
        .key("commit-changes"));
  }

  private static String editStatus(State s, Host host, Target target) {
    var edits = target.edits();
    if (edits.pasteRefused != null) {
      return edits.pasteRefused;
    }
    if (edits.editable != null) {
      String cellReason = GridInput.readOnlyReason(target);
      if (cellReason != null) {
        return cellReason;
      }
      return edits.committedHint;
    }
    var reason = edits.readOnlyReason;
    // Whether it is connected may have changed since the result was checked.
    return NOT_CONNECTED.equals(reason) || CONNECTION_CHANGED.equals(reason)
        ? host.connectionChangedReason(s)
        : reason;
  }

  /**
   * Wires a grid column to staged values, editability, nullability, warning icons, and muted
   * {@code DEFAULT} placeholders on unset cells of staged new rows.
   */
  static DataGrid.Column editedColumn(
      Target target,
      DataGrid.Column col,
      int at,
      BooleanSupplier free,
      boolean markKey,
      Cells.Moments moments) {
    var field = target.fields().get(at);
    var edits = target.edits();
    var changes = edits.changes;
    var column = edits.editable.column(at);
    col = col.cell(changes.cell(at));
    if (markKey && column != null && column.keyPosition() > 0) {
      col = col.icon(Symbol.KEY, Icon.Variant.WARNING);
    }
    if (column != null && field.kind() != Kind.BINARY) {
      col = col.editable(row -> free.getAsBoolean() && GridInput.editable(target, row, at));
      if (column.nullable()) {
        col = col.nullable();
      }
    }
    if (field.kind() == Kind.TEXT || field.kind() == Kind.JSON || field.kind() == Kind.OTHER) {
      col = col.cellIcon(row -> Cells.icon(asRead(target, row, at)));
    }
    if (field.kind() == Kind.DATE_TIME_ZONED) {
      col = col.cellTooltip(row -> moments.other(asRead(target, row, at)));
    }
    return changes.isEmpty() ? col : withDefaults(col, changes, at);
  }

  private static DataGrid.Column withDefaults(DataGrid.Column col, GridChanges changes, int at) {
    Theme theme = Theme.CURRENT.get();
    Theme.TextStyle style = col.mono() ? theme.type().mono() : theme.type().body();
    return col.view(row -> changes.hasValue(row, at)
        ? null
        : El.text("DEFAULT")
            .font(style.font().get())
            .fontSize(style.size())
            .color(theme.text().muted())
            .ellipsis()
            .minSize(0, 0));
  }

  // The value the server gave of a cell that shows it unchanged; null for any other cell.
  private static Object asRead(Target target, int row, int at) {
    var changes = target.edits().changes;
    int pos = position(changes, row);
    if (pos < 0
        || !target.rowLoaded(pos)
        || target.written(pos, at)
        || !changes.isEmpty() && changes.cellStatus(row, at) != DataGrid.Status.UNCHANGED) {
      return null;
    }
    var values = target.rowAt(pos);
    return values != null ? values.get(at) : null;
  }

  /**
   * Wires a {@link DataGrid.Options} to staged changes, undo/redo, commit, paste, and optionally
   * row insert and delete handlers.
   */
  static void configureGrid(
      State s, Target target, DataGrid.Options options, BooleanSupplier free, boolean rowEdits) {
    var changes = target.edits().changes;
    options
        .changes(changes)
        .history(
            historyStep(target, free, changes::canUndo, changes::undo),
            historyStep(target, free, changes::canRedo, changes::redo))
        .onCommit((row, col, value) -> free.getAsBoolean()
            ? GridInput.commitCell(s, target, row, col, value)
            : "Not now: wait until what runs is done")
        .onPaste(cells -> {
          if (free.getAsBoolean()) {
            GridInput.pasteCells(s, target, cells);
          }
        });
    if (rowEdits && free.getAsBoolean()) {
      options.onInsertRow(after -> {
        if (free.getAsBoolean()) {
          GridInput.insertRow(target, after);
        }
      });
      options.onDeleteRows(ranges -> {
        if (free.getAsBoolean()) {
          GridInput.deleteRows(target, ranges);
        }
      });
    }
  }

  private static Runnable historyStep(
      Target target, BooleanSupplier free, BooleanSupplier available, Runnable change) {
    return () -> {
      if (free.getAsBoolean() && available.getAsBoolean()) {
        change.run();
        target.afterChange();
      }
    };
  }

  /** Wording and action buttons for the Discard / Cancel commit question dialog. */
  static DiscardWording discardWording(
      String name,
      String before,
      boolean writing,
      int count,
      boolean unsure,
      Runnable onCancelCommit,
      Runnable onDiscard) {
    if (writing) {
      return new DiscardWording(
          "Waiting for changes to commit",
          "Changes are being committed on " + name + ". Wait until the commit finishes, or"
              + " cancel it: whether it took effect is then not known, and the changes stay.",
          List.of(button(
                  SECONDARY,
                  "Cancel commit",
                  onCancelCommit,
                  Button.options().tone(Button.Tone.DANGER))
              .key("answer-cancel-commit")));
    }
    String changes = count == 1 ? "1 change" : count + " changes";
    return new DiscardWording(
        "Discard " + changes + "?",
        name + " has " + (count == 1 ? "1 uncommitted change" : count + " uncommitted changes")
            + ". Discard " + (count == 1 ? "it" : "them") + " before " + before + "?"
            + (unsure
                ? " Whether the last commit took effect is not known: discarding drops the changes"
                    + " here and undoes nothing on the server."
                : ""),
        List.of(button(PRIMARY, "Discard", onDiscard, Button.options().tone(Button.Tone.DANGER))
            .key("answer-discard")));
  }

  /** Complete Discard / Cancel commit question dialog for a tab that has no console transaction. */
  static El discardDialog(
      String name,
      String before,
      boolean writing,
      int count,
      boolean unsure,
      Runnable onCancel,
      Runnable onCancelCommit,
      Runnable onDiscard) {
    Theme t = Theme.CURRENT.get();
    var wording = discardWording(name, before, writing, count, unsure, onCancelCommit, onDiscard);
    var buttons = new ArrayList<El>();
    buttons.add(button(SECONDARY, ConsoleTab.CANCEL_BUTTON, onCancel).key("answer-cancel"));
    buttons.addAll(wording.buttons());
    El content = col()
        .w(ConnectionDialog.width())
        .gap(t.space().m())
        .child(Label.label(wording.text()).wrapText())
        .child(
            writing
                ? row()
                    .gap(t.space().s())
                    .align(Style.Align.CENTER)
                    .child(Progress.spinner().label("Waiting"))
                    .child(Label.label(Label.Variant.MUTED, "Waiting for the server…"))
                : null);
    return Dialog.dialog(wording.title(), content, buttons, onCancel).key("transaction-question");
  }

  // The write lane signs in with the tree's password, which its messages are checked against.
  private static String scrubbed(Live live, String text) {
    return text == null || text.isEmpty() ? "" : CatalogTree.words(live, text);
  }

  private static String connectionName(State s, Host host) {
    ConnectionProfile profile = s.profile(host.connectionId());
    return profile == null ? "the connection" : State.name(profile);
  }
}
