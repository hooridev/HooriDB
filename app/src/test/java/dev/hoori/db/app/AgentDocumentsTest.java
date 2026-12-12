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
import static dev.hoori.db.app.AgentCalls.queryArgs;
import static dev.hoori.db.app.AgentCalls.target;
import static dev.hoori.db.app.AgentRig.AWAIT_FRAME;
import static dev.hoori.db.app.AgentRig.MONGO_HOST;
import static dev.hoori.db.app.AgentRig.OPENED;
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
import dev.hoori.db.core.document.Bson;
import dev.hoori.db.core.document.Document;
import dev.hoori.db.core.document.Values;
import dev.hoori.db.core.execution.Failure;
import dev.hoori.db.core.execution.Result;
import dev.hoori.db.core.log.Purpose;
import dev.hoori.db.core.mcp.McpProtocol;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AgentDocumentsTest {
  private static final String UPDATE_ALL = "db.users.updateMany({}, { $set: { active: true } })";

  @Test
  void invalidDocumentRequestsCreateNoApprovalOrConnection(@TempDir Path dir) throws Exception {
    var mongoRw = mongoReadWrite();
    var mongoRo = mongoReadWrite().withName("docs-ro").withAgentAccess(AgentAccess.READ_ONLY);
    try (var rig = new AgentRig(dir, mongoRw, mongoRo)) {
      var s = rig.app.state();
      var session = openSession2026(s, "Claude Code");
      var withSchema = call(
          s,
          McpProtocol.TOOL_DESCRIBE,
          target(session, mongoRw.id())
              .put("database", "shop")
              .put("schema", "public")
              .put("table", "users")
              .toString());
      assertTrue(withSchema.at(POINTER_IS_ERROR).asBoolean());
      var refused =
          call(s, McpProtocol.TOOL_QUERY, queryArgs(session, mongoRw.id(), UPDATE_ALL, null));
      assertTrue(refused.at(POINTER_IS_ERROR).asBoolean());
      var roExec =
          call(s, McpProtocol.TOOL_EXECUTE, executeArgs(session, mongoRo.id(), "shop", UPDATE_ALL));
      assertTrue(roExec.at(POINTER_IS_ERROR).asBoolean());

      for (var tool : List.of(McpProtocol.TOOL_COMMIT, McpProtocol.TOOL_ROLLBACK)) {
        var response = call(s, tool, connArgs(session, mongoRw.id()));
        assertTrue(response.at(POINTER_IS_ERROR).asBoolean(), response.toString());
        assertTrue(
            response.at(POINTER_TEXT).stringValue().contains("no transactions"),
            response.toString());
      }
      assertTrue(rig.servers.calls.isEmpty(), "nothing sent before approval");
      assertTrue(s.agents.waitingRequests().isEmpty());
    }
  }

  @Test
  void catalogAccessAndReadGrantsNeverAuthorizeAWritingCommand(@TempDir Path dir) throws Exception {
    var mongoRw = mongoReadWrite().withColor(Color.GREEN).withUser("secret_mongo_user");
    try (var rig = new AgentRig(dir, mongoRw)) {
      rig.secrets.store(mongoRw.id(), "mongo-secret".toCharArray());
      var session = openSession2026(rig.app.state(), "Claude Code");
      approveCatalog(rig, mongoRw, session);
      grantReads(rig, mongoRw, session);
      approveWrites(rig, mongoRw, session);
    }
  }

  private static void approveCatalog(AgentRig rig, ConnectionProfile mongoRw, String session)
      throws Exception {
    var s = rig.app.state();
    var listDbsPending = call(s, McpProtocol.TOOL_LIST_OBJECTS, connArgs(session, mongoRw.id()));
    assertTrue(rig.servers.calls.isEmpty(), "nothing connected or sent before approval");
    var listDbs = rig.approve(session, listDbsPending);
    assertFalse(listDbs.at(POINTER_IS_ERROR).asBoolean(), listDbs.toString());
    assertEquals("shop", listDbs.at(POINTER_STRUCTURED + "/databases/0/name").stringValue());

    var args = target(session, mongoRw.id()).put("database", "shop");
    var listColls = call(s, McpProtocol.TOOL_LIST_OBJECTS, args.toString());
    var collsOut = rig.awaitDone(session, listColls);
    assertEquals("users", collsOut.at(POINTER_STRUCTURED + "/objects/0/name").stringValue());
    assertEquals(
        "collection", collsOut.at(POINTER_STRUCTURED + "/objects/0/kind").stringValue());

    var descCall = call(s, McpProtocol.TOOL_DESCRIBE, args.put("table", "users").toString());
    var descOut = rig.awaitDone(session, descCall);
    var descStructured = descOut.at(POINTER_STRUCTURED);
    assertEquals("users", descStructured.get("collection").stringValue());
    assertEquals("collection", descStructured.get("kind").stringValue());
    assertTrue(descStructured.get("sampled").asBoolean());
    assertEquals("_id", descStructured.at("/fields/0/name").stringValue());
    assertTrue(descStructured.has("indexes"));
    assertFalse(descStructured.has("foreignKeys"));
  }

  private static void grantReads(AgentRig rig, ConnectionProfile mongoRw, String session)
      throws Exception {
    var s = rig.app.state();
    var doc1 = Document.of(
        "_id",
        Bson.ObjectId.of("5f1d7a3b9c1e4b2a8d6f0e12"),
        "name",
        "Ada",
        "total",
        new Bson.Decimal128("42.50"));
    var doc2 = Document.of(
        "_id",
        Bson.ObjectId.of("5f1d7a3b9c1e4b2a8d6f0e13"),
        "name",
        "Grace",
        "total",
        new Bson.Decimal128("19.00"));
    var docs = List.of(doc1, doc2);
    var fields = Values.found(docs);
    var gridRows = docs.stream().map(d -> Values.row(fields, d)).toList();

    String findStmt = "db.users.find({})";
    String countStmt = "db.users.countDocuments({})";
    rig.servers.statement(findStmt, List.of(new Result.Rows(fields, 0, gridRows, docs)));
    rig.servers.statement(
        countStmt,
        List.of(new Result.Rows(
            List.of(new Field("count", "long", Kind.INTEGER)),
            0,
            List.of(List.of(2L)),
            List.of(Document.of("count", 2L)))));
    var queryCall = call(s, McpProtocol.TOOL_QUERY, queryArgs(session, mongoRw.id(), findStmt, 10));
    int queryReq = queryCall.at(POINTER_REQUEST).intValue();
    var queryTree = rig.tree(OPENED);
    assertTrue(queryTree.contains("read-only session"), queryTree);
    assertTrue(queryTree.contains("Allow reads of this connection for this session"), queryTree);
    assertFalse(queryTree.contains("rolled back"), queryTree);

    Script.run(
        "press #grant-reads-" + queryReq + "\nframe\npress #approve-request-" + queryReq
            + "\nframe\n" + AWAIT_FRAME + AWAIT_FRAME,
        rig.app,
        rig.out);
    var queryOut = rig.awaitDone(session, queryCall);
    assertFalse(queryOut.at(POINTER_IS_ERROR).asBoolean(), queryOut.toString());
    var qStructured = queryOut.at(POINTER_STRUCTURED);
    assertEquals(2, qStructured.get("rowCount").intValue());
    assertEquals(
        "5f1d7a3b9c1e4b2a8d6f0e12", qStructured.at("/documents/0/_id/$oid").stringValue());
    assertEquals("42.50", qStructured.at("/documents/0/total/$numberDecimal").stringValue());

    var grantedCall =
        call(s, McpProtocol.TOOL_QUERY, queryArgs(session, mongoRw.id(), countStmt, 10));
    assertTrue(s.agents.waitingRequests().isEmpty(), "read grant skips approval");
    var grantedOut = rig.awaitDone(session, grantedCall);
    assertEquals(2, grantedOut.at(POINTER_STRUCTURED + "/documents/0/count").intValue());

    var agentSession = s.agents.sessions().getFirst();
    var findAction = agentSession.history.actions().stream()
        .filter(a -> findStmt.equals(a.target().statement()))
        .findFirst()
        .orElseThrow();
    assertEquals(2, agentSession.history.rows(findAction).rows.size());
    Script.run(
        OPENED
            + "press #action-rows-%d-%d\nframe\n"
                .formatted(agentSession.number, findAction.number()),
        rig.app,
        rig.out);
    var gridTree = rig.app.tree().dump();
    assertTrue(gridTree.contains("Ada"), gridTree);
  }

  private static void approveWrites(AgentRig rig, ConnectionProfile mongoRw, String session)
      throws Exception {
    var s = rig.app.state();
    String secretCmd = "db.runCommand({ createUser: 'app', pwd: 'top-secret-pw', roles: [] })";
    rig.servers.statement(UPDATE_ALL, List.of(new Result.Count(2)));
    rig.servers.statement(
        secretCmd,
        List.of(new Result.Rows(
            List.of(new Field("ok", "double", Kind.DECIMAL)),
            0,
            List.of(List.of(1.0)),
            List.of(Document.of("ok", 1.0)))));
    var execCall =
        call(s, McpProtocol.TOOL_EXECUTE, executeArgs(session, mongoRw.id(), "shop", UPDATE_ALL));
    assertFalse(
        rig.servers.calls.stream().anyMatch(c -> c.contains(UPDATE_ALL)),
        "write must not be sent before approval");
    var execTree = rig.tree(OPENED);
    assertTrue(execTree.contains("cannot be rolled back"), execTree);
    assertTrue(execTree.contains("empty filter may affect every document"), execTree);

    var execOut = rig.approve(session, execCall);
    assertFalse(execOut.at(POINTER_IS_ERROR).asBoolean(), execOut.toString());
    assertEquals(2, execOut.at(POINTER_STRUCTURED + "/affectedRows").intValue());
    assertFalse(execOut.at(POINTER_STRUCTURED).has("transaction"));
    assertEquals(0, s.agents.openTransactionCount(), "MongoDB holds no open transactions");
    assertFalse(s.agents.hasTransactionAtStake());

    var secretCall =
        call(s, McpProtocol.TOOL_EXECUTE, executeArgs(session, mongoRw.id(), "shop", secretCmd));
    var secretTree = rig.tree(OPENED);
    assertFalse(secretTree.contains("top-secret-pw"), "pwd must be masked on approval card");
    assertTrue(secretTree.contains("***"), secretTree);
    var secretOut = rig.approve(session, secretCall);
    assertFalse(secretOut.at(POINTER_IS_ERROR).asBoolean(), secretOut.toString());
    var masked =
        s.agents.sessions().getFirst().history.actions().getLast().target().statement();
    assertTrue(masked.contains("***"), masked);
    assertFalse(masked.contains("top-secret-pw"));
    var log = s.statements.entries().stream()
        .filter(e -> e.sent().purpose() == Purpose.AGENT)
        .map(e -> e.sent().text())
        .toList();
    assertTrue(log.stream().anyMatch(sql -> sql.contains("createUser")));
    assertTrue(log.stream().noneMatch(sql -> sql.contains("top-secret-pw")));
  }

  private static ConnectionProfile mongoReadWrite() {
    return ConnectionProfile.of(Provider.MONGODB)
        .withName("docs-rw")
        .withHost(MONGO_HOST)
        .withDatabase("shop")
        .withAgentAccess(AgentAccess.READ_WRITE);
  }

  @Test
  void mongoDbCardShowsTheDatabaseItsStatementNames(@TempDir Path dir) throws Exception {
    var mongo = mongoReadWrite();
    try (var rig = new AgentRig(dir, mongo)) {
      var s = rig.app.state();
      var session = openSession2026(s, "Claude Code");
      String sibling = "db.getSiblingDB('audit').log.insertOne({ a: 1 })";
      var call =
          call(s, McpProtocol.TOOL_EXECUTE, executeArgs(session, mongo.id(), "shop", sibling));
      assertFalse(call.at(POINTER_IS_ERROR).asBoolean(), call.toString());
      Script.run("press role=button label=\"Agents\"\n" + OPENED, rig.app, rig.out);
      var tree = rig.app.tree().dump();
      assertTrue(tree.contains("· audit"), tree);
      assertFalse(tree.contains("· shop"), tree);
    }
  }

  @Test
  void mongoDbCommitAndRollbackWithdrawWaitingRequestsBeforeAnswering(@TempDir Path dir)
      throws Exception {
    var mongo = mongoReadWrite();
    try (var rig = new AgentRig(dir, mongo)) {
      var s = rig.app.state();
      var session = openSession2026(s, "Claude Code");
      for (var tool : List.of(McpProtocol.TOOL_COMMIT, McpProtocol.TOOL_ROLLBACK)) {
        var call = call(
            s,
            McpProtocol.TOOL_EXECUTE,
            executeArgs(session, mongo.id(), "shop", "db.users.deleteOne({ _id: 1 })"));
        int req = call.at(POINTER_REQUEST).intValue();
        var answer = call(s, tool, connArgs(session, mongo.id()));
        assertTrue(answer.at(POINTER_TEXT).stringValue().contains("no transactions"));
        assertTrue(s.agents.waitingRequests().isEmpty(), tool);
        var withdrawn = call(s, McpProtocol.TOOL_AWAIT_APPROVAL, awaitArgs(session, req));
        assertTrue(
            withdrawn.at(POINTER_TEXT).stringValue().contains("withdrawn by " + tool),
            withdrawn.toString());
      }
      assertTrue(rig.servers.calls.isEmpty(), "nothing sent");
    }
  }

  @Test
  void aMongoDbWriteSettlesBeforeADisconnectClosesItsLane(@TempDir Path dir) throws Exception {
    var mongo = mongoReadWrite();
    try (var rig = new AgentRig(dir, mongo)) {
      var s = rig.app.state();
      rig.secrets.store(mongo.id(), "mongo-secret".toCharArray());
      String first = "db.users.insertOne({ _id: 4, name: 'Kay' })";
      String held = "db.users.insertOne({ _id: 5, name: 'Lin' })";
      rig.servers.statement(first, List.of(new Result.Count(1)));
      rig.servers.statement(held, List.of(new Result.Count(1)));
      var session = openSession2026(s, "Claude Code");
      rig.approveExecute(session, mongo.id(), "shop", first);

      String key = "run " + MONGO_HOST + " " + held;
      rig.servers.hold(key);
      var call = call(s, McpProtocol.TOOL_EXECUTE, executeArgs(session, mongo.id(), "shop", held));
      approveWaiting(s, call.at(POINTER_REQUEST).intValue());
      assertTrue(rig.servers.awaitCall(key, Duration.ofSeconds(5)));
      s.catalog.disconnect(s, mongo.id());
      assertFalse(s.catalog.connected(mongo.id()));
      rig.servers.openAll();
      var out = rig.awaitDone(session, call);
      assertFalse(out.at(POINTER_IS_ERROR).asBoolean(), out.toString());
      assertEquals(1, out.at(POINTER_STRUCTURED + "/affectedRows").intValue());
    }
  }

  @Test
  void aMongoDbWriteWhoseReplyTheConnectionLostMayHaveTakenEffect(@TempDir Path dir)
      throws Exception {
    var mongo = mongoReadWrite();
    try (var rig = new AgentRig(dir, mongo)) {
      var s = rig.app.state();
      rig.secrets.store(mongo.id(), "mongo-secret".toCharArray());
      String bump = "db.users.updateOne({ _id: 1 }, { $inc: { visits: 1 } })";
      rig.servers.statement(
          bump, List.of(FakeServers.serverError(Failure.Kind.CONNECTION_LOST, "socket closed")));
      String first = "db.users.insertOne({ _id: 4, name: 'Kay' })";
      rig.servers.statement(first, List.of(new Result.Count(1)));
      var session = openSession2026(s, "Claude Code");
      rig.approveExecute(session, mongo.id(), "shop", first);
      var call = call(s, McpProtocol.TOOL_EXECUTE, executeArgs(session, mongo.id(), "shop", bump));
      approveWaiting(s, call.at(POINTER_REQUEST).intValue());
      var out = rig.awaitDone(session, call);
      String text = out.at(POINTER_TEXT).stringValue();
      assertTrue(out.at(POINTER_IS_ERROR).asBoolean(), out.toString());
      assertTrue(text.contains("the connection was lost"), text);
      assertTrue(text.contains(AgentWrites.UNCERTAIN_ADVICE), text);
    }
  }

  @Test
  void aMongoDbWriteAsItsSessionEndsAnswersItsOwnOutcomeOrThatItIsUnknown(@TempDir Path dir)
      throws Exception {
    var mongo = mongoReadWrite();
    try (var rig = new AgentRig(dir, mongo)) {
      var s = rig.app.state();
      rig.secrets.store(mongo.id(), "mongo-secret".toCharArray());
      String first = "db.users.insertOne({ _id: 4, name: 'Kay' })";
      String settles = "db.users.insertOne({ _id: 5, name: 'Lin' })";
      String hangs = "db.users.insertOne({ _id: 6, name: 'Max' })";
      for (var statement : List.of(first, settles, hangs)) {
        rig.servers.statement(statement, List.of(new Result.Count(1)));
      }

      // A write that settles within the bound gives the agent its own outcome.
      var session = openSession2026(s, "Claude Code");
      rig.approveExecute(session, mongo.id(), "shop", first);
      var settled = heldWriteAsSessionEnds(rig, session, mongo.id(), settles);
      rig.servers.openAll();
      pumpUntil(rig.app, settled.outcome::isDone);
      var settledOut = settled.outcome.get();
      assertFalse(settledOut.isError(), settledOut.text());
      assertEquals(1, settledOut.structured().get("affectedRows").intValue());

      // One the teardown gives up is neither OK nor cancelled: whether it took effect is unknown.
      var other = openSession2026(s, "Claude Code");
      rig.approveExecute(other, mongo.id(), "shop", first);
      var given = heldWriteAsSessionEnds(rig, other, mongo.id(), hangs);
      Script.run(
          "advance " + (AgentWrites.TEARDOWN.toSeconds() + 1) + "\nframe\n" + AWAIT_FRAME,
          rig.app,
          rig.out);
      pumpUntil(rig.app, given.outcome::isDone);
      var givenOut = given.outcome.get();
      assertTrue(givenOut.isError(), givenOut.text());
      assertTrue(givenOut.text().contains("unknown"), givenOut.text());
      assertTrue(givenOut.text().contains("Do not repeat"), givenOut.text());
      rig.servers.openAll();
    }
  }

  @Test
  void aMongoDbWriteAfterADisconnectAnswersItsOwnOutcomeAsItsSessionEnds(@TempDir Path dir)
      throws Exception {
    var mongo = mongoReadWrite();
    try (var rig = new AgentRig(dir, mongo)) {
      var s = rig.app.state();
      rig.secrets.store(mongo.id(), "mongo-secret".toCharArray());
      String first = "db.users.insertOne({ _id: 4, name: 'Kay' })";
      String held = "db.users.insertOne({ _id: 5, name: 'Lin' })";
      rig.servers.statement(first, List.of(new Result.Count(1)));
      rig.servers.statement(held, List.of(new Result.Count(1)));
      var session = openSession2026(s, "Claude Code");
      rig.approveExecute(session, mongo.id(), "shop", first);
      // The disconnect takes the write session away while the write settles.
      var request = heldWriteAsSessionEnds(
          rig, session, mongo.id(), held, () -> s.catalog.disconnect(s, mongo.id()));
      rig.servers.openAll();
      pumpUntil(rig.app, request.outcome::isDone);
      var out = request.outcome.get();
      assertFalse(out.isError(), out.text());
      assertEquals(1, out.structured().get("affectedRows").intValue());
    }
  }

  @Test
  void aMongoDbWriteStoppedAtItsDeadlineSaysWhetherItTookEffectIsUnknown(@TempDir Path dir)
      throws Exception {
    var mongo = mongoReadWrite();
    try (var rig = new AgentRig(dir, mongo)) {
      var s = rig.app.state();
      s.agents.queryTimeout = Duration.ofSeconds(2);
      rig.secrets.store(mongo.id(), "mongo-secret".toCharArray());
      String first = "db.users.insertOne({ _id: 4, name: 'Kay' })";
      String held = "db.users.insertOne({ _id: 5, name: 'Lin' })";
      rig.servers.statement(first, List.of(new Result.Count(1)));
      rig.servers.statement(held, List.of(new Result.Count(1)));
      var session = openSession2026(s, "Claude Code");
      rig.approveExecute(session, mongo.id(), "shop", first);
      String key = "run " + MONGO_HOST + " " + held;
      rig.servers.hold(key);
      var call = call(s, McpProtocol.TOOL_EXECUTE, executeArgs(session, mongo.id(), "shop", held));
      approveWaiting(s, call.at(POINTER_REQUEST).intValue());
      assertTrue(rig.servers.awaitCall(key, Duration.ofSeconds(5)));
      Script.run("advance 3\nframe\n" + AWAIT_FRAME, rig.app, rig.out);
      var out = rig.awaitDone(session, call);
      String text = out.at(POINTER_TEXT).stringValue();
      assertTrue(out.at(POINTER_IS_ERROR).asBoolean(), out.toString());
      assertTrue(text.contains("timed out"), text);
      assertTrue(text.contains("unknown"), text);
      assertTrue(text.contains("Do not repeat"), text);
      rig.servers.openAll();
    }
  }

  // Approves a write held at the server, then ends its session while it runs.
  private static AgentRequest.Approval heldWriteAsSessionEnds(
      AgentRig rig, String session, UUID connectionId, String statement) throws Exception {
    return heldWriteAsSessionEnds(rig, session, connectionId, statement, () -> {});
  }

  private static AgentRequest.Approval heldWriteAsSessionEnds(
      AgentRig rig, String session, UUID connectionId, String statement, Runnable beforeEnd)
      throws Exception {
    var s = rig.app.state();
    String key = "run " + MONGO_HOST + " " + statement;
    rig.servers.hold(key);
    var call =
        call(s, McpProtocol.TOOL_EXECUTE, executeArgs(session, connectionId, "shop", statement));
    int number = call.at(POINTER_REQUEST).intValue();
    var request = approveWaiting(s, number);
    assertTrue(rig.servers.awaitCall(key, Duration.ofSeconds(5)));
    beforeEnd.run();
    call2026(s, "end_session", "{\"session\":\"%s\"}".formatted(session));
    assertFalse(request.outcome.isDone(), "the write answers, not the session's end");
    return request;
  }

  @Test
  void aRepeatNoticeNamesOnlyAStatementOfTheSameDatabase(@TempDir Path dir) throws Exception {
    var mongo = mongoReadWrite();
    try (var rig = new AgentRig(dir, mongo)) {
      var s = rig.app.state();
      rig.secrets.store(mongo.id(), "mongo-secret".toCharArray());
      String audit =
          "db.getSiblingDB('audit').runCommand({ createUser: 'app', pwd: 'a1', roles: [] })";
      String other =
          "db.getSiblingDB('other').runCommand({ createUser: 'app', pwd: 'b2', roles: [] })";
      rig.servers.statement(
          audit,
          List.of(new Result.Rows(
              List.of(new Field("ok", "double", Kind.DECIMAL)),
              0,
              List.of(List.of(1.0)),
              List.of(Document.of("ok", 1.0)))));
      var session = openSession2026(s, "Claude Code");
      rig.approveExecute(session, mongo.id(), "shop", audit);
      var call = call(s, McpProtocol.TOOL_EXECUTE, executeArgs(session, mongo.id(), "shop", other));
      int req = call.at(POINTER_REQUEST).intValue();
      var tree = rig.tree(OPENED);
      assertTrue(tree.contains("· other"), tree);
      assertFalse(tree.contains("repeat-notice-" + req), tree);
      assertFalse(tree.contains("Same statement ran"), tree);
    }
  }

  @Test
  void aPasswordTheCommandDroppedStaysOutOfTheCard(@TempDir Path dir) throws Exception {
    var mongo = mongoReadWrite();
    try (var rig = new AgentRig(dir, mongo)) {
      var s = rig.app.state();
      for (var text : List.of(
          "db.c.insertOne({ x: { pwd: 's3cret' }, x: 1 })",
          "db.c.insertOne({ x: { 'pwd': 's3cret' }, x: 1 })",
          "db.c.insertOne({ x: { 'p\\x77d': 's3cret' }, x: 1 })",
          "db.c.insertOne({ x: { \"p\\u0077d\": 's3cret' }, x: 1 })",
          "db.c.insertOne({ x: { pwd: 's3cret' }",
          "db.c.updateOne({}, [{ $replaceWith: { $setField: { field: 'pwd', input: '$$ROOT',"
              + " value: 's3cret' } } }])")) {
        var masked = new AgentStatement(s, mongo, text).masked;
        assertFalse(masked.contains("s3cret"), text + " -> " + masked);
      }
      String plain = "db.c.insertOne({ password: 1 })";
      assertEquals(plain, new AgentStatement(s, mongo, plain).masked);
    }
  }
}
