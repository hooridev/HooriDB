package dev.hoori.db.app;

import static dev.hoori.db.app.AgentCalls.POINTER_IS_ERROR;
import static dev.hoori.db.app.AgentCalls.POINTER_REQUEST;
import static dev.hoori.db.app.AgentCalls.POINTER_STRUCTURED;
import static dev.hoori.db.app.AgentCalls.POINTER_TEXT;
import static dev.hoori.db.app.AgentCalls.approveWaiting;
import static dev.hoori.db.app.AgentCalls.awaitArgs;
import static dev.hoori.db.app.AgentCalls.call;
import static dev.hoori.db.app.AgentCalls.call2026;
import static dev.hoori.db.app.AgentCalls.connArgs;
import static dev.hoori.db.app.AgentCalls.executeArgs;
import static dev.hoori.db.app.AgentCalls.json;
import static dev.hoori.db.app.AgentCalls.openSession2026;
import static dev.hoori.db.app.AgentRig.AWAIT_FRAME;
import static dev.hoori.db.app.AgentRig.OPENED;
import static dev.hoori.db.app.AgentRig.PG_HOST;
import static dev.hoori.db.app.AgentRig.SETTLE_CONNECT;
import static dev.hoori.db.app.AgentRig.SHOP_PG;
import static dev.hoori.db.app.AgentRig.pumpUntil;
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
import dev.hoori.db.core.execution.Message;
import dev.hoori.db.core.execution.Result;
import dev.hoori.db.core.mcp.AgentExecute;
import dev.hoori.db.core.mcp.McpProtocol;
import dev.hoori.db.core.query.QueryException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AgentTransactionsTest {
  @Test
  void rollbackWithdrawsWaitingWaitsForRunningExecuteRefusedDuringCommitAndUncertainCommit(
      @TempDir Path dir) throws Exception {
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

      String insert1 = "INSERT INTO orders VALUES (1)";
      String insert2 = "INSERT INTO orders VALUES (2)";
      String slowInsert = "INSERT INTO orders VALUES (3)";
      rig.servers.statement(insert1, List.of(new Result.Count(1)));
      rig.servers.statement(insert2, List.of(new Result.Count(1)));
      rig.servers.statement(slowInsert, List.of(new Result.Count(1)));

      var session = openSession2026(s, "Claude Code");

      // Open transaction with insert1.
      var ex1 = call(s, McpProtocol.TOOL_EXECUTE, executeArgs(session, pg.id(), "shop", insert1));
      int ex1Req = ex1.at(POINTER_REQUEST).intValue();
      Script.run(
          """
          press role=button label="Agents"
          """ + OPENED + """
          press #approve-request-%d
          frame
          """.formatted(ex1Req) + SETTLE_CONNECT + AWAIT_FRAME, rig.app, rig.out);
      assertFalse(rig.awaitDone(session, ex1).at(POINTER_IS_ERROR).asBoolean());

      // 1. Waiting request is withdrawn by rollback (no approval needed for rollback).
      var waiting2 =
          call(s, McpProtocol.TOOL_EXECUTE, executeArgs(session, pg.id(), null, insert2));
      int waiting2Req = waiting2.at(POINTER_REQUEST).intValue();
      assertEquals(1, s.agents.waitingRequests().size());

      var rbCall = call(s, McpProtocol.TOOL_ROLLBACK, connArgs(session, pg.id()));
      assertTrue(s.agents.waitingRequests().isEmpty(), "waiting request must be withdrawn");
      var withdrawnOut = call(s, McpProtocol.TOOL_AWAIT_APPROVAL, awaitArgs(session, waiting2Req));
      assertTrue(withdrawnOut.at(POINTER_IS_ERROR).asBoolean(), withdrawnOut.toString());
      assertTrue(
          withdrawnOut.at(POINTER_TEXT).stringValue().contains("withdrawn"),
          withdrawnOut.toString());

      var rbOut = rig.awaitDone(session, rbCall);
      assertFalse(rbOut.at(POINTER_IS_ERROR).asBoolean(), rbOut.toString());
      assertTrue(rbOut.at("/result/structuredContent/rolledBack").booleanValue());
      assertTrue(rig.servers.calls.contains("run " + PG_HOST + " ROLLBACK"));
      assertFalse(rig.servers.calls.contains("run " + PG_HOST + " COMMIT"));
      assertEquals(0, s.agents.openTransactionCount());

      // 2. Rollback waits for a running execute to settle before sending ROLLBACK.
      rig.servers.calls.clear();
      String slowKey = "run " + PG_HOST + " " + slowInsert;
      rig.servers.hold(slowKey);
      var exSlow =
          call(s, McpProtocol.TOOL_EXECUTE, executeArgs(session, pg.id(), "shop", slowInsert));
      int exSlowReq = exSlow.at(POINTER_REQUEST).intValue();
      Script.run(OPENED + "press #approve-request-" + exSlowReq + "\nframe\n", rig.app, rig.out);
      assertTrue(rig.servers.awaitCall(slowKey, Duration.ofSeconds(5)), "slow execute started");

      var rbWaiting = call(s, McpProtocol.TOOL_ROLLBACK, connArgs(session, pg.id()));
      assertFalse(
          rig.servers.calls.contains("run " + PG_HOST + " ROLLBACK"),
          "ROLLBACK must wait until running execute settles");

      rig.servers.openAll();
      assertFalse(rig.awaitDone(session, exSlow).at(POINTER_IS_ERROR).asBoolean());
      var rbAfterSlow = rig.awaitDone(session, rbWaiting);
      assertFalse(rbAfterSlow.at(POINTER_IS_ERROR).asBoolean(), rbAfterSlow.toString());
      assertTrue(rig.servers.calls.contains("run " + PG_HOST + " ROLLBACK"));

      // 3. Rollback is refused while a commit is running, and Agents tab buttons are disabled.
      rig.servers.calls.clear();
      var ex3 = call(s, McpProtocol.TOOL_EXECUTE, executeArgs(session, pg.id(), "shop", insert1));
      int ex3Req = ex3.at(POINTER_REQUEST).intValue();
      Script.run(
          OPENED + "press #approve-request-" + ex3Req + "\n" + AWAIT_FRAME, rig.app, rig.out);
      assertFalse(rig.awaitDone(session, ex3).at(POINTER_IS_ERROR).asBoolean());

      String commitKey = "run " + PG_HOST + " COMMIT";
      rig.servers.hold(commitKey);
      var cCall = call(s, McpProtocol.TOOL_COMMIT, connArgs(session, pg.id()));
      assertFalse(cCall.at(POINTER_IS_ERROR).asBoolean(), cCall.toString());
      int cReq = cCall.at(POINTER_REQUEST).intValue();
      Script.run(OPENED + "press #approve-request-" + cReq + "\nframe\n", rig.app, rig.out);
      assertTrue(rig.servers.awaitCall(commitKey, Duration.ofSeconds(5)), "commit started");

      var rbDuringCommit = call(s, McpProtocol.TOOL_ROLLBACK, connArgs(session, pg.id()));
      assertTrue(rbDuringCommit.at(POINTER_IS_ERROR).asBoolean(), rbDuringCommit.toString());
      assertTrue(
          rbDuringCommit.at(POINTER_TEXT).stringValue().contains("commit is running"),
          rbDuringCommit.toString());

      var ws = s.agents.sessions().getFirst().writeSession(pg.id());
      assertFalse(ws.canCommit());
      assertFalse(ws.canRollback());

      rig.servers.openAll();
      assertFalse(rig.awaitDone(session, cCall).at(POINTER_IS_ERROR).asBoolean());

      // 4. Uncertain commit (connection lost during COMMIT) is reported and goes to notices.
      var ex4 = call(s, McpProtocol.TOOL_EXECUTE, executeArgs(session, pg.id(), "shop", insert1));
      int ex4Req = ex4.at(POINTER_REQUEST).intValue();
      Script.run(
          OPENED + "press #approve-request-" + ex4Req + "\n" + AWAIT_FRAME, rig.app, rig.out);
      assertFalse(rig.awaitDone(session, ex4).at(POINTER_IS_ERROR).asBoolean());

      rig.servers.statement(AgentExecute.COMMIT_SQL, List.of(Failure.connectionLost()));
      var lostCommit = call(s, McpProtocol.TOOL_COMMIT, connArgs(session, pg.id()));
      int lostReq = lostCommit.at(POINTER_REQUEST).intValue();
      Script.run(
          OPENED + "press #approve-request-" + lostReq + "\n" + AWAIT_FRAME, rig.app, rig.out);
      var lostOut = rig.awaitDone(session, lostCommit);
      assertTrue(lostOut.at(POINTER_IS_ERROR).asBoolean(), lostOut.toString());
      assertTrue(lostOut.at(POINTER_TEXT).stringValue().contains("uncertain"), lostOut.toString());
      assertTrue(
          s.notices.stream().anyMatch(n -> n.what().contains("uncertain") && n.failure()),
          "uncertain commit must go to notices: " + s.notices);
    }
  }

  @Test
  void guardQuestionsPauseResumeAndRollbackOnSessionEndDisconnectAndExit(@TempDir Path dir)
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
      var clock = new AgentRig.MutableClock(Instant.parse("2026-06-01T12:00:00Z"));
      s.agents.clock = clock;
      rig.secrets.store(pg.id(), "pg-secret".toCharArray());

      String insert1 = "INSERT INTO orders VALUES (10)";
      rig.servers.statement(insert1, List.of(new Result.Count(1)));

      var session1 = openSession2026(s, "Claude Code");
      rig.approveExecute(session1, pg.id(), "shop", insert1);
      assertEquals(1, s.agents.openTransactionCount());

      // 1. Idle end skips a session whose transaction is open.
      clock.advance(Duration.ofMinutes(15));
      s.agents.pruneIdle(s);
      assertEquals(1, s.agents.sessions().size(), "idle expiry must skip open transaction");
      assertEquals(1, s.agents.openTransactionCount());

      // 2. Server off pauses requests, asks via Guard, and resumes on Cancel.
      s.choose(s.settings.withMcpServer(false));
      assertTrue(s.settings.mcpServer(), "MCP server must stay on while Guard asks");
      assertTrue(s.agents.allPaused(s), "Guard question must pause all agent requests");
      var pausedCall = call(s, "list_connections", "{}");
      assertTrue(pausedCall.at(POINTER_IS_ERROR).asBoolean(), "requests refused while paused");
      Script.run(OPENED + "press #answer-cancel\nframe\n", rig.app, rig.out);
      assertFalse(s.agents.allPaused(s), "Cancel resumes agent requests");
      assertFalse(call(s, "list_connections", "{}").at(POINTER_IS_ERROR).asBoolean());

      // 3. Regenerate asks via Guard, pauses, and resumes on Cancel.
      s.agents.regenerateToken(s);
      assertTrue(s.agents.allPaused(s));
      Script.run(OPENED + "press #answer-cancel\nframe\n", rig.app, rig.out);
      assertFalse(s.agents.allPaused(s));

      // 4. Disconnect asks via Guard; Cancel keeps tx open, Roll back rolls back and disconnects.
      s.catalog.disconnect(s, pg.id());
      assertTrue(s.agents.isPaused(s, pg.id()));
      Script.run(OPENED + "press #answer-cancel\nframe\n", rig.app, rig.out);
      assertTrue(s.catalog.connected(pg.id()), "Cancel leaves connection connected");
      assertEquals(1, s.agents.openTransactionCount());

      rig.servers.calls.clear();
      s.catalog.disconnect(s, pg.id());
      Script.run(OPENED + "press #answer-rollback\n" + AWAIT_FRAME + AWAIT_FRAME, rig.app, rig.out);
      assertFalse(s.catalog.connected(pg.id()), "confirmed Disconnect disconnects");
      assertTrue(rig.servers.calls.contains("run " + PG_HOST + " ROLLBACK"));
      assertFalse(rig.servers.calls.contains("run " + PG_HOST + " COMMIT"));
      assertEquals(0, s.agents.openTransactionCount());

      // Now that session1's transaction is closed and it was idle 15 min, idle expiry prunes it.
      s.agents.pruneIdle(s);
      assertTrue(s.agents.sessions().isEmpty(), "idle session expires once transaction ends");

      // 5. Session end (end_session) rolls back open transaction, never commits.
      rig.servers.calls.clear();
      var sessionEnd = openSession2026(s, "Claude Code");
      rig.approveExecute(sessionEnd, pg.id(), "shop", insert1);
      assertEquals(1, s.agents.openTransactionCount());
      var ended = call(s, "end_session", "{\"session\":\"%s\"}".formatted(sessionEnd));
      assertFalse(ended.at(POINTER_IS_ERROR).asBoolean(), ended.toString());
      pumpUntil(rig.app, () -> rig.servers.calls.contains("run " + PG_HOST + " ROLLBACK"));
      assertFalse(rig.servers.calls.contains("run " + PG_HOST + " COMMIT"));

      // 6. Exit asks while a transaction is open; Cancel keeps open; Roll back rolls back & exits.
      rig.servers.calls.clear();
      var session2 = openSession2026(s, "Codex");
      rig.approveExecute(session2, pg.id(), "shop", insert1);
      String unsent = "INSERT INTO orders VALUES (11)";
      rig.servers.statement(unsent, List.of(new Result.Count(1)));
      var waiting2 =
          call(s, McpProtocol.TOOL_EXECUTE, executeArgs(session2, pg.id(), null, unsent));
      int waiting2Req = waiting2.at(POINTER_REQUEST).intValue();

      s.requestClose();
      assertTrue(s.guard.exiting(), "Exit must ask via Guard");
      assertTrue(s.agents.allPaused(s));
      Script.run(OPENED + "press #answer-cancel\nframe\n", rig.app, rig.out);
      assertFalse(s.guard.exiting());
      assertEquals(1, s.agents.openTransactionCount());

      // Confirm Exit: rejects waiting request unsent, rolls back, never commits, and closes.
      s.requestClose();
      Script.run(OPENED + "press #answer-rollback\nframe\n", rig.app, rig.out);
      pumpUntil(
          rig.app,
          () -> rig.servers.calls.contains("run " + PG_HOST + " ROLLBACK")
              && s.agents.sessions().isEmpty());
      assertFalse(rig.servers.calls.contains("run " + PG_HOST + " COMMIT"));
      assertEquals(0, s.agents.openTransactionCount());
      assertTrue(waiting2Req > 0);
      Script.run(AWAIT_FRAME, rig.app, rig.out);
      assertFalse(
          rig.servers.calls.contains("run " + PG_HOST + " " + unsent),
          "the waiting request is rejected unsent: " + rig.servers.calls);
    }
  }

  @Test
  void tabControlsLowerAccessDeleteFailedTxAndLegacyCancelWrite(@TempDir Path dir)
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

      String returningSql = "INSERT INTO orders (id) VALUES (42) RETURNING id";
      String badSql = "INSERT INTO orders (id) VALUES (NULL)";
      String slowSql = "INSERT INTO orders (id) VALUES (77)";
      var idFields = List.of(new Field("id", "int4", Kind.INTEGER));
      rig.servers.statement(
          returningSql, List.of(new Result.Rows(idFields, 0, List.of(List.of(42L)))));
      rig.servers.statement(
          badSql, List.of(Failure.of(Failure.Kind.OTHER, "null violates NOT NULL")));
      rig.servers.statement(slowSql, List.of(new Result.Count(1)));

      // 1. Row-returning execute populates structuredContent.rows and action rows; Agents tab
      // Commit
      // withdraws a waiting request of that connection and commits under Purpose.TRANSACTION.
      var session = openSession2026(s, "Claude Code");
      var exRet =
          call(s, McpProtocol.TOOL_EXECUTE, executeArgs(session, pg.id(), "shop", returningSql));
      int exRetReq = exRet.at(POINTER_REQUEST).intValue();
      Script.run(
          """
          press role=button label="Agents"
          """ + OPENED + """
          press #approve-request-%d
          frame
          """.formatted(exRetReq) + SETTLE_CONNECT + AWAIT_FRAME, rig.app, rig.out);
      var retOut = rig.awaitDone(session, exRet);
      assertFalse(retOut.at(POINTER_IS_ERROR).asBoolean(), retOut.toString());
      assertEquals(42, retOut.at("/result/structuredContent/rows/0/0").intValue());
      assertEquals("open", retOut.at("/result/structuredContent/transaction").stringValue());
      var agentSession = s.agents.sessions().getFirst();
      assertTrue(
          agentSession.history.rows(agentSession.history.actions().getLast()) != null,
          "returning execute keeps rows for tab");

      // Queue a waiting execute, then press the Agents tab Commit button.
      var waitingBeforeCommit =
          call(s, McpProtocol.TOOL_EXECUTE, executeArgs(session, pg.id(), null, slowSql));
      int waitingCommitReq = waitingBeforeCommit.at(POINTER_REQUEST).intValue();
      assertEquals(1, s.agents.waitingRequests().size());
      rig.servers.calls.clear();
      Script.run(
          OPENED + "press #commit-tx-%d-%s\nframe\n".formatted(agentSession.number, pg.id()),
          rig.app,
          rig.out);
      pumpUntil(
          rig.app,
          () -> rig.servers.calls.contains("run " + PG_HOST + " COMMIT")
              && s.agents.openTransactionCount() == 0);
      assertTrue(s.agents.waitingRequests().isEmpty(), "tab Commit withdraws waiting request");
      var withdrawnByTab =
          call(s, McpProtocol.TOOL_AWAIT_APPROVAL, awaitArgs(session, waitingCommitReq));
      assertTrue(withdrawnByTab.at(POINTER_IS_ERROR).asBoolean(), withdrawnByTab.toString());

      // 2. Failed PG transaction: commit is refused, tab Commit is disabled, tab Rollback recovers
      // and withdraws any waiting request.
      rig.approveExecute(session, pg.id(), "shop", returningSql);
      var exBad = call(s, McpProtocol.TOOL_EXECUTE, executeArgs(session, pg.id(), null, badSql));
      int exBadReq = exBad.at(POINTER_REQUEST).intValue();
      Script.run(OPENED + "press #approve-request-" + exBadReq + "\nframe\n", rig.app, rig.out);
      var badOut = rig.awaitDone(session, exBad);
      assertTrue(badOut.at(POINTER_IS_ERROR).asBoolean(), badOut.toString());
      var ws = agentSession.writeSession(pg.id());
      assertTrue(ws.failed(), "PG error inside open tx must mark transaction failed");
      assertFalse(ws.canCommit(), "failed tx cannot commit");
      assertTrue(ws.canRollback(), "failed tx can roll back");
      var commitFailed = call(s, McpProtocol.TOOL_COMMIT, connArgs(session, pg.id()));
      assertTrue(commitFailed.at(POINTER_IS_ERROR).asBoolean(), commitFailed.toString());

      rig.servers.calls.clear();
      Script.run(
          OPENED + "press #rollback-tx-%d-%s\nframe\n".formatted(agentSession.number, pg.id()),
          rig.app,
          rig.out);
      pumpUntil(
          rig.app,
          () -> rig.servers.calls.contains("run " + PG_HOST + " ROLLBACK")
              && s.agents.openTransactionCount() == 0);

      // 3. Lowering Agents exposure via ConnectionDialog asks via Guard; Cancel resumes, Confirm
      // rolls back and saves READ_ONLY.
      rig.approveExecute(session, pg.id(), "shop", returningSql);
      assertEquals(1, s.agents.openTransactionCount());
      s.edit(pg);
      rig.app.invalidate();
      Script.run(AWAIT_FRAME + OPENED + """
          press role=tab label="Security & access"
          """ + OPENED + """
          press role=radio label="Read only"
          frame
          press role=button label="Save"
          """ + OPENED, rig.app, rig.out);
      assertTrue(s.agents.isPaused(s, pg.id()), "lowering Agents pauses connection while asking");
      Script.run("press #answer-cancel\nframe\n", rig.app, rig.out);
      assertFalse(s.agents.isPaused(s, pg.id()), "Cancel resumes");
      assertEquals(AgentAccess.READ_WRITE, s.profile(pg.id()).agentAccess());

      rig.servers.calls.clear();
      Script.run(
          "press role=button label=\"Save\"\n" + OPENED + "press #answer-rollback\nframe\n",
          rig.app,
          rig.out);
      pumpUntil(
          rig.app,
          () -> s.profile(pg.id()).agentAccess() == AgentAccess.READ_ONLY
              && rig.servers.calls.contains("run " + PG_HOST + " ROLLBACK"));
      assertEquals(0, s.agents.openTransactionCount());

      // Restore READ_WRITE for step 4 (Delete connection Guard + 2025-11-25 cancel running write).
      s.put(s.profile(pg.id()).withAgentAccess(AgentAccess.READ_WRITE));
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
      var legacySession = json(openRes).at(POINTER_STRUCTURED + "/session").stringValue();

      // 4a. notifications/cancelled withdraws a waiting execute unsent.
      var waitLegacy =
          s.agents.dispatchPost(s, legacyHeaders, """
          {
            "jsonrpc": "2.0",
            "id": 91,
            "method": "tools/call",
            "params": {
              "name": "execute",
              "arguments": { "session": "%s", "connection": "%s", "database": "shop", "statement": "%s" }
            }
          }""".formatted(legacySession, pg.id(), slowSql)
              .getBytes(StandardCharsets.UTF_8));
      int waitLegacyReq = json(waitLegacy).at(POINTER_REQUEST).intValue();
      s.agents.dispatchPost(s, legacyHeaders, """
          {
            "jsonrpc": "2.0",
            "method": "notifications/cancelled",
            "params": { "requestId": 91 }
          }""".getBytes(StandardCharsets.UTF_8));
      assertTrue(s.agents.waitingRequests().isEmpty(), "cancelled waiting execute is withdrawn");
      assertTrue(call(s, McpProtocol.TOOL_AWAIT_APPROVAL, awaitArgs(legacySession, waitLegacyReq))
          .at(POINTER_IS_ERROR)
          .asBoolean());

      // 4b. notifications/cancelled leaves a RUNNING execute alone so await_approval gets its
      // result.
      String slowKey = "run " + PG_HOST + " " + slowSql;
      rig.servers.hold(slowKey);
      var runLegacy =
          s.agents.dispatchPost(s, legacyHeaders, """
          {
            "jsonrpc": "2.0",
            "id": 92,
            "method": "tools/call",
            "params": {
              "name": "execute",
              "arguments": { "session": "%s", "connection": "%s", "database": "shop", "statement": "%s" }
            }
          }""".formatted(legacySession, pg.id(), slowSql)
              .getBytes(StandardCharsets.UTF_8));
      int runLegacyReq = json(runLegacy).at(POINTER_REQUEST).intValue();
      Script.run(OPENED + "press #approve-request-" + runLegacyReq + "\nframe\n", rig.app, rig.out);
      assertTrue(rig.servers.awaitCall(slowKey, Duration.ofSeconds(5)), "slow execute running");
      s.agents.dispatchPost(s, legacyHeaders, """
          {
            "jsonrpc": "2.0",
            "method": "notifications/cancelled",
            "params": { "requestId": 92 }
          }""".getBytes(StandardCharsets.UTF_8));
      assertFalse(
          rig.servers.interrupted.contains(slowKey),
          "notifications/cancelled must not interrupt a running execute");
      rig.servers.openAll();
      var settledLegacy = rig.awaitDone(legacySession, json(runLegacy));
      assertFalse(settledLegacy.at(POINTER_IS_ERROR).asBoolean(), settledLegacy.toString());
      assertEquals(1, s.agents.openTransactionCount());

      // 5. Deleting a connection while an agent transaction is open asks via Guard and rolls back.
      rig.servers.calls.clear();
      s.askDelete(s.profile(pg.id()));
      s.delete();
      assertTrue(s.agents.isPaused(s, pg.id()));
      Script.run(OPENED + "press #answer-rollback\nframe\n", rig.app, rig.out);
      pumpUntil(
          rig.app,
          () -> s.profile(pg.id()) == null
              && rig.servers.calls.contains("run " + PG_HOST + " ROLLBACK"));
      assertFalse(rig.servers.calls.contains("run " + PG_HOST + " COMMIT"));
      assertEquals(0, s.agents.openTransactionCount());
    }
  }

  @Test
  void aRollbackWaitingAtTeardownGetsItsOutcomeAndALossBeforeCommitIsCertain(@TempDir Path dir)
      throws Exception {
    var pg = ConnectionProfile.of(Provider.POSTGRESQL)
        .withName(SHOP_PG)
        .withHost(PG_HOST)
        .withDatabase("shop")
        .withUser("secret_pg_user")
        .withAgentAccess(AgentAccess.READ_WRITE);
    try (var rig = new AgentRig(dir, pg)) {
      var s = rig.app.state();
      rig.secrets.store(pg.id(), "pg-secret".toCharArray());
      String insert = "INSERT INTO orders VALUES (1)";
      String slow = "INSERT INTO orders VALUES (3)";
      for (var sql : List.of(insert, slow)) {
        rig.servers.statement(sql, List.of(new Result.Count(1)));
      }

      var session = openSession2026(s, "Claude Code");
      rig.approveExecute(session, pg.id(), "shop", insert);

      // A rollback that waits for a write as its session ends answers what the teardown did.
      String slowKey = "run " + PG_HOST + " " + slow;
      rig.servers.hold(slowKey);
      var slowCall = call(s, McpProtocol.TOOL_EXECUTE, executeArgs(session, pg.id(), null, slow));
      approveWaiting(s, slowCall.at(POINTER_REQUEST).intValue());
      assertTrue(rig.servers.awaitCall(slowKey, Duration.ofSeconds(5)));
      var rb = call(s, McpProtocol.TOOL_ROLLBACK, connArgs(session, pg.id()));
      var rbReq = s.agents.sessions().getFirst().pending(rb.at(POINTER_REQUEST).intValue());
      // The teardown's rollback says some changes stay, which the waiting rollback hears too.
      String stays = "Some non-transactional changed tables couldn't be rolled back";
      rig.servers.statement(
          AgentExecute.ROLLBACK_SQL,
          List.of(new Result.Count(0)),
          new Message(stays, "01000", AgentExecute.NOT_ROLLED_BACK));
      call2026(s, "end_session", "{\"session\":\"%s\"}".formatted(session));
      rig.servers.openAll();
      pumpUntil(rig.app, rbReq.outcome::isDone);
      var rbOut = rbReq.outcome.get();
      assertFalse(rbOut.isError(), rbOut.text());
      assertTrue(rbOut.structured().get("rolledBack").booleanValue(), rbOut.text());
      assertTrue(rbOut.structured().get("incomplete").booleanValue(), rbOut.text());
      assertTrue(rbOut.text().contains(stays), rbOut.text());

      // A connection lost before COMMIT is sent fails it for certain: nothing was committed.
      var second = openSession2026(s, "Claude Code");
      rig.approveExecute(second, pg.id(), "shop", insert);
      rig.servers.calls.clear();
      String statusKey = "transaction " + PG_HOST;
      rig.servers.fail(statusKey, FakeServers.queryFailure(QueryException.Failure.CONNECTION_LOST));
      var commit = call(s, McpProtocol.TOOL_COMMIT, connArgs(second, pg.id()));
      approveWaiting(s, commit.at(POINTER_REQUEST).intValue());
      Script.run(AWAIT_FRAME + AWAIT_FRAME, rig.app, rig.out);
      var commitOut = rig.awaitDone(second, commit);
      rig.servers.heal(statusKey);
      String text = commitOut.at(POINTER_TEXT).stringValue();
      assertTrue(commitOut.at(POINTER_IS_ERROR).asBoolean(), commitOut.toString());
      assertTrue(text.contains("COMMIT was not sent"), text);
      assertFalse(text.contains("uncertain"), text);
      assertFalse(rig.servers.calls.contains("run " + PG_HOST + " COMMIT"));
    }
  }
}
