package dev.hoori.db.app;

import com.rethinkj.ui.App;
import com.rethinkj.ui.Key;
import com.rethinkj.ui.kit.DataGrid;
import dev.hoori.db.app.ResultEdits.Target;
import dev.hoori.db.core.data.Field;
import dev.hoori.db.core.data.Kind;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Checks and stages input from the SQL console and table grids. */
final class GridInput {
  private GridInput() {}

  static final String UNLOADED_PASTE = "Scroll to load all target rows before pasting or clearing";
  static final String UNLOADED_DELETE = "Scroll to load all target rows before deleting";

  private enum Access {
    EDITABLE,
    NO_CELL,
    DELETED,
    COLUMN,
    BINARY,
    CUT,
    SHORTENED,
    UNNAMED
  }

  static boolean editable(Target target, int row, int field) {
    return target.edits().writing == null && access(target, row, field) == Access.EDITABLE;
  }

  private static Access access(Target target, int row, int field) {
    var edits = target.edits();
    var fields = target.fields();
    if (edits.editable == null
        || fields == null
        || row < 0
        || field < 0
        || field >= fields.size()) {
      return Access.NO_CELL;
    }
    var changes = edits.changes;
    int position = ResultEdits.position(changes, row);
    boolean added = position < 0;
    if (!added && !target.rowLoaded(position)) {
      return Access.NO_CELL;
    }
    if (!changes.isEmpty() && changes.rowStatus(row) == DataGrid.Status.DELETED) {
      return Access.DELETED;
    }
    if (edits.editable.column(field) == null) {
      return Access.COLUMN;
    }
    if (fields.get(field).kind() == Kind.BINARY) {
      return Access.BINARY;
    }
    return added ? Access.EDITABLE : existing(target, position, field);
  }

  private static Access existing(Target target, int position, int field) {
    var values = target.rowAt(position);
    if (values == null) {
      return Access.NO_CELL;
    }
    var value = values.get(field);
    if (!Field.whole(value)) {
      return Access.CUT;
    }
    if (value instanceof String text && Cells.shortened(text)) {
      return Access.SHORTENED;
    }
    var columns = target.edits().editable;
    return columns.key.names(columns.tableRow(values)) ? Access.EDITABLE : Access.UNNAMED;
  }

  /** The selected cell's restriction, if the selection is on a loaded cell. */
  static String readOnlyReason(Target target) {
    var selection = target.selection();
    int row = selection.row();
    int field = target.layout().column(selection.column());
    if (row >= gridRowCount(target)) {
      return null;
    }
    return switch (access(target, row, field)) {
      case EDITABLE, NO_CELL -> null;
      case DELETED -> "Row read-only: marked for deletion";
      case COLUMN -> columnReason(target.fields(), field);
      case BINARY -> "Cell read-only: binary values cannot be edited here";
      case CUT -> "Cell read-only: value cut short";
      case SHORTENED -> "Cell read-only: long value shown in part";
      case UNNAMED -> "Row read-only: " + unnamed(target.edits());
    };
  }

  private static String columnReason(List<Field> fields, int index) {
    var field = fields.get(index);
    var origin = field.origin();
    if (origin == null) {
      return "Cell read-only: expression or computed column";
    }
    long occurrences = fields.stream().map(Field::origin).filter(origin::equals).count();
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

  private static String unnamed(ResultEdits edits) {
    return edits.editable.key.keyed()
        ? edits.keyName + " value is cut short or NULL"
        : "a value is cut short";
  }

  static String commitCell(State s, Target target, int row, int field, String value) {
    if (!editable(target, row, field)) {
      return "This cell is read-only";
    }
    var valid = new ArrayList<DataGrid.CellValue>(1);
    var error =
        validate(target, new DataGrid.CellValue(row, field, value), Cells.Moments.of(s), valid);
    if (error == null) {
      apply(target, valid, null);
    }
    return error;
  }

  /** Stage all valid cells as one undo step. Keep the first rejection for the status line. */
  static void pasteCells(State s, Target target, List<DataGrid.CellValue> cells) {
    var edits = target.edits();
    if (!edits.acceptsInput()) {
      return;
    }
    if (target.hasUnloaded() && selectionReachesUnloaded(target)) {
      edits.pasteRefused = UNLOADED_PASTE;
      return;
    }
    var moments = Cells.Moments.of(s);
    var valid = new ArrayList<DataGrid.CellValue>(cells.size());
    String leftOut = null;
    for (var cell : cells) {
      if (editable(target, cell.row(), cell.column())) {
        var error = validate(target, cell, moments, valid);
        if (error != null && leftOut == null) {
          leftOut = "A pasted value was left out: " + error;
        }
      }
    }
    apply(target, valid, leftOut);
  }

  private static String validate(
      Target target,
      DataGrid.CellValue cell,
      Cells.Moments moments,
      List<DataGrid.CellValue> valid) {
    var edits = target.edits();
    int at = cell.column();
    var field = target.fields().get(at);
    int position = ResultEdits.position(edits.changes, cell.row());
    var original = position < 0 ? null : target.rowAt(position).get(at);
    var parsed =
        Cells.parse(field, edits.editable.column(at), cell.value(), original, moments.zone());
    if (!parsed.valid()) {
      return parsed.error();
    }
    var stored = Cells.staged(field, parsed.value(), original, cell.value(), moments);
    valid.add(new DataGrid.CellValue(cell.row(), at, stored));
    return null;
  }

  private static void apply(Target target, List<DataGrid.CellValue> valid, String leftOut) {
    var edits = target.edits();
    if (!valid.isEmpty()) {
      edits.clearNotes();
      for (var cell : valid) {
        int position = ResultEdits.position(edits.changes, cell.row());
        if (position >= 0) {
          target.beforeStage(position);
        }
      }
      edits.changes.set(valid);
      target.afterChange();
    }
    edits.pasteRefused = leftOut;
  }

  /** Stages an empty new row after grid row {@code after} (-1 for a new first row). */
  static void insertRow(Target t, int after) {
    var edits = t.edits();
    if (!edits.acceptsInput()) {
      return;
    }
    edits.clearNotes();
    edits.changes.insert(after);
    t.afterChange();
  }

  /**
   * Marks rows in {@code ranges} for deletion (or unmarks / removes new rows), refusing if any
   * range reaches an unloaded row or a row whose primary key cannot name it.
   */
  static void deleteRows(Target t, List<DataGrid.Range> ranges) {
    var edits = t.edits();
    if (!edits.acceptsInput() || ranges.isEmpty()) {
      return;
    }
    if (reachesUnloaded(t, ranges)) {
      edits.pasteRefused = UNLOADED_DELETE;
      return;
    }
    var positions = new ArrayList<Integer>();
    int count = gridRowCount(t);
    for (var range : ranges) {
      int bottom = Math.min(range.bottom(), count - 1);
      for (int row = Math.max(0, range.top()); row <= bottom; row++) {
        int position = ResultEdits.position(edits.changes, row);
        if (position >= 0) {
          positions.add(position);
        }
      }
    }
    for (int position : positions) {
      if (!edits.editable.key.names(t.tableRow(position))) {
        edits.pasteRefused = "Row cannot be deleted: " + unnamed(edits);
        return;
      }
    }
    positions.forEach(t::beforeStage);
    edits.clearNotes();
    edits.changes.delete(ranges);
    t.afterChange();
  }

  /** Refuse the whole selection before the grid can skip unloaded cells on paste or clear. */
  static boolean rejectUnloadedKey(App<State> app, Target target, Key key) {
    var edits = target.edits();
    if (!edits.acceptsInput() || target.selection().isEditing()) {
      return false;
    }
    int mods = key.modifiers();
    String name = key.name();
    boolean clear = mods == 0 && name.equals("Delete")
        || mods == Key.CONTROL && (name.equals("0") || name.equals("Numpad0"));
    boolean paste =
        mods == Key.CONTROL && name.equals("V") || mods == Key.SHIFT && name.equals("Insert");
    if ((!clear && !paste) || !target.hasUnloaded()) {
      return false;
    }
    if (selectionReachesUnloaded(target) || paste && clipboardReachesUnloaded(app, target)) {
      edits.pasteRefused = UNLOADED_PASTE;
      return true;
    }
    return false;
  }

  private static boolean clipboardReachesUnloaded(App<State> app, Target target) {
    int lines = DataGrid.parseText(app.clipboard().read()).size();
    int top = target.selection().row();
    int bottom = Math.min(top + lines - 1, gridRowCount(target) - 1);
    return top >= 0 && bottom > top && rangeUnloadedGrid(target, top, bottom);
  }

  private static boolean selectionReachesUnloaded(Target target) {
    var selection = target.selection();
    int row = selection.row();
    return row >= 0 && row < gridRowCount(target) && rangeUnloadedGrid(target, row, row)
        || reachesUnloaded(target, selection.ranges());
  }

  private static boolean reachesUnloaded(Target target, List<DataGrid.Range> ranges) {
    int count = gridRowCount(target);
    for (var range : ranges) {
      int top = Math.max(0, range.top());
      int bottom = Math.min(range.bottom(), count - 1);
      if (top <= bottom && rangeUnloadedGrid(target, top, bottom)) {
        return true;
      }
    }
    return false;
  }

  /** Total rows shown in the grid, including staged new rows. */
  private static int gridRowCount(Target t) {
    var changes = t.edits().changes;
    return changes == null || changes.isEmpty() ? t.rowCount() : changes.rowCount();
  }

  /** Whether any non-new row in grid row range {@code [gridTop, gridBottom]} is unloaded. */
  private static boolean rangeUnloadedGrid(Target t, int gridTop, int gridBottom) {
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
    var at = ResultEdits.positions(changes, gridTop, gridBottom);
    return at != null && t.rangeUnloaded(at[0], at[1]);
  }
}
