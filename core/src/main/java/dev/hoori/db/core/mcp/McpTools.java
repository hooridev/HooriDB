package dev.hoori.db.core.mcp;

import java.util.Objects;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The app-facing operations that {@link McpProtocol} delegates tool calls and transport session
 * lifecycle events to.
 */
public interface McpTools {

  /** The outcome of a tool call: text content, optional structured JSON, and whether it failed. */
  record ToolResult(String text, ObjectNode structured, boolean isError) {

    private static final JsonMapper COMPACT = JsonMapper.builder().build();

    public ToolResult {
      Objects.requireNonNull(text, "text");
    }

    /** A successful tool call returning structured JSON (and the same JSON as text content). */
    public static ToolResult ok(ObjectNode structured) {
      Objects.requireNonNull(structured, "structured");
      return new ToolResult(COMPACT.writeValueAsString(structured), structured, false);
    }

    /** A tool execution error reported inside the tool result with {@code isError: true}. */
    public static ToolResult error(String message) {
      return new ToolResult(Objects.requireNonNull(message, "message"), null, true);
    }
  }

  /**
   * Opens a new agent session and returns its handle in {@code {"session": "<handle>"}}.
   *
   * @param client the client name from tool arguments or protocol metadata, or {@code null}
   * @param transportSessionId the 2025-11-25 {@code Mcp-Session-Id}, or {@code null} under
   *     2026-07-28
   */
  ToolResult openSession(String client, String transportSessionId);

  /** Ends an open agent session by its handle. */
  ToolResult endSession(String session);

  /** Lists the connections exposed to agents (without host, port, user or password). */
  ToolResult listConnections();

  /**
   * Lists databases, schemas, or tables and views of a connection. The first request for a
   * connection in an agent session asks the user to approve using it.
   */
  ToolResult listObjects(
      String session,
      String connection,
      String database,
      String schema,
      String transportSessionId,
      String transportRequestId);

  /**
   * Describes a table or view: columns (type, nullable, primary key position), foreign keys, and
   * indexes. The first request for a connection in an agent session asks the user to approve using
   * it.
   */
  ToolResult describe(
      String session,
      String connection,
      String database,
      String schema,
      String table,
      String transportSessionId,
      String transportRequestId);

  /**
   * Runs one plain-read SQL statement on a read-only session of the agent session's own, wrapped
   * in a transaction rolled back at its end. Asks the user for approval unless the session holds a
   * read grant for the connection.
   */
  ToolResult query(
      String session,
      String connection,
      String database,
      String statement,
      int maxRows,
      String transportSessionId,
      String transportRequestId);

  /**
   * Waits for or retrieves the outcome of a pending or completed request in the given session. A
   * completed request, among those the session still keeps, returns the same outcome and is never
   * run a second time.
   */
  ToolResult awaitApproval(
      String session, int request, String transportSessionId, String transportRequestId);

  /** Called when a 2025-11-25 transport session ends (by HTTP DELETE or expiry). */
  void transportSessionEnded(String transportSessionId);

  /** Called when a 2025-11-25 client sends {@code notifications/cancelled}. */
  void requestCancelled(String transportSessionId, String requestId);
}
