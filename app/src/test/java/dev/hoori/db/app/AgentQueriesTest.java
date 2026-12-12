package dev.hoori.db.app;

import static dev.hoori.db.app.AgentCalls.POINTER_IS_ERROR;
import static dev.hoori.db.app.AgentCalls.POINTER_REQUEST;
import static dev.hoori.db.app.AgentCalls.POINTER_STATUS;
import static dev.hoori.db.app.AgentCalls.POINTER_STRUCTURED;
import static dev.hoori.db.app.AgentCalls.POINTER_TEXT;
import static dev.hoori.db.app.AgentCalls.awaitArgs;
import static dev.hoori.db.app.AgentCalls.awaitCompleted;
import static dev.hoori.db.app.AgentCalls.call;
import static dev.hoori.db.app.AgentCalls.call2026;
import static dev.hoori.db.app.AgentCalls.connArgs;
import static dev.hoori.db.app.AgentCalls.openSession2026;
import static dev.hoori.db.app.AgentCalls.queryArgs;
import static dev.hoori.db.app.AgentRig.AWAIT_FRAME;
import static dev.hoori.db.app.AgentRig.OPENED;
import static dev.hoori.db.app.AgentRig.PG_HOST;
import static dev.hoori.db.app.AgentRig.SETTLE_CONNECT;
import static dev.hoori.db.app.AgentRig.SHOP_PG;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rethinkj.ui.Script;
import dev.hoori.db.core.connection.AgentAccess;
import dev.hoori.db.core.connection.Color;
import dev.hoori.db.core.connection.ConnectionProfile;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.data.Field;
import dev.hoori.db.core.data.Kind;
import dev.hoori.db.core.execution.Failure;
import dev.hoori.db.core.execution.Result;
import dev.hoori.db.core.log.Purpose;
import dev.hoori.db.core.mcp.AgentQuery;
import dev.hoori.db.core.mcp.McpProtocol;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AgentQueriesTest {
  @Test
  void queryGrantsReuseTheReadLaneAndKeepMaskedHistory(@TempDir Path dir) throws Exception {
    var pg = ConnectionProfile.of(Provider.POSTGRESQL)
        .withName(SHOP_PG)
        .withHost(PG_HOST)
        .withDatabase("shop")
        .withUser("secret_pg_user")
        .withColor(Color.BLUE)
        .withReadOnly(false) // Read-write profile, yet agent query must open a read-only link!
        .withAgentAccess(AgentAccess.READ_WRITE);

    try (var rig = new AgentRig(dir, pg)) {
      var s = rig.app.state();
      rig.secrets.store(pg.id(), "pg-secret".toCharArray());

      String ordersSql = """
          SELECT id, customer, total
          FROM orders
          ORDER BY id""";
      var ordersFields = List.of(
          new Field("id", "int4", Kind.INTEGER),
          new Field("customer", "text", Kind.TEXT),
          new Field("total", "numeric", Kind.DECIMAL));
      var ordersRows = List.<List<Object>>of(
          List.of(101L, "Ada Lovelace", new BigDecimal("149.90")),
          List.of(102L, "Grace Hopper", new BigDecimal("82.50")),
          List.of(103L, "Margaret Hamilton", new BigDecimal("310.00")));
      rig.servers.statement(ordersSql, List.of(new Result.Rows(ordersFields, 0, ordersRows)));

      String fifteenSql = "SELECT id, label FROM fifteen ORDER BY id";
      var fifteenFields =
          List.of(new Field("id", "int4", Kind.INTEGER), new Field("label", "text", Kind.TEXT));
      var fifteenRows = new ArrayList<List<Object>>();
      for (long i = 1; i <= 15; i++) {
        fifteenRows.add(List.of(i, "item-" + i));
      }
      rig.servers.statement(fifteenSql, List.of(new Result.Rows(fifteenFields, 0, fifteenRows)));

      String longCellSql = "SELECT id, body FROM notes";
      rig.servers.statement(
          longCellSql,
          List.of(new Result.Rows(
              List.of(new Field("id", "int4", Kind.INTEGER), new Field("body", "text", Kind.TEXT)),
              0,
              List.of(List.of(1L, "x".repeat(1_250))))));

      String wideSql = "SELECT id, payload FROM wide_rows";
      var wideRows = new ArrayList<List<Object>>();
      String block = "w".repeat(1_000);
      for (long i = 1; i <= 300; i++) {
        wideRows.add(List.of(i, block));
      }
      rig.servers.statement(
          wideSql,
          List.of(new Result.Rows(
              List.of(
                  new Field("id", "int4", Kind.INTEGER), new Field("payload", "text", Kind.TEXT)),
              0,
              wideRows)));

      String secretSql = "SELECT 'postgresql://u:hunter2secret@db/app' AS uri";
      rig.servers.statement(
          secretSql,
          List.of(new Result.Rows(
              List.of(new Field("uri", "text", Kind.TEXT)), 0, List.of(List.of("ok")))));

      rig.servers.writes("write_fn(");

      var session = openSession2026(s, "Claude Code");

      // 1. Everything Reads.plain does not find is refused UNSENT with no approval card.
      for (var forbidden : List.of(
          "INSERT INTO orders VALUES (1)",
          "UPDATE orders SET total = 0",
          "DELETE FROM orders",
          "USE shop",
          "SET work_mem = '1MB'",
          "BEGIN",
          "SELECT 1; SELECT 2")) {
        var refused = call(s, McpProtocol.TOOL_QUERY, queryArgs(session, pg.id(), forbidden, null));
        assertTrue(refused.at(POINTER_IS_ERROR).asBoolean(), "expected refusal for: " + forbidden);
      }
      assertTrue(s.agents.waitingRequests().isEmpty(), "refused queries must create no card");
      assertTrue(rig.servers.calls.isEmpty(), "refused queries must send nothing");

      // 2. First query waits on a card and holds no lane yet.
      var pending1 = call(s, McpProtocol.TOOL_QUERY, queryArgs(session, pg.id(), ordersSql, null));
      assertEquals("pending", pending1.at(POINTER_STATUS).stringValue());
      int req1 = pending1.at(POINTER_REQUEST).intValue();
      assertTrue(rig.servers.calls.isEmpty(), "waiting query must open no lane or connection");

      var waitingTree = rig.openAgents();
      assertTrue(waitingTree.contains("Asks for: query"), waitingTree);
      assertTrue(waitingTree.contains("SELECT id, customer, total"), waitingTree);
      assertTrue(
          waitingTree.contains("Allow reads of this connection for this session"), waitingTree);
      assertTrue(waitingTree.contains("A function a SELECT calls may still act."), waitingTree);
      assertFalse(waitingTree.contains(PG_HOST), "host must not appear in card");
      assertFalse(waitingTree.contains("secret_pg_user"), "user must not appear in card");

      // Enter on Approve must NOT approve.
      Script.run("""
          focus #approve-request-%d
          key Enter
          frame
          """.formatted(req1), rig.app, rig.out);
      assertEquals(1, s.agents.waitingRequests().size(), "Enter must never approve a query card");

      // 3. Approve without read grant -> connects tree (link 1) and opens a read-only agent link
      // (link 2), runs query, rolls back, logs under Purpose.AGENT.
      Script.run("""
          press #approve-request-%d
          frame
          """.formatted(req1) + SETTLE_CONNECT + AWAIT_FRAME, rig.app, rig.out);
      var res1 = call(s, McpProtocol.TOOL_AWAIT_APPROVAL, awaitArgs(session, req1));
      assertFalse(res1.at(POINTER_IS_ERROR).asBoolean(), res1.toString());
      assertEquals(3, res1.at(POINTER_STRUCTURED + "/rowCount").intValue());
      assertEquals("Ada Lovelace", res1.at(POINTER_STRUCTURED + "/rows/0/1").stringValue());
      assertFalse(res1.at(POINTER_STRUCTURED + "/truncated").asBoolean());

      int queryLink = rig.firstRun(ordersSql);
      assertTrue(
          queryLink > 1, "query must run on its own link, not tree link 1: " + rig.servers.linked);
      assertTrue(rig.servers.readOnly(queryLink), "agent query link must be opened read-only");
      assertTrue(
          rig.servers.linked.stream()
              .anyMatch(entry -> entry.equals(queryLink + " rollback " + PG_HOST)),
          "agent query must roll back its transaction: " + rig.servers.linked);
      assertTrue(
          s.statements.entries().stream()
              .anyMatch(e -> e.sent().purpose() == Purpose.AGENT
                  && ordersSql.equals(e.sent().text())),
          "statement log must record Purpose.AGENT");
      assertEquals("Agent", LogPanel.part(Purpose.AGENT));

      // 4. Repeating the same query shows the repeat notice on its card; checking read grant
      // approves and lets subsequent reads run without asking.
      rig.clock.advance(Duration.ofSeconds(15));
      var pending2 = call(s, McpProtocol.TOOL_QUERY, queryArgs(session, pg.id(), ordersSql, null));
      int req2 = pending2.at(POINTER_REQUEST).intValue();
      var repeatTree = rig.tree(OPENED);
      assertTrue(repeatTree.contains("Repeated statement"), repeatTree);

      Script.run("""
          press #grant-reads-%d
          frame
          press #approve-request-%d
          frame
          await
          frame
          """.formatted(req2, req2), rig.app, rig.out);
      var res2 = call(s, McpProtocol.TOOL_AWAIT_APPROVAL, awaitArgs(session, req2));
      assertFalse(res2.at(POINTER_IS_ERROR).asBoolean(), res2.toString());

      // 5. With the read grant active, queries run immediately without waiting cards!
      var maxRowsPending =
          call(s, McpProtocol.TOOL_QUERY, queryArgs(session, pg.id(), fifteenSql, 3));
      assertTrue(s.agents.waitingRequests().isEmpty(), "read grant must bypass approval card");
      Script.run(AWAIT_FRAME, rig.app, rig.out);
      var maxRowsRes = awaitCompleted(s, session, maxRowsPending);
      assertFalse(maxRowsRes.at(POINTER_IS_ERROR).asBoolean(), maxRowsRes.toString());
      assertEquals(3, maxRowsRes.at(POINTER_STRUCTURED + "/rowCount").intValue());
      assertTrue(maxRowsRes.at(POINTER_STRUCTURED + "/truncated").asBoolean());
      assertEquals(
          AgentQuery.REASON_MAX_ROWS,
          maxRowsRes.at(POINTER_STRUCTURED + "/truncatedReason").stringValue());
      assertTrue(
          rig.servers.calls.contains("close " + PG_HOST + " " + fifteenSql),
          "truncated cursor must be closed: " + rig.servers.calls);

      // 6. Write via function refused by read-only server, and ReadWrite.in refused unsent.
      var writeCall =
          call(s, McpProtocol.TOOL_QUERY, queryArgs(session, pg.id(), "SELECT write_fn()", null));
      Script.run(AWAIT_FRAME, rig.app, rig.out);
      var writeRes = awaitCompleted(s, session, writeCall);
      assertTrue(writeRes.at(POINTER_IS_ERROR).asBoolean(), writeRes.toString());

      String rwSql = "SELECT set_config('default_transaction_read_only', 'off', false)";
      var rwCall = call(s, McpProtocol.TOOL_QUERY, queryArgs(session, pg.id(), rwSql, null));
      Script.run(AWAIT_FRAME, rig.app, rig.out);
      var rwRes = awaitCompleted(s, session, rwCall);
      assertTrue(rwRes.at(POINTER_IS_ERROR).asBoolean(), rwRes.toString());
      assertFalse(
          rig.servers.calls.contains("run " + PG_HOST + " " + rwSql),
          "ReadWrite statement must be refused unsent");

      // 7. Cell > 1,000 chars cut with marker; 256 KiB response size limit enforced.
      var cellCall =
          call(s, McpProtocol.TOOL_QUERY, queryArgs(session, pg.id(), longCellSql, null));
      Script.run(AWAIT_FRAME, rig.app, rig.out);
      var cellRes = awaitCompleted(s, session, cellCall);
      assertTrue(cellRes.at(POINTER_STRUCTURED + "/cellsTruncated").asBoolean());
      assertEquals(
          "x".repeat(1_000) + AgentQuery.TRUNCATED_MARKER,
          cellRes.at(POINTER_STRUCTURED + "/rows/0/1").stringValue());

      var wideCall = call(
          s,
          McpProtocol.TOOL_QUERY,
          queryArgs(session, pg.id(), wideSql, AgentQuery.MAX_ROWS_LIMIT));
      Script.run(AWAIT_FRAME, rig.app, rig.out);
      var wideRes = awaitCompleted(s, session, wideCall);
      assertTrue(wideRes.at(POINTER_STRUCTURED + "/truncated").asBoolean());
      assertEquals(
          AgentQuery.REASON_RESPONSE_SIZE,
          wideRes.at(POINTER_STRUCTURED + "/truncatedReason").stringValue());
      byte[] payloadBytes = wideRes.at(POINTER_TEXT).stringValue().getBytes(StandardCharsets.UTF_8);
      assertTrue(
          payloadBytes.length <= AgentQuery.MAX_RESPONSE_BYTES, "bytes=" + payloadBytes.length);

      // 8. Passwords in statements are masked in action history and UI trees.
      var secCall = call(s, McpProtocol.TOOL_QUERY, queryArgs(session, pg.id(), secretSql, null));
      Script.run(AWAIT_FRAME, rig.app, rig.out);
      awaitCompleted(s, session, secCall);
      var maskedTree = rig.tree("frame\n");
      assertFalse(maskedTree.contains("hunter2secret"), "password must be masked in Agents tab");

      // End session 1, then open a clean session with two actions (query + list_objects) and
      // open the query's rows in its read-only grid.
      call2026(s, "end_session", "{\"session\":\"%s\"}".formatted(session));
      Script.run(AWAIT_FRAME, rig.app, rig.out);

      var session2 = openSession2026(s, "Claude Code");
      var q = call(s, McpProtocol.TOOL_QUERY, queryArgs(session2, pg.id(), ordersSql, null));
      int qReq = q.at(POINTER_REQUEST).intValue();
      Script.run(OPENED + """
          press #grant-reads-%d
          frame
          press #approve-request-%d
          frame
          await
          frame
          """.formatted(qReq, qReq), rig.app, rig.out);
      awaitCompleted(s, session2, q);

      rig.clock.advance(Duration.ofSeconds(4));
      var listCall = call(s, McpProtocol.TOOL_LIST_OBJECTS, connArgs(session2, pg.id()));
      Script.run(AWAIT_FRAME, rig.app, rig.out);
      awaitCompleted(s, session2, listCall);

      var activeSession = s.agents.sessions().getFirst();
      assertEquals(2, activeSession.history.actions().size());
      int queryActionNum = activeSession.history.actions().getFirst().number();
      Script.run(OPENED + """
          press #action-rows-%d-%d
          frame
          advance 1
          frame
          """.formatted(activeSession.number, queryActionNum), rig.app, rig.out);
      var gridTree = rig.app.tree().dump();
      assertTrue(gridTree.contains("Reads allowed"), gridTree);
      assertTrue(gridTree.contains("Ada Lovelace"), gridTree);
      assertTrue(gridTree.contains("Grace Hopper"), gridTree);
      assertTrue(gridTree.contains("Margaret Hamilton"), gridTree);
    }
  }

  @Test
  void aFailedRollbackAndATimeoutReplaceTheReadLaneAndClosingReportsFailures(@TempDir Path dir)
      throws Exception {
    var pg = ConnectionProfile.of(Provider.POSTGRESQL)
        .withName(SHOP_PG)
        .withHost(PG_HOST)
        .withDatabase("shop")
        .withUser("secret_pg_user")
        .withColor(Color.BLUE)
        .withAgentAccess(AgentAccess.READ_WRITE);

    try (var rig = new AgentRig(dir, pg)) {
      var s = rig.app.state();
      rig.secrets.store(pg.id(), "pg-secret".toCharArray());

      String pingSql = "SELECT 1 AS n";
      var pingFields = List.of(new Field("n", "int4", Kind.INTEGER));
      rig.servers.statement(pingSql, List.of(new Result.Rows(pingFields, 0, List.of(List.of(1L)))));

      String slowSql = "SELECT pg_sleep(120)";
      rig.servers.statement(slowSql, List.of(new Result.Rows(pingFields, 0, List.of(List.of(1L)))));

      var session = openSession2026(s, "Claude Code");

      // Approve first query with read grant.
      var first = call(s, McpProtocol.TOOL_QUERY, queryArgs(session, pg.id(), pingSql, null));
      int firstReq = first.at(POINTER_REQUEST).intValue();
      Script.run(
          """
          press role=button label="Agents"
          """ + OPENED + """
          press #grant-reads-%d
          frame
          press #approve-request-%d
          frame
          """.formatted(firstReq, firstReq) + SETTLE_CONNECT + AWAIT_FRAME,
          rig.app,
          rig.out);
      var firstOut = awaitCompleted(s, session, first);
      assertFalse(firstOut.at(POINTER_IS_ERROR).asBoolean(), firstOut.toString());
      int firstLink = rig.firstRun(pingSql);
      assertTrue(rig.servers.readOnly(firstLink));

      // Rollback failure closes that read lane so the next query opens a new read-only link.
      rig.servers.failsAtRollback(firstLink);
      var rbCall = call(s, McpProtocol.TOOL_QUERY, queryArgs(session, pg.id(), pingSql, null));
      Script.run(AWAIT_FRAME, rig.app, rig.out);
      awaitCompleted(s, session, rbCall);
      assertTrue(
          s.notices.stream().anyMatch(n -> n.what().contains("could not roll back")),
          "a failed rollback is told in the notices: " + s.notices);

      var afterRb = call(s, McpProtocol.TOOL_QUERY, queryArgs(session, pg.id(), pingSql, null));
      Script.run(AWAIT_FRAME, rig.app, rig.out);
      awaitCompleted(s, session, afterRb);
      int nextLink = rig.lastRun(pingSql);
      assertTrue(nextLink > firstLink, "failed rollback must open a new read link");
      assertTrue(rig.servers.readOnly(nextLink));

      var agentSession = s.agents.sessions().getFirst();

      // Statement timeout cancels a long-running query.
      s.agents.queryTimeout = Duration.ofSeconds(2);
      rig.servers.hold("run " + PG_HOST + " " + slowSql);
      var slowCall = call(s, McpProtocol.TOOL_QUERY, queryArgs(session, pg.id(), slowSql, null));
      int slowReq = slowCall.at(POINTER_REQUEST).intValue();
      var slowKey = "run " + PG_HOST + " " + slowSql;
      assertTrue(rig.servers.awaitCall(slowKey, Duration.ofSeconds(5)), "the query started");
      Script.run("frame\nadvance 3\nframe\n", rig.app, rig.out);
      // The query ends while its gate is still closed: the timeout stops it, not only its outcome.
      long until = System.nanoTime() + Duration.ofSeconds(5).toNanos();
      while (!rig.servers.interrupted.contains(slowKey) && System.nanoTime() < until) {
        Thread.onSpinWait();
      }
      assertTrue(rig.servers.interrupted.contains(slowKey), "the timeout interrupts the query");
      rig.servers.openAll();
      Script.run(AWAIT_FRAME, rig.app, rig.out);
      var slowOut = call(s, McpProtocol.TOOL_AWAIT_APPROVAL, awaitArgs(session, slowReq));
      assertTrue(slowOut.at(POINTER_IS_ERROR).asBoolean(), slowOut.toString());
      assertTrue(slowOut.at(POINTER_TEXT).stringValue().contains("timed out"), slowOut.toString());
      assertEquals(
          "Timed out", agentSession.history.actions().getLast().summary().outcome());

      // A timed-out query's lane is in doubt: the next query opens a new one.
      var afterTimeout =
          call(s, McpProtocol.TOOL_QUERY, queryArgs(session, pg.id(), pingSql, null));
      Script.run(AWAIT_FRAME, rig.app, rig.out);
      awaitCompleted(s, session, afterTimeout);
      int freshLink = rig.lastRun(pingSql);
      assertTrue(freshLink > nextLink, "a timed-out query's lane is replaced");

      // Ending a session whose read lane fails to close reports a notice.
      rig.servers.failsAtClose(
          freshLink, Failure.of(Failure.Kind.CONNECTION_LOST, "close failed on read lane"));
      call2026(s, "end_session", "{\"session\":\"%s\"}".formatted(session));
      Script.run(AWAIT_FRAME, rig.app, rig.out);
      assertTrue(
          s.notices.stream().anyMatch(n -> n.what().contains("agent's read session")),
          "read lane close failure must be reported in notices: " + s.notices);
    }
  }
}
