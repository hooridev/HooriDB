package dev.hoori.db.app;

import static com.rethinkj.ui.El.col;
import static com.rethinkj.ui.El.el;
import static com.rethinkj.ui.El.row;
import static com.rethinkj.ui.kit.Button.Variant.PRIMARY;
import static com.rethinkj.ui.kit.Button.Variant.SECONDARY;
import static com.rethinkj.ui.kit.Button.button;
import static com.rethinkj.ui.kit.Icon.icon;
import static com.rethinkj.ui.kit.Label.label;

import com.rethinkj.ui.App;
import com.rethinkj.ui.Colors;
import com.rethinkj.ui.Cursor;
import com.rethinkj.ui.El;
import com.rethinkj.ui.FileDialog;
import com.rethinkj.ui.Style;
import com.rethinkj.ui.Work;
import com.rethinkj.ui.kit.Badge;
import com.rethinkj.ui.kit.Button;
import com.rethinkj.ui.kit.Callout;
import com.rethinkj.ui.kit.Checkbox;
import com.rethinkj.ui.kit.Dialog;
import com.rethinkj.ui.kit.Divider;
import com.rethinkj.ui.kit.Format;
import com.rethinkj.ui.kit.Icon;
import com.rethinkj.ui.kit.Label;
import com.rethinkj.ui.kit.NumberField;
import com.rethinkj.ui.kit.Progress;
import com.rethinkj.ui.kit.Symbol;
import com.rethinkj.ui.kit.Theme;
import com.rethinkj.ui.kit.Toasts;
import com.rethinkj.ui.kit.Tooltip;
import dev.hoori.db.core.catalog.Container;
import dev.hoori.db.core.catalog.Schema;
import dev.hoori.db.core.connect.ConnectionException;
import dev.hoori.db.core.connection.Capability;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.connection.ServerVersion;
import dev.hoori.db.core.definition.Item;
import dev.hoori.db.core.definition.Listed;
import dev.hoori.db.core.dump.Dump;
import dev.hoori.db.core.query.QueryException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

/**
 * Export to SQL: the objects of a database or schema, as a list to check, with what of them goes
 * (structure and data, structure or data), how, and the file it goes to. It reads and exports on a
 * session of its own, which it opens as it opens and closes as it closes, so that neither the tree
 * nor a tab waits for it; an export shows how far it is and can be cancelled, and a cancelled or
 * failed one leaves the chosen file as it was, as core writes it. A session that a cancel may have
 * given up, or that is gone, gives way to a new one for what is asked next.
 */
final class ExportDialog {

  /** The most rows an {@code INSERT} may hold here. */
  static final int MOST_ROWS_PER_INSERT = 100_000;

  // How often an export's progress reaches the view.
  private static final long TOLD_EVERY = 100_000_000; // nanoseconds

  private static final String EXPORT_LABEL = "Export";

  // Where an export is: Cancel wins until the file is whole, and once that replaces the chosen
  // one, nothing stops it.
  private enum Stage {
    RUNNING,
    CANCELLED,
    REPLACING
  }

  final UUID id;
  final Container on;
  final Provider provider;
  private Lane lane;
  private boolean stale; // whether a cancel may have given up the lane's connection
  private char[] password; // a copy, for keeping it out of what is shown; wiped with its lane

  Lane.Asked listing; // the objects being read, or null
  List<Listed> objects; // as read, or null before
  String unread; // why they could not be read, or null
  private final ExportObjects picker = new ExportObjects();
  Dump.Content content = Dump.Content.STRUCTURE_AND_DATA;
  boolean drop;
  boolean create;
  boolean keysAfterData = true;
  boolean transaction;
  boolean noForeignKeyChecks;
  int rowsPerInsert = Dump.ROWS_PER_INSERT;
  private boolean optionsOpen;
  Path file; // the file chosen, or null
  Replacing replacing; // the file chosen whose replacement the system's dialog did not ask, or null
  private Work looking; // the look for it, or null

  Lane.Asked exporting; // the export under way, or null
  Item at; // what it writes now
  long atRows; // and how many of its rows so far
  long rowsBefore; // the rows of the tables before it
  int objectsBefore; // and how many objects
  private AtomicReference<Stage> stage = new AtomicReference<>(Stage.CANCELLED); // the last one's
  Exported exported; // what the last export wrote, or null
  String failed; // why it failed, or null
  boolean cancelled; // the last export was cancelled

  /**
   * A file whose name the system's dialog gave without an extension, which {@code .sql} was added
   * to: the dialog asked about replacing the file of the name given, not this one.
   *
   * @param found whether it exists, which is asked before it is replaced; false while it is looked
   *     for
   */
  record Replacing(Path file, boolean found) {}

  /** What an export wrote, and of what it wrote, which the options may since have changed. */
  record Exported(Dump.Written written, Dump.Content content) {}

  private ExportDialog(UUID id, Container on, Provider provider, Lane lane, char[] password) {
    this.id = id;
    this.on = on;
    this.provider = provider;
    this.lane = lane;
    this.password = password;
  }

  /**
   * The dialog of the connection's database or schema, with a session of its own on its database,
   * reading its objects; null while the connection is not connected.
   */
  static ExportDialog open(State s, UUID id, Container on) {
    var profile = s.profile(id);
    var session = s.catalog.browsingSession(s, id, on.database().name());
    if (profile == null || session == null) {
      return null;
    }
    var dialog = new ExportDialog(id, on, profile.provider(), session.lane(), session.password());
    var defaults = s.settings.sqlExport();
    dialog.drop = defaults.drop();
    dialog.create = defaults.create();
    dialog.rowsPerInsert = defaults.rowsPerInsert();
    dialog.transaction = defaults.transaction();
    dialog.noForeignKeyChecks = defaults.noForeignKeyChecks();
    dialog.keysAfterData = defaults.keysAfterData();
    dialog.list(s);
    return dialog;
  }

  /** Reads the objects, anew where they were read. */
  void list(State s) {
    if (listing != null) {
      return;
    }
    unread = null;
    if (!renewed(s)) {
      unread = NOT_CONNECTED;
      return;
    }
    listing = lane.ask(
        s.app,
        "read the objects to export",
        Lane.Priority.VIEW,
        link -> link.exporter().list(on),
        got -> {
          listing = null;
          objects = got;
        },
        e -> {
          listing = null;
          unread = words(e);
        });
  }

  private static final String NOT_CONNECTED = "The connection is no longer connected.";

  /**
   * Whether the lane can take a call: where a cancel may have given up its connection, or it is
   * gone, it is closed and a new session opened in its place; false where the connection is no
   * longer connected, and none can be.
   */
  private boolean renewed(State s) {
    if (!stale && !lane.broken()) {
      return true;
    }
    var session = s.catalog.browsingSession(s, id, on.database().name());
    if (session == null) {
      return false;
    }
    closeLane(s);
    lane = session.lane();
    password = session.password();
    stale = false;
    return true;
  }

  // Closes the lane without waiting for it, which Exit waits for, and wipes its password.
  private void closeLane(State s) {
    s.close(lane, id, password, "the export's session");
    Arrays.fill(password, '\0');
  }

  /** The name of what it exports, as the title says it. */
  String name() {
    return on instanceof Schema schema
        ? schema.database().name() + "." + schema.name()
        : on.database().name();
  }

  private boolean schemas() {
    return provider.supports(Capability.SCHEMAS, ServerVersion.UNKNOWN);
  }

  /** The objects checked, in the order listed. */
  List<Item> checked() {
    if (objects == null) {
      return List.of();
    }
    return objects.stream().filter(picker::checked).map(Listed::item).toList();
  }

  /** Opens the system's dialog to choose the file. */
  void choose(State s) {
    var suggested = (on instanceof Schema schema
            ? schema.database().name() + "-" + schema.name()
            : on.database().name())
        + ".sql";
    var dialog = FileDialog.save("Export to SQL").fileName(suggested).filter("SQL", "sql");
    if (file != null && file.getParent() != null) {
      dialog = dialog.in(file.getParent());
    }
    s.app.fileDialog(
        dialog,
        choice -> {
          if (!choice.cancelled()) {
            chosen(s, choice.path());
          }
        },
        error -> s.tell(
            Callout.Kind.DANGER, "File dialog did not open", Toasts.options().text(error)));
  }

  // The file chosen, with .sql where its name has none: where that file exists, which the
  // system's dialog did not ask about, Export waits until it is let replace it.
  private void chosen(State s, Path path) {
    exported = null;
    if (looking != null) {
      looking.cancel();
      looking = null;
    }
    var name = path.getFileName().toString();
    if (name.contains(".")) {
      file = path;
      replacing = null;
      return;
    }
    var named = path.resolveSibling(name + ".sql");
    file = named;
    replacing = new Replacing(named, false);
    looking = s.app.background(
        "look for the file to export to",
        () -> Files.exists(named),
        exists -> {
          looking = null;
          replacing = exists ? new Replacing(named, true) : null;
        },
        _ -> {
          looking = null;
          replacing = new Replacing(named, true); // asked, as it may exist
        });
  }

  /** Lets the export replace the file chosen, which the system's dialog did not ask about. */
  void replace() {
    if (replacing != null && replacing.found()) {
      replacing = null;
    }
  }

  /** Whether Export can go: something is checked, a file is chosen, and nothing runs. */
  boolean ready() {
    return objects != null
        && !checked().isEmpty()
        && !noData()
        && triggered().isEmpty()
        && file != null
        && replacing == null
        && exporting == null;
  }

  // Of data alone, the tables checked that have triggers, which the server cannot keep from firing
  // for their rows, and the export refuses: none where it can.
  private List<String> triggered() {
    if (content.includesStructure() || provider.dialect().dump().quietsTriggers()) {
      return List.of();
    }
    var withTriggers = objects.stream()
        .map(Listed::item)
        .filter(i -> i.kind() == Item.Kind.TRIGGER)
        .map(i -> Item.of(i.container(), Item.Kind.TABLE, i.table()))
        .collect(Collectors.toSet());
    return checked().stream()
        .filter(withTriggers::contains)
        .map(Item::name)
        .distinct()
        .toList();
  }

  // Of data alone, only tables, sequences and materialized views that hold rows have any, and
  // none is checked.
  private boolean noData() {
    return !content.includesStructure()
        && (objects == null || objects.stream().filter(picker::checked).noneMatch(Listed::data));
  }

  /** Writes what is checked to the file chosen. */
  void export(State s) {
    if (!ready()) {
      return;
    }
    var choice = new Dump.Choice(
        on.database(),
        checked(),
        content,
        new Dump.Options(
            drop, create, rowsPerInsert, transaction, noForeignKeyChecks, keysAfterData));
    var target = file;
    exported = null;
    failed = null;
    cancelled = false;
    if (!renewed(s)) {
      failed = NOT_CONNECTED;
      return;
    }
    at = null;
    atRows = 0;
    rowsBefore = 0;
    objectsBefore = 0;
    var app = s.app;
    var progress = new Told(app, new AtomicReference<>(Stage.RUNNING));
    stage = progress.where;
    exporting = lane.ask(
        app,
        "export to SQL",
        Lane.Priority.VIEW,
        link -> link.exporter().write(choice, target, progress),
        done -> {
          exporting = null;
          exported = new Exported(done, choice.content());
          s.tell(
              Callout.Kind.SUCCESS,
              "Export finished",
              Toasts.options()
                  .text("Exported " + objects(done.objects()) + " to " + target.getFileName()));
        },
        e -> {
          exporting = null;
          failed = words(e);
        });
  }

  /**
   * An export's progress, told one call at a time from the lane's thread: an object's last count
   * goes before the next object, the counts between at most every {@link #TOLD_EVERY}.
   */
  private final class Told implements Dump.Progress {
    private final App<?> app;
    private final AtomicReference<Stage> where;
    private Item last;
    private long lastRows;
    private long toldAt;

    Told(App<?> app, AtomicReference<Stage> stage) {
      this.app = app;
      this.where = stage;
    }

    @Override
    public void at(Item item, long rows) {
      var now = System.nanoTime();
      if (!item.equals(last)) {
        var was = last;
        var wasRows = lastRows;
        toldAt = now;
        app.post(() -> {
          if (was != null) {
            step(where, was, wasRows);
          }
          step(where, item, rows);
        });
      } else if (now - toldAt >= TOLD_EVERY) {
        toldAt = now;
        app.post(() -> step(where, item, rows));
      }
      last = item;
      lastRows = rows;
    }

    @Override
    public boolean replacing() {
      return where.compareAndSet(Stage.RUNNING, Stage.REPLACING);
    }
  }

  // The export writes this object now, with so many of its rows; what an export told that was
  // cancelled, or ended, is not this one's.
  private void step(AtomicReference<Stage> of, Item item, long rows) {
    if (of != stage || exporting == null) {
      return;
    }
    if (!item.equals(at)) {
      if (at != null) {
        objectsBefore++;
        rowsBefore += atRows;
      }
      at = item;
    }
    atRows = rows;
  }

  /**
   * Cancels the export under way: the chosen file stays as it was. Once the file is whole and
   * replaces it, the export ends as it would have.
   */
  void cancel(State s) {
    if (exporting != null && stage.compareAndSet(Stage.RUNNING, Stage.CANCELLED)) {
      exporting.cancel();
      exporting = null;
      cancelled = true;
      stale = true;
      s.tell(Callout.Kind.WARNING, "Export cancelled: " + file.getFileName() + " was not written");
    }
  }

  /** Closes it: what runs is given up and its session closed, which Exit waits for. */
  void close(State s) {
    if (listing != null) {
      listing.cancel();
      listing = null;
    }
    if (exporting != null) {
      stage.compareAndSet(Stage.RUNNING, Stage.CANCELLED);
      exporting.cancel();
      exporting = null;
    }
    if (looking != null) {
      looking.cancel();
      looking = null;
    }
    closeLane(s);
    if (s.dialogs.export == this) {
      s.dialogs.export = null;
    }
  }

  // What failed, without the connection's password.
  private String words(Exception e) {
    var detail = switch (e) {
      case QueryException q -> q.detail().isEmpty() ? q.failure().toString() : q.detail();
      case ConnectionException c -> c.detail();
      default -> State.messageOf(e);
    };
    return Probe.contains(detail, password) ? ConnectionException.WITHHELD : detail;
  }

  private static String objects(int n) {
    return String.format(Locale.ROOT, "%,d", n) + (n == 1 ? " object" : " objects");
  }

  // The view

  static El line() {
    return row().align(Style.Align.CENTER).gap(8);
  }

  static El note(String text) {
    return label(Label.Variant.MUTED, text).fontSize(13);
  }

  static El shortName(El text, String value) {
    return Tooltip.whenShortened(text.ellipsis().minSize(0, 0), value);
  }

  static int tint(Theme t) {
    int panel = t.surface().panel();
    return Colors.mix(panel, t.accent().edge(), Colors.lightness(panel) > 50 ? .15 : .095);
  }

  static String number(long value) {
    return String.format(Locale.ROOT, "%,d", value);
  }

  El view(State s) {
    var t = Theme.CURRENT.get();
    var window = s.app.windows().of(s.app);
    float sides = 4 * t.space().xl() + 2 * t.size().stroke();
    float width = window == null ? 936 : Math.min(936, window.width() - sides);
    float height = window == null ? 600 : window.height() - sides;
    var body = col().w(width).gap(16);
    var dialog = Dialog.options().leading(icon(Symbol.ARROW_EXPORT_LTR, Icon.Variant.ACCENT, 22));
    boolean running = exporting != null;
    Runnable dismiss = running ? () -> cancel(s) : () -> close(s);
    var close = button(SECONDARY, running ? "Cancel" : "Close", dismiss).key("export-close");
    var buttons = buttons(s, body, dialog, close, width, height);
    dialog.trailing(
        source(s, width),
        optionsOpen && !running ? Button.close(dismiss).key("export-close") : null);
    return Dialog.dialog("Export to SQL", body, buttons, dismiss, dialog)
        .label("Export " + name() + " to SQL")
        .key("export-dialog");
  }

  private List<El> buttons(
      State s, El body, Dialog.Options dialog, El close, float width, float height) {
    if (objects == null) {
      body.child(loading(s));
      return List.of(close);
    }
    boolean running = exporting != null;
    var selected = objects.stream().filter(picker::checked).toList();
    var tables =
        selected.stream().filter(l -> l.item().kind() == Item.Kind.TABLE).toList();
    int count = selected.size();
    dialog.start(summary(count, tables, width));
    body.child(steps(running, count));
    if (optionsOpen) {
      optionsView(s, body, width, running);
      body.child(statusView(s, tables, count));
      return exportButtons(s, close, running);
    }
    body.child(picker.view(objects, !(on instanceof Schema) && schemas(), width, height));
    var next = button(
            PRIMARY, Symbol.ARROW_RIGHT, "Next", count == 0 ? null : () -> optionsOpen = true)
        .key("export-next");
    dialog.defaultButton(next);
    return List.of(close, next);
  }

  private List<El> exportButtons(State s, El cancel, boolean running) {
    var export = button(
            PRIMARY,
            EXPORT_LABEL,
            ready() ? () -> export(s) : null,
            Button.options()
                .icon(Symbol.ARROW_EXPORT_LTR)
                .state(running ? Button.State.BUSY : Button.State.READY))
        .key("export-go");
    var back = running
        ? cancel
        : button(SECONDARY, Symbol.ARROW_LEFT, "Back", () -> optionsOpen = false)
            .key("export-back");
    return List.of(back, export);
  }

  private El loading(State s) {
    if (unread != null) {
      return Callout.callout(
          Callout.Kind.DANGER,
          "The objects could not be read",
          unread,
          button(SECONDARY, "Try again", () -> list(s)).key("export-retry"));
    }
    return line()
        .role("status")
        .label("Reading the objects")
        .children(Progress.spinner(), note("Reading what " + name() + " holds…"));
  }

  private El source(State s, float width) {
    var profile = s.profile(id);
    var trail = line().gap(6).w(width - 215).justify(Style.Content.END);
    if (profile != null) {
      var name = State.name(profile);
      trail.children(
          icon(Logos.plain(provider), Icon.Variant.MUTED, 16),
          shortName(note(name), name),
          chevron());
    }
    if (on instanceof Schema schema) {
      var db = schema.database().name();
      trail.children(shortName(note(db), db), chevron());
    }
    return trail.child(shortName(label(Label.Variant.STRONG, on.name()), on.name()));
  }

  private static El chevron() {
    return icon(Symbol.CHEVRON_RIGHT, Icon.Variant.MUTED, 16);
  }

  private El steps(boolean running, int count) {
    var steps = line()
        .gap(14)
        .children(
            step(1, "Choose objects", !optionsOpen, !running).key("export-selection"),
            chevron(),
            step(2, "Options & file", optionsOpen, count > 0 && !running).key("export-options"));
    if (optionsOpen) steps.children(el().grow(1), Badge.badge(number(count) + " selected"));
    return steps;
  }

  private El step(int number, String title, boolean active, boolean enabled) {
    var t = Theme.CURRENT.get();
    var disc = el().size(25, 25)
        .radius(15)
        .center()
        .fill(active ? tint(t) : t.surface().band());
    if (!active && number == 1) disc.child(icon(Symbol.CHECKMARK, Icon.Variant.ACCENT, 18));
    else
      disc.child(label(Label.Variant.STRONG, Integer.toString(number))
          .fontSize(13)
          .color(active ? t.accent().edge() : t.text().muted()));
    var step = line()
        .role("button")
        .label(title)
        .selected(active)
        .disabled(!enabled)
        .children(disc, active ? label(Label.Variant.STRONG, title) : note(title));
    if (enabled && !active) step.cursor(Cursor.POINTER).onPress(() -> optionsOpen = number == 2);
    return step;
  }

  private El summary(int count, List<Listed> tables, float width) {
    String selected = number(count) + " of " + number(objects.size()) + " selected";
    String detail = number(tables.size()) + (tables.size() == 1 ? " table" : " tables");
    if (content.includesData() && !tables.isEmpty()) {
      long rows = 0;
      long bytes = 0;
      boolean known = true;
      for (var table : tables) {
        known &= table.rows().isPresent() && table.bytes().isPresent();
        rows += table.rows().orElse(0);
        bytes += table.bytes().orElse(0);
      }
      detail += (known ? " · ~" : " · At least ~") + ConsoleTab.rows(rows) + " · "
          + Format.BYTES.text(bytes);
    }
    String full = selected + " · " + detail;
    return line()
        .key("export-summary")
        .label(full)
        .w(width - 215)
        .children(
            icon(Symbol.CHECKBOX_CHECKED, Icon.Variant.ACCENT, 16),
            label(Label.Variant.STRONG, selected).shrink(0),
            shortName(note("· " + detail), full));
  }

  private void optionsView(State s, El body, float width, boolean running) {
    var choices =
        col().gap(18).child(heading(Symbol.CODE, "Script contents")).child(contents(running));
    var settings = col()
        .gap(16)
        .children(
            heading(Symbol.SETTINGS, "Script options"),
            scriptOptions(running),
            Divider.divider(),
            label(Label.Variant.STRONG, "Advanced options"),
            advancedOptions(running));
    body.child(Divider.divider());
    if (width < 800) {
      body.children(choices, Divider.divider(), settings);
    } else {
      body.child(row()
          .gap(25)
          .padding(2, 5)
          .children(choices.w(Math.min(390, width * .42f)), Divider.vertical(), settings.grow(1)));
    }
    body.children(Divider.divider(), fileRow(s, running));
  }

  private static El heading(Symbol symbol, String title) {
    return line()
        .children(icon(symbol, Icon.Variant.MUTED, 16), label(Label.Variant.STRONG, title));
  }

  private El contents(boolean running) {
    var group = col()
        .gap(18)
        .key("export-content")
        .role("radiogroup")
        .label(EXPORT_LABEL)
        .disabled(running)
        .children(
            choice(
                Dump.Content.STRUCTURE_AND_DATA,
                Symbol.DATABASE,
                "Structure and data",
                "Create objects and load their rows.",
                running),
            choice(
                Dump.Content.STRUCTURE,
                Symbol.BRACES,
                "Structure only",
                "Create objects without inserting rows.",
                running),
            choice(
                Dump.Content.DATA,
                Symbol.TABLE,
                "Data only",
                "Load data into existing objects.",
                running));
    if (!running)
      group
          .focusable()
          .keepFocus()
          .focusRing(Theme.CURRENT.get().accent().edge())
          .onKey(key -> {
            var values = Dump.Content.values();
            int index = content.ordinal();
            switch (key.name()) {
              case "ArrowUp", "ArrowLeft" ->
                content = values[Math.floorMod(index - 1, values.length)];
              case "ArrowDown", "ArrowRight" -> content = values[(index + 1) % values.length];
              case "Home" -> content = values[0];
              case "End" -> content = values[values.length - 1];
              default -> {
                return false;
              }
            }
            return true;
          });
    return group;
  }

  private El choice(
      Dump.Content value, Symbol symbol, String title, String description, boolean running) {
    var t = Theme.CURRENT.get();
    boolean chosen = value == content;
    var card = line()
        .role("radio")
        .label(title)
        .checked(chosen)
        .disabled(running)
        .gap(12)
        .padding(13)
        .radius(8)
        .fill(chosen ? tint(t) : t.surface().panel())
        .border(1, chosen ? t.accent().edge() : t.border().subtle())
        .children(
            icon(symbol, chosen ? Icon.Variant.ACCENT : Icon.Variant.MUTED, 22),
            col()
                .gap(5)
                .minSize(0, 0)
                .grow(1)
                .children(label(Label.Variant.STRONG, title), note(description).wrapText()),
            chosen ? icon(Symbol.CHECKMARK_CIRCLE, Icon.Variant.ACCENT, 18) : null);
    if (!running)
      card.cursor(Cursor.POINTER)
          .onPress(() -> content = value)
          .whenHovered(e -> e.border(1, t.accent().edge()));
    return card;
  }

  private El advancedOptions(boolean running) {
    boolean data = content.includesData();
    boolean both = data && content.includesStructure();
    var keys = Checkbox.checkbox(
            keysAfterData && both,
            "Indexes and foreign keys after the rows",
            running || !both ? null : () -> keysAfterData = !keysAfterData)
        .key("export-keys-after");
    String title = "Rows per INSERT";
    var rows = NumberField.numberField(
            rowsPerInsert,
            1,
            MOST_ROWS_PER_INSERT,
            10,
            running || !data ? null : v -> rowsPerInsert = v)
        .key("export-rows-per-insert")
        .label(title)
        .w(120);
    return col().gap(16).children(keys, line().children(label(title), el().grow(1), rows));
  }

  // The options, each of them disabled where what goes has no use for it.
  private El scriptOptions(boolean running) {
    boolean structure = content.includesStructure();
    boolean data = content.includesData();
    var options = new ArrayList<El>();
    options.add(Checkbox.checkbox(
            drop && structure,
            "Drop each object first",
            running || !structure ? null : () -> drop = !drop)
        .key("export-drop"));
    options.add(Checkbox.checkbox(
            create,
            schemas() ? "Create the schemas" : "Create the database",
            running ? null : () -> create = !create)
        .key("export-create"));
    options.add(Checkbox.checkbox(
            transaction && data,
            "One transaction around the rows",
            running || !data ? null : () -> transaction = !transaction)
        .key("export-transaction"));
    if (provider.dialect().dump().foreignKeyChecks()) {
      options.add(Checkbox.checkbox(
              noForeignKeyChecks,
              "No foreign key checks (FOREIGN_KEY_CHECKS = 0)",
              running ? null : () -> noForeignKeyChecks = !noForeignKeyChecks)
          .key("export-no-checks"));
    }
    return col().gap(12).children(options.toArray(El[]::new));
  }

  private El fileRow(State s, boolean running) {
    var t = Theme.CURRENT.get();
    String name = file == null ? "Choose a SQL file" : file.getFileName().toString();
    var text = col()
        .gap(3)
        .grow(1)
        .minSize(0, 0)
        .child(shortName(label(Label.Variant.STRONG, name).fontSize(15), name));
    if (file == null) text.child(note("No destination selected"));
    else {
      text.key("export-file").label(file.toString());
      if (file.getParent() != null) {
        String parent = file.getParent().toString();
        text.child(shortName(note(parent), parent));
      }
    }
    return line()
        .gap(12)
        .children(
            el().size(38, 38)
                .center()
                .radius(10)
                .fill(tint(t))
                .child(icon(Symbol.DOCUMENT_DATA, Icon.Variant.ACCENT, 21)),
            text,
            button(
                    SECONDARY,
                    Symbol.FOLDER_OPEN,
                    file == null ? "Choose…" : "Change…",
                    running ? null : () -> choose(s))
                .label("Choose the file")
                .key("export-choose"));
  }

  // How far the export is, or how it ended; and what of the snapshot an engine cannot keep.
  private El statusView(State s, List<Listed> tables, int count) {
    Theme t = Theme.CURRENT.get();
    El status = col().wFull().gap(t.space().s());
    long outside = tables.stream().filter(l -> !l.consistent()).count();
    if (content.includesData() && outside > 0) {
      status.child(outsideView(outside));
    }
    if (count > 0 && noData()) {
      status.child(label(
              Label.Variant.MUTED,
              "Data only writes the rows of tables, the values of sequences and the refresh of"
                  + " materialized views that hold rows, and none of them is checked.")
          .wrapText()
          .key("export-no-data"));
    }
    var triggered = triggered();
    if (!triggered.isEmpty()) {
      status.child(Callout.callout(
              Callout.Kind.WARNING,
              triggered.size() == 1
                  ? "A table has triggers"
                  : triggered.size() + " tables have triggers",
              provider.displayName() + " cannot keep the triggers of "
                  + String.join(", ", triggered)
                  + " from firing for the rows read back, which would change them. Export them"
                  + " with their structure, or uncheck them.")
          .key("export-triggered"));
    }
    if (replacing != null && replacing.found()) {
      status.child(replacingView(s));
    }
    if (exporting != null) {
      status.child(progressView(tables, count));
    } else {
      status.child(endedView());
    }
    return status.children().isEmpty() ? null : status;
  }

  // The file .sql was added to exists, and the system's dialog asked about another.
  private El replacingView(State s) {
    Theme t = Theme.CURRENT.get();
    var name = String.valueOf(replacing.file().getFileName());
    return Callout.callout(
            Callout.Kind.WARNING,
            name + " exists already",
            "The name chosen had no extension, so .sql was added to it. Export replaces " + name
                + ".",
            row()
                .gap(t.space().s())
                .child(button(SECONDARY, "Replace it", this::replace).key("export-replace"))
                .child(button(SECONDARY, "Choose another…", () -> choose(s))
                    .key("export-choose-another")))
        .key("export-replacing");
  }

  // Tables of an engine without transactions, as MyISAM.
  private El outsideView(long outside) {
    var text = "Their engine keeps no transactions, as MyISAM: their rows are read as they are at"
        + " that moment, not as of the export's start";
    return Callout.callout(
            Callout.Kind.WARNING,
            outside == 1
                ? "A table is read outside the snapshot"
                : outside + " tables are read outside the snapshot",
            transaction
                ? text + ", and where the file is read, a failure does not undo their rows."
                : text + ".")
        .key("export-inconsistent");
  }

  private El progressView(List<Listed> tables, int checked) {
    var total = tables.stream().mapToLong(l -> l.rows().orElse(0)).sum();
    long rows = rowsBefore + atRows;
    var counted = content.includesData() && total > 0;
    double fraction =
        counted ? (double) rows / total : (double) objectsBefore / Math.max(1, checked);
    var what = at == null ? "Starting the snapshot" : "Exporting " + at.shown();
    var detail = counted
        ? ConsoleTab.rows(rows) + " of about " + ConsoleTab.rows(total)
        : objects(objectsBefore) + " of " + objects(checked);
    return Progress.labeled(what, Math.min(1, fraction), detail).wFull().key("export-progress");
  }

  // How the last export ended; null before one.
  private El endedView() {
    if (exported != null) {
      var written = exported.written();
      return Callout.callout(
              Callout.Kind.SUCCESS,
              "Exported",
              objects(written.objects())
                  + (exported.content().includesData()
                      ? " and " + ConsoleTab.rows(written.rows())
                      : "")
                  + " to " + written.file() + ", " + Format.BYTES.text(written.bytes()) + ".")
          .key("export-done");
    }
    if (failed != null) {
      return Callout.callout(
              Callout.Kind.DANGER,
              "The export failed",
              failed + "\nThe chosen file was left as it was.")
          .key("export-failed");
    }
    return cancelled
        ? Callout.callout(Callout.Kind.INFO, "Cancelled", "The chosen file was left as it was.")
            .key("export-cancelled")
        : null;
  }
}
