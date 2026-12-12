package dev.hoori.db.app;

import dev.hoori.db.core.connect.ConnectionException;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.data.Field;
import dev.hoori.db.core.document.Script;
import dev.hoori.db.core.execution.Failure;
import dev.hoori.db.core.execution.Message;
import dev.hoori.db.core.execution.Portion;
import dev.hoori.db.core.execution.Transaction;
import dev.hoori.db.core.log.Purpose;
import dev.hoori.db.core.mcp.AgentExecute;
import dev.hoori.db.core.mcp.McpProtocol;
import dev.hoori.db.core.mcp.McpTools;
import dev.hoori.db.core.query.QueryException;
import dev.hoori.db.core.sql.EveryRow;
import dev.hoori.db.core.sql.TransactionControl;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Runs SQL {@code execute}, {@code commit}, and {@code rollback} calls for AI agents on one
 * writable lane per connection and agent session, holding a manual transaction pinned to the
 * database of its first statement, and rolling back on session end, revocation, or confirmed guard
 * actions.
 */
final class AgentWrites {

  private static final String SESSION_NAME = "the agent's write session";
  private static final String NOT_CONNECTED = "The connection is not connected.";
  static final String ROLLBACK_FINISHING =
      "A rollback of this transaction is finishing in HooriDB. Try again.";
  private static final String OUTCOME_FAILED = "Failed";
  private static final String OUTCOME_CANCELLED = "Cancelled";
  private static final String OUTCOME_COMMITTED = "Committed";
  private static final String OUTCOME_ROLLED_BACK = "Rolled back";
  private static final String OUTCOME_UNCERTAIN = "Uncertain";
  private static final String FIELD_TRANSACTION = "transaction";
  private static final String FIELD_WARNINGS = "warnings";

  // No database's name: where a lane is after a statement that may have switched it failed, so
  // that the next one switches again.
  private static final String LANE_DB_UNKNOWN = "\0unknown";

  /** How long a rollback before a write lane closes may take before the lane is given up. */
  static final Duration TEARDOWN = Lane.CLOSES;

  private AgentWrites() {}

  /** High-level transaction state shown in the Agents tab and checked by {@link Guard}. */
  enum TxState {
    NONE,
    OPEN,
    POSSIBLY_OPEN
  }

  /** One writable session held by an agent session for one connection (with transaction on SQL). */
  static final class WriteSession {
    final UUID connectionId;
    final boolean documents;
    CatalogTree.Session laneSession;
    String laneOpenDb = "";
    String laneUsedDb; // the database a USE selected, LANE_DB_UNKNOWN after a switch that failed
    String pinnedDatabase;
    Transaction serverTx = Transaction.NONE;
    boolean empty = true;
    final List<String> statements = new ArrayList<>();
    int statementVersion;
    Lane.Stoppable runningExecute;
    boolean runningCommit;
    int runningRollbacks; // rollbacks under way; new work waits for all of them
    // A MongoDB write that did not settle within the teardown's bound: its outcome is unknown.
    boolean inDoubt;
    // Rollbacks waiting for the running execute: given null to run, or what a teardown came to.
    final List<Consumer<EndRun>> afterExecute = new ArrayList<>();

    WriteSession(UUID connectionId, boolean documents) {
      this.connectionId = connectionId;
      this.documents = documents;
    }

    boolean busy() {
      return runningExecute != null || runningCommit || runningRollbacks > 0;
    }

    boolean failed() {
      return !documents && serverTx == Transaction.FAILED;
    }

    boolean atStake() {
      if (documents) {
        return false;
      }
      if (busy()) {
        return true;
      }
      if (laneSession == null) {
        return false;
      }
      return switch (serverTx) {
        case NONE -> false;
        case OPEN, FAILED -> !empty;
        case UNKNOWN -> true;
      };
    }

    TxState txState() {
      if (documents) {
        return TxState.NONE;
      }
      if (busy()) {
        return serverTx == Transaction.OPEN && !empty ? TxState.OPEN : TxState.POSSIBLY_OPEN;
      }
      if (!atStake()) {
        return TxState.NONE;
      }
      return serverTx == Transaction.UNKNOWN ? TxState.POSSIBLY_OPEN : TxState.OPEN;
    }

    boolean hasUncommitted() {
      return !documents && (atStake() || !statements.isEmpty());
    }

    boolean canCommit() {
      return !documents && !busy() && laneSession != null && serverTx == Transaction.OPEN && !empty;
    }

    boolean canRollback() {
      return !documents && !busy() && laneSession != null && atStake();
    }

    void addStatement(String maskedSql) {
      statements.add(maskedSql);
      statementVersion++;
      empty = false;
    }

    void clearTransaction() {
      serverTx = Transaction.NONE;
      empty = true;
      pinnedDatabase = null;
      statements.clear();
      statementVersion++;
    }
  }

  /** Outcome of running one agent SQL {@code execute} statement. */
  record ExecuteRun(
      McpTools.ToolResult result,
      String outcomeLabel,
      List<Field> fields,
      List<List<Object>> rows,
      int rowCount,
      long affectedRows,
      boolean truncated,
      Duration duration,
      String loss,
      String warnings) { // the server's warnings of a statement that ran, one a line, or null

    static ExecuteRun failed(String message, String outcomeLabel, Duration duration) {
      return new ExecuteRun(
          McpTools.ToolResult.error(message),
          outcomeLabel,
          null,
          null,
          -1,
          -1,
          false,
          duration,
          null,
          null);
    }
  }

  /** Outcome of running {@code commit} or {@code rollback} on a write session. */
  record EndRun(
      McpTools.ToolResult result,
      String outcomeLabel,
      Duration duration,
      boolean succeeded,
      boolean uncertain) {}

  /** Classifier warnings shown on an {@code execute} approval card. */
  static List<String> warnings(String statement, Provider provider) {
    if (provider.keepsDocuments()) {
      var every = Script.Parsed.of(statement).every();
      return every.isPresent()
          ? List.of(every.get().verb() + " with an empty filter may affect every document.")
          : List.of();
    }
    var list = new ArrayList<String>();
    var every = EveryRow.of(statement, provider);
    if (every.isPresent()) {
      list.add(every.get().verb() + " without WHERE may affect every row.");
    }
    if (TransactionControl.commits(statement, provider)) {
      list.add("This statement commits implicitly and takes effect immediately.");
    }
    return List.copyOf(list);
  }

  /** Non-transactional storage warning shown on every MariaDB and MySQL {@code execute} card. */
  static String nonTransactionalNote(Provider provider) {
    if (provider == null
        || provider.keepsDocuments()
        || provider.dialect().plan().rollsBackWrites()) {
      return null;
    }
    return "On "
        + provider.displayName()
        + ", a table whose storage engine keeps no transactions takes a write at once and cannot"
        + " be rolled back.";
  }

  /**
   * Checks whether {@code requestedDatabase} conflicts with the database pinned by the first
   * statement of the open transaction. Returns an error message or {@code null} when allowed.
   */
  static String checkDatabasePin(WriteSession ws, String requestedDatabase) {
    if (ws == null || ws.pinnedDatabase == null) {
      return null;
    }
    String req = blankToNull(requestedDatabase);
    if (req == null || req.equals(ws.pinnedDatabase)) {
      return null;
    }
    if (ws.pinnedDatabase.isEmpty()) {
      return "The open transaction on this connection is pinned to its initial database. Commit"
          + " or roll back before specifying another database.";
    }
    return "The open transaction on this connection is pinned to database '"
        + ws.pinnedDatabase
        + "'. Commit or roll back before switching databases.";
  }

  /** Resolves the database a statement will run on (pinned database if one is active). */
  static String resolvedDatabase(
      State s, WriteSession ws, UUID connectionId, String requestedDatabase) {
    if (ws != null && ws.pinnedDatabase != null) {
      return ws.pinnedDatabase;
    }
    String req = blankToNull(requestedDatabase);
    if (req != null) {
      return req;
    }
    var live = s.catalog.live(connectionId);
    if (live != null
        && live.phase instanceof Live.Connected c
        && c.database() != null
        && !c.database().isEmpty()) {
      return c.database();
    }
    var profile = s.profile(connectionId);
    return profile != null && !profile.database().isEmpty() ? profile.database() : "";
  }

  private record Executed(AgentExecute.Outcome outcome, String usedDb, List<Message> messages) {
    Executed(AgentExecute.Outcome outcome, String usedDb) {
      this(outcome, usedDb, List.of());
    }
  }

  /**
   * Runs one validated SQL statement on {@code ws}'s writable agent lane with auto-commit off.
   * Returns the {@link Lane.Stoppable} handle so a 60 s timeout can cancel it while still waiting
   * for its settled outcome, or {@code null} if {@code onDone} ran immediately.
   */
  static Lane.Stoppable execute(
      State s,
      WriteSession ws,
      String requestedDatabase,
      String statement,
      Script.Parsed parsed,
      String maskedStatement,
      Consumer<ExecuteRun> onDone) {
    if (rollbackFinishing(ws)) {
      onDone.accept(ExecuteRun.failed(ROLLBACK_FINISHING, OUTCOME_FAILED, Duration.ZERO));
      return null;
    }
    var live = s.catalog.live(ws.connectionId);
    if (live == null || !(live.phase instanceof Live.Connected connected)) {
      onDone.accept(ExecuteRun.failed(NOT_CONNECTED, OUTCOME_FAILED, Duration.ZERO));
      return null;
    }
    String targetDb = resolvedDatabase(s, ws, ws.connectionId, requestedDatabase);
    boolean perDb = connected.database() != null;
    String openDb = perDb ? targetDb : "";
    String useDb = perDb || targetDb.isEmpty() ? null : targetDb;
    if (!ensureWriteLane(s, ws, openDb, useDb)) {
      onDone.accept(ExecuteRun.failed(NOT_CONNECTED, OUTCOME_FAILED, Duration.ZERO));
      return null;
    }
    if (!ws.documents && ws.pinnedDatabase == null) {
      ws.pinnedDatabase = targetDb;
    }
    String prevUsed = ws.laneUsedDb;
    boolean switches = useDb != null && !useDb.equals(prevUsed);
    var laneSession = ws.laneSession;
    Lane.Call<Executed, ?> call = ws.documents
        ? link -> runDocumentExecuteOnLink(link, useDb, prevUsed, parsed)
        : link -> runExecuteOnLink(link, useDb, prevUsed, statement);
    var stoppable = laneSession
        .lane()
        .askStoppable(
            s.app,
            "agent execute",
            Lane.Priority.VIEW,
            call,
            executed -> onExecuteDone(s, ws, laneSession, live, maskedStatement, executed, onDone),
            error -> {
              if (switches && ws.laneSession == laneSession) {
                ws.laneUsedDb = LANE_DB_UNKNOWN; // it may have switched before it failed
              }
              onExecuteError(s, ws, laneSession, live, maskedStatement, error, onDone);
            });
    ws.runningExecute = stoppable;
    return stoppable;
  }

  private static boolean ensureWriteLane(State s, WriteSession ws, String openDb, String useDb) {
    var existing = ws.laneSession;
    boolean reusable = existing != null
        && !existing.lane().broken()
        && Objects.equals(ws.laneOpenDb, openDb)
        && !(useDb == null && ws.laneUsedDb != null);
    if (reusable) {
      return true;
    }
    if (existing != null) {
      ws.laneSession = null;
      closeSession(s, ws.connectionId, existing);
    }
    var fresh = s.catalog.agentSession(s, ws.connectionId, openDb, false);
    if (fresh == null) {
      return false;
    }
    ws.laneSession = fresh;
    ws.laneOpenDb = openDb;
    ws.laneUsedDb = null;
    return true;
  }

  private static Executed runDocumentExecuteOnLink(
      Servers.Link link, String useDb, String prevUsed, Script.Parsed parsed)
      throws QueryException {
    String currentUsed = prevUsed;
    if (useDb != null && !useDb.equals(prevUsed)) {
      link.use(useDb);
      currentUsed = useDb;
    }
    return new Executed(link.agentExecute(parsed), currentUsed);
  }

  private static Executed runExecuteOnLink(
      Servers.Link link, String useDb, String prevUsed, String sql) throws QueryException {
    long started = System.nanoTime();
    String currentUsed = prevUsed;
    if (useDb != null && !useDb.equals(prevUsed)) {
      link.use(useDb);
      currentUsed = useDb;
    }
    var notReady = ensureManualOnLink(link, started);
    if (notReady != null) {
      return new Executed(notReady, currentUsed);
    }
    var collector = new AgentExecute.Collector();
    Failure failure = null;
    boolean connectionLost = false;
    Transaction tx = Transaction.UNKNOWN;
    var run = link.run(sql, Purpose.AGENT);
    try {
      var step = AgentExecute.readAll(run::next, collector);
      failure = step.failure();
      connectionLost = step.connectionLost();
      tx = step.transaction();
    } finally {
      var lost = run.close().failure().filter(f -> f.kind() == Failure.Kind.CONNECTION_LOST);
      if (lost.isPresent()) {
        connectionLost = true;
        // The rows read succeeded, but the transaction they ran in is gone with the connection.
        failure = failure == null ? lost.get() : failure;
      }
    }
    if (!connectionLost && tx == Transaction.UNKNOWN) {
      tx = readStatusSafe(link);
    }
    var took = elapsed(started);
    if (failure != null) {
      return new Executed(
          new AgentExecute.Outcome.Failed(
              failure, tx, took, connectionLost || failure.kind() == Failure.Kind.CONNECTION_LOST),
          currentUsed);
    }
    return new Executed(
        collector.finish(tx, took, connectionLost), currentUsed, collector.messages());
  }

  private static AgentExecute.Outcome ensureManualOnLink(Servers.Link link, long started)
      throws QueryException {
    var status = link.status();
    if (status.autoCommit() == null) {
      return new AgentExecute.Outcome.Failed(
          Failure.of(Failure.Kind.OTHER, AgentExecute.UNVERIFIABLE_AUTOCOMMIT),
          Transaction.UNKNOWN,
          elapsed(started),
          false);
    }
    if (Boolean.TRUE.equals(status.autoCommit())) {
      if (status.transaction() != Transaction.NONE) {
        return new AgentExecute.Outcome.Failed(
            Failure.of(
                Failure.Kind.OTHER,
                "Auto-commit is on while a transaction is open; refusing to execute."),
            status.transaction(),
            elapsed(started),
            false);
      }
      link.manual(true);
      var after = link.status();
      if (!Boolean.FALSE.equals(after.autoCommit())) {
        return new AgentExecute.Outcome.Failed(
            Failure.of(Failure.Kind.OTHER, AgentExecute.UNVERIFIABLE_AUTOCOMMIT),
            after.transaction(),
            elapsed(started),
            false);
      }
    }
    return null;
  }

  private static void onExecuteDone(
      State s,
      WriteSession ws,
      CatalogTree.Session ranSession,
      Live live,
      String maskedStatement,
      Executed executed,
      Consumer<ExecuteRun> onDone) {
    ws.runningExecute = null;
    boolean sameLane = ws.laneSession == ranSession;
    var outcome = executed.outcome();
    if (outcome
            instanceof AgentExecute.Outcome.Failed(var failure, var _, var took, var lost, var _)
        && (unanswered(ws, sameLane, lost || failure.kind() == Failure.Kind.CANCELLED)
            || ws.documents && lost)) {
      lostWrite(s, ws, sameLane, lost);
      onDone.accept(ExecuteRun.failed(writeUncertain(lost), OUTCOME_UNCERTAIN, took));
      drainIfSameLane(ws, sameLane);
      return;
    }
    int earlier = ws.statements.size();
    var run = toExecuteRun(live, outcome, executed.messages());
    if (sameLane) {
      ws.laneUsedDb = executed.usedDb();
      updateAfterExecute(s, ws, maskedStatement, outcome);
      if (outcome instanceof AgentExecute.Outcome.Failed) {
        run = withLoss(s, ws, earlier, run);
      }
    }
    onDone.accept(run);
    drainIfSameLane(ws, sameLane);
  }

  /**
   * Where a failed statement ended the transaction that held earlier ones, as a lost connection or
   * a deadlock's rollback does, says so in the result and the notices, so that no write is lost
   * unsaid.
   */
  private static ExecuteRun withLoss(State s, WriteSession ws, int earlier, ExecuteRun run) {
    if (earlier == 0 || !ws.statements.isEmpty()) {
      return run;
    }
    String loss = "The transaction was rolled back; its "
        + earlier
        + (earlier == 1 ? " earlier statement is" : " earlier statements are")
        + " lost.";
    s.notice(connectionName(s, ws.connectionId), AgentExecute.ROLLBACK_SQL, loss, true, null);
    var failed =
        ExecuteRun.failed(run.result().text() + " " + loss, run.outcomeLabel(), run.duration());
    return new ExecuteRun(
        failed.result(),
        failed.outcomeLabel(),
        null,
        null,
        -1,
        -1,
        false,
        failed.duration(),
        loss,
        null);
  }

  private static void updateAfterExecute(
      State s, WriteSession ws, String maskedStatement, AgentExecute.Outcome outcome) {
    if (outcome.connectionLost()) {
      dropWriteLane(s, ws);
      return;
    }
    if (ws.documents) {
      return;
    }
    ws.serverTx = outcome.transaction();
    switch (outcome) {
      case AgentExecute.Outcome.Rows _, AgentExecute.Outcome.Count _ -> {
        if (outcome.transaction() == Transaction.NONE) {
          ws.clearTransaction();
        } else {
          ws.addStatement(maskedStatement);
        }
      }
      case AgentExecute.Outcome.Failed(var failure, var tx, var _, var _, var _) -> {
        if (tx == Transaction.NONE) {
          ws.clearTransaction();
        } else if (tx == Transaction.UNKNOWN
            || failure.kind() == Failure.Kind.CANCELLED
            || failure.kind() == Failure.Kind.TIMEOUT) {
          ws.addStatement(maskedStatement);
        } else if (tx == Transaction.FAILED) {
          ws.empty = false;
        } else if (ws.statements.isEmpty()) {
          // Failed on first statement without changing rows; clear pin if nothing uncommitted.
          ws.pinnedDatabase = null;
        }
      }
      case AgentExecute.Outcome.Refused _ -> {
        if (ws.statements.isEmpty() && !ws.atStake()) {
          ws.pinnedDatabase = null;
        }
      }
    }
  }

  private static ExecuteRun toExecuteRun(
      Live live, AgentExecute.Outcome outcome, List<Message> messages) {
    var warnings = warningTexts(live, messages);
    String counted = warnings.isEmpty() ? "" : ", " + counted(warnings.size(), "warning");
    String warningLines = warnings.isEmpty() ? null : String.join("\n", warnings);
    return switch (outcome) {
      case AgentExecute.Outcome.Refused(var msg) ->
        ExecuteRun.failed(msg, "Refused", Duration.ZERO);
      case AgentExecute.Outcome.Rows(
          var fields,
          var rows,
          var json,
          var truncated,
          var _,
          var _,
          var _,
          var took,
          var _) -> {
        String label = truncated ? "Truncated" : "OK";
        addWarnings(json, warnings);
        yield new ExecuteRun(
            McpTools.ToolResult.ok(json),
            label + counted,
            fields,
            rows,
            rows.size(),
            -1,
            truncated,
            took,
            null,
            warningLines);
      }
      case AgentExecute.Outcome.Count(var affected, var json, var _, var took, var _) -> {
        addWarnings(json, warnings);
        yield new ExecuteRun(
            McpTools.ToolResult.ok(json),
            "OK" + counted,
            null,
            null,
            -1,
            affected,
            false,
            took,
            null,
            warningLines);
      }
      case AgentExecute.Outcome.Failed(var failure, var _, var took, var _, var written) -> {
        String label =
            failure.kind() == Failure.Kind.CANCELLED ? OUTCOME_CANCELLED : OUTCOME_FAILED;
        yield written < 0
            ? ExecuteRun.failed(formatFailure(live, failure), label, took)
            : partlyWritten(formatFailure(live, failure), label, took, written);
      }
    };
  }

  // A MongoDB write that failed after it changed some documents, which stay changed.
  private static ExecuteRun partlyWritten(
      String message, String label, Duration took, long written) {
    String text = message + " Before it failed, it changed " + counted(written, "document")
        + ", which stay changed.";
    return new ExecuteRun(
        McpTools.ToolResult.error(text), label, null, null, -1, written, false, took, null, null);
  }

  private static void onExecuteError(
      State s,
      WriteSession ws,
      CatalogTree.Session ranSession,
      Live live,
      String maskedStatement,
      Exception error,
      Consumer<ExecuteRun> onDone) {
    ws.runningExecute = null;
    boolean sameLane = ws.laneSession == ranSession;
    boolean lost = isConnectionLost(error);
    if (unanswered(ws, sameLane, noAnswer(error)) || ws.documents && lost) {
      lostWrite(s, ws, sameLane, lost);
      onDone.accept(ExecuteRun.failed(writeUncertain(lost), OUTCOME_UNCERTAIN, Duration.ZERO));
      drainIfSameLane(ws, sameLane);
      return;
    }
    int earlier = sameLane ? ws.statements.size() : 0;
    if (error instanceof ConnectionException ce) {
      if (sameLane) {
        dropWriteLane(s, ws);
      }
      onDone.accept(withLoss(
          s,
          ws,
          earlier,
          ExecuteRun.failed(Words.title(ce.failure()) + ".", OUTCOME_FAILED, Duration.ZERO)));
      drainIfSameLane(ws, sameLane);
      return;
    }
    if (error instanceof QueryException qe) {
      if (sameLane) {
        markExecuteQueryError(s, ws, maskedStatement, qe);
      }
      String label =
          qe.failure() == QueryException.Failure.CANCELLED ? OUTCOME_CANCELLED : OUTCOME_FAILED;
      onDone.accept(withLoss(
          s, ws, earlier, ExecuteRun.failed(formatQueryException(live, qe), label, Duration.ZERO)));
      drainIfSameLane(ws, sameLane);
      return;
    }
    if (sameLane && !ws.documents) {
      ws.serverTx = Transaction.UNKNOWN;
      ws.addStatement(maskedStatement);
    }
    onDone.accept(ExecuteRun.failed("Execution failed.", OUTCOME_FAILED, Duration.ZERO));
    drainIfSameLane(ws, sameLane);
  }

  private static void markExecuteQueryError(
      State s, WriteSession ws, String maskedStatement, QueryException qe) {
    if (qe.failure() == QueryException.Failure.CONNECTION_LOST
        || qe.failure() == QueryException.Failure.ABORTED) {
      dropWriteLane(s, ws);
    } else if (!ws.documents) {
      ws.serverTx = Transaction.UNKNOWN;
      ws.addStatement(maskedStatement);
    }
  }

  /**
   * Whether a rollback is held, as while a question paused the connection, or runs: a held one is
   * dispatched now, and the new work that asks is refused unsent, so that it never runs before the
   * rollback's outcome is applied.
   */
  private static boolean rollbackFinishing(WriteSession ws) {
    boolean held = ws.runningExecute == null && !ws.afterExecute.isEmpty();
    if (held) {
      drainAfterExecute(ws, null);
    }
    return held || ws.runningRollbacks > 0;
  }

  // Only the execute of the lane in use dispatches the rollbacks that waited for it; a teardown
  // that took the lane answers them with what it came to.
  private static void drainIfSameLane(WriteSession ws, boolean sameLane) {
    if (sameLane) {
      drainAfterExecute(ws, null);
    }
  }

  private static void drainAfterExecute(WriteSession ws, EndRun ended) {
    if (ws.afterExecute.isEmpty()) {
      return;
    }
    var callbacks = List.copyOf(ws.afterExecute);
    ws.afterExecute.clear();
    callbacks.forEach(cb -> cb.accept(ended));
  }

  private record Finished(
      Transaction before,
      Portion portion,
      Transaction after,
      boolean connectionLost,
      Duration took) {}

  /**
   * Commits {@code ws}'s transaction: reads {@code link.status()} first, sends {@code COMMIT}
   * under {@link Purpose#TRANSACTION} only when the server confirms {@link Transaction#OPEN}, and
   * reports warnings, failures, and uncertain outcomes to the notices.
   */
  static void commit(State s, WriteSession ws, int statementCount, Consumer<EndRun> onDone) {
    if (ws == null || ws.laneSession == null || ws.laneSession.lane().broken()) {
      onDone.accept(new EndRun(
          McpTools.ToolResult.error("No open transaction to commit on this connection."),
          OUTCOME_FAILED,
          Duration.ZERO,
          false,
          false));
      return;
    }
    if (rollbackFinishing(ws)) {
      onDone.accept(new EndRun(
          McpTools.ToolResult.error(ROLLBACK_FINISHING),
          OUTCOME_FAILED,
          Duration.ZERO,
          false,
          false));
      return;
    }
    var live = s.catalog.live(ws.connectionId);
    var laneSession = ws.laneSession;
    var sql = endSql(s, ws.connectionId, true);
    ws.runningCommit = true;
    var sent = new AtomicBoolean(); // whether COMMIT went out, after which a loss leaves it unknown
    laneSession
        .lane()
        .ask(
            s.app,
            "agent commit",
            Lane.Priority.VIEW,
            link -> runCommitOnLink(link, sql, sent),
            finished -> onCommitDone(s, ws, laneSession, live, statementCount, finished, onDone),
            error -> onCommitError(s, ws, laneSession, live, error, sent.get(), onDone));
  }

  private static Finished runCommitOnLink(Servers.Link link, String sql, AtomicBoolean sent)
      throws QueryException {
    long started = System.nanoTime();
    var before = link.status().transaction();
    if (before != Transaction.OPEN) {
      return new Finished(before, null, before, false, elapsed(started));
    }
    return runEndSqlOnLink(link, sql, before, started, sent);
  }

  // COMMIT or ROLLBACK as the dialect ends a transaction and does nothing else, as MariaDB's and
  // MySQL's completion_type would chain a new one or disconnect.
  private static String endSql(State s, UUID connectionId, boolean commit) {
    var profile = s.profile(connectionId);
    if (profile == null) {
      return commit ? AgentExecute.COMMIT_SQL : AgentExecute.ROLLBACK_SQL;
    }
    return AgentExecute.endSql(profile.provider(), commit);
  }

  private static Finished runEndSqlOnLink(
      Servers.Link link, String sql, Transaction before, long started) throws QueryException {
    return runEndSqlOnLink(link, sql, before, started, new AtomicBoolean());
  }

  // A link that was lost refuses the run before anything is sent; once it took it, it is sent.
  private static Finished runEndSqlOnLink(
      Servers.Link link, String sql, Transaction before, long started, AtomicBoolean sent)
      throws QueryException {
    var run = link.run(sql, Purpose.TRANSACTION);
    sent.set(true);
    Portion portion;
    boolean lost = false;
    try {
      portion = run.next(1);
    } finally {
      var abandoned = run.close();
      if (abandoned.failure().isPresent()
          && abandoned.failure().get().kind() == Failure.Kind.CONNECTION_LOST) {
        lost = true;
      }
    }
    if (AgentExecute.lost(portion)) {
      lost = true;
    }
    var after = portion.transaction();
    if (!lost && after == Transaction.UNKNOWN) {
      after = readStatusSafe(link);
    }
    return new Finished(before, portion, after, lost, elapsed(started));
  }

  private static void onCommitDone(
      State s,
      WriteSession ws,
      CatalogTree.Session ranSession,
      Live live,
      int statementCount,
      Finished finished,
      Consumer<EndRun> onDone) {
    ws.runningCommit = false;
    boolean sameLane = ws.laneSession == ranSession;
    String connName = connectionName(s, ws.connectionId);
    if (finished.portion() == null) {
      onCommitNotOpen(s, ws, sameLane, connName, finished, onDone);
      return;
    }
    var portion = finished.portion();
    postWarnings(s, connName, AgentExecute.COMMIT_SQL, live, portion.messages());
    var failure = AgentExecute.firstFailure(portion);
    if (failure != null) {
      onCommitFailed(s, ws, sameLane, connName, live, failure, finished, onDone);
      return;
    }
    if (sameLane) {
      ws.clearTransaction();
    } else if (ws.laneSession == null) { // its session ended meanwhile, and no one else may hear
      s.notice(
          connName,
          AgentExecute.COMMIT_SQL,
          "An agent's transaction of "
              + counted(statementCount, "statement")
              + " was committed as its session ended.",
          false,
          null);
    }
    var json = McpProtocol.newObject()
        .put("committed", true)
        .put("statements", statementCount)
        .put(FIELD_TRANSACTION, "none");
    addWarningsField(json, live, portion.messages());
    onDone.accept(
        new EndRun(McpTools.ToolResult.ok(json), OUTCOME_COMMITTED, finished.took(), true, false));
  }

  private static void onCommitNotOpen(
      State s,
      WriteSession ws,
      boolean sameLane,
      String connName,
      Finished finished,
      Consumer<EndRun> onDone) {
    var before = finished.before();
    if (sameLane) {
      if (before == Transaction.NONE) {
        ws.clearTransaction();
      } else {
        ws.serverTx = before;
      }
    }
    String msg = switch (before) {
      case FAILED -> "The transaction failed and cannot be committed; call rollback to end it.";
      case NONE -> "No transaction was open to commit (the server may have ended it earlier).";
      default -> {
        s.notice(
            connName,
            AgentExecute.COMMIT_SQL,
            "Commit was not sent: the server did not confirm that an agent transaction is open.",
            true,
            null);
        yield "The server did not confirm that a transaction is open, so COMMIT was not sent.";
      }
    };
    onDone.accept(new EndRun(
        McpTools.ToolResult.error(msg),
        before == Transaction.UNKNOWN ? OUTCOME_UNCERTAIN : OUTCOME_FAILED,
        finished.took(),
        false,
        before == Transaction.UNKNOWN));
  }

  private static void onCommitFailed(
      State s,
      WriteSession ws,
      boolean sameLane,
      String connName,
      Live live,
      Failure failure,
      Finished finished,
      Consumer<EndRun> onDone) {
    if (finished.connectionLost()) {
      commitLost(s, ws, sameLane, connName, finished.took(), onDone);
      return;
    }
    if (sameLane) {
      if (finished.after() == Transaction.NONE) {
        ws.clearTransaction();
      } else {
        ws.serverTx = finished.after();
      }
    }
    String detail = formatFailure(live, failure);
    s.notice(connName, AgentExecute.COMMIT_SQL, "Agent commit failed: " + detail, true, null);
    onDone.accept(new EndRun(
        McpTools.ToolResult.error(detail), OUTCOME_FAILED, finished.took(), false, false));
  }

  // The connection was lost once COMMIT was sent: whether it took effect is not known.
  private static void commitLost(
      State s,
      WriteSession ws,
      boolean sameLane,
      String connName,
      Duration took,
      Consumer<EndRun> onDone) {
    if (sameLane) {
      dropWriteLane(s, ws);
    }
    String notice = "Commit outcome is uncertain: the connection was lost while committing an agent"
        + " transaction. What it wrote may have taken effect.";
    s.notice(connName, AgentExecute.COMMIT_SQL, notice, true, null);
    onDone.accept(new EndRun(
        McpTools.ToolResult.error(
            "Commit outcome is uncertain: the connection was lost while committing. Do not"
                + " repeat automatically; inspect the database to see whether it took effect."),
        OUTCOME_UNCERTAIN,
        took,
        false,
        true));
  }

  private static void onCommitError(
      State s,
      WriteSession ws,
      CatalogTree.Session ranSession,
      Live live,
      Exception error,
      boolean sent,
      Consumer<EndRun> onDone) {
    ws.runningCommit = false;
    boolean sameLane = ws.laneSession == ranSession;
    String connName = connectionName(s, ws.connectionId);
    boolean lost = isConnectionLost(error);
    if (lost && sent) {
      commitLost(s, ws, sameLane, connName, Duration.ZERO, onDone);
      return;
    }
    if (sameLane) {
      if (lost) {
        dropWriteLane(s, ws);
      } else {
        ws.serverTx = Transaction.UNKNOWN;
      }
    }
    String detail = formatException(live, error, "Commit failed.");
    if (lost) { // before COMMIT was sent: nothing was committed, and the transaction is gone
      detail += " COMMIT was not sent; the server rolls back the transaction and its statements.";
    }
    s.notice(connName, AgentExecute.COMMIT_SQL, "Agent commit failed: " + detail, true, null);
    onDone.accept(
        new EndRun(McpTools.ToolResult.error(detail), OUTCOME_FAILED, Duration.ZERO, false, false));
  }

  /**
   * Rolls back {@code ws}'s transaction without approval under {@link Purpose#TRANSACTION}. Caller
   * ensures no commit is running and any running {@code execute} has settled.
   */
  static void rollback(State s, WriteSession ws, Consumer<EndRun> onDone) {
    if (ws == null || ws.laneSession == null || ws.laneSession.lane().broken()) {
      if (ws != null) {
        ws.clearTransaction();
      }
      onDone.accept(ended());
      return;
    }
    var live = s.catalog.live(ws.connectionId);
    var laneSession = ws.laneSession;
    var sql = endSql(s, ws.connectionId, false);
    ws.runningRollbacks++;
    laneSession
        .lane()
        .ask(
            s.app,
            "agent rollback",
            Lane.Priority.VIEW,
            link -> runEndSqlOnLink(link, sql, null, System.nanoTime()),
            finished -> onRollbackDone(s, ws, laneSession, live, finished, onDone),
            error -> onRollbackError(s, ws, laneSession, live, error, onDone));
  }

  private static void onRollbackDone(
      State s,
      WriteSession ws,
      CatalogTree.Session ranSession,
      Live live,
      Finished finished,
      Consumer<EndRun> onDone) {
    ws.runningRollbacks = Math.max(0, ws.runningRollbacks - 1); // a teardown may have reset it
    boolean sameLane = ws.laneSession == ranSession;
    String connName = connectionName(s, ws.connectionId);
    var portion = finished.portion();
    postWarnings(s, connName, AgentExecute.ROLLBACK_SQL, live, portion.messages());
    var failure = AgentExecute.firstFailure(portion);
    if (failure != null) {
      if (finished.connectionLost()) {
        if (sameLane) {
          dropWriteLane(s, ws);
        }
        String msg =
            "The connection was lost while rolling back; the server rolls back uncommitted work.";
        s.notice(connName, AgentExecute.ROLLBACK_SQL, msg, false, null);
        onDone.accept(new EndRun(
            McpTools.ToolResult.error(msg), OUTCOME_FAILED, finished.took(), true, false));
        return;
      }
      if (sameLane) {
        if (finished.after() == Transaction.NONE) {
          ws.clearTransaction();
        } else {
          ws.serverTx = finished.after();
        }
      }
      String detail = formatFailure(live, failure);
      s.notice(connName, AgentExecute.ROLLBACK_SQL, "Agent rollback failed: " + detail, true, null);
      onDone.accept(new EndRun(
          McpTools.ToolResult.error(detail), OUTCOME_FAILED, finished.took(), false, false));
      return;
    }
    if (sameLane) {
      ws.clearTransaction();
    }
    onDone.accept(rolledBack(live, portion.messages(), finished.took()));
  }

  // A rollback the server answered, with its warnings: 1196 says some changes stay.
  private static EndRun rolledBack(Live live, List<Message> messages, Duration took) {
    boolean incomplete = messages.stream().anyMatch(m -> m.code() == AgentExecute.NOT_ROLLED_BACK);
    var json = McpProtocol.newObject().put("rolledBack", true).put(FIELD_TRANSACTION, "none");
    if (incomplete) {
      json.put("incomplete", true);
    }
    addWarningsField(json, live, messages);
    return new EndRun(McpTools.ToolResult.ok(json), OUTCOME_ROLLED_BACK, took, true, false);
  }

  private static void onRollbackError(
      State s,
      WriteSession ws,
      CatalogTree.Session ranSession,
      Live live,
      Exception error,
      Consumer<EndRun> onDone) {
    ws.runningRollbacks = Math.max(0, ws.runningRollbacks - 1); // a teardown may have reset it
    boolean sameLane = ws.laneSession == ranSession;
    String connName = connectionName(s, ws.connectionId);
    boolean lost = isConnectionLost(error);
    if (sameLane) {
      if (lost) {
        dropWriteLane(s, ws);
      } else {
        ws.serverTx = Transaction.UNKNOWN;
      }
    }
    String detail = formatException(live, error, "Rollback failed.");
    s.notice(connName, AgentExecute.ROLLBACK_SQL, "Agent rollback failed: " + detail, !lost, null);
    onDone.accept(
        new EndRun(McpTools.ToolResult.error(detail), OUTCOME_FAILED, Duration.ZERO, lost, false));
  }

  /**
   * Rolls back (if open, possibly open, or busy — queued behind any running call on the lane so a
   * running write settles first) and closes {@code ws}'s write lane via {@link State#close},
   * reporting failures to the notices and keeping {@link State#closing()} held continuously so Exit
   * waits within its bound.
   */
  static void rollBackAndClose(State s, WriteSession ws, Consumer<Boolean> onDone) {
    if (ws == null || ws.laneSession == null) {
      if (ws != null) {
        ws.clearTransaction();
        drainAfterExecute(ws, ended());
      }
      notifyBool(onDone, true);
      return;
    }
    var laneSession = ws.laneSession;
    var connId = ws.connectionId;
    boolean needsRollback = ws.atStake();
    boolean settles = ws.documents && ws.busy();
    int statements = ws.statements.size();
    // The rollbacks that wait for a running write are answered by this teardown, not the write.
    var waiting = List.copyOf(ws.afterExecute);
    ws.afterExecute.clear();
    ws.laneSession = null;
    ws.runningExecute = null;
    ws.runningCommit = false;
    ws.runningRollbacks = 0;
    ws.clearTransaction();
    if (settles) {
      settleAndClose(s, ws, laneSession, onDone);
      return;
    }
    if (!needsRollback || laneSession.lane().broken() || s == null || s.app == null) {
      closeSession(s, connId, laneSession);
      tornDown(waiting, true, ended(), onDone);
      return;
    }
    var live = s.catalog.live(connId);
    String connName = connectionName(s, connId);
    var sql = endSql(s, connId, false);
    var settled = new AtomicBoolean(); // the rollback's answer or the bound, whichever comes first
    s.closing();
    laneSession
        .lane()
        .ask(
            s.app,
            "roll back agent session",
            Lane.Priority.VIEW,
            link -> rollBackBeforeCloseOnLink(link, sql),
            finished -> {
              if (settled.compareAndSet(false, true)) {
                boolean ok = handleCloseRollbackResult(s, connName, live, finished);
                var done = ok && closeRolledBack(s, connName, finished, statements)
                    ? rolledBack(live, finished.portion().messages(), finished.took())
                    : ended();
                closeSession(s, connId, laneSession);
                s.closed();
                tornDown(waiting, ok, done, onDone);
              }
            },
            error -> {
              if (settled.compareAndSet(false, true)) {
                boolean lost = isConnectionLost(error);
                String detail = formatException(live, error, "Rollback failed.");
                s.notice(
                    connName,
                    AgentExecute.ROLLBACK_SQL,
                    "Agent rollback failed: " + detail,
                    !lost,
                    null);
                closeSession(s, connId, laneSession);
                s.closed();
                tornDown(waiting, lost, ended(), onDone);
              }
            });
    s.app.after(TEARDOWN.toSeconds(), () -> {
      if (settled.compareAndSet(false, true)) {
        giveUp(s, connId, connName, laneSession);
        tornDown(waiting, false, null, onDone);
      }
    });
  }

  // A MongoDB write takes effect by itself, so it settles before its lane closes; where it does
  // not within the bound, the lane is given up and the write's outcome is unknown.
  private static void settleAndClose(
      State s, WriteSession ws, CatalogTree.Session laneSession, Consumer<Boolean> onDone) {
    var connId = ws.connectionId;
    if (s == null || s.app == null || laneSession.lane().broken()) {
      closeSession(s, connId, laneSession);
      notifyBool(onDone, true);
      return;
    }
    var settled = new AtomicBoolean();
    Consumer<Boolean> close = ok -> {
      if (settled.compareAndSet(false, true)) {
        closeSession(s, connId, laneSession);
        s.closed();
        notifyBool(onDone, ok);
      }
    };
    s.closing();
    laneSession
        .lane()
        .ask(
            s.app,
            "settle agent write",
            Lane.Priority.VIEW,
            _ -> Boolean.TRUE,
            _ -> close.accept(true),
            _ -> close.accept(true));
    s.app.after(TEARDOWN.toSeconds(), () -> {
      if (!settled.get()) {
        ws.inDoubt = true;
        s.notice(connectionName(s, connId), null, writeInDoubt(), true, null);
        close.accept(false);
      }
    });
  }

  // A MongoDB write whose session ended before the server answered it, or that the teardown gave
  // up, may or may not have taken effect.
  private static boolean unanswered(WriteSession ws, boolean sameLane, boolean noAnswer) {
    return ws.documents && noAnswer && (ws.inDoubt || (!sameLane && ws.laneSession == null));
  }

  // A MongoDB write whose reply the connection lost may have taken effect: its lane goes.
  private static void lostWrite(State s, WriteSession ws, boolean sameLane, boolean lost) {
    if (ws.documents && lost && sameLane) {
      dropWriteLane(s, ws);
    }
  }

  private static boolean noAnswer(Exception error) {
    return !(error instanceof QueryException qe)
        || switch (qe.failure()) {
          case CANCELLED, ABORTED, CONNECTION_LOST -> true;
          default -> false;
        };
  }

  static final String UNCERTAIN_ADVICE =
      "Do not repeat it automatically; inspect the database to see whether it took effect.";

  private static String writeUncertain(boolean lost) {
    String why = lost ? "the connection was lost" : "its session ended";
    return "Whether the write took effect is unknown: " + why + " before the server answered. "
        + UNCERTAIN_ADVICE;
  }

  private static String writeInDoubt() {
    return "An agent's write did not end within "
        + TEARDOWN.toSeconds()
        + " seconds as its session closed, so its connection was given up; whether it took"
        + " effect is unknown.";
  }

  // Only a rollback sent and answered rolled back: a commit ahead of it may have ended the
  // transaction, which its own outcome reports. The user hears of the writes that ended with it.
  private static boolean closeRolledBack(
      State s, String connName, Finished finished, int statements) {
    var portion = finished.portion();
    if (portion == null || AgentExecute.firstFailure(portion) != null) {
      return false;
    }
    if (statements > 0) {
      s.notice(
          connName,
          AgentExecute.ROLLBACK_SQL,
          "An agent's session ended; its open transaction of "
              + counted(statements, "statement")
              + " was rolled back.",
          false,
          null);
    }
    return true;
  }

  private static String counted(long count, String noun) {
    return count + " " + noun + (count == 1 ? "" : "s");
  }

  // A rollback that waited for the write ends as the teardown's, which took its place.
  private static void tornDown(
      List<Consumer<EndRun>> waiting, boolean ok, EndRun done, Consumer<Boolean> onDone) {
    var outcome = ok
        ? done
        : new EndRun(
            McpTools.ToolResult.error(
                "Rolling back the transaction as its write session closed failed; see HooriDB's"
                    + " notices."),
            OUTCOME_FAILED,
            Duration.ZERO,
            false,
            true);
    waiting.forEach(cb -> cb.accept(outcome));
    notifyBool(onDone, ok);
  }

  // What a rollback comes to where no transaction was open to roll back.
  private static EndRun ended() {
    var json = McpProtocol.newObject().put("rolledBack", false).put(FIELD_TRANSACTION, "none");
    return new EndRun(
        McpTools.ToolResult.ok(json), OUTCOME_ROLLED_BACK, Duration.ZERO, true, false);
  }

  // The rollback, queued behind a write that may still run, did not answer within the bound: the
  // lane's closing interrupts what runs and aborts the connection where it does not end.
  private static void giveUp(
      State s, UUID connId, String connName, CatalogTree.Session laneSession) {
    s.notice(
        connName,
        AgentExecute.ROLLBACK_SQL,
        "The end of an agent transaction is in doubt: rolling it back did not end within "
            + TEARDOWN.toSeconds()
            + " seconds, so its connection was given up. The server rolls back what was not"
            + " committed once it notices.",
        true,
        null);
    closeSession(s, connId, laneSession);
    s.closed();
  }

  private static Finished rollBackBeforeCloseOnLink(Servers.Link link, String sql)
      throws QueryException {
    long started = System.nanoTime();
    var before = link.status().transaction();
    if (before == Transaction.NONE) {
      return new Finished(before, null, before, false, elapsed(started));
    }
    return runEndSqlOnLink(link, sql, before, started);
  }

  private static boolean handleCloseRollbackResult(
      State s, String connName, Live live, Finished finished) {
    if (finished.portion() == null) {
      return true;
    }
    postWarnings(
        s, connName, AgentExecute.ROLLBACK_SQL, live, finished.portion().messages());
    var failure = AgentExecute.firstFailure(finished.portion());
    if (failure == null) {
      return true;
    }
    if (finished.connectionLost()) {
      s.notice(
          connName,
          AgentExecute.ROLLBACK_SQL,
          "The connection was lost while rolling back an agent transaction; the server rolls back"
              + " uncommitted work.",
          false,
          null);
      return true;
    }
    String detail = formatFailure(live, failure);
    s.notice(connName, AgentExecute.ROLLBACK_SQL, "Agent rollback failed: " + detail, true, null);
    return false;
  }

  /** Closes a write session's lane immediately without rolling back (e.g. connection lost). */
  static void closeWithoutRollback(State s, WriteSession ws) {
    if (ws == null) {
      return;
    }
    dropWriteLane(s, ws);
    drainAfterExecute(
        ws,
        new EndRun(
            McpTools.ToolResult.error("The connection was lost."),
            OUTCOME_FAILED,
            Duration.ZERO,
            true,
            false));
  }

  private static void dropWriteLane(State s, WriteSession ws) {
    var old = ws.laneSession;
    ws.laneSession = null;
    ws.clearTransaction();
    if (old != null) {
      closeSession(s, ws.connectionId, old);
    }
  }

  private static void closeSession(State s, UUID connectionId, CatalogTree.Session session) {
    if (s != null) {
      s.close(session.lane(), connectionId, session.password(), SESSION_NAME);
    } else {
      session.lane().close();
    }
    Arrays.fill(session.password(), '\0');
  }

  private static Transaction readStatusSafe(Servers.Link link) {
    try {
      return link.status().transaction();
    } catch (QueryException _) {
      return Transaction.UNKNOWN;
    }
  }

  private static void postWarnings(
      State s, String connName, String sql, Live live, List<Message> messages) {
    for (var m : messages) {
      String text = AgentCatalog.safeDetail(live, m.text());
      boolean incomplete = m.code() == AgentExecute.NOT_ROLLED_BACK;
      s.notice(connName, sql, text.isEmpty() ? "Server warning." : text, incomplete, null);
    }
  }

  private static void addWarningsField(
      tools.jackson.databind.node.ObjectNode json, Live live, List<Message> messages) {
    addWarnings(json, warningTexts(live, messages));
  }

  // A statement's warnings, each masked, one withheld still counted.
  private static List<String> warningTexts(Live live, List<Message> messages) {
    return messages.stream()
        .map(m -> AgentCatalog.safeDetail(live, m.text()))
        .map(text -> text.isEmpty() ? "Server warning." : text)
        .toList();
  }

  private static void addWarnings(tools.jackson.databind.node.ObjectNode json, List<String> texts) {
    if (!texts.isEmpty()) {
      var arr = json.putArray(FIELD_WARNINGS);
      texts.forEach(arr::add);
    }
  }

  private static String connectionName(State s, UUID connectionId) {
    var profile = s.profile(connectionId);
    return profile == null ? "Connection" : Agents.safeConnectionName(profile);
  }

  private static boolean isConnectionLost(Exception error) {
    if (error instanceof ConnectionException) {
      return true;
    }
    return error instanceof QueryException qe
        && (qe.failure() == QueryException.Failure.CONNECTION_LOST
            || qe.failure() == QueryException.Failure.ABORTED);
  }

  private static String formatException(Live live, Exception error, String fallback) {
    if (error instanceof ConnectionException ce) {
      return Words.title(ce.failure()) + ".";
    }
    if (error instanceof QueryException qe) {
      return formatQueryException(live, qe);
    }
    return fallback;
  }

  private static String formatFailure(Live live, Failure failure) {
    String detail = AgentCatalog.safeDetail(live, failure.message());
    return switch (failure.kind()) {
      case CONNECTION_LOST -> "The connection was lost.";
      case CANCELLED -> "The statement was cancelled.";
      case TIMEOUT -> detail.isEmpty() ? "The statement timed out." : detail;
      case ACCESS_DENIED -> detail.isEmpty() ? "Access denied." : detail;
      case INVALID -> detail.isEmpty() ? "Invalid statement." : detail;
      case CONSTRAINT, OTHER -> detail.isEmpty() ? "Execution failed." : detail;
    };
  }

  private static String formatQueryException(Live live, QueryException qe) {
    String detail = AgentCatalog.safeDetail(live, qe.detail());
    return switch (qe.failure()) {
      case CONNECTION_LOST, ABORTED -> "The connection was lost.";
      case CANCELLED -> "The statement was cancelled.";
      case ACCESS_DENIED -> detail.isEmpty() ? "Access denied." : detail;
      case NOT_FOUND -> detail.isEmpty() ? "Object not found." : detail;
      case CLAUSE_REFUSED, COLUMNS_CHANGED, OTHER ->
        detail.isEmpty() ? "Execution failed." : detail;
    };
  }

  private static Duration elapsed(long startedNanos) {
    return Duration.ofNanos(Math.max(0L, System.nanoTime() - startedNanos));
  }

  private static String blankToNull(String value) {
    return value == null || value.isEmpty() ? null : value;
  }

  private static void notifyBool(Consumer<Boolean> cb, boolean value) {
    if (cb != null) {
      cb.accept(value);
    }
  }
}
