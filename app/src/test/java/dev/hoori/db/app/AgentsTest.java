package dev.hoori.db.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rethinkj.ui.App;
import com.rethinkj.ui.Script;
import dev.hoori.db.core.connection.AgentAccess;
import dev.hoori.db.core.connection.ConnectionProfile;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.connection.Settings;
import dev.hoori.db.core.connection.SettingsStore;
import dev.hoori.db.core.connection.Workspace;
import dev.hoori.db.core.connection.WorkspaceStore;
import dev.hoori.db.core.mcp.McpProtocol;
import dev.hoori.db.core.mcp.McpResponse;
import dev.hoori.db.core.mcp.McpServer;
import dev.hoori.db.core.mcp.TokenStore;
import dev.hoori.db.core.secret.Keyring;
import java.io.IOException;
import java.net.BindException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;

/**
 * App-level tests of MCP agents without opening any socket: session lifecycle, connection exposure,
 * credential hiding in element trees, Settings → Agents, Agents panel, port-taken handling, and
 * idle expiry using an injectable clock.
 */
class AgentsTest {

  private static final String OPENED = "frame\nadvance 1\nframe\n";
  private static final String SAVE = "frame\nadvance 2\nframe\nawait\nframe\n";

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

  private static App<State> app(Path config) {
    return HooriDb.app(
        config, () -> new Keyring.Unavailable(Keyring.Reason.UNSUPPORTED_PLATFORM, "a test"));
  }

  private static App<State> appWithStarter(Path config, McpServer.Starter starter) {
    var app = HooriDb.create(
        config,
        new Services(
            () -> new Keyring.Unavailable(Keyring.Reason.UNSUPPORTED_PLATFORM, "a test"),
            null,
            Tester.SERVER,
            Servers.SERVER,
            null,
            starter),
        HooriDb.version());
    app.state().start();
    return app;
  }

  @Test
  void sessionsLifecycleExposureNoCredentialsAndPanel(@TempDir Path dir) throws IOException {
    var config = Files.createDirectories(dir.resolve("config"));
    var out = dir.resolve("out");

    var hidden = ConnectionProfile.of(Provider.POSTGRESQL)
        .withName("hidden-db")
        .withHost("hidden.internal")
        .withPort(5432)
        .withUser("secret_user")
        .withAgentAccess(AgentAccess.OFF);
    var readOnlyUnnamed = ConnectionProfile.of(Provider.MARIADB)
        .withName("") // blank name: must NEVER fall back to host in list_connections!
        .withHost("secret-host.internal")
        .withPort(3306)
        .withUser("db_reader")
        .withReadOnly(true)
        .withAgentAccess(AgentAccess.READ_WRITE); // clamped to READ_ONLY
    var readWrite = ConnectionProfile.of(Provider.MYSQL)
        .withName("shop-rw")
        .withHost("mysql.internal")
        .withPort(3307)
        .withUser("admin_user")
        .withAgentAccess(AgentAccess.READ_WRITE);
    new WorkspaceStore(config).save(new Workspace(List.of(hidden, readOnlyUnnamed, readWrite)));
    new SettingsStore(config).save(Settings.DEFAULT.withMcpPort(41234));

    var app = app(config);
    var clock = new MutableClock(Instant.parse("2026-06-01T12:00:00Z"));
    app.state().agents.clock = clock;

    // Server starts off by default; turn it on via Settings → Agents.
    Script.run("""
        size 1200 760
        frame
        await
        frame
        """, app, out);
    assertFalse(app.state().agents.running());

    Script.run("""
        key , control
        frame
        window "Settings"
        press role=option label="Agents"
        frame
        press role=switch label="MCP server"
        """ + SAVE + """
        snap agents-settings
        """, app, out);
    assertTrue(app.state().agents.running());
    var realToken = new TokenStore(config).loadExisting();
    assertEquals(64, realToken.length());

    // Real token must NEVER appear in the Settings → Agents element tree; <token> must appear.
    var settingsTree = Files.readString(out.resolve("settings-agents-settings.tree.txt"));
    assertFalse(settingsTree.contains(realToken), "real token must never appear in element tree");
    assertTrue(settingsTree.contains("<token>"), settingsTree);
    assertTrue(settingsTree.contains("127.0.0.1:41234/mcp"), settingsTree);

    // Copy buttons copy the REAL token and real snippets to clipboard.
    Script.run("""
        window "Settings"
        press #copy-token
        frame
        """, app, out);
    assertEquals(realToken, app.clipboard().read());

    Script.run("""
        window "Settings"
        press #copy-claude-command
        frame
        """, app, out);
    var copiedCmd = app.clipboard().read();
    assertTrue(copiedCmd.contains("http://127.0.0.1:41234/mcp"), copiedCmd);
    assertTrue(copiedCmd.contains("Authorization: Bearer " + realToken), copiedCmd);
    assertFalse(copiedCmd.contains("<token>"), copiedCmd);

    Script.run("""
        window "Settings"
        press #copy-json-config
        frame
        """, app, out);
    var copiedJson = app.clipboard().read();
    assertTrue(copiedJson.contains("\"Authorization\": \"Bearer " + realToken + "\""), copiedJson);
    assertFalse(copiedJson.contains("<token>"), copiedJson);

    // list_connections returns only exposed connections, never host/port/user/password.
    var listRes = call2026(app.state(), "list_connections", "{}");
    assertEquals(200, listRes.status());
    var listText = new String(listRes.body(), StandardCharsets.UTF_8);
    assertFalse(listText.contains("hidden-db"), listText);
    assertFalse(listText.contains("hidden.internal"), listText);
    assertFalse(listText.contains("secret-host.internal"), listText);
    assertFalse(listText.contains("mysql.internal"), listText);
    assertFalse(listText.contains("secret_user"), listText);
    assertFalse(listText.contains("db_reader"), listText);
    assertFalse(listText.contains("admin_user"), listText);
    var conns = json(listRes).at("/result/structuredContent/connections");
    for (var conn : conns) {
      assertEquals(
          Set.of("id", "name", "provider", "access", "connected"),
          Set.copyOf(conn.propertyNames()),
          conn.toString());
    }
    assertEquals(2, conns.size());
    assertEquals(readOnlyUnnamed.id().toString(), conns.get(0).get("id").stringValue());
    assertEquals("MariaDB", conns.get(0).get("name").stringValue());
    assertEquals("mariadb", conns.get(0).get("provider").stringValue());
    assertEquals("read_only", conns.get(0).get("access").stringValue());
    assertFalse(conns.get(0).get("connected").booleanValue());
    assertEquals("shop-rw", conns.get(1).get("name").stringValue());
    assertEquals("read_write", conns.get(1).get("access").stringValue());

    // Open sessions up to the 4-session cap; 5th fails with isError: true.
    var s1 = openSession2026(app.state(), "Claude Code");
    var s2 = openSession2026(app.state(), "Codex");
    openSession2026(app.state(), "Cursor");
    openSession2026(app.state(), "VS Code");
    assertEquals(4, app.state().agents.sessions().size());
    assertEquals(64, s1.length());
    assertNotEquals(s1, s2);
    var s5 = call2026(app.state(), "open_session", "{\"client\":\"Fifth\"}");
    assertTrue(json(s5).at("/result/isError").booleanValue());

    // Open Agents panel in main window: shows unverified client names, never session handles/token.
    Script.run("""
        window main
        press role=button label="Agents"
        """ + OPENED + """
        snap agents-panel
        """, app, out);
    var panelTree = Files.readString(out.resolve("agents-panel.tree.txt"));
    assertTrue(panelTree.contains("Claude Code"), panelTree);
    assertTrue(panelTree.contains("Unverified"), panelTree);
    assertTrue(panelTree.contains("4 agent sessions"), panelTree);
    assertFalse(panelTree.contains(realToken), "token must never appear in main window tree");
    assertFalse(panelTree.contains(s1), "session handle must never appear in element tree");

    // End one session via the panel's End button.
    Script.run("""
        window main
        press #end-session-1
        frame
        """, app, out);
    assertEquals(3, app.state().agents.sessions().size());

    // End one session via end_session tool.
    var endRes = call2026(app.state(), "end_session", "{\"session\":\"" + s2 + "\"}");
    assertTrue(json(endRes).at("/result/structuredContent/ended").booleanValue());
    assertEquals(2, app.state().agents.sessions().size());

    // End remaining sessions on idle after 10 minutes via injectable clock (no Thread.sleep).
    clock.advance(Duration.ofMinutes(10));
    app.state().agents.pruneIdle();
    assertTrue(app.state().agents.sessions().isEmpty());

    // 2025-11-25 transport session DELETE ends its linked agent session.
    var initRes = app.state().agents.dispatchPost(app.state(), Map.of(), """
            {
              "jsonrpc": "2.0",
              "id": 1,
              "method": "initialize",
              "params": { "protocolVersion": "2025-11-25", "capabilities": {} }
            }""".getBytes(
            StandardCharsets.UTF_8));
    var transportId = initRes.headers().get(McpProtocol.HEADER_SESSION_ID);
    var legacyOpen = app.state()
        .agents
        .dispatchPost(
            app.state(), Map.of(McpProtocol.HEADER_SESSION_ID, List.of(transportId)), """
            {
              "jsonrpc": "2.0",
              "id": 2,
              "method": "tools/call",
              "params": { "name": "open_session", "arguments": { "client": "Legacy" } }
            }""".getBytes(
                    StandardCharsets.UTF_8));
    assertEquals(200, legacyOpen.status());
    assertEquals(1, app.state().agents.sessions().size());

    var delRes = app.state()
        .agents
        .dispatchDelete(app.state(), Map.of(McpProtocol.HEADER_SESSION_ID, List.of(transportId)));
    assertEquals(204, delRes.status());
    assertTrue(app.state().agents.sessions().isEmpty());

    // Regenerate ends every active agent session and replaces the token file.
    openSession2026(app.state(), "BeforeRegen");
    assertEquals(1, app.state().agents.sessions().size());
    Script.run("""
        window "Settings"
        press #regenerate-token
        frame
        await
        frame
        """, app, out);
    assertTrue(app.state().agents.sessions().isEmpty(), "Regenerate ended all sessions");
    var regeneratedToken = new TokenStore(config).loadExisting();
    assertNotEquals(realToken, regeneratedToken);

    // Turning server off ends every active agent session while keeping mcpPort.
    openSession2026(app.state(), "BeforeOff");
    assertEquals(1, app.state().agents.sessions().size());
    Script.run("""
        window "Settings"
        press role=switch label="MCP server"
        """ + SAVE, app, out);
    assertFalse(app.state().agents.running());
    assertTrue(app.state().agents.sessions().isEmpty(), "turning server off ended all sessions");
    assertEquals(41234, app.state().settings.mcpPort(), "port is kept when turning off");
  }

  @Test
  void portTakenAtStartKeepsPortUnchangedAndReportsError(@TempDir Path dir) throws IOException {
    var config = Files.createDirectories(dir.resolve("config"));
    var out = dir.resolve("out");
    new SettingsStore(config).save(Settings.DEFAULT.withMcpServer(true).withMcpPort(45678));

    var attempted = new AtomicInteger();
    McpServer.Starter failingStarter = (port, token, protocol) -> {
      attempted.set(port);
      throw new BindException("Address already in use");
    };
    var app = appWithStarter(config, failingStarter);
    Script.run("""
        size 1200 760
        frame
        await
        frame
        await
        frame
        press role=button label="Agents"
        """ + OPENED + """
        snap panel-error
        key , control
        frame
        window "Settings"
        press role=option label="Agents"
        """ + OPENED + """
        snap settings-error
        """, app, out);

    assertEquals(45678, attempted.get());
    assertFalse(app.state().agents.running());
    assertEquals(45678, app.state().settings.mcpPort(), "port must never change unasked");
    assertTrue(app.state().agents.error().contains("45678"), app.state().agents.error());

    var panelTree = Files.readString(out.resolve("panel-error.tree.txt"));
    assertTrue(panelTree.contains("45678"), panelTree);
    assertTrue(panelTree.contains("Agents: off"), panelTree);

    var settingsTree = Files.readString(out.resolve("settings-settings-error.tree.txt"));
    assertTrue(settingsTree.contains("45678"), settingsTree);
    assertTrue(settingsTree.contains("MCP server could not start"), settingsTree);
  }

  @Test
  void anEmptyWorkspaceListsNothingAndAnUnreadOneFails(@TempDir Path dir) throws IOException {
    var empty = Files.createDirectories(dir.resolve("empty"));
    new SettingsStore(empty).save(Settings.DEFAULT.withMcpServer(true));
    var broken = Files.createDirectories(dir.resolve("broken"));
    new SettingsStore(broken).save(Settings.DEFAULT.withMcpServer(true));
    Files.writeString(broken.resolve("workspace.json"), "{");

    var listed = started(empty, dir);
    var result = json(call2026(listed.state(), "list_connections", "{}")).at("/result");
    assertFalse(result.at("/isError").asBoolean(), result.toString());
    assertTrue(result.at("/structuredContent/connections").isEmpty(), result.toString());

    var unread = started(broken, dir);
    assertTrue(unread.state().loadError != null);
    result = json(call2026(unread.state(), "list_connections", "{}")).at("/result");
    assertTrue(result.at("/isError").asBoolean(), result.toString());
  }

  private static App<State> started(Path config, Path dir) throws IOException {
    var app = app(config);
    // The settings, then the server's start, each read in the background.
    Script.run("size 800 600\nframe\nawait\nframe\nawait\nframe\n", app, dir.resolve("out"));
    assertTrue(app.state().agents.running());
    return app;
  }

  @Test
  void duplicateIsHiddenFromAgents(@TempDir Path dir) throws IOException {
    var config = Files.createDirectories(dir.resolve("config"));
    var exposed = ConnectionProfile.of(Provider.POSTGRESQL)
        .withHost("db.internal")
        .withAgentAccess(AgentAccess.READ_WRITE);
    new WorkspaceStore(config).save(new Workspace(List.of(exposed)));
    var app = app(config);
    Script.run("size 800 600\nframe\nawait\nframe\n", app, dir.resolve("out"));

    app.state().duplicate(app.state().profiles.getFirst());
    Script.run("await\nframe\n", app, dir.resolve("out")); // the save of the workspace

    var copy = app.state().profiles.getLast();
    assertEquals(2, app.state().profiles.size());
    assertEquals(AgentAccess.OFF, copy.agentAccess());
  }

  @Test
  void connectionDialogEditsAgentAccessAndClampsForReadOnly(@TempDir Path dir) throws IOException {
    var config = Files.createDirectories(dir.resolve("config"));
    var out = dir.resolve("out");
    var app = app(config);

    Script.run("""
        size 1200 760
        frame
        await
        """ + OPENED + """
        press role=button label="New connection"
        """ + OPENED + """
        press #host
        type "localhost"
        frame
        press #agents
        """ + OPENED + """
        press role=menuitem label="Read and write"
        """ + OPENED + """
        press #read-only
        frame
        press role=button label="Save"
        frame
        await
        frame
        """, app, out);

    var saved = new WorkspaceStore(config).load().connections();
    assertEquals(1, saved.size());
    assertTrue(saved.getFirst().readOnly());
    assertEquals(
        AgentAccess.READ_ONLY,
        saved.getFirst().agentAccess(),
        "checking read-only clamped Read and write to Read only");
  }

  private static String openSession2026(State s, String client) {
    var res = call2026(s, "open_session", "{\"client\":\"" + client + "\"}");
    assertEquals(200, res.status());
    return json(res).at("/result/structuredContent/session").stringValue();
  }

  private static McpResponse call2026(State s, String tool, String argsJson) {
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
