package dev.hoori.db.app;

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.hoori.db.core.mcp.McpProtocol;
import dev.hoori.db.core.mcp.McpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/** Calls through the in-process MCP dispatcher and decodes the JSON-RPC response. */
final class AgentCalls {
  static final String POINTER_IS_ERROR = "/result/isError";
  static final String POINTER_TEXT = "/result/content/0/text";
  static final String POINTER_STRUCTURED = "/result/structuredContent";
  static final String POINTER_LEVEL = POINTER_STRUCTURED + "/level";
  static final String POINTER_REQUEST = POINTER_STRUCTURED + "/request";
  static final String POINTER_STATUS = POINTER_STRUCTURED + "/status";

  private AgentCalls() {}

  static ObjectNode target(String session, UUID connection) {
    return McpProtocol.newObject().put("session", session).put("connection", connection.toString());
  }

  static JsonNode call(State s, String tool, String arguments) {
    return json(call2026(s, tool, arguments));
  }

  static String connArgs(String session, UUID id) {
    return target(session, id).toString();
  }

  static String awaitArgs(String session, int request) {
    return McpProtocol.newObject()
        .put("session", session)
        .put("request", request)
        .toString();
  }

  static AgentRequest.Approval approveWaiting(State s, int number) {
    var request = s.agents.waitingRequests().stream()
        .filter(r -> r.number == number)
        .findFirst()
        .orElseThrow();
    s.agents.approve(s, request);
    return request;
  }

  static String executeArgs(String session, UUID connection, String database, String sql) {
    return statement(session, connection, database, sql).toString();
  }

  private static ObjectNode statement(
      String session, UUID connection, String database, String sql) {
    var obj = target(session, connection).put("statement", sql);
    if (database != null) {
      obj.put("database", database);
    }
    return obj;
  }

  static String queryArgs(String session, UUID connection, String sql, Integer maxRows) {
    return queryArgs(session, connection, null, sql, maxRows);
  }

  static String queryArgs(
      String session, UUID connection, String database, String sql, Integer maxRows) {
    var obj = statement(session, connection, database, sql);
    if (maxRows != null) {
      obj.put("max_rows", maxRows);
    }
    return obj.toString();
  }

  static JsonNode awaitCompleted(State s, String session, JsonNode initial) {
    if ("pending".equals(initial.at(POINTER_STATUS).stringValue())) {
      int req = initial.at(POINTER_REQUEST).intValue();
      return call(s, McpProtocol.TOOL_AWAIT_APPROVAL, awaitArgs(session, req));
    }
    return initial;
  }

  static String openSession2026(State s, String client) {
    var res = call2026(
        s,
        McpProtocol.TOOL_OPEN_SESSION,
        McpProtocol.newObject().put("client", client).toString());
    assertEquals(200, res.status());
    return json(res).at(POINTER_STRUCTURED + "/session").stringValue();
  }

  static McpResponse call2026(State s, String tool, String argsJson) {
    var body = """
        {
          "jsonrpc": "2.0",
          "id": 1,
          "method": "tools/call",
          "params": {
            "name": "%s",
            "arguments": %s,
            "_meta": {
              "io.modelcontextprotocol/protocolVersion": "2026-07-28",
              "io.modelcontextprotocol/clientCapabilities": {}
            }
          }
        }""".formatted(tool, argsJson);
    return s.agents.dispatchPost(
        s,
        Map.of(
            McpProtocol.HEADER_PROTOCOL_VERSION, List.of(McpProtocol.VERSION_2026_07_28),
            McpProtocol.HEADER_METHOD, List.of("tools/call"),
            McpProtocol.HEADER_NAME, List.of(tool)),
        body.getBytes(StandardCharsets.UTF_8));
  }

  /** The session transport used by the older MCP revision. */
  static final class Legacy {
    private final State state;
    private final Map<String, List<String>> headers;

    Legacy(State state) {
      this.state = state;
      var response =
          state.agents.dispatchPost(state, Map.of(), """
          {
            "jsonrpc": "2.0",
            "id": 1,
            "method": "initialize",
            "params": { "protocolVersion": "2025-11-25", "capabilities": {} }
          }""".getBytes(StandardCharsets.UTF_8));
      var header = McpProtocol.HEADER_SESSION_ID;
      headers = Map.of(header, List.of(response.headers().get(header)));
    }

    String openSession() {
      return invoke(2, McpProtocol.TOOL_OPEN_SESSION, "{\"client\":\"Legacy\"}")
          .at(POINTER_STRUCTURED + "/session")
          .stringValue();
    }

    JsonNode invoke(int id, String tool, String arguments) {
      var response = post("""
          {
            "jsonrpc": "2.0",
            "id": %d,
            "method": "tools/call",
            "params": { "name": "%s", "arguments": %s }
          }""".formatted(id, tool, arguments));
      assertEquals(200, response.status());
      return json(response);
    }

    void cancel(int id) {
      var response = post("""
          {
            "jsonrpc": "2.0",
            "method": "notifications/cancelled",
            "params": { "requestId": %d }
          }""".formatted(id));
      assertEquals(202, response.status());
    }

    void end() {
      assertEquals(204, state.agents.dispatchDelete(state, headers).status());
    }

    private McpResponse post(String body) {
      return state.agents.dispatchPost(state, headers, body.getBytes(StandardCharsets.UTF_8));
    }
  }

  static JsonNode json(McpResponse response) {
    return McpProtocol.readTree(response.body());
  }
}
