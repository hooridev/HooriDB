package dev.hoori.db.app;

import static com.rethinkj.ui.El.col;
import static com.rethinkj.ui.El.el;
import static com.rethinkj.ui.El.row;
import static com.rethinkj.ui.kit.Button.Variant.GHOST;
import static com.rethinkj.ui.kit.Button.Variant.PRIMARY;
import static com.rethinkj.ui.kit.Button.Variant.SECONDARY;
import static com.rethinkj.ui.kit.Button.button;
import static com.rethinkj.ui.kit.Icon.icon;

import com.rethinkj.ui.App;
import com.rethinkj.ui.Cursor;
import com.rethinkj.ui.El;
import com.rethinkj.ui.FileDialog;
import com.rethinkj.ui.Key;
import com.rethinkj.ui.Len;
import com.rethinkj.ui.Style;
import com.rethinkj.ui.Work;
import com.rethinkj.ui.editor.CodeEditor;
import com.rethinkj.ui.kit.Button;
import com.rethinkj.ui.kit.Callout;
import com.rethinkj.ui.kit.Card;
import com.rethinkj.ui.kit.ComboBox;
import com.rethinkj.ui.kit.Completion;
import com.rethinkj.ui.kit.Dialog;
import com.rethinkj.ui.kit.Divider;
import com.rethinkj.ui.kit.EmptyState;
import com.rethinkj.ui.kit.Icon;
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
import dev.hoori.db.core.sync.Pairing;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Stream;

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
  private final SyncResults results = new SyncResults(this);
  String where = ""; // the condition typed, which the next comparison takes
  int whereCaret;
  final Completion.State whereCompletion = new Completion.State().openAfter(".");
  private final Suggestions suggestions;
  // Where the pages of differences before the one shown began, the last on top.
  private final Deque<Long> pages = new ArrayDeque<>();
  private Work work; // the run under way, or null
  private Sync.Commit commit; // whether the writing or the script under way commits, or null
  private boolean compareAfter; // whether the writing under way compares again once committed
  private int runs; // counts the runs, so that what one that was given up sends goes nowhere
  private int says;
  private Opened source; // the source's session, or null while it has none
  private Opened targetSession; // the target's session, or null
  private Opened writer; // the session that writes the target, while it does
  private Target targetOf; // the target its session is of
  private boolean closed;

  private record Opened(Lane lane, Teller teller, boolean readOnly) {
    void close() {
      teller.close(
          lane,
          "a session of the comparison",
          ended -> Session.told(ended, null, readOnly, Sync.CLOSED, teller));
    }
  }

  SyncTab(UUID id, Table table) {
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
    clearResults();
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
    start(s, Running.PAIRING, _ -> Sync.pair(sides), got -> found = got, null);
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
    clearResults();
    var provider = provider(s);
    start(
        s,
        Running.COMPARING,
        report -> Sync.compare(sides, provider, from, report),
        got -> {
          switch (got) {
            case Sync.Compared c -> {
              compared = c;
              found = new Pairing.Paired(c.pairing());
              results.load(c, first);
              showWhere = !c.where().isEmpty();
            }
            case Sync.NotPaired(var why) -> found = why;
          }
        },
        null);
    return true;
  }

  // Drop the previous page and its SQL preview together.
  private void clearResults() {
    compared = null;
    preview = null;
    results.clear();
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
  private static final String WHERE_LABEL = "Where";
  private static final String CHANGE = "change";
  private static final String DIFFERENCE = "difference";
  private static final String NOT_CONNECTED = "Not connected";
  private static final String NOTHING_WRITTEN = "Nothing was written";

  // What the writing came to, of the rows for which the condition held, which a comparison after
  // reads again.
  private void applied(State s, Sync.Applied applied, String condition) {
    commit = null;
    closeWriter();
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

  /** The selection spans every page and every visible filter. */
  long selectedChanges() {
    return compared == null ? 0 : compared.tally().taken(choice);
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
    if (!choice.any() || selectedChanges() == 0) {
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
        _ -> {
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
    closeWriter();
  }

  private void closeWriter() {
    if (writer != null) {
      writer.close();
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
    closeWriter();
    if (error instanceof InterruptedException) {
      if (began) {
        problem = new Problem("Not committed", commitFailed(s, target, error));
      }
      return; // its session ended under it
    }
    if (error instanceof QueryException e && e.connectionLost()) {
      closeSessions(); // opened anew by the next run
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
      targetSession.close();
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
    return new Opened(session.lane(), new Teller(s, id, session.password(), null), readOnly);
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
  void end() {
    if (commit != null && commit.begun()) {
      compareAfter = false;
      closeWriter();
    } else if (running != null) {
      stop();
      problem = new Problem(NOT_CONNECTED, "A connection of the comparison ended.");
    }
    closeSessions();
  }

  /** Whether it uses the connection, for the source or the target. */
  @Override
  public boolean on(UUID connection) {
    return id.equals(connection) || target != null && target.id().equals(connection);
  }

  /** The target's connection was changed or deleted: the target goes. */
  void forget(UUID connection) {
    if (target != null && target.id().equals(connection) && !id.equals(connection)) {
      end();
      target = null;
      found = null;
      clearResults();
    }
  }

  private void closeSessions() {
    if (source != null) {
      source.close();
      source = null;
    }
    if (targetSession != null) {
      targetSession.close();
      targetSession = null;
    }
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
    closeSessions();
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

  static String count(long n, String what) {
    return String.format(Locale.ROOT, "%,d %s%s", n, what, n == 1 ? "" : "s");
  }

  private static String table(Target target) {
    return target == null ? "the target" : target.table().name();
  }

  // The view
  private boolean showWhere;
  private float width;
  private float height;

  El view(State s, App<State> app) {
    var t = Theme.CURRENT.get();
    var line = ConnectionColors.line(s.color(id));
    var content = col()
        .wFull()
        .hFull()
        .minSize(0, 0)
        .key("sync")
        .onResize((w, h) -> {
          width = w;
          height = h;
        })
        .fill(t.surface().panel())
        .children(tables(s, app, t).key("tables"), line == null ? Divider.divider() : line);
    var message = note();
    if (message != null) {
      content.child(col().padding(12).shrink(0).child(message).key("note"));
    }
    body(s, app, content);
    if (compared == null || busy() || said != null || compared.from() > 0 || morePages()) {
      var status = Label.label(Label.Variant.MUTED, status()).key("status").ellipsis();
      content.child(Card.footer(status, footerEnd(s)).key("footer"));
    }
    return content;
  }

  private El actions(State s, boolean compact) {
    var actions = line().shrink(0);
    if (busy()) {
      boolean committing =
          committing() || progress != null && progress.stage() == Sync.Stage.COMMITTING;
      actions.child(
          button(SECONDARY, "Cancel", committing ? null : () -> cancel(s)).key("cancel"));
    } else if (compared != null) {
      Runnable toggle = () -> {
        showWhere = !showWhere;
        whereCompletion.close();
      };
      var title = where.isBlank() ? WHERE_LABEL : WHERE_LABEL + " •";
      var filter = compact
          ? Button.icon(GHOST, Symbol.FILTER, title, toggle)
          : button(GHOST, Symbol.FILTER, title, toggle);
      actions.child(filter.key("filter-condition").expanded(showWhere));
    }
    // Compare pairs the tables again, even if they had no common key before.
    return actions.child(button(
            compared == null ? PRIMARY : SECONDARY,
            "Compare",
            target != null && !busy() ? () -> compare(s) : null,
            Button.options()
                .icon(Symbol.ARROW_SYNC)
                .state(running == Running.COMPARING ? Button.State.BUSY : Button.State.READY))
        .key("compare"));
  }

  private void body(State s, App<State> app, El content) {
    if (compared != null) {
      content.child(results.view(s, app, width).key("differences"));
    } else if (running != null) {
      content.child(col()
          .grow(1)
          .center()
          .gap(12)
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

  static El line() {
    return row().align(Style.Align.CENTER).gap(8);
  }

  static El grow(El e) {
    return e.grow(1).basis(0).minSize(0, 0);
  }

  static El strong(String text) {
    return Label.label(Label.Variant.STRONG, text).fontSize(13);
  }

  static El muted(String text) {
    return Label.label(Label.Variant.MUTED, text).fontSize(13);
  }

  static El clipped(El text, String value) {
    return Tooltip.whenShortened(text.minSize(0, 0).ellipsis(), value);
  }

  static String connection(State s, UUID id) {
    var profile = s.profile(id);
    return profile == null ? "Disconnected" : State.name(profile);
  }

  private El tables(State s, App<State> app, Theme t) {
    boolean compact = width < 710 || height < 420;
    boolean narrow = width < 545;
    var route = line()
        .gap(compact ? 6 : 17)
        .children(
            endpoint(s, id, table, false, compact),
            el().size(compact ? 20 : 30, compact ? 20 : 30)
                .radius(15)
                .center()
                .fill(StatementList.tint(t))
                .child(icon(Symbol.ARROW_RIGHT, Icon.Variant.ACCENT, 18)),
            target(s, compact));
    var bar =
        col().shrink(0).padding(compact ? 8 : 18, compact ? 10 : 19).gap(9).child(route);
    if (narrow && (height >= 450 || width < 410)) {
      bar.child(line().children(grow(el()), actions(s, true)));
    } else {
      route.children(el().size(1, 18).fill(t.border().subtle()), actions(s, compact));
    }
    if (compared == null || showWhere) {
      bar.child(line().children(muted(WHERE_LABEL), condition(s, app, t)));
    }
    if (compared != null && !where.strip().equals(compared.where())) {
      bar.child(muted(
              "Compare to take this condition. Review SQL and Save as script use the last comparison.")
          .wrapText()
          .key("condition-changed"));
    }
    return bar;
  }

  private El endpoint(State s, UUID connection, Table relation, boolean change, boolean compact) {
    var name = connection(s, connection);
    var path = path(relation);
    var t = Theme.CURRENT.get();
    var title = line()
        .children(
            clipped(strong(name).fontSize(14), name),
            change ? icon(Symbol.CHEVRON_DOWN, Icon.Variant.MUTED, 16) : null);
    var text = grow(col()).gap(4).children(title, clipped(muted(path).fontSize(12), path));
    var profile = s.profile(connection);
    var logo = compact || profile == null
        ? null
        : el().size(37, 37)
            .radius(9)
            .center()
            .fill(StatementList.tint(t))
            .child(icon(Logos.plain(profile.provider()), Icon.Variant.MUTED, 22));
    var end = grow(line()).gap(10).children(logo, text);
    if (!change) {
      return end.key("source").label("Source table");
    }
    return end.key("change-target")
        .role("button")
        .label("Change target table")
        .focusable()
        .focusRing(t.accent().edge())
        .radius(6)
        .cursor(Cursor.POINTER)
        .whenHovered(e -> e.fill(t.surface().hover()))
        .onPress(chooser::open);
  }

  private El target(State s, boolean compact) {
    if (compared != null && !chooser.isOpen() && running != Running.APPLYING) {
      return endpoint(s, target.id(), target.table(), true, compact);
    }
    if (target == null && !anyCandidate(s)) {
      var hint = "Open another table’s schema in Workspace to choose a target.";
      return grow(clipped(muted(hint), hint)).key("no-target");
    }
    // Only build and sort the full list while the chooser is open.
    List<Target> choices =
        chooser.isOpen() ? candidates(s) : Stream.ofNullable(target).toList();
    return grow(ComboBox.comboBox(
            choices,
            target,
            x -> label(s, x),
            chooser,
            running == Running.APPLYING ? null : x -> choose(s, x)))
        .key("target")
        .label("Target table");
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
        .label(WHERE_LABEL)
        .font(t.type().mono().font().get())
        .fontSize(t.type().mono().size())
        .codeWords()
        .onSelect((caret, _) -> whereCaret = caret)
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
        compared == null ? muted(paired(pairing)).wrapText().key("pairing") : null;
    };
  }

  // How the rows pair and which columns are left out.
  static String paired(Pairing pairing) {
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

  // In place of the grid where no difference is kept on this page.
  El noDifferences() {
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

  // What the status line says: how far a run has come, or what was found.
  String status() {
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
    long all = selectedChanges();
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
