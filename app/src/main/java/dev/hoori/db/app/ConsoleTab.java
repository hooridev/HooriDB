package dev.hoori.db.app;

import static com.rethinkj.ui.El.col;
import static com.rethinkj.ui.El.row;
import static dev.hoori.db.app.Session.failure;

import com.rethinkj.ui.App;
import com.rethinkj.ui.El;
import com.rethinkj.ui.Highlighter;
import com.rethinkj.ui.Key;
import com.rethinkj.ui.Side;
import com.rethinkj.ui.Style;
import com.rethinkj.ui.editor.CodeEditor;
import com.rethinkj.ui.kit.DataGrid;
import com.rethinkj.ui.kit.Format;
import com.rethinkj.ui.kit.Menu;
import com.rethinkj.ui.kit.Split;
import com.rethinkj.ui.kit.Theme;
import dev.hoori.db.core.connect.ConnectionException;
import dev.hoori.db.core.connection.Capability;
import dev.hoori.db.core.connection.ConnectionProfile;
import dev.hoori.db.core.connection.HistoryEntry;
import dev.hoori.db.core.connection.HistoryEntry.Outcome;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.connection.ServerVersion;
import dev.hoori.db.core.connection.Settings;
import dev.hoori.db.core.connection.StoredConsole;
import dev.hoori.db.core.connection.Workspace;
import dev.hoori.db.core.data.Field;
import dev.hoori.db.core.document.Document;
import dev.hoori.db.core.document.PlanSummary;
import dev.hoori.db.core.document.Script;
import dev.hoori.db.core.driver.LoadedDriver;
import dev.hoori.db.core.execution.Failure;
import dev.hoori.db.core.execution.Portion;
import dev.hoori.db.core.execution.Result;
import dev.hoori.db.core.execution.Status;
import dev.hoori.db.core.execution.Transaction;
import dev.hoori.db.core.query.QueryException;
import dev.hoori.db.core.sql.EditableQuery;
import dev.hoori.db.core.sql.EveryRow;
import dev.hoori.db.core.sql.Explain;
import dev.hoori.db.core.sql.Parameters;
import dev.hoori.db.core.sql.Quoting;
import dev.hoori.db.core.sql.Reads;
import dev.hoori.db.core.sql.Statement;
import dev.hoori.db.core.sql.Statements;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * A console: SQL written in an editor, run on a connection of the console's own, and what it gave
 * below. The connection is opened from the tree's once the console first runs something, with the
 * password and driver the tree got, and serves the console alone, one call at a time on its lane:
 * a long statement holds up neither the tree nor a table tab. Rows are read a portion at a time,
 * the next as the grid nears the end of those read. Only the app's thread uses it.
 *
 * <p>In {@link Mode#AUTO} each statement commits by itself, in {@link Mode#MANUAL} the user ends
 * the transaction with Commit or Rollback, which run as the statements {@code COMMIT} and {@code
 * ROLLBACK} and so also end one that a {@code BEGIN} began in Auto. The console holds to these:
 *
 * <ul>
 *   <li>What is at stake is one test, {@link #atStake}: an outcome in doubt until read; a call
 *       that may change data or the transaction for its whole life; a question to the server; a
 *       transaction the server did not say is closed, with a change in it. Only a plain read
 *       ({@link #reads}, a short allowlist) in Auto with nothing open is read as the grid scrolls,
 *       and is none; every other statement, and every one in Manual or in a transaction, is read
 *       to its end in its one call, so that none is ever left open inside a transaction.
 *   <li>Each call gives up first what is still open on the session and reads its status fresh
 *       ({@link Session#after}, {@link Session#start}); nothing the app's thread believed
 *       authorizes it. The mode is verified, or the statement is not sent: by the server's word on
 *       MariaDB and MySQL, pgjdbc's on PostgreSQL. Auto-commit changes only in {@link
 *       Session#setMode}, where the server has just said that nothing is open; the mode shown
 *       follows the session's. A driver that cannot say makes Manual unavailable.
 *   <li>Committed is said only where the server answered so, after it said a transaction was
 *       open; Rolled back only where nothing of the session is in doubt. What may have changed
 *       something and was cut short or lost is in doubt, said until read.
 *   <li>Commit is offered only where the server said a transaction is open and nothing runs;
 *       Rollback, the safe way out, wherever something may be open and no statement that may
 *       change something runs; neither twice at once.
 *   <li>Every act that would end the session or its transaction asks first, through {@link
 *       Guard#asks}; one act waits at most, and once armed it locks the consoles it concerns.
 *       Every statement and portion goes to the session through one gate ({@link #gate}).
 * </ul>
 */
final class ConsoleTab implements Tab, Guard.Guarded, ResultEdits.Host {

  /** Rows read at a time, as the first rows of a result and then as the grid scrolls on. */
  static final int PORTION = 200;

  /** How much of a statement a line of Messages shows. */
  static final int SHORT = 80;

  static final Split.Position FIRST_SPLIT = Split.Position.share(0.45f);

  /** Why a lazy read stopped with rows left unread. */
  enum CutReason {
    /** Another statement, switch, cancel or close ended the read. */
    LEFT,
    /** The user pressed Stop reading. */
    STOPPED,
    /** No portion was read for {@link #IDLE_SECONDS}. */
    IDLE,
    /** The result reached {@link #KEPT} rows. */
    LIMIT
  }

  /** A result of a run, in a tab of its own below the editor: rows, or a count of changed rows. */
  static final class Output implements ResultEdits.Target {
    final int number; // counted on through the console's runs, so that a pinned one keeps its own
    final String statement;
    String shown; // the statement as the editor has it, which the result names: no value bound
    // Of the connection that read its rows, as it was then: a copy as SQL writes for it, or null.
    Provider provider;
    final List<Field> fields; // null for a count
    final long count; // rows changed, for a count
    // shortcut: every row scrolled to stays in memory; drop far portions, as TableTab drops pages,
    // once results of millions of rows are scrolled through.
    final List<List<Object>> rows = new ArrayList<>();
    boolean more; // its statement has more rows of it, read as the grid scrolls on
    boolean cut; // rows were left unread, as the read stopped or the session went on
    CutReason cutReason = CutReason.LEFT; // why rows were left unread, when cut is true
    long dropped; // rows beyond those kept, read to the statement's end and not kept
    long estimated; // the server's plan estimate for a lazy read, or 0 for none
    boolean pinned; // the next run leaves it
    float[] widths;
    final DataGrid.Fit fit = new DataGrid.Fit(); // once, in the first frame with rows
    final DataGrid.Selection selection = new DataGrid.Selection(DataGrid.Mode.CELLS);
    final GridLayout layout = new GridLayout();
    final ResultsArea.Chart chart = new ResultsArea.Chart();
    final DocumentPresentation.Summed summed = new DocumentPresentation.Summed();
    final DataGrid.Find find = new DataGrid.Find();
    // Of a server of documents, the documents of the rows, whole, and how they show.
    final List<Document> documents = new ArrayList<>();
    final boolean ofDocuments; // from the console's language as it ran, also where none came
    final DocumentPresentation presentation;
    final ResultEdits edits = new ResultEdits();
    // The cells a commit wrote, which hold the values written rather than the server's.
    private final Set<Long> written = new HashSet<>();

    Explain.Plan plan;
    PlanSummary explained; // of an explain's reply on a server of documents, or null
    boolean planRolledBack;
    final PlanView.State planState = new PlanView.State();
    final Menu.State exportMenu = new Menu.State();

    Output(
        int number,
        String statement,
        List<Field> fields,
        long count,
        boolean ofDocuments,
        DocumentPresentation.Mode initial) {
      this.number = number;
      this.statement = statement;
      this.shown = statement;
      this.fields = fields;
      this.count = count;
      this.ofDocuments = ofDocuments;
      this.presentation = new DocumentPresentation(initial);
      if (fields != null) {
        widths = new float[fields.size()];
        Arrays.fill(widths, -1);
      }
    }

    void stop() {
      edits.stop();
    }

    @Override
    public ResultEdits edits() {
      return edits;
    }

    @Override
    public DataGrid.Selection selection() {
      return selection;
    }

    @Override
    public GridLayout layout() {
      return layout;
    }

    @Override
    public List<Field> fields() {
      return fields;
    }

    @Override
    public int rowCount() {
      return (int) Math.min(rows.size() + (more ? 1L : 0L), DocumentPresentation.GRID_ROWS);
    }

    @Override
    public boolean rowLoaded(int row) {
      return row >= 0 && row < rows.size();
    }

    @Override
    public List<Object> rowAt(int row) {
      return row >= 0 && row < rows.size() ? rows.get(row) : null;
    }

    @Override
    public boolean hasUnloaded() {
      return more;
    }

    @Override
    public boolean rangeUnloaded(int top, int bottom) {
      return bottom >= rows.size();
    }

    @Override
    public void applyCommitted(Map<Integer, Map<Integer, Object>> applied, boolean reload) {
      for (var entry : applied.entrySet()) {
        int rowIndex = entry.getKey();
        if (rowIndex >= 0 && rowIndex < rows.size()) {
          var updated = new ArrayList<>(rows.get(rowIndex));
          entry.getValue().forEach(updated::set);
          rows.set(rowIndex, Collections.unmodifiableList(updated));
          entry.getValue().keySet().forEach(c -> written.add(cell(rowIndex, c)));
        }
      }
    }

    @Override
    public boolean written(int position, int column) {
      return written.contains(cell(position, column));
    }

    private static long cell(int row, int column) {
      return (long) row << 32 | column;
    }
  }

  /** What a line of Messages is. */
  enum Level {
    RAN,
    WARNING,
    ERROR
  }

  /** A line of Messages; took is null where it says nothing of time. */
  record Logged(Level level, String statement, Duration took, String text) {}

  /** What the results area says went wrong, the server's words checked for the password. */
  record Problem(String title, String text) {}

  /** Whether each statement commits by itself, or the user ends the transaction. */
  enum Mode {
    AUTO("Auto"),
    MANUAL("Manual");

    final String title;

    Mode(String title) {
      this.title = title;
    }

    /** The mode a session's auto-commit makes: on, Auto. */
    static Mode of(boolean autoCommit) {
      return autoCommit ? AUTO : MANUAL;
    }
  }

  /** A question to the server about the transaction: on which session, and after what was known. */
  record Check(Lane lane, int at) {}

  /**
   * What is asked before a statement is sent: a read of more rows than the console keeps, or a
   * change of every row, which is a danger.
   */
  record Confirm(String sql, String title, String text, boolean danger, boolean explainAnalyze) {
    Confirm(String sql, String title, String text, boolean danger) {
      this(sql, title, text, danger, false);
    }
  }

  /** What the console does on its session, one thing at a time. */
  sealed interface Activity {}

  /** Nothing runs or waits. */
  record Idle() implements Activity {}

  /** For the tree's connection, which the session is opened from. */
  record Waiting() implements Activity {}

  /** The tree's connection failed while it waited: Try again goes on. */
  record Stranded() implements Activity {}

  /**
   * A call on the session: a statement, the read of its further rows, a switch of the database
   * ({@link ConsoleTab#switching}), or Commit, Rollback or a switch of auto-commit ({@link
   * ConsoleTab#firm}).
   */
  record Running(Asking work) implements Activity {}

  /**
   * Commit, Rollback or a switch of auto-commit runs, which nothing stops; overdue once it has not
   * answered for {@link ConsoleTab#FIRM_SECONDS}.
   */
  record Firm(boolean overdue) {}

  static final String UNVERIFIABLE =
      "The driver of this connection does not report the server's auto-commit, so Manual cannot"
          + " be made sure of: choose a newer driver version in the connection's Driver field.";

  // shortcut: a statement not on the read list is read to its end, of which this many rows are
  // kept to show; show its first rows as they come once long ones of them are common.
  static final int KEPT = 100_000;
  // KEPT, lowered in tests that check the lazy read limit without scrolling 100,000 rows.
  static int kept = KEPT;

  /** How long an open read stays open without a portion read before it is given up by itself. */
  static final double IDLE_SECONDS = 30;
  // IDLE_SECONDS, shortened in tests that check the idle give-up against a real server's timeout.
  static double idleSeconds = IDLE_SECONDS;

  static final String COMMIT = "COMMIT";
  static final String ROLLBACK = "ROLLBACK";

  // What the console says in more than one place.
  static final String NOT_RUN = "Not run";
  static final String NO_STAGE = "Put the caret in a stage of an aggregation's pipeline";
  static final String CANCELLED_TEXT = "Cancelled";
  static final String DISCONNECTED = "Disconnected";
  static final String CHANGED = " changed";
  static final String AUTO_COMMIT = "Auto-commit";
  static final String ROLLBACK_BUTTON = "Rollback";
  static final String CANCEL_BUTTON = "Cancel";
  static final String ROLL_BACK_FIRST = "Roll back the transaction?";

  UUID id; // changeable on a workspace query tab, and null before its first run
  final UUID queryId; // non-null when bound to a workspace query entry
  final Workspace.Language queryLanguage; // non-null when bound to a workspace query entry
  final Menu.State targets = new Menu.State(); // Run on, at the caret, for a workspace query
  private List<Menu.Item> targetItems = List.of();
  // The one it runs on: the tree node's, the profile's, the one chosen, or else the one database of
  // the user's the tree read, until the session opens; empty for none.
  // shortcut: a USE the user runs is not followed, so this may name another database than the
  // session's; ask the session for its database after each run once that misleads.
  String database;
  String text = "";
  boolean definition; // a definition to read: its text is not edited or run, and it is not kept
  final CodeEditor.State editor = new CodeEditor.State().inlineDiagnostics(true);
  // The editor's text field as the last build made it, which the Edit menu's Undo and Redo act on.
  El field;
  final ConsoleEditor help = new ConsoleEditor(this); // the error's place, completions
  private final ResultsArea area = new ResultsArea(this);
  private final ConsoleView ui = new ConsoleView(this);
  Split.Position split = FIRST_SPLIT;
  private boolean shortTab;
  private Lane lane; // the session, or null until it is needed
  // Tells the app what finishing something on the session did, from the thread that sees it.
  private Teller teller;
  private char[] password; // its copy, which checks what the server says; wiped with the session
  LoadedDriver driver; // the session's, from when it is opened until it is closed
  // The statement that may still have the session, from when it is asked to run until a portion
  // says it is over: set on the lane, so that it is closed also where its portion never arrives.
  private AtomicReference<Servers.Run> open;
  // The statement under way, set on the lane once it is about to be sent: null, it never was.
  private AtomicReference<Servers.Run> sent = new AtomicReference<>();
  private Output reading; // the result whose rows it has
  private Lane.Asked estimating; // the planner's estimate of the open lazy read, or null
  // The plan Explain asked of the planner, or null: a read's end does not give it up.
  private Lane.Asked explaining;
  private final ArrayDeque<String> queue = new ArrayDeque<>(); // the run's statements still to run
  Activity activity = new Idle(); // what it does on its session
  // The last call's statement, which Messages and notices name it by also after it ended, as the
  // read of its further rows and the way out after a failed Commit or Rollback do.
  String running;
  // The shell's statement under way as it was read once, on taking it from the queue; null for SQL.
  private Script.Parsed parsed;
  private boolean chosen; // the user chose the database: none is taken for them
  // The database it switches to, while it does; the old one shows meanwhile.
  String switching;
  private Statements scanned; // the statements of the text it was made from, as the caret moves
  private String scannedText;
  private Language scannedLanguage;
  private Provider scannedProvider; // whose rules split it: the connection may change
  private Quoting scannedQuoting;
  // How the session reads strings and names, as it said once opened; null until then, while the
  // dialect's default stands.
  private Quoting quoting;
  final List<Output> outputs = new ArrayList<>(); // the pinned results first
  Output shown; // the results tab shown; null for Messages
  final List<Logged> log = new ArrayList<>();
  final ValuePanel value = new ValuePanel(); // of the result shown
  Problem problem; // of the last run, or null
  private int results; // numbered so far
  private int firstOfRun = 1; // the number of the last run's first result
  private int statements; // of the last run that ran
  private Duration took; // the last run's time on the server, null before the first
  private boolean cancelled; // the last run was cancelled
  private boolean failedRun; // a statement of the last run failed, or could not be run
  private boolean closed;
  // The statement held before it is sent until the user says whether it runs, or null. Beside the
  // activity, as the transaction's question may commit or roll back while it is asked.
  Confirm confirming;
  ParameterPrompt parameterPrompt;
  final Map<String, String> lastParameters = new HashMap<>();
  // The values bound for parameters that may give a password in the run under way, which the
  // server's words are withheld for.
  private Set<String> boundSecrets = Set.of();
  private String explainWaiting; // the statement Explain asked for while the connection opened
  private boolean explainWaitingAnalyze;
  private boolean
      explainRun; // the run under way is Explain's of the shell's statement at the caret
  private Live explainOn; // the connection it waits for
  String said; // what the tab says for a while in its status line, or null
  private int says;
  // Auto-commit as the session last had it from the server, or what the next session takes.
  Mode mode = Mode.AUTO;
  // As the server last said, of the session; NONE without one. UNKNOWN: one may be open.
  Transaction transaction = Transaction.NONE;
  int inTransaction; // the user's statements run in it
  // What is open is the server's own, begun as the user's Commit or Rollback ended theirs, as with
  // MySQL's completion_type=1: no statement ran in it, and it holds nothing.
  boolean empty;
  // The last call is read to its end or may change data or the transaction: a statement not on the
  // read list, a plain read read whole (also where the server's fresh status forces it to be), or
  // Commit, Rollback, a switch of auto-commit or of the database. Cut short or lost, what a
  // non-read did is not known. Of the last call, not the activity: its outcome is taken after it.
  private AtomicBoolean writes = new AtomicBoolean();
  // The Commit, Rollback or switch of auto-commit under way, or null.
  Firm firm;
  private int firms; // counted, so that a late patience is dropped
  // Run shows Cancel in its place once the work under way has lasted STOP_AFTER.
  private boolean stoppable;
  private int starts; // counted, so that the patience of an earlier run is dropped
  private int idleReads; // counted, so that a late idle timer for an earlier read or portion drops
  // The last Commit or Rollback failed, the connection still there: ending it is a way out, also
  // while other statements run after it, until the next ends or the session closes.
  boolean endFailed;
  // The last call is a plain read ({@link #reads}): read whole in a transaction, and at stake while
  // it runs there, but what it did, cut short, is the transaction's, which the server says. Of the
  // last call, as {@link #writes} is.
  private boolean plain;
  String unavailable; // why Manual is not to be had on this session, or null
  // The session has the console's mode, as a statement sent on it or a switch confirmed: from then
  // on the mode shown follows the session's, before it the user's choice stands.
  private boolean applied;
  // The statement whose rest may still be open on the session, and whether it is a plain read: set
  // on the lane as its call sends it, so that one asked for and cancelled before its call began is
  // never named. One a session.
  private AtomicReference<Left> openSql = new AtomicReference<>();

  /** What is open on the session, and whether it is a plain read. */
  private record Left(String sql, boolean plain) {}
  // Why the outcome of what may have ended the transaction is not known, until the user has read
  // it; null for nothing in doubt.
  String doubt;
  // The question to the server about the transaction, or null; beside the activity, as it is asked
  // while a statement waits behind it on the lane.
  private Asking probe;
  // The calls whose outcomes have not reached the console yet, given up when the session ends.
  private final List<Delivery> outstanding = new ArrayList<>();
  Check probing; // which one it is, set and cleared with it
  // The probe asked before a statement sent since: its answer cannot say that what is open holds
  // nothing, as the statement may have run in it.
  private Check overtaken;
  private int learned; // what was learned of it, counted: an answer that comes late is dropped
  // The user's statement sent and not yet ended, for the history; null for none.
  private Sent recording;
  // How the documents of the statement sent last show first, as the setting was at its send.
  private Settings.DocumentView firstView;
  private HistoryEntry recorded; // the last statement that went into the history, or null
  HistoryDialog history; // the History dialog, null while closed
  // The values bound to the statements of a routine's call, by their text, as Run put them there:
  // a statement of that text sends them, so that the call runs again as it was while its text is
  // unchanged. Not kept until the next start.
  final Map<String, List<String>> bound = new HashMap<>();
  // Whether this console session has sent a statement that may create a temporary table.
  boolean createdTemporaryTable;
  // The tree's connection the session was opened from: a result edits only through it.
  Live sessionLive;
  ResultEdits.Preview preview; // the DML Preview dialog before committing result edits, or null

  /** A statement of the user's on its way to the server, on which connection and since when. */
  private record Sent(UUID connection, String sql, Instant started) {}

  /** What the user asked to run, held while the target chooser or Guard asks. */
  private sealed interface PendingRun {
    record Selection(int from, int to) implements PendingRun {}

    record Caret(int at) implements PendingRun {}

    record All() implements PendingRun {}

    record One(Statement statement) implements PendingRun {}

    // A query's gutter marker, placed before the dialect was known: the statement starting there.
    record Marker(int at) implements PendingRun {}

    // Explain (or Explain Analyze) the selected statement or the statement at the caret.
    record ExplainRun(int from, int to, int caret, boolean analyze) implements PendingRun {}

    // The aggregation at the caret, up to the stage the caret is in.
    record Stage(int at) implements PendingRun {}
  }

  /** Modal prompt collecting named SQL parameter values before executing a statement. */
  static final class ParameterPrompt {
    final List<String> names;
    final Set<String> secret; // those that may give a password, typed unseen
    final Map<String, String> draft;
    final Runnable onCancel;
    final java.util.function.Consumer<Map<String, String>> onRun;

    ParameterPrompt(
        List<String> names,
        Set<String> secret,
        Map<String, String> initial,
        Runnable onCancel,
        java.util.function.Consumer<Map<String, String>> onRun) {
      this.names = names;
      this.secret = secret;
      this.draft = new LinkedHashMap<>();
      for (var name : names) {
        this.draft.put(name, initial.getOrDefault(name, ""));
      }
      this.onCancel = onCancel;
      this.onRun = onRun;
    }
  }

  // What runs; instead, where not null, goes to the server in place of the one statement chosen.
  private record ResolvedRun(
      int from, List<Statement> chosen, boolean explain, boolean analyze, String instead) {

    ResolvedRun(int from, List<Statement> chosen, boolean explain, boolean analyze) {
      this(from, chosen, explain, analyze, null);
    }
  }

  ConsoleTab(UUID id, String database, Mode initial) {
    this(id, database, initial, null, null);
  }

  private ConsoleTab(
      UUID id, String database, Mode initial, UUID queryId, Workspace.Language queryLanguage) {
    this.id = id;
    this.database = database;
    this.mode = initial;
    this.queryId = queryId;
    this.queryLanguage = queryLanguage;
  }

  /** Whether this console tab is bound to a workspace query entry. */
  boolean isQuery() {
    return queryId != null;
  }

  /** A console starting in the configured commit mode for SQL, and Auto for documents. */
  static ConsoleTab of(State s, UUID id, String database) {
    var profile = s.profile(id);
    var initial = profile != null
            && Language.of(profile.provider()).transactions()
            && s.settings.commitMode() == Settings.CommitMode.MANUAL
        ? Mode.MANUAL
        : Mode.AUTO;
    return new ConsoleTab(id, database, initial);
  }

  /** A console tab bound to a workspace query, initially with no target connection. */
  static ConsoleTab ofQuery(State s, Workspace.Query query) {
    return ofQuery(s, query, null);
  }

  /** A console tab bound to a workspace query, with a remembered target connection or null. */
  static ConsoleTab ofQuery(State s, Workspace.Query query, UUID target) {
    var initial = Language.of(query.language()).transactions()
            && s.settings.commitMode() == Settings.CommitMode.MANUAL
        ? Mode.MANUAL
        : Mode.AUTO;
    var profile = target == null ? null : s.profile(target);
    var database = profile == null ? "" : State.database(profile);
    var tab = new ConsoleTab(
        profile == null ? null : target, database, initial, query.id(), query.language());
    tab.text = query.text();
    tab.editor.baseText(tab.text);
    tab.editor.select(tab.text.length(), tab.text.length());
    return tab;
  }

  /** The console as it is kept until the next start. */
  StoredConsole stored() {
    return queryId != null
        ? StoredConsole.ofQuery(queryId, id)
        : new StoredConsole(id, database, text);
  }

  /**
   * The statement sent ended so: it goes into the history, with the time on the server where the
   * server said it, else the time until now.
   */
  private void remember(State s, Outcome outcome, Duration took) {
    var entry = recording;
    if (entry == null) {
      return;
    }
    recording = null;
    var time = took != null ? took : Duration.between(entry.started(), Instant.now());
    recorded = new HistoryEntry(
        entry.connection(),
        entry.sql(),
        entry.started(),
        time.truncatedTo(ChronoUnit.MILLIS), // as it is kept
        outcome);
    s.keeping.ran(recorded);
  }

  /** How a statement that failed rather than gave a result ended, as the problem says. */
  private static Outcome outcomeOf(Problem problem) {
    return new Outcome.Failed(problem.text().isEmpty() ? problem.title() : problem.text());
  }

  /** How the first part of a statement's outcome ended, its failure first. */
  private Outcome outcomeOf(Portion portion) {
    var failure = failure(portion);
    if (failure != null) {
      return failure.kind() == Failure.Kind.CANCELLED
          ? new Outcome.Cancelled()
          : new Outcome.Failed(words(failure.message()));
    }
    for (var result : portion.results()) {
      if (result instanceof Result.Rows) {
        return new Outcome.Rows();
      }
      if (result instanceof Result.Count(var count)) {
        return new Outcome.Changed(count);
      }
    }
    return new Outcome.Changed(0);
  }

  // Handlers

  /**
   * Control+Enter and Run: the selection's statements, or the statement at the caret alone, also
   * where the caret is not at its end.
   */
  void run(State s) {
    int from = selectionStart();
    int to = selectionEnd();
    runOrChoose(
        s, from < to ? new PendingRun.Selection(from, to) : new PendingRun.Caret(editor.caret()));
  }

  /** Moves the caret to the previous ({@code delta < 0}) or next ({@code delta > 0}) statement. */
  void jumpStatement(State s, int delta) {
    var statements = statements(language(s), provider(s)).statements();
    if (statements.isEmpty()) {
      return;
    }
    int caret = Math.min(editor.caret(), text.length());
    if (delta < 0) {
      Statement target = statements.getFirst();
      for (var stmt : statements) {
        if (stmt.start() < caret) {
          target = stmt;
        } else {
          break;
        }
      }
      editor.select(target.start(), target.start());
    } else {
      for (var stmt : statements) {
        if (stmt.start() > caret) {
          editor.select(stmt.start(), stmt.start());
          return;
        }
      }
      var last = statements.getLast();
      editor.select(last.start(), last.start());
    }
  }

  /** Control+Shift+Enter and Run all: every statement, one after another, to the first error. */
  void runAll(State s) {
    runOrChoose(s, new PendingRun.All());
  }

  /**
   * Control+Shift+E and Explain: shows the execution plan for the statement at the caret; of the
   * shell's, the reply of explain with execution statistics, summed up above it.
   */
  void explain(State s) {
    runOrChoose(
        s, new PendingRun.ExplainRun(selectionStart(), selectionEnd(), editor.caret(), false));
  }

  /**
   * Control+Shift+A and Explain Analyze: executes the statement inside a rolled-back transaction
   * to collect measured timings, row counts, and buffers.
   */
  boolean hasAnalyze(State s) {
    var p = provider(s);
    return !documents(s)
        && (p == null || p.traits().capabilities().containsKey(Capability.EXPLAIN_ANALYZE));
  }

  void explainAnalyze(State s) {
    if (!hasAnalyze(s)) {
      return;
    }
    runOrChoose(
        s, new PendingRun.ExplainRun(selectionStart(), selectionEnd(), editor.caret(), true));
  }

  /**
   * Control+Alt+Enter and Run to stage: the aggregation at the caret with its pipeline cut after
   * the stage the caret is in, which shows what that stage gives.
   */
  void runToStage(State s) {
    if (!documents(s)) {
      return;
    }
    int at = editor.caret();
    // Before a query's target is chosen, which ends its session and clears its results.
    if (stage(statements(language(s), provider(s)), at).instead() == null) {
      say(s, NO_STAGE);
      return;
    }
    runOrChoose(s, new PendingRun.Stage(at));
  }

  /** Whether Run and Run all can be triggered right now in this console. */
  boolean canRun(State s) {
    return !definition && !firm() && !working() && s.guard.locked(this) == null;
  }

  /** Whether Run to stage can be triggered right now in this console. */
  boolean canRunToStage(State s) {
    return !definition && documents(s) && !firm() && !working() && s.guard.locked(this) == null;
  }

  /** Runs one statement from the editor's current text, as its gutter marker does. */
  void runStatement(State s, Statement statement) {
    runOrChoose(
        s,
        queryId == null ? new PendingRun.One(statement) : new PendingRun.Marker(statement.start()));
  }

  private void runOrChoose(State s, PendingRun pending) {
    if (queryId == null) {
      var provider = provider(s);
      if (provider != null) {
        executePending(s, provider, pending);
      }
      return;
    }
    s.acted();
    if (busy() || preview != null || locked(s) != null) {
      return;
    }
    if (text.isBlank()) { // what runs is split once the target, and with it the dialect, is known
      say(s, "No statement to run");
      return;
    }
    if (silentRerun(s)) {
      executePending(s, provider(s), pending);
      return;
    }
    targetItems = TargetChooser.items(s, queryLanguage, id, target -> {
      targetItems = List.of();
      switchAndRun(s, target, pending);
    });
    if (targetItems.isEmpty()) {
      say(s, "No " + QueryDialog.languageLabel(queryLanguage) + " connection in the workspace");
    } else {
      targets.openByKey();
    }
  }

  /**
   * Whether a workspace query may run without asking: only after a previous run, when exactly one
   * connection of its language is connected and it is that last target.
   */
  private boolean silentRerun(State s) {
    if (id == null || s.profile(id) == null) {
      return false;
    }
    var connected = s.profiles.stream()
        .filter(p ->
            Workspace.Language.of(p.provider()) == queryLanguage && s.catalog.connected(p.id()))
        .toList();
    return connected.size() == 1 && connected.getFirst().id().equals(id);
  }

  /** Switches a workspace query's target if needed (asking via Guard first), then runs. */
  private void switchAndRun(State s, UUID targetId, PendingRun pending) {
    var targetProfile = s.profile(targetId);
    if (targetProfile == null) {
      return;
    }
    if (id != null && !targetId.equals(id)) {
      if (s.guard.asks(
          s,
          new Guard.Act("switch target", this),
          "it switches to " + State.name(targetProfile),
          List.of(this),
          () -> switchAndRun(s, targetId, pending))) {
        return;
      }
      end();
      clearAllResults();
      help.clearForSwitch();
      id = targetId;
      database = State.database(targetProfile);
      chosen = false;
      take(s);
      s.keeping.persist(s.keeping.consolesKept);
    } else if (id == null) {
      id = targetId;
      database = State.database(targetProfile);
      chosen = false;
      take(s);
      s.keeping.persist(s.keeping.consolesKept);
    }
    executePending(s, targetProfile.provider(), pending);
  }

  /** Target connection was deleted or changed language: end session, clear results, untarget. */
  void detachTarget(State s) {
    end();
    clearAllResults();
    help.clearForSwitch();
    id = null;
    database = "";
    chosen = false;
    targets.close();
    history = null; // of the connection that went
    s.keeping.persist(s.keeping.consolesKept);
  }

  private void clearAllResults() {
    for (var o : outputs) {
      o.stop();
    }
    outputs.clear();
    shown = null;
    preview = null;
    parameterPrompt = null;
    problem = null;
    recorded = null;
  }

  private void executePending(State s, Provider provider, PendingRun pending) {
    var resolved = resolve(provider, pending);
    if (pending instanceof PendingRun.Stage && resolved.instead() == null) {
      say(s, NO_STAGE);
      return;
    }
    start(
        s,
        resolved.from(),
        resolved.chosen(),
        resolved.explain(),
        resolved.analyze(),
        resolved.instead());
  }

  private ResolvedRun resolve(Provider provider, PendingRun pending) {
    return switch (pending) {
      case PendingRun.Selection(var from, var to) -> {
        int end = Math.min(to, text.length());
        int start = Math.min(from, end);
        yield new ResolvedRun(start, split(provider, start, end), false, false);
      }
      case PendingRun.Caret(var at) ->
        new ResolvedRun(
            0,
            statements(provider).at(Math.min(at, text.length())).map(List::of).orElse(List.of()),
            false,
            false);
      case PendingRun.All _ -> new ResolvedRun(0, statements(provider).statements(), false, false);
      case PendingRun.One(var statement) -> new ResolvedRun(0, List.of(statement), false, false);
      case PendingRun.Marker(var at) ->
        new ResolvedRun(
            0,
            statements(provider)
                .at(Math.min(at, text.length()))
                .filter(st -> st.start() == at)
                .map(List::of)
                .orElse(List.of()),
            false,
            false);
      case PendingRun.ExplainRun(var from, var to, var at, var analyze) -> {
        if (from < to) {
          int end = Math.min(to, text.length());
          int start = Math.min(from, end);
          var split = split(provider, start, end);
          yield new ResolvedRun(
              start, split.isEmpty() ? List.of() : List.of(split.getFirst()), true, analyze);
        }
        yield new ResolvedRun(
            0,
            statements(provider).at(Math.min(at, text.length())).map(List::of).orElse(List.of()),
            true,
            analyze);
      }
      case PendingRun.Stage(var at) -> stage(statements(provider), at);
    };
  }

  /**
   * The statement at the caret, sent with its aggregation's pipeline cut after the stage the caret
   * is in, as its tokens place it; one that cannot be read is sent as it is, which shows why. Its
   * instead is null where the caret is in no stage of an aggregation.
   */
  private ResolvedRun stage(Statements statements, int at) {
    int caret = Math.min(at, text.length());
    var statement = statements.at(caret).orElse(null);
    if (statement == null) {
      return new ResolvedRun(0, List.of(), false, false);
    }
    var read = Script.Parsed.of(text.substring(statement.start(), statement.end()));
    var cut = read.error() != null ? read : read.upTo(caret - statement.start()).orElse(null);
    return new ResolvedRun(
        0, List.of(statement), false, false, cut == null ? null : cut.statement());
  }

  private Provider provider(State s) {
    var profile = id == null ? null : s.profile(id);
    return profile == null ? null : profile.provider();
  }

  /** The language of the console's statements: its query's, or its connection's. */
  Language language(State s) {
    if (queryLanguage != null) {
      return Language.of(queryLanguage);
    }
    var provider = provider(s);
    return provider == null ? new Language.Sql() : Language.of(provider);
  }

  /** Whether its statements reach documents, as texts call them, rather than rows. */
  boolean documents(State s) {
    return language(s).documents();
  }

  /** The statements, with offsets from {@code from} in the text, run once the console takes them. */
  private void start(
      State s, int from, List<Statement> chosen, boolean explain, boolean analyze, String instead) {
    s.acted();
    if (analyze && !hasAnalyze(s)) {
      say(s, "Explain Analyze is unavailable for this database");
      return;
    }
    if (definition) {
      say(s, "A definition to read is not run");
      return;
    }
    if (busy() || preview != null || parameterPrompt != null || locked(s) != null) {
      return; // refused: what the run under way sent stays its own
    }
    if (chosen.isEmpty()) {
      say(s, "No statement to run");
      return;
    }
    if (s.guard.asks(
        s,
        new Guard.Act("run", this),
        "the statement runs",
        List.of(this),
        () -> start(s, from, chosen, explain, analyze, instead),
        Guard.Scope.CHANGES)) {
      return;
    }
    var provider = provider(s);
    if (!documents(s) && provider != null) {
      var names = new LinkedHashSet<String>();
      var secret = new HashSet<String>();
      for (var stmt : chosen) {
        var one = text.substring(from + stmt.start(), from + stmt.end());
        var quoted = statements(provider).quotingAt(from + stmt.start());
        names.addAll(Parameters.names(one, provider, quoted));
        secret.addAll(Parameters.secret(one, provider, quoted));
      }
      if (!names.isEmpty()) {
        parameterPrompt = new ParameterPrompt(
            List.copyOf(names),
            Set.copyOf(secret),
            lastParameters,
            () -> parameterPrompt = null,
            values -> {
              if (working()) {
                return; // as Run anyway: the console's call under way runs alone
              }
              parameterPrompt = null;
              values.forEach((name, value) -> {
                if (secret.contains(name)) {
                  lastParameters.remove(name); // a password is typed anew, never shown again
                } else {
                  lastParameters.put(name, value);
                }
              });
              boundSecrets = secrets(values, secret);
              startBound(s, from, chosen, explain, analyze, values, instead);
            });
        return;
      }
    }
    boundSecrets = Set.of();
    startBound(s, from, chosen, explain, analyze, Map.of(), instead);
  }

  /** The values typed for parameters that may give a password, as a server may echo them. */
  private static Set<String> secrets(Map<String, String> values, Set<String> secret) {
    var found = new HashSet<String>();
    for (var name : secret) {
      var value = values.getOrDefault(name, "").strip();
      if (!value.isEmpty() && !value.equalsIgnoreCase("null")) {
        found.add(value);
      }
    }
    return Set.copyOf(found);
  }

  // The statement at the offset with its parameters' values, a backslash written as the session
  // reads one after what the text before it set; the editor keeps what it was bound from.
  private String bound(Provider provider, int at, String one, Map<String, String> params) {
    return help.bind(one, provider, params, statements(provider).quotingAt(at));
  }

  private void startBound(
      State s,
      int from,
      List<Statement> chosen,
      boolean explain,
      boolean analyze,
      Map<String, String> params,
      String instead) {
    var provider = provider(s);
    // The shell's statement is explained on the console's session, as it runs.
    explainRun = explain && documents(s);
    if (explain && !explainRun) {
      var first = chosen.getFirst();
      var one = text.substring(from + first.start(), from + first.end());
      explain(
          s,
          provider,
          params.isEmpty() ? one : bound(provider, from + first.start(), one, params),
          analyze,
          false);
      return;
    }
    explainWaiting = null; // a run takes its place
    explainWaitingAnalyze = false;
    stopExplain();
    // where an error of each is, from now on
    var sql = help.sent(text, from, explainRun ? chosen.subList(0, 1) : chosen);
    if (instead != null && !instead.equals(sql.getFirst())) {
      // Apart from the statement: its gutter marker runs all of it, which may write.
      sql = List.of(instead);
    }
    if (!params.isEmpty() && provider != null) {
      var bound = new ArrayList<String>(sql.size());
      for (int k = 0; k < sql.size(); k++) {
        bound.add(bound(provider, from + chosen.get(k).start(), sql.get(k), params));
      }
      sql = bound;
    }
    // A session open goes on, also after the tree lost its connection.
    if (lane == null && !s.catalog.connected(id) && !s.catalog.active(id)) {
      s.catalog.connect(s, id); // as the tree connects: the driver, the password, the server
      askHere(s);
    }
    activity = new Idle(); // from stranded: busy() lets it start from nothing else
    started(s); // once for the run, not for each of its statements
    clearUnpinned();
    cancelled = false;
    failedRun = false;
    statements = 0;
    took = Duration.ZERO;
    firstOfRun = results + 1;
    queue.clear();
    queue.addAll(sql);
    follow(s);
  }

  /** What a run starts with: the results not pinned and the last problem go. */
  private void clearUnpinned() {
    for (var o : outputs) {
      if (!o.pinned) {
        o.stop();
        if (preview != null && preview.target == o) {
          preview = null;
        }
      }
    }
    outputs.removeIf(o -> !o.pinned);
    if (!outputs.contains(shown)) {
      shown = null;
    }
    problem = null;
  }

  /**
   * Explain (or Explain Analyze): asks the planner's connection for the statement's plan in a
   * transaction it always rolls back. The console's session, transaction, history and gutter
   * markers stay as they were.
   */
  private void explain(State s, Provider provider, String sql, boolean analyze, boolean confirmed) {
    explainWaiting = null;
    explainWaitingAnalyze = false;
    explainOn = null;
    if (closed) {
      return;
    }
    var profile = id == null ? null : s.profile(id);
    boolean plainRead = provider != null && Reads.plain(sql, provider);
    if (analyze && !plainRead) {
      if (profile != null && profile.readOnly()) {
        log.add(new Logged(
            Level.ERROR,
            briefOf(sql),
            null,
            "Explain Analyze cannot execute write statements on a read-only connection"));
        say(s, "Read-only connection: cannot analyze write statements");
        return;
      }
      if (provider != null && !provider.dialect().plan().rollsBackWrites()) {
        log.add(new Logged(
            Level.ERROR,
            briefOf(sql),
            null,
            "Explain Analyze cannot execute write statements: the server may not roll them back"));
        say(s, "Cannot analyze write statements on this server");
        return;
      }
      // The rolled-back transaction holds this statement alone, however the server reads it.
      if (provider != null && !Reads.single(sql, provider)) {
        log.add(new Logged(
            Level.ERROR,
            briefOf(sql),
            null,
            "Explain Analyze executes one write statement at a time"));
        say(s, "Cannot analyze: more than one statement");
        return;
      }
      if (!confirmed) {
        confirming = new Confirm(
            sql,
            "Run EXPLAIN ANALYZE on a write statement?",
            briefOf(sql)
                + " is not a plain read. EXPLAIN ANALYZE actually executes the statement inside a"
                + " transaction that HooriDB rolls back afterwards, but sequences it advances and"
                + " what its triggers or functions do outside the database stay done.",
            true,
            true);
        return;
      }
    }
    if (provider != null && (!s.catalog.connected(id) || picks(s))) {
      if (!s.catalog.active(id)) {
        s.catalog.connect(s, id); // as a run does
        askHere(s);
      }
      // Asked once this connection and its databases are there; not on one opened later.
      started(s);
      explainWaiting = sql;
      explainWaitingAnalyze = analyze;
      explainOn = s.catalog.live(id);
      return;
    }
    // The planner of a server without a connection per database stays on the last one it was
    // put on, maybe another console's: without a database of its own, unqualified names would
    // be planned there.
    if (provider != null
        && database.isEmpty()
        && !provider.supports(Capability.CONNECTION_PER_DATABASE, ServerVersion.UNKNOWN)) {
      log.add(new Logged(Level.ERROR, briefOf(sql), null, "No plan: choose a database first"));
      say(s, "No plan: choose a database first");
      return;
    }
    var planner = provider == null || !Language.of(provider).estimates()
        ? null
        : s.catalog.planner(s, id, database);
    if (planner == null) {
      log.add(new Logged(Level.ERROR, briefOf(sql), null, "No plan: the connection is not open"));
      say(s, "No plan: the connection is not open");
      return;
    }
    clearUnpinned();
    stopEstimate();
    stopExplain();
    started(s);
    var on = database;
    var asked = s.catalog.live(id); // whose password the planner's connection has
    boolean readOnlyTx = plainRead || (profile != null && profile.readOnly());
    boolean rolledBack = analyze && !readOnlyTx;
    long began = System.nanoTime();
    explaining = planner.ask(
        s.app,
        analyze ? "analyze a statement's plan" : "explain a statement",
        Lane.Priority.VIEW,
        link -> analyze ? link.analyze(on, sql, readOnlyTx) : link.plan(on, sql),
        plan -> {
          explaining = null;
          var output = new Output(
              ++results,
              sql,
              List.of(new Field("QUERY PLAN", "text", dev.hoori.db.core.data.Kind.TEXT)),
              0,
              false,
              DocumentPresentation.Mode.GRID);
          output.shown = help.template(sql);
          output.provider = provider; // a plan with no text shows, and copies, as rows
          output.rows.add(List.of(plan));
          output.plan = Explain.parse(output.rows).orElse(null);
          output.planRolledBack = rolledBack;
          outputs.add(output);
          shown = output;
          var outcome = !analyze ? "Explained" : rolledBack ? "Analyzed (rolled back)" : "Analyzed";
          log.add(new Logged(
              Level.RAN, briefOf(sql), Duration.ofNanos(System.nanoTime() - began), outcome));
        },
        error -> {
          explaining = null;
          if (closed || error instanceof InterruptedException) {
            return;
          }
          // Checked against the password of the connection the plan was asked on.
          problem = new Problem("No plan", CatalogTree.words(asked, State.messageOf(error)));
          log.add(new Logged(Level.ERROR, briefOf(sql), null, problem.title()));
          shown = null;
        });
  }

  /** An Explain that waited for the connection asks for its plan now that it can. */
  private void explainWaited(State s) {
    if (explainWaiting != null && s.catalog.live(id) != explainOn) {
      explainWaiting = null; // that connection went; a later one is not asked for it
      explainWaitingAnalyze = false;
    }
    if (explainWaiting != null && s.catalog.connected(id) && !picks(s)) {
      explain(s, provider(s), explainWaiting, explainWaitingAnalyze, true);
    }
  }

  /** Runs on where it can, waits for the tree's connection where it connects, else is stranded. */
  private void follow(State s) {
    if (lane != null || s.catalog.connected(id) && !picks(s)) {
      next(s);
    } else if (s.catalog.active(id)) {
      activity = new Waiting();
    } else {
      activity = new Stranded();
    }
  }

  /** The tree's connection connected: what waited for it runs; what was stranded is let go. */
  void connected(State s) {
    explainWaited(s);
    switch (activity) {
      case Waiting _ -> {
        if (picks(s)) {
          return; // the databases are read right behind the connection
        }
        activity = new Idle();
        next(s);
      }
      case Stranded _ -> {
        activity = new Idle();
        queue.clear();
      }
      case Idle _, Running _ -> queue.clear();
    }
  }

  /** The tree read the connection's databases, or could not: what waited for them goes on. */
  void databasesRead(State s) {
    take(s);
    explainWaited(s);
    if (activity instanceof Waiting) {
      activity = new Idle();
      follow(s);
    }
  }

  /** Takes the one database of the user's the tree read, while no session or choice says else. */
  void take(State s) {
    if (id != null && lane == null && database.isEmpty() && !chosen) {
      database = s.catalog.onlyDatabase(id);
      if (!database.isEmpty() && queryId == null) {
        s.keeping.edited(); // kept, so that it opens there next time too
      }
    }
  }

  /** Whether the session waits for the tree's databases, to open on the one there is. */
  private boolean picks(State s) {
    return id != null
        && lane == null
        && database.isEmpty()
        && !chosen
        && s.catalog.readsDatabases(id);
  }

  /** The tree's connection failed while the console waited for it: it says so, with Try again. */
  void unconnected() {
    explainWaiting = null; // the connection it waited for is not there
    if (activity instanceof Waiting) {
      activity = new Stranded();
    }
  }

  /** Try again, or Enter password…: connects the tree's connection again, and goes on. */
  void retry(State s, boolean password) {
    if (activity instanceof Stranded) {
      activity = new Idle();
    }
    var live = s.catalog.live(id);
    if (password && live != null) {
      s.catalog.askPassword(s, live);
    } else {
      s.catalog.connect(s, id);
    }
    askHere(s);
    follow(s);
  }

  /** What the tree's connection asks for, its password, it asks in this console's window. */
  private void askHere(State s) {
    var live = s.catalog.live(id);
    if (live != null) {
      var group = s.tabs.groupOf(this);
      live.window = group == null ? null : group.frame();
    }
  }

  /**
   * Runs the next statement of the run, on the session; its rows before are left as read. An UPDATE
   * or DELETE of every row, and a read the console would read whole of more rows than it keeps,
   * wait for the user's answer first ({@link #confirming}).
   */
  private void next(State s) {
    var sql = queue.poll();
    if (sql == null || !gate(s, sql)) {
      return;
    }
    if (session(s) == null) {
      queue.clear();
      return;
    }
    var provider = s.profile(id).provider();
    // The shell's statement is read once, here, as it is taken to run.
    parsed = Language.of(provider) instanceof Language.Shell ? Script.Parsed.of(sql) : null;
    if (parsed != null && explainRun) {
      parsed = parsed.explained();
    }
    var every = parsed != null ? parsed.every() : EveryRow.of(sql, provider);
    if (every.isPresent()) {
      var question = everyRow(sql, every.get(), parsed != null);
      Runnable ask = () -> {
        running = sql;
        confirming = question;
      };
      if (reading != null && reading.more && lane != null) {
        // The read before is given up first, as the question may wait long; it asks once that
        // ended.
        giveUp(s, CutReason.LEFT, sql, ask);
      } else {
        ask.run();
      }
    } else {
      send(s, sql, true);
    }
  }

  /** The question before a statement that would change every row, or document, it reaches. */
  private Confirm everyRow(String sql, EveryRow every, boolean documents) {
    var verb = every.verb().equals("DELETE") ? "delete" : "update";
    var row = documents ? "document" : "row";
    var unbounded = documents ? " has an empty filter" : " has no WHERE clause";
    var its = documents ? "its collection" : "its table";
    var table = every.table();
    var of = table.isEmpty() ? its : table;
    return new Confirm(
        sql,
        (verb.equals("delete") ? "Delete" : "Update") + " every " + row + "?",
        every.certain()
            ? briefOf(sql) + unbounded + ": it would " + verb + " every " + row + " of " + of + "."
            : "Could not tell whether " + briefOf(sql) + " is limited by a WHERE clause; it may "
                + verb + " every row of " + of + ".",
        true);
  }

  /**
   * Sends the statement on the session. A plain read that the session reads whole is first
   * estimated, unless {@code estimate} is off as the user said to run it anyway.
   */
  private void send(State s, String sql, boolean estimate) {
    leave();
    running = sql;
    var provider = s.profile(id).provider();
    var language = Language.of(provider);
    if (EditableQuery.createsTemporaryTable(sql, provider)) {
      createdTemporaryTable = true;
    }
    if (!language.transactions()) {
      // No Manual either: also where the console was in Manual on a connection of SQL before its
      // connection changed.
      mode = Mode.AUTO;
    }
    // Only a plain read in Auto with nothing open may stay open between calls; the lane call
    // decides that from the server's word, and all else is read to its end, at stake meanwhile.
    var statement = language instanceof Language.Shell ? parsed : null;
    // A statement of the shell that only reads changes nothing, whatever its reply; only one with a
    // cursor is read lazily.
    plain = statement != null ? statement.reads() : reads(sql, provider);
    boolean lazy = (statement == null || statement.readsCursor())
        && plain
        && mode == Mode.AUTO
        && transaction == Transaction.NONE
        && unavailable == null;
    var whole = new AtomicBoolean(!lazy);
    writes = whole;
    var values = bound.getOrDefault(sql, List.of());
    // A plan of a statement with values to bind is not to be had without them.
    var planner = estimate && plain && language.estimates() && values.isEmpty()
        ? s.catalog.planner(s, id, database)
        : null;
    var on = database;
    // Whatever it is, what it leaves open is at stake: a read may write through a function or a
    // trigger, or hold locks on purpose, which no first word tells.
    boolean wasEmpty = empty;
    empty = false;
    overtaken = probing;
    var held = new AtomicReference<Servers.Run>();
    sent = held;
    var asked = mode;
    firstView = s.settings.documentView(); // as the setting is at the send
    if (s.settings.keepHistory() && !explainRun) { // as the setting is at the send
      recording = new Sent(id, help.template(sql), Instant.now()); // never a value bound
    } else {
      recording = null;
      recorded = null; // a later failure of this statement's rows changes no earlier entry
    }
    var label = openSql;
    var told = help.template(sql); // what a notice of it says
    boolean isPlain = plain;
    activity = new Running(ask(
        s,
        "run a statement",
        link -> {
          label.set(new Left(told, isPlain));
          return Session.start(
              link,
              new Session.Send(sql, values, statement, asked, lazy, kept, planner, on),
              held,
              whole);
        },
        ran -> {
          activity = new Idle();
          ran(s, sql, on, ran);
        },
        error -> {
          activity = new Idle();
          sendFailed(s, sql, wasEmpty, error);
        }));
    open = held; // after ask, which gives up the one open before
    if (setsQuoting(provider, sql)) {
      readQuoting(s); // as it set the session, which its text may no longer say
    }
  }

  // Whether the statement of SQL sets how the session reads strings and names, as sql_mode.
  private boolean setsQuoting(Provider provider, String sql) {
    return parsed == null
        && !provider.keepsDocuments()
        && provider.dialect().syntax().quotingAfter(sql).isPresent();
  }

  /**
   * The statement's call failed, or did not send it: a read estimated too long is asked about,
   * one not run says why, and any other failure is said and goes into the history.
   */
  private void sendFailed(State s, String sql, boolean wasEmpty, Exception error) {
    if (error instanceof Session.TooMany e) {
      recording = null; // not sent: it is asked about first
      knew(e.status);
      empty |= wasEmpty; // nothing was sent
      confirming = new Confirm(
          sql,
          "Read about " + rows(e.rows) + "?",
          briefOf(sql) + " may give about " + rows(e.rows) + ", as its plan estimates. In"
              + " Manual, and while a transaction may be open, the console reads a result"
              + " whole: it would read all of them from the server and keep the first "
              + rows(KEPT) + ".",
          false);
      return;
    }
    failedRun = true;
    if (error instanceof Session.NotRun e) {
      recording = null;
      notRun(s, sql, e);
      return;
    }
    failed(s, sql, error);
    if (error instanceof InterruptedException || closed) {
      remember(s, new Outcome.Cancelled(), null);
    } else if (error instanceof Session.GaveUp) {
      recording = null; // not sent
    } else {
      if (!explainRun) { // an explain that failed is no outcome of the statement either
        help.recorded(sql, true, null, "");
      }
      remember(s, outcomeOf(problem), null);
    }
  }

  /**
   * The one gate before the user's work goes to the session: a statement, a first one that waited
   * for its connection, the next of a Run all, or, with a null {@code sql}, a further portion of
   * rows. Not while an act holds its connection or a question about this console waits. A
   * statement held back is refused, and the run stops there; a portion is read once the grid asks
   * again.
   */
  private boolean gate(State s, String sql) {
    var why = s.guard.locked(this);
    if (why == null && asked(s) != null) {
      why = "A question about this console waits for its answer";
    }
    if (why == null) {
      return true;
    }
    if (sql == null) {
      return false;
    }
    queue.clear();
    failedRun = true;
    problem = new Problem(NOT_RUN, why + ": nothing more runs until that is done.");
    log.add(new Logged(Level.ERROR, briefOf(sql), null, NOT_RUN));
    return false;
  }

  /** The session, opened now where it is not; null while the tree's connection is not connected. */
  private Lane session(State s) {
    if (lane == null) {
      take(s);
      var session = s.catalog.session(s, id, database);
      if (session == null) {
        return null;
      }
      lane = session.lane();
      // Read first on the session, before any statement; one split meanwhile reads by default.
      readQuoting(s);
      sessionLive = s.catalog.live(id);
      driver = session.driver();
      password = session.password();
      teller = new Teller(
          s.app,
          s,
          id,
          State.name(s.profile(id)),
          password == null ? null : password.clone(),
          this);
    }
    return lane;
  }

  /**
   * Reads how the session reads strings and names, on its lane after what was asked of it before:
   * when it opens, and after a statement that sets it. What it was before stands where the read
   * fails, which the statement after says, and a read of a session since ended is dropped.
   */
  private void readQuoting(State s) {
    var opened = lane;
    opened.ask(
        s.app,
        "read how a console's session quotes",
        Lane.Priority.VIEW,
        Servers.Link::quoting,
        read -> {
          if (lane == opened) {
            quoting = read;
          }
        },
        _ -> {
          // What it was before stands.
        });
  }

  // The statements of the text between the offsets, read as the session reads them there.
  private List<Statement> split(Provider provider, int start, int end) {
    var at = statements(provider).quotingAt(start);
    return Statements.of(text.substring(start, end), provider, at).statements();
  }

  /**
   * The one way the console's calls reach the session: in the same lane call, the read still open
   * on it is given up first, and what that failed with is said; then the call, which reads the
   * session's status itself, as nothing the app's thread believed authorizes anything on it. Once
   * its result or failure is taken, the question sees whether what it waits for may go on.
   */
  private <T> Asking ask(
      State s, String what, Lane.Call<T> call, Consumer<T> done, Consumer<Exception> failed) {
    return ask(s, what, running, call, done, failed);
  }

  /** As {@link #ask}, its outcome named in a notice by {@code sql}; null for none. */
  private <T> Asking ask(
      State s,
      String what,
      String sql,
      Lane.Call<T> call,
      Consumer<T> done,
      Consumer<Exception> failed) {
    var left = openSql;
    open = null; // given up on the lane, also where this call never starts
    leave(); // and its rows end where they are
    var tell = teller;
    return through(
        s,
        what,
        sql,
        link -> {
          var was = left.get();
          return Session.after(
              link, tell, was == null ? null : was.sql(), was != null && was.plain(), call);
        },
        done,
        failed);
  }

  /**
   * The one way the console's calls reach the lane. Each call's outcome either reaches the console
   * or, once the console no longer waits for it, the app's notices: never neither ({@link
   * Delivery}). Once the outcome is taken, the question sees whether what it waits for may go on.
   */
  private <T> Asking through(
      State s,
      String what,
      String sql,
      Lane.Call<T> call,
      Consumer<T> done,
      Consumer<Exception> failed) {
    var delivery = new Delivery(teller, help.template(sql), plain);
    outstanding.add(delivery);
    var asked = lane.ask(
        s.app,
        what,
        Lane.Priority.VIEW,
        link -> {
          T result;
          try {
            result = call.call(link);
          } catch (Exception e) {
            delivery.done(e);
            throw e;
          }
          delivery.done(result);
          return result;
        },
        result -> {
          outstanding.remove(delivery);
          if (delivery.deliver()) {
            done.accept(result);
            settle(s);
          }
        },
        error -> {
          outstanding.remove(delivery);
          if (delivery.deliver()) {
            failed.accept(error);
            settle(s);
          }
        });
    return new Asking(asked, delivery);
  }

  /** A call asked for through {@link #through}: giving it up gives up its outcome's delivery. */
  record Asking(Lane.Asked asked, Delivery delivery) {
    void cancel() {
      asked.cancel(); // a call that waits never begins; one that runs is cancelled on the server
      delivery.giveUp();
    }
  }

  /** For a test: whether an outcome is there that the console has not taken. */
  boolean outcomeWaiting() {
    return outstanding.stream().anyMatch(Delivery::waiting);
  }

  static final String SESSION_ENDED = "As its session ended, giving up its rest failed: ";

  /**
   * Whether the statement is a plain read, as {@link Reads#plain} classifies it from its tokens.
   * Only ever conservative: a statement taken for a change that is none costs a needless caution.
   */
  static boolean reads(String sql, Provider provider) {
    return Reads.plain(sql, provider);
  }

  // The database that the shell's use switched the session to, or null for any other statement.
  private String used(State s, String sql, Portion portion) {
    var profile = s.profile(id);
    if (profile == null
        || !(Language.of(profile.provider()) instanceof Language.Shell)
        || failure(portion) != null
        || parsed == null
        || !parsed.statement().equals(sql)) {
      return null;
    }
    return parsed.use();
  }

  // A statement that ends the transaction when it ends well, as Commit and Rollback do; a ROLLBACK
  // TO a savepoint does not.
  private static final Pattern ENDS = Pattern.compile(
      "\\s*(COMMIT|END|ABORT|ROLLBACK)\\b(?!.*\\bTO\\b).*",
      Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

  // A statement that commits the transaction when it ends well, as Commit does.
  private static final Pattern COMMITS =
      Pattern.compile("\\s*(COMMIT|END)\\b.*", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

  /**
   * Whether the statement, typed, ends the transaction as Commit and Rollback do, so that one the
   * server begins after it, as with chained completion, holds nothing.
   */
  static boolean ends(String sql) {
    return ENDS.matcher(sql).matches();
  }

  /**
   * The read whose rows went on stops showing more; the next call on the session gives it up
   * ({@link #ask}). The rows read of it stay.
   */
  private void leave() {
    leave(CutReason.LEFT);
  }

  private void leave(CutReason reason) {
    idleReads++;
    stopEstimate();
    if (reading != null && reading.more) {
      reading.more = false;
      reading.cut = true;
      reading.cutReason = reason;
    }
    reading = null;
  }

  private void stopEstimate() {
    if (estimating != null) {
      estimating.cancel();
      estimating = null;
    }
  }

  private void stopExplain() {
    if (explaining != null) {
      explaining.cancel();
      explaining = null;
    }
  }

  /** Whether Stop reading is offered for {@code o}: its cursor is open and nothing runs. */
  boolean canStopReading(State s, Output o) {
    return o == reading
        && o.more
        && work() == null
        && confirming == null
        && lane != null
        && s.guard.locked(this) == null
        && asked(s) == null;
  }

  /** Stop reading: gives up the open read on the session's lane without closing the session. */
  void stopReading(State s) {
    s.acted();
    if (reading == null || !canStopReading(s, reading) || preview != null) {
      return;
    }
    giveUp(s, CutReason.STOPPED);
  }

  /** After a portion left a read open: gives it up at the row limit, else watches it for idle. */
  private void afterPortion(State s) {
    if (reading == null || !reading.more || work() != null || lane == null) {
      return;
    }
    if (reading.rows.size() >= kept) {
      if (confirming == null && gate(s, null)) {
        giveUp(s, CutReason.LIMIT);
      } else {
        watchIdle(s);
      }
      return;
    }
    watchIdle(s);
  }

  /** Gives up the open read on its own once no portion has been read for {@link #idleSeconds}. */
  private void watchIdle(State s) {
    var target = reading;
    int at = ++idleReads;
    s.app.after(idleSeconds, () -> {
      if (idleReads != at
          || reading != target
          || target == null
          || !target.more
          || work() != null
          || lane == null) {
        return;
      }
      if (confirming != null || !gate(s, null)) {
        watchIdle(s);
        return;
      }
      giveUp(s, target.rows.size() >= kept ? CutReason.LIMIT : CutReason.IDLE);
    });
  }

  /**
   * Gives up the open read on the session's lane through {@link #ask}, leaving the loaded rows
   * marked partial with {@code reason} and keeping the session open where the give-up allows.
   */
  private void giveUp(State s, CutReason reason) {
    giveUp(s, reason, null, () -> {});
  }

  /**
   * As {@link #giveUp(State, CutReason)}, and then, where it ended well, {@code then}; where it
   * failed, the statement {@code waiting} for it, if any, says it did not run.
   */
  private void giveUp(State s, CutReason reason, String waiting, Runnable then) {
    var target = reading;
    if (target == null || !target.more || lane == null) {
      return;
    }
    var sql = running;
    leave(reason);
    help.updateDetail(sql, rows(target.rows.size(), documents(s)));
    writes = new AtomicBoolean(false);
    plain = true;
    starts++;
    stoppable = false;
    activity = new Running(ask(
        s,
        "stop reading",
        null,
        link -> null,
        _ -> {
          activity = new Idle();
          then.run();
        },
        error -> {
          activity = new Idle();
          if (waiting != null) {
            failed(s, waiting, error);
            return;
          }
          queue.clear(); // nothing that waited for it runs
          if (error instanceof Session.GaveUp g) {
            if (g.failure.kind() == Failure.Kind.CONNECTION_LOST) {
              closeSession();
            }
          } else if (lost(error)) {
            closeSession();
          }
        }));
  }

  private void ran(State s, String sql, String on, Session.Ran ran) {
    var portion = ran.portion();
    var used = used(s, sql, portion);
    if (used != null) {
      database = used; // the shell's use: the console runs on there from now on
      if (queryId == null) {
        s.keeping.edited();
      }
    }
    var failure = failure(portion);
    remember(s, outcomeOf(portion), portion.elapsed());
    applied = true; // it was sent, after the session's mode was made sure of
    statements++;
    took = took.plus(portion.elapsed());
    var before = outputs.size();
    learn(portion, ran.lazy());
    follow(portion.autoCommit());
    if (changes() && failure == null && ends(sql)) {
      empty = true; // what is open after a typed COMMIT or ROLLBACK, the server began by itself
    }
    inTransaction = transaction == Transaction.NONE ? 0 : inTransaction + 1;
    take(s, sql, portion, ran.dropped());
    if (before < outputs.size()) {
      shown = outputs.get(before);
    }
    heard(failure == null ? Level.RAN : Level.ERROR, sql, portion.elapsed(), outcome(portion));
    tookLong(s, portion.elapsed());
    messages(portion);
    if (incomplete(portion)) {
      partly(s, sql);
      log.add(new Logged(Level.ERROR, briefOf(sql), null, PARTLY));
    }
    if (failure != null) {
      queue.clear();
      failedRun = true;
      notDone(s, sql);
      if (changes() && failure.kind() == Failure.Kind.CONNECTION_LOST) {
        doubt(sql, "the connection was lost while it ran");
      }
      if (failure.kind() != Failure.Kind.CANCELLED && !explainRun) {
        help.recorded(sql, true, portion.elapsed(), markerDetail(portion, documents(s)));
      }
      help.failed(sql, failure, provider(s), words(failure.message()));
      fail(s, portion);
      if (before == outputs.size()) {
        shown = null; // nothing but the error: Messages says what ran
      }
    } else if (!explainRun) { // the plan is no outcome of the statement
      help.recorded(sql, false, portion.elapsed(), markerDetail(portion, documents(s)));
    }
    if (transaction == Transaction.UNKNOWN && !portion.more() && lane != null) {
      check(s);
    }
    next(s);
    afterPortion(s);
    if (ran.lazy() && portion.more()) {
      estimate(s, sql, on);
    }
  }

  /**
   * Asks the planner for the open lazy read's row estimate on the estimates' connection, beside
   * the read: never before it, with no question, and silent where no estimate comes back.
   */
  private void estimate(State s, String sql, String on) {
    var target = reading;
    var provider = provider(s);
    if (closed
        || target == null
        || !target.more
        || provider == null
        || !Language.of(provider).estimates()) {
      return;
    }
    var planner = s.catalog.planner(s, id, on);
    if (planner == null) {
      return;
    }
    stopEstimate();
    // An estimate that fails, is withheld or comes after the read was left shows nothing.
    estimating = planner.ask(
        s.app,
        "estimate a read",
        Lane.Priority.COUNT,
        link -> link.estimate(on, sql),
        rows -> {
          if (target == reading) {
            target.estimated = rows.orElse(0);
          }
        },
        _ -> {});
  }

  /** A statement not sent: the console says why, and takes what the session has. */
  private void notRun(State s, String sql, Session.NotRun e) {
    queue.clear();
    problem = new Problem(
        NOT_RUN,
        e.unverifiable
            ? "It was not sent, as Manual cannot be made sure of on this connection."
            : e.getMessage());
    log.add(new Logged(Level.ERROR, briefOf(sql), null, NOT_RUN));
    knew(e.status);
    if (e.unverifiable) {
      unavailable = UNVERIFIABLE;
      mode = Mode.AUTO;
    }
    s.guard.drop(this);
  }

  /**
   * Commit's or Rollback's call ended: the results tabs stay as they were. It says Committed or
   * Rolled back only where the server answered so, and Rolled back only where nothing of the
   * session's is in doubt; a connection lost during a COMMIT leaves its outcome in doubt. A way
   * out that waited for it goes on only where it succeeded.
   */
  private void ended(State s, String sql, Session.Ended ended) {
    var portion = ended.portion();
    if (portion == null) { // a COMMIT not sent: nothing it could commit was open
      notCommitted(s, sql, ended.before());
      return;
    }
    var failure = failure(portion);
    boolean partly = incomplete(portion);
    var done = endedAs(sql, portion, partly);
    heard(
        failure == null ? Level.RAN : Level.ERROR,
        sql,
        portion.elapsed(),
        failure == null ? done : outcome(portion));
    // Its warnings came as notices, which Messages shows too ({@link #noticed}).
    endFailed = failure != null && Session.lost(portion) == null;
    if (failure == null) {
      learn(portion, false);
      follow(portion.autoCommit());
      // What is open now the server began by itself, as with MySQL's completion_type=1.
      empty = true;
      inTransaction = 0;
      say(s, done);
      if (partly) {
        partly(s, sql);
      }
    } else {
      unended(s, sql, portion, failure);
    }
    if (transaction == Transaction.UNKNOWN && lane != null) {
      check(s);
    }
  }

  /** A COMMIT not sent, as the server did not say that a transaction is open: it says why. */
  private void notCommitted(State s, String sql, Transaction before) {
    knew(new Status(before, null));
    var why = switch (before) {
      case FAILED -> "The transaction failed: the server takes nothing more in it but a rollback.";
      case NONE ->
        "No transaction was open: the server ended it before, as it does after a deadlock.";
      default -> "The server did not say that a transaction is open.";
    };
    problem = new Problem("Not committed", why);
    notDone(s, sql);
    log.add(new Logged(Level.WARNING, sql, null, "Not committed"));
    s.guard.drop(this);
  }

  /** A statement that ran long asks for its window's attention, which the user may have left. */
  private void tookLong(State s, Duration elapsed) {
    if (elapsed.compareTo(Taskbar.LONG) >= 0) {
      Taskbar.attention(s, this);
    }
  }

  /**
   * A Commit or a typed COMMIT that did not commit asks for its window's attention, which the user
   * may have left.
   */
  private void notDone(State s, String sql) {
    if (COMMITS.matcher(sql).matches()) {
      Taskbar.attention(s, this);
    }
  }

  /** What Commit's or Rollback's statement did, as Messages and the status line say it. */
  private String endedAs(String sql, Portion portion, boolean partly) {
    boolean warned = !portion.messages().isEmpty();
    if (sql.equals(COMMIT)) {
      return warned ? "Committed, with warnings" : "Committed";
    }
    if (partly) {
      return PARTLY;
    }
    if (doubt != null) {
      return "ROLLBACK ran; what is in doubt still is";
    }
    return warned ? "Rolled back, with warnings" : "Rolled back";
  }

  /**
   * Commit's or Rollback's statement failed: a COMMIT that lost its connection is in doubt, a
   * ROLLBACK that lost it is what the server does anyway, and any other failure is said.
   */
  private void unended(State s, String sql, Portion portion, Failure failure) {
    notDone(s, sql);
    if (failure.kind() == Failure.Kind.CONNECTION_LOST && sql.equals(COMMIT)) {
      doubt(sql, "the connection was lost while it committed");
      closeSession();
    } else if (failure.kind() == Failure.Kind.CONNECTION_LOST) {
      problem = new Problem(
          DISCONNECTED,
          "The connection was lost while it rolled back: the server rolls back what was not"
              + " committed.");
      s.guard.drop(this);
      closeSession();
    } else {
      learn(portion, false);
      fail(s, portion);
    }
  }

  // MariaDB's and MySQL's warning that changes to tables outside transactions, as MyISAM ones,
  // could not be rolled back: ER_WARNING_NOT_COMPLETE_ROLLBACK.
  static final int NOT_ROLLED_BACK = 1196;

  /** Whether the server said that a rollback, typed or Rollback's, left changes in place. */
  private static boolean incomplete(Portion portion) {
    return portion.messages().stream().anyMatch(m -> m.code() == NOT_ROLLED_BACK);
  }

  static final String PARTLY = "Rolled back in part";

  /**
   * A rollback left changes in place: the results area says so until the next run, and an act
   * that waited on it does not go on, as its outcome is not what was asked.
   */
  private void partly(State s, String sql) {
    s.guard.drop(this);
    problem = new Problem(
        PARTLY,
        briefOf(sql) + " could not undo everything: changes to tables that keep no transactions,"
            + " such as MyISAM ones, stay as they were made. Check those tables.");
  }

  /** A notice about this console's session, which Messages keeps too while the console lives. */
  void noticed(String statement, String what, boolean failure) {
    log.add(new Logged(failure ? Level.ERROR : Level.WARNING, statement, null, what));
  }

  static final String UNSURE = "The outcome is not known";

  /**
   * What may have changed data or the transaction was cut short, given up or lost its connection:
   * whether it took effect is not known, which the console says until the user has read it, and
   * Messages keeps.
   */
  private void doubt(String sql, String why) {
    doubt = briefOf(sql) + ": " + why + ". Whether it took effect is not known; check the data"
        + " before relying on it.";
    log.add(new Logged(Level.ERROR, briefOf(sql), null, "Outcome not known: " + why));
  }

  /**
   * What the portion says of the transaction, which stays UNKNOWN where it does not say; a plain
   * read, which changes nothing, leaves it as it was where it does not say, as while MariaDB's and
   * MySQL's rows are still to come. A lost connection says nothing of it, and the failure says what
   * is gone.
   */
  private void learn(Portion portion, boolean read) {
    if (Session.lost(portion) != null || read && portion.transaction() == Transaction.UNKNOWN) {
      return;
    }
    knew(new Status(portion.transaction(), null));
  }

  /** What the server confirmed of the session: its transaction, and its mode where it says. */
  private void knew(Status status) {
    transaction = status.transaction();
    learned++;
    if (transaction == Transaction.NONE) {
      inTransaction = 0;
      empty = true;
    }
    follow(status.autoCommit());
  }

  /** Follows the session's auto-commit as the server, or pgjdbc, has it, where it says. */
  private void follow(Boolean autoCommit) {
    if (autoCommit == null || !applied) {
      return;
    }
    var now = Mode.of(autoCommit);
    if (now != mode && lane != null) {
      log.add(new Logged(
          Level.WARNING,
          "",
          null,
          "The session's auto-commit is " + (autoCommit ? "on" : "off") + ": the console shows "
              + now.title));
    }
    mode = now;
  }

  /**
   * Asks the server for the transaction and the auto-commit, where a portion did not say; on the
   * lane, before what is asked after it, while the console goes on. Its answer, or its failure, is
   * dropped where something said more since or the session is another; a failure that leaves the
   * connection leaves the transaction unknown.
   */
  private void check(State s) {
    var asked = new Check(lane, ++learned);
    probing = asked;
    probe = ask(
        s,
        "ask for the transaction",
        null, // its answer, or its failure, tells nothing of a statement
        Servers.Link::status,
        now -> probed(asked, now),
        e -> probed(s, asked, e));
  }

  /** The server's answer to the probe, dropped where something said more since. */
  void probed(Check asked, Status now) {
    if (probing == asked) {
      probe = null;
      probing = null;
    }
    if (learned == asked.at() && lane == asked.lane()) {
      knew(now);
      if (asked == overtaken) {
        empty = false; // what the statement sent since leaves open is at stake
      }
      if (now.autoCommit() == null) {
        unavailable = UNVERIFIABLE; // the driver cannot say: Manual could not be made sure of
      }
    }
  }

  /**
   * The probe failed: dropped where something said more since; where the connection is gone, as a
   * lost one; else the transaction is unknown, and the connection stays.
   */
  void probed(State s, Check asked, Exception error) {
    if (probing == asked) {
      probe = null;
      probing = null;
    }
    if (learned != asked.at() || lane != asked.lane() || error instanceof InterruptedException) {
      return;
    }
    if (lost(error) || error instanceof Session.GaveUp) {
      failed(s, "Transaction", error);
    } else {
      transaction = Transaction.UNKNOWN;
      learned++;
      log.add(new Logged(
          Level.WARNING,
          "",
          null,
          words(
              "The server did not say whether a transaction is open: " + State.messageOf(error))));
    }
  }

  /** Puts the portion's results in tabs: rows from a position on go on with the result before. */
  private void take(State s, String sql, Portion portion, List<Long> dropped) {
    var all = portion.results();
    for (int i = 0; i < all.size(); i++) {
      var result = all.get(i);
      switch (result) {
        case Result.Rows r
        when r.from() > 0 && reading != null -> {
          reading.rows.addAll(r.rows());
          reading.documents.addAll(r.documents());
          // The last rows may take the place of the loading row, at the same count.
          reading.find.refresh();
        }
        case Result.Rows r -> {
          detectManualExplain(s, reading);
          finished();
          boolean ofDocuments = documents(s);
          boolean explains = ofDocuments && parsed != null && parsed.explains();
          var output = new Output(
              ++results, sql, r.fields(), 0, ofDocuments, initialView(ofDocuments, explains));
          output.shown = help.template(sql);
          output.provider = provider(s);
          output.rows.addAll(r.rows());
          output.documents.addAll(r.documents());
          if (explains && !r.documents().isEmpty()) {
            output.explained = PlanSummary.of(r.documents().getFirst()).orElse(null);
          }
          output.dropped = dropped == null ? 0 : dropped.get(i);
          outputs.add(output);
          reading = output;
          ResultEdits.check(s, this, output);
        }
        case Result.Count(var count) -> {
          detectManualExplain(s, reading);
          finished();
          var changed =
              new Output(++results, sql, null, count, false, DocumentPresentation.Mode.GRID);
          changed.shown = help.template(sql);
          outputs.add(changed);
        }
        case Failure _ -> {
          // no tab: the failure is said where the portion is taken, through failure(portion)
        }
      }
    }
    if (portion.more() && reading != null) {
      reading.more = true;
    } else {
      detectManualExplain(s, reading);
      finished();
      open = null; // over: nothing is left to close
    }
  }

  // How a result shows first: documents as the setting says, an explain's reply whole, as JSON,
  // below its summary, and rows in the grid.
  private DocumentPresentation.Mode initialView(boolean ofDocuments, boolean explains) {
    if (explains) {
      return DocumentPresentation.Mode.JSON;
    }
    return ofDocuments ? DocumentPresentation.of(firstView) : DocumentPresentation.Mode.GRID;
  }

  /**
   * Upgrades a single-column result of a manually executed {@code EXPLAIN} (or MariaDB {@code
   * ANALYZE}) statement into the interactive {@link PlanView}. Multi-column tabular {@code EXPLAIN}
   * results keep their grid.
   */
  private void detectManualExplain(State s, Output output) {
    if (output == null
        || output.ofDocuments
        || output.plan != null
        || output.fields == null
        || output.fields.size() != 1
        || output.rows.isEmpty()) {
      return;
    }
    var provider = provider(s);
    if (provider != null && Explain.isExplain(output.statement, provider)) {
      output.plan = Explain.parse(output.rows).orElse(null);
    }
  }

  /** Whether the next rows of the result are being read. */
  boolean readsOn(Output o) {
    return o == reading && work() != null;
  }

  /** The result whose rows it read has ended, as another came after it or the statement ended. */
  private void finished() {
    idleReads++;
    stopEstimate();
    if (reading != null) {
      reading.more = false;
      reading = null;
    }
  }

  private void messages(Portion portion) {
    for (var m : portion.messages()) {
      heard(Level.WARNING, null, null, m.text() + Delivery.coded(m));
    }
  }

  /**
   * A line of Messages with what the server said: the one place where its words go into
   * Messages, checked whole for the password.
   */
  private void heard(Level level, String sql, Duration took, String said) {
    log.add(new Logged(level, sql == null ? "" : briefOf(sql), took, words(said)));
  }

  /** What the results area says went wrong, the server's part checked whole for the password. */
  private Problem heard(String title, String said) {
    return new Problem(title, words(said));
  }

  /**
   * The server's failure: the results area says it, a way out that waited gives up so that it is
   * seen, and a lost session is opened anew next.
   */
  private void fail(State s, Portion portion) {
    var f = failure(portion);
    var lost = Session.lost(portion);
    var message = new StringBuilder(f.message());
    if (!f.detail().isEmpty()) {
      message.append('\n').append(f.detail());
    }
    if (!f.hint().isEmpty()) {
      message.append("\nHint: ").append(f.hint());
    }
    // Lost after the statement's own failure, which it shows first.
    boolean after = lost != null && f.kind() != Failure.Kind.CONNECTION_LOST;
    if (after) {
      message.append('\n').append(Delivery.said(lost));
    }
    // What may have changed something leaves it in doubt, not gone; what failed by itself did not.
    var gone = after || lost != null && !changes() ? gone() : null;
    if (gone != null) {
      message.append('\n').append(gone);
    }
    problem = heard(title(f.kind()), message.toString());
    if (doubt == null) {
      s.guard.drop(this);
    }
    if (lost != null) {
      closeSession();
    }
  }

  static final String GONE =
      "The open transaction is gone with the connection: the server rolls back what it did not"
          + " commit.";

  /** What a lost connection took with it of the transaction; null where nothing may have been. */
  private String gone() {
    return switch (transaction) {
      case OPEN, FAILED -> empty ? null : GONE;
      case UNKNOWN ->
        "If a transaction was open, it is gone with the connection: the server rolls back what it"
            + " did not commit.";
      case NONE ->
        mode == Mode.MANUAL
            ? "If the statement began a transaction, it is gone with the connection: the server"
                + " rolls back what it did not commit."
            : null;
    };
  }

  private static String title(Failure.Kind kind) {
    return switch (kind) {
      case INVALID -> "The statement is not valid";
      case CONSTRAINT -> "A constraint was violated";
      case ACCESS_DENIED -> "Access denied";
      case CONNECTION_LOST -> DISCONNECTED;
      case CANCELLED -> CANCELLED_TEXT;
      case TIMEOUT -> "Timed out";
      case OTHER -> "The statement failed";
    };
  }

  /** Whether the failure of a call means the session is gone. */
  private static boolean lost(Exception error) {
    return error instanceof ConnectionException
        || error instanceof IllegalStateException // a lane without a connection
        || error instanceof QueryException e
            && (e.failure() == QueryException.Failure.CONNECTION_LOST
                || e.failure() == QueryException.Failure.ABORTED);
  }

  /**
   * A call failed rather than gave a result. Where the session could not be opened or is gone, it
   * closes; else it stays, and what the call did to the transaction is not known.
   */
  private void failed(State s, String sql, Exception error) {
    queue.clear();
    if (closed || error instanceof InterruptedException) {
      return; // the session closed under it, which says why where it says anything
    }
    if (error instanceof Session.GaveUp g) {
      gaveUp(s, sql, g);
      return;
    }
    var profile = s.profile(id);
    boolean lost = lost(error);
    if (doubt == null) {
      s.guard.drop(this);
    }
    problem = problem(s, profile, error, lost);
    log.add(new Logged(Level.ERROR, briefOf(sql), null, problem.title()));
    if (lost) {
      closeSession();
    } else {
      unsure(s);
    }
  }

  /** What a failed call did to the transaction is not known, where the console has one. */
  private void unsure(State s) {
    if (language(s).transactions()) {
      transaction = Transaction.UNKNOWN;
      learned++;
    }
  }

  /**
   * What was still open could not be given up, so the call was not made: the console stops, and
   * an act that waited too. Where that lost the connection, the session is over.
   */
  private void gaveUp(State s, String sql, Session.GaveUp g) {
    s.guard.drop(this);
    failedRun = true;
    if (g.failure.kind() == Failure.Kind.CONNECTION_LOST) {
      // Ending it lost the connection, or ran past its deadline: the session is over, at once
      // and for good, as with any lost connection; the next run opens another.
      var gone = gone();
      problem = heard(
          DISCONNECTED,
          briefOf(g.sql) + " could not be ended, and the connection was given up: "
              + Delivery.said(g.failure) + (gone == null ? "" : "\n" + gone));
      log.add(new Logged(Level.ERROR, briefOf(sql), null, "Not run: the connection ended"));
      closeSession();
      return;
    }
    // Its notice is the app's already.
    problem = heard(
        NOT_RUN,
        briefOf(g.sql) + " could not be ended, so " + briefOf(sql) + " was not sent and nothing"
            + " more runs: " + Session.giveUpText(g.failure, g.plain));
    log.add(new Logged(Level.ERROR, briefOf(sql), null, NOT_RUN));
    unsure(s);
  }

  /** What the results area says of a call that failed rather than gave a result. */
  private Problem problem(State s, ConnectionProfile profile, Exception error, boolean lost) {
    if (error instanceof ConnectionException e && profile != null) {
      var on = database.isEmpty() ? profile : profile.withDatabase(database);
      return heard(
          Words.title(e.failure()),
          lines(Words.note(e.failure(), on, true, lane.connectTimeout()), e.detail()));
    }
    if (lost) {
      var detail = error instanceof QueryException e ? e.detail() : State.messageOf(error);
      return heard(DISCONNECTED, lines(detail, gone()));
    }
    return heard("The statement could not be run", State.messageOf(error));
  }

  /** Two texts on lines of their own, where either is null or empty the other alone. */
  private static String lines(String first, String second) {
    if (first == null || first.isEmpty()) {
      return second == null ? "" : second;
    }
    return second == null || second.isEmpty() ? first : first + "\n" + second;
  }

  /**
   * The grid built the rows of the result up to {@code last}: near the end of those read, the next
   * portion is read, where its statement has more.
   */
  void want(State s, Output output, int last) {
    if (output != reading
        || !output.more
        || work() != null
        || last < output.rows.size() - 50
        || !gate(s, null)) {
      return; // asked again once the grid builds these rows anew
    }
    if (lane == null || open == null || open.get() == null) {
      leave(); // its statement was given up, or its session ended: no more rows of it
      return;
    }
    int room = kept - output.rows.size();
    if (room <= 0) {
      giveUp(s, CutReason.LIMIT);
      return;
    }
    int count = Math.min(PORTION, room);
    var held = open;
    var sql = running;
    idleReads++;
    writes = new AtomicBoolean(false); // only a plain read in Auto, with nothing open, is read so
    plain = true;
    // Not through ask, as the read goes on rather than being given up.
    started(s);
    activity = new Running(through(
        s,
        "read rows",
        sql,
        link -> held.get().next(count),
        portion -> {
          activity = new Idle();
          if (!portion.more()) {
            open = null; // over: nothing is left to give up
          }
          int before = outputs.size();
          take(s, sql, portion, null);
          learn(portion, true);
          follow(portion.autoCommit());
          messages(portion);
          var failure = failure(portion);
          if (failure != null) {
            if (before == outputs.size()) {
              output.cut = true;
            } else if (outputs.getLast().fields != null) {
              outputs.getLast().cut = true;
            }
            heard(Level.ERROR, sql, portion.elapsed(), outcome(portion));
            if (recorded != null) { // the read's own entry, as nothing was sent after it
              var was = recorded;
              recorded = new HistoryEntry(
                  was.connection(), was.statement(), was.started(), was.took(), outcomeOf(portion));
              s.keeping.ranAgain(was, recorded);
            }
            if (failure.kind() != Failure.Kind.CANCELLED) {
              help.recorded(sql, true, portion.elapsed(), rows(output.rows.size(), documents(s)));
            }
            // Where the server says, also in its later rows.
            help.failed(sql, failure, provider(s), words(failure.message()));
            fail(s, portion);
          } else {
            afterPortion(s);
            help.updateDetail(
                sql, rows(output.rows.size(), documents(s)) + (output.more ? " so far" : ""));
            if (before < outputs.size()) {
              // Results after the rows: what the statement gave next.
              heard(Level.RAN, sql, portion.elapsed(), outcome(portion));
            }
          }
          tookLong(s, portion.elapsed());
          if (transaction == Transaction.UNKNOWN && !portion.more() && lane != null) {
            check(s);
          }
        },
        error -> {
          activity = new Idle();
          leave();
          failed(s, sql, error);
        }));
  }

  /**
   * Cancel: what runs is cancelled on the server; the rows read stay, nothing more runs, and the
   * server is asked what the cancel left of the transaction. Commit, Rollback and a switch of
   * auto-commit run to their end: cut short, their outcome would not be known. A statement that is
   * not a plain read may be cancelled, as a long one must stay stoppable: what it did is then in
   * doubt until the user has read that.
   */
  void cancel(State s) {
    if (confirming != null) {
      decline();
      return;
    }
    if (explaining() && !working()) {
      explainWaiting = null;
      explainOn = null;
      stopExplain();
      say(s, CANCELLED_TEXT);
      return;
    }
    switch (activity) {
      case Waiting _ -> {
        activity = new Idle();
        queue.clear();
        say(s, NOT_RUN);
        return;
      }
      case Idle _, Stranded _ -> {
        return; // nothing runs
      }
      case Running _ -> {
        if (firm != null) {
          return; // nothing stops what runs
        }
      }
    }
    stop();
    queue.clear();
    leave(); // the statement may have finished its portion, which then never arrives
    if (switching != null) {
      // Whether a switch cut short took effect cannot be known: the next run connects anew, to the
      // database the tab names. Nothing was at stake, as it asked first.
      switching = null;
      closeSession();
    }
    cancelled = true;
    log.add(new Logged(Level.WARNING, briefOf(running), null, CANCELLED_TEXT));
    // Not where it was never sent, as one cancelled while the session opened.
    if (changes() && sent.get() != null) {
      doubt(running, "it was cancelled");
    }
    if (lane != null) {
      check(s);
    }
  }

  /** Why the console may start nothing now: the act that holds its connection; or null. */
  private String locked(State s) {
    var why = s.guard.locked(this);
    if (why != null) {
      say(s, why + ": nothing runs until that is done");
    }
    return why;
  }

  /**
   * Switches the database: on the open connection where the server can, else the session closes
   * and the next run opens one to it. Asks first where something is at stake.
   */
  void use(State s, String name) {
    if (busy() || preview != null || name.equals(database) || locked(s) != null) {
      return;
    }
    var profile = s.profile(id);
    if (profile == null) {
      return;
    }
    if (s.guard.asks(
        s,
        new Guard.Act("switch the database to " + name, this),
        "it switches to " + (name.isEmpty() ? "no database" : name),
        List.of(this),
        () -> use(s, name))) {
      return;
    }
    chosen = true;
    var version = s.catalog.version(id);
    if (lane == null) {
      database = name; // the next session opens on it
      if (queryId == null) {
        s.keeping.edited();
      }
      return;
    }
    if (version == null
        || profile.provider().supports(Capability.CONNECTION_PER_DATABASE, version)) {
      closeSession();
      database = name;
      if (queryId == null) {
        s.keeping.edited();
      }
      return;
    }
    leave();
    switching = name;
    var switched = "Database " + name; // what Messages names the switch by
    running = switched;
    writes = new AtomicBoolean(true);
    plain = false;
    sent = new AtomicReference<>(); // no statement of the user's
    started(s);
    activity = new Running(ask(
        s,
        "switch the database",
        link -> {
          link.use(name);
          return name;
        },
        done -> {
          activity = new Idle();
          switching = null;
          database = done;
          if (queryId == null) {
            s.keeping.edited();
          }
          log.add(new Logged(Level.RAN, switched, null, "Switched"));
        },
        error -> {
          activity = new Idle();
          switching = null;
          failed(s, switched, error);
        }));
  }

  /**
   * Gives up the work and its call on the lane, which core turns into a cancel on the server where
   * it runs. The call is cancelled itself, as a work cancelled before it began to wait for it would
   * leave it to run.
   */
  private void stop() {
    stop(new Outcome.Cancelled());
  }

  /** As {@link #stop()}, a statement that has no outcome yet ending in the history as given. */
  private void stop(Outcome otherwise) {
    var work = work();
    if (recording != null && teller != null) { // none comes from here on
      switch (work.delivery().untaken()) {
        case Session.Ran r -> // it ran to its end before the cancel
          remember(teller.state(), outcomeOf(r.portion()), r.portion().elapsed());
        case Session.TooMany _ -> recording = null; // not sent, as in run's own outcome
        case Session.NotRun _ -> recording = null;
        case Session.GaveUp _ -> recording = null;
        case null, default -> remember(teller.state(), otherwise, null);
      }
    }
    work.cancel(); // its outcome, if the lane has it already, becomes a notice
    outstanding.remove(work.delivery());
    activity = new Idle();
    firm = null;
  }

  /**
   * The console's session ends: the tree's connection was disconnected, its profile changed, or
   * the tab closed. Every way there asked first where something was at stake, or was told plainly
   * what going on costs; where a way did not, the console says what that cost.
   */
  void end() {
    boolean stake = transactionAtStake();
    if (work() != null) {
      stop();
    }
    preview = null;
    targets.close();
    outputs.forEach(Output::stop);
    queue.clear();
    activity = new Idle();
    switching = null;
    confirming = null;
    if (stake) {
      problem = new Problem(
          "The connection ended",
          "The console's connection ended while something was at stake: the server rolls back"
              + " what it did not commit.");
      log.add(new Logged(Level.WARNING, "", null, "The connection ended"));
    }
    closeSession();
  }

  private void closeSession() {
    if (work() != null) {
      // A call behind the one that lost the session, as a probe: it ends with the session, its
      // statement in the history as any whose connection was lost.
      stop(problem == null ? new Outcome.Failed(DISCONNECTED) : outcomeOf(problem));
    }
    switching = null; // a switch cut short: the next session opens on the database shown
    createdTemporaryTable = false;
    sessionLive = null;
    transaction = Transaction.NONE;
    inTransaction = 0;
    empty = true;
    firm = null;
    learned++;
    unavailable = null; // a new session, perhaps with another driver, says it anew
    applied = false;
    if (probe != null) {
      probe.cancel();
      probe = null;
      probing = null;
    }
    endFailed = false;
    // What the session still owes the console it owes the app now.
    outstanding.forEach(Delivery::giveUp);
    outstanding.clear();
    open = null; // closed with the connection
    leave();
    if (lane != null) {
      // Interrupts what runs, which core cancels, gives up what is still open, as a read whose
      // rest was not read, and closes the connection, each within a bound. What that says goes
      // to the app's notices. The app counts the session until it has, which a background work
      // waits for, so that Exit can wait for it as for any work.
      var left = openSql;
      openSql = new AtomicReference<>();
      var tell = teller;
      var reported = new CompletableFuture<Void>();
      lane.close(ended -> {
        try {
          var was = left.get();
          Session.told(
              ended,
              was == null ? null : was.sql(),
              was != null && was.plain(),
              SESSION_ENDED,
              tell);
        } finally {
          tell.wipe();
          reported.complete(null);
        }
      });
      var state = tell.state();
      state.closing();
      tell.app()
          .background(
              "close a console's session", reported::get, _ -> state.closed(), _ -> state.closed());
      lane = null;
    }
    quoting = null;
    driver = null;
    if (password != null) {
      Arrays.fill(password, '\0');
      password = null;
    }
  }

  @Override
  public void close() {
    closed = true;
    stopExplain();
    help.close();
    end();
  }

  /** Whether the call under way is read whole or may change data or the transaction. */
  boolean writes() {
    return writes.get();
  }

  /** Whether the call under way may change data or the transaction beyond a plain read. */
  boolean changes() {
    return writes() && !plain;
  }

  /** Whether an explicit Explain is currently waiting for a connection or running on the server. */
  boolean explaining() {
    return explaining != null || explainWaiting != null;
  }

  /** Whether an explicit Explain is waiting for the connection to open first. */
  boolean explainWaiting() {
    return explainWaiting != null;
  }

  /** Whether Explain can be triggered right now in this console. */
  boolean canExplain(State s) {
    return !definition && !firm() && !working() && !explaining() && s.guard.locked(this) == null;
  }

  /** Whether something runs or waits to. */
  boolean busy() {
    return working() || confirming != null;
  }

  /** Whether something runs or waits for its connection, as a spinner shows: not a question. */
  boolean working() {
    return switch (activity) {
      case Idle _, Stranded _ -> false;
      case Waiting _, Running _ -> true;
    };
  }

  /** The call under way on the session, or null. */
  Asking work() {
    return switch (activity) {
      case Idle _, Waiting _, Stranded _ -> null;
      case Running(var work) -> work;
    };
  }

  /** Whether Commit, Rollback or a switch of auto-commit runs, which nothing stops. */
  boolean firm() {
    return firm != null;
  }

  /**
   * Whether the question about what may be open waits for the call under way, which no Rollback
   * may come between: Commit, Rollback or a switch of auto-commit, or a call that may change data.
   */
  boolean waits() {
    return firm != null || work() != null && changes();
  }

  /** Whether the session is open. */
  boolean connected() {
    return lane != null;
  }

  /**
   * Whether the console's transaction or session is at stake, without pending grid edits: an
   * outcome in doubt until the user has read it; on its session, a call that may change data or the
   * transaction for as long as it runs; a question to the server; or a transaction the server did
   * not say is closed and that a statement which may have changed something ran in.
   */
  boolean transactionAtStake() {
    if (doubt != null) {
      return true; // until the user has read it
    }
    if (lane == null) {
      return false;
    }
    // A read of the shell's, also one read whole, holds no transaction.
    boolean shellRead = plain && parsed != null;
    if (work() != null && writes() && !shellRead || probe != null) {
      return true;
    }
    return switch (transaction) {
      case NONE -> false;
      case OPEN, FAILED -> !empty;
      case UNKNOWN -> true;
    };
  }

  /** Whether any result tab holds uncommitted cell edits. */
  boolean hasPendingChanges() {
    return pendingChanges(false) > 0;
  }

  /** Whether any unpinned result tab holds uncommitted cell edits. */
  boolean hasUnpinnedPendingChanges() {
    return pendingChanges(true) > 0;
  }

  /** Number of pending row edits across all (or only unpinned) result tabs. */
  int pendingChanges(boolean unpinnedOnly) {
    int total = 0;
    for (var o : outputs) {
      if (!unpinnedOnly || !o.pinned) {
        total += o.edits.pendingCount(o);
      }
    }
    return total;
  }

  /** Whether any result tab has a commit write in flight on the write lane. */
  boolean writingChanges() {
    return writingChanges(false);
  }

  boolean writingChanges(boolean unpinnedOnly) {
    for (var o : outputs) {
      if ((!unpinnedOnly || !o.pinned) && o.edits.writing != null) {
        return true;
      }
    }
    return false;
  }

  /**
   * Whether something is at stake on the console, the one test of every way out, the questions and
   * the tab's mark: a transaction or outcome in doubt, pending result edits, or a commit in flight.
   */
  boolean atStake() {
    return transactionAtStake() || hasPendingChanges() || writingChanges();
  }

  @Override
  public UUID connectionId() {
    return id;
  }

  @Override
  public Guard.Guarded guarded() {
    return this;
  }

  @Override
  public boolean owns(ResultEdits.Target target) {
    return target instanceof Output o && outputs.contains(o);
  }

  @Override
  public ResultEdits.Preview preview() {
    return preview;
  }

  @Override
  public void preview(ResultEdits.Preview next) {
    preview = next;
  }

  @Override
  public String committedHint() {
    return ResultEdits.COMMITTED_HINT;
  }

  @Override
  public String connectionChangedReason(State s) {
    return s.catalog.connected(id) ? ResultEdits.CONNECTION_CHANGED : ResultEdits.NOT_CONNECTED;
  }

  @Override
  public boolean askBeforeCommit(State s, ResultEdits.Target target, Runnable then) {
    return s.guard.asks(
        s,
        new Guard.Act("commit-changes", target),
        "the changes are committed",
        List.of(this),
        then,
        Guard.Scope.TRANSACTION);
  }

  @Override
  public void onLogged(Level level, String statement, String text) {
    log.add(new Logged(level, statement, null, text));
  }

  /** Whether something within {@code scope} is at stake on this console. */
  @Override
  public boolean atStake(Guard.Scope scope) {
    return switch (scope) {
      case BOTH -> atStake();
      case TRANSACTION -> transactionAtStake();
      case CHANGES -> hasUnpinnedPendingChanges() || writingChanges(true);
    };
  }

  /** Whether Commit is offered: only where the server said that a transaction is open. */
  boolean canCommit() {
    return work() == null && probe == null && transaction == Transaction.OPEN && !empty;
  }

  /**
   * Whether Rollback is offered: the safe way out wherever something may be open on the session,
   * also while the server is asked. Pending result grid edits do not enable Rollback.
   */
  boolean canRollback() {
    return work() == null && lane != null && transactionAtStake();
  }

  /**
   * Whether Rollback is offered now: in Manual, or where a transaction may be open. In Auto with
   * nothing open, off: no Rollback could say what it undid.
   */
  boolean rollbackOffered() {
    return (mode == Mode.MANUAL || transaction != Transaction.NONE) && canRollback();
  }

  /** Auto or Manual; asks first where something is at stake. */
  void switchMode(State s, Mode mode) {
    if (busy() || preview != null || mode == this.mode || locked(s) != null) {
      return;
    }
    if (mode == Mode.MANUAL && unavailable != null) {
      say(s, unavailable);
      return;
    }
    var before = "it switches to " + mode.title;
    var act = new Guard.Act("switch to " + mode, this);
    if (s.guard.asks(s, act, before, List.of(this), () -> switchMode(s, mode))) {
      return;
    }
    if (lane == null) {
      this.mode = mode; // the next session takes it, before any statement of the user's
      return;
    }
    boolean wasEmpty = empty;
    watchFirm(s);
    writes = new AtomicBoolean(true);
    plain = false;
    running = AUTO_COMMIT;
    activity = new Running(ask(
        s,
        "switch auto-commit",
        link -> Session.setMode(link, mode == Mode.MANUAL, wasEmpty),
        switched -> {
          activity = new Idle();
          firm = null;
          applied |= switched.done();
          knew(switched.now());
          empty = wasEmpty || transaction == Transaction.NONE;
          if (switched.now().autoCommit() == null) {
            unavailable = UNVERIFIABLE;
            say(s, UNVERIFIABLE);
          } else if (switched.done()) {
            applied = true;
            log.add(new Logged(
                Level.RAN, AUTO_COMMIT, null, mode == Mode.AUTO ? "Turned on" : "Turned off"));
          } else {
            // The server had one open after all.
            s.guard.asks(s, act, before, List.of(this), () -> switchMode(s, mode));
          }
        },
        error -> {
          activity = new Idle();
          firm = null;
          failed(s, AUTO_COMMIT, error);
        }));
  }

  /** Commit: as the statement COMMIT, on the session's lane, where the server said one is open. */
  void commitTransaction(State s) {
    if (canCommit() && locked(s) == null) {
      end(s, COMMIT);
    }
  }

  /** Rollback: as the statement ROLLBACK. */
  void rollBackTransaction(State s) {
    if (canRollback() && locked(s) == null) {
      end(s, ROLLBACK);
    }
  }

  private void end(State s, String sql) {
    leave();
    queue.clear();
    problem = null;
    watchFirm(s);
    writes = new AtomicBoolean(true);
    plain = false;
    running = sql;
    var tell = teller;
    activity = new Running(ask(
        s,
        sql.equals(COMMIT) ? "commit" : "roll back",
        link -> Session.finish(link, sql, tell),
        ended -> {
          activity = new Idle();
          firm = null;
          ended(s, sql, ended);
        },
        error -> {
          activity = new Idle();
          firm = null;
          failed(s, sql, error);
          notDone(s, sql);
          endFailed = lane != null; // it failed, and the connection is still there
        }));
  }

  /**
   * Commit, Rollback or a switch of auto-commit runs to its end, which nothing stops; once it has
   * not answered for {@link #FIRM_SECONDS}, the question offers to end the connection instead.
   */
  private void watchFirm(State s) {
    int at = ++firms;
    firm = new Firm(false);
    s.app.after(FIRM_SECONDS, () -> {
      if (firm != null && firms == at) {
        firm = new Firm(true);
      }
    });
  }

  static final double FIRM_SECONDS = 10;

  /**
   * A run, a read of further rows or a switch of the database starts: Run turns into Cancel once it
   * has lasted {@link #STOP_AFTER}, not at once, so that a quick second press meant as Run again
   * does not cancel the run it started.
   */
  private void started(State s) {
    if (working() || explaining()) {
      return;
    }
    int at = ++starts;
    stoppable = false;
    s.app.after(STOP_AFTER, () -> stoppable = starts == at);
  }

  static final double STOP_AFTER = 0.5;

  /** Whether Run shows Cancel in its place: work that Cancel stops has run for a while. */
  boolean stoppable() {
    return stoppable && (working() || explaining()) && !firm();
  }

  /** The act that waits for this console's question, or null. */
  Guard.Pending.Question asked(State s) {
    return s.guard.pending instanceof Guard.Pending.Question question && question.tab() == this
        ? question
        : null;
  }

  /**
   * The question's answer. Commit or Rollback run, and the act goes on once nothing is at stake any
   * more, only where they succeeded; a Rollback while a plain read runs cancels it first, and none
   * is offered while anything else runs. Go on ends the session at once, as the question said,
   * and goes on. Continue goes on past an outcome in doubt, which the user has read. Cancel, null,
   * gives the act up.
   */
  void answer(State s, String choice) {
    var asked = asked(s);
    if (asked == null) {
      return;
    }
    if (choice == null) {
      s.guard.pending = null;
      return;
    }
    switch (choice) {
      case DISCARD -> discardChanges(asked.scope() == Guard.Scope.CHANGES);
      case CONTINUE -> {
        s.guard.pending = null;
        doubt = null;
        asked.then().run();
        return;
      }
      case STOP_WRITES -> {
        // The changes stay, and the question goes on to them and to the transaction.
        boolean unpinnedOnly = asked.scope() == Guard.Scope.CHANGES;
        for (var o : outputs) {
          if ((!unpinnedOnly || !o.pinned) && o.edits.writing != null) {
            ResultEdits.cancelWrite(s, this, o);
          }
        }
      }
      case GO_ON -> {
        s.guard.pending = null;
        var cut = help.template(running);
        if (teller != null) {
          teller.tell(cut, WENT_ON, true); // the app keeps it, whatever becomes of the console
        }
        end();
        asked.then().run();
        return;
      }
      case COMMIT -> commitTransaction(s);
      case ROLLBACK -> {
        if (waits()) {
          return;
        }
        if (work() != null) {
          stop();
          queue.clear();
          leave();
          cancelled = true;
          log.add(new Logged(Level.WARNING, briefOf(running), null, CANCELLED_TEXT));
        }
        if (lane != null) {
          end(s, ROLLBACK);
        }
      }
      default -> throw new IllegalArgumentException(choice);
    }
    settle(s);
  }

  private void discardChanges(boolean unpinnedOnly) {
    for (var o : outputs) {
      if (!unpinnedOnly || !o.pinned) {
        o.edits.discard(o);
        if (preview != null && preview.target == o) {
          preview = null;
        }
      }
    }
  }

  static final String WENT_ON =
      "The connection was ended before this was done, as asked: the server rolls back what was"
          + " not committed, and what this statement did is not known.";

  static final String CONTINUE = "CONTINUE";
  static final String GO_ON = "GO_ON";
  static final String DISCARD = "DISCARD";
  static final String STOP_WRITES = "STOP_WRITES";

  /** Acknowledge: the user has read that an outcome is not known. */
  void acknowledge(State s) {
    doubt = null;
    settle(s);
  }

  /**
   * The act that waited for this console goes on once nothing is at stake any more; after every
   * call's result, and every answer. A failure gives it up before ({@link Guard#drop}).
   */
  private void settle(State s) {
    var asked = asked(s);
    if (asked != null && !atStake(asked.scope())) {
      s.guard.pending = null;
      asked.then().run();
    }
  }

  @Override
  public void settledFromEdit(State s) {
    settle(s);
  }

  /** Says something in the tab's status line, for a while. */
  @Override
  public void say(State s, String text) {
    said = text;
    int told = ++says;
    s.app.after(State.MESSAGE_SECONDS, () -> {
      if (says == told) {
        said = null;
      }
    });
  }

  /** The server's words, withheld where they hold the password. */
  private String words(String words) {
    if (words != null && boundSecrets.stream().anyMatch(words::contains)) {
      return ConnectionException.WITHHELD;
    }
    return words(password, words);
  }

  /** The server's words, or that they were withheld where they hold the password. */
  static String words(char[] password, String words) {
    return password == null || Probe.contains(words, password)
        ? ConnectionException.WITHHELD
        : words;
  }

  /** A statement on one line, cut short, as the editor has it rather than with values bound. */
  String briefOf(String sql) {
    return brief(help.template(sql));
  }

  /** A statement on one line, cut short. */
  static String brief(String sql) {
    var line = sql.strip().replaceAll("\\s+", " ");
    return line.length() <= SHORT ? line : line.substring(0, SHORT - 1) + "…";
  }

  private String markerDetail(Portion portion, boolean documents) {
    var parts = new ArrayList<String>();
    for (var result : portion.results()) {
      switch (result) {
        case Result.Rows r ->
          parts.add(rows(r.rows().size(), documents) + (portion.more() ? " so far" : ""));
        case Result.Count(var count) -> parts.add(rows(count, documents) + CHANGED);
        case Failure _ -> {}
      }
    }
    return String.join(", ", parts);
  }

  private String outcome(Portion portion) {
    var parts = new ArrayList<String>();
    for (var result : portion.results()) {
      switch (result) {
        case Result.Rows r -> parts.add(rows(r.rows().size()) + (portion.more() ? " so far" : ""));
        case Result.Count(var count) -> parts.add(rows(count) + CHANGED);
        case Failure f ->
          parts.add(f.kind() == Failure.Kind.CANCELLED ? CANCELLED_TEXT : f.message());
      }
    }
    return parts.isEmpty() ? "Done" : String.join(", ", parts);
  }

  static String rows(long n) {
    return rows(n, false);
  }

  /** How many rows, or documents, as "1,024 rows". */
  static String rows(long n, boolean documents) {
    var noun = documents ? " document" : " row";
    return String.format(Locale.ROOT, "%,d", n) + noun + (n == 1 ? "" : "s");
  }

  // The view

  /** The statement Control+Enter would run, or null where it would run the selection or none. */
  private Statement target(Language language, Provider provider) {
    if (editor.caret() != editor.anchor()) {
      return null;
    }
    return statements(language, provider).at(editor.caret()).orElse(null);
  }

  /** The text's statements, scanned again only when the text, language or provider changed. */
  Statements statements(Language language, Provider provider) {
    // Each edit hands over a new string, which equals takes as the same at once where it is.
    if (scanned == null
        || !Objects.equals(scannedText, text)
        || scannedProvider != provider
        || !language.equals(scannedLanguage)
        || !Objects.equals(scannedQuoting, quoting)) {
      scanned = quoting != null && provider != null
          ? Statements.of(text, provider, quoting)
          : language.statements(text, provider);
      scannedText = text;
      scannedLanguage = language;
      scannedProvider = provider;
      scannedQuoting = quoting;
    }
    return scanned;
  }

  /** The text's statements for a known provider, scanned again only when text or provider changed. */
  Statements statements(Provider provider) {
    return statements(Language.of(provider), provider);
  }

  /** The database to switch to, for its window's title bar. */
  El databaseSwitch(State s) {
    return ui.database(s);
  }

  /** Auto or Manual, Commit and Rollback, for its window's title bar; none without transactions. */
  List<El> transactionParts(State s) {
    return ui.transaction(s, language(s));
  }

  /** The tab's content: its toolbar, the editor over the results, and its status line. */
  El view(State s, App<State> app) {
    Theme t = Theme.CURRENT.get();
    var provider = provider(s);
    var language = language(s);
    // No title: the tab names the connection or query; the database and the transaction's parts
    // are in the window's title bar.
    El top = ui.toolbar(s);
    El line = ConnectionColors.line(s.color(id));
    El code = editor(s, app, language, provider, line != null);
    El replies = area.view(s, app);
    // A short console gives the chart the editor's space until it closes. Keep the user's split.
    var content = col()
        .grow(1)
        .minSize(0, 0)
        .onResize((_, h) -> shortTab = h < 13 * t.size().control());
    if (shortTab && shown != null && shown.chart.open()) {
      return content.child(replies);
    }
    El panes = Split.split(
            Split.Direction.COLUMN,
            split,
            FIRST_SPLIT,
            p -> split = p,
            code,
            3 * t.size().control(),
            replies,
            4 * t.size().control())
        .grow(1);
    return content.onKey(ui.keys(s)).child(top).child(line).child(panes).child(ui.footer(s));
  }

  private El editor(
      State s, App<State> app, Language language, Provider provider, boolean hasColorLine) {
    Highlighter syntax = provider != null ? Syntax.of(provider, quoting) : Syntax.of(language);
    var at = target(language, provider); // the lines of the statement Control+Enter runs
    this.editor.block(at == null ? 0 : at.start(), at == null ? 0 : at.end()).blockOutline(false);
    this.editor.occurrences(s.settings.highlightOccurrences());
    help.prepare(s, language, provider);
    field = CodeEditor.codeEditor(app, text, this.editor, syntax, v -> {
          text = v;
          if (queryId != null) {
            s.queryEdited(queryId, v);
          } else {
            s.keeping.edited();
          }
        })
        .key("sql")
        .label(language.label())
        .lineHeight(1.45f)
        .autofocus(this);
    El code = CodeEditor.embedded(field).grow(1);
    if (hasColorLine) {
      code.border(0, 0, 0, 0, 0).whenFocused(null);
    }
    code.onKeyFirst(key -> runKey(s, key));
    if (targets.isOpen()) {
      code.overlay(Menu.menu(targets, targetItems)
          .key("targets")
          .label(TargetChooser.LABEL)
          .atCaret()
          .side(Side.BOTTOM, Style.Align.START, Theme.CURRENT.get().space().xs()));
    }
    return help.editor(s, app, language, provider, code);
  }

  /**
   * Control+Enter runs, Control+Shift+Enter runs all and, of the shell's statements,
   * Control+Alt+Enter runs to the stage at the caret.
   */
  private boolean runKey(State s, Key key) {
    if (!key.name().equals("Enter")) {
      return false;
    }
    if (key.modifiers() == Key.CONTROL) {
      run(s);
    } else if (key.modifiers() == (Key.CONTROL | Key.SHIFT)) {
      runAll(s);
    } else if (key.modifiers() == (Key.CONTROL | Key.ALT) && documents(s)) {
      runToStage(s);
    } else {
      return false;
    }
    return true;
  }

  /**
   * The question about what may be open, while it is asked; in the console's window ({@link
   * ConsoleView#question}).
   */
  @Override
  public El question(State s) {
    return ui.question(s);
  }

  /** What is asked before a statement is sent, while it is; in the console's window. */
  El confirmation(State s) {
    return ui.confirmation(s);
  }

  /** The DML Preview dialog before committing result edits, while it is open; or null. */
  El preview(State s, App<State> app) {
    return ResultEdits.previewDialog(s, this, app);
  }

  /**
   * Run anyway: the statement asked about is sent, through the gate again; not while a call of the
   * console is under way, as the Commit another act's question ran, so that one runs at a time.
   */
  void proceed(State s) {
    var asked = confirming;
    if (asked == null || working()) {
      return;
    }
    confirming = null;
    if (asked.explainAnalyze()) {
      explain(s, provider(s), asked.sql(), true, true);
      return;
    }
    if (!gate(s, asked.sql())) {
      return;
    }
    if (session(s) == null) {
      queue.clear();
      return;
    }
    send(s, asked.sql(), false);
  }

  /** Cancel: neither the statement asked about nor those after it run. */
  void decline() {
    var asked = confirming;
    if (asked == null) {
      return;
    }
    confirming = null;
    queue.clear();
    cancelled = true;
    log.add(new Logged(Level.WARNING, briefOf(asked.sql()), null, NOT_RUN));
  }

  /** History: the statements run on the connection, to put one into the editor. */
  void openHistory() {
    history = new HistoryDialog();
  }

  /** Save to workspace: the selection, or else the whole text, in the connection's folder. */
  void saveToWorkspace(State s) {
    int from = selectionStart();
    int to = selectionEnd();
    var saved = from < to ? text.substring(from, to) : text;
    if (!saved.isBlank()) {
      s.saveToWorkspace(this, saved);
    }
  }

  /** Where the selection starts in the text. */
  private int selectionStart() {
    return Math.min(editor.caret(), editor.anchor());
  }

  /** Where the selection ends in the text, at most at its end. */
  private int selectionEnd() {
    int end = Math.max(editor.caret(), editor.anchor());
    return Math.min(end, text.length());
  }

  /**
   * Puts the statement in place of the selection; without one, as a statement of its own on a line
   * of its own: at the caret, or after the statement the caret is in, closing the statement before
   * it where that has no terminator yet. As one step that Undo takes back; the caret after it,
   * where Run runs it.
   */
  void insert(App<State> app, String sql) {
    int from = selectionStart();
    int to = selectionEnd();
    var provider = provider(app.state());
    if (from != to || provider == null) {
      editor.replace(from, to, sql, sql.stripTrailing().length()); // the caret after it
      return;
    }
    var all = statements(provider);
    int at = place(all, provider, from);
    var before = at > 0 && text.charAt(at - 1) != '\n' ? "\n" : "";
    var ending = ending(sql, provider);
    var put = before
        + sql
        + ending.terminator()
        + (at < text.length() && text.charAt(at) != '\n' ? "\n" : "");
    int caret = before.length() + ending.caret();
    int start = at;
    var unterminated = all.open() ? all.statements().getLast() : null; // none to end it
    if (unterminated != null && unterminated.start() < at) {
      // Closed right after its last word before the entry, not after its comments.
      int end = Math.min(unterminated.end(), at);
      while (end > unterminated.start() && Character.isWhitespace(text.charAt(end - 1))) {
        end--;
      }
      var closing = ";" + text.substring(end, at);
      put = closing + put;
      caret += closing.length();
      start = end;
    }
    editor.replace(start, at, put, caret);
  }

  /**
   * Where a statement inserted with the caret at {@code here} goes: after the statement the caret
   * writes in, or after the comment it is in, else at the caret; before the opener of a block
   * comment not closed, executable ones too, which holds all after it.
   */
  private int place(Statements all, Provider provider, int here) {
    var part = all.around(here); // the statement the caret writes in, up to its terminator
    var unterminated = all.open() ? all.statements().getLast() : null;
    var comment = Statements.pieces(text, provider).stream()
        .filter(x -> x.kind() == Statements.Piece.Kind.COMMENT && x.holds(here))
        .findFirst();
    var unclosed = comment.filter(x -> x.open() && text.startsWith("/*", x.start()));
    if (unclosed.isPresent()) {
      return unclosed.get().start();
    }
    boolean inside = all.statements().stream()
        .anyMatch(x -> part.start() <= x.start()
            && x.start() < here
            && (here <= x.end() || !x.equals(unterminated)));
    return inside ? part.end() : comment.map(Statements.Piece::end).orElse(here);
  }

  /**
   * What ends the text as a statement, and where the caret goes in the text so ended: a semicolon
   * where its last statement has no terminator, on a line of its own after a comment to the end of
   * the line, which would take it in, the caret after it; none where it has one, as a saved query
   * may, the caret at its last statement's end, before the comments after it, so that Run runs it.
   * As the provider's statements are split, so that an executable comment is code.
   */
  record Ending(String terminator, int caret) {}

  static Ending ending(String sql, Provider provider) {
    var scan = Statements.of(sql, provider);
    var statements = scan.statements();
    if (statements.isEmpty()) {
      return new Ending("", sql.length());
    }
    if (!scan.open()) {
      return new Ending("", statements.getLast().end());
    }
    var pieces = Statements.pieces(sql, provider);
    var last = pieces.getLast();
    boolean lineComment = last.kind() == Statements.Piece.Kind.COMMENT
        && last.end() == sql.length()
        && !sql.startsWith("/*", last.start());
    var terminator = lineComment ? "\n;" : ";";
    return new Ending(terminator, sql.length() + terminator.length());
  }

  /**
   * "Ran in 12 ms · 3 rows": the last run's time on the server, and its rows; "Not connected"
   * while neither the console nor the tree is, and "Ready" before the first run.
   */
  String status(State s) {
    var status =
        !connected() && (id == null || !s.catalog.connected(id)) ? "Not connected" : ran(s);
    // shortcut: Manual reads every result whole before showing it, as it may not stay open in a
    // transaction; read lazily in Manual too once giving up a read can keep the transaction.
    return mode == Mode.MANUAL ? status + " · " + WHOLE : status;
  }

  static final String WHOLE = "Manual reads each result whole";

  /** How many statements, as "1 statement" or "3 statements". */
  static String counted(int statements) {
    return statements + (statements == 1 ? " statement" : " statements");
  }

  private String ran(State s) {
    if (took == null || statements == 0 && !cancelled && !failedRun) {
      return "Ready";
    }
    if (statements == 0 && !cancelled) {
      return NOT_RUN; // the session could not be opened
    }
    return how() + tally(documents(s));
  }

  /** How the last run went, and its time on the server. */
  private String how() {
    var ms = Format.DURATION.text(took);
    if (cancelled) {
      return CANCELLED_TEXT;
    }
    if (failedRun && statements == 1) {
      return "Failed after " + ms;
    }
    return "Ran"
        + (statements > 1 ? " " + counted(statements) : "")
        + " in "
        + ms
        + (failedRun ? ", the last failed" : "");
  }

  /** The rows the last run's results read and changed, each after a " · ". */
  private String tally(boolean whole) {
    long read = 0;
    long changed = 0;
    boolean rows = false;
    boolean counts = false;
    boolean more = false;
    for (var o : outputs) {
      if (o.number < firstOfRun) {
        continue; // pinned, of a run before
      }
      if (o.fields == null) {
        counts = true;
        changed += o.count;
      } else {
        rows = true;
        read += o.rows.size();
        more |= o.more;
      }
    }
    var parts = new StringBuilder();
    if (rows) {
      parts.append(" · ").append(rows(read, whole)).append(more ? " so far" : "");
    }
    if (counts) {
      parts.append(" · ").append(rows(changed, whole)).append(CHANGED);
    }
    return parts.toString();
  }
}
