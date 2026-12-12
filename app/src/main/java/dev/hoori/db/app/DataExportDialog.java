package dev.hoori.db.app;

import static com.rethinkj.ui.El.col;
import static com.rethinkj.ui.El.el;
import static com.rethinkj.ui.El.row;
import static com.rethinkj.ui.kit.Button.Variant.GHOST;
import static com.rethinkj.ui.kit.Button.Variant.PRIMARY;
import static com.rethinkj.ui.kit.Button.Variant.SECONDARY;
import static com.rethinkj.ui.kit.Button.button;
import static com.rethinkj.ui.kit.Checkbox.checkbox;
import static com.rethinkj.ui.kit.Icon.icon;
import static com.rethinkj.ui.kit.Label.label;

import com.rethinkj.ui.App;
import com.rethinkj.ui.Colors;
import com.rethinkj.ui.Cursor;
import com.rethinkj.ui.El;
import com.rethinkj.ui.FileDialog;
import com.rethinkj.ui.Style;
import com.rethinkj.ui.kit.Badge;
import com.rethinkj.ui.kit.Button;
import com.rethinkj.ui.kit.Callout;
import com.rethinkj.ui.kit.Card;
import com.rethinkj.ui.kit.Dialog;
import com.rethinkj.ui.kit.Divider;
import com.rethinkj.ui.kit.Form;
import com.rethinkj.ui.kit.Group;
import com.rethinkj.ui.kit.Icon;
import com.rethinkj.ui.kit.Label;
import com.rethinkj.ui.kit.Menu;
import com.rethinkj.ui.kit.Progress;
import com.rethinkj.ui.kit.Segmented;
import com.rethinkj.ui.kit.Select;
import com.rethinkj.ui.kit.Symbol;
import com.rethinkj.ui.kit.TextField;
import com.rethinkj.ui.kit.Theme;
import com.rethinkj.ui.kit.Tooltip;
import dev.hoori.db.core.catalog.CatalogException;
import dev.hoori.db.core.catalog.Column;
import dev.hoori.db.core.catalog.Container;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.data.Field;
import dev.hoori.db.core.data.Rows;
import dev.hoori.db.core.file.Encoding;
import dev.hoori.db.core.file.Export;
import dev.hoori.db.core.file.FileProblem;
import dev.hoori.db.core.file.Format;
import dev.hoori.db.core.file.LineEnd;
import dev.hoori.db.core.query.QueryException;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.IntStream;

/**
 * Export data: the rows of tables and views of a schema, or of a database without schemas, each
 * into a file of its own in a folder, in a format with its options. It lists the tables and
 * writes them on a session of its own, read-only at the server, never the tree's; each table is
 * read in one go and written as its rows come, with its progress, and Cancel gives up the table
 * that is written, whose file is not left behind, and those after it.
 */
final class DataExportDialog {

  private static final String LINE_ENDS = "Line ends";
  private static final String INVALID_NULL =
      "NULL as cannot hold the delimiter, the quote character or a line end.";

  /** The formats a file can have. */
  enum Kind {
    CSV("CSV"),
    TSV("TSV"),
    JSON("JSON array"),
    LINES("JSON Lines");

    final String label;

    Kind(String label) {
      this.label = label;
    }

    boolean delimited() {
      return this == CSV || this == TSV;
    }
  }

  /** What a table's export came to. */
  sealed interface Outcome {
    Table table();

    record Written(Table table, String file, long rows) implements Outcome {}

    record Failed(Table table, String file, String why) implements Outcome {}
  }

  final UUID id;
  final Container container;
  private final Table first; // the table checked alone at first, or null for all
  private Lane lane; // the dialog's own session, or null once closed
  private char[] password; // the session's copy, wiped as it closes

  List<Table> tables; // as the session read them, null while it reads
  String problem; // why it cannot go on, or null
  final Set<Table> checked = new LinkedHashSet<>();

  Kind kind = Kind.CSV;
  final Options options = new Options();
  private LineEnd delimitedLineEnd = LineEnd.CRLF;
  boolean advancedOpen;
  Path folder;

  // The active table supplies the sample and, when checked alone, the column picker.
  private Table active;
  private Lane.Asked reading;
  private ExportPreview preview;
  private String previewProblem;
  private boolean asText;
  private String filter = "";
  List<Column> columns;
  final SortedSet<Integer> chosen = new TreeSet<>();

  // The export as it runs, and what it came to.
  private Lane.Asked running;
  private int runs; // each export's number, so that what an earlier one posts is dropped
  private int at; // the table it writes, from 0
  private long rows; // the rows written of that table
  final List<Outcome> outcomes = new ArrayList<>();
  boolean cancelled;
  private List<Table> plan = List.of();

  final Menu.State delimiterMenu = new Menu.State();
  final Menu.State quoteMenu = new Menu.State();
  final Menu.State quotingMenu = new Menu.State();
  final Menu.State encodingMenu = new Menu.State();
  final Menu.State lineEndMenu = new Menu.State();

  private DataExportDialog(UUID id, Container container, Table first) {
    this.id = id;
    this.container = container;
    this.first = first;
  }

  /**
   * The dialog for the container's tables, with the given one checked alone, or all where it is
   * null; it opens its session and reads the tables at once.
   */
  static DataExportDialog open(State s, UUID id, Container container, Table first) {
    var dialog = new DataExportDialog(id, container, first);
    dialog.options.apply(s.settings.delimited());
    dialog.delimitedLineEnd = s.settings.delimited().lineEnd();
    var session = s.catalog.session(s, id, container.database().name(), true);
    if (session == null) {
      dialog.problem = "The connection is not connected.";
      return dialog;
    }
    dialog.lane = session.lane();
    dialog.password = session.password();
    dialog.lane.ask(
        s.app,
        "read the tables to export",
        Lane.Priority.VIEW,
        link -> link.tables(container),
        read -> dialog.listed(s, read),
        e -> dialog.problem = "The tables could not be read: " + words(s, dialog.id, e));
    return dialog;
  }

  private void listed(State s, List<Table> read) {
    tables = List.copyOf(read);
    checked.clear();
    for (var table : tables) {
      if (first == null || table.equals(first)) {
        checked.add(table);
      }
    }
    selectionChanged(s);
  }

  private void selectionChanged(State s) {
    if (!checked.contains(active)) {
      show(s, checked.isEmpty() ? null : checked.iterator().next());
    } else if (checked.size() == 1 && columns == null && reading == null) {
      // An export of several tables can have interrupted the active table's column read.
      show(s, active);
    } else if (checked.size() > 1 && columns != null) {
      // Multi-table exports always include every column, also after narrowing back to one.
      chooseAllColumns();
    }
  }

  private void chooseAllColumns() {
    chosen.clear();
    IntStream.range(0, columns.size()).forEach(chosen::add);
  }

  private void show(State s, Table table) {
    if (table != null && table.equals(active) && previewProblem == null) {
      return;
    }
    stopReading();
    active = table;
    preview = null;
    previewProblem = null;
    columns = null;
    chosen.clear();
    if (table == null || lane == null) {
      return;
    }
    reading = lane.ask(
        s.app,
        "read the columns to export",
        Lane.Priority.VIEW,
        link -> link.columns(table),
        read -> {
          columns = List.copyOf(read);
          chooseAllColumns();
          reading = lane.ask(
              s.app,
              "preview the table to export",
              Lane.Priority.VIEW,
              link -> link.read(table, read, 0, ExportPreview.ROWS),
              page -> {
                reading = null;
                preview = new ExportPreview(page);
              },
              e -> previewFailed(s, e));
        },
        e -> previewFailed(s, e));
  }

  private void previewFailed(State s, Exception e) {
    reading = null;
    previewProblem = (columns == null ? "Cannot read columns. " : "Cannot preview this table. ")
        + words(s, id, e);
  }

  // A slow view must not keep the next preview or the export waiting on the session.
  private void stopReading() {
    if (reading != null) {
      reading.cancel();
      reading = null;
      previewProblem = "Preview stopped. Select the table name to try again.";
    }
  }

  private static String words(State s, UUID id, Exception e) {
    var detail = switch (e) {
      case QueryException q -> q.detail().isEmpty() ? q.getMessage() : q.detail();
      case CatalogException c -> c.getMessage();
      case IOException io -> FileProblem.of(io);
      default -> e.getMessage() == null ? e.toString() : e.getMessage();
    };
    return words(s, id, detail);
  }

  // The server's words, unless they hold the connection's password.
  private static String words(State s, UUID id, String detail) {
    return CatalogTree.words(s.catalog.live(id), detail);
  }

  /** The format with the options chosen. */
  Format format() {
    return switch (kind) {
      case CSV -> options.delimited(options.delimiter.character);
      case TSV -> options.delimited('\t');
      case JSON -> Format.Json.ARRAY.withLineEnd(options.lineEnd);
      case LINES -> Format.Json.LINES.withLineEnd(options.lineEnd);
    };
  }

  /** The tables to export, in the order listed. */
  private List<Table> planned() {
    return tables == null
        ? List.of()
        : tables.stream().filter(checked::contains).toList();
  }

  boolean running() {
    return running != null;
  }

  /** Why Export cannot start, or null where it can. */
  String missing() {
    if (tables == null || lane == null) {
      return "";
    }
    if (checked.isEmpty()) {
      return "Check a table to export.";
    }
    if (checked.size() == 1 && (columns == null || chosen.isEmpty())) {
      return columns == null ? "" : "Check a column to export.";
    }
    if (folder == null) {
      return "Choose the folder to export into.";
    }
    try {
      format();
    } catch (IllegalArgumentException _) {
      return INVALID_NULL;
    }
    return null;
  }

  /** Chooses the folder in the system's dialog. */
  void chooseFolder(State s) {
    var dialog = FileDialog.chooseFolder("Export into folder");
    s.app.fileDialog(
        folder == null ? dialog : dialog.in(folder),
        choice -> {
          if (!choice.cancelled()) {
            folder = choice.path();
          }
        },
        error -> problem = "The folder could not be chosen: " + error);
  }

  /** Writes each table checked into its file, one after another, on the dialog's session. */
  void export(State s) {
    if (missing() != null || running()) {
      return;
    }
    stopReading();
    plan = planned();
    var format = format();
    var names = Export.fileNames(plan, format);
    var into = folder;
    var single = plan.size() == 1 && columns != null ? List.copyOf(columns) : null;
    var picked = List.copyOf(chosen);
    var app = s.app;
    int run = ++runs;
    outcomes.clear();
    cancelled = false;
    at = 0;
    rows = 0;
    var job = new Job(plan, names, into, format, single, picked, app, run);
    running = lane.ask(
        app,
        "export tables",
        Lane.Priority.VIEW,
        link -> {
          for (int i = 0; i < job.tables().size(); i++) {
            if (Thread.currentThread().isInterrupted()) {
              throw new InterruptedException("The export was cancelled");
            }
            int index = i;
            app.post(() -> started(run, index));
            var done = write(link, job, i);
            app.post(() -> finished(app.state(), run, done));
          }
          return null;
        },
        _ -> {
          if (run == runs) {
            running = null;
          }
        },
        e -> {
          if (run == runs) {
            running = null;
            problem = "The export stopped: " + words(s, id, e);
          }
        });
  }

  // What a run of the export writes, where, and whom it tells how far it is: the columns chosen of
  // the one table where only one is written, else each table's own.
  private record Job(
      List<Table> tables,
      List<String> names,
      Path into,
      Format format,
      List<Column> single,
      List<Integer> picked,
      App<State> app,
      int run) {}

  // Writes the job's table at the index into its file; what came of it. A cancel ends the run.
  private Outcome write(Servers.Link link, Job job, int index)
      throws QueryException, CatalogException {
    var table = job.tables().get(index);
    var name = job.names().get(index);
    try {
      var all = job.single() != null ? job.single() : link.columns(table);
      var these = job.single() != null
          ? job.picked()
          : IntStream.range(0, all.size()).boxed().toList();
      long written = Export.write(
          job.into().resolve(name),
          job.format(),
          each -> link.export(table, all, these, counting(job.app(), job.run(), each)));
      return new Outcome.Written(table, name, written);
    } catch (QueryException e) {
      if (e.failure() == QueryException.Failure.CANCELLED
          || e.failure() == QueryException.Failure.ABORTED) {
        throw e;
      }
      return new Outcome.Failed(table, name, e.detail().isEmpty() ? e.getMessage() : e.detail());
    } catch (CatalogException e) {
      if (e.failure() == CatalogException.Failure.CANCELLED
          || e.failure() == CatalogException.Failure.ABORTED) {
        throw e;
      }
      return new Outcome.Failed(table, name, e.getMessage());
    } catch (IOException e) {
      return new Outcome.Failed(table, name, FileProblem.of(e));
    }
  }

  // The rows as they go by, told now and then, not each one.
  private Rows.Each counting(App<State> app, int run, Rows.Each each) {
    return new Rows.Each() {
      private long count;
      private long told = System.nanoTime();

      @Override
      public void fields(List<Field> fields) throws IOException {
        each.fields(fields);
      }

      @Override
      public void row(List<Object> values) throws IOException {
        each.row(values);
        count++;
        var now = System.nanoTime();
        if (now - told > 100_000_000L) {
          told = now;
          var n = count;
          app.post(() -> {
            if (run == runs) {
              rows = n;
            }
          });
        }
      }
    };
  }

  private void started(int run, int index) {
    if (run == runs) {
      at = index;
      rows = 0;
    }
  }

  private void finished(State s, int run, Outcome outcome) {
    if (run == runs) {
      outcomes.add(
          switch (outcome) {
            case Outcome.Failed(var table, var file, var why) ->
              new Outcome.Failed(table, file, words(s, id, why));
            case Outcome.Written w -> w;
          });
    }
  }

  /** Gives up the export: the table it writes leaves no file, and those after it are not begun. */
  void cancel() {
    if (running != null) {
      running.cancel();
      running = null;
      runs++;
      cancelled = true;
    }
  }

  /** Closes the dialog and its session, giving up what it runs. */
  void close(State s) {
    cancel();
    end(s);
    s.dialogs.dataExport = null;
  }

  /** Ends its session, as Exit and the end of its connection do; the dialog stays as it was. */
  void end(State s) {
    stopReading();
    if (running != null) {
      cancel();
    }
    if (lane != null) {
      Teller.close(s, lane, id, password, "the export's session", true);
      lane = null;
      if (problem == null) {
        problem = "The connection ended.";
      }
    }
    if (password != null) {
      Arrays.fill(password, '\0');
      password = null;
    }
  }

  // The view

  private static El line() {
    return row().align(Style.Align.CENTER).gap(8);
  }

  private static El muted(String text) {
    return label(Label.Variant.MUTED, text).fontSize(13);
  }

  private static El shortLabel(String name) {
    return Tooltip.whenShortened(label(Label.Variant.STRONG, name).ellipsis().minSize(0, 0), name);
  }

  El view(State s) {
    var t = Theme.CURRENT.get();
    var window = s.app.windows().of(s.app);
    float sides = 4 * t.space().xl() + 2 * t.size().stroke();
    float width = window == null ? 830 : Math.min(830, window.width() - sides);
    // Reserve the dialog chrome, format bar, columns and destination. The dialog scrolls
    // when the advanced fields are open or the window cannot fit two rows in each pane.
    float full =
        (ExportPreview.ROWS + 1) * t.grid().rowHeight() + t.scrollbars().strip() + 74;
    float reserved = width < 775 ? 285f : 245f;
    float height =
        window == null ? full : Math.clamp(window.height() - sides - reserved, 190, full);
    boolean busy = running();
    var content = col().w(width).gap(14);
    if (problem != null) {
      content.child(
          Callout.callout(Callout.Kind.DANGER, "Cannot export", problem).key("problem"));
    }
    if (busy || !outcomes.isEmpty() || cancelled) {
      content.child(progress());
    }
    var selected = planned();
    var names = Export.fileNames(selected, formatOr());
    content.child(toolbar(width, busy));
    if (kind.delimited()) {
      content.child(advanced(busy));
    }
    content.child(Divider.divider());
    String name = selected.isEmpty() ? null : names.get(selected.indexOf(active));
    // Enter in the filter or the read-only preview must not write files.
    var panes = panes(s, width, height, name);
    if (panes != null) {
      content.child(panes.onKey(key -> key.name().equals("Enter")));
    }
    if (checked.size() == 1 && columns != null) {
      content.child(columns(busy));
    }
    content.child(Divider.divider()).child(destination(s, names, busy));

    return dialog(s, content, width, busy);
  }

  private El panes(State s, float width, float height, String name) {
    if (tables == null) {
      if (problem != null) {
        return null;
      }
      return line().role("status").child(Progress.spinner()).child(muted("Reading the tables…"));
    }
    if (width < 550) {
      return col()
          .gap(14)
          .children(sources(s, width, 200), sample(s, name, width).h(250));
    }
    float left = Math.clamp(width * .40f, 250, 280);
    return row()
        .gap(16)
        .h(height)
        .children(
            sources(s, left, height),
            Divider.vertical(),
            sample(s, name, width - left - 33).grow(1));
  }

  private El dialog(State s, El content, float width, boolean busy) {
    String action = "Export";
    if (!checked.isEmpty()) {
      action += " " + checked.size() + (checked.size() == 1 ? " file" : " files");
    }
    El export = button(
            PRIMARY,
            Symbol.ARROW_EXPORT_LTR,
            action,
            missing() == null && !busy ? () -> export(s) : null)
        .key("export");
    El close = busy
        ? button(SECONDARY, "Cancel", this::cancel).key("export-cancel")
        : button(SECONDARY, "Close", () -> close(s)).key("export-close");
    El warning = line()
        .gap(6)
        .child(icon(Symbol.INFO, Icon.Variant.MUTED, 16))
        .child(label(Label.Variant.SMALL, "Files with matching names will be replaced."));
    var dialog = Dialog.options()
        .leading(icon(Symbol.ARROW_EXPORT_LTR, Icon.Variant.ACCENT, 22))
        .defaultButton(export);
    if (width >= 560) {
      dialog.start(warning);
    } else {
      content.child(warning);
    }
    var profile = s.profile(id);
    if (profile != null && width >= 560) {
      var trail = line()
          .gap(6)
          .w(Math.min(410, width - 190))
          .justify(Style.Content.END)
          .child(icon(Logos.plain(profile.provider()), Icon.Variant.MUTED, 18))
          .child(muted(State.name(profile)).ellipsis().minSize(0, 0))
          .child(icon(Symbol.CHEVRON_RIGHT, Icon.Variant.MUTED, 16));
      if (!container.equals(container.database())) {
        trail
            .child(muted(container.database().name()).ellipsis().minSize(0, 0))
            .child(icon(Symbol.CHEVRON_RIGHT, Icon.Variant.MUTED, 16));
      }
      dialog.trailing(trail.child(shortLabel(container.name())));
    }
    return Dialog.dialog("Export data", content, List.of(close, export), () -> close(s), dialog)
        .key("export-dialog");
  }

  private El toolbar(float width, boolean busy) {
    var format = line()
        .gap(12)
        .child(width >= 400 ? label(Label.Variant.STRONG, "Format") : null)
        .child(Segmented.segmented(
                List.of(Kind.values()),
                kind,
                k -> k.label,
                busy ? null : this::kind,
                Segmented.Size.LARGE)
            .key("format")
            .label("Format"));
    var settings = line().gap(12);
    if (kind.delimited()) {
      if (width >= 380) {
        settings.child(muted("Delimiter"));
      }
      settings
          .child(kind == Kind.CSV ? options.delimiterField(this, busy).w(106) : label("Tab"))
          .child(checkbox(
                  options.header,
                  "Include header",
                  busy ? null : () -> options.header = !options.header)
              .key("header"))
          .child(Button.icon(
                  GHOST,
                  Symbol.SETTINGS,
                  "Advanced options",
                  busy ? null : () -> advancedOpen = !advancedOpen,
                  Button.options().tone(advancedOpen ? Button.Tone.ACCENT : Button.Tone.NEUTRAL))
              .key("export-advanced"));
    } else {
      settings
          .child(muted(LINE_ENDS))
          .child(options.lineEndField(this, busy).control().w(180));
    }
    return width < 775
        ? col().gap(10).children(format, settings)
        : line().children(format, el().grow(1), settings);
  }

  private El advanced(boolean busy) {
    boolean valid = formatValid();
    if (!advancedOpen && valid) {
      return null;
    }
    var group = Group.box(Form.form(Form.Labels.BESIDE, options.advancedFields(this, busy)));
    return valid
        ? group
        : col()
            .gap(8)
            .children(
                group, Callout.callout(Callout.Kind.WARNING, "Invalid NULL marker", INVALID_NULL));
  }

  private void filterTables(String value) {
    filter = value;
  }

  private El sources(State s, float width, float height) {
    var heading = line()
        .gap(4)
        .child(label(Label.Variant.STRONG, width < 275 ? "Sources" : "Tables & views")
            .ellipsis()
            .minSize(0, 0))
        .child(Badge.badge(checked.size() + " of " + tables.size()))
        .child(el().grow(1))
        .child(button(GHOST, "All", running() ? null : () -> all(s, true)).key("tables-all"))
        .child(button(GHOST, "None", running() ? null : () -> all(s, false)).key("tables-none"));
    var search = TextField.searchField(filter, "Filter tables and views", this::filterTables)
        .key("export-search")
        .wFull();
    var query = filter.strip().toLowerCase(Locale.ROOT);
    var visible = query.isEmpty()
        ? tables
        : tables.stream()
            .filter(table -> table.name().toLowerCase(Locale.ROOT).contains(query))
            .toList();
    El list;
    if (visible.isEmpty()) {
      list =
          col().padding(12).child(muted(tables.isEmpty() ? "No tables or views." : "No matches."));
    } else {
      float step = 39;
      list = col()
          .key("tables")
          .scrollbars(Theme.CURRENT.get().scrollbars())
          .rows(visible.size(), step, i -> tableRow(s, visible.get(i)))
          .minSize(0, 0)
          .grow(1);
      int index = active == null ? -1 : visible.indexOf(active);
      // Reveal the active table on a resize, or the first match if filtering hid it.
      list.reveal(List.of(query, index, height), 0, Math.max(0, index) * step, 0, step);
    }
    return col()
        .w(width)
        .h(height)
        .shrink(0)
        .gap(10)
        .children(heading, search, Card.flush(list).grow(1).minSize(0, 0));
  }

  private El tableRow(State s, Table table) {
    var t = Theme.CURRENT.get();
    boolean on = checked.contains(table);
    boolean current = table.equals(active);
    String name = table.name();
    var toggle = checkbox(on, running() ? null : () -> toggle(s, table)).label(name);
    var row = line()
        .padding(0, 8)
        .radius(6)
        .grow(1)
        .child(toggle)
        .child(Tooltip.whenShortened(label(name).ellipsis().minSize(0, 0), name))
        .child(table.kind().isView() ? Badge.badge("View") : null)
        .child(el().grow(1));
    if (on) {
      row.child(Button.icon(
          GHOST,
          Symbol.CHEVRON_RIGHT,
          "Preview " + name,
          running() ? null : () -> show(s, table),
          Button.options()
              .size(Button.Size.SMALL)
              .tone(current ? Button.Tone.ACCENT : Button.Tone.NEUTRAL)));
    }
    if (current) {
      int panel = t.surface().panel();
      row.fill(Colors.mix(panel, t.accent().edge(), Colors.lightness(panel) > 50 ? .13 : .075));
    } else {
      row.whenHovered(e -> e.fill(t.surface().hover()));
    }
    if (!running()) {
      row.cursor(Cursor.POINTER).onPress(on ? () -> show(s, table) : () -> toggle(s, table));
    }
    return col().padding(1, 6).child(row);
  }

  private El sample(State s, String name, float width) {
    var panel = col().gap(10).minSize(0, 0);
    if (name == null) {
      return panel.center().child(muted("Select a table to preview its file."));
    }
    panel.child(line()
        .child(icon(Symbol.DOCUMENT_DATA, Icon.Variant.ACCENT, 18))
        .child(shortLabel(name).key("preview-file").grow(1))
        .child(Segmented.segmented(List.of("Table", "Text"), asText ? 1 : 0, i -> asText = i == 1)
            .key("preview-mode")
            .label("Preview as")));
    if (previewProblem != null) {
      return panel.child(
          Callout.callout(Callout.Kind.WARNING, "Preview unavailable", previewProblem));
    }
    if (preview == null) {
      return panel.child(
          line().role("status").child(Progress.spinner()).child(muted("Loading preview…")));
    }
    if (chosen.isEmpty()) {
      return panel.child(muted("Check a column to export."));
    }
    if (!formatValid()) {
      return panel.child(muted("Correct the format to see a preview."));
    }
    return panel.child(preview.view(s, List.copyOf(chosen), format(), asText, width));
  }

  private El columns(boolean busy) {
    var picks = line()
        .gap(18)
        .h(32)
        .grow(1)
        .minSize(0, 0)
        .scrollBoth()
        .scrollbars(Theme.CURRENT.get().scrollbars())
        .key("columns");
    for (int i = 0; i < columns.size(); i++) {
      int index = i;
      picks.child(checkbox(
              chosen.contains(i),
              columns.get(i).name(),
              busy
                  ? null
                  : () -> {
                    if (!chosen.remove(index)) {
                      chosen.add(index);
                    }
                  })
          .shrink(0));
    }
    return line()
        .child(icon(Symbol.COLUMN_SINGLE, Icon.Variant.MUTED, 16))
        .child(label(Label.Variant.STRONG, "Columns"))
        .child(Badge.badge(chosen.size() + " of " + columns.size()))
        .child(picks);
  }

  private El destination(State s, List<String> names, boolean busy) {
    String path = folder == null ? "Choose a folder" : folder.toString();
    var target = col().gap(2).grow(1).minSize(0, 0).child(shortLabel(path).key("folder"));
    if (names.size() > 1) {
      var files = String.join(", ", names.subList(0, Math.min(3, names.size())));
      var more = names.size() > 3 ? " and " + (names.size() - 3) + " more" : "";
      String details = "Writes " + files + more + ".";
      target.child(Tooltip.whenShortened(label(Label.Variant.SMALL, details).ellipsis(), details));
    }
    return line()
        .gap(10)
        .child(icon(Symbol.FOLDER_OPEN, Icon.Variant.MUTED, 16))
        .child(muted("Destination"))
        .child(target)
        .child(button(SECONDARY, "Choose…", busy ? null : () -> chooseFolder(s))
            .key("choose-folder")
            .label("Choose folder"));
  }

  private void all(State s, boolean on) {
    checked.clear();
    if (on) {
      checked.addAll(tables);
    }
    selectionChanged(s);
  }

  private void toggle(State s, Table table) {
    if (!checked.remove(table)) {
      checked.add(table);
    }
    selectionChanged(s);
  }

  private boolean formatValid() {
    try {
      format();
      return true;
    } catch (IllegalArgumentException _) {
      return false;
    }
  }

  // A new format takes the line ends its files usually have.
  private void kind(Kind k) {
    if (k.delimited() != kind.delimited()) {
      if (kind.delimited()) {
        delimitedLineEnd = options.lineEnd;
      }
      options.lineEnd = k.delimited() ? delimitedLineEnd : LineEnd.LF;
    }
    kind = k;
  }

  // Keep the extension even while a delimited option is invalid.
  private Format formatOr() {
    try {
      return format();
    } catch (IllegalArgumentException _) {
      return kind == Kind.TSV ? Format.Delimited.TSV : Format.Delimited.CSV;
    }
  }

  // How the export ended: cancelled, or with the tables written.
  private El outcome(int files, long written, boolean none) {
    var where = folder == null ? "" : " in " + folder;
    var summary = files + (files == 1 ? " table" : " tables") + ", " + ConsoleTab.rows(written)
        + ", written" + where + ".";
    if (cancelled) {
      return Callout.callout(
          Callout.Kind.WARNING,
          "Export cancelled",
          (files == 0 ? "No table was written." : summary)
              + " The table it was writing left no file.");
    }
    return Callout.callout(
        none ? Callout.Kind.SUCCESS : Callout.Kind.WARNING,
        none ? "Exported" : "Exported with failures",
        summary);
  }

  private El progress() {
    Theme t = Theme.CURRENT.get();
    var box = col().wFull().gap(t.space().s()).key("export-progress");
    int total = plan.size();
    if (running()) {
      var table = at < total ? plan.get(at).name() : "";
      box.child(Progress.labeled(
              "Exporting " + table + " (" + (at + 1) + " of " + total + ")",
              total == 0 ? 0 : (double) outcomes.size() / total,
              ConsoleTab.rows(rows) + " written")
          .wFull());
    }
    long written = 0;
    var failed = new ArrayList<Outcome.Failed>();
    int files = 0;
    for (var outcome : outcomes) {
      switch (outcome) {
        case Outcome.Written w -> {
          written += w.rows();
          files++;
        }
        case Outcome.Failed f -> failed.add(f);
      }
    }
    if (!running()) {
      box.child(outcome(files, written, failed.isEmpty()).key("export-outcome"));
    }
    for (var f : failed) {
      box.child(
          Callout.callout(Callout.Kind.DANGER, f.table().name() + " was not exported", f.why()));
    }
    return box;
  }

  /** The options of delimited text and line ends, which the import's dialog shares in part. */
  static final class Options {

    /** The delimiters of CSV that can be chosen; TSV has the tab. */
    enum Delimiter {
      COMMA(',', "Comma"),
      SEMICOLON(';', "Semicolon"),
      PIPE('|', "Pipe"),
      TAB('\t', "Tab");

      final char character;
      final String label;

      Delimiter(char character, String label) {
        this.character = character;
        this.label = label;
      }

      static Delimiter of(char character) {
        for (var d : values()) {
          if (d.character == character) {
            return d;
          }
        }
        return COMMA;
      }
    }

    Delimiter delimiter = Delimiter.COMMA;
    char quote = '"';
    Format.Quoting quoting = Format.Quoting.AS_NEEDED;
    boolean header = true;
    String nullText = "";
    Encoding encoding = Encoding.UTF_8;
    LineEnd lineEnd = LineEnd.CRLF;

    void apply(Format.Delimited defaults) {
      delimiter = Delimiter.of(defaults.delimiter());
      quote = defaults.quote();
      quoting = defaults.quoting();
      header = defaults.header();
      nullText = defaults.nullText();
      encoding = defaults.encoding();
      lineEnd = defaults.lineEnd();
    }

    Format.Delimited delimited(char delimiter) {
      return new Format.Delimited(delimiter, quote, quoting, header, nullText, encoding, lineEnd);
    }

    String summary() {
      String nullLabel = nullText.isEmpty() ? "NULL empty" : "NULL \"" + nullText + "\"";
      String line = lineEnd == LineEnd.CRLF ? "CRLF" : "LF";
      return encoding.label() + " · " + line + " · " + quote + " · " + nullLabel;
    }

    private El delimiterField(DataExportDialog d, boolean busy) {
      return Select.select(
              List.of(Delimiter.COMMA, Delimiter.SEMICOLON, Delimiter.PIPE),
              delimiter == Delimiter.TAB ? Delimiter.COMMA : delimiter,
              x -> x.label,
              d.delimiterMenu,
              busy ? null : x -> delimiter = x)
          .key("delimiter")
          .label("Delimiter");
    }

    private Form.Entry[] advancedFields(DataExportDialog d, boolean busy) {
      return new Form.Entry[] {
        Form.field(
            "Quote",
            Select.select(
                    List.of('"', '\''),
                    quote,
                    c -> c == '"' ? "Double quote \"" : "Single quote '",
                    d.quoteMenu,
                    busy ? null : c -> quote = c)
                .key("quote")
                .label("Quote")),
        Form.field(
            "Quoting",
            Select.select(
                    List.of(Format.Quoting.values()),
                    quoting,
                    q -> q == Format.Quoting.ALL ? "Every value but NULL" : "Where needed",
                    d.quotingMenu,
                    busy ? null : q -> quoting = q)
                .key("quoting")
                .label("Quoting")),
        Form.field(
                "NULL as",
                TextField.textField(nullText, "Empty", busy ? null : v -> nullText = v)
                    .key("null-text")
                    .label("NULL as")
                    .wFull())
            .help("An unquoted value of this text is NULL; a text equal to it is quoted."),
        Form.field(
            "Encoding",
            Select.select(
                    List.of(Encoding.values()),
                    encoding,
                    Encoding::label,
                    d.encodingMenu,
                    busy ? null : e -> encoding = e)
                .key("encoding")
                .label("Encoding")),
        lineEndField(d, busy)
      };
    }

    private Form.Field lineEndField(DataExportDialog d, boolean busy) {
      return Form.field(
          LINE_ENDS,
          Select.select(
                  List.of(LineEnd.values()),
                  lineEnd,
                  e -> e == LineEnd.CRLF ? "CRLF (Windows)" : "LF (Linux, macOS)",
                  d.lineEndMenu,
                  busy ? null : e -> lineEnd = e)
              .key("line-ends")
              .label(LINE_ENDS));
    }
  }
}
