package dev.hoori.db.app;

import com.rethinkj.ui.kit.GridChanges;
import dev.hoori.db.app.ResultEdits.Preview;
import dev.hoori.db.app.ResultEdits.Target;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.data.Change;
import dev.hoori.db.core.data.Changes;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/** Translates one batch of staged grid edits into a write and the values to show on success. */
final class EditPlan {
  private final Target target;
  private final EditColumns columns;
  private final Provider provider;
  private final ZoneId zone;
  private final List<Change> writes = new ArrayList<>();
  private final Map<List<Object>, Integer> positions = new HashMap<>();
  private final Map<Integer, Map<Integer, Object>> applied = new LinkedHashMap<>();
  private boolean structural;

  private EditPlan(Target target, Provider provider, ZoneId zone) {
    this.target = target;
    columns = target.edits().editable;
    this.provider = provider;
    this.zone = zone;
  }

  static Optional<Preview> preview(Target target, Provider provider, ZoneId zone) {
    var plan = new EditPlan(target, provider, zone);
    for (var change : target.edits().changes.changes()) {
      if (!plan.add(change)) {
        return Optional.empty();
      }
    }
    return plan.finish();
  }

  private boolean add(GridChanges.Change change) {
    if (change.kind() == GridChanges.Kind.INSERT) {
      structural = true;
      return values(change, null);
    }
    int position = (int) change.key();
    var row = target.tableRow(position);
    if (positions.putIfAbsent(columns.key.values(row), position) != null) {
      target.edits().writeProblem = columns.key.keyed()
          ? new ConsoleTab.Problem(
              "Row shown twice",
              "The same row appears more than once in the result. Edit only one copy.")
          : new ConsoleTab.Problem(
              "Identical rows",
              "These rows have the same values and no key to tell them apart. They cannot be changed.");
      return false;
    }
    if (change.kind() == GridChanges.Kind.DELETE) {
      writes.add(new Change.Delete(row));
      structural = true;
      return true;
    }
    return values(change, row);
  }

  /** An insert has no original row. Its explicit NULLs must stay distinct from unset fields. */
  private boolean values(GridChanges.Change change, List<Object> row) {
    var values = new HashMap<Integer, Object>();
    var shown = new LinkedHashMap<Integer, Object>();
    for (var entry : change.values().entrySet()) {
      int field = entry.getKey();
      int position = columns.tableIndex(field);
      var column = columns.column(field);
      var original = row == null ? null : row.get(position);
      var parsed =
          Cells.parse(target.fields().get(field), column, entry.getValue(), original, zone);
      if (!parsed.valid()) {
        reject(change, field, parsed.error());
        return false;
      }
      if (row == null || !Objects.equals(parsed.value(), original)) {
        values.put(position, parsed.value());
      }
      if (row != null) {
        shown.put(field, inZone(provider.dialect().rows().into(column, parsed.value()), zone));
      }
    }
    if (row == null) {
      writes.add(new Change.Insert(values));
    } else {
      applied.put((int) change.key(), shown);
      if (!values.isEmpty()) {
        writes.add(new Change.Update(row, values));
      }
    }
    return true;
  }

  private void reject(GridChanges.Change change, int field, String error) {
    var edits = target.edits();
    edits.changes.error(change, field, error);
    edits.writeProblem =
        new ConsoleTab.Problem("Invalid value", columns.column(field).name() + ": " + error);
    int row = edits.changes.rowOf(change.key());
    if (row >= 0) {
      target.selection().scrollToRow(row);
    }
  }

  private Optional<Preview> finish() {
    // Check the whole batch once, even when a paste staged thousands of rows.
    var metadata = columns.metadata;
    var changes = new Changes(metadata.table(), metadata.columns(), writes);
    var statements = changes.statements(provider);
    if (statements.isEmpty()) {
      target.edits().changes.clear();
      target.onCleared();
      return Optional.empty();
    }
    return Optional.of(new Preview(target, changes, statements, positions, applied, structural));
  }

  // A moment the server gave no text of, in the zone, so that database time shows it there too.
  private static Object inZone(Object value, ZoneId zone) {
    return value instanceof OffsetDateTime moment
        ? moment.atZoneSameInstant(zone).toOffsetDateTime()
        : value;
  }
}
