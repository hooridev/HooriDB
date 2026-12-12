package dev.hoori.db.app;

import static com.rethinkj.ui.El.col;
import static com.rethinkj.ui.kit.Button.Variant.GHOST;
import static com.rethinkj.ui.kit.Button.Variant.SECONDARY;
import static com.rethinkj.ui.kit.Button.button;

import com.rethinkj.ui.El;
import com.rethinkj.ui.Key;
import com.rethinkj.ui.kit.Button;
import com.rethinkj.ui.kit.Callout;
import com.rethinkj.ui.kit.Card;
import com.rethinkj.ui.kit.DataGrid;
import com.rethinkj.ui.kit.Label;
import com.rethinkj.ui.kit.Menu;
import com.rethinkj.ui.kit.Properties;
import com.rethinkj.ui.kit.Split;
import com.rethinkj.ui.kit.Symbol;
import com.rethinkj.ui.kit.Theme;
import com.rethinkj.ui.kit.Toolbar;
import dev.hoori.db.core.catalog.Column;
import dev.hoori.db.core.catalog.ForeignKey;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.data.Missing;
import dev.hoori.db.core.data.Page;
import dev.hoori.db.core.data.Rows;
import java.util.ArrayList;
import java.util.List;
import java.util.StringJoiner;

/**
 * Shared formatting, filtering and grid navigation for foreign keys in the catalog tree, quick
 * documentation, console editor and table tabs.
 */
final class ForeignKeys {

  /** One outgoing reference from a column: the qualified target column and its non-default rules. */
  record ColumnTarget(String target, String rules) {}

  private ForeignKeys() {}

  /** Keys whose referencing table is {@code table} (self-references included). */
  static List<ForeignKey> outgoing(Table table, List<ForeignKey> keys) {
    if (keys == null || keys.isEmpty()) {
      return List.of();
    }
    return keys.stream().filter(k -> k.table().equals(table)).toList();
  }

  /** Outgoing foreign keys of {@code table} whose referencing columns include {@code column}. */
  static List<ForeignKey> outgoing(Table table, String column, List<ForeignKey> keys) {
    if (keys == null || keys.isEmpty()) {
      return List.of();
    }
    var result = new ArrayList<ForeignKey>();
    for (var key : keys) {
      if (key.table().equals(table) && key.columns().contains(column)) {
        result.add(key);
      }
    }
    return result;
  }

  /** Keys whose referenced table is {@code table} (self-references included). */
  static List<ForeignKey> incoming(Table table, List<ForeignKey> keys) {
    if (keys == null || keys.isEmpty()) {
      return List.of();
    }
    return keys.stream().filter(k -> k.referenced().equals(table)).toList();
  }

  /** Whether {@code column} participates in any outgoing foreign key of its table. */
  static boolean isOutgoingColumn(Column column, List<ForeignKey> keys) {
    if (keys == null || keys.isEmpty()) {
      return false;
    }
    var table = column.table();
    for (var key : keys) {
      if (key.table().equals(table) && key.columns().contains(column.name())) {
        return true;
      }
    }
    return false;
  }

  /**
   * The tree row detail of a column: its type, followed by the referenced column(s) where it is
   * part of one or more outgoing foreign keys.
   */
  static String columnDetail(Column column, List<ForeignKey> keys) {
    var targets =
        columnTargets(column, keys, null).stream().map(ColumnTarget::target).toList();
    return targets.isEmpty() ? column.type() : column.type() + " → " + String.join(", ", targets);
  }

  /** Each outgoing foreign key target of {@code column}, with its non-default rules. */
  static List<ColumnTarget> columnTargets(Column column, List<ForeignKey> keys, Provider provider) {
    if (keys == null || keys.isEmpty()) {
      return List.of();
    }
    var table = column.table();
    var result = new ArrayList<ColumnTarget>();
    for (var key : keys) {
      if (!key.table().equals(table)) {
        continue;
      }
      int count = Math.min(key.columns().size(), key.referencedColumns().size());
      for (int i = 0; i < count; i++) {
        if (key.columns().get(i).equals(column.name())) {
          var target = otherTable(table, key.referenced()) + "."
              + key.referencedColumns().get(i);
          result.add(new ColumnTarget(target, rules(key, provider)));
        }
      }
    }
    return result;
  }

  /** Incoming foreign keys whose referenced columns include {@code column}. */
  static List<ForeignKey> referencingColumn(Column column, List<ForeignKey> keys) {
    if (keys == null || keys.isEmpty()) {
      return List.of();
    }
    var table = column.table();
    var result = new ArrayList<ForeignKey>();
    for (var key : keys) {
      if (key.referenced().equals(table) && key.referencedColumns().contains(column.name())) {
        result.add(key);
      }
    }
    return result;
  }

  /** The mapping and non-default rules of a foreign key, as seen from {@code table}. */
  static String detail(Table table, ForeignKey key, boolean incoming, Provider provider) {
    return mapping(table, key, incoming) + rules(key, provider);
  }

  /** The column mapping of a foreign key, qualifying the other table when its container differs. */
  static String mapping(Table table, ForeignKey key, boolean incoming) {
    var cols = "(" + String.join(", ", key.columns()) + ")";
    var refCols = "(" + String.join(", ", key.referencedColumns()) + ")";
    if (incoming) {
      return otherTable(table, key.table()) + cols + " → " + refCols;
    }
    return cols + " → " + otherTable(table, key.referenced()) + refCols;
  }

  /** Non-default referential rules formatted as {@code " · ON DELETE CASCADE"}, or empty. */
  static String rules(ForeignKey key, Provider provider) {
    var sb = new StringBuilder();
    appendRule(sb, "ON DELETE", key.onDelete(), provider);
    appendRule(sb, "ON UPDATE", key.onUpdate(), provider);
    return sb.toString();
  }

  /**
   * Context menu items for a table tab's grid: outgoing and incoming foreign key navigation for
   * the cell or row the menu opened on, followed by Refresh. On a row number ({@code col == -1})
   * offers all outgoing keys of the table and all incoming keys for the row; without a row
   * ({@code gridRow < 0}) offers Refresh alone. Reads missing keys on the lane only while the menu
   * is open.
   */
  static List<Menu.Item> gridMenu(
      State s, TableTab tab, boolean ofDocuments, int gridRow, int col) {
    if (ofDocuments) {
      return tab.menu.isOpen()
          ? tab.documentMenu(s, tab.documentAt(gridRow))
          : List.of(Menu.item("Refresh", () -> tab.refresh(s)).icon(Symbol.ARROW_CLOCKWISE));
    }
    var refresh = Menu.item("Refresh", () -> tab.refresh(s)).icon(Symbol.ARROW_CLOCKWISE);
    var profile = s.profile(tab.id);
    if (!tab.menu.isOpen()
        || profile == null
        || tab.table.kind() != Table.Kind.TABLE
        || !inGrid(tab, gridRow, col)) {
      return List.of(refresh);
    }
    var keys = s.catalog.foreignKeys(tab.id, tab.table);
    if (keys == null) {
      if (s.catalog.connected(tab.id)) {
        tab.readForeignKeys(s);
      }
      return List.of(refresh);
    }
    var outgoing = col < 0
        ? outgoing(tab.table, keys)
        : outgoing(tab.table, tab.columns.get(col).name(), keys);
    var incoming = incoming(tab.table, keys);
    if (outgoing.isEmpty() && incoming.isEmpty()) {
      return List.of(refresh);
    }
    return navigation(s, tab, gridRow, col, outgoing, incoming, refresh);
  }

  private static List<Menu.Item> navigation(
      State s,
      TableTab tab,
      int gridRow,
      int col,
      List<ForeignKey> outgoing,
      List<ForeignKey> incoming,
      Menu.Item refresh) {
    var items = new ArrayList<Menu.Item>();
    if (outgoing.size() == 1) {
      var fk = outgoing.getFirst();
      items.add(Menu.item(
              "Go to " + otherTable(tab.table, fk.referenced()), action(s, tab, gridRow, fk, true))
          .icon(Symbol.ARROW_RIGHT));
    } else if (outgoing.size() > 1) {
      var children = outgoing.stream()
          .map(fk -> Menu.item(
              label(otherTable(tab.table, fk.referenced()), fk), action(s, tab, gridRow, fk, true)))
          .toList();
      items.add(Menu.submenu("Go to", children).icon(Symbol.ARROW_RIGHT));
    }
    if (!outgoing.isEmpty() && col >= 0) {
      items.add(Menu.item(Preview.TITLE, tab.related.action(s, gridRow, col))
          .icon(Symbol.LINK)
          .shortcut(Key.CONTROL, "Q"));
    }
    if (!incoming.isEmpty()) {
      var children = incoming.stream()
          .map(fk -> Menu.item(
              label(otherTable(tab.table, fk.table()), fk), action(s, tab, gridRow, fk, false)))
          .toList();
      items.add(Menu.submenu("Referenced by", children).icon(Symbol.ARROW_LEFT));
    }
    items.add(Menu.separator());
    items.add(refresh);
    return items;
  }

  /** Whether {@code gridRow} is in the grid and {@code col} is a column or {@code -1} (row number). */
  private static boolean inGrid(TableTab tab, int gridRow, int col) {
    return tab.columns != null
        && gridRow >= 0
        && gridRow < tab.gridRowCount()
        && col >= -1
        && col < tab.columns.size();
  }

  /** A submenu item's label, by both column lists, which tell apart keys between two tables. */
  private static String label(String table, ForeignKey fk) {
    return table + " (" + String.join(", ", fk.columns()) + " → "
        + String.join(", ", fk.referencedColumns()) + ")";
  }

  /** What following the key from the row does, out to the referenced table or in from the other. */
  private static Runnable action(State s, TableTab tab, int gridRow, ForeignKey fk, boolean out) {
    var where = where(s, tab, gridRow, fk, out);
    var destination = out ? fk.referenced() : fk.table();
    return where == null ? null : () -> follow(s, tab, destination, where);
  }

  /** The same complete, committed key is required for a preview as for navigation. */
  static String where(State s, TableTab tab, int gridRow, ForeignKey fk, boolean out) {
    var from = out ? fk.columns() : fk.referencedColumns();
    var to = out ? fk.referencedColumns() : fk.columns();
    var profile = s.profile(tab.id);
    if (profile == null
        || !s.catalog.connected(tab.id)
        || from.isEmpty()
        || from.size() != to.size()) {
      return null;
    }
    var values = valuesFor(tab, gridRow, from);
    if (values.isEmpty()) {
      return null;
    }
    try {
      return Rows.where(profile.provider(), to, values);
    } catch (IllegalArgumentException _) {
      return null;
    }
  }

  /** The row's values of the columns, or none where one is not there whole and committed. */
  private static List<Object> valuesFor(TableTab tab, int gridRow, List<String> sourceColumns) {
    int pos = tab.positionOf(gridRow);
    var row = pos < 0 || !tab.loaded(pos) ? null : tab.rowValues(pos);
    if (row == null) {
      return List.of();
    }
    var values = new ArrayList<Object>(sourceColumns.size());
    for (var name : sourceColumns) {
      int index = tab.columnIndex(name);
      if (index < 0 || index >= row.size() || tab.isCellEdited(gridRow, index)) {
        return List.of();
      }
      var value = row.get(index);
      if (value == null || value == Missing.FIELD || !Cells.whole(value)) {
        return List.of();
      }
      values.add(value);
    }
    return values;
  }

  // The related table in the source's window, or where its tab is open.
  static void follow(State s, TableTab source, Table target, String where) {
    var group = s.tabs.groupOf(source);
    s.openWhere(source.id, target, where, group == null ? s.tabs.main().active() : group);
  }

  static String otherTable(Table self, Table other) {
    return other.container().equals(self.container())
        ? other.name()
        : other.container().name() + "." + other.name();
  }

  private static void appendRule(
      StringBuilder sb, String clause, ForeignKey.Rule rule, Provider provider) {
    if (isDefault(rule, provider)) {
      return;
    }
    sb.append(" · ").append(clause).append(' ').append(ruleName(rule));
  }

  private static boolean isDefault(ForeignKey.Rule rule, Provider provider) {
    if (rule == null || rule == ForeignKey.Rule.NO_ACTION) {
      return true;
    }
    return rule == ForeignKey.Rule.RESTRICT
        && provider != null
        && !provider.keepsDocuments()
        && provider.dialect().catalog().restrictIsNoAction();
  }

  private static String ruleName(ForeignKey.Rule rule) {
    return switch (rule) {
      case NO_ACTION -> "NO ACTION";
      case RESTRICT -> "RESTRICT";
      case CASCADE -> "CASCADE";
      case SET_NULL -> "SET NULL";
      case SET_DEFAULT -> "SET DEFAULT";
    };
  }

  /** An explicit look through one foreign key. Moving the cursor never starts a read. */
  static final class Preview {
    static final String TITLE = "Preview related row";
    private final TableTab tab;
    private Split.Position split;
    private int row = -1;
    private int column;
    private boolean focusGrid;
    private boolean narrow;
    private List<ForeignKey> choices;
    private ForeignKey key;
    private String where;
    private Lane.Asked reading;
    private Page page;
    private String error;

    Preview(TableTab tab) {
      this.tab = tab;
    }

    private Runnable toggle(State s) {
      return row >= 0
          ? this::close
          : action(s, tab.selection.row(), tab.layout.column(tab.selection.column()));
    }

    Toolbar.Item tool(State s) {
      return Toolbar.button(Symbol.LINK, row >= 0 ? "Close related row" : TITLE, toggle(s))
          .options(Button.options().shortcut(Key.CONTROL, "Q"));
    }

    DataGrid.Column column(State s, DataGrid.Column col, int index) {
      if (!isOutgoingColumn(tab.columns.get(index), s.catalog.foreignKeys(tab.id, tab.table))) {
        return col;
      }
      return col.actions(
          Theme.CURRENT.get().size().control(),
          r -> Button.icon(GHOST, Symbol.LINK, TITLE, action(s, r, index))
              .key("related-" + r + "-" + index)
              .keepFocus());
    }

    Runnable action(State s, int r, int c) {
      if (r < 0
          || r >= tab.gridRowCount()
          || c < 0
          || tab.selection.isEditing()
          || !s.catalog.connected(tab.id)) {
        return null;
      }
      int position = tab.positionOf(r);
      if (position < 0 || !tab.loaded(position)) {
        return null;
      }
      return () -> {
        close();
        tab.value.open = false;
        row = r;
        column = c;
        if (tab.selection.row() != r || tab.selection.column() != tab.layout.place(c)) {
          tab.selection.select(r, tab.layout.place(c));
        }
        if (s.catalog.foreignKeys(tab.id, tab.table) == null) {
          tab.readForeignKeys(s);
        } else {
          keysReady(s);
        }
      };
    }

    private boolean current() {
      return row >= 0
          && row < tab.gridRowCount()
          && row == tab.selection.row()
          && column == tab.layout.column(tab.selection.column())
          && !tab.value.open
          && !tab.selection.isEditing();
    }

    void keysReady(State s) {
      if (!current() || choices != null) {
        return;
      }
      var keys = s.catalog.foreignKeys(tab.id, tab.table);
      if (keys == null) {
        close();
        return;
      }
      choices = outgoing(tab.table, tab.columns.get(column).name(), keys);
      if (choices.isEmpty()) {
        choices = outgoing(tab.table, keys);
      } else if (choices.size() == 1) {
        var fk = choices.getFirst();
        var clause = where(s, tab, row, fk, true);
        if (clause != null) {
          read(s, fk, clause);
        }
      }
    }

    private void read(State s, ForeignKey fk, String clause) {
      var target = fk.referenced();
      var lane = s.catalog.lane(s, tab.id, target);
      if (lane == null) {
        close();
        return;
      }
      key = fk;
      where = clause;
      var live = s.catalog.live(tab.id);
      // One extra row distinguishes a unique match from a non-unique reference without a count.
      reading = lane.ask(
          s.app,
          "preview " + target.name(),
          Lane.Priority.VIEW,
          link -> link.read(target, link.columns(target), 0, 2, new Rows.Filter(clause, "")),
          result -> {
            reading = null;
            page = result;
          },
          e -> {
            reading = null;
            var problem = TableTab.problem(e);
            var detail = CatalogTree.words(live, TableTab.detail(e));
            if (problem == TableTab.Problem.LOST || problem == TableTab.Problem.DISCARDED) {
              s.catalog.lost(s, live, detail, problem == TableTab.Problem.DISCARDED);
            } else {
              failed(detail);
            }
          });
    }

    void failed(String detail) {
      if (row >= 0) {
        error = detail == null ? "Read failed" : detail;
      }
    }

    void stop(List<Lane.Asked> gone) {
      if (reading != null) {
        gone.add(reading);
        reading = null;
      }
      clear();
    }

    private void clear() {
      row = -1;
      choices = null;
      key = null;
      where = null;
      page = null;
      error = null;
    }

    private void close() {
      if (reading != null) {
        reading.cancel();
        reading = null;
      }
      clear();
      focusGrid = true;
    }

    El around(State s, El grid) {
      if (tab.table.kind() != Table.Kind.TABLE) {
        return grid;
      }
      if (row >= 0 && !valid(s)) {
        close();
        focusGrid = false;
      }
      float unit = Theme.CURRENT.get().size().control();
      El view = row < 0 ? grid : withPanel(s, grid, unit);
      if (focusGrid) {
        (row >= 0 && narrow ? view : grid).takeFocus(new Object());
        focusGrid = false;
      }
      return col()
          .grow(1)
          .minSize(0, 0)
          .onResize((w, _) -> narrow = w < 20 * unit)
          .onKey(k -> handle(s, k))
          .child(view.grow(1));
    }

    private boolean valid(State s) {
      if (!current() || !s.catalog.connected(tab.id)) {
        return false;
      }
      if (choices != null && s.catalog.foreignKeys(tab.id, tab.table) == null) {
        return false;
      }
      return key == null || where.equals(where(s, tab, row, key, true));
    }

    private El withPanel(State s, El grid, float unit) {
      El details = panel(s);
      if (narrow) {
        return details.defaultFocus();
      }
      var first = Split.Position.second(14 * unit);
      return Split.split(
          Split.Direction.ROW,
          split == null ? first : split,
          first,
          p -> split = p,
          grid,
          8 * unit,
          details,
          10 * unit);
    }

    private boolean handle(State s, Key k) {
      if (row >= 0 && k.modifiers() == 0 && k.name().equals("Escape")) {
        close();
        return true;
      }
      if (k.modifiers() == Key.CONTROL && k.name().equalsIgnoreCase("Q")) {
        var run = toggle(s);
        if (run != null) {
          run.run();
          return true;
        }
      }
      return false;
    }

    private El panel(State s) {
      var t = Theme.CURRENT.get();
      String title = key == null ? "Related row" : otherTable(tab.table, key.referenced());
      var body = col().gap(t.space().m()).padding(t.space().l());
      if (key != null) {
        body.child(
            Label.label(Label.Variant.MUTED, mapping(tab.table, key, false)).wrapText());
      }
      if (error != null) {
        body.child(Callout.callout(Callout.Kind.DANGER, "Cannot preview this row", error));
      } else if (choices == null || reading != null) {
        body.child(Skeletons.code("Reading related row"));
      } else if (key == null) {
        choose(s, body);
      } else {
        show(s, body);
      }
      return col()
          .minSize(0, 0)
          .child(Card.toolbar(title, null, Button.close(this::close).key("related-close")))
          .child(body.scroll().scrollbars(t.scrollbars()).grow(1).minSize(0, 0));
    }

    private void choose(State s, El body) {
      if (choices.isEmpty()) {
        body.child(Label.label("This table has no outgoing foreign keys.").wrapText());
        return;
      }
      boolean unavailable = false;
      for (var fk : choices) {
        var clause = where(s, tab, row, fk, true);
        unavailable |= clause == null;
        body.child(button(
            SECONDARY,
            mapping(tab.table, fk, false),
            clause == null ? null : () -> read(s, fk, clause)));
      }
      if (unavailable) {
        body.child(Label.label(
                Label.Variant.MUTED,
                "A preview needs a complete, committed key with no NULL values.")
            .wrapText());
      }
    }

    private void show(State s, El body) {
      if (page.rows().isEmpty()) {
        body.child(Label.label("No matching row."))
            .child(Label.label(Label.Variant.MUTED, where).wrapText());
      } else {
        if (page.rows().size() > 1) {
          body.child(Label.label(Label.Variant.MUTED, "First of multiple matches"));
        }
        var fields = new ArrayList<Properties.Property>();
        var moments = Cells.Moments.of(s);
        for (int i = 0; i < page.fields().size(); i++) {
          Object value = page.rows().getFirst().get(i);
          var name = page.fields().get(i).name();
          String text = value == null ? "NULL" : Cells.text(value, moments);
          fields.add(Properties.property(name, Cells.whole(value) ? text : text + "…"));
        }
        body.child(Properties.properties(fields, s.app.clipboard()));
      }
      body.child(button(
              SECONDARY,
              Symbol.ARROW_RIGHT,
              "Open table",
              () -> follow(s, tab, key.referenced(), where))
          .key("related-open"));
      body.child(button(GHOST, Symbol.CODE, "Draft JOIN", () -> draft(s)).key("related-join"));
    }

    private void draft(State s) {
      var group = s.tabs.groupOf(tab);
      var profile = s.profile(tab.id);
      if (group != null && profile != null) {
        s.openInConsole(
            tab.id, group, tab.table.container().database().name(), join(profile.provider(), key));
      }
    }

    /** A structural query only. The values of the row never enter console text. */
    static String join(Provider provider, ForeignKey key) {
      var on = new StringJoiner("\n  AND ");
      for (int i = 0; i < key.columns().size(); i++) {
        on.add("src." + provider.quote(key.columns().get(i)) + " = ref."
            + provider.quote(key.referencedColumns().get(i)));
      }
      return "SELECT src.*, ref.*\nFROM " + Rows.qualified(provider, key.table()) + " AS src\nJOIN "
          + Rows.qualified(provider, key.referenced()) + " AS ref\n  ON " + on;
    }
  }
}
