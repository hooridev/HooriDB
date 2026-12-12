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

import com.rethinkj.ui.El;
import com.rethinkj.ui.FileDialog;
import com.rethinkj.ui.Style;
import com.rethinkj.ui.kit.Callout;
import com.rethinkj.ui.kit.Card;
import com.rethinkj.ui.kit.DataGrid;
import com.rethinkj.ui.kit.Dialog;
import com.rethinkj.ui.kit.Divider;
import com.rethinkj.ui.kit.Form;
import com.rethinkj.ui.kit.Group;
import com.rethinkj.ui.kit.Icon;
import com.rethinkj.ui.kit.Label;
import com.rethinkj.ui.kit.Menu;
import com.rethinkj.ui.kit.Progress;
import com.rethinkj.ui.kit.Radio;
import com.rethinkj.ui.kit.Select;
import com.rethinkj.ui.kit.Symbol;
import com.rethinkj.ui.kit.TextField;
import com.rethinkj.ui.kit.Theme;
import com.rethinkj.ui.kit.Tooltip;
import com.rethinkj.ui.kit.ValueField;
import dev.hoori.db.core.catalog.CatalogException;
import dev.hoori.db.core.catalog.Column;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.connection.ConnectionProfile;
import dev.hoori.db.core.data.Inserts;
import dev.hoori.db.core.file.Encoding;
import dev.hoori.db.core.file.FileProblem;
import dev.hoori.db.core.file.Format;
import dev.hoori.db.core.file.Import;
import dev.hoori.db.core.file.LineEnd;
import dev.hoori.db.core.query.QueryException;
import dev.hoori.db.core.types.TypesDialect;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.stream.IntStream;

/**
 * Import data: the rows of a file of CSV or TSV into a table that exists, with a preview of its
 * first rows as the options read them and each column of the table given a column of the file or
 * left to its default. The rows go in batches on a session of its own, never the tree's, as the
 * options say; a read-only connection refuses the import before anything is sent.
 */
final class ImportDialog {

  /** How many rows of the file the preview shows. */
  static final int PREVIEW_ROWS = 20;

  /** A column of the table that no column of the file goes into. */
  static final int NONE = -1;

  final UUID id;
  final Table table;
  final boolean readOnly;
  final TypesDialect types;
  private Lane lane;
  private char[] password;

  List<Column> columns; // the table's, null while they are read
  String problem;

  Path file;
  final DataExportDialog.Options options = new DataExportDialog.Options();
  private ImportPreview preview; // of the file as the options read it, null while none
  String unreadable; // why the preview could not be read
  private int previews; // each preview's number, so that an earlier one is dropped
  private int previewed; // the number of the preview shown, or of the one that failed
  int[] mapping = new int[0]; // per column of the table, the column of the file, or NONE

  Inserts.Options writing = Inserts.Options.DEFAULT;
  final ValueField.Draft batchDraft = new ValueField.Draft();
  boolean advancedOpen;
  private boolean optionsOpen;
  boolean showFile;

  private Lane.Stoppable running;
  Inserts.Count count = Inserts.Count.NONE;
  Inserts.Report report;
  boolean cancelled;

  final Menu.State delimiterMenu = new Menu.State();
  final Menu.State quoteMenu = new Menu.State();
  final Menu.State encodingMenu = new Menu.State();
  final DataGrid.Selection failedSelection = new DataGrid.Selection(DataGrid.Mode.ROWS);

  private ImportDialog(UUID id, Table table, ConnectionProfile profile) {
    this.id = id;
    this.table = table;
    readOnly = profile != null && profile.readOnly();
    types = profile == null ? null : profile.provider().dialect().types();
    options.lineEnd = LineEnd.CRLF;
  }

  /**
   * The dialog for the table: on a read-only connection one that only says so; else it opens its
   * session and reads the table's columns at once.
   */
  static ImportDialog open(State s, UUID id, Table table) {
    var dialog = new ImportDialog(id, table, s.profile(id));
    dialog.options.apply(s.settings.delimited());
    dialog.writing = dialog.writing.withBatch(s.settings.batchSize());
    if (dialog.readOnly) {
      return dialog;
    }
    var session = s.catalog.session(s, id, table.container().database().name());
    if (session == null) {
      dialog.problem = "The connection is not connected.";
      return dialog;
    }
    dialog.lane = session.lane();
    dialog.password = session.password();
    dialog.lane.ask(
        s.app,
        "read the columns to import into",
        Lane.Priority.VIEW,
        link -> link.columns(table),
        read -> {
          dialog.columns = List.copyOf(read);
          dialog.mapping = new int[read.size()];
          Arrays.fill(dialog.mapping, NONE);
          dialog.map();
        },
        e -> dialog.problem = "The columns could not be read: " + words(s, id, e));
    return dialog;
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

  /** The file's format, as the options say; null where they cannot make one. */
  Format.Delimited format() {
    try {
      return options.delimited(options.delimiter.character);
    } catch (IllegalArgumentException _) {
      return null;
    }
  }

  /** Chooses the file in the system's dialog, and reads its preview. */
  void chooseFile(State s) {
    var dialog = FileDialog.open("Import from file")
        .filter("Delimited text", "csv", "tsv", "txt")
        .filter("All files", "*");
    s.app.fileDialog(
        file == null ? dialog : dialog.in(file.toAbsolutePath().getParent()),
        choice -> {
          if (!choice.cancelled()) {
            file = choice.path();
            var name = file.getFileName().toString().toLowerCase(Locale.ROOT);
            options.delimiter = delimiterOf(name, options.delimiter);
            readPreview(s);
          }
        },
        error -> problem = "The file could not be chosen: " + error);
  }

  // A file named .tsv is read with tabs, and another one that tabs were chosen for, with commas.
  private static DataExportDialog.Options.Delimiter delimiterOf(
      String name, DataExportDialog.Options.Delimiter chosen) {
    if (name.endsWith(".tsv")) {
      return DataExportDialog.Options.Delimiter.TAB;
    }
    return chosen == DataExportDialog.Options.Delimiter.TAB
        ? DataExportDialog.Options.Delimiter.COMMA
        : chosen;
  }

  /**
   * Reads the first rows of the file as the options read them now, off the app's thread; the
   * mapping is kept if the columns stay the same. Import waits for the current preview.
   */
  void readPreview(State s) {
    var format = format();
    int number = ++previews;
    if (file == null || format == null) {
      previewed = number;
      preview = null;
      unreadable = format == null && file != null
          ? "NULL as cannot hold the delimiter, the quote character or a line end."
          : null;
      return;
    }
    var at = file;
    s.app.background(
        "preview a file to import",
        () -> Import.preview(at, format, PREVIEW_ROWS),
        read -> previewRead(number, read),
        e -> previewFailed(number, e));
  }

  // The preview read, unless a later one was asked for meanwhile.
  private void previewRead(int number, Import.Preview read) {
    if (number != previews) {
      return;
    }
    previewed = number;
    // A real header can have the same names as the labels generated for a headerless file.
    boolean remap = preview == null
        || preview.header != options.header
        || !read.names().equals(preview.file.names());
    preview = new ImportPreview(read, options.header);
    unreadable = null;
    if (remap) {
      map();
    }
  }

  // The preview that could not be read, unless a later one was asked for meanwhile.
  private void previewFailed(int number, Throwable e) {
    if (number != previews) {
      return;
    }
    previewed = number;
    preview = null;
    if (e instanceof IOException io) {
      unreadable = FileProblem.of(io);
    } else {
      unreadable = e.getMessage() == null ? e.toString() : e.getMessage();
    }
  }

  /** Whether the preview shown is not yet of the options as they are now. */
  boolean previewing() {
    return previewed != previews;
  }

  // Each column of the table takes the file's column of its name where the file names them, else
  // the one at its position: of its very name first, and of its name in another case only where
  // that is the one such column of the file, and the one column of the table it names.
  void map() {
    if (columns == null) {
      return;
    }
    Arrays.fill(mapping, NONE);
    if (preview == null) {
      return;
    }
    var names = preview.file.names().stream().map(String::strip).toList();
    if (!preview.header) {
      for (int i = 0; i < Math.min(columns.size(), names.size()); i++) {
        mapping[i] = i;
      }
      return;
    }
    var taken = new boolean[names.size()];
    for (int i = 0; i < columns.size(); i++) {
      var f = names.indexOf(columns.get(i).name());
      if (f >= 0) {
        mapping[i] = f;
        taken[f] = true;
      }
    }
    for (int i = 0; i < columns.size(); i++) {
      if (mapping[i] != NONE) {
        continue;
      }
      var name = columns.get(i).name();
      var alike = IntStream.range(0, names.size())
          .filter(f -> !taken[f] && names.get(f).equalsIgnoreCase(name))
          .toArray();
      if (alike.length == 1 && alikeColumns(names.get(alike[0])) == 1) {
        mapping[i] = alike[0];
        taken[alike[0]] = true;
      }
    }
  }

  // How many columns of the table not yet given one have the name, in any case.
  private long alikeColumns(String name) {
    return IntStream.range(0, columns.size())
        .filter(i -> mapping[i] == NONE && columns.get(i).name().equalsIgnoreCase(name))
        .count();
  }

  boolean running() {
    return running != null;
  }

  int mapped() {
    return (int) Arrays.stream(mapping).filter(f -> f != NONE).count();
  }

  /** Why Import cannot start, or null where it can. */
  String missing() {
    if (readOnly || lane == null || columns == null) {
      return "";
    }
    if (file == null) {
      return "Choose the file to import.";
    }
    if (previewing()) {
      return "";
    }
    if (preview == null) {
      return unreadable == null ? "" : unreadable;
    }
    if (mapped() == 0) {
      return "Give a column of the table a column of the file.";
    }
    return null;
  }

  /** Writes the file's rows into the table on the dialog's session. */
  void start(State s) {
    if (missing() != null || running()) {
      return;
    }
    var format = format();
    var targets = IntStream.range(0, mapping.length)
        .filter(i -> mapping[i] != NONE)
        .boxed()
        .toList();
    var from = targets.stream().map(i -> mapping[i]).toList();
    var all = columns;
    var at = file;
    var how = writing;
    var app = s.app;
    var into = table;
    report = null;
    cancelled = false;
    count = Inserts.Count.NONE;
    // What it posts arrives before its outcome, and a new import begins only after that.
    running = lane.askStoppable(
        app,
        "import a file",
        Lane.Priority.VIEW,
        link -> {
          try (var rows = Import.open(at, format, from)) {
            return link.insert(into, all, targets, rows, how, now -> app.post(() -> count = now));
          }
        },
        done -> {
          running = null;
          report = done;
          count = done.count();
          cancelled = done.cancelled();
          imported(s);
        },
        e -> {
          var stopped = running.stopped();
          running = null;
          if (stopped && cancelling(e)) {
            cancelled = true;
          } else {
            problem = "The import stopped: " + words(s, id, e)
                + (count.committed() == 0
                    ? " Nothing was imported."
                    : " Earlier batches committed " + ConsoleTab.rows(count.committed())
                        + ", which stay.");
          }
          imported(s);
        });
  }

  // Whether the failure is how a cancel ended.
  private static boolean cancelling(Exception e) {
    return e instanceof InterruptedException
        || e instanceof QueryException q
            && (q.failure() == QueryException.Failure.CANCELLED
                || q.failure() == QueryException.Failure.ABORTED);
  }

  // The tabs of the table read it anew where rows were committed.
  private void imported(State s) {
    if (count.committed() > 0) {
      s.reloadTable(id, table);
    }
  }

  /** Whether Cancel was pressed, and the import has not yet said what it came to. */
  boolean cancelling() {
    return running != null && running.stopped();
  }

  /**
   * Cancels the import: what its transaction wrote is rolled back, and once that is done it says
   * what it committed, as a commit that the cancel came too late for.
   */
  void cancel() {
    if (running != null) {
      running.stop();
    }
  }

  void close(State s) {
    cancel();
    end(s);
    s.dialogs.importing = null;
  }

  /** Ends its session, as Exit and the end of its connection do. */
  void end(State s) {
    cancel();
    if (lane != null) {
      Teller.close(s, lane, id, password, "the import's session", false);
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

  private static El note(String text) {
    return label(Label.Variant.MUTED, text).fontSize(13);
  }

  private static El shortName(El text, String value) {
    return Tooltip.whenShortened(text.ellipsis().minSize(0, 0), value);
  }

  El view(State s) {
    Theme t = Theme.CURRENT.get();
    float unit = t.size().control();
    var window = s.app.windows().of(s.app);
    float sides = 4 * t.space().xl() + 2 * t.size().stroke();
    float width = window == null ? 856 : Math.min(856, window.width() - sides);
    // Leave room for the title, file, toolbar and actions. Two mapping rows fit at 640 × 400.
    float room = window == null ? 372 : Math.max(137, window.height() - sides - 197);
    var content = col().w(width).gap(15);
    Runnable close = () -> close(s);
    if (readOnly) {
      return readOnlyView(content, close);
    }
    if (problem != null) {
      content.child(
          Callout.callout(Callout.Kind.DANGER, "Cannot import", problem).key("problem"));
    }
    boolean busy = running();
    if (busy || report != null || cancelled) {
      content.child(progress(s, unit));
    }
    content.child(optionsOpen ? settings(s, busy) : source(s, busy));
    content.child(readingStatus());
    if (!optionsOpen && preview != null && columns != null && !previewing()) {
      content.child(Divider.divider()).child(preview.view(this, width, room));
    }
    return dialog(s, content, width, busy, close);
  }

  private El readingStatus() {
    if (unreadable != null) {
      return Callout.callout(Callout.Kind.DANGER, "Cannot read the file", unreadable)
          .key("unreadable");
    }
    if (previewing() || (columns == null && problem == null)) {
      return line()
          .role("status")
          .children(
              Progress.spinner(),
              note(previewing() ? "Reading the file…" : "Reading the table columns…"));
    }
    if (!optionsOpen && preview != null && mapping.length > 0 && mapped() == 0) {
      return note("Choose a file column for at least one table column.");
    }
    return null;
  }

  private El dialog(State s, El content, float width, boolean busy, Runnable close) {
    El start = button(
            PRIMARY,
            Symbol.ARROW_IMPORT,
            "Import",
            missing() == null && !busy ? () -> start(s) : null)
        .key("import");
    var dialog = Dialog.options()
        .leading(icon(Symbol.ARROW_IMPORT, Icon.Variant.ACCENT, 22))
        .trailing(destination(s, width));
    if (optionsOpen && preview != null) {
      dialog.start(line()
          .children(
              icon(Symbol.COLUMN_SINGLE, Icon.Variant.MUTED, 16),
              note(mapped() + " of " + mapping.length + " mapped")));
    } else {
      dialog.start(summary(width));
    }
    // Editing options or navigating the preview must not start a write with Enter.
    return Dialog.dialog(
            "Import data",
            content,
            List.of(endButton(busy, close), start),
            busy ? this::cancel : close,
            dialog)
        .label("Import into " + table.name())
        .key("import-dialog");
  }

  private El destination(State s, float width) {
    var profile = s.profile(id);
    var trail = line().gap(6).w(width - 170).justify(Style.Content.END);
    if (profile != null) {
      var name = State.name(profile);
      trail
          .child(icon(Logos.plain(profile.provider()), Icon.Variant.MUTED, 18))
          .child(shortName(note(name), name))
          .child(chevron());
    }
    var container = table.container();
    if (!container.equals(container.database())) {
      String db = container.database().name();
      trail.child(shortName(note(db), db)).child(chevron());
    }
    return trail
        .child(shortName(note(container.name()), container.name()))
        .child(chevron())
        .child(shortName(label(Label.Variant.STRONG, table.name()), table.name()));
  }

  private static El chevron() {
    return icon(Symbol.CHEVRON_RIGHT, Icon.Variant.MUTED, 16);
  }

  private El summary(float width) {
    String before = writing.empty() ? "Empty table first" : "Keep existing rows";
    String commit =
        writing.commit() == Inserts.Commit.ONCE ? "One transaction" : "Commit each batch";
    String errors =
        writing.onError() == Inserts.OnError.STOP ? "Stop on error" : "Skip failed rows";
    String detail = String.join("  ·  ", before, commit, errors);
    return line()
        .w(width - 210)
        .child(
            icon(Symbol.DATABASE, writing.empty() ? Icon.Variant.WARNING : Icon.Variant.MUTED, 16))
        .child(shortName(note(detail), detail));
  }

  private El source(State s, boolean busy) {
    var t = Theme.CURRENT.get();
    var info = col().gap(3).grow(1).minSize(0, 0);
    if (file == null) {
      info.children(
          label(Label.Variant.STRONG, "Choose a file to import"),
          note("CSV, TSV or delimited text"));
    } else {
      var name = label(Label.Variant.STRONG, file.getFileName().toString())
          .key("file")
          .ellipsis()
          .minSize(0, 0);
      var kind = options.delimiter == DataExportDialog.Options.Delimiter.TAB ? "TSV" : "CSV";
      String detail = String.join(
          "  ·  ",
          kind,
          options.delimiter.label,
          options.encoding.label(),
          options.header ? "Header row" : "No header");
      info.children(Tooltip.tooltip(name, file.toString()), shortName(note(detail), detail));
    }
    return line()
        .gap(12)
        .child(el().size(38, 38)
            .center()
            .radius(10)
            .fill(t.surface().band())
            .child(icon(Symbol.DOCUMENT_TABLE, Icon.Variant.ACCENT, 22)))
        .child(info)
        .child(button(
                SECONDARY,
                Symbol.FOLDER_OPEN,
                file == null ? "Choose file…" : "Change file…",
                busy ? null : () -> chooseFile(s))
            .key("choose-file"))
        .child(button(SECONDARY, Symbol.SETTINGS, "Options", busy ? null : () -> optionsOpen = true)
            .key("import-options"));
  }

  private El settings(State s, boolean busy) {
    var header = line().child(label(Label.Variant.STRONG, "Import options"));
    if (file != null) {
      var name = file.getFileName().toString();
      header.child(shortName(note(name), name));
    }
    header
        .child(el().grow(1))
        .child(button(
                GHOST,
                Symbol.ARROW_LEFT,
                file == null ? "Back" : "Back to preview",
                () -> optionsOpen = false)
            .key("import-back"));
    var headerRow = checkbox(
            options.header,
            "First row names the columns",
            busy
                ? null
                : () -> {
                  options.header = !options.header;
                  readPreview(s);
                })
        .key("header");
    return col()
        .gap(16)
        .children(
            header,
            Divider.divider(),
            Form.form(Form.Labels.ABOVE, Form.row(readingFields(s, busy))),
            headerRow,
            Divider.divider(),
            Form.form(Form.Labels.ABOVE, Form.row(writingFields(busy))),
            advancedWriting(busy));
  }

  private Form.Field[] readingFields(State s, boolean busy) {
    Runnable again = () -> readPreview(s);
    return new Form.Field[] {
      Form.field(
              "Delimiter",
              Select.select(
                      List.of(DataExportDialog.Options.Delimiter.values()),
                      options.delimiter,
                      d -> d.label,
                      delimiterMenu,
                      busy
                          ? null
                          : d -> {
                            options.delimiter = d;
                            again.run();
                          })
                  .key("delimiter")
                  .label("Delimiter")
                  .w(144))
          .grow(),
      Form.field(
              "Quote",
              Select.select(
                      List.of('"', '\''),
                      options.quote,
                      c -> c == '"' ? "Double quote \"" : "Single quote '",
                      quoteMenu,
                      busy
                          ? null
                          : c -> {
                            options.quote = c;
                            again.run();
                          })
                  .key("quote")
                  .label("Quote")
                  .w(165))
          .grow(),
      Form.field(
              "Encoding",
              Select.select(
                      List.of(Encoding.values()),
                      options.encoding,
                      Encoding::label,
                      encodingMenu,
                      busy
                          ? null
                          : e -> {
                            options.encoding = e;
                            again.run();
                          })
                  .key("encoding")
                  .label("Encoding")
                  .w(148))
          .grow(),
      Form.field(
              "NULL as",
              TextField.textField(
                      options.nullText,
                      "Empty",
                      busy
                          ? null
                          : v -> {
                            options.nullText = v;
                            again.run();
                          })
                  .key("null-text")
                  .label("NULL as")
                  .w(172))
          .grow()
          .help("Only an unquoted match means NULL.")
    };
  }

  // Why nothing can be imported on a read-only connection.
  private El readOnlyView(El content, Runnable close) {
    content.child(Callout.callout(
            Callout.Kind.WARNING,
            "The connection is read-only",
            "Nothing can be imported into " + table.name() + " on it. Edit the connection to"
                + " make it writable.")
        .key("read-only"));
    El ok = button(PRIMARY, "Close", close).key("import-close");
    return Dialog.dialog("Import into " + table.name(), content, List.of(ok), ok, close)
        .key("import-dialog");
  }

  // Cancel while the import runs, else Close.
  private El endButton(boolean busy, Runnable close) {
    if (!busy) {
      return button(SECONDARY, "Close", close).key("import-close");
    }
    return button(SECONDARY, "Cancel", cancelling() ? null : this::cancel).key("import-cancel");
  }

  private Form.Field[] writingFields(boolean busy) {
    return new Form.Field[] {
      Form.field(
              "Before",
              Radio.radioGroup(
                      List.of(false, true),
                      writing.empty(),
                      empty -> empty ? "Empty the table first" : "Keep its rows",
                      busy ? null : empty -> writing = writing.withEmpty(empty))
                  .key("before"))
          .grow(),
      Form.field(
              "Transaction",
              Radio.radioGroup(
                      List.of(Inserts.Commit.values()),
                      writing.commit(),
                      c -> c == Inserts.Commit.ONCE ? "All rows or none" : "Commit each batch",
                      busy ? null : c -> writing = writing.withCommit(c))
                  .key("transaction"))
          .grow(),
      Form.field(
              "On error",
              Radio.radioGroup(
                      List.of(Inserts.OnError.values()),
                      writing.onError(),
                      e -> e == Inserts.OnError.STOP ? "Stop at the row" : "Skip the row and go on",
                      busy ? null : e -> writing = writing.withOnError(e))
                  .key("on-error"))
          .grow()
    };
  }

  private El advancedWriting(boolean busy) {
    String summary = String.format(Locale.US, "%,d rows per INSERT", writing.batch());
    El field = Form.form(
        Form.Labels.BESIDE,
        Form.field(
                "Batch",
                ValueField.valueField(
                        com.rethinkj.ui.kit.Format.INTEGER,
                        writing.batch(),
                        batchDraft,
                        busy
                            ? null
                            : (Integer n) -> {
                              if (n != null && n >= 1 && n <= 100_000) {
                                writing = writing.withBatch(n);
                              }
                            })
                    .key("batch")
                    .label("Batch"))
            .help("Rows of each INSERT, from 1 to 100,000."));
    return Group.group(Group.expander(
            "Advanced options",
            summary,
            advancedOpen,
            () -> advancedOpen = !advancedOpen,
            Group.box(field))
        .key("import-advanced"));
  }

  private El progress(State s, float unit) {
    Theme t = Theme.CURRENT.get();
    var box = col().gap(t.space().s()).key("import-progress");
    if (running()) {
      var counted = ConsoleTab.rows(count.read()) + " read, " + ConsoleTab.rows(count.written())
          + " written, " + ConsoleTab.rows(count.committed()) + " committed";
      box.child(row()
          .gap(t.space().s())
          .role("status")
          .label(cancelling() ? "Cancelling the import" : "Importing")
          .child(Progress.spinner())
          .child(label(cancelling() ? "Cancelling… " + counted : counted)));
      return box;
    }
    box.child(outcome(s).key("import-outcome"));
    var failed = report == null ? List.<Inserts.Failed>of() : report.failed();
    // A run that stopped at its one failure says it in its outcome alone.
    var stoppedAtIt = report != null && report.stopped() && failed.size() == 1;
    if (!failed.isEmpty() && !stoppedAtIt) {
      box.child(label(
          count.failed() > failed.size()
              ? "The first " + failed.size() + " of " + count.failed() + " rows that failed"
              : "The rows that failed"));
      box.child(failedView(s, unit, failed));
    }
    return box;
  }

  // How the import ended: cancelled, stopped at a row, or done.
  private El outcome(State s) {
    var c = count;
    if (cancelled || report == null) {
      return Callout.callout(Callout.Kind.WARNING, "Import cancelled", committed(c));
    }
    if (report.stopped()) {
      var stop = report.stoppedAt();
      return Callout.callout(
          Callout.Kind.DANGER,
          "Stopped at line " + stop.line(),
          words(s, id, stop.message()) + "\n" + committed(c));
    }
    return Callout.callout(
        c.failed() == 0 ? Callout.Kind.SUCCESS : Callout.Kind.WARNING,
        "Imported",
        ConsoleTab.rows(c.committed()) + " written into " + table.name()
            + (c.failed() == 0 ? "." : ", " + ConsoleTab.rows(c.failed()) + " skipped."));
  }

  // What earlier batches committed, where the import ended before its end.
  private static String committed(Inserts.Count c) {
    return c.committed() == 0
        ? "Nothing was imported."
        : "Earlier batches committed " + ConsoleTab.rows(c.committed()) + ".";
  }

  // The rows that failed, by their line and why.
  private El failedView(State s, float unit, List<Inserts.Failed> failed) {
    var gridColumns = List.of(
        new DataGrid.Column(
                "Line",
                3 * unit,
                DataGrid.DataType.INTEGER,
                r -> Long.toString(failed.get(r).line()))
            .sortable(false),
        new DataGrid.Column(
                "Why",
                26 * unit,
                DataGrid.DataType.TEXT,
                r -> words(s, id, failed.get(r).message()))
            .sortable(false));
    return Card.flush(DataGrid.dataGrid(
                gridColumns, failed.size(), DataGrid.options().select(failedSelection))
            .key("failed")
            .label("Rows that failed")
            .grow(1))
        .wFull()
        .h(5 * unit);
  }
}
