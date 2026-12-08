package dev.hoori.db.core.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * End-to-end tests of {@link McpServer} and {@link McpProtocol} over a real loopback socket on a
 * free port with {@link java.net.http.HttpClient}, covering both {@code 2025-11-25} and stateless
 * {@code 2026-07-28}.
 */
class McpServerTest {

  private static final String TOKEN = "a".repeat(64);
  private static final String JSON_TYPE = "application/json";
  private static final String METHOD_SKILLS_LIST = "skills/list";
  private static final String METHOD_SKILLS_GET = "skills/get";
  private static final String METHOD_RESOURCES_LIST = "resources/list";
  private static final String METHOD_RESOURCES_READ = "resources/read";
  private static final String PATH_RESULT_TYPE = "/result/resultType";
  private static final String PATH_ERROR_CODE = "/error/code";
  private static final String MIME_MARKDOWN = "text/markdown";
  private static final String SKILL_ROOT_URI = "skill://hooridb";
  private static final HttpClient CLIENT = HttpClient.newHttpClient();

  private static final class MutableClock extends Clock {
    private volatile Instant now;

    MutableClock(Instant start) {
      this.now = start;
    }

    void advance(Duration delta) {
      now = now.plus(delta);
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return now;
    }
  }

  private static final class FakeTools implements McpTools {
    final Map<String, String> sessions = new ConcurrentHashMap<>();
    final Map<String, String> sessionTransports = new ConcurrentHashMap<>();
    final List<String> endedTransports = new ArrayList<>();
    final List<String> cancelledRequests = new ArrayList<>();
    volatile String credential; // what McpServer.credential() gave the last list_connections
    volatile String connectionName = "shop-prod"; // list_connections's, as long as a test needs
    // Where set, open_session counts down the first and waits for the second before it opens,
    // as a posted open queued behind other work on the app thread.
    volatile CountDownLatch openEntered;
    volatile CountDownLatch openRelease;
    private final AtomicInteger seq = new AtomicInteger();

    @Override
    public ToolResult openSession(String client, String transportSessionId) {
      if (openRelease != null) {
        openEntered.countDown();
        try {
          if (!openRelease.await(30, TimeUnit.SECONDS)) {
            throw new IllegalStateException("The open_session gate stayed shut");
          }
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new IllegalStateException("The open_session gate was interrupted", e);
        }
      }
      var handle = "sess-" + seq.incrementAndGet();
      sessions.put(handle, client == null ? "Unknown" : client);
      if (transportSessionId != null) {
        sessionTransports.put(handle, transportSessionId);
      }
      return ToolResult.ok(McpProtocol.newObject().put("session", handle));
    }

    @Override
    public ToolResult endSession(String session) {
      if (sessions.remove(session) == null) {
        return ToolResult.error("Unknown or expired session.");
      }
      sessionTransports.remove(session);
      return ToolResult.ok(McpProtocol.newObject().put("ended", true));
    }

    @Override
    public ToolResult listConnections() {
      credential = McpServer.credential();
      var root = McpProtocol.newObject();
      root.putArray("connections")
          .addObject()
          .put("id", "00000000-0000-0000-0000-000000000001")
          .put("name", connectionName)
          .put("provider", "postgresql")
          .put("access", "read_only")
          .put("connected", true);
      return ToolResult.ok(root);
    }

    @Override
    public ToolResult listObjects(
        String session,
        String connection,
        String database,
        String schema,
        String transportSessionId,
        String transportRequestId) {
      var obj = McpProtocol.newObject()
          .put("session", session)
          .put("connection", connection)
          .put("requestId", transportRequestId);
      if (database != null) {
        obj.put("database", database);
      }
      if (schema != null) {
        obj.put("schema", schema);
      }
      return ToolResult.ok(obj);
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
      var obj = McpProtocol.newObject()
          .put("session", session)
          .put("connection", connection)
          .put("database", database)
          .put("table", table)
          .put("requestId", transportRequestId);
      if (schema != null) {
        obj.put("schema", schema);
      }
      return ToolResult.ok(obj);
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
      var obj = McpProtocol.newObject()
          .put("session", session)
          .put("connection", connection)
          .put("statement", statement)
          .put("maxRows", maxRows)
          .put("requestId", transportRequestId);
      if (database != null) {
        obj.put("database", database);
      }
      return ToolResult.ok(obj);
    }

    @Override
    public ToolResult execute(
        String session,
        String connection,
        String database,
        String statement,
        String transportSessionId,
        String transportRequestId) {
      var obj = McpProtocol.newObject()
          .put("session", session)
          .put("connection", connection)
          .put("statement", statement)
          .put("requestId", transportRequestId);
      if (database != null) {
        obj.put("database", database);
      }
      return ToolResult.ok(obj);
    }

    @Override
    public ToolResult commit(
        String session, String connection, String transportSessionId, String transportRequestId) {
      return ToolResult.ok(McpProtocol.newObject()
          .put("session", session)
          .put("connection", connection)
          .put("action", "commit")
          .put("requestId", transportRequestId));
    }

    @Override
    public ToolResult rollback(
        String session, String connection, String transportSessionId, String transportRequestId) {
      return ToolResult.ok(McpProtocol.newObject()
          .put("session", session)
          .put("connection", connection)
          .put("action", "rollback")
          .put("requestId", transportRequestId));
    }

    @Override
    public ToolResult awaitApproval(
        String session, int request, String transportSessionId, String transportRequestId) {
      return ToolResult.ok(McpProtocol.newObject()
          .put("session", session)
          .put("request", request)
          .put("requestId", transportRequestId));
    }

    @Override
    public void transportSessionEnded(String transportSessionId) {
      endedTransports.add(transportSessionId);
      sessionTransports.entrySet().removeIf(e -> {
        if (transportSessionId.equals(e.getValue())) {
          sessions.remove(e.getKey());
          return true;
        }
        return false;
      });
    }

    @Override
    public void requestCancelled(String transportSessionId, String requestId) {
      cancelledRequests.add(transportSessionId + ":" + requestId);
    }
  }

  @Test
  void revision20251125LifecycleToolsCancellationDeleteAndExpiry() throws Exception {
    var clock = new MutableClock(Instant.parse("2026-06-01T10:00:00Z"));
    var tools = new FakeTools();
    var protocol = new McpProtocol("0.1.0", tools, clock, Duration.ofMinutes(10));
    try (var server = McpServer.start(0, () -> TOKEN, protocol)) {
      var uri = uri(server.port());

      // 1. Initialize negotiates 2025-11-25 and returns Mcp-Session-Id.
      var initRes = post(uri, Map.of(), """
          {
            "jsonrpc": "2.0",
            "id": 1,
            "method": "initialize",
            "params": {
              "protocolVersion": "2025-11-25",
              "capabilities": {},
              "clientInfo": { "name": "TestClient", "version": "1.0" }
            }
          }""");
      assertEquals(200, initRes.statusCode());
      var sessionId =
          initRes.headers().firstValue(McpProtocol.HEADER_SESSION_ID).orElse(null);
      assertNotNull(sessionId);
      var initJson = json(initRes);
      assertEquals("2025-11-25", initJson.at("/result/protocolVersion").stringValue());
      assertEquals("HooriDB", initJson.at("/result/serverInfo/name").stringValue());
      assertFalse(initJson.at("/result").has("resultType"), "no resultType in 2025-11-25");

      // Version negotiation with older version returns 2025-11-25.
      var olderInit = post(uri, Map.of(), """
          {
            "jsonrpc": "2.0",
            "id": 2,
            "method": "initialize",
            "params": { "protocolVersion": "2025-03-26", "capabilities": {} }
          }""");
      assertEquals(200, olderInit.statusCode());
      assertEquals("2025-11-25", json(olderInit).at("/result/protocolVersion").stringValue());
      var secondTransportId =
          olderInit.headers().firstValue(McpProtocol.HEADER_SESSION_ID).orElseThrow();

      var headers = Map.of(
          McpProtocol.HEADER_SESSION_ID,
          sessionId,
          McpProtocol.HEADER_PROTOCOL_VERSION,
          "2025-11-25");

      // 2. notifications/initialized returns 202 with empty body.
      var notif = post(uri, headers, """
          { "jsonrpc": "2.0", "method": "notifications/initialized" }""");
      assertEquals(202, notif.statusCode());
      assertEquals("", notif.body());

      // 3. ping succeeds.
      var ping = post(uri, headers, """
          { "jsonrpc": "2.0", "id": "p1", "method": "ping" }""");
      assertEquals(200, ping.statusCode());
      assertTrue(json(ping).at("/result").isObject());

      // 4. notifications/cancelled returns 202 and notifies tools.
      var cancel = post(uri, headers, """
          { "jsonrpc": "2.0", "method": "notifications/cancelled", "params": { "requestId": 99 } }""");
      assertEquals(202, cancel.statusCode());
      assertEquals(List.of(sessionId + ":99"), tools.cancelledRequests);

      // 5. tools/list returns the tools built so far.
      var list = post(uri, headers, """
          { "jsonrpc": "2.0", "id": 3, "method": "tools/list", "params": {} }""");
      assertEquals(200, list.statusCode());
      assertEquals(
          List.of(
              "open_session",
              "end_session",
              "list_connections",
              "list_objects",
              "describe",
              "query",
              "execute",
              "commit",
              "rollback",
              "await_approval"),
          toolNames(json(list).at("/result/tools")));
      var listText = list.body();
      assertTrue(listText.contains("MongoDB"), "tool descriptions must mention MongoDB");
      assertTrue(
          listText.contains("Relaxed Extended JSON"),
          "tool descriptions must mention Relaxed Extended JSON");

      // 6. open_session uses fallback clientInfo name when client arg omitted.
      var opened = post(uri, headers, """
          {
            "jsonrpc": "2.0",
            "id": 4,
            "method": "tools/call",
            "params": { "name": "open_session", "arguments": {} }
          }""");
      assertEquals(200, opened.statusCode());
      var handle = json(opened).at("/result/structuredContent/session").stringValue();
      assertEquals("TestClient", tools.sessions.get(handle));

      // 7. list_connections returns exposed connections.
      var conns = post(uri, headers, """
          {
            "jsonrpc": "2.0",
            "id": 5,
            "method": "tools/call",
            "params": { "name": "list_connections", "arguments": {} }
          }""");
      assertEquals(200, conns.statusCode());
      assertEquals(
          "shop-prod",
          json(conns).at("/result/structuredContent/connections/0/name").stringValue());
      assertEquals(TOKEN, tools.credential, "a call sees the token its request came in with");

      // 8. end_session ends it; calling again returns isError: true.
      var ended = post(uri, headers, """
          {
            "jsonrpc": "2.0",
            "id": 6,
            "method": "tools/call",
            "params": { "name": "end_session", "arguments": { "session": "%s" } }
          }""".formatted(handle));
      assertEquals(200, ended.statusCode());
      assertTrue(json(ended).at("/result/structuredContent/ended").booleanValue());

      var endedAgain = post(uri, headers, """
          {
            "jsonrpc": "2.0",
            "id": 7,
            "method": "tools/call",
            "params": { "name": "end_session", "arguments": { "session": "%s" } }
          }""".formatted(handle));
      assertEquals(200, endedAgain.statusCode());
      assertTrue(json(endedAgain).at("/result/isError").booleanValue());

      // 9. Open another agent session and DELETE transport session -> ends agent session, 404
      // after.
      var opened2 = post(uri, headers, """
          {
            "jsonrpc": "2.0",
            "id": 8,
            "method": "tools/call",
            "params": { "name": "open_session", "arguments": { "client": "Explicit" } }
          }""");
      var handle2 = json(opened2).at("/result/structuredContent/session").stringValue();
      assertEquals("Explicit", tools.sessions.get(handle2));

      var deleted = send(uri, "DELETE", headers, null);
      assertEquals(204, deleted.statusCode());
      assertFalse(tools.sessions.containsKey(handle2), "DELETE ended linked agent session");
      assertTrue(tools.endedTransports.contains(sessionId));

      // Using deleted session returns 404.
      var afterDelete = post(uri, headers, """
          { "jsonrpc": "2.0", "id": 9, "method": "ping" }""");
      assertEquals(404, afterDelete.statusCode());

      // 10. Expiring secondTransportId by clock returns 404.
      clock.advance(Duration.ofMinutes(11));
      var afterExpiry = post(uri, Map.of(McpProtocol.HEADER_SESSION_ID, secondTransportId), """
          { "jsonrpc": "2.0", "id": 10, "method": "ping" }""");
      assertEquals(404, afterExpiry.statusCode());
      // Expiry forgets the transport alone; its agent sessions expire by the app's idle check.
      assertFalse(tools.endedTransports.contains(secondTransportId));
    }
  }

  @Test
  void openSessionThatEndsAfterItsTransportSessionIsDeletedLeavesNoAgentSession() throws Exception {
    var tools = new FakeTools();
    var protocol = new McpProtocol("0.1.0", tools);
    try (var server = McpServer.start(0, () -> TOKEN, protocol);
        var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      var uri = uri(server.port());
      var init = post(uri, Map.of(), """
          {
            "jsonrpc": "2.0",
            "id": 1,
            "method": "initialize",
            "params": { "protocolVersion": "2025-11-25", "capabilities": {} }
          }""");
      var transport = init.headers().firstValue(McpProtocol.HEADER_SESSION_ID).orElseThrow();
      var headers = Map.of(
          McpProtocol.HEADER_SESSION_ID,
          transport,
          McpProtocol.HEADER_PROTOCOL_VERSION,
          "2025-11-25");
      tools.openEntered = new CountDownLatch(1);
      tools.openRelease = new CountDownLatch(1);
      var opening = pool.submit(() -> post(uri, headers, """
          {
            "jsonrpc": "2.0",
            "id": 2,
            "method": "tools/call",
            "params": { "name": "open_session", "arguments": {} }
          }"""));
      assertTrue(tools.openEntered.await(5, TimeUnit.SECONDS));

      // The DELETE ends its transport session's agent sessions before the open makes its own.
      try {
        assertEquals(204, send(uri, "DELETE", headers, null).statusCode());
      } finally {
        tools.openRelease.countDown();
      }

      var opened = opening.get(5, TimeUnit.SECONDS);
      assertEquals(200, opened.statusCode());
      assertEquals(Map.of(), tools.sessions, "the session it opened was ended");
      assertTrue(json(opened).at("/result/isError").booleanValue(), opened.body());
      assertTrue(opened.body().contains("left no agent session open"), opened.body());
    }
  }

  @Test
  void revision20260728StatelessDiscoverMirroredHeadersAndErrors() throws Exception {
    var tools = new FakeTools();
    var protocol = new McpProtocol("0.1.0", tools);
    try (var server = McpServer.start(0, () -> TOKEN, protocol)) {
      var uri = uri(server.port());

      // 1. server/discover returns supportedVersions, capabilities, resultType, and serverInfo.
      var discover = post(uri, modernHeaders("server/discover", null), """
          {
            "jsonrpc": "2.0",
            "id": "d-1",
            "method": "server/discover",
            "params": {
              "_meta": {
                "io.modelcontextprotocol/protocolVersion": "2026-07-28",
                "io.modelcontextprotocol/clientCapabilities": {},
                "io.modelcontextprotocol/clientInfo": { "name": "Claude", "version": "2.0" }
              }
            }
          }""");
      assertEquals(200, discover.statusCode());
      var dJson = json(discover);
      assertEquals("complete", dJson.at("/result/resultType").stringValue());
      assertEquals(60_000, dJson.at("/result/ttlMs").intValue());
      assertEquals("private", dJson.at("/result/cacheScope").stringValue());
      assertEquals("2026-07-28", dJson.at("/result/supportedVersions/0").stringValue());
      assertEquals("2025-11-25", dJson.at("/result/supportedVersions/1").stringValue());
      assertEquals(
          "HooriDB",
          dJson.at("/result/_meta/io.modelcontextprotocol~1serverInfo/name").stringValue());

      // 2. tools/list under 2026-07-28 has resultType and serverInfo.
      var list = post(uri, modernHeaders("tools/list", null), """
          {
            "jsonrpc": "2.0",
            "id": 2,
            "method": "tools/list",
            "params": {
              "_meta": {
                "io.modelcontextprotocol/protocolVersion": "2026-07-28",
                "io.modelcontextprotocol/clientCapabilities": {}
              }
            }
          }""");
      assertEquals(200, list.statusCode());
      var lJson = json(list);
      assertEquals("complete", lJson.at("/result/resultType").stringValue());
      assertEquals("private", lJson.at("/result/cacheScope").stringValue());
      assertEquals(
          List.of(
              "open_session",
              "end_session",
              "list_connections",
              "list_objects",
              "describe",
              "query",
              "execute",
              "commit",
              "rollback",
              "await_approval"),
          toolNames(lJson.at("/result/tools")));

      // 2b. list_objects, describe, and await_approval dispatch and validate arguments.
      var listed = post(uri, modernHeaders("tools/call", "list_objects"), """
          {
            "jsonrpc": "2.0",
            "id": "lo-1",
            "method": "tools/call",
            "params": {
              "name": "list_objects",
              "arguments": { "session": "s1", "connection": "c1", "database": "shop" },
              "_meta": {
                "io.modelcontextprotocol/protocolVersion": "2026-07-28",
                "io.modelcontextprotocol/clientCapabilities": {}
              }
            }
          }""");
      assertEquals(200, listed.statusCode());
      assertEquals("shop", json(listed).at("/result/structuredContent/database").stringValue());
      assertEquals(
          "\"lo-1\"", json(listed).at("/result/structuredContent/requestId").stringValue());

      var described = post(uri, modernHeaders("tools/call", "describe"), """
          {
            "jsonrpc": "2.0",
            "id": "d-2",
            "method": "tools/call",
            "params": {
              "name": "describe",
              "arguments": {
                "session": "s1",
                "connection": "c1",
                "database": "shop",
                "schema": "public",
                "table": "orders"
              },
              "_meta": {
                "io.modelcontextprotocol/protocolVersion": "2026-07-28",
                "io.modelcontextprotocol/clientCapabilities": {}
              }
            }
          }""");
      assertEquals(200, described.statusCode());
      assertEquals(
          "orders", json(described).at("/result/structuredContent/table").stringValue());

      var queriedDefault = post(uri, modernHeaders("tools/call", "query"), """
          {
            "jsonrpc": "2.0",
            "id": "q-1",
            "method": "tools/call",
            "params": {
              "name": "query",
              "arguments": {
                "session": "s1",
                "connection": "c1",
                "database": "shop",
                "statement": "SELECT 1"
              },
              "_meta": {
                "io.modelcontextprotocol/protocolVersion": "2026-07-28",
                "io.modelcontextprotocol/clientCapabilities": {}
              }
            }
          }""");
      assertEquals(200, queriedDefault.statusCode());
      assertEquals(
          100, json(queriedDefault).at("/result/structuredContent/maxRows").intValue());
      assertEquals(
          "SELECT 1",
          json(queriedDefault).at("/result/structuredContent/statement").stringValue());

      var queriedBounded = post(uri, modernHeaders("tools/call", "query"), """
          {
            "jsonrpc": "2.0",
            "id": "q-2",
            "method": "tools/call",
            "params": {
              "name": "query",
              "arguments": {
                "session": "s1",
                "connection": "c1",
                "statement": "SELECT 1",
                "max_rows": 500
              },
              "_meta": {
                "io.modelcontextprotocol/protocolVersion": "2026-07-28",
                "io.modelcontextprotocol/clientCapabilities": {}
              }
            }
          }""");
      assertEquals(200, queriedBounded.statusCode());
      assertEquals(
          500, json(queriedBounded).at("/result/structuredContent/maxRows").intValue());

      for (var badMax : List.of("0", "1001", "10.5", "\"50\"")) {
        var badQuery = post(uri, modernHeaders("tools/call", "query"), """
            {
              "jsonrpc": "2.0",
              "id": "q-bad",
              "method": "tools/call",
              "params": {
                "name": "query",
                "arguments": {
                  "session": "s1",
                  "connection": "c1",
                  "statement": "SELECT 1",
                  "max_rows": %s
                },
                "_meta": {
                  "io.modelcontextprotocol/protocolVersion": "2026-07-28",
                  "io.modelcontextprotocol/clientCapabilities": {}
                }
              }
            }""".formatted(badMax));
        assertEquals(
            McpProtocol.INVALID_PARAMS, json(badQuery).at("/error/code").intValue());
      }

      var executed = post(uri, modernHeaders("tools/call", "execute"), """
          {
            "jsonrpc": "2.0",
            "id": "e-1",
            "method": "tools/call",
            "params": {
              "name": "execute",
              "arguments": {
                "session": "s1",
                "connection": "c1",
                "database": "shop",
                "statement": "INSERT INTO orders VALUES (1)"
              },
              "_meta": {
                "io.modelcontextprotocol/protocolVersion": "2026-07-28",
                "io.modelcontextprotocol/clientCapabilities": {}
              }
            }
          }""");
      assertEquals(200, executed.statusCode());
      assertEquals(
          "INSERT INTO orders VALUES (1)",
          json(executed).at("/result/structuredContent/statement").stringValue());

      var committed = post(uri, modernHeaders("tools/call", "commit"), """
          {
            "jsonrpc": "2.0",
            "id": "c-1",
            "method": "tools/call",
            "params": {
              "name": "commit",
              "arguments": { "session": "s1", "connection": "c1" },
              "_meta": {
                "io.modelcontextprotocol/protocolVersion": "2026-07-28",
                "io.modelcontextprotocol/clientCapabilities": {}
              }
            }
          }""");
      assertEquals(200, committed.statusCode());
      assertEquals(
          "commit", json(committed).at("/result/structuredContent/action").stringValue());

      var rolledBack = post(uri, modernHeaders("tools/call", "rollback"), """
          {
            "jsonrpc": "2.0",
            "id": "r-1",
            "method": "tools/call",
            "params": {
              "name": "rollback",
              "arguments": { "session": "s1", "connection": "c1" },
              "_meta": {
                "io.modelcontextprotocol/protocolVersion": "2026-07-28",
                "io.modelcontextprotocol/clientCapabilities": {}
              }
            }
          }""");
      assertEquals(200, rolledBack.statusCode());
      assertEquals(
          "rollback", json(rolledBack).at("/result/structuredContent/action").stringValue());

      var awaited = post(uri, modernHeaders("tools/call", "await_approval"), """
          {
            "jsonrpc": "2.0",
            "id": "aw-1",
            "method": "tools/call",
            "params": {
              "name": "await_approval",
              "arguments": { "session": "s1", "request": 7 },
              "_meta": {
                "io.modelcontextprotocol/protocolVersion": "2026-07-28",
                "io.modelcontextprotocol/clientCapabilities": {}
              }
            }
          }""");
      assertEquals(200, awaited.statusCode());
      assertEquals(7, json(awaited).at("/result/structuredContent/request").intValue());

      var badAwait = post(uri, modernHeaders("tools/call", "await_approval"), """
          {
            "jsonrpc": "2.0",
            "id": "aw-bad",
            "method": "tools/call",
            "params": {
              "name": "await_approval",
              "arguments": { "session": "s1", "request": 0 },
              "_meta": {
                "io.modelcontextprotocol/protocolVersion": "2026-07-28",
                "io.modelcontextprotocol/clientCapabilities": {}
              }
            }
          }""");
      assertEquals(200, badAwait.statusCode());
      assertEquals(McpProtocol.INVALID_PARAMS, json(badAwait).at("/error/code").intValue());

      // A request number is read as written: 7.0 is 7; what is not exactly an int is refused.
      for (var number : List.of("7.0", "6.9999999999999999", "7.5", "1e309", "2147483648")) {
        var answer =
            json(post(uri, modernHeaders("tools/call", "await_approval"), """
            {
              "jsonrpc": "2.0",
              "id": "aw-n",
              "method": "tools/call",
              "params": {
                "name": "await_approval",
                "arguments": { "session": "s1", "request": %s },
                "_meta": {
                  "io.modelcontextprotocol/protocolVersion": "2026-07-28",
                  "io.modelcontextprotocol/clientCapabilities": {}
                }
              }
            }""".formatted(number)));
        if (number.equals("7.0")) {
          assertEquals(7, answer.at("/result/structuredContent/request").intValue(), number);
        } else {
          assertEquals(McpProtocol.INVALID_PARAMS, answer.at("/error/code").intValue(), number);
        }
      }

      // 3. tools/call with Base64-encoded Mcp-Name sentinel works.
      var encodedName = "=?base64?"
          + Base64.getEncoder().encodeToString("open_session".getBytes(StandardCharsets.UTF_8))
          + "?=";
      var opened = post(uri, modernHeaders("tools/call", encodedName), """
          {
            "jsonrpc": "2.0",
            "id": 3,
            "method": "tools/call",
            "params": {
              "name": "open_session",
              "arguments": {},
              "_meta": {
                "io.modelcontextprotocol/protocolVersion": "2026-07-28",
                "io.modelcontextprotocol/clientCapabilities": {},
                "io.modelcontextprotocol/clientInfo": { "name": "Codex", "version": "1.0" }
              }
            }
          }""");
      assertEquals(200, opened.statusCode());
      var handle = json(opened).at("/result/structuredContent/session").stringValue();
      assertEquals("Codex", tools.sessions.get(handle));
      assertEquals("complete", json(opened).at("/result/resultType").stringValue());

      // 4. Header mismatch -> 400 with -32020.
      var wrongName = post(uri, modernHeaders("tools/call", "list_connections"), """
          {
            "jsonrpc": "2.0",
            "id": 4,
            "method": "tools/call",
            "params": {
              "name": "open_session",
              "arguments": {},
              "_meta": {
                "io.modelcontextprotocol/protocolVersion": "2026-07-28",
                "io.modelcontextprotocol/clientCapabilities": {}
              }
            }
          }""");
      assertEquals(400, wrongName.statusCode());
      assertEquals(
          McpProtocol.HEADER_MISMATCH, json(wrongName).at("/error/code").intValue());

      var wrongMethod = post(uri, modernHeaders("tools/call", null), """
          {
            "jsonrpc": "2.0",
            "id": 5,
            "method": "tools/list",
            "params": {
              "_meta": {
                "io.modelcontextprotocol/protocolVersion": "2026-07-28",
                "io.modelcontextprotocol/clientCapabilities": {}
              }
            }
          }""");
      assertEquals(400, wrongMethod.statusCode());
      assertEquals(
          McpProtocol.HEADER_MISMATCH, json(wrongMethod).at("/error/code").intValue());

      var versionMismatch = post(
          uri,
          Map.of(
              McpProtocol.HEADER_PROTOCOL_VERSION, "2025-11-25",
              McpProtocol.HEADER_METHOD, "server/discover"),
          """
          {
            "jsonrpc": "2.0",
            "id": 6,
            "method": "server/discover",
            "params": {
              "_meta": {
                "io.modelcontextprotocol/protocolVersion": "2026-07-28",
                "io.modelcontextprotocol/clientCapabilities": {}
              }
            }
          }""");
      assertEquals(400, versionMismatch.statusCode());
      assertEquals(
          McpProtocol.HEADER_MISMATCH, json(versionMismatch).at("/error/code").intValue());

      // 5. Unsupported protocol version -> 400 with -32022 and supported list.
      var unsupported = post(
          uri,
          Map.of(
              McpProtocol.HEADER_PROTOCOL_VERSION, "2099-01-01",
              McpProtocol.HEADER_METHOD, "server/discover"),
          """
          {
            "jsonrpc": "2.0",
            "id": 7,
            "method": "server/discover",
            "params": {
              "_meta": {
                "io.modelcontextprotocol/protocolVersion": "2099-01-01",
                "io.modelcontextprotocol/clientCapabilities": {}
              }
            }
          }""");
      assertEquals(400, unsupported.statusCode());
      var uJson = json(unsupported);
      assertEquals(
          McpProtocol.UNSUPPORTED_PROTOCOL_VERSION, uJson.at("/error/code").intValue());
      assertEquals("2099-01-01", uJson.at("/error/data/requested").stringValue());
      assertEquals("2026-07-28", uJson.at("/error/data/supported/0").stringValue());

      // 6. Unknown method (including ping removed in 2026-07-28) -> 404 with -32601.
      var ping2026 = post(uri, modernHeaders("ping", null), """
          {
            "jsonrpc": "2.0",
            "id": 8,
            "method": "ping",
            "params": {
              "_meta": {
                "io.modelcontextprotocol/protocolVersion": "2026-07-28",
                "io.modelcontextprotocol/clientCapabilities": {}
              }
            }
          }""");
      assertEquals(404, ping2026.statusCode());
      assertEquals(
          McpProtocol.METHOD_NOT_FOUND, json(ping2026).at("/error/code").intValue());

      // 7. Unknown tool -> JSON-RPC -32602.
      var unknownTool = post(uri, modernHeaders("tools/call", "no_such_tool"), """
          {
            "jsonrpc": "2.0",
            "id": 9,
            "method": "tools/call",
            "params": {
              "name": "no_such_tool",
              "arguments": {},
              "_meta": {
                "io.modelcontextprotocol/protocolVersion": "2026-07-28",
                "io.modelcontextprotocol/clientCapabilities": {}
              }
            }
          }""");
      assertEquals(200, unknownTool.statusCode());
      assertEquals(
          McpProtocol.INVALID_PARAMS, json(unknownTool).at("/error/code").intValue());

      // 8. Notification under 2026-07-28 -> 202 Accepted.
      var notif = post(uri, Map.of(McpProtocol.HEADER_PROTOCOL_VERSION, "2026-07-28"), """
          { "jsonrpc": "2.0", "method": "notifications/custom" }""");
      assertEquals(202, notif.statusCode());

      // 9. DELETE under 2026-07-28 -> 405 Method Not Allowed.
      var delete =
          send(uri, "DELETE", Map.of(McpProtocol.HEADER_PROTOCOL_VERSION, "2026-07-28"), null);
      assertEquals(405, delete.statusCode());
    }
  }

  @Test
  void httpSecurityChecksAndStatusCodes() throws Exception {
    var tools = new FakeTools();
    var token = new AtomicReference<>(TOKEN);
    var protocol = new McpProtocol("0.1.0", tools);
    try (var server = McpServer.start(0, token::get, protocol)) {
      var uri = uri(server.port());

      // 405 for GET.
      assertEquals(405, send(uri, "GET", Map.of(), null).statusCode());

      // 401 when missing or wrong bearer token.
      var noAuth = CLIENT.send(
          HttpRequest.newBuilder(uri)
              .header("Content-Type", JSON_TYPE)
              .POST(HttpRequest.BodyPublishers.ofString("{}"))
              .build(),
          HttpResponse.BodyHandlers.ofString());
      assertEquals(401, noAuth.statusCode());

      var badAuth = CLIENT.send(
          HttpRequest.newBuilder(uri)
              .header("Authorization", "Bearer wrong")
              .header("Content-Type", JSON_TYPE)
              .POST(HttpRequest.BodyPublishers.ofString("{}"))
              .build(),
          HttpResponse.BodyHandlers.ofString());
      assertEquals(401, badAuth.statusCode());

      // 403 when Origin header is present.
      var withOrigin = CLIENT.send(
          HttpRequest.newBuilder(uri)
              .header("Authorization", "Bearer " + TOKEN)
              .header("Origin", "https://evil.example")
              .header("Content-Type", JSON_TYPE)
              .POST(HttpRequest.BodyPublishers.ofString("{}"))
              .build(),
          HttpResponse.BodyHandlers.ofString());
      assertEquals(403, withOrigin.statusCode());

      // 403 when Host header is not 127.0.0.1:<port> or localhost:<port> (tested over raw socket).
      assertEquals(
          403,
          rawStatus(
              server.port(),
              "POST /mcp HTTP/1.1\r\nHost: evil.example:"
                  + server.port() + "\r\nAuthorization: Bearer " + TOKEN
                  + "\r\nContent-Type: application/json\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{}"));

      // localhost:<port> is allowed.
      var localhostUri = URI.create("http://localhost:" + server.port() + McpServer.PATH);
      assertEquals(405, send(localhostUri, "GET", Map.of(), null).statusCode());

      // 404 for paths other than /mcp.
      var wrongPath = URI.create("http://127.0.0.1:" + server.port() + "/mcp/extra");
      assertEquals(
          404, send(wrongPath, "POST", Map.of("Content-Type", JSON_TYPE), "{}").statusCode());

      // 415 for missing or non-JSON Content-Type; parameters allowed.
      var wrongType = CLIENT.send(
          HttpRequest.newBuilder(uri)
              .header("Authorization", "Bearer " + TOKEN)
              .header("Content-Type", "text/plain")
              .POST(HttpRequest.BodyPublishers.ofString("{}"))
              .build(),
          HttpResponse.BodyHandlers.ofString());
      assertEquals(415, wrongType.statusCode());

      var withCharset = CLIENT.send(
          HttpRequest.newBuilder(uri)
              .header("Authorization", "Bearer " + TOKEN)
              .header("Content-Type", "application/json; charset=utf-8")
              .POST(HttpRequest.BodyPublishers.ofString("{"))
              .build(),
          HttpResponse.BodyHandlers.ofString());
      assertEquals(400, withCharset.statusCode());
      assertEquals(McpProtocol.PARSE_ERROR, json(withCharset).at("/error/code").intValue());

      // JSON-RPC Invalid Request (-32600) for bad envelope and null id.
      var badEnvelope = post(uri, Map.of(), """
          {"jsonrpc":"1.0","id":1,"method":"ping"}""");
      assertEquals(400, badEnvelope.statusCode());
      assertEquals(
          McpProtocol.INVALID_REQUEST, json(badEnvelope).at("/error/code").intValue());

      var nullId = post(uri, Map.of(), """
          {"jsonrpc":"2.0","id":null,"method":"ping"}""");
      assertEquals(400, nullId.statusCode());
      assertEquals(McpProtocol.INVALID_REQUEST, json(nullId).at("/error/code").intValue());

      // 413 for body exceeding 1 MiB (both Content-Length and chunked streaming).
      var tooBig = "x".repeat(McpServer.MAX_BODY_BYTES + 1);
      var bigRes = post(uri, Map.of(), tooBig);
      assertEquals(413, bigRes.statusCode());

      var chunkedBig = CLIENT.send(
          HttpRequest.newBuilder(uri)
              .header("Authorization", "Bearer " + TOKEN)
              .header("Content-Type", JSON_TYPE)
              .POST(HttpRequest.BodyPublishers.ofInputStream(() -> new InputStream() {
                private int remaining = McpServer.MAX_BODY_BYTES + 100;

                @Override
                public int read() {
                  return remaining-- > 0 ? 'a' : -1;
                }

                @Override
                public int read(byte[] b, int off, int len) {
                  if (remaining <= 0) {
                    return -1;
                  }
                  int n = Math.min(len, remaining);
                  java.util.Arrays.fill(b, off, off + n, (byte) 'a');
                  remaining -= n;
                  return n;
                }
              }))
              .build(),
          HttpResponse.BodyHandlers.ofString());
      assertEquals(413, chunkedBig.statusCode());

      // A client still writing a body a little too large reads the 413, not a reset.
      assertEquals("HTTP/1.1 413 Request Entity Too Large", postSlowly(server.port(), tooBig));
    }
  }

  @Test
  void enforcesConcurrencyLimitAndBodyReadTimeout() throws Exception {
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var blockingTools = new McpTools() {
      @Override
      public ToolResult openSession(String client, String transportSessionId) {
        return ToolResult.ok(McpProtocol.newObject().put("session", "s"));
      }

      @Override
      public ToolResult endSession(String session) {
        return ToolResult.ok(McpProtocol.newObject().put("ended", true));
      }

      @Override
      public ToolResult listConnections() {
        entered.countDown();
        try {
          release.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException _) {
          Thread.currentThread().interrupt();
        }
        return ToolResult.ok(McpProtocol.newObject().set("connections", McpProtocol.newArray()));
      }

      @Override
      public ToolResult listObjects(
          String session,
          String connection,
          String database,
          String schema,
          String transportSessionId,
          String transportRequestId) {
        return ToolResult.error("unused");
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
        return ToolResult.error("unused");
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
        return ToolResult.error("unused");
      }

      @Override
      public ToolResult execute(
          String session,
          String connection,
          String database,
          String statement,
          String transportSessionId,
          String transportRequestId) {
        return ToolResult.error("unused");
      }

      @Override
      public ToolResult commit(
          String session, String connection, String transportSessionId, String transportRequestId) {
        return ToolResult.error("unused");
      }

      @Override
      public ToolResult rollback(
          String session, String connection, String transportSessionId, String transportRequestId) {
        return ToolResult.error("unused");
      }

      @Override
      public ToolResult awaitApproval(
          String session, int request, String transportSessionId, String transportRequestId) {
        return ToolResult.error("unused");
      }

      @Override
      public void transportSessionEnded(String transportSessionId) {
        // nothing to release in this test fake
      }

      @Override
      public void requestCancelled(String transportSessionId, String requestId) {
        // nothing to cancel in this test fake
      }
    };
    var protocol = new McpProtocol("0.1.0", blockingTools);
    // Max 1 concurrent request and 150 ms body timeout for fast deterministic assertions.
    try (var server = McpServer.start(0, () -> TOKEN, protocol, 1, 150L);
        var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      var uri = uri(server.port());
      var first =
          pool.submit(() -> post(uri, modernHeaders("tools/call", "list_connections"), """
          {
            "jsonrpc": "2.0",
            "id": 1,
            "method": "tools/call",
            "params": {
              "name": "list_connections",
              "arguments": {},
              "_meta": {
                "io.modelcontextprotocol/protocolVersion": "2026-07-28",
                "io.modelcontextprotocol/clientCapabilities": {}
              }
            }
          }"""));
      assertTrue(entered.await(5, TimeUnit.SECONDS));
      // Second request while limit is full gets 503 before its stale token is looked at, and
      // takes no slot while its body stalls.
      try (var second = new Socket("127.0.0.1", server.port())) {
        var line = stall(
            second,
            "POST /mcp HTTP/1.1\r\nHost: 127.0.0.1:" + server.port()
                + "\r\nAuthorization: Bearer stale\r\n");
        assertTrue(line.contains(" 503 "), line);
        release.countDown();
        assertEquals(200, first.get(5, TimeUnit.SECONDS).statusCode());
        assertSlotFree(server.port());
      }

      // Slow body read times out with 408, on a server of its own: the one above may not have
      // released its only slot yet when its client has the answer.
      try (var slow = McpServer.start(0, () -> TOKEN, protocol, 1, 150L);
          var socket = new Socket("127.0.0.1", slow.port())) {
        var line = stall(
            socket,
            "POST /mcp HTTP/1.1\r\nHost: 127.0.0.1:" + slow.port() + "\r\nAuthorization: Bearer "
                + TOKEN + "\r\nContent-Type: " + JSON_TYPE + "\r\n");
        assertTrue(line.contains("408"), line);

        // The client, still connected, keeps the only slot no longer than its 408.
        assertSlotFree(slow.port());
      }
    }
  }

  @Test
  void anAnswerItsClientDoesNotReadLosesItsSlotAndConnection() throws Exception {
    var tools = new FakeTools();
    // Far more than the socket buffers hold, which on Linux grow to a few MiB.
    tools.connectionName = "x".repeat(8 << 20);
    var protocol = new McpProtocol("0.1.0", tools);
    // One slot, the body's time as shipped, and a short time for the answer alone.
    try (var server =
            McpServer.start(0, () -> TOKEN, protocol, 1, McpServer.BODY_READ_TIMEOUT_MILLIS, 300L);
        var stalled = new Socket()) {
      stalled.setReceiveBufferSize(16 << 10);
      stalled.connect(new InetSocketAddress("127.0.0.1", server.port()));
      var body = """
          {"jsonrpc": "2.0", "id": 1, "method": "tools/call",
           "params": {"name": "list_connections", "arguments": {}, "_meta": {
             "io.modelcontextprotocol/protocolVersion": "2026-07-28",
             "io.modelcontextprotocol/clientCapabilities": {}}}}""".getBytes(StandardCharsets.UTF_8);
      var head = "POST /mcp HTTP/1.1\r\nHost: 127.0.0.1:" + server.port()
          + "\r\nAuthorization: Bearer " + TOKEN
          + "\r\nContent-Type: " + JSON_TYPE
          + "\r\n" + McpProtocol.HEADER_PROTOCOL_VERSION + ": " + McpProtocol.VERSION_2026_07_28
          + "\r\n" + McpProtocol.HEADER_METHOD + ": tools/call"
          + "\r\n" + McpProtocol.HEADER_NAME + ": list_connections"
          + "\r\nContent-Length: " + body.length + "\r\n\r\n";
      var out = stalled.getOutputStream();
      out.write(head.getBytes(StandardCharsets.US_ASCII));
      out.write(body);
      out.flush();
      // Its call has run: it holds the only slot while its answer is written, and reads none.
      var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
      while (tools.credential == null && System.nanoTime() < deadline) {
        Thread.onSpinWait();
      }
      assertEquals(TOKEN, tools.credential);
      assertSlotFree(server.port());
      assertClosedBy(stalled, deadline);
    }
  }

  @Test
  void aStalledHeadOrABodyStalledAfterARefusalLosesItsConnection() throws Exception {
    var protocol = new McpProtocol("0.1.0", new FakeTools());
    try (var server = McpServer.start(0, () -> TOKEN, protocol);
        var head = new Socket("127.0.0.1", server.port());
        var sized = new Socket("127.0.0.1", server.port());
        var chunked = new Socket("127.0.0.1", server.port())) {
      // McpServer's time, as it set it, and a few seconds for the JDK's timer and a busy machine.
      long seconds = Long.getLong("sun.net.httpserver.maxReqTime", McpServer.REQUEST_SECONDS);
      var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds + 5);
      var start = "POST /mcp HTTP/1.1\r\nHost: 127.0.0.1:" + server.port() + "\r\n";
      head.getOutputStream().write(start.getBytes(StandardCharsets.US_ASCII));
      head.getOutputStream().flush();
      var refused = start + "Authorization: Bearer wrong\r\n";
      var line = stall(sized, refused);
      assertTrue(line.contains(" 401 "), line);
      chunked.setSoTimeout(10_000);
      chunked
          .getOutputStream()
          .write((refused + "Transfer-Encoding: chunked\r\n\r\n64\r\n{")
              .getBytes(StandardCharsets.US_ASCII));
      chunked.getOutputStream().flush();
      line = readStatusLine(chunked.getInputStream());
      assertTrue(line.contains(" 401 "), line);
      assertClosedBy(head, deadline);
      assertClosedBy(sized, deadline);
      assertClosedBy(chunked, deadline);
    }
  }

  @Test
  void requestsRefusedByTheirHeadTakeNoSlotWhileTheirBodyStalls() throws Exception {
    var protocol = new McpProtocol("0.1.0", new FakeTools());
    // Slots to spare: a request that found one free may still hold it as the next comes, and a
    // full server answers 503 before it looks at the head; the refusals still outnumber them.
    try (var server = McpServer.start(0, () -> TOKEN, protocol, 4, 150L)) {
      var host = "Host: 127.0.0.1:" + server.port() + "\r\n";
      var auth = "Authorization: Bearer " + TOKEN + "\r\n";
      var refused = new LinkedHashMap<String, String>();
      refused.put("POST /mcp HTTP/1.1\r\nHost: evil.example\r\n", " 403 ");
      refused.put("POST /other HTTP/1.1\r\n" + host, " 404 ");
      refused.put("POST /mcp HTTP/1.1\r\n" + host + "Authorization: Bearer wrong\r\n", " 401 ");
      refused.put("PUT /mcp HTTP/1.1\r\n" + host + auth, " 405 ");
      refused.put("POST /mcp HTTP/1.1\r\n" + host + auth + "Content-Type: text/plain\r\n", " 415 ");
      refused.put("GET /mcp HTTP/1.1\r\n" + host + auth, " 400 ");
      refused.put("DELETE /mcp HTTP/1.1\r\n" + host + auth, " 400 ");
      var stalled = new ArrayList<Socket>();
      try {
        for (var entry : refused.entrySet()) {
          var socket = new Socket("127.0.0.1", server.port());
          stalled.add(socket);
          var line = stall(socket, entry.getKey());
          assertTrue(line.contains(entry.getValue()), line);
          assertSlotFree(server.port());
        }
      } finally {
        for (var socket : stalled) {
          socket.close();
        }
      }
    }
  }

  @Test
  void allInterfacesTakesAnyHostButStillChecksOriginAndToken() throws Exception {
    var protocol = new McpProtocol("0.1.0", new FakeTools());
    try (var server = McpServer.start(0, true, () -> TOKEN, protocol)) {
      String head = "GET /mcp HTTP/1.1\r\nHost: 172.20.0.1:" + server.port() + "\r\n";
      String end = "Connection: close\r\n\r\n";
      assertEquals(
          405, rawStatus(server.port(), head + "Authorization: Bearer " + TOKEN + "\r\n" + end));
      assertEquals(401, rawStatus(server.port(), head + end));
      assertEquals(
          403,
          rawStatus(
              server.port(),
              head + "Origin: https://evil.example\r\nAuthorization: Bearer " + TOKEN + "\r\n"
                  + end));
    }
  }

  @Test
  void skillsExtensionOn20260728VerifiesManifestDigestsFrontmatterAndBounds() throws Exception {
    var protocol = new McpProtocol("0.1.0", new FakeTools());
    try (var server = McpServer.start(0, () -> TOKEN, protocol)) {
      var uri = uri(server.port());

      // 1. server/discover advertises resources and io.modelcontextprotocol/skills (no
      // directoryRead).
      var discover = json(post(
          uri,
          modernHeaders("server/discover", null),
          modernBody("d-skills", "server/discover", "")));
      var caps = discover.at("/result/capabilities");
      assertTrue(caps.get("resources").isObject());
      var skillsExt = caps.at("/extensions/io.modelcontextprotocol~1skills");
      assertTrue(skillsExt.isObject(), "skills extension must be advertised on 2026-07-28");
      assertFalse(skillsExt.has("directoryRead"), "directoryRead must not be advertised");

      // 2. skills/list returns the single static hooridb skill with cache fields and resultType.
      var listed = json(post(
          uri,
          modernHeaders(METHOD_SKILLS_LIST, null),
          modernBody("sl-1", METHOD_SKILLS_LIST, "")));
      assertCacheableComplete(listed);
      var skills = listed.at("/result/skills");
      assertEquals(1, skills.size());
      var skill = skills.get(0);
      assertEquals(McpSkills.SKILL_URI, skill.get("uri").stringValue());
      assertEquals(McpSkills.SKILL_NAME, skill.at("/frontmatter/name").stringValue());
      assertFalse(skill.at("/frontmatter/description").stringValue().isBlank());

      // 3. skills/get returns the identical Skill entry with cache fields.
      var got = json(post(
          uri,
          modernHeaders(METHOD_SKILLS_GET, null),
          modernBody("sg-1", METHOD_SKILLS_GET, uriParam(McpSkills.SKILL_URI))));
      assertCacheableComplete(got);
      assertEquals(skill, got.at("/result/skill"));

      // 4. resources/list exposes only the skill's manifest files with matching metadata.
      var resourcesList = json(post(
          uri,
          modernHeaders(METHOD_RESOURCES_LIST, null),
          modernBody("rl-1", METHOD_RESOURCES_LIST, "")));
      assertCacheableComplete(resourcesList);
      var manifest = skill.get("resources");
      var listedResources = resourcesList.at("/result/resources");
      assertEquals(4, manifest.size());
      assertEquals(manifest.size(), listedResources.size());

      // 5. Every manifest entry is readable via resources/read, with exact byte size & SHA-256.
      String skillMarkdown = verifyManifestFiles(uri, manifest, listedResources, skill);
      assertNotNull(skillMarkdown);
      verifySkillFrontmatterMatches(skillMarkdown, skill.get("frontmatter"));

      // 6. Base64-encoded Mcp-Name sentinel works on resources/read too.
      var encodedUri = "=?base64?"
          + Base64.getEncoder().encodeToString(McpSkills.SKILL_URI.getBytes(StandardCharsets.UTF_8))
          + "?=";
      var readBase64 = post(
          uri,
          modernHeaders(METHOD_RESOURCES_READ, encodedUri),
          modernBody("rr-b64", METHOD_RESOURCES_READ, uriParam(McpSkills.SKILL_URI)));
      assertEquals(200, readBase64.statusCode());
      assertEquals(skillMarkdown, json(readBase64).at("/result/contents/0/text").stringValue());
    }
  }

  @Test
  void skillsExtensionErrorsAndRejectionOfFilesOutsideManifest() throws Exception {
    var protocol = new McpProtocol("0.1.0", new FakeTools());
    try (var server = McpServer.start(0, () -> TOKEN, protocol)) {
      var uri = uri(server.port());

      // Unknown skill URIs, supporting file URI, directory URI, and missing URI -> -32602.
      for (var badSkillUri : List.of(
          "skill://other/SKILL.md",
          "skill://hooridb/references/postgresql.md",
          SKILL_ROOT_URI,
          "skill://hooridb/../SKILL.md")) {
        var res = post(
            uri,
            modernHeaders(METHOD_SKILLS_GET, null),
            modernBody("sg-bad", METHOD_SKILLS_GET, uriParam(badSkillUri)));
        assertEquals(200, res.statusCode(), badSkillUri);
        assertEquals(
            McpProtocol.INVALID_PARAMS, json(res).at(PATH_ERROR_CODE).intValue(), badSkillUri);
      }
      var missingSkillUri = post(
          uri,
          modernHeaders(METHOD_SKILLS_GET, null),
          modernBody("sg-miss", METHOD_SKILLS_GET, ""));
      assertEquals(
          McpProtocol.INVALID_PARAMS, json(missingSkillUri).at(PATH_ERROR_CODE).intValue());

      // Unknown resource URIs and files outside the manifest -> -32602 (never served).
      for (var badResourceUri : List.of(
          "skill://hooridb/missing.md",
          SKILL_ROOT_URI,
          "skill://hooridb/references",
          "skill://hooridb/../SKILL.md",
          "skill://hooridb/references/../../McpProtocol.class",
          "skill://other/SKILL.md",
          "file:///etc/passwd")) {
        var res = post(
            uri,
            modernHeaders(METHOD_RESOURCES_READ, badResourceUri),
            modernBody("rr-bad", METHOD_RESOURCES_READ, uriParam(badResourceUri)));
        assertEquals(200, res.statusCode(), badResourceUri);
        var body = json(res);
        assertEquals(
            McpProtocol.INVALID_PARAMS, body.at(PATH_ERROR_CODE).intValue(), badResourceUri);
        assertFalse(body.has("result"), badResourceUri);
      }
      var missingResourceUri = post(
          uri,
          modernHeaders(METHOD_RESOURCES_READ, null),
          modernBody("rr-miss", METHOD_RESOURCES_READ, ""));
      assertEquals(
          McpProtocol.INVALID_PARAMS,
          json(missingResourceUri).at(PATH_ERROR_CODE).intValue());

      // Missing or mismatched Mcp-Name on resources/read -> 400 with -32020.
      var noName = post(
          uri,
          modernHeaders(METHOD_RESOURCES_READ, null),
          modernBody("rr-nh", METHOD_RESOURCES_READ, uriParam(McpSkills.SKILL_URI)));
      assertEquals(400, noName.statusCode());
      assertEquals(McpProtocol.HEADER_MISMATCH, json(noName).at(PATH_ERROR_CODE).intValue());

      var wrongName = post(
          uri,
          modernHeaders(METHOD_RESOURCES_READ, "skill://hooridb/references/postgresql.md"),
          modernBody("rr-wn", METHOD_RESOURCES_READ, uriParam(McpSkills.SKILL_URI)));
      assertEquals(400, wrongName.statusCode());
      assertEquals(
          McpProtocol.HEADER_MISMATCH, json(wrongName).at(PATH_ERROR_CODE).intValue());

      // Invalid cursor on paginated list methods -> -32602.
      for (var listMethod : List.of(METHOD_SKILLS_LIST, METHOD_RESOURCES_LIST)) {
        var badCursor = post(
            uri,
            modernHeaders(listMethod, null),
            modernBody("cur-bad", listMethod, "\"cursor\": \"page-2\","));
        assertEquals(200, badCursor.statusCode(), listMethod);
        assertEquals(
            McpProtocol.INVALID_PARAMS, json(badCursor).at(PATH_ERROR_CODE).intValue(), listMethod);
      }

      // resources/directory/read is not advertised and returns 404 / -32601.
      var dirRead = post(
          uri,
          modernHeaders("resources/directory/read", null),
          modernBody("dr-1", "resources/directory/read", uriParam(SKILL_ROOT_URI)));
      assertEquals(404, dirRead.statusCode());
      assertEquals(
          McpProtocol.METHOD_NOT_FOUND, json(dirRead).at(PATH_ERROR_CODE).intValue());
    }
  }

  @Test
  void revision20251125AdvertisesNoSkillsOrResources() throws Exception {
    var protocol = new McpProtocol("0.1.0", new FakeTools());
    try (var server = McpServer.start(0, () -> TOKEN, protocol)) {
      var uri = uri(server.port());
      var initRes = post(uri, Map.of(), """
          {
            "jsonrpc": "2.0",
            "id": 1,
            "method": "initialize",
            "params": {
              "protocolVersion": "2025-11-25",
              "capabilities": {},
              "clientInfo": { "name": "LegacyClient", "version": "1.0" }
            }
          }""");
      assertEquals(200, initRes.statusCode());
      var caps = json(initRes).at("/result/capabilities");
      assertTrue(caps.has("tools"));
      assertFalse(caps.has("resources"), "2025-11-25 must not advertise resources");
      assertFalse(caps.has("extensions"), "2025-11-25 must not advertise extensions");

      var headers = Map.of(
          McpProtocol.HEADER_SESSION_ID,
          initRes.headers().firstValue(McpProtocol.HEADER_SESSION_ID).orElseThrow(),
          McpProtocol.HEADER_PROTOCOL_VERSION,
          McpProtocol.VERSION_2025_11_25);

      for (var method : List.of(
          METHOD_SKILLS_LIST, METHOD_SKILLS_GET, METHOD_RESOURCES_LIST, METHOD_RESOURCES_READ)) {
        var res = post(uri, headers, """
            {
              "jsonrpc": "2.0",
              "id": 2,
              "method": "%s",
              "params": { "uri": "%s" }
            }""".formatted(method, McpSkills.SKILL_URI));
        assertEquals(200, res.statusCode(), method);
        assertEquals(
            McpProtocol.METHOD_NOT_FOUND, json(res).at(PATH_ERROR_CODE).intValue(), method);
      }
    }
  }

  private static String verifyManifestFiles(
      URI uri, JsonNode manifest, JsonNode listedResources, JsonNode skill) throws Exception {
    var sha256 = MessageDigest.getInstance("SHA-256");
    var hex = HexFormat.of();
    String skillMarkdown = null;
    long totalSize = 0;
    for (int i = 0; i < manifest.size(); i++) {
      var entry = manifest.get(i);
      var listedRes = listedResources.get(i);
      var fileUri = entry.get("uri").stringValue();
      int expectedSize = entry.get("size").intValue();
      var expectedDigest = entry.get("digest").stringValue();

      assertEquals(fileUri, listedRes.get("uri").stringValue());
      assertEquals(MIME_MARKDOWN, listedRes.get("mimeType").stringValue());
      assertEquals(expectedSize, listedRes.get("size").intValue());
      assertTrue(expectedDigest.matches("sha256:[0-9a-f]{64}"), expectedDigest);

      var read = json(post(
          uri,
          modernHeaders(METHOD_RESOURCES_READ, fileUri),
          modernBody("rr-" + i, METHOD_RESOURCES_READ, uriParam(fileUri))));
      assertCacheableComplete(read);
      var contents = read.at("/result/contents");
      assertEquals(1, contents.size());
      var content = contents.get(0);
      assertEquals(fileUri, content.get("uri").stringValue());
      assertEquals(MIME_MARKDOWN, content.get("mimeType").stringValue());

      var text = content.get("text").stringValue();
      var rawBytes = text.getBytes(StandardCharsets.UTF_8);
      assertEquals(expectedSize, rawBytes.length, fileUri);
      assertEquals(expectedDigest, "sha256:" + hex.formatHex(sha256.digest(rawBytes)), fileUri);
      totalSize += rawBytes.length;

      if (McpSkills.SKILL_URI.equals(fileUri)) {
        skillMarkdown = text;
        assertEquals(
            skill.at("/frontmatter/name").stringValue(), listedRes.get("name").stringValue());
        assertEquals(
            skill.at("/frontmatter/description").stringValue(),
            listedRes.get("description").stringValue());
      } else {
        var relPath = fileUri.substring(("skill://" + McpSkills.SKILL_NAME + "/").length());
        assertTrue(
            skillMarkdown != null && skillMarkdown.contains("(" + relPath + ")"),
            "SKILL.md must link to " + relPath);
      }
    }
    assertTrue(totalSize <= 16L * 1024 * 1024, "total skill size within 16 MiB extension limit");
    return skillMarkdown;
  }

  private static void verifySkillFrontmatterMatches(String skillMarkdown, JsonNode frontmatter) {
    var parsed = McpSkills.parseFrontmatter(skillMarkdown);
    var fromJson = new LinkedHashMap<String, String>();
    frontmatter.properties().forEach(e -> fromJson.put(e.getKey(), e.getValue().stringValue()));
    assertEquals(parsed, fromJson, "SKILL.md frontmatter must match listing verbatim");
    assertEquals(McpSkills.SKILL_NAME, parsed.get("name"));
    assertFalse(parsed.get("description").isBlank());
  }

  private static void assertCacheableComplete(JsonNode response) {
    assertEquals("complete", response.at(PATH_RESULT_TYPE).stringValue());
    assertTrue(response.at("/result/ttlMs").intValue() > 0);
    var scope = response.at("/result/cacheScope").stringValue();
    assertTrue("private".equals(scope) || "public".equals(scope), scope);
    assertEquals(
        "HooriDB",
        response.at("/result/_meta/io.modelcontextprotocol~1serverInfo/name").stringValue());
  }

  private static String uriParam(String resourceUri) {
    return "\"uri\": \"" + resourceUri + "\",";
  }

  private static String modernBody(String id, String method, String extraParamsWithTrailingComma) {
    return """
        {
          "jsonrpc": "2.0",
          "id": "%s",
          "method": "%s",
          "params": {
            %s
            "_meta": {
              "io.modelcontextprotocol/protocolVersion": "2026-07-28",
              "io.modelcontextprotocol/clientCapabilities": {},
              "io.modelcontextprotocol/clientInfo": { "name": "TestClient", "version": "1.0" }
            }
          }
        }""".formatted(id, method, extraParamsWithTrailingComma);
  }

  private static URI uri(int port) {
    return URI.create("http://127.0.0.1:" + port + McpServer.PATH);
  }

  private static Map<String, String> modernHeaders(String method, String name) {
    if (name == null) {
      return Map.of(
          McpProtocol.HEADER_PROTOCOL_VERSION,
          McpProtocol.VERSION_2026_07_28,
          McpProtocol.HEADER_METHOD,
          method);
    }
    return Map.of(
        McpProtocol.HEADER_PROTOCOL_VERSION, McpProtocol.VERSION_2026_07_28,
        McpProtocol.HEADER_METHOD, method,
        McpProtocol.HEADER_NAME, name);
  }

  private static HttpResponse<String> post(URI uri, Map<String, String> headers, String body)
      throws IOException, InterruptedException {
    var all = new java.util.LinkedHashMap<>(headers);
    all.putIfAbsent("Content-Type", JSON_TYPE);
    return send(uri, "POST", all, body);
  }

  private static HttpResponse<String> send(
      URI uri, String method, Map<String, String> headers, String body)
      throws IOException, InterruptedException {
    var builder = HttpRequest.newBuilder(uri).header("Authorization", "Bearer " + TOKEN);
    headers.forEach(builder::header);
    var publisher = body == null
        ? HttpRequest.BodyPublishers.noBody()
        : HttpRequest.BodyPublishers.ofString(body);
    builder.method(method, publisher);
    return CLIENT.send(builder.build(), HttpResponse.BodyHandlers.ofString());
  }

  private static JsonNode json(HttpResponse<String> response) {
    return McpProtocol.readTree(response.body().getBytes(StandardCharsets.UTF_8));
  }

  private static List<String> toolNames(JsonNode tools) {
    var names = new ArrayList<String>();
    for (var tool : tools) {
      names.add(tool.get("name").stringValue());
    }
    return names;
  }

  private static int rawStatus(int port, String rawRequest) throws IOException {
    try (var socket = new Socket("127.0.0.1", port)) {
      socket.setSoTimeout(3000);
      socket.getOutputStream().write(rawRequest.getBytes(StandardCharsets.US_ASCII));
      socket.getOutputStream().flush();
      var statusLine = readStatusLine(socket.getInputStream());
      return Integer.parseInt(statusLine.split(" ")[1]);
    }
  }

  // A send buffer this small keeps the body in writing until the server has read it.
  private static String postSlowly(int port, String body) throws IOException {
    try (var socket = new Socket()) {
      socket.setSendBufferSize(4096);
      socket.connect(new InetSocketAddress("127.0.0.1", port));
      socket.setSoTimeout(3000);
      var out = socket.getOutputStream();
      out.write(("POST /mcp HTTP/1.1\r\nHost: 127.0.0.1:" + port + "\r\nAuthorization: Bearer "
              + TOKEN + "\r\nContent-Type: application/json\r\nContent-Length: " + body.length()
              + "\r\n\r\n" + body)
          .getBytes(StandardCharsets.US_ASCII));
      out.flush();
      return readStatusLine(socket.getInputStream());
    }
  }

  // Sends a request head with a body that never comes, and reads the answer's status line.
  private static String stall(Socket socket, String head) throws IOException {
    socket.setSoTimeout(10_000);
    var out = socket.getOutputStream();
    out.write((head + "Content-Length: 100\r\n\r\n{").getBytes(StandardCharsets.US_ASCII));
    out.flush();
    return readStatusLine(socket.getInputStream());
  }

  // The server closes the connection by the deadline, of System.nanoTime().
  private static void assertClosedBy(Socket socket, long deadline) throws IOException {
    socket.setSoTimeout(
        (int) Math.max(1, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())));
    try {
      socket.getInputStream().readAllBytes(); // what is left of an answer; a timeout fails
    } catch (SocketException _) {
      // reset as it closed
    }
  }

  // A request finds a slot of the server free, if need be once the one before has ended.
  private static void assertSlotFree(int port) throws IOException, InterruptedException {
    var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    int status;
    do {
      status = send(uri(port), "GET", Map.of(), null).statusCode();
    } while (status == 503 && System.nanoTime() < deadline);
    assertEquals(405, status);
  }

  private static String readStatusLine(InputStream in) throws IOException {
    var sb = new StringBuilder();
    int b;
    while ((b = in.read()) >= 0 && b != '\n') {
      if (b != '\r') {
        sb.append((char) b);
      }
    }
    return sb.toString();
  }
}
