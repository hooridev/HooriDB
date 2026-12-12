package dev.hoori.db.app;

import com.rethinkj.ui.El;
import com.rethinkj.ui.kit.DataGrid;
import com.rethinkj.ui.kit.GridChanges;
import dev.hoori.db.core.catalog.Schema;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.connection.UiState;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/**
 * Which columns a grid of rows shows, in which order, and how many of them stay at its left, kept
 * per grid while its columns keep their names and set back where they change. The selection
 * counts the columns shown, every other index the grid takes or tells counts all of them.
 */
final class GridLayout {
  private List<String> names = List.of();
  private DataGrid.Layout layout = new DataGrid.Layout(names);
  private int frozen;
  // The columns shown as the grid was last built, whose places the selection counts until the
  // grid is built again: a column hidden since moves the selection only then.
  private int[] built = new int[0];
  private List<Integer> shownColumns = List.of();
  private int[] places = new int[0]; // of each column among all, its place in built or -1

  // Only table tabs have a stable identity across sessions. A query result owns its layout.
  private Table table;
  private UUID key;
  private boolean customized;
  private boolean restoredWidths;
  private List<Integer> order = List.of();
  private boolean changed;
  private boolean opening;

  void of(State s, TableTab tab, List<String> columns) {
    if (tab.table.equals(table) && names.equals(columns)) {
      return;
    }
    of(columns);
    table = tab.table;
    key = names.isEmpty() || names.size() > UiState.Grid.MAX_COLUMNS ? null : identity(tab);
    customized = false;
    restoredWidths = false;
    changed = false;
    layout.reset();
    frozen = 0;
    for (var grid : s.keeping.uiState().grids()) {
      if (grid.key().equals(key) && grid.order().size() == names.size()) {
        restore(tab, grid);
        break;
      }
    }
    order = layout.order();
    opening = true;
  }

  // Include the ordered column names so a new shape can never hide or resize the wrong column.
  private UUID identity(TableTab tab) {
    var container = table.container();
    String schema = container instanceof Schema x ? x.name() : "";
    String path = String.join(
        "\0",
        tab.id.toString(),
        container.database().name(),
        schema,
        table.kind().name(),
        table.name(),
        String.join("\0", names));
    return UUID.nameUUIDFromBytes(path.getBytes(StandardCharsets.UTF_8));
  }

  private void restore(TableTab tab, UiState.Grid grid) {
    if (!grid.order().equals(layout.order())) {
      grid.order().forEach(column -> layout.moveBefore(column, -1));
    }
    grid.hidden().forEach(layout::hide);
    frozen = grid.frozen();
    for (int c = 0; c < names.size(); c++) {
      tab.widths[c] = grid.widths().get(c);
    }
    customized = true;
    restoredWidths = grid.widths().stream().anyMatch(width -> width > 0);
  }

  boolean customized() {
    return customized;
  }

  void reset(State s, TableTab tab) {
    layout.reset();
    order = layout.order();
    opening = true;
    frozen = 0;
    customized = false;
    restoredWidths = false;
    changed = false;
    Arrays.fill(tab.widths, -1f);
    tab.fit.reset();
    s.keeping.uiState(s.keeping.uiState().withoutGrid(key));
  }

  void apply(DataGrid.Options options, State s, TableTab tab) {
    if (!restoredWidths) {
      options.fitColumns(tab.fit);
    }
    options.onResize((c, w) -> {
      tab.widths[c] = w;
      // Only automatic fitting of the first loaded page must leave an untouched table alone.
      changed |= restoredWidths || !tab.fit.isPending() || tab.pages.isEmpty() || tab.rows == 0;
    });
    var previous = shownColumns;
    apply(options);
    options.onFreeze(n -> {
      frozen = n;
      changed = true;
    });
    // The chooser may move even a hidden column. Check its order only while there are hidden ones
    // or when the visible columns have changed.
    boolean moved = !opening && !previous.equals(shownColumns);
    opening = false;
    if (key == null || (!changed && !moved && built.length == names.size())) {
      return;
    }
    var next = layout.order();
    if (changed || moved || !next.equals(order)) {
      order = next;
      var hidden = order.stream().filter(layout::isHidden).toList();
      var widths = java.util.stream.IntStream.range(0, names.size())
          .mapToObj(c -> Math.min(tab.widths[c], 100_000f))
          .toList();
      var grid = new UiState.Grid(key, order, hidden, Math.min(frozen, built.length), widths);
      s.keeping.uiState(s.keeping.uiState().withGrid(grid));
      customized = true;
      changed = false;
    }
  }

  /** Keeps the layout for columns of the same names, else shows them all, in order, none frozen. */
  void of(List<String> columns) {
    if (!names.equals(columns)) {
      names = List.copyOf(columns);
      layout = new DataGrid.Layout(names);
      frozen = 0;
    }
  }

  /** Lets the grid that is built now hide, move and freeze its columns. */
  void apply(DataGrid.Options options) {
    int[] visible = layout.shownColumns();
    if (names.size() != places.length || !Arrays.equals(visible, built)) {
      built = visible;
      shownColumns = Arrays.stream(visible).boxed().toList();
      places = new int[names.size()];
      Arrays.fill(places, -1);
      for (int i = 0; i < built.length; i++) {
        places[built[i]] = i;
      }
    }
    options.columns(layout).frozen(Math.min(frozen, built.length)).onFreeze(n -> frozen = n);
  }

  /** The button that opens the chooser of the columns. */
  El button() {
    return DataGrid.columnsButton(layout);
  }

  /** Those of all the columns that show, in the order shown. */
  <T> List<T> shown(List<T> all) {
    return Arrays.stream(built).filter(c -> c < all.size()).mapToObj(all::get).toList();
  }

  /** How many columns show. */
  int shownCount() {
    return built.length;
  }

  /** The index among all columns of the one shown at {@code shown}, or -1 for none. */
  int column(int shown) {
    return shown < 0 || shown >= built.length ? -1 : built[shown];
  }

  /** Where the column of index {@code column} among all shows, or -1 where it is hidden. */
  int place(int column) {
    return column < 0 || column >= places.length ? -1 : places[column];
  }

  /** Selection coordinates are relative to the columns shown. A row selection leaves
   * hidden edits in place, even though the kit can include them for a whole row. */
  List<DataGrid.Range> selected(DataGrid.Selection selection) {
    var ranges = selection.ranges();
    if (ranges.isEmpty()) {
      int row = selection.row();
      int at = selection.column();
      return row < 0 || column(at) < 0 ? List.of() : List.of(new DataGrid.Range(row, at, row, at));
    }
    if (built.length == names.size()) {
      return ranges;
    }
    return ranges.stream()
        .filter(r -> r.left() < built.length)
        .map(r -> r.right() < built.length
            ? r
            : new DataGrid.Range(r.top(), r.left(), r.bottom(), built.length - 1))
        .toList();
  }

  boolean hasChanges(GridChanges changes, DataGrid.Selection selection) {
    return changes.anyIn(selected(selection), layout);
  }

  /** What changes where the columns shown or their order change, as a summary's key. */
  List<Integer> key() {
    return shownColumns;
  }

  int frozen() {
    return frozen;
  }

  boolean isHidden(int column) {
    return layout.isHidden(column);
  }
}
