package dev.hoori.db.app;

import com.rethinkj.ui.App;
import com.rethinkj.ui.Colors;
import com.rethinkj.ui.kit.DataGrid;
import com.rethinkj.ui.kit.Theme;
import java.util.Arrays;
import java.util.List;
import java.util.function.Function;

/** Resizable columns for grids that refresh in place. A stable key keeps the selection on its row. */
final class GridColumns {
  private float[] widths;
  private final DataGrid.Fit fit = new DataGrid.Fit();

  GridColumns size(int columns) {
    if (widths == null || widths.length != columns) {
      widths = new float[columns];
      Arrays.fill(widths, -1);
    }
    return this;
  }

  float width(int index, float controls, Theme t) {
    return widths[index] < 0 ? controls * t.size().control() : widths[index];
  }

  /**
   * The options of a grid of the items: its selection follows them by their keys as reads,
   * sorts and filters move them, it copies, keeps the widths the user gives, and fits its columns once.
   */
  <T> DataGrid.Options options(
      DataGrid.Selection selection, App<State> app, List<T> shown, Function<T, String> key) {
    return resizable(selection, app, shown, key).fitColumns(fit);
  }

  /** Keep the supplied initial widths, including room for custom cell views. */
  <T> DataGrid.Options resizable(
      DataGrid.Selection selection, App<State> app, List<T> shown, Function<T, String> key) {
    long[] keys = shown.stream().mapToLong(x -> hash(key.apply(x))).toArray();
    return DataGrid.options()
        .compactMenus(true)
        .select(selection)
        .columnLines(true)
        .rowKey(row -> keys[row])
        .copy(app.clipboard())
        .onResize((c, width) -> widths[c] = width);
  }

  /** More space for multi-line cells, retaining the user's density and accent. */
  static Theme spaced(float extra) {
    var t = Theme.CURRENT.get();
    var g = t.grid();
    return t.withGrid(new Theme.Grid(
        g.rowHeight() + extra,
        g.minColumn(),
        g.maxColumn(),
        g.handle(),
        g.mark(),
        t.surface().band(),
        t.surface().panel(),
        t.surface().panel(),
        g.selected(),
        g.selectedInactive(),
        g.cursor(),
        g.cursorWidth(),
        Colors.alpha(t.accent().edge(), .045f),
        0,
        0,
        g.error()));
  }

  // 64-bit FNV-1a: two items of one read that share it are too unlikely to matter.
  private static long hash(String text) {
    long h = 0xcbf29ce484222325L;
    for (int i = 0; i < text.length(); i++) {
      h = (h ^ text.charAt(i)) * 0x100000001b3L;
    }
    return h;
  }

  /**
   * A column of text without a type, so its header shows no type's icon, at its width in the
   * widths, else that many controls wide; it is not sorted.
   */
  <T> DataGrid.Column column(
      int index,
      String title,
      float width,
      DataGrid.Align align,
      List<T> shown,
      Function<T, String> text) {
    float at = width(index, width, Theme.CURRENT.get());
    return new DataGrid.Column(title, at, align, false, false, row -> text.apply(shown.get(row)));
  }
}
