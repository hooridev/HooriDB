package dev.hoori.db.app;

import static com.rethinkj.ui.El.col;
import static com.rethinkj.ui.El.el;
import static com.rethinkj.ui.El.row;
import static com.rethinkj.ui.kit.Button.Variant.GHOST;
import static com.rethinkj.ui.kit.Button.Variant.SECONDARY;
import static com.rethinkj.ui.kit.Button.button;
import static com.rethinkj.ui.kit.Icon.icon;
import static com.rethinkj.ui.kit.Label.label;

import com.rethinkj.ui.App;
import com.rethinkj.ui.Cursor;
import com.rethinkj.ui.El;
import com.rethinkj.ui.Style;
import com.rethinkj.ui.editor.CodeEditor;
import com.rethinkj.ui.kit.Badge;
import com.rethinkj.ui.kit.Button;
import com.rethinkj.ui.kit.Card;
import com.rethinkj.ui.kit.DataGrid;
import com.rethinkj.ui.kit.Divider;
import com.rethinkj.ui.kit.Icon;
import com.rethinkj.ui.kit.Label;
import com.rethinkj.ui.kit.Symbol;
import com.rethinkj.ui.kit.Theme;
import com.rethinkj.ui.kit.Tooltip;
import dev.hoori.db.core.catalog.Schema;
import dev.hoori.db.core.find.Found;
import java.util.List;
import java.util.Locale;

/** One object search. Changing the filter or preview never queries the server. */
final class FindResults {
  private enum Filter {
    ALL,
    NAMES,
    DEFINITIONS
  }

  private static final int LIST_WIDTH = 350;
  private static final int STACK_AT = 690;
  private final FindTab tab;
  String query;
  private List<Found> all = List.of();
  private int definitions;
  private StatementList list;
  private Filter filter;
  private List<Found> shown;
  private Found previewed;
  private CodeEditor.State preview;
  private String matchLine;
  private float width;
  private float height;

  FindResults(FindTab tab) {
    this.tab = tab;
  }

  boolean isEmpty() {
    return all.isEmpty();
  }

  void show(String query, List<Found> results) {
    list = new StatementList();
    filter = Filter.ALL;
    previewed = null;
    preview = null;
    this.query = query;
    all = List.copyOf(results);
    definitions = (int) all.stream().filter(Found::inDefinition).count();
    shown = all;
    if (!shown.isEmpty()) list.selection.select(0, 0);
  }

  private void filter(Filter next) {
    if (filter == next) return;
    Found current = list.chosen(shown);
    filter = next;
    shown = switch (filter) {
      case ALL -> all;
      case NAMES -> all.stream().filter(f -> !f.inDefinition()).toList();
      case DEFINITIONS -> all.stream().filter(Found::inDefinition).toList();
    };
    list.selection.select(current == null ? 0 : Math.max(0, shown.indexOf(current)), 0);
  }

  El view(App<State> app, Theme t) {
    boolean stack = width < STACK_AT;
    int index = list.chosenIndex();
    var left = col().minSize(0, 0).children(filters(t), Divider.divider(), entries(app, t, index));
    if (stack) left.basis(0).grow(2);
    else left.w(LIST_WIDTH).shrink(0);
    return (stack ? col() : row())
        .grow(1)
        .minSize(0, 0)
        .key("object-results")
        .onResize(this::resize)
        .children(
            left, stack ? Divider.divider() : Divider.vertical(), inspector(app, t, index, stack));
  }

  private void resize(float w, float h) {
    width = w;
    height = h;
    // Keep the selection visible when the editor moves below the list or loses height.
    if (preview != null) preview.select(preview.caret(), preview.anchor());
  }

  private boolean shortList() {
    return width < STACK_AT && height < 300;
  }

  private El filters(Theme t) {
    return line()
        .gap(16)
        .padding(0, 16)
        .h(shortList() ? 32 : 43)
        .shrink(0)
        .role("group")
        .label(FindTab.count(all.size(), "object", "objects"))
        .children(
            choice(t, Filter.ALL, "All", all.size()),
            choice(t, Filter.NAMES, "Names", all.size() - definitions),
            choice(t, Filter.DEFINITIONS, "Definitions", definitions));
  }

  private El choice(Theme t, Filter value, String title, int count) {
    boolean active = filter == value;
    var item = line()
        .key(value.name().toLowerCase(Locale.ROOT))
        .h(shortList() ? 32 : 43)
        .gap(6)
        .minSize(0, 0)
        .role("button")
        .label(title)
        .selected(active)
        .disabled(count == 0)
        .border(0, 0, active ? 2 : 0, 0, t.accent().edge())
        .padding(active ? 2 : 0, 1, 0, 1)
        .children(
            text(active ? Label.Variant.STRONG : Label.Variant.MUTED, title, 13),
            Badge.badge(Integer.toString(count)));
    if (count > 0)
      item.focusable()
          .focusRing(t.accent().edge())
          .cursor(Cursor.POINTER)
          .whenHovered(e -> e.fill(t.surface().hover()))
          .onPress(() -> filter(value));
    return item;
  }

  private El entries(App<State> app, Theme t, int index) {
    int rowHeight = shortList() ? 34 : 64;
    var entries = list.view(t, shown.size(), () -> copyRows(app))
        .key("objects")
        .label("Results")
        .grow(1)
        .minSize(0, 0)
        .rows(shown.size(), rowHeight, i -> item(t, i, rowHeight))
        .onKeyFirst(k -> {
          if (index < 0 || !k.name().equals("Enter") || k.modifiers() != 0) return false;
          tab.open(tab.state, shown.get(index));
          return true;
        });
    if (index >= 0)
      entries.reveal(
          List.of(list, filter, index, width, height), 0, index * (float) rowHeight, 0, rowHeight);
    return entries;
  }

  private El item(Theme t, int i, int rowHeight) {
    var f = shown.get(i);
    boolean active = list.selection.isRowSelected(i);
    var body = line()
        .gap(12)
        .h(rowHeight)
        .key("object-" + i)
        .label(f.name())
        .children(
            icon(symbol(f), active ? Icon.Variant.ACCENT : Icon.Variant.MUTED, 20),
            col()
                .gap(5)
                .minSize(0, 0)
                .grow(1)
                .children(
                    text(active ? Label.Variant.STRONG : Label.Variant.NORMAL, f.name(), 14),
                    shortList() ? null : text(Label.Variant.MUTED, description(f), 12)),
            f.inDefinition() ? muted(Symbol.CODE) : null);
    return list.item(t, body, i, () -> tab.open(tab.state, f));
  }

  private String description(Found f) {
    String path = f.container().name();
    if (hasOwner(f)) path += "." + f.table().name();
    return kind(f.kind()) + "   ·   " + path;
  }

  private static boolean hasOwner(Found f) {
    return f.table() != null && (f.kind() == Found.Kind.COLUMN || f.kind() == Found.Kind.TRIGGER);
  }

  private Icon symbol(Found f) {
    return switch (f.kind()) {
      case TABLE, VIEW -> CatalogModel.tableIcon(tab.state, tab.id, f.table());
      case COLUMN -> Symbol.COLUMN_SINGLE;
      case FUNCTION, PROCEDURE -> Symbol.CODE;
      case TRIGGER -> Symbol.FLASH;
    };
  }

  /** Keep the original clipboard columns, including the excerpt around a definition match. */
  private void copyRows(App<State> app) {
    var columns = List.of(
        new DataGrid.Column(
            "Name", 200, DataGrid.DataType.TEXT, i -> shown.get(i).name()),
        new DataGrid.Column(
            "Kind", 100, DataGrid.DataType.TEXT, i -> kind(shown.get(i).kind())),
        new DataGrid.Column("In", 160, DataGrid.DataType.TEXT, i -> in(shown.get(i))),
        new DataGrid.Column("Match", 360, DataGrid.DataType.TEXT, i -> matchText(shown.get(i))));
    app.clipboard().write(DataGrid.copyText(columns, list.selection.ranges(), false, ""));
  }

  private String in(Found f) {
    return hasOwner(f) ? tab.name(f.table()) : f.container().name();
  }

  private El inspector(App<State> app, Theme t, int index, boolean stack) {
    var pane = col().grow(3).basis(0).minSize(0, 0).fill(t.surface().raised());
    if (index < 0) return pane.center().child(label(Label.Variant.MUTED, "Select a result"));
    Found f = shown.get(index);
    boolean compact = height < (stack ? 450 : 310);
    int gap = compact ? 8 : 20;
    var detail =
        col().minSize(0, 0).grow(1).padding(gap).gap(gap).child(heading(app, t, f, compact));
    if (f.showsDefinition()) {
      detail.child(definition(app, t, f, compact));
    } else {
      detail.child(
          col().grow(1).minSize(0, 0).scroll().scrollbars(t.scrollbars()).child(location(f)));
    }
    pane.child(detail);
    if (!compact) pane.children(Divider.divider(), footer(f, index));
    return pane;
  }

  private El heading(App<State> app, Theme t, Found f, boolean compact) {
    String action = f.showsDefinition() ? "Open definition" : "Show in tree";
    Icon glyph = f.showsDefinition() ? Symbol.OPEN : Symbol.LOCATION;
    Runnable open = () -> tab.open(tab.state, f);
    var title = col()
        .gap(4)
        .minSize(0, 0)
        .grow(1)
        .child(text(Label.Variant.STRONG, f.name(), compact ? 14 : 18));
    if (!compact) title.child(text(Label.Variant.MUTED, description(f), 13));
    int size = compact ? 28 : 42;
    float room = width < STACK_AT ? width : width - LIST_WIDTH;
    return line()
        .gap(12)
        .shrink(0)
        .children(
            el().size(size, size)
                .center()
                .radius(8)
                .fill(StatementList.tint(t))
                .child(icon(symbol(f), Icon.Variant.ACCENT, compact ? 18 : 22)),
            title,
            compact && f.showsDefinition() ? copy(app, f) : null,
            compact || room < 440
                ? Button.icon(SECONDARY, glyph, action, open)
                : button(SECONDARY, glyph, action, open));
  }

  private El location(Found f) {
    var path = col().gap(11).padding(16).child(label(Label.Variant.STRONG, "Location"));
    int depth = 0;
    path.child(part(depth++, Symbol.DATABASE, f.container().database().name(), false));
    if (f.container() instanceof Schema schema)
      path.child(part(depth++, Symbol.FOLDER_OPEN, schema.name(), false));
    if (hasOwner(f))
      path.child(part(
          depth++,
          CatalogModel.tableIcon(tab.state, tab.id, f.table()),
          f.table().name(),
          false));
    path.child(part(depth, symbol(f), f.name(), true));
    return Card.flush(path).shrink(0);
  }

  private static El part(int depth, Icon glyph, String name, boolean last) {
    return line()
        .padding(0, 0, 0, 20 * depth)
        .children(
            depth == 0 ? null : icon(Symbol.CHEVRON_RIGHT, Icon.Variant.MUTED, 14),
            last ? icon(glyph, Icon.Variant.ACCENT, 18) : muted(glyph),
            text(last ? Label.Variant.STRONG : Label.Variant.NORMAL, name, 13));
  }

  private El definition(App<State> app, Theme t, Found f, boolean compact) {
    if (previewed != f) prepare(f);
    var profile = tab.state.profile(tab.id);
    var syntax = profile == null ? StandardSyntax.of() : Syntax.of(profile.provider());
    var editor = CodeEditor.embedded(
            CodeEditor.codeEditor(app, f.definition(), preview, syntax, null))
        .key("definition")
        .label("Definition preview")
        .minSize(0, 0)
        .basis(0)
        .grow(1);
    if (compact) return Card.flush(editor).minSize(0, 0).grow(1);
    var head = line()
        .padding(0, 12)
        .h(42)
        .shrink(0)
        .fill(t.surface().band())
        .children(
            muted(Symbol.CODE),
            label(Label.Variant.STRONG, "Definition").fontSize(13),
            f.inDefinition() ? text(Label.Variant.MUTED, matchLine, 12) : null,
            el().grow(1),
            copy(app, f));
    return Card.flush(col().minSize(0, 0).grow(1).children(head, Divider.divider(), editor))
        .minSize(0, 0)
        .grow(1);
  }

  private static El copy(App<State> app, Found f) {
    return Button.icon(GHOST, Symbol.COPY, "Copy SQL", () -> app.clipboard().write(f.definition()))
        .key("copy-definition");
  }

  private void prepare(Found f) {
    previewed = f;
    preview = new CodeEditor.State().readOnly(true);
    if (f.inDefinition()) {
      preview.select(f.start(), f.end());
      preview.markup(
          "find",
          f.definition(),
          List.of(
              new CodeEditor.Highlight(f.start(), f.end(), CodeEditor.Highlight.Tone.OCCURRENCE)));
      long lines =
          f.definition().chars().limit(f.start()).filter(c -> c == '\n').count();
      matchLine = "·   Line " + (lines + 1);
    }
  }

  private El footer(Found f, int index) {
    int count = shown.size();
    return line()
        .h(42)
        .shrink(0)
        .padding(0, 13)
        .children(
            muted(Symbol.SEARCH),
            text(
                    Label.Variant.MUTED,
                    f.inDefinition() ? "Matched in definition" : "Matched in name",
                    13)
                .grow(1),
            line()
                .gap(3)
                .shrink(0)
                .children(
                    label(Label.Variant.MUTED, (index + 1) + " of " + count).fontSize(13),
                    Button.icon(
                        GHOST,
                        Symbol.CHEVRON_UP,
                        "Previous result",
                        index > 0 ? () -> list.selection.select(index - 1, 0) : null),
                    Button.icon(
                        GHOST,
                        Symbol.CHEVRON_DOWN,
                        "Next result",
                        index + 1 < count ? () -> list.selection.select(index + 1, 0) : null)));
  }

  private static El line() {
    return row().align(Style.Align.CENTER).gap(8);
  }

  private static El muted(Icon glyph) {
    return icon(glyph, Icon.Variant.MUTED, 16);
  }

  private static El text(Label.Variant variant, String name, int size) {
    return Tooltip.whenShortened(
        label(variant, name).fontSize(size).minSize(0, 0).ellipsis(), name);
  }

  /** Where it matched: its name, or the line of its definition around the match. */
  private static String matchText(Found f) {
    if (!f.inDefinition()) {
      return "Name";
    }
    var text = f.definition();
    int from = Math.max(0, f.start() - 30);
    int to = Math.min(text.length(), f.end() + 30);
    var around = text.substring(from, to).replaceAll("\\s+", " ").strip();
    return "Definition: " + (from > 0 ? "…" : "") + around + (to < text.length() ? "…" : "");
  }

  private static String kind(Found.Kind kind) {
    return switch (kind) {
      case TABLE -> "Table";
      case VIEW -> "View";
      case COLUMN -> "Column";
      case FUNCTION -> "Function";
      case PROCEDURE -> "Procedure";
      case TRIGGER -> "Trigger";
    };
  }
}
