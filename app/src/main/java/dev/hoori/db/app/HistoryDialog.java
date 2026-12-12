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
import com.rethinkj.ui.El;
import com.rethinkj.ui.Len;
import com.rethinkj.ui.RowHeights;
import com.rethinkj.ui.Style;
import com.rethinkj.ui.editor.CodeEditor;
import com.rethinkj.ui.kit.Button;
import com.rethinkj.ui.kit.Card;
import com.rethinkj.ui.kit.DataGrid;
import com.rethinkj.ui.kit.DataGrid.Column;
import com.rethinkj.ui.kit.Dialog;
import com.rethinkj.ui.kit.Divider;
import com.rethinkj.ui.kit.EmptyState;
import com.rethinkj.ui.kit.Format;
import com.rethinkj.ui.kit.Icon;
import com.rethinkj.ui.kit.Label;
import com.rethinkj.ui.kit.Symbol;
import com.rethinkj.ui.kit.TextField;
import com.rethinkj.ui.kit.Theme;
import com.rethinkj.ui.kit.Tooltip;
import dev.hoori.db.core.connection.HistoryEntry;
import dev.hoori.db.core.connection.HistoryEntry.Outcome;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * The History dialog of a console: the statements run on its connection, the newest first, found
 * by a part of their text; the one chosen goes into the editor at its caret. Clear history deletes
 * them, after asking.
 */
final class HistoryDialog {

  private static final Format<LocalDateTime> WHEN = Format.dateTime(0);

  private static final DateTimeFormatter DAY =
      DateTimeFormatter.ofPattern("EEEE, d MMMM yyyy", Locale.ENGLISH);
  private static final DateTimeFormatter TIME =
      DateTimeFormatter.ofPattern("HH:mm:ss", Locale.ENGLISH);
  private static final DateTimeFormatter STARTED =
      DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm:ss", Locale.ENGLISH);
  private static final int ROW_HEIGHT = 55;
  private static final int DAY_HEIGHT = 32;

  String search = "";
  private final StatementList list = new StatementList();
  private final Button.Confirm clearConfirm = new Button.Confirm();
  // The entries shown, the newest first, and what they were found from.
  private List<HistoryEntry> shown = List.of();
  private List<HistoryEntry> of;
  private String found;
  private int total;
  private RowHeights heights;
  private ZoneId zone;
  private HistoryEntry previewed;
  private CodeEditor.State preview;

  /** The entries of the console's connection that hold the search, the newest first. */
  List<HistoryEntry> shown(State s, ConsoleTab console) {
    if (s.keeping.history != of || !search.equals(found)) { // each change hands over a new list
      heights = null;
      if (s.keeping.history != of) {
        total = (int) s.keeping.history.stream()
            .filter(e -> e.connection().equals(console.id))
            .count();
      }
      var chosen = chosen();
      var part = search.toLowerCase(Locale.ROOT);
      shown = s.keeping.history.reversed().stream()
          .filter(e -> e.connection().equals(console.id)
              && e.statement().toLowerCase(Locale.ROOT).contains(part))
          .sorted(Comparator.comparing(HistoryEntry::started).reversed()) // by when each began
          .toList();
      of = s.keeping.history;
      found = search;
      reselect(chosen);
    }
    if (heights == null || !s.zone.equals(zone)) {
      zone = s.zone;
      heights = new RowHeights(i -> ROW_HEIGHT + (startsDay(i) ? DAY_HEIGHT : 0));
    }
    return shown;
  }

  /** Keep the selection even when the outcome has changed, else choose the newest. */
  private void reselect(HistoryEntry previous) {
    if (shown.isEmpty()) {
      list.selection.clear();
      return;
    }
    for (int i = 0; previous != null && i < shown.size(); i++) {
      var entry = shown.get(i);
      if (entry.started().equals(previous.started())
          && entry.statement().equals(previous.statement())) {
        list.selection.select(i, 0);
        return;
      }
    }
    list.selection.select(0, 0);
  }

  private boolean startsDay(int i) {
    if (i == 0) return true;
    var day = shown.get(i).started().atZone(zone).toLocalDate();
    return !day.equals(shown.get(i - 1).started().atZone(zone).toLocalDate());
  }

  /** The entry chosen, or null. */
  private HistoryEntry chosen() {
    return list.chosen(shown);
  }

  /** Show the whole statement before insertion, starting at its first line on each selection. */
  private El preview(State s, ConsoleTab console, App<State> app, HistoryEntry entry) {
    if (entry != previewed) {
      previewed = entry;
      preview = new CodeEditor.State().readOnly(true);
    }
    var syntax = Syntax.of(s.profile(console.id).provider());
    return CodeEditor.embedded(CodeEditor.codeEditor(app, entry.statement(), preview, syntax, null))
        .key("history-preview")
        .label("Statement preview")
        .minSize(0, 0)
        .basis(0)
        .grow(1);
  }

  /** Insert, Enter or a double press: the statement goes in at the caret, and the dialog closes. */
  private void insert(ConsoleTab console, App<State> app) {
    var entry = chosen();
    if (entry != null) {
      console.insert(app, entry.statement());
      console.history = null;
    }
  }

  /** Clear history, once confirmed: the connection's statements are deleted, here and on disk. */
  private void clear(State s, ConsoleTab console) {
    s.keeping.forget(console.id);
    s.tell("The history of " + State.name(s.profile(console.id)) + " was deleted");
  }

  El view(State s, ConsoleTab console, App<State> app) {
    Theme t = Theme.CURRENT.get();
    shown(s, console);
    String name = State.name(s.profile(console.id));
    Runnable close = () -> console.history = null;
    Runnable insert = chosen() == null ? null : () -> insert(console, app);
    El primary =
        button(PRIMARY, Symbol.CLIPBOARD_PASTE, "Insert into editor", insert).key("history-insert");
    El forget = button(
            GHOST,
            "Clear history",
            total == 0 ? null : () -> clear(s, console),
            Button.options().icon(Symbol.DELETE).confirm(clearConfirm, "Clear history?"))
        .key("history-clear");
    El leading = line(30)
        .w(30)
        .radius(8)
        .fill(StatementList.tint(t))
        .justify(Style.Content.CENTER)
        .child(icon(Symbol.HISTORY, Icon.Variant.ACCENT, 20));
    El scope = line(24)
        .gap(6)
        .children(
            icon(Symbol.DATABASE, Icon.Variant.MUTED, 16),
            Tooltip.whenShortened(
                label(Label.Variant.MUTED, name).fontSize(13).minSize(0, 0).ellipsis(), name));
    scope.style().maxWidth = Len.percent(.48f);
    return Dialog.dialog(
            "Query history",
            content(s, console, app, t),
            List.of(button(SECONDARY, "Close", close).key("history-close"), primary),
            close,
            Dialog.options().leading(leading).trailing(scope).start(forget).defaultButton(primary))
        .key("history-dialog")
        .label("History of " + name);
  }

  private El content(State s, ConsoleTab console, App<State> app, Theme t) {
    // The dialog adds a margin and padding on each side, a title and an action bar.
    var window = app.windows().of(app);
    float sides = 4 * t.space().xl() + 2 * t.size().stroke();
    float width = window == null ? 896 : Math.min(896, window.width() - sides);
    float height = window == null
        ? 484
        : Math.clamp(
            window.height() - sides - 2 * t.space().l() - 30 - t.size().control(), 234, 484);
    // A tall, narrow window can give both panes the full width. At minimum height
    // they need to stay side by side to leave room for the rows and the editor.
    boolean stack = width < 720 && height >= 410;
    float listHeight = stack ? height * .47f : height;
    El sidebar = statements(s, t, listHeight, () -> insert(console, app));
    if (stack) {
      sidebar.h(listHeight);
    } else {
      sidebar.w(Math.min(374, width * .42f));
    }
    El panes = (stack ? col() : row())
        .grow(1)
        .children(
            sidebar,
            stack ? Divider.divider() : Divider.vertical(),
            details(s, console, app, t, stack || width >= 720));
    return Card.flush(panes).w(width).h(height);
  }

  private El statements(State s, Theme t, float height, Runnable activate) {
    var field = TextField.searchField(search, "Search statements", v -> search = v)
        .key("history-search")
        .grow(1)
        .minSize(0, 0);
    int index = list.selection.row();
    // A search or a resize can move the selected row out of view without changing its index.
    El entries = shown.isEmpty()
        ? empty()
        : list.view(t, shown.size(), () -> copyRows(s))
            .key("history")
            .label("Statements")
            .rows(shown.size(), heights, i -> statement(t, i, activate))
            .reveal(List.of(heights, index, height), 0, (float) heights.top(index), 0, (float)
                heights.height(index));
    String count = (shown.size() == total ? "" : shown.size() + " of ")
        + total
        + (total == 1 ? " statement" : " statements");
    return col()
        .shrink(0)
        .children(
            line(46).padding(0, 10).child(field),
            Divider.divider(),
            entries.grow(1).basis(0).minSize(0, 0).fill(t.surface().panel()),
            Divider.divider(),
            line(40).padding(0, 14).child(small(count)));
  }

  private El empty() {
    return EmptyState.emptyState(
        total == 0 ? Symbol.HISTORY : Symbol.SEARCH,
        total == 0 ? "No statements yet" : "No matching statements",
        total == 0
            ? "Statements run on this connection will appear here."
            : "Try another table name, column or SQL keyword.",
        null);
  }

  // The day belongs to its first statement, so scrolling, selection and keys all use
  // the same indices, even when a search removes whole days from the list.
  private El statement(Theme t, int i, Runnable activate) {
    var entry = shown.get(i);
    var started = entry.started().atZone(zone);
    El heading = startsDay(i)
        ? line(DAY_HEIGHT)
            .padding(0, 14)
            .fill(t.surface().band())
            .child(label(Label.Variant.STRONG, DAY.format(started))
                .fontSize(12)
                .color(t.text().muted()))
        : null;
    var info = line(17)
        .gap(6)
        .children(
            quiet(t, TIME.format(started)),
            small("·"),
            mark(entry, 14),
            result(t, entry),
            el().grow(1),
            quiet(t, Format.DURATION.text(entry.took())));
    var text = first(entry);
    var item = list.item(t, col(), i, activate)
        .key("run-" + i)
        .label(text)
        .h(ROW_HEIGHT)
        .shrink(0)
        .justify(Style.Content.CENTER)
        .gap(5)
        .children(label(Label.Variant.MONO, text).fontSize(13).ellipsis().minSize(0, 0), info);
    return col().children(heading, item);
  }

  /** Keep the grid's four clipboard columns. Copy SQL in the preview copies the full text. */
  private void copyRows(State s) {
    var columns = List.of(
        new Column("Statement", 336, DataGrid.DataType.TEXT, i -> first(shown.get(i))),
        new Column(
            "Ran",
            196,
            DataGrid.DataType.DATE_TIME,
            i -> WHEN.text(LocalDateTime.ofInstant(shown.get(i).started(), s.zone))),
        new Column(
            "Took",
            112,
            Format.DURATION.type(),
            i -> Format.DURATION.text(shown.get(i).took())),
        new Column("Outcome", 280, DataGrid.DataType.TEXT, i -> outcome(shown.get(i))));
    s.app.clipboard().write(DataGrid.copyText(columns, list.selection.ranges(), false, ""));
  }

  private El details(State s, ConsoleTab console, App<State> app, Theme t, boolean full) {
    El pane = col().grow(1).basis(0).minSize(0, 0).fill(t.surface().panel());
    HistoryEntry entry = chosen();
    if (entry == null) {
      previewed = null;
      preview = null;
      return pane.center()
          .gap(8)
          .children(
              icon(Symbol.CODE, Icon.Variant.MUTED, 24),
              label(Label.Variant.MUTED, "No statement selected"));
    }
    boolean documents = console.documents(s);
    var copy = button(
            GHOST,
            Symbol.COPY,
            documents ? "Copy statement" : "Copy SQL",
            () -> app.clipboard().write(entry.statement()))
        .key("history-copy");
    var header = line(46)
        .padding(0, 8, 0, 14)
        .children(
            icon(Symbol.CODE, Icon.Variant.MUTED, 18),
            label(Label.Variant.STRONG, documents ? "Statement preview" : "SQL preview")
                .ellipsis()
                .minSize(0, 0),
            el().grow(1),
            copy);
    var meta = line(40)
        .padding(0, 14)
        .gap(6)
        .children(
            icon(Symbol.CLOCK, Icon.Variant.MUTED, 15),
            small(STARTED.format(entry.started().atZone(s.zone))),
            el().grow(1),
            full ? mark(entry, 15) : null,
            full ? result(t, entry) : null,
            full ? el().size(1, 14).fill(t.border().subtle()).margin(0, 5, 0, 5) : null,
            icon(Symbol.TIMER, Icon.Variant.MUTED, 15),
            quiet(t, Format.DURATION.text(entry.took())));
    return pane.children(
        header,
        Divider.divider(),
        preview(s, console, app, entry),
        error(t, entry),
        Divider.divider(),
        meta);
  }

  private static El error(Theme t, HistoryEntry entry) {
    if (!(entry.outcome() instanceof Outcome.Failed(var message))) return null;
    return line(36)
        .padding(0, 12)
        .fill(Colors.mix(t.surface().panel(), t.status().danger(), .065))
        .children(
            mark(entry, 16),
            Tooltip.whenShortened(
                label(message)
                    .fontSize(13)
                    .color(t.status().danger())
                    .minSize(0, 0)
                    .ellipsis(),
                message));
  }

  private static El mark(HistoryEntry entry, int size) {
    return switch (entry.outcome()) {
      case Outcome.Failed _ -> icon(Symbol.ERROR_CIRCLE, Icon.Variant.DANGER, size);
      case Outcome.Cancelled _ -> icon(Symbol.DISMISS_CIRCLE, Icon.Variant.WARNING, size);
      case Outcome.Changed _ -> icon(Symbol.EDIT, Icon.Variant.MUTED, size);
      case Outcome.Rows _ -> icon(Symbol.TABLE, Icon.Variant.MUTED, size);
    };
  }

  private static El result(Theme t, HistoryEntry entry) {
    return switch (entry.outcome()) {
      case Outcome.Failed _ -> small("Failed").color(t.status().danger());
      case Outcome.Cancelled _ -> small(outcome(entry)).color(t.status().warning());
      case Outcome.Changed _ -> shortResult(outcome(entry));
      case Outcome.Rows _ -> shortResult("Rows returned");
    };
  }

  private static El shortResult(String text) {
    return Tooltip.whenShortened(small(text).ellipsis().minSize(0, 0), text);
  }

  private static El line(float height) {
    return row().align(Style.Align.CENTER).gap(8).h(height).shrink(0);
  }

  private static El small(String text) {
    return label(Label.Variant.SMALL, text).fontSize(12);
  }

  private static El quiet(Theme t, String text) {
    return label(Label.Variant.MONO, text).fontSize(12).color(t.text().muted()).shrink(0);
  }

  /** The statement's first line that holds more than blanks. */
  static String first(HistoryEntry entry) {
    return entry.statement().strip().lines().findFirst().orElse("");
  }

  static String outcome(HistoryEntry entry) {
    return switch (entry.outcome()) {
      case Outcome.Rows _ -> "Rows";
      case Outcome.Changed(var count) -> ConsoleTab.rows(count) + " changed";
      case Outcome.Failed(var message) -> message;
      case Outcome.Cancelled _ -> "Cancelled";
    };
  }
}
