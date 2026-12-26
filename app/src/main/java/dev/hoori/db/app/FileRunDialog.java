package dev.hoori.db.app;

import static com.rethinkj.ui.El.col;
import static com.rethinkj.ui.El.el;
import static com.rethinkj.ui.El.row;
import static com.rethinkj.ui.kit.Button.Variant.PRIMARY;
import static com.rethinkj.ui.kit.Button.Variant.SECONDARY;
import static com.rethinkj.ui.kit.Button.button;
import static com.rethinkj.ui.kit.Checkbox.checkbox;
import static com.rethinkj.ui.kit.Icon.icon;
import static com.rethinkj.ui.kit.Label.label;

import com.rethinkj.ui.El;
import com.rethinkj.ui.FileDialog;
import com.rethinkj.ui.Len;
import com.rethinkj.ui.Style;
import com.rethinkj.ui.kit.Button;
import com.rethinkj.ui.kit.Callout;
import com.rethinkj.ui.kit.ComboBox;
import com.rethinkj.ui.kit.Dialog;
import com.rethinkj.ui.kit.Form;
import com.rethinkj.ui.kit.Format;
import com.rethinkj.ui.kit.Icon;
import com.rethinkj.ui.kit.Label;
import com.rethinkj.ui.kit.Progress;
import com.rethinkj.ui.kit.Prop;
import com.rethinkj.ui.kit.Segmented;
import com.rethinkj.ui.kit.StatusBar;
import com.rethinkj.ui.kit.Symbol;
import com.rethinkj.ui.kit.TabGroups;
import com.rethinkj.ui.kit.Theme;
import com.rethinkj.ui.kit.Tooltip;
import dev.hoori.db.core.connection.Capability;
import dev.hoori.db.core.connection.ConnectionProfile;
import dev.hoori.db.core.connection.ServerVersion;
import dev.hoori.db.core.connection.Workspace;
import dev.hoori.db.core.execution.FileRun;
import dev.hoori.db.core.monitor.Credentials;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Run SQL file: a file chosen in the system's dialog runs against a connection and database, on a
 * session of its own, as {@link FileRun} runs it; on an error it stops or goes on, optionally in
 * one transaction. While it runs, the dialog shows how far it is and cancels it, and can be hidden,
 * which the status line then shows, and a run that ends hidden says so in a desktop notification;
 * at its end, how it went and the failed statements with their lines. Its statements go into the
 * statement log, not the console's history. One file runs at a time.
 *
 * <p>A run in one transaction is guarded as a console's transaction is: an act that would end it,
 * as Exit or its connection's disconnecting, asks first, as cancelling it rolls back what it ran.
 * What its end and its session's closing report as failed goes to the notices.
 */
final class FileRunDialog implements Guard.Guarded {

  static final String TITLE = "Run SQL file";

  // How often a run tells how far it is, at most.
  private static final long TOLD = Duration.ofMillis(100).toNanos();

  /** Where the dialog is. */
  enum Phase {
    CHOOSING,
    RUNNING,
    ENDED
  }

  /** What the user does on an error. */
  enum OnError {
    STOP("Stop"),
    GO_ON("Go on");

    final String label;

    OnError(String label) {
      this.label = label;
    }
  }

  UUID id; // the connection
  String database; // its database the file runs on, empty for the one it connects to
  Path file; // null until one is chosen
  OnError onError = OnError.STOP;
  boolean transaction;
  boolean hidden; // while it runs, or once it ended hidden
  String problem; // why the file could not be chosen or the run not begun, or null
  final ComboBox.State connectionBox = new ComboBox.State();
  final ComboBox.State databaseBox = new ComboBox.State();

  private FileRun run; // while it runs and after
  private AtomicBoolean began; // whether the run began on its session, once it was asked to run
  private boolean cancelling;
  private String endedBy; // what ended the run, where the app did, or null
  private Lane lane; // the run's own session, or null
  private char[] password; // a copy, to mask it in what failed; wiped once that is masked
  FileRun.Progress progress; // the last told, or null before the first
  FileRun.Report report; // once it ended
  String failure; // once it ended without a report, why
  private FileRunFailures inspector;

  private FileRunDialog(UUID id, String database) {
    this.id = id;
    this.database = database;
  }

  /** The dialog for the connection, on the database given, or on its own where that is empty. */
  static FileRunDialog open(State s, UUID id, String database) {
    var profile = s.profile(id);
    return new FileRunDialog(
        id, database.isEmpty() && profile != null ? State.database(profile) : database);
  }

  Phase phase() {
    if (report != null || failure != null) {
      return Phase.ENDED;
    }
    return run != null ? Phase.RUNNING : Phase.CHOOSING;
  }

  /** Whether a file runs, or its session closes. */
  boolean busy() {
    return phase() == Phase.RUNNING;
  }

  /** Whether it shows in the window, as a dialog that the others wait for. */
  boolean shown() {
    return !hidden;
  }

  // Choosing

  /** The databases to choose from: those the tree read, and the one chosen. */
  private List<String> databases(State s) {
    var names = new ArrayList<>(s.catalog.databases(id));
    if (!names.contains(database)) {
      names.addFirst(database);
    }
    return names;
  }

  private void choose(State s) {
    var dialog =
        FileDialog.open("Choose an SQL file").filter("SQL files", "sql").filter("All files", "*");
    if (file != null && file.getParent() != null) {
      dialog = dialog.in(file.getParent());
    }
    s.app.fileDialog(
        dialog,
        choice -> {
          if (!choice.cancelled()) {
            file = choice.path();
            problem = null;
          }
        },
        error -> problem = "The file could not be chosen: " + error);
  }

  private void connection(State s, UUID chosen) {
    if (!chosen.equals(id)) {
      id = chosen;
      database = State.database(s.profile(chosen));
    }
  }

  /** Run: opens the run's session on the database and runs the file there. */
  void start(State s) {
    var profile = s.profile(id);
    if (file == null || profile == null || busy()) {
      return;
    }
    var locked = s.guard.locked(this);
    if (locked != null) {
      problem = locked + ": that comes first.";
      return;
    }
    var session = s.catalog.session(s, id, database);
    if (session == null) {
      problem = State.name(profile) + " is not connected.";
      return;
    }
    problem = null;
    lane = session.lane();
    password = session.password();
    var app = s.app;
    var told = new AtomicLong(System.nanoTime() - TOLD);
    var options = new FileRun.Options(onError == OnError.GO_ON && !transaction, transaction);
    run = FileRun.of(file, profile.provider(), options, at -> {
      long now = System.nanoTime();
      long last = told.get();
      if (now - last >= TOLD && told.compareAndSet(last, now)) {
        app.post(() -> progress = at);
      }
    });
    var running = run;
    var beginning = new AtomicBoolean();
    began = beginning;
    lane.ask(
        s.app,
        "run " + file.getFileName(),
        Lane.Priority.VIEW,
        link -> {
          beginning.set(true);
          return link.runFile(running);
        },
        ended -> ended(s, ended),
        error -> failed(s, error));
  }

  // Ran: what failed, the connection's password masked in it, and the session closes. A
  // transaction whose end failed is in doubt, which the notices say too, as Exit then stays.
  private void ended(State s, FileRun.Report ended) {
    var masked = new ArrayList<FileRun.Failed>(ended.failures().size());
    for (var f : ended.failures()) {
      masked.add(new FileRun.Failed(
          f.line(),
          f.firstLine(),
          Credentials.without(f.statement(), password),
          Credentials.without(f.message(), password)));
    }
    report = new FileRun.Report(
        ended.ending(),
        ended.progress(),
        masked,
        ended.transaction(),
        ended.committedAt(),
        ended.took());
    if (!masked.isEmpty()) inspector = new FileRunFailures(report.failures());
    progress = ended.progress();
    if (ended.transaction() == FileRun.Kept.IN_DOUBT) {
      var why = masked.isEmpty() ? "" : " " + masked.getLast().message().replace('\n', ' ');
      s.notice(
          connectionName(s),
          file.getFileName().toString(),
          "The end of the file's transaction failed:" + why + " " + IN_DOUBT,
          true,
          null);
    }
    finish(s);
  }

  private void failed(State s, Exception error) {
    failure = error instanceof InterruptedException || error.getMessage() == null
        ? "The run was given up before it began."
        : Credentials.without(error.getMessage(), password);
    finish(s);
  }

  // The run is over, and what it said masked: its session closes. A run that ended hidden says so
  // in a desktop notification, whose click shows the dialog, and in the status line.
  private void finish(State s) {
    closeSession(s);
    wipe();
    cancelling = false;
    if (hidden) {
      s.app.notify(
          file.getFileName() + ": " + outcome(),
          where(s),
          () -> {
            if (s.dialogs.fileRun == this && !s.dialogs.anyOpen()) {
              hidden = false;
            }
          },
          _ -> {
            // The status line says how it went all the same.
          });
    }
  }

  /**
   * Cancel run: the run stops, and rolls back its transaction; one whose session still connects
   * is given up with the session, as the run never began.
   */
  void cancel(State s) {
    if (run != null && busy()) {
      cancelling = true;
      run.cancel();
      if (!began.get()) {
        closeSession(s);
      }
    }
  }

  /**
   * The app ends the run, as its connection ended or HooriDB closes: it is cancelled and its
   * session closed, which Exit waits for. The password stays until what the run said is masked.
   */
  void end(State s, String why) {
    if (busy()) {
      endedBy = why;
      cancel(s);
      closeSession(s);
    }
  }

  /** Close: the dialog goes; not while the file runs. */
  void close(State s) {
    if (busy()) {
      return;
    }
    closeSession(s);
    wipe();
    s.dialogs.fileRun = null;
  }

  /** HooriDB closes: the run, if any, is cancelled and its session closed. */
  void closeAll(State s) {
    cancel(s);
    closeSession(s);
  }

  // Its session closes, which Exit waits for, and what that reports goes to the notices.
  private void closeSession(State s) {
    if (lane != null) {
      s.close(lane, id, password, "the file's session");
      lane = null;
    }
  }

  private String connectionName(State s) {
    var profile = s.profile(id);
    return profile == null ? "A deleted connection" : State.name(profile);
  }

  // Guarded: a run in one transaction, which an act that ends it asks about first

  /** What the end of a transaction in doubt leaves, as the summary and the notice say. */
  static final String IN_DOUBT = "What is still open is rolled back as the session closes, and a"
      + " commit whose connection was lost may have taken effect.";

  @Override
  public UUID connectionId() {
    return id;
  }

  /**
   * A run in one transaction is at stake while it runs and is not cancelled, as cancelling it
   * rolls back what it ran; there are no grid changes.
   */
  @Override
  public boolean atStake(Guard.Scope scope) {
    return scope != Guard.Scope.CHANGES && busy() && transaction && !cancelling;
  }

  @Override
  public TabGroups.Group<Tab> group(State s) {
    return s.tabs.main().active();
  }

  @Override
  public void show(State s) {
    hidden = false;
    s.raise(group(s));
  }

  /** What an act that would end the run asks first: cancel it, and go on, or keep it running. */
  @Override
  public El question(State s) {
    var asked = asked(s);
    if (asked == null) {
      return null;
    }
    Runnable keep = () -> s.guard.dismiss(asked);
    El keeping = button(SECONDARY, "Keep running", keep).key("answer-keep");
    El cancelRun = button(
            SECONDARY,
            "Cancel the run",
            () -> s.guard.proceed(asked, () -> cancel(s)),
            Button.options().tone(Button.Tone.DANGER))
        .key("answer-cancel");
    // Enter keeps it running, as a cancel cannot be taken back.
    return Dialog.dialog(
            "Cancel the run?",
            col()
                .w(ConnectionDialog.width())
                .child(label(file.getFileName() + " runs in one transaction on " + where(s)
                        + ". Cancel it, which rolls back what it ran, and " + asked.what() + "?")
                    .wrapText()),
            List.of(keeping, cancelRun),
            keeping,
            keep)
        .key("file-run-question");
  }

  private void wipe() {
    if (password != null) {
      Arrays.fill(password, '\0');
      password = null;
    }
  }

  // The view

  /** The dialog, where one is open and not hidden. */
  static El overlay(State s) {
    return s.dialogs.fileRun == null ? null : s.dialogs.fileRun.view(s);
  }

  /** The status line's item of a run that is hidden, where there is one. */
  static El statusItem(State s, boolean modal) {
    return s.dialogs.fileRun == null ? null : s.dialogs.fileRun.status(modal);
  }

  El view(State s) {
    // Its question shows alone, as a dialog of its own in its place.
    if (hidden || asked(s) != null) {
      return null;
    }
    return switch (phase()) {
      case CHOOSING -> choosing(s);
      case RUNNING -> running(s);
      case ENDED -> ended(s);
    };
  }

  /** The status line's item while the run is hidden: how far it is, or that it ended. */
  El status(boolean modal) {
    if (!hidden) {
      return null;
    }
    Runnable show = modal ? null : () -> hidden = false;
    var name = file.getFileName().toString();
    if (phase() == Phase.ENDED) {
      return StatusBar.status(
              failure != null || report.ending() != FileRun.Ending.RAN
                  ? StatusBar.State.ERROR
                  : StatusBar.State.OK,
              name + ": " + outcome(),
              show)
          .key("file-run");
    }
    return StatusBar.status(
            StatusBar.State.BUSY,
            "Running " + name + "… " + Progress.percent(fraction(progress)),
            show)
        .key("file-run");
  }

  private El choosing(State s) {
    Theme t = Theme.CURRENT.get();
    var profile = s.profile(id);
    boolean open = connectionBox.isOpen();
    var ids = open ? TargetChooser.order(s, Workspace.Language.SQL, id) : new ArrayList<UUID>(1);
    if (!ids.contains(id)) {
      ids.addFirst(id); // the current choice, even when closed or since deleted
    }
    boolean connected = s.catalog.connected(id);
    El chosen = row()
        .wFull()
        .gap(t.space().s())
        .child(label(file == null ? "No file chosen" : file.toString())
            .key("file")
            .grow(1)
            .wrapText())
        .child(button(SECONDARY, "Choose…", () -> choose(s)).key("choose"));
    El connection = ComboBox.items(
            ids,
            id,
            open ? TargetChooser.comboItems(s) : _ -> TargetChooser.item(profile),
            connectionBox,
            x -> connection(s, x))
        .key("connection")
        .label("Connection")
        .wFull();
    El databases = ComboBox.comboBox(
            databases(s),
            database,
            x -> x.isEmpty() ? "The connection's own" : x,
            databaseBox,
            x -> database = x)
        .key("database")
        .label("Database")
        .wFull();
    El errors = Segmented.segmented(
            List.of(OnError.values()),
            transaction ? OnError.STOP : onError,
            x -> x.label,
            transaction ? null : x -> onError = x)
        .key("on-error");
    El inOne = checkbox(Prop.of(() -> transaction, v -> transaction = v), "In one transaction")
        .key("transaction");
    var form = Form.form(
        Form.Labels.ABOVE,
        Form.field("File", chosen).required().error(problem),
        Form.field("Connection", connection)
            .error(
                connected || profile == null
                    ? null
                    : State.name(profile) + " is not connected: connect it in the tree first."),
        Form.field("Database", databases),
        Form.field("On an error", errors)
            .help(
                transaction
                    ? "In one transaction an error stops the run and rolls back uncommitted changes."
                    : "The report lists failed statements and their line numbers."),
        Form.field("Transaction", inOne).help(transactionHelp(s, profile)));
    Runnable close = () -> close(s);
    El start = button(PRIMARY, "Run", file != null && connected ? () -> start(s) : null)
        .key("run");
    return Dialog.dialog(
        TITLE,
        col().w(ConnectionDialog.width()).child(form),
        List.of(button(SECONDARY, "Cancel", close).key("close"), start),
        start,
        close);
  }

  // What one transaction covers on the connection's server.
  private static String transactionHelp(State s, ConnectionProfile profile) {
    if (profile == null) {
      return null;
    }
    var provider = profile.provider();
    if (transactionalDdl(s, profile)) {
      return "Commit at the end of the file. Roll back on error or cancellation.";
    }
    if (!provider.sqlServer()) {
      return provider.displayName() + " commits most DDL, such as CREATE TABLE and ALTER TABLE."
          + " Rolling back cannot undo these commits.";
    }
    return provider.displayName()
        + " can commit automatically on DDL, LOCK TABLES, UNLOCK TABLES and GRANT."
        + " Rolling back cannot undo these commits.";
  }

  private El running(State s) {
    Theme t = Theme.CURRENT.get();
    var name = file.getFileName().toString();
    var at = progress == null ? new FileRun.Progress(0, -1, 0, 0) : progress;
    var detail = new StringBuilder(Format.BYTES.text(at.bytes()));
    if (at.size() >= 0) {
      detail.append(" of ").append(Format.BYTES.text(at.size()));
    }
    detail.append(" · ").append(statements(at.statements()));
    if (at.failed() > 0) {
      detail.append(" · ").append(Format.LONG.text(at.failed())).append(" failed");
    }
    El content = col()
        .w(ConnectionDialog.width())
        .gap(t.space().m())
        .child(label("Runs on " + where(s) + ".").wrapText())
        .child(Progress.labeled(name, fraction(progress), detail.toString())
            .key("progress")
            .wFull());
    if (cancelling) {
      content.child(label(
              Label.Variant.MUTED,
              transaction
                  ? "Cancelling: the statement that runs is stopped, and the transaction rolled"
                      + " back."
                  : "Cancelling: the statement that runs is stopped.")
          .wrapText());
    }
    El cancel = button(
            SECONDARY,
            "Cancel run",
            cancelling ? null : () -> cancel(s),
            Button.options()
                .tone(Button.Tone.DANGER)
                .state(cancelling ? Button.State.BUSY : Button.State.READY))
        .key("cancel");
    Runnable hide = () -> hidden = true;
    return Dialog.dialog(
        TITLE, content, List.of(button(SECONDARY, "Hide", hide).key("hide"), cancel), null, hide);
  }

  private El ended(State s) {
    var profile = s.profile(id);
    Runnable close = () -> close(s);
    El ok = button(PRIMARY, "Close", close).key("close");
    var options = Dialog.options()
        .defaultButton(ok)
        .leading(icon(Symbol.CODE, Icon.Variant.ACCENT, 22))
        .trailing(destination(s, profile));
    var t = Theme.CURRENT.get();
    var window = s.app.windows().of(s.app);
    int listed = report == null ? 0 : report.failures().size();
    float width = switch (listed) {
      case 0 -> 560;
      case 1 -> 724;
      default -> 964;
    };
    if (window != null) {
      float sides = 4 * t.space().xl() + 2 * t.size().stroke();
      width = Math.clamp(window.width() - sides, 480, width);
    }
    El content = col().w(width).gap(16);
    if (failure != null) {
      content.children(
          label(file.getFileName().toString()).wrapText(),
          Callout.callout(Callout.Kind.DANGER, "Not run", failure));
    } else {
      content.child(result(t));
      var detail = summary();
      if (!detail.isEmpty()) content.child(label(detail).wrapText());
      if (inspector != null) {
        content.child(inspector.view(s, profile, width));
        long count = report.progress().failed();
        boolean limited = count > listed;
        if (limited) {
          content.child(label(
                  Label.Variant.MUTED,
                  "Showing the first " + listed + " of " + Format.LONG.text(count)
                      + " failed statements.")
              .wrapText());
        }
        options.start(inspector.copyButton(s, limited));
      }
    }
    return Dialog.dialog(TITLE, content, List.of(ok), close, options).key("file-result");
  }

  private El destination(State s, ConnectionProfile profile) {
    var name = connectionName(s);
    var target = row()
        .align(Style.Align.CENTER)
        .gap(6)
        .children(
            icon(
                profile == null ? Symbol.DATABASE : Logos.plain(profile.provider()),
                Icon.Variant.MUTED,
                16),
            Tooltip.whenShortened(
                label(Label.Variant.MUTED, name).fontSize(13).minSize(0, 0).ellipsis(), name));
    if (!database.isEmpty()) {
      target.children(
          icon(Symbol.CHEVRON_RIGHT, Icon.Variant.MUTED, 16),
          Tooltip.whenShortened(
              label(Label.Variant.STRONG, database).minSize(0, 0).ellipsis(), database));
    }
    target.style().maxWidth = Len.percent(.55f);
    return target;
  }

  private El result(Theme t) {
    var name = file.getFileName().toString();
    var info =
        statements(report.progress().statements()) + "  ·  " + Format.DURATION.text(report.took());
    return row()
        .align(Style.Align.CENTER)
        .gap(12)
        .key("outcome")
        .children(
            el().size(40, 40)
                .shrink(0)
                .radius(10)
                .center()
                .fill(t.surface().band())
                .child(icon(Symbol.DOCUMENT_DATA, Icon.Variant.ACCENT, 22)),
            col()
                .gap(4)
                .minSize(0, 0)
                .grow(1)
                .children(
                    Tooltip.whenShortened(
                        label(Label.Variant.STRONG, name)
                            .fontSize(16)
                            .ellipsis()
                            .minSize(0, 0),
                        name),
                    label(Label.Variant.MUTED, info).fontSize(13).wrapText()),
            row()
                .align(Style.Align.CENTER)
                .gap(7)
                .shrink(0)
                .children(statusIcon(), label(Label.Variant.STRONG, outcome())));
  }

  private El statusIcon() {
    return switch (report.ending()) {
      case STOPPED -> icon(Symbol.DISMISS_CIRCLE, Icon.Variant.DANGER, 18);
      case CANCELLED -> icon(Symbol.WARNING, Icon.Variant.WARNING, 18);
      case RAN ->
        report.progress().failed() == 0
            ? icon(Symbol.CHECKMARK_CIRCLE, Icon.Variant.SUCCESS, 18)
            : icon(Symbol.WARNING, Icon.Variant.WARNING, 18);
    };
  }

  /** How the run ended, in a few words. */
  private String outcome() {
    if (failure != null) return "Not run";
    return switch (report.ending()) {
      case RAN -> {
        long count = report.progress().failed();
        if (count > 0)
          yield "Completed with " + Format.LONG.text(count) + (count == 1 ? " error" : " errors");
        yield report.transaction() == FileRun.Kept.COMMITTED
            ? "Transaction committed"
            : "Completed";
      }
      case STOPPED -> {
        // The stopping error may have come after the list filled, or outside a statement.
        var failed = report.failures();
        long line = failed.isEmpty() || failed.size() == FileRun.LISTED
            ? 0
            : failed.getLast().line();
        yield line > 0 ? "Stopped at line " + Format.LONG.text(line) : "Stopped at an error";
      }
      case CANCELLED -> "Cancelled";
    };
  }

  private String summary() {
    long count = report.progress().statements();
    String cancellation = "";
    if (report.ending() == FileRun.Ending.CANCELLED) {
      cancellation = (endedBy == null ? "Cancelled after " : "Cancelled as " + endedBy + ", after ")
          + statements(count) + ".";
    }
    var effect = switch (report.transaction()) {
      case NONE ->
        report.ending() != FileRun.Ending.RAN && count > 0
            ? " Committed changes remain. Any open transaction is rolled back when the session closes."
            : "";
      case COMMITTED -> ""; // Shown in the heading.
      case ROLLED_BACK -> rolledBack();
      case IN_DOUBT -> " The transaction's end failed. " + IN_DOUBT;
    };
    return (cancellation + effect).strip();
  }

  // The SQL text identifies potential commit points. Only the server knows what persisted.
  private String rolledBack() {
    var message = " The transaction was rolled back.";
    long line = report.committedAt();
    if (line > 0) {
      return message + " The statement on line " + Format.LONG.text(line)
          + " may have committed changes. Check the database before running the file again.";
    }
    return message;
  }

  // Whether the connected server rolls back DDL with the transaction, as far as it is known.
  private static boolean transactionalDdl(State s, ConnectionProfile profile) {
    var version = s.catalog.version(profile.id());
    return profile
        .provider()
        .supports(Capability.TRANSACTIONAL_DDL, version == null ? ServerVersion.UNKNOWN : version);
  }

  /** The connection and the database the file runs on. */
  private String where(State s) {
    var profile = s.profile(id);
    var name = profile == null ? "a deleted connection" : State.name(profile);
    return database.isEmpty() ? name : name + ", " + database;
  }

  private static double fraction(FileRun.Progress at) {
    return at == null || at.size() <= 0 ? 0 : Math.min(1, (double) at.bytes() / at.size());
  }

  static String statements(long n) {
    return Format.LONG.text(n) + (n == 1 ? " statement" : " statements");
  }
}
