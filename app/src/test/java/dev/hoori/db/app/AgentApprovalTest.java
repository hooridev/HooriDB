package dev.hoori.db.app;

import static dev.hoori.db.app.AgentCalls.POINTER_IS_ERROR;
import static dev.hoori.db.app.AgentCalls.POINTER_LEVEL;
import static dev.hoori.db.app.AgentCalls.POINTER_REQUEST;
import static dev.hoori.db.app.AgentCalls.POINTER_STATUS;
import static dev.hoori.db.app.AgentCalls.POINTER_STRUCTURED;
import static dev.hoori.db.app.AgentCalls.POINTER_TEXT;
import static dev.hoori.db.app.AgentCalls.awaitArgs;
import static dev.hoori.db.app.AgentCalls.awaitCompleted;
import static dev.hoori.db.app.AgentCalls.call;
import static dev.hoori.db.app.AgentCalls.call2026;
import static dev.hoori.db.app.AgentCalls.connArgs;
import static dev.hoori.db.app.AgentCalls.executeArgs;
import static dev.hoori.db.app.AgentCalls.json;
import static dev.hoori.db.app.AgentCalls.openSession2026;
import static dev.hoori.db.app.AgentCalls.queryArgs;
import static dev.hoori.db.app.AgentRig.AWAIT_FRAME;
import static dev.hoori.db.app.AgentRig.MARIA_CATALOG;
import static dev.hoori.db.app.AgentRig.MARIA_HOST;
import static dev.hoori.db.app.AgentRig.MONGO_HOST;
import static dev.hoori.db.app.AgentRig.OPENED;
import static dev.hoori.db.app.AgentRig.PG_HOST;
import static dev.hoori.db.app.AgentRig.SETTLE_CONNECT;
import static dev.hoori.db.app.AgentRig.SHOP_PG;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rethinkj.ui.Script;
import dev.hoori.db.core.connection.AgentAccess;
import dev.hoori.db.core.connection.Color;
import dev.hoori.db.core.connection.ConnectionProfile;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.data.Field;
import dev.hoori.db.core.data.Kind;
import dev.hoori.db.core.execution.Result;
import dev.hoori.db.core.mcp.McpProtocol;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AgentApprovalTest {
  @Test
  void yoloApprovesPlainSelectsUnaskedWhileAllElseStillAsks(@TempDir Path dir) throws Exception {
    var pg = ConnectionProfile.of(Provider.POSTGRESQL)
        .withName(SHOP_PG)
        .withHost(PG_HOST)
        .withDatabase("shop")
        .withUser("secret_pg_user")
        .withAgentAccess(AgentAccess.READ_WRITE)
        .withAgentAutoApprove(true);
    var maria = ConnectionProfile.of(Provider.MARIADB)
        .withName("inv-maria")
        .withHost(MARIA_HOST)
        .withUser("secret_maria_user")
        .withAgentAccess(AgentAccess.READ_ONLY);

    try (var rig = new AgentRig(dir, pg, maria)) {
      var s = rig.app.state();
      rig.secrets.store(pg.id(), "pg-secret".toCharArray());
      rig.secrets.store(maria.id(), "maria-secret".toCharArray());
      String sql = "SELECT o.id FROM orders o JOIN customers c ON c.id = o.customer_id";
      var rows = List.<Result>of(new Result.Rows(
          List.of(new Field("id", "int4", Kind.INTEGER)), 0, List.<List<Object>>of(List.of(1L))));
      rig.servers.statement(sql, rows);
      String locking = "SELECT id FROM orders FOR UPDATE";
      String update = "UPDATE orders SET total = 0 WHERE id = 1";
      rig.servers.statement(update, List.of(new Result.Count(1)));
      var session = openSession2026(s, "Claude Code");

      // A plain SELECT with its joins runs without a card, connecting the connection first.
      var queried = call(s, McpProtocol.TOOL_QUERY, queryArgs(session, pg.id(), sql, null));
      assertTrue(s.agents.waitingRequests().isEmpty(), "YOLO asks nothing for a plain SELECT");
      Script.run(SETTLE_CONNECT, rig.app, rig.out);
      var queriedRes = awaitCompleted(s, session, queried);
      assertFalse(queriedRes.at(POINTER_IS_ERROR).asBoolean(), queriedRes.toString());
      assertEquals(1, queriedRes.at(POINTER_STRUCTURED + "/rowCount").intValue());
      assertTrue(rig.servers.readOnly(rig.firstRun(sql)), "still on a read-only link");

      // YOLO's query is no consent to the catalog: the first list_objects still asks.
      var listed = call(s, McpProtocol.TOOL_LIST_OBJECTS, connArgs(session, pg.id()));
      assertEquals("pending", listed.at(POINTER_STATUS).stringValue(), listed.toString());
      assertEquals(1, s.agents.waitingRequests().size(), "the catalog still asks");
      s.agents.reject(s, s.agents.waitingRequests().getFirst());

      // SELECT … INTO is refused unsent, as without YOLO.
      var into = call(
          s, McpProtocol.TOOL_QUERY, queryArgs(session, pg.id(), "SELECT * INTO c2 FROM c", null));
      assertTrue(into.at(POINTER_IS_ERROR).asBoolean(), into.toString());
      assertTrue(s.agents.waitingRequests().isEmpty());

      // A locking read and a WITH still ask.
      for (var asked : List.of(locking, "WITH x AS (SELECT 1) SELECT * FROM x")) {
        var pending = call(s, McpProtocol.TOOL_QUERY, queryArgs(session, pg.id(), asked, null));
        assertEquals("pending", pending.at(POINTER_STATUS).stringValue(), asked);
        assertEquals(1, s.agents.waitingRequests().size(), asked);
        s.agents.reject(s, s.agents.waitingRequests().getFirst());
      }

      // A write still asks.
      var executed = call(s, McpProtocol.TOOL_EXECUTE, executeArgs(session, pg.id(), null, update));
      assertEquals("pending", executed.at(POINTER_STATUS).stringValue());
      assertEquals(1, s.agents.waitingRequests().size(), "YOLO never approves a write");
      int write = executed.at(POINTER_REQUEST).intValue();
      Script.run("""
          press role=button label="Agents"
          """ + OPENED + """
          press #reject-request-%d
          frame
          advance 1
          frame
          """.formatted(write), rig.app, rig.out);
      var tree = rig.app.tree().dump();
      assertTrue(tree.contains("YOLO"), "the session and its action say YOLO approved them");

      // A query waiting on a connection without YOLO runs once YOLO is turned on.
      var waitingQuery = call(s, McpProtocol.TOOL_QUERY, queryArgs(session, maria.id(), sql, null));
      assertEquals("pending", waitingQuery.at(POINTER_STATUS).stringValue());
      assertEquals(1, s.agents.waitingRequests().size());
      s.put(maria.withAgentAutoApprove(true));
      assertTrue(s.agents.waitingRequests().isEmpty(), "turning YOLO on approves what waits");
      Script.run(SETTLE_CONNECT, rig.app, rig.out);
      var waitedRes = awaitCompleted(s, session, waitingQuery);
      assertFalse(waitedRes.at(POINTER_IS_ERROR).asBoolean(), waitedRes.toString());
    }
  }

  @Test
  void approvalsConnectAndReturnTheSameCatalogResultOnRetry(@TempDir Path dir) throws Exception {
    var pg = ConnectionProfile.of(Provider.POSTGRESQL)
        .withName("shop-pg")
        .withHost(PG_HOST)
        .withDatabase("shop")
        .withUser("secret_pg_user")
        .withColor(Color.BLUE)
        .withAgentAccess(AgentAccess.READ_ONLY);
    var maria = ConnectionProfile.of(Provider.MARIADB)
        .withName("inv-maria")
        .withHost(MARIA_HOST)
        .withUser("secret_maria_user")
        .withColor(Color.GREEN)
        .withAgentAccess(AgentAccess.READ_WRITE);
    var mongo = ConnectionProfile.of(Provider.MONGODB)
        .withName("docs-mongo")
        .withHost(MONGO_HOST)
        .withUser("mongo_user")
        .withAgentAccess(AgentAccess.READ_ONLY);
    var hidden = ConnectionProfile.of(Provider.POSTGRESQL)
        .withName("hidden-pg")
        .withHost(PG_HOST)
        .withAgentAccess(AgentAccess.OFF);

    try (var rig = new AgentRig(dir, pg, maria, mongo, hidden)) {
      var s = rig.app.state();
      rig.secrets.store(pg.id(), "pg-secret".toCharArray());
      // Leave maria without a keyring password to exercise the password dialog path.
      rig.servers.serve(MARIA_HOST, Provider.MARIADB, "11.4.2-MariaDB", MARIA_CATALOG, "maria-pw");

      var session1 = openSession2026(s, "Claude Code");
      var session2 = openSession2026(s, "Codex");

      // Invalid args and hidden connection fail before any approval card is created.
      var mongoSchemaRes = call(
          s,
          McpProtocol.TOOL_LIST_OBJECTS,
          "{\"session\":\"%s\",\"connection\":\"%s\",\"database\":\"shop\",\"schema\":\"public\"}"
              .formatted(session1, mongo.id()));
      assertTrue(mongoSchemaRes.at(POINTER_IS_ERROR).asBoolean());
      assertTrue(mongoSchemaRes.at(POINTER_TEXT).stringValue().contains("does not use schemas"));

      var hiddenRes = call(s, McpProtocol.TOOL_LIST_OBJECTS, connArgs(session1, hidden.id()));
      assertTrue(hiddenRes.at(POINTER_IS_ERROR).asBoolean());

      var missingSchema = call(
          s,
          McpProtocol.TOOL_DESCRIBE,
          "{\"session\":\"%s\",\"connection\":\"%s\",\"database\":\"shop\",\"table\":\"orders\"}"
              .formatted(session1, pg.id()));
      assertTrue(missingSchema.at(POINTER_IS_ERROR).asBoolean());

      var mariaWithSchema = call(
          s,
          McpProtocol.TOOL_LIST_OBJECTS,
          "{\"session\":\"%s\",\"connection\":\"%s\",\"database\":\"inventory\",\"schema\":\"public\"}"
              .formatted(session1, maria.id()));
      assertTrue(mariaWithSchema.at(POINTER_IS_ERROR).asBoolean());
      assertTrue(
          s.agents.waitingRequests().isEmpty(), "invalid calls must not create approval cards");
      assertTrue(rig.servers.calls.isEmpty(), "nothing sent before approval");

      // First request for unconnected pg creates a waiting approval card and sends nothing.
      var pending = call(s, McpProtocol.TOOL_LIST_OBJECTS, connArgs(session1, pg.id()));
      assertFalse(pending.at(POINTER_IS_ERROR).asBoolean());
      assertEquals("pending (request 1)", pending.at(POINTER_TEXT).stringValue());
      assertEquals("pending", pending.at(POINTER_STATUS).stringValue());
      assertEquals(1, pending.at(POINTER_REQUEST).intValue());
      assertTrue(rig.servers.calls.isEmpty(), "nothing read or connected before approval");

      // A waiting approval holds no App.background task: await settles immediately.
      Script.run(AWAIT_FRAME, rig.app, rig.out);
      assertEquals(1, s.agents.waitingRequests().size());

      // Second request in same session while #1 waits is refused with its request number.
      var refused = call(s, McpProtocol.TOOL_LIST_OBJECTS, connArgs(session1, maria.id()));
      assertTrue(refused.at(POINTER_IS_ERROR).asBoolean());
      assertTrue(refused.at(POINTER_TEXT).stringValue().contains("1"), refused.toString());
      assertEquals(1, s.agents.waitingRequests().size());

      // await_approval from another session fails; from same session returns pending.
      var wrongSession = call(s, McpProtocol.TOOL_AWAIT_APPROVAL, awaitArgs(session2, 1));
      assertTrue(wrongSession.at(POINTER_IS_ERROR).asBoolean());
      var stillPending = call(s, McpProtocol.TOOL_AWAIT_APPROVAL, awaitArgs(session1, 1));
      assertEquals("pending (request 1)", stillPending.at(POINTER_TEXT).stringValue());

      // A new request must NOT open or bring forward the Agents tab by itself.
      var mainGroup = s.tabs.main().active();
      assertTrue(mainGroup.tabs().isEmpty(), "new request must not open the Agents tab");

      var waitingTree = rig.openAgents();
      assertInstanceOf(AgentsTab.class, mainGroup.activeTab());
      assertTrue(waitingTree.contains("Agents (1)"), waitingTree);
      assertTrue(waitingTree.contains("Use connection"), waitingTree);
      assertTrue(waitingTree.contains("Client unverified"), waitingTree);
      assertTrue(waitingTree.contains("Claude Code wants to use shop-pg"), waitingTree);
      assertTrue(waitingTree.contains("1 agent approval waiting"), waitingTree);
      assertFalse(waitingTree.contains(PG_HOST), "host must not appear in Agents tab");
      assertFalse(waitingTree.contains("secret_pg_user"), "user must not appear in Agents tab");
      assertFalse(waitingTree.contains(session1), "session handle must not appear");

      // Closing the Agents tab keeps waiting requests and sessions; reopening shows them again.
      Script.run("key W control\n" + OPENED, rig.app, rig.out);
      assertTrue(mainGroup.tabs().isEmpty());
      assertEquals(1, s.agents.waitingRequests().size());
      assertEquals(2, s.agents.sessions().size());
      Script.run("press #agents\n" + OPENED, rig.app, rig.out);
      assertTrue(mainGroup.activeTab() instanceof AgentsTab);

      // Approve connects shop-pg and runs list_objects (databases).
      Script.run("""
          press #approve-request-1
          frame
          """ + SETTLE_CONNECT, rig.app, rig.out);
      assertTrue(s.catalog.connected(pg.id()), "approved connection should be connected");
      assertTrue(s.agents.waitingRequests().isEmpty());
      assertEquals("Agents", ((AgentsTab) mainGroup.activeTab()).tabTitle(s));

      var dbsRes = call(
          s,
          McpProtocol.TOOL_AWAIT_APPROVAL,
          "{\"session\":\"%s\",\"request\":1}".formatted(session1));
      assertFalse(dbsRes.at(POINTER_IS_ERROR).asBoolean(), dbsRes.toString());
      var dbsText = dbsRes.toString();
      assertFalse(dbsText.contains(PG_HOST), dbsText);
      assertFalse(dbsText.contains("secret_pg_user"), dbsText);
      assertFalse(dbsText.contains("pg-secret"), dbsText);
      assertEquals("databases", dbsRes.at(POINTER_LEVEL).stringValue());
      assertEquals("shop", dbsRes.at(POINTER_STRUCTURED + "/databases/0/name").stringValue());

      // Retrying await_approval returns the exact same outcome and never runs a second time.
      int callsAfterFirst = rig.servers.calls.size();
      var dbsRetry = call(
          s,
          McpProtocol.TOOL_AWAIT_APPROVAL,
          "{\"session\":\"%s\",\"request\":1}".formatted(session1));
      assertEquals(dbsRes, dbsRetry);
      assertEquals(callsAfterFirst, rig.servers.calls.size());

      // Subsequent catalog calls on approved connection need no second approval.
      var schemasPending = call(
          s,
          McpProtocol.TOOL_LIST_OBJECTS,
          "{\"session\":\"%s\",\"connection\":\"%s\",\"database\":\"shop\"}"
              .formatted(session1, pg.id()));
      assertTrue(s.agents.waitingRequests().isEmpty());
      Script.run("await\nframe\n", rig.app, rig.out);
      var schemasRes = awaitCompleted(s, session1, schemasPending);
      assertEquals("schemas", schemasRes.at(POINTER_STRUCTURED + "/level").stringValue());
      assertEquals(
          "public", schemasRes.at(POINTER_STRUCTURED + "/schemas/0/name").stringValue());

      var tablesPending = call(
          s,
          McpProtocol.TOOL_LIST_OBJECTS,
          "{\"session\":\"%s\",\"connection\":\"%s\",\"database\":\"shop\",\"schema\":\"public\"}"
              .formatted(session1, pg.id()));
      Script.run("await\nframe\n", rig.app, rig.out);
      var tablesRes = awaitCompleted(s, session1, tablesPending);
      assertEquals("objects", tablesRes.at(POINTER_STRUCTURED + "/level").stringValue());
      var objs = tablesRes.at(POINTER_STRUCTURED + "/objects");
      assertEquals(3, objs.size());
      assertEquals("customers", objs.get(0).get("name").stringValue());
      assertEquals("table", objs.get(0).get("kind").stringValue());
      assertEquals("order_totals", objs.get(2).get("name").stringValue());
      assertEquals("view", objs.get(2).get("kind").stringValue());

      // describe returns columns, foreign keys, and indexes.
      var descPending = call(
          s,
          McpProtocol.TOOL_DESCRIBE,
          "{\"session\":\"%s\",\"connection\":\"%s\",\"database\":\"shop\",\"schema\":\"public\",\"table\":\"orders\"}"
              .formatted(session1, pg.id()));
      Script.run("await\nframe\n", rig.app, rig.out);
      var descRes = awaitCompleted(s, session1, descPending);
      assertFalse(descRes.at(POINTER_IS_ERROR).asBoolean(), descRes.toString());
      var desc = descRes.at(POINTER_STRUCTURED);
      assertEquals("orders", desc.get("table").stringValue());
      assertEquals("table", desc.get("kind").stringValue());
      assertEquals("id", desc.at("/columns/0/name").stringValue());
      assertEquals("bigint", desc.at("/columns/0/type").stringValue());
      assertTrue(desc.at("/columns/0/primaryKey").asBoolean());
      assertEquals(1, desc.at("/columns/0/keyPosition").intValue());
      assertEquals(1, desc.at("/foreignKeys").size());
      assertEquals("outgoing", desc.at("/foreignKeys/0/direction").stringValue());
      assertEquals("public.customers", desc.at("/foreignKeys/0/referencedTable").stringValue());
      assertEquals("cascade", desc.at("/foreignKeys/0/onDelete").stringValue());
      assertEquals(2, desc.at("/indexes").size());
      assertTrue(desc.at("/indexes/0/primary").asBoolean());

      // Unconnected MariaDB without keyring password opens password dialog after Approve.
      // Open a console tab first to verify a new request does NOT bring the Agents tab forward.
      s.openConsole(pg.id(), mainGroup);
      Script.run(OPENED, rig.app, rig.out);
      assertTrue(mainGroup.activeTab() instanceof ConsoleTab);

      var mariaPending = call(
          s,
          McpProtocol.TOOL_LIST_OBJECTS,
          "{\"session\":\"%s\",\"connection\":\"%s\",\"database\":\"inventory\"}"
              .formatted(session1, maria.id()));
      int mariaReq = mariaPending.at(POINTER_STRUCTURED + "/request").intValue();
      Script.run("frame\n", rig.app, rig.out);
      assertTrue(
          mainGroup.activeTab() instanceof ConsoleTab,
          "new waiting request must not bring the Agents tab forward");

      Script.run(
          """
          press role=button label="Agents"
          """ + OPENED + """
          press #approve-request-%d
          frame
          """.formatted(mariaReq) + SETTLE_CONNECT + OPENED, rig.app, rig.out);
      assertTrue(mainGroup.activeTab() instanceof AgentsTab);
      // Password dialog is now open; type password and press Connect.
      Script.run("""
          press #password
          type "maria-pw"
          frame
          press role=button label="Connect"
          frame
          """ + SETTLE_CONNECT, rig.app, rig.out);
      assertTrue(s.catalog.connected(maria.id()));
      var mariaRes = awaitCompleted(s, session1, mariaPending);
      assertFalse(mariaRes.at(POINTER_IS_ERROR).asBoolean(), mariaRes.toString());
      assertEquals("objects", mariaRes.at(POINTER_STRUCTURED + "/level").stringValue());
      assertEquals("items", mariaRes.at(POINTER_STRUCTURED + "/objects/0/name").stringValue());
      assertEquals(
          "low_stock", mariaRes.at(POINTER_STRUCTURED + "/objects/1/name").stringValue());
    }
  }

  @Test
  void rejectWithReasonAndExpirySendNothing(@TempDir Path dir) throws Exception {
    var pg = ConnectionProfile.of(Provider.POSTGRESQL)
        .withName(SHOP_PG)
        .withHost(PG_HOST)
        .withDatabase("shop")
        .withUser("u")
        .withAgentAccess(AgentAccess.READ_ONLY);
    try (var rig = new AgentRig(dir, pg)) {
      var s = rig.app.state();
      rig.secrets.store(pg.id(), "pw".toCharArray());
      // Connect in the tree first so we also prove nothing is read on an already-connected server.
      s.catalog.connect(s, pg.id());
      Script.run("frame\n" + SETTLE_CONNECT, rig.app, rig.out);
      assertTrue(s.catalog.connected(pg.id()));
      int callsBefore = rig.servers.calls.size();

      var session = openSession2026(s, "Claude Code");

      // 1. Reject with a custom reason.
      var req1 = call(s, McpProtocol.TOOL_LIST_OBJECTS, connArgs(session, pg.id()));
      int id1 = req1.at(POINTER_REQUEST).intValue();
      Script.run("""
          press role=button label="Agents"
          """ + OPENED + """
          press #reject-reason-%d
          type "Maintenance window"
          frame
          press #reject-request-%d
          frame
          """.formatted(id1, id1), rig.app, rig.out);
      var out1 = call(s, McpProtocol.TOOL_AWAIT_APPROVAL, awaitArgs(session, id1));
      assertTrue(out1.at(POINTER_IS_ERROR).asBoolean());
      assertTrue(
          out1.at(POINTER_TEXT).stringValue().contains("Maintenance window"), out1.toString());
      assertEquals(callsBefore, rig.servers.calls.size(), "reject must send nothing");

      // 2. Enter on the focused Approve does not approve; then reject without a reason.
      var req2 = call(s, McpProtocol.TOOL_LIST_OBJECTS, connArgs(session, pg.id()));
      int id2 = req2.at(POINTER_REQUEST).intValue();
      Script.run(OPENED + """
          press #reject-reason-%d
          key Tab
          key Tab
          frame
          """.formatted(id2), rig.app, rig.out);
      assertTrue(
          rig.app
              .tree()
              .dump()
              .lines()
              .anyMatch(line -> line.contains("Approve") && line.contains("focused")),
          "Tab reaches Approve");
      Script.run("key Enter\nframe\n", rig.app, rig.out);
      assertEquals(1, s.agents.waitingRequests().size(), "Enter must not approve");
      assertEquals(callsBefore, rig.servers.calls.size(), "Enter must send nothing");
      Script.run(OPENED + "press #reject-request-" + id2 + "\nframe\n", rig.app, rig.out);
      var out2 = call(s, McpProtocol.TOOL_AWAIT_APPROVAL, awaitArgs(session, id2));
      assertTrue(out2.at(POINTER_IS_ERROR).asBoolean());
      assertEquals("Request rejected by user.", out2.at(POINTER_TEXT).stringValue());
      assertEquals(
          callsBefore, rig.servers.calls.size(), "reject without reason must send nothing");

      // 3. 10-minute expiry via injectable clock sends nothing; session remains alive to read
      // error.
      var req3 = call(s, McpProtocol.TOOL_LIST_OBJECTS, connArgs(session, pg.id()));
      int id3 = req3.at(POINTER_REQUEST).intValue();
      rig.clock.advance(Duration.ofMinutes(9));
      s.agents.pruneIdle(s);
      assertEquals(1, s.agents.waitingRequests().size(), "still waiting at 9 minutes");
      rig.clock.advance(Duration.ofMinutes(1));
      var out3 = call(s, McpProtocol.TOOL_AWAIT_APPROVAL, awaitArgs(session, id3));
      assertTrue(out3.at(POINTER_IS_ERROR).asBoolean());
      assertTrue(out3.at(POINTER_TEXT).stringValue().contains("expired"), out3.toString());
      assertTrue(s.agents.waitingRequests().isEmpty());
      assertEquals(callsBefore, rig.servers.calls.size(), "expiry must send nothing");
    }
  }

  @Test
  void cancellationUnder20251125WithdrawsWaitingAndCancelsRunningRead(@TempDir Path dir)
      throws Exception {
    var pg = ConnectionProfile.of(Provider.POSTGRESQL)
        .withName(SHOP_PG)
        .withHost(PG_HOST)
        .withDatabase("shop")
        .withUser("u")
        .withAgentAccess(AgentAccess.READ_ONLY);
    try (var rig = new AgentRig(dir, pg)) {
      var s = rig.app.state();
      rig.secrets.store(pg.id(), "pw".toCharArray());
      s.catalog.connect(s, pg.id());
      Script.run("frame\n" + SETTLE_CONNECT, rig.app, rig.out);
      assertTrue(s.catalog.connected(pg.id()));
      int callsBefore = rig.servers.calls.size();

      var initRes = s.agents.dispatchPost(s, Map.of(), """
          {
            "jsonrpc": "2.0",
            "id": 1,
            "method": "initialize",
            "params": { "protocolVersion": "2025-11-25", "capabilities": {} }
          }""".getBytes(StandardCharsets.UTF_8));
      var transportId = initRes.headers().get(McpProtocol.HEADER_SESSION_ID);
      var legacyHeaders = Map.of(McpProtocol.HEADER_SESSION_ID, List.of(transportId));

      var openRes = s.agents.dispatchPost(s, legacyHeaders, """
          {
            "jsonrpc": "2.0",
            "id": 2,
            "method": "tools/call",
            "params": { "name": "open_session", "arguments": { "client": "Legacy" } }
          }""".getBytes(StandardCharsets.UTF_8));
      var session = json(openRes).at(POINTER_STRUCTURED + "/session").stringValue();

      // Waiting request cancelled by notifications/cancelled is withdrawn unsent.
      var listRes = s.agents.dispatchPost(
          s, legacyHeaders, """
          {
            "jsonrpc": "2.0",
            "id": 42,
            "method": "tools/call",
            "params": {
              "name": "list_objects",
              "arguments": { "session": "%s", "connection": "%s" }
            }
          }""".formatted(session, pg.id()).getBytes(StandardCharsets.UTF_8));
      int req1 = json(listRes).at(POINTER_REQUEST).intValue();
      assertEquals(1, s.agents.waitingRequests().size());

      var cancelWaiting =
          s.agents.dispatchPost(s, legacyHeaders, """
          {
            "jsonrpc": "2.0",
            "method": "notifications/cancelled",
            "params": { "requestId": 42 }
          }""".getBytes(StandardCharsets.UTF_8));
      assertEquals(202, cancelWaiting.status());
      assertTrue(s.agents.waitingRequests().isEmpty());
      assertEquals(callsBefore, rig.servers.calls.size());
      var afterCancel = call(s, McpProtocol.TOOL_AWAIT_APPROVAL, awaitArgs(session, req1));
      assertTrue(afterCancel.at(POINTER_IS_ERROR).asBoolean());
      assertTrue(afterCancel.at(POINTER_TEXT).stringValue().contains("cancelled"));

      // Approve connection, hold schemas read on FakeServers, then cancel the running read.
      var approveFirst = s.agents.dispatchPost(
          s, legacyHeaders, """
          {
            "jsonrpc": "2.0",
            "id": 43,
            "method": "tools/call",
            "params": {
              "name": "list_objects",
              "arguments": { "session": "%s", "connection": "%s" }
            }
          }""".formatted(session, pg.id()).getBytes(StandardCharsets.UTF_8));
      int req2 = json(approveFirst).at(POINTER_REQUEST).intValue();
      Script.run("""
          press role=button label="Agents"
          """ + OPENED + """
          press #approve-request-%d
          frame
          await
          frame
          """.formatted(req2), rig.app, rig.out);

      rig.servers.hold("schemas " + PG_HOST + "/shop");
      var runningCall = s.agents.dispatchPost(
          s, legacyHeaders, """
          {
            "jsonrpc": "2.0",
            "id": 44,
            "method": "tools/call",
            "params": {
              "name": "list_objects",
              "arguments": { "session": "%s", "connection": "%s", "database": "shop" }
            }
          }""".formatted(session, pg.id()).getBytes(StandardCharsets.UTF_8));
      int req3 = json(runningCall).at(POINTER_REQUEST).intValue();
      var schemasKey = "schemas " + PG_HOST + "/shop";
      assertTrue(rig.servers.awaitCall(schemasKey, Duration.ofSeconds(5)), "the read started");
      var cancelRunning =
          s.agents.dispatchPost(s, legacyHeaders, """
          {
            "jsonrpc": "2.0",
            "method": "notifications/cancelled",
            "params": { "requestId": 44 }
          }""".getBytes(StandardCharsets.UTF_8));
      assertEquals(202, cancelRunning.status());
      // The read ends while its gate is still closed: cancelling stops it, not only its outcome.
      long until = System.nanoTime() + Duration.ofSeconds(5).toNanos();
      while (!rig.servers.interrupted.contains(schemasKey) && System.nanoTime() < until) {
        Thread.onSpinWait();
      }
      assertTrue(rig.servers.interrupted.contains(schemasKey), "cancel interrupts the read");
      rig.servers.openAll();
      Script.run(AWAIT_FRAME, rig.app, rig.out);
      var out3 = call(s, McpProtocol.TOOL_AWAIT_APPROVAL, awaitArgs(session, req3));
      assertTrue(out3.at(POINTER_IS_ERROR).asBoolean());
      assertTrue(out3.at(POINTER_TEXT).stringValue().contains("cancelled"));
    }
  }

  @Test
  void revocationOnLowerDisconnectChangeDeleteAndPause(@TempDir Path dir) throws Exception {
    var pg = ConnectionProfile.of(Provider.POSTGRESQL)
        .withName(SHOP_PG)
        .withHost(PG_HOST)
        .withDatabase("shop")
        .withUser("u")
        .withAgentAccess(AgentAccess.READ_WRITE);
    try (var rig = new AgentRig(dir, pg)) {
      var s = rig.app.state();
      rig.secrets.store(pg.id(), "pw".toCharArray());
      s.catalog.connect(s, pg.id());
      Script.run("frame\n" + SETTLE_CONNECT, rig.app, rig.out);
      assertTrue(s.catalog.connected(pg.id()));

      var s1 = openSession2026(s, "ClientA");
      var s2 = openSession2026(s, "ClientB");

      // Approve pg for s1.
      var initReq = call(s, McpProtocol.TOOL_LIST_OBJECTS, connArgs(s1, pg.id()));
      int r1 = initReq.at(POINTER_REQUEST).intValue();
      Script.run("""
          press role=button label="Agents"
          """ + OPENED + """
          press #approve-request-%d
          frame
          await
          frame
          """.formatted(r1), rig.app, rig.out);

      // Pause blocks new requests and disables Approve; resume restores both.
      var waitS2 = call(s, McpProtocol.TOOL_LIST_OBJECTS, connArgs(s2, pg.id()));
      int r2 = waitS2.at(POINTER_REQUEST).intValue();
      s.agents.pause(pg.id());
      var whilePaused = call(s, McpProtocol.TOOL_LIST_OBJECTS, connArgs(s1, pg.id()));
      assertTrue(whilePaused.at(POINTER_IS_ERROR).asBoolean());
      assertTrue(whilePaused.at(POINTER_TEXT).stringValue().contains("temporarily unavailable"));
      s.agents.resume(pg.id());

      // 1. Lowering Agents (READ_WRITE -> READ_ONLY) rejects s2's waiting request unsent and
      // revokes s1's use.
      int callsBeforeLower = rig.servers.calls.size();
      var lowered = pg.withAgentAccess(AgentAccess.READ_ONLY);
      s.put(lowered);
      Script.run(AWAIT_FRAME, rig.app, rig.out);
      var r2Out = call(s, McpProtocol.TOOL_AWAIT_APPROVAL, awaitArgs(s2, r2));
      assertTrue(r2Out.at(POINTER_IS_ERROR).asBoolean());
      assertTrue(r2Out.at(POINTER_TEXT).stringValue().contains("lowered"));
      assertEquals(callsBeforeLower, rig.servers.calls.size());

      // Next call in s1 asks again!
      var askAgain1 = call(s, McpProtocol.TOOL_LIST_OBJECTS, connArgs(s1, pg.id()));
      assertEquals(1, s.agents.waitingRequests().size());
      int r3 = askAgain1.at(POINTER_REQUEST).intValue();
      Script.run(
          OPENED + "press #approve-request-" + r3 + "\nframe\n" + AWAIT_FRAME, rig.app, rig.out);

      // Color-only change and raising Agents do NOT revoke s1.
      var raised = lowered.withColor(Color.RED).withAgentAccess(AgentAccess.READ_WRITE);
      s.put(raised);
      Script.run(AWAIT_FRAME, rig.app, rig.out);
      call2026(s, McpProtocol.TOOL_LIST_OBJECTS, connArgs(s1, pg.id()));
      assertTrue(s.agents.waitingRequests().isEmpty(), "color/raising should not revoke");
      Script.run(AWAIT_FRAME, rig.app, rig.out);

      // 2. Disconnect rejects s2's waiting request unsent and revokes s1.
      var waitBeforeDisc = call(s, McpProtocol.TOOL_LIST_OBJECTS, connArgs(s2, pg.id()));
      int rDisc = waitBeforeDisc.at(POINTER_REQUEST).intValue();
      int callsBeforeDisc = rig.servers.calls.size();
      s.catalog.disconnect(s, pg.id());
      Script.run("frame\n", rig.app, rig.out);
      var discOut = call(s, McpProtocol.TOOL_AWAIT_APPROVAL, awaitArgs(s2, rDisc));
      assertTrue(discOut.at(POINTER_IS_ERROR).asBoolean());
      assertTrue(discOut.at(POINTER_TEXT).stringValue().contains("disconnected"));
      assertEquals(callsBeforeDisc, rig.servers.calls.size());

      // Next call in s1 asks again after disconnect.
      var afterDisc = call(s, McpProtocol.TOOL_LIST_OBJECTS, connArgs(s1, pg.id()));
      assertEquals(1, s.agents.waitingRequests().size());
      int rAfterDisc = afterDisc.at(POINTER_REQUEST).intValue();

      // 3. Profile change rejects waiting request unsent.
      s.put(raised.withName("shop-pg-renamed"));
      Script.run(AWAIT_FRAME, rig.app, rig.out);
      var changedOut = call(s, McpProtocol.TOOL_AWAIT_APPROVAL, awaitArgs(s1, rAfterDisc));
      assertTrue(changedOut.at(POINTER_IS_ERROR).asBoolean());
      assertTrue(changedOut.at(POINTER_TEXT).stringValue().contains("changed"));

      // 4. Deletion rejects waiting request unsent.
      var waitBeforeDel = call(s, McpProtocol.TOOL_LIST_OBJECTS, connArgs(s1, pg.id()));
      int rDel = waitBeforeDel.at(POINTER_REQUEST).intValue();
      s.discard(s.profile(pg.id()));
      Script.run(AWAIT_FRAME, rig.app, rig.out);
      var delOut = call(s, McpProtocol.TOOL_AWAIT_APPROVAL, awaitArgs(s1, rDel));
      assertTrue(delOut.at(POINTER_IS_ERROR).asBoolean());
      assertTrue(delOut.at(POINTER_TEXT).stringValue().contains("deleted"));
    }
  }
}
