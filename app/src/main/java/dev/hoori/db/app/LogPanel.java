package dev.hoori.db.app;

import static com.rethinkj.ui.El.col;
import static com.rethinkj.ui.El.row;
import static com.rethinkj.ui.kit.Button.Variant.SECONDARY;
import static com.rethinkj.ui.kit.Button.button;

import com.rethinkj.ui.El;
import com.rethinkj.ui.Style;
import com.rethinkj.ui.editor.CodeEditor;
import com.rethinkj.ui.kit.Button;
import com.rethinkj.ui.kit.Callout;
import com.rethinkj.ui.kit.Card;
import com.rethinkj.ui.kit.DataGrid;
import com.rethinkj.ui.kit.DataGrid.CellIcon;
import com.rethinkj.ui.kit.EmptyState;
import com.rethinkj.ui.kit.Format;
import com.rethinkj.ui.kit.Icon;
import com.rethinkj.ui.kit.Label;
import com.rethinkj.ui.kit.Menu;
import com.rethinkj.ui.kit.Select;
import com.rethinkj.ui.kit.Split;
import com.rethinkj.ui.kit.StatusBar;
import com.rethinkj.ui.kit.Symbol;
import com.rethinkj.ui.kit.TextField;
import com.rethinkj.ui.kit.Theme;
import com.rethinkj.ui.kit.Tooltip;
import dev.hoori.db.core.connection.ConnectionProfile;
import dev.hoori.db.core.connection.UiState;
import dev.hoori.db.core.log.Logged;
import dev.hoori.db.core.log.Outcome;
import dev.hoori.db.core.log.Purpose;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The statement log at the bottom of the main window, below the workspace and the tabs: what
 * HooriDB sent, the newest last, as a console's Messages lists what ran, and the chosen entry's
 * statement whole, in its dialect's colors. It is collapsed until it is opened, from the status
 * line, the View menu, the palette, or its divider at the bottom edge by a double press or a drag,
 * and keeps its height while collapsed.
 */
final class LogPanel {

  /** Its title, in the status line, on its toolbar and as its label. */
  static final String TITLE = "Statement log";

  /** The panel's height where it was never moved. */
  static final Split.Position SPLIT = Split.Position.second(220);

  /** What a double press of its divider does: collapse it, or bring it back, at its height. */
  private static final Split.Position COLLAPSE = SPLIT.collapse(Split.Part.SECOND);

  /** The detail split's share where it was never moved. */
  static final Split.Position DETAIL_SHARE = Split.Position.share(0.6f);

  private static final Format<LocalTime> TIME = Format.time(3);
  private static final List<Purpose> PARTS = List.of(Purpose.values());
  private static final List<LogFilter.Ended> ENDINGS = List.of(LogFilter.Ended.values());

  Split.Position pane = COLLAPSE; // its height, collapsed while it is closed
  Split.Position detail = DETAIL_SHARE;
  final DataGrid.Selection selection = new DataGrid.Selection(DataGrid.Mode.ROWS);
  final DataGrid.Find find = new DataGrid.Find();
  LogFilter filter = LogFilter.ALL;
  private final Button.Confirm clearConfirm = new Button.Confirm();
  private final Menu.State connections = new Menu.State();
  private final Menu.State partMenu = new Menu.State();
  private final Menu.State outcomeMenu = new Menu.State();
  private CodeEditor.State editor = new CodeEditor.State().readOnly(true);
  private Logged chosen; // the entry whose statement shows, or null
  // The entries shown, and the changes of the log and the filter they were found from.
  private List<Logged> shown = List.of();
  private int seen = -1;
  private LogFilter seenFilter;
  // What the rows' text was shown in, which the find searches again where it changes.
  private ZoneId seenZone;
  private List<ConnectionProfile> seenProfiles;
  private Map<UUID, String> seenNames;
  private Logged newest; // the last entry shown then

  /** Applies the open state, height and detail split kept from the last run. */
  void restore(UiState ui) {
    var height = ui.logHeight() == null ? SPLIT : Split.Position.second(ui.logHeight());
    pane = Boolean.TRUE.equals(ui.logOpen()) ? height : height.collapse(Split.Part.SECOND);
    if (ui.logDetail() != null) {
      detail = Split.Position.share(ui.logDetail());
    }
  }

  /** Whether it is open, not collapsed. */
  boolean open() {
    return !pane.isCollapsed();
  }

  /** Opens it, or closes it, at its height, and keeps the choice. */
  void toggle(State s) {
    resize(s, open() ? pane.collapse(Split.Part.SECOND) : pane.restore());
  }

  // Keeps whether it is open and its height, which collapsing it keeps.
  private void resize(State s, Split.Position position) {
    if (position.equals(pane)) {
      return;
    }
    pane = position;
    var ui = s.keeping.uiState().withLogOpen(open());
    if (position.kind() == Split.Position.Kind.SECOND) {
      ui = ui.withLogHeight(position.value());
    }
    s.keeping.uiState(ui);
  }

  private void detail(State s, Split.Position position) {
    if (position.equals(detail)) {
      return;
    }
    detail = position;
    if (position.kind() == Split.Position.Kind.SHARE) {
      s.keeping.uiState(s.keeping.uiState().withLogDetail(position.value()));
    }
  }

  /** The workspace and the tabs, with the panel below them, collapsed while it is closed. */
  El around(State s, El work) {
    Theme t = Theme.CURRENT.get();
    if (!open()) {
      // Leave room for the divider on hover so it doesn't cover the cards' bottom borders.
      work.margin(0, 0, t.size().stroke(), 0);
    }
    return Split.cards(
            Split.Direction.COLUMN,
            pane,
            COLLAPSE,
            p -> resize(s, p),
            work,
            8 * t.size().control(),
            // A collapsed pane leaves the tree: nothing of it is built.
            open() ? view(s) : col(),
            4 * t.size().control())
        .clip(); // Both minimum heights together can exceed the space above the status bar.
  }

  /** What opens and closes it in the status line; expanded while it is open. */
  El toggle(State s, boolean modal) {
    return StatusBar.item(Symbol.TEXT_BULLET_LIST_LTR, TITLE, modal ? null : () -> toggle(s))
        .key("statement-log-toggle")
        .expanded(open());
  }

  private String countLabel(int visible, int total) {
    if (filter.narrows()) {
      return visible + " of " + total;
    }
    return total == 1 ? "1 entry" : total + " entries";
  }

  private El view(State s) {
    Theme t = Theme.CURRENT.get();
    var log = s.statements;
    var all = log.entries();
    var entries = shown(s, log);
    El top = Card.toolbar(
        TITLE,
        countLabel(entries.size(), all.size()),
        Tooltip.tooltip(
            Button.icon(
                    Button.Variant.GHOST,
                    Symbol.COPY,
                    "Copy statement",
                    chosen == null ? null : () -> copy(s))
                .key("statement-log-copy"),
            "Copy statement"),
        Button.icon(
                Button.Variant.GHOST,
                Symbol.DELETE,
                "Clear statement log",
                // With a problem, the file may hold what does not show, or what a clear left.
                all.isEmpty() && log.problem() == null ? null : log::clear,
                Button.options().confirm(clearConfirm, "Clear log?"))
            .key("statement-log-clear"),
        Button.close(() -> toggle(s)).key("statement-log-close"));
    boolean none = entries.isEmpty();
    // While no entry shows, the statement's pane collapses and the grid's header stays, with what
    // it says under it; the grid keeps its place in the split, and so its find bar, as entries go.
    El body = Split.split(
        Split.Direction.ROW,
        none ? detail.collapse(Split.Part.SECOND) : detail,
        DETAIL_SHARE,
        p -> {
          if (!none) {
            detail(s, p);
          }
        },
        grid(s, entries, none ? empty(s, log, all.isEmpty()) : null),
        12 * t.size().control(),
        statement(s),
        6 * t.size().control());
    return Card.flush(
            top,
            Card.filters(filters(s, all)),
            said(s, all.isEmpty()),
            body.grow(1).minSize(0, 0))
        .key("statement-log")
        .label(TITLE)
        .minSize(0, 0);
  }

  // The entries shown, searched again where their connections' names or their zone changed.
  private List<Logged> shown(State s, StatementLog log) {
    var entries = admitted(s, log);
    // Replaced, never changed in place, and also by an equal list, as a query's edit does.
    if (s.profiles != seenProfiles) {
      boolean differ = !s.profiles.equals(seenProfiles);
      seenProfiles = s.profiles;
      var names = differ ? names(s, entries) : seenNames;
      if (!names.equals(seenNames)) {
        seenNames = names;
        find.refresh(); // other connection names in the same rows
      }
    }
    if (!s.zone.equals(seenZone)) {
      seenZone = s.zone;
      find.refresh(); // other times in the same rows
    }
    return entries;
  }

  // The names shown of the connections of the entries.
  private static Map<UUID, String> names(State s, List<Logged> entries) {
    var names = new HashMap<UUID, String>();
    entries.stream()
        .map(Logged::connection)
        .distinct()
        .forEach(id -> names.put(id, connection(s, id)));
    return names;
  }

  // The entries the filter admits, found again where the log or the filter changed; the rows
  // follow the newest as it comes, unless another was chosen.
  private List<Logged> admitted(State s, StatementLog log) {
    if (log.changes() == seen && filter.equals(seenFilter)) {
      return shown;
    }
    seen = log.changes();
    seenFilter = filter;
    shown = log.entries().stream().filter(filter::admits).toList();
    seenNames = names(s, shown);
    // Other entries at the same count, as by another filter or past the kept ones, which the
    // kit's find does not notice; found here, as the rows are, before the grid is built.
    find.refresh();
    if (shown.isEmpty()) {
      selection.clear();
      choose(null);
      newest = null;
      return shown;
    }
    int at = chosen == null || chosen.equals(newest) ? -1 : shown.indexOf(chosen);
    if (at < 0) {
      at = shown.size() - 1;
      selection.scrollToRow(at);
      choose(shown.get(at));
    }
    selection.select(at, 0);
    newest = shown.getLast();
    return shown;
  }

  private void choose(Logged entry) {
    if (entry != chosen) {
      chosen = entry;
      editor = new CodeEditor.State().readOnly(true);
    }
  }

  // The connection, the part and how it ended, each of all or one, and the search.
  private El filters(State s, List<Logged> all) {
    Theme t = Theme.CURRENT.get();
    float unit = t.size().control();
    var ids = new ArrayList<>(all.stream().map(Logged::connection).distinct().toList());
    // The chosen connection stays to choose while its entries have gone, as the filter holds it.
    if (filter.connection() != null && !ids.contains(filter.connection())) {
      ids.add(filter.connection());
    }
    var names = new ArrayList<String>(List.of("All connections"));
    ids.forEach(id -> names.add(connection(s, id)));
    var partNames = new ArrayList<String>(List.of("All parts"));
    PARTS.forEach(p -> partNames.add(part(p)));
    var endingNames = new ArrayList<String>(List.of("Any outcome"));
    ENDINGS.forEach(e -> endingNames.add(e.label));
    return row()
        .gap(t.space().s())
        .align(Style.Align.CENTER)
        .child(Select.select(
                names,
                filter.connection() == null ? 0 : ids.indexOf(filter.connection()) + 1,
                connections,
                i -> filter = filter.withConnection(i == 0 ? null : ids.get(i - 1)))
            .label("Connection")
            .w(7 * unit))
        .child(Select.select(
                partNames,
                filter.part() == null ? 0 : PARTS.indexOf(filter.part()) + 1,
                partMenu,
                i -> filter = filter.withPart(i == 0 ? null : PARTS.get(i - 1)))
            .label("Part")
            .w(5 * unit))
        .child(Select.select(
                endingNames,
                filter.ended() == null ? 0 : ENDINGS.indexOf(filter.ended()) + 1,
                outcomeMenu,
                i -> filter = filter.withEnded(i == 0 ? null : ENDINGS.get(i - 1)))
            .label("Outcome")
            .w(5 * unit))
        .child(TextField.searchField(filter.search(), "Search", v -> filter = filter.withSearch(v))
            .key("statement-log-search")
            .w(10 * unit));
  }

  // What the panel has to say above the entries: that logging is off, or that the file could not
  // be read or written; null for nothing.
  private El said(State s, boolean emptyLog) {
    Theme t = Theme.CURRENT.get();
    var log = s.statements;
    boolean showOff = !log.on() && !emptyLog;
    if (!showOff && log.problem() == null) {
      return null;
    }
    // That logging is off, and also why the file could not be written, as the choice itself.
    var said = col().padding(t.space().s()).gap(t.space().s());
    if (showOff) {
      said.child(Callout.callout(
              Callout.Kind.INFO,
              "Logging is off",
              Callout.options()
                  .variant(Callout.Variant.NEUTRAL)
                  .text("Nothing that is sent now is logged.")
                  .actions(button(
                          SECONDARY,
                          "Open settings",
                          s.guard.exiting()
                              ? null
                              : () -> SettingsWindow.open(s, SettingsWindow.Page.HISTORY_AND_LOG))
                      .key("statement-log-settings")))
          .key("statement-log-off"));
    }
    if (log.problem() != null) {
      said.child(Callout.callout(
              Callout.Kind.WARNING, "The statement log is not kept on the disk", log.problem())
          .key("statement-log-problem"));
    }
    return said;
  }

  private El empty(State s, StatementLog log, boolean none) {
    if (!none) {
      return EmptyState.emptyState(
          Symbol.FILTER,
          "No entry matches",
          "The filters and the search narrow what was sent to what they name.",
          button(SECONDARY, "Clear filters", () -> filter = LogFilter.ALL)
              .key("statement-log-unfilter"));
    }
    if (log.on()) {
      return EmptyState.emptyState(
          Symbol.TEXT_BULLET_LIST_LTR,
          "Nothing sent yet",
          "What HooriDB sends to a server, from the tree, a table or a console, is listed here.",
          null);
    }
    Runnable openSettings = s.guard.exiting()
        ? null
        : () -> SettingsWindow.open(s, SettingsWindow.Page.HISTORY_AND_LOG);
    return EmptyState.emptyState(
        Symbol.TEXT_BULLET_LIST_LTR,
        "Logging is off",
        "Turn on Statement log in Settings to record what HooriDB sends to a server.",
        button(SECONDARY, "Open settings", openSettings).key("statement-log-empty-settings"));
  }

  /** Copies the chosen entry's statement, whole. */
  private void copy(State s) {
    s.app.clipboard().write(chosen.sent().text());
    s.tell("Statement copied");
  }

  private El grid(State s, List<Logged> entries, El empty) {
    Theme t = Theme.CURRENT.get();
    float unit = t.size().control();
    var zone = s.zone;
    var columns = List.of(
        new DataGrid.Column(
                "Time",
                4 * unit,
                TIME.type(),
                row -> TIME.text(LocalTime.ofInstant(entries.get(row).sent().at(), zone)))
            .sortable(false),
        new DataGrid.Column(
                "Connection",
                5 * unit,
                DataGrid.DataType.TEXT,
                row -> connection(s, entries.get(row)))
            .sortable(false),
        new DataGrid.Column(
                "Part",
                4 * unit,
                DataGrid.DataType.TEXT,
                row -> part(entries.get(row).sent().purpose()))
            .sortable(false),
        new DataGrid.Column(
                "Statement",
                11 * unit,
                DataGrid.DataType.TEXT,
                row -> ConsoleTab.brief(entries.get(row).sent().text()))
            .sortable(false),
        new DataGrid.Column(
                "Took",
                3 * unit,
                Format.DURATION.type(),
                row -> Format.DURATION.text(entries.get(row).sent().took()))
            .sortable(false),
        new DataGrid.Column(
                "Outcome",
                8 * unit,
                DataGrid.DataType.TEXT,
                row -> outcome(entries.get(row).sent().outcome()))
            .sortable(false)
            .cellIcon(row -> switch (entries.get(row).sent().outcome()) {
              case Outcome.Failed f -> CellIcon.before(Symbol.ERROR_CIRCLE, Icon.Variant.DANGER);
              case Outcome.Cancelled c -> CellIcon.before(Symbol.WARNING, Icon.Variant.WARNING);
              default -> null;
            }));
    return DataGrid.dataGrid(
            columns,
            entries.size(),
            DataGrid.options()
                .select(selection)
                .rowNumbers()
                .columnLines(true)
                .copy(s.app.clipboard())
                .find(s.app, find)
                .empty(empty)
                .onSelect(() -> {
                  int row = selection.row();
                  choose(
                      selection.isEmpty() || row < 0 || row >= entries.size()
                          ? null
                          : entries.get(row));
                }))
        .key("statement-log-entries")
        .label("Statements sent")
        .grow(1);
  }

  // The chosen entry's statement whole, with its connection in its color.
  private El statement(State s) {
    Theme t = Theme.CURRENT.get();
    if (chosen == null) {
      return EmptyState.emptyState(
          Symbol.CODE, "No statement", "Choose an entry to see its statement whole.", null);
    }
    var profile = s.profile(chosen.connection());
    var sent = chosen.sent();
    var where = part(sent.purpose()) + (sent.database() == null ? "" : " · " + sent.database());
    El head = row()
        .gap(t.space().s())
        .padding(t.space().s(), t.space().m())
        .align(Style.Align.CENTER)
        .child(ConnectionColors.mark(profile == null ? null : profile.color()))
        .child(
            Label.label(connection(s, chosen)).key("statement-log-connection").ellipsis())
        .child(Label.label(Label.Variant.MUTED, where).ellipsis());
    El code = CodeEditor.embedded(CodeEditor.codeEditor(
            s.app,
            sent.text(),
            editor,
            profile == null ? null : Syntax.of(profile.provider()),
            null)
        .key("statement-log-statement")
        .label("Statement"));
    return col().grow(1).minSize(0, 0).child(head).child(code.grow(1).minSize(0, 0));
  }

  private static String connection(State s, Logged entry) {
    return connection(s, entry.connection());
  }

  // Its name, told apart from another of the same name as the palette does; a deleted one by the
  // start of its id.
  private static String connection(State s, UUID id) {
    var profile = s.profile(id);
    return profile == null
        ? "Deleted connection (" + id.toString().substring(0, 8) + ")"
        : GoTo.label(profile, s.profiles);
  }

  /** The part of the app that sends for the purpose, as the log names it. */
  static String part(Purpose purpose) {
    return switch (purpose) {
      case CATALOG -> "Tree";
      case ROWS -> "Grid";
      case CHANGES -> "Changes";
      case ESTIMATE -> "Estimate";
      case STATEMENT -> "Console";
      case FILE -> "File";
      case TRANSACTION -> "Transaction";
      case SESSION -> "Session";
      case MONITOR -> "Monitor";
      case TRANSFER -> "Copy";
      case DEFINITION -> "Definition";
      case SEARCH -> "Find";
      case EXPORT -> "Export";
      case IMPORT -> "Import";
      case AGENT -> "Agent";
    };
  }

  /** How it ended, as a console's Messages says it. */
  static String outcome(Outcome outcome) {
    return switch (outcome) {
      case Outcome.Rows(long count, boolean more) ->
        ConsoleTab.rows(count) + (more ? " so far" : "");
      case Outcome.Changed(long count) -> ConsoleTab.rows(count) + " changed";
      case Outcome.Done() -> "Done";
      case Outcome.Failed(String message) -> message;
      case Outcome.Cancelled() -> "Cancelled";
    };
  }
}
