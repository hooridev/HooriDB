package dev.hoori.db.core.transfer;

import dev.hoori.db.core.catalog.CatalogException;
import dev.hoori.db.core.catalog.Column;
import dev.hoori.db.core.catalog.ForeignKey;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.data.Inserts;
import dev.hoori.db.core.definition.Definition;
import dev.hoori.db.core.definition.Item;
import dev.hoori.db.core.definition.Placement;
import dev.hoori.db.core.query.QueryException;
import dev.hoori.db.core.sql.Secrets;
import dev.hoori.db.core.transfer.Report.Entry;
import dev.hoori.db.core.transfer.Report.Stage;
import dev.hoori.db.core.transfer.Report.State;
import java.io.Serial;
import java.math.BigDecimal;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.IntStream;

/**
 * Runs a {@link Transfer}: reads the rows of each table on the source, in one statement whose rows
 * come in batches, and writes them into the target's table of the same columns, by name, never
 * holding more than a batch: at most as many rows as the transfer says, and no more than about
 * {@link #BUDGET} bytes of them, or half of what one statement may carry to the target where that
 * is less.
 *
 * <p>First it reads what it needs of every table, before it writes anything: the source's columns
 * and how many rows it has, and the target's table, its columns, whether it has rows where it must
 * not, and its foreign keys, by which the tables are ordered, those referred to first; of a table
 * that the target lacks, or that is to be dropped and created anew, the source's definition,
 * written for the target's table, its foreign keys referring to the tables the run copies them
 * into. A column of the source that the target's table lacks fails the table, and so do two that
 * would go into the same of its columns; a column that the target generates gets no value, and one
 * of the target that the source lacks gets its default. A table that would be read as it is
 * written, the same table of the same server or one that the run reads, fails, and so does one to
 * be emptied whose rows another table's foreign key would delete or change with it, where that
 * table is not emptied too. Where tables fail at this and the run stops at an error, it writes
 * nothing at all.
 *
 * <p>Then the tables to be created are, each in a transaction of its own, those that refer to
 * others first, so that a table dropped first takes its keys to the others with it; a table that
 * fails to be created fails, and a server whose DDL commits by itself, as MariaDB and MySQL, keeps
 * the drop. A table created takes its rows without its indexes and foreign keys, which are added
 * once all tables were copied, also where the run stopped at a failure, each table's in a
 * transaction of its own, the indexes of all tables before the first foreign key, so that rows
 * refer to rows of any table of the run and tables to each other in a circle; where that fails,
 * the table fails, with its rows kept.
 *
 * <p>Then the tables are copied, a table after the tables it refers to, each in a transaction of
 * its own, committed as the transfer says. Where a row fails and the transfer skips rows, each
 * batch is written within a savepoint, and where it fails, row by row, so that only the rows the
 * target refuses are left out, which the report lists, at most {@link Inserts#LISTED} of them, with
 * what the server said, masked as the statement log masks it; {@link #REPEATED} rows refused one
 * after another for the same reason that may not be theirs, as a timeout of a lock, fail the table
 * instead. A table to be emptied is emptied
 * first in that transaction, after the tables to be emptied that refer to it, which are emptied
 * with it, so that a table that fails before its first commit keeps its rows. A table that fails
 * is rolled back to its last commit, and the run stops or goes on with the next; where that
 * rollback fails, the run stops, as the session may still hold what it wrote. A table that was
 * there before and refers to others of the run in a circle, or to itself, is written with the
 * session's checks of keys off where the server can, and its keys are then checked by the run
 * itself, as the server does not: before its commit, which waits for its last row, those to
 * tables written before it or not of its circle, which fail it; once all tables are written, those
 * to tables of its circle written after it, whose rows that refer to no row the report's problem
 * names. Tables to be emptied of which one is such a table are emptied with the checks off too,
 * which fails them where rows of a table not emptied refer to the rows deleted, as the server
 * would. What the run is told after each step, and what it ends with, is a {@link Report}.
 *
 * <p>The call blocks. An interrupt of the calling thread cancels the call that runs, rolls back
 * what was not committed, and ends the run as {@link Stage#CANCELLED}, with the thread still
 * interrupted. Where that rollback fails, or closing the target's session as the run ends, the
 * report's {@link Report#problem} says so.
 */
public final class Copier {

  /** About how many bytes a batch holds at most, of which fewer rows are read where they are large. */
  static final long BUDGET = 8L * 1024 * 1024;

  // The most characters of a key's value that a row skipped shows.
  private static final int SHOWN = 100;

  // Why a table that refers to others in a circle may fail as its rows are written.
  static final String CIRCLE = "Its table and others of the copy refer to each other in a circle,"
      + " which no order of the tables serves, so that a row that refers to one written later"
      + " fails. Remove the foreign keys that close the circle from the target's tables first,"
      + " or copy into a target that does not have them.";

  // Why a table whose rows refer to rows of its own may fail as its rows are written.
  static final String SELF = "Its rows refer to rows of their own table, and are written in the"
      + " order of its key, so that a row that refers to a later one fails.";

  private static final String ROLLBACK_FAILED = " Rolling it back failed: ";

  /**
   * How many rows refused one after another, for the same reason that may not be theirs, as a
   * timeout of a lock or a full disk, fail their table, as the reason is then the target's.
   */
  static final int REPEATED = 10;

  private final Transfer transfer;
  private final Source source;
  private final Target target;
  private final Consumer<Report> told;
  private final Map<Transfer.Copy, Plan> plans = new HashMap<>();
  // Of the tables to create, their definitions, written for the target.
  private final Map<Transfer.Copy, Definition> definitions = new HashMap<>();
  private final Set<Table> exist = new HashSet<>(); // the target's tables there before the run
  private final Set<Table> created = new HashSet<>(); // those the run created
  private final List<Report.Skipped> skipped = new ArrayList<>(); // listed, of the rows skipped
  // The tables there before the run that refer to others of it in a circle, and those that refer
  // to themselves, whose rows go in with the session's checks of keys off where it can.
  private final Set<Table> circled = new HashSet<>();
  private final Set<Table> selfReferring = new HashSet<>();
  private Exception unchecking; // where the checks of keys could not be turned on again
  // The keys of the tables written with the checks off that refer to a table of their circle
  // written after them, which are checked once all tables are written.
  private final List<ForeignKey> unresolved = new ArrayList<>();
  private final Set<Table> finished = new HashSet<>(); // created, with all indexes and keys added
  private final Set<ForeignKey> keys = new LinkedHashSet<>(); // of the target's tables
  private final Set<Table> emptied = new HashSet<>(); // the target's tables emptied and committed
  private final List<Table> deleting = new ArrayList<>(); // and emptied, not committed yet
  private List<Entry> tables;
  private Stage stage = Stage.PREPARING;
  private String ending; // what failed as the run ended, as a rollback after a cancel
  private boolean same; // whether the source and the target are on the same server and database
  private long batchBytes = BUDGET; // at most of a batch

  // What is read of a table, and the names of the columns of the target its values go into.
  private record Plan(Selection selection, List<String> columns) {}

  // The run was cancelled.
  private static final class Cancel extends Exception {
    @Serial
    private static final long serialVersionUID = 1L;
  }

  private Copier(Transfer transfer, Source source, Target target, Consumer<Report> told) {
    this.transfer = transfer;
    this.source = source;
    this.target = target;
    this.told = told;
    this.tables = new ArrayList<>(transfer.copies().stream().map(Entry::waiting).toList());
  }

  /**
   * Runs the transfer from the source into the target, telling how far it is after each step, on
   * the calling thread; what it ended with. A target that may not write, or one of another
   * provider, is refused before anything is read.
   */
  public static Report run(Transfer transfer, Source source, Target target, Consumer<Report> told) {
    return new Copier(transfer, source, target, told).run();
  }

  private Report run() {
    if (target.readOnly()) {
      return refused("The target connection is read-only: nothing can be copied into it.");
    }
    if (source.provider() != target.provider()) {
      return refused("Tables are copied only between connections of the same provider: "
          + source.provider().displayName() + " and " + target.provider().displayName()
          + " differ.");
    }
    tell();
    try {
      copy();
    } catch (Cancel | InterruptedException _) {
      // Where the cancel came as an InterruptedException, which cleared it, the thread stays
      // interrupted all the same.
      Thread.currentThread().interrupt();
      stage = Stage.CANCELLED;
      unfinished();
      uncheckedLeft();
      checksLeftOff();
      tables.replaceAll(Copier::cancelled);
    } catch (Exception e) {
      // The session itself failed, as where it cannot be put in the state a copy needs, or a
      // table's rollback failed.
      stage = Stage.STOPPED;
      unfinished();
      uncheckedLeft();
      checksLeftOff();
      tables.replaceAll(
          table -> table.state() == State.WAITING ? table.with(State.FAILED, why(e)) : table);
    } finally {
      var unended = attempt(target::end);
      if (unended != null) {
        ended("Closing the session of the target failed: " + why(unended));
      }
    }
    return tell();
  }

  // The table as the run's cancel leaves it: what had not ended is cancelled, and what was being
  // finished keeps its rows.
  private static Entry cancelled(Entry table) {
    return switch (table.state()) {
      case WAITING, CREATING, EMPTYING, COPYING -> table.with(State.CANCELLED);
      case FINISHING -> table.with(State.COPIED);
      default -> table;
    };
  }

  // Readies the sessions, reads what the tables need, and copies them, or stops at a failure.
  private void copy() throws Cancel, QueryException, CatalogException, InterruptedException {
    ready();
    prepare();
    if (stopsAt(State.FAILED)) {
      stop();
      return;
    }
    target.begin();
    var made = createAll();
    circles();
    if (!made) {
      // The tables created before have no rows, but their indexes and keys all the same.
      finishAll();
      stop();
      return;
    }
    stage = Stage.COPYING;
    var all = copyAll();
    resolve();
    if (!finishAll() || !all) {
      stop();
      return;
    }
    stage = Stage.DONE;
  }

  // What went wrong as the run ended, after what went wrong before.
  private void ended(String what) {
    ending = ending == null ? what : ending + " " + what;
  }

  // Puts both sessions in the state a copy needs, and learns whether they are on the same server
  // and database, and how much a statement may carry to the target.
  private void ready() throws Cancel, QueryException, CatalogException, InterruptedException {
    try {
      source.prepare();
      target.prepare();
      same = source.identity().equals(target.identity());
      var limit = target.statementLimit();
      if (limit.isPresent()) {
        // Half, as a text and bytes may take twice what they are counted as on their way.
        batchBytes = Math.clamp(limit.getAsLong() / 2, 1, BUDGET);
      }
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
      throw new Cancel();
    } catch (QueryException | CatalogException | RuntimeException e) {
      if (cancelled(e)) {
        throw new Cancel();
      }
      throw e;
    }
  }

  // Copies the tables that wait, in their order; false where one failed and the run stops at it.
  private boolean copyAll() throws Cancel, QueryException, CatalogException, InterruptedException {
    for (var i = 0; i < tables.size(); i++) {
      if (tables.get(i).state() == State.WAITING) {
        var copied = copy(i);
        if (unchecking != null) {
          // The session would write the next tables unchecked: the run stops, as where it failed,
          // which says so.
          rethrow(unchecking);
        }
        if (!copied && transfer.onError() == Transfer.OnError.STOP) {
          return false;
        }
      }
    }
    return true;
  }

  // Reads what each table needs, and orders them; a table that does not fit fails.
  private void prepare() throws Cancel {
    for (var i = 0; i < tables.size(); i++) {
      var copy = tables.get(i).copy();
      try {
        var problem = plan(copy);
        if (problem != null) {
          tables.set(i, tables.get(i).with(State.FAILED, problem));
        } else {
          if (exist.contains(copy.to())) {
            keys.addAll(target.foreignKeys(copy.to()));
          }
          tables.set(i, tables.get(i).total(source.count(copy.from())));
        }
      } catch (InterruptedException _) {
        Thread.currentThread().interrupt();
        throw new Cancel();
      } catch (QueryException | CatalogException | RuntimeException e) {
        if (cancelled(e)) {
          throw new Cancel();
        }
        tables.set(i, tables.get(i).with(State.FAILED, why(e)));
      }
      tell();
    }
    refuseChanging();
    var order = Order.of(tables.stream().map(t -> t.copy().to()).toList(), keys);
    var by = new HashMap<Table, Entry>();
    tables.forEach(table -> by.put(table.copy().to(), table));
    tables = new ArrayList<>(order.stream().map(by::get).toList());
    tell();
  }

  // The plan of the copy, or of the table to create its definition, or why it cannot be copied.
  private String plan(Transfer.Copy copy)
      throws QueryException, CatalogException, InterruptedException {
    var read = readWhereWritten(copy);
    if (read != null) {
      return read;
    }
    var shape = shape(copy.to());
    if (shape != null) {
      exist.add(copy.to());
    }
    if (shape == null || transfer.tables() == Transfer.Tables.DROP_AND_CREATE) {
      return define(copy, shape == null);
    }
    var problem = fit(copy, shape);
    if (problem != null) {
      return problem;
    }
    if (copy.existing() == Transfer.Existing.STOP && target.hasRows(copy.to())) {
      return ofTarget(copy) + " has rows, which the run was to stop at.";
    }
    return null;
  }

  // Why the copy would write a table that the run reads, on the same server and database; null
  // where it does not.
  private String readWhereWritten(Transfer.Copy copy) {
    if (!same) {
      return null;
    }
    if (path(copy.from()).equals(path(copy.to()))) {
      return "The source and the target are the same table, which would be read as it is written.";
    }
    for (var other : transfer.copies()) {
      if (path(other.from()).equals(path(copy.to()))) {
        return ofTarget(copy) + " is " + other.from().name()
            + " of the source, which the run reads, and would change before it is read.";
      }
    }
    return null;
  }

  // Reads the definition of the table to create; why it could not be read, or null.
  private String define(Transfer.Copy copy, boolean missing)
      throws QueryException, CatalogException, InterruptedException {
    try {
      definitions.put(copy, source.definition(copy.from(), placement(copy)));
      return null;
    } catch (QueryException e) {
      if (cancelled(e)) {
        throw e;
      }
      return (missing ? "The target has no table " + copy.to().name() + ", and its" : "Its")
          + " definition could not be read to create it: " + why(e);
    }
  }

  // Where the copy's table goes, with the names in the target of the tables copied with it from
  // its schema or database into the same, which its foreign keys refer to there.
  private Placement placement(Transfer.Copy copy)
      throws QueryException, CatalogException, InterruptedException {
    var names = new HashMap<String, String>();
    for (var other : transfer.copies()) {
      if (other.from().container().equals(copy.from().container())
          && other.to().container().equals(copy.to().container())) {
        names.put(other.from().name(), other.to().name());
      }
    }
    return new Placement(
        Item.of(copy.to().container(), Item.Kind.TABLE, copy.to().name()),
        names,
        target.taken(copy.to()));
  }

  // The plan of the copy into the target's table of the shape, or why it does not fit.
  private String fit(Transfer.Copy copy, Target.Shape shape)
      throws QueryException, CatalogException, InterruptedException {
    var from = source.columns(copy.from());
    var chosen = new ArrayList<Column>();
    var names = new ArrayList<String>();
    var lacking = new ArrayList<String>();
    for (var column : from) {
      var into = match(shape.columns(), column.name());
      if (into == null) {
        lacking.add(column.name());
      } else if (!shape.generated().contains(into.name())) {
        chosen.add(column);
        names.add(into.name());
      }
    }
    var problem = columnsProblem(copy, chosen, names, lacking);
    if (problem != null) {
      return problem;
    }
    plans.put(copy, new Plan(Selection.of(copy.from(), chosen, from), names));
    return null;
  }

  // What is done where the copy's table has rows: a table the run creates has none.
  private Transfer.Existing existing(Transfer.Copy copy) {
    return definitions.containsKey(copy) ? Transfer.Existing.APPEND : copy.existing();
  }

  // The target's table, or null where it has none.
  private Target.Shape shape(Table table)
      throws QueryException, CatalogException, InterruptedException {
    try {
      return target.shape(table);
    } catch (CatalogException e) {
      if (e.failure() != CatalogException.Failure.NOT_FOUND) {
        throw e;
      }
      return null;
    }
  }

  // Why the source's columns, chosen into the target's of the names, do not fit; null where they
  // do.
  private static String columnsProblem(
      Transfer.Copy copy, List<Column> chosen, List<String> names, List<String> lacking) {
    if (!lacking.isEmpty()) {
      return ofTarget(copy) + " has no column " + String.join(", ", lacking) + ".";
    }
    for (var name : names) {
      var shared = IntStream.range(0, names.size())
          .filter(i -> names.get(i).equals(name))
          .mapToObj(i -> chosen.get(i).name())
          .toList();
      if (shared.size() > 1) {
        return ofTarget(copy) + " has one column " + name + " for the source's columns "
            + String.join(", ", shared) + ".";
      }
    }
    return chosen.isEmpty() ? ofTarget(copy) + " has no column that takes a value." : null;
  }

  private static String ofTarget(Transfer.Copy copy) {
    return "The target's " + copy.to().name();
  }

  // Where the table is, as names that a server may take in any case.
  private static List<String> path(Table table) {
    return List.of(table.container().database().name(), table.container().name(), table.name())
        .stream()
        .map(name -> name.toLowerCase(Locale.ROOT))
        .toList();
  }

  // The column of the name, or else the one column whose name differs from it only in case.
  private static Column match(List<Column> columns, String name) {
    for (var column : columns) {
      if (column.name().equals(name)) {
        return column;
      }
    }
    var alike = columns.stream()
        .filter(
            column -> column.name().toLowerCase(Locale.ROOT).equals(name.toLowerCase(Locale.ROOT)))
        .toList();
    return alike.size() == 1 ? alike.getFirst() : null;
  }

  // Creates the tables to create, those that refer to others first; false where one failed and
  // the run stops at it.
  private boolean createAll()
      throws Cancel, QueryException, CatalogException, InterruptedException {
    if (definitions.isEmpty()) {
      return true;
    }
    stage = Stage.CREATING;
    for (var i = tables.size() - 1; i >= 0; i--) {
      if (tables.get(i).state() == State.WAITING
          && definitions.containsKey(tables.get(i).copy())
          && !create(i)
          && transfer.onError() == Transfer.OnError.STOP) {
        return false;
      }
    }
    // The keys of a table dropped and created anew went with it, and come after the rows.
    keys.removeIf(key -> created.contains(key.table()) || created.contains(key.referenced()));
    return true;
  }

  // Finds the tables of the run that refer to others of it in a circle, or to themselves, by the
  // target's keys, which a table it created has none of yet.
  private void circles() {
    var among = new HashSet<Table>();
    tables.forEach(table -> among.add(table.copy().to()));
    var refers = new HashMap<Table, Set<Table>>();
    for (var key : keys) {
      if (among.contains(key.table()) && among.contains(key.referenced())) {
        if (key.table().equals(key.referenced())) {
          selfReferring.add(key.table());
        } else {
          refers.computeIfAbsent(key.table(), _ -> new HashSet<>()).add(key.referenced());
        }
      }
    }
    for (var table : among) {
      if (reached(table, refers).contains(table)) {
        circled.add(table);
      }
    }
  }

  // The tables that the table refers to, also through others.
  private static Set<Table> reached(Table table, Map<Table, Set<Table>> refers) {
    var reached = new HashSet<Table>();
    var frontier = new ArrayDeque<>(refers.getOrDefault(table, Set.of()));
    while (!frontier.isEmpty()) {
      var next = frontier.removeFirst();
      if (reached.add(next)) {
        frontier.addAll(refers.getOrDefault(next, Set.of()));
      }
    }
    return reached;
  }

  // Drops the table where it is to be created anew, creates it and plans its copy; whether it
  // was. Where it fails and its rollback fails too, it throws the rollback's failure.
  private boolean create(int index)
      throws Cancel, QueryException, CatalogException, InterruptedException {
    var table = tables.get(index);
    var copy = table.copy();
    var definition = definitions.get(copy);
    enter(index, table, State.CREATING);
    try {
      var statements = new ArrayList<String>();
      if (exist.contains(copy.to())) {
        statements.add(definition.drop());
      }
      statements.addAll(definition.create());
      target.execute(copy.to(), statements);
      target.commit();
      created.add(copy.to());
      table = table.asCreated();
      var problem = fit(copy, target.shape(copy.to()));
      tables.set(
          index, problem == null ? table.with(State.WAITING) : table.with(State.FAILED, problem));
      tell();
      return problem == null;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return notCreated(index, table, e);
    } catch (QueryException | CatalogException | RuntimeException e) {
      return notCreated(index, table, e);
    }
  }

  // The table's entry enters the state, told.
  private void enter(int index, Entry table, State state) {
    tables.set(index, table.with(state));
    tell();
  }

  // The table could not be created, or planned once it was: what was not committed is rolled
  // back, and it fails; false, or it throws where the run was cancelled or the rollback failed.
  private boolean notCreated(int index, Entry table, Exception e)
      throws Cancel, QueryException, CatalogException, InterruptedException {
    var unended = attempt(target::rollback);
    if (cancelled(e)) {
      tables.set(index, table.with(State.CANCELLED));
      throw new Cancel();
    }
    var problem = (table.created()
            ? "Its rows cannot be copied into the table created: "
            : "Its table could not be created: ")
        + why(e);
    if (unended != null) {
      tables.set(index, table.with(State.FAILED, problem + ROLLBACK_FAILED + why(unended)));
      rethrow(unended);
    }
    tables.set(index, table.with(State.FAILED, problem));
    tell();
    return false;
  }

  // Adds the indexes and foreign keys of the tables created, and what follows their rows, each
  // table's in a transaction of its own; false where one failed and the run stops at an error.
  private boolean finishAll()
      throws Cancel, QueryException, CatalogException, InterruptedException {
    if (created.isEmpty()) {
      return true;
    }
    stage = Stage.FINISHING;
    var all = true;
    // The indexes of all tables first, so that a foreign key finds the unique index it refers to,
    // also one of a table that comes later.
    for (var withKeys : List.of(false, true)) {
      for (var i = 0; i < tables.size(); i++) {
        if (created.contains(tables.get(i).copy().to())) {
          all &= finish(i, withKeys);
        }
      }
    }
    return all || transfer.onError() != Transfer.OnError.STOP;
  }

  // Adds the table's indexes, or its foreign keys and what follows its rows; whether they were.
  private boolean finish(int index, boolean keys)
      throws Cancel, QueryException, CatalogException, InterruptedException {
    var table = tables.get(index);
    var statements = finishing(definitions.get(table.copy()), keys);
    if (statements.isEmpty()) {
      done(table, keys);
      return true;
    }
    if (table.state() == State.COPIED) {
      enter(index, table, State.FINISHING);
    }
    try {
      target.execute(table.copy().to(), statements);
      target.commit();
      tables.set(index, table);
      done(table, keys);
      tell();
      return true;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return notFinished(index, table, e);
    } catch (QueryException | CatalogException | RuntimeException e) {
      return notFinished(index, table, e);
    }
  }

  // The statements that add the definition's indexes, or its foreign keys and what follows its
  // rows.
  private static List<String> finishing(Definition definition, boolean keys) {
    if (!keys) {
      return definition.indexes();
    }
    var statements = new ArrayList<>(definition.keys());
    statements.addAll(definition.afterRows());
    return statements;
  }

  // The table's keys were added, and with them all it is to have, unless it failed before.
  private void done(Entry table, boolean keys) {
    if (keys && table.state() != State.FAILED) {
      finished.add(table.copy().to());
    }
  }

  // The table's indexes or keys could not all be added: what was not committed is rolled back,
  // and it fails, its rows kept; false, or it throws as notCreated does.
  private boolean notFinished(int index, Entry table, Exception e)
      throws Cancel, QueryException, CatalogException, InterruptedException {
    var unended = attempt(target::rollback);
    if (cancelled(e)) {
      throw new Cancel();
    }
    var problem = "Its indexes and foreign keys could not all be added: " + why(e);
    if (table.problem() != null) {
      problem = table.problem() + " " + problem;
    }
    if (unended != null) {
      tables.set(index, table.with(State.FAILED, problem + ROLLBACK_FAILED + why(unended)));
      rethrow(unended);
    }
    tables.set(index, table.with(State.FAILED, problem));
    tell();
    return false;
  }

  // Fails each table to be emptied whose rows a foreign key of a table that is not emptied would
  // delete or change as they go, until none is left.
  private void refuseChanging() {
    var refusing = true;
    while (refusing) {
      refusing = refusedOne();
    }
  }

  // Fails the first table to be emptied whose rows a foreign key of a table not emptied would
  // delete or change; whether there was one.
  private boolean refusedOne() {
    var emptying = new HashSet<Table>();
    for (var table : tables) {
      if (table.state() == State.WAITING && existing(table.copy()) == Transfer.Existing.EMPTY) {
        emptying.add(table.copy().to());
      }
    }
    for (var i = 0; i < tables.size(); i++) {
      var to = tables.get(i).copy().to();
      var key = emptying.contains(to) ? changing(to, emptying) : null;
      if (key != null) {
        tables.set(
            i,
            tables
                .get(i)
                .with(
                    State.FAILED,
                    "Emptying it would also "
                        + (key.onDelete() == ForeignKey.Rule.CASCADE ? "delete" : "change")
                        + " rows of " + key.table().name() + ", by its foreign key "
                        + key.name() + ": empty " + key.table().name()
                        + " in the copy too, or delete its rows first."));
        return true;
      }
    }
    return false;
  }

  // The foreign key of a table not emptied that would delete or change its rows as the table's
  // go, or null.
  private ForeignKey changing(Table table, Set<Table> emptying) {
    for (var key : keys) {
      if (key.referenced().equals(table)
          && !key.table().equals(table)
          && !emptying.contains(key.table())
          && changes(key.onDelete())) {
        return key;
      }
    }
    return null;
  }

  // Whether what a key does as its referenced row is deleted changes the referring row.
  private static boolean changes(ForeignKey.Rule rule) {
    return rule == ForeignKey.Rule.CASCADE
        || rule == ForeignKey.Rule.SET_NULL
        || rule == ForeignKey.Rule.SET_DEFAULT;
  }

  // How far a table's copy came: its entry as last told, and its rows written and committed.
  private static final class Copying {
    private Entry table;
    private long written;
    private long kept;
    private long read; // the rows read so far
    private long skipped; // the rows the target refused
    private boolean writing; // whether a write runs, whose failure may be a row's
    private boolean unchecked; // whether the session's checks of keys are off for it
    private String repeating; // the kind of the last row's refusal that may not be the row's
    private long repeats; // how many rows one after another were refused so
    private long refusedAt = -1; // the place of the last row refused among those read
    private Boolean transactional; // whether its rows are undone with a rollback, once asked

    Copying(Entry table) {
      this.table = table;
    }
  }

  // Copies the table's rows, batch by batch, emptying it first where it is to be; whether all
  // were copied. Where it fails and its rollback fails too, it throws the rollback's failure.
  private boolean copy(int index)
      throws Cancel, QueryException, CatalogException, InterruptedException {
    var copying = new Copying(tables.get(index));
    var plan = plans.get(copying.table.copy());
    var into = copying.table.copy().to();
    Source.Reading reading = null;
    try {
      var emptying = emptying(index);
      // Where turning them off fails after the server did, they are turned on again all the same.
      copying.unchecked = unchecks(into, emptying);
      if (copying.unchecked) {
        copying.unchecked = target.keyChecks(false);
      }
      emptyFirst(index, copying, emptying);
      enter(index, copying, State.COPYING);
      reading = source.read(plan.selection());
      copyRows(index, plan, reading, copying);
      if (copying.unchecked) {
        target.keyChecks(true);
        copying.unchecked = false;
        check(index, into);
      }
      if (copying.written > 0) {
        target.written(copying.table.copy().to(), plan.columns());
      }
      commit();
      tables.set(index, copying.table.rows(copying.written, copying.written).with(State.COPIED));
      tell();
      return true;
    } catch (InterruptedException e) {
      // The run's cancel, which its rollback runs past.
      Thread.currentThread().interrupt();
      return failed(index, plan, copying, e);
    } catch (QueryException | CatalogException | RuntimeException e) {
      return failed(index, plan, copying, e);
    } finally {
      if (reading != null) {
        quietly(reading::close);
      }
      if (copying.unchecked) {
        unchecking = attempt(() -> target.keyChecks(true));
      }
    }
  }

  // The table's copy enters the state, told.
  private void enter(int index, Copying copying, State state) {
    copying.table = copying.table.with(state);
    tables.set(index, copying.table);
    tell();
  }

  // Whether the table is written, or the tables are emptied before it, with the session's checks
  // of keys off where the server can: a table there before that refers to others of the run in a
  // circle or to itself, and tables to be emptied of which one does, whose rows the server would
  // not delete otherwise.
  private boolean unchecks(Table table, List<Table> emptying) {
    return !created.contains(table)
        && (circling(table) || emptying.stream().anyMatch(this::circling));
  }

  private boolean circling(Table table) {
    return circled.contains(table) || selfReferring.contains(table);
  }

  // Empties the tables that go before the table's copy, in its transaction. With the checks of
  // keys off, the rows of tables not emptied must not refer to the rows deleted, as the server
  // would have refused their deletion otherwise.
  private void emptyFirst(int index, Copying copying, List<Table> emptying)
      throws QueryException, CatalogException, InterruptedException {
    if (emptying.isEmpty()) {
      return;
    }
    enter(index, copying, State.EMPTYING);
    for (var other : emptying) {
      target.empty(other);
      deleting.add(other);
    }
    if (copying.unchecked) {
      for (var key : keys) {
        if (emptying.contains(key.referenced()) && !emptying.contains(key.table())) {
          referredTo(key);
        }
      }
    }
  }

  // Fails the table being emptied where rows of the key's table, which is not emptied, refer by
  // it to the rows deleted, which the server did not check as its checks of keys were off.
  private void referredTo(ForeignKey key)
      throws QueryException, CatalogException, InterruptedException {
    var unmatched = target.unmatched(key);
    if (unmatched > 0) {
      throw QueryException.of(
          QueryException.Failure.OTHER,
          String.format(
              Locale.ROOT,
              "%,d rows of %s refer by its foreign key %s to rows of %s, which the server would"
                  + " keep from being deleted: empty %s in the copy too, or delete those rows"
                  + " first.",
              unmatched,
              key.table().name(),
              key.name(),
              key.referenced().name(),
              key.table().name()));
    }
  }

  // Writes the rows as they are read, a batch at a time, committing as the transfer says.
  private void copyRows(int index, Plan plan, Source.Reading reading, Copying copying)
      throws QueryException, CatalogException, InterruptedException {
    var into = copying.table.copy().to();
    Batch batch;
    do {
      batch = reading.next(transfer.batch(), batchBytes);
      if (!batch.rows().isEmpty()) {
        copying.writing = true;
        if (transfer.onError() == Transfer.OnError.SKIP_ROW) {
          if (copying.transactional == null) {
            copying.transactional = target.transactional(into);
          }
          var written = target.writeEach(into, plan.columns(), batch.rows(), copying.transactional);
          copying.written += written.count();
          skip(copying, plan, batch.rows(), written.refused());
        } else {
          copying.written += target.write(into, plan.columns(), batch.rows());
        }
        copying.writing = false;
        copying.read += batch.rows().size();
        // Rows written with the checks off are committed once they are checked, at the end.
        if (transfer.commit() == Transfer.Commit.BATCH && !copying.unchecked) {
          commit();
          copying.kept = copying.written;
        }
        copying.table = copying.table.skipped(copying.skipped);
        tables.set(index, copying.table.rows(copying.written, copying.kept));
        tell();
      }
    } while (batch.more());
  }

  // Counts the rows of the batch that the target refused, and lists them while the list has
  // room, by their place among the rows read and their key.
  private void skip(
      Copying copying, Plan plan, List<List<Object>> rows, List<Target.Refused> refused)
      throws QueryException {
    for (var row : refused) {
      repeated(copying, copying.read + row.index(), row);
    }
    copying.skipped += refused.size();
    for (var row : refused) {
      if (skipped.size() >= Inserts.LISTED) {
        return;
      }
      skipped.add(new Report.Skipped(
          copying.table.copy(),
          copying.read + row.index() + 1,
          key(plan.selection(), rows.get(row.index())),
          Secrets.masked(row.message(), target.provider())));
    }
  }

  // Counts the rows refused one after another for the same reason that may not be theirs, the
  // row's place among those read; at REPEATED of them, that reason fails the table.
  private static void repeated(Copying copying, long at, Target.Refused row) throws QueryException {
    if (row.kind() != null && row.kind().equals(copying.repeating) && at == copying.refusedAt + 1) {
      copying.repeats++;
    } else {
      copying.repeating = row.kind();
      copying.repeats = 1;
    }
    copying.refusedAt = at;
    if (copying.repeating != null && copying.repeats >= REPEATED) {
      throw QueryException.of(
          QueryException.Failure.OTHER,
          String.format(
              Locale.ROOT,
              "The target refused %,d rows one after another for the same reason, which is not"
                  + " theirs: %s",
              copying.repeats,
              row.message()));
    }
  }

  // The values of the row's key, as name = value, joined by commas; empty without a key.
  private static String key(Selection selection, List<Object> row) {
    var parts = new ArrayList<String>();
    for (var column : selection.key()) {
      for (var i = 0; i < selection.columns().size(); i++) {
        if (selection.columns().get(i).name().equals(column.name())) {
          parts.add(column.name() + " = " + shown(row.get(i)));
        }
      }
    }
    return String.join(", ", parts);
  }

  // A value of a key as a person reads it, a long one cut short.
  private static String shown(Object value) {
    var text = switch (value) {
      case null -> "NULL";
      case byte[] bytes -> "0x" + HexFormat.of().formatHex(bytes);
      case BigDecimal number -> number.toPlainString();
      default -> value.toString();
    };
    return text.length() > SHOWN ? text.substring(0, SHOWN) + "…" : text;
  }

  // Rolls back the table's copy that failed and tells why; false, or it throws where the run was
  // cancelled or the rollback failed.
  private boolean failed(int index, Plan plan, Copying copying, Exception e)
      throws Cancel, QueryException, CatalogException, InterruptedException {
    var into = copying.table.copy().to();
    var unended = attempt(target::rollback);
    deleting.clear();
    if (unended == null && copying.kept > 0) {
      // The rows kept move its sequences on, as all of them would have.
      quietly(() -> {
        target.written(into, plan.columns());
        target.commit();
      });
    }
    var left = copying.table.skipped(copying.skipped).rows(copying.written, copying.kept);
    if (cancelled(e)) {
      if (unended == null) {
        tables.set(index, left.with(State.CANCELLED));
      } else {
        // What it wrote since its last commit may still be in the session: the cancel says so.
        var failed = "Rolling it back failed: " + why(unended);
        tables.set(index, left.with(State.CANCELLED, failed));
        ended("Rolling back " + copying.table.copy().from().name() + " after the cancel failed: "
            + why(unended) + " What it wrote since its last commit may not have been undone.");
      }
      throw new Cancel();
    }
    var problem = copying.table.state() == State.EMPTYING
        ? "Its rows could not be deleted: " + why(e)
        : why(e);
    if (copying.writing && !created.contains(into) && !copying.unchecked) {
      if (circled.contains(into)) {
        problem += " " + CIRCLE;
      } else if (refersToItself(into)) {
        problem += " " + SELF;
      }
    }
    if (unended != null) {
      // What it wrote since its last commit may still be in the session, which the next table's
      // commit would keep: the run stops, as where the session failed.
      tables.set(index, left.with(State.FAILED, problem + ROLLBACK_FAILED + why(unended)));
      rethrow(unended);
    }
    tables.set(index, left.with(State.FAILED, problem));
    tell();
    return false;
  }

  // Checks the foreign keys of the table written with the checks off, which the server did not
  // check, before its rows are committed: those to tables written before it, or not in its
  // circle, or to itself, fail it where a row refers to no row; those to a table of its circle
  // written after it wait until all are written.
  private void check(int index, Table table)
      throws QueryException, CatalogException, InterruptedException {
    for (var key : keys) {
      if (key.table().equals(table) && later(index, key.referenced())) {
        unresolved.add(key);
      } else if (key.table().equals(table)) {
        checked(key);
      }
    }
  }

  // Fails the table of the key, whose rows were written with the checks off, where one refers to
  // no row.
  private void checked(ForeignKey key)
      throws QueryException, CatalogException, InterruptedException {
    var unmatched = target.unmatched(key);
    if (unmatched > 0) {
      throw QueryException.of(
          QueryException.Failure.OTHER,
          String.format(
              Locale.ROOT,
              "%,d of its rows refer by the foreign key %s to rows that %s does not have,"
                  + " which the server did not check as its checks of foreign keys were off"
                  + " for them.",
              unmatched,
              key.name(),
              key.referenced().name()));
    }
  }

  // Whether the table is one of the run's that waits to be written after the index's.
  private boolean later(int index, Table table) {
    for (var i = index + 1; i < tables.size(); i++) {
      if (tables.get(i).copy().to().equals(table) && tables.get(i).state() == State.WAITING) {
        return true;
      }
    }
    return false;
  }

  // Checks the keys that waited for the tables of their circle written later, once all are
  // written; the rows that refer to no row stay, committed, and the run's problem says where.
  private void resolve() throws Cancel {
    var found = new ArrayList<String>();
    for (var key : unresolved) {
      try {
        var unmatched = target.unmatched(key);
        if (unmatched > 0) {
          found.add(String.format(
              Locale.ROOT,
              "%,d rows of %s refer by %s to rows that %s does not have",
              unmatched,
              key.table().name(),
              key.name(),
              key.referenced().name()));
        }
      } catch (InterruptedException _) {
        Thread.currentThread().interrupt();
        throw new Cancel();
      } catch (QueryException | CatalogException | RuntimeException e) {
        if (cancelled(e)) {
          throw new Cancel();
        }
        found.add(key.table().name() + "'s key " + key.name() + " could not be checked: " + why(e));
      }
    }
    unresolved.clear();
    if (!found.isEmpty()) {
      ended("Rows written with the checks of foreign keys off were committed, and "
          + String.join("; ", found) + ". Correct or delete them in the target.");
    }
  }

  // Where the run ends before the keys that waited for the tables of their circle were checked:
  // the problem says which tables' rows may refer to rows that are not there.
  private void uncheckedLeft() {
    if (unresolved.isEmpty()) {
      return;
    }
    var names = new LinkedHashSet<String>();
    unresolved.forEach(key -> names.add(key.table().name()));
    unresolved.clear();
    ended("The rows of " + String.join(", ", names) + " were committed with the checks of foreign"
        + " keys off, and were not checked as the run ended before the tables they refer to were"
        + " written: they may refer to rows that are not there.");
  }

  // Where the checks of foreign keys could not be turned on again as a table ended: the problem
  // says so, as the session may still have them off.
  private void checksLeftOff() {
    if (unchecking != null) {
      ended("Turning the checks of foreign keys on again failed: " + why(unchecking));
      unchecking = null;
    }
  }

  // Where the run ends before the indexes and foreign keys of the tables created were all added:
  // the problem says which tables have their rows without them.
  private void unfinished() {
    var names = new ArrayList<String>();
    for (var table : tables) {
      var to = table.copy().to();
      if (created.contains(to)
          && !finished.contains(to)
          && (table.state() == State.COPIED || table.state() == State.FINISHING)) {
        names.add(to.name());
      }
    }
    if (!names.isEmpty()) {
      ended("The indexes and foreign keys of " + String.join(", ", names) + " were not all added,"
          + " as the run ended before: their rows were kept.");
    }
  }

  // What its transaction commits: what was written, and the tables emptied in it.
  private void commit() throws QueryException, CatalogException, InterruptedException {
    target.commit();
    emptied.addAll(deleting);
    deleting.clear();
  }

  // The tables emptied before the table is copied, in its transaction, those that refer to others
  // first: the table, where it is to be emptied and was not yet, and the tables to be emptied
  // that refer to it, through each other, which would keep its rows otherwise.
  private List<Table> emptying(int index) {
    if (!toEmpty(index)) {
      return List.of();
    }
    var found = new LinkedHashSet<Integer>(List.of(index));
    var frontier = new ArrayDeque<Table>(List.of(tables.get(index).copy().to()));
    while (!frontier.isEmpty()) {
      var referred = frontier.removeFirst();
      for (var key : keys) {
        if (key.referenced().equals(referred) && !key.table().equals(referred)) {
          addEmptying(index, key.table(), found, frontier);
        }
      }
    }
    return found.stream()
        .sorted(Comparator.reverseOrder())
        .map(j -> tables.get(j).copy().to())
        .toList();
  }

  // Adds the tables of the copies that wait to be emptied, other than the index's, that are the
  // table referring.
  private void addEmptying(int index, Table referring, Set<Integer> found, Deque<Table> frontier) {
    for (var j = 0; j < tables.size(); j++) {
      if (j != index
          && tables.get(j).copy().to().equals(referring)
          && tables.get(j).state() == State.WAITING
          && toEmpty(j)
          && found.add(j)) {
        frontier.add(referring);
      }
    }
  }

  // Whether the table is to be emptied and was not yet.
  private boolean toEmpty(int index) {
    var copy = tables.get(index).copy();
    return existing(copy) == Transfer.Existing.EMPTY && !emptied.contains(copy.to());
  }

  private boolean refersToItself(Table table) {
    return keys.stream()
        .anyMatch(key -> key.table().equals(table) && key.referenced().equals(table));
  }

  // Whether the run stops, as tables are in the state and it stops at an error.
  private boolean stopsAt(State state) {
    return transfer.onError() == Transfer.OnError.STOP
        && tables.stream().anyMatch(table -> table.state() == state);
  }

  // The run stops at a failure: the tables not copied yet are skipped.
  private void stop() {
    stage = Stage.STOPPED;
    tables.replaceAll(table -> table.state() == State.WAITING
        ? table.with(State.SKIPPED, "Not copied, as the run stopped at a failure.")
        : table);
  }

  private Report refused(String problem) {
    var report = new Report(Stage.REFUSED, problem, tables);
    told.accept(report);
    return report;
  }

  private Report tell() {
    var report = new Report(stage, ending, tables, skipped);
    told.accept(report);
    return report;
  }

  // What must run as a table or the run ends, also where it was cancelled: its failure is left
  // out, as the run's own says more.
  private interface Step {
    void run() throws QueryException, CatalogException, InterruptedException;
  }

  private static void quietly(Step step) {
    // The session failed already, or is gone: the server rolls back what it holds.
    attempt(step);
  }

  // Runs the step, also where the run was cancelled; its failure, or null. A cancel that comes
  // as it runs leaves the thread interrupted.
  private static Exception attempt(Step step) {
    var interrupted = Thread.interrupted();
    try {
      step.run();
      return null;
    } catch (Exception e) {
      interrupted |= e instanceof InterruptedException;
      return e;
    } finally {
      if (interrupted) {
        Thread.currentThread().interrupt();
      }
    }
  }

  // Throws the failure that attempt gave, which is a step's.
  private static void rethrow(Exception e)
      throws QueryException, CatalogException, InterruptedException {
    switch (e) {
      case QueryException q -> throw q;
      case CatalogException c -> throw c;
      case InterruptedException i -> throw i;
      case RuntimeException r -> throw r;
      default -> throw new IllegalStateException(e);
    }
  }

  // Whether the failure is the run's cancel.
  private static boolean cancelled(Exception e) {
    return Thread.currentThread().isInterrupted()
        || switch (e) {
          case InterruptedException _ -> true;
          case QueryException q -> q.failure() == QueryException.Failure.CANCELLED;
          case CatalogException c -> c.failure() == CatalogException.Failure.CANCELLED;
          default -> false;
        };
  }

  /** The failure in words: the server's own where it gave some. */
  static String why(Exception e) {
    var detail = switch (e) {
      case QueryException q -> q.detail();
      case CatalogException c -> c.detail();
      default -> e.getMessage();
    };
    if (detail != null && !detail.isBlank()) {
      return detail;
    }
    return switch (e) {
      case QueryException q -> words(q.failure().name());
      case CatalogException c -> words(c.failure().name());
      default -> e.getClass().getSimpleName();
    };
  }

  private static String words(String constant) {
    var words = constant.toLowerCase(Locale.ROOT).replace('_', ' ');
    return Character.toUpperCase(words.charAt(0)) + words.substring(1) + ".";
  }
}
