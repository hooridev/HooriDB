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

  private static ObjectNode target(String session, UUID connection) {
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
    var obj = target(session, connection).put("statement", sql);
    if (database != null) {
      obj.put("database", database);
    }
    return obj.toString();
  }

  static String queryArgs(String session, UUID connection, String sql, Integer maxRows) {
    var obj = target(session, connection).put("statement", sql);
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

  static JsonNode json(McpResponse response) {
    return McpProtocol.readTree(response.body());
  }
}
