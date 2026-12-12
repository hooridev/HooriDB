package dev.hoori.db.app;

import static com.rethinkj.ui.El.col;

import com.rethinkj.ui.Colors;
import com.rethinkj.ui.Cursor;
import com.rethinkj.ui.El;
import com.rethinkj.ui.Key;
import com.rethinkj.ui.kit.DataGrid;
import com.rethinkj.ui.kit.Theme;
import java.util.List;

/** Selection, navigation and copying in lists with a preview beside them. */
final class StatementList {
  final DataGrid.Selection selection = new DataGrid.Selection(DataGrid.Mode.ROWS);
  private int page = 1;

  /** Control-click can leave the cursor on a deselected row. */
  int chosenIndex() {
    if (selection.isEmpty()) return -1;
    int row = selection.row();
    return selection.isRowSelected(row) ? row : selection.ranges().getFirst().top();
  }

  <T> T chosen(List<T> items) {
    int index = chosenIndex();
    return index < 0 ? null : items.get(index);
  }

  El view(Theme t, int count, Runnable copy) {
    return col()
        .role("listbox")
        .focusable()
        .focusRing(t.accent().edge())
        .scrollbars(t.scrollbars())
        .onRowsInView(this::rowsInView)
        .onKey(k -> key(k, count, copy));
  }

  private void rowsInView(int first, int last) {
    page = Math.max(1, last - first + 1);
  }

  El item(Theme t, El body, int i, Runnable activate) {
    boolean selected = selection.isRowSelected(i);
    var item = body.role("option")
        .selected(selected)
        .padding(0, 14, 0, selected ? 11 : 14)
        .border(0, 0, 0, selected ? 3 : 0, t.accent().edge())
        .fill(selected ? tint(t) : t.surface().panel())
        .cursor(Cursor.POINTER)
        .onPress((clicks, mods) -> {
          select(i, mods);
          if (clicks == 2 && activate != null) activate.run();
        });
    if (!selected)
      item.whenHovered(e -> e.fill(Colors.over(t.surface().panel(), t.surface().hover())));
    return item;
  }

  private void select(int i, int mods) {
    if ((mods & Key.SHIFT) != 0) selection.extend(i, 0);
    else if ((mods & Key.CONTROL) != 0) selection.toggle(i, 0);
    else selection.select(i, 0);
  }

  private boolean key(Key k, int count, Runnable copy) {
    int mods = k.modifiers();
    if (mods == Key.CONTROL && k.name().equals("A")) {
      selection.selectAll(count);
      return true;
    }
    if (mods == Key.CONTROL && (k.name().equals("C") || k.name().equals("Insert"))) {
      if (!selection.isEmpty()) copy.run();
      return true;
    }
    if ((mods & (Key.ALT | Key.META)) != 0) return false;
    int target = switch (k.name()) {
      case "Home" -> 0;
      case "End" -> count - 1;
      case "ArrowUp" -> selection.row() - 1;
      case "ArrowDown" -> selection.row() + 1;
      case "PageUp" -> selection.row() - page;
      case "PageDown" -> selection.row() + page;
      default -> Integer.MIN_VALUE;
    };
    if (target == Integer.MIN_VALUE) return false;
    select(Math.clamp(target, 0, count - 1), mods & Key.SHIFT);
    return true;
  }

  static int tint(Theme t) {
    int panel = t.surface().panel();
    return Colors.mix(panel, t.accent().edge(), Colors.lightness(panel) > 50 ? .13 : .055);
  }
}
