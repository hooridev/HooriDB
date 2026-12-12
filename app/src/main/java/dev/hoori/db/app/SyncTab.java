package dev.hoori.db.app;

import static com.rethinkj.ui.El.col;
import static com.rethinkj.ui.El.row;
import static com.rethinkj.ui.kit.Button.Variant.GHOST;
import static com.rethinkj.ui.kit.Button.Variant.PRIMARY;
import static com.rethinkj.ui.kit.Button.Variant.SECONDARY;
import static com.rethinkj.ui.kit.Button.button;

import com.rethinkj.ui.App;
import com.rethinkj.ui.El;
import com.rethinkj.ui.FileDialog;
import com.rethinkj.ui.Key;
import com.rethinkj.ui.Len;
import com.rethinkj.ui.Style;
import com.rethinkj.ui.Work;
import com.rethinkj.ui.editor.CodeEditor;
import com.rethinkj.ui.kit.Badge;
import com.rethinkj.ui.kit.Button;
import com.rethinkj.ui.kit.Callout;
import com.rethinkj.ui.kit.Card;
import com.rethinkj.ui.kit.Checkbox;
import com.rethinkj.ui.kit.ComboBox;
import com.rethinkj.ui.kit.Completion;
import com.rethinkj.ui.kit.DataGrid;
import com.rethinkj.ui.kit.Dialog;
import com.rethinkj.ui.kit.Divider;
import com.rethinkj.ui.kit.EmptyState;
import com.rethinkj.ui.kit.Label;
import com.rethinkj.ui.kit.Progress;
import com.rethinkj.ui.kit.Symbol;
import com.rethinkj.ui.kit.TextField;
import com.rethinkj.ui.kit.Theme;
import com.rethinkj.ui.kit.Toasts;
import com.rethinkj.ui.kit.Tooltip;
import dev.hoori.db.core.catalog.Database;
import dev.hoori.db.core.catalog.Schema;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.connect.ConnectionException;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.data.Changes;
import dev.hoori.db.core.data.Rows;
import dev.hoori.db.core.query.QueryException;
import dev.hoori.db.core.sync.Batches;
import dev.hoori.db.core.sync.Choice;
import dev.hoori.db.core.sync.CompareException;
import dev.hoori.db.core.sync.Difference;
import dev.hoori.db.core.sync.Pairing;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * Compare data: the rows of a table of SQL, the source, compared with those of another, the
 * target, of the same provider, by the key both share, and the target made equal to the source.
 * Both tables are read on read-only sessions of the tab's own, never the tree's, and the target is
 * written on a session that opens for the writing alone and closes after it, in one transaction.
 * Only the app's thread uses it.
 */
final class SyncTab implements Tab {

  /** The command that opens the tab, in a table's menu, the File menu and the palette. */
  static final String COMPARE_DATA = "Compare data…";

  /** Another table: the target, by its connection. */
  record Target(UUID id, Table table) {}

  /** What runs now in the background, as the view says it. */
  enum Running {
    PAIRING("Reading the tables' columns"),
    COMPARING("Comparing the rows"),
    APPLYING("Writing the changes"),
    SCRIPTING("Writing the script");

    final String title;

    Running(String title) {
      this.title = title;
    }
  }

  /** Why something could not be done, in words for the user. */
  record Problem(String title, String text) {}

  /** The statements that the choice makes of the differences kept, before they are applied. */
  static final class Preview {
    final String sql;
    final int statements;
    final CodeEditor.State editor = new CodeEditor.State().readOnly(true);

    Preview(List<String> statements) {
      this.sql = String.join("\n", statements);
      this.statements = statements.size();
    }
  }

  final UUID id;
  final Table table;
  Target target; // the table it is compared with, or null until one is chosen
  final ComboBox.State chooser = new ComboBox.State();
  Pairing.Found found; // how the tables pair, as last read; null until then
  Sync.Compared compared; // what the last comparison found, or null
  Sync.Progress progress; // how far what runs has come, or null
  Running running; // what runs now, or null
  Choice choice = Choice.ALL;
  Preview preview; // the dialog before applying, while it is open
  Problem problem; // why the last run failed, until the next
  String said; // what the tab says for a while in its status line, or null
  final DataGrid.Selection selection = new DataGrid.Selection(DataGrid.Mode.CELLS);
  String where = ""; // the condition typed, which the next comparison takes
  int whereCaret;
  final Completion.State whereCompletion = new Completion.State().openAfter(".");
  private final Suggestions suggestions;
  // Where the pages of differences before the one shown began, the last on top.
  private final Deque<Long> pages = new ArrayDeque<>();
  private List<Line> lines = List.of(); // the grid's lines of what was compared
  private Work work; // the run under way, or null
  private Sync.Commit commit; // whether the writing or the script under way commits, or null
  private boolean compareAfter; // whether the writing under way compares again once committed
  private int runs; // counts the runs, so that what one that was given up sends goes nowhere
  private int says;
  private Opened source; // the source's session, or null while it has none
  private Opened targetSession; // the target's session, or null
  private Opened writer; // the session that writes the target, while it does
  private Target targetOf; // the target its session is of
  private float[] widths = new float[0];
  private boolean closed;

  private final State state; // for close, which is called without one

  /** A session of the tab's own, and what tells of its ends with the copy of its password. */
  private record Opened(Lane lane, Teller teller) {}

  SyncTab(State state, UUID id, Table table) {
    this.state = state;
    this.id = id;
    this.table = table;
    this.suggestions = new Suggestions(id);
  }

  /**
   * Whether the table of the connection can be compared: a table, not a view, of a server of SQL
   * whose connection is connected.
   */
  static boolean comparable(State s, UUID id, Table table) {
    var profile = s.profile(id);
    return profile != null
        && profile.provider().sqlServer()
        && table.kind() == Table.Kind.TABLE
        && s.catalog.connected(id);
  }

  /**
   * The tables it can be compared with: those the tree read of connections of its provider, but
   * itself, with those of the same name first, as a copy of the table elsewhere is the likely one.
   */
  List<Target> candidates(State s) {
    record Labeled(Target target, boolean other, String label) {}
    var provider = provider(s);
    var all = new ArrayList<Labeled>();
    for (var live : s.catalog.lives.values()) {
      if (live.phase instanceof Live.Connected && live.profile.provider() == provider) {
        var prefix = State.name(live.profile) + " · ";
        for (var other : s.catalog.tablesRead(live.id())) {
          if (!(live.id().equals(id) && other.equals(table))) {
            all.add(new Labeled(
                new Target(live.id(), other),
                !other.name().equals(table.name()),
                prefix + path(other)));
          }
        }
      }
    }
    all.sort(Comparator.comparing(Labeled::other).thenComparing(Labeled::label));
    return all.stream().map(Labeled::target).toList();
  }

  // Whether any table can be chosen, without making their list.
  private boolean anyCandidate(State s) {
    var provider = provider(s);
    for (var live : s.catalog.lives.values()) {
      if (live.phase instanceof Live.Connected && live.profile.provider() == provider) {
        for (var other : s.catalog.tablesRead(live.id())) {
          if (!(live.id().equals(id) && other.equals(table))) {
            return true;
          }
        }
      }
    }
    return false;
  }

  /** What the chooser calls a table: its connection, then its database, schema and name. */
  String label(State s, Target x) {
    var profile = s.profile(x.id());
    return (profile == null ? "" : State.name(profile) + " · ") + path(x.table());
  }

  /** The table's database, schema where it has one, and name. */
  static String path(Table table) {
    return switch (table.container()) {
      case Database d -> d.name() + "." + table.name();
      case Schema x -> x.database().name() + "." + x.name() + "." + table.name();
    };
  }

  private Provider provider(State s) {
    var profile = s.profile(id);
    return profile == null ? null : profile.provider();
  }

  /** The target chosen: what was found of another goes, and the tables are paired. */
  void choose(State s, Target chosen) {
    if (chosen.equals(target) && running == null) {
      return;
    }
    stop();
    target = chosen;
    found = null;
    show(null);
    problem = null;
    // Rows chosen one by one were the other target's.
    choice = new Choice(choice.insert(), choice.update(), choice.delete());
    pair(s);
  }

  /** Reads both tables' columns and indexes, and says how their rows pair. */
  void pair(State s) {
    var sides = sides(s, "");
    if (sides == null) {
      return;
    }
    start(s, Running.PAIRING, report -> Sync.pair(sides), got -> found = got, null);
  }

  /**
   * Compares the rows of both tables anew, pairing them first, of those for which the condition
   * typed holds, and shows the first page of their differences.
   */
  void compare(State s) {
    whereCompletion.close();
    compare(s, where, 0, true);
  }

  /** Shows the next page of differences, read anew as the comparison shown read them. */
  void nextPage(State s) {
    if (compared == null || running != null || !morePages()) {
      return;
    }
    long from = compared.from();
    if (compare(s, compared.where(), from + compared.kept().size(), false)) {
      pages.push(from);
    }
  }

  /** Shows the page of differences before, read anew as the comparison shown read them. */
  void previousPage(State s) {
    if (compared == null || running != null || pages.isEmpty()) {
      return;
    }
    if (compare(s, compared.where(), pages.peek(), false)) {
      pages.pop();
    }
  }

  // Whether differences follow those shown.
  private boolean morePages() {
    return compared.from() + compared.kept().size() < compared.tally().differences();
  }

  // Compares the rows for which the condition holds, keeping the differences from the one at
  // from on; a first page forgets those before. Whether it began.
  private boolean compare(State s, String condition, long from, boolean first) {
    var sides = sides(s, condition);
    if (sides == null) {
      return false;
    }
    if (first) {
      pages.clear();
    }
    show(null);
    var provider = provider(s);
    start(
        s,
        Running.COMPARING,
        report -> Sync.compare(sides, provider, from, report),
        got -> {
          switch (got) {
            case Sync.Compared c -> {
              show(c);
              found = new Pairing.Paired(c.pairing());
              selection.clear();
              if (first) {
                widths = new float[0]; // fitted anew; a page further on keeps them
              }
            }
            case Sync.NotPaired(var why) -> found = why;
          }
        },
        null);
    return true;
  }

  // What was compared, and the grid's lines of it, made once; a preview of what was before goes.
  private void show(Sync.Compared c) {
    compared = c;
    preview = null;
    lines = c == null ? List.of() : lines(c);
  }

  /** Opens the dialog of the statements that applying makes, of the differences kept. */
  void openPreview() {
    if (compared == null || running != null || !choice.any()) {
      return;
    }
    preview = new Preview(Sync.preview(compared, choice));
  }

  /**
   * Makes the target equal to the source as far as the choice goes, in one transaction on a
   * session that opens for it; then compares them again.
   */
  void apply(State s) {
    preview = null;
    var why = cannotApply(s);
    if (why != null) {
      say(s, why);
      return;
    }
    // Of the rows the comparison shown read, whatever was typed since.
    var sides = sides(s, compared.where());
    if (sides == null) {
      return;
    }
    var opened = open(s, target.id(), target.table(), false);
    if (opened == null) {
      problem = notConnected(s, target.id());
      return;
    }
    var lane = opened.lane();
    var pairing = compared.pairing();
    var chosen = choice;
    var commits = new Sync.Commit();
    var to = target;
    var connection = opened.teller().connection();
    start(
        s,
        Running.APPLYING,
        report -> Sync.apply(sides, lane, pairing, chosen, commits, report),
        got -> applied(s, got, sides.where()),
        new Late<>() {
          @Override
          public void done(Sync.Applied got) {
            if (commits.begun()) {
              s.notice(
                  connection,
                  COMMIT_STATEMENT,
                  "Wrote " + count(got.written(), CHANGE) + " to " + table(to) + " after its"
                      + " comparison closed.",
                  false,
                  null);
            }
          }

          @Override
          public void failed(Exception error) {
            if (commits.begun()) {
              s.notice(connection, COMMIT_STATEMENT, commitFailed(s, to, error), true, null);
            }
          }
        });
    writer = opened;
    commit = commits;
    compareAfter = true;
  }

  private static final String COMMIT_STATEMENT = "COMMIT";
  private static final String CHANGE = "change";
  private static final String DIFFERENCE = "difference";
  private static final String NOT_CONNECTED = "Not connected";
  private static final String NOTHING_WRITTEN = "Nothing was written";

  // What the writing came to, of the rows for which the condition held, which a comparison after
  // reads again.
  private void applied(State s, Sync.Applied applied, String condition) {
    commit = null;
    closeWriter(s);
    switch (applied.outcome()) {
      case Changes.Outcome.Committed _ -> {
        say(s, "Wrote " + count(applied.written(), CHANGE) + " to " + table(target) + ".");
        // The target's tabs that hold no edits read what was written.
        for (var tab : s.tables(target.id())) {
          if (tab.table.equals(target.table()) && !tab.atStake()) {
            tab.open(s, true);
          }
        }
        if (compareAfter) {
          compare(s, condition, 0, true);
        }
      }
      case Changes.Outcome.Missed _ ->
        problem = new Problem(
            NOTHING_WRITTEN,
            "A row of " + table(target) + " changed while the changes were written, so all was"
                + " rolled back. Compare the tables again.");
      case Changes.Outcome.Refused _ ->
        problem = new Problem(
            NOTHING_WRITTEN,
            table(target) + " cannot take the changes all or nothing, as its storage keeps no"
                + " transactions, or a value of its key is a moment in an hour that the"
                + " session's zone repeats.");
    }
  }

  // What a commit that failed came to, in words withheld where they hold a password.
  private String commitFailed(State s, Target to, Exception error) {
    return switch (error) {
      case InterruptedException _ ->
        "The changes to " + table(to) + " were not committed, as their session closed first.";
      case QueryException e
      when e.connectionLost() ->
        "The session that wrote the changes to " + table(to) + " was lost as they were"
            + " committed, so whether they were is not known: compare the tables again.";
      default ->
        "The changes to " + table(to) + " were not committed: "
            + words(s, to, String.valueOf(error.getMessage()));
    };
  }

  /** Why the changes cannot be applied now, or null where they can. */
  String cannotApply(State s) {
    if (compared == null) {
      return "Compare the tables first.";
    }
    if (running != null) {
      return "Wait until " + running.title.toLowerCase(Locale.ROOT) + " is done.";
    }
    var profile = target == null ? null : s.profile(target.id());
    if (profile == null) {
      return "The target's connection is gone.";
    }
    if (profile.readOnly()) {
      return State.name(profile) + " is read-only: its tables can be compared, not changed.";
    }
    if (!choice.any() || compared.tally().taken(choice) == 0) {
      return "There is nothing to apply.";
    }
    return null;
  }

  /** Asks for a file, and writes the statements that make the target equal to it. */
  void saveScript(State s) {
    if (compared == null || running != null || !choice.any()) {
      return;
    }
    var dialog = FileDialog.save("Save as script")
        .fileName(target.table().name() + "-sync.sql")
        .filter("SQL", "sql");
    s.app.fileDialog(
        dialog,
        chosen -> {
          if (!chosen.cancelled()) {
            script(s, sql(chosen.path()));
          }
        },
        error -> s.tell(
            Callout.Kind.DANGER, "File dialog did not open", Toasts.options().text(error)));
  }

  // The file chosen, with .sql where its name has none.
  private static Path sql(Path path) {
    var name = path.getFileName().toString();
    return name.contains(".") ? path : path.resolveSibling(name + ".sql");
  }

  private void script(State s, Path file) {
    if (compared == null) {
      return;
    }
    var sides = sides(s, compared.where());
    if (sides == null) {
      return;
    }
    var pairing = compared.pairing();
    var chosen = choice;
    var provider = provider(s);
    var publishing = new Sync.Commit();
    start(
        s,
        Running.SCRIPTING,
        report -> Sync.script(sides, pairing, chosen, provider, file, publishing, report),
        got -> {
          commit = null;
          say(s, "Saved the script to " + file.getFileName() + ".");
        },
        null);
    commit = publishing;
  }

  /**
   * Gives up what runs, which rolls back what it wrote; not a commit that has begun, nor a script
   * that takes its file's place.
   */
  void cancel(State s) {
    if (commit != null && !commit.cancel()) {
      say(
          s,
          running == Running.SCRIPTING
              ? "The script is taking the file's place: what came of it shows once it has."
              : "The changes are being committed: what came of it shows once it ends.");
      return;
    }
    if (work != null) {
      say(s, running.title + " was cancelled.");
    }
    stop();
  }

  // What runs is given up, and nothing it sends arrives; a writing ends with its session, which
  // the server rolls back as it closes where the writing could not. A commit that has begun goes
  // on, and what came of it goes to the notices, as its session closes behind it.
  private void stop() {
    runs++;
    if (work != null && (commit == null || commit.cancel())) {
      work.cancel();
    }
    work = null;
    commit = null;
    running = null;
    progress = null;
    closeWriter(state);
  }

  private void closeWriter(State s) {
    if (writer != null) {
      close(s, writer, false);
      writer = null;
    }
  }

  // Runs the call in the background as what runs now, its progress and result handed over; what
  // it comes to once the tab has left it goes to late, where there is one, else nowhere.
  private <T> void start(
      State s,
      Running what,
      Work.Reporting<T, Sync.Progress> call,
      Consumer<T> done,
      Late<T> late) {
    stop();
    running = what;
    problem = null;
    int at = runs;
    work = s.app.background(
        what.title.toLowerCase(Locale.ROOT),
        call,
        p -> {
          if (runs == at) {
            progress = p;
          }
        },
        got -> {
          if (runs == at) {
            over();
            done.accept(got);
          } else if (late != null) {
            late.done(got);
          }
        },
        error -> {
          if (runs == at) {
            over();
            failed(s, error);
          } else if (late != null) {
            late.failed(error);
          }
        });
  }

  // The run under way ended.
  private void over() {
    work = null;
    running = null;
    progress = null;
  }

  /** What a run that the tab has left behind came to, as a commit under way when it closed. */
  private interface Late<T> {
    void done(T got);

    void failed(Exception error);
  }

  private void failed(State s, Exception error) {
    var began = commit != null && commit.begun();
    commit = null;
    closeWriter(s);
    if (error instanceof InterruptedException) {
      if (began) {
        problem = new Problem("Not committed", commitFailed(s, target, error));
      }
      return; // its session ended under it
    }
    if (error instanceof QueryException e && e.connectionLost()) {
      closeSessions(s); // opened anew by the next run
    }
    problem = switch (error) {
      case QueryException e when began -> new Problem("Not committed", commitFailed(s, target, e));
      case CompareException e -> new Problem("The rows cannot be paired", e.getMessage());
      case QueryException e
      when Batches.brokeAConstraint(e) ->
        new Problem(
            NOTHING_WRITTEN,
            "A change broke a key or constraint of " + table(target) + ", so all was rolled back: "
                + words(s, target, e.detail()) + " Two rows that are updated and swap a unique"
                + " value meet one, as does a new row whose key the target has where the"
                + " condition does not hold: change one of them by hand, or leave it out, and"
                + " compare again.");
      case QueryException e
      when e.failure() == QueryException.Failure.CLAUSE_REFUSED ->
        new Problem("The condition was not sent", e.detail() + ". Nothing was read.");
      case QueryException e
      when e.failure() == QueryException.Failure.ACCESS_DENIED ->
        new Problem("Refused", words(s, target, e.detail()));
      case QueryException e
      when e.failure() == QueryException.Failure.CANCELLED ->
        new Problem("Cancelled", "The server cancelled it. Nothing was written.");
      case QueryException e
      when e.connectionLost() ->
        new Problem(
            "Connection lost",
            "A session of the comparison was lost. Nothing was written that was not committed.");
      case ConnectionException e -> new Problem(NOT_CONNECTED, words(s, target, e.getMessage()));
      case IOException e ->
        new Problem("The file could not be written", String.valueOf(e.getMessage()));
      default -> new Problem("It failed", words(s, target, String.valueOf(error.getMessage())));
    };
  }

  // The server's words, withheld where they hold the password of either side's connection: a
  // failure may be the source's as well as the target's.
  private String words(State s, Target to, String text) {
    var withheld = CatalogTree.words(s.catalog.live(id), text);
    return to == null || to.id().equals(id)
        ? withheld
        : CatalogTree.words(s.catalog.live(to.id()), withheld);
  }

  /**
   * The sides on the tab's sessions, opened where it has none, of the rows for which the condition
   * holds; null where that cannot be.
   */
  private Sync.Sides sides(State s, String condition) {
    if (target == null || closed) {
      return null;
    }
    if (targetSession != null && !target.equals(targetOf)) {
      close(s, targetSession, true);
      targetSession = null;
    }
    if (source == null || source.lane().broken()) {
      source = open(s, id, table, true);
      if (source == null) {
        problem = notConnected(s, id);
        return null;
      }
    }
    if (targetSession == null || targetSession.lane().broken()) {
      targetSession = open(s, target.id(), target.table(), true);
      targetOf = target;
      if (targetSession == null) {
        problem = notConnected(s, target.id());
        return null;
      }
    }
    return new Sync.Sides(side(source, table), side(targetSession, target.table()), condition);
  }

  private static Sync.Side side(Opened opened, Table table) {
    return new Sync.Side(opened.lane(), table, opened.teller());
  }

  // A session on the table's database, read-only where it only reads, whose copy of the password
  // its teller keeps to check what the server says, until it has closed.
  private static Opened open(State s, UUID id, Table table, boolean readOnly) {
    var session = s.catalog.session(s, id, database(table), readOnly);
    if (session == null) {
      return null;
    }
    var profile = s.profile(id);
    var name = profile == null ? "" : State.name(profile);
    return new Opened(session.lane(), new Teller(s.app, s, id, name, session.password(), null));
  }

  private static String database(Table table) {
    return table.container().database().name();
  }

  private static Problem notConnected(State s, UUID id) {
    var profile = s.profile(id);
    return new Problem(
        NOT_CONNECTED,
        "Connect " + (profile == null ? "the connection" : State.name(profile))
            + " in Workspace to compare its table.");
  }

  /**
   * A connection of its tables ended: what runs is given up, which rolls back what it wrote, and
   * its sessions close; what was found stays. A commit that has begun goes on, as its session
   * closes behind it, which Exit waits for, and what came of it shows, but no comparison follows.
   */
  void end(State s) {
    if (commit != null && commit.begun()) {
      compareAfter = false;
      closeWriter(s);
    } else if (running != null) {
      stop();
      problem = new Problem(NOT_CONNECTED, "A connection of the comparison ended.");
    }
    closeSessions(s);
  }

  /** Whether it uses the connection, for the source or the target. */
  @Override
  public boolean on(UUID connection) {
    return id.equals(connection) || target != null && target.id().equals(connection);
  }

  /** The target's connection was changed or deleted: the target goes. */
  void forget(State s, UUID connection) {
    if (target != null && target.id().equals(connection) && !id.equals(connection)) {
      end(s);
      target = null;
      found = null;
      show(null);
    }
  }

  private void closeSessions(State s) {
    if (source != null) {
      close(s, source, true);
      source = null;
    }
    if (targetSession != null) {
      close(s, targetSession, true);
      targetSession = null;
    }
  }

  // Closes the session without waiting, as Exit waits for it; what its ending said goes to the
  // notices, and its copy of the password goes once it has.
  private static void close(State s, Opened opened, boolean reads) {
    s.closing();
    var tell = opened.teller();
    var reported = new CompletableFuture<Void>();
    opened.lane().close(ended -> {
      try {
        Session.told(ended, null, reads, Sync.CLOSED, tell);
      } finally {
        tell.wipe();
        reported.complete(null);
      }
    });
    s.app.background(
        "close a session of the comparison", reported::get, _ -> s.closed(), _ -> s.closed());
  }

  /** Whether anything of the tab runs now. */
  boolean busy() {
    return running != null;
  }

  /** Whether a commit of the changes has begun and not ended. */
  boolean committing() {
    return commit != null && commit.begun();
  }

  @Override
  public String tabTitle(State s) {
    return "Compare " + table.name();
  }

  @Override
  public UUID connectionId() {
    return id;
  }

  @Override
  public void close() {
    closed = true;
    preview = null;
    whereCompletion.close();
    suggestions.close();
    stop();
    closeSessions(state);
  }

  /** Says something in the tab's status line for a while. */
  void say(State s, String text) {
    said = text;
    int told = ++says;
    s.app.after(State.MESSAGE_SECONDS, () -> {
      if (says == told) {
        said = null;
      }
    });
  }

  private static String count(long n, String what) {
    return String.format(Locale.ROOT, "%,d %s%s", n, what, n == 1 ? "" : "s");
  }

  private static String table(Target target) {
    return target == null ? "the target" : target.table().name();
  }

  // The view

  /**
   * A line of the differences' grid: a row of one of the tables, as the comparison found it, of
   * the difference kept at the index, whose first line it may be, which chooses it.
   */
  private record Line(
      String what,
      List<Object> values,
      DataGrid.Status status,
      Set<Integer> cells,
      int kept,
      boolean first) {}

  /** The tab's content: the tables, how they pair, what was found, and the status line. */
  El view(State s, App<State> app) {
    Theme t = Theme.CURRENT.get();
    El top = Card.toolbar("Compare data", null, actions(s));
    El line = ConnectionColors.line(s.color(id));
    var content = col()
        .grow(1)
        .minSize(0, 0)
        .child(top)
        .child(line == null ? Divider.divider() : line)
        .child(tables(s, app, t).key("tables"));
    var note = note();
    if (note != null) {
      content.child(col().padding(t.space().m()).shrink(0).child(note).key("note"));
    }
    body(s, app, t, content);
    El status = Label.label(Label.Variant.MUTED, status()).key("status").ellipsis();
    return content.child(Card.footer(status, footerEnd(s)).key("footer"));
  }

  // The toolbar's buttons: Cancel while something runs, and Compare.
  private El[] actions(State s) {
    var actions = new ArrayList<El>();
    if (running != null) {
      boolean committing =
          committing() || progress != null && progress.stage() == Sync.Stage.COMMITTING;
      actions.add(
          button(SECONDARY, "Cancel", committing ? null : () -> cancel(s)).key("cancel"));
    }
    // Also where they did not pair, as a key may have been added since: compare pairs them anew.
    actions.add(button(
            PRIMARY,
            "Compare",
            target != null && running == null ? () -> compare(s) : null,
            Button.options()
                .icon(Symbol.ARROW_SYNC)
                .state(running == Running.COMPARING ? Button.State.BUSY : Button.State.READY))
        .key("compare"));
    return actions.toArray(El[]::new);
  }

  // Below the tables: what was found, what runs, or what to do first.
  private void body(State s, App<State> app, Theme t, El content) {
    if (compared != null) {
      content.child(summary(s, t).key("found"));
      content.child(differences(s, app).key("differences"));
    } else if (running != null) {
      content.child(col()
          .grow(1)
          .center()
          .gap(t.space().m())
          .role("status")
          .label(running.title)
          .key("running")
          .child(Progress.spinner())
          .child(Label.label(Label.Variant.MUTED, running.title + "…")));
    } else if (target == null) {
      content.child(EmptyState.emptyState(
              Symbol.ARROW_SYNC,
              "Choose a target",
              "Choose the table to compare " + table.name() + " with. Its rows are paired by the"
                  + " key both tables share, and the target can be made equal to the source.",
              null)
          .key("empty"));
    } else {
      content.child(col().grow(1).key("nothing"));
    }
  }

  // The status line's end: what was said last, and the pages of differences.
  private El[] footerEnd(State s) {
    var end = new ArrayList<El>();
    if (said != null) {
      end.add(Label.label(Label.Variant.MUTED, said).key("said"));
    }
    if (compared != null && (compared.from() > 0 || morePages())) {
      boolean idle = running == null;
      end.add(
          button(GHOST, "Previous page", idle && !pages.isEmpty() ? () -> previousPage(s) : null)
              .key("previous-page"));
      end.add(button(GHOST, "Next page", idle && morePages() ? () -> nextPage(s) : null)
          .key("next-page"));
    }
    return end.toArray(El[]::new);
  }

  // The source, and the chooser of the target.
  private El tables(State s, App<State> app, Theme t) {
    var profile = s.profile(id);
    // Listed only while the chooser is open: they can be many, and each build would sort them.
    List<Target> candidates;
    if (chooser.isOpen()) {
      candidates = candidates(s);
    } else {
      candidates = target == null ? List.of() : List.of(target);
    }
    El combo = ComboBox.comboBox(
            candidates,
            target,
            x -> label(s, x),
            chooser,
            running == Running.APPLYING ? null : x -> choose(s, x))
        .key("target")
        .label("Target table")
        .w(14 * t.size().control());
    return col()
        .padding(t.space().m())
        .gap(t.space().s())
        .shrink(0)
        .child(row()
            .gap(t.space().m())
            .align(Style.Align.CENTER)
            .child(Label.label(Label.Variant.MUTED, "Source").w(4 * t.size().control()))
            .child(Label.label((profile == null ? "" : State.name(profile) + " · ") + path(table))
                .key("source")))
        .child(row()
            .gap(t.space().m())
            .align(Style.Align.CENTER)
            .child(Label.label(Label.Variant.MUTED, "Target").w(4 * t.size().control()))
            .child(
                target == null && !anyCandidate(s)
                    ? Label.label(
                            Label.Variant.MUTED,
                            "No other table of a connected connection of this kind is read yet:"
                                + " open its schema in Workspace.")
                        .key("no-target")
                    : combo))
        .child(row()
            .gap(t.space().m())
            .align(Style.Align.CENTER)
            .child(Label.label(Label.Variant.MUTED, "Where").w(4 * t.size().control()))
            .child(condition(s, app, t)))
        .child(
            compared != null && !where.strip().equals(compared.where())
                ? Label.label(
                        Label.Variant.MUTED,
                        "Compare to take this condition: Apply… and Save as script… take the one"
                            + " compared.")
                    .wrapText()
                    .key("condition-changed")
                : null);
  }

  private boolean compareOnEnter(State s, Key k) {
    if (k.modifiers() == 0 && k.name().equals("Enter") && target != null) {
      compare(s);
      return true;
    }
    return false;
  }

  // The condition that limits the rows compared, of both tables, as SQL that the source's
  // connection completes; Enter compares.
  private El condition(State s, App<State> app, Theme t) {
    var profile = s.profile(id);
    boolean connected = profile != null && s.catalog.connected(id);
    if (!connected && whereCompletion.isOpen()) {
      whereCompletion.close();
    }
    El field = TextField.textField(
            where,
            "All rows, or a condition of both tables' columns",
            connected && running == null ? v -> where = v : null)
        .key("where")
        .label("Where")
        .font(t.type().mono().font().get())
        .fontSize(t.type().mono().size())
        .codeWords()
        .onSelect((caret, anchor) -> whereCaret = caret)
        .grow(1)
        .basis(0)
        .minSize(0, 0);
    field.style().width = Len.AUTO;
    if (profile == null) {
      return field;
    }
    var syntax = Syntax.of(profile.provider());
    field.highlight(syntax, syntax);
    if (!whereCompletion.isOpen()) {
      suggestions.forget();
      whereCompletion.loading(false);
    }
    if (!connected || running != null) {
      return field;
    }
    field.onKey(k -> compareOnEnter(s, k));
    var provider = profile.provider();
    whereCompletion.openAfter(Language.of(provider).opensCompletion());
    var prefix =
        "SELECT * FROM " + Rows.qualified(provider, table) + " AS " + Rows.ALIAS + " WHERE ";
    var database = database(table);
    El completing =
        Completion.completeWithContext(app, field, whereCaret, whereCompletion, context -> {
          if (SqlAssist.suppressTrigger(context)) {
            return List.of();
          }
          var entries = suggestions.at(
              s,
              provider,
              database,
              prefix + where,
              prefix.length() + Math.min(whereCaret, where.length()),
              context.word(),
              -prefix.length());
          whereCompletion.loading(suggestions.loading(s));
          return entries;
        });
    return completing.onKeyFirst(k -> {
      if (k.name().equals("Space") && k.modifiers() == Key.CONTROL) {
        suggestions.forget();
      }
      return false;
    });
  }

  // What stands in the way, or how the tables pair; null for nothing to say.
  private El note() {
    if (problem != null) {
      return Callout.callout(
              Callout.Kind.DANGER,
              problem.title(),
              problem.text(),
              button(SECONDARY, "Dismiss", () -> problem = null))
          .key("problem");
    }
    return switch (found) {
      case null -> null;
      case Pairing.Unpaired(var why) ->
        Callout.callout(Callout.Kind.WARNING, "These tables cannot be compared", why)
            .key("unpaired");
      case Pairing.Paired(var pairing) ->
        Label.label(Label.Variant.MUTED, paired(pairing)).wrapText().key("pairing");
    };
  }

  // How the rows pair and which columns are left out.
  private static String paired(Pairing pairing) {
    var key = pairing.key().stream()
        .map(pair -> pairing.sourceColumns().get(pair.source()).name())
        .toList();
    var text = new StringBuilder("Rows are paired by the ")
        .append(
            Pairing.PRIMARY_KEY.equals(pairing.keyName())
                ? Pairing.PRIMARY_KEY
                : "unique key " + pairing.keyName())
        .append(" (")
        .append(String.join(", ", key))
        .append("), and ")
        .append(count(pairing.columns().size(), "column"))
        .append(" of the same name are compared.");
    if (!pairing.onlyInSource().isEmpty()) {
      text.append(" Only in the source, left out: ")
          .append(String.join(", ", pairing.onlyInSource()))
          .append('.');
    }
    if (!pairing.onlyInTarget().isEmpty()) {
      text.append(" Only in the target, kept as they are: ")
          .append(String.join(", ", pairing.onlyInTarget()))
          .append('.');
    }
    if (!pairing.unlike().isEmpty()) {
      text.append(" Of other kinds in the target, left out: ")
          .append(String.join(", ", pairing.unlike()))
          .append('.');
    }
    if (!pairing.generated().isEmpty()) {
      text.append(" Generated by the target's server, left out: ")
          .append(String.join(", ", pairing.generated()))
          .append('.');
    }
    return text.toString();
  }

  // The counts, what to apply, and the actions.
  private El summary(State s, Theme t) {
    var tally = compared.tally();
    var counts = row()
        .gap(t.space().s())
        .align(Style.Align.CENTER)
        .child(badge(count(tally.onlyInSource(), "row") + " only in the source", Badge.Kind.SUCCESS)
            .key("only-source"))
        .child(badge(count(tally.onlyInTarget(), "row") + " only in the target", Badge.Kind.DANGER)
            .key("only-target"))
        .child(badge(count(tally.different(), "row") + " different", Badge.Kind.WARNING)
            .key("different"))
        .child(badge(count(tally.equal(), "row") + " equal", Badge.Kind.NEUTRAL).key("equal"));
    boolean idle = running == null;
    // Every difference, or none, on every page: the rows chosen one by one go.
    counts
        .child(Card.spacer())
        .child(
            button(GHOST, "Choose all", idle ? () -> choice = Choice.ALL : null).key("all"))
        .child(button(GHOST, "Choose none", idle ? () -> choice = Choice.NONE : null)
            .key("none"));
    var choices = row()
        .gap(t.space().m())
        .align(Style.Align.CENTER)
        .child(sort(Choice.Sort.INSERT, "Insert rows only in the source", idle).key("insert"))
        .child(sort(Choice.Sort.UPDATE, "Update rows that differ", idle).key("update"))
        .child(sort(Choice.Sort.DELETE, "Delete rows only in the target", idle).key("delete"))
        .child(Card.spacer());
    var why = cannotApply(s);
    El apply =
        button(SECONDARY, "Apply…", why == null ? this::openPreview : null).key("apply");
    choices.child(why == null ? apply : Tooltip.tooltip(apply, why));
    choices.child(button(
            SECONDARY,
            "Save as script…",
            idle && choice.any() && tally.taken(choice) > 0 ? () -> saveScript(s) : null)
        .key("save-script"));
    return col()
        .padding(0, t.space().m(), t.space().m(), t.space().m())
        .gap(t.space().m())
        .shrink(0)
        .child(counts)
        .child(choices);
  }

  // The sort's check box, which chooses all its rows, or none: those chosen one by one before
  // follow it.
  private El sort(Choice.Sort sort, String text, boolean idle) {
    return Checkbox.checkbox(
        choice.of(sort), text, idle ? () -> choice = choice.with(sort, !choice.of(sort)) : null);
  }

  private static El badge(String text, Badge.Kind kind) {
    return Badge.badge(text, Badge.options().kind(kind));
  }

  // The differences kept, a line each, or two for rows that differ: the source's and the
  // target's, with the cells that differ marked.
  private El differences(State s, App<State> app) {
    var pairing = compared.pairing();
    var shown = lines;
    if (shown.isEmpty()) {
      return noDifferences();
    }
    var columns = new ArrayList<DataGrid.Column>();
    Theme t = Theme.CURRENT.get();
    columns.add(applyColumn(pairing, shown, t));
    columns.add(new DataGrid.Column(
        "Row",
        6 * t.size().control(),
        DataGrid.Align.LEFT,
        false,
        false,
        row -> shown.get(row).what()));
    if (widths.length != pairing.columns().size()) {
      widths = new float[pairing.columns().size()];
      Arrays.fill(widths, -1);
    }
    for (int c = 0; c < pairing.columns().size(); c++) {
      int at = c;
      var pair = pairing.columns().get(c);
      var column = pairing.sourceColumns().get(pair.source());
      var kind = compared.fields().size() > pair.source()
          ? compared.fields().get(pair.source()).kind()
          : null;
      columns.add(Cells.column(
          column, kind, widths, c, row -> shown.get(row).values().get(at), Cells.Moments.of(s)));
    }
    var options = DataGrid.options()
        .select(selection)
        .copy(app.clipboard())
        .frozen(FIRST)
        .onResize((c, width) -> {
          if (c >= FIRST && c - FIRST < widths.length) {
            widths[c - FIRST] = width;
          }
        })
        .status(
            row -> shown.get(row).status(),
            (row, column) -> column >= FIRST && shown.get(row).cells().contains(column - FIRST)
                ? DataGrid.Status.CHANGED
                : DataGrid.Status.UNCHANGED);
    return DataGrid.dataGrid(columns, shown.size(), options)
        .key("differences-grid")
        .label("Differences")
        .grow(1);
  }

  // In place of the grid where no difference is kept on this page.
  private El noDifferences() {
    if (compared.from() > 0) {
      return EmptyState.emptyState(
          Symbol.ARROW_SYNC,
          "No more differences",
          String.format(
              Locale.ROOT,
              "The tables changed since the page before was read: %,d rows differ now. Go back"
                  + " a page, or compare them again.",
              compared.tally().differences()),
          null);
    }
    return EmptyState.emptyState(
        Symbol.CHECKMARK_CIRCLE,
        "The rows are equal",
        "Every row of " + table.name() + " has a row of " + table(target) + " with the same"
            + " key and the same values in the compared columns.",
        null);
  }

  // Whether a difference is applied, on its first line, which a checkbox chooses.
  private DataGrid.Column applyColumn(Pairing pairing, List<Line> shown, Theme t) {
    var kept = compared.kept();
    boolean idle = running == null;
    return new DataGrid.Column(
            "Apply",
            2 * t.size().control(),
            DataGrid.Align.LEFT,
            false,
            false,
            row -> applied(shown.get(row), kept))
        .view(row -> {
          var line = shown.get(row);
          if (!line.first()) {
            return null;
          }
          var chosen = kept.get(line.kept()).row();
          return row()
              .grow(1)
              .center()
              .child(Checkbox.checkbox(
                      choice.takes(chosen), idle ? () -> choice = choice.flip(chosen) : null)
                  .label("Apply " + key(pairing, chosen)));
        });
  }

  // The Apply column's text of a line: Yes or No on a difference's first line.
  private String applied(Line line, List<Sync.Kept> kept) {
    if (!line.first()) {
      return "";
    }
    return choice.takes(kept.get(line.kept()).row()) ? "Yes" : "No";
  }

  // The columns before the compared ones: whether to apply, and what the line is.
  private static final int FIRST = 2;

  // The row's key as a label says it: each column of the key with its value.
  private static String key(Pairing pairing, Choice.Row row) {
    var words = new ArrayList<String>();
    for (int i = 0; i < pairing.key().size(); i++) {
      words.add(pairing.sourceColumns().get(pairing.key().get(i).source()).name() + " "
          + row.key().get(i));
    }
    return String.join(", ", words);
  }

  private static List<Line> lines(Sync.Compared compared) {
    var lines = new ArrayList<Line>();
    var pairs = compared.pairing().columns();
    var at = new HashMap<Pairing.Pair, Integer>();
    for (int i = 0; i < pairs.size(); i++) {
      at.put(pairs.get(i), i);
    }
    var kept = compared.kept();
    for (int k = 0; k < kept.size(); k++) {
      switch (kept.get(k).difference()) {
        case Difference.OnlyInSource(var row) ->
          lines.add(new Line(
              "Only in source",
              pairs.stream().map(p -> row.get(p.source())).toList(),
              DataGrid.Status.NEW,
              Set.of(),
              k,
              true));
        case Difference.OnlyInTarget(var row) ->
          lines.add(new Line(
              "Only in target",
              pairs.stream().map(p -> row.get(p.target())).toList(),
              DataGrid.Status.DELETED,
              Set.of(),
              k,
              true));
        case Difference.Different(var mine, var theirs, var cells) -> {
          var marked = cells.stream().map(at::get).collect(Collectors.toUnmodifiableSet());
          lines.add(new Line(
              "Source",
              pairs.stream().map(p -> mine.get(p.source())).toList(),
              DataGrid.Status.CHANGED,
              marked,
              k,
              true));
          lines.add(new Line(
              "Target",
              pairs.stream().map(p -> theirs.get(p.target())).toList(),
              DataGrid.Status.UNCHANGED,
              marked,
              k,
              false));
        }
      }
    }
    return List.copyOf(lines);
  }

  // What the status line says: how far a run has come, or what was found.
  private String status() {
    if (running != null && progress != null) {
      var tally = progress.tally();
      var read = "Read " + count(tally.sourceRows(), "row") + " of the source and "
          + count(tally.targetRows(), "row") + " of the target";
      return switch (progress.stage()) {
        case READING -> read + ", " + count(tally.differences(), DIFFERENCE) + " so far";
        case WRITING -> read + ", " + count(progress.written(), CHANGE) + " written";
        case COMMITTING -> "Committing " + count(progress.written(), CHANGE) + "…";
      };
    }
    if (running != null) {
      return running.title + "…";
    }
    if (compared == null) {
      return "";
    }
    var tally = compared.tally();
    var shown = compared.kept().size();
    var all = tally.differences();
    var from = compared.from();
    String page;
    if (from == 0 && shown < all) {
      page = "; showing the first " + count(shown, DIFFERENCE) + " of "
          + String.format(Locale.ROOT, "%,d", all);
    } else if (from > 0) {
      page = String.format(
          Locale.ROOT, "; showing differences %,d to %,d of %,d", from + 1, from + shown, all);
    } else {
      page = "";
    }
    return count(tally.sourceRows(), "row") + " in the source, " + count(tally.targetRows(), "row")
        + " in the target" + (compared.where().isEmpty() ? "" : " where the condition holds")
        + page;
  }

  /** The dialog of the statements before they are applied, while it is open; or null. */
  @Override
  public Overlay overlay() {
    return preview == null || compared == null ? null : this::previewDialog;
  }

  private El previewDialog(State s, App<State> app) {
    Theme t = Theme.CURRENT.get();
    var provider = provider(s);
    long all = compared.tally().taken(choice);
    var summary = count(all, CHANGE) + " will be written to " + table(target)
        + " in one transaction, after the tables are compared again.";
    if (preview.statements < all) {
      summary += compared.from() == 0
          ? " Those of the first " + count(compared.kept().size(), DIFFERENCE) + " are shown."
          : " Those of the differences shown are shown.";
    }
    El code = CodeEditor.embedded(CodeEditor.codeEditor(
            app, preview.sql, preview.editor, provider == null ? null : Syntax.of(provider), null)
        .key("sync-sql")
        .label("SQL preview"));
    El content = col()
        .w(2 * ConnectionDialog.width())
        .gap(t.space().m())
        .child(Label.label(summary).wrapText())
        .child(code.h(Math.clamp(preview.statements + 1L, 3, 10) * t.size().control())
            .wFull());
    El apply = button(PRIMARY, "Apply", () -> apply(s)).key("sync-apply");
    El cancel =
        button(SECONDARY, ConsoleTab.CANCEL_BUTTON, () -> preview = null).key("sync-cancel");
    return Dialog.dialog(
            "Apply changes",
            content,
            List.of(cancel, apply),
            () -> preview = null,
            Dialog.options().defaultButton(apply))
        .key("sync-preview");
  }
}
