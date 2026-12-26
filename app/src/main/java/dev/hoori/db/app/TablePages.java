package dev.hoori.db.app;

import com.rethinkj.ui.kit.DataGrid;
import com.rethinkj.ui.kit.GridChanges;
import dev.hoori.db.core.data.Page;
import dev.hoori.db.core.data.RowKey;
import dev.hoori.db.core.document.Document;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

/**
 * Pages of a table or collection on the app thread. An edited row keeps its original values even
 * after a count trims its page. Undo and redo must still refer to the row that was edited.
 */
final class TablePages {
  /** About seven screens. The server spends most of a deep page read skipping earlier rows. */
  static final int PAGE = 200;

  /** Ordinary pages retained in addition to those pinned by edits or undo. */
  static final int KEPT = 10;

  private final Map<Long, Page> pages = new HashMap<>();
  private final TreeMap<Integer, List<Object>> originals = new TreeMap<>();
  private final Map<Integer, List<Object>> undone = new HashMap<>();

  Set<Long> numbers() {
    return Collections.unmodifiableSet(pages.keySet());
  }

  boolean isEmpty() {
    return pages.isEmpty();
  }

  Page get(long number) {
    return pages.get(number);
  }

  void put(long number, Page page) {
    if (page.rows().isEmpty()) {
      discard(number);
    } else {
      pages.put(number, page);
    }
  }

  void discard(long number) {
    pages.remove(number);
  }

  void clear() {
    pages.clear();
    clearEdits();
  }

  void trim(long count) {
    pages.keySet().removeIf(p -> p * PAGE >= count);
  }

  int readCount(long number) {
    var page = get(number);
    return page == null ? 0 : page.rows().size();
  }

  /** Lower bound when the count failed. */
  long endRead() {
    return pages.entrySet().stream()
        .mapToLong(e -> e.getKey() * PAGE + e.getValue().rows().size())
        .max()
        .orElse(0);
  }

  /** A shrunk end must leave room for every edited row. */
  long extent(long rows) {
    return originals.isEmpty() ? rows : Math.max(rows, originals.lastKey() + 1L);
  }

  List<List<Object>> loadedRows() {
    var loaded = new ArrayList<List<Object>>();
    pages.entrySet().stream()
        .sorted(Map.Entry.comparingByKey())
        .forEach(e -> loaded.addAll(e.getValue().rows()));
    return loaded;
  }

  /** Evict the most distant pages, keeping the value panel, open draft and document view. */
  void keep(long middle, long panel, int editing, long documents) {
    if (pages.size() <= KEPT) {
      return;
    }
    var pinned = new HashSet<Long>();
    originals.keySet().forEach(row -> pinned.add((long) row / PAGE));
    undone.keySet().forEach(row -> pinned.add((long) row / PAGE));
    pinned.retainAll(numbers());
    var far = new ArrayList<>(numbers());
    far.removeAll(pinned);
    far.remove(Long.valueOf(panel));
    if (editing >= 0) {
      far.remove(Long.valueOf(editing / PAGE));
    }
    far.remove(Long.valueOf(documents));
    far.sort(Comparator.comparingLong(p -> -Math.abs(p - middle)));
    for (int i = 0; i < far.size() && pages.size() > KEPT + pinned.size(); i++) {
      discard(far.get(i));
    }
  }

  /** Reconcile a reread with positional undo history and report whether it invalidates a draft. */
  boolean replace(long number, Page incoming, int editing, GridChanges changes) {
    if (!undone.isEmpty() && undone.keySet().stream().anyMatch(row -> row / PAGE == number)) {
      forgetHistory(changes);
    }
    boolean invalid = replaced(editing, number, incoming.rows());
    put(number, incoming);
    return invalid;
  }

  private boolean replaced(int editing, long number, List<List<Object>> incoming) {
    if (editing < 0 || editing / PAGE != number || originals.containsKey(editing)) {
      return false;
    }
    int at = editing % PAGE;
    return at >= incoming.size() || !incoming.get(at).equals(pageRow(editing));
  }

  private void forgetHistory(GridChanges changes) {
    undone.clear();
    changes.forgetHistory();
  }

  boolean loaded(int row) {
    return row >= 0
        && ((!originals.isEmpty() && originals.containsKey(row))
            || row % PAGE < readCount((long) row / PAGE));
  }

  /** Staged rows are read from their original page even if the server reordered the table. */
  List<Object> rowAt(int row) {
    var original = originals.isEmpty() ? null : originals.get(row);
    return original == null ? pageRow(row) : original;
  }

  private List<Object> pageRow(int row) {
    var page = row < 0 ? null : get((long) row / PAGE);
    int offset = row % PAGE;
    return page != null && offset < page.rows().size() ? page.rows().get(offset) : null;
  }

  Document documentAt(int row) {
    var page = row < 0 ? null : get((long) row / PAGE);
    int offset = row % PAGE;
    return page != null && offset < page.documents().size() ? page.documents().get(offset) : null;
  }

  boolean rangeUnloaded(int top, int bottom) {
    long firstPage = (long) top / PAGE;
    long lastPage = (long) bottom / PAGE;
    for (long p = firstPage; p <= lastPage; p++) {
      int have = readCount(p);
      int from = (int) Math.max(top, p * PAGE);
      int to = (int) Math.min(bottom, p * PAGE + PAGE - 1);
      int needed = to - (int) (p * PAGE) + 1;
      if (have >= needed) {
        continue;
      }
      for (int r = Math.max(from, (int) (p * PAGE) + have); r <= to; r++) {
        if (!originals.containsKey(r)) {
          return true;
        }
      }
    }
    return false;
  }

  void beforeStage(int row, GridChanges changes) {
    if (!originals.containsKey(row)) {
      var shown = pageRow(row);
      var before = undone.remove(row);
      if (before != null && !before.equals(shown)) {
        // Undo steps for another row must not replay on this one.
        forgetHistory(changes);
      }
      if (shown != null) {
        originals.put(row, shown);
      }
    }
  }

  /** Only the rows receiving cells can lose their last edit. Keep their base positions across set. */
  void stageCells(List<DataGrid.CellValue> cells, GridChanges changes) {
    int[] touched = new int[cells.size()];
    int n = 0;
    for (var cell : cells) {
      int row = ResultEdits.position(changes, cell.row());
      if (row >= 0 && (n == 0 || touched[n - 1] != row)) {
        beforeStage(row, changes);
        touched[n++] = row;
      }
    }
    changes.set(cells);
    boolean keepHistory = keepHistory(changes);
    for (int i = 0; i < n; i++) {
      int row = touched[i];
      if (unchanged(row, changes)) {
        var original = originals.remove(row);
        if (keepHistory && original != null) {
          undone.put(row, original);
        }
      }
    }
  }

  void afterChange(GridChanges changes) {
    if (changes == null) {
      clearEdits();
      return;
    }
    for (var gc : changes.changes()) {
      if (gc.key() >= 0) {
        keepRow((int) gc.key());
      }
    }
    boolean keepHistory = keepHistory(changes);
    var it = originals.entrySet().iterator();
    while (it.hasNext()) {
      var entry = it.next();
      if (unchanged(entry.getKey(), changes)) {
        if (keepHistory) {
          undone.put(entry.getKey(), entry.getValue());
        }
        it.remove();
      }
    }
  }

  private static boolean unchanged(int row, GridChanges changes) {
    int gridRow = changes.rowOf(row);
    return gridRow < 0 || changes.rowStatus(gridRow) == DataGrid.Status.UNCHANGED;
  }

  private boolean keepHistory(GridChanges changes) {
    if (changes.canUndo() || changes.canRedo()) {
      return true;
    }
    undone.clear();
    return false;
  }

  void clearEdits() {
    originals.clear();
    undone.clear();
  }

  private void keepRow(int row) {
    // Undo and redo replay an edit on its original row, even when another shows now.
    originals.computeIfAbsent(row, position -> {
      var previous = undone.get(position);
      return previous == null ? pageRow(position) : previous;
    });
  }

  /** Keys determine order and the server may return a timestamp with a different offset. */
  boolean needsReload(Map<Integer, Map<Integer, Object>> applied, RowKey key) {
    for (var entry : applied.entrySet()) {
      var values = entry.getValue();
      if (values.values().stream().anyMatch(OffsetDateTime.class::isInstance)
          || changesKey(originals.get(entry.getKey()), values, key)) {
        return true;
      }
    }
    return false;
  }

  private static boolean changesKey(List<Object> row, Map<Integer, Object> values, RowKey key) {
    if (row == null) {
      return false;
    }
    for (int c : key.positions()) {
      if (values.containsKey(c) && !Objects.equals(row.get(c), values.get(c))) {
        return true;
      }
    }
    return false;
  }

  /** Copy each touched page once. A reread may have put another row at the edited position. */
  void apply(Map<Integer, Map<Integer, Object>> applied, RowKey key) {
    var updated = new HashMap<Long, List<List<Object>>>();
    for (var entry : applied.entrySet()) {
      int row = entry.getKey();
      var current = pageRow(row);
      var original = originals.get(row);
      if (current == null || original != null && !key.matches(original, current)) {
        continue;
      }
      var values = new ArrayList<>(current);
      entry.getValue().forEach(values::set);
      var page =
          updated.computeIfAbsent((long) row / PAGE, p -> new ArrayList<>(get(p).rows()));
      page.set(row % PAGE, Collections.unmodifiableList(values));
    }
    updated.forEach((p, rows) -> {
      var page = get(p);
      put(p, new Page(page.fields(), List.copyOf(rows), page.documents()));
    });
  }
}
