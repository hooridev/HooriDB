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
  // The columns shown as the grid was last built, whose places the selection counts until the
  // grid is built again: a column hidden since moves the selection only then.
  private int[] built = new int[0];
  private int[] places = new int[0]; // of each column among all, its place in built or -1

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
    built = layout.shownColumns();
    places = new int[names.size()];
    Arrays.fill(places, -1);
    for (int i = 0; i < built.length; i++) {
      places[built[i]] = i;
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

  /** What changes where the columns shown or their order change, as a summary's key. */
  List<Integer> key() {
    return Arrays.stream(built).boxed().toList();
  }

  int frozen() {
    return frozen;
  }

  boolean isHidden(int column) {
    return layout.isHidden(column);
  }
}
