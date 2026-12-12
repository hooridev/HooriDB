package dev.hoori.db.app;

import dev.hoori.db.core.execution.Failure;
import dev.hoori.db.core.mcp.AgentQuery;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Runs agent queries, reuses their read-only lanes and closes the lanes on cancellation or loss.
 */
final class AgentQueries {

  private static final String SESSION_NAME = "the agent's read session";
  // The key of the lane that switches databases; no database is named with a NUL.
  private static final String SWITCHING = "\0switching";

  private AgentQueries() {}

  /** Key for an agent session's read lane: per database on PostgreSQL, empty string elsewhere. */
  record LaneKey(UUID connectionId, String database) {}

  record Running(LaneKey key, Lane.Asked call) {}

  /**
   * Runs one validated {@code query} on the agent session's own read-only lane for the target
   * connection (and database on providers with a connection per database). Returns the cancellable
   * {@link Running}, or {@code null} if {@code onDone} was called immediately.
   */
  static Running run(
      State s,
      Map<LaneKey, CatalogTree.Session> readLanes,
      UUID connectionId,
      String requestedDatabase,
      AgentStatement statement,
      int maxRows,
      Consumer<AgentRun> onDone) {
    var live = s.catalog.live(connectionId);
    if (live == null || !(live.phase instanceof Live.Connected connected)) {
      onDone.accept(AgentRun.notConnected());
      return null;
    }
    String reqDb = AgentCatalog.optionalName(requestedDatabase);
    boolean perDb = connected.database() != null;
    String openDb = "";
    if (perDb) {
      openDb = reqDb != null ? reqDb : connected.database();
    }
    String useDb = perDb ? null : resolveSwitchDatabase(reqDb, live.profile.database());
    var key = keyFor(connectionId, openDb, useDb);
    var session = acquireLane(s, readLanes, key, openDb);
    if (session == null) {
      onDone.accept(AgentRun.notConnected());
      return null;
    }
    var call = session
        .lane()
        .ask(
            s.app,
            "agent query",
            Lane.Priority.VIEW,
            link -> {
              if (useDb != null) {
                link.use(useDb);
              }
              if (statement.parsed != null) {
                return link.agentQuery(statement.parsed, maxRows);
              }
              return link.agentQuery(statement.text, maxRows);
            },
            outcome -> onOutcome(s, readLanes, key, live, outcome, onDone),
            error -> onError(s, readLanes, key, live, error, onDone));
    return new Running(key, call);
  }

  // Per database where the server requires it. Else separate switching and default lanes.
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
      Consumer<AgentRun> onDone) {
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
        onDone.accept(AgentRun.failed(msg, AgentHistory.REFUSED, Duration.ZERO));
      case AgentQuery.Outcome.Rows rows ->
        onDone.accept(AgentRun.rows(
            rows.json(), rows.fields(), rows.rows(), rows.truncated(), rows.took(), List.of()));
      case AgentQuery.Outcome.Failed failed -> {
        var failure = failed.failure();
        String label =
            failure.kind() == Failure.Kind.CANCELLED ? AgentHistory.CANCELLED : AgentHistory.FAILED;
        onDone.accept(
            AgentRun.failed(AgentErrors.QUERY.message(live, failure), label, failed.took()));
      }
    }
  }

  private static void onError(
      State s,
      Map<LaneKey, CatalogTree.Session> readLanes,
      LaneKey key,
      Live live,
      Exception error,
      Consumer<AgentRun> onDone) {
    if (Lane.disconnected(error)) {
      closeLane(s, readLanes, key);
    }
    onDone.accept(AgentErrors.QUERY.failed(live, error));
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
}
