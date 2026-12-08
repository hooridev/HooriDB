package dev.hoori.db.app;

import com.rethinkj.ui.El;
import com.rethinkj.ui.kit.DataGrid;
import java.util.Arrays;
import java.util.List;

/**
 * Which columns a grid of rows shows, in which order, and how many of them stay at its left, kept
 * per grid while its columns keep their names and set back where they change. The selection
 * counts the columns shown, every other index the grid takes or tells counts all of them.
 */
final class GridLayout {
  private List<String> names = List.of();
  private DataGrid.Layout layout = new DataGrid.Layout(names);
  private int frozen;

  /** Keeps the layout for columns of the same names, else shows them all, in order, none frozen. */
  void of(List<String> columns) {
    if (!names.equals(columns)) {
      names = List.copyOf(columns);
      layout = new DataGrid.Layout(names);
      frozen = 0;
    }
  }

  /** Lets the grid hide, move and freeze its columns. */
  void apply(DataGrid.Options options) {
    options.columns(layout).frozen(Math.min(frozen, layout.shownCount())).onFreeze(n -> frozen = n);
  }

  /** The button that opens the chooser of the columns. */
  El button() {
    return DataGrid.columnsButton(layout);
  }

  /** Those of all the columns that show, in the order shown. */
  <T> List<T> shown(List<T> all) {
    return layout.shown(all);
  }

  /** How many columns show. */
  int shownCount() {
    return layout.shownCount();
  }

  /** The index among all columns of the one shown at {@code shown}, or -1 for none. */
  int column(int shown) {
    var all = layout.shownColumns();
    return shown < 0 || shown >= all.length ? -1 : all[shown];
  }

  /** Where the column of index {@code column} among all shows, or -1 where it is hidden. */
  int place(int column) {
    var all = layout.shownColumns();
    for (int i = 0; i < all.length; i++) {
      if (all[i] == column) {
        return i;
      }
    }
    return -1;
  }

  /** What changes where the columns shown or their order change, as a summary's key. */
  List<Integer> key() {
    return Arrays.stream(layout.shownColumns()).boxed().toList();
  }

  int frozen() {
    return frozen;
  }

  boolean isHidden(int column) {
    return layout.isHidden(column);
  }
}
