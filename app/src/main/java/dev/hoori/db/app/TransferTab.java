package dev.hoori.db.app;

import static com.rethinkj.ui.El.col;
import static com.rethinkj.ui.El.row;
import static com.rethinkj.ui.kit.Button.Variant.GHOST;
import static com.rethinkj.ui.kit.Button.Variant.PRIMARY;
import static com.rethinkj.ui.kit.Button.Variant.SECONDARY;
import static com.rethinkj.ui.kit.Button.button;
import static com.rethinkj.ui.kit.Label.label;

import com.rethinkj.ui.El;
import com.rethinkj.ui.Style;
import com.rethinkj.ui.Work;
import com.rethinkj.ui.kit.Button;
import com.rethinkj.ui.kit.Callout;
import com.rethinkj.ui.kit.Card;
import com.rethinkj.ui.kit.Checkbox;
import com.rethinkj.ui.kit.DataGrid;
import com.rethinkj.ui.kit.Dialog;
import com.rethinkj.ui.kit.Form;
import com.rethinkj.ui.kit.Label;
import com.rethinkj.ui.kit.Menu;
import com.rethinkj.ui.kit.NumberField;
import com.rethinkj.ui.kit.Progress;
import com.rethinkj.ui.kit.Segmented;
import com.rethinkj.ui.kit.Select;
import com.rethinkj.ui.kit.TextField;
import com.rethinkj.ui.kit.Theme;
import dev.hoori.db.core.catalog.CatalogException;
import dev.hoori.db.core.catalog.Column;
import dev.hoori.db.core.catalog.Container;
import dev.hoori.db.core.catalog.Database;
import dev.hoori.db.core.catalog.ForeignKey;
import dev.hoori.db.core.catalog.Schema;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.connection.Capability;
import dev.hoori.db.core.connection.ConnectionProfile;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.connection.ServerVersion;
import dev.hoori.db.core.definition.Definition;
import dev.hoori.db.core.definition.Placement;
import dev.hoori.db.core.monitor.Credentials;
import dev.hoori.db.core.query.QueryException;
import dev.hoori.db.core.transfer.Batch;
import dev.hoori.db.core.transfer.Copier;
import dev.hoori.db.core.transfer.Report;
import dev.hoori.db.core.transfer.Selection;
import dev.hoori.db.core.transfer.Source;
import dev.hoori.db.core.transfer.Target;
import dev.hoori.db.core.transfer.Transfer;
import dev.hoori.db.core.transfer.Transfer.Commit;
import dev.hoori.db.core.transfer.Transfer.Existing;
import dev.hoori.db.core.transfer.Transfer.OnError;
import dev.hoori.db.core.transfer.Transfer.Tables;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Copy tables: the rows of tables of one connection's database or schema into the tables of the
 * same names, or of names given per table, of another connection, database or schema of the same
 * provider, or of the same under other names, in a tab, creating the tables the target lacks, or
 * all of them anew where asked. The source
 * and the target each have a session and lane of the tab's own, never the tree's, opened on their
 * database once their connection is connected; their databases, schemas and tables are read on it,
 * and the copy runs on it, as core's {@link Copier}. A copy shows how far it is, can be cancelled,
 * and ends with what was copied and what failed. While a copy runs, what would end it, as closing
 * the tab, disconnecting or deleting either connection or closing HooriDB, asks first, and goes on
 * once the copy has ended; ending a session cancels the copy, and the server rolls back what was
 * not committed. Only the app's thread uses it.
 */
final class TransferTab implements Tab, Guard.Guarded {

  static final String COPY_LABEL = "Copy";

  /** What the tables of the target are given where they have rows, in the order offered. */
  static final List<Existing> EXISTING_CHOICES = List.of(Existing.values());

  /** What the batches of the run are committed by, in the order offered. */
  static final List<Commit> COMMITS = List.of(Commit.values());

  /** What the run does at an error, in the order offered. */
  static final List<OnError> ON_ERRORS = List.of(OnError.values());

  /** What the run does with the target's tables, in the order offered. */
  static final List<Tables> TABLES = List.of(Tables.values());

  /** The most rows a batch may hold here. */
  static final int MOST_BATCH = 100_000;

  /** The most tables that the question before a drop names, the others counted. */
  static final int NAMED = 5;

  /** One end of the copy: a connection, its database and schema, and what was read of them. */
  static final class End {
    final String role; // "Source" or "Target", as its controls are labeled
    UUID id; // the connection, or null for none
    String database = ""; // as chosen, or the connection's own where empty
    String schema = ""; // as chosen, or the first where empty; empty without schemas
    Lane lane; // its session, or null while it has none
    private char[] password; // a copy for its session's words, while it has one
    private String opened; // the database the session was opened on
    List<String> databases; // the connection's, or null before they are read
    List<String> schemas; // the database's, or null before they are read; none without schemas
    List<Table> tables; // the database's or schema's, or null before they are read
    Lane.Asked reading; // what is read now, or null
    String problem; // why it cannot be read, or null
    final Menu.State connections = new Menu.State();
    final Menu.State databaseMenu = new Menu.State();
    final Menu.State schemaMenu = new Menu.State();

    End(String role, UUID id) {
      this.role = role;
      this.id = id;
    }

    /** Where its tables are, as chosen and read; null while that is not known. */
    Container container(Provider provider) {
      if (database.isEmpty()) {
        return null;
      }
      var of = new Database(database, false);
      if (!provider.supports(Capability.SCHEMAS, ServerVersion.UNKNOWN)) {
        return of;
      }
      return schema.isEmpty() ? null : new Schema(of, schema, false);
    }

    /**
     * Whether it is the same as the other, so that a copy would read what it writes: the same
     * database and schema of the same connection, or of another of the same server.
     */
    boolean same(State s, End other) {
      if (id == null
          || other.id == null
          || !database.equals(other.database)
          || !schema.equals(other.schema)) {
        return false;
      }
      if (id.equals(other.id)) {
        return true;
      }
      var mine = s.profile(id);
      var theirs = s.profile(other.id);
      return mine != null
          && theirs != null
          && mine.provider() == theirs.provider()
          && mine.host().equalsIgnoreCase(theirs.host())
          && mine.port() == theirs.port();
    }
  }

  // What a read of an end gave: its databases, the database taken, its schemas, the schema taken,
  // and its tables.
  private record Listing(
      List<String> databases,
      String database,
      List<String> schemas,
      String schema,
      List<Table> tables) {}

  final End source;
  final End target;
  private final Set<String> unchecked = new HashSet<>(); // the source's tables not to copy
  private final Map<String, Existing> existing = new HashMap<>(); // by table, where not STOP
  private final Map<String, Menu.State> existingMenus = new HashMap<>();
  private final Map<String, String> names = new HashMap<>(); // in the target, as typed, by table
  final DataGrid.Selection skippedSelection = new DataGrid.Selection(DataGrid.Mode.ROWS);
  Tables targetTables = Tables.CREATE_MISSING;
  final Menu.State allMenu = new Menu.State();
  Commit commit = Commit.TABLE;
  OnError onError = OnError.STOP;
  int batch = Transfer.DEFAULT_BATCH;
  Work running; // the copy under way, or null
  private AtomicReference<Report> last = new AtomicReference<>(); // as the copy last told it
  Report report; // how far the copy is, or how the last ended; null before one
  boolean cancelling; // the copy was cancelled and has not ended yet
  String failed; // why the last copy could not run, or null
  List<String> dropping; // the target's tables a copy would drop, while it asks first; or null
  private boolean closed;
  private final State state; // for close, which is called without one

  TransferTab(State state, UUID id, Container container) {
    this.state = state;
    this.source = new End("Source", id);
    this.target = new End("Target", id);
    if (container != null) {
      source.database = container.database().name();
      target.database = source.database;
      if (container instanceof Schema schema) {
        source.schema = schema.name();
      }
    }
  }

  /** The connection the tab was opened on, which colors it. */
  UUID id() {
    return source.id;
  }

  /** Whether a copy runs, or the reads before it. */
  boolean busy() {
    return running != null || source.reading != null || target.reading != null;
  }

  /** Opens both ends' sessions where they have none and reads them. */
  void open(State s) {
    open(s, source);
    open(s, target);
  }

  /** The connection connected: an end on it that has no session opens one now. */
  void connected(State s, UUID id) {
    for (var end : List.of(source, target)) {
      if (id.equals(end.id) && end.lane == null) {
        open(s, end);
      }
    }
  }

  /** The connection ended: an end on it loses its session, and a copy on it is cancelled. */
  void ended(State s, UUID id) {
    for (var end : List.of(source, target)) {
      if (id.equals(end.id)) {
        if (running != null) {
          cancel();
        }
        closeSession(s, end);
        end.problem = "Its connection is not connected.";
      }
    }
  }

  /** Whether an end is on the connection. */
  @Override
  public boolean on(UUID id) {
    return id.equals(source.id) || id.equals(target.id);
  }

  /** Ends both sessions, as before HooriDB closes; the tab stays. */
  void end(State s) {
    if (running != null) {
      cancel();
    }
    closeSession(s, source);
    closeSession(s, target);
  }

  @Override
  public void close() {
    closed = true;
    end(state);
  }

  // Opens the end's session on its database, anew where it had one, and reads it.
  private void open(State s, End end) {
    if (closed) {
      return;
    }
    closeSession(s, end);
    end.databases = null;
    end.schemas = null;
    end.tables = null;
    end.problem = null;
    var profile = end.id == null ? null : s.profile(end.id);
    if (profile == null) {
      end.problem = "Choose a connection.";
      return;
    }
    // The source only reads, on a session that the server keeps from writing, as the tree's:
    // a view whose function writes changes nothing as its rows are copied.
    var session = end == source
        ? s.catalog.browsingSession(s, end.id, end.database)
        : s.catalog.session(s, end.id, end.database);
    if (session == null) {
      end.problem = "Connect " + State.name(profile) + " first, in the tree.";
      return;
    }
    end.password = session.password(); // what it says is checked against it
    end.lane = session.lane();
    end.opened = end.database;
    read(s, end);
  }

  private void closeSession(State s, End end) {
    if (end.reading != null) {
      end.reading.cancel();
      end.reading = null;
    }
    if (end.lane != null) {
      Teller.close(s, end.lane, end.id, end.password, "the copy's session", end == source);
      end.lane = null;
    }
    if (end.password != null) {
      Arrays.fill(end.password, '\0');
      end.password = null;
    }
  }

  // What a server said, its words without either end's password.
  private String words(String said) {
    var shown = said;
    for (var end : List.of(source, target)) {
      shown = Credentials.without(shown, end.password);
    }
    return shown;
  }

  // The report with what the servers said in it without either end's password.
  private Report words(Report report) {
    if (report == null) {
      return null;
    }
    var entries = report.tables().stream()
        .map(e -> e.with(e.problem() == null ? null : words(e.problem())))
        .toList();
    var skipped = report.skipped().stream()
        .map(r -> new Report.Skipped(r.copy(), r.row(), r.key(), words(r.message())))
        .toList();
    return new Report(
        report.stage(),
        report.problem() == null ? null : words(report.problem()),
        entries,
        skipped);
  }

  // Reads the end's databases, schemas and tables, on its session, for what is chosen.
  private void read(State s, End end) {
    var profile = s.profile(end.id);
    if (end.lane == null || profile == null) {
      return;
    }
    if (end.reading != null) {
      end.reading.cancel();
    }
    var provider = profile.provider();
    var database = end.database;
    var schema = end.schema;
    end.tables = null;
    end.problem = null; // what failed to be read before
    end.reading = end.lane.ask(
        s.app,
        "read the tables to copy",
        Lane.Priority.VIEW,
        link -> list(link, provider, database, schema),
        listing -> {
          end.reading = null;
          end.databases = listing.databases();
          end.database = listing.database();
          end.schemas = listing.schemas();
          end.schema = listing.schema();
          end.tables = listing.tables();
          if (end == source) {
            existingMenus.keySet().retainAll(names(end.tables));
          }
        },
        error -> {
          end.reading = null;
          end.problem = error instanceof InterruptedException
              ? "Its session closed."
              : words(State.messageOf(error));
        });
  }

  // What the end holds: the database taken is the one chosen, else the session's own, else the
  // one there is; the schema is the one chosen, else public, else the first.
  private static Listing list(Servers.Link link, Provider provider, String database, String schema)
      throws CatalogException {
    var databases =
        link.databases().stream().filter(d -> !d.system()).map(Database::name).toList();
    var db = chosen(database, link.database(), databases);
    if (db.isEmpty()) {
      return new Listing(databases, "", List.of(), "", null);
    }
    var of = new Database(db, false);
    Container container = of;
    var schemas = List.<String>of();
    var taken = "";
    if (provider.supports(Capability.SCHEMAS, ServerVersion.UNKNOWN)) {
      schemas =
          link.schemas(of).stream().filter(x -> !x.system()).map(Schema::name).toList();
      taken = schemaOf(schema, schemas);
      if (taken.isEmpty()) {
        return new Listing(databases, db, schemas, "", List.of());
      }
      container = new Schema(of, taken, false);
    }
    var tables = link.tables(container).stream()
        .filter(t -> t.kind() == Table.Kind.TABLE)
        .toList();
    return new Listing(databases, db, schemas, taken, tables);
  }

  // The name chosen where it is not empty, else the one given where there is one, else the only one
  // of the names, else none.
  private static String chosen(String name, String given, List<String> names) {
    if (!name.isEmpty()) {
      return name;
    }
    if (given != null) {
      return given;
    }
    return names.size() == 1 ? names.getFirst() : "";
  }

  // The schema chosen where the database has it, else public, else its first, else none.
  private static String schemaOf(String schema, List<String> schemas) {
    if (schemas.contains(schema)) {
      return schema;
    }
    if (schemas.contains("public")) {
      return "public";
    }
    return schemas.isEmpty() ? "" : schemas.getFirst();
  }

  private static Set<String> names(List<Table> tables) {
    var names = new HashSet<String>();
    if (tables != null) {
      tables.forEach(t -> names.add(t.name()));
    }
    return names;
  }

  // The choices

  // Another connection for the end; the target follows a source of another provider.
  private void choose(State s, End end, UUID id) {
    if (id.equals(end.id) || running != null) {
      return;
    }
    var was = provider(s, end);
    end.id = id;
    end.database = "";
    end.schema = "";
    report = null;
    open(s, end);
    if (end == source) {
      unchecked.clear();
      existing.clear();
      names.clear();
      if (was != provider(s, source)) {
        target.id = source.id;
        target.database = "";
        target.schema = "";
        open(s, target);
      }
    }
  }

  private void chooseDatabase(State s, End end, String database) {
    if (database.equals(end.database) || running != null) {
      return;
    }
    end.database = database;
    end.schema = "";
    report = null;
    if (end == source) {
      unchecked.clear();
      existing.clear();
      names.clear();
    }
    // A database of PostgreSQL needs a session of its own; MariaDB and MySQL read any.
    var profile = s.profile(end.id);
    if (profile != null
        && profile.provider().supports(Capability.CONNECTION_PER_DATABASE, ServerVersion.UNKNOWN)) {
      open(s, end);
    } else {
      read(s, end);
    }
  }

  private void chooseSchema(State s, End end, String schema) {
    if (schema.equals(end.schema) || running != null) {
      return;
    }
    end.schema = schema;
    report = null;
    if (end == source) {
      unchecked.clear();
      existing.clear();
      names.clear();
    }
    read(s, end);
  }

  private static Provider provider(State s, End end) {
    var profile = end.id == null ? null : s.profile(end.id);
    return profile == null ? null : profile.provider();
  }

  Existing existing(String table) {
    return existing.getOrDefault(table, Existing.STOP);
  }

  /** The name the source's table takes in the target: the one typed, else its own. */
  String targetName(String table) {
    var typed = names.get(table);
    return typed == null || typed.isBlank() ? table : typed.strip();
  }

  /** The source's tables checked, in their order. */
  List<Table> checked() {
    if (source.tables == null) {
      return List.of();
    }
    return source.tables.stream().filter(t -> !unchecked.contains(t.name())).toList();
  }

  /** Why the copy cannot run now, in words for the user; null where it can. */
  String blocked(State s) {
    for (var end : List.of(source, target)) {
      if (reading(end)) {
        return null; // the view says that it reads
      }
      var why = blocked(s, end);
      if (why != null) {
        return why;
      }
    }
    var profile = s.profile(target.id);
    if (profile != null && profile.readOnly()) {
      return "The target connection is read-only: nothing can be copied into it.";
    }
    if (checked().isEmpty()) {
      return "Check the tables to copy.";
    }
    var into = source.same(s, target) ? intoRead() : null;
    if (into != null) {
      return into;
    }
    var taken = new HashSet<String>();
    for (var table : checked()) {
      var name = targetName(table.name());
      if (!taken.add(name)) {
        return "Two tables go into " + name + " in the target: give one of them another name.";
      }
    }
    return null;
  }

  // Where the source and the target are the same, why a table would go into itself or into one
  // the copy reads; null where none would. A table may go beside itself, under another name.
  private String intoRead() {
    var read = names(checked());
    var into = checked().stream()
        .map(t -> targetName(t.name()))
        .filter(name -> read.stream().anyMatch(name::equalsIgnoreCase))
        .findFirst();
    return into.map(name -> "The source and the target are the same: choose another target"
            + " database" + (target.schemas == null || target.schemas.isEmpty() ? "" : " or schema")
            + ", or give " + name + " a name in the target that no table copied has.")
        .orElse(null);
  }

  // Whether the end reads what it needs, without a problem so far.
  private static boolean reading(End end) {
    return end.problem == null && (end.lane == null || end.tables == null) && end.reading != null;
  }

  // What of the end stands in the way of a copy, or null.
  private String blocked(State s, End end) {
    if (end.problem != null) {
      return end.role + ": " + end.problem;
    }
    if (end.lane == null || end.tables == null) {
      return end.role + ": choose its database" + (end.schemas == null ? "." : " and schema.");
    }
    var provider = provider(s, end);
    if (provider == null || end.container(provider) != null) {
      return null;
    }
    var part = provider.supports(Capability.SCHEMAS, ServerVersion.UNKNOWN) ? "schema" : "database";
    return end.role + ": choose its " + part + ".";
  }

  // The run

  /**
   * Copies the tables checked, on the two sessions, unless it cannot now; where it would drop
   * tables of the target, it asks first.
   */
  void copy(State s) {
    if (running != null || blocked(s) != null || source.reading != null || target.reading != null) {
      return;
    }
    var dropped = dropped();
    if (!dropped.isEmpty()) {
      dropping = dropped;
      return;
    }
    run(s);
  }

  // The tables of the target, as last read, that the copy would drop and create anew.
  private List<String> dropped() {
    if (targetTables != Tables.DROP_AND_CREATE) {
      return List.of();
    }
    var there = names(target.tables);
    return checked().stream()
        .map(table -> targetName(table.name()))
        .filter(there::contains)
        .toList();
  }

  // Runs the copy of the tables checked.
  private void run(State s) {
    var provider = provider(s, source);
    var into = target.container(provider);
    var copies = checked().stream()
        .map(t -> new Transfer.Copy(
            t, new Table(into, targetName(t.name()), Table.Kind.TABLE), existing(t.name())))
        .toList();
    var transfer = new Transfer(copies, targetTables, commit, onError, batch);
    var targetId = target.id;
    var from = source(source.lane, provider);
    var to = target(target.lane, provider);
    var told = new AtomicReference<Report>();
    last = told;
    report = null;
    failed = null;
    cancelling = false;
    running = s.app.background(
        "copy tables",
        (Work.Progress<Report> progress) -> Copier.run(transfer, from, to, r -> {
          told.set(r);
          progress.report(r);
        }),
        r -> report = words(r),
        r -> {
          running = null;
          report = words(r);
          var made = r.tables().stream().anyMatch(Report.Entry::created);
          if (made
              || r.stage() == Report.Stage.DONE && r.in(Report.State.FAILED).isEmpty()) {
            read(s, target); // what the target holds now
          }
          if (made) {
            // The tree shows the tables created once it reads them again.
            s.catalog.refresh(
                s,
                switch (into) {
                  case Database d -> new Node.OfDatabase(targetId, d);
                  case Schema x -> new Node.OfSchema(targetId, x);
                });
          }
          settle(s);
        },
        e -> {
          running = null;
          failed = words(State.messageOf(e));
          settle(s);
        });
  }

  /** Cancels the copy under way: what it wrote and did not commit is rolled back. */
  void cancel() {
    if (running == null || cancelling) {
      return;
    }
    cancelling = true;
    var work = running;
    var told = last;
    work.cancel();
    work.onEnd(() -> {
      if (running == work) {
        running = null;
        cancelling = false;
        report = words(told.get());
        settle(state);
      }
    });
  }

  /** The question before a copy that drops tables of the target, while it asks; or null. */
  El dropQuestion(State s) {
    var dropped = dropping;
    if (dropped == null) {
      return null;
    }
    Theme t = Theme.CURRENT.get();
    var provider = provider(s, target);
    var named = dropped.size() <= NAMED + 1
        ? String.join(", ", dropped)
        : String.join(", ", dropped.subList(0, NAMED)) + " and " + (dropped.size() - NAMED)
            + " more";
    var text = (dropped.size() == 1 ? "The target's table " : "The target's tables ") + named
        + (dropped.size() == 1
            ? " is dropped with all its rows"
            : " are dropped with all their rows")
        + ", and created anew from the source.";
    if (provider != null
        && !provider.supports(Capability.TRANSACTIONAL_DDL, ServerVersion.UNKNOWN)) {
      text += " " + provider.displayName() + " commits a drop at once: where a table cannot be"
          + " created after it, it stays dropped.";
    }
    El drop = button(
            PRIMARY,
            dropped.size() == 1 ? "Drop and copy" : "Drop " + dropped.size() + " and copy",
            () -> {
              dropping = null;
              run(s);
            },
            Button.options().tone(Button.Tone.DANGER))
        .key("drop-go");
    return Dialog.dialog(
            dropped.size() == 1 ? "Drop a table?" : "Drop " + dropped.size() + " tables?",
            col()
                .w(ConnectionDialog.width())
                .gap(t.space().m())
                .child(label(text).wrapText()),
            List.of(
                button(SECONDARY, ConsoleTab.CANCEL_BUTTON, () -> dropping = null)
                    .key("drop-cancel"),
                drop),
            () -> dropping = null)
        .key("transfer-drop");
  }

  // The question

  @Override
  public UUID connectionId() {
    return source.id;
  }

  /** A copy that runs is at stake: what would end it asks first. */
  @Override
  public boolean atStake(Guard.Scope scope) {
    return scope != Guard.Scope.TRANSACTION && running != null;
  }

  private Guard.Pending.Question asked(State s) {
    return s.guard.pending instanceof Guard.Pending.Question question && question.tab() == this
        ? question
        : null;
  }

  @Override
  public El question(State s) {
    var asked = asked(s);
    if (asked == null) {
      return null;
    }
    Theme t = Theme.CURRENT.get();
    var content = col()
        .w(ConnectionDialog.width())
        .gap(t.space().m())
        .child(label(s.title(this) + " is copying tables. Stop the copy before " + asked.what()
                + "? What it wrote and did not commit is rolled back.")
            .wrapText())
        .child(
            cancelling
                ? row()
                    .gap(t.space().s())
                    .align(Style.Align.CENTER)
                    .child(Progress.spinner().label("Stopping"))
                    .child(label(Label.Variant.MUTED, "Stopping the copy…"))
                : null);
    var buttons = List.of(
        button(SECONDARY, ConsoleTab.CANCEL_BUTTON, () -> answer(s, false)).key("answer-cancel"),
        button(
                PRIMARY,
                "Stop the copy",
                cancelling ? null : () -> answer(s, true),
                Button.options().tone(Button.Tone.DANGER))
            .key("answer-stop"));
    return Dialog.dialog("Stop the copy?", content, buttons, () -> answer(s, false))
        .key("transfer-question");
  }

  // The question's answer: the copy stops, and the act goes on once it has ended; or it runs on,
  // and the act is given up.
  private void answer(State s, boolean stop) {
    if (asked(s) == null) {
      return;
    }
    if (!stop) {
      s.guard.pending = null;
      return;
    }
    cancel();
    settle(s);
  }

  // The copy ended: an act that asked goes on.
  private void settle(State s) {
    var asked = asked(s);
    if (asked != null && !atStake(asked.scope())) {
      s.guard.pending = null;
      asked.then().run();
    }
  }

  // The call on the lane, waited for, failing as it failed; a lane that failed as it opened fails
  // as a lost connection, which a call before would have found.
  private static <T> T on(Lane lane, Lane.Call<T> call)
      throws QueryException, CatalogException, InterruptedException {
    try {
      return lane.call(call);
    } catch (QueryException | CatalogException | InterruptedException | RuntimeException e) {
      throw e;
    } catch (Exception e) {
      throw QueryException.of(QueryException.Failure.CONNECTION_LOST, e.getMessage());
    }
  }

  // The call on the lane, waited for to its end even where the run is cancelled meanwhile, as
  // what ends a transaction must be known: a commit that a cancel came too late for committed.
  // The interrupt stays for the run's next call to find.
  private static <T> T through(Lane lane, Lane.Call<T> call)
      throws QueryException, CatalogException, InterruptedException {
    var future = lane.submit(call);
    boolean interrupted = false;
    try {
      while (true) {
        try {
          return future.get();
        } catch (InterruptedException _) {
          interrupted = true;
        } catch (CancellationException _) {
          throw new InterruptedException("The lane was closed");
        } catch (ExecutionException e) {
          switch (e.getCause()) {
            case QueryException q -> throw q;
            case CatalogException c -> throw c;
            case RuntimeException r -> throw r;
            case InterruptedException i -> throw i;
            case Throwable other ->
              throw QueryException.of(QueryException.Failure.CONNECTION_LOST, other.getMessage());
          }
        }
      }
    } finally {
      if (interrupted) {
        Thread.currentThread().interrupt();
      }
    }
  }

  // The source's calls, each on its lane, waited for: an interrupt cancels the one that runs.
  private static Source source(Lane lane, Provider provider) {
    return new Source() {
      @Override
      public Provider provider() {
        return provider;
      }

      @Override
      public void prepare() throws QueryException, CatalogException, InterruptedException {
        on(lane, link -> {
          link.source().prepare();
          return null;
        });
      }

      @Override
      public List<Column> columns(Table table)
          throws QueryException, CatalogException, InterruptedException {
        return on(lane, link -> link.source().columns(table));
      }

      @Override
      public long count(Table table) throws QueryException, CatalogException, InterruptedException {
        return on(lane, link -> link.source().count(table));
      }

      @Override
      public Definition definition(Table table, Placement placement)
          throws QueryException, CatalogException, InterruptedException {
        return on(lane, link -> link.source().definition(table, placement));
      }

      @Override
      public String identity() throws QueryException, CatalogException, InterruptedException {
        return on(lane, link -> link.source().identity());
      }

      @Override
      public Reading read(Selection selection)
          throws QueryException, CatalogException, InterruptedException {
        var reading = on(lane, link -> link.source().read(selection));
        return new Reading() {
          @Override
          public Batch next(int count, long budget)
              throws QueryException, CatalogException, InterruptedException {
            return on(lane, link -> reading.next(count, budget));
          }

          @Override
          public void close() throws QueryException, CatalogException, InterruptedException {
            on(lane, link -> {
              reading.close();
              return null;
            });
          }
        };
      }
    };
  }

  // The target's calls, each on its lane, as the source's.
  private static Target target(Lane lane, Provider provider) {
    return new Target() {
      private volatile Boolean readOnly;

      @Override
      public Provider provider() {
        return provider;
      }

      @Override
      public boolean readOnly() {
        if (readOnly == null) {
          try {
            readOnly = on(lane, link -> link.target().readOnly());
          } catch (InterruptedException _) {
            Thread.currentThread().interrupt(); // the run's cancel, which its next call finds
            return false;
          } catch (QueryException | CatalogException | RuntimeException _) {
            return false; // the next call says why the session cannot be used
          }
        }
        return readOnly;
      }

      @Override
      public void prepare() throws QueryException, CatalogException, InterruptedException {
        on(lane, link -> {
          link.target().prepare();
          return null;
        });
      }

      @Override
      public String identity() throws QueryException, CatalogException, InterruptedException {
        return on(lane, link -> link.target().identity());
      }

      @Override
      public OptionalLong statementLimit()
          throws QueryException, CatalogException, InterruptedException {
        return on(lane, link -> link.target().statementLimit());
      }

      @Override
      public Shape shape(Table table)
          throws QueryException, CatalogException, InterruptedException {
        return on(lane, link -> link.target().shape(table));
      }

      @Override
      public List<ForeignKey> foreignKeys(Table table)
          throws QueryException, CatalogException, InterruptedException {
        return on(lane, link -> link.target().foreignKeys(table));
      }

      @Override
      public boolean hasRows(Table table)
          throws QueryException, CatalogException, InterruptedException {
        return on(lane, link -> link.target().hasRows(table));
      }

      @Override
      public boolean keyChecks(boolean on)
          throws QueryException, CatalogException, InterruptedException {
        return on(lane, link -> link.target().keyChecks(on));
      }

      @Override
      public long unmatched(ForeignKey key)
          throws QueryException, CatalogException, InterruptedException {
        return on(lane, link -> link.target().unmatched(key));
      }

      @Override
      public Set<String> taken(Table table)
          throws QueryException, CatalogException, InterruptedException {
        return on(lane, link -> link.target().taken(table));
      }

      @Override
      public boolean transactional(Table table)
          throws QueryException, CatalogException, InterruptedException {
        return on(lane, link -> link.target().transactional(table));
      }

      @Override
      public void begin() throws QueryException, CatalogException, InterruptedException {
        on(lane, link -> {
          link.target().begin();
          return null;
        });
      }

      @Override
      public long empty(Table table) throws QueryException, CatalogException, InterruptedException {
        return on(lane, link -> link.target().empty(table));
      }

      @Override
      public long write(Table table, List<String> columns, List<List<Object>> rows)
          throws QueryException, CatalogException, InterruptedException {
        return on(lane, link -> link.target().write(table, columns, rows));
      }

      @Override
      public Written writeEach(
          Table table, List<String> columns, List<List<Object>> rows, boolean transactional)
          throws QueryException, CatalogException, InterruptedException {
        return on(lane, link -> link.target().writeEach(table, columns, rows, transactional));
      }

      @Override
      public void execute(Table table, List<String> statements)
          throws QueryException, CatalogException, InterruptedException {
        on(lane, link -> {
          link.target().execute(table, statements);
          return null;
        });
      }

      @Override
      public void written(Table table, List<String> columns)
          throws QueryException, CatalogException, InterruptedException {
        on(lane, link -> {
          link.target().written(table, columns);
          return null;
        });
      }

      @Override
      public void commit() throws QueryException, CatalogException, InterruptedException {
        through(lane, link -> {
          link.target().commit();
          return null;
        });
      }

      @Override
      public void rollback() throws QueryException, CatalogException, InterruptedException {
        through(lane, link -> {
          link.target().rollback();
          return null;
        });
      }

      @Override
      public void end() throws QueryException, CatalogException, InterruptedException {
        through(lane, link -> {
          link.target().end();
          return null;
        });
      }
    };
  }

  // The view

  /** The tab's content: the two ends, the tables, the options, and how far a copy is. */
  El view(State s) {
    Theme t = Theme.CURRENT.get();
    var runs = running != null;
    var blocked = blocked(s);
    var copy = button(
            PRIMARY,
            runs ? "Copying" : COPY_LABEL,
            runs || blocked != null || source.reading != null || target.reading != null
                ? null
                : () -> copy(s))
        .key("transfer-copy")
        .label(COPY_LABEL);
    var cancel = button(
            SECONDARY,
            cancelling ? "Cancelling" : "Cancel",
            runs && !cancelling ? this::cancel : null)
        .key("transfer-cancel")
        .label("Cancel the copy");
    var actions = row()
        .gap(t.space().s())
        .align(Style.Align.CENTER)
        .child(copy)
        .child(runs ? cancel : null)
        .child(
            blocked == null || runs
                ? null
                : label(Label.Variant.MUTED, blocked).wrapText().grow(1).key("transfer-blocked"));
    var body = col()
        .wFull()
        .gap(t.space().l())
        .padding(t.space().l())
        .child(row()
            .wFull()
            .gap(t.space().l())
            .child(endView(s, source).grow(1))
            .child(endView(s, target).grow(1)))
        .child(tablesView())
        .child(optionsView())
        .child(actions)
        .child(statusView());
    return col()
        .wFull()
        .hFull()
        .key("transfer")
        .child(body.scroll().scrollbars(t.scrollbars()).grow(1));
  }

  // The connection, database and schema of an end.
  private El endView(State s, End end) {
    Theme t = Theme.CURRENT.get();
    var runs = running != null;
    var provider = provider(s, source);
    var profiles = s.profiles.stream()
        .filter(p -> !p.provider().keepsDocuments())
        .filter(p -> end == source || provider == null || p.provider() == provider)
        .map(ConnectionProfile::id)
        .toList();
    var role = end.role;
    var lower = role.toLowerCase(java.util.Locale.ROOT);
    var connection = Select.select(
            profiles,
            end.id,
            id -> {
              var p = s.profile(id);
              return p == null ? "None" : GoTo.label(p, s.profiles);
            },
            end.connections,
            runs ? null : id -> choose(s, end, id))
        .key(lower + "-connection")
        .label(role + " connection");
    var fields = new ArrayList<Form.Entry>();
    fields.add(Form.field("Connection", connection));
    fields.add(Form.field("Database", databaseSelect(s, end, runs)));
    if (provider != null && provider.supports(Capability.SCHEMAS, ServerVersion.UNKNOWN)) {
      fields.add(Form.field("Schema", schemaSelect(s, end, runs)));
    }
    var card = col()
        .gap(t.space().s())
        .child(label(Label.Variant.SECTION, role))
        .child(Form.form(Form.Labels.BESIDE, fields.toArray(Form.Entry[]::new)));
    if (end.reading != null) {
      card.child(Progress.spinner().label("Reading " + lower + " tables"));
    }
    if (end.problem != null) {
      card.child(problem(s, end).key(lower + "-problem"));
    }
    return Card.card(card).key(lower);
  }

  // The end's databases, with the one chosen where the list lacks it.
  private El databaseSelect(State s, End end, boolean runs) {
    var databases = new ArrayList<String>();
    if (end.databases != null) {
      databases.addAll(end.databases);
    }
    if (!end.database.isEmpty() && !databases.contains(end.database)) {
      databases.addFirst(end.database);
    }
    var lower = end.role.toLowerCase(java.util.Locale.ROOT);
    return Select.select(
            databases,
            end.database.isEmpty() ? null : end.database,
            n -> n,
            end.databaseMenu,
            runs ? null : n -> chooseDatabase(s, end, n))
        .key(lower + "-database")
        .label(end.role + " database");
  }

  private El schemaSelect(State s, End end, boolean runs) {
    var lower = end.role.toLowerCase(java.util.Locale.ROOT);
    return Select.select(
            end.schemas == null ? List.<String>of() : end.schemas,
            end.schema.isEmpty() ? null : end.schema,
            n -> n,
            end.schemaMenu,
            runs ? null : n -> chooseSchema(s, end, n))
        .key(lower + "-schema")
        .label(end.role + " schema");
  }

  // Why the end was not read, with Connect where its connection is not connected.
  private static El problem(State s, End end) {
    var profile = end.id == null ? null : s.profile(end.id);
    var actions = profile == null || s.catalog.connected(end.id)
        ? new El[] {}
        : new El[] {
          button(SECONDARY, "Connect", () -> s.catalog.connect(s, end.id))
              .label("Connect " + State.name(profile))
        };
    return Callout.callout(Callout.Kind.WARNING, end.role + " not read", end.problem, actions);
  }

  // A table of the source, to check, with whether the target has it or how far its copy is, its
  // name in the target, and what is done where it has rows, which a table created has not.
  private El tableLine(int i, String name, Report.Entry entry, Set<String> there) {
    Theme t = Theme.CURRENT.get();
    var runs = running != null;
    var key = "table-" + i;
    var into = targetName(name);
    var made =
        targetTables == Tables.DROP_AND_CREATE || target.tables != null && !there.contains(into);
    var box = Checkbox.checkbox(!unchecked.contains(name), name, runs ? null : () -> toggle(name))
        .grow(1);
    var line = row()
        .key(key)
        .role("listitem")
        .label(name)
        .wFull()
        .h(t.size().control())
        .gap(t.space().m())
        .align(Style.Align.CENTER)
        .padding(0, t.space().m())
        .child(box);
    if (entry != null) {
      line.child(label(Label.Variant.MUTED, state(entry)).key(key + "-state"));
    } else if (target.tables != null) {
      line.child(label(Label.Variant.MUTED, presence(there.contains(into))).key(key + "-target"));
    }
    line.child(TextField.textField(
            names.getOrDefault(name, name), name, runs ? null : v -> names.put(name, v))
        .key(key + "-name")
        .label(name + " in the target")
        .w(8 * t.size().control()));
    var width = 9 * t.size().control();
    if (made) {
      return line.child(row().w(width).key(key + "-created"));
    }
    return line.child(Select.select(
            EXISTING_CHOICES,
            existing(name),
            TransferTab::title,
            existingMenus.computeIfAbsent(name, n -> new Menu.State()),
            runs ? null : v -> existing.put(name, v))
        .key(key + "-existing")
        .label("Where " + name + " has rows")
        .w(width));
  }

  // Whether the target has the table, and what the run does with it.
  private String presence(boolean there) {
    if (!there) {
      return "Not in the target: created first";
    }
    return targetTables == Tables.DROP_AND_CREATE
        ? "In the target: dropped and created"
        : "In the target";
  }

  // The source's tables, each to check, with whether the target has it and what is done where it
  // has rows, and, once a copy ran, how far it is.
  private El tablesView() {
    Theme t = Theme.CURRENT.get();
    var runs = running != null;
    var list = col().key("transfer-tables").role("list").label("Tables").wFull();
    if (source.tables == null) {
      list.child(label(Label.Variant.MUTED, "The source's tables are read once it is chosen.")
          .padding(t.space().m()));
    } else if (source.tables.isEmpty()) {
      list.child(label(Label.Variant.MUTED, "The source holds no tables.")
          .padding(t.space().m()));
    }
    var there = names(target.tables);
    var entries = new HashMap<String, Report.Entry>();
    if (report != null) {
      report.tables().forEach(e -> entries.put(e.copy().from().name(), e));
    }
    var tables = source.tables == null ? List.<Table>of() : source.tables;
    for (var i = 0; i < tables.size(); i++) {
      list.child(tableLine(i, tables.get(i).name(), entries.get(tables.get(i).name()), there));
    }
    var header = row()
        .wFull()
        .gap(t.space().s())
        .align(Style.Align.CENTER)
        .child(label(Label.Variant.SECTION, "Tables").grow(1))
        .child(button(GHOST, "All", runs ? null : unchecked::clear).label("Check all tables"))
        .child(button(GHOST, "None", runs ? null : () -> unchecked.addAll(names(source.tables)))
            .label("Check no table"))
        .child(label(Label.Variant.MUTED, "Name in the target").w(8 * t.size().control()))
        .child(label(Label.Variant.MUTED, "Where the target has rows"))
        .child(Select.select(
                EXISTING_CHOICES,
                tables.stream().map(table -> existing(table.name())).distinct().count() == 1
                    ? existing(tables.getFirst().name())
                    : null,
                TransferTab::title,
                allMenu,
                runs ? null : v -> tables.forEach(table -> existing.put(table.name(), v)))
            .key("transfer-existing-all")
            .label("Where any target has rows")
            .w(9 * t.size().control()));
    return col().wFull().gap(t.space().s()).child(header).child(Card.flush(list).wFull());
  }

  private void toggle(String name) {
    if (!unchecked.remove(name)) {
      unchecked.add(name);
    }
  }

  private El optionsView() {
    Theme t = Theme.CURRENT.get();
    var runs = running != null;
    return Form.form(
            Form.Labels.BESIDE,
            Form.field(
                "Target tables",
                Segmented.segmented(
                        TABLES,
                        targetTables,
                        TransferTab::title,
                        runs ? null : v -> targetTables = v)
                    .key("transfer-tables-option")
                    .label("Target tables")),
            Form.field(
                "Commit",
                Segmented.segmented(
                        COMMITS, commit, TransferTab::title, runs ? null : v -> commit = v)
                    .key("transfer-commit")
                    .label("Commit")),
            Form.field(
                "At an error",
                Segmented.segmented(
                        ON_ERRORS, onError, TransferTab::title, runs ? null : v -> onError = v)
                    .key("transfer-on-error")
                    .label("At an error")),
            Form.field(
                "Rows per batch",
                NumberField.numberField(batch, 1, MOST_BATCH, 100, runs ? null : v -> batch = v)
                    .key("transfer-batch")
                    .label("Rows per batch")
                    .w(6 * t.size().control())))
        .key("transfer-options");
  }

  // How far the copy is, or how it ended.
  private El statusView() {
    if (failed != null) {
      return Callout.callout(Callout.Kind.DANGER, "The copy could not run", failed)
          .key("transfer-failed");
    }
    if (report == null) {
      return running == null
          ? null
          : row()
              .gap(Theme.CURRENT.get().space().s())
              .align(Style.Align.CENTER)
              .key("transfer-starting")
              .child(Progress.spinner())
              .child(label(Label.Variant.MUTED, "Reading what the tables need"));
    }
    var copied = report.in(Report.State.COPIED);
    long rows = report.written();
    return switch (report.stage()) {
      case PREPARING ->
        Progress.labeled("Reading the tables", 0, tables(report.tables().size()))
            .wFull()
            .key("transfer-progress");
      case CREATING, COPYING, FINISHING -> progressView();
      case DONE -> {
        var failures = report.in(Report.State.FAILED);
        if (!failures.isEmpty()) {
          yield withSkipped(Callout.callout(
                  Callout.Kind.WARNING,
                  "Copied " + copied.size() + " of " + tables(report.tables().size()),
                  ended(failures(failures) + skippedLine()))
              .key("transfer-done"));
        }
        var kind = report.problem() == null && report.skippedRows() == 0
            ? Callout.Kind.SUCCESS
            : Callout.Kind.WARNING;
        yield withSkipped(Callout.callout(
                kind,
                "Copied",
                ended(tables(copied.size()) + ", " + ConsoleTab.rows(rows) + "." + skippedLine()))
            .key("transfer-done"));
      }
      case STOPPED ->
        withSkipped(Callout.callout(
                Callout.Kind.DANGER,
                "The copy stopped at a failure",
                ended(failures(report.in(Report.State.FAILED))
                    + (copied.isEmpty()
                        ? ""
                        : "\n" + tables(copied.size()) + " copied before, " + ConsoleTab.rows(rows)
                            + ".")
                    + skippedLine()))
            .key("transfer-stopped"));
      case CANCELLED ->
        withSkipped(
            report.problem() == null
                ? Callout.callout(
                        Callout.Kind.INFO,
                        "Cancelled",
                        tables(copied.size()) + " copied, " + kept() + " in all; what was not"
                            + " committed was rolled back." + skippedLine())
                    .key("transfer-cancelled")
                : Callout.callout(
                        Callout.Kind.WARNING,
                        "Cancelled, but not cleanly",
                        tables(copied.size()) + " copied, " + kept() + " in all.\n"
                            + report.problem() + skippedLine())
                    .key("transfer-cancelled"));
      case REFUSED ->
        Callout.callout(Callout.Kind.DANGER, "The copy was refused", report.problem())
            .key("transfer-refused");
    };
  }

  private El progressView() {
    var total = report.total();
    var at = report.tables().stream()
        .filter(e -> e.state() == Report.State.COPYING
            || e.state() == Report.State.EMPTYING
            || e.state() == Report.State.CREATING
            || e.state() == Report.State.FINISHING)
        .findFirst();
    var what = at.map(e -> switch (e.state()) {
          case CREATING -> "Creating " + e.copy().to().name();
          case EMPTYING -> "Emptying " + e.copy().to().name();
          case FINISHING -> "Adding the indexes and keys of " + e.copy().to().name();
          default -> "Copying " + e.copy().from().name();
        })
        .orElse(report.stage() == Report.Stage.CREATING ? "Creating the tables" : "Copying");
    long rows = report.written();
    double fraction = total.isPresent() && total.getAsLong() > 0
        ? Math.min(1, (double) rows / total.getAsLong())
        : 0;
    var detail = total.isPresent()
        ? ConsoleTab.rows(rows) + " of " + ConsoleTab.rows(total.getAsLong())
        : ConsoleTab.rows(rows);
    return Progress.labeled(what, fraction, detail).wFull().key("transfer-progress");
  }

  // The line that says how many rows were skipped, where any were.
  private String skippedLine() {
    var n = report.skippedRows();
    return n == 0 ? "" : "\n" + ConsoleTab.rows(n) + " skipped, which the target refused.";
  }

  // The outcome, with the rows skipped below it, where any were.
  private El withSkipped(El outcome) {
    var skipped = report.skipped();
    if (skipped.isEmpty()) {
      return outcome;
    }
    Theme t = Theme.CURRENT.get();
    var unit = t.size().control();
    var all = report.skippedRows();
    var gridColumns = List.of(
        new DataGrid.Column(
                "Table",
                6 * unit,
                DataGrid.DataType.TEXT,
                r -> skipped.get(r).copy().from().name())
            .sortable(false),
        new DataGrid.Column(
                "Row",
                3 * unit,
                DataGrid.DataType.INTEGER,
                r -> Long.toString(skipped.get(r).row()))
            .sortable(false),
        new DataGrid.Column(
                "Key", 6 * unit, DataGrid.DataType.TEXT, r -> skipped.get(r).key())
            .sortable(false),
        new DataGrid.Column(
                "Why", 20 * unit, DataGrid.DataType.TEXT, r -> skipped.get(r).message())
            .sortable(false));
    return col()
        .wFull()
        .gap(t.space().s())
        .child(outcome)
        .child(label(
                all > skipped.size()
                    ? "The first " + skipped.size() + " of " + all + " rows skipped"
                    : "The rows skipped")
            .key("transfer-skipped-title"))
        .child(Card.flush(DataGrid.dataGrid(
                    gridColumns, skipped.size(), DataGrid.options().select(skippedSelection))
                .key("transfer-skipped")
                .label("Rows skipped")
                .grow(1))
            .wFull()
            .h(5 * unit));
  }

  // The text, then what failed as the run ended, where something did.
  private String ended(String text) {
    return report.problem() == null ? text : text + "\n" + report.problem();
  }

  // The rows kept of all tables.
  private String kept() {
    return ConsoleTab.rows(
        report.tables().stream().mapToLong(Report.Entry::kept).sum());
  }

  // Each table that failed, and why.
  private static String failures(List<Report.Entry> failures) {
    var lines = new ArrayList<String>();
    for (var failure : failures) {
      lines.add(failure.copy().from().name() + ": " + failure.problem());
    }
    return String.join("\n", lines);
  }

  // A table's state as its line says it.
  private static String state(Report.Entry entry) {
    return switch (entry.state()) {
      case WAITING -> entry.created() ? "Created" : "Waiting";
      case CREATING -> "Creating";
      case EMPTYING -> "Emptying";
      case COPYING ->
        entry.total().isPresent()
            ? ConsoleTab.rows(entry.written()) + " of "
                + ConsoleTab.rows(entry.total().getAsLong())
            : ConsoleTab.rows(entry.written());
      case COPIED, FINISHING ->
        ConsoleTab.rows(entry.kept()) + " copied"
            + (entry.skipped() > 0 ? ", " + ConsoleTab.rows(entry.skipped()) + " skipped" : "")
            + (entry.created() ? ", created" : "");
      case FAILED ->
        "Failed" + (entry.kept() > 0 ? ", " + ConsoleTab.rows(entry.kept()) + " kept" : "");
      case SKIPPED -> "Skipped";
      case CANCELLED ->
        "Cancelled" + (entry.kept() > 0 ? ", " + ConsoleTab.rows(entry.kept()) + " kept" : "");
    };
  }

  private static String tables(int n) {
    return n == 1 ? "1 table" : String.format(java.util.Locale.ROOT, "%,d tables", n);
  }

  static String title(Existing existing) {
    return switch (existing) {
      case STOP -> "Stop";
      case EMPTY -> "Empty it first";
      case APPEND -> "Append";
    };
  }

  static String title(Commit commit) {
    return switch (commit) {
      case TABLE -> "Per table";
      case BATCH -> "Per batch";
    };
  }

  static String title(OnError onError) {
    return switch (onError) {
      case STOP -> "Stop";
      case SKIP -> "Skip the table";
      case SKIP_ROW -> "Skip the row";
    };
  }

  static String title(Tables tables) {
    return switch (tables) {
      case CREATE_MISSING -> "Create the missing";
      case DROP_AND_CREATE -> "Drop and create";
    };
  }
}
