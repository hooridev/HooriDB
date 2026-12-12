package dev.hoori.db.app;

import dev.hoori.db.core.catalog.CatalogException;
import dev.hoori.db.core.catalog.Column;
import dev.hoori.db.core.catalog.Container;
import dev.hoori.db.core.catalog.Database;
import dev.hoori.db.core.catalog.ForeignKey;
import dev.hoori.db.core.catalog.Index;
import dev.hoori.db.core.catalog.Routine;
import dev.hoori.db.core.catalog.Schema;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.connect.ConnectionException;
import dev.hoori.db.core.connection.Capability;
import dev.hoori.db.core.connection.ConnectionProfile;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.connection.ServerVersion;
import dev.hoori.db.core.data.Binary;
import dev.hoori.db.core.data.Change;
import dev.hoori.db.core.data.Changes;
import dev.hoori.db.core.data.Editable;
import dev.hoori.db.core.data.Field;
import dev.hoori.db.core.data.Inserts;
import dev.hoori.db.core.data.KeyedRead;
import dev.hoori.db.core.data.Kind;
import dev.hoori.db.core.data.Origin;
import dev.hoori.db.core.data.Page;
import dev.hoori.db.core.data.Rows;
import dev.hoori.db.core.definition.Definition;
import dev.hoori.db.core.definition.Item;
import dev.hoori.db.core.definition.Listed;
import dev.hoori.db.core.definition.Placement;
import dev.hoori.db.core.definition.References;
import dev.hoori.db.core.definition.TableChange;
import dev.hoori.db.core.definition.TableDefinition;
import dev.hoori.db.core.definition.ViewChange;
import dev.hoori.db.core.definition.ViewDefinition;
import dev.hoori.db.core.definition.Views;
import dev.hoori.db.core.document.Bson;
import dev.hoori.db.core.document.Document;
import dev.hoori.db.core.document.DocumentEdit;
import dev.hoori.db.core.document.DocumentSession;
import dev.hoori.db.core.document.Script;
import dev.hoori.db.core.document.Values;
import dev.hoori.db.core.driver.LoadedDriver;
import dev.hoori.db.core.dump.Dump;
import dev.hoori.db.core.dump.Exporter;
import dev.hoori.db.core.execution.Abandoned;
import dev.hoori.db.core.execution.Execution;
import dev.hoori.db.core.execution.Failure;
import dev.hoori.db.core.execution.FileRun;
import dev.hoori.db.core.execution.Message;
import dev.hoori.db.core.execution.Portion;
import dev.hoori.db.core.execution.Result;
import dev.hoori.db.core.execution.Status;
import dev.hoori.db.core.execution.Transaction;
import dev.hoori.db.core.find.Candidate;
import dev.hoori.db.core.find.Found;
import dev.hoori.db.core.find.Hits;
import dev.hoori.db.core.find.Search;
import dev.hoori.db.core.log.Journal;
import dev.hoori.db.core.log.Outcome;
import dev.hoori.db.core.log.Purpose;
import dev.hoori.db.core.mcp.AgentExecute;
import dev.hoori.db.core.mcp.AgentQuery;
import dev.hoori.db.core.monitor.Block;
import dev.hoori.db.core.monitor.Counter;
import dev.hoori.db.core.monitor.Credentials;
import dev.hoori.db.core.monitor.Monitor;
import dev.hoori.db.core.monitor.ServerSession;
import dev.hoori.db.core.monitor.ServerVariable;
import dev.hoori.db.core.nullability.CheckOptions;
import dev.hoori.db.core.nullability.ColumnInfo;
import dev.hoori.db.core.nullability.TableCandidate;
import dev.hoori.db.core.nullability.TableOutcome;
import dev.hoori.db.core.nullability.Verdict;
import dev.hoori.db.core.query.QueryException;
import dev.hoori.db.core.routine.Routines;
import dev.hoori.db.core.sql.EditableQuery;
import dev.hoori.db.core.sql.Quoting;
import dev.hoori.db.core.sql.ReadWrite;
import dev.hoori.db.core.sync.Generated;
import dev.hoori.db.core.transfer.Batch;
import dev.hoori.db.core.transfer.Selection;
import dev.hoori.db.core.transfer.Source;
import dev.hoori.db.core.transfer.Target;
import dev.hoori.db.core.types.CollectionSample;
import dev.hoori.db.core.types.DocumentTypes;
import dev.hoori.db.core.types.PostgreSqlTypes;
import dev.hoori.db.core.types.TableType;
import java.io.IOException;
import java.io.StringWriter;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Made-up servers, by host: what they hold is written as an outline, each call can be held at a
 * gate the test opens, or fail as the test says. They note every call, and whether two calls ever
 * ran at once on one connection.
 *
 * <p>An outline has a database per line, its schemas indented under it where the provider has
 * schemas, then the tables, then the columns as {@code name: type}. A {@code ~} before a name marks
 * a system database or schema, {@code @} a view, {@code %} a materialized view and {@code *} a
 * column of the primary key. A
 * column line may end with {@code > [<name>:] [<container>.]<table>.<column> [on delete|update
 * <rule>]...} to declare a foreign key ({@code <container>} defaults to the column's own, {@code
 * <name>} to {@code <table>_<column>_fkey}; columns on one table sharing a name form a composite
 * key in column order; unspecified rules default to {@link ForeignKey.Rule#NO_ACTION}). Reading a
 * table's foreign keys is keyed {@code foreign keys <host>/<path>}, with the path as of {@code
 * columns}. An index line under a table or collection is written as {@code #<name> (<col1>, <col2>)
 * [unique|primary] [| <detail>]} (ordered primary key first, then by name). Reading a table's
 * indexes is keyed {@code indexes <host>/<path>}, with the path as of {@code columns}.
 *
 * <p>A table has rows made up from their position, of the kinds its columns' types say, 3 unless
 * {@link #rows} says how many, or the rows {@link #values} gives. Its rows' calls are keyed {@code
 * estimate <host>/<path>}, {@code count <host>/<path>} and {@code read <host>/<path> <from>-<to>},
 * the path as of {@code columns}, such as {@code pg.example.com/shop.public.orders}, and a whole
 * value's, which {@link #whole} gives, {@code whole <host>/<path> <column> <key>}, the key's values
 * joined by commas. A keyed read of all its rows, as a comparison of two tables reads them, is
 * keyed {@code scan <host>/<path>}, with {@code  WHERE …} after the path where a condition limits
 * it, whose rows {@link #values} gives by that key, gives them sorted by the key as core orders
 * keys, and each of its portions {@code scan <host>/<path> <from>}; a scan closed with rows unread
 * notes {@code close scan <host>/<path>}. The columns whose values the server makes, which {@link
 * #generated} gives, are read keyed {@code generated <host>/<path>}. Writing a table's changes a batch at a time in one transaction is keyed
 * {@code writer <host>/<path>} as it begins, {@code batch <host>/<path>} for each batch and {@code
 * commit <host>/<path>}, which alone stores what the batches wrote; a rollback notes {@code
 * rollback <host>/<path>}, and a read-only link refuses the writer before anything is sent.
 *
 * <p>A statement gives what {@link #statement} says, on any server, and one it does not know fails
 * as invalid. Its calls are keyed {@code run <host> <sql>} for the first portion, {@code next
 * <host> <sql> <from>} for the next ones, and a switch of the database {@code use <host>
 * <database>}; a statement closed with rows unread notes {@code close <host> <sql>} among the
 * calls. A held statement that is interrupted ends as core's does: with a cancelled failure, the
 * thread left interrupted. Each portion took {@link #TOOK}.
 *
 * <p>Each connection keeps a transaction and auto-commit as the servers do. {@code BEGIN}, {@code
 * START TRANSACTION}, {@code COMMIT} and {@code ROLLBACK} are known statements without results; so
 * are, on MariaDB and MySQL, {@code SET autocommit=0} and {@code =1}, of which the second commits
 * what is open where auto-commit was off, and {@code SET completion_type=1}, after which a COMMIT
 * or ROLLBACK begins the next
 * transaction at once. With auto-commit off any other statement that ends well opens one, as does
 * one that {@link #begins} says begins one by itself, as a procedure may. On MariaDB and MySQL one
 * that begins with {@code CREATE}, {@code ALTER} or {@code DROP} commits it, also where it fails,
 * and a deadlock ({@link #deadlock}) or another failure of class 40 ({@link #rolledBack}) rolls
 * it back, also a COMMIT's; another failure leaves it open, a failed COMMIT or ROLLBACK among them.
 * {@link #rollBackBehind} ends it as a server does by itself. On PostgreSQL a failure or a cancel within it fails it, and then every
 * statement but a COMMIT, which rolls back, or a ROLLBACK fails as PostgreSQL's do; a failed COMMIT
 * ends it. A portion says it as core's do: on MariaDB and MySQL not after a failure or a cancel,
 * nor while rows are still to come, and nowhere after a lost connection. Turning auto-commit on
 * commits what is open, which notes {@code commit by auto-commit <host>} among the calls; a change
 * notes {@code autocommit <host> on} or {@code off}. Asking for it is keyed {@code transaction
 * <host>}.
 *
 * <p>A server's monitor lists the sessions {@link #sessions} gives after the monitor's own, whose
 * id is the number of its link; a read of them is keyed {@code sessions <host>}. Cancelling what one
 * runs, keyed {@code cancel <host> <operation>}, leaves it idle, and ending one, keyed {@code end
 * <host> <id>}, takes it out; either says false for a session the server does not have, or has
 * with another start ({@link #session(String, String, String, String)}) or, for a cancel, another
 * operation. Its
 * variables, status counters and locks are those {@link #variables}, {@link #counters} and {@link
 * #locks} give, read keyed {@code variables <host>}, {@code status <host>} and {@code locks
 * <host>}; a server whose locks are {@code null} does not tell them.
 *
 * <p>A view's definition reads as {@link #view} gives it, else as a made-up {@code CREATE VIEW} of
 * its outline that uses nothing and that nothing uses, keyed {@code view <host>/<path>} with the
 * path as of {@code columns}. A change of a view runs each of its statements, keyed {@code ddl
 * <host> <sql>}, and changes the outline as it says: a created view comes in, a dropped one goes;
 * a read-only link refuses it unsent, one {@link #keepsColumns} names comes to {@link
 * Views.KeepsColumns}, and on a server that drops what depends on a view a drop without it of a
 * view that {@link #view} says something uses comes to {@link Views.DependedOn}, which names that.
 * {@link #viewChanges} lists the changes made.
 *
 * <p>A search of objects, keyed {@code objects <host>/<path>} with the path of its schema or
 * database, finds the outline's tables, views and columns by name and what {@link #defined} gives;
 * the tables to search are keyed {@code candidates <host>/<path>}, and a table's search {@code
 * search <host>/<path>}, over its rows as a read makes them up.
 */
final class FakeServers implements Servers {

  // Comments of a statement, as /* … */, -- … and # … end them, which a clause's words are not.
  private static final Pattern COMMENTS = Pattern.compile("(?s)/\\*.*?\\*/|--[^\\n]*|#[^\\n]*");
  private static final Pattern NO_CHAIN = Pattern.compile("\\bAND\\s+NO\\s+CHAIN\\b");

  /** A made-up server: its kind, version and content, and the password it wants, or null. */
  record Made(Provider provider, String version, Outline root, String password) {}

  /** A line of the outline, with the lines indented under it. */
  record Outline(String text, List<Outline> children) {}

  private final Map<String, Made> servers = new ConcurrentHashMap<>();
  private final Map<String, CountDownLatch> gates = new ConcurrentHashMap<>();
  private final Map<String, AtomicInteger> passes = new ConcurrentHashMap<>(); // before the gate
  private final Map<String, Exception> failures = new ConcurrentHashMap<>();
  final List<String> calls = new CopyOnWriteArrayList<>(); // in the order they began
  // The calls of the links, each after the link's number, from 1 in the order they were opened.
  final List<String> linked = new CopyOnWriteArrayList<>();
  private final AtomicInteger opened = new AtomicInteger(); // links numbered, also at once
  final List<String> done = new CopyOnWriteArrayList<>(); // the reads that returned
  final List<String> passwords = new CopyOnWriteArrayList<>();
  private final Map<String, Failure> closing = new ConcurrentHashMap<>();
  final List<String> closed = new CopyOnWriteArrayList<>(); // the links closed, by database
  final List<String> interrupted = new CopyOnWriteArrayList<>();
  final List<String> failed = new CopyOnWriteArrayList<>(); // the calls that failed as set
  final List<Duration> timeouts = new CopyOnWriteArrayList<>(); // the timeouts given to open
  final List<Document> filtered = new CopyOnWriteArrayList<>(); // documents' Filters as read
  volatile boolean overlapped; // two calls ran at once on one connection
  volatile boolean dead; // a gate ignores interrupts, as a server that no longer answers
  private final Map<String, Long> counts = new ConcurrentHashMap<>();
  private final Map<String, OptionalLong> estimates = new ConcurrentHashMap<>();
  private final Map<String, List<List<Object>>> values = new ConcurrentHashMap<>();
  private final Map<String, List<Document>> documents = new ConcurrentHashMap<>();
  private final Map<String, String> wholes = new ConcurrentHashMap<>();
  private final Map<String, Answer> statements = new ConcurrentHashMap<>();
  private final Map<String, Supplier<Answer>> dynamicStatements = new ConcurrentHashMap<>();
  private final java.util.Set<String> refused = ConcurrentHashMap.newKeySet();
  private final Map<String, java.util.Set<String>> refusedValues = new ConcurrentHashMap<>();
  private final Map<String, DocumentEdit.Outcome> forced = new ConcurrentHashMap<>();
  private final java.util.Set<String> writing = ConcurrentHashMap.newKeySet();
  private final Map<String, ViewDefinition> views = new ConcurrentHashMap<>();
  private final java.util.Set<String> keepingColumns = ConcurrentHashMap.newKeySet();
  private final Map<String, String> staling = new ConcurrentHashMap<>();
  private final Map<String, ColumnInfo.StatsEvidence> nullabilityStats = new ConcurrentHashMap<>();
  private final java.util.Set<String> nullabilityBlockedFk = ConcurrentHashMap.newKeySet();
  private final java.util.Set<String> nullabilityIndexed = ConcurrentHashMap.newKeySet();
  private final Map<String, String> nullabilityDefaults = new ConcurrentHashMap<>();
  /** The changes of views made, in order. */
  final List<ViewChange> viewChanges = new CopyOnWriteArrayList<>();

  /** Marks a column as already ruled out by statistics in {@code nullabilityCandidates}. */
  FakeServers nullabilityStats(String columnPath, Optional<Instant> analyzedAt) {
    nullabilityStats.put(columnPath, new ColumnInfo.StatsEvidence(analyzedAt));
    return this;
  }

  /** Marks a column as blocked by an {@code ON DELETE/UPDATE SET NULL} foreign key. */
  FakeServers nullabilityBlockedFk(String columnPath) {
    nullabilityBlockedFk.add(columnPath);
    return this;
  }

  /** Marks a column as leading a usable B-tree index. */
  FakeServers nullabilityIndexed(String columnPath) {
    nullabilityIndexed.add(columnPath);
    return this;
  }

  /** Sets a column's catalog default expression for {@code nullabilityCandidates}. */
  FakeServers nullabilityDefault(String columnPath, String defaultValue) {
    nullabilityDefaults.put(columnPath, defaultValue);
    return this;
  }

  /**
   * The view at the path, as of {@code columns}, reads as these statements, with what it uses and
   * what uses it, and whether it refreshes concurrently.
   */
  FakeServers view(String path, List<String> statements, References references, boolean at) {
    var dot = path.lastIndexOf('.');
    var slash = path.indexOf('/');
    var parts = path.substring(slash + 1, dot).split("\\.");
    var database = new Database(parts[0], false);
    Container container = parts.length > 1 ? new Schema(database, parts[1], false) : database;
    var name = path.substring(dot + 1);
    var materialized = statements.getFirst().contains("MATERIALIZED");
    var view = new Table(container, name, materialized ? Table.Kind.MATERIALIZED : Table.Kind.VIEW);
    views.put(path, new ViewDefinition(view, definitionOf(view, statements), references, at));
    return this;
  }

  private static Definition definitionOf(Table view, List<String> statements) {
    return new Definition(
        Item.of(view.container(), Item.Kind.VIEW, view.name()),
        statements,
        false,
        List.of(),
        List.of(),
        List.of(),
        "",
        view.kind() == Table.Kind.MATERIALIZED
            ? List.of("REFRESH MATERIALIZED VIEW " + view.name())
            : List.of(),
        List.of(),
        java.util.Set.of(),
        java.util.Set.of());
  }

  /**
   * The next change in one transaction of the view at the path finds it changed since it was
   * read, in these words, and sends nothing.
   */
  FakeServers stale(String path, String words) {
    staling.put(path, words);
    return this;
  }

  /** Replacing a view in place by a change whose first statement is this keeps its columns. */
  FakeServers keepsColumns(String sql) {
    keepingColumns.add(sql);
    return this;
  }
  // The routines of a schema or database, by host and path, and the source of each.
  private final Map<String, List<Routine>> routines = new ConcurrentHashMap<>();
  private final Map<Routine, Routine.Source> sources = new ConcurrentHashMap<>();
  // What a statement of DDL does as it runs, or how it fails, by its key.
  private final Map<String, Runnable> effects = new ConcurrentHashMap<>();
  private final Map<String, Failure> definitionFailures = new ConcurrentHashMap<>();

  /**
   * The schema or database of the routine on the host holds it, after the routines it holds
   * already, with this CREATE statement as its source.
   */
  FakeServers routine(String host, Routine routine, String source) {
    return routine(host, routine, Routine.Source.of(source));
  }

  /** As {@link #routine(String, Routine, String)}, with the settings it was created under. */
  FakeServers routine(String host, Routine routine, Routine.Source source) {
    routines
        .computeIfAbsent(host + "/" + path(routine.container()), k -> new CopyOnWriteArrayList<>())
        .add(routine);
    sources.put(routine, source);
    return this;
  }

  /** The routine is no longer there, as when it was dropped elsewhere. */
  void forget(String host, Routine routine) {
    var list = routines.get(host + "/" + path(routine.container()));
    if (list != null) {
      list.remove(routine);
    }
    sources.remove(routine);
  }

  /** The statement of DDL, run on the host, does this once it ran, as a CREATE does. */
  FakeServers defines(String host, String sql, Runnable effect) {
    effects.put("define " + host + " " + sql, effect);
    return this;
  }

  /** The statement of DDL, run on the host, fails so. */
  FakeServers definitionFails(String host, String sql, Failure failure) {
    definitionFailures.put("define " + host + " " + sql, failure);
    return this;
  }

  private static String path(Container c) {
    return c instanceof Schema s ? s.database().name() + "." + s.name() : c.name();
  }

  /**
   * Marks a SQL fragment (such as {@code nextval(}) as writing at the server: a read-only link
   * refuses a clause or statement holding it while a writable link runs it.
   */
  FakeServers writes(String fragment) {
    writing.add(fragment.toLowerCase(Locale.ROOT));
    return this;
  }

  /** Makes rolling back an agent query fail on the given 1-based link so its lane is replaced. */
  private final Set<Integer> rollbackFailures = ConcurrentHashMap.newKeySet();

  FakeServers failsAtRollback(int link) {
    rollbackFailures.add(link);
    return this;
  }

  /** Whether the link opened with the given 1-based number was opened read-only. */
  boolean readOnly(int link) {
    return links.stream().filter(l -> l.number == link).findFirst().orElseThrow().readOnly;
  }

  private boolean isWrite(String sql) {
    if (sql == null || sql.isEmpty() || writing.isEmpty()) {
      return false;
    }
    var lower = sql.toLowerCase(Locale.ROOT);
    for (var fragment : writing) {
      if (lower.contains(fragment)) {
        return true;
      }
    }
    return false;
  }

  private boolean isWrite(Rows.Filter filter) {
    return filter != null && (isWrite(filter.where()) || isWrite(filter.order()));
  }

  /** How long each portion of a statement took, as the server would say. */
  static final Duration TOOK = Duration.ofMillis(4);

  /** What a statement gives: its results, whose rows are read in portions, and its messages. */
  record Answer(List<Result> results, List<Message> messages) {}

  /** The statement, as written, gives these results, and the server says these messages. */
  FakeServers statement(String sql, List<Result> results, Message... messages) {
    dynamicStatements.remove(sql);
    statements.put(sql, new Answer(List.copyOf(results), List.of(messages)));
    return this;
  }

  /** The statement, as written, computes its answer on each run (e.g. reading live table rows). */
  FakeServers statement(String sql, Supplier<Answer> answer) {
    statements.remove(sql);
    dynamicStatements.put(sql, answer);
    return this;
  }

  /** The statement no longer gives what {@link #statement} said, as the server changed. */
  void forget(String sql) {
    statements.remove(sql);
    dynamicStatements.remove(sql);
  }

  /** The current rows stored for the table at {@code path}, or null if none were set. */
  List<List<Object>> rowsOf(String path) {
    return values.get(path);
  }

  /** The current documents stored for the collection at {@code path}, or null if none were set. */
  List<Document> documentsOf(String path) {
    return documents.get(path);
  }

  /** Makes the next {@link Link#write(DocumentEdit)} for {@code key} match nothing (Changed). */
  FakeServers missNext(String key) {
    return nextEdit(key, new DocumentEdit.Outcome.Changed());
  }

  /** Makes the next {@link Link#write(DocumentEdit)} for {@code key} end so, writing nothing. */
  FakeServers nextEdit(String key, DocumentEdit.Outcome outcome) {
    forced.put(key, outcome);
    return this;
  }

  /** Makes {@link Link#write} for {@code key} return {@link Changes.Outcome.Refused}. */
  FakeServers refuse(String key) {
    refused.add(key);
    return this;
  }

  /**
   * An import into the table at the path fails a row that holds the value, as a server refuses a
   * key it has already: the row is skipped or stops the import, as its options say; so does a
   * copy's write of rows one by one, which leaves the row out.
   */
  FakeServers refusesImported(String path, String value) {
    refusedValues.computeIfAbsent(path, k -> ConcurrentHashMap.newKeySet()).add(value);
    return this;
  }

  /** Clears a refusal set by {@link #refuse}. */
  void allow(String key) {
    refused.remove(key);
  }

  /** A result field carrying a table column origin for fake editable results. */
  static Field originField(String name, String type, String catalog, String table, String column) {
    return new Field(name, type, kind(type), new Origin.Named(catalog, table, column));
  }

  private final java.util.Set<String> beginning = ConcurrentHashMap.newKeySet();

  /** The statement begins a transaction by itself and leaves it open, as a procedure may. */
  FakeServers begins(String sql) {
    beginning.add(sql);
    return this;
  }

  private final java.util.Set<String> turningOn = ConcurrentHashMap.newKeySet();
  private final java.util.Set<String> blind = ConcurrentHashMap.newKeySet();
  private final Map<String, String> sqlModes = new ConcurrentHashMap<>();
  private final Map<String, Failure> givingUp = new ConcurrentHashMap<>();
  private final Map<String, Message> givingUpSays = new ConcurrentHashMap<>();

  /**
   * The statement turns the server's auto-commit on, as a procedure that runs {@code SET
   * autocommit=1} does, also where it then fails, and without the driver knowing.
   */
  FakeServers turnsAutoCommitOn(String sql) {
    turningOn.add(sql);
    return this;
  }

  /** The host's MariaDB or MySQL driver cannot read the server's status, as old ones cannot. */
  FakeServers cannotReport(String host) {
    blind.add(host);
    return this;
  }

  /**
   * A session of the host starts with this setting of how it reads strings and names, as MariaDB's
   * and MySQL's {@code @@SESSION.sql_mode}, read keyed {@code quoting <host>}.
   */
  FakeServers sqlMode(String host, String mode) {
    sqlModes.put(host, mode);
    return this;
  }

  /** Giving up the rest of the statement's rows says this, as a commit's notice may. */
  FakeServers warnsAtGiveUp(String sql, Message message) {
    givingUpSays.put(sql, message);
    return this;
  }

  /**
   * Giving up the rest of the statement's rows fails so, as a commit of what it changed may; a
   * keyed read of a table's rows by {@code scan <host>/<path>}.
   */
  FakeServers failsAtGiveUp(String sql, Failure failure) {
    givingUp.put(sql, failure);
    return this;
  }

  private final Set<String> refusing = ConcurrentHashMap.newKeySet();

  private final Map<String, Generated> generated = new ConcurrentHashMap<>();

  /**
   * The table at the path has columns whose values its server makes itself, as the catalog says
   * them, read keyed {@code generated <host>/<path>}; none by default.
   */
  FakeServers generated(String path, Set<String> computed, Set<String> identities) {
    generated.put(path, new Generated(computed, identities));
    return this;
  }

  /**
   * The table at the path takes no changes all or nothing, as one of MyISAM: a batch of its
   * writing comes back refused, and rolls all back.
   */
  FakeServers refuses(String path) {
    refusing.add(path);
    return this;
  }

  private final Map<Integer, Failure> closingFails = new ConcurrentHashMap<>();

  /** Closing the link of the number fails so, as a connection that breaks as it closes does. */
  FakeServers failsAtClose(int link, Failure failure) {
    closingFails.put(link, failure);
    return this;
  }

  /**
   * Closing a link to the host, or to {@code host/database}, says that it failed so, as one whose
   * last call did not end in time and whose connection was given up.
   */
  FakeServers failsAtClose(String at, Failure failure) {
    closing.put(at, failure);
    return this;
  }

  /** MariaDB's and MySQL's deadlock, which rolls the whole transaction back. */
  static Failure deadlock() {
    return new Failure(
        Failure.Kind.OTHER,
        "Deadlock found when trying to get lock; try restarting transaction",
        "40001",
        DEADLOCK,
        0,
        "",
        0,
        0,
        "",
        "",
        "",
        "");
  }

  static final int DEADLOCK = 1213;

  /** A failure of class 40, transaction rollback: the server rolled the transaction back. */
  static Failure rolledBack(String message) {
    return new Failure(Failure.Kind.OTHER, message, "40000", 0, 0, "", 0, 0, "", "", "", "");
  }

  private static boolean rolledBack(Failure failure) {
    return failure.code() == DEADLOCK || failure.state().startsWith("40");
  }

  private final List<FakeLink> links = new CopyOnWriteArrayList<>();

  /**
   * The server ends the open transactions of its connections by itself, rolled back, as after an
   * idle-in-transaction timeout or a kill of another session; the console learns of it only when
   * it asks.
   */
  void rollBackBehind(String host) {
    for (var link : links) {
      if (link.host.equals(host)) {
        link.transaction = Transaction.NONE;
      }
    }
  }

  private final Map<String, List<ServerSession>> sessions = new ConcurrentHashMap<>();

  /** The host's server has these sessions besides the monitor's own, as a test may change. */
  FakeServers sessions(String host, ServerSession... others) {
    sessions.put(host, List.of(others));
    return this;
  }

  private final Map<String, List<ServerVariable>> variables = new ConcurrentHashMap<>();
  private final Map<String, List<Counter>> counters = new ConcurrentHashMap<>();
  private final Map<String, Optional<List<Block>>> locks = new ConcurrentHashMap<>();

  /** The host's server has these variables. */
  FakeServers variables(String host, ServerVariable... all) {
    variables.put(host, List.of(all));
    return this;
  }

  /** The host's server has these status counters. */
  FakeServers counters(String host, Counter... all) {
    counters.put(host, List.of(all));
    return this;
  }

  private final Map<String, List<Listed>> objects = new ConcurrentHashMap<>();
  /** What each export wrote, in order. */
  final List<Dump.Choice> exported = new CopyOnWriteArrayList<>();

  /**
   * The host's server has these objects besides the tables and views of its outline, such as
   * routines and triggers, which an export lists after them in their schema or database.
   */
  FakeServers objects(String host, Listed... more) {
    objects.put(host, List.of(more));
    return this;
  }

  /** These sessions of the host's server wait for locks; null for a server that does not tell. */
  FakeServers locks(String host, Block... all) {
    locks.put(host, all == null ? Optional.empty() : Optional.of(List.of(all)));
    return this;
  }

  /**
   * A session of another client, which runs the statement, cancellable, or is idle where it is
   * empty; it started at its first start.
   */
  static ServerSession session(String id, String user, String statement) {
    return session(id, user, statement, "start of " + id);
  }

  /** A session as {@link #session(String, String, String)}, with the start the server tells. */
  static ServerSession session(String id, String user, String statement, String started) {
    boolean runs = !statement.isEmpty();
    return new ServerSession(
        id,
        runs ? id : "",
        started,
        "",
        false,
        true,
        user,
        "psql (10.0.0." + id + ":5000)",
        "shop",
        runs ? "active" : "idle",
        statement,
        Duration.ofSeconds(Integer.parseInt(id)),
        "");
  }

  /** Rows of the columns, given as {@code name: type}, made up from their position. */
  static Result.Rows made(long count, String... columns) {
    var fields = Arrays.stream(columns)
        .map(c -> c.split(": ", 2))
        .map(c -> new Field(c[0], c[1], kind(c[1])))
        .toList();
    var rows = new ArrayList<List<Object>>();
    for (long i = 0; i < count; i++) {
      var row = new ArrayList<Object>();
      for (var field : fields) {
        row.add(value(field, i));
      }
      rows.add(Collections.unmodifiableList(row));
    }
    return new Result.Rows(fields, 0, List.copyOf(rows));
  }

  /** A failure of a statement, as the server says it. */
  static Failure serverError(Failure.Kind kind, String message) {
    return new Failure(kind, message, "", 0, 0, "", 0, 0, "", "", "", "");
  }

  /** A server at the host, of the outline. */
  FakeServers serve(String host, Provider provider, String version, String outline) {
    return serve(host, provider, version, outline, null);
  }

  FakeServers serve(
      String host, Provider provider, String version, String outline, String password) {
    servers.put(host, new Made(provider, version, parse(outline), password));
    return this;
  }

  /** Holds the calls of this key, such as {@code "tables pg/shop.public"}, until it opens. */
  CountDownLatch hold(String key) {
    var gate = new CountDownLatch(1);
    gates.put(key, gate);
    return gate;
  }

  /**
   * Holds the calls of this key once so many more of them have passed: as {@code hold("transaction
   * <host>", 1)} lets a statement read the status fresh and holds the question asked after it.
   */
  CountDownLatch hold(String key, int passing) {
    passes.put(key, new AtomicInteger(passing));
    return hold(key);
  }

  /** The calls of this key fail so, until {@link #heal}. */
  void fail(String key, Exception failure) {
    failures.put(key, failure);
  }

  void heal(String key) {
    failures.remove(key);
  }

  private final Map<String, OptionalLong> plans = new ConcurrentHashMap<>();

  /**
   * The server's plan of the statement estimates so many rows, none without this; its call is
   * keyed {@code explain <host> <sql>}, and leaves the transaction as it was, as core's does on a
   * connection of the app's own.
   */
  FakeServers plans(String sql, long rows) {
    plans.put(sql, OptionalLong.of(rows));
    return this;
  }

  private final Map<String, String> explains = new ConcurrentHashMap<>();
  private final Map<String, String> analyzes = new ConcurrentHashMap<>();

  /**
   * The server's plan of the statement, as its explain gives it, an empty one without this; its
   * call is keyed {@code explain <host> <sql>}, as an estimate's is.
   */
  FakeServers explains(String sql, String plan) {
    explains.put(sql, plan);
    return this;
  }

  /**
   * The server's measured plan of the statement for {@code EXPLAIN ANALYZE}; keyed {@code analyze
   * <host> <sql>}.
   */
  FakeServers analyzes(String sql, String plan) {
    analyzes.put(sql, plan);
    return this;
  }

  /** The database the last estimate read its names on. */
  volatile String estimatedOn;

  /** The table at the path has so many rows, of which the server estimates so many, or none. */
  FakeServers rows(String path, long count, OptionalLong estimate) {
    counts.put(path, count);
    estimates.put(path, estimate);
    return this;
  }

  /** The table at the path has these rows, which the server estimates right. */
  FakeServers values(String path, List<List<Object>> rows) {
    values.put(path, rows);
    return rows(path, rows.size(), OptionalLong.of(rows.size()));
  }

  /** The collection at the path has these documents, which the server estimates right. */
  FakeServers documents(String path, List<Document> docs) {
    documents.put(path, List.copyOf(docs));
    return rows(path, docs.size(), OptionalLong.of(docs.size()));
  }

  /**
   * The whole text of the column of the table at the path, for the row whose key has the values,
   * joined by commas; a row without one is not found.
   */
  FakeServers whole(String path, String column, String key, String text) {
    wholes.put(path + " " + column + " " + key, text);
    return this;
  }

  /** A routine, trigger or view's text that a search of objects finds, beside the outline. */
  record Defined(Found.Kind kind, Container container, Table table, String name, String text) {}

  private final Map<String, List<Defined>> defined = new ConcurrentHashMap<>();

  /**
   * The host's server has these routines, triggers and texts of views, which a search of objects
   * finds by their names or definitions, a view by its definition alone, as core's does.
   */
  FakeServers defined(String host, Defined... all) {
    defined.put(host, List.of(all));
    return this;
  }

  private final Map<String, Map<String, PostgreSqlTypes.Defined>> enumerations =
      new ConcurrentHashMap<>();
  private final Map<String, String> comments = new ConcurrentHashMap<>();

  /**
   * The host's PostgreSQL has an enumeration of these values, which a column whose type names it,
   * as {@code mood} or {@code mood[]}, has, as the types of generated declarations read them.
   */
  FakeServers enumeration(String host, String name, String... values) {
    enumerations
        .computeIfAbsent(host, _ -> new ConcurrentHashMap<>())
        .put(name, new PostgreSqlTypes.Enumeration(name, List.of(values)));
    return this;
  }

  /**
   * The comment of a table or a column, as {@code <host>/<path>} or {@code <host>/<path>.<column>}
   * with the path as of {@code columns}, as the types of generated declarations read it.
   */
  FakeServers comment(String place, String comment) {
    comments.put(place, comment);
    return this;
  }

  /** A failure of a call on rows, as core reports it, with the server's words. */
  static QueryException queryFailure(QueryException.Failure failure) {
    return QueryException.of(failure, "the server's words for " + failure);
  }

  void openAll() {
    gates.values().forEach(CountDownLatch::countDown);
  }

  static CatalogException notRead(CatalogException.Failure failure) {
    return CatalogException.of(failure, "the server's words for " + failure);
  }

  static ConnectionException notConnected(ConnectionException.Failure failure) {
    return ConnectionException.of(failure, "FATAL: the server's words for " + failure);
  }

  private void call(String key, boolean connecting) throws Exception {
    call(
        key,
        connecting
            ? ConnectionException.of(ConnectionException.Failure.CANCELLED, "")
            : CatalogException.of(CatalogException.Failure.CANCELLED, ""),
        null);
  }

  private void call(String key, Exception cancelled) throws Exception {
    call(key, cancelled, null);
  }

  // A call began: noted, and told to a test that waits for it.
  private void began(String key) {
    synchronized (calls) {
      calls.add(key);
      calls.notifyAll();
    }
  }

  /**
   * Waits until a call of the key began, as a held one that then waits at its gate; whether one
   * did within the time given.
   */
  boolean awaitCall(String key, Duration within) throws InterruptedException {
    var deadline = System.nanoTime() + within.toNanos();
    synchronized (calls) {
      while (!calls.contains(key)) {
        var left = deadline - System.nanoTime();
        if (left <= 0) {
          return false;
        }
        TimeUnit.NANOSECONDS.timedWait(calls, left);
      }
      return true;
    }
  }

  private void call(String key, Exception cancelled, Duration timeout) throws Exception {
    began(key);
    var gate = gates.get(key);
    var passing = passes.get(key);
    if (gate != null && passing != null && passing.getAndDecrement() > 0) {
      gate = null;
    }
    if (gate != null) {
      if (dead) {
        boolean interrupt = false;
        while (true) {
          try {
            gate.await();
            break;
          } catch (InterruptedException _) {
            interrupt = true;
          }
        }
        if (interrupt) {
          Thread.currentThread().interrupt();
        }
      } else {
        try {
          if (timeout != null) {
            if (!gate.await(timeout.toNanos(), TimeUnit.NANOSECONDS)) {
              throw ConnectionException.of(
                  ConnectionException.Failure.TIMED_OUT,
                  "timed out after " + timeout.toSeconds() + " s");
            }
          } else {
            gate.await();
          }
        } catch (InterruptedException _) {
          // A failure the test set is how the cancel ended, as a connection given up: taken
          // before the test learns of the interrupt, which may then heal it.
          var ended = failures.getOrDefault(key, cancelled);
          interrupted.add(key);
          Thread.currentThread().interrupt();
          throw ended;
        }
      }
    }
    var failure = failures.get(key);
    if (failure != null) {
      failed.add(key);
      throw failure;
    }
  }

  // A call that ends whatever interrupts it, as a commit within its bound: held at its gate until
  // it opens, and the interrupt kept for what follows.
  private void ending(String key) {
    calls.add(key);
    var gate = gates.get(key);
    if (gate == null) {
      return;
    }
    boolean interrupt = false;
    while (true) {
      try {
        gate.await();
        break;
      } catch (InterruptedException _) {
        interrupted.add(key);
        interrupt = true;
      }
    }
    if (interrupt) {
      Thread.currentThread().interrupt();
    }
  }

  @Override
  public Link open(
      ConnectionProfile profile, char[] password, LoadedDriver driver, Duration timeout)
      throws ConnectionException {
    var made = servers.get(profile.host());
    if (made == null) {
      throw ConnectionException.of(ConnectionException.Failure.UNREACHABLE, "no such host");
    }
    passwords.add(new String(password));
    timeouts.add(timeout);
    boolean perDatabase = made.provider() == Provider.POSTGRESQL;
    var database = profile.database().isBlank() ? profile.user() : profile.database();
    var key = "open " + profile.host() + (perDatabase ? "/" + database : "");
    try {
      call(key, ConnectionException.of(ConnectionException.Failure.CANCELLED, ""), timeout);
    } catch (ConnectionException e) {
      throw e;
    } catch (Exception e) {
      throw ConnectionException.of(ConnectionException.Failure.OTHER, e.toString());
    }
    if (made.password() != null && !made.password().equals(new String(password))) {
      throw ConnectionException.of(
          ConnectionException.Failure.LOGIN_REFUSED, "FATAL: password authentication failed");
    }
    if (perDatabase && find(made.root(), database) == null) {
      throw ConnectionException.of(
          ConnectionException.Failure.NO_SUCH_DATABASE,
          "FATAL: database \"" + database + "\" does not exist");
    }
    var link =
        new FakeLink(profile.host(), made, perDatabase ? database : null, profile.readOnly());
    link.current = perDatabase || profile.database().isBlank() ? null : profile.database();
    links.add(link);
    return link;
  }

  private final class FakeLink implements Link {
    private final int number = opened.incrementAndGet();

    private void note(String key) {
      linked.add(number + " " + key);
    }

    private void noted(String key) {
      began(key);
      note(key);
    }

    private final String host;
    private final Made made;
    private final String database;
    private final boolean readOnly;
    private final AtomicInteger busy = new AtomicInteger();
    // The session's auto-commit and transaction, on the lane's thread only.
    private boolean manual; // the server's auto-commit off, as its status says it
    private boolean seen; // the driver's own idea of manual, which may lag the server's
    private Transaction transaction = Transaction.NONE;
    // MariaDB's and MySQL's database, as the profile named it or an estimate left it; null for
    // none.
    private String current;
    private boolean lost; // a statement said the connection is gone: nothing is known of it
    private boolean chain; // MariaDB's and MySQL's completion_type=1
    // A statement whose rows are not all read, which closing the link gives up first, as Real's.
    private Run giving;
    // PostgreSQL's query streaming in a transaction core opened for it in auto-commit, while
    // pgjdbc has auto-commit off: core's portions say neither, the driver's state both.
    private boolean own;

    // What the server holds now, which a test may change between two reads.
    private Outline root() {
      return servers.get(host).root();
    }

    FakeLink(String host, Made made, String database, boolean readOnly) {
      this.host = host;
      this.made = made;
      this.database = database;
      this.readOnly = readOnly;
    }

    @Override
    public ServerVersion version() {
      return ServerVersion.parse(made.version());
    }

    @Override
    public String database() {
      return database;
    }

    // A catalog read, sent through core's seam as core's are, by its key.
    private <T> List<T> read(String key, Database of, Reader<T> reader) throws CatalogException {
      return Journal.sql(
          made.provider(),
          Purpose.CATALOG,
          key,
          list -> Outcome.rows(list.size()),
          () -> catalogValue(key, of, reader::read));
    }

    private <T> Map<String, List<T>> readBatch(
        String key, Database of, Journal.Call<Map<String, List<T>>, CatalogException> reader)
        throws CatalogException {
      return Journal.sql(
          made.provider(),
          Purpose.CATALOG,
          key,
          map -> Outcome.rows(map.values().stream().mapToInt(List::size).sum()),
          () -> catalogValue(key, of, reader));
    }

    private <V> V catalogValue(String key, Database of, Journal.Call<V, CatalogException> reader)
        throws CatalogException {
      if (busy.incrementAndGet() > 1) {
        overlapped = true;
      }
      try {
        if (database != null && of != null && !of.name().equals(database)) {
          throw CatalogException.of(CatalogException.Failure.WRONG_DATABASE, of.name());
        }
        // What the server holds when the call begins, as a query sees it.
        var read = reader.call();
        try {
          note(key);
          call(key, false);
        } catch (CatalogException e) {
          throw e;
        } catch (Exception e) {
          throw CatalogException.of(CatalogException.Failure.OTHER, e.toString());
        }
        done.add(key);
        return read;
      } finally {
        busy.decrementAndGet();
      }
    }

    private String batchKey(String kind, Container c, List<Table> tables) {
      var names = String.join(",", tables.stream().map(Table::name).toList());
      return kind + " " + host + "/" + FakeServers.path(c) + " " + names;
    }

    @Override
    public List<Database> databases() throws CatalogException {
      return read("databases " + host, null, () -> {
        var list = new ArrayList<Database>();
        for (var line : root().children()) {
          list.add(new Database(name(line), line.text().startsWith("~")));
        }
        return list;
      });
    }

    @Override
    public List<Schema> schemas(Database d) throws CatalogException {
      return read("schemas " + host + "/" + d.name(), d, () -> {
        var list = new ArrayList<Schema>();
        for (var line : find(root(), d.name()).children()) {
          list.add(new Schema(d, name(line), line.text().startsWith("~")));
        }
        return list;
      });
    }

    @Override
    public List<Table> tables(Container c) throws CatalogException {
      var path = c instanceof Schema s ? s.database().name() + "." + s.name() : c.name();
      return read("tables " + host + "/" + path, c.database(), () -> {
        var list = new ArrayList<Table>();
        for (var line : container(c).children()) {
          list.add(new Table(c, name(line), kindOf(line)));
        }
        return list;
      });
    }

    @Override
    public List<Table> allTables(Database d) throws CatalogException {
      return read("all tables " + host + "/" + d.name(), d, () -> {
        var list = new ArrayList<Table>();
        var db = find(root(), d.name());
        boolean schemas = made.provider() == Provider.POSTGRESQL;
        for (var line : db.children()) {
          if (!schemas) {
            list.add(new Table(d, name(line), kindOf(line)));
          } else if (!line.text().startsWith("~")) {
            var schema = new Schema(d, name(line), false);
            for (var table : line.children()) {
              list.add(new Table(schema, name(table), kindOf(table)));
            }
          }
        }
        return list;
      });
    }

    @Override
    public List<Column> columns(Table t) throws CatalogException {
      return read("columns " + path(t), t.container().database(), () -> {
        var table = find(container(t.container()), t.name());
        if (table == null) {
          throw CatalogException.of(CatalogException.Failure.NOT_FOUND, t.name());
        }
        return tableColumns(t, table);
      });
    }

    @Override
    public Map<String, List<Column>> columns(Container c, List<Table> tables)
        throws CatalogException {
      if (tables.isEmpty()) {
        return Map.of();
      }
      return readBatch(batchKey("columns", c, tables), c.database(), () -> {
        var holder = container(c);
        var map = new LinkedHashMap<String, List<Column>>();
        for (var t : tables) {
          var table = find(holder, t.name());
          if (table == null) {
            throw CatalogException.of(CatalogException.Failure.NOT_FOUND, t.name());
          }
          map.put(t.name(), tableColumns(t, table));
        }
        return Collections.unmodifiableMap(map);
      });
    }

    @Override
    public List<Routine> routines(Container c) throws CatalogException {
      var key = host + "/" + FakeServers.path(c);
      return read(
          "routines " + key,
          c.database(),
          () -> List.copyOf(routines.getOrDefault(key, List.of())));
    }

    @Override
    public Routine.Source source(Routine r) throws CatalogException {
      var key = "source " + host + "/" + FakeServers.path(r.container()) + " " + r.label();
      return read(key, r.container().database(), () -> {
            var text = sources.get(r);
            if (text == null) {
              throw CatalogException.of(CatalogException.Failure.NOT_FOUND, r.label());
            }
            return List.of(text);
          })
          .getFirst();
    }

    // Each statement keyed define <host> <sql>, through core's seam as core's are, in the order
    // and with the cancel and the restore of core's Routines.apply; a DROP of a routine it holds
    // takes the routine out, and what defines says happens.
    @Override
    public Routines.Outcome define(
        Container c, Routines.Change change, Routines.Applying applying) {
      if (readOnly) {
        return new Routines.Outcome.Refused("The connection is read-only.");
      }
      return Routines.apply(
          sql -> {
            var key = "define " + host + " " + sql;
            try {
              return Journal.sql(
                  made.provider(),
                  Purpose.DEFINITION,
                  sql,
                  f -> f.isPresent() ? new Outcome.Failed(f.get().message()) : Outcome.DONE,
                  () -> defined(key, sql));
            } catch (QueryException e) {
              // As core's Execution gives a failure of the connection.
              return Optional.of(serverError(Failure.Kind.CONNECTION_LOST, e.getMessage()));
            }
          },
          change,
          applying);
    }

    private Optional<Failure> defined(String key, String sql) throws QueryException {
      note(key);
      try {
        call(key, QueryException.of(QueryException.Failure.CANCELLED, ""));
      } catch (QueryException e) {
        if (e.failure() == QueryException.Failure.CANCELLED) {
          return Optional.of(serverError(Failure.Kind.CANCELLED, ""));
        }
        throw e;
      } catch (Exception e) {
        throw QueryException.of(QueryException.Failure.OTHER, e.toString());
      }
      var failure = definitionFailures.get(key);
      if (failure != null) {
        return Optional.of(failure);
      }
      var dialect = made.provider().dialect().routines();
      for (var list : routines.values()) {
        for (var r : List.copyOf(list)) {
          if (sql.equals(dialect.drop(r)) || dialect.dropFirst(r).orElse("").equals(sql)) {
            list.remove(r);
            sources.remove(r);
          }
        }
      }
      var effect = effects.get(key);
      if (effect != null) {
        effect.run();
      }
      return Optional.empty();
    }

    @Override
    public List<DocumentSession.SampledPath> paths(Table t) throws CatalogException {
      if (!made.provider().keepsDocuments()) {
        return List.of();
      }
      return read("paths " + path(t), t.container().database(), () -> {
        var table = find(container(t.container()), t.name());
        if (table == null) {
          throw CatalogException.of(CatalogException.Failure.NOT_FOUND, t.name());
        }
        var docs = documents.get(path(t));
        if (docs != null) {
          return DocumentSession.paths(docs);
        }
        return tableColumns(t, table).stream()
            .filter(c ->
                !c.name().isEmpty() && c.name().indexOf('.') < 0 && !c.name().startsWith("$"))
            .map(c -> new DocumentSession.SampledPath(
                new Field(c.name(), c.type(), Values.kind(c.type())), 1, 1))
            .toList();
      });
    }

    @Override
    public List<ForeignKey> foreignKeys(Table t) throws CatalogException {
      if (made.provider().keepsDocuments() || t.kind() != Table.Kind.TABLE) {
        return List.of();
      }
      return read("foreign keys " + path(t), t.container().database(), () -> {
        boolean schemas = made.provider().supports(Capability.SCHEMAS, ServerVersion.UNKNOWN);
        var found = new ArrayList<ForeignKey>();
        if (schemas) {
          var dbOutline = find(root(), t.container().database().name());
          if (dbOutline != null) {
            var db = new Database(name(dbOutline), dbOutline.text().startsWith("~"));
            for (var schemaOutline : dbOutline.children()) {
              var schema =
                  new Schema(db, name(schemaOutline), schemaOutline.text().startsWith("~"));
              collectForeignKeys(t, dbOutline, schema, schemaOutline, true, found);
            }
          }
        } else {
          for (var dbOutline : root().children()) {
            var db = new Database(name(dbOutline), dbOutline.text().startsWith("~"));
            collectForeignKeys(t, root(), db, dbOutline, false, found);
          }
        }
        found.sort(Comparator.comparing(ForeignKey::name)
            .thenComparing(fk -> fk.table().container().name())
            .thenComparing(fk -> fk.table().name()));
        return List.copyOf(found);
      });
    }

    @Override
    public Map<String, List<ForeignKey>> outgoingKeys(Container c, List<Table> tables)
        throws CatalogException {
      if (tables.isEmpty()) {
        return Map.of();
      }
      if (made.provider().keepsDocuments()) {
        var empty = new LinkedHashMap<String, List<ForeignKey>>();
        tables.forEach(t -> empty.put(t.name(), List.of()));
        return Collections.unmodifiableMap(empty);
      }
      return readBatch(batchKey("outgoing keys", c, tables), c.database(), () -> {
        boolean schemas = made.provider().supports(Capability.SCHEMAS, ServerVersion.UNKNOWN);
        var containersRoot = schemas ? find(root(), c.database().name()) : root();
        var holder = container(c);
        var map = new LinkedHashMap<String, List<ForeignKey>>();
        for (var t : tables) {
          var tableOutline = t.kind() == Table.Kind.TABLE ? find(holder, t.name()) : null;
          if (tableOutline == null || view(tableOutline) || containersRoot == null) {
            map.put(t.name(), List.of());
          } else {
            var keys =
                new ArrayList<>(tableOutgoingKeys(t, tableOutline, containersRoot, c, schemas));
            keys.sort(Comparator.comparing(ForeignKey::name));
            map.put(t.name(), List.copyOf(keys));
          }
        }
        return Collections.unmodifiableMap(map);
      });
    }

    @Override
    public List<Index> indexes(Table t) throws CatalogException {
      if (t.kind() != Table.Kind.TABLE) {
        return List.of();
      }
      return read("indexes " + path(t), t.container().database(), () -> {
        var table = find(container(t.container()), t.name());
        return table == null ? List.of() : tableIndexes(t, table);
      });
    }

    @Override
    public Map<String, List<Index>> indexes(Container c, List<Table> tables)
        throws CatalogException {
      if (tables.isEmpty()) {
        return Map.of();
      }
      return readBatch(batchKey("indexes", c, tables), c.database(), () -> {
        var holder = container(c);
        var map = new LinkedHashMap<String, List<Index>>();
        for (var t : tables) {
          var table = t.kind() == Table.Kind.TABLE ? find(holder, t.name()) : null;
          map.put(t.name(), table == null ? List.of() : tableIndexes(t, table));
        }
        return Collections.unmodifiableMap(map);
      });
    }

    private String path(Table t) {
      var c = t.container();
      return host + "/"
          + (c instanceof Schema s ? s.database().name() + "." + s.name() : c.name()) + "."
          + t.name();
    }

    // A call on a table's rows: on its database, one at a time, held and failed by its key.
    private <T> T rows(String key, Table t, RowsCall<T> call) throws QueryException {
      return rows(key, t, false, call);
    }

    private <T> T rows(String key, Table t, boolean writes, RowsCall<T> call)
        throws QueryException {
      return Journal.sql(
          made.provider(),
          Purpose.ROWS,
          key,
          read -> read instanceof Page page ? Outcome.rows(page.rows().size()) : Outcome.rows(1),
          () -> table(key, t, writes, call));
    }

    private <T> T table(String key, Table t, boolean writes, RowsCall<T> call)
        throws QueryException {
      if (busy.incrementAndGet() > 1) {
        overlapped = true;
      }
      try {
        if (database != null && !t.container().database().name().equals(database)) {
          throw new IllegalArgumentException("A table of another database");
        }
        var table =
            container(t.container()) == null ? null : find(container(t.container()), t.name());
        var result = table == null ? null : call.call(table);
        try {
          note(key);
          call(key, queryFailure(QueryException.Failure.CANCELLED));
        } catch (QueryException e) {
          throw e;
        } catch (Exception _) {
          throw queryFailure(QueryException.Failure.OTHER);
        }
        if (readOnly && writes) {
          throw QueryException.of(
              QueryException.Failure.OTHER, "ERROR: cannot execute in a read-only transaction");
        }
        if (table == null) {
          throw queryFailure(QueryException.Failure.NOT_FOUND);
        }
        if (result == null) {
          throw queryFailure(QueryException.Failure.COLUMNS_CHANGED);
        }
        done.add(key);
        return result;
      } finally {
        busy.decrementAndGet();
      }
    }

    private void check(Rows.Filter filter) throws QueryException {
      if (filter == null || filter.empty()) {
        return;
      }
      if (made.provider().keepsDocuments()) {
        filtered.add(Servers.Documents.parse(filter).filter());
        return;
      }
      Rows.check(made.provider(), filter, readOnly);
    }

    private String suffix(Rows.Filter filter) {
      if (filter == null || filter.empty()) {
        return "";
      }
      var text = new StringBuilder();
      boolean docs = made.provider().keepsDocuments();
      if (filter.hasWhere()) {
        text.append(docs ? " FILTER " : " WHERE ").append(filter.where());
      }
      if (filter.hasOrder()) {
        text.append(docs ? " SORT " : " ORDER BY ").append(filter.order());
      }
      return text.toString();
    }

    @Override
    public OptionalLong estimate(Table t, Rows.Filter filter) throws QueryException {
      check(filter);
      var path = path(t);
      var key = path + suffix(filter);
      boolean filteredDocs =
          made.provider().keepsDocuments() && filter != null && filter.hasWhere();
      return rows(
          "estimate " + key,
          t,
          table -> filteredDocs
              ? OptionalLong.empty()
              : estimates.containsKey(key)
                  ? estimates.get(key)
                  : estimates.getOrDefault(path, OptionalLong.of(3)));
    }

    @Override
    public OptionalLong estimate(String on, String sql) throws QueryException {
      return Journal.sql(
          made.provider(),
          Purpose.ESTIMATE,
          "EXPLAIN " + sql,
          rows -> Outcome.rows(rows.isPresent() ? 1 : 0),
          () -> {
            explain(on, sql);
            return plans.getOrDefault(sql, OptionalLong.empty());
          });
    }

    @Override
    public String plan(String on, String sql) throws QueryException {
      return Journal.sql(
          made.provider(), Purpose.ESTIMATE, "EXPLAIN " + sql, plan -> Outcome.rows(1), () -> {
            explain("explain ", on, sql);
            return explains.getOrDefault(sql, "");
          });
    }

    @Override
    public String analyze(String on, String sql, boolean readOnly) throws QueryException {
      return Journal.sql(
          made.provider(),
          Purpose.ESTIMATE,
          "EXPLAIN ANALYZE " + sql,
          plan -> Outcome.rows(1),
          () -> {
            explain("analyze ", on, sql);
            return analyzes.getOrDefault(sql, explains.getOrDefault(sql, ""));
          });
    }

    private void explain(String on, String sql) throws QueryException {
      explain("explain ", on, sql);
    }

    private void explain(String prefix, String on, String sql) throws QueryException {
      var key = prefix + host + " " + sql;
      // A PostgreSQL link is on its one database; MariaDB's and MySQL's switch to the one given,
      // and stay on it where they were on none.
      String at;
      if (database != null) {
        if (on != null && !on.isEmpty() && !on.equals(database)) {
          throw queryFailure(QueryException.Failure.OTHER);
        }
        at = database;
      } else {
        at = on == null || on.isEmpty() ? current : on;
      }
      if (at == null) {
        throw queryFailure(QueryException.Failure.OTHER); // no database selected
      }
      if (find(root(), at) == null) {
        throw queryFailure(QueryException.Failure.NOT_FOUND);
      }
      if (database == null && current == null) {
        current = at;
      }
      estimatedOn = at;
      try {
        note(key);
        call(key, queryFailure(QueryException.Failure.CANCELLED));
      } catch (QueryException e) {
        throw e;
      } catch (Exception _) {
        throw queryFailure(QueryException.Failure.OTHER);
      }
      done.add(key);
    }

    @Override
    public long count(Table t, Rows.Filter filter) throws QueryException {
      check(filter);
      var path = path(t);
      var key = path + suffix(filter);
      return rows(
          "count " + key,
          t,
          isWrite(filter),
          table -> counts.containsKey(key) ? counts.get(key) : counts.getOrDefault(path, 3L));
    }

    @Override
    public Page read(Table t, List<Column> columns, long from, long to, Rows.Filter filter)
        throws QueryException {
      check(filter);
      var path = path(t);
      var suffix = suffix(filter);
      var key = path + suffix;
      return rows("read " + path + " " + from + "-" + to + suffix, t, isWrite(filter), table -> {
        // As core reads: the columns given must be the table's now, by name, order and type.
        var now = table.children().stream()
            .filter(line -> !isIndexLine(line.text()))
            .map(line -> {
              var parsed = columnLine(line.text());
              return List.of(parsed.name(), parsed.type());
            })
            .toList();
        var asked = columns.stream().map(c -> List.of(c.name(), c.type())).toList();
        if (!now.equals(asked)) {
          return null;
        }
        var docs = documents.get(key);
        if (docs == null && values.get(key) == null && counts.get(key) == null) {
          docs = documents.get(path);
        }
        var fields = docs != null
            ? Values.fields(columns)
            : columns.stream()
                .map(c -> new Field(c.name(), c.type(), kind(c.type())))
                .toList();
        var given = values.get(key);
        Long counted = counts.get(key);
        if (given == null && counted == null) {
          given = values.get(path);
          counted = counts.get(path);
        }
        long count = docs != null
            ? docs.size()
            : given != null ? given.size() : counted != null ? counted : 3L;
        var rows = new ArrayList<List<Object>>();
        for (long i = from; i < Math.min(to, count); i++) {
          if (docs != null) {
            rows.add(Values.row(fields, docs.get((int) i)));
            continue;
          }
          if (given != null) {
            rows.add(given.get((int) i));
            continue;
          }
          var row = new Object[fields.size()];
          for (int c = 0; c < row.length; c++) {
            row[c] = columns.get(c).nullable() && i % 7 == 6 ? null : value(fields.get(c), i);
          }
          rows.add(Collections.unmodifiableList(Arrays.asList(row)));
        }
        return docs != null
            ? new Page(
                List.copyOf(fields),
                List.copyOf(rows),
                docs.subList((int) Math.min(from, count), (int) Math.min(to, count)))
            : new Page(List.copyOf(fields), List.copyOf(rows));
      });
    }

    @Override
    public String whole(Table t, List<Column> columns, List<Object> row, int column)
        throws QueryException {
      var key = new StringBuilder();
      for (int i = 0; i < columns.size(); i++) {
        if (columns.get(i).keyPosition() > 0) {
          key.append(key.isEmpty() ? "" : ",").append(row.get(i));
        }
      }
      var at = path(t) + " " + columns.get(column).name() + " " + key;
      return rows("whole " + at, t, table -> Optional.ofNullable(wholes.get(at)))
          .orElseThrow(() -> queryFailure(QueryException.Failure.NOT_FOUND));
    }

    @Override
    public Optional<Editable> editable(
        String sql, List<Field> fields, boolean createdTemporaryTable) throws QueryException {
      var key = "editable " + host + " " + sql;
      return Journal.sql(
          made.provider(),
          Purpose.CATALOG,
          key,
          found -> Outcome.rows(found.isPresent() ? 1 : 0),
          () -> resolveEditable(key, sql, fields, createdTemporaryTable));
    }

    private Optional<Editable> resolveEditable(
        String key, String sql, List<Field> fields, boolean createdTemporaryTable)
        throws QueryException {
      if (busy.incrementAndGet() > 1) {
        overlapped = true;
      }
      try {
        try {
          note(key);
          call(key, queryFailure(QueryException.Failure.CANCELLED));
        } catch (QueryException e) {
          throw e;
        } catch (Exception _) {
          throw queryFailure(QueryException.Failure.OTHER);
        }
        var list = EditableQuery.singleTable(sql, made.provider()).orElse(null);
        if (list == null
            || !list.subqueries().isEmpty() && list.items() != fields.size()
            || createdTemporaryTable && Editable.temporaryTablesShadow(made.provider())) {
          done.add(key);
          return Optional.empty();
        }
        var origins = new ArrayList<Origin>(fields.size());
        for (int i = 0; i < fields.size(); i++) {
          origins.add(list.subqueries().contains(i) ? null : fields.get(i).origin());
        }
        Origin.Named sample = null;
        for (var origin : origins) {
          if (origin == null) {
            continue;
          }
          if (!(origin instanceof Origin.Named named)) {
            done.add(key);
            return Optional.empty();
          }
          if (sample == null) {
            sample = named;
          } else if (!sample.sameTable(named)) {
            done.add(key);
            return Optional.empty();
          }
        }
        if (sample == null) {
          done.add(key);
          return Optional.empty();
        }
        var resolved = findTable(sample.catalog(), sample.table());
        if (resolved == null) {
          done.add(key);
          return Optional.empty();
        }
        var cols = tableColumns(resolved.table(), resolved.outline());
        if (cols.stream().noneMatch(c -> c.keyPosition() > 0)) {
          done.add(key);
          return Optional.empty();
        }
        var byName = new HashMap<String, Column>();
        cols.forEach(c -> byName.put(c.name(), c));
        var named = new ArrayList<Column>(fields.size());
        for (var origin : origins) {
          named.add(origin instanceof Origin.Named n ? byName.get(n.column()) : null);
        }
        boolean mysqlFamily = made.provider() != Provider.POSTGRESQL;
        var edited = new ArrayList<Column>(fields.size());
        for (int i = 0; i < fields.size(); i++) {
          var col = named.get(i);
          // A timestamp's moment and a float's digits are not all in a result, as core's.
          boolean inexact = mysqlFamily
              && col != null
              && (col.type().toLowerCase(Locale.ROOT).startsWith("timestamp")
                  || col.type().toLowerCase(Locale.ROOT).startsWith("float"));
          boolean ok = col != null && Collections.frequency(named, col) == 1 && !inexact;
          edited.add(ok ? col : null);
        }
        boolean keyed = cols.stream().filter(c -> c.keyPosition() > 0).allMatch(edited::contains);
        done.add(key);
        return keyed ? Optional.of(new Editable(resolved.table(), cols, edited)) : Optional.empty();
      } finally {
        busy.decrementAndGet();
      }
    }

    private record ResolvedOutline(Table table, Outline outline) {}

    private ResolvedOutline findTable(String catalog, String tableName) {
      if (made.provider() == Provider.POSTGRESQL) {
        String dbName;
        String schemaName;
        int dot = catalog.indexOf('.');
        if (dot >= 0) {
          dbName = catalog.substring(0, dot);
          schemaName = catalog.substring(dot + 1);
        } else {
          dbName = database != null ? database : catalog;
          schemaName = dot < 0 && database != null ? catalog : "public";
        }
        if (database != null && !dbName.equals(database)) {
          return null;
        }
        var dbOutline = find(root(), dbName);
        if (dbOutline == null) {
          return null;
        }
        var schemaOutline = find(dbOutline, schemaName);
        if (schemaOutline == null) {
          return null;
        }
        var tableOutline = find(schemaOutline, tableName);
        if (tableOutline == null || view(tableOutline)) {
          return null;
        }
        var db = new Database(dbName, dbOutline.text().startsWith("~"));
        var schema = new Schema(db, schemaName, schemaOutline.text().startsWith("~"));
        return new ResolvedOutline(new Table(schema, tableName, Table.Kind.TABLE), tableOutline);
      }
      var dbOutline = find(root(), catalog);
      if (dbOutline == null) {
        return null;
      }
      var tableOutline = find(dbOutline, tableName);
      if (tableOutline == null || view(tableOutline)) {
        return null;
      }
      var db = new Database(catalog, dbOutline.text().startsWith("~"));
      return new ResolvedOutline(new Table(db, tableName, Table.Kind.TABLE), tableOutline);
    }

    private record ColumnLine(String name, String type, boolean inKey, List<String> references) {}

    private static ColumnLine columnLine(String text) {
      boolean inKey = text.startsWith("*");
      var parts = (inKey ? text.substring(1) : text).split(": ", 2);
      var rest = parts[1];
      int arrow = rest.indexOf(" > ");
      if (arrow < 0) {
        return new ColumnLine(parts[0], rest, inKey, List.of());
      }
      var refs = Arrays.stream(rest.substring(arrow + 3).split(" > "))
          .map(String::strip)
          .filter(s -> !s.isEmpty())
          .toList();
      return new ColumnLine(parts[0], rest.substring(0, arrow).stripTrailing(), inKey, refs);
    }

    private static boolean isIndexLine(String text) {
      return text.startsWith("#");
    }

    private static List<Column> tableColumns(Table t, Outline table) {
      var list = new ArrayList<Column>();
      int key = 0;
      for (var line : table.children()) {
        if (isIndexLine(line.text())) {
          continue;
        }
        var parsed = columnLine(line.text());
        list.add(new Column(
            t, parsed.name(), parsed.type(), !parsed.inKey(), parsed.inKey() ? ++key : 0));
      }
      return list;
    }

    private static List<Index> tableIndexes(Table t, Outline table) {
      var found = new ArrayList<Index>();
      for (var line : table.children()) {
        var text = line.text();
        if (!isIndexLine(text)) {
          continue;
        }
        // The detail comes after the last " | ", so that it may hold parentheses of its own.
        int pipe = text.lastIndexOf(" | ");
        var detail = pipe < 0 ? "" : text.substring(pipe + 3).strip();
        text = pipe < 0 ? text : text.substring(0, pipe);
        int open = text.indexOf('(');
        int close = text.lastIndexOf(')');
        if (open < 2 || close <= open) {
          throw new IllegalArgumentException("Bad index: " + text);
        }
        var indexName = text.substring(1, open).strip();
        var columns = splitIndexColumns(text.substring(open + 1, close));
        if (indexName.isEmpty() || columns.isEmpty()) {
          throw new IllegalArgumentException("Bad index: " + text);
        }
        var kind = text.substring(close + 1).strip().toLowerCase(Locale.ROOT);
        boolean primary;
        boolean unique;
        switch (kind) {
          case "" -> {
            unique = false;
            primary = false;
          }
          case "unique" -> {
            unique = true;
            primary = false;
          }
          case "primary" -> {
            unique = true;
            primary = true;
          }
          default -> throw new IllegalArgumentException("Bad index: " + text);
        }
        found.add(new Index(indexName, t, columns, unique, primary, detail));
      }
      found.sort(Comparator.comparing(Index::primary).reversed().thenComparing(Index::name));
      return List.copyOf(found);
    }

    private static List<String> splitIndexColumns(String spec) {
      var parts = new ArrayList<String>();
      int depth = 0;
      int start = 0;
      for (int i = 0; i < spec.length(); i++) {
        char ch = spec.charAt(i);
        if (ch == '(') {
          depth++;
        } else if (ch == ')') {
          depth--;
        } else if (ch == ',' && depth == 0) {
          var part = spec.substring(start, i).strip();
          if (!part.isEmpty()) {
            parts.add(part);
          }
          start = i + 1;
        }
      }
      var last = spec.substring(start).strip();
      if (!last.isEmpty()) {
        parts.add(last);
      }
      return parts;
    }

    private static final java.util.regex.Pattern FK_RULE = java.util.regex.Pattern.compile(
        "(?i)\\s*on\\s+(delete|update)\\s+(cascade|restrict|no\\s+action|set\\s+null|set\\s+default)");

    private static final class PendingKey {
      final Table table;
      final Table referenced;
      final List<String> columns = new ArrayList<>();
      final List<String> referencedColumns = new ArrayList<>();
      ForeignKey.Rule onUpdate = ForeignKey.Rule.NO_ACTION;
      ForeignKey.Rule onDelete = ForeignKey.Rule.NO_ACTION;

      PendingKey(Table table, Table referenced) {
        this.table = table;
        this.referenced = referenced;
      }
    }

    private static void applyRules(PendingKey pending, String text) {
      int pos = 0;
      var m = FK_RULE.matcher(text);
      while (pos < text.length()) {
        m.region(pos, text.length());
        if (!m.lookingAt()) {
          throw new IllegalArgumentException("Bad foreign key rule: " + text);
        }
        var rule = switch (m.group(2).toUpperCase(Locale.ROOT).replaceAll("\\s+", "_")) {
          case "CASCADE" -> ForeignKey.Rule.CASCADE;
          case "RESTRICT" -> ForeignKey.Rule.RESTRICT;
          case "NO_ACTION" -> ForeignKey.Rule.NO_ACTION;
          case "SET_NULL" -> ForeignKey.Rule.SET_NULL;
          case "SET_DEFAULT" -> ForeignKey.Rule.SET_DEFAULT;
          default -> throw new IllegalArgumentException("Bad foreign key rule: " + text);
        };
        if (m.group(1).equalsIgnoreCase("delete")) {
          pending.onDelete = rule;
        } else {
          pending.onUpdate = rule;
        }
        pos = m.end();
      }
    }

    private static void collectForeignKeys(
        Table target,
        Outline containersRoot,
        Container container,
        Outline containerOutline,
        boolean schemas,
        List<ForeignKey> found) {
      for (var tableOutline : containerOutline.children()) {
        if (view(tableOutline)) {
          continue;
        }
        var table = new Table(container, name(tableOutline), Table.Kind.TABLE);
        for (var fk : tableOutgoingKeys(table, tableOutline, containersRoot, container, schemas)) {
          if (fk.table().equals(target) || fk.referenced().equals(target)) {
            found.add(fk);
          }
        }
      }
    }

    private static List<ForeignKey> tableOutgoingKeys(
        Table table,
        Outline tableOutline,
        Outline containersRoot,
        Container container,
        boolean schemas) {
      var byName = new LinkedHashMap<String, PendingKey>();
      for (var line : tableOutline.children()) {
        if (isIndexLine(line.text())) {
          continue;
        }
        var parsed = columnLine(line.text());
        var references = parsed.references();
        for (int r = 0; r < references.size(); r++) {
          var ref = references.get(r);
          int colon = ref.indexOf(':');
          String keyName;
          String spec;
          if (colon >= 0) {
            keyName = ref.substring(0, colon).strip();
            spec = ref.substring(colon + 1).strip();
          } else {
            // A key of its own for each unnamed reference of the column.
            keyName = table.name() + "_" + parsed.name() + "_fkey" + (r == 0 ? "" : r + 1);
            spec = ref;
          }
          int space = spec.indexOf(' ');
          var targetSpec = space < 0 ? spec : spec.substring(0, space);
          var rulesSpec = space < 0 ? "" : spec.substring(space + 1).strip();
          var parts = targetSpec.split("\\.", -1);
          if (parts.length != 2 && parts.length != 3) {
            throw new IllegalArgumentException("Bad foreign key reference: " + ref);
          }
          var refContainerName = parts.length == 3 ? parts[0] : container.name();
          var refTableName = parts[parts.length - 2];
          var refColumnName = parts[parts.length - 1];
          var refContainerOutline = find(containersRoot, refContainerName);
          boolean refSystem =
              refContainerOutline != null && refContainerOutline.text().startsWith("~");
          Container refContainer = schemas
              ? new Schema(container.database(), refContainerName, refSystem)
              : new Database(refContainerName, refSystem);
          var referenced = new Table(refContainer, refTableName, Table.Kind.TABLE);
          var pending = byName.computeIfAbsent(keyName, _ -> new PendingKey(table, referenced));
          pending.columns.add(parsed.name());
          pending.referencedColumns.add(refColumnName);
          if (!rulesSpec.isEmpty()) {
            applyRules(pending, rulesSpec);
          }
        }
      }
      var result = new ArrayList<ForeignKey>(byName.size());
      for (var entry : byName.entrySet()) {
        var p = entry.getValue();
        result.add(new ForeignKey(
            entry.getKey(),
            p.table,
            p.columns,
            p.referenced,
            p.referencedColumns,
            p.onUpdate,
            p.onDelete));
      }
      return result;
    }

    // Rows of the table as a read gives them, all of them, whole, through core's journal.
    @Override
    public long export(Table t, List<Column> columns, List<Integer> chosen, Rows.Each each)
        throws QueryException, IOException {
      var path = path(t);
      var key = "export " + path;
      var fields = columns.stream()
          .map(c -> new Field(c.name(), c.type(), kind(c.type())))
          .toList();
      try {
        return Journal.sql(made.provider(), Purpose.EXPORT, key, Outcome::rows, () -> {
          var rows = table(key, t, false, table -> materializeRows(path, columns));
          each.fields(chosen.stream().map(fields::get).toList());
          for (var row : rows) {
            each.row(chosen.stream().map(row::get).toList());
          }
          return (long) rows.size();
        });
      } catch (QueryException | IOException | RuntimeException e) {
        throw e;
      } catch (Exception e) {
        throw new IllegalStateException(e);
      }
    }

    // Rows of a file into the table, a batch at a time, as core's import writes them: each batch
    // keyed import <host>/<path> <n> from 1 after the import's own key, its values read as the
    // columns' kinds say, a row refused where it has a value refusesImported names. A cancel of a
    // batch ends it, with what earlier batches committed; the commit at its end, keyed import
    // <host>/<path> commit, ends whatever, as core's does within its bound.
    @Override
    public Inserts.Report insert(
        Table t,
        List<Column> columns,
        List<Integer> targets,
        Inserts.Source source,
        Inserts.Options options,
        Inserts.Progress progress)
        throws QueryException, IOException {
      var path = path(t);
      var key = "import " + path;
      if (readOnly) {
        throw QueryException.of(
            QueryException.Failure.OTHER,
            "The connection is read-only, which writes nothing into " + t.name());
      }
      note(key);
      try {
        call(key, queryFailure(QueryException.Failure.CANCELLED));
      } catch (QueryException e) {
        throw e;
      } catch (Exception _) {
        throw queryFailure(QueryException.Failure.OTHER);
      }
      var refusedHere = refusedValues.getOrDefault(path, java.util.Set.of());
      // The table's rows as committed, which only a commit replaces, and those of the open
      // transaction, which the emptying is in, of which the import wrote those after the kept.
      var original = materializeRows(path, columns);
      var importing = new Importing(original, options.empty() ? List.of() : original);
      var rowsFailed = new ArrayList<Inserts.Failed>();
      long read = 0;
      long failing = 0;
      int batches = 0;
      var batch = new ArrayList<List<Object>>();
      Inserts.Failed stopped = null;
      var cancelled = false;
      try {
        for (var row = source.next(); row != null && stopped == null; row = source.next()) {
          read++;
          Inserts.Failed failure = null;
          switch (row) {
            case Inserts.Row.Unreadable(var line, var reason) ->
              failure = new Inserts.Failed(line, reason);
            case Inserts.Row.Values(var line, var texts) -> {
              var cells = new Object[columns.size()];
              for (int i = 0; i < targets.size() && failure == null; i++) {
                var text = texts.get(i);
                var column = columns.get(targets.get(i));
                if (text != null && refusedHere.contains(text)) {
                  failure = new Inserts.Failed(
                      line,
                      "ERROR: duplicate key value violates unique constraint\nDetail: Key ("
                          + column.name() + ")=(" + text + ") already exists.");
                } else if (text == null && !column.nullable()) {
                  failure = new Inserts.Failed(
                      line, "ERROR: null value in column \"" + column.name() + "\"");
                } else {
                  try {
                    cells[targets.get(i)] = imported(kind(column.type()), text);
                  } catch (RuntimeException _) {
                    failure = new Inserts.Failed(
                        line, "ERROR: invalid input syntax for " + column.type() + ": " + text);
                  }
                }
              }
              if (failure == null) {
                batch.add(Collections.unmodifiableList(Arrays.asList(cells)));
              }
            }
          }
          if (failure != null) {
            failing++;
            rowsFailed.add(failure);
            if (options.onError() == Inserts.OnError.STOP) {
              stopped = failure;
            }
          }
          if (stopped == null && batch.size() >= options.batch()) {
            batches = batch(key, ++batches, batch, importing, options, progress, read, failing);
          }
        }
        if (stopped == null && !batch.isEmpty()) {
          batches = batch(key, ++batches, batch, importing, options, progress, read, failing);
        }
        if (stopped == null) {
          enduring(key + " commit");
          importing.commit();
        }
      } catch (QueryException e) {
        if (e.failure() != QueryException.Failure.CANCELLED) {
          throw e;
        }
        cancelled = true;
      } finally {
        values.put(path, importing.committed);
        counts.put(path, (long) importing.committed.size());
        estimates.put(path, OptionalLong.of(importing.committed.size()));
      }
      done.add(key);
      return new Inserts.Report(
          new Inserts.Count(read, importing.imported, importing.imported, failing),
          rowsFailed,
          stopped,
          cancelled);
    }

    // An import's rows as they go: those committed, those of its open transaction, and how many of
    // those committed it wrote.
    private static final class Importing {
      List<List<Object>> committed;
      final List<List<Object>> open;
      private final int kept;
      long imported;

      Importing(List<List<Object>> committed, List<List<Object>> kept) {
        this.committed = List.copyOf(committed);
        this.open = new ArrayList<>(kept);
        this.kept = kept.size();
      }

      long written() {
        return open.size() - kept;
      }

      void commit() {
        committed = List.copyOf(open);
        imported = written();
      }
    }

    // A call that an interrupt does not end, as a commit within core's bound: it waits for its
    // gate, and leaves the thread interrupted.
    private void enduring(String key) {
      calls.add(key);
      var gate = gates.get(key);
      if (gate == null) {
        return;
      }
      var stopped = false;
      while (true) {
        try {
          gate.await();
          break;
        } catch (InterruptedException _) {
          stopped = true;
          FakeServers.this.interrupted.add(key);
        }
      }
      if (stopped) {
        Thread.currentThread().interrupt();
      }
    }

    // Writes the batch into the open rows, and commits them where each batch commits: its number.
    private int batch(
        String key,
        int number,
        List<List<Object>> batch,
        Importing importing,
        Inserts.Options options,
        Inserts.Progress progress,
        long read,
        long failures)
        throws QueryException {
      var at = key + " " + number;
      Journal.sql(
          made.provider(),
          Purpose.IMPORT,
          "INSERT INTO " + key.substring("import ".length()) + " VALUES " + batch.size() + " rows",
          Outcome.Changed::new,
          () -> {
            note(at);
            try {
              call(at, queryFailure(QueryException.Failure.CANCELLED));
            } catch (QueryException e) {
              throw e;
            } catch (Exception _) {
              throw queryFailure(QueryException.Failure.OTHER);
            }
            return (long) batch.size();
          });
      importing.open.addAll(batch);
      batch.clear();
      if (options.commit() == Inserts.Commit.EACH_BATCH) {
        importing.commit();
      }
      progress.at(new Inserts.Count(read, importing.written(), importing.imported, failures));
      return number;
    }

    @Override
    public Changes.Outcome write(Changes changes) throws QueryException {
      if (busy.incrementAndGet() > 1) {
        overlapped = true;
      }
      try {
        var path = path(changes.table());
        var key = "write " + path;
        try {
          note(key);
          call(key, queryFailure(QueryException.Failure.CANCELLED));
        } catch (QueryException e) {
          throw e;
        } catch (Exception _) {
          throw queryFailure(QueryException.Failure.OTHER);
        }
        if (readOnly) {
          throw QueryException.of(
              QueryException.Failure.OTHER,
              "ERROR: cannot execute write in a read-only transaction");
        }
        if (refused.contains(key)) {
          done.add(key);
          return new Changes.Outcome.Refused();
        }
        for (var st : changes.statements(made.provider())) {
          Journal.sql(
              made.provider(), Purpose.CHANGES, st.sql(), _ -> new Outcome.Changed(1), () -> null);
        }
        var tableOutline = container(changes.table().container()) == null
            ? null
            : find(container(changes.table().container()), changes.table().name());
        if (tableOutline == null) {
          throw queryFailure(QueryException.Failure.NOT_FOUND);
        }
        var next = new ArrayList<>(materializeRows(path, changes.columns()));
        var outcome = applied(next, changes);
        if (outcome instanceof Changes.Outcome.Committed) {
          store(path, next);
        }
        done.add(key);
        return outcome;
      } finally {
        busy.decrementAndGet();
      }
    }

    @Override
    public Generated generated(Table t) throws QueryException {
      var path = path(t);
      return rows(
          "generated " + path,
          t,
          table -> FakeServers.this.generated.getOrDefault(path, Generated.NONE));
    }

    @Override
    public Run scan(Table t, List<Column> columns, List<Integer> key, String where)
        throws QueryException {
      var filter = new Rows.Filter(where, "");
      check(filter);
      var path = path(t);
      var scan = "scan " + path + suffix(filter);
      var rows = rows(scan, t, isWrite(filter), table -> {
        // As core reads: the columns given must be the table's now, by name, order and type.
        var now = tableColumns(t, table).stream()
            .map(c -> List.of(c.name(), c.type()))
            .toList();
        if (!now.equals(columns.stream().map(c -> List.of(c.name(), c.type())).toList())) {
          return null;
        }
        var given = values.get(path + suffix(filter));
        var sorted = new ArrayList<>(given != null ? given : materializeRows(path, columns));
        sorted.sort((a, b) -> {
          for (var i : key) {
            int by = KeyedRead.compare(a.get(i), b.get(i));
            if (by != 0) {
              return by;
            }
          }
          return 0;
        });
        return List.copyOf(sorted);
      });
      var fields = columns.stream()
          .map(c -> new Field(c.name(), c.type(), kind(c.type())))
          .toList();
      var scanned = new Run() {
        private int at;
        private boolean over;

        @Override
        public Portion next(int count) {
          var portion = scan + " " + at;
          try {
            note(portion);
            call(portion, queryFailure(QueryException.Failure.CANCELLED));
          } catch (Exception e) {
            over = true;
            giving = null;
            var kind =
                e instanceof QueryException q && q.failure() == QueryException.Failure.CANCELLED
                    ? Failure.Kind.CANCELLED
                    : Failure.Kind.OTHER;
            return new Portion(
                List.of(serverError(kind, e.getMessage())),
                List.of(),
                false,
                TOOK,
                Transaction.NONE,
                true);
          }
          var next = rows.subList(at, Math.min(rows.size(), at + count));
          var from = at;
          at += next.size();
          over = at >= rows.size();
          if (over) {
            giving = null;
          }
          return new Portion(
              List.of(new Result.Rows(fields, from, List.copyOf(next))),
              List.of(),
              !over,
              TOOK,
              Transaction.NONE,
              true);
        }

        @Override
        public Abandoned close() {
          var unread = !over;
          if (unread) {
            noted("close " + scan);
            over = true;
          }
          giving = null;
          var failure = unread ? givingUp.get(scan) : null;
          return failure == null
              ? Abandoned.NOTHING
              : new Abandoned(Optional.of(failure), List.of());
        }
      };
      giving = scanned;
      return scanned;
    }

    @Override
    public Writing writer(Table t) throws QueryException {
      var path = path(t);
      var begin = "writer " + path;
      try {
        note(begin);
        call(begin, queryFailure(QueryException.Failure.CANCELLED));
      } catch (QueryException e) {
        throw e;
      } catch (Exception _) {
        throw queryFailure(QueryException.Failure.OTHER);
      }
      if (readOnly) {
        throw QueryException.of(
            QueryException.Failure.ACCESS_DENIED,
            "The connection is read-only, so nothing is written on it");
      }
      var outline =
          container(t.container()) == null ? null : find(container(t.container()), t.name());
      if (outline == null) {
        throw queryFailure(QueryException.Failure.NOT_FOUND);
      }
      var working = new ArrayList<>(materializeRows(path, tableColumns(t, outline)));
      return new Writing() {
        private boolean open = true;

        @Override
        public Optional<Changes.Outcome> write(Changes batch) throws QueryException {
          requireOpen();
          var key = "batch " + path;
          try {
            note(key);
            call(key, queryFailure(QueryException.Failure.CANCELLED));
          } catch (QueryException e) {
            open = false;
            throw e;
          } catch (Exception _) {
            open = false;
            throw queryFailure(QueryException.Failure.OTHER);
          }
          for (var st : batch.statements(made.provider())) {
            Journal.sql(
                made.provider(),
                Purpose.CHANGES,
                st.sql(),
                _ -> new Outcome.Changed(1),
                () -> null);
          }
          if (refusing.contains(path)) {
            open = false;
            noted("rollback " + path);
            return Optional.of(new Changes.Outcome.Refused());
          }
          var trial = new ArrayList<>(working);
          var outcome = applied(trial, batch);
          if (!(outcome instanceof Changes.Outcome.Committed)) {
            open = false;
            noted("rollback " + path);
            return Optional.of(outcome);
          }
          working.clear();
          working.addAll(trial);
          done.add(key);
          return Optional.empty();
        }

        // As core's, within its bound: an interrupt does not stop it, held or not.
        @Override
        public void commit() throws QueryException {
          requireOpen();
          var key = "commit " + path;
          note(key);
          open = false;
          ending(key);
          var failure = failures.get(key);
          if (failure != null) {
            failed.add(key);
            throw failure instanceof QueryException q
                ? q
                : queryFailure(QueryException.Failure.OTHER);
          }
          store(path, working);
          done.add(key);
        }

        @Override
        public void rollBack() {
          if (open) {
            open = false;
            noted("rollback " + path);
          }
        }

        // As core's: nothing is written or committed once the writing is over.
        private void requireOpen() {
          if (!open) {
            throw new IllegalStateException("The writer is over");
          }
        }
      };
    }

    // The changes made in the rows, as core checks and writes them: where a row an update or a
    // deletion names is not there once, Missed, and the rows as they were.
    // Where it is missed, the rows may be changed in part.
    private static Changes.Outcome applied(List<List<Object>> next, Changes changes) {
      // The key's columns, or all of them where the table has none.
      var keyCols = Changes.keyColumns(changes.columns());
      var ordered = new ArrayList<Change>();
      for (var kind : List.of(Change.Update.class, Change.Delete.class, Change.Insert.class)) {
        for (var change : changes.changes()) {
          if (kind.isInstance(change)) {
            ordered.add(change);
          }
        }
      }
      // Check every update and delete against the rows as read before applying, as core does.
      for (var change : ordered) {
        switch (change) {
          case Change.Update(var origRow, var newVals) -> {
            long count = next.stream()
                .filter(row ->
                    keyCols.stream().allMatch(k -> Objects.equals(row.get(k), origRow.get(k)))
                        && newVals.keySet().stream()
                            .allMatch(c -> Objects.equals(row.get(c), origRow.get(c))))
                .count();
            if (count != 1) {
              return new Changes.Outcome.Missed(change, count);
            }
          }
          case Change.Delete(var origRow) -> {
            long count = next.stream()
                .filter(row ->
                    keyCols.stream().allMatch(k -> Objects.equals(row.get(k), origRow.get(k))))
                .count();
            if (count != 1) {
              return new Changes.Outcome.Missed(change, count);
            }
          }
          case Change.Insert _ -> {
            // A new row has no row to check.
          }
        }
      }
      for (var change : ordered) {
        switch (change) {
          case Change.Update(var origRow, var newVals) -> {
            int matched = -1;
            long count = 0;
            for (int r = 0; r < next.size(); r++) {
              var row = next.get(r);
              if (keyCols.stream().allMatch(k -> Objects.equals(row.get(k), origRow.get(k)))) {
                matched = r;
                count++;
              }
            }
            if (count != 1) {
              return new Changes.Outcome.Missed(change, count);
            }
            var updated = new ArrayList<>(next.get(matched));
            newVals.forEach(updated::set);
            next.set(matched, Collections.unmodifiableList(updated));
          }
          case Change.Delete(var origRow) -> {
            int matched = -1;
            long count = 0;
            for (int r = 0; r < next.size(); r++) {
              var row = next.get(r);
              if (keyCols.stream().allMatch(k -> Objects.equals(row.get(k), origRow.get(k)))) {
                matched = r;
                count++;
              }
            }
            if (count != 1) {
              return new Changes.Outcome.Missed(change, count);
            }
            next.remove(matched);
          }
          case Change.Insert(var newVals) -> {
            var inserted = new Object[changes.columns().size()];
            newVals.forEach((c, v) -> inserted[c] = v);
            next.add(Collections.unmodifiableList(Arrays.asList(inserted)));
          }
        }
      }
      return new Changes.Outcome.Committed();
    }

    @Override
    public DocumentEdit.Outcome write(DocumentEdit edit) throws QueryException {
      if (busy.incrementAndGet() > 1) {
        overlapped = true;
      }
      try {
        var collection = edit.collection();
        var path = path(collection);
        var key = "edit " + path;
        try {
          note(key);
          call(key, queryFailure(QueryException.Failure.CANCELLED));
        } catch (QueryException e) {
          throw e;
        } catch (Exception _) {
          throw queryFailure(QueryException.Failure.OTHER);
        }
        if (readOnly) {
          throw QueryException.of(
              QueryException.Failure.ACCESS_DENIED,
              "The connection is read-only: "
                  + edit.command().first()
                  + " was not sent, as it may change data");
        }
        var tableOutline = container(collection.container()) == null
            ? null
            : find(container(collection.container()), collection.name());
        if (tableOutline == null) {
          throw queryFailure(QueryException.Failure.NOT_FOUND);
        }
        if (view(tableOutline) || collection.kind() != Table.Kind.TABLE) {
          throw QueryException.of(QueryException.Failure.OTHER, "Views cannot be edited");
        }
        var forcedOutcome = forced.remove(key);
        var outcome = Journal.command(
            made.provider().documents(),
            Purpose.CHANGES,
            collection.container().database().name(),
            edit.command(),
            result -> new Outcome.Changed(result instanceof DocumentEdit.Outcome.Written ? 1 : 0),
            () -> forcedOutcome != null ? forcedOutcome : applyDocumentEdit(path, edit));
        done.add(key);
        return outcome;
      } finally {
        busy.decrementAndGet();
      }
    }

    private DocumentEdit.Outcome applyDocumentEdit(String path, DocumentEdit edit)
        throws QueryException {
      var stored = new ArrayList<>(documents.getOrDefault(path, List.of()));
      switch (edit) {
        case DocumentEdit.Replace(var _, var original, var replacement) -> {
          int index = stored.indexOf(original);
          if (index < 0) {
            return new DocumentEdit.Outcome.Changed();
          }
          var next = replacement.has("_id") ? replacement : prependId(original, replacement);
          stored.set(index, next);
        }
        case DocumentEdit.Insert(var _, var doc) -> {
          var next =
              doc.has("_id") ? doc : prependId(Document.of("_id", Bson.ObjectId.next()), doc);
          var id = next.get("_id");
          if (stored.stream().anyMatch(d -> d.has("_id") && Objects.equals(d.get("_id"), id))) {
            throw QueryException.of(
                QueryException.Failure.OTHER, "E11000 duplicate key error on _id");
          }
          stored.add(next);
        }
        case DocumentEdit.Delete(var _, var original) -> {
          int index = stored.indexOf(original);
          if (index < 0) {
            return new DocumentEdit.Outcome.Changed();
          }
          stored.remove(index);
        }
      }
      documents.put(path, List.copyOf(stored));
      counts.put(path, (long) stored.size());
      estimates.put(path, OptionalLong.of(stored.size()));
      return new DocumentEdit.Outcome.Written();
    }

    private static Document prependId(Document source, Document target) {
      var entries = new ArrayList<Document.Entry>(target.size() + 1);
      entries.add(new Document.Entry("_id", source.get("_id")));
      entries.addAll(target.entries());
      return new Document(entries);
    }

    // The table's rows from now on, as a commit leaves them.
    private void store(String path, List<List<Object>> rows) {
      values.put(path, List.copyOf(rows));
      counts.put(path, (long) rows.size());
      estimates.put(path, OptionalLong.of(rows.size()));
    }

    private List<List<Object>> materializeRows(String path, List<Column> columns) {
      var given = values.get(path);
      if (given != null) {
        return given;
      }
      long count = counts.getOrDefault(path, 3L);
      var fields = columns.stream()
          .map(c -> new Field(c.name(), c.type(), kind(c.type())))
          .toList();
      var rows = new ArrayList<List<Object>>();
      for (long i = 0; i < count; i++) {
        var row = new Object[fields.size()];
        for (int c = 0; c < row.length; c++) {
          row[c] = columns.get(c).nullable() && i % 7 == 6 ? null : value(fields.get(c), i);
        }
        rows.add(Collections.unmodifiableList(Arrays.asList(row)));
      }
      return rows;
    }

    private Outline container(Container c) {
      return switch (c) {
        case Database d -> find(root(), d.name());
        case Schema s -> find(find(root(), s.database().name()), s.name());
      };
    }

    @Override
    public Run run(String sql) {
      return run(sql, Purpose.STATEMENT);
    }

    // The values bound note bind <host> <values>, NULL for null, before the statement runs.
    @Override
    public Run run(String sql, List<String> values) {
      if (!values.isEmpty()) {
        noted("bind " + host + " "
            + String.join(", ", values.stream().map(v -> v == null ? "NULL" : v).toList()));
      }
      return run(sql, Purpose.STATEMENT);
    }

    @Override
    public AgentQuery.Outcome agentQuery(String sql, int maxRows) throws QueryException {
      if (lost) {
        throw QueryException.of(QueryException.Failure.CONNECTION_LOST, GONE);
      }
      var invalid = AgentQuery.validate(sql, made.provider());
      if (invalid != null) {
        return new AgentQuery.Outcome.Refused(invalid);
      }
      if (made.provider().keepsDocuments()) {
        return agentDocumentQuery(sql, maxRows);
      }
      if (readOnly && ReadWrite.in(sql, made.provider())) {
        return new AgentQuery.Outcome.Failed(
            Failure.of(
                Failure.Kind.ACCESS_DENIED,
                "The connection is read-only, and this statement may turn that off for the"
                    + " session, so it was not sent. SHOW reads a setting."),
            Duration.ZERO,
            false);
      }
      int limit = Math.clamp(maxRows, 1, AgentQuery.MAX_ROWS_LIMIT);
      var builder = new AgentQuery.Builder(limit);
      manual(true);
      Failure failure = null;
      boolean connectionLost = false;
      var running = run(sql, Purpose.AGENT);
      try {
        failure = readAgentPortions(running, builder, limit);
        connectionLost = failure != null && failure.kind() == Failure.Kind.CONNECTION_LOST;
      } finally {
        var abandoned = running.close();
        if (abandoned.failure().isPresent()
            && abandoned.failure().get().kind() == Failure.Kind.CONNECTION_LOST) {
          connectionLost = true;
        }
        if (rollbackFailures.contains(number)) {
          noted("rollback failed " + host);
          lost = true;
          connectionLost = true;
        } else {
          Journal.call(Purpose.TRANSACTION, Journal.ROLLBACK, () -> {
            noted("rollback " + host);
            return null;
          });
          transaction = Transaction.NONE;
          manual(false);
        }
      }
      if (failure != null) {
        return new AgentQuery.Outcome.Failed(failure, TOOK, connectionLost);
      }
      return builder.finish(TOOK, connectionLost);
    }

    private AgentQuery.Outcome agentDocumentQuery(String statement, int maxRows) {
      if (!readOnly) {
        return new AgentQuery.Outcome.Refused(
            "Agent queries require a read-only document session.");
      }
      int limit = Math.clamp(maxRows, 1, AgentQuery.MAX_ROWS_LIMIT);
      var builder = new AgentQuery.DocumentBuilder(limit);
      Failure failure = null;
      boolean connectionLost = false;
      var running = run(statement, Purpose.AGENT);
      try {
        failure = readAgentDocumentPortions(running, builder, limit);
        connectionLost = failure != null && failure.kind() == Failure.Kind.CONNECTION_LOST;
      } finally {
        var abandoned = running.close();
        if (abandoned.failure().isPresent()
            && abandoned.failure().get().kind() == Failure.Kind.CONNECTION_LOST) {
          connectionLost = true;
        }
      }
      if (failure != null) {
        return new AgentQuery.Outcome.Failed(failure, TOOK, connectionLost);
      }
      return builder.finish(TOOK, connectionLost);
    }

    private static Failure readAgentDocumentPortions(
        Run running, AgentQuery.DocumentBuilder builder, int limit) {
      boolean more = true;
      while (more) {
        int want = Math.min(limit - builder.rowCount(), 100);
        if (want < 1) {
          builder.markMoreRows();
          return null;
        }
        var portion = running.next(want);
        var failure = AgentQuery.applyDocumentPortion(portion, builder);
        if (failure != null) {
          return failure;
        }
        more = portion.more();
        if (builder.truncated()) {
          return null;
        }
        if (more && builder.rowCount() >= limit) {
          builder.markMoreRows();
          return null;
        }
      }
      return null;
    }

    @Override
    public AgentQuery.Outcome agentQuery(Script.Parsed statement, int maxRows)
        throws QueryException {
      return agentQuery(statement.statement(), maxRows);
    }

    @Override
    public AgentExecute.Outcome agentExecute(Script.Parsed parsed) throws QueryException {
      var statement = parsed.statement();
      if (lost) {
        throw QueryException.of(QueryException.Failure.CONNECTION_LOST, GONE);
      }
      var invalid = AgentExecute.validate(statement, made.provider(), false);
      if (invalid != null) {
        return new AgentExecute.Outcome.Refused(invalid);
      }
      var collector = new AgentExecute.DocumentCollector();
      Failure failure = null;
      boolean connectionLost = false;
      var running = run(statement, Purpose.AGENT);
      try {
        var step = AgentExecute.readAllDocuments(running::next, collector);
        failure = step.failure();
        connectionLost = step.connectionLost();
      } finally {
        var abandoned = running.close();
        if (abandoned.failure().isPresent()
            && abandoned.failure().get().kind() == Failure.Kind.CONNECTION_LOST) {
          connectionLost = true;
        }
      }
      if (failure != null) {
        return new AgentExecute.Outcome.Failed(
            failure, Transaction.NONE, TOOK, connectionLost, collector.written());
      }
      return collector.finish(TOOK, connectionLost);
    }

    private static Failure readAgentPortions(Run running, AgentQuery.Builder builder, int limit) {
      boolean more = true;
      while (more) {
        int want = Math.min(limit - builder.rowCount(), 100);
        if (want < 1) {
          builder.markMoreRows();
          return null;
        }
        var portion = running.next(want);
        var failure = AgentQuery.applyPortion(portion, builder);
        if (failure != null) {
          return failure;
        }
        more = portion.more();
        if (builder.truncated()) {
          return null;
        }
        if (more && builder.rowCount() >= limit) {
          builder.markMoreRows();
          return null;
        }
      }
      return null;
    }

    // A statement, sent for the purpose given: a console's, a file's, or an agent's.
    @Override
    public Run run(String sql, Purpose purpose) {
      var word = sql.strip().split("\\s+", 2)[0].toUpperCase(Locale.ROOT);
      boolean ends = word.equals("COMMIT") || word.equals("ROLLBACK");
      boolean pg = made.provider() == Provider.POSTGRESQL;
      var setting = pg ? "" : sql.replace(" ", "").toLowerCase(Locale.ROOT);
      boolean known = ends
          || word.equals("BEGIN")
          || word.equals("START")
          || setting.matches("setautocommit=[01]|setcompletion_type=[01]");
      var dynamic = dynamicStatements.get(sql);
      var answer = pg && transaction == Transaction.FAILED && !ends
          ? new Answer(
              List.of(new Failure(
                  Failure.Kind.OTHER,
                  "current transaction is aborted, commands ignored until end of transaction"
                      + " block",
                  "25P02",
                  0,
                  0,
                  "",
                  0,
                  0,
                  "",
                  "",
                  "",
                  "")),
              List.of())
          : readOnly && isWrite(sql)
              ? new Answer(
                  List.of(new Failure(
                      Failure.Kind.OTHER,
                      "ERROR: cannot execute in a read-only transaction",
                      "25006",
                      0,
                      0,
                      "",
                      0,
                      0,
                      "",
                      "",
                      "",
                      "")),
                  List.of())
              : dynamic != null
                  ? dynamic.get()
                  : statements.getOrDefault(
                      sql,
                      known
                          ? new Answer(List.of(new Result.Count(0)), List.of())
                          : new Answer(
                              List.of(serverError(
                                  Failure.Kind.INVALID,
                                  "syntax error at or near \"" + sql.split("\\s+", 2)[0] + "\"")),
                              List.of()));
      return new Run() {
        private int result; // of the answer, the one read next
        private long position; // in its rows
        private boolean started;
        private boolean over;

        // The statement is sent with its first portion, as core's.
        @Override
        public Portion next(int count) {
          if (started) {
            return portion(count);
          }
          if (made.provider().keepsDocuments()) {
            var parsed = Script.Parsed.of(sql);
            if (parsed.request() != null && parsed.request().command() != null) {
              return Journal.command(
                  made.provider().documents(),
                  purpose,
                  database,
                  parsed.request().command(),
                  Execution::outcome,
                  () -> portion(count));
            }
          }
          return Journal.sql(
              made.provider(), purpose, sql, Execution::outcome, () -> portion(count));
        }

        private Portion portion(int count) {
          if (busy.incrementAndGet() > 1) {
            overlapped = true;
          }
          try {
            var key =
                started ? "next " + host + " " + sql + " " + position : "run " + host + " " + sql;
            started = true;
            try {
              note(key);
              call(key, queryFailure(QueryException.Failure.CANCELLED));
            } catch (Exception _) {
              over = true;
              var cancelled =
                  new Failure(Failure.Kind.CANCELLED, "", "57014", 0, 0, "", 0, 0, "", "", "", "");
              if (pg && (manual || transaction == Transaction.OPEN)) {
                transaction = Transaction.FAILED;
              }
              return new Portion(
                  List.of(cancelled), List.of(), false, TOOK, said(false, true), mode(false, true));
            }
            var failure =
                !answer.results().isEmpty() && answer.results().getLast() instanceof Failure f
                    ? f
                    : null;
            boolean fails = failure != null;
            lost = fails && failure.kind() == Failure.Kind.CONNECTION_LOST;
            if (key.startsWith("run ") && !lost) {
              transaction = after(word, setting, sql, failure, pg);
            }
            var out = new ArrayList<Result>();
            boolean more = false;
            while (result < answer.results().size()) {
              var next = answer.results().get(result);
              if (next instanceof Result.Rows r) {
                int from = (int) position;
                int to = (int) Math.min(r.rows().size(), position + count);
                out.add(new Result.Rows(
                    r.fields(),
                    from,
                    r.rows().subList(from, to),
                    r.documents().isEmpty() ? List.of() : r.documents().subList(from, to)));
                position = to;
                if (to < r.rows().size()) {
                  more = true;
                  break;
                }
                position = 0;
              } else {
                out.add(next);
              }
              result++;
            }
            over = !more;
            if (more) {
              giving = this;
              own |= key.startsWith("run ") && pg && !manual && transaction == Transaction.NONE;
            } else if (giving == this) {
              giving = null;
              own = false;
            }
            done.add(key);
            var messages = key.startsWith("run ") ? answer.messages() : List.<Message>of();
            return new Portion(out, messages, more, TOOK, said(more, fails), mode(more, fails));
          } finally {
            busy.decrementAndGet();
          }
        }

        @Override
        public Abandoned close() {
          boolean gaveUp = !over;
          if (gaveUp) {
            noted("close " + host + " " + sql);
          }
          over = true;
          if (giving == this) {
            giving = null;
          }
          var failure = gaveUp ? Optional.ofNullable(givingUp.get(sql)) : Optional.<Failure>empty();
          if (own) {
            own = false; // committed, or rolled back where that failed: nothing stays open
          } else if (failure.isPresent() && pg && transaction == Transaction.OPEN) {
            transaction = Transaction.FAILED; // in the user's transaction, the failure fails it
          }
          var says = gaveUp ? givingUpSays.get(sql) : null;
          return new Abandoned(failure, says == null ? List.of() : List.of(says));
        }
      };
    }

    // Whether the completion clause says AND NO CHAIN, outside the statement's comments.
    private static boolean noChain(String sql) {
      var code = COMMENTS.matcher(sql).replaceAll(" ").toUpperCase(Locale.ROOT);
      return NO_CHAIN.matcher(code).find();
    }

    // The transaction as the server leaves it after the statement, with its auto-commit.
    private Transaction after(
        String word, String setting, String sql, Failure failure, boolean pg) {
      boolean fails = failure != null;
      if (!fails && !pg) {
        seen = manual; // the driver follows the server's status after what ended well
      }
      if (beginning.contains(sql)) {
        return Transaction.OPEN;
      }
      if (turningOn.contains(sql) && manual) {
        manual = false; // behind the driver's back, also where the statement then fails
        return Transaction.NONE; // turned on from off, it commits
      }
      if (!fails && setting.startsWith("setautocommit=")) {
        boolean on = setting.endsWith("1");
        boolean was = manual;
        manual = !on;
        seen = manual;
        return on && was ? Transaction.NONE : transaction; // turned on from off, it commits
      }
      if (!fails && setting.startsWith("setcompletion_type=")) {
        chain = setting.endsWith("1");
        return transaction;
      }
      switch (word) {
        case "BEGIN", "START" -> {
          return fails ? transaction : Transaction.OPEN;
        }
        case "COMMIT", "ROLLBACK" -> {
          if (!fails && sql.toUpperCase(Locale.ROOT).matches("ROLLBACK\\b.*\\bTO\\b.*")) {
            return transaction; // to a savepoint: what came before it stays
          }
          if (!fails) {
            boolean chains = chain && !noChain(sql);
            return chains ? Transaction.OPEN : Transaction.NONE;
          }
          return pg && word.equals("COMMIT") || rolledBack(failure)
              ? Transaction.NONE
              : transaction;
        }
        case "CREATE", "ALTER", "DROP" -> {
          if (!pg) {
            return Transaction.NONE; // committed before it runs, also where it fails
          }
        }
        default -> {
          // Every other statement goes on below.
        }
      }
      if (fails) {
        if (pg) {
          return manual || transaction == Transaction.OPEN ? Transaction.FAILED : transaction;
        }
        return rolledBack(failure) ? Transaction.NONE : transaction;
      }
      return manual ? Transaction.OPEN : transaction;
    }

    private boolean blind() {
      return made.provider() != Provider.POSTGRESQL && blind.contains(host);
    }

    // What a portion says of the transaction, as core's do.
    private Transaction said(boolean more, boolean failed) {
      return lost || blind() || made.provider() != Provider.POSTGRESQL && (more || failed)
          ? Transaction.UNKNOWN
          : transaction;
    }

    // What a portion says of the auto-commit: as of the transaction, from the same status.
    private Boolean mode(boolean more, boolean failed) {
      return said(more, failed) == Transaction.UNKNOWN && made.provider() != Provider.POSTGRESQL
              || lost
          ? null
          : !manual;
    }

    /**
     * The file's statements run as {@link #run} runs a console's, one after another; a copy notes
     * {@code copy <host> <sql>} with the rows it was given, and fails where a statement of the
     * same text was made to; Commit and Rollback run as their statements.
     */
    @Override
    public FileRun.Report runFile(FileRun file) {
      return file.run(new FileRun.Target() {
        @Override
        public Optional<Failure> run(String sql) {
          var running = FakeLink.this.run(sql, Purpose.FILE);
          try {
            while (true) {
              var portion = running.next(1_000);
              var failure = portion.results().stream()
                  .filter(Failure.class::isInstance)
                  .map(Failure.class::cast)
                  .findFirst();
              if (failure.isPresent() || !portion.more()) {
                return failure;
              }
            }
          } finally {
            running.close();
          }
        }

        // Named whole, as Reader is the fake's own.
        @Override
        public Optional<Failure> copy(String sql, java.io.Reader rows) {
          var text = new StringWriter();
          try {
            rows.transferTo(text);
          } catch (IOException _) {
            return Optional.of(
                new Failure(Failure.Kind.CANCELLED, "", "57014", 0, 0, "", 0, 0, "", "", "", ""));
          }
          noted("copy " + host + " " + sql + " " + text);
          var answer = statements.get(sql);
          return answer != null
                  && !answer.results().isEmpty()
                  && answer.results().getLast() instanceof Failure f
              ? Optional.of(f)
              : Optional.empty();
        }

        @Override
        public Optional<Failure> begin() {
          manual(true);
          return Optional.empty();
        }

        @Override
        public Optional<Failure> commit() {
          return run("COMMIT");
        }

        @Override
        public Optional<Failure> rollback() {
          return run("ROLLBACK");
        }

        @Override
        public Optional<Failure> end() {
          manual(false);
          return Optional.empty();
        }
      });
    }

    @Override
    public void manual(boolean manual) {
      // As JDBC drivers do: nothing is sent where the driver thinks it has that mode already.
      if (seen == manual) {
        return;
      }
      Journal.call(Purpose.TRANSACTION, Journal.autoCommit(!manual), () -> {
        noted("autocommit " + host + (manual ? " off" : " on"));
        return null;
      });
      seen = manual;
      boolean was = this.manual;
      this.manual = manual;
      if (was && !manual && transaction != Transaction.NONE) {
        noted("commit by auto-commit " + host); // turned on, it commits what is open
        transaction = Transaction.NONE;
      }
    }

    @Override
    public Status status() throws QueryException {
      return Journal.sql(
          made.provider(), Purpose.TRANSACTION, "DO 0", status -> Outcome.DONE, this::asked);
    }

    @Override
    public Quoting quoting() throws QueryException {
      var syntax = made.provider().dialect().syntax();
      var query = syntax.quotingQuery();
      if (query.isEmpty()) {
        return syntax.quoting();
      }
      return Journal.sql(made.provider(), Purpose.SESSION, query.get(), _ -> Outcome.DONE, () -> {
        var key = "quoting " + host;
        note(key);
        try {
          call(key, queryFailure(QueryException.Failure.CANCELLED));
        } catch (QueryException e) {
          throw e;
        } catch (Exception _) {
          throw queryFailure(QueryException.Failure.OTHER);
        }
        done.add(key);
        var mode = sqlModes.get(host);
        return mode == null ? syntax.quoting() : syntax.quotingOf(mode);
      });
    }

    private Status asked() throws QueryException {
      var key = "transaction " + host;
      try {
        note(key);
        call(key, queryFailure(QueryException.Failure.CANCELLED));
      } catch (QueryException e) {
        throw e;
      } catch (Exception _) {
        throw queryFailure(QueryException.Failure.OTHER);
      }
      done.add(key);
      if (blind()) {
        return new Status(Transaction.UNKNOWN, null);
      }
      seen = manual; // as core sets the driver's idea from the server's status
      if (own) {
        return new Status(Transaction.OPEN, false); // pgjdbc's, while core reads in its own
      }
      return new Status(transaction, !manual);
    }

    // A copy's call on a table: as a call on its rows, recorded as the copy's.
    private <T> T copying(String key, Table t, boolean writes, RowsCall<T> call)
        throws QueryException {
      return Journal.sql(
          made.provider(),
          Purpose.TRANSFER,
          key,
          _ -> Outcome.DONE,
          () -> table(key, t, writes, call));
    }

    // Rows written and not committed, applied as the transaction commits.
    private final List<Runnable> uncommitted = new ArrayList<>();

    @Override
    public Source source() {
      return new Source() {
        @Override
        public Provider provider() {
          return made.provider();
        }

        @Override
        public void prepare() {
          // Nothing to set up or end in the fake.
        }

        @Override
        public List<Column> columns(Table table) throws CatalogException {
          return FakeLink.this.columns(table);
        }

        @Override
        public long count(Table t) throws QueryException {
          var path = path(t);
          return copying("copy count " + path, t, false, table ->
              (long) materializeRows(path, tableColumns(t, table)).size());
        }

        // The outline's lines of its columns, without their keys, in one made-up CREATE TABLE
        // that the target's DDL reads back; its indexes and keys a statement each, which do
        // nothing.
        @Override
        public Definition definition(Table t, Placement placement) throws QueryException {
          var path = path(t);
          return copying("copy define " + path, t, false, table -> {
            var into = placement.into();
            var named = (into.container() instanceof Schema s
                    ? s.database().name() + "." + s.name()
                    : into.container().name())
                + "." + into.name();
            var lines = table.children().stream()
                .map(Outline::text)
                .filter(line -> !line.startsWith("#"))
                .map(line -> line.split(" > ", 2)[0])
                .toList();
            return new Definition(
                Item.of(t.container(), Item.Kind.TABLE, t.name()),
                List.of("CREATE TABLE " + named + " (" + String.join("; ", lines) + ")"),
                false,
                List.of("CREATE INDEX ON " + named),
                List.of("ALTER TABLE " + named + " ADD FOREIGN KEY"),
                List.of(),
                "DROP TABLE IF EXISTS " + named,
                List.of(),
                List.of(),
                java.util.Set.of(),
                java.util.Set.of());
          });
        }

        @Override
        public String identity() {
          return host;
        }

        @Override
        public Reading read(Selection selection) throws QueryException {
          var t = selection.table();
          var path = path(t);
          var all = copying("copy read " + path, t, false, table -> {
            var columns = tableColumns(t, table);
            var names = columns.stream().map(Column::name).toList();
            var rows = new ArrayList<List<Object>>();
            for (var row : materializeRows(path, columns)) {
              var values = new ArrayList<Object>();
              for (var column : selection.columns()) {
                var value = row.get(names.indexOf(column.name()));
                values.add(value == null ? null : String.valueOf(value));
              }
              rows.add(Collections.unmodifiableList(values));
            }
            return rows;
          });
          return new Reading() {
            private int at;

            @Override
            public Batch next(int count, long budget) {
              var rows = all.subList(at, Math.min(all.size(), at + count));
              at += rows.size();
              return new Batch(rows, at < all.size());
            }

            @Override
            public void close() {
              // Nothing to set up or end in the fake.
            }
          };
        }
      };
    }

    @Override
    public Target target() {
      return new Target() {
        @Override
        public Provider provider() {
          return made.provider();
        }

        @Override
        public boolean readOnly() {
          return readOnly;
        }

        @Override
        public void prepare() {
          // Nothing to set up or end in the fake.
        }

        @Override
        public String identity() {
          return host;
        }

        @Override
        public OptionalLong statementLimit() {
          return OptionalLong.empty();
        }

        @Override
        public Shape shape(Table table) throws CatalogException {
          return new Shape(FakeLink.this.columns(table), java.util.Set.of());
        }

        @Override
        public List<ForeignKey> foreignKeys(Table table) throws CatalogException {
          return FakeLink.this.foreignKeys(table);
        }

        @Override
        public boolean hasRows(Table t) throws QueryException {
          var path = path(t);
          return copying(
              "copy has rows " + path,
              t,
              false,
              table -> !materializeRows(path, tableColumns(t, table)).isEmpty());
        }

        // As PostgreSQL, which has no switch for them.
        @Override
        public boolean keyChecks(boolean on) {
          return false;
        }

        // Never asked, as the checks are never off.
        @Override
        public long unmatched(ForeignKey key) {
          return 0;
        }

        @Override
        public java.util.Set<String> taken(Table t) {
          return java.util.Set.of();
        }

        @Override
        public boolean transactional(Table t) {
          return true;
        }

        @Override
        public void begin() {
          noted("copy begin " + host);
        }

        @Override
        public long empty(Table t) throws QueryException {
          var path = path(t);
          return copying("empty " + path, t, true, table -> {
            var before = materializeRows(path, tableColumns(t, table)).size();
            uncommitted.add(() -> store(path, new ArrayList<>()));
            return (long) before;
          });
        }

        @Override
        public long write(Table t, List<String> columns, List<List<Object>> rows)
            throws QueryException {
          var path = path(t);
          return copying("copy write " + path, t, true, table -> {
            var into = tableColumns(t, table);
            var made = new ArrayList<List<Object>>();
            for (var row : rows) {
              var values = new ArrayList<Object>();
              for (var column : into) {
                var at = columns.indexOf(column.name());
                values.add(at < 0 ? null : row.get(at));
              }
              made.add(Collections.unmodifiableList(values));
            }
            uncommitted.add(() -> {
              var stored = new ArrayList<>(materializeRows(path, into));
              stored.addAll(made);
              store(path, stored);
            });
            return (long) rows.size();
          });
        }

        // As write, but for a row that holds a value refusesImported gives, which it leaves out.
        @Override
        public Written writeEach(
            Table t, List<String> columns, List<List<Object>> rows, boolean transactional)
            throws QueryException {
          var path = path(t);
          var refusals = refusedValues.getOrDefault(path, java.util.Set.of());
          var taken = new ArrayList<List<Object>>();
          var left = new ArrayList<Refused>();
          for (var i = 0; i < rows.size(); i++) {
            var row = rows.get(i);
            var value =
                row.stream().map(String::valueOf).filter(refusals::contains).findFirst();
            if (value.isPresent()) {
              left.add(new Refused(i, "Duplicate entry '" + value.get() + "' for key 'PRIMARY'"));
            } else {
              taken.add(row);
            }
          }
          copying("copy write each " + path, t, true, table -> {
            uncommitted.add(() -> {
              var stored = new ArrayList<>(materializeRows(path, tableColumns(t, table)));
              for (var row : taken) {
                var cells = new ArrayList<Object>();
                for (var column : tableColumns(t, table)) {
                  var at = columns.indexOf(column.name());
                  cells.add(at < 0 ? null : row.get(at));
                }
                stored.add(Collections.unmodifiableList(cells));
              }
              store(path, stored);
            });
            return (long) taken.size();
          });
          return new Written(taken.size(), left);
        }

        // Each statement keyed copy ddl <host> <sql>, refused on a read-only link; a CREATE TABLE
        // of the made-up definition puts the table into the outline, empty, and a DROP TABLE takes
        // it out, both at once, as MariaDB and MySQL do.
        @Override
        public void execute(Table t, List<String> statements) throws QueryException {
          for (var sql : statements) {
            var key = "copy ddl " + host + " " + sql;
            Journal.sql(made.provider(), Purpose.TRANSFER, sql, d -> Outcome.DONE, () -> {
              try {
                note(key);
                call(key, queryFailure(QueryException.Failure.CANCELLED));
              } catch (QueryException e) {
                throw e;
              } catch (Exception _) {
                throw queryFailure(QueryException.Failure.OTHER);
              }
              if (readOnly) {
                throw QueryException.of(
                    QueryException.Failure.OTHER,
                    "ERROR: cannot execute in a read-only transaction");
              }
              var children = container(t.container()).children();
              if (sql.startsWith("DROP TABLE ")) {
                children.removeIf(line -> name(line).equals(t.name()));
                values.remove(path(t));
              } else if (sql.startsWith("CREATE TABLE ")) {
                var columns = new ArrayList<Outline>();
                for (var line :
                    sql.substring(sql.indexOf('(') + 1, sql.lastIndexOf(')')).split("; ")) {
                  columns.add(new Outline(line, new ArrayList<>()));
                }
                children.add(new Outline(t.name(), columns));
                store(path(t), List.of());
              }
              done.add(key);
              return null;
            });
          }
        }

        @Override
        public void written(Table table, List<String> columns) {
          // Nothing to set up or end in the fake.
        }

        @Override
        public void commit() throws QueryException {
          var key = "copy commit " + host;
          note(key);
          try {
            call(key, queryFailure(QueryException.Failure.CANCELLED));
          } catch (QueryException e) {
            throw e;
          } catch (Exception _) {
            throw queryFailure(QueryException.Failure.OTHER);
          }
          uncommitted.forEach(Runnable::run);
          uncommitted.clear();
        }

        @Override
        public void rollback() {
          noted("copy rollback " + host);
          uncommitted.clear();
        }

        @Override
        public void end() {
          uncommitted.clear();
        }
      };
    }

    // A search's call: on the link's database, one at a time, held and failed by its key.
    private <T> T searching(String key, Database of, java.util.function.Supplier<T> read)
        throws QueryException {
      return reading(key, of, Purpose.SEARCH, read);
    }

    // A read of the purpose, held or failed by its key; a table not found is not found.
    private <T> T reading(
        String key, Database of, Purpose purpose, java.util.function.Supplier<T> read)
        throws QueryException {
      return Journal.sql(made.provider(), purpose, key, x -> Outcome.DONE, () -> {
        if (busy.incrementAndGet() > 1) {
          overlapped = true;
        }
        try {
          if (database != null && !of.name().equals(database)) {
            throw queryFailure(QueryException.Failure.OTHER);
          }
          T result;
          try {
            result = read.get();
          } catch (java.util.NoSuchElementException _) {
            throw queryFailure(QueryException.Failure.NOT_FOUND);
          }
          try {
            note(key);
            call(key, queryFailure(QueryException.Failure.CANCELLED));
          } catch (QueryException e) {
            throw e;
          } catch (Exception _) {
            throw queryFailure(QueryException.Failure.OTHER);
          }
          done.add(key);
          return result;
        } finally {
          busy.decrementAndGet();
        }
      });
    }

    private String place(Container c) {
      return host + "/" + (c instanceof Schema x ? x.database().name() + "." + x.name() : c.name());
    }

    // A sample of a collection's documents, those documents gives in their order, read as core's
    // is a batch at a time: its opening keyed "sample <host>/<path>", each batch
    // "sample <host>/<path> <from>", and the freeing of its cursor where it is left open
    // "sample <host>/<path> close".
    @Override
    public Sampling sample(Table t, OptionalLong size) throws QueryException {
      if (!made.provider().keepsDocuments()) {
        throw queryFailure(QueryException.Failure.OTHER);
      }
      var path = path(t);
      var collectionDatabase = t.container().database();
      var all = reading(
          "sample " + path,
          collectionDatabase,
          Purpose.CATALOG,
          () -> documents.getOrDefault(path, List.of()));
      var docs = all.subList(0, (int) Math.min(size.orElse(Long.MAX_VALUE), all.size()));
      var types = new DocumentTypes(t);
      return new Sampling() {
        private int at;
        private boolean open = true;

        @Override
        public CollectionSample.Step next(int count) throws QueryException {
          if (open && at < docs.size()) {
            int from = at;
            int to = Math.min(docs.size(), from + count);
            reading("sample " + path + " " + from, collectionDatabase, Purpose.CATALOG, () -> {
              types.addAll(docs.subList(from, to));
              return to;
            });
            at = to;
            open = at < docs.size();
          }
          open &= at < docs.size();
          return new CollectionSample.Step(
              types.type(String.format(Locale.US, "From %,d documents.", at)),
              at,
              OptionalLong.of(open ? docs.size() : at),
              !open);
        }

        @Override
        public void close() throws QueryException {
          if (open) {
            open = false;
            reading("sample " + path + " close", collectionDatabase, Purpose.CATALOG, () -> true);
          }
        }
      };
    }

    // The tables of the scope with their columns: a database of PostgreSQL stands for its schemas
    // that are not the system's.
    private Map<Table, List<Column>> scoped(Container scope) {
      var tables = new java.util.LinkedHashMap<Table, List<Column>>();
      var containers = new ArrayList<Container>();
      if (scope instanceof Database d && made.provider() == Provider.POSTGRESQL) {
        for (var line : find(root(), d.name()).children()) {
          if (!line.text().startsWith("~")) {
            containers.add(new Schema(d, name(line), false));
          }
        }
      } else {
        containers.add(scope);
      }
      for (var c : containers) {
        var outline = container(c);
        if (outline == null) {
          continue;
        }
        for (var line : outline.children()) {
          var kind = line.text().startsWith("@") ? Table.Kind.VIEW : Table.Kind.TABLE;
          var table = new Table(c, name(line), kind);
          var columns = new ArrayList<Column>();
          for (var column : line.children()) {
            var parts = column.text().replaceFirst("^\\*", "").split(": ", 2);
            columns.add(new Column(table, parts[0], parts[1], true, 0));
          }
          tables.put(table, columns);
        }
      }
      return tables;
    }

    @Override
    public List<Found> objects(Container scope, Search search) throws QueryException {
      return searching("objects " + place(scope), scope.database(), () -> {
        var matching = search.compiled();
        var found = new ArrayList<Found>();
        var tables = scoped(scope);
        for (var table : tables.keySet()) {
          matching
              .in(table.name())
              .ifPresent(at -> found.add(new Found(
                  table.kind() == Table.Kind.VIEW ? Found.Kind.VIEW : Found.Kind.TABLE,
                  table.container(),
                  table,
                  table.name(),
                  false,
                  null,
                  at.start(),
                  at.end())));
        }
        for (var columns : tables.values()) {
          for (var column : columns) {
            matching
                .in(column.name())
                .ifPresent(at -> found.add(new Found(
                    Found.Kind.COLUMN,
                    column.table().container(),
                    column.table(),
                    column.name(),
                    false,
                    null,
                    at.start(),
                    at.end())));
          }
        }
        for (var d : defined.getOrDefault(host, List.of())) {
          // A database of PostgreSQL stands for its schemas, as scoped says.
          boolean in = scope instanceof Schema
              ? d.container().equals(scope)
              : d.container().database().equals(scope.database());
          if (!in) {
            continue;
          }
          var byName =
              d.kind() == Found.Kind.VIEW ? Optional.<Search.Place>empty() : matching.in(d.name());
          if (byName.isPresent()) {
            found.add(new Found(
                d.kind(),
                d.container(),
                d.table(),
                d.name(),
                false,
                d.text(),
                byName.get().start(),
                byName.get().end()));
          } else {
            matching
                .in(d.text())
                .ifPresent(at -> found.add(new Found(
                    d.kind(),
                    d.container(),
                    d.table(),
                    d.name(),
                    true,
                    d.text(),
                    at.start(),
                    at.end())));
          }
        }
        return List.copyOf(found);
      });
    }

    /**
     * The tables and views of the outline's container, or the one named, keyed {@code types
     * <host>/<path>} or {@code types <host>/<path>.<table>}, with their types as the provider's
     * dialect names them and what {@link #enumeration} and {@link #comment} give.
     */
    @Override
    public List<TableType> types(Container container, Optional<String> table)
        throws QueryException {
      var key = "types " + place(container) + table.map(t -> "." + t).orElse("");
      return reading(key, container.database(), Purpose.CATALOG, () -> {
        var outline = container(container);
        if (outline == null) {
          throw new IllegalStateException(key);
        }
        var enums = enumerations.getOrDefault(host, Map.of());
        var dialect = made.provider().dialect().types();
        var tables = new ArrayList<TableType>();
        for (var line : outline.children()) {
          var name = name(line);
          if (table.isPresent() && !table.get().equals(name)) {
            continue;
          }
          var kind = line.text().startsWith("@") ? Table.Kind.VIEW : Table.Kind.TABLE;
          var t = new Table(container, name, kind);
          var path = host + "/" + FakeServers.path(container) + "." + name;
          var fields = new ArrayList<TableType.Field>();
          for (var column : tableColumns(t, line)) {
            var type = dialect instanceof PostgreSqlTypes pg
                ? pg.type(column.type(), enums)
                : dialect.type(column.type());
            fields.add(new TableType.Field(
                column, type, comments.getOrDefault(path + "." + column.name(), "")));
          }
          tables.add(new TableType(t, comments.getOrDefault(path, ""), fields));
        }
        if (table.isPresent() && tables.isEmpty()) {
          throw new java.util.NoSuchElementException(table.get());
        }
        return List.copyOf(tables);
      });
    }

    @Override
    public List<TableCandidate> nullabilityCandidates(Container container, Optional<String> table)
        throws QueryException {
      var key = "nullability list " + place(container) + table.map(t -> "." + t).orElse("");
      return searching(key, container.database(), () -> {
        var outline = container(container);
        if (outline == null) {
          throw new IllegalStateException(key);
        }
        var result = new ArrayList<TableCandidate>();
        for (var line : outline.children()) {
          if (line.text().startsWith("@") || line.text().startsWith("%")) {
            continue;
          }
          var name = name(line);
          if (table.isPresent() && !table.get().equals(name)) {
            continue;
          }
          var tbl = new Table(container, name, Table.Kind.TABLE);
          var path = host + "/" + FakeServers.path(container) + "." + name;
          var rows = estimates.getOrDefault(path, OptionalLong.of(counts.getOrDefault(path, 3L)));
          var cols = new ArrayList<ColumnInfo>();
          for (var col : tableColumns(tbl, line)) {
            if (!col.nullable()) {
              continue;
            }
            var colPath = path + "." + col.name();
            cols.add(new ColumnInfo(
                col.name(),
                col.type(),
                Optional.ofNullable(nullabilityDefaults.get(colPath)),
                nullabilityBlockedFk.contains(colPath),
                nullabilityIndexed.contains(colPath),
                Optional.ofNullable(nullabilityStats.get(colPath))));
          }
          result.add(new TableCandidate(tbl, rows, OptionalLong.of(8192), cols));
        }
        return List.copyOf(result);
      });
    }

    @Override
    public TableOutcome checkNullability(TableCandidate candidate, CheckOptions options)
        throws QueryException {
      var path = path(candidate.table());
      return searching(
          "nullability check " + path, candidate.table().container().database(), () -> {
            var given = values.get(path);
            long total = given != null ? given.size() : counts.getOrDefault(path, 3L);
            var outline =
                find(container(candidate.table().container()), candidate.table().name());
            var outlineCols =
                outline == null ? List.<Column>of() : tableColumns(candidate.table(), outline);
            var out = new ArrayList<TableOutcome.ColumnResult>();
            for (var col : candidate.columns()) {
              var verdict = total == 0
                  ? new Verdict.EmptyTable()
                  : fakeVerdict(col, total, countNulls(given, outlineCols, col.name()));
              out.add(new TableOutcome.ColumnResult(
                  candidate.table(), col, settled(col, options).orElse(verdict)));
            }
            return new TableOutcome(candidate.table(), out, Optional.empty());
          });
    }

    // What core settles from the catalog alone, before any row is read.
    private static Optional<Verdict> settled(ColumnInfo col, CheckOptions options) {
      if (col.blockedByForeignKey()) {
        return Optional.of(new Verdict.BlockedByForeignKey());
      }
      if (!options.ignoreStatistics()
          && !col.hasUsableIndex()
          && col.statsNulls().isPresent()) {
        return Optional.of(new Verdict.HasNulls(
            Verdict.HasNulls.Evidence.STATISTICS,
            OptionalLong.empty(),
            col.statsNulls().get().analyzedAt()));
      }
      return Optional.empty();
    }

    // As core's index lookup or scan of a table with rows finds the column.
    private static Verdict fakeVerdict(ColumnInfo col, long total, long nulls) {
      if (col.hasUsableIndex()) {
        return nulls > 0
            ? new Verdict.HasNulls(
                Verdict.HasNulls.Evidence.INDEX, OptionalLong.empty(), Optional.empty())
            : new Verdict.CouldBeNotNull(Verdict.CouldBeNotNull.Source.INDEX, OptionalLong.empty());
      }
      return nulls > 0
          ? new Verdict.HasNulls(
              Verdict.HasNulls.Evidence.SCAN, OptionalLong.of(nulls), Optional.empty())
          : new Verdict.CouldBeNotNull(Verdict.CouldBeNotNull.Source.SCAN, OptionalLong.of(total));
    }

    private long countNulls(List<List<Object>> given, List<Column> outlineCols, String colName) {
      if (given == null) {
        return 0;
      }
      int idx = -1;
      for (int i = 0; i < outlineCols.size(); i++) {
        if (outlineCols.get(i).name().equals(colName)) {
          idx = i;
          break;
        }
      }
      if (idx < 0) {
        return 0;
      }
      long nulls = 0;
      for (var row : given) {
        if (idx < row.size() && row.get(idx) == null) {
          nulls++;
        }
      }
      return nulls;
    }

    @Override
    public List<Candidate> candidates(Container scope) throws QueryException {
      return searching("candidates " + place(scope), scope.database(), () -> {
        var candidates = new ArrayList<Candidate>();
        scoped(scope).forEach((table, columns) -> {
          var path = path(table);
          var rows = estimates.getOrDefault(path, OptionalLong.of(counts.getOrDefault(path, 3L)));
          candidates.add(new Candidate(
              table,
              table.kind() == Table.Kind.VIEW ? OptionalLong.empty() : rows,
              table.kind() == Table.Kind.VIEW ? OptionalLong.empty() : OptionalLong.of(8192),
              columns));
        });
        return List.copyOf(candidates);
      });
    }

    /**
     * Over the table's rows as {@link #read} makes them up: text for a text, numbers for a number,
     * and the others as their text where asked.
     */
    @Override
    public Hits search(Candidate table, Search search, boolean others) throws QueryException {
      var path = path(table.table());
      return searching("search " + path, table.table().container().database(), () -> {
        var sought = search.number();
        var pattern = search.pattern();
        var columns = table.columns();
        var searched = new ArrayList<Integer>();
        for (int c = 0; c < columns.size(); c++) {
          var kind = kind(columns.get(c).type());
          boolean numeric = kind == Kind.INTEGER || kind == Kind.DECIMAL;
          if (kind == Kind.TEXT || numeric && sought.isPresent() || others) {
            searched.add(c);
          }
        }
        if (searched.isEmpty()) {
          return Hits.none(table.table());
        }
        var given = values.get(path);
        long count = given != null ? given.size() : counts.getOrDefault(path, 3L);
        var hits = new int[columns.size()];
        int matched = 0;
        boolean more = false;
        for (long i = 0; i < count; i++) {
          boolean any = false;
          var hit = new boolean[columns.size()];
          for (int c : searched) {
            var column = columns.get(c);
            var field = new Field(column.name(), column.type(), kind(column.type()));
            var value = given != null ? given.get((int) i).get(c) : value(field, i);
            boolean numeric = field.kind() == Kind.INTEGER || field.kind() == Kind.DECIMAL;
            boolean is = value != null
                && (numeric && sought.isPresent()
                    ? new BigDecimal(value.toString()).compareTo(sought.get()) == 0
                    : pattern.matcher(value.toString()).find());
            hit[c] = is;
            any |= is;
          }
          if (any) {
            if (++matched > Search.LIMIT) {
              matched = Search.LIMIT;
              more = true;
              break;
            }
            for (int c = 0; c < hit.length; c++) {
              hits[c] += hit[c] ? 1 : 0;
            }
          }
        }
        var list = new ArrayList<Hits.Hit>();
        for (int c : searched) {
          if (hits[c] > 0) {
            var name = columns.get(c).name();
            // A field's hits come with the filter that counted them, as text alone here, as
            // where the sample held text alone, whatever the text is.
            var filter = made.provider().keepsDocuments()
                ? Optional.of("{ " + name + ": { $regex: '" + search.text() + "' } }")
                : Optional.<String>empty();
            list.add(new Hits.Hit(name, hits[c], filter));
          }
        }
        return new Hits(
            table.table(), searched.stream().map(c -> columns.get(c).name()).toList(), list, more);
      });
    }

    // An export of the outline: its tables and views, with the rows and estimates the test gave,
    // and the objects it added; what it writes names them, once the call's gate opens.
    @Override
    public Exporter exporter() {
      return new Exporter() {
        @Override
        public List<Listed> list(Container c) throws QueryException {
          var path = c instanceof Schema s ? s.database().name() + "." + s.name() : c.name();
          var key = "export list " + host + "/" + path;
          return Journal.sql(
              made.provider(), Purpose.EXPORT, key, l -> Outcome.rows(l.size()), () -> {
                step(key);
                var containers = new ArrayList<Container>();
                if (c instanceof Database d && made.provider() == Provider.POSTGRESQL) {
                  for (var line : find(root(), d.name()).children()) {
                    if (!line.text().startsWith("~")) {
                      containers.add(new Schema(d, name(line), false));
                    }
                  }
                } else {
                  containers.add(c);
                }
                var listed = new ArrayList<Listed>();
                for (var container : containers) {
                  for (var line : container(container).children()) {
                    var view = view(line);
                    var item =
                        Item.of(container, view ? Item.Kind.VIEW : Item.Kind.TABLE, name(line));
                    var at = path(new Table(container, name(line), Table.Kind.TABLE));
                    listed.add(
                        view
                            ? Listed.of(item)
                            : new Listed(
                                item,
                                estimates.getOrDefault(at, OptionalLong.of(3)),
                                OptionalLong.of(100 * counts.getOrDefault(at, 3L)),
                                true,
                                true));
                  }
                  for (var more : objects.getOrDefault(host, List.of())) {
                    if (more.item().container().equals(container)) {
                      listed.add(more);
                    }
                  }
                }
                return listed;
              });
        }

        @Override
        public Dump.Written write(Dump.Choice choice, Path file, Dump.Progress progress)
            throws QueryException, IOException {
          var key = "export " + host + "/" + choice.database().name();
          var rows = Journal.sql(made.provider(), Purpose.EXPORT, key, n -> Outcome.DONE, () -> {
            long n = 0;
            for (var item : choice.items()) {
              progress.at(item, 0);
              if (choice.content().includesData() && item.kind() == Item.Kind.TABLE) {
                var at = path(new Table(item.container(), item.name(), Table.Kind.TABLE));
                var count = counts.getOrDefault(at, 3L);
                progress.at(item, count);
                n += count;
              }
            }
            step(key);
            return n;
          });
          if (!progress.replacing()) {
            throw queryFailure(QueryException.Failure.CANCELLED);
          }
          var text = new StringBuilder("-- A made-up export\n");
          for (var item : choice.items()) {
            text.append("-- ")
                .append(item.kind())
                .append(' ')
                .append(item.shown())
                .append('\n');
          }
          Files.writeString(file, text);
          exported.add(choice);
          return new Dump.Written(file, Files.size(file), choice.items().size(), rows);
        }

        private void step(String key) throws QueryException {
          try {
            note(key);
            call(key, queryFailure(QueryException.Failure.CANCELLED));
          } catch (QueryException e) {
            throw e;
          } catch (Exception _) {
            throw queryFailure(QueryException.Failure.OTHER);
          }
          done.add(key);
        }
      };
    }

    @Override
    public TableDefinition definition(Table t) throws QueryException {
      return table(
          "definition " + path(t),
          t,
          false,
          line -> new TableDefinition(
              made.provider(),
              t,
              tableColumns(t, line).stream()
                  .map(c -> new TableDefinition.Field(c, false))
                  .toList(),
              "",
              List.of(),
              List.of()));
    }

    @Override
    public void alter(TableChange change) throws QueryException {
      for (var sql : change.statements()) {
        table("ddl " + host + " " + sql, change.table(), true, _ -> true);
      }
    }

    // A view's definition as the test gave it or made up of its outline; a change runs its
    // statements, one key each, and changes the outline as it says.
    @Override
    public Views views() {
      var provider = made.provider();
      return new Views() {
        @Override
        public ViewDefinition read(Table view) throws QueryException {
          var key = "view " + path(view);
          return Journal.sql(provider, Purpose.DEFINITION, key, v -> Outcome.rows(1), () -> {
            step(key);
            var line = find(container(view.container()), view.name());
            if (line == null || !view(line)) {
              throw queryFailure(QueryException.Failure.NOT_FOUND);
            }
            var given = views.get(path(view));
            if (given != null) {
              return given;
            }
            var kind = kindOf(line);
            var shown = new Table(view.container(), view.name(), kind);
            var create =
                (kind == Table.Kind.MATERIALIZED ? "CREATE MATERIALIZED VIEW " : "CREATE VIEW ")
                    + Rows.qualified(provider, shown) + " AS\nSELECT 1";
            return new ViewDefinition(
                shown, definitionOf(shown, List.of(create)), References.NONE, false);
          });
        }

        @Override
        public Changed change(ViewChange change) throws QueryException {
          if (readOnly) {
            throw QueryException.of(
                QueryException.Failure.OTHER,
                "The connection is read-only, which changes no view: nothing was sent.");
          }
          var staled = change.transaction() ? staling.remove(path(change.view())) : null;
          if (staled != null) {
            return new Stale(staled);
          }
          if (change.kind() == ViewChange.Kind.REPLACE
              && keepingColumns.contains(change.statements().getFirst())) {
            var key = "ddl " + host + " " + change.statements().getFirst();
            Journal.sql(
                provider,
                Purpose.DEFINITION,
                change.statements().getFirst(),
                d -> Outcome.DONE,
                () -> {
                  step(key);
                  return null;
                });
            return new KeepsColumns("cannot drop columns from view");
          }
          var given = views.get(path(change.view()));
          if (change.kind() == ViewChange.Kind.DROP
              && provider.dialect().views().dropsDependents()
              && !change.statements().getFirst().endsWith(" CASCADE")
              && given != null
              && !given.references().usedBy().isEmpty()) {
            var sql = change.statements().getFirst();
            Journal.sql(provider, Purpose.DEFINITION, sql, d -> Outcome.DONE, () -> {
              step("ddl " + host + " " + sql);
              return null;
            });
            return new DependedOn(given.references().usedBy().stream()
                .map(r -> "view " + r.container().name() + "." + r.name() + " depends on view "
                    + change.view().container().name() + "." + change.view().name())
                .collect(java.util.stream.Collectors.joining("; ")));
          }
          for (var sql : change.statements()) {
            var key = "ddl " + host + " " + sql;
            Journal.sql(provider, Purpose.DEFINITION, sql, d -> Outcome.DONE, () -> {
              step(key);
              return null;
            });
          }
          var view = change.view();
          var children = container(view.container()).children();
          switch (change.kind()) {
            case CREATE -> children.add(new Outline("@" + view.name(), new ArrayList<>()));
            case DROP -> children.removeIf(line -> name(line).equals(view.name()));
            case REPLACE, RECREATE -> {
              // Its line stays; a definition the test gave reads as saved.
              var was = views.get(path(view));
              if (was != null) {
                var saved = change.statements().stream()
                    .filter(x -> !x.startsWith("DROP ") && !x.startsWith("REFRESH "))
                    .toList();
                views.put(
                    path(view),
                    new ViewDefinition(
                        was.view(),
                        definitionOf(was.view(), saved),
                        was.references(),
                        was.concurrently()));
              }
            }
            case REFRESH -> {
              // Its line stays.
            }
          }
          viewChanges.add(change);
          return new Done();
        }

        private void step(String key) throws QueryException {
          try {
            note(key);
            call(key, queryFailure(QueryException.Failure.CANCELLED));
          } catch (QueryException e) {
            throw e;
          } catch (Exception _) {
            throw queryFailure(QueryException.Failure.OTHER);
          }
          done.add(key);
        }
      };
    }

    @Override
    public Monitor monitor() {
      return new Monitor() {
        @Override
        public List<ServerSession> sessions() throws QueryException {
          var key = "sessions " + host;
          return Journal.sql(
              made.provider(), Purpose.MONITOR, key, list -> Outcome.rows(list.size()), () -> {
                try {
                  note(key);
                  call(key, queryFailure(QueryException.Failure.CANCELLED));
                } catch (QueryException e) {
                  throw e;
                } catch (Exception e) {
                  throw queryFailure(QueryException.Failure.OTHER);
                }
                done.add(key);
                var all = new ArrayList<ServerSession>();
                all.add(new ServerSession(
                    String.valueOf(number),
                    "",
                    "",
                    "",
                    true,
                    true,
                    "hoori",
                    "HooriDB (10.0.0.1:5000)",
                    "shop",
                    "active",
                    "SELECT pid, usename, application_name, state, query FROM pg_stat_activity",
                    Duration.ZERO,
                    ""));
                // Masked as core's monitors mask them, which keeps each statement's digest.
                var provider = servers.get(host).provider();
                for (var session : FakeServers.this.sessions.getOrDefault(host, List.of())) {
                  all.add(session.withStatement(Credentials.mask(session.statement(), provider)));
                }
                return all;
              });
        }

        @Override
        public List<ServerVariable> variables() throws QueryException {
          read("variables " + host);
          return FakeServers.this.variables.getOrDefault(host, List.of());
        }

        @Override
        public List<Counter> status() throws QueryException {
          read("status " + host);
          return FakeServers.this.counters.getOrDefault(host, List.of());
        }

        @Override
        public Optional<List<Block>> locks() throws QueryException {
          read("locks " + host);
          return FakeServers.this.locks.getOrDefault(host, Optional.of(List.of()));
        }

        private void read(String key) throws QueryException {
          Journal.sql(made.provider(), Purpose.MONITOR, key, _ -> Outcome.DONE, () -> {
            try {
              note(key);
              call(key, queryFailure(QueryException.Failure.CANCELLED));
            } catch (QueryException e) {
              throw e;
            } catch (Exception e) {
              throw queryFailure(QueryException.Failure.OTHER);
            }
            done.add(key);
            return null;
          });
        }

        @Override
        public boolean cancel(ServerSession session) throws QueryException {
          return stop("cancel " + host + " " + session.operation(), session, true);
        }

        @Override
        public boolean end(ServerSession session) throws QueryException {
          return stop("end " + host + " " + session.id(), session, false);
        }

        private boolean stop(String key, ServerSession session, boolean idle)
            throws QueryException {
          return Journal.sql(made.provider(), Purpose.MONITOR, key, found -> Outcome.DONE, () -> {
            try {
              note(key);
              call(key, queryFailure(QueryException.Failure.CANCELLED));
            } catch (QueryException e) {
              throw e;
            } catch (Exception e) {
              throw queryFailure(QueryException.Failure.OTHER);
            }
            done.add(key);
            var now = new ArrayList<ServerSession>();
            boolean found = false;
            for (var other : FakeServers.this.sessions.getOrDefault(host, List.of())) {
              // As a server that checks the session's start, and for a cancel its statement.
              if (!other.id().equals(session.id())
                  || !other.started().equals(session.started())
                  || idle && !other.operation().equals(session.operation())) {
                now.add(other);
                continue;
              }
              found = true;
              if (idle) {
                now.add(FakeServers.session(other.id(), other.user(), "", other.started()));
              }
            }
            FakeServers.this.sessions.put(host, List.copyOf(now));
            return found;
          });
        }
      };
    }

    @Override
    public void use(String name) throws QueryException {
      Journal.call(Purpose.SESSION, Journal.catalog(name), () -> {
        switched(name);
        return null;
      });
    }

    private void switched(String name) throws QueryException {
      var key = "use " + host + " " + name;
      try {
        note(key);
        call(key, queryFailure(QueryException.Failure.CANCELLED));
      } catch (QueryException e) {
        throw e;
      } catch (Exception _) {
        throw queryFailure(QueryException.Failure.OTHER);
      }
      done.add(key);
    }

    @Override
    public Abandoned giveUp() {
      var left = giving;
      giving = null;
      return left == null ? Abandoned.NOTHING : left.close();
    }

    @Override
    public Abandoned close() {
      var at = host + (database == null ? "" : "/" + database);
      closed.add(at);
      var left = giveUp();
      var failure = closingFails.getOrDefault(number, closing.getOrDefault(at, closing.get(host)));
      return failure == null ? left : new Abandoned(Optional.of(failure), left.messages());
    }

    @Override
    public void abort() {
      closed.add("aborted " + host + (database == null ? "" : "/" + database));
    }
  }

  private interface Reader<T> {
    List<T> read() throws CatalogException;
  }

  private interface RowsCall<T> {
    /** Of the table as the server has it; null where its columns are not those asked with. */
    T call(Outline table) throws QueryException;
  }

  /** The kind of values a type of the outline holds, as core would read it. */
  static Kind kind(String type) {
    var t = type.toLowerCase(Locale.ROOT);
    if (t.startsWith("timestamp with time zone")) {
      return Kind.DATE_TIME_ZONED;
    }
    if (t.startsWith("timestamp") || t.startsWith("datetime")) {
      return Kind.DATE_TIME;
    }
    if (t.matches("(big|small|tiny)?int(eger)?\\b.*|oid")) {
      return Kind.INTEGER;
    }
    if (t.startsWith("numeric") || t.startsWith("decimal") || t.startsWith("double")) {
      return Kind.DECIMAL;
    }
    if (t.startsWith("bool")) {
      return Kind.BOOLEAN;
    }
    if (t.equals("date")) {
      return Kind.DATE;
    }
    if (t.startsWith("time")) {
      return Kind.TIME;
    }
    if (t.equals("bytea") || t.endsWith("blob") || t.contains("binary")) {
      return Kind.BINARY;
    }
    if (t.startsWith("json")) {
      return Kind.JSON;
    }
    if (t.startsWith("text")
        || t.startsWith("char")
        || t.startsWith("varchar")
        || t.equals("name")) {
      return Kind.TEXT;
    }
    return Kind.OTHER;
  }

  /** A file's text as the fake keeps it in a column of the kind, as a server would read it. */
  static Object imported(Kind kind, String text) {
    if (text == null) {
      return null;
    }
    return switch (kind) {
      case INTEGER -> Long.valueOf(text.strip());
      case DECIMAL -> new BigDecimal(text.strip());
      case BOOLEAN -> Boolean.parseBoolean(text.strip());
      case DATE -> LocalDate.parse(text.strip());
      default -> text;
    };
  }

  /** A value made up from the row's position. */
  static Object value(Field field, long i) {
    return switch (field.kind()) {
      case INTEGER -> i + 1;
      case DECIMAL -> BigDecimal.valueOf(i * 125 + 99, 2);
      case TEXT -> field.name() + " " + (i + 1);
      case BOOLEAN -> i % 2 == 0;
      case DATE -> LocalDate.of(2026, 1, 1).plusDays(i % 365);
      case TIME -> LocalTime.of(9, 0).plusMinutes(i % 600);
      case DATE_TIME -> LocalDateTime.of(2026, 1, 1, 9, 0).plusMinutes(i);
      case DATE_TIME_ZONED ->
        LocalDateTime.of(2026, 1, 1, 9, 0).plusMinutes(i).atOffset(ZoneOffset.UTC);
      case BINARY -> new Binary(new byte[] {(byte) i, (byte) (i >> 8), 0x0d, 0x0a}, 4);
      case JSON, OTHER -> "{\"n\": " + (i + 1) + "}";
    };
  }

  private static String name(Outline node) {
    var line = node.text();
    return line.startsWith("~") || line.startsWith("@") || line.startsWith("%")
        ? line.substring(1)
        : line;
  }

  /** What a line of a table is: a view after {@code @}, a materialized one after {@code %}. */
  private static Table.Kind kindOf(Outline node) {
    var line = node.text();
    return line.startsWith("@")
        ? Table.Kind.VIEW
        : line.startsWith("%") ? Table.Kind.MATERIALIZED : Table.Kind.TABLE;
  }

  private static boolean view(Outline node) {
    return kindOf(node).isView();
  }

  private static Outline find(Outline parent, String name) {
    for (var child : parent.children()) {
      if (name(child).equals(name)) {
        return child;
      }
    }
    return null;
  }

  /** The outline as a tree under a root without a line. */
  static Outline parse(String outline) {
    var root = new Outline("", new ArrayList<>());
    var path = new ArrayList<Outline>();
    var depths = new ArrayList<Integer>();
    for (var line : outline.lines().toList()) {
      if (line.isBlank()) {
        continue;
      }
      int depth = line.length() - line.stripLeading().length();
      while (!depths.isEmpty() && depths.getLast() >= depth) {
        depths.removeLast();
        path.removeLast();
      }
      var node = new Outline(line.strip(), new ArrayList<>());
      (path.isEmpty() ? root : path.getLast()).children().add(node);
      path.add(node);
      depths.add(depth);
    }
    return root;
  }
}
