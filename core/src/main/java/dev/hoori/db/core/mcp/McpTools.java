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

  /** Called when a 2025-11-25 transport session ends (by HTTP DELETE or expiry). */
  void transportSessionEnded(String transportSessionId);

  /** Called when a 2025-11-25 client sends {@code notifications/cancelled}. */
  default void requestCancelled(String transportSessionId, String requestId) {
    // Part 1 has no long-running requests waiting for approval yet.
  }
}
