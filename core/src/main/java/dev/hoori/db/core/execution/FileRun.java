package dev.hoori.db.core.execution;

import dev.hoori.db.core.Texts;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.dialect.ClientDialect;
import dev.hoori.db.core.log.Journal;
import dev.hoori.db.core.log.Outcome;
import dev.hoori.db.core.log.Purpose;
import dev.hoori.db.core.query.Query;
import dev.hoori.db.core.query.QueryException;
import dev.hoori.db.core.sql.Secrets;
import dev.hoori.db.core.sql.StatementReader;
import dev.hoori.db.core.sql.TransactionControl;
import java.io.FilterReader;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.Reader;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * A file of SQL run on a session, its steps one after another as {@link StatementReader} reads
 * them: each statement runs to its end, its rows read and dropped; the rows after a {@code COPY …
 * FROM STDIN} are copied in as the file holds them; a command of the client that is not skipped
 * stops the run, as what follows may depend on it. Nothing of the file is held but the step that
 * runs.
 *
 * <p>In {@link Options#transaction one transaction} a statement of the file that begins or ends a
 * transaction, as {@link TransactionControl} finds one, fails unsent, as a {@code COMMIT} would
 * commit what ran before, which the run's rollback could then not undo. A statement at which the
 * server commits by itself, as {@link TransactionControl#commits} finds one, as MySQL's {@code LOCK
 * TABLES}, which its dumps write around each table's rows, runs, and the report says where the
 * last one was. One that runs SQL it does not show, which may end the transaction, as {@link
 * TransactionControl#mayEndUnseen} finds one, as a {@code CALL} of a MySQL procedure that commits,
 * fails unsent too, as the report could not say what the rollback undid.
 *
 * <p>On a failure the run stops, or goes on where {@link Options#goOn} says so; in {@link
 * Options#transaction one transaction} it always stops, and what ran is rolled back, also on a
 * cancel; at the end of the file it is committed. A server that commits DDL by itself, without
 * {@link dev.hoori.db.core.connection.Capability#TRANSACTIONAL_DDL}, commits what ran before as
 * well.
 *
 * <p>It runs once, on the calling thread, which it blocks. {@link #cancel}, from any thread, stops
 * it at once, within a statement or a copy too, and the run ends with its report as on a failure.
 */
public final class FileRun {

  /** How many failures a report lists, in the order they came; it counts all. */
  public static final int LISTED = 1_000;

  /** How much of a failed statement's text a report keeps. */
  public static final int SHOWN = 500;

  // The rows of a result read at a time, and dropped.
  private static final int ROWS = 1_000;

  // The chars of a copy's rows after which it tells how far it came.
  private static final int PROGRESS_INTERVAL = 1 << 20;

  /**
   * How a run goes.
   *
   * @param goOn whether a failure lets the run go on with the next statement; not in a transaction
   * @param transaction whether the whole file runs in one transaction, which a failure rolls back
   */
  public record Options(boolean goOn, boolean transaction) {}

  /**
   * How far a run is.
   *
   * @param bytes the offset in the file up to which it ran
   * @param size the file's size in bytes, or -1 where it is not known
   * @param statements the statements of the file it went to, sent or refused unsent, and the
   *     commands of the client it refused
   * @param failed those of them that failed or were refused
   */
  public record Progress(long bytes, long size, long statements, long failed) {}

  /**
   * A step that failed.
   *
   * @param line the line of the file where the server says the failure is, or where the step
   *     begins; 0 for the file itself
   * @param statement the start of its text, at most {@link #SHOWN} chars, with passwords masked
   * @param message why, in the server's words; withheld where the statement holds a password
   */
  public record Failed(long line, String statement, String message) {}

  /** How a run ended. */
  public enum Ending {
    /** At the end of the file, its failures gone over where the run goes on. */
    RAN,
    /** At a failure. */
    STOPPED,
    /** By {@link #cancel}. */
    CANCELLED
  }

  /** What became of the run's transaction. */
  public enum Kept {
    /** The run had none: each statement committed by itself. */
    NONE,
    COMMITTED,
    ROLLED_BACK,
    /**
     * Its commit or rollback failed: the server rolls back what is still open as the session
     * closes, and a commit whose connection was lost may have taken effect or not.
     */
    IN_DOUBT
  }

  /**
   * How a run went: its end, how far it came, the first {@link #LISTED} failures, and its
   * transaction.
   *
   * @param committedAt in one transaction, the line of the last statement that ran at which the
   *     server committed by itself, as {@link TransactionControl#commits} finds one, or an {@code
   *     UNLOCK TABLES} where the file locked tables, so that what ran up to it stays whatever
   *     became of the transaction; 0 where none ran
   *
   */
  public record Report(
      Ending ending,
      Progress progress,
      List<Failed> failures,
      Kept transaction,
      long committedAt,
      Duration took) {

    public Report {
      failures = List.copyOf(failures);
    }
  }

  /** What opens the file to run. */
  @FunctionalInterface
  public interface Source {
    StatementReader open() throws IOException;
  }

  /**
   * The session a file runs on. Each call blocks, and an interrupt of the calling thread cancels
   * it, as {@link Execution} is cancelled; the failure of each, or empty where it went well.
   */
  public interface Target {

    /** Runs the statement to its end, its rows read and dropped. */
    Optional<Failure> run(String sql);

    /** Copies the rows into what the statement, a {@code COPY … FROM STDIN}, names. */
    Optional<Failure> copy(String sql, Reader rows);

    /** Turns auto-commit off, for one transaction. */
    Optional<Failure> begin();

    /** Commits the transaction; within a bound, an interrupt or not. */
    Optional<Failure> commit();

    /** Rolls the transaction back; within a bound, an interrupt or not. */
    Optional<Failure> rollback();

    /** Turns auto-commit on again; within a bound, an interrupt or not. */
    Optional<Failure> end();
  }

  private final Source source;
  private final Provider provider;
  private final Options options;
  private final Consumer<Progress> progress;
  private final Object lock = new Object();
  private Thread running; // the thread that runs it, under the lock
  private StatementReader reader; // under the lock
  private volatile boolean cancelled;
  private boolean interrupted; // the cancel interrupted the run, under the lock
  private boolean settling; // the run ends, which a cancel no longer changes; under the lock
  private final List<Failed> failures = new ArrayList<>(); // the first LISTED failures
  private long statements; // as Progress counts them
  private long failed;
  private long committedAt; // as Report says it
  private boolean locked; // the file locked tables, as MySQL's LOCK TABLES does

  /**
   * A run of the file, with the provider's lexical rules, which tells {@code progress} how far it
   * is after each step, on the thread that runs it, and while it copies rows, on the thread that
   * the copy reads them on, which may be another.
   */
  public FileRun(Source source, Provider provider, Options options, Consumer<Progress> progress) {
    this.source = source;
    this.provider = provider;
    this.options = options;
    this.progress = progress;
  }

  /** A run of the file on disk, as {@link StatementReader#open} reads it. */
  public static FileRun of(
      Path file, Provider provider, Options options, Consumer<Progress> progress) {
    return new FileRun(() -> StatementReader.open(file, provider), provider, options, progress);
  }

  /** Stops the run, where it is now or as soon as it begins; any thread, any number of times. */
  public void cancel() {
    synchronized (lock) {
      if (cancelled) {
        return;
      }
      if (settling) {
        return; // too late: the commit or rollback goes on, within its bound
      }
      cancelled = true;
      if (reader != null) {
        reader.cancel(); // a copy stops at its next read of the file
      }
      if (running != null) {
        interrupted = true;
        running.interrupt();
      }
    }
  }

  /** Runs the file on the target, once, and says how that went. */
  public Report run(Target target) {
    var started = System.nanoTime();
    synchronized (lock) {
      running = Thread.currentThread();
    }
    var last = new Progress(0, -1, 0, 0);
    var ending = Ending.STOPPED;
    var kept = Kept.NONE;
    try (var file = source.open()) {
      synchronized (lock) {
        reader = file;
        if (cancelled) {
          file.cancel();
        }
      }
      last = new Progress(0, file.size(), 0, 0);
      progress.accept(last);
      if (options.transaction()) {
        var failure = target.begin();
        if (failure.isPresent()) {
          list(0, "", failure.get().message());
          return report(Ending.STOPPED, Kept.NONE, last, started);
        }
        kept = Kept.ROLLED_BACK;
      }
      ending = steps(target, file);
      last = progress(file);
      if (settle() && ending == Ending.RAN) {
        ending = Ending.CANCELLED; // after the last step, before the commit
      }
      calm();
      if (options.transaction()) {
        kept = end(target, ending == Ending.RAN);
        if (kept != Kept.COMMITTED && ending == Ending.RAN) {
          ending = Ending.STOPPED;
        }
      }
    } catch (IOException e) {
      // The file could not be opened, or closed, which no step needs.
      if (statements == 0) {
        list(0, "", "The file cannot be read: " + e.getMessage());
      }
    } finally {
      calm();
      synchronized (lock) {
        running = null;
        reader = null;
      }
    }
    return report(ending, kept, last, started);
  }

  // Runs the file's steps until its end, a failure that stops it, or a cancel.
  private Ending steps(Target target, StatementReader file) {
    while (!cancelled) {
      Optional<StatementReader.Step> next;
      try {
        next = file.next();
      } catch (IOException e) {
        if (cancelled) {
          return Ending.CANCELLED;
        }
        list(file.line(), "", "The file could not be read: " + e.getMessage());
        return Ending.STOPPED;
      }
      if (next.isEmpty()) {
        return Ending.RAN;
      }
      var step = next.get();
      var failure = take(target, step, file);
      var stops = failure.isPresent() && stops(step, failure.get());
      progress.accept(progress(file));
      if (stops) {
        return cancelled ? Ending.CANCELLED : Ending.STOPPED;
      }
    }
    return Ending.CANCELLED;
  }

  // Runs a step of the file and counts it; how it failed, if it did.
  private Optional<Failure> take(Target target, StatementReader.Step step, StatementReader file) {
    var failure = switch (step) {
      case StatementReader.Sql sql -> statement(target, sql);
      case StatementReader.Copy copy
      when copy.followed() ->
        Optional.of(Failure.of(
            Failure.Kind.INVALID,
            "More follows COPY … FROM STDIN on its line, where its rows begin on the next line:"
                + " it does not run."));
      case StatementReader.Copy copy -> copy(target, copy.sql(), file);
      case StatementReader.Command command -> command(command);
    };
    if (!(step instanceof StatementReader.Command) || failure.isPresent()) {
      statements++; // a command that was skipped is none
    }
    return failure;
  }

  // Counts and lists the step's failure, unless a cancel ended it; whether the run stops at it.
  private boolean stops(StatementReader.Step step, Failure failure) {
    if (cancelled) {
      return true;
    }
    failed++;
    listStep(step, failure);
    return step instanceof StatementReader.Command
        || options.transaction()
        || !options.goOn()
        || failure.kind() == Failure.Kind.CONNECTION_LOST;
  }

  // A statement of the file: run, or refused where it would end the run's own transaction. One
  // at which the server commits by itself is noted, failed or not, as the server commits before
  // it runs the statement: an UNLOCK TABLES only where the file locked tables.
  private Optional<Failure> statement(Target target, StatementReader.Sql sql) {
    if (options.transaction() && TransactionControl.in(sql.sql(), provider)) {
      return Optional.of(Failure.of(
          Failure.Kind.INVALID,
          "The file begins or ends a transaction here, while it runs in one of its own, which this"
              + " would end: the run stops, and what ran is rolled back. Run the file without one"
              + " transaction to have it keep its own."));
    }
    if (options.transaction() && TransactionControl.mayEndUnseen(sql.sql(), provider)) {
      return Optional.of(Failure.of(
          Failure.Kind.INVALID,
          "This runs a procedure or a prepared statement, which may commit what ran before it"
              + " while the file runs in one transaction, which could then not roll it back: the"
              + " run stops, and what ran is rolled back. Run the file without one transaction to"
              + " run it."));
    }
    var locks = TransactionControl.tableLocks(sql.sql(), provider);
    boolean commits = TransactionControl.commits(sql.sql(), provider)
        || locks == ClientDialect.TableLocks.UNLOCKS && locked;
    var failure = target.run(sql.sql());
    if (options.transaction() && commits) {
      committedAt = sql.line();
    }
    if (locks != ClientDialect.TableLocks.KEEPS) {
      locked = locks == ClientDialect.TableLocks.LOCKS;
    }
    return failure;
  }

  private Optional<Failure> copy(Target target, String sql, StatementReader file) {
    return target.copy(sql, told(file));
  }

  // The rows of the copy the file is on, which tell how far they came as they are read.
  private Reader told(StatementReader file) {
    return new FilterReader(file.rows()) {
      private long since;

      @Override
      public int read(char[] into, int from, int length) throws IOException {
        int read = super.read(into, from, length);
        since += Math.max(read, 0);
        if (since >= PROGRESS_INTERVAL) {
          since = 0;
          progress.accept(progress(file));
        }
        return read;
      }
    };
  }

  // A command of the client: skipped, or refused.
  private Optional<Failure> command(StatementReader.Command command) {
    if (provider.dialect().client().skippedCommands().contains(command.name())) {
      return Optional.empty();
    }
    return Optional.of(Failure.of(
        Failure.Kind.INVALID,
        "\\" + command.name() + " is a command of " + provider.displayName() + "'s client, which"
            + " HooriDB does not run: the run stops here, as what follows may depend on it."));
  }

  // Ends the transaction: commits it where the run ran to its end, else rolls it back; auto-commit
  // goes on again in either case.
  private Kept end(Target target, boolean commit) {
    var kept = Kept.ROLLED_BACK;
    if (commit) {
      var failure = target.commit();
      if (failure.isEmpty()) {
        kept = Kept.COMMITTED;
      } else {
        // Its words without its detail, which may quote a row, as a deferred constraint's does.
        list(0, "COMMIT", said(failure.get()));
        kept =
            failure.get().kind() == Failure.Kind.CONNECTION_LOST ? Kept.IN_DOUBT : Kept.ROLLED_BACK;
      }
    }
    if (kept == Kept.ROLLED_BACK) {
      var failure = target.rollback();
      if (failure.isPresent()) {
        list(0, "ROLLBACK", message(failure.get()));
        kept = Kept.IN_DOUBT;
      }
    }
    if (kept != Kept.IN_DOUBT) {
      target.end(); // a session that fails here is closed after the run anyway
    }
    return kept;
  }

  // From now on a cancel changes nothing; whether one came before.
  private boolean settle() {
    synchronized (lock) {
      settling = true;
      return cancelled;
    }
  }

  // Clears the interrupt of a cancel, which must not reach what ends the transaction.
  private void calm() {
    synchronized (lock) {
      if (interrupted) {
        Thread.interrupted();
        interrupted = false;
      }
    }
  }

  private Progress progress(StatementReader file) {
    return new Progress(file.offset(), file.size(), statements, failed);
  }

  private Report report(Ending ending, Kept kept, Progress last, long started) {
    var at = new Progress(last.bytes(), last.size(), statements, failed);
    return new Report(
        ending, at, failures, kept, committedAt, Duration.ofNanos(System.nanoTime() - started));
  }

  // Lists the failure of a step. A command of the client shows by its name alone, as its line,
  // which no server read, may give another's password; a copy's without the server's words,
  // which may quote a row.
  private void listStep(StatementReader.Step step, Failure failure) {
    switch (step) {
      case StatementReader.Sql sql -> listStatement(sql.sql(), sql.line(), failure, false);
      case StatementReader.Copy copy -> listStatement(copy.sql(), copy.line(), failure, true);
      case StatementReader.Command command ->
        list(command.line(), "\\" + command.name(), message(failure));
    }
  }

  // Lists the failure of a statement that begins on the line, at the line the server names where
  // it does, its passwords masked; the server's words withheld where they may quote rows that the
  // statement copied in from the file, which may hold credentials.
  private void listStatement(String sql, long line, Failure failure, boolean rows) {
    long at = line
        + failure
            .place(sql, provider)
            .map(place ->
                sql.substring(0, place.start()).chars().filter(c -> c == '\n').count())
            .orElse(0L);
    var masked = Secrets.masked(sql, provider);
    String message;
    if (!masked.equals(sql)) {
      message = Outcome.WITHHELD;
    } else if (rows && !failure.state().isEmpty()) {
      message = Outcome.ROW_WITHHELD; // the server's, not the file's own failure
    } else {
      message = message(failure);
    }
    list(at, Texts.start(masked, SHOWN), message);
  }

  // Lists a failure, where the report has room for it.
  private void list(long line, String statement, String message) {
    if (failures.size() < LISTED) {
      failures.add(new Failed(line, statement, message));
    }
  }

  // The server's words, with its detail where it gives one.
  private static String message(Failure failure) {
    var said = said(failure);
    return failure.detail().isBlank() ? said : said + "\n" + failure.detail();
  }

  // The server's words without its detail; what HooriDB says where it gives none.
  private static String said(Failure failure) {
    return failure.message().isBlank()
        ? switch (failure.kind()) {
          case CANCELLED -> "Cancelled";
          case CONNECTION_LOST -> "The connection was lost";
          default -> "Failed";
        }
        : failure.message();
  }

  /**
   * The session of a connection of the provider: statements through {@link Execution}, logged as
   * {@link Purpose#FILE}, refused where they may turn a read-only session's {@code readOnly} off;
   * copies through the dialect's {@link dev.hoori.db.core.dialect.ClientDialect#copyIn}.
   */
  public static Target target(Connection connection, Provider provider, boolean readOnly) {
    return new Session(connection, provider, readOnly);
  }

  private record Session(Connection connection, Provider provider, boolean readOnly)
      implements Target {

    @Override
    public Optional<Failure> run(String sql) {
      try (var execution = new Execution(connection, provider, sql, readOnly, Purpose.FILE)) {
        while (true) {
          var portion = execution.next(ROWS);
          var failure = portion.results().stream()
              .filter(Failure.class::isInstance)
              .map(Failure.class::cast)
              .findFirst();
          if (failure.isPresent() || !portion.more()) {
            return failure;
          }
        }
      }
    }

    @Override
    public Optional<Failure> copy(String sql, Reader rows) {
      var client = provider.dialect().client();
      var thrown = new AtomicReference<IOException>();
      try {
        // The reader stops a copy that is cancelled, as the run cancels it, so that the driver
        // ends the copy on the server; past Query's grace the connection is given up.
        Journal.rows(
            provider,
            Purpose.FILE,
            sql,
            copied -> outcome(copied, thrown.get()),
            () -> Query.run(connection, provider, () -> {
              try {
                return client.copyIn(connection, sql, rows);
              } catch (IOException e) {
                thrown.set(e);
                return -1L;
              }
            }));
      } catch (QueryException e) {
        return Optional.of(failure(e));
      }
      var problem = thrown.get();
      if (problem == null) {
        return Optional.empty();
      }
      return Optional.of(
          problem instanceof InterruptedIOException
              ? Failure.cancelled()
              : Failure.of(
                  Failure.Kind.OTHER, "The file could not be read: " + problem.getMessage()));
    }

    // What the log says of a copy: the rows it took, or why the file stopped it.
    private static Outcome outcome(long copied, IOException thrown) {
      if (thrown == null) {
        return new Outcome.Changed(copied);
      }
      return thrown instanceof InterruptedIOException
          ? new Outcome.Cancelled()
          : new Outcome.Failed(thrown.getMessage());
    }

    @Override
    public Optional<Failure> begin() {
      return step(Journal.autoCommit(false), () -> connection.setAutoCommit(false));
    }

    @Override
    // Its failure's words withheld in the log, as a deferred constraint's may quote a row.
    public Optional<Failure> commit() {
      try {
        Journal.callWithheld(
            Purpose.TRANSACTION,
            Journal.COMMIT,
            () -> Query.within(connection, provider, Execution.ENDING, () -> {
              connection.commit();
              return null;
            }));
        return Optional.empty();
      } catch (QueryException e) {
        return Optional.of(failure(e));
      }
    }

    @Override
    public Optional<Failure> rollback() {
      return step(Journal.ROLLBACK, connection::rollback);
    }

    @Override
    public Optional<Failure> end() {
      return step(Journal.autoCommit(true), () -> connection.setAutoCommit(true));
    }

    private Optional<Failure> step(String called, Action action) {
      try {
        Journal.call(
            Purpose.TRANSACTION,
            called,
            () -> Query.within(connection, provider, Execution.ENDING, () -> {
              action.run();
              return null;
            }));
        return Optional.empty();
      } catch (QueryException e) {
        return Optional.of(failure(e));
      }
    }

    private Failure failure(QueryException e) {
      if (e.failure() == QueryException.Failure.ABORTED) {
        return Failure.connectionLost();
      }
      return e.getCause() == null
          ? Failure.cancelled()
          : Failure.of(connection, provider, e.getCause());
    }
  }

  private interface Action {
    void run() throws SQLException;
  }
}
