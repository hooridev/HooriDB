package dev.hoori.db.app;

import dev.hoori.db.app.AgentRequest.RequestState;
import dev.hoori.db.core.mcp.McpTools;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** One open agent session, independent of the MCP transport revision. */
final class AgentSession {
  static final int KEPT_REQUESTS = 50;
  final int number;
  final String handle;
  final String client;
  // The 2025-11-25 transport that last used its handle, whose end ends it.
  String transportSessionId;
  final Instant openedAt;
  Instant lastActivity;
  int activity;
  final Set<UUID> approvedConnections = new LinkedHashSet<>();
  // Connections whose YOLO ran a query of the session unasked: shown with it, but no consent to
  // its catalog, whose first list_objects or describe still asks.
  final Set<UUID> yoloConnections = new LinkedHashSet<>();
  final Set<UUID> readGrants = new LinkedHashSet<>();
  final Map<AgentQueries.LaneKey, CatalogTree.Session> readLanes = new LinkedHashMap<>();
  final Map<UUID, AgentWrites.WriteSession> writes = new LinkedHashMap<>();
  final AgentHistory history = new AgentHistory();
  AgentRequest.Approval activeRequest;
  // Its last requests, for await_approval; older outcomes are let go, so memory stays bounded.
  // Unfinished ones stay addressable, and one waiting at the head does not stop the trimming.
  private final Map<Integer, AgentRequest> requests = new LinkedHashMap<>();

  void remember(AgentRequest request) {
    requests.put(request.number, request);
    trimRequests();
  }

  AgentRequest request(int number) {
    return requests.get(number);
  }

  void finish(AgentRequest request, McpTools.ToolResult result) {
    request.state = RequestState.DONE;
    if (request instanceof AgentRequest.Approval approval) {
      approval.runningRead = null;
    }
    if (request instanceof AgentRequest.Execute execute) {
      execute.runningWrite = null;
    }
    if (activeRequest == request) {
      activeRequest = null;
    }
    request.outcome.complete(result);
    trimRequests();
  }

  // Revoking access discards results the agent has not fetched. Keep failures and write outcomes.
  void forgetReads(UUID connectionId) {
    requests
        .values()
        .removeIf(request -> connectionId.equals(request.connectionId)
            && request.reads()
            && request.outcome.isDone()
            && !request.outcome.join().isError());
  }

  void clearResults() {
    history.clear();
    requests.clear(); // Scheduled timers may still hold the session.
  }

  private void trimRequests() {
    var it = requests.values().iterator();
    while (requests.size() > KEPT_REQUESTS && it.hasNext()) {
      if (it.next().state == RequestState.DONE) {
        it.remove();
      }
    }
  }

  AgentSession(int number, String handle, String client, String transportSessionId, Instant now) {
    this.number = number;
    this.handle = handle;
    this.client = client;
    this.transportSessionId = transportSessionId;
    this.openedAt = now;
    this.lastActivity = now;
  }

  AgentWrites.WriteSession writeSession(UUID connectionId) {
    return writes.get(connectionId);
  }

  AgentWrites.WriteSession writeSessionOrCreate(UUID connectionId, boolean documents) {
    return writes.computeIfAbsent(connectionId, id -> new AgentWrites.WriteSession(id, documents));
  }

  boolean hasTransactionAtStake() {
    for (var ws : writes.values()) {
      if (ws.atStake()) {
        return true;
      }
    }
    return false;
  }

  boolean hasTransactionAtStake(UUID connectionId) {
    var ws = writes.get(connectionId);
    return ws != null && ws.atStake();
  }

  int openTransactionCount() {
    int n = 0;
    for (var ws : writes.values()) {
      if (ws.atStake()) {
        n++;
      }
    }
    return n;
  }
}
