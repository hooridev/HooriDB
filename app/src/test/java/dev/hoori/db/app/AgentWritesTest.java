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
import static dev.hoori.db.app.AgentRig.MARIA_HOST;
import static dev.hoori.db.app.AgentRig.OPENED;
import static dev.hoori.db.app.AgentRig.PG_HOST;
import static dev.hoori.db.app.AgentRig.SETTLE_CONNECT;
import static dev.hoori.db.app.AgentRig.pumpUntil;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rethinkj.ui.Script;
import dev.hoori.db.core.connection.AgentAccess;
import dev.hoori.db.core.connection.Color;
import dev.hoori.db.core.connection.ConnectionProfile;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.connection.Settings;
import dev.hoori.db.core.execution.Failure;
import dev.hoori.db.core.execution.Message;
import dev.hoori.db.core.execution.Result;
import dev.hoori.db.core.log.Purpose;
import dev.hoori.db.core.mcp.AgentExecute;
import dev.hoori.db.core.mcp.McpProtocol;
import dev.hoori.db.core.query.QueryException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AgentWritesTest {
  private static final String INSERT = "INSERT INTO orders (id, total) VALUES (1, 100)";
  private static final String UPDATE_ALL = "UPDATE orders SET total = 99";

  private static ConnectionProfile mysql() {
    return ConnectionProfile.of(Provider.MYSQL)
        .withName("shop-mysql")
        .withHost("mysql.internal")
        .withDatabase("shop")
        .withUser("secret_mysql_user")
        .withColor(Color.AMBER)
        .withAgentAccess(AgentAccess.READ_WRITE);
  }

  @Test
  void invalidStatementsAndReadOnlyWritesNeedNoApprovalOrConnection(@TempDir Path dir)
      throws Exception {
    var pg = AgentRig.postgres(AgentAccess.READ_WRITE).withColor(Color.BLUE);
    var mysql = mysql();
    var readOnly = ConnectionProfile.of(Provider.POSTGRESQL)
        .withName("shop-ro")
        .withHost("ro.internal")
        .withDatabase("shop")
        .withUser("ro_user")
        .withAgentAccess(AgentAccess.READ_ONLY);

    try (var rig = new AgentRig(dir, pg, mysql, readOnly)) {
      var s = rig.app.state();
      var session = openSession2026(s, "Claude Code");
      for (var tool :
          List.of(McpProtocol.TOOL_EXECUTE, McpProtocol.TOOL_COMMIT, McpProtocol.TOOL_ROLLBACK)) {
        String args = tool.equals(McpProtocol.TOOL_EXECUTE)
            ? executeArgs(session, readOnly.id(), null, INSERT)
            : connArgs(session, readOnly.id());
        var res = call(s, tool, args);
        assertTrue(res.at(POINTER_IS_ERROR).asBoolean(), tool + " on read-only: " + res);
      }

      var multi = call(
          s,
          McpProtocol.TOOL_EXECUTE,
          executeArgs(session, pg.id(), null, "INSERT INTO orders VALUES (1); DELETE FROM orders"));
      assertTrue(multi.at(POINTER_IS_ERROR).asBoolean());
      var autocommit = call(
          s,
          McpProtocol.TOOL_EXECUTE,
          executeArgs(session, mysql.id(), null, "SET autocommit = 1"));
      assertTrue(autocommit.at(POINTER_IS_ERROR).asBoolean());
      assertTrue(s.agents.waitingRequests().isEmpty());
      assertTrue(rig.servers.calls.isEmpty(), "refused statements must not touch any server");
    }
  }

  @Test
  void aWritePinsTheDatabaseAndCommitRequiresApprovalOfTheLatestStatements(@TempDir Path dir)
      throws Exception {
    var pg = AgentRig.postgres(AgentAccess.READ_WRITE).withColor(Color.BLUE);
    try (var rig = new AgentRig(dir, pg)) {
      rig.secrets.store(pg.id(), "pg-secret".toCharArray());
      rig.servers.statement(INSERT, List.of(new Result.Count(1)));
      rig.servers.statement(UPDATE_ALL, List.of(new Result.Count(2)));
      var session = openSession2026(rig.app.state(), "Claude Code");
      int writeLink = approveInsert(rig, pg, session);
      updatePinnedDatabase(rig, pg, session, writeLink);
      approveRevisedCommit(rig, pg, session);
    }
  }

  private static int approveInsert(AgentRig rig, ConnectionProfile pg, String session)
      throws Exception {
    var s = rig.app.state();
    var ex1 = call(s, McpProtocol.TOOL_EXECUTE, executeArgs(session, pg.id(), "shop", INSERT));
    int ex1Req = ex1.at(POINTER_REQUEST).intValue();
    assertTrue(rig.servers.calls.isEmpty(), "nothing runs before approval");

    // Enter key on Approve does not approve; pressing Approve runs it on a writable link.
    Script.run("""
          press role=button label="Agents"
          """ + OPENED + """
          focus #approve-request-%d
          key Enter
          frame
          """.formatted(ex1Req), rig.app, rig.out);
    assertTrue(rig.servers.calls.isEmpty(), "Enter must not approve execute");
    assertEquals(1, s.agents.waitingRequests().size());

    Script.run("""
          press #approve-request-%d
          frame
          """.formatted(ex1Req) + SETTLE_CONNECT + AWAIT_FRAME, rig.app, rig.out);
    var ex1Out = rig.awaitDone(session, ex1);
    assertFalse(ex1Out.at(POINTER_IS_ERROR).asBoolean(), ex1Out.toString());
    assertEquals(1L, ex1Out.at(POINTER_STRUCTURED + "/affectedRows").longValue());
    assertEquals("open", ex1Out.at(POINTER_STRUCTURED + "/transaction").stringValue());

    int writeLink = rig.firstRun(INSERT);
    assertFalse(rig.servers.readOnly(writeLink), "execute must use a writable agent link");
    assertTrue(rig.servers.calls.contains("autocommit " + PG_HOST + " off"));
    assertFalse(
        rig.servers.calls.contains("run " + PG_HOST + " COMMIT"),
        "COMMIT must never run before commit approval");
    assertTrue(
        s.statements.entries().stream()
            .anyMatch(e -> e.sent().purpose() == Purpose.AGENT
                && e.sent().text().contains("INSERT INTO orders")),
        "execute must log under Purpose.AGENT");
    assertEquals(1, s.agents.openTransactionCount());

    // Status line counts the open agent transaction as uncommitted work.
    var mainTree = rig.tree("frame\n");
    assertTrue(mainTree.contains("1 agent transaction may hold uncommitted work"), mainTree);

    return writeLink;
  }

  private static void updatePinnedDatabase(
      AgentRig rig, ConnectionProfile pg, String session, int writeLink) throws Exception {
    var s = rig.app.state();
    var wrongDb =
        call(s, McpProtocol.TOOL_EXECUTE, executeArgs(session, pg.id(), "other_db", UPDATE_ALL));
    assertTrue(wrongDb.at(POINTER_IS_ERROR).asBoolean(), wrongDb.toString());
    assertTrue(wrongDb.at(POINTER_TEXT).stringValue().contains("pinned"), wrongDb.toString());

    var ex2 = call(s, McpProtocol.TOOL_EXECUTE, executeArgs(session, pg.id(), null, UPDATE_ALL));
    int ex2Req = ex2.at(POINTER_REQUEST).intValue();
    var warnTree = rig.tree(OPENED);
    assertTrue(warnTree.contains("UPDATE without WHERE may affect every row."), warnTree);

    Script.run("press #approve-request-" + ex2Req + "\n" + AWAIT_FRAME, rig.app, rig.out);
    var ex2Out = rig.awaitDone(session, ex2);
    assertFalse(ex2Out.at(POINTER_IS_ERROR).asBoolean(), ex2Out.toString());
    assertEquals(writeLink, rig.lastRun(UPDATE_ALL), "reuses same write lane");
  }

  private static void approveRevisedCommit(AgentRig rig, ConnectionProfile pg, String session)
      throws Exception {
    var s = rig.app.state();
    var commitCall = call(s, McpProtocol.TOOL_COMMIT, connArgs(session, pg.id()));
    assertFalse(commitCall.at(POINTER_IS_ERROR).asBoolean(), commitCall.toString());
    int commitReq = commitCall.at(POINTER_REQUEST).intValue();
    assertFalse(
        rig.servers.calls.contains("run " + PG_HOST + " COMMIT"),
        "COMMIT must not be sent before approval");

    var commitTree = rig.tree(OPENED);
    assertTrue(commitTree.contains("Statements in this transaction (2)"), commitTree);

    // If a statement is added meanwhile, approving once asks again instead of committing!
    var ws = s.agents.sessions().getFirst().writeSession(pg.id());
    ws.addStatement("INSERT INTO audit VALUES (1)");
    Script.run("press #approve-request-" + commitReq + "\nframe\n", rig.app, rig.out);
    assertFalse(
        rig.servers.calls.contains("run " + PG_HOST + " COMMIT"),
        "changed transaction must re-ask before committing");
    var revised = rig.app.tree().dump();
    assertTrue(revised.contains("Transaction changed"), revised);
    assertTrue(revised.contains("Statements in this transaction (3)"), revised);

    // Approving the updated list checks status and sends COMMIT under Purpose.TRANSACTION.
    Script.run("press #approve-request-" + commitReq + "\n" + AWAIT_FRAME, rig.app, rig.out);
    var commitOut = rig.awaitDone(session, commitCall);
    assertFalse(commitOut.at(POINTER_IS_ERROR).asBoolean(), commitOut.toString());
    assertTrue(commitOut.at(POINTER_STRUCTURED + "/committed").booleanValue());
    assertTrue(rig.servers.calls.contains("transaction " + PG_HOST));
    assertTrue(rig.servers.calls.contains("run " + PG_HOST + " COMMIT"));
    assertTrue(
        s.statements.entries().stream()
            .anyMatch(e -> e.sent().purpose() == Purpose.TRANSACTION
                && AgentExecute.COMMIT_SQL.equals(e.sent().text())),
        "COMMIT must log under Purpose.TRANSACTION");
    assertEquals(0, s.agents.openTransactionCount());
  }

  @Test
  void mysqlWarnsBeforeAnImplicitCommitAndRefusesItDuringATransaction(@TempDir Path dir)
      throws Exception {
    var mysql = mysql();
    try (var rig = new AgentRig(dir, mysql)) {
      var s = rig.app.state();
      rig.secrets.store(mysql.id(), "my-secret".toCharArray());
      String ddlSql = "CREATE TABLE notes (id int)";
      rig.servers.statement(INSERT, List.of(new Result.Count(1)));
      rig.servers.statement(ddlSql, List.of(new Result.Count(0)));
      var session = openSession2026(s, "Claude Code");
      var myDdl =
          call(s, McpProtocol.TOOL_EXECUTE, executeArgs(session, mysql.id(), "shop", ddlSql));
      var myDdlTree = rig.openAgents();
      assertTrue(myDdlTree.contains("commits implicitly"), myDdlTree);
      assertTrue(myDdlTree.contains("storage engine keeps no transactions"), myDdlTree);

      var myDdlOut = rig.approve(session, myDdl);
      assertFalse(myDdlOut.at(POINTER_IS_ERROR).asBoolean(), myDdlOut.toString());
      assertEquals("none", myDdlOut.at(POINTER_STRUCTURED + "/transaction").stringValue());

      rig.approveExecute(session, mysql.id(), "shop", INSERT);
      var refused =
          call(s, McpProtocol.TOOL_EXECUTE, executeArgs(session, mysql.id(), null, ddlSql));
      assertTrue(refused.at(POINTER_IS_ERROR).asBoolean());
      assertTrue(s.agents.waitingRequests().isEmpty());
    }
  }

  @Test
  void lossReportsEarlierWritesAndCappedResultsDrainTheReplacementConnection(@TempDir Path dir)
      throws Exception {
    var pg = AgentRig.postgres(AgentAccess.READ_WRITE);
    try (var rig = new AgentRig(dir, pg)) {
      var s = rig.app.state();
      rig.secrets.store(pg.id(), "pg-secret".toCharArray());
      String insert = "INSERT INTO orders VALUES (1)";
      String lost = "INSERT INTO orders VALUES (2)";
      rig.servers.statement(insert, List.of(new Result.Count(1)));
      rig.servers.statement(lost, List.of(Failure.connectionLost()));
      var session = openSession2026(s, "Claude Code");
      rig.approveExecute(session, pg.id(), "shop", insert);
      var lostCall = call(s, McpProtocol.TOOL_EXECUTE, executeArgs(session, pg.id(), null, lost));
      var lostOut = rig.approve(session, lostCall);
      assertTrue(lostOut.at(POINTER_IS_ERROR).asBoolean(), lostOut.toString());
      assertTrue(
          lostOut.at(POINTER_TEXT).stringValue().contains("1 earlier statement is lost"),
          lostOut.toString());
      assertTrue(s.notices.stream().anyMatch(n -> n.what().contains("earlier statement is lost")));
      assertEquals(0, s.agents.openTransactionCount());

      // A capped result is read to its end, so that every write it streams runs, and gives up no
      // rows, which here would take the connection with them.
      String capped = "INSERT INTO orders SELECT g FROM generate_series(1, 150) g RETURNING id";
      rig.servers.statement(capped, List.of(FakeServers.made(150, "id: int4")));
      rig.servers.failsAtGiveUp(capped, Failure.connectionLost());
      rig.approveExecute(session, pg.id(), "shop", insert);
      var cappedOut = rig.approveExecute(session, pg.id(), null, capped);
      assertTrue(cappedOut.at(POINTER_STRUCTURED + "/truncated").asBoolean());
      assertEquals(100, cappedOut.at(POINTER_STRUCTURED + "/rowCount").intValue());
      var cappedRolledBack = call(s, McpProtocol.TOOL_ROLLBACK, connArgs(session, pg.id()));
      assertFalse(rig.awaitDone(session, cappedRolledBack).at(POINTER_IS_ERROR).asBoolean());
      assertEquals(0, s.agents.openTransactionCount());
    }
  }

  @Test
  void rollbackWaitsForTheDisconnectDecisionAndRevocationPreservesCompletedResults(
      @TempDir Path dir) throws Exception {
    var pg = AgentRig.postgres(AgentAccess.READ_WRITE);
    try (var rig = new AgentRig(dir, pg)) {
      var s = rig.app.state();
      rig.secrets.store(pg.id(), "pg-secret".toCharArray());
      String insert = "INSERT INTO orders VALUES (1)";
      String slow = "INSERT INTO orders VALUES (3)";
      rig.servers.statement(insert, List.of(new Result.Count(1)));
      rig.servers.statement(slow, List.of(new Result.Count(1)));
      String rollbackKey = "run " + PG_HOST + " ROLLBACK";
      var session = openSession2026(s, "Claude Code");
      rig.approveExecute(session, pg.id(), "shop", insert);
      String slowKey = "run " + PG_HOST + " " + slow;
      rig.servers.hold(slowKey);
      var slowCall = call(s, McpProtocol.TOOL_EXECUTE, executeArgs(session, pg.id(), null, slow));
      Script.run(
          OPENED + "press #approve-request-" + slowCall.at(POINTER_REQUEST).intValue()
              + "\nframe\n",
          rig.app,
          rig.out);
      assertTrue(rig.servers.awaitCall(slowKey, Duration.ofSeconds(5)));
      var rbCall = call(s, McpProtocol.TOOL_ROLLBACK, connArgs(session, pg.id()));
      rig.servers.calls.clear();
      s.catalog.disconnect(s, pg.id());
      assertTrue(s.agents.isPaused(s, pg.id()));
      var ws = s.agents.sessions().getFirst().writeSession(pg.id());
      rig.servers.openAll();
      pumpUntil(rig.app, () -> ws.runningExecute == null);
      Script.run("advance 2\nframe\n" + AWAIT_FRAME, rig.app, rig.out);
      assertFalse(rig.servers.calls.contains(rollbackKey), "no rollback while the question waits");
      Script.run(OPENED + "press #answer-cancel\nframe\n", rig.app, rig.out);
      // A write approved before the held rollback's next check dispatches it and is refused
      // unsent; the next one runs only after the rollback, in a fresh transaction.
      assertFalse(rig.servers.calls.contains(rollbackKey), "the rollback waits for its check");
      String afterKey = "run " + PG_HOST + " " + insert;
      var refused = call(s, McpProtocol.TOOL_EXECUTE, executeArgs(session, pg.id(), null, insert));
      approveWaiting(s, refused.at(POINTER_REQUEST).intValue());
      var refusedOut = rig.awaitDone(session, refused);
      assertTrue(refusedOut.at(POINTER_IS_ERROR).asBoolean(), refusedOut.toString());
      assertTrue(
          refusedOut.at(POINTER_TEXT).stringValue().contains(AgentWrites.ROLLBACK_FINISHING),
          refusedOut.toString());
      assertFalse(rig.awaitDone(session, rbCall).at(POINTER_IS_ERROR).asBoolean());
      assertTrue(rig.servers.calls.contains(rollbackKey), rig.servers.calls.toString());
      assertFalse(rig.servers.calls.contains(afterKey), "the refused write is not sent");
      assertNull(ws.pinnedDatabase);
      assertTrue(ws.statements.isEmpty());
      var afterCall =
          call(s, McpProtocol.TOOL_EXECUTE, executeArgs(session, pg.id(), "shop", insert));
      approveWaiting(s, afterCall.at(POINTER_REQUEST).intValue());
      assertFalse(rig.awaitDone(session, afterCall).at(POINTER_IS_ERROR).asBoolean());
      assertTrue(rig.servers.calls.contains(afterKey), rig.servers.calls.toString());
      assertEquals(List.of(insert), ws.statements);
      assertEquals("shop", ws.pinnedDatabase);
      assertEquals(1, s.agents.openTransactionCount(), "the later write stays open");
      assertTrue(s.catalog.connected(pg.id()), "Cancel keeps the connection");

      // Revoking the connection keeps what a write came to for await_approval.
      var kept = call(s, McpProtocol.TOOL_EXECUTE, executeArgs(session, pg.id(), null, insert));
      int keptReq = kept.at(POINTER_REQUEST).intValue();
      assertFalse(rig.approve(session, kept).at(POINTER_IS_ERROR).asBoolean());
      s.agents.revoke(s, pg.id(), "The connection was changed.");
      var afterRevoke = call(s, McpProtocol.TOOL_AWAIT_APPROVAL, awaitArgs(session, keptReq));
      assertFalse(afterRevoke.at(POINTER_IS_ERROR).asBoolean(), afterRevoke.toString());
    }
  }

  @Test
  void aWriteTimesOutAfterItsSessionEndsATeardownIsBoundedAndRestoreAsksOnce(@TempDir Path dir)
      throws Exception {
    var pg = AgentRig.postgres(AgentAccess.READ_WRITE);
    try (var rig = new AgentRig(dir, pg)) {
      var s = rig.app.state();
      s.agents.queryTimeout = Duration.ofSeconds(2);
      rig.secrets.store(pg.id(), "pg-secret".toCharArray());
      String insert = "INSERT INTO orders VALUES (1)";
      String slow = "INSERT INTO orders VALUES (3)";
      rig.servers.statement(insert, List.of(new Result.Count(1)));
      rig.servers.statement(slow, List.of(new Result.Count(1)));
      String rollbackKey = "run " + PG_HOST + " ROLLBACK";
      String slowKey = "run " + PG_HOST + " " + slow;

      // The timeout stops a write whose session ended, so that its rollback runs.
      var first = openSession2026(s, "Claude Code");
      rig.approveExecute(first, pg.id(), "shop", insert);
      rig.servers.hold(slowKey);
      var slowCall = call(s, McpProtocol.TOOL_EXECUTE, executeArgs(first, pg.id(), null, slow));
      Script.run(
          OPENED + "press #approve-request-" + slowCall.at(POINTER_REQUEST).intValue()
              + "\nframe\n",
          rig.app,
          rig.out);
      assertTrue(rig.servers.awaitCall(slowKey, Duration.ofSeconds(5)));
      rig.servers.calls.clear();
      call2026(s, "end_session", "{\"session\":\"%s\"}".formatted(first));
      Script.run("advance 3\nframe\n" + AWAIT_FRAME, rig.app, rig.out);
      pumpUntil(rig.app, () -> rig.servers.calls.contains(rollbackKey));
      assertTrue(rig.servers.interrupted.contains(slowKey), "the timeout stopped the write");
      rig.servers.openAll();

      // A rollback that does not answer gives up its connection within the bound and says so.
      var second = openSession2026(s, "Claude Code");
      rig.approveExecute(second, pg.id(), "shop", insert);
      rig.servers.calls.clear();
      rig.servers.hold(rollbackKey);
      call2026(s, "end_session", "{\"session\":\"%s\"}".formatted(second));
      assertTrue(rig.servers.awaitCall(rollbackKey, Duration.ofSeconds(5)));
      Script.run(
          "advance " + (AgentWrites.TEARDOWN.toSeconds() + 1) + "\nframe\n" + AWAIT_FRAME,
          rig.app,
          rig.out);
      assertTrue(
          s.notices.stream().anyMatch(n -> n.what().contains("in doubt") && n.failure()),
          s.notices.toString());
      pumpUntil(rig.app, () -> rig.servers.interrupted.contains(rollbackKey));
      rig.servers.openAll();

      // Restore defaults on the Agents page asks once, and its answer turns the server off and
      // resets its port alike.
      var third = openSession2026(s, "Claude Code");
      rig.approveExecute(third, pg.id(), "shop", insert);
      s.choose(SettingsWindow.restore(s, SettingsWindow.Page.AGENTS));
      assertTrue(s.settings.mcpServer(), "the server stays on while the question waits");
      s.choose(s.settings.withLook(Settings.Look.DARK)); // an edit while the question waits
      Script.run(OPENED + "press #answer-rollback\n" + AWAIT_FRAME, rig.app, rig.out);
      pumpUntil(rig.app, () -> !s.settings.mcpServer() && s.settings.mcpPort() == null);
      assertEquals(Settings.Look.DARK, s.settings.look(), "the answer keeps what changed since");
    }
  }

  @Test
  void aWritesWarningsShowAndACommitThatRunsAsItsSessionEndsKeepsItsOutcome(@TempDir Path dir)
      throws Exception {
    var pg = AgentRig.postgres(AgentAccess.READ_WRITE);
    try (var rig = new AgentRig(dir, pg)) {
      var s = rig.app.state();
      rig.secrets.store(pg.id(), "pg-secret".toCharArray());
      String insert = "INSERT INTO orders VALUES (1)";
      String warning = "value too long, cut to fit";
      rig.servers.statement(insert, List.of(new Result.Count(1)), new Message(warning, "01000", 0));

      // A write that succeeds with the server's warnings says so to the agent and the user.
      var session = openSession2026(s, "Claude Code");
      var ex = call(s, McpProtocol.TOOL_EXECUTE, executeArgs(session, pg.id(), "shop", insert));
      Script.run(
          "press role=button label=\"Agents\"\n" + OPENED + "press #approve-request-"
              + ex.at(POINTER_REQUEST).intValue() + "\nframe\n" + SETTLE_CONNECT + AWAIT_FRAME,
          rig.app,
          rig.out);
      var exOut = rig.awaitDone(session, ex);
      assertFalse(exOut.at(POINTER_IS_ERROR).asBoolean(), exOut.toString());
      assertEquals(warning, exOut.at(POINTER_STRUCTURED + "/warnings/0").stringValue());
      assertTrue(exOut.at(POINTER_TEXT).stringValue().contains(warning), exOut.toString());
      var action = s.agents.sessions().getFirst().history.actions().getLast();
      assertEquals("OK, 1 warning", action.summary().outcome());
      assertEquals(warning, action.summary().warnings());

      // A commit that runs as its session ends reports its own outcome, and no rollback.
      String commitKey = "run " + PG_HOST + " COMMIT";
      rig.servers.hold(commitKey);
      var commit = call(s, McpProtocol.TOOL_COMMIT, connArgs(session, pg.id()));
      Script.run(
          OPENED + "press #approve-request-" + commit.at(POINTER_REQUEST).intValue() + "\nframe\n",
          rig.app,
          rig.out);
      assertTrue(rig.servers.awaitCall(commitKey, Duration.ofSeconds(5)), "commit started");
      call2026(s, "end_session", "{\"session\":\"%s\"}".formatted(session));
      rig.servers.openAll();
      pumpUntil(
          rig.app,
          () -> s.notices.stream()
              .anyMatch(n -> n.what().contains("1 statement was committed as its session")));
      Script.run(AWAIT_FRAME + AWAIT_FRAME, rig.app, rig.out);
      assertFalse(rig.servers.calls.contains("run " + PG_HOST + " ROLLBACK"));
      assertTrue(
          s.notices.stream().noneMatch(n -> n.what().contains("rolled back")),
          s.notices.toString());
    }
  }

  @Test
  void aSwitchOfDatabaseThatFailedSwitchesAgainNextTime(@TempDir Path dir) throws Exception {
    var maria = ConnectionProfile.of(Provider.MARIADB)
        .withName("shop-maria")
        .withHost(MARIA_HOST)
        .withDatabase("inventory")
        .withUser("secret_maria_user")
        .withAgentAccess(AgentAccess.READ_WRITE);
    try (var rig = new AgentRig(dir, maria)) {
      var s = rig.app.state();
      rig.secrets.store(maria.id(), "maria-secret".toCharArray());
      String insert = "INSERT INTO items VALUES (1)";
      rig.servers.statement(insert, List.of(new Result.Count(1)));
      var session = openSession2026(s, "Claude Code");
      rig.approveExecute(session, maria.id(), "inventory", insert);
      var rolledBack = call(s, McpProtocol.TOOL_ROLLBACK, connArgs(session, maria.id()));
      assertFalse(rig.awaitDone(session, rolledBack).at(POINTER_IS_ERROR).asBoolean());

      // It switches to mysql, then fails before its statement as the status read fails.
      String statusKey = "transaction " + MARIA_HOST;
      rig.servers.fail(statusKey, FakeServers.queryFailure(QueryException.Failure.OTHER));
      var failed =
          call(s, McpProtocol.TOOL_EXECUTE, executeArgs(session, maria.id(), "mysql", insert));
      approveWaiting(s, failed.at(POINTER_REQUEST).intValue());
      Script.run(AWAIT_FRAME + AWAIT_FRAME, rig.app, rig.out);
      assertTrue(rig.awaitDone(session, failed).at(POINTER_IS_ERROR).asBoolean());
      assertTrue(rig.servers.calls.contains("use " + MARIA_HOST + " mysql"));
      rig.servers.heal(statusKey);
      var cleared = call(s, McpProtocol.TOOL_ROLLBACK, connArgs(session, maria.id()));
      rig.awaitDone(session, cleared);

      // Back on inventory, it switches again rather than trust a database it may have left.
      rig.servers.calls.clear();
      rig.approveExecute(session, maria.id(), "inventory", insert);
      assertTrue(
          rig.servers.calls.contains("use " + MARIA_HOST + " inventory"),
          rig.servers.calls.toString());
    }
  }
}
