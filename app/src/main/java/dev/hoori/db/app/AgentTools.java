package dev.hoori.db.app;

import dev.hoori.db.app.AgentRequest.Transport;
import dev.hoori.db.core.mcp.McpProtocol;
import dev.hoori.db.core.mcp.McpTools;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/** Dispatch every tool on the app thread. Only the server thread may wait for an approval. */
abstract class AgentTools implements McpTools {
  sealed interface Submitted {}

  record Immediate(ToolResult value) implements Submitted {}

  /** A client may stop waiting without withdrawing the operation or another client's wait. */
  record Pending(int requestNumber, CompletableFuture<ToolResult> waitFuture, Runnable release)
      implements Submitted, AutoCloseable {
    Pending(AgentRequest request) {
      this(request.number, request.outcome, null);
    }

    ToolResult pendingResult() {
      String text = "pending (request " + requestNumber + ")";
      var structured =
          McpProtocol.newObject().put("status", "pending").put("request", requestNumber);
      return new ToolResult(text, structured, false);
    }

    @Override
    public void close() {
      if (release != null) {
        release.run();
      }
    }
  }

  private final State state;

  AgentTools(State state) {
    this.state = state;
  }

  abstract <T> T dispatch(Supplier<T> command);

  abstract ToolResult result(Pending pending);

  private void dispatch(Runnable command) {
    dispatch(() -> {
      command.run();
      return null;
    });
  }

  private ToolResult submit(Supplier<Submitted> command) {
    return switch (dispatch(command)) {
      case Immediate(var value) -> value;
      case Pending pending -> {
        try (pending) {
          yield result(pending);
        }
      }
    };
  }

  @Override
  public ToolResult openSession(String client, String transportSessionId) {
    return dispatch(() -> state.agents.handleOpenSession(state, client, transportSessionId));
  }

  @Override
  public ToolResult endSession(String session) {
    return dispatch(() -> state.agents.handleEndSession(state, session));
  }

  @Override
  public ToolResult listConnections() {
    return dispatch(() -> state.agents.handleListConnections(state));
  }

  @Override
  public ToolResult listObjects(
      String session,
      String connection,
      String database,
      String schema,
      String transportSessionId,
      String transportRequestId) {
    return submit(() -> state.agents.submitCatalogRequest(
        state,
        session,
        connection,
        new AgentCatalog.Operation.ListObjects(database, schema),
        new Transport(transportSessionId, transportRequestId)));
  }

  @Override
  public ToolResult describe(
      String session,
      String connection,
      String database,
      String schema,
      String table,
      String transportSessionId,
      String transportRequestId) {
    return submit(() -> state.agents.submitCatalogRequest(
        state,
        session,
        connection,
        new AgentCatalog.Operation.Describe(database, schema, table),
        new Transport(transportSessionId, transportRequestId)));
  }

  @Override
  public ToolResult query(
      String session,
      String connection,
      String database,
      String statement,
      int maxRows,
      String transportSessionId,
      String transportRequestId) {
    return submit(() -> state.agents.submitQueryRequest(
        state,
        session,
        connection,
        database,
        statement,
        maxRows,
        new Transport(transportSessionId, transportRequestId)));
  }

  @Override
  public ToolResult execute(
      String session,
      String connection,
      String database,
      String statement,
      String transportSessionId,
      String transportRequestId) {
    return submit(() -> state.agents.submitExecuteRequest(
        state,
        session,
        connection,
        database,
        statement,
        new Transport(transportSessionId, transportRequestId)));
  }

  @Override
  public ToolResult commit(
      String session, String connection, String transportSessionId, String transportRequestId) {
    return submit(() -> state.agents.submitCommitRequest(
        state, session, connection, new Transport(transportSessionId, transportRequestId)));
  }

  @Override
  public ToolResult rollback(
      String session, String connection, String transportSessionId, String transportRequestId) {
    return submit(() -> state.agents.submitRollbackRequest(
        state, session, connection, new Transport(transportSessionId, transportRequestId)));
  }

  @Override
  public ToolResult awaitApproval(
      String session, int request, String transportSessionId, String transportRequestId) {
    return submit(() -> state.agents.submitAwaitApproval(
        state, session, request, new Transport(transportSessionId, transportRequestId)));
  }

  @Override
  public void transportSessionEnded(String transportSessionId) {
    dispatch(() -> state.agents.handleTransportSessionEnded(state, transportSessionId));
  }

  @Override
  public void requestCancelled(String transportSessionId, String requestId) {
    dispatch(() -> state.agents.handleRequestCancelled(state, transportSessionId, requestId));
  }
}
