package dev.hoori.db.app;

import dev.hoori.db.app.AgentRequest.RequestState;
import dev.hoori.db.core.mcp.McpTools;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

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
  // Keep the result available to await_approval without retaining a completed editor and input.
  private final Map<Integer, Reply> replies = new LinkedHashMap<>();

  private static final class Reply {
    final UUID connection;
    final boolean read;
    final CompletableFuture<McpTools.ToolResult> outcome;
    AgentRequest pending;

    Reply(AgentRequest request) {
      connection = request.connectionId;
      read = request.reads();
      outcome = request.outcome;
      pending = request;
    }
  }

  void remember(AgentRequest request) {
    replies.put(request.number, new Reply(request));
    trimReplies();
  }

  AgentRequest pending(int number) {
    var reply = replies.get(number);
    return reply == null ? null : reply.pending;
  }

  CompletableFuture<McpTools.ToolResult> outcome(int number) {
    var reply = replies.get(number);
    return reply == null ? null : reply.outcome;
  }

  void finish(AgentRequest request, McpTools.ToolResult result) {
    request.state = RequestState.DONE;
    var reply = replies.get(request.number);
    if (reply != null) {
      reply.pending = null;
    }
    if (activeRequest == request) {
      activeRequest = null;
    }
    request.outcome.complete(result);
    trimReplies();
  }

  // Revoking access discards results the agent has not fetched. Keep failures and write outcomes.
  void forgetReads(UUID connectionId) {
    replies
        .values()
        .removeIf(reply -> connectionId.equals(reply.connection)
            && reply.read
            && reply.outcome.isDone()
            && !reply.outcome.join().isError());
  }

  void clearResults() {
    history.clear();
    replies.clear(); // Scheduled timers may still hold the session.
  }

  private void trimReplies() {
    var it = replies.values().iterator();
    while (replies.size() > KEPT_REQUESTS && it.hasNext()) {
      if (it.next().pending == null) {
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
