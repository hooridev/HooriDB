package dev.hoori.db.app;

import static com.rethinkj.ui.El.col;
import static com.rethinkj.ui.El.el;
import static com.rethinkj.ui.El.row;
import static com.rethinkj.ui.kit.Button.Variant.GHOST;
import static com.rethinkj.ui.kit.Button.Variant.PRIMARY;
import static com.rethinkj.ui.kit.Button.Variant.SECONDARY;
import static com.rethinkj.ui.kit.Button.button;
import static com.rethinkj.ui.kit.Icon.icon;
import static com.rethinkj.ui.kit.Label.label;

import com.rethinkj.ui.App;
import com.rethinkj.ui.Colors;
import com.rethinkj.ui.Cursor;
import com.rethinkj.ui.El;
import com.rethinkj.ui.Highlighter;
import com.rethinkj.ui.Len;
import com.rethinkj.ui.Style;
import com.rethinkj.ui.editor.CodeEditor;
import com.rethinkj.ui.kit.Button;
import com.rethinkj.ui.kit.Callout;
import com.rethinkj.ui.kit.DataGrid;
import com.rethinkj.ui.kit.Dialog;
import com.rethinkj.ui.kit.Divider;
import com.rethinkj.ui.kit.Icon;
import com.rethinkj.ui.kit.Label;
import com.rethinkj.ui.kit.Pagination;
import com.rethinkj.ui.kit.Symbol;
import com.rethinkj.ui.kit.Texts;
import com.rethinkj.ui.kit.Theme;
import com.rethinkj.ui.kit.Tooltip;
import dev.hoori.db.core.data.Change;
import dev.hoori.db.core.data.Cut;
import dev.hoori.db.core.data.Missing;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;

/** Review the grid's write plan in execution order. Navigation never selects a subset to commit. */
final class DmlPreview {
  private static final int PAGE_SIZE = 6;
  private static final String DEFAULT = "DEFAULT";
  private static final String COPY = "preview-copy";

  private enum Action {
    UPDATE("Update", Symbol.EDIT, Icon.Variant.ACCENT),
    DELETE("Delete", Symbol.DELETE, Icon.Variant.DANGER),
    INSERT("Insert", Symbol.ADD, Icon.Variant.SUCCESS);

    final String name;
    final Symbol symbol;
    final Icon.Variant tone;

    Action(String name, Symbol symbol, Icon.Variant tone) {
      this.name = name;
      this.symbol = symbol;
      this.tone = tone;
    }

    static Action of(Change change) {
      return switch (change) {
        case Change.Update _ -> UPDATE;
        case Change.Delete _ -> DELETE;
        case Change.Insert _ -> INSERT;
      };
    }

    El caption(String text) {
      var title = label(text).fontSize(13);
      if (this == DELETE) title.color(Theme.CURRENT.get().status().danger());
      return line().gap(6).children(icon(symbol, tone, 15), title);
    }
  }

  private final ResultEdits.Preview plan;
  private final int size;
  private final EnumMap<Action, Integer> counts = new EnumMap<>(Action.class);
  private final Pagination.State pages = new Pagination.State();
  private final CodeEditor.State editor = new CodeEditor.State().readOnly(true);
  private int page = 1;
  private int selected = -1;
  private boolean showSql;
  private String sql;

  DmlPreview(ResultEdits.Preview plan) {
    this.plan = plan;
    size = plan.statements.size();
    for (var statement : plan.statements) {
      counts.merge(Action.of(statement.change()), 1, Integer::sum);
    }
  }

  El view(State s, ResultEdits.Host host, App<State> app, String connection) {
    var t = Theme.CURRENT.get();
    // Leave the target and commit controls outside the scrolling review area.
    var window = app.windows().of(app);
    float sides = 4 * t.space().xl() + 2 * t.size().stroke();
    float width = window == null ? 827 : Math.min(827, window.width() - sides);
    float room = window == null ? 490 : Math.max(145, window.height() - sides - 139);
    var content = col().w(width).gap(12);
    boolean unsure = plan.target.edits().unknown && counts.containsKey(Action.INSERT);
    if (unsure) {
      content.child(
          Callout.callout(Callout.Kind.WARNING, "Check new rows", ResultEdits.INSERT_UNSURE));
      room = Math.max(130, room - 94);
    }
    var panel = panel(s, host, app, width, room);
    content.children(
        toolbar(),
        panel.shrink(0).radius(9).fill(t.surface().panel()).border(1, t.border().subtle()));

    Runnable dismiss = () -> host.preview(null);
    var cancel =
        button(SECONDARY, ConsoleTab.CANCEL_BUTTON, dismiss).h(32).w(86).key("preview-cancel");
    var commit = button(
            PRIMARY,
            Symbol.CHECKMARK,
            size == 1 ? "Commit" : "Commit all " + size,
            () -> ResultEdits.commitPreview(s, host))
        .h(32)
        .key("preview-commit");
    var options = Dialog.options()
        .leading(icon(Symbol.DOCUMENT_TABLE, Icon.Variant.ACCENT, 18))
        .trailing(destination(s, host, connection, width))
        .start(line()
            .children(
                glyph(Symbol.LINK),
                label(count(size, "statement")).fontSize(13),
                note("in one transaction")));
    // An earlier attempt may already have inserted these rows. Require an explicit confirmation.
    if (!unsure) options.defaultButton(commit);
    return Dialog.dialog("DML Preview", content, List.of(cancel, commit), dismiss, options)
        .key("dml-preview");
  }

  private El panel(State s, ResultEdits.Host host, App<State> app, float width, float room) {
    var moments = Cells.Moments.of(s);
    if (!showSql && selected < 0) return overview(moments, width, room);
    var profile = s.profile(host.connectionId());
    var syntax = profile == null ? null : Syntax.of(profile.provider());
    return showSql ? script(app, syntax, room) : detail(app, syntax, moments, room);
  }

  private El destination(State s, ResultEdits.Host host, String connection, float width) {
    var table = plan.changes.table();
    var container = table.container();
    String db = container.database().name();
    String name = container.equals(container.database())
        ? table.name()
        : container.name() + "." + table.name();
    return line()
        .w(width - 159)
        .justify(Style.Content.END)
        .key("preview-target")
        .label(connection + " · " + db + " · " + name)
        .children(
            ConnectionColors.mark(s.color(host.connectionId())),
            clipped(strong(connection), connection),
            glyph(Symbol.CHEVRON_RIGHT),
            glyph(Symbol.DATABASE),
            clipped(label(db).fontSize(13), db),
            glyph(Symbol.CHEVRON_RIGHT),
            glyph(Symbol.TABLE_SIMPLE),
            clipped(strong(name), name));
  }

  private El toolbar() {
    var controls = line()
        .gap(1)
        .radius(8)
        .fill(Theme.CURRENT.get().surface().panel())
        .padding(3)
        .children(choice("Changes", Symbol.TABLE_SIMPLE, false), choice("SQL", Symbol.CODE, true));
    var bar = line().h(36).gap(16).children(controls, grow(el()));
    counts.forEach(
        (action, n) -> bar.child(action.caption(count(n, action.name.toLowerCase(Locale.ROOT)))));
    return bar;
  }

  private El choice(String title, Symbol symbol, boolean sqlView) {
    Theme t = Theme.CURRENT.get();
    boolean on = showSql == sqlView;
    var choice = interactive(title, () -> showSql = sqlView)
        .selected(on)
        .key(sqlView ? "preview-show-sql" : "preview-changes")
        .h(28)
        .padding(0, 14)
        .radius(6);
    if (on) choice.fill(Colors.mix(t.surface().panel(), t.accent().edge(), .17));
    return choice.children(
        icon(symbol, on ? Icon.Variant.ACCENT : Icon.Variant.MUTED, 15),
        on ? strong(title).color(t.accent().edge()) : note(title));
  }

  private static El interactive(String title, Runnable press) {
    var t = Theme.CURRENT.get();
    return line()
        .role("button")
        .label(title)
        .focusable()
        .focusRing(t.accent().edge())
        .cursor(Cursor.POINTER)
        .onPress(press)
        .whenHovered(e -> e.fill(t.surface().hover()));
  }

  private static String count(int n, String noun) {
    return n + " " + noun + (n == 1 ? "" : "s");
  }

  private static El line() {
    return row().align(Style.Align.CENTER).gap(8);
  }

  private static El grow(El e) {
    return e.grow(1).basis(0).minSize(0, 0);
  }

  private static El glyph(Symbol symbol) {
    return icon(symbol, Icon.Variant.MUTED, 16);
  }

  private static El strong(String s) {
    return label(Label.Variant.STRONG, s).fontSize(13);
  }

  private static El note(String s) {
    return label(Label.Variant.MUTED, s).fontSize(13);
  }

  private static El mono(String s) {
    return label(Label.Variant.MONO, s).fontSize(13);
  }

  private static El clipped(El text, String value) {
    return Tooltip.whenShortened(text.ellipsis().minSize(0, 0), value);
  }

  private static El rule() {
    return Divider.divider().shrink(0);
  }

  private static El band() {
    return line().shrink(0).fill(Theme.CURRENT.get().surface().band());
  }

  private String column(int i) {
    return oneLine(plan.changes.columns().get(i).name());
  }

  private String keyTitle() {
    if (!plan.key.keyed()) return "Match";
    return plan.key.positions().stream().map(this::column).collect(Collectors.joining(", "));
  }

  private String identifier(Change change, Cells.Moments moments, boolean detailed) {
    if (!plan.key.keyed()) return change instanceof Change.Insert ? "New row" : "All columns";
    var keys = plan.key.positions();
    return keys.stream()
        .map(k -> {
          var value = switch (change) {
            case Change.Update u -> u.row().get(k);
            case Change.Delete(var row) -> row.get(k);
            case Change.Insert(var values) -> values.getOrDefault(k, Missing.FIELD);
          };
          String shown = value == Missing.FIELD ? DEFAULT : text(value, moments);
          return detailed ? column(k) + " = " + shown : shown;
        })
        .collect(Collectors.joining(", "));
  }

  private static String text(Object value, Cells.Moments moments) {
    if (value == null) return "NULL";
    String shown = oneLine(Cells.cell(value, moments));
    if (value instanceof Cut || value instanceof String s && Cells.shortened(s)) return shown + "…";
    if (value instanceof String
        && (shown.isBlank()
            || shown.equals("NULL")
            || shown.equals(DEFAULT)
            || shown.equals("—"))) {
      return "'" + shown + "'";
    }
    return shown;
  }

  // Match the grid's visible whitespace in fixed-height rows. Leave the statement itself intact.
  private static String oneLine(String value) {
    return value
        .replace("\r\n", DataGrid.LINE_BREAK)
        .replace("\r", DataGrid.LINE_BREAK)
        .replace("\n", DataGrid.LINE_BREAK)
        .replace("\t", DataGrid.TAB);
  }

  /** Keep each statement together, including the first two changes of a multi-column update. */
  private El overview(Cells.Moments moments, float width, float room) {
    var t = Theme.CURRENT.get();
    boolean compact = width < 740;
    float gap = compact ? 6f : 12f;
    float keyWidth = compact ? 74f : 93f;
    float fieldWidth = compact ? 79f : 112f;
    float inset = compact ? 9f : 17f;
    int first = (page - 1) * PAGE_SIZE;
    int last = Math.min(first + PAGE_SIZE, size);
    String key = keyTitle();
    float numberWidth = Math.max(23, Integer.toString(last).length() * 8f);
    var head = band()
        .gap(gap)
        .padding(0, inset)
        .h(37)
        .children(
            note("#").w(numberWidth),
            note("Action").w(86),
            line()
                .gap(5)
                .w(keyWidth)
                .children(plan.key.keyed() ? glyph(Symbol.KEY) : null, clipped(note(key), key)),
            note("Column").w(fieldWidth),
            grow(note("Before")),
            el().w(16),
            grow(note("After")),
            el().w(16));
    var rows = grow(col()).scroll().scrollbars(t.scrollbars()).key("preview-page-" + page);
    float height = 40;
    for (int i = first; i < last; i++) {
      var change = plan.statements.get(i).change();
      var action = Action.of(change);
      String id = identifier(change, moments, false);
      int index = i;
      float h = rowHeight(change);
      String ordinal = (i < 9 ? "0" : "") + (i + 1);
      var item = interactive(
              action.name + " " + identifier(change, moments, true), () -> inspect(index))
          .key("preview-row-" + i)
          .padding(0, inset)
          .gap(gap)
          .h(h)
          .shrink(0)
          .children(
              mono(ordinal).fontSize(12).color(t.text().muted()).w(numberWidth),
              action.caption(action.name).w(86),
              clipped(mono(id), id).w(keyWidth),
              grow(summary(change, moments, fieldWidth, gap)),
              glyph(Symbol.CHEVRON_RIGHT));
      rows.children(i == first ? null : rule(), item);
      height += h + 1;
    }
    El paging = null;
    if (size > PAGE_SIZE) {
      paging = band()
          .h(42)
          .padding(0, 12)
          .children(
              note((first + 1) + "–" + last + " of " + size),
              grow(el()),
              Pagination.pagination(page, Math.ceilDiv(size, PAGE_SIZE), pages, p -> page = p));
      height += 42;
    }
    return col()
        .h(Math.min(height, room))
        .key("preview-differences")
        .children(head, rule(), rows, paging);
  }

  private float rowHeight(Change change) {
    if (change instanceof Change.Update update && update.values().size() > 1) {
      return update.values().size() > 2 ? 90f : 69f;
    }
    return size <= 2 ? 53f : 46f;
  }

  private El summary(Change change, Cells.Moments moments, float fieldWidth, float gap) {
    return switch (change) {
      case Change.Update(var row, var edits) -> {
        var group = col().gap(6);
        for (var field : edits.keySet().stream().limit(2).toList()) {
          group.child(pair(field, row.get(field), edits.get(field), moments, fieldWidth, gap));
        }
        if (edits.size() > 2) group.child(note("+ " + count(edits.size() - 2, "more column")));
        yield group;
      }
      case Change.Insert(var values) ->
        entire(
            fieldWidth,
            gap,
            "—",
            values.isEmpty() ? "DEFAULT VALUES" : count(values.size(), "new value"),
            Theme.CURRENT.get().status().success());
      case Change.Delete(var row) ->
        entire(
            fieldWidth,
            gap,
            count((int) row.stream().filter(v -> v != Missing.FIELD).count(), "value"),
            "Row removed",
            Theme.CURRENT.get().status().danger());
    };
  }

  private static El entire(float width, float gap, String before, String after, int color) {
    return line()
        .gap(gap)
        .children(
            note("Entire row").w(width),
            grow(note(before)),
            glyph(Symbol.ARROW_RIGHT),
            grow(clipped(label(after).fontSize(13).color(color), after)));
  }

  private void inspect(int index) {
    selected = index;
    page = index / PAGE_SIZE + 1;
  }

  private El detail(App<State> app, Highlighter syntax, Cells.Moments moments, float room) {
    var t = Theme.CURRENT.get();
    var statement = plan.statements.get(selected);
    var change = statement.change();
    var heading = detailHeading(change, moments);
    String query = statement.preview() + ";";
    var code = mono(query).lineHeight(1.47f).wrapText();
    if (syntax != null) code.highlight(syntax, syntax);
    var body = col()
        .minSize(0, 0)
        .scroll()
        .scrollbars(t.scrollbars())
        .key("preview-detail-" + selected)
        .padding(14, 17)
        .gap(9)
        .children(
            fields(change, moments),
            line()
                .shrink(0)
                .children(
                    glyph(Symbol.CODE),
                    strong("SQL statement"),
                    grow(el()),
                    Button.icon(
                            GHOST,
                            Symbol.COPY,
                            "Copy SQL",
                            () -> app.clipboard().write(query))
                        .key(COPY)),
            col()
                .shrink(0)
                .padding(13)
                .fill(t.surface().band())
                .border(1, t.border().subtle())
                .radius(7)
                .child(code));
    var panel = col().children(heading, rule(), body);
    panel.style().maxHeight = Len.px(Math.min(room, 490));
    return panel;
  }

  private El detailHeading(Change change, Cells.Moments moments) {
    var action = Action.of(change);
    var id = identifier(change, moments, true);
    int index = selected;
    return band()
        .padding(0, 14)
        .h(48)
        .gap(10)
        .children(
            button(GHOST, Symbol.CHEVRON_LEFT, "All changes", () -> selected = -1)
                .key("preview-all"),
            Divider.vertical(),
            action.caption(action.name),
            grow(clipped(mono(id), id)),
            note((index + 1) + " of " + size),
            Button.icon(
                    GHOST,
                    Symbol.CHEVRON_LEFT,
                    "Previous statement",
                    index == 0 ? null : () -> inspect(index - 1))
                .key("preview-previous"),
            Button.icon(
                    GHOST,
                    Symbol.CHEVRON_RIGHT,
                    "Next statement",
                    index + 1 == size ? null : () -> inspect(index + 1))
                .key("preview-next"));
  }

  private El fields(Change change, Cells.Moments moments) {
    var t = Theme.CURRENT.get();
    var fields = col()
        .border(1, t.border().subtle())
        .radius(7)
        .shrink(0)
        .child(band()
            .h(32)
            .padding(0, 16)
            .gap(12)
            .children(
                note("Column").w(116), grow(note("Before")), el().w(16), grow(note("After"))));
    switch (change) {
      case Change.Update(var row, var edits) ->
        edits.forEach((i, v) -> fields.children(rule(), field(i, row.get(i), v, moments)));
      case Change.Insert(var values) -> {
        if (values.isEmpty()) fields.child(note("DEFAULT VALUES").padding(9, 16));
        values.forEach((i, v) -> fields.children(rule(), field(i, Missing.FIELD, v, moments)));
      }
      case Change.Delete(var row) -> {
        for (int i = 0; i < row.size(); i++) {
          if (row.get(i) != Missing.FIELD) {
            fields.children(rule(), field(i, row.get(i), Missing.FIELD, moments));
          }
        }
      }
    }
    return fields;
  }

  private El field(int i, Object before, Object after, Cells.Moments moments) {
    return pair(i, before, after, moments, 116, 12).padding(0, 16).h(30).shrink(0);
  }

  private El pair(
      int i, Object before, Object after, Cells.Moments moments, float width, float gap) {
    String name = column(i);
    var t = Theme.CURRENT.get();
    var texts = Texts.CURRENT.get();
    String from = before == Missing.FIELD ? null : text(before, moments);
    String to = after == Missing.FIELD ? null : text(after, moments);
    String description;
    if (from == null) description = texts.insertedValue(to);
    else if (to == null) description = texts.removedValue(from);
    else description = texts.changedValue(from, to);
    int color = from == null ? t.status().success() : t.accent().edge();
    return line()
        .role("group")
        .label(name + " · " + description)
        .gap(gap)
        .children(
            clipped(label(name).fontSize(13), name).w(width),
            cell(from, t.text().primary()),
            glyph(Symbol.ARROW_RIGHT),
            cell(to, color));
  }

  private static El cell(String shown, int color) {
    if (shown == null) return grow(note("—"));
    var cell =
        mono(shown).color(shown.equals("NULL") ? Theme.CURRENT.get().text().muted() : color);
    return grow(clipped(cell, shown));
  }

  private El script(App<State> app, Highlighter syntax, float room) {
    if (sql == null) {
      sql =
          plan.statements.stream().map(st -> st.preview() + ";").collect(Collectors.joining("\n"));
    }
    var header = band()
        .h(42)
        .padding(0, 14)
        .children(
            glyph(Symbol.CODE),
            strong("SQL preview"),
            grow(el()),
            button(GHOST, Symbol.COPY, "Copy all SQL", () -> app.clipboard().write(sql))
                .key(COPY));
    var code = CodeEditor.embedded(CodeEditor.codeEditor(app, sql, editor, syntax, null)
        .wrapText()
        .lineHeight(1.65f)
        .fontSize(13)
        .key("preview-sql")
        .label("SQL preview"));
    return col()
        .h(Math.min(room, Math.clamp(size, 3, 12) * 30f + 67))
        .children(header, rule(), grow(code).wFull());
  }
}
