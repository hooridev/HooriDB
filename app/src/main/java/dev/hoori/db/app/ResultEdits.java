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
import dev.hoori.db.core.data.Binary;
import dev.hoori.db.core.data.Change;
import dev.hoori.db.core.data.Changes;
import dev.hoori.db.core.data.Cut;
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
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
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
  static final String UNLOADED_PASTE = "Scroll to load all target rows before pasting or clearing";
  static final String UNLOADED_DELETE = "Scroll to load all target rows before deleting";
  private static final String UNKEYED_DELETE = "Row cannot be deleted: ";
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
      var editable = edits().editable;
      var resultRow = rowAt(position);
      var padded = new Object[editable.columns().size()];
      Arrays.fill(padded, Missing.FIELD);
      var fields = fields();
      for (int f = 0; f < fields.size(); f++) {
        var col = editable.edited().get(f);
        if (col != null) {
          padded[editable.columns().indexOf(col)] = resultRow.get(f);
        }
      }
      return Collections.unmodifiableList(Arrays.asList(padded));
    }

    /** Called before staging an edit or delete on base {@code position}, to keep its original row. */
    default void beforeStage(State s, int position) {}

    /** Called after staging, reverting, or undo/redo changed staged state. */
    default void afterChange() {}

    /** Called when all pending edits are discarded or cleared. */
    default void onCleared() {}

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
    default void onLogged(ConsoleTab.Level level, String statement, String text) {}

    void say(State s, String text);

    void settledFromEdit(State s);
  }

  Editable editable; // null while checking or when not editable
  // What the key of the editable's columns is, as the user is told, where they have one.
  String keyName = Keys.PRIMARY_KEY;
  String readOnlyReason; // why the whole grid is read-only; null for MongoDB or editable grids
  Lane.Asked checking; // the in-flight Editable.of call on the write lane, or null
  GridChanges changes; // non-null once editable != null
  Lane.Asked writing; // the in-flight Changes.write call on the write lane, or null
  // shortcut: the steps undo and redo may take, counted since the history was last forgotten, as
  // GridChanges cannot drop its history alone (rethinkj/ui#529); a rebuilt one would renumber its
  // new rows and lose the edits under deletion marks.
  int undoable;
  int redoable;
  // shortcut: counts the changes of what is staged, which a selection's summary keys on, as
  // GridChanges keeps its own revision to itself (rethinkj/ui#968); drop it once the kit shows it.
  int revision;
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
          case Change.Update update -> {
            String name = number;
            if (keys.size() == 1 && Changes.keyed(changes.columns())) {
              int k = keys.getFirst();
              name = column(k) + " = " + text(update.row().get(k), moments);
            }
            values(items, name, update.values(), update.row(), moments);
          }
          case Change.Insert insert -> values(items, number, insert.values(), null, moments);
          case Change.Delete delete -> removed(items, number, keys, delete.row(), moments);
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
    return pendingCount(t) > 0;
  }

  /** Number of pending row changes (counting a modified open cell editor as at least 1). */
  int pendingCount(Target t) {
    if (changes == null) {
      return 0;
    }
    int n = changes.count();
    return n > 0 ? n : (hasOpenEdit(t) ? 1 : 0);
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
      forgetHistory();
    }
    t.onCleared();
    writeProblem = null;
    unknown = false;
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
            o.edits.editable = found.get();
            o.edits.readOnlyReason = null;
            o.edits.changes = gridChanges(s, o);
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

  /** GridChanges keyed by row position in the grid, never by primary key. */
  static GridChanges gridChanges(State s, Target t) {
    t.edits().forgetHistory();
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

  /** Runs a change of the staged edits, counting it as a step of the history where it made one. */
  private static void step(ResultEdits edits, Runnable change) {
    var before = edits.changes.changes();
    change.run();
    if (!before.equals(edits.changes.changes())) { // a step always changes what is staged
      edits.undoable++;
      edits.redoable = 0;
      edits.revision++;
    }
  }

  /** Forgets the undo and redo steps, which stay in the kit but are no longer taken. */
  void forgetHistory() {
    undoable = 0;
    redoable = 0;
    revision++; // with every clear of what is staged, and after a commit changed the rows
  }

  /** Whether undo or redo may take a step. */
  boolean hasHistory() {
    return undoable > 0 || redoable > 0;
  }

  /** Base row position for a grid row, or -1 if it is a staged new row or out of range. */
  static int position(GridChanges changes, int gridRow) {
    if (gridRow < 0) {
      return -1;
    }
    if (changes == null) {
      return gridRow;
    }
    // The key alone, which is the row where nothing is staged: isEmpty() counts every change.
    long key = changes.key(gridRow);
    return key < 0 ? -1 : (int) key;
  }

  /** Total rows shown in the grid, including staged new rows. */
  static int gridRowCount(Target t) {
    var changes = t.edits().changes;
    return changes == null || changes.isEmpty() ? t.rowCount() : changes.rowCount();
  }

  // shortcut: GridChanges cannot tell an unset cell of a new row from an explicit NULL per cell;
  // snapshot which columns each INSERT sets once per build (rethinkj/ui#530).
  static Map<Long, Set<Integer>> insertedColumns(GridChanges changes) {
    if (changes == null || changes.isEmpty()) {
      return Map.of();
    }
    Map<Long, Set<Integer>> set = null;
    for (var change : changes.changes()) {
      if (change.kind() == GridChanges.Kind.INSERT) {
        if (set == null) {
          set = new HashMap<>();
        }
        set.put(change.key(), change.values().keySet());
      }
    }
    return set == null ? Map.of() : set;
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

  /** Whether any non-new row in grid row range {@code [gridTop, gridBottom]} is unloaded. */
  static boolean rangeUnloadedGrid(Target t, int gridTop, int gridBottom) {
    var changes = t.edits().changes;
    if (changes == null || changes.isEmpty()) {
      return t.rangeUnloaded(gridTop, gridBottom);
    }
    if (gridTop < 0 || gridBottom < gridTop) {
      return false;
    }
    if (gridBottom >= changes.rowCount()) {
      return true;
    }
    var at = positions(changes, gridTop, gridBottom);
    return at != null && t.rangeUnloaded(at[0], at[1]);
  }

  /** Whether cell ({@code gridRow}, {@code col}) in an editable grid can be edited. */
  static boolean cellEditable(Target t, int gridRow, int col) {
    var edits = t.edits();
    var fields = t.fields();
    if (edits.editable == null
        || edits.writing != null
        || fields == null
        || gridRow < 0
        || col < 0
        || col >= fields.size()) {
      return false;
    }
    var column = edits.editable.edited().get(col);
    if (column == null || fields.get(col).kind() == Kind.BINARY) {
      return false;
    }
    var changes = edits.changes;
    if (changes != null && !changes.isEmpty()) {
      var status = changes.rowStatus(gridRow);
      if (status == DataGrid.Status.DELETED) {
        return false;
      }
      if (status == DataGrid.Status.NEW) {
        return true;
      }
    }
    int pos = position(changes, gridRow);
    if (pos < 0 || !t.rowLoaded(pos)) {
      return false;
    }
    var values = t.rowAt(pos);
    if (values == null || !wholeForEdit(values.get(col))) {
      return false;
    }
    return Changes.names(edits.editable.columns(), t.tableRow(pos));
  }

  /** Whether the original value is whole and not shortened by display preview. */
  private static boolean wholeForEdit(Object value) {
    return Cells.whole(value) && !(value instanceof String str && Cells.shortened(str));
  }

  /**
   * Why the selected cell in an editable grid cannot be edited, or null if it can (or if no loaded
   * cell is selected).
   */
  static String cellReadOnlyReason(Target t) {
    var edits = t.edits();
    if (edits.editable == null) {
      return null;
    }
    var selection = t.selection();
    int row = selection.row();
    int col = t.layout().column(selection.column());
    var fields = t.fields();
    if (fields == null || row < 0 || row >= gridRowCount(t) || col < 0 || col >= fields.size()) {
      return null;
    }
    var changes = edits.changes;
    boolean isNew = changes != null && !changes.isEmpty() && changes.isNew(row);
    int pos = isNew ? -1 : position(changes, row);
    if (!isNew && (pos < 0 || !t.rowLoaded(pos))) {
      return null;
    }
    if (!isNew
        && changes != null
        && !changes.isEmpty()
        && changes.rowStatus(row) == DataGrid.Status.DELETED) {
      return "Row read-only: marked for deletion";
    }
    var field = fields.get(col);
    var column = edits.editable.edited().get(col);
    if (column == null) {
      var origin = field.origin();
      if (origin == null) {
        return "Cell read-only: expression or computed column";
      }
      long occurrences =
          fields.stream().map(Field::origin).filter(origin::equals).count();
      if (occurrences > 1) {
        return "Cell read-only: repeated column";
      }
      var type = field.type().toLowerCase(Locale.ROOT);
      if (type.startsWith("timestamp")) {
        return "Cell read-only: timestamp column";
      }
      if (type.startsWith("float")) {
        return "Cell read-only: float column, shown with six digits";
      }
      return "Cell read-only: column cannot be edited here";
    }
    if (field.kind() == Kind.BINARY) {
      return "Cell read-only: binary values cannot be edited here";
    }
    if (isNew) {
      return null;
    }
    var values = t.rowAt(pos);
    if (values == null) {
      return null;
    }
    var value = values.get(col);
    if (value instanceof Cut || value instanceof Binary b && b.cut()) {
      return "Cell read-only: value cut short";
    }
    if (value instanceof String str && Cells.shortened(str)) {
      return "Cell read-only: long value shown in part";
    }
    if (!Changes.names(edits.editable.columns(), t.tableRow(pos))) {
      return "Row read-only: " + unnamed(edits);
    }
    return null;
  }

  /** Stages a single edited cell after validating against its column type and nullability. */
  static String commitCell(State s, Target t, int gridRow, int col, String value) {
    if (!cellEditable(t, gridRow, col)) {
      return "This cell is read-only";
    }
    var edits = t.edits();
    var field = t.fields().get(col);
    var column = edits.editable.edited().get(col);
    long key = edits.changes.key(gridRow);
    boolean isNew = key < 0;
    var original = isNew ? null : t.rowAt((int) key).get(col);
    var parsed = Cells.parse(field, column, value, original, s.zone);
    if (!parsed.valid()) {
      return parsed.error();
    }
    // Keep GridChanges and core Changes in agreement when a different spelling parses to the
    // original value (e.g. "+5" vs "5").
    String stored = staged(field, parsed.value(), original, value, Cells.Moments.of(s));
    edits.committedHint = null;
    edits.pasteRefused = null;
    edits.writeProblem = null;
    if (!isNew) {
      t.beforeStage(s, (int) key);
    }
    step(edits, () -> edits.changes.set(gridRow, col, stored));
    t.afterChange();
    return null;
  }

  /**
   * The text a valid edit is staged as: the original's where it parses to the original value, so
   * that the grid and core agree that nothing changed; a moment in the zone with its offset, also in
   * database time, as the server gave no text of it, and so that a later change of the zone does
   * not move it; else as typed.
   */
  static String staged(
      Field field, Object value, Object original, String text, Cells.Moments moments) {
    if (Objects.equals(value, original)) {
      return Cells.cell(value, moments);
    }
    return field.kind() == Kind.DATE_TIME_ZONED && value instanceof OffsetDateTime moment
        ? Cells.moment(moment, moments.zone())
        : text;
  }

  /**
   * Intercepts Delete, Ctrl+0, Ctrl+V and Shift+Insert before the kit's handler when rows are not
   * all loaded (workaround for rethinkj/ui#495) so unloaded target rows are never skipped silently.
   */
  static boolean rejectUnloadedKey(App<State> app, Target t, Key k) {
    var edits = t.edits();
    if (!t.hasUnloaded()
        || edits.editable == null
        || edits.writing != null
        || t.selection().isEditing()) {
      return false;
    }
    int mods = k.modifiers();
    String name = k.name();
    boolean clear = mods == 0 && name.equals("Delete")
        || mods == Key.CONTROL && (name.equals("0") || name.equals("Numpad0"));
    boolean paste =
        mods == Key.CONTROL && name.equals("V") || mods == Key.SHIFT && name.equals("Insert");
    if (!clear && !paste) {
      return false;
    }
    boolean reachesUnloaded = selectionReachesUnloaded(t);
    if (!reachesUnloaded && paste) {
      var parsed = DataGrid.parseText(app.clipboard().read());
      if (parsed.size() > 1 || parsed.size() == 1 && parsed.getFirst().size() > 1) {
        int top = t.selection().row();
        int bottom = Math.min(top + parsed.size() - 1, gridRowCount(t) - 1);
        if (top >= 0 && bottom >= top && rangeUnloadedGrid(t, top, bottom)) {
          reachesUnloaded = true;
        }
      }
    }
    if (reachesUnloaded) {
      edits.pasteRefused = UNLOADED_PASTE;
      return true;
    }
    return false;
  }

  /** Stages pasted or cleared cells, refusing if the selection reaches unloaded rows. */
  static void pasteCells(State s, Target t, List<DataGrid.CellValue> cells) {
    var edits = t.edits();
    if (edits.editable == null || edits.writing != null) {
      return;
    }
    if (t.hasUnloaded() && selectionReachesUnloaded(t)) {
      edits.pasteRefused = UNLOADED_PASTE;
      return;
    }
    var fields = t.fields();
    var valid = new ArrayList<DataGrid.CellValue>(cells.size());
    String leftOut = null;
    for (var cell : cells) {
      if (!cellEditable(t, cell.row(), cell.column())) {
        continue;
      }
      var field = fields.get(cell.column());
      var column = edits.editable.edited().get(cell.column());
      long key = edits.changes.key(cell.row());
      boolean isNew = key < 0;
      var original = isNew ? null : t.rowAt((int) key).get(cell.column());
      var parsed = Cells.parse(field, column, cell.value(), original, s.zone);
      if (parsed.valid()) {
        String stored = staged(field, parsed.value(), original, cell.value(), Cells.Moments.of(s));
        valid.add(new DataGrid.CellValue(cell.row(), cell.column(), stored));
      } else if (leftOut == null) {
        leftOut = "A pasted value was left out: " + parsed.error();
      }
    }
    edits.pasteRefused = leftOut;
    if (!valid.isEmpty()) {
      edits.committedHint = null;
      edits.writeProblem = null;
      for (var cell : valid) {
        long key = edits.changes.key(cell.row());
        if (key >= 0) {
          t.beforeStage(s, (int) key);
        }
      }
      step(edits, () -> edits.changes.set(valid));
      t.afterChange();
    }
  }

  /** Stages an empty new row after grid row {@code after} (-1 for a new first row). */
  static void insertRow(Target t, int after) {
    var edits = t.edits();
    if (edits.editable == null || edits.writing != null) {
      return;
    }
    edits.committedHint = null;
    edits.pasteRefused = null;
    edits.writeProblem = null;
    step(edits, () -> edits.changes.insert(after));
    t.afterChange();
  }

  /**
   * Marks rows in {@code ranges} for deletion (or unmarks / removes new rows), refusing if any
   * range reaches an unloaded row or a row whose primary key cannot name it.
   */
  static void deleteRows(State s, Target t, List<DataGrid.Range> ranges) {
    var edits = t.edits();
    if (edits.editable == null || edits.writing != null || ranges.isEmpty()) {
      return;
    }
    var changes = edits.changes;
    int gridCount = changes.rowCount();
    for (var range : ranges) {
      int top = Math.max(0, range.top());
      int bottom = Math.min(range.bottom(), gridCount - 1);
      if (top <= bottom && rangeUnloadedGrid(t, top, bottom)) {
        edits.pasteRefused = UNLOADED_DELETE;
        return;
      }
    }
    var positions = new ArrayList<Integer>();
    for (var range : ranges) {
      int top = Math.max(0, range.top());
      int bottom = Math.min(range.bottom(), gridCount - 1);
      for (int r = top; r <= bottom; r++) {
        long key = changes.key(r);
        if (key >= 0) {
          int pos = (int) key;
          if (!Changes.names(edits.editable.columns(), t.tableRow(pos))) {
            edits.pasteRefused = UNKEYED_DELETE + unnamed(edits);
            return;
          }
          positions.add(pos);
        }
      }
    }
    for (int pos : positions) {
      t.beforeStage(s, pos);
    }
    edits.committedHint = null;
    edits.pasteRefused = null;
    edits.writeProblem = null;
    step(edits, () -> edits.changes.delete(ranges));
    t.afterChange();
  }

  private static boolean selectionReachesUnloaded(Target t) {
    var selection = t.selection();
    int gridCount = gridRowCount(t);
    int row = selection.row();
    if (row >= 0 && row < gridCount && rangeUnloadedGrid(t, row, row)) {
      return true;
    }
    for (var range : selection.ranges()) {
      int top = Math.max(0, range.top());
      int bottom = Math.min(range.bottom(), gridCount - 1);
      if (top <= bottom && rangeUnloadedGrid(t, top, bottom)) {
        return true;
      }
    }
    return false;
  }

  /** Whether any cell, new row, or deleted row in the current selection has a pending change. */
  static boolean hasSelectedChanges(Target t) {
    var changes = t.edits().changes;
    if (changes == null) {
      return false;
    }
    // Asked at each build, where there are changes: a small selection is looked up cell by cell, a
    // large one by the changes.
    int gridCount = changes.rowCount();
    int colCount = t.fields().size();
    var layout = t.layout();
    var selection = t.selection();
    var ranges = selection.ranges();
    if (ranges.isEmpty()) {
      return changed(
          changes, selection.row(), layout.column(selection.column()), gridCount, colCount);
    }
    // A whole row or column reaches to the end, which the grid's bounds cut.
    int lastRow = gridCount - 1;
    int lastColumn = layout.shownCount() - 1;
    long area = 0;
    for (var range : ranges) {
      long rows = Math.max(0, Math.min(range.bottom(), lastRow) - range.top() + 1);
      long columns = Math.max(0, Math.min(range.right(), lastColumn) - range.left() + 1);
      area += rows * columns;
    }
    // shortcut: a large selection walks every staged change at each build; ask the kit once it
    // can say whether a selection holds one (rethinkj/ui#514).
    if (area > SCAN) {
      var rows = new ArrayList<DataGrid.Range>();
      return !selectedChanges(t, rows, true).isEmpty() || !rows.isEmpty();
    }
    for (var range : ranges) {
      for (int r = range.top(); r <= Math.min(range.bottom(), lastRow); r++) {
        for (int c = range.left(); c <= Math.min(range.right(), lastColumn); c++) {
          if (selection.contains(r, c)
              && changed(changes, r, layout.column(c), gridCount, colCount)) {
            return true;
          }
        }
      }
    }
    return false;
  }

  private static final long SCAN = 10_000;

  private static boolean changed(
      GridChanges changes, int row, int column, int gridCount, int colCount) {
    return row >= 0
        && row < gridCount
        && column >= 0
        && column < colCount
        && changes.cellStatus(row, column) != DataGrid.Status.UNCHANGED;
  }

  private static boolean rowHasSelection(DataGrid.Selection selection, int gridRow, int colCount) {
    var ranges = selection.ranges();
    if (ranges.isEmpty()) {
      return selection.row() == gridRow && selection.column() >= 0 && selection.column() < colCount;
    }
    for (var range : ranges) {
      if (gridRow >= range.top() && gridRow <= range.bottom() && range.left() < colCount) {
        return true;
      }
    }
    return false;
  }

  // The changed cells in the selection, as grid row, column and position, and into rows the new or
  // deleted rows it touches; from the changes, which are few beside a large selection. With any,
  // only until the first.
  private static List<int[]> selectedChanges(Target t, List<DataGrid.Range> rows, boolean any) {
    var cells = new ArrayList<int[]>();
    var changes = t.edits().changes;
    var layout = t.layout();
    var selection = t.selection();
    var ranges = selection.ranges();
    int columns = layout.shownCount();
    for (var change : changes.changes()) {
      int gridRow = changes.rowOf(change.key());
      if (gridRow >= 0 && change.kind() != GridChanges.Kind.UPDATE) {
        if (rowHasSelection(selection, gridRow, columns)) {
          rows.add(new DataGrid.Range(gridRow, 0, gridRow, DataGrid.Range.ALL));
        }
      } else if (gridRow >= 0 && t.rowLoaded((int) change.key())) {
        for (int c : change.values().keySet()) {
          int at = layout.place(c); // -1 where its column is hidden, which no selection holds
          boolean selected = ranges.isEmpty()
              ? gridRow == selection.row() && at >= 0 && at == selection.column()
              : at >= 0 && selection.contains(gridRow, at);
          if (selected) {
            cells.add(new int[] {gridRow, c, (int) change.key()});
          }
        }
      }
      if (any && (!cells.isEmpty() || !rows.isEmpty())) {
        return cells;
      }
    }
    return cells;
  }

  /** Reverts changed cells, unmarks deleted rows, and removes new rows in the current selection. */
  static void revertSelection(State s, Target t) {
    var edits = t.edits();
    if (edits.changes == null || edits.writing != null) {
      return;
    }
    t.selection().cancelEdit();
    var rowRanges = new ArrayList<DataGrid.Range>();
    var reverts = new ArrayList<DataGrid.CellValue>();
    for (var at : selectedChanges(t, rowRanges, false)) {
      reverts.add(new DataGrid.CellValue(
          at[0], at[1], Cells.cell(t.rowAt(at[2]).get(at[1]), Cells.Moments.of(s))));
    }
    // Revert cell edits before removing new rows so grid row indices stay valid for both steps.
    if (!reverts.isEmpty()) {
      step(edits, () -> edits.changes.set(reverts));
    }
    if (!rowRanges.isEmpty()) {
      step(edits, () -> edits.changes.delete(rowRanges));
    }
    if (!reverts.isEmpty() || !rowRanges.isEmpty()) {
      t.afterChange();
      if (edits.changes.isEmpty()) {
        edits.writeProblem = null;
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
    var editable = edits.editable;
    var fields = t.fields();
    var list = new ArrayList<Change>();
    var rowsByKey = new HashMap<List<Object>, List<Integer>>();
    var applied = new LinkedHashMap<Integer, Map<Integer, Object>>();
    var keyCols = Changes.keyColumns(editable.columns());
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
            int tableCol = editable.columns().indexOf(col);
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
            int tableCol = editable.columns().indexOf(col);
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
      edits.forgetHistory();
      t.onCleared();
      return null;
    }
    return new Preview(t, core, statements, rowsByKey, applied, structural);
  }

  // Why a row's values cannot name it: its key's are cut short or NULL, or without a key one is
  // cut short.
  private static String unnamed(ResultEdits edits) {
    return Changes.keyed(edits.editable.columns())
        ? edits.keyName + " value is cut short or NULL"
        : "a value is cut short";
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
    edits.writeProblem = null;
    edits.committedHint = null;
    edits.pasteRefused = null;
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
        edits.forgetHistory();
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
    if (error instanceof QueryException qe
        && (qe.failure() == QueryException.Failure.CONNECTION_LOST
            || qe.failure() == QueryException.Failure.ABORTED)) {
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
      String cellReason = cellReadOnlyReason(target);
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

  /** Wires a grid column to staged values, editability, nullability, and warning icons. */
  static DataGrid.Column editedColumn(
      Target target,
      DataGrid.Column col,
      int at,
      BooleanSupplier free,
      boolean markKey,
      Cells.Moments moments) {
    return editedColumn(target, col, at, free, markKey, moments, Map.of());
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
      Cells.Moments moments,
      Map<Long, Set<Integer>> inserted) {
    Theme theme = Theme.CURRENT.get();
    var field = target.fields().get(at);
    var edits = target.edits();
    var changes = edits.changes;
    var column = edits.editable.edited().get(at);
    col = col.cell(changes.cell(at));
    if (markKey && column != null && column.keyPosition() > 0) {
      col = col.icon(Symbol.KEY, Icon.Variant.WARNING);
    }
    if (column != null && field.kind() != Kind.BINARY) {
      col = col.editable(row -> free.getAsBoolean() && cellEditable(target, row, at));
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
    if (!inserted.isEmpty()) {
      Theme.TextStyle style = col.mono() ? theme.type().mono() : theme.type().body();
      col = col.view(row -> {
        long key = changes.key(row);
        if (key >= 0) {
          return null;
        }
        if (inserted.get(key).contains(at)) {
          return null;
        }
        return El.text("DEFAULT")
            .font(style.font().get())
            .fontSize(style.size())
            .color(theme.text().muted())
            .ellipsis()
            .minSize(0, 0);
      });
    }
    return col;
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
    boolean allowRows = rowEdits && free.getAsBoolean();
    options
        .changes(changes)
        .history(
            () -> {
              if (free.getAsBoolean()) {
                var edits = target.edits();
                if (edits.undoable > 0) {
                  changes.undo();
                  edits.undoable--;
                  edits.redoable++;
                  edits.revision++;
                  target.afterChange();
                }
              }
            },
            () -> {
              if (free.getAsBoolean()) {
                var edits = target.edits();
                if (edits.redoable > 0) {
                  changes.redo();
                  edits.redoable--;
                  edits.undoable++;
                  edits.revision++;
                  target.afterChange();
                }
              }
            })
        .onCommit((row, col, value) -> free.getAsBoolean()
            ? commitCell(s, target, row, col, value)
            : "Not now: wait until what runs is done")
        .onPaste(cells -> {
          if (free.getAsBoolean()) {
            pasteCells(s, target, cells);
          }
        })
        .onInsertRow(
            allowRows
                ? after -> {
                  if (free.getAsBoolean()) {
                    insertRow(target, after);
                  }
                }
                : null)
        .onDeleteRows(
            allowRows
                ? ranges -> {
                  if (free.getAsBoolean()) {
                    deleteRows(s, target, ranges);
                  }
                }
                : null);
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
