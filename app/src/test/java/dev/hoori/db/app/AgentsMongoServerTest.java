package dev.hoori.db.app;

import static dev.hoori.db.app.AgentCalls.POINTER_IS_ERROR;
import static dev.hoori.db.app.AgentCalls.POINTER_REQUEST;
import static dev.hoori.db.app.AgentCalls.POINTER_STRUCTURED;
import static dev.hoori.db.app.AgentCalls.POINTER_TEXT;
import static dev.hoori.db.app.AgentCalls.call;
import static dev.hoori.db.app.AgentCalls.connArgs;
import static dev.hoori.db.app.AgentCalls.executeArgs;
import static dev.hoori.db.app.AgentCalls.openSession2026;
import static dev.hoori.db.app.AgentCalls.queryArgs;
import static dev.hoori.db.app.AgentCalls.target;
import static dev.hoori.db.app.AgentRig.OPENED;
import static dev.hoori.db.app.AgentRig.awaitDone;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rethinkj.ui.App;
import com.rethinkj.ui.Script;
import dev.hoori.db.core.TestServer;
import dev.hoori.db.core.connect.DocumentConnector;
import dev.hoori.db.core.connection.AgentAccess;
import dev.hoori.db.core.connection.ConnectionProfile;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.connection.Settings;
import dev.hoori.db.core.connection.SettingsStore;
import dev.hoori.db.core.connection.Workspace;
import dev.hoori.db.core.connection.WorkspaceStore;
import dev.hoori.db.core.document.Document;
import dev.hoori.db.core.document.DocumentSession;
import dev.hoori.db.core.driver.Driver;
import dev.hoori.db.core.driver.DriverStore;
import dev.hoori.db.core.log.Purpose;
import dev.hoori.db.core.mcp.McpProtocol;
import dev.hoori.db.core.secret.Keyring;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Checks the approval flow against MongoDB and independently observes the resulting writes. */
class AgentsMongoServerTest {
  private static final String COLLECTION = "agent_app_test";

  @Test
  void catalogQueryAndExecuteAgainstRealMongoDbServer(@TempDir Path dir) throws Exception {
    var server = TestServer.of(Provider.MONGODB);
    var profile = server.profile().withName("docs-live").withAgentAccess(AgentAccess.READ_WRITE);

    var config = Files.createDirectories(dir.resolve("config"));
    var out = dir.resolve("out");
    var repo = new FakeDrivers(Files.createDirectories(dir.resolve("repository"))).publishAll();
    var driverDir = dir.resolve("drivers");
    new DriverStore(driverDir, repo)
        .download(Driver.of(Provider.MONGODB), FakeDrivers.VERSION, DriverStore.Progress.NONE);
    var secrets = new ConnectionsTest.Secrets();
    secrets.store(profile.id(), TestServer.password());

    Servers real = (p, password, driver, timeout) ->
        Servers.SERVER.openForAgent(p, password, server.driver(), timeout);
    new WorkspaceStore(config).save(new Workspace(List.of(profile)));
    new SettingsStore(config).save(Settings.DEFAULT.withMcpServer(true).withMcpPort(41261));

    var app = HooriDb.create(
        config,
        new Services(
            () -> new Keyring.Available(secrets),
            repo.drivers(driverDir),
            Tester.SERVER,
            real,
            null,
            null),
        HooriDb.version());
    try {
      app.state().start();
      Script.run("size 1200 760\nframe\nawait\nframe\nawait\nframe\n", app, out);

      try (var check = openAdmin(server)) {
        dropCollection(check);
        try {
          var s = app.state();
          assertTrue(s.agents.running(), "MCP server should be running");

          var session = openSession2026(s, "Test");
          approveCatalog(app, out, profile, session);
          var writeViaQuery = call(
              s,
              McpProtocol.TOOL_QUERY,
              queryArgs(
                  session, profile.id(), "hoori", "db.agent_app_test.insertOne({ _id: 1 })", 10));
          assertTrue(writeViaQuery.at(POINTER_IS_ERROR).asBoolean(), writeViaQuery.toString());
          assertEquals(0L, countDocs(check));

          var readCall = call(
              s,
              McpProtocol.TOOL_QUERY,
              queryArgs(
                  session,
                  profile.id(),
                  "hoori",
                  "db.orders.find({ paid: true }).sort({ _id: 1 })",
                  3));
          int readReq = readCall.at(POINTER_REQUEST).intValue();
          Script.run(
              OPENED + "press #grant-reads-" + readReq + "\nframe\npress #approve-request-"
                  + readReq + "\nframe\n",
              app,
              out);
          var readOut = awaitDone(app, session, readCall);
          assertFalse(readOut.at(POINTER_IS_ERROR).asBoolean(), readOut.toString());
          var readBody = readOut.at(POINTER_STRUCTURED);
          assertEquals(3, readBody.get("rowCount").intValue());
          assertTrue(readBody.get("truncated").asBoolean());
          assertTrue(readBody.at("/documents/0/total/$numberDecimal").isString());
          assertTrue(
              s.statements.entries().stream().anyMatch(e -> e.sent().purpose() == Purpose.AGENT));

          var execCall = call(
              s,
              McpProtocol.TOOL_EXECUTE,
              executeArgs(
                  session,
                  profile.id(),
                  "hoori",
                  "db.agent_app_test.insertOne({ _id: 7, name: 'agent-written' })"));
          int execReq = execCall.at(POINTER_REQUEST).intValue();
          Script.run(OPENED, app, out);
          assertEquals(0L, countDocs(check), "nothing written before approval");

          Script.run("press #approve-request-" + execReq + "\nframe\n", app, out);
          var execOut = awaitDone(app, session, execCall);
          assertFalse(execOut.at(POINTER_IS_ERROR).asBoolean(), execOut.toString());
          assertEquals(1L, execOut.at(POINTER_STRUCTURED + "/affectedRows").longValue());
          assertEquals(1L, countDocs(check));

          var commitOut = call(s, McpProtocol.TOOL_COMMIT, connArgs(session, profile.id()));
          assertTrue(commitOut.at(POINTER_IS_ERROR).asBoolean());
          assertTrue(commitOut.at(POINTER_TEXT).stringValue().contains("no transactions"));
        } finally {
          dropCollection(check);
        }
      }
    } finally {
      AgentRig.shutdown(app);
    }
  }

  private static void approveCatalog(
      App<State> app, Path out, ConnectionProfile profile, String session) throws Exception {
    var s = app.state();
    var listDbsCall = call(s, McpProtocol.TOOL_LIST_OBJECTS, connArgs(session, profile.id()));
    int listDbsReq = listDbsCall.at(POINTER_REQUEST).intValue();
    assertFalse(s.catalog.connected(profile.id()), "must not connect before approval");
    assertTrue(s.statements.entries().isEmpty(), "nothing logged before approval");

    Script.run(
        "press role=button label=\"Agents\"\n" + OPENED + "press #approve-request-" + listDbsReq
            + "\nframe\n",
        app,
        out);
    var listDbs = awaitDone(app, session, listDbsCall);
    assertFalse(listDbs.at(POINTER_IS_ERROR).asBoolean(), listDbs.toString());
    assertTrue(
        listDbs.at(POINTER_STRUCTURED + "/databases").toString().contains("\"hoori\""),
        listDbs.toString());

    var descCall = call(
        s,
        McpProtocol.TOOL_DESCRIBE,
        target(session, profile.id())
            .put("database", "hoori")
            .put("table", "orders")
            .toString());
    var desc = awaitDone(app, session, descCall);
    assertFalse(desc.at(POINTER_IS_ERROR).asBoolean(), desc.toString());
    var descBody = desc.at(POINTER_STRUCTURED);
    assertEquals("orders", descBody.get("collection").stringValue());
    assertEquals("collection", descBody.get("kind").stringValue());
    assertTrue(descBody.get("sampled").asBoolean());
    assertTrue(descBody.get("fields").toString().contains("\"_id\""));
    assertTrue(descBody.get("indexes").toString().contains("\"_id_\""));
    assertTrue(descBody.get("indexes").toString().contains("partial"));
  }

  private static DocumentSession openAdmin(TestServer server) throws Exception {
    var opened = DocumentConnector.open(
        server.profile(), TestServer.password(), server.driver(), Duration.ofSeconds(10));
    return new DocumentSession(opened.client(), Provider.MONGODB.documents(), false);
  }

  private static void dropCollection(DocumentSession session) {
    try {
      session.command("hoori", Document.of("drop", COLLECTION));
    } catch (Exception _) {
      // Collection did not exist.
    }
  }

  private static long countDocs(DocumentSession session) throws Exception {
    var reply = session.command("hoori", Document.of("count", COLLECTION));
    return assertInstanceOf(Number.class, reply.get("n")).longValue();
  }
}
