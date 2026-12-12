package dev.hoori.db.app;

import static com.rethinkj.ui.El.col;
import static com.rethinkj.ui.El.el;
import static com.rethinkj.ui.El.row;
import static com.rethinkj.ui.kit.Button.Variant.GHOST;
import static com.rethinkj.ui.kit.Button.Variant.PRIMARY;
import static com.rethinkj.ui.kit.Button.Variant.SECONDARY;
import static com.rethinkj.ui.kit.Button.button;
import static com.rethinkj.ui.kit.Icon.icon;
import static dev.hoori.db.app.SyncTab.clipped;
import static dev.hoori.db.app.SyncTab.connection;
import static dev.hoori.db.app.SyncTab.count;
import static dev.hoori.db.app.SyncTab.grow;
import static dev.hoori.db.app.SyncTab.line;
import static dev.hoori.db.app.SyncTab.muted;
import static dev.hoori.db.app.SyncTab.paired;
import static dev.hoori.db.app.SyncTab.strong;

import com.rethinkj.ui.App;
import com.rethinkj.ui.Colors;
import com.rethinkj.ui.Cursor;
import com.rethinkj.ui.El;
import com.rethinkj.ui.Style;
import com.rethinkj.ui.kit.Badge;
import com.rethinkj.ui.kit.Button;
import com.rethinkj.ui.kit.Checkbox;
import com.rethinkj.ui.kit.DataGrid;
import com.rethinkj.ui.kit.Divider;
import com.rethinkj.ui.kit.Icon;
import com.rethinkj.ui.kit.Label;
import com.rethinkj.ui.kit.Menu;
import com.rethinkj.ui.kit.Popover;
import com.rethinkj.ui.kit.Segmented;
import com.rethinkj.ui.kit.Select;
import com.rethinkj.ui.kit.Symbol;
import com.rethinkj.ui.kit.Theme;
import com.rethinkj.ui.kit.Tooltip;
import dev.hoori.db.core.data.Cut;
import dev.hoori.db.core.data.Kind;
import dev.hoori.db.core.sync.Choice;
import dev.hoori.db.core.sync.Choice.Sort;
import dev.hoori.db.core.sync.Difference;
import dev.hoori.db.core.sync.Pairing.Pair;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/** The visible page and its inspector. Only the checkboxes and All/None change the write set. */
final class SyncResults {
  private static final String ALL = "All changes";
  private static final String CHANGES_TITLE = "Changes";
  private static final String ROW_DETAILS = "Row details";
  private static final String REVIEW = "Review SQL…";
  private static final String SAVE = "Save as script…";
  private static final String COLUMNS = "Columns";
  private static final List<String> VIEWS = List.of("Current", "New");
  private static final List<String> COLUMN_MODES = List.of("Changed columns", "All columns");
  private static final int FIRST = 2;

  private final SyncTab tab;
  private final DataGrid.Selection selection = new DataGrid.Selection(DataGrid.Mode.CELLS);
  private final Menu.State columnsMenu = new Menu.State();
  private final Popover.State inspect = new Popover.State();
  private final Popover.State changes = new Popover.State();
  private List<Change> page = List.of();
  private List<Change> shown = List.of();
  private List<Pair> fields = List.of();
  private List<Pair> changed = List.of();
  private float[] widths = new float[0];
  private Sort filter;
  private boolean current;
  private boolean allColumns;
  private boolean full;
  private float height;
  private String pairingText;
  private String keys;

  SyncResults(SyncTab tab) {
    this.tab = tab;
  }

  // Keep the two original column orders. A missing row is distinct from a cell containing SQL NULL.
  private record Change(Choice.Row row, List<Object> before, List<Object> after, Set<Pair> cells) {
    static Change of(Sync.Kept kept) {
      return switch (kept.difference()) {
        case Difference.OnlyInSource(var source) -> new Change(kept.row(), null, source, Set.of());
        case Difference.OnlyInTarget(var target) -> new Change(kept.row(), target, null, Set.of());
        case Difference.Different(var source, var target, var columns) ->
          new Change(kept.row(), target, source, Set.copyOf(columns));
      };
    }

    Object value(Pair pair, boolean old) {
      if (old) {
        return before == null ? "—" : before.get(pair.target());
      }
      if (after == null) {
        return "—";
      }
      // An UPDATE writes only the values that actually differ (e.g. 1.0 equals 1.00).
      return before != null && !cells.contains(pair)
          ? before.get(pair.target())
          : after.get(pair.source());
    }

    DataGrid.Status status() {
      return switch (row.sort()) {
        case INSERT -> DataGrid.Status.NEW;
        case DELETE -> DataGrid.Status.DELETED;
        case UPDATE -> DataGrid.Status.CHANGED;
      };
    }
  }

  void clear() {
    page = List.of();
    shown = List.of();
    selection.reset();
    changes.close();
    columnsMenu.close();
    inspect.close();
  }

  void load(Sync.Compared compared, boolean first) {
    var pairing = compared.pairing();
    page = compared.kept().stream().map(Change::of).toList();
    pairingText = paired(pairing);
    keys = pairing.key().stream().map(this::name).collect(Collectors.joining(", "));
    if (first || widths.length != pairing.sourceColumns().size()) {
      widths = new float[pairing.sourceColumns().size()];
      Arrays.fill(widths, -1);
      filter = null;
    }
    var ordered = new ArrayList<>(pairing.key());
    var key = Set.copyOf(ordered);
    pairing.columns().stream().filter(p -> !key.contains(p)).forEach(ordered::add);
    fields = List.copyOf(ordered);
    var modified = page.stream().flatMap(d -> d.cells().stream()).collect(Collectors.toSet());
    changed = modified.isEmpty()
        ? fields
        : fields.stream().filter(p -> key.contains(p) || modified.contains(p)).toList();
    filter(filter);
  }

  private void filter(Sort sort) {
    filter = sort;
    shown =
        sort == null ? page : page.stream().filter(d -> d.row().sort() == sort).toList();
    selection.reset();
    changes.close();
    if (!shown.isEmpty()) {
      selection.select(0, FIRST);
    }
  }

  private String name(Pair p) {
    return tab.compared.pairing().sourceColumns().get(p.source()).name();
  }

  private String key(Change d) {
    var pairs = tab.compared.pairing().key();
    var values = new ArrayList<String>();
    for (int i = 0; i < pairs.size(); i++) {
      values.add(name(pairs.get(i)) + " " + d.row().key().get(i));
    }
    return String.join(", ", values);
  }

  private static String number(long n) {
    return String.format(Locale.ROOT, "%,d", n);
  }

  private static String action(Sort sort) {
    return switch (sort) {
      case INSERT -> "Insert";
      case DELETE -> "Delete";
      case UPDATE -> "Update";
    };
  }

  private static El sign(Sort sort) {
    return switch (sort) {
      case INSERT -> icon(Symbol.ADD, Icon.Variant.SUCCESS, 16);
      case UPDATE -> icon(Symbol.EDIT, Icon.Variant.ACCENT, 16);
      case DELETE -> icon(Symbol.SUBTRACT, Icon.Variant.DANGER, 16);
    };
  }

  private static El glyph(Icon symbol) {
    return icon(symbol, Icon.Variant.MUTED, 16);
  }

  private static El heading(String text) {
    return strong(text).fontSize(16);
  }

  private static El small(String text) {
    return muted(text).fontSize(12);
  }

  private static El rule() {
    return Divider.divider().shrink(0);
  }

  El view(State s, App<State> app, float width) {
    boolean sidebar = width >= 790;
    float room = sidebar ? width - 215 : width;
    var main = grow(col()).children(toolbar(sidebar, room), rule(), differences(s, app, room));
    if (!sidebar) {
      main.children(rule(), actions(s, true, width < 540));
    }
    return grow(row())
        .onResize((_, h) -> height = h)
        .children(sidebar ? rail(s) : null, sidebar ? Divider.vertical() : null, main);
  }

  private El rail(State s) {
    var t = Theme.CURRENT.get();
    return col()
        .w(214)
        .shrink(0)
        .fill(t.surface().raised())
        .children(
            grow(col()).scroll().scrollbars(t.scrollbars()).child(groups()),
            actions(s, false, false));
  }

  private El groups() {
    var tally = tab.compared.tally();
    var nav = col()
        .padding(0, 11)
        .gap(3)
        .shrink(0)
        .children(
            line()
                .h(49)
                .padding(0, 9)
                .children(
                    heading(CHANGES_TITLE),
                    grow(el()),
                    Tooltip.tooltip(
                        muted("Apply").fontSize(12), "Include this kind of change on every page")),
            category(null, tally.differences()),
            category(Sort.INSERT, tally.onlyInSource()),
            category(Sort.UPDATE, tally.different()),
            category(Sort.DELETE, tally.onlyInTarget()),
            line()
                .h(37)
                .padding(0, 10)
                .label(count(tally.equal(), "row") + " equal")
                .children(
                    glyph(Symbol.CHECKMARK_CIRCLE),
                    muted("Equal"),
                    grow(el()),
                    muted(number(tally.equal()))));
    var info = col()
        .padding(10, 20, 16, 20)
        .gap(15)
        .shrink(0)
        .children(
            rule(),
            Tooltip.tooltip(
                line()
                    .label(pairingText)
                    .key("pairing")
                    .children(
                        glyph(Symbol.KEY),
                        muted("Match by"),
                        grow(el()),
                        strong(keys).minSize(0, 0).ellipsis()),
                pairingText),
            stat(Symbol.TABLE_SIMPLE, COLUMNS, fields.size()),
            stat(Symbol.DATABASE, "Source rows", tally.sourceRows()),
            stat(Symbol.DATABASE, "Target rows", tally.targetRows()));
    return col().shrink(0).children(nav, info);
  }

  private static El stat(Icon symbol, String title, long n) {
    return line().children(glyph(symbol), muted(title), grow(el()), strong(number(n)));
  }

  private static String group(Sort sort) {
    return sort == null ? ALL : action(sort) + "s";
  }

  private static String description(Sort sort) {
    return switch (sort) {
      case INSERT -> "only in the source";
      case UPDATE -> "that differ";
      case DELETE -> "only in the target";
    };
  }

  private El category(Sort sort, long n) {
    var t = Theme.CURRENT.get();
    var text = group(sort);
    var active = sort == filter;
    var title = switch (sort) {
      case null -> count(n, "change");
      case UPDATE -> count(n, "row") + " different";
      case INSERT, DELETE -> count(n, "row") + " " + description(sort);
    };
    var item = grow(line())
        .h(38)
        .padding(0, 8)
        .gap(8)
        .key(sort == null ? "filter-all" : "filter-" + sort.name().toLowerCase(Locale.ROOT))
        .role("button")
        .label(text)
        .selected(active)
        .focusable()
        .focusRing(t.accent().edge())
        .radius(7)
        .cursor(Cursor.POINTER)
        .onPress(() -> filter(sort))
        .fill(active ? StatementList.tint(t) : t.surface().raised())
        .whenHovered(e -> e.fill(t.surface().hover()))
        .children(
            sort == null ? glyph(Symbol.TEXT_BULLET_LIST_LTR) : sign(sort),
            active ? strong(text) : Label.label(text).fontSize(13),
            grow(el()),
            strong(number(n)).label(title));
    return line().gap(5).children(item, sort == null ? el().w(22) : include(sort));
  }

  private El include(Sort sort) {
    var label = action(sort) + " rows " + description(sort);
    return Tooltip.tooltip(
        Checkbox.checkbox(
                tab.choice.of(sort),
                tab.busy() ? null : () -> tab.choice = tab.choice.with(sort, !tab.choice.of(sort)))
            .label(label),
        label + " on all pages");
  }

  private El actions(State s, boolean compact, boolean shortLabels) {
    var reason = tab.cannotApply(s);
    var chosen = tab.selectedChanges();
    Runnable review = reason == null ? tab::openPreview : null;
    Runnable script = tab.busy() || chosen == 0 ? null : () -> tab.saveScript(s);
    var save = shortLabels
        ? Button.icon(SECONDARY, Symbol.SAVE, SAVE, script)
        : button(SECONDARY, Symbol.SAVE, SAVE, script);
    var apply = button(PRIMARY, Symbol.CODE, REVIEW, review).key("apply");
    if (reason != null) {
      Tooltip.tooltip(apply, reason);
    }
    save.key("save-script");
    var count = number(chosen) + " selected";
    var selected =
        clipped(strong(count), count).label(count + " across all changes. " + tab.status());
    if (compact) {
      return line().padding(8, 10).shrink(0).children(selected, grow(el()), save, apply);
    }
    return col()
        .padding(10, 16, 16, 16)
        .gap(9)
        .shrink(0)
        .children(
            line().gap(0).children(selected, grow(el()), bulk(true), bulk(false)),
            filter == null ? null : small("Across all changes"),
            save.wFull(),
            apply.wFull());
  }

  private El bulk(boolean all) {
    var text = all ? "All" : "None";
    var choice = all ? Choice.ALL : Choice.NONE;
    return button(GHOST, text, tab.busy() ? null : () -> tab.choice = choice)
        .label("Choose " + text.toLowerCase(Locale.ROOT));
  }

  private El toolbar(boolean sidebar, float room) {
    var title = group(filter);
    var bar = line().h(height < 400 ? 42 : 51).padding(0, sidebar ? 17 : 10).shrink(0);
    if (sidebar) {
      bar.children(heading(title), Badge.badge(number(shown.size())));
    } else {
      var anchor = room < 510
          ? Button.icon(GHOST, Symbol.TEXT_BULLET_LIST_LTR, title, changes::toggle)
          : button(GHOST, Symbol.TEXT_BULLET_LIST_LTR, title, changes::toggle);
      var panel = col()
          .w(225)
          .h(Math.clamp(height, 200, 435))
          .children(
              grow(col()).scroll().scrollbars(Theme.CURRENT.get().scrollbars()).child(groups()),
              rule(),
              line().children(bulk(true), bulk(false)));
      bar.child(Popover.popover(anchor.key("changes"), changes, CHANGES_TITLE, panel));
    }
    var modes =
        Segmented.segmented(VIEWS, current ? 0 : 1, i -> current = i == 0).label("Target values");
    var columns = Select.select(
            COLUMN_MODES,
            showAll() ? 1 : 0,
            columnsMenu,
            changed.size() == fields.size() ? null : this::showColumns)
        .label(COLUMNS)
        .w(166);
    bar.children(grow(el()), modes);
    if (room >= 385) {
      return bar.child(columns);
    }
    return col()
        .shrink(0)
        .children(bar, line().padding(0, 10, 6, 10).children(muted(COLUMNS), grow(el()), columns));
  }

  private void showColumns(int index) {
    allColumns = index == 1;
    int row = selection.row();
    selection.reset();
    if (row >= 0) {
      selection.select(row, FIRST);
    }
  }

  private boolean showAll() {
    return allColumns || changed.size() == fields.size();
  }

  private El differences(State s, App<State> app, float room) {
    if (page.isEmpty()) {
      return grow(tab.noDifferences());
    }
    if (shown.isEmpty()) {
      return grow(col())
          .center()
          .gap(12)
          .children(
              muted("No " + group(filter).toLowerCase(Locale.ROOT) + " on this page."),
              button(SECONDARY, ALL, () -> filter(null)));
    }
    var active = shown.get(Math.clamp(selection.row(), 0, shown.size() - 1));
    var moments = Cells.Moments.of(s);
    var pane = grow(col()).child(grid(app, room, moments));
    boolean shortTab = height < 340 || room < 385 && height < 420;
    if (shortTab) {
      var inspectRow = button(GHOST, Symbol.TABLE, ROW_DETAILS, inspect::toggle).key("inspect");
      return pane.children(
          rule(),
          line()
              .padding(3, 10)
              .children(
                  grow(clipped(strong(key(active)), key(active))),
                  Popover.popover(
                      inspectRow,
                      inspect,
                      ROW_DETAILS,
                      details(s, active, room, moments).w(Math.max(360, room - 38)))));
    }
    return pane.children(rule(), details(s, active, room, moments));
  }

  private El grid(App<State> app, float room, Cells.Moments moments) {
    var columns = new ArrayList<DataGrid.Column>();
    var visible = showAll() ? fields : changed;
    columns.add(new DataGrid.Column(
            "Apply",
            59,
            DataGrid.Align.LEFT,
            false,
            false,
            i -> tab.choice.takes(shown.get(i).row()) ? "Yes" : "No")
        .view(i -> check(shown.get(i))));
    columns.add(new DataGrid.Column(
            "Action",
            94,
            DataGrid.Align.LEFT,
            false,
            false,
            i -> action(shown.get(i).row().sort()))
        .view(i -> operation(shown.get(i))));
    int keysCount = tab.compared.pairing().key().size();
    for (Pair p : visible) {
      columns.add(column(p, moments, columns.size() - FIRST, keysCount));
    }
    var options = DataGrid.options()
        .select(selection)
        .copy(app.clipboard())
        .rowStyle(i -> i == selection.row() ? DataGrid.RowStyle.GROUP : null)
        .frozen(frozen(columns, room, keysCount))
        .onResize((c, width) -> {
          if (c >= FIRST) {
            widths[visible.get(c - FIRST).source()] = width;
          }
        })
        .status(
            i -> tab.choice.takes(shown.get(i).row())
                ? shown.get(i).status()
                : DataGrid.Status.UNCHANGED,
            (i, c) -> c >= FIRST && shown.get(i).cells().contains(visible.get(c - FIRST))
                ? DataGrid.Status.CHANGED
                : DataGrid.Status.UNCHANGED);
    return grow(Theme.CURRENT
        .with(gridTheme(), () -> DataGrid.dataGrid(columns, shown.size(), options))
        .key("differences-grid")
        .label("Differences"));
  }

  // Keep the key at the left while leaving space to scroll the remaining columns.
  private static int frozen(List<DataGrid.Column> columns, float room, int keysCount) {
    if (room < 320) {
      return 1;
    }
    float space = room - columns.getFirst().width() - columns.get(1).width();
    for (int i = FIRST; i < FIRST + keysCount; i++) {
      space -= columns.get(i).width();
      if (space <= 150) {
        return i;
      }
    }
    return FIRST + keysCount;
  }

  // Give a comparison more space than the data editor, retaining the user's density and accent.
  private Theme gridTheme() {
    var t = Theme.CURRENT.get();
    var g = t.grid();
    float extra = height < 440 ? 2f : 16f;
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

  private El check(Change d) {
    return row()
        .center()
        .grow(1)
        .child(Checkbox.checkbox(
                tab.choice.takes(d.row()),
                tab.busy() ? null : () -> tab.choice = tab.choice.flip(d.row()))
            .label("Apply " + key(d)));
  }

  private static El operation(Change d) {
    var sort = d.row().sort();
    return line().gap(5).children(sign(sort), Label.label(action(sort)).fontSize(13));
  }

  private DataGrid.Column column(Pair p, Cells.Moments moments, int index, int keyCount) {
    var c = tab.compared;
    var field = c.pairing().sourceColumns().get(p.source());
    var kind = c.fields().size() > p.source() ? c.fields().get(p.source()).kind() : null;
    boolean key = index < keyCount;
    if (widths[p.source()] < 0) {
      widths[p.source()] = initialWidth(key, kind);
    }
    var column =
        Cells.column(field, kind, widths, p.source(), i -> value(shown.get(i), p, key), moments);
    if (key) {
      return new DataGrid.Column(
              field.name(), column.width(), DataGrid.Align.LEFT, true, false, column.cell())
          .icon(Symbol.KEY)
          .cellTooltip(column.cellTooltip())
          .cellIcon(column.cellIcon());
    }
    return column
        .typeName(null)
        .icon(null)
        .view(i -> cell(shown.get(i), p, index == keyCount, column, moments));
  }

  private El cell(Change d, Pair p, boolean first, DataGrid.Column column, Cells.Moments moments) {
    boolean old = current || !tab.choice.takes(d.row());
    if (old && d.before() == null || !old && d.after() == null) {
      if (!first) {
        return el();
      }
      var note = old ? "No row in target" : "Row removed";
      return clipped(muted(note), note);
    }
    if (!d.cells().contains(p)) {
      return null;
    }
    var value = d.value(p, old);
    if (value instanceof Cut) {
      return null;
    }
    var t = Theme.CURRENT.get();
    var mark = el().size(5, 5).radius(3).fill(t.accent().edge());
    var result = line().gap(6).minSize(0, 0).grow(1);
    if (column.align() == DataGrid.Align.RIGHT) {
      result.justify(Style.Content.END);
    }
    var label = value == null ? small("NULL") : valueLabel(value, !old, moments);
    return result.children(mark, label);
  }

  private static float initialWidth(boolean key, Kind kind) {
    if (key) {
      return 86;
    }
    return switch (kind) {
      case DATE_TIME_ZONED, DATE_TIME -> 222;
      case null -> 150;
      default -> Math.clamp(Cells.width(kind) * 21, 112, 146);
    };
  }

  private Object value(Change d, Pair p, boolean key) {
    boolean old = current || !tab.choice.takes(d.row());
    if (key) {
      return d.value(p, d.before() != null);
    }
    return d.value(p, old);
  }

  private El details(State s, Change d, float room, Cells.Moments moments) {
    var t = Theme.CURRENT.get();
    var cols = tab.compared.pairing().columns();
    boolean update = d.row().sort() == Sort.UPDATE;
    var shownFields =
        update && !full ? cols.stream().filter(d.cells()::contains).toList() : cols;
    var rowName = tab.table.name() + " / " + key(d);
    var title = line()
        .h(42)
        .shrink(0)
        .padding(0, 12)
        .children(
            glyph(Symbol.TABLE),
            grow(clipped(strong(rowName), rowName)),
            operation(d),
            tab.choice.takes(d.row()) ? null : muted("Excluded"));
    if (update && d.cells().size() < cols.size()) {
      title.child(button(
              GHOST,
              full ? Symbol.CHEVRON_DOWN : Symbol.CHEVRON_UP,
              full ? "Changed fields" : "All " + cols.size() + " columns",
              () -> full = !full)
          .key("toggle-fields"));
    }
    boolean same = tab.id.equals(tab.target.id());
    var source = same ? SyncTab.path(tab.table) : connection(s, tab.id);
    var target = same ? SyncTab.path(tab.target.table()) : connection(s, tab.target.id());
    float fieldWidth = Math.clamp(room * .21f, 80, 146);
    var table = col()
        .fill(t.surface().panel())
        .radius(7)
        .border(1, t.border().subtle())
        .children(
            detailLine(fieldWidth)
                .h(33)
                .shrink(0)
                .fill(t.surface().band())
                .children(
                    small("Column").w(fieldWidth),
                    columnHeading("Current in " + target),
                    el().w(18),
                    columnHeading("New from " + source)),
            grow(col())
                .key("fields")
                .scrollbars(t.scrollbars())
                .rows(
                    shownFields.size(), 33, i -> detail(d, shownFields.get(i), fieldWidth, moments))
                .reveal(List.of(selection.row(), full, group(filter)), 0, 0, 1, 1));
    // Keep at least one full field visible and stop growing once every field fits.
    float size = Math.clamp(height * .48f - 54, 68f, 35f + shownFields.size() * 33f);
    return col()
        .fill(t.surface().raised())
        .shrink(0)
        .key("inspector")
        .children(title, col().padding(0, 12, 12, 12).child(table.h(size)));
  }

  private static El columnHeading(String title) {
    return grow(clipped(small(title), title));
  }

  private static El detailLine(float width) {
    return line().gap(width < 100 ? 4 : 9).padding(0, width < 100 ? 6 : 14);
  }

  private El detail(Change d, Pair p, float width, Cells.Moments moments) {
    var t = Theme.CURRENT.get();
    var field = name(p);
    boolean differs = d.cells().contains(p);
    var item = detailLine(width).h(33).border(1, 0, 0, 0, t.border().subtle());
    if (differs) {
      item.fill(StatementList.tint(t));
    }
    return item.children(
        clipped(differs ? strong(field) : muted(field), field).w(width),
        detailValue(d.value(p, true), false, moments),
        differs ? glyph(Symbol.ARROW_RIGHT) : el().w(18),
        detailValue(d.value(p, false), differs, moments));
  }

  private static El detailValue(Object value, boolean highlight, Cells.Moments moments) {
    if (value == null) {
      return grow(small("NULL"));
    }
    return grow(valueLabel(value, highlight, moments));
  }

  private static El valueLabel(Object value, boolean highlight, Cells.Moments moments) {
    var text = Cells.cell(value, moments);
    var label = Label.label(
            value instanceof String ? Label.Variant.NORMAL : Label.Variant.MONO, text)
        .fontSize(13);
    if (highlight) {
      label.color(Theme.CURRENT.get().accent().edge());
    }
    var cut = Cells.icon(value);
    if (cut != null) {
      return line()
          .minSize(0, 0)
          .gap(4)
          .children(Tooltip.tooltip(glyph(cut.symbol()), cut.tooltip()), clipped(label, text));
    }
    return clipped(label, text);
  }
}
