package dev.hoori.db.app;

import static com.rethinkj.ui.El.col;
import static com.rethinkj.ui.El.row;
import static com.rethinkj.ui.kit.Button.Variant.SECONDARY;
import static com.rethinkj.ui.kit.Button.button;

import com.rethinkj.ui.App;
import com.rethinkj.ui.El;
import com.rethinkj.ui.Key;
import com.rethinkj.ui.Len;
import com.rethinkj.ui.Side;
import com.rethinkj.ui.Style;
import com.rethinkj.ui.kit.Badge;
import com.rethinkj.ui.kit.BarChart;
import com.rethinkj.ui.kit.Button;
import com.rethinkj.ui.kit.Callout;
import com.rethinkj.ui.kit.Card;
import com.rethinkj.ui.kit.DataGrid;
import com.rethinkj.ui.kit.DataGrid.CellIcon;
import com.rethinkj.ui.kit.EmptyState;
import com.rethinkj.ui.kit.Format;
import com.rethinkj.ui.kit.Icon;
import com.rethinkj.ui.kit.Kbd;
import com.rethinkj.ui.kit.Label;
import com.rethinkj.ui.kit.Menu;
import com.rethinkj.ui.kit.Progress;
import com.rethinkj.ui.kit.Select;
import com.rethinkj.ui.kit.Split;
import com.rethinkj.ui.kit.Symbol;
import com.rethinkj.ui.kit.Tabs;
import com.rethinkj.ui.kit.Theme;
import com.rethinkj.ui.kit.Tooltip;
import dev.hoori.db.core.data.Cut;
import dev.hoori.db.core.data.Export;
import dev.hoori.db.core.data.Field;
import dev.hoori.db.core.data.Kind;
import dev.hoori.db.core.document.Document;
import dev.hoori.db.core.document.PlanSummary;
import dev.hoori.db.core.document.Values;
import dev.hoori.db.core.execution.Transaction;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * A console's results area: the results of its last runs in tabs, each rows in a grid, documents
 * or a count, beside Messages, and above them what went wrong or keeps the console from running.
 * It shows what the console holds and changes only how that is shown.
 */
final class ResultsArea {

  private static final long COPY_LIMIT = 100_000;

  private final ConsoleTab tab;
  private boolean compactFooter;
  private float emptyHeight;
  private Cells.Moments momentsShown; // as the results' grids last showed moments
  private final DataGrid.Selection logSelection = new DataGrid.Selection(DataGrid.Mode.CELLS);
  // The whole document value last read for the value panel, reused across frames while on the same
  // cell so JSON is neither serialized nor formatted anew on every frame.
  private Document wholeDocument;
  private Field wholeField;
  private Object wholeValue;

  /**
   * A chart of a result's visible rows. Each result owns its choices, even when pinned. Only the
   * grid requests rows. The chart keeps field indexes and translates them at the grid boundary.
   */
  static final class Chart {
    private static final int ROW_NUMBER = -1;
    private static final int MAX_BARS = 12;
    private final Menu.State labels = new Menu.State();
    private final Menu.State measures = new Menu.State();
    private int label = ROW_NUMBER;
    private int measure = -1;
    private boolean open;
    private boolean narrow;
    private boolean shortPanel;
    private Split.Position split;

    boolean open() {
      return open;
    }

    private static boolean numeric(Kind kind) {
      return kind == Kind.INTEGER || kind == Kind.DECIMAL;
    }

    private static boolean hasMeasure(ConsoleTab.Output o) {
      for (int i = 0; i < o.layout.shownCount(); i++) {
        if (numeric(o.fields.get(o.layout.column(i)).kind())) {
          return true;
        }
      }
      return false;
    }

    El toggle(ConsoleTab.Output o, ValuePanel value) {
      if (!hasMeasure(o)) {
        return null;
      }
      return Button.toggleIcon(Symbol.ARROW_TRENDING, "Chart", open, on -> {
            open = on;
            if (on) {
              value.open = false;
            }
          })
          .key("chart-toggle");
    }

    El around(ConsoleTab.Output o, ValuePanel value, El grid, Cells.Moments moments) {
      if (!open || value.open || o.rows.isEmpty()) {
        open = false;
        return grid;
      }
      var columns = o.layout.key();
      var numbers =
          columns.stream().filter(c -> numeric(o.fields.get(c).kind())).toList();
      if (numbers.isEmpty()) {
        open = false;
        return grid;
      }
      choose(o, columns, numbers);
      float unit = Theme.CURRENT.get().size().control();
      var panel = panel(o, columns, numbers, moments);
      var first = Split.Position.second(16 * unit);
      var position = split == null ? first : split;
      El view = narrow
          ? panel
          : Split.split(
              Split.Direction.ROW,
              position,
              first,
              p -> split = p,
              grid,
              8 * unit,
              panel,
              10 * unit);
      return col()
          .grow(1)
          .minSize(0, 0)
          .onResize((w, _) -> narrow = w < 20 * unit)
          .child(view.grow(1));
    }

    private void choose(ConsoleTab.Output o, List<Integer> columns, List<Integer> numbers) {
      if (!numbers.contains(measure)) {
        int current = o.layout.column(o.selection.column());
        measure = numbers.contains(current) ? current : numbers.getLast();
        label = columns.stream()
            .filter(c -> !numeric(o.fields.get(c).kind()))
            .findFirst()
            .orElse(ROW_NUMBER);
      }
      if (o.layout.place(label) < 0) {
        label = ROW_NUMBER;
      }
    }

    private El panel(
        ConsoleTab.Output o, List<Integer> columns, List<Integer> numbers, Cells.Moments moments) {
      Theme t = Theme.CURRENT.get();
      // Two projected columns can have the same alias. Their labels must still be distinguishable.
      var counts = new java.util.HashMap<String, Integer>();
      counts.put("Row number", 1);
      columns.forEach(c -> counts.merge(name(o, c), 1, Integer::sum));
      Function<Integer, String> title = c -> {
        String text = name(o, c);
        if (c != ROW_NUMBER && (text.isBlank() || counts.get(text) > 1)) {
          return text + " (#" + (c + 1) + ")";
        }
        return text;
      };
      var choices = new ArrayList<>(columns);
      choices.addFirst(ROW_NUMBER);
      var header = row()
          .gap(t.space().s())
          .align(Style.Align.CENTER)
          .shrink(0)
          .child(Select.select(numbers, measure, title, measures, c -> measure = c)
              .key("chart-measure")
              .label("Chart value")
              .grow(1)
              .basis(0)
              .minSize(0, 0))
          .child(Label.label(Label.Variant.MUTED, "by"))
          .child(Select.select(choices, label, title, labels, c -> label = c)
              .key("chart-label")
              .label("Chart labels")
              .grow(1)
              .basis(0)
              .minSize(0, 0))
          .child(Button.close(() -> open = false).key("chart-close"));
      var panel = col()
          .key("result-chart")
          .onKey(k -> {
            if (k.modifiers() == 0 && k.name().equals("Escape")) {
              open = false;
              return true;
            }
            return false;
          })
          .padding(t.space().m())
          .gap(t.space().s())
          .minSize(0, 0)
          .clip()
          .child(header);
      if (o.selection.isEditing() || o.edits.barShown(o)) {
        return panel.child(Label.label(
                Label.Variant.MUTED,
                "Finish editing and commit or discard changes to see the chart.")
            .wrapText());
      }
      float minimum = 8 * t.size().control();
      var chart = plot(panel, o, moments);
      var box = col().minSize(0, 0).onResize((_, h) -> shortPanel = h < minimum);
      return shortPanel ? box.scroll().child(chart.h(minimum)) : box.child(chart.grow(1));
    }

    private static String name(ConsoleTab.Output o, int column) {
      return column == ROW_NUMBER ? "Row number" : o.fields.get(column).name();
    }

    private El plot(El panel, ConsoleTab.Output o, Cells.Moments moments) {
      int first = Math.clamp(o.selection.firstRowInView(), 0, o.rows.size() - 1);
      int last = o.selection.lastRowInView();
      if (last < first) {
        last = first + MAX_BARS - 1;
      }
      last = Math.min(last, o.rows.size() - 1);
      int current = o.selection.row();
      int limit = narrow ? 9 : MAX_BARS;
      if (current >= first && current <= last) {
        first = Math.max(first, current - limit + 1);
      }
      last = Math.min(last, first + limit - 1);
      var names = new ArrayList<String>();
      var values = new ArrayList<Double>();
      for (int i = first; i <= last; i++) {
        var row = o.rows.get(i);
        names.add(
            label == ROW_NUMBER ? Integer.toString(i + 1) : category(row.get(label), moments));
        values.add(row.get(measure) instanceof Number n ? n.doubleValue() : null);
      }
      int start = first;
      int place = o.layout.place(measure);
      var selected =
          o.selection.column() == place ? new BarChart.Selection(current - start, 0) : null;
      var options = BarChart.options()
          .select(selected, picked -> o.selection.select(start + picked.category(), place));
      if (names.stream().anyMatch(text -> text.length() > 4)) {
        options.horizontal();
      }
      var series = new BarChart.Series(name(o, measure), values);
      El bars = BarChart.barChart(names, List.of(series), options)
          .key("chart-bars")
          .label(series.name())
          .grow(1)
          .basis(0);
      String caption =
          "Rows " + (first + 1) + "–" + (last + 1) + " of " + o.rows.size() + " loaded";
      if (current >= first && current <= last) {
        Object exact = o.rows.get(current).get(measure);
        caption += "   ·   " + names.get(current - first) + "   "
            + (exact == null ? "NULL" : Cells.cell(exact, moments));
      }
      return panel
          .child(bars)
          .child(Tooltip.whenShortened(
              Label.label(Label.Variant.SMALL, caption).key("chart-range").ellipsis(), caption));
    }

    private static String category(Object value, Cells.Moments moments) {
      String text = Cells.cell(value, moments);
      if (text == null) {
        return "NULL";
      }
      text = text.replace('\n', ' ').replace('\r', ' ');
      return text.length() <= 64 ? text : text.substring(0, 63) + "…";
    }
  }

  ResultsArea(ConsoleTab tab) {
    this.tab = tab;
  }

  // What the console waits for: its connection, a plan or a run.
  private String busyMessage() {
    if (tab.activity instanceof ConsoleTab.Waiting || tab.explainWaiting()) {
      return "Connecting…";
    }
    return tab.explaining() && !tab.working() ? "Explaining…" : "Running…";
  }

  /** The results of the last runs in tabs, with Messages; what went wrong above them. */
  El view(State s, App<State> app) {
    Theme t = Theme.CURRENT.get();
    El note = note(s);
    boolean none = tab.outputs.isEmpty() && tab.log.isEmpty();
    if (none && (tab.working() || tab.explaining())) {
      var message = busyMessage();
      return col()
          .grow(1)
          .center()
          .gap(t.space().m())
          .label("Results")
          .child(Progress.spinner())
          .child(Label.label(Label.Variant.MUTED, message));
    }
    El body = none ? emptyResults(t) : tabs(s, app);
    return col()
        .grow(1)
        .minSize(0, 0)
        .label("Results")
        .child(note == null ? null : col().padding(t.space().m()).shrink(0).child(note))
        .child(body);
  }

  /** Keep the title visible even when the editor leaves only a few lines for results. */
  private El emptyResults(Theme t) {
    String title = "Nothing run yet";
    float unit = t.size().control();
    El hints = emptyHeight >= 3 * unit ? shortcutHints(t) : null;
    El empty = emptyHeight >= 7 * unit
        ? EmptyState.emptyState(Symbol.PLAY, title, null, hints)
        : col()
            .role("status")
            .label(title)
            .grow(1)
            .center()
            .padding(0, t.space().xxl(), 0, t.space().xxl())
            .gap(t.space().s())
            .child(Label.label(Label.Variant.STRONG, title))
            .child(hints);
    return empty.minSize(0, 0).onResize((_, h) -> emptyHeight = h);
  }

  private static El shortcutHints(Theme t) {
    return row()
        .wrap()
        .justify(Style.Content.CENTER)
        .align(Style.Align.BASELINE)
        .gap(t.space().s())
        .child(Kbd.kbd(new Key("Enter", Key.CONTROL, false)))
        .child(Label.label(Label.Variant.MUTED, "runs at the caret"))
        .child(Label.label(Label.Variant.MUTED, "·"))
        .child(Kbd.kbd(new Key("Enter", Key.CONTROL | Key.SHIFT, false)))
        .child(Label.label(Label.Variant.MUTED, "runs all"));
  }

  /** A tab for each result and one for Messages, with the one shown. */
  private El tabs(State s, App<State> app) {
    var tabs = new ArrayList<Tabs.Tab>();
    for (var o : tab.outputs) {
      var title = o.plan != null || o.explained != null ? "Plan " + o.number : "Result " + o.number;
      tabs.add(new Tabs.Tab(title, false, false, icon(o)));
    }
    tabs.add(new Tabs.Tab("Messages", false, false, Symbol.TEXT_BULLET_LIST_LTR));
    int at = tab.shown == null ? -1 : tab.outputs.indexOf(tab.shown);
    El content = at < 0 ? messages() : output(s, app, tab.shown);
    return Tabs.tabs(
            tabs,
            at < 0 ? tab.outputs.size() : at,
            i -> tab.shown = i < tab.outputs.size() ? tab.outputs.get(i) : null,
            i -> {},
            content,
            Tabs.options().variant(Tabs.Variant.LINE).switchKeys(false))
        .key("results")
        .grow(1);
  }

  /** A result's tab's icon: pinned, plan, a count, or rows. */
  private static Symbol icon(ConsoleTab.Output o) {
    if (o.pinned) {
      return Symbol.PIN;
    }
    if (o.plan != null || o.explained != null) {
      return Symbol.FLASH;
    }
    return o.fields == null ? Symbol.CHECKMARK_CIRCLE : Symbol.TABLE;
  }

  /** Why nothing runs or what failed, with what the user can do; null for nothing. */
  private El note(State s) {
    Theme t = Theme.CURRENT.get();
    if (tab.activity instanceof ConsoleTab.Stranded) {
      return strandedNote(s);
    }
    // An outcome in doubt stays said, also over later runs, until the user has read it.
    // The act that holds the connection, as a save of it: nothing runs until it is done.
    var locked = s.guard.locked(tab);
    El lock = locked == null
        ? null
        : Callout.callout(
                Callout.Kind.INFO,
                locked,
                "Nothing runs on this console until that is done or given up.")
            .key("locked");
    El manual = tab.unavailable == null || tab.mode != ConsoleTab.Mode.AUTO
        ? null
        : Callout.callout(Callout.Kind.WARNING, "Manual is unavailable", tab.unavailable)
            .key("manual-unavailable");
    El doubted = tab.doubt == null
        ? null
        : Callout.callout(
                Callout.Kind.DANGER,
                ConsoleTab.UNSURE,
                tab.doubt,
                button(SECONDARY, "Acknowledge", () -> tab.acknowledge(s)).key("acknowledge"))
            .key("doubt");
    El failed = tab.transaction == Transaction.FAILED ? failedNote(s) : null;
    El reported = tab.problem == null
        ? null
        : Callout.callout(Callout.Kind.DANGER, tab.problem.title(), tab.problem.text())
            .key("problem");
    var notes = new ArrayList<El>();
    for (var note : new El[] {lock, doubted, reported, manual, failed}) {
      if (note != null) {
        notes.add(note);
      }
    }
    if (notes.size() <= 1) {
      return notes.isEmpty() ? null : notes.getFirst();
    }
    return col().gap(t.space().s()).children(notes.toArray(El[]::new));
  }

  /** The tree's connection failed while the console waited for it: why, with Try again. */
  private El strandedNote(State s) {
    var trouble = tab.id == null ? null : s.catalog.problem(s, new Node.Connection(tab.id));
    var actions = new ArrayList<El>();
    if (trouble != null && trouble.password()) {
      actions.add(button(SECONDARY, "Enter password…", () -> tab.retry(s, true)));
    }
    actions.add(button(SECONDARY, "Try again", () -> tab.retry(s, false)).key("try-again"));
    return Callout.callout(
            Callout.Kind.DANGER,
            trouble == null ? "Not connected" : trouble.title(),
            trouble == null ? null : trouble.text(),
            actions.toArray(El[]::new))
        .key("unconnected");
  }

  /** The transaction failed: the server takes nothing more in it but a rollback. */
  private El failedNote(State s) {
    return Callout.callout(
            Callout.Kind.WARNING,
            "The transaction failed",
            "The server ignores every statement in it until it is rolled back; its changes are"
                + " lost.",
            button(
                    SECONDARY,
                    ConsoleTab.ROLLBACK_BUTTON,
                    tab.canRollback() ? () -> tab.rollBackTransaction(s) : null)
                .key("roll-back"))
        .key("failed");
  }

  /** A result: its rows in the grid, documents whole, or the number of rows it changed. */
  private El output(State s, App<State> app, ConsoleTab.Output o) {
    Theme t = Theme.CURRENT.get();
    El pin = Button.toggleIcon(
            Symbol.PIN, o.pinned ? "Unpin" : "Pin", o.pinned, on -> o.pinned = on)
        .key("pin");
    if (o.fields == null) {
      return changed(s, o, pin);
    }
    if (o.plan != null) {
      return PlanView.view(
          app, o.plan, o.planState, o.shown, o.planRolledBack, pin, msg -> tab.say(s, msg));
    }
    boolean ofDocuments = o.ofDocuments;
    String about = about(o, ofDocuments);
    var presented = o.presentation.view(
        app, Cells.Moments.of(s), ofDocuments, () -> gridView(s, app, o), () -> documentPage(s, o));
    var footer = new ArrayList<El>();
    if (ofDocuments) {
      footer.add(o.presentation.picker("result-shown", o.presentation::mode));
    }
    // The edit actions on a line of their own while there is something to commit, as a table's.
    var edited = o.edits.barShown(o) ? new ArrayList<El>() : null;
    ResultEdits.editControls(s, tab, o, footer, edited);
    // The edit feedback may shorten to nothing, so the status's tooltip has it too.
    String why = editStatus(footer);
    var actions = row().gap(t.space().xs()).align(Style.Align.CENTER);
    if (tab.canStopReading(s, o)) {
      // An icon, as Pin: the footer of an open MongoDB cursor holds the switcher and paging too.
      actions.child(
          Button.icon(Button.Variant.GHOST, Symbol.STOP, "Stop reading", () -> tab.stopReading(s))
              .key("stop-reading"));
    }
    if (!ofDocuments && o.plan == null && !o.rows.isEmpty()) {
      actions.child(exportMenu(s, app, o)).child(o.chart.toggle(o, tab.value));
    }
    for (El e : presented.footer()) {
      // No Columns button: too wide for a narrow result, whose headers' menu opens the same chooser
      // (rethinkj/ui#1231).
      if ("value-toggle".equals(e.key())) {
        actions.child(e);
      } else {
        footer.add(e);
      }
    }
    actions.child(pin);
    footer.add(actions);
    El label = Label.label(Label.Variant.MUTED, about).key("result-status").ellipsis();
    El status = why == null
        ? Tooltip.whenShortened(label, about)
        : Tooltip.tooltip(label, about + "\n" + why);
    // As in a table's tab: the status keeps half the footer, so the texts at the end shorten first.
    status.style().minWidth = Len.percent(0.5f);
    var content = col()
        .grow(1)
        .minSize(0, 0)
        .child(ResultEdits.writeProblemCallout(o.edits))
        .child(o.explained == null ? null : explained(o.explained))
        .child(presented.body().grow(1));
    if (edited != null) {
      ResultEdits.addBar(content, edited);
    }
    return content.child(resultFooter(status, footer));
  }

  /** Leave room for both status texts even beside Stop reading, Chart, Export, Value and Pin. */
  private El resultFooter(El status, List<El> parts) {
    Theme t = Theme.CURRENT.get();
    var bar = Card.footer(status, parts.toArray(El[]::new))
        .onResize((w, _) -> compactFooter = w < 18 * t.size().control());
    if (compactFooter) {
      bar.padding(0, t.space().s()).gap(t.space().xs());
    }
    return bar;
  }

  /** Above the reply of an explain: its plan in a line, and a mark where it reads every document. */
  private static El explained(PlanSummary summary) {
    Theme t = Theme.CURRENT.get();
    var text = summary.text();
    var header = row()
        .padding(t.space().s(), t.space().xl())
        .gap(t.space().m())
        .align(Style.Align.CENTER)
        .shrink(0)
        .child(Icon.icon(Symbol.FLASH, Icon.Variant.ACCENT))
        .child(
            Tooltip.whenShortened(Label.label(text).key("plan-summary").grow(1).ellipsis(), text));
    if (summary.collectionScan()) {
      header.child(Badge.badge(Badge.Kind.WARNING, "Collection scan").key("collection-scan"));
    }
    return header.key("explained");
  }

  /** The text of the footer's edit status, or null where it has none. */
  private static String editStatus(List<El> footer) {
    String why = null;
    for (El e : footer) {
      if ("edit-status".equals(e.key())) {
        why = e.text().string();
      }
    }
    return why;
  }

  private El exportMenu(State s, App<State> app, ConsoleTab.Output o) {
    var cols = o.fields.stream().map(Field::name).toList();
    var moments = Cells.Moments.of(s);
    Function<Object, String> text = v -> Cells.text(v, moments);
    var items = List.of(
        Menu.item(
            "Copy as CSV",
            () -> copyExport(s, app, o, "CSV", () -> Export.csv(cols, o.rows, text))),
        Menu.item(
            "Copy as JSON",
            () -> copyExport(s, app, o, "JSON", () -> Export.json(cols, o.rows, text))),
        Menu.item(
            "Copy as Markdown",
            () -> copyExport(s, app, o, "Markdown", () -> Export.markdown(cols, o.rows, text))),
        Menu.item(
            "Copy as SQL INSERT",
            () -> copyExport(
                s,
                app,
                o,
                "SQL INSERT",
                () -> Export.sqlInsertsForFields("results", o.provider, o.fields, o.rows, text))));
    El trigger = Button.icon(
            Button.Variant.GHOST, Symbol.ARROW_EXPORT_LTR, "Export", o.exportMenu::toggle)
        .expanded(o.exportMenu.isOpen())
        .key("export");
    return Menu.dropdown(trigger, o.exportMenu, items, Side.TOP, Style.Align.END);
  }

  private void copyExport(
      State s, App<State> app, ConsoleTab.Output o, String format, Supplier<String> text) {
    var refusal = Export.refusal(o.rows, format.equals("SQL INSERT"));
    if (refusal != null) {
      tab.say(s, "Not copied as " + format + ": " + refusal);
      return;
    }
    app.clipboard().write(text.get());
    tab.say(s, "Copied " + ConsoleTab.rows(o.rows.size(), false) + " as " + format);
  }

  /** A count: the number of rows, or documents, the statement changed. */
  private El changed(State s, ConsoleTab.Output o, El pin) {
    boolean open =
        !o.pinned && tab.transaction == Transaction.OPEN && !tab.empty && tab.doubt == null;
    return col()
        .grow(1)
        .minSize(0, 0)
        .child(EmptyState.emptyState(
                open ? Symbol.LOCK_OPEN : Symbol.CHECKMARK_CIRCLE,
                ConsoleTab.rows(o.count, tab.documents(s)) + ConsoleTab.CHANGED,
                open ? "Transaction open in this console. Commit or roll back to finish." : null,
                null)
            .key("changed"))
        .child(Card.footer(
            Label.label(Label.Variant.MUTED, ConsoleTab.brief(o.shown)).ellipsis(), pin));
  }

  /** What a result's status line says: how many of its rows it holds, and its statement. */
  private static String about(ConsoleTab.Output o, boolean documents) {
    // Of a read left open, the server's estimate, short and first, as the footer may be narrow;
    // none
    // below the rows read.
    String count = o.estimated > 0 && o.estimated >= o.rows.size() && (o.more || o.cut)
        ? String.format(Locale.ROOT, "%,d", o.rows.size()) + " of about "
            + ConsoleTab.rows(o.estimated, documents)
        : ConsoleTab.rows(o.rows.size(), documents);
    String held;
    if (o.more) {
      held = count + " so far · cursor open, more as it scrolls";
    } else if (o.cut) {
      held = "the first " + count + "; "
          + switch (o.cutReason) {
            case LEFT -> "the rest was not read";
            case STOPPED -> "reading stopped";
            case IDLE -> "reading stopped after being idle";
            case LIMIT -> "limit reached, the rest was not read";
          };
    } else if (o.dropped > 0) {
      held = "the first " + count + " of " + ConsoleTab.rows(o.rows.size() + o.dropped, documents)
          + "; the rest was read and not kept";
    } else {
      held = count;
    }
    // The rows first: a long statement is cut short at the end, not the state of its read.
    return held + " · " + ConsoleTab.brief(o.shown);
  }

  /** The page of the result's documents for the JSON and Tree strategies. */
  private DocumentPresentation.DocumentPage documentPage(State s, ConsoleTab.Output o) {
    int last = Math.max(0, (o.documents.size() - 1) / ConsoleTab.PORTION);
    if (o.presentation.page() > last && !tab.readsOn(o)) {
      o.presentation.page(
          last); // the next page did not come: nothing was left, or the read stopped
    }
    int page = (int) o.presentation.page();
    int from = page * ConsoleTab.PORTION;
    int to = Math.min(from + ConsoleTab.PORTION, o.documents.size());
    var paging = new DocumentPresentation.Paging(
        page > 0,
        (page + 1) * ConsoleTab.PORTION < o.documents.size() || o.more,
        () -> turn(s, o, 0),
        () -> turn(s, o, page - 1),
        () -> turn(s, o, page + 1),
        o.more ? null : () -> turn(s, o, last)); // the last is known once all is read
    return new DocumentPresentation.DocumentPage(
        "p" + page,
        o.documents,
        from,
        to,
        from,
        to,
        to <= from && o.more,
        "Documents of result " + o.number,
        paging);
  }

  /**
   * Shows the page of the result's documents, reading the next portion where it is not full: not
   * past one that is not, which shows what comes first.
   */
  private void turn(State s, ConsoleTab.Output o, int page) {
    int at = o.documents.size();
    int clamped = Math.clamp(page, 0, at / ConsoleTab.PORTION);
    o.presentation.page(clamped);
    if ((clamped + 1) * ConsoleTab.PORTION > at) {
      tab.want(s, o, at + ConsoleTab.PORTION - 1);
    }
  }

  /**
   * The result's grid and value panel input: where the result holds documents whole, the panel
   * takes the cell's value from the document; a text cut short beyond a SQL result's budget stays
   * so, as the statement may not name a row to read it by.
   */
  private DocumentPresentation.GridView gridView(State s, App<State> app, ConsoleTab.Output o) {
    o.layout.of(o.fields.stream().map(Field::name).toList());
    int row = o.selection.row();
    int column = o.layout.column(o.selection.column());
    ValuePanel.Cell cell = null;
    String note = null;
    if (!tab.value.open && wholeDocument != null) {
      wholeDocument = null;
      wholeField = null;
      wholeValue = null;
    }
    // A row beyond those read is the one that asks for more.
    if (tab.value.open
        && row >= 0
        && row < o.rows.size() + (o.more ? 1 : 0)
        && column >= 0
        && column < o.fields.size()) {
      var field = o.fields.get(column);
      var v = row < o.rows.size() ? panelValue(o, row, column) : null;
      cell = new ValuePanel.Cell(field.name(), field.type(), field.kind(), v);
      if (v instanceof Cut) {
        note = Cells.icon(v).tooltip() + "; a result keeps no more";
      }
    }
    return new DocumentPresentation.GridView(
        () -> grid(s, app, o),
        tab.value,
        cell,
        note,
        cell != null && row >= o.rows.size(),
        null,
        null,
        o.summed::summary);
  }

  /** The cell's whole value for the value panel, cached across frames while on the same cell. */
  private Object panelValue(ConsoleTab.Output o, int row, int column) {
    if (o.edits.changes != null
        && o.edits.changes.cellStatus(row, column) != DataGrid.Status.UNCHANGED) {
      wholeDocument = null;
      wholeField = null;
      wholeValue = null;
      return o.edits.changes.cell(row, column);
    }
    if (o.documents.isEmpty() || row >= o.documents.size()) {
      wholeDocument = null;
      wholeField = null;
      wholeValue = null;
      return o.rows.get(row).get(column);
    }
    var document = o.documents.get(row);
    var field = o.fields.get(column);
    if (document != wholeDocument || !field.equals(wholeField)) {
      wholeDocument = document;
      wholeField = field;
      wholeValue = Values.whole(field, document);
    }
    return wholeValue;
  }

  // shortcut: an editable result keeps the kit's copy limit for paste and clear, so Control+C of
  // one
  // cell copies it whole here; drop this once they have a limit of their own (rethinkj/ui#511).
  private static boolean copiesOneWhole(
      App<State> app, ConsoleTab.Output o, Key k, Cells.Moments moments, String nullText) {
    boolean copy =
        k.modifiers() == Key.CONTROL && (k.name().equals("C") || k.name().equals("Insert"));
    if (!copy || o.selection.isEditing()) {
      return false;
    }
    var ranges = o.selection.ranges();
    var only = ranges.size() == 1 ? ranges.getFirst() : null;
    if (!ranges.isEmpty()
        && (only == null || only.top() != only.bottom() || only.left() != only.right())) {
      return false;
    }
    int row = only == null ? o.selection.row() : only.top();
    int column = only == null ? o.selection.column() : only.left(); // of the columns shown
    if (row < 0 || row >= o.rows.size() || column < 0 || column >= o.layout.shownCount()) {
      return false;
    }
    var at = new DataGrid.Range(row, column, row, column);
    copy(app, o, new DataGrid.Copy(List.of(at), false, 1), moments, nullText);
    return true;
  }

  /** The cell's whole value: from the document where the result holds documents, else the row's. */
  private static Object cellValue(ConsoleTab.Output o, int row, int column) {
    return !o.documents.isEmpty() && row < o.documents.size()
        ? Values.whole(o.fields.get(column), o.documents.get(row))
        : o.rows.get(row).get(column);
  }

  /** The result's rows, editable where core found the result editable, with the table tab's cells. */
  private El grid(State s, App<State> app, ConsoleTab.Output o) {
    var moments = Cells.Moments.of(s);
    if (momentsShown != null && !momentsShown.equals(moments)) {
      tab.outputs.forEach(each -> each.find.refresh());
    }
    momentsShown = moments;
    var nullText = Cells.nullText(s.settings.copyNull());
    var editable = o.edits.editable;
    var changes = o.edits.changes;
    // While a write runs, an act holds the console or its connection was opened again, no edit,
    // paste, undo or redo comes between; the changes staged stay shown.
    BooleanSupplier free = () ->
        o.edits.writing == null && s.guard.locked(tab) == null && ResultEdits.current(s, tab, o);
    var columns = new ArrayList<DataGrid.Column>();
    for (int c = 0; c < o.fields.size(); c++) {
      int at = c;
      var field = o.fields.get(c);
      var col = Cells.column(
          field, o.widths, c, row -> row < o.rows.size() ? o.rows.get(row).get(at) : null, moments);
      columns.add(
          editable != null && changes != null
              ? ResultEdits.editedColumn(o, col, at, free, true, moments)
              : col);
    }
    var options = DataGrid.options()
        .select(o.selection)
        .compactMenus(true)
        .onResize((c, w) -> o.widths[c] = w)
        .fitColumns(o.fit)
        .rowNumbers()
        .adaptiveHeaders()
        .highlightCrosshair()
        .nullBadge(true)
        .copy(app.clipboard())
        .find(app, o.find)
        .nullText(nullText)
        // Every copy whole; an editable result keeps the kit's limit, which also bounds a paste or
        // clear of a selection (rethinkj/ui#511).
        .copyLimit(editable == null ? 0 : 100_000, copy -> copy(app, o, copy, moments, nullText))
        .loading(row -> row < o.rows.size(), (_, last) -> tab.want(s, o, last));
    if (o.chart.open()) {
      // Keep the chart in step with the rows the grid already shows, even on a wheel scroll.
      options.onRowsInView((_, _) -> {});
    }
    o.layout.apply(options);
    int count;
    if (editable != null && changes != null) {
      ResultEdits.configureGrid(s, o, options, free, false);
      count = changes.rowCount();
    } else {
      count = (int) Math.min(o.rows.size() + (o.more ? 1L : 0L), DocumentPresentation.GRID_ROWS);
    }
    El grid =
        DataGrid.dataGrid(columns, count, options).key("grid").label("Rows of result " + o.number);
    // After the grid has moved the selection with its rows. A result's rows only grow, or change in
    // place where a commit wrote them, which counts as a change of its edits.
    o.summed.build(
        o.layout.shown(columns),
        o.selection,
        count,
        row -> row < o.rows.size(),
        List.of(),
        o.rows.size(),
        changes,
        changes == null ? 0 : changes.revision(),
        o.layout.key());
    if (editable != null && changes != null) {
      Predicate<Key> guard = k ->
          ResultEdits.rejectUnloadedKey(app, o, k) || copiesOneWhole(app, o, k, moments, nullText);
      grid.onKeyFirst(guard);
    }
    return o.chart.around(o, tab.value, grid, moments);
  }

  /**
   * Copies the selected cells: one cell whole, as the grid's own cells hold only the start of a
   * long text; more cells as the grid shows them, which bounds the text of a large selection.
   */
  // shortcut: the grid copies what it shows (rethinkj/ui#414); drop this once it copies it whole.
  private static void copy(
      App<State> app,
      ConsoleTab.Output o,
      DataGrid.Copy copy,
      Cells.Moments moments,
      String nullText) {
    if (copy.cells() > COPY_LIMIT) {
      return;
    }
    for (var range : copy.ranges()) {
      if (range.bottom() >= o.rows.size()) {
        return;
      }
    }
    boolean one = copy.cells() == 1;
    var changes = o.edits.changes;
    var whole = new ArrayList<DataGrid.Column>(o.fields.size());
    for (int c = 0; c < o.fields.size(); c++) {
      var field = o.fields.get(c);
      int at = c;
      whole.add(new DataGrid.Column(field.name(), 0, Cells.type(field.kind()), row -> {
        if (changes != null && changes.cellStatus(row, at) != DataGrid.Status.UNCHANGED) {
          return changes.cell(row, at);
        }
        return one
            ? Cells.text(cellValue(o, row, at), moments)
            : Cells.cell(o.rows.get(row).get(at), moments);
      }));
    }
    // The selection's ranges are of the columns shown.
    app.clipboard()
        .write(DataGrid.copyText(o.layout.shown(whole), copy.ranges(), copy.headers(), nullText));
  }

  /** What ran, how long it took, what it gave, and what the server said along the way. */
  private El messages() {
    Theme t = Theme.CURRENT.get();
    float unit = t.size().control();
    var columns = List.of(
        new DataGrid.Column(
                "Statement",
                16 * unit,
                DataGrid.DataType.TEXT,
                row -> tab.log.get(row).statement())
            .sortable(false),
        new DataGrid.Column(
                "Took",
                4 * unit,
                Format.DURATION.type(),
                row -> Format.DURATION.text(tab.log.get(row).took()))
            .sortable(false),
        new DataGrid.Column(
                "Result",
                20 * unit,
                DataGrid.DataType.TEXT,
                row -> tab.log.get(row).text())
            .sortable(false)
            .cellIcon(row -> switch (tab.log.get(row).level()) {
              case RAN -> null;
              case WARNING -> CellIcon.before(Symbol.WARNING, Icon.Variant.WARNING);
              case ERROR -> CellIcon.before(Symbol.ERROR_CIRCLE, Icon.Variant.DANGER);
            }));
    return DataGrid.dataGrid(
            columns,
            tab.log.size(),
            DataGrid.options().select(logSelection).rowNumbers().columnLines(true))
        .key("messages")
        .label("Messages")
        .grow(1);
  }
}
