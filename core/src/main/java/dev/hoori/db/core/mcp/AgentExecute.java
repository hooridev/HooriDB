package dev.hoori.db.core.mcp;

import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.data.Field;
import dev.hoori.db.core.dialect.ClientDialect;
import dev.hoori.db.core.document.Document;
import dev.hoori.db.core.document.DocumentRun;
import dev.hoori.db.core.document.DocumentSession;
import dev.hoori.db.core.document.Script;
import dev.hoori.db.core.execution.Execution;
import dev.hoori.db.core.execution.Failure;
import dev.hoori.db.core.execution.Message;
import dev.hoori.db.core.execution.Portion;
import dev.hoori.db.core.execution.Result;
import dev.hoori.db.core.execution.Status;
import dev.hoori.db.core.execution.Transaction;
import dev.hoori.db.core.log.Journal;
import dev.hoori.db.core.log.Purpose;
import dev.hoori.db.core.query.Query;
import dev.hoori.db.core.query.QueryException;
import dev.hoori.db.core.sql.Reads;
import dev.hoori.db.core.sql.TransactionControl;
import java.sql.Connection;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.IntFunction;
import tools.jackson.databind.node.ObjectNode;

/**
 * Validates and runs write SQL statements and transactions for AI agents ({@code execute}, {@code
 * commit}, {@code rollback}): single statements only, never Auto-commit, refusing transaction
 * control, unseen-commit statements, table locks, SQL {@code USE}, and implicit-commit statements
 * while the transaction already holds statements.
 */
public final class AgentExecute {

  /** MariaDB and MySQL warning code when non-transactional tables could not be rolled back. */
  public static final int NOT_ROLLED_BACK = 1196;

  public static final String COMMIT_SQL = "COMMIT";
  public static final String ROLLBACK_SQL = "ROLLBACK";
  public static final String UNVERIFIABLE_AUTOCOMMIT =
      "Cannot verify the session's auto-commit state; refusing to execute without a confirmed"
          + " manual transaction.";

  private static final int PORTION_SIZE = 100;
  private static final String EMPTY_STATEMENT = "Statement must not be empty.";
  private static final String FIELD_TRANSACTION = "transaction";
  private static final String FIELD_AFFECTED_ROWS = "affectedRows";

  private AgentExecute() {}

  /** Outcome of running one agent SQL write statement. */
  public sealed interface Outcome {
    boolean connectionLost();

    Transaction transaction();

    Duration took();

    /** Refused unsent before touching the server. */
    record Refused(String message) implements Outcome {
      @Override
      public boolean connectionLost() {
        return false;
      }

      @Override
      public Transaction transaction() {
        return Transaction.UNKNOWN;
      }

      @Override
      public Duration took() {
        return Duration.ZERO;
      }
    }

    /** Succeeded and returned rows (e.g. {@code SELECT} or {@code RETURNING}), bounded as query. */
    record Rows(
        List<Field> fields,
        List<List<Object>> rows,
        ObjectNode json,
        boolean truncated,
        String truncatedReason,
        boolean cellsTruncated,
        Transaction transaction,
        Duration took,
        boolean connectionLost)
        implements Outcome {}

    /** Succeeded and returned an affected row count (or DDL completion). */
    record Count(
        long affectedRows,
        ObjectNode json,
        Transaction transaction,
        Duration took,
        boolean connectionLost)
        implements Outcome {}

    /**
     * Failed on the server, was cancelled, or lost its connection.
     *
     * @param affectedRows what a MongoDB write changed before it failed, which stays changed, as
     *     the documents an ordered {@code insertMany} inserted before a duplicate key; -1 where
     *     unknown
     */
    record Failed(
        Failure failure,
        Transaction transaction,
        Duration took,
        boolean connectionLost,
        long affectedRows)
        implements Outcome {

      /** Without a count of what it changed before it failed. */
      public Failed(
          Failure failure, Transaction transaction, Duration took, boolean connectionLost) {
        this(failure, transaction, took, connectionLost, -1);
      }
    }
  }

  /** Outcome of ending an agent SQL transaction with {@code COMMIT} or {@code ROLLBACK}. */
  public sealed interface EndOutcome {
    Duration took();

    record Committed(Transaction after, List<Message> messages, Duration took)
        implements EndOutcome {}

    record RolledBack(Transaction after, List<Message> messages, boolean incomplete, Duration took)
        implements EndOutcome {}

    record NotOpen(Transaction before, Duration took) implements EndOutcome {}

    record Failed(
        Failure failure,
        Transaction after,
        List<Message> messages,
        boolean uncertain,
        Duration took,
        boolean connectionLost)
        implements EndOutcome {}
  }

  /**
   * Validates that {@code sql} may be sent by {@code execute} for {@code provider}. Returns an
   * error message when refused unsent, or {@code null} when allowed.
   *
   * @param hasStatements whether the connection's transaction already holds uncommitted statements
   *     or is open/possibly open
   */
  public static String validate(String sql, Provider provider, boolean hasStatements) {
    if (provider.keepsDocuments()) {
      return validateDocument(sql);
    }
    if (sql == null || sql.isBlank() || Reads.empty(sql, provider)) {
      return EMPTY_STATEMENT;
    }
    if (!Reads.single(sql, provider)) {
      return "Only a single SQL statement is allowed per execute call.";
    }
    if (Reads.uses(sql, provider)) {
      return "SQL USE is refused unsent. Pass the database argument on the first execute of a"
          + " transaction instead.";
    }
    if (TransactionControl.in(sql, provider)) {
      return "Transaction control statements are refused unsent. HooriDB manages the transaction;"
          + " use commit or rollback.";
    }
    if (TransactionControl.mayEndUnseen(sql, provider)) {
      return "Statements that may end a transaction unseen (such as CALL or EXECUTE) are refused"
          + " unsent.";
    }
    if (TransactionControl.tableLocks(sql, provider) != ClientDialect.TableLocks.KEEPS) {
      return "LOCK TABLES and UNLOCK TABLES are refused unsent.";
    }
    if (hasStatements && TransactionControl.commits(sql, provider)) {
      return "This statement commits implicitly and cannot run while the transaction holds"
          + " uncommitted statements. Call commit or rollback first.";
    }
    return null;
  }

  private static String validateDocument(String statement) {
    if (statement == null || statement.isBlank()) {
      return EMPTY_STATEMENT;
    }
    return AgentQuery.documentRefusal(Script.Parsed.of(statement), McpProtocol.TOOL_EXECUTE);
  }

  /**
   * Runs one validated MongoDB shell statement on a writable {@link DocumentSession}, logged under
   * {@link Purpose#AGENT}. Every command takes effect immediately; there are no shell transactions.
   */
  public static Outcome run(DocumentSession session, String database, String statement) {
    return run(session, database, Script.Parsed.of(statement));
  }

  /**
   * As {@link #run(DocumentSession, String, String)}, of the statement read before: what was
   * shown, generated {@code _id}s included, is what is sent.
   */
  public static Outcome run(DocumentSession session, String database, Script.Parsed statement) {
    var invalid = AgentQuery.documentRefusal(statement, McpProtocol.TOOL_EXECUTE);
    if (invalid != null) {
      return new Outcome.Refused(invalid);
    }
    long started = System.nanoTime();
    var collector = new DocumentCollector();
    Failure failure = null;
    boolean connectionLost = false;
    var run = new DocumentRun(session, database, statement, _ -> {}, Purpose.AGENT);
    try {
      var step = readAllDocuments(run::next, collector);
      failure = step.failure();
      connectionLost = step.connectionLost();
    } finally {
      var abandoned = run.close();
      if (abandoned.failure().isPresent()
          && abandoned.failure().get().kind() == Failure.Kind.CONNECTION_LOST) {
        connectionLost = true;
      }
    }
    var took = elapsed(started);
    if (failure != null) {
      return new Outcome.Failed(
          failure,
          Transaction.NONE,
          took,
          connectionLost || failure.kind() == Failure.Kind.CONNECTION_LOST,
          collector.written());
    }
    return collector.finish(took, connectionLost);
  }

  /** Reads portions of a document execute until finished or bounded; returns the first failure. */
  public static ReadStep readAllDocuments(IntFunction<Portion> next, DocumentCollector collector) {
    boolean more = true;
    while (more) {
      int want = Math.min(AgentQuery.DEFAULT_MAX_ROWS - collector.rowCount(), PORTION_SIZE);
      if (want < 1) {
        collector.markMoreRows();
        return new ReadStep(null, Transaction.NONE, false);
      }
      var portion = next.apply(want);
      var failure = collector.apply(portion);
      if (failure != null) {
        return new ReadStep(failure, Transaction.NONE, lost(portion));
      }
      more = portion.more();
      if (collector.truncated()) {
        return new ReadStep(null, Transaction.NONE, false);
      }
      if (more && collector.rowCount() >= AgentQuery.DEFAULT_MAX_ROWS) {
        collector.markMoreRows();
        return new ReadStep(null, Transaction.NONE, false);
      }
    }
    return new ReadStep(null, Transaction.NONE, false);
  }

  /** JSON label for a {@link Transaction} state in agent tool results. */
  public static String transactionLabel(Transaction tx) {
    return switch (tx) {
      case NONE -> "none";
      case OPEN -> "open";
      case FAILED -> "failed";
      case UNKNOWN -> "possibly_open";
    };
  }

  /**
   * Runs one validated SQL statement on a writable agent connection with auto-commit off (never
   * auto-commit), keeping the transaction open until {@link #commit} or {@link #rollback}.
   */
  public static Outcome run(
      Connection connection, Provider provider, String sql, boolean hasStatements) {
    var invalid = validate(sql, provider, hasStatements);
    if (invalid != null) {
      return new Outcome.Refused(invalid);
    }
    long started = System.nanoTime();
    var ready = ensureManual(connection, provider, started);
    if (ready != null) {
      return ready;
    }
    return runStatement(connection, provider, sql, started);
  }

  private static Outcome ensureManual(Connection connection, Provider provider, long started) {
    try {
      var status = Status.of(connection, provider);
      if (status.autoCommit() == null) {
        return new Outcome.Failed(
            Failure.of(Failure.Kind.OTHER, UNVERIFIABLE_AUTOCOMMIT),
            Transaction.UNKNOWN,
            elapsed(started),
            false);
      }
      if (Boolean.TRUE.equals(status.autoCommit())) {
        if (status.transaction() != Transaction.NONE) {
          return new Outcome.Failed(
              Failure.of(
                  Failure.Kind.OTHER,
                  "Auto-commit is on while a transaction is open; refusing to execute."),
              status.transaction(),
              elapsed(started),
              false);
        }
        Query.within(
            connection,
            provider,
            Execution.ENDING,
            () -> Journal.call(Purpose.TRANSACTION, Journal.autoCommit(false), () -> {
              connection.setAutoCommit(false);
              return null;
            }));
        var after = Status.of(connection, provider);
        if (!Boolean.FALSE.equals(after.autoCommit())) {
          return new Outcome.Failed(
              Failure.of(Failure.Kind.OTHER, UNVERIFIABLE_AUTOCOMMIT),
              after.transaction(),
              elapsed(started),
              false);
        }
      }
      return null;
    } catch (QueryException e) {
      return failedFromQuery(connection, provider, e, started);
    }
  }

  private static Outcome runStatement(
      Connection connection, Provider provider, String sql, long started) {
    var collector = new Collector();
    Failure failure = null;
    boolean connectionLost = false;
    Transaction tx = Transaction.UNKNOWN;
    var execution = new Execution(connection, provider, sql, false, Purpose.AGENT);
    try {
      var step = readAll(execution::next, collector);
      failure = step.failure();
      connectionLost = step.connectionLost();
      tx = step.transaction();
    } finally {
      var abandoned = execution.abandon();
      if (abandoned.failure().isPresent()
          && abandoned.failure().get().kind() == Failure.Kind.CONNECTION_LOST) {
        connectionLost = true;
      }
    }
    if (!connectionLost && tx == Transaction.UNKNOWN) {
      tx = readTransaction(connection, provider);
    }
    var took = elapsed(started);
    if (failure != null) {
      return new Outcome.Failed(
          failure, tx, took, connectionLost || failure.kind() == Failure.Kind.CONNECTION_LOST);
    }
    return collector.finish(tx, took, connectionLost);
  }

  /** What reading a statement to its end came to: its first failure, if any. */
  public record ReadStep(Failure failure, Transaction transaction, boolean connectionLost) {}

  /**
   * Reads a statement's portions to its end, keeping the rows within the collector's limits and
   * discarding the rest, so that a write streamed with its rows, as a function called per row,
   * runs whole; stops at the first portion that fails, whose loss of the connection is told
   * whatever failure comes first in it.
   */
  public static ReadStep readAll(IntFunction<Portion> next, Collector collector) {
    Transaction tx = Transaction.UNKNOWN;
    boolean more = true;
    while (more) {
      var portion = next.apply(PORTION_SIZE);
      tx = portion.transaction();
      var failure = collector.apply(portion);
      if (failure != null) {
        return new ReadStep(failure, tx, lost(portion));
      }
      more = portion.more();
    }
    return new ReadStep(null, tx, false);
  }

  /** Whether any failure of the portion lost the connection, also one behind another failure. */
  public static boolean lost(Portion portion) {
    return portion.results().stream()
        .anyMatch(r -> r instanceof Failure f && f.kind() == Failure.Kind.CONNECTION_LOST);
  }

  /**
   * Reads the server's transaction status first and sends {@code COMMIT} (logged under {@link
   * Purpose#TRANSACTION}) only if the server confirms a transaction is {@link Transaction#OPEN}.
   */
  public static EndOutcome commit(Connection connection, Provider provider) {
    long started = System.nanoTime();
    Transaction before;
    try {
      before = Status.of(connection, provider).transaction();
    } catch (QueryException e) {
      var lost = isLost(e);
      return new EndOutcome.Failed(
          toFailure(connection, provider, e),
          Transaction.UNKNOWN,
          List.of(),
          false,
          elapsed(started),
          lost);
    }
    if (before != Transaction.OPEN) {
      return new EndOutcome.NotOpen(before, elapsed(started));
    }
    return finishTransaction(connection, provider, true, started);
  }

  /** Sends {@code ROLLBACK} (logged under {@link Purpose#TRANSACTION}) on the write connection. */
  public static EndOutcome rollback(Connection connection, Provider provider) {
    return finishTransaction(connection, provider, false, System.nanoTime());
  }

  /**
   * The statement that ends the transaction as {@code COMMIT} or {@code ROLLBACK} does and nothing
   * else, whatever the session's {@code completion_type}, as the dialect writes it.
   */
  public static String endSql(Provider provider, boolean commit) {
    var plan = provider.dialect().plan();
    return commit ? plan.commit() : plan.rollback();
  }

  private static EndOutcome finishTransaction(
      Connection connection, Provider provider, boolean isCommit, long started) {
    var sql = endSql(provider, isCommit);
    var execution = new Execution(connection, provider, sql, false, Purpose.TRANSACTION);
    Portion portion;
    boolean connectionLost = false;
    try {
      portion = execution.next(1);
    } finally {
      var abandoned = execution.abandon();
      if (abandoned.failure().isPresent()
          && abandoned.failure().get().kind() == Failure.Kind.CONNECTION_LOST) {
        connectionLost = true;
      }
    }
    var failure = firstFailure(portion);
    var messages = portion.messages();
    var after = portion.transaction();
    if (failure != null) {
      boolean lost = connectionLost || lost(portion);
      if (!lost && after == Transaction.UNKNOWN) {
        after = readTransaction(connection, provider);
      }
      return new EndOutcome.Failed(
          failure, after, messages, isCommit && lost, elapsed(started), lost);
    }
    if (!connectionLost && after == Transaction.UNKNOWN) {
      after = readTransaction(connection, provider);
    }
    if (isCommit) {
      return new EndOutcome.Committed(after, messages, elapsed(started));
    }
    boolean incomplete = messages.stream().anyMatch(m -> m.code() == NOT_ROLLED_BACK);
    return new EndOutcome.RolledBack(after, messages, incomplete, elapsed(started));
  }

  /** Returns the first non-cancel failure in a portion, or the first cancel failure, or null. */
  public static Failure firstFailure(Portion portion) {
    Failure cancel = null;
    for (var result : portion.results()) {
      if (result instanceof Failure f) {
        if (f.kind() != Failure.Kind.CANCELLED) {
          return f;
        }
        if (cancel == null) {
          cancel = f;
        }
      }
    }
    return cancel;
  }

  private static Transaction readTransaction(Connection connection, Provider provider) {
    try {
      return Status.of(connection, provider).transaction();
    } catch (QueryException _) {
      return Transaction.UNKNOWN;
    }
  }

  private static Outcome.Failed failedFromQuery(
      Connection connection, Provider provider, QueryException e, long started) {
    return new Outcome.Failed(
        toFailure(connection, provider, e), Transaction.UNKNOWN, elapsed(started), isLost(e));
  }

  private static boolean isLost(QueryException e) {
    return e.failure() == QueryException.Failure.CONNECTION_LOST
        || e.failure() == QueryException.Failure.ABORTED;
  }

  private static Failure toFailure(Connection connection, Provider provider, QueryException e) {
    return switch (e.failure()) {
      case CONNECTION_LOST, ABORTED -> Failure.connectionLost();
      case CANCELLED -> Failure.cancelled();
      default ->
        e.getCause() != null
            ? Failure.of(connection, provider, e.getCause())
            : Failure.of(Failure.Kind.OTHER, e.getMessage());
    };
  }

  private static Duration elapsed(long startedNanos) {
    return Duration.ofNanos(Math.max(0L, System.nanoTime() - startedNanos));
  }

  /**
   * Accumulates rows (reusing {@link AgentQuery.Builder}) or affected row counts across portions of
   * an {@code execute} call.
   */
  public static final class Collector {
    private final AgentQuery.Builder rows = new AgentQuery.Builder(AgentQuery.DEFAULT_MAX_ROWS);
    private long affectedRows;
    private final List<Message> messages = new ArrayList<>();

    public boolean hasFields() {
      return rows.hasFields();
    }

    public int rowCount() {
      return rows.rowCount();
    }

    public boolean truncated() {
      return rows.truncated();
    }

    public long affectedRows() {
      return affectedRows;
    }

    /** The server's warnings and notices of every portion fed so far. */
    public List<Message> messages() {
      return List.copyOf(messages);
    }

    /** Feeds one {@link Portion}; returns the first {@link Failure} if present, else {@code null}. */
    public Failure apply(Portion portion) {
      messages.addAll(portion.messages());
      for (var result : portion.results()) {
        switch (result) {
          case Failure f -> {
            return f;
          }
          case Result.Rows r -> {
            if (!rows.hasFields()) {
              rows.fields(r.fields());
            }
            addRows(r.rows());
          }
          case Result.Count(var count) -> affectedRows += Math.max(0L, count);
        }
      }
      return null;
    }

    // Rows beyond the limits are discarded: none is kept after the first that did not fit.
    private void addRows(List<List<Object>> list) {
      for (var row : list) {
        if (rows.truncated() || !rows.addRow(row)) {
          return;
        }
      }
    }

    /** Finalizes the result into either {@link Outcome.Rows} or {@link Outcome.Count}. */
    public Outcome finish(Transaction transaction, Duration took, boolean connectionLost) {
      String txLabel = transactionLabel(transaction);
      if (rows.hasFields()) {
        var r = rows.finish(took, connectionLost);
        r.json().put(FIELD_TRANSACTION, txLabel);
        return new Outcome.Rows(
            r.fields(),
            r.rows(),
            r.json(),
            r.truncated(),
            r.truncatedReason(),
            r.cellsTruncated(),
            transaction,
            took,
            connectionLost);
      }
      var json = McpProtocol.newObject()
          .put(FIELD_AFFECTED_ROWS, affectedRows)
          .put(FIELD_TRANSACTION, txLabel);
      return new Outcome.Count(affectedRows, json, transaction, took, connectionLost);
    }
  }

  /**
   * Accumulates Relaxed Extended JSON documents (reusing {@link AgentQuery.DocumentBuilder}) or
   * affected document counts across portions of a MongoDB {@code execute} call.
   */
  public static final class DocumentCollector {
    private final AgentQuery.DocumentBuilder docs =
        new AgentQuery.DocumentBuilder(AgentQuery.DEFAULT_MAX_ROWS);
    private boolean sawRows;
    private boolean sawCount;
    private long affectedRows;
    private Document lastReply; // a command's reply, which counts what it wrote before it failed

    public int rowCount() {
      return docs.rowCount();
    }

    /** What the write changed as its reply counts it, also where it then failed; -1 without. */
    public long written() {
      return sawCount ? affectedRows : -1;
    }

    public boolean truncated() {
      return docs.truncated();
    }

    public void markMoreRows() {
      docs.markMoreRows();
    }

    /** Feeds one {@link Portion}; returns the first {@link Failure} if present, else {@code null}. */
    public Failure apply(Portion portion) {
      for (var result : portion.results()) {
        switch (result) {
          case Failure f -> {
            countReply();
            return f;
          }
          case Result.Rows r -> {
            sawRows = true;
            lastReply = r.documents().size() == 1 ? r.documents().getFirst() : null;
            addDocuments(r.documents());
          }
          case Result.Count(var count) -> {
            sawCount = true;
            affectedRows += Math.max(0L, count);
          }
        }
      }
      return null;
    }

    // A write sent as a raw command whose reply names failed documents: what it wrote stays.
    private void countReply() {
      if (!sawCount && lastReply != null && lastReply.has("writeErrors") && lastReply.has("n")) {
        sawCount = true;
        affectedRows = DocumentRun.changed(lastReply);
      }
    }

    private void addDocuments(List<Document> list) {
      for (var doc : list) {
        if (!docs.addDocument(doc)) {
          return;
        }
      }
    }

    /** Finalizes the result into either {@link Outcome.Rows} or {@link Outcome.Count}. */
    public Outcome finish(Duration took, boolean connectionLost) {
      if (sawRows) {
        var r = docs.finish(took, connectionLost);
        return new Outcome.Rows(
            r.fields(),
            r.rows(),
            r.json(),
            r.truncated(),
            r.truncatedReason(),
            r.cellsTruncated(),
            Transaction.NONE,
            took,
            connectionLost);
      }
      var json = McpProtocol.newObject().put(FIELD_AFFECTED_ROWS, affectedRows);
      return new Outcome.Count(affectedRows, json, Transaction.NONE, took, connectionLost);
    }
  }
}
