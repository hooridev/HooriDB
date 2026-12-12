package dev.hoori.db.app;

import static com.rethinkj.ui.El.col;
import static com.rethinkj.ui.El.el;
import static com.rethinkj.ui.El.row;
import static com.rethinkj.ui.kit.Button.Variant.GHOST;
import static com.rethinkj.ui.kit.Button.Variant.PRIMARY;
import static com.rethinkj.ui.kit.Button.Variant.SECONDARY;
import static com.rethinkj.ui.kit.Button.button;
import static com.rethinkj.ui.kit.Icon.icon;
import static com.rethinkj.ui.kit.Label.label;

import com.rethinkj.ui.App;
import com.rethinkj.ui.Cursor;
import com.rethinkj.ui.El;
import com.rethinkj.ui.Side;
import com.rethinkj.ui.Style;
import com.rethinkj.ui.Work;
import com.rethinkj.ui.kit.Badge;
import com.rethinkj.ui.kit.Button;
import com.rethinkj.ui.kit.Callout;
import com.rethinkj.ui.kit.Card;
import com.rethinkj.ui.kit.DataGrid;
import com.rethinkj.ui.kit.Dialog;
import com.rethinkj.ui.kit.Divider;
import com.rethinkj.ui.kit.Icon;
import com.rethinkj.ui.kit.Label;
import com.rethinkj.ui.kit.Menu;
import com.rethinkj.ui.kit.Popover;
import com.rethinkj.ui.kit.Progress;
import com.rethinkj.ui.kit.Select;
import com.rethinkj.ui.kit.Symbol;
import com.rethinkj.ui.kit.Theme;
import com.rethinkj.ui.kit.Tooltip;
import dev.hoori.db.core.catalog.CatalogException;
import dev.hoori.db.core.catalog.Container;
import dev.hoori.db.core.catalog.Database;
import dev.hoori.db.core.catalog.Schema;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.connection.Capability;
import dev.hoori.db.core.connection.ConnectionProfile;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.connection.ServerVersion;
import dev.hoori.db.core.monitor.Credentials;
import dev.hoori.db.core.transfer.Copier;
import dev.hoori.db.core.transfer.Report;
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
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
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
final class TransferTab implements Tab.Guarded {

  static final String COPY_LABEL = "Copy";

  /** What the tables of the target are given where they have rows, in the order offered. */
  static final List<Existing> EXISTING_CHOICES = List.of(Existing.values());

  /** What the batches of the run are committed by, in the order offered. */
  static final List<Commit> COMMITS = List.of(Commit.values());

  /** What the run does at an error, in the order offered. */
  static final List<OnError> ON_ERRORS = List.of(OnError.values());

  /** What the run does with the target's tables, in the order offered. */
  static final List<Tables> TABLE_CHOICES = List.of(Tables.values());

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
    final Popover.State editor = new Popover.State();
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

  private final TransferPlan plan = new TransferPlan(this);
  final End source;
  final End target;
  final Set<String> unchecked = new HashSet<>(); // the source's tables not to copy
  final Map<String, Existing> rowActions = new HashMap<>(); // by source table, default STOP
  final Map<String, Menu.State> existingMenus = new HashMap<>();
  final Map<String, String> targetNames = new HashMap<>(); // as typed, by source table
  final DataGrid.Selection skippedSelection = new DataGrid.Selection(DataGrid.Mode.ROWS);
  Tables targetTables = Tables.CREATE_MISSING;
  Commit commit = Commit.TABLE;
  OnError onError = OnError.STOP;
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

  @Override
  public String tabTitle(State s) {
    return withConnection(s, "Copy tables");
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

  static Set<String> names(List<Table> tables) {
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
    changed(end);
    open(s, end);
    if (end == source && was != provider(s, source)) {
      target.id = source.id;
      target.database = "";
      target.schema = "";
      open(s, target);
    }
  }

  private void chooseDatabase(State s, End end, String database) {
    if (database.equals(end.database) || running != null) {
      return;
    }
    end.database = database;
    end.schema = "";
    changed(end);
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
    changed(end);
    read(s, end);
  }

  private void changed(End end) {
    plan.reset();
    existingMenus.clear();
    if (end == source) {
      unchecked.clear();
      rowActions.clear();
      targetNames.clear();
    }
  }

  private static Provider provider(State s, End end) {
    var profile = end.id == null ? null : s.profile(end.id);
    return profile == null ? null : profile.provider();
  }

  Existing existing(String table) {
    return rowActions.getOrDefault(table, Existing.STOP);
  }

  /** The name the source's table takes in the target: the one typed, else its own. */
  String targetName(String table) {
    var typed = targetNames.get(table);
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
      return end.role + " not read: " + end.problem;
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
    var transfer = new Transfer(copies, targetTables, commit, onError, s.settings.batchSize());
    var targetId = target.id;
    var from = new TransferSession(source.lane, provider).source();
    var to = new TransferSession(target.lane, provider).target();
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
  @Override
  public Overlay overlay() {
    var dropped = dropping;
    return dropped == null ? null : (s, _) -> dropQuestion(s, dropped);
  }

  private El dropQuestion(State s, List<String> dropped) {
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

  /** The connection the tab was opened on, which colors it. */
  @Override
  public UUID connectionId() {
    return source.id;
  }

  /** A copy that runs is at stake: what would end it asks first. */
  @Override
  public boolean atStake(Guard.Scope scope) {
    return scope != Guard.Scope.TRANSACTION && running != null;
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
        .child(label(tabTitle(s) + " is copying tables. Stop the copy before " + asked.what()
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
        button(SECONDARY, ConsoleTab.CANCEL_BUTTON, () -> s.guard.dismiss(asked))
            .key("answer-cancel"),
        button(
                PRIMARY,
                "Stop the copy",
                cancelling ? null : () -> stopFor(s, asked),
                Button.options().tone(Button.Tone.DANGER))
            .key("answer-stop"));
    return Dialog.dialog("Stop the copy?", content, buttons, () -> s.guard.dismiss(asked))
        .key("transfer-question");
  }

  // Continue the guarded action only when the copy has actually stopped.
  private void stopFor(State s, Guard.Pending.Question asked) {
    if (asked(s) != asked) {
      return;
    }
    cancel();
    settle(s);
  }

  // The view

  // The connection summaries stay visible alongside the plan, progress and final report.
  private float width;
  boolean low;

  boolean sidebar() {
    return width >= 804;
  }

  El view(State s, App<State> app) {
    boolean setup = running == null && report == null && failed == null;
    boolean compact = width < 600 || low;
    int padding = compact ? 11 : 19;
    var route = line()
        .shrink(0)
        .padding(low ? 5 : padding, compact ? 10 : 22)
        .gap(compact ? 6 : 23)
        .children(
            endpoint(s, source, setup, compact),
            el().size(compact ? 22 : 32, compact ? 22 : 32)
                .radius(16)
                .center()
                .fill(StatementList.tint(Theme.CURRENT.get()))
                .child(icon(Symbol.ARROW_RIGHT, Icon.Variant.ACCENT, 18)),
            endpoint(s, target, setup, compact));
    return col()
        .wFull()
        .hFull()
        .minSize(0, 0)
        .key("transfer")
        .onResize((w, h) -> {
          width = w;
          low = h < 350;
        })
        .fill(Theme.CURRENT.get().surface().panel())
        .children(route, Divider.divider(), setup ? plan.view(s, app, width) : results());
  }

  private El endpoint(State s, End end, boolean setup, boolean compact) {
    var t = Theme.CURRENT.get();
    var anchor = endpointSummary(s, end, compact);
    if (!setup) {
      return anchor;
    }
    anchor
        .role("button")
        .label("Change " + end.role.toLowerCase(Locale.ROOT))
        .focusable()
        .focusRing(t.accent().edge())
        .radius(6)
        .cursor(Cursor.POINTER)
        .onPress(end.editor::toggle)
        .whenHovered(e -> e.fill(t.surface().hover()))
        .child(mutedIcon(end.editor.isOpen() ? Symbol.CHEVRON_UP : Symbol.CHEVRON_DOWN));
    if (!end.editor.isOpen()) {
      return anchor;
    }
    return Popover.flush(
        anchor,
        end.editor,
        Side.BOTTOM,
        end == source ? Style.Align.START : Style.Align.END,
        end.role,
        endView(s, end));
  }

  private static El endpointSummary(State s, End end, boolean compact) {
    var t = Theme.CURRENT.get();
    var profile = end.id == null ? null : s.profile(end.id);
    var name = profile == null ? "Choose connection" : GoTo.label(profile, s.profiles);
    var path = end.database + (end.schema.isEmpty() ? "" : "." + end.schema);
    var pathLine = line()
        .gap(10)
        .minSize(0, 0)
        .child(shortText(strong(name).fontSize(compact ? 13 : 15), name));
    if (!compact && !path.isEmpty()) {
      pathLine.children(mutedIcon(Symbol.CHEVRON_RIGHT), shortText(note(path), path));
    }
    var title = compact && !path.isEmpty() ? end.role + " · " + path : end.role;
    var logo = profile == null ? Symbol.DATABASE : Logos.plain(profile.provider());
    return line()
        .gap(compact ? 4 : 12)
        .grow(1)
        .basis(0)
        .minSize(0, 0)
        .key(end.role.toLowerCase(Locale.ROOT))
        .children(
            compact
                ? null
                : el().size(40, 40)
                    .radius(9)
                    .fill(t.surface().band())
                    .center()
                    .child(icon(logo, Icon.Variant.MUTED, 23)),
            col()
                .grow(1)
                .minSize(0, 0)
                .gap(5)
                .children(shortText(note(title).fontSize(12), title), pathLine),
            end.reading != null ? Progress.spinner() : null);
  }

  private El endView(State s, End end) {
    var provider = provider(s, source);
    var profiles = s.profiles.stream()
        .filter(p -> p.provider().sqlServer())
        .filter(p -> end == source || provider == null || p.provider() == provider)
        .map(ConnectionProfile::id)
        .toList();
    var connection = Select.select(
            profiles,
            end.id,
            id -> {
              var profile = s.profile(id);
              return profile == null ? "None" : GoTo.label(profile, s.profiles);
            },
            end.connections,
            id -> choose(s, end, id))
        .label(end.role + " connection")
        .wFull();
    var fields = line().gap(12).child(field("Database", databaseSelect(end)));
    if (provider != null && provider.supports(Capability.SCHEMAS, ServerVersion.UNKNOWN)) {
      fields.child(field("Schema", schemaSelect(end)));
    }
    var contents = col()
        .padding(18)
        .gap(16)
        .children(
            line()
                .children(
                    mutedIcon(Symbol.DATABASE),
                    heading(end.role),
                    spacer(),
                    Button.icon(GHOST, Symbol.DISMISS, "Close", end.editor::close)),
            col().gap(7).children(strong("Connection"), connection),
            fields);
    if (end.problem != null) {
      contents.child(problem(s, end));
    }
    return col()
        .w(394)
        .minSize(0, 0)
        .children(
            contents.minSize(0, 0).scroll().scrollbars(Theme.CURRENT.get().scrollbars()),
            Divider.divider(),
            line()
                .padding(12, 18)
                .shrink(0)
                .children(
                    end.reading == null ? null : Progress.spinner(),
                    connected(s, end),
                    spacer(),
                    button(PRIMARY, "Done", end.editor::close).key("transfer-done-edit")));
  }

  private static El connected(State s, End end) {
    return end.id != null && s.catalog.connected(end.id)
        ? line()
            .children(icon(Symbol.CHECKMARK_CIRCLE, Icon.Variant.SUCCESS, 16), note("Connected"))
        : note("Disconnected");
  }

  private static El field(String label, El control) {
    return col().gap(7).minSize(0, 0).grow(1).basis(0).children(strong(label), control.wFull());
  }

  private El databaseSelect(End end) {
    var databases = new ArrayList<String>();
    if (end.databases != null) {
      databases.addAll(end.databases);
    }
    if (!end.database.isEmpty() && !databases.contains(end.database)) {
      databases.addFirst(end.database);
    }
    return Select.select(
            databases,
            end.database.isEmpty() ? null : end.database,
            n -> n,
            end.databaseMenu,
            n -> chooseDatabase(state, end, n))
        .label(end.role + " database");
  }

  private El schemaSelect(End end) {
    return Select.select(
            end.schemas == null ? List.<String>of() : end.schemas,
            end.schema.isEmpty() ? null : end.schema,
            n -> n,
            end.schemaMenu,
            n -> chooseSchema(state, end, n))
        .label(end.role + " schema");
  }

  static El line() {
    return row().align(Style.Align.CENTER).gap(8);
  }

  static El note(String s) {
    return label(Label.Variant.MUTED, s).fontSize(13);
  }

  static El strong(String s) {
    return label(Label.Variant.STRONG, s).fontSize(13);
  }

  private static El heading(String s) {
    return strong(s).fontSize(16);
  }

  static El mutedIcon(Icon i) {
    return icon(i, Icon.Variant.MUTED, 16);
  }

  private static El spacer() {
    return el().minSize(0, 0).grow(1);
  }

  static El shortText(El text, String value) {
    return Tooltip.whenShortened(text.minSize(0, 0).ellipsis(), value);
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

  // Show exactly the mappings the copier used, even as the target listing refreshes.
  private El results() {
    boolean complete = failed == null
        && report != null
        && report.stage() == Report.Stage.DONE
        && report.problem() == null
        && report.skippedRows() == 0
        && report.in(Report.State.FAILED).isEmpty();
    var pane = resultList(complete);
    var action = resultAction();
    if (!sidebar()) {
      return grow(col())
          .children(
              pane,
              Divider.divider(),
              line()
                  .shrink(0)
                  .padding(10)
                  .children(report == null ? null : note("Kept " + kept()), spacer(), action));
    }
    return withSidebar(
        pane,
        summary(complete),
        col().padding(0, 20, 20, 20).shrink(0).child(action.wFull().h(34)));
  }

  private El resultAction() {
    if (running == null) {
      return button(SECONDARY, Symbol.ARROW_LEFT, "Back to setup", this::back).key("transfer-back");
    }
    return button(SECONDARY, cancelling ? "Cancelling" : "Cancel", cancelling ? null : this::cancel)
        .key("transfer-cancel")
        .label("Cancel the copy");
  }

  // Keep the action in reach even when the options or the summary need to scroll.
  static El withSidebar(El pane, El contents, El actions) {
    var t = Theme.CURRENT.get();
    var rail = col()
        .w(294)
        .shrink(0)
        .fill(t.surface().raised())
        .children(grow(col()).scroll().scrollbars(t.scrollbars()).child(contents), actions);
    return grow(row()).children(pane, Divider.vertical(), rail);
  }

  private El resultList(boolean complete) {
    var t = Theme.CURRENT.get();
    var pane = grow(col());
    var entries = report == null ? List.<Report.Entry>of() : report.tables();
    if (complete) {
      pane.child(line()
          .h(55)
          .padding(0, 18)
          .shrink(0)
          .key("transfer-complete")
          .children(
              heading("Results"),
              Badge.badge(Integer.toString(entries.size())),
              spacer(),
              note("All tables copied")));
    } else {
      pane.child(col()
          .minSize(0, 0)
          .scroll()
          .scrollbars(t.scrollbars())
          .child(col().shrink(0).padding(14).child(statusView())));
    }
    boolean narrow = width < 550;
    if (!entries.isEmpty()) {
      var list = col()
          .minSize(0, narrow ? 72 : 52)
          .grow(1)
          .role("list")
          .label("Results")
          .scrollbars(t.scrollbars())
          .rows(entries.size(), narrow ? 72 : 52, i -> result(entries.get(i), narrow));
      pane.children(narrow ? null : resultHeader(), list);
    }
    return pane;
  }

  private void back() {
    report = null;
    failed = null;
    skippedSelection.reset();
    plan.reset();
  }

  private static El resultHeader() {
    return line()
        .gap(13)
        .padding(0, 18)
        .h(36)
        .shrink(0)
        .fill(Theme.CURRENT.get().surface().band())
        .children(
            grow(note("Source table").fontSize(12)),
            el().w(16),
            grow(note("Target table").fontSize(12)),
            note("Result").fontSize(12).w(117),
            line().w(100).children(spacer(), note("Rows copied").fontSize(12)));
  }

  private static El result(Report.Entry entry, boolean narrow) {
    var from = entry.copy().from().name();
    var to = entry.copy().to().name();
    var source = grow(line().children(mutedIcon(Symbol.TABLE), shortText(strong(from), from)));
    var target = grow(shortText(strong(to), to));
    var rows = line().w(100).children(spacer(), strong(number(entry.kept())));
    var status = resultState(entry);
    var row = narrow
        ? col()
            .gap(9)
            .padding(10, 12)
            .children(
                line().children(source, mutedIcon(Symbol.ARROW_RIGHT), target),
                line().children(grow(status), rows))
        : line()
            .gap(13)
            .padding(0, 18)
            .children(source, mutedIcon(Symbol.ARROW_RIGHT), target, status.w(117), rows);
    return row.role("listitem")
        .label(from + " to " + to + ", " + state(entry))
        .border(0, 0, 1, 0, Theme.CURRENT.get().border().subtle());
  }

  private static El resultState(Report.Entry entry) {
    if (entry.state() != Report.State.COPIED) {
      return shortText(note(state(entry)), state(entry));
    }
    if (entry.skipped() > 0) {
      var text = number(entry.skipped()) + " skipped";
      return shortText(note(text), text);
    }
    return line()
        .gap(6)
        .children(
            icon(Symbol.CHECKMARK_CIRCLE, Icon.Variant.SUCCESS, 18),
            note(entry.created() ? "Created" : "Copied"));
  }

  private El summary(boolean complete) {
    var details = col().padding(20).gap(18).shrink(0);
    if (complete) {
      details.child(line()
          .gap(10)
          .children(
              icon(Symbol.CHECKMARK_CIRCLE, Icon.Variant.SUCCESS, 18), heading("Copy complete")));
    } else {
      details.child(heading(running == null ? "Summary" : "Copying"));
    }
    if (report != null) {
      long created = report.tables().stream().filter(Report.Entry::created).count();
      details.children(
          col()
              .gap(6)
              .children(
                  strong(number(keptRows())).fontSize(30),
                  note(complete ? "Rows copied" : "Rows kept")),
          Divider.divider(),
          metric(
              "Tables copied",
              report.in(Report.State.COPIED).size() + " of " + report.tables().size()),
          metric("Tables created", number(created)),
          metric("Rows skipped", number(report.skippedRows())));
    }
    return details.children(
        Divider.divider(), metric("Commit", title(commit)), metric("At an error", title(onError)));
  }

  private static String number(long value) {
    return String.format(Locale.ROOT, "%,d", value);
  }

  private static El metric(String name, String value) {
    return line().children(note(name), spacer(), strong(value));
  }

  static El grow(El e) {
    return e.grow(1).basis(0).minSize(0, 0);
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
    long rows = keptRows();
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
        yield withSkipped(Callout.callout(
                Callout.Kind.WARNING,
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
    return ConsoleTab.rows(keptRows());
  }

  private long keptRows() {
    return report.tables().stream().mapToLong(Report.Entry::kept).sum();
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

  static String tables(int n) {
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
