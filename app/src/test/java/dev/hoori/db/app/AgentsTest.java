package dev.hoori.db.app;

import static dev.hoori.db.app.AgentCalls.POINTER_IS_ERROR;
import static dev.hoori.db.app.AgentCalls.POINTER_LEVEL;
import static dev.hoori.db.app.AgentCalls.POINTER_REQUEST;
import static dev.hoori.db.app.AgentCalls.POINTER_STATUS;
import static dev.hoori.db.app.AgentCalls.POINTER_STRUCTURED;
import static dev.hoori.db.app.AgentCalls.awaitArgs;
import static dev.hoori.db.app.AgentCalls.call;
import static dev.hoori.db.app.AgentCalls.call2026;
import static dev.hoori.db.app.AgentCalls.connArgs;
import static dev.hoori.db.app.AgentCalls.json;
import static dev.hoori.db.app.AgentCalls.openSession2026;
import static dev.hoori.db.app.AgentRig.OPENED;
import static dev.hoori.db.app.AgentRig.PG_HOST;
import static dev.hoori.db.app.AgentRig.SETTLE_CONNECT;
import static dev.hoori.db.app.AgentRig.SHOP_PG;
import static dev.hoori.db.app.AgentRig.pumpUntil;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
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
import dev.hoori.db.core.mcp.McpServer;
import dev.hoori.db.core.mcp.TokenStore;
import dev.hoori.db.core.secret.Keyring;
import java.io.IOException;
import java.net.BindException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;

/** Desktop agent settings, sessions and the loopback server. */
class AgentsTest {

  private static final String SAVE = "frame\nadvance 2\nframe\nawait\nframe\n";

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

  // Ends the app before JUnit deletes the test's folder, which it writes into: a save that ended
  // can start the next one in the frame that takes its result, after a script's last await.
  private static void exit(App<State> app, Path out) throws IOException {
    Script.run("window main\n" + ConsoleTransactions.EXIT, app, out);
    for (int round = 0; round < 5 && !app.windows().all().isEmpty(); round++) {
      Script.run("await\nframe\n", app, out);
    }
    assertTrue(app.windows().all().isEmpty(), "Exit ends the app");
    Script.run("await\n", app, out);
  }

  @Test
  void claudeCommandAddsGloballyAndReachesWindowsFromWsl(@TempDir Path dir) {
    var s = app(dir).state();
    s.settings = Settings.DEFAULT.withMcpPort(41239);
    assertEquals(
        "claude mcp add --transport http hooridb http://127.0.0.1:41239/mcp"
            + " --header \"Authorization: Bearer <token>\"",
        s.agents.claudeCommandDisplay(s));
    s.settings = s.settings.withClaudeGlobal(true).withMcpAllInterfaces(true);
    assertEquals(
        "claude mcp add --transport http --scope user hooridb"
            + " http://$(ip route show default | awk '{print $3}'):41239/mcp"
            + " --header \"Authorization: Bearer <token>\"",
        s.agents.claudeCommandDisplay(s));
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
    var clock = new AgentRig.MutableClock(Instant.parse("2026-06-01T12:00:00Z"));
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
        wheel #page-AGENTS 0 400
        frame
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
        wheel #page-AGENTS 0 -400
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

    // Open Agents tab in main window: shows unverified client names, never session handles/token.
    Script.run("""
        window main
        press role=button label="Agents"
        """ + OPENED, app, out);
    var tabTree = app.tree().dump();
    var mainTabs = app.state().tabs.main().active();
    assertEquals(1, mainTabs.tabs().size());
    assertTrue(mainTabs.activeTab() instanceof AgentsTab);
    assertEquals(Frame.WORKSPACE_PANEL, app.state().panel, "Agents button must not switch sidebar");

    // Pressing the rail button again reuses the open Agents tab (at most one).
    Script.run("""
        window main
        press role=button label="Agents"
        frame
        """, app, out);
    assertEquals(1, mainTabs.tabs().size());

    // Closing the tab leaves sessions intact; the status line item reopens it.
    Script.run("""
        window main
        key W control
        """ + OPENED, app, out);
    assertTrue(mainTabs.tabs().stream().noneMatch(AgentsTab.class::isInstance), "Ctrl+W closes it");
    Script.run("""
        window main
        press #agents
        """ + OPENED, app, out);
    assertEquals(1, mainTabs.tabs().size());
    assertTrue(mainTabs.activeTab() instanceof AgentsTab);
    assertEquals(4, app.state().agents.sessions().size());

    assertTrue(tabTree.contains("Claude Code"), tabTree);
    assertTrue(tabTree.contains("Unverified"), tabTree);
    assertTrue(tabTree.contains("4 agent sessions"), tabTree);
    assertFalse(tabTree.contains(realToken), "token must never appear in main window tree");
    assertFalse(tabTree.contains(s1), "session handle must never appear in element tree");

    // End one session via the tab's End button.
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
    app.state().agents.pruneIdle(app.state());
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

    // Its handle used on another transport, as after the first one expired, goes on with that one,
    // whose DELETE then ends it.
    var legacyHandle = json(legacyOpen).at(POINTER_STRUCTURED + "/session").stringValue();
    var nextInit = app.state().agents.dispatchPost(app.state(), Map.of(), """
            {
              "jsonrpc": "2.0",
              "id": 1,
              "method": "initialize",
              "params": { "protocolVersion": "2025-11-25", "capabilities": {} }
            }""".getBytes(
            StandardCharsets.UTF_8));
    var nextTransport = nextInit.headers().get(McpProtocol.HEADER_SESSION_ID);
    app.state()
        .agents
        .dispatchPost(
            app.state(),
            Map.of(McpProtocol.HEADER_SESSION_ID, List.of(nextTransport)),
            """
            {
              "jsonrpc": "2.0",
              "id": 3,
              "method": "tools/call",
              "params": { "name": "await_approval", "arguments": %s }
            }""".formatted(awaitArgs(legacyHandle, 999)).getBytes(StandardCharsets.UTF_8));
    var delRes = app.state()
        .agents
        .dispatchDelete(app.state(), Map.of(McpProtocol.HEADER_SESSION_ID, List.of(transportId)));
    assertEquals(204, delRes.status());
    assertEquals(1, app.state().agents.sessions().size(), "the first transport no longer holds it");
    app.state()
        .agents
        .dispatchDelete(app.state(), Map.of(McpProtocol.HEADER_SESSION_ID, List.of(nextTransport)));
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
    exit(app, out);
  }

  @Test
  void listeningOnAllInterfacesRestartsTheRunningServer(@TempDir Path dir) throws IOException {
    var config = Files.createDirectories(dir.resolve("config"));
    new SettingsStore(config).save(Settings.DEFAULT.withMcpServer(true).withMcpPort(45679));
    var binds = new CopyOnWriteArrayList<Boolean>();
    McpServer.Starter starter = (port, allInterfaces, token, protocol) -> {
      binds.add(allInterfaces);
      return McpServer.start(0, false, token, protocol);
    };
    var app = appWithStarter(config, starter);
    Script.run("size 800 600\nframe\nawait\nframe\nawait\nframe\n", app, dir.resolve("out"));
    Script.run(OPENED + "press #agents\n" + OPENED, app, dir.resolve("out"));
    var local = app.tree().dump();
    assertTrue(local.contains("127.0.0.1:" + app.state().agents.activePort(app.state())), local);
    app.state().choose(app.state().settings.withMcpAllInterfaces(true));
    Script.run("frame\nawait\nframe\nawait\nframe\n", app, dir.resolve("out"));
    assertEquals(List.of(false, true), binds);
    var network = app.tree().dump();
    assertTrue(network.contains("All interfaces"), network);
    assertTrue(network.contains(app.state().agents.displayedPort(app.state())), network);
    app.state().choose(app.state().settings.withMcpServer(false));
    Script.run("frame\nawait\nframe\n", app, dir.resolve("out"));
    exit(app, dir.resolve("out"));
  }

  @Test
  void aRestartWhileRegenerateWritesTheTokenServesOnlyTheNewOne(@TempDir Path dir)
      throws Exception {
    var config = Files.createDirectories(dir.resolve("config"));
    var out = dir.resolve("out");
    var restarted = restartedWhileRegenerating(config, out, null);
    var app = restarted.app();
    var s = app.state();
    assertTrue(s.agents.running());
    var fresh = new TokenStore(config).loadExisting();
    assertNotEquals(restarted.retired(), fresh);
    var http = HttpClient.newHttpClient();
    int port = s.agents.activePort(s);
    assertEquals(401, statusOfGet(http, port, restarted.retired()), "the retired token is refused");
    assertEquals(405, statusOfGet(http, port, fresh), "the new token is let in");
    exit(app, out);
  }

  @Test
  void aRestartWhileRegenerateFailsStaysOff(@TempDir Path dir) throws Exception {
    var config = Files.createDirectories(dir.resolve("config"));
    var out = dir.resolve("out");
    var restarted = restartedWhileRegenerating(config, out, new IOException("disk full"));
    var app = restarted.app();
    var s = app.state();
    assertFalse(s.agents.running(), "no start takes the retired token back into use");
    assertFalse(s.agents.busy());
    assertTrue(s.agents.error().contains("disk full"), s.agents.error());

    // Try again with the server off writes a token, and the server stays off.
    s.choose(s.settings.withMcpServer(false));
    s.agents.retry(s);
    Script.run("await\nframe\nawait\nframe\n", app, out);
    assertEquals(2, restarted.writes().get());
    assertNull(s.agents.error());
    assertFalse(s.agents.running());
    assertNotEquals(restarted.retired(), new TokenStore(config).loadExisting());
    exit(app, out);
  }

  private record Restarted(App<State> app, String retired, AtomicInteger writes) {}

  // Starts the server, holds Regenerate's write at a gate, restarts the server on all interfaces
  // meanwhile, checks that no start reads the token file and no second Regenerate writes before
  // the write ends, then lets it end with a new token, or with the failure given, once.
  private static Restarted restartedWhileRegenerating(Path config, Path out, IOException failure)
      throws Exception {
    new SettingsStore(config).save(Settings.DEFAULT.withMcpServer(true));
    var starts = new AtomicInteger();
    McpServer.Starter starter = (port, allInterfaces, token, protocol) -> {
      starts.incrementAndGet();
      return McpServer.start(0, false, token, protocol);
    };
    var app = appWithStarter(config, starter);
    Script.run("size 800 600\nframe\nawait\nframe\nawait\nframe\n", app, out);
    var s = app.state();
    assertTrue(s.agents.running());
    var retired = new TokenStore(config).loadExisting();
    var entered = new CountDownLatch(1);
    var gate = new CountDownLatch(1);
    var write = s.agents.rotate;
    var writes = new AtomicInteger();
    s.agents.rotate = () -> {
      boolean first = writes.incrementAndGet() == 1;
      entered.countDown();
      if (!gate.await(10, TimeUnit.SECONDS)) {
        throw new IllegalStateException("the gate was not opened");
      }
      if (first && failure != null) {
        throw failure;
      }
      return write.call();
    };
    try {
      s.agents.regenerateToken(s);
      assertTrue(entered.await(10, TimeUnit.SECONDS));
      s.choose(s.settings.withMcpAllInterfaces(true));
      app.frame();
      // A start asked for now would be under way: it is not, and none has read the token file.
      app.await("start MCP server", Duration.ofSeconds(10));
      assertEquals(1, starts.get(), "a start while the token is rewritten reads the retired one");
      assertTrue(s.agents.busy(), "Regenerate is not offered again while it writes");
      s.agents.regenerateToken(s);
      app.frame();
      assertEquals(1, writes.get(), "one write at a time");
    } finally {
      gate.countDown();
    }
    Script.run("await\nframe\nawait\nframe\nawait\nframe\n", app, out);
    assertEquals(failure == null ? 2 : 1, starts.get());
    assertEquals(1, writes.get());
    return new Restarted(app, retired, writes);
  }

  private static int statusOfGet(HttpClient http, int port, String token) throws Exception {
    var uri = URI.create("http://127.0.0.1:" + port + McpServer.PATH);
    return http.send(
            HttpRequest.newBuilder(uri)
                .header("Authorization", "Bearer " + token)
                .GET()
                .build(),
            HttpResponse.BodyHandlers.discarding())
        .statusCode();
  }

  @Test
  void aCallLetInByAStoppedServerDoesNothingOnTheRestartedOne(@TempDir Path dir) throws Exception {
    // Each server stays up when the app closes it, as a call that outlives its server's stop.
    var listeners = new CopyOnWriteArrayList<McpServer.Handle>();
    McpServer.Starter starter = (port, allInterfaces, token, protocol) -> {
      var started = McpServer.start(0, false, token, protocol);
      listeners.add(started);
      return new McpServer.Handle() {
        @Override
        public int port() {
          return started.port();
        }

        @Override
        public void close() {
          // the test closes it once it has called through it
        }
      };
    };
    try (var rig = new AgentRig(dir, starter)) {
      var s = rig.app.state();
      var token = new TokenStore(rig.config).loadExisting();
      var stopped = URI.create("http://127.0.0.1:" + listeners.getFirst().port() + McpServer.PATH);
      s.choose(s.settings.withMcpServer(false));
      Script.run("frame\nawait\nframe\n", rig.app, rig.out);
      s.choose(s.settings.withMcpServer(true));
      Script.run("frame\nawait\nframe\nawait\nframe\n", rig.app, rig.out);
      assertTrue(s.agents.running(), "the server runs again");
      assertEquals(2, listeners.size());
      var running = URI.create("http://127.0.0.1:" + listeners.get(1).port() + McpServer.PATH);
      var http = HttpClient.newHttpClient();

      var call = CompletableFuture.supplyAsync(
          () -> sendSocketTool(http, stopped, token, McpProtocol.TOOL_OPEN_SESSION, "{}"));
      pumpUntil(rig.app, call::isDone);
      assertEquals(List.of(), s.agents.sessions(), "the stopped server's call opened nothing");
      var failure = assertThrows(ExecutionException.class, call::get);
      // Let in by its token, it fails on the app's thread with no answer, where a 401 has one.
      assertInstanceOf(IOException.class, failure.getCause().getCause(), failure.toString());

      postSocket(http, running, token, rig.app, McpProtocol.TOOL_OPEN_SESSION, "{}");
      assertEquals(1, s.agents.sessions().size(), "the same call opens one on the running server");
    } finally {
      listeners.forEach(McpServer.Handle::close);
    }
  }

  @Test
  void portTakenAtStartKeepsPortUnchangedAndReportsError(@TempDir Path dir) throws IOException {
    var config = Files.createDirectories(dir.resolve("config"));
    var out = dir.resolve("out");
    new SettingsStore(config).save(Settings.DEFAULT.withMcpServer(true).withMcpPort(45678));

    var attempted = new AtomicInteger();
    McpServer.Starter failingStarter = (port, allInterfaces, token, protocol) -> {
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
    assertTrue(app.state().agents.hasToken(), "the token read is shown while the port is taken");
    assertEquals(45678, app.state().settings.mcpPort(), "port must never change unasked");
    assertTrue(app.state().agents.error().contains("45678"), app.state().agents.error());

    var panelTree = Files.readString(out.resolve("panel-error.tree.txt"));
    assertTrue(panelTree.contains("45678"), panelTree);
    assertTrue(panelTree.contains("Agents: off"), panelTree);

    var settingsTree = Files.readString(out.resolve("settings-settings-error.tree.txt"));
    assertTrue(settingsTree.contains("45678"), settingsTree);
    assertTrue(settingsTree.contains("MCP server could not start"), settingsTree);
    exit(app, out);
  }

  @Test
  void anEmptyWorkspaceListsNothingAndAnUnreadOneFails(@TempDir Path dir) throws IOException {
    var empty = Files.createDirectories(dir.resolve("empty"));
    new SettingsStore(empty).save(Settings.DEFAULT.withMcpServer(true));
    var broken = Files.createDirectories(dir.resolve("broken"));
    new SettingsStore(broken).save(Settings.DEFAULT.withMcpServer(true));
    Files.writeString(broken.resolve("workspace.json"), "{");

    var listed = started(empty, dir);
    var result = call(listed.state(), "list_connections", "{}").at("/result");
    assertFalse(result.at("/isError").asBoolean(), result.toString());
    assertTrue(result.at("/structuredContent/connections").isEmpty(), result.toString());

    var unread = started(broken, dir);
    assertTrue(unread.state().loadError != null);
    result = call(unread.state(), "list_connections", "{}").at("/result");
    assertTrue(result.at("/isError").asBoolean(), result.toString());
    exit(listed, dir.resolve("out"));
    exit(unread, dir.resolve("out"));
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
    exit(app, dir.resolve("out"));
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
        press role=tab label="Security & access"
        """ + OPENED + """
        press role=radio label="Read and write"
        frame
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
    exit(app, out);
  }

  @Test
  void connectionDialogTurnsYoloOnInRedAndKeepsIt(@TempDir Path dir) throws IOException {
    var config = Files.createDirectories(dir.resolve("config"));
    var out = dir.resolve("out");
    var app = app(config);

    Script.run("""
        size 1200 900
        frame
        await
        """ + OPENED + """
        press role=button label="New connection"
        """ + OPENED + """
        press #host
        type "localhost"
        frame
        press role=tab label="Security & access"
        """ + OPENED + """
        """, app, out);
    assertFalse(
        app.tree().dump().contains("YOLO"), "no YOLO while agents may not use the connection");
    Script.run("press role=radio label=\"Read only\"\n" + OPENED, app, out);
    var off = app.tree().dump();
    assertTrue(off.contains("YOLO: approve agents' SELECTs"), off);
    assertFalse(off.contains("runs unasked"), off);
    Script.run("press #agents-auto-approve\nframe\n", app, out);
    var on = app.tree().dump();
    assertTrue(on.contains("An agent's plain SELECT runs unasked"), on);
    Script.run("""
        frame
        advance 1
        frame
        press role=button label="Save"
        frame
        await
        frame
        """, app, dir.resolve("out"));

    var saved = new WorkspaceStore(config).load().connections().getFirst();
    assertEquals(AgentAccess.READ_ONLY, saved.agentAccess());
    assertTrue(saved.agentAutoApprove(), "YOLO is kept in the workspace");
    assertFalse(
        saved.withAgentAccess(AgentAccess.OFF).agentAutoApprove(),
        "turning agents off turns YOLO off with them");
    exit(app, dir.resolve("out"));
  }

  @Test
  void liveMcpServerSocketPostedPathAndWaitBound(@TempDir Path dir) throws Exception {
    var pg = ConnectionProfile.of(Provider.POSTGRESQL)
        .withName(SHOP_PG)
        .withHost(PG_HOST)
        .withDatabase("shop")
        .withUser("u")
        .withAgentAccess(AgentAccess.READ_ONLY);
    try (var rig = new AgentRig(dir, McpServer::start, pg)) {
      var s = rig.app.state();
      rig.secrets.store(pg.id(), "pw".toCharArray());
      int port = s.agents.activePort(s);
      var token = new TokenStore(rig.config).loadExisting();
      var uri = URI.create("http://127.0.0.1:" + port + McpServer.PATH);
      var http = HttpClient.newHttpClient();

      // 1. open_session and list_connections over real loopback HTTP + postedTools + credential().
      var openJson =
          postSocket(http, uri, token, rig.app, "open_session", "{\"client\":\"SocketAgent\"}");
      var session = openJson.at(POINTER_STRUCTURED + "/session").stringValue();
      var connsJson = postSocket(http, uri, token, rig.app, "list_connections", "{}");
      assertEquals(
          SHOP_PG, connsJson.at(POINTER_STRUCTURED + "/connections/0/name").stringValue());

      // 2. Blocking list_objects over real HTTP: waits off the app thread until user presses
      // Approve, then returns the databases directly in the same HTTP response!
      var listFuture = CompletableFuture.supplyAsync(() -> sendSocketTool(
          http, uri, token, McpProtocol.TOOL_LIST_OBJECTS, connArgs(session, pg.id())));
      pumpUntil(rig.app, () -> s.agents.waitingRequests().size() == 1);
      assertFalse(listFuture.isDone(), "HTTP call should wait for approval");

      Script.run("""
          press role=button label="Agents"
          """ + OPENED + """
          press #approve-request-1
          frame
          """ + SETTLE_CONNECT, rig.app, rig.out);
      pumpUntil(rig.app, listFuture::isDone);
      var directList = listFuture.get(5, TimeUnit.SECONDS);
      assertFalse(directList.at(POINTER_IS_ERROR).asBoolean(), directList.toString());
      assertEquals("databases", directList.at(POINTER_LEVEL).stringValue());
      assertEquals(
          "shop", directList.at(POINTER_STRUCTURED + "/databases/0/name").stringValue());

      // 3. Short waitBound times out cleanly to 'pending (request n)', then await_approval gets
      // the outcome once approved.
      s.agents.waitBound = Duration.ofMillis(80);
      var open2 =
          postSocket(http, uri, token, rig.app, "open_session", "{\"client\":\"SlowUser\"}");
      var session2 = open2.at(POINTER_STRUCTURED + "/session").stringValue();
      var timedOut = postSocket(
          http, uri, token, rig.app, McpProtocol.TOOL_LIST_OBJECTS, connArgs(session2, pg.id()));
      assertEquals("pending", timedOut.at(POINTER_STATUS).stringValue());
      int reqNum = timedOut.at(POINTER_REQUEST).intValue();

      s.agents.waitBound = Agents.DEFAULT_WAIT_BOUND;
      var awaitFuture = CompletableFuture.supplyAsync(() -> sendSocketTool(
          http, uri, token, McpProtocol.TOOL_AWAIT_APPROVAL, awaitArgs(session2, reqNum)));
      pumpUntil(rig.app, () -> true);
      Script.run(OPENED + """
          press #approve-request-%d
          frame
          await
          frame
          """.formatted(reqNum), rig.app, rig.out);
      pumpUntil(rig.app, awaitFuture::isDone);
      var awaited = awaitFuture.get(5, TimeUnit.SECONDS);
      assertFalse(awaited.at(POINTER_IS_ERROR).asBoolean(), awaited.toString());
      assertEquals("databases", awaited.at(POINTER_LEVEL).stringValue());
    }
  }

  private static JsonNode postSocket(
      HttpClient http, URI uri, String token, App<State> app, String tool, String argsJson)
      throws Exception {
    var future =
        CompletableFuture.supplyAsync(() -> sendSocketTool(http, uri, token, tool, argsJson));
    pumpUntil(app, future::isDone);
    return future.get(5, TimeUnit.SECONDS);
  }

  private static JsonNode sendSocketTool(
      HttpClient http, URI uri, String token, String tool, String argsJson) {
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
    try {
      var res = http.send(
          HttpRequest.newBuilder(uri)
              .header("Authorization", "Bearer " + token)
              .header("Content-Type", "application/json")
              .header(McpProtocol.HEADER_PROTOCOL_VERSION, McpProtocol.VERSION_2026_07_28)
              .header(McpProtocol.HEADER_METHOD, "tools/call")
              .header(McpProtocol.HEADER_NAME, tool)
              .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
              .build(),
          HttpResponse.BodyHandlers.ofByteArray());
      assertEquals(200, res.statusCode());
      return McpProtocol.readTree(res.body());
    } catch (Exception e) {
      throw new IllegalStateException("HTTP call failed for " + tool, e);
    }
  }
}
