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
import static dev.hoori.db.app.AgentCalls.openSession2026;
import static dev.hoori.db.app.AgentRig.AWAIT_FRAME;
import static dev.hoori.db.app.AgentRig.OPENED;
import static dev.hoori.db.app.AgentRig.PG_HOST;
import static dev.hoori.db.app.AgentRig.pumpUntil;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rethinkj.ui.Script;
import dev.hoori.db.core.connection.AgentAccess;
import dev.hoori.db.core.connection.ConnectionProfile;
import dev.hoori.db.core.data.Field;
import dev.hoori.db.core.data.Kind;
import dev.hoori.db.core.execution.Failure;
import dev.hoori.db.core.execution.Message;
import dev.hoori.db.core.execution.Result;
import dev.hoori.db.core.mcp.AgentExecute;
import dev.hoori.db.core.mcp.McpProtocol;
import dev.hoori.db.core.query.QueryException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AgentTransactionsTest {
  private static final String INSERT = "INSERT INTO orders VALUES (1)";
  private static final String SLOW = "INSERT INTO orders VALUES (3)";
  private static final String COMMIT = "run " + PG_HOST + " COMMIT";
  private static final String ROLLBACK = "run " + PG_HOST + " ROLLBACK";

  private static String begin(AgentRig rig, ConnectionProfile pg) throws Exception {
    rig.secrets.store(pg.id(), "pg-secret".toCharArray());
    rig.servers.statement(INSERT, List.of(new Result.Count(1)));
    var session = openSession2026(rig.app.state(), "Claude Code");
    rig.approveExecute(session, pg.id(), "shop", INSERT);
    return session;
  }

  @Test
  void rollbackWithdrawsPendingWritesAndWaitsForRunningOnes(@TempDir Path dir) throws Exception {
    var pg = AgentRig.postgres(AgentAccess.READ_WRITE);
    try (var rig = new AgentRig(dir, pg)) {
      var s = rig.app.state();
      var session = begin(rig, pg);
      String insert2 = "INSERT INTO orders VALUES (2)";
      rig.servers.statement(SLOW, List.of(new Result.Count(1)));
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
      assertTrue(rbOut.at(POINTER_STRUCTURED + "/rolledBack").booleanValue());
      assertTrue(rig.servers.calls.contains(ROLLBACK));
      assertFalse(rig.servers.calls.contains(COMMIT));
      assertEquals(0, s.agents.openTransactionCount());

      rig.servers.calls.clear();
      String slowKey = "run " + PG_HOST + " " + SLOW;
      rig.servers.hold(slowKey);
      var exSlow = call(s, McpProtocol.TOOL_EXECUTE, executeArgs(session, pg.id(), "shop", SLOW));
      int exSlowReq = exSlow.at(POINTER_REQUEST).intValue();
      Script.run(OPENED + "press #approve-request-" + exSlowReq + "\nframe\n", rig.app, rig.out);
      assertTrue(rig.servers.awaitCall(slowKey, Duration.ofSeconds(5)), "slow execute started");

      var rbWaiting = call(s, McpProtocol.TOOL_ROLLBACK, connArgs(session, pg.id()));
      assertFalse(
          rig.servers.calls.contains(ROLLBACK), "ROLLBACK must wait until running execute settles");

      rig.servers.openAll();
      assertFalse(rig.awaitDone(session, exSlow).at(POINTER_IS_ERROR).asBoolean());
      var rbAfterSlow = rig.awaitDone(session, rbWaiting);
      assertFalse(rbAfterSlow.at(POINTER_IS_ERROR).asBoolean(), rbAfterSlow.toString());
      assertTrue(rig.servers.calls.contains(ROLLBACK));
    }
  }

  @Test
  void aRunningCommitBlocksRollbackAndALostReplyIsUncertain(@TempDir Path dir) throws Exception {
    var pg = AgentRig.postgres(AgentAccess.READ_WRITE);
    try (var rig = new AgentRig(dir, pg)) {
      var s = rig.app.state();
      var session = begin(rig, pg);
      rig.servers.hold(COMMIT);
      var cCall = call(s, McpProtocol.TOOL_COMMIT, connArgs(session, pg.id()));
      assertFalse(cCall.at(POINTER_IS_ERROR).asBoolean(), cCall.toString());
      int cReq = cCall.at(POINTER_REQUEST).intValue();
      Script.run(OPENED + "press #approve-request-" + cReq + "\nframe\n", rig.app, rig.out);
      assertTrue(rig.servers.awaitCall(COMMIT, Duration.ofSeconds(5)), "commit started");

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

      rig.approveExecute(session, pg.id(), "shop", INSERT);
      rig.servers.statement(AgentExecute.COMMIT_SQL, List.of(Failure.connectionLost()));
      var lostCommit = call(s, McpProtocol.TOOL_COMMIT, connArgs(session, pg.id()));
      var lostOut = rig.approve(session, lostCommit);
      assertTrue(lostOut.at(POINTER_IS_ERROR).asBoolean(), lostOut.toString());
      assertTrue(lostOut.at(POINTER_TEXT).stringValue().contains("uncertain"), lostOut.toString());
      assertTrue(
          s.notices.stream().anyMatch(n -> n.what().contains("uncertain") && n.failure()),
          "uncertain commit must go to notices: " + s.notices);
    }
  }

  @Test
  void openTransactionsSuspendIdleExpiryUntilDisconnectIsConfirmed(@TempDir Path dir)
      throws Exception {
    var pg = AgentRig.postgres(AgentAccess.READ_WRITE);
    try (var rig = new AgentRig(dir, pg)) {
      var s = rig.app.state();
      begin(rig, pg);
      rig.clock.advance(Duration.ofMinutes(15));
      s.agents.pruneIdle(s);
      assertEquals(1, s.agents.sessions().size(), "idle expiry must skip open transaction");
      assertEquals(1, s.agents.openTransactionCount());

      s.choose(s.settings.withMcpServer(false));
      assertTrue(s.settings.mcpServer(), "MCP server must stay on while Guard asks");
      assertTrue(s.agents.allPaused(s), "Guard question must pause all agent requests");
      var turningOff = s.agents.asked(s);
      var pausedCall = call(s, "list_connections", "{}");
      assertTrue(pausedCall.at(POINTER_IS_ERROR).asBoolean(), "requests refused while paused");
      Script.run(OPENED + "press #answer-cancel\nframe\n", rig.app, rig.out);
      assertFalse(s.agents.allPaused(s), "Cancel resumes agent requests");
      assertFalse(call(s, "list_connections", "{}").at(POINTER_IS_ERROR).asBoolean());

      s.agents.regenerateToken(s);
      var regenerating = s.agents.asked(s);
      s.agents.confirmGuard(s, turningOff);
      assertSame(
          regenerating, s.agents.asked(s), "a late confirmation cannot replace the next question");
      assertEquals(1, s.agents.openTransactionCount());
      assertTrue(s.agents.allPaused(s));
      Script.run(OPENED + "press #answer-cancel\nframe\n", rig.app, rig.out);
      assertFalse(s.agents.allPaused(s));

      s.catalog.disconnect(s, pg.id());
      assertTrue(s.agents.isPaused(s, pg.id()));
      Script.run(OPENED + "press #answer-cancel\nframe\n", rig.app, rig.out);
      assertTrue(s.catalog.connected(pg.id()), "Cancel leaves connection connected");
      assertEquals(1, s.agents.openTransactionCount());

      rig.servers.calls.clear();
      s.catalog.disconnect(s, pg.id());
      Script.run(OPENED + "press #answer-rollback\n" + AWAIT_FRAME + AWAIT_FRAME, rig.app, rig.out);
      assertFalse(s.catalog.connected(pg.id()), "confirmed Disconnect disconnects");
      assertTrue(rig.servers.calls.contains(ROLLBACK));
      assertFalse(rig.servers.calls.contains(COMMIT));
      assertEquals(0, s.agents.openTransactionCount());

      s.agents.pruneIdle(s);
      assertTrue(s.agents.sessions().isEmpty(), "idle session expires once transaction ends");
    }
  }

  @Test
  void sessionEndAndApplicationExitRollBackAndRejectUnsentWork(@TempDir Path dir) throws Exception {
    var pg = AgentRig.postgres(AgentAccess.READ_WRITE);
    try (var rig = new AgentRig(dir, pg)) {
      var s = rig.app.state();
      var sessionEnd = begin(rig, pg);
      var ended = call(s, "end_session", "{\"session\":\"%s\"}".formatted(sessionEnd));
      assertFalse(ended.at(POINTER_IS_ERROR).asBoolean(), ended.toString());
      pumpUntil(rig.app, () -> rig.servers.calls.contains(ROLLBACK));
      assertFalse(rig.servers.calls.contains(COMMIT));

      rig.servers.calls.clear();
      var session2 = openSession2026(s, "Codex");
      rig.approveExecute(session2, pg.id(), "shop", INSERT);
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
          () -> rig.servers.calls.contains(ROLLBACK) && s.agents.sessions().isEmpty());
      assertFalse(rig.servers.calls.contains(COMMIT));
      assertEquals(0, s.agents.openTransactionCount());
      assertTrue(waiting2Req > 0);
      Script.run(AWAIT_FRAME, rig.app, rig.out);
      assertFalse(
          rig.servers.calls.contains("run " + PG_HOST + " " + unsent),
          "the waiting request is rejected unsent: " + rig.servers.calls);
    }
  }

  @Test
  void tabCommitWithdrawsPendingWritesAndRollbackRecoversAFailedTransaction(@TempDir Path dir)
      throws Exception {
    var pg = AgentRig.postgres(AgentAccess.READ_WRITE);
    try (var rig = new AgentRig(dir, pg)) {
      var s = rig.app.state();
      rig.secrets.store(pg.id(), "pg-secret".toCharArray());

      String returningSql = "INSERT INTO orders (id) VALUES (42) RETURNING id";
      String badSql = "INSERT INTO orders (id) VALUES (NULL)";
      var idFields = List.of(new Field("id", "int4", Kind.INTEGER));
      rig.servers.statement(
          returningSql, List.of(new Result.Rows(idFields, 0, List.of(List.of(42L)))));
      rig.servers.statement(
          badSql, List.of(Failure.of(Failure.Kind.OTHER, "null violates NOT NULL")));
      var session = openSession2026(s, "Claude Code");
      var retOut = rig.approveExecute(session, pg.id(), "shop", returningSql);
      assertEquals(42, retOut.at(POINTER_STRUCTURED + "/rows/0/0").intValue());
      assertEquals("open", retOut.at(POINTER_STRUCTURED + "/transaction").stringValue());
      var agentSession = s.agents.sessions().getFirst();
      assertNotNull(
          agentSession.history.rows(agentSession.history.actions().getLast()),
          "returning execute keeps rows for tab");

      var waitingBeforeCommit =
          call(s, McpProtocol.TOOL_EXECUTE, executeArgs(session, pg.id(), null, SLOW));
      int waitingCommitReq = waitingBeforeCommit.at(POINTER_REQUEST).intValue();
      assertEquals(1, s.agents.waitingRequests().size());
      rig.servers.calls.clear();
      Script.run(
          OPENED + "press #commit-tx-%d-%s\nframe\n".formatted(agentSession.number, pg.id()),
          rig.app,
          rig.out);
      pumpUntil(
          rig.app,
          () -> rig.servers.calls.contains(COMMIT) && s.agents.openTransactionCount() == 0);
      assertTrue(s.agents.waitingRequests().isEmpty(), "tab Commit withdraws waiting request");
      var withdrawnByTab =
          call(s, McpProtocol.TOOL_AWAIT_APPROVAL, awaitArgs(session, waitingCommitReq));
      assertTrue(withdrawnByTab.at(POINTER_IS_ERROR).asBoolean(), withdrawnByTab.toString());

      rig.approveExecute(session, pg.id(), "shop", returningSql);
      var exBad = call(s, McpProtocol.TOOL_EXECUTE, executeArgs(session, pg.id(), null, badSql));
      var badOut = rig.approve(session, exBad);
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
          () -> rig.servers.calls.contains(ROLLBACK) && s.agents.openTransactionCount() == 0);

      rig.approveExecute(session, pg.id(), "shop", returningSql);
      assertEquals(1, s.agents.openTransactionCount());
    }
  }

  @Test
  void loweringAccessAndDeletingAConnectionRequireRollback(@TempDir Path dir) throws Exception {
    var pg = AgentRig.postgres(AgentAccess.READ_WRITE);
    try (var rig = new AgentRig(dir, pg)) {
      var s = rig.app.state();
      begin(rig, pg);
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
              && rig.servers.calls.contains(ROLLBACK));
      assertEquals(0, s.agents.openTransactionCount());

      s.put(s.profile(pg.id()).withAgentAccess(AgentAccess.READ_WRITE));
      checkLegacyCancellation(rig, pg);
      rig.servers.calls.clear();
      s.askDelete(s.profile(pg.id()));
      s.delete();
      assertTrue(s.agents.isPaused(s, pg.id()));
      Script.run(OPENED + "press #answer-rollback\nframe\n", rig.app, rig.out);
      pumpUntil(rig.app, () -> s.profile(pg.id()) == null && rig.servers.calls.contains(ROLLBACK));
      assertFalse(rig.servers.calls.contains(COMMIT));
      assertEquals(0, s.agents.openTransactionCount());
    }
  }

  private static void checkLegacyCancellation(AgentRig rig, ConnectionProfile pg) throws Exception {
    var s = rig.app.state();
    rig.servers.statement(SLOW, List.of(new Result.Count(1)));
    var legacy = new AgentCalls.Legacy(s);
    var legacySession = legacy.openSession();
    var arguments = executeArgs(legacySession, pg.id(), "shop", SLOW);
    var pending = legacy.invoke(91, McpProtocol.TOOL_EXECUTE, arguments);
    int waitLegacyReq = pending.at(POINTER_REQUEST).intValue();
    legacy.cancel(91);
    assertTrue(s.agents.waitingRequests().isEmpty(), "cancelled waiting execute is withdrawn");
    assertTrue(call(s, McpProtocol.TOOL_AWAIT_APPROVAL, awaitArgs(legacySession, waitLegacyReq))
        .at(POINTER_IS_ERROR)
        .asBoolean());

    String slowKey = "run " + PG_HOST + " " + SLOW;
    rig.servers.hold(slowKey);
    var runLegacy = legacy.invoke(92, McpProtocol.TOOL_EXECUTE, arguments);
    int runLegacyReq = runLegacy.at(POINTER_REQUEST).intValue();
    Script.run(OPENED + "press #approve-request-" + runLegacyReq + "\nframe\n", rig.app, rig.out);
    assertTrue(rig.servers.awaitCall(slowKey, Duration.ofSeconds(5)), "slow execute running");
    legacy.cancel(92);
    assertFalse(
        rig.servers.interrupted.contains(slowKey),
        "notifications/cancelled must not interrupt a running execute");
    rig.servers.openAll();
    var settledLegacy = rig.awaitDone(legacySession, runLegacy);
    assertFalse(settledLegacy.at(POINTER_IS_ERROR).asBoolean(), settledLegacy.toString());
    assertEquals(1, s.agents.openTransactionCount());
  }

  @Test
  void aRollbackWaitingAtTeardownGetsItsOutcomeAndALossBeforeCommitIsCertain(@TempDir Path dir)
      throws Exception {
    var pg = AgentRig.postgres(AgentAccess.READ_WRITE);
    try (var rig = new AgentRig(dir, pg)) {
      var s = rig.app.state();
      var session = begin(rig, pg);
      rig.servers.statement(SLOW, List.of(new Result.Count(1)));
      // A rollback that waits for a write as its session ends answers what the teardown did.
      String slowKey = "run " + PG_HOST + " " + SLOW;
      rig.servers.hold(slowKey);
      var slowCall = call(s, McpProtocol.TOOL_EXECUTE, executeArgs(session, pg.id(), null, SLOW));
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
      rig.approveExecute(second, pg.id(), "shop", INSERT);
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
      assertFalse(rig.servers.calls.contains(COMMIT));
    }
  }
}
