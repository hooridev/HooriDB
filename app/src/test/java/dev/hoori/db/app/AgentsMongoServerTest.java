package dev.hoori.db.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rethinkj.ui.Script;
import dev.hoori.db.core.TestServer;
import dev.hoori.db.core.connect.DocumentConnector;
import dev.hoori.db.core.connection.AgentAccess;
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
import dev.hoori.db.core.mcp.McpResponse;
import dev.hoori.db.core.secret.Keyring;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;

/**
 * End-to-end app tests of MCP agents against core's real MongoDB {@link TestServer} in Docker:
 * catalog reads, read-only {@code query} refusing writes on a Read and write connection, approved
 * {@code execute} writing immediately, nothing sent before approval, and {@link Purpose#AGENT}
 * statement logging. Skipped without Docker.
 */
class AgentsMongoServerTest {

  private static final String OPENED = "frame\nadvance 1\nframe\n";
  private static final String AWAIT_FRAME = "await\nframe\n";
  private static final String POINTER_IS_ERROR = "/result/isError";
  private static final String POINTER_REQUEST = "/result/structuredContent/request";
  private static final String POINTER_TEXT = "/result/content/0/text";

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
    app.state().start();
    Script.run("size 1200 760\nframe\nawait\nframe\nawait\nframe\n", app, out);

    try (var check = openAdmin(server)) {
      dropCollection(check, "agent_app_test");
      try {
        var s = app.state();
        assertTrue(s.agents.running(), "MCP server should be running");

        var session = openSession(s);

        // 1. list_objects waits for approval; nothing connects or runs before Approve.
        var listDbsCall = json(call(
            s,
            McpProtocol.TOOL_LIST_OBJECTS,
            "{\"session\":\"%s\",\"connection\":\"%s\"}".formatted(session, profile.id())));
        int listDbsReq = listDbsCall.at(POINTER_REQUEST).intValue();
        assertFalse(s.catalog.connected(profile.id()), "must not connect before approval");
        assertTrue(s.statements.entries().isEmpty(), "nothing logged before approval");

        Script.run(
            "press role=button label=\"Agents\"\n" + OPENED + "press #approve-request-" + listDbsReq
                + "\nframe\n" + AWAIT_FRAME.repeat(6),
            app,
            out);
        var listDbs = json(call(
            s,
            McpProtocol.TOOL_AWAIT_APPROVAL,
            "{\"session\":\"%s\",\"request\":%d}".formatted(session, listDbsReq)));
        assertFalse(listDbs.at(POINTER_IS_ERROR).asBoolean(), listDbs.toString());
        assertTrue(
            listDbs.at("/result/structuredContent/databases").toString().contains("\"hoori\""),
            listDbs.toString());

        // 2. describe on hoori.orders returns sampled fields and indexes (including partial).
        var descCall = json(call(
            s,
            McpProtocol.TOOL_DESCRIBE,
            "{\"session\":\"%s\",\"connection\":\"%s\",\"database\":\"hoori\",\"table\":\"orders\"}"
                .formatted(session, profile.id())));
        int descReq = descCall.at(POINTER_REQUEST).intValue();
        Script.run(AWAIT_FRAME, app, out);
        var desc = json(call(
            s,
            McpProtocol.TOOL_AWAIT_APPROVAL,
            "{\"session\":\"%s\",\"request\":%d}".formatted(session, descReq)));
        assertFalse(desc.at(POINTER_IS_ERROR).asBoolean(), desc.toString());
        var descBody = desc.at("/result/structuredContent");
        assertEquals("orders", descBody.get("collection").stringValue());
        assertEquals("collection", descBody.get("kind").stringValue());
        assertTrue(descBody.get("sampled").asBoolean());
        assertTrue(descBody.get("fields").toString().contains("\"_id\""));
        assertTrue(descBody.get("indexes").toString().contains("\"_id_\""));
        assertTrue(descBody.get("indexes").toString().contains("partial"));

        // 3. query refuses a write even on a Read and write connection, without sending anything.
        var writeViaQuery = json(call(
            s,
            McpProtocol.TOOL_QUERY,
            queryArgs(
                session, profile.id(), "hoori", "db.agent_app_test.insertOne({ _id: 1 })", 10)));
        assertTrue(writeViaQuery.at(POINTER_IS_ERROR).asBoolean(), writeViaQuery.toString());
        assertEquals(0L, countDocs(check, "agent_app_test"));

        // 4. query reads Relaxed Extended JSON on a read-only DocumentSession, logged as AGENT.
        var readCall = json(call(
            s,
            McpProtocol.TOOL_QUERY,
            queryArgs(
                session,
                profile.id(),
                "hoori",
                "db.orders.find({ paid: true }).sort({ _id: 1 })",
                3)));
        int readReq = readCall.at(POINTER_REQUEST).intValue();
        Script.run(
            OPENED + "press #grant-reads-" + readReq + "\nframe\npress #approve-request-" + readReq
                + "\nframe\n" + AWAIT_FRAME.repeat(4),
            app,
            out);
        var readOut = json(call(
            s,
            McpProtocol.TOOL_AWAIT_APPROVAL,
            "{\"session\":\"%s\",\"request\":%d}".formatted(session, readReq)));
        assertFalse(readOut.at(POINTER_IS_ERROR).asBoolean(), readOut.toString());
        var readBody = readOut.at("/result/structuredContent");
        assertEquals(3, readBody.get("rowCount").intValue());
        assertTrue(readBody.get("truncated").asBoolean());
        assertTrue(readBody.at("/documents/0/total/$numberDecimal").isString());
        assertTrue(
            s.statements.entries().stream().anyMatch(e -> e.sent().purpose() == Purpose.AGENT));

        // 5. execute waits for approval (nothing written before Approve), then writes immediately.
        var execCall = json(call(
            s,
            McpProtocol.TOOL_EXECUTE,
            executeArgs(
                session,
                profile.id(),
                "hoori",
                "db.agent_app_test.insertOne({ _id: 7, name: 'agent-written' })")));
        int execReq = execCall.at(POINTER_REQUEST).intValue();
        Script.run(OPENED, app, out);
        assertEquals(0L, countDocs(check, "agent_app_test"), "nothing written before approval");

        Script.run(
            "press #approve-request-" + execReq + "\nframe\n" + AWAIT_FRAME.repeat(4), app, out);
        var execOut = json(call(
            s,
            McpProtocol.TOOL_AWAIT_APPROVAL,
            "{\"session\":\"%s\",\"request\":%d}".formatted(session, execReq)));
        assertFalse(execOut.at(POINTER_IS_ERROR).asBoolean(), execOut.toString());
        assertEquals(1L, execOut.at("/result/structuredContent/affectedRows").longValue());
        assertEquals(1L, countDocs(check, "agent_app_test"));

        // 6. commit and rollback on MongoDB answer that there is no transaction.
        var commitOut = json(call(
            s,
            McpProtocol.TOOL_COMMIT,
            "{\"session\":\"%s\",\"connection\":\"%s\"}".formatted(session, profile.id())));
        assertTrue(commitOut.at(POINTER_IS_ERROR).asBoolean());
        assertTrue(commitOut.at(POINTER_TEXT).stringValue().contains("no transactions"));
      } finally {
        dropCollection(check, "agent_app_test");
        app.state().agents.stop(app.state());
        app.await(Duration.ofSeconds(10));
        app.state().catalog.closeAll(app.state());
        if (app.state().drivers != null) {
          app.state().drivers.close();
        }
      }
    }
  }

  private static DocumentSession openAdmin(TestServer server) throws Exception {
    var opened = DocumentConnector.open(
        server.profile(), TestServer.password(), server.driver(), Duration.ofSeconds(10));
    return new DocumentSession(opened.client(), Provider.MONGODB.documents(), false);
  }

  private static void dropCollection(DocumentSession session, String name) {
    try {
      session.command("hoori", Document.of("drop", name));
    } catch (Exception _) {
      // Collection did not exist.
    }
  }

  private static long countDocs(DocumentSession session, String name) throws Exception {
    var reply = session.command("hoori", Document.of("count", name));
    return reply.get("n") instanceof Number n ? n.longValue() : 0L;
  }

  private static String openSession(State s) {
    var res = call(s, McpProtocol.TOOL_OPEN_SESSION, "{\"client\":\"Test\"}");
    assertEquals(200, res.status());
    return json(res).at("/result/structuredContent/session").stringValue();
  }

  private static String queryArgs(
      String session, UUID connection, String db, String statement, int maxRows) {
    var obj = McpProtocol.newObject()
        .put("session", session)
        .put("connection", connection.toString())
        .put("database", db)
        .put("statement", statement)
        .put("max_rows", maxRows);
    return obj.toString();
  }

  private static String executeArgs(String session, UUID connection, String db, String statement) {
    var obj = McpProtocol.newObject()
        .put("session", session)
        .put("connection", connection.toString())
        .put("database", db)
        .put("statement", statement);
    return obj.toString();
  }

  private static McpResponse call(State s, String tool, String argsJson) {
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

  private static JsonNode json(McpResponse response) {
    return McpProtocol.readTree(response.body());
  }
}
