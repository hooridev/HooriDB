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
import static dev.hoori.db.app.AgentRig.AWAIT_FRAME;
import static dev.hoori.db.app.AgentRig.MONGO_HOST;
import static dev.hoori.db.app.AgentRig.OPENED;
import static dev.hoori.db.app.AgentRig.SETTLE_CONNECT;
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
  @Test
  void mongoDbCatalogQueryExecuteCardsWarningsMaskingAndNoTransactions(@TempDir Path dir)
      throws Exception {
    var mongoRw = ConnectionProfile.of(Provider.MONGODB)
        .withName("docs-rw")
        .withHost(MONGO_HOST)
        .withDatabase("shop")
        .withUser("secret_mongo_user")
        .withColor(Color.GREEN)
        .withAgentAccess(AgentAccess.READ_WRITE);
    var mongoRo = ConnectionProfile.of(Provider.MONGODB)
        .withName("docs-ro")
        .withHost(MONGO_HOST)
        .withDatabase("shop")
        .withAgentAccess(AgentAccess.READ_ONLY);

    try (var rig = new AgentRig(dir, mongoRw, mongoRo)) {
      var s = rig.app.state();
      rig.secrets.store(mongoRw.id(), "mongo-secret".toCharArray());
      rig.secrets.store(mongoRo.id(), "mongo-secret".toCharArray());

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
      String updateAllStmt = "db.users.updateMany({}, { $set: { active: true } })";
      String secretCmd = "db.runCommand({ createUser: 'app', pwd: 'top-secret-pw', roles: [] })";

      rig.servers.statement(findStmt, List.of(new Result.Rows(fields, 0, gridRows, docs)));
      rig.servers.statement(
          countStmt,
          List.of(new Result.Rows(
              List.of(new Field("count", "long", Kind.INTEGER)),
              0,
              List.of(List.of(2L)),
              List.of(Document.of("count", 2L)))));
      rig.servers.statement(updateAllStmt, List.of(new Result.Count(2)));
      rig.servers.statement(
          secretCmd,
          List.of(new Result.Rows(
              List.of(new Field("ok", "double", Kind.DECIMAL)),
              0,
              List.of(List.of(1.0)),
              List.of(Document.of("ok", 1.0)))));

      var session = openSession2026(s, "Claude Code");

      // 1. Validation: schema refused on MongoDB, writes/use refused by query, execute refused on
      // read-only, commit/rollback answer no transaction — all before creating any approval card.
      var withSchema = call(
          s,
          McpProtocol.TOOL_DESCRIBE,
          "{\"session\":\"%s\",\"connection\":\"%s\",\"database\":\"shop\",\"schema\":\"public\",\"table\":\"users\"}"
              .formatted(session, mongoRw.id()));
      assertTrue(withSchema.at(POINTER_IS_ERROR).asBoolean());

      for (var badQuery : List.of(
          "use admin",
          "db.users.insertOne({ a: 1 })",
          "db.users.find(); db.users.countDocuments({})")) {
        var refused =
            call(s, McpProtocol.TOOL_QUERY, queryArgs(session, mongoRw.id(), badQuery, null));
        assertTrue(refused.at(POINTER_IS_ERROR).asBoolean(), "query must refuse: " + badQuery);
      }

      var roExec = call(
          s, McpProtocol.TOOL_EXECUTE, executeArgs(session, mongoRo.id(), "shop", updateAllStmt));
      assertTrue(roExec.at(POINTER_IS_ERROR).asBoolean());

      var commitRes = call(s, McpProtocol.TOOL_COMMIT, connArgs(session, mongoRw.id()));
      assertTrue(commitRes.at(POINTER_IS_ERROR).asBoolean());
      assertTrue(
          commitRes.at(POINTER_TEXT).stringValue().contains("no transactions"),
          commitRes.toString());

      var rollbackRes = call(s, McpProtocol.TOOL_ROLLBACK, connArgs(session, mongoRw.id()));
      assertTrue(rollbackRes.at(POINTER_IS_ERROR).asBoolean());
      assertTrue(
          rollbackRes.at(POINTER_TEXT).stringValue().contains("no transactions"),
          rollbackRes.toString());

      assertTrue(rig.servers.calls.isEmpty(), "nothing sent before approval");
      assertTrue(s.agents.waitingRequests().isEmpty());

      // 2. list_objects (databases) -> waits for approval, nothing sent before Approve.
      var listDbsPending = call(s, McpProtocol.TOOL_LIST_OBJECTS, connArgs(session, mongoRw.id()));
      int listDbsReq = listDbsPending.at(POINTER_REQUEST).intValue();
      assertTrue(rig.servers.calls.isEmpty(), "nothing connected or sent before approval");

      Script.run(
          "press role=button label=\"Agents\"\n" + OPENED + "press #approve-request-" + listDbsReq
              + "\nframe\n" + SETTLE_CONNECT,
          rig.app,
          rig.out);
      var listDbs = call(s, McpProtocol.TOOL_AWAIT_APPROVAL, awaitArgs(session, listDbsReq));
      assertFalse(listDbs.at(POINTER_IS_ERROR).asBoolean(), listDbs.toString());
      assertEquals(
          "shop", listDbs.at("/result/structuredContent/databases/0/name").stringValue());

      // 3. list_objects (collections) and describe (sampled fields + indexes, no foreignKeys).
      var listColls = call(
          s,
          McpProtocol.TOOL_LIST_OBJECTS,
          "{\"session\":\"%s\",\"connection\":\"%s\",\"database\":\"shop\"}"
              .formatted(session, mongoRw.id()));
      int listCollsReq = listColls.at(POINTER_REQUEST).intValue();
      Script.run(AWAIT_FRAME, rig.app, rig.out);
      var collsOut = call(s, McpProtocol.TOOL_AWAIT_APPROVAL, awaitArgs(session, listCollsReq));
      assertEquals(
          "users", collsOut.at("/result/structuredContent/objects/0/name").stringValue());
      assertEquals(
          "collection", collsOut.at("/result/structuredContent/objects/0/kind").stringValue());

      var descCall = call(
          s,
          McpProtocol.TOOL_DESCRIBE,
          "{\"session\":\"%s\",\"connection\":\"%s\",\"database\":\"shop\",\"table\":\"users\"}"
              .formatted(session, mongoRw.id()));
      int descReq = descCall.at(POINTER_REQUEST).intValue();
      Script.run(AWAIT_FRAME, rig.app, rig.out);
      var descOut = call(s, McpProtocol.TOOL_AWAIT_APPROVAL, awaitArgs(session, descReq));
      var descStructured = descOut.at("/result/structuredContent");
      assertEquals("users", descStructured.get("collection").stringValue());
      assertEquals("collection", descStructured.get("kind").stringValue());
      assertTrue(descStructured.get("sampled").asBoolean());
      assertEquals("_id", descStructured.at("/fields/0/name").stringValue());
      assertTrue(descStructured.has("indexes"));
      assertFalse(descStructured.has("foreignKeys"));

      // 4. query: shows read-only session card with read grant checkbox; approves and runs on
      // read-only lane, returning Relaxed Extended JSON and populating the action grid.
      var queryCall =
          call(s, McpProtocol.TOOL_QUERY, queryArgs(session, mongoRw.id(), findStmt, 10));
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
      var queryOut = call(s, McpProtocol.TOOL_AWAIT_APPROVAL, awaitArgs(session, queryReq));
      assertFalse(queryOut.at(POINTER_IS_ERROR).asBoolean(), queryOut.toString());
      var qStructured = queryOut.at("/result/structuredContent");
      assertEquals(2, qStructured.get("rowCount").intValue());
      assertEquals(
          "5f1d7a3b9c1e4b2a8d6f0e12", qStructured.at("/documents/0/_id/$oid").stringValue());
      assertEquals("42.50", qStructured.at("/documents/0/total/$numberDecimal").stringValue());

      // Second query runs immediately under the session read grant without an approval card.
      var grantedCall =
          call(s, McpProtocol.TOOL_QUERY, queryArgs(session, mongoRw.id(), countStmt, 10));
      int grantedReq = grantedCall.at(POINTER_REQUEST).intValue();
      assertTrue(s.agents.waitingRequests().isEmpty(), "read grant skips approval");
      Script.run(AWAIT_FRAME, rig.app, rig.out);
      var grantedOut = call(s, McpProtocol.TOOL_AWAIT_APPROVAL, awaitArgs(session, grantedReq));
      assertEquals(
          2, grantedOut.at("/result/structuredContent/documents/0/count").intValue());

      // Verify the Agents tab's action history kept the query's rows for grid inspection.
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

      // 5. execute with empty filter: card marks Commands.every warning and cannot be rolled back;
      // nothing is sent until Approve, and after execute there is still no open transaction.
      var execCall = call(
          s, McpProtocol.TOOL_EXECUTE, executeArgs(session, mongoRw.id(), "shop", updateAllStmt));
      int execReq = execCall.at(POINTER_REQUEST).intValue();
      assertFalse(
          rig.servers.calls.stream().anyMatch(c -> c.contains(updateAllStmt)),
          "write must not be sent before approval");
      var execTree = rig.tree(OPENED);
      assertTrue(execTree.contains("cannot be rolled back"), execTree);
      assertTrue(execTree.contains("empty filter may affect every document"), execTree);

      Script.run(
          "press #approve-request-" + execReq + "\nframe\n" + AWAIT_FRAME + AWAIT_FRAME,
          rig.app,
          rig.out);
      var execOut = call(s, McpProtocol.TOOL_AWAIT_APPROVAL, awaitArgs(session, execReq));
      assertFalse(execOut.at(POINTER_IS_ERROR).asBoolean(), execOut.toString());
      assertEquals(2, execOut.at("/result/structuredContent/affectedRows").intValue());
      assertFalse(execOut.at("/result/structuredContent").has("transaction"));
      assertEquals(0, s.agents.openTransactionCount(), "MongoDB holds no open transactions");
      assertFalse(s.agents.hasTransactionAtStake());

      // 6. execute with pwd field: password is masked on the card, in action history, and in log.
      var secretCall =
          call(s, McpProtocol.TOOL_EXECUTE, executeArgs(session, mongoRw.id(), "shop", secretCmd));
      int secretReq = secretCall.at(POINTER_REQUEST).intValue();
      var secretTree = rig.tree(OPENED);
      assertFalse(secretTree.contains("top-secret-pw"), "pwd must be masked on approval card");
      assertTrue(secretTree.contains("***"), secretTree);
      Script.run(
          "press #approve-request-" + secretReq + "\nframe\n" + AWAIT_FRAME + AWAIT_FRAME,
          rig.app,
          rig.out);
      assertTrue(
          agentSession.history.actions().stream()
              .noneMatch(a -> a.target().statement().contains("top-secret-pw")),
          "pwd must be masked in action history");
      assertTrue(
          s.statements.entries().stream()
              .filter(e -> e.sent().purpose() == Purpose.AGENT)
              .noneMatch(e -> e.sent().text().contains("top-secret-pw")),
          "pwd must be masked in statement log");
    }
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
