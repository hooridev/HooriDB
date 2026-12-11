package dev.hoori.db.app;

import static com.rethinkj.ui.El.col;
import static com.rethinkj.ui.kit.Button.Variant.PRIMARY;
import static com.rethinkj.ui.kit.Button.Variant.SECONDARY;
import static com.rethinkj.ui.kit.Button.button;

import com.rethinkj.ui.App;
import com.rethinkj.ui.El;
import com.rethinkj.ui.Len;
import com.rethinkj.ui.editor.CodeEditor;
import com.rethinkj.ui.kit.Button;
import com.rethinkj.ui.kit.Card;
import com.rethinkj.ui.kit.DataGrid;
import com.rethinkj.ui.kit.DataGrid.CellIcon;
import com.rethinkj.ui.kit.Dialog;
import com.rethinkj.ui.kit.EmptyState;
import com.rethinkj.ui.kit.Format;
import com.rethinkj.ui.kit.Icon;
import com.rethinkj.ui.kit.Symbol;
import com.rethinkj.ui.kit.TextField;
import com.rethinkj.ui.kit.Theme;
import dev.hoori.db.core.connection.HistoryEntry;
import dev.hoori.db.core.connection.HistoryEntry.Outcome;
import java.time.LocalDateTime;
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

  String search = "";
  final DataGrid.Selection selection = new DataGrid.Selection(DataGrid.Mode.ROWS);
  private final Button.Confirm clearConfirm = new Button.Confirm();
  // The entries shown, the newest first, and what they were found from.
  private List<HistoryEntry> shown = List.of();
  private List<HistoryEntry> of;
  private String found;
  private HistoryEntry previewed;
  private CodeEditor.State preview;

  /** The entries of the console's connection that hold the search, the newest first. */
  List<HistoryEntry> shown(State s, ConsoleTab console) {
    if (s.keeping.history != of || !search.equals(found)) { // each change hands over a new list
      var chosen = chosen();
      var part = search.toLowerCase(Locale.ROOT);
      shown = s.keeping.history.reversed().stream()
          .filter(e -> e.connection().equals(console.id)
              && e.statement().toLowerCase(Locale.ROOT).contains(part))
          .sorted(Comparator.comparing(HistoryEntry::started).reversed()) // by when each began
          .toList();
      of = s.keeping.history;
      found = search;
      // The entry chosen stays chosen where it is still shown, also with an outcome learned since,
      // else the newest is.
      int at = 0;
      for (int i = 0; chosen != null && i < shown.size(); i++) {
        var e = shown.get(i);
        if (e.started().equals(chosen.started()) && e.statement().equals(chosen.statement())) {
          at = i;
          break;
        }
      }
      if (shown.isEmpty()) {
        selection.clear();
      } else {
        selection.select(at, 0);
      }
    }
    return shown;
  }

  /** The entry chosen, or null. */
  private HistoryEntry chosen() {
    int row = selection.row();
    return selection.isEmpty() || row < 0 || row >= shown.size() ? null : shown.get(row);
  }

  /** Show the whole statement before insertion, starting at its first line on each selection. */
  private El preview(State s, ConsoleTab console, App<State> app, float unit) {
    var entry = chosen();
    if (entry != previewed) {
      previewed = entry;
      preview = entry == null ? null : new CodeEditor.State().readOnly(true);
    }
    if (entry == null) {
      return null;
    }
    var syntax = Syntax.of(s.profile(console.id).provider());
    return CodeEditor.embedded(CodeEditor.codeEditor(app, entry.statement(), preview, syntax, null))
        .key("history-preview")
        .label("Statement preview")
        .h(5 * unit)
        .shrink(0);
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
    var entries = shown(s, console);
    boolean any = s.keeping.history.stream().anyMatch(e -> e.connection().equals(console.id));
    float unit = t.size().control();
    El list;
    if (entries.isEmpty()) {
      list = EmptyState.emptyState(
          Symbol.HISTORY,
          any ? "No statement holds “" + search + "”" : "No statements yet",
          any
              ? "The search finds statements that hold its text, in any case."
              : "The statements run in a console of this connection are listed here.",
          null);
    } else {
      var zone = s.zone;
      var columns = List.of(
          new DataGrid.Column(
                  "Statement", 12 * unit, DataGrid.DataType.TEXT, row -> first(entries.get(row)))
              .sortable(false),
          // Its date and time whole, in the grid's digits, without an ellipsis.
          new DataGrid.Column(
                  "Ran",
                  7 * unit,
                  DataGrid.DataType.DATE_TIME,
                  row -> WHEN.text(LocalDateTime.ofInstant(entries.get(row).started(), zone)))
              .sortable(false),
          new DataGrid.Column(
                  "Took",
                  4 * unit,
                  Format.DURATION.type(),
                  row -> Format.DURATION.text(entries.get(row).took()))
              .sortable(false),
          new DataGrid.Column(
                  "Outcome", 10 * unit, DataGrid.DataType.TEXT, row -> outcome(entries.get(row)))
              .sortable(false)
              .cellIcon(row -> switch (entries.get(row).outcome()) {
                case Outcome.Failed f -> CellIcon.before(Symbol.ERROR_CIRCLE, Icon.Variant.DANGER);
                case Outcome.Cancelled c -> CellIcon.before(Symbol.WARNING, Icon.Variant.WARNING);
                default -> null;
              }));
      list = DataGrid.dataGrid(
              columns,
              entries.size(),
              DataGrid.options()
                  .select(selection)
                  .onActivate(row -> insert(console, app))
                  .copy(app.clipboard()))
          .key("history")
          .label("Statements")
          .grow(1);
    }
    // Leave room for the title, search, buttons and margins. Keep the preview in view.
    var window = app.windows().of(app);
    float height = (entries.isEmpty() ? 10 : 14) * unit;
    if (window != null) {
      height = Math.clamp(window.height() - 7 * unit, 8 * unit, height);
    }
    El content = col()
        .w(34 * unit)
        .gap(t.space().m())
        .child(TextField.searchField(search, "Search", v -> search = v)
            .key("history-search")
            .wFull())
        .child(Card.flush(list, preview(s, console, app, unit)).wFull().h(height));
    content.style().maxWidth = Len.percent(1);
    Runnable close = () -> console.history = null;
    El insert = button(PRIMARY, "Insert", chosen() == null ? null : () -> insert(console, app))
        .key("history-insert");
    return Dialog.dialog(
            "History of " + State.name(s.profile(console.id)),
            content,
            List.of(button(SECONDARY, "Close", close).key("history-close"), insert),
            close,
            Dialog.options()
                .start(button(
                        SECONDARY,
                        "Clear history",
                        any ? () -> clear(s, console) : null,
                        Button.options()
                            .tone(Button.Tone.DANGER)
                            .confirm(clearConfirm, "Clear history?"))
                    .key("history-clear"))
                .defaultButton(insert))
        .key("history-dialog");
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
