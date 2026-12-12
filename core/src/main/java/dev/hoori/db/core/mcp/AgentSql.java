package dev.hoori.db.core.mcp;

import static dev.hoori.db.core.mcp.AgentExecute.UNVERIFIABLE_AUTOCOMMIT;

import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.execution.Abandoned;
import dev.hoori.db.core.execution.Execution;
import dev.hoori.db.core.execution.Failure;
import dev.hoori.db.core.execution.Message;
import dev.hoori.db.core.execution.Portion;
import dev.hoori.db.core.execution.Status;
import dev.hoori.db.core.execution.Transaction;
import dev.hoori.db.core.log.Journal;
import dev.hoori.db.core.log.Purpose;
import dev.hoori.db.core.mcp.AgentExecute.EndOutcome;
import dev.hoori.db.core.mcp.AgentExecute.Outcome;
import dev.hoori.db.core.query.Query;
import dev.hoori.db.core.query.QueryException;
import java.sql.Connection;
import java.time.Duration;
import java.util.List;

/** Manual SQL transactions on an agent's dedicated write session. */
public final class AgentSql {
  private AgentSql() {}

  /** The operations an agent needs on its session, serialized by the caller. */
  public interface Session {
    /** The transaction and auto-commit state reported by the server. */
    Status status() throws QueryException;

    /** Turn off auto-commit for manual work. End any transaction before turning it back on. */
    void manual(boolean manual) throws QueryException;

    Run run(String sql, Purpose purpose) throws QueryException;
  }

  /** The session remains occupied until the statement is closed. */
  public interface Run {
    /** The next portion of results, up to the requested row count. */
    Portion next(int count);

    /** Release the statement, giving up any unread rows. */
    Abandoned close();
  }

  /** A statement result and the warnings collected across all its portions. */
  public record Executed(Outcome outcome, List<Message> messages) {
    public Executed {
      messages = List.copyOf(messages);
    }

    private Executed(Outcome.Failed failure) {
      this(failure, List.of());
    }
  }

  /** Run a statement validated by {@link AgentExecute#validate}, timing it from the caller's start. */
  public static Executed execute(Session session, String sql, long started) throws QueryException {
    var refused = ensureManual(session, started);
    if (refused != null) {
      return new Executed(refused);
    }
    var collector = new AgentExecute.Collector();
    var run = session.run(sql, Purpose.AGENT);
    AgentExecute.ReadStep step;
    Abandoned ended;
    try {
      step = AgentExecute.readAll(run::next, collector);
    } finally {
      ended = run.close();
    }

    boolean lost = step.connectionLost() || ended.connectionLost();
    var tx = transaction(session, step.transaction(), lost);
    var took = elapsed(started);
    if (step.failure() != null) {
      return new Executed(new Outcome.Failed(step.failure(), tx, took, lost));
    }
    if (ended.connectionLost()) {
      // The rows were read, but the transaction they ran in is gone.
      return new Executed(new Outcome.Failed(ended.failure().orElseThrow(), tx, took, true));
    }
    return new Executed(collector.finish(tx, took, false), collector.messages());
  }

  private static Outcome.Failed ensureManual(Session session, long started) throws QueryException {
    var status = session.status();
    if (status.autoCommit() == null) {
      return refused(UNVERIFIABLE_AUTOCOMMIT, Transaction.UNKNOWN, started);
    }
    if (Boolean.FALSE.equals(status.autoCommit())) {
      return null;
    }
    if (status.transaction() != Transaction.NONE) {
      return refused(
          "Auto-commit is on while a transaction is open; refusing to execute.",
          status.transaction(),
          started);
    }
    session.manual(true);
    var after = session.status();
    return Boolean.FALSE.equals(after.autoCommit())
        ? null
        : refused(UNVERIFIABLE_AUTOCOMMIT, after.transaction(), started);
  }

  private static Outcome.Failed refused(String reason, Transaction transaction, long started) {
    return new Outcome.Failed(
        Failure.of(Failure.Kind.OTHER, reason), transaction, elapsed(started), false);
  }

  /** Send COMMIT only for a confirmed open transaction. A lost session after dispatch leaves the outcome uncertain. */
  public static EndOutcome commit(Session session, String sql, Runnable sent)
      throws QueryException {
    long started = System.nanoTime();
    var before = session.status().transaction();
    if (before != Transaction.OPEN) {
      return new EndOutcome.NotOpen(before, elapsed(started));
    }
    return end(session, sql, true, sent, started);
  }

  /** Send the user's explicit rollback even when the previous statement failed. */
  public static EndOutcome rollback(Session session, String sql) throws QueryException {
    return end(session, sql, false, () -> {}, System.nanoTime());
  }

  /** A commit queued before closing the session may already have ended its transaction. */
  public static EndOutcome rollbackBeforeClose(Session session, String sql) throws QueryException {
    long started = System.nanoTime();
    var before = session.status().transaction();
    if (before == Transaction.NONE) {
      return new EndOutcome.NotOpen(before, elapsed(started));
    }
    return end(session, sql, false, () -> {}, started);
  }

  private static EndOutcome end(
      Session session, String sql, boolean commit, Runnable sent, long started)
      throws QueryException {
    var run = session.run(sql, Purpose.TRANSACTION);
    Portion portion;
    Abandoned ended;
    try {
      sent.run();
      portion = run.next(1);
    } finally {
      ended = run.close();
    }
    var failure = portion.failure();
    boolean lost = ended.connectionLost() || portion.connectionLoss() != null;
    var after = transaction(session, portion.transaction(), lost);
    var messages = portion.messages();
    var took = elapsed(started);
    if (failure != null) {
      return new EndOutcome.Failed(failure, after, messages, commit && lost, took, lost);
    }
    if (commit) {
      return new EndOutcome.Committed(after, messages, took);
    }
    boolean incomplete = messages.stream().anyMatch(m -> m.code() == AgentExecute.NOT_ROLLED_BACK);
    return new EndOutcome.RolledBack(after, messages, incomplete, took);
  }

  private static Transaction transaction(Session session, Transaction reported, boolean lost) {
    if (lost || reported != Transaction.UNKNOWN) {
      return reported;
    }
    try {
      return session.status().transaction();
    } catch (QueryException _) {
      return Transaction.UNKNOWN;
    }
  }

  static Duration elapsed(long startedNanos) {
    return Duration.ofNanos(Math.max(0L, System.nanoTime() - startedNanos));
  }

  record Jdbc(Connection connection, Provider provider) implements Session {
    @Override
    public Status status() throws QueryException {
      return Status.of(connection, provider);
    }

    @Override
    public void manual(boolean manual) throws QueryException {
      Query.within(
          connection,
          provider,
          Execution.ENDING,
          () -> Journal.call(Purpose.TRANSACTION, Journal.autoCommit(!manual), () -> {
            connection.setAutoCommit(!manual);
            return null;
          }));
    }

    @Override
    public Run run(String sql, Purpose purpose) {
      var execution = new Execution(connection, provider, sql, false, purpose);
      return new Run() {
        @Override
        public Portion next(int count) {
          return execution.next(count);
        }

        @Override
        public Abandoned close() {
          return execution.abandon();
        }
      };
    }
  }
}
