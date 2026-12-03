package dev.hoori.db.app;

import dev.hoori.db.core.connect.ConnectionException;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.data.Field;
import dev.hoori.db.core.document.Lexer;
import dev.hoori.db.core.document.Script;
import dev.hoori.db.core.document.Shell;
import dev.hoori.db.core.document.SyntaxException;
import dev.hoori.db.core.execution.Failure;
import dev.hoori.db.core.mcp.AgentQuery;
import dev.hoori.db.core.mcp.McpTools;
import dev.hoori.db.core.query.QueryException;
import dev.hoori.db.core.sql.EveryRow;
import dev.hoori.db.core.sql.ReadWrite;
import dev.hoori.db.core.sql.Secrets;
import dev.hoori.db.core.sql.TransactionControl;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * Runs SQL {@code query} calls for AI agents on read-only lanes owned by each agent session,
 * manages those lanes' bounded closing, masks statement passwords, and collects classifier warnings
 * for approval cards.
 */
final class AgentQueries {

  private static final String SESSION_NAME = "the agent's read session";
  // The key of the lane that switches databases; no database is named with a NUL.
  private static final String SWITCHING = "\0switching";
  private static final String OUTCOME_FAILED = "Failed";
  private static final String OUTCOME_CANCELLED = "Cancelled";
  private static final String QUERY_FAILED = "Query failed.";
  private static final String NOT_CONNECTED = "The connection is not connected.";
  private static final Pattern QUOTES = Pattern.compile("(^[\"'`])|([\"'`]$)");

  private AgentQueries() {}

  /** Key for an agent session's read lane: per database on PostgreSQL, empty string elsewhere. */
  record LaneKey(UUID connectionId, String database) {}

  /** Outcome of running one agent SQL query, ready for MCP response and session action history. */
  record QueryRun(
      McpTools.ToolResult result,
      String outcomeLabel,
      List<Field> fields,
      List<List<Object>> rows,
      int rowCount,
      boolean truncated,
      Duration duration) {

    static QueryRun failed(String message, String outcomeLabel, Duration duration) {
      return new QueryRun(
          McpTools.ToolResult.error(message), outcomeLabel, null, null, -1, false, duration);
    }
  }

  /**
   * Masks SQL passwords, MongoDB {@code secretFields}, and any occurrence of the connection's
   * password before UI or history.
   */
  static String maskStatement(
      State s, UUID connectionId, Provider provider, String statement, Script.Parsed parsed) {
    String masked = parsed != null
        ? maskDocumentStatement(parsed, provider)
        : Secrets.masked(statement, provider);
    var live = s.catalog.live(connectionId);
    if (live != null && live.password != null && Probe.contains(masked, live.password)) {
      return Recorded.WITHHELD;
    }
    return masked;
  }

  /**
   * A MongoDB statement read once, when the agent asks, so that its card and its run share one
   * command, generated {@code _id}s included; null for SQL.
   */
  static Script.Parsed parsed(Provider provider, String statement) {
    return provider.keepsDocuments() ? Script.Parsed.of(statement) : null;
  }

  /**
   * The database a MongoDB statement names for itself, as {@code db.getSiblingDB(…)} or {@code
   * db.adminCommand(…)} do, where it runs whatever the tool's database; null where it names none.
   */
  static String namedDatabase(Script.Parsed parsed) {
    return parsed == null || parsed.request() == null ? null : parsed.request().database();
  }

  // The text may hold a secret the command dropped, as one a duplicate field overwrote: where it
  // names a secret field, the command shows masked, or nothing shows where there is none.
  private static String maskDocumentStatement(Script.Parsed parsed, Provider provider) {
    var dialect = provider.documents();
    var secrets = dialect.secretFields();
    String text = parsed.statement();
    boolean named = namesSecret(text, secrets);
    // A secret's name as a value, as $setField's field: "pwd", leaves its value under another key.
    if (named && namesSecretAsValue(text, secrets)) {
      return Recorded.WITHHELD;
    }
    var cmd = parsed.request() == null ? null : parsed.request().command();
    if (cmd != null && (named || !cmd.masked(secrets, "a").equals(cmd.masked(secrets, "b")))) {
      return dialect.shown(cmd);
    }
    return named ? Recorded.WITHHELD : parsed.statement();
  }

  private static boolean namesSecret(String text, Set<String> secrets) {
    for (var token : Lexer.tokens(text)) {
      String word = text.substring(token.start(), token.end());
      String name = switch (token.kind()) {
        case NAME -> word;
        case STRING -> decoded(word);
        default -> null;
      };
      if (name != null && secrets.contains(name)) {
        return true;
      }
    }
    return false;
  }

  private static boolean namesSecretAsValue(String text, Set<String> secrets) {
    for (var token : Lexer.tokens(text)) {
      if (token.kind() == Lexer.Kind.STRING
          && secrets.contains(decoded(text.substring(token.start(), token.end())))
          && !text.substring(token.end()).stripLeading().startsWith(":")) {
        return true;
      }
    }
    return false;
  }

  // A name in quotes as the shell reads it, escapes decoded, as "p\x77d" is pwd.
  private static String decoded(String word) {
    try {
      return Shell.parse(word) instanceof String text ? text : null;
    } catch (SyntaxException _) {
      return QUOTES.matcher(word).replaceAll("");
    }
  }

  /** Warnings produced by core's SQL classifiers for an approval card. */
  static List<String> warnings(String statement, Provider provider) {
    if (provider.keepsDocuments()) {
      return List.of();
    }
    var list = new ArrayList<String>();
    var every = EveryRow.of(statement, provider);
    if (every.isPresent()) {
      list.add(every.get().verb() + " without WHERE may affect every row.");
    }
    if (TransactionControl.commits(statement, provider)) {
      list.add("This statement commits implicitly.");
    }
    if (TransactionControl.in(statement, provider)) {
      list.add("This statement controls transactions.");
    }
    if (TransactionControl.mayEndUnseen(statement, provider)) {
      list.add("This statement may end a transaction unseen.");
    }
    if (ReadWrite.in(statement, provider)) {
      list.add("Mentions changing read-only mode; will be refused unsent on a read-only session.");
    }
    return List.copyOf(list);
  }

  /**
   * Runs one validated SQL {@code query} on the agent session's own read-only lane for the target
   * connection (and database on providers with a connection per database). Returns the cancellable
   * {@link Lane.Asked}, or {@code null} if {@code onDone} was called immediately.
   */
  static Lane.Asked run(
      State s,
      Map<LaneKey, CatalogTree.Session> readLanes,
      UUID connectionId,
      String requestedDatabase,
      String statement,
      Script.Parsed parsed,
      int maxRows,
      Consumer<QueryRun> onDone) {
    var live = s.catalog.live(connectionId);
    if (live == null || !(live.phase instanceof Live.Connected connected)) {
      onDone.accept(QueryRun.failed(NOT_CONNECTED, OUTCOME_FAILED, Duration.ZERO));
      return null;
    }
    String reqDb = blankToNull(requestedDatabase);
    boolean perDb = connected.database() != null;
    String openDb = "";
    if (perDb) {
      openDb = reqDb != null ? reqDb : connected.database();
    }
    String useDb = perDb ? null : resolveSwitchDatabase(reqDb, live.profile.database());
    var key = keyFor(connectionId, openDb, useDb);
    var session = acquireLane(s, readLanes, key, openDb);
    if (session == null) {
      onDone.accept(QueryRun.failed(NOT_CONNECTED, OUTCOME_FAILED, Duration.ZERO));
      return null;
    }
    return session
        .lane()
        .ask(
            s.app,
            "agent query",
            Lane.Priority.VIEW,
            link -> {
              if (useDb != null) {
                link.use(useDb);
              }
              return parsed != null
                  ? link.agentQuery(parsed, maxRows)
                  : link.agentQuery(statement, maxRows);
            },
            outcome -> onOutcome(s, readLanes, key, live, outcome, onDone),
            error -> onError(s, readLanes, key, live, error, onDone));
  }

  /**
   * The lane a query takes: per database where the server needs a connection per database; else
   * one that switches to the database asked for, and one, never switched, for calls without one.
   */
  static LaneKey keyFor(State s, UUID connectionId, String requestedDatabase) {
    var live = s.catalog.live(connectionId);
    if (live == null || !(live.phase instanceof Live.Connected connected)) {
      return null;
    }
    String reqDb = blankToNull(requestedDatabase);
    if (connected.database() != null) {
      return keyFor(connectionId, reqDb != null ? reqDb : connected.database(), null);
    }
    return keyFor(connectionId, "", resolveSwitchDatabase(reqDb, live.profile.database()));
  }

  private static LaneKey keyFor(UUID connectionId, String openDb, String useDb) {
    return new LaneKey(connectionId, useDb == null ? openDb : SWITCHING);
  }

  private static String resolveSwitchDatabase(String requested, String profileDb) {
    if (requested != null) {
      return requested;
    }
    return profileDb == null || profileDb.isEmpty() ? null : profileDb;
  }

  private static CatalogTree.Session acquireLane(
      State s, Map<LaneKey, CatalogTree.Session> readLanes, LaneKey key, String openDb) {
    var existing = readLanes.get(key);
    if (existing != null && !existing.lane().broken()) {
      return existing;
    }
    if (existing != null) {
      readLanes.remove(key);
      closeSession(s, key.connectionId(), existing);
    }
    var fresh = s.catalog.agentSession(s, key.connectionId(), openDb, true);
    if (fresh != null) {
      readLanes.put(key, fresh);
    }
    return fresh;
  }

  private static void onOutcome(
      State s,
      Map<LaneKey, CatalogTree.Session> readLanes,
      LaneKey key,
      Live live,
      AgentQuery.Outcome outcome,
      Consumer<QueryRun> onDone) {
    if (outcome.connectionLost()) {
      closeLane(s, readLanes, key);
      if (outcome instanceof AgentQuery.Outcome.Rows) {
        String note = live.profile.provider().keepsDocuments()
            ? "An agent's read session lost its connection while closing its cursor and was"
                + " closed."
            : "An agent's read session could not roll back after its query and was closed.";
        s.notice(live.profile.name(), null, note, true, null);
      }
    }
    switch (outcome) {
      case AgentQuery.Outcome.Refused(var msg) ->
        onDone.accept(QueryRun.failed(msg, "Refused", Duration.ZERO));
      case AgentQuery.Outcome.Rows(
          var fields,
          var rows,
          var json,
          var truncated,
          var _,
          var _,
          var took,
          var _) -> {
        String label = truncated ? "Truncated" : "OK";
        onDone.accept(new QueryRun(
            McpTools.ToolResult.ok(json), label, fields, rows, rows.size(), truncated, took));
      }
      case AgentQuery.Outcome.Failed(var failure, var took, var _) -> {
        String label =
            failure.kind() == Failure.Kind.CANCELLED ? OUTCOME_CANCELLED : OUTCOME_FAILED;
        onDone.accept(QueryRun.failed(formatFailure(live, failure), label, took));
      }
    }
  }

  private static void onError(
      State s,
      Map<LaneKey, CatalogTree.Session> readLanes,
      LaneKey key,
      Live live,
      Exception error,
      Consumer<QueryRun> onDone) {
    if (error instanceof ConnectionException ce) {
      closeLane(s, readLanes, key);
      onDone.accept(
          QueryRun.failed(Words.title(ce.failure()) + ".", OUTCOME_FAILED, Duration.ZERO));
      return;
    }
    if (error instanceof QueryException qe) {
      if (qe.failure() == QueryException.Failure.CONNECTION_LOST
          || qe.failure() == QueryException.Failure.ABORTED) {
        closeLane(s, readLanes, key);
      }
      String label =
          qe.failure() == QueryException.Failure.CANCELLED ? OUTCOME_CANCELLED : OUTCOME_FAILED;
      onDone.accept(QueryRun.failed(formatQueryException(live, qe), label, Duration.ZERO));
      return;
    }
    onDone.accept(QueryRun.failed(QUERY_FAILED, OUTCOME_FAILED, Duration.ZERO));
  }

  /** Closes and removes one read lane (e.g. after a failed rollback or lost connection). */
  static void closeLane(State s, Map<LaneKey, CatalogTree.Session> readLanes, LaneKey key) {
    var removed = readLanes.remove(key);
    if (removed != null) {
      closeSession(s, key.connectionId(), removed);
    }
  }

  /** Closes and removes every read lane of one connection in a session (on revoke/disconnect). */
  static void closeForConnection(
      State s, Map<LaneKey, CatalogTree.Session> readLanes, UUID connectionId) {
    var keys = readLanes.keySet().stream()
        .filter(k -> connectionId.equals(k.connectionId()))
        .toList();
    for (var key : keys) {
      closeLane(s, readLanes, key);
    }
  }

  /** Closes and removes every read lane of a session (on session end, server off, or Exit). */
  static void closeAll(State s, Map<LaneKey, CatalogTree.Session> readLanes) {
    var entries = List.copyOf(readLanes.entrySet());
    readLanes.clear();
    for (var entry : entries) {
      closeSession(s, entry.getKey().connectionId(), entry.getValue());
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

  private static String formatFailure(Live live, Failure failure) {
    String detail = AgentCatalog.safeDetail(live, failure.message());
    return switch (failure.kind()) {
      case CONNECTION_LOST -> "The connection was lost.";
      case CANCELLED -> "The query was cancelled.";
      case TIMEOUT -> detail.isEmpty() ? "The query timed out." : detail;
      case ACCESS_DENIED -> detail.isEmpty() ? "Access denied." : detail;
      case INVALID -> detail.isEmpty() ? "Invalid query." : detail;
      case CONSTRAINT, OTHER -> detail.isEmpty() ? QUERY_FAILED : detail;
    };
  }

  private static String formatQueryException(Live live, QueryException qe) {
    String detail = AgentCatalog.safeDetail(live, qe.detail());
    return switch (qe.failure()) {
      case CONNECTION_LOST, ABORTED -> "The connection was lost.";
      case CANCELLED -> "The query was cancelled.";
      case ACCESS_DENIED -> detail.isEmpty() ? "Access denied." : detail;
      case NOT_FOUND -> detail.isEmpty() ? "Object not found." : detail;
      case CLAUSE_REFUSED, COLUMNS_CHANGED, OTHER -> detail.isEmpty() ? QUERY_FAILED : detail;
    };
  }

  private static String blankToNull(String value) {
    return value == null || value.isEmpty() ? null : value;
  }
}
