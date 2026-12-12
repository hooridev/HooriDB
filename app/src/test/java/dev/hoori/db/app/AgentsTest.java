package dev.hoori.db.app;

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
import dev.hoori.db.core.connection.Color;
import dev.hoori.db.core.connection.ConnectionProfile;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.connection.Settings;
import dev.hoori.db.core.connection.SettingsStore;
import dev.hoori.db.core.connection.Workspace;
import dev.hoori.db.core.connection.WorkspaceStore;
import dev.hoori.db.core.data.Field;
import dev.hoori.db.core.data.Kind;
import dev.hoori.db.core.document.Bson;
import dev.hoori.db.core.document.Document;
import dev.hoori.db.core.document.Values;
import dev.hoori.db.core.driver.Driver;
import dev.hoori.db.core.driver.DriverStore;
import dev.hoori.db.core.execution.Failure;
import dev.hoori.db.core.execution.Message;
import dev.hoori.db.core.execution.Result;
import dev.hoori.db.core.log.Purpose;
import dev.hoori.db.core.mcp.AgentExecute;
import dev.hoori.db.core.mcp.AgentQuery;
import dev.hoori.db.core.mcp.McpProtocol;
import dev.hoori.db.core.mcp.McpResponse;
import dev.hoori.db.core.mcp.McpServer;
import dev.hoori.db.core.mcp.TokenStore;
import dev.hoori.db.core.query.QueryException;
import dev.hoori.db.core.secret.Keyring;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.BindException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;

/**
 * App-level tests of MCP agents without opening any socket: session lifecycle, connection exposure,
 * credential hiding in element trees, Settings → Agents, Agents tab, port-taken handling, and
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
        """ + OPENED + """
        snap agents-tab
        """, app, out);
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

    var tabTree = Files.readString(out.resolve("agents-tab.tree.txt"));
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
    Script.run(OPENED + "press #agents\n" + OPENED + "snap local\n", app, dir.resolve("out"));
    var local = Files.readString(dir.resolve("out/local.tree.txt"));
    assertTrue(local.contains("127.0.0.1:" + app.state().agents.activePort(app.state())), local);
    app.state().choose(app.state().settings.withMcpAllInterfaces(true));
    Script.run("frame\nawait\nframe\nawait\nframe\nsnap network\n", app, dir.resolve("out"));
    assertEquals(List.of(false, true), binds);
    var network = Files.readString(dir.resolve("out/network.tree.txt"));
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
    Rig rig = null;
    try {
      rig = rig(dir, starter, Settings.DEFAULT.withMcpServer(true));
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
      if (rig != null) {
        closeRig(rig);
      }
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
    var result = json(call2026(listed.state(), "list_connections", "{}")).at("/result");
    assertFalse(result.at("/isError").asBoolean(), result.toString());
    assertTrue(result.at("/structuredContent/connections").isEmpty(), result.toString());

    var unread = started(broken, dir);
    assertTrue(unread.state().loadError != null);
    result = json(call2026(unread.state(), "list_connections", "{}")).at("/result");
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
    var review = Files.createDirectories(dir.resolve("agents-review"));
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
        snap yolo-agents-off
        press role=radio label="Read only"
        frame
        advance 1
        frame
        snap yolo-off
        press #agents-auto-approve
        frame
        snap yolo-on-dark
        """, app, review);
    var off = Files.readString(review.resolve("yolo-off.tree.txt"));
    assertFalse(
        Files.readString(review.resolve("yolo-agents-off.tree.txt")).contains("YOLO"),
        "no YOLO while agents may not use the connection");
    assertTrue(off.contains("YOLO: approve agents' SELECTs"), off);
    assertFalse(off.contains("runs unasked"), off);
    var on = Files.readString(review.resolve("yolo-on-dark.tree.txt"));
    assertTrue(on.contains("An agent's plain SELECT runs unasked"), on);

    app.state().choose(app.state().settings.withLook(Settings.Look.LIGHT));
    app.invalidate();
    Script.run(OPENED + "snap yolo-on-light\n", app, review);
    app.state().choose(app.state().settings.withLook(Settings.Look.DARK));
    app.invalidate();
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
  void yoloApprovesPlainSelectsUnaskedWhileAllElseStillAsks(@TempDir Path dir) throws Exception {
    var pg = ConnectionProfile.of(Provider.POSTGRESQL)
        .withName(SHOP_PG)
        .withHost(PG_HOST)
        .withDatabase("shop")
        .withUser("secret_pg_user")
        .withAgentAccess(AgentAccess.READ_WRITE)
        .withAgentAutoApprove(true);
    var maria = ConnectionProfile.of(Provider.MARIADB)
        .withName("inv-maria")
        .withHost(MARIA_HOST)
        .withUser("secret_maria_user")
        .withAgentAccess(AgentAccess.READ_ONLY);

    var rig = rig(dir, null, Settings.DEFAULT.withMcpServer(true).withMcpPort(41262), pg, maria);
    try {
      var s = rig.app.state();
      rig.secrets.store(pg.id(), "pg-secret".toCharArray());
      rig.secrets.store(maria.id(), "maria-secret".toCharArray());
      String sql = "SELECT o.id FROM orders o JOIN customers c ON c.id = o.customer_id";
      var rows = List.<Result>of(new Result.Rows(
          List.of(new Field("id", "int4", Kind.INTEGER)), 0, List.<List<Object>>of(List.of(1L))));
      rig.servers.statement(sql, rows);
      String locking = "SELECT id FROM orders FOR UPDATE";
      String update = "UPDATE orders SET total = 0 WHERE id = 1";
      rig.servers.statement(update, List.of(new Result.Count(1)));
      var session = openSession2026(s, "Claude Code");

      // A plain SELECT with its joins runs without a card, connecting the connection first.
      var queried =
          json(call2026(s, McpProtocol.TOOL_QUERY, queryArgs(session, pg.id(), sql, null)));
      assertTrue(s.agents.waitingRequests().isEmpty(), "YOLO asks nothing for a plain SELECT");
      Script.run(SETTLE_CONNECT, rig.app, rig.out);
      var queriedRes = awaitCompleted(s, session, queried);
      assertFalse(queriedRes.at(POINTER_IS_ERROR).asBoolean(), queriedRes.toString());
      assertEquals(1, queriedRes.at(POINTER_STRUCTURED + "/rowCount").intValue());
      assertTrue(rig.servers.readOnly(linkOfRun(rig.servers, sql)), "still on a read-only link");

      // YOLO's query is no consent to the catalog: the first list_objects still asks.
      var listed = json(call2026(s, TOOL_LIST_OBJECTS, connArgs(session, pg.id())));
      assertEquals("pending", listed.at(POINTER_STATUS).stringValue(), listed.toString());
      assertEquals(1, s.agents.waitingRequests().size(), "the catalog still asks");
      s.agents.reject(s, s.agents.waitingRequests().getFirst());

      // SELECT … INTO is refused unsent, as without YOLO.
      var into = json(call2026(
          s, McpProtocol.TOOL_QUERY, queryArgs(session, pg.id(), "SELECT * INTO c2 FROM c", null)));
      assertTrue(into.at(POINTER_IS_ERROR).asBoolean(), into.toString());
      assertTrue(s.agents.waitingRequests().isEmpty());

      // A locking read and a WITH still ask.
      for (var asked : List.of(locking, "WITH x AS (SELECT 1) SELECT * FROM x")) {
        var pending =
            json(call2026(s, McpProtocol.TOOL_QUERY, queryArgs(session, pg.id(), asked, null)));
        assertEquals("pending", pending.at(POINTER_STATUS).stringValue(), asked);
        assertEquals(1, s.agents.waitingRequests().size(), asked);
        s.agents.reject(s, s.agents.waitingRequests().getFirst());
      }

      // A write still asks.
      var executed =
          json(call2026(s, McpProtocol.TOOL_EXECUTE, executeArgs(session, pg.id(), null, update)));
      assertEquals("pending", executed.at(POINTER_STATUS).stringValue());
      assertEquals(1, s.agents.waitingRequests().size(), "YOLO never approves a write");
      int write = executed.at(POINTER_REQUEST).intValue();
      var review = Files.createDirectories(dir.resolve("agents-review"));
      Script.run("""
          press role=button label="Agents"
          """ + OPENED + """
          press #reject-request-%d
          frame
          advance 1
          frame
          snap yolo-session
          """.formatted(write), rig.app, review);
      var tree = Files.readString(review.resolve("yolo-session.tree.txt"));
      assertTrue(tree.contains("YOLO"), "the session and its action say YOLO approved them");

      // A query waiting on a connection without YOLO runs once YOLO is turned on.
      var waitingQuery =
          json(call2026(s, McpProtocol.TOOL_QUERY, queryArgs(session, maria.id(), sql, null)));
      assertEquals("pending", waitingQuery.at(POINTER_STATUS).stringValue());
      assertEquals(1, s.agents.waitingRequests().size());
      s.put(maria.withAgentAutoApprove(true));
      assertTrue(s.agents.waitingRequests().isEmpty(), "turning YOLO on approves what waits");
      Script.run(SETTLE_CONNECT, rig.app, rig.out);
      var waitedRes = awaitCompleted(s, session, waitingQuery);
      assertFalse(waitedRes.at(POINTER_IS_ERROR).asBoolean(), waitedRes.toString());
    } finally {
      closeRig(rig);
    }
  }

  private static final String PG_HOST = "pg.agents.internal";
  private static final String MARIA_HOST = "maria.agents.internal";
  private static final String MONGO_HOST = "mongo.agents.internal";
  private static final String PG_CATALOG = """
      shop
        public
          customers
            *id: integer
            name: text
            #customers_pkey (id) primary
          orders
            *id: bigint
            customer_id: integer > public.customers.id on delete cascade
            total: numeric(12,2)
            #orders_pkey (id) primary
            #orders_customer_idx (customer_id)
          @order_totals
            customer_id: integer
            total: numeric
        sales
          invoices
            *id: integer
        ~pg_catalog
          pg_class
            oid: oid
      analytics
        tracking
          events
            *id: bigint
      ~template0
      """;
  private static final String MARIA_CATALOG = """
      inventory
        items
          *id: int(11)
          sku: varchar(32)
          #PRIMARY (id) primary
          #items_sku_uniq (sku) unique
        @low_stock
          id: int(11)
      ~mysql
      """;
  private static final String TOOL_LIST_OBJECTS = "list_objects";
  private static final String TOOL_DESCRIBE = "describe";
  private static final String TOOL_AWAIT_APPROVAL = "await_approval";
  private static final String POINTER_IS_ERROR = "/result/isError";
  private static final String POINTER_TEXT = "/result/content/0/text";
  private static final String POINTER_STRUCTURED = "/result/structuredContent";
  private static final String POINTER_LEVEL = POINTER_STRUCTURED + "/level";
  private static final String POINTER_REQUEST = POINTER_STRUCTURED + "/request";
  private static final String POINTER_STATUS = POINTER_STRUCTURED + "/status";
  private static final String SHOP_PG = "shop-pg";
  private static final String AWAIT_FRAME = "await\nframe\n";

  private static String connArgs(String session, java.util.UUID id) {
    return "{\"session\":\"%s\",\"connection\":\"%s\"}".formatted(session, id);
  }

  private static String awaitArgs(String session, int request) {
    return "{\"session\":\"%s\",\"request\":%d}".formatted(session, request);
  }

  private record Rig(
      App<State> app,
      FakeServers servers,
      ConnectionsTest.Secrets secrets,
      MutableClock clock,
      Path config,
      Path out) {}

  private static Rig rig(
      Path dir, McpServer.Starter starter, Settings settings, ConnectionProfile... profiles)
      throws Exception {
    var config = Files.createDirectories(dir.resolve("config"));
    var out = dir.resolve("out");
    var repo = new FakeDrivers(Files.createDirectories(dir.resolve("repository"))).publishAll();
    var driverDir = dir.resolve("drivers");
    var store = new DriverStore(driverDir, repo);
    for (var provider : Provider.values()) {
      store.download(Driver.of(provider), FakeDrivers.VERSION, DriverStore.Progress.NONE);
    }
    var secrets = new ConnectionsTest.Secrets();
    var servers = new FakeServers()
        .serve(PG_HOST, Provider.POSTGRESQL, "16.4", PG_CATALOG)
        .serve(MARIA_HOST, Provider.MARIADB, "11.4.2-MariaDB", MARIA_CATALOG)
        .serve("mysql.internal", Provider.MYSQL, "8.4.0", MARIA_CATALOG)
        .serve(MONGO_HOST, Provider.MONGODB, "8.0.0", "shop\n  users\n    _id: ObjectId\n");
    new WorkspaceStore(config).save(new Workspace(List.of(profiles)));
    new SettingsStore(config).save(settings);
    var app = HooriDb.create(
        config,
        new Services(
            () -> new Keyring.Available(secrets),
            repo.drivers(driverDir),
            Tester.SERVER,
            servers,
            null,
            starter),
        HooriDb.version());
    var clock = new MutableClock(Instant.parse("2026-06-01T12:00:00Z"));
    app.state().agents.clock = clock;
    app.state().start();
    Script.run("size 1200 760\nframe\nawait\nframe\nawait\nframe\n", app, out);
    assertTrue(app.state().agents.running(), "MCP server should be running");
    return new Rig(app, servers, secrets, clock, config, out);
  }

  private static void closeRig(Rig rig) throws Exception {
    rig.servers.openAll();
    rig.secrets.release();
    rig.app.state().agents.stop(rig.app.state());
    rig.app.await(Duration.ofSeconds(10));
    rig.app.state().catalog.closeAll(rig.app.state());
    if (rig.app.state().drivers != null) {
      rig.app.state().drivers.close();
    }
  }

  @Test
  void approvalsConnectCatalogDescribeAwaitIdempotencyAndReviewSnaps(@TempDir Path dir)
      throws Exception {
    var pg = ConnectionProfile.of(Provider.POSTGRESQL)
        .withName("shop-pg")
        .withHost(PG_HOST)
        .withDatabase("shop")
        .withUser("secret_pg_user")
        .withColor(Color.BLUE)
        .withAgentAccess(AgentAccess.READ_ONLY);
    var maria = ConnectionProfile.of(Provider.MARIADB)
        .withName("inv-maria")
        .withHost(MARIA_HOST)
        .withUser("secret_maria_user")
        .withColor(Color.GREEN)
        .withAgentAccess(AgentAccess.READ_WRITE);
    var mongo = ConnectionProfile.of(Provider.MONGODB)
        .withName("docs-mongo")
        .withHost(MONGO_HOST)
        .withUser("mongo_user")
        .withAgentAccess(AgentAccess.READ_ONLY);
    var hidden = ConnectionProfile.of(Provider.POSTGRESQL)
        .withName("hidden-pg")
        .withHost(PG_HOST)
        .withAgentAccess(AgentAccess.OFF);

    var rig = rig(
        dir,
        null,
        Settings.DEFAULT.withMcpServer(true).withMcpPort(41235),
        pg,
        maria,
        mongo,
        hidden);
    try {
      var s = rig.app.state();
      rig.secrets.store(pg.id(), "pg-secret".toCharArray());
      // Leave maria without a keyring password to exercise the password dialog path.
      rig.servers.serve(MARIA_HOST, Provider.MARIADB, "11.4.2-MariaDB", MARIA_CATALOG, "maria-pw");

      var session1 = openSession2026(s, "Claude Code");
      var session2 = openSession2026(s, "Codex");

      // Invalid args and hidden connection fail before any approval card is created.
      var mongoSchemaRes = json(call2026(
          s,
          TOOL_LIST_OBJECTS,
          "{\"session\":\"%s\",\"connection\":\"%s\",\"database\":\"shop\",\"schema\":\"public\"}"
              .formatted(session1, mongo.id())));
      assertTrue(mongoSchemaRes.at(POINTER_IS_ERROR).asBoolean());
      assertTrue(mongoSchemaRes.at(POINTER_TEXT).stringValue().contains("does not use schemas"));

      var hiddenRes = json(call2026(s, TOOL_LIST_OBJECTS, connArgs(session1, hidden.id())));
      assertTrue(hiddenRes.at(POINTER_IS_ERROR).asBoolean());

      var missingSchema = json(call2026(
          s,
          TOOL_DESCRIBE,
          "{\"session\":\"%s\",\"connection\":\"%s\",\"database\":\"shop\",\"table\":\"orders\"}"
              .formatted(session1, pg.id())));
      assertTrue(missingSchema.at(POINTER_IS_ERROR).asBoolean());

      var mariaWithSchema = json(call2026(
          s,
          TOOL_LIST_OBJECTS,
          "{\"session\":\"%s\",\"connection\":\"%s\",\"database\":\"inventory\",\"schema\":\"public\"}"
              .formatted(session1, maria.id())));
      assertTrue(mariaWithSchema.at(POINTER_IS_ERROR).asBoolean());
      assertTrue(
          s.agents.waitingRequests().isEmpty(), "invalid calls must not create approval cards");
      assertTrue(rig.servers.calls.isEmpty(), "nothing sent before approval");

      // First request for unconnected pg creates a waiting approval card and sends nothing.
      var pending = json(call2026(s, TOOL_LIST_OBJECTS, connArgs(session1, pg.id())));
      assertFalse(pending.at(POINTER_IS_ERROR).asBoolean());
      assertEquals("pending (request 1)", pending.at(POINTER_TEXT).stringValue());
      assertEquals("pending", pending.at(POINTER_STATUS).stringValue());
      assertEquals(1, pending.at(POINTER_REQUEST).intValue());
      assertTrue(rig.servers.calls.isEmpty(), "nothing read or connected before approval");

      // A waiting approval holds no App.background task: await settles immediately.
      Script.run(AWAIT_FRAME, rig.app, rig.out);
      assertEquals(1, s.agents.waitingRequests().size());

      // Second request in same session while #1 waits is refused with its request number.
      var refused = json(call2026(s, TOOL_LIST_OBJECTS, connArgs(session1, maria.id())));
      assertTrue(refused.at(POINTER_IS_ERROR).asBoolean());
      assertTrue(refused.at(POINTER_TEXT).stringValue().contains("1"), refused.toString());
      assertEquals(1, s.agents.waitingRequests().size());

      // await_approval from another session fails; from same session returns pending.
      var wrongSession = json(call2026(s, TOOL_AWAIT_APPROVAL, awaitArgs(session2, 1)));
      assertTrue(wrongSession.at(POINTER_IS_ERROR).asBoolean());
      var stillPending = json(call2026(s, TOOL_AWAIT_APPROVAL, awaitArgs(session1, 1)));
      assertEquals("pending (request 1)", stillPending.at(POINTER_TEXT).stringValue());

      // A new request must NOT open or bring forward the Agents tab by itself.
      var mainGroup = s.tabs.main().active();
      assertTrue(mainGroup.tabs().isEmpty(), "new request must not open the Agents tab");

      // Open Agents tab and snap light + dark for visual review; verify no secrets in tree.
      var reviewDir = Files.createDirectories(Path.of("target/agents-review"));
      Script.run("""
          press role=button label="Agents"
          """ + OPENED + """
          snap waiting-dark
          """, rig.app, reviewDir);
      assertTrue(mainGroup.activeTab() instanceof AgentsTab);
      var waitingTree = Files.readString(reviewDir.resolve("waiting-dark.tree.txt"));
      assertTrue(waitingTree.contains("Agents (1)"), waitingTree);
      assertTrue(waitingTree.contains("Use connection"), waitingTree);
      assertTrue(waitingTree.contains("Client unverified"), waitingTree);
      assertTrue(waitingTree.contains("Claude Code wants to use shop-pg"), waitingTree);
      assertTrue(waitingTree.contains("1 agent approval waiting"), waitingTree);
      assertFalse(waitingTree.contains(PG_HOST), "host must not appear in Agents tab");
      assertFalse(waitingTree.contains("secret_pg_user"), "user must not appear in Agents tab");
      assertFalse(waitingTree.contains(session1), "session handle must not appear");

      s.choose(s.settings.withLook(Settings.Look.LIGHT));
      rig.app.invalidate();
      Script.run("frame\nadvance 1\nframe\nsnap waiting-light\n", rig.app, reviewDir);
      s.choose(s.settings.withLook(Settings.Look.DARK));
      rig.app.invalidate();
      Script.run("frame\nadvance 1\nframe\n", rig.app, rig.out);

      // Closing the Agents tab keeps waiting requests and sessions; reopening shows them again.
      Script.run("key W control\n" + OPENED, rig.app, rig.out);
      assertTrue(mainGroup.tabs().isEmpty());
      assertEquals(1, s.agents.waitingRequests().size());
      assertEquals(2, s.agents.sessions().size());
      Script.run("press #agents\n" + OPENED, rig.app, rig.out);
      assertTrue(mainGroup.activeTab() instanceof AgentsTab);

      // Approve connects shop-pg and runs list_objects (databases).
      Script.run("""
          press #approve-request-1
          frame
          """ + SETTLE_CONNECT, rig.app, rig.out);
      assertTrue(s.catalog.connected(pg.id()), "approved connection should be connected");
      assertTrue(s.agents.waitingRequests().isEmpty());
      assertEquals("Agents", ((AgentsTab) mainGroup.activeTab()).tabTitle(s));

      var dbsRes = json(call2026(
          s, TOOL_AWAIT_APPROVAL, "{\"session\":\"%s\",\"request\":1}".formatted(session1)));
      assertFalse(dbsRes.at(POINTER_IS_ERROR).asBoolean(), dbsRes.toString());
      var dbsText = dbsRes.toString();
      assertFalse(dbsText.contains(PG_HOST), dbsText);
      assertFalse(dbsText.contains("secret_pg_user"), dbsText);
      assertFalse(dbsText.contains("pg-secret"), dbsText);
      assertEquals("databases", dbsRes.at(POINTER_LEVEL).stringValue());
      assertEquals("shop", dbsRes.at(POINTER_STRUCTURED + "/databases/0/name").stringValue());

      // Retrying await_approval returns the exact same outcome and never runs a second time.
      int callsAfterFirst = rig.servers.calls.size();
      var dbsRetry = json(call2026(
          s, TOOL_AWAIT_APPROVAL, "{\"session\":\"%s\",\"request\":1}".formatted(session1)));
      assertEquals(dbsRes, dbsRetry);
      assertEquals(callsAfterFirst, rig.servers.calls.size());

      // Subsequent catalog calls on approved connection need no second approval.
      var schemasPending = json(call2026(
          s,
          TOOL_LIST_OBJECTS,
          "{\"session\":\"%s\",\"connection\":\"%s\",\"database\":\"shop\"}"
              .formatted(session1, pg.id())));
      assertTrue(s.agents.waitingRequests().isEmpty());
      Script.run("await\nframe\n", rig.app, rig.out);
      var schemasRes = awaitCompleted(s, session1, schemasPending);
      assertEquals("schemas", schemasRes.at(POINTER_STRUCTURED + "/level").stringValue());
      assertEquals(
          "public", schemasRes.at(POINTER_STRUCTURED + "/schemas/0/name").stringValue());

      var tablesPending = json(call2026(
          s,
          TOOL_LIST_OBJECTS,
          "{\"session\":\"%s\",\"connection\":\"%s\",\"database\":\"shop\",\"schema\":\"public\"}"
              .formatted(session1, pg.id())));
      Script.run("await\nframe\n", rig.app, rig.out);
      var tablesRes = awaitCompleted(s, session1, tablesPending);
      assertEquals("objects", tablesRes.at(POINTER_STRUCTURED + "/level").stringValue());
      var objs = tablesRes.at(POINTER_STRUCTURED + "/objects");
      assertEquals(3, objs.size());
      assertEquals("customers", objs.get(0).get("name").stringValue());
      assertEquals("table", objs.get(0).get("kind").stringValue());
      assertEquals("order_totals", objs.get(2).get("name").stringValue());
      assertEquals("view", objs.get(2).get("kind").stringValue());

      // describe returns columns, foreign keys, and indexes.
      var descPending = json(call2026(
          s,
          TOOL_DESCRIBE,
          "{\"session\":\"%s\",\"connection\":\"%s\",\"database\":\"shop\",\"schema\":\"public\",\"table\":\"orders\"}"
              .formatted(session1, pg.id())));
      Script.run("await\nframe\n", rig.app, rig.out);
      var descRes = awaitCompleted(s, session1, descPending);
      assertFalse(descRes.at(POINTER_IS_ERROR).asBoolean(), descRes.toString());
      var desc = descRes.at(POINTER_STRUCTURED);
      assertEquals("orders", desc.get("table").stringValue());
      assertEquals("table", desc.get("kind").stringValue());
      assertEquals("id", desc.at("/columns/0/name").stringValue());
      assertEquals("bigint", desc.at("/columns/0/type").stringValue());
      assertTrue(desc.at("/columns/0/primaryKey").asBoolean());
      assertEquals(1, desc.at("/columns/0/keyPosition").intValue());
      assertEquals(1, desc.at("/foreignKeys").size());
      assertEquals("outgoing", desc.at("/foreignKeys/0/direction").stringValue());
      assertEquals("public.customers", desc.at("/foreignKeys/0/referencedTable").stringValue());
      assertEquals("cascade", desc.at("/foreignKeys/0/onDelete").stringValue());
      assertEquals(2, desc.at("/indexes").size());
      assertTrue(desc.at("/indexes/0/primary").asBoolean());

      // Unconnected MariaDB without keyring password opens password dialog after Approve.
      // Open a console tab first to verify a new request does NOT bring the Agents tab forward.
      s.openConsole(pg.id(), mainGroup);
      Script.run(OPENED, rig.app, rig.out);
      assertTrue(mainGroup.activeTab() instanceof ConsoleTab);

      var mariaPending = json(call2026(
          s,
          TOOL_LIST_OBJECTS,
          "{\"session\":\"%s\",\"connection\":\"%s\",\"database\":\"inventory\"}"
              .formatted(session1, maria.id())));
      int mariaReq = mariaPending.at(POINTER_STRUCTURED + "/request").intValue();
      Script.run("frame\n", rig.app, rig.out);
      assertTrue(
          mainGroup.activeTab() instanceof ConsoleTab,
          "new waiting request must not bring the Agents tab forward");

      Script.run(
          """
          press role=button label="Agents"
          """ + OPENED + """
          press #approve-request-%d
          frame
          """.formatted(mariaReq) + SETTLE_CONNECT + OPENED, rig.app, rig.out);
      assertTrue(mainGroup.activeTab() instanceof AgentsTab);
      // Password dialog is now open; type password and press Connect.
      Script.run("""
          press #password
          type "maria-pw"
          frame
          press role=button label="Connect"
          frame
          """ + SETTLE_CONNECT, rig.app, rig.out);
      assertTrue(s.catalog.connected(maria.id()));
      var mariaRes = awaitCompleted(s, session1, mariaPending);
      assertFalse(mariaRes.at(POINTER_IS_ERROR).asBoolean(), mariaRes.toString());
      assertEquals("objects", mariaRes.at(POINTER_STRUCTURED + "/level").stringValue());
      assertEquals("items", mariaRes.at(POINTER_STRUCTURED + "/objects/0/name").stringValue());
      assertEquals(
          "low_stock", mariaRes.at(POINTER_STRUCTURED + "/objects/1/name").stringValue());

      // End both sessions and snap the empty panel in dark + light for visual review.
      call2026(s, "end_session", "{\"session\":\"%s\"}".formatted(session1));
      call2026(s, "end_session", "{\"session\":\"%s\"}".formatted(session2));
      Script.run(OPENED + "snap empty-dark\n", rig.app, reviewDir);
      s.choose(s.settings.withLook(Settings.Look.LIGHT));
      rig.app.invalidate();
      Script.run(OPENED + "snap empty-light\n", rig.app, reviewDir);
    } finally {
      closeRig(rig);
    }
  }

  private static final String SETTLE_CONNECT =
      "await\nframe\nawait\nframe\nawait\nframe\nawait\nframe\nawait\nframe\n";

  @Test
  void rejectWithReasonAndExpirySendNothing(@TempDir Path dir) throws Exception {
    var pg = ConnectionProfile.of(Provider.POSTGRESQL)
        .withName(SHOP_PG)
        .withHost(PG_HOST)
        .withDatabase("shop")
        .withUser("u")
        .withAgentAccess(AgentAccess.READ_ONLY);
    var rig = rig(dir, null, Settings.DEFAULT.withMcpServer(true).withMcpPort(41236), pg);
    try {
      var s = rig.app.state();
      rig.secrets.store(pg.id(), "pw".toCharArray());
      // Connect in the tree first so we also prove nothing is read on an already-connected server.
      s.catalog.connect(s, pg.id());
      Script.run("frame\n" + SETTLE_CONNECT, rig.app, rig.out);
      assertTrue(s.catalog.connected(pg.id()));
      int callsBefore = rig.servers.calls.size();

      var session = openSession2026(s, "Claude Code");

      // 1. Reject with a custom reason.
      var req1 = json(call2026(s, TOOL_LIST_OBJECTS, connArgs(session, pg.id())));
      int id1 = req1.at(POINTER_REQUEST).intValue();
      Script.run("""
          press role=button label="Agents"
          """ + OPENED + """
          press #reject-reason-%d
          type "Maintenance window"
          frame
          press #reject-request-%d
          frame
          """.formatted(id1, id1), rig.app, rig.out);
      var out1 = json(call2026(s, TOOL_AWAIT_APPROVAL, awaitArgs(session, id1)));
      assertTrue(out1.at(POINTER_IS_ERROR).asBoolean());
      assertTrue(
          out1.at(POINTER_TEXT).stringValue().contains("Maintenance window"), out1.toString());
      assertEquals(callsBefore, rig.servers.calls.size(), "reject must send nothing");

      // 2. Enter on the focused Approve does not approve; then reject without a reason.
      var req2 = json(call2026(s, TOOL_LIST_OBJECTS, connArgs(session, pg.id())));
      int id2 = req2.at(POINTER_REQUEST).intValue();
      Script.run(OPENED + """
          press #reject-reason-%d
          key Tab
          key Tab
          frame
          snap approve-focused
          key Enter
          frame
          """.formatted(id2), rig.app, rig.out);
      assertTrue(
          Files.readString(rig.out.resolve("approve-focused.tree.txt"))
              .lines()
              .anyMatch(line -> line.contains("Approve") && line.contains("focused")),
          "Tab reaches Approve");
      assertEquals(1, s.agents.waitingRequests().size(), "Enter must not approve");
      assertEquals(callsBefore, rig.servers.calls.size(), "Enter must send nothing");
      Script.run(OPENED + "press #reject-request-" + id2 + "\nframe\n", rig.app, rig.out);
      var out2 = json(call2026(s, TOOL_AWAIT_APPROVAL, awaitArgs(session, id2)));
      assertTrue(out2.at(POINTER_IS_ERROR).asBoolean());
      assertEquals("Request rejected by user.", out2.at(POINTER_TEXT).stringValue());
      assertEquals(
          callsBefore, rig.servers.calls.size(), "reject without reason must send nothing");

      // 3. 10-minute expiry via injectable clock sends nothing; session remains alive to read
      // error.
      var req3 = json(call2026(s, TOOL_LIST_OBJECTS, connArgs(session, pg.id())));
      int id3 = req3.at(POINTER_REQUEST).intValue();
      rig.clock.advance(Duration.ofMinutes(9));
      s.agents.pruneIdle(s);
      assertEquals(1, s.agents.waitingRequests().size(), "still waiting at 9 minutes");
      rig.clock.advance(Duration.ofMinutes(1));
      var out3 = json(call2026(s, TOOL_AWAIT_APPROVAL, awaitArgs(session, id3)));
      assertTrue(out3.at(POINTER_IS_ERROR).asBoolean());
      assertTrue(out3.at(POINTER_TEXT).stringValue().contains("expired"), out3.toString());
      assertTrue(s.agents.waitingRequests().isEmpty());
      assertEquals(callsBefore, rig.servers.calls.size(), "expiry must send nothing");
    } finally {
      closeRig(rig);
    }
  }

  @Test
  void cancellationUnder20251125WithdrawsWaitingAndCancelsRunningRead(@TempDir Path dir)
      throws Exception {
    var pg = ConnectionProfile.of(Provider.POSTGRESQL)
        .withName(SHOP_PG)
        .withHost(PG_HOST)
        .withDatabase("shop")
        .withUser("u")
        .withAgentAccess(AgentAccess.READ_ONLY);
    var rig = rig(dir, null, Settings.DEFAULT.withMcpServer(true).withMcpPort(41237), pg);
    try {
      var s = rig.app.state();
      rig.secrets.store(pg.id(), "pw".toCharArray());
      s.catalog.connect(s, pg.id());
      Script.run("frame\n" + SETTLE_CONNECT, rig.app, rig.out);
      assertTrue(s.catalog.connected(pg.id()));
      int callsBefore = rig.servers.calls.size();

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
      var session = json(openRes).at(POINTER_STRUCTURED + "/session").stringValue();

      // Waiting request cancelled by notifications/cancelled is withdrawn unsent.
      var listRes = s.agents.dispatchPost(
          s, legacyHeaders, """
          {
            "jsonrpc": "2.0",
            "id": 42,
            "method": "tools/call",
            "params": {
              "name": "list_objects",
              "arguments": { "session": "%s", "connection": "%s" }
            }
          }""".formatted(session, pg.id()).getBytes(StandardCharsets.UTF_8));
      int req1 = json(listRes).at(POINTER_REQUEST).intValue();
      assertEquals(1, s.agents.waitingRequests().size());

      var cancelWaiting =
          s.agents.dispatchPost(s, legacyHeaders, """
          {
            "jsonrpc": "2.0",
            "method": "notifications/cancelled",
            "params": { "requestId": 42 }
          }""".getBytes(StandardCharsets.UTF_8));
      assertEquals(202, cancelWaiting.status());
      assertTrue(s.agents.waitingRequests().isEmpty());
      assertEquals(callsBefore, rig.servers.calls.size());
      var afterCancel = json(call2026(s, TOOL_AWAIT_APPROVAL, awaitArgs(session, req1)));
      assertTrue(afterCancel.at(POINTER_IS_ERROR).asBoolean());
      assertTrue(afterCancel.at(POINTER_TEXT).stringValue().contains("cancelled"));

      // Approve connection, hold schemas read on FakeServers, then cancel the running read.
      var approveFirst = s.agents.dispatchPost(
          s, legacyHeaders, """
          {
            "jsonrpc": "2.0",
            "id": 43,
            "method": "tools/call",
            "params": {
              "name": "list_objects",
              "arguments": { "session": "%s", "connection": "%s" }
            }
          }""".formatted(session, pg.id()).getBytes(StandardCharsets.UTF_8));
      int req2 = json(approveFirst).at(POINTER_REQUEST).intValue();
      Script.run("""
          press role=button label="Agents"
          """ + OPENED + """
          press #approve-request-%d
          frame
          await
          frame
          """.formatted(req2), rig.app, rig.out);

      rig.servers.hold("schemas " + PG_HOST + "/shop");
      var runningCall = s.agents.dispatchPost(
          s, legacyHeaders, """
          {
            "jsonrpc": "2.0",
            "id": 44,
            "method": "tools/call",
            "params": {
              "name": "list_objects",
              "arguments": { "session": "%s", "connection": "%s", "database": "shop" }
            }
          }""".formatted(session, pg.id()).getBytes(StandardCharsets.UTF_8));
      int req3 = json(runningCall).at(POINTER_REQUEST).intValue();
      var schemasKey = "schemas " + PG_HOST + "/shop";
      assertTrue(rig.servers.awaitCall(schemasKey, Duration.ofSeconds(5)), "the read started");
      var cancelRunning =
          s.agents.dispatchPost(s, legacyHeaders, """
          {
            "jsonrpc": "2.0",
            "method": "notifications/cancelled",
            "params": { "requestId": 44 }
          }""".getBytes(StandardCharsets.UTF_8));
      assertEquals(202, cancelRunning.status());
      // The read ends while its gate is still closed: cancelling stops it, not only its outcome.
      long until = System.nanoTime() + Duration.ofSeconds(5).toNanos();
      while (!rig.servers.interrupted.contains(schemasKey) && System.nanoTime() < until) {
        Thread.onSpinWait();
      }
      assertTrue(rig.servers.interrupted.contains(schemasKey), "cancel interrupts the read");
      rig.servers.openAll();
      Script.run(AWAIT_FRAME, rig.app, rig.out);
      var out3 = json(call2026(s, TOOL_AWAIT_APPROVAL, awaitArgs(session, req3)));
      assertTrue(out3.at(POINTER_IS_ERROR).asBoolean());
      assertTrue(out3.at(POINTER_TEXT).stringValue().contains("cancelled"));
    } finally {
      closeRig(rig);
    }
  }

  @Test
  void revocationOnLowerDisconnectChangeDeleteAndPause(@TempDir Path dir) throws Exception {
    var pg = ConnectionProfile.of(Provider.POSTGRESQL)
        .withName(SHOP_PG)
        .withHost(PG_HOST)
        .withDatabase("shop")
        .withUser("u")
        .withAgentAccess(AgentAccess.READ_WRITE);
    var rig = rig(dir, null, Settings.DEFAULT.withMcpServer(true).withMcpPort(41238), pg);
    try {
      var s = rig.app.state();
      rig.secrets.store(pg.id(), "pw".toCharArray());
      s.catalog.connect(s, pg.id());
      Script.run("frame\n" + SETTLE_CONNECT, rig.app, rig.out);
      assertTrue(s.catalog.connected(pg.id()));

      var s1 = openSession2026(s, "ClientA");
      var s2 = openSession2026(s, "ClientB");

      // Approve pg for s1.
      var initReq = json(call2026(s, TOOL_LIST_OBJECTS, connArgs(s1, pg.id())));
      int r1 = initReq.at(POINTER_REQUEST).intValue();
      Script.run("""
          press role=button label="Agents"
          """ + OPENED + """
          press #approve-request-%d
          frame
          await
          frame
          """.formatted(r1), rig.app, rig.out);

      // Pause blocks new requests and disables Approve; resume restores both.
      var waitS2 = json(call2026(s, TOOL_LIST_OBJECTS, connArgs(s2, pg.id())));
      int r2 = waitS2.at(POINTER_REQUEST).intValue();
      s.agents.pause(pg.id());
      var whilePaused = json(call2026(s, TOOL_LIST_OBJECTS, connArgs(s1, pg.id())));
      assertTrue(whilePaused.at(POINTER_IS_ERROR).asBoolean());
      assertTrue(whilePaused.at(POINTER_TEXT).stringValue().contains("temporarily unavailable"));
      s.agents.resume(pg.id());

      // 1. Lowering Agents (READ_WRITE -> READ_ONLY) rejects s2's waiting request unsent and
      // revokes s1's use.
      int callsBeforeLower = rig.servers.calls.size();
      var lowered = pg.withAgentAccess(AgentAccess.READ_ONLY);
      s.put(lowered);
      Script.run(AWAIT_FRAME, rig.app, rig.out);
      var r2Out = json(call2026(s, TOOL_AWAIT_APPROVAL, awaitArgs(s2, r2)));
      assertTrue(r2Out.at(POINTER_IS_ERROR).asBoolean());
      assertTrue(r2Out.at(POINTER_TEXT).stringValue().contains("lowered"));
      assertEquals(callsBeforeLower, rig.servers.calls.size());

      // Next call in s1 asks again!
      var askAgain1 = json(call2026(s, TOOL_LIST_OBJECTS, connArgs(s1, pg.id())));
      assertEquals(1, s.agents.waitingRequests().size());
      int r3 = askAgain1.at(POINTER_REQUEST).intValue();
      Script.run(
          OPENED + "press #approve-request-" + r3 + "\nframe\n" + AWAIT_FRAME, rig.app, rig.out);

      // Color-only change and raising Agents do NOT revoke s1.
      var raised = lowered.withColor(Color.RED).withAgentAccess(AgentAccess.READ_WRITE);
      s.put(raised);
      Script.run(AWAIT_FRAME, rig.app, rig.out);
      call2026(s, TOOL_LIST_OBJECTS, connArgs(s1, pg.id()));
      assertTrue(s.agents.waitingRequests().isEmpty(), "color/raising should not revoke");
      Script.run(AWAIT_FRAME, rig.app, rig.out);

      // 2. Disconnect rejects s2's waiting request unsent and revokes s1.
      var waitBeforeDisc = json(call2026(s, TOOL_LIST_OBJECTS, connArgs(s2, pg.id())));
      int rDisc = waitBeforeDisc.at(POINTER_REQUEST).intValue();
      int callsBeforeDisc = rig.servers.calls.size();
      s.catalog.disconnect(s, pg.id());
      Script.run("frame\n", rig.app, rig.out);
      var discOut = json(call2026(s, TOOL_AWAIT_APPROVAL, awaitArgs(s2, rDisc)));
      assertTrue(discOut.at(POINTER_IS_ERROR).asBoolean());
      assertTrue(discOut.at(POINTER_TEXT).stringValue().contains("disconnected"));
      assertEquals(callsBeforeDisc, rig.servers.calls.size());

      // Next call in s1 asks again after disconnect.
      var afterDisc = json(call2026(s, TOOL_LIST_OBJECTS, connArgs(s1, pg.id())));
      assertEquals(1, s.agents.waitingRequests().size());
      int rAfterDisc = afterDisc.at(POINTER_REQUEST).intValue();

      // 3. Profile change rejects waiting request unsent.
      s.put(raised.withName("shop-pg-renamed"));
      Script.run(AWAIT_FRAME, rig.app, rig.out);
      var changedOut = json(call2026(s, TOOL_AWAIT_APPROVAL, awaitArgs(s1, rAfterDisc)));
      assertTrue(changedOut.at(POINTER_IS_ERROR).asBoolean());
      assertTrue(changedOut.at(POINTER_TEXT).stringValue().contains("changed"));

      // 4. Deletion rejects waiting request unsent.
      var waitBeforeDel = json(call2026(s, TOOL_LIST_OBJECTS, connArgs(s1, pg.id())));
      int rDel = waitBeforeDel.at(POINTER_REQUEST).intValue();
      s.discard(s.profile(pg.id()));
      Script.run(AWAIT_FRAME, rig.app, rig.out);
      var delOut = json(call2026(s, TOOL_AWAIT_APPROVAL, awaitArgs(s1, rDel)));
      assertTrue(delOut.at(POINTER_IS_ERROR).asBoolean());
      assertTrue(delOut.at(POINTER_TEXT).stringValue().contains("deleted"));
    } finally {
      closeRig(rig);
    }
  }

  @Test
  void liveMcpServerSocketPostedPathAndWaitBound(@TempDir Path dir) throws Exception {
    var pg = ConnectionProfile.of(Provider.POSTGRESQL)
        .withName(SHOP_PG)
        .withHost(PG_HOST)
        .withDatabase("shop")
        .withUser("u")
        .withAgentAccess(AgentAccess.READ_ONLY);
    var rig = rig(dir, McpServer::start, Settings.DEFAULT.withMcpServer(true), pg);
    try {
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
      var listFuture = CompletableFuture.supplyAsync(
          () -> sendSocketTool(http, uri, token, TOOL_LIST_OBJECTS, connArgs(session, pg.id())));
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
      var timedOut =
          postSocket(http, uri, token, rig.app, TOOL_LIST_OBJECTS, connArgs(session2, pg.id()));
      assertEquals("pending", timedOut.at(POINTER_STATUS).stringValue());
      int reqNum = timedOut.at(POINTER_REQUEST).intValue();

      s.agents.waitBound = Agents.DEFAULT_WAIT_BOUND;
      var awaitFuture = CompletableFuture.supplyAsync(
          () -> sendSocketTool(http, uri, token, TOOL_AWAIT_APPROVAL, awaitArgs(session2, reqNum)));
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
    } finally {
      closeRig(rig);
    }
  }

  @Test
  void sqlQueryReadOnlyLaneGrantRefusalsLimitsLogHistoryAndReviewSnaps(@TempDir Path dir)
      throws Exception {
    var pg = ConnectionProfile.of(Provider.POSTGRESQL)
        .withName(SHOP_PG)
        .withHost(PG_HOST)
        .withDatabase("shop")
        .withUser("secret_pg_user")
        .withColor(Color.BLUE)
        .withReadOnly(false) // Read-write profile, yet agent query must open a read-only link!
        .withAgentAccess(AgentAccess.READ_WRITE);

    var rig = rig(dir, null, Settings.DEFAULT.withMcpServer(true).withMcpPort(41240), pg);
    try {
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
        var refused =
            json(call2026(s, McpProtocol.TOOL_QUERY, queryArgs(session, pg.id(), forbidden, null)));
        assertTrue(refused.at(POINTER_IS_ERROR).asBoolean(), "expected refusal for: " + forbidden);
      }
      assertTrue(s.agents.waitingRequests().isEmpty(), "refused queries must create no card");
      assertTrue(rig.servers.calls.isEmpty(), "refused queries must send nothing");

      // 2. First query waits on a card and holds no lane yet.
      var pending1 =
          json(call2026(s, McpProtocol.TOOL_QUERY, queryArgs(session, pg.id(), ordersSql, null)));
      assertEquals("pending", pending1.at(POINTER_STATUS).stringValue());
      int req1 = pending1.at(POINTER_REQUEST).intValue();
      assertTrue(rig.servers.calls.isEmpty(), "waiting query must open no lane or connection");

      // Open Agents tab and snap the waiting query card in dark and light for visual review.
      var reviewDir = Files.createDirectories(Path.of("target/agents-review"));
      Script.run("""
          press role=button label="Agents"
          """ + OPENED + """
          snap query-waiting-dark
          """, rig.app, reviewDir);
      var waitingTree = Files.readString(reviewDir.resolve("query-waiting-dark.tree.txt"));
      assertTrue(waitingTree.contains("Asks for: query"), waitingTree);
      assertTrue(waitingTree.contains("SELECT id, customer, total"), waitingTree);
      assertTrue(
          waitingTree.contains("Allow reads of this connection for this session"), waitingTree);
      assertTrue(waitingTree.contains("A function a SELECT calls may still act."), waitingTree);
      assertFalse(waitingTree.contains(PG_HOST), "host must not appear in card");
      assertFalse(waitingTree.contains("secret_pg_user"), "user must not appear in card");

      s.choose(s.settings.withLook(Settings.Look.LIGHT));
      rig.app.invalidate();
      Script.run("frame\nadvance 1\nframe\nsnap query-waiting-light\n", rig.app, reviewDir);
      s.choose(s.settings.withLook(Settings.Look.DARK));
      rig.app.invalidate();
      Script.run("frame\nadvance 1\nframe\n", rig.app, rig.out);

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
      var res1 = json(call2026(s, TOOL_AWAIT_APPROVAL, awaitArgs(session, req1)));
      assertFalse(res1.at(POINTER_IS_ERROR).asBoolean(), res1.toString());
      assertEquals(3, res1.at(POINTER_STRUCTURED + "/rowCount").intValue());
      assertEquals("Ada Lovelace", res1.at(POINTER_STRUCTURED + "/rows/0/1").stringValue());
      assertFalse(res1.at(POINTER_STRUCTURED + "/truncated").asBoolean());

      int queryLink = linkOfRun(rig.servers, ordersSql);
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
      var pending2 =
          json(call2026(s, McpProtocol.TOOL_QUERY, queryArgs(session, pg.id(), ordersSql, null)));
      int req2 = pending2.at(POINTER_REQUEST).intValue();
      Script.run(OPENED + "snap repeat-card\n", rig.app, rig.out);
      var repeatTree = Files.readString(rig.out.resolve("repeat-card.tree.txt"));
      assertTrue(repeatTree.contains("Repeated statement"), repeatTree);

      Script.run("""
          press #grant-reads-%d
          frame
          press #approve-request-%d
          frame
          await
          frame
          """.formatted(req2, req2), rig.app, rig.out);
      var res2 = json(call2026(s, TOOL_AWAIT_APPROVAL, awaitArgs(session, req2)));
      assertFalse(res2.at(POINTER_IS_ERROR).asBoolean(), res2.toString());

      // 5. With the read grant active, queries run immediately without waiting cards!
      var maxRowsPending =
          json(call2026(s, McpProtocol.TOOL_QUERY, queryArgs(session, pg.id(), fifteenSql, 3)));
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
      var writeCall = json(call2026(
          s, McpProtocol.TOOL_QUERY, queryArgs(session, pg.id(), "SELECT write_fn()", null)));
      Script.run(AWAIT_FRAME, rig.app, rig.out);
      var writeRes = awaitCompleted(s, session, writeCall);
      assertTrue(writeRes.at(POINTER_IS_ERROR).asBoolean(), writeRes.toString());

      String rwSql = "SELECT set_config('default_transaction_read_only', 'off', false)";
      var rwCall =
          json(call2026(s, McpProtocol.TOOL_QUERY, queryArgs(session, pg.id(), rwSql, null)));
      Script.run(AWAIT_FRAME, rig.app, rig.out);
      var rwRes = awaitCompleted(s, session, rwCall);
      assertTrue(rwRes.at(POINTER_IS_ERROR).asBoolean(), rwRes.toString());
      assertFalse(
          rig.servers.calls.contains("run " + PG_HOST + " " + rwSql),
          "ReadWrite statement must be refused unsent");

      // 7. Cell > 1,000 chars cut with marker; 256 KiB response size limit enforced.
      var cellCall =
          json(call2026(s, McpProtocol.TOOL_QUERY, queryArgs(session, pg.id(), longCellSql, null)));
      Script.run(AWAIT_FRAME, rig.app, rig.out);
      var cellRes = awaitCompleted(s, session, cellCall);
      assertTrue(cellRes.at(POINTER_STRUCTURED + "/cellsTruncated").asBoolean());
      assertEquals(
          "x".repeat(1_000) + AgentQuery.TRUNCATED_MARKER,
          cellRes.at(POINTER_STRUCTURED + "/rows/0/1").stringValue());

      var wideCall = json(call2026(
          s,
          McpProtocol.TOOL_QUERY,
          queryArgs(session, pg.id(), wideSql, AgentQuery.MAX_ROWS_LIMIT)));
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
      var secCall =
          json(call2026(s, McpProtocol.TOOL_QUERY, queryArgs(session, pg.id(), secretSql, null)));
      Script.run(AWAIT_FRAME, rig.app, rig.out);
      awaitCompleted(s, session, secCall);
      Script.run("frame\nsnap masked-history\n", rig.app, rig.out);
      var maskedTree = Files.readString(rig.out.resolve("masked-history.tree.txt"));
      assertFalse(maskedTree.contains("hunter2secret"), "password must be masked in Agents tab");

      // End session 1, then open a clean session with two actions (query + list_objects) and
      // open the query's rows in its read-only grid for light and dark visual review snaps.
      call2026(s, "end_session", "{\"session\":\"%s\"}".formatted(session));
      Script.run(AWAIT_FRAME, rig.app, rig.out);

      var session2 = openSession2026(s, "Claude Code");
      var q =
          json(call2026(s, McpProtocol.TOOL_QUERY, queryArgs(session2, pg.id(), ordersSql, null)));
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
      var listCall = json(call2026(s, TOOL_LIST_OBJECTS, connArgs(session2, pg.id())));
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
          snap history-grid-dark
          """.formatted(activeSession.number, queryActionNum), rig.app, reviewDir);
      var gridTree = Files.readString(reviewDir.resolve("history-grid-dark.tree.txt"));
      assertTrue(gridTree.contains("Reads allowed"), gridTree);
      assertTrue(gridTree.contains("Ada Lovelace"), gridTree);
      assertTrue(gridTree.contains("Grace Hopper"), gridTree);
      assertTrue(gridTree.contains("Margaret Hamilton"), gridTree);

      s.choose(s.settings.withLook(Settings.Look.LIGHT));
      rig.app.invalidate();
      Script.run("frame\nadvance 1\nframe\nsnap history-grid-light\n", rig.app, reviewDir);
      s.choose(s.settings.withLook(Settings.Look.DARK));
      rig.app.invalidate();
      Script.run("frame\nadvance 1\nframe\n", rig.app, rig.out);
    } finally {
      closeRig(rig);
    }
  }

  @Test
  void sqlQueryRollbackFailureTimeoutEvictionAndCloseNotice(@TempDir Path dir) throws Exception {
    var pg = ConnectionProfile.of(Provider.POSTGRESQL)
        .withName(SHOP_PG)
        .withHost(PG_HOST)
        .withDatabase("shop")
        .withUser("secret_pg_user")
        .withColor(Color.BLUE)
        .withAgentAccess(AgentAccess.READ_WRITE);

    var rig = rig(dir, null, Settings.DEFAULT.withMcpServer(true).withMcpPort(41241), pg);
    try {
      var s = rig.app.state();
      rig.secrets.store(pg.id(), "pg-secret".toCharArray());

      String pingSql = "SELECT 1 AS n";
      var pingFields = List.of(new Field("n", "int4", Kind.INTEGER));
      rig.servers.statement(pingSql, List.of(new Result.Rows(pingFields, 0, List.of(List.of(1L)))));

      String slowSql = "SELECT pg_sleep(120)";
      rig.servers.statement(slowSql, List.of(new Result.Rows(pingFields, 0, List.of(List.of(1L)))));

      var session = openSession2026(s, "Claude Code");

      // Approve first query with read grant.
      var first =
          json(call2026(s, McpProtocol.TOOL_QUERY, queryArgs(session, pg.id(), pingSql, null)));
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
      int firstLink = linkOfRun(rig.servers, pingSql);
      assertTrue(rig.servers.readOnly(firstLink));

      // 1. Rollback failure closes that read lane so the next query opens a new read-only link.
      rig.servers.failsAtRollback(firstLink);
      var rbCall =
          json(call2026(s, McpProtocol.TOOL_QUERY, queryArgs(session, pg.id(), pingSql, null)));
      Script.run(AWAIT_FRAME, rig.app, rig.out);
      awaitCompleted(s, session, rbCall);
      assertTrue(
          s.notices.stream().anyMatch(n -> n.what().contains("could not roll back")),
          "a failed rollback is told in the notices: " + s.notices);

      var afterRb =
          json(call2026(s, McpProtocol.TOOL_QUERY, queryArgs(session, pg.id(), pingSql, null)));
      Script.run(AWAIT_FRAME, rig.app, rig.out);
      awaitCompleted(s, session, afterRb);
      int nextLink = lastLinkOfRun(rig.servers, pingSql);
      assertTrue(nextLink > firstLink, "failed rollback must open a new read link");
      assertTrue(rig.servers.readOnly(nextLink));

      // 2. Keep rows in memory only for the last 20 row-returning actions.
      for (int i = 0; i < 20; i++) {
        var call =
            json(call2026(s, McpProtocol.TOOL_QUERY, queryArgs(session, pg.id(), pingSql, null)));
        Script.run(AWAIT_FRAME, rig.app, rig.out);
        awaitCompleted(s, session, call);
      }
      var agentSession = s.agents.sessions().getFirst();
      assertTrue(agentSession.history.actions().size() >= 22);
      long kept = agentSession.history.actions().stream()
          .filter(a -> agentSession.history.rows(a) != null)
          .count();
      assertEquals(AgentHistory.KEPT_ROWS, kept, "only last 20 row results stay in memory");
      assertNull(
          agentSession.history.rows(agentSession.history.actions().getFirst()),
          "oldest row result must be evicted");

      // 3. Statement timeout cancels a long-running query.
      s.agents.queryTimeout = Duration.ofSeconds(2);
      rig.servers.hold("run " + PG_HOST + " " + slowSql);
      var slowCall =
          json(call2026(s, McpProtocol.TOOL_QUERY, queryArgs(session, pg.id(), slowSql, null)));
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
      var slowOut = json(call2026(s, TOOL_AWAIT_APPROVAL, awaitArgs(session, slowReq)));
      assertTrue(slowOut.at(POINTER_IS_ERROR).asBoolean(), slowOut.toString());
      assertTrue(slowOut.at(POINTER_TEXT).stringValue().contains("timed out"), slowOut.toString());
      assertEquals(
          "Timed out", agentSession.history.actions().getLast().summary().outcome());

      // A timed-out query's lane is in doubt: the next query opens a new one.
      var afterTimeout =
          json(call2026(s, McpProtocol.TOOL_QUERY, queryArgs(session, pg.id(), pingSql, null)));
      Script.run(AWAIT_FRAME, rig.app, rig.out);
      awaitCompleted(s, session, afterTimeout);
      int freshLink = lastLinkOfRun(rig.servers, pingSql);
      assertTrue(freshLink > nextLink, "a timed-out query's lane is replaced");

      // 4. Ending a session whose read lane fails to close reports a notice.
      rig.servers.failsAtClose(
          freshLink, Failure.of(Failure.Kind.CONNECTION_LOST, "close failed on read lane"));
      call2026(s, "end_session", "{\"session\":\"%s\"}".formatted(session));
      Script.run(AWAIT_FRAME, rig.app, rig.out);
      assertTrue(
          s.notices.stream().anyMatch(n -> n.what().contains("agent's read session")),
          "read lane close failure must be reported in notices: " + s.notices);
    } finally {
      closeRig(rig);
    }
  }

  @Test
  void sqlExecuteCommitRefusalsDatabasePinAndWarnings(@TempDir Path dir) throws Exception {
    var pg = ConnectionProfile.of(Provider.POSTGRESQL)
        .withName(SHOP_PG)
        .withHost(PG_HOST)
        .withDatabase("shop")
        .withUser("secret_pg_user")
        .withColor(Color.BLUE)
        .withAgentAccess(AgentAccess.READ_WRITE);
    var mysql = ConnectionProfile.of(Provider.MYSQL)
        .withName("shop-mysql")
        .withHost("mysql.internal")
        .withDatabase("shop")
        .withUser("secret_mysql_user")
        .withColor(Color.AMBER)
        .withAgentAccess(AgentAccess.READ_WRITE);
    var readOnly = ConnectionProfile.of(Provider.POSTGRESQL)
        .withName("shop-ro")
        .withHost("ro.internal")
        .withDatabase("shop")
        .withUser("ro_user")
        .withAgentAccess(AgentAccess.READ_ONLY);

    var rig = rig(
        dir, null, Settings.DEFAULT.withMcpServer(true).withMcpPort(41242), pg, mysql, readOnly);
    try {
      var s = rig.app.state();
      rig.secrets.store(pg.id(), "pg-secret".toCharArray());
      rig.secrets.store(mysql.id(), "my-secret".toCharArray());
      rig.secrets.store(readOnly.id(), "ro-secret".toCharArray());

      String insertSql = "INSERT INTO orders (id, total) VALUES (1, 100)";
      String updateAllSql = "UPDATE orders SET total = 99";
      String ddlSql = "CREATE TABLE notes (id int)";
      rig.servers.statement(insertSql, List.of(new Result.Count(1)));
      rig.servers.statement(updateAllSql, List.of(new Result.Count(2)));
      rig.servers.statement(ddlSql, List.of(new Result.Count(0)));

      var session = openSession2026(s, "Claude Code");

      // 1. Read-only agent exposure refuses execute, commit, and rollback unsent.
      for (var tool :
          List.of(McpProtocol.TOOL_EXECUTE, McpProtocol.TOOL_COMMIT, McpProtocol.TOOL_ROLLBACK)) {
        String args = tool.equals(McpProtocol.TOOL_EXECUTE)
            ? executeArgs(session, readOnly.id(), null, insertSql)
            : connArgs(session, readOnly.id());
        var res = json(call2026(s, tool, args));
        assertTrue(res.at(POINTER_IS_ERROR).asBoolean(), tool + " on read-only: " + res);
      }

      // 2. Refused SQL statements are never sent on either PostgreSQL or MySQL.
      for (var badSql : List.of(
          "BEGIN",
          "COMMIT",
          "ROLLBACK",
          "USE other_db",
          "INSERT INTO orders VALUES (1); DELETE FROM orders")) {
        var pgBad = json(
            call2026(s, McpProtocol.TOOL_EXECUTE, executeArgs(session, pg.id(), null, badSql)));
        assertTrue(pgBad.at(POINTER_IS_ERROR).asBoolean(), "pg refused " + badSql);
      }
      for (var badMysql : List.of(
          "SET autocommit = 1",
          "CALL my_proc()",
          "EXECUTE stmt",
          "LOCK TABLES orders WRITE",
          "UNLOCK TABLES",
          "USE other_db")) {
        var myBad = json(call2026(
            s, McpProtocol.TOOL_EXECUTE, executeArgs(session, mysql.id(), null, badMysql)));
        assertTrue(myBad.at(POINTER_IS_ERROR).asBoolean(), "mysql refused " + badMysql);
      }
      assertTrue(rig.servers.calls.isEmpty(), "refused statements must not touch any server");

      // 3. Submit execute #1 on PG: nothing runs before approval.
      var ex1 = json(
          call2026(s, McpProtocol.TOOL_EXECUTE, executeArgs(session, pg.id(), "shop", insertSql)));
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
      var ex1Out = awaitDone(rig, session, ex1);
      assertFalse(ex1Out.at(POINTER_IS_ERROR).asBoolean(), ex1Out.toString());
      assertEquals(1L, ex1Out.at("/result/structuredContent/affectedRows").longValue());
      assertEquals("open", ex1Out.at("/result/structuredContent/transaction").stringValue());

      int writeLink = linkOfRun(rig.servers, insertSql);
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
      Script.run("frame\nsnap uncommitted-agent\n", rig.app, rig.out);
      var mainTree = Files.readString(rig.out.resolve("uncommitted-agent.tree.txt"));
      assertTrue(mainTree.contains("1 agent transaction may hold uncommitted work"), mainTree);

      // 4. Switching databases inside an open transaction is refused unsent.
      var wrongDb = json(call2026(
          s, McpProtocol.TOOL_EXECUTE, executeArgs(session, pg.id(), "other_db", updateAllSql)));
      assertTrue(wrongDb.at(POINTER_IS_ERROR).asBoolean(), wrongDb.toString());
      assertTrue(wrongDb.at(POINTER_TEXT).stringValue().contains("pinned"), wrongDb.toString());

      // 5. Second execute on same database: shows every-row warning on card.
      var ex2 = json(
          call2026(s, McpProtocol.TOOL_EXECUTE, executeArgs(session, pg.id(), null, updateAllSql)));
      int ex2Req = ex2.at(POINTER_REQUEST).intValue();
      Script.run(OPENED + "snap pg-execute-warning\n", rig.app, rig.out);
      var warnTree = Files.readString(rig.out.resolve("pg-execute-warning.tree.txt"));
      assertTrue(warnTree.contains("UPDATE without WHERE may affect every row."), warnTree);

      Script.run("press #approve-request-" + ex2Req + "\n" + AWAIT_FRAME, rig.app, rig.out);
      var ex2Out = awaitDone(rig, session, ex2);
      assertFalse(ex2Out.at(POINTER_IS_ERROR).asBoolean(), ex2Out.toString());
      assertEquals(writeLink, lastLinkOfRun(rig.servers, updateAllSql), "reuses same write lane");

      // 6. Commit asks with both statements listed; COMMIT is not noted until approved.
      var commitCall = json(call2026(s, McpProtocol.TOOL_COMMIT, connArgs(session, pg.id())));
      assertFalse(commitCall.at(POINTER_IS_ERROR).asBoolean(), commitCall.toString());
      int commitReq = commitCall.at(POINTER_REQUEST).intValue();
      assertFalse(
          rig.servers.calls.contains("run " + PG_HOST + " COMMIT"),
          "COMMIT must not be sent before approval");

      Script.run(OPENED + "snap pg-commit-card\n", rig.app, rig.out);
      var commitTree = Files.readString(rig.out.resolve("pg-commit-card.tree.txt"));
      assertTrue(commitTree.contains("Statements in this transaction (2)"), commitTree);

      // If a statement is added meanwhile, approving once asks again instead of committing!
      var ws = s.agents.sessions().getFirst().writeSession(pg.id());
      ws.addStatement("INSERT INTO audit VALUES (1)");
      Script.run("press #approve-request-" + commitReq + "\nframe\n", rig.app, rig.out);
      assertFalse(
          rig.servers.calls.contains("run " + PG_HOST + " COMMIT"),
          "changed transaction must re-ask before committing");
      assertEquals(1, s.agents.waitingRequests().size());
      assertTrue(s.agents.waitingRequests().getFirst().commitChanged);

      // Approving the updated list checks status and sends COMMIT under Purpose.TRANSACTION.
      Script.run("press #approve-request-" + commitReq + "\n" + AWAIT_FRAME, rig.app, rig.out);
      var commitOut = awaitDone(rig, session, commitCall);
      assertFalse(commitOut.at(POINTER_IS_ERROR).asBoolean(), commitOut.toString());
      assertTrue(commitOut.at("/result/structuredContent/committed").booleanValue());
      assertTrue(rig.servers.calls.contains("transaction " + PG_HOST));
      assertTrue(rig.servers.calls.contains("run " + PG_HOST + " COMMIT"));
      assertTrue(
          s.statements.entries().stream()
              .anyMatch(e -> e.sent().purpose() == Purpose.TRANSACTION
                  && AgentExecute.COMMIT_SQL.equals(e.sent().text())),
          "COMMIT must log under Purpose.TRANSACTION");
      assertEquals(0, s.agents.openTransactionCount());

      // 7. MySQL: execute card shows non-transactional storage warning; implicit-commit DDL is
      // allowed alone (with commits-immediately warning) and refused while tx holds statements.
      var myDdl = json(
          call2026(s, McpProtocol.TOOL_EXECUTE, executeArgs(session, mysql.id(), "shop", ddlSql)));
      int myDdlReq = myDdl.at(POINTER_REQUEST).intValue();
      Script.run(OPENED + "snap mysql-ddl-card\n", rig.app, rig.out);
      var myDdlTree = Files.readString(rig.out.resolve("mysql-ddl-card.tree.txt"));
      assertTrue(myDdlTree.contains("commits implicitly"), myDdlTree);
      assertTrue(myDdlTree.contains("storage engine keeps no transactions"), myDdlTree);

      Script.run(
          "press #approve-request-" + myDdlReq + "\n" + SETTLE_CONNECT + AWAIT_FRAME,
          rig.app,
          rig.out);
      var myDdlOut = awaitDone(rig, session, myDdl);
      assertFalse(myDdlOut.at(POINTER_IS_ERROR).asBoolean(), myDdlOut.toString());
      assertEquals("none", myDdlOut.at("/result/structuredContent/transaction").stringValue());

      // Now open a MySQL transaction with an INSERT, then verify DDL/FLUSH/RESET/PURGE are refused.
      var myIns = json(call2026(
          s, McpProtocol.TOOL_EXECUTE, executeArgs(session, mysql.id(), "shop", insertSql)));
      int myInsReq = myIns.at(POINTER_REQUEST).intValue();
      Script.run(
          OPENED + "press #approve-request-" + myInsReq + "\n" + AWAIT_FRAME, rig.app, rig.out);
      assertFalse(awaitDone(rig, session, myIns).at(POINTER_IS_ERROR).asBoolean());

      for (var ic : List.of(
          ddlSql, "FLUSH TABLES", "RESET MASTER", "PURGE BINARY LOGS BEFORE '2026-01-01'")) {
        var refused =
            json(call2026(s, McpProtocol.TOOL_EXECUTE, executeArgs(session, mysql.id(), null, ic)));
        assertTrue(refused.at(POINTER_IS_ERROR).asBoolean(), "refused in open tx: " + ic);
      }
    } finally {
      closeRig(rig);
    }
  }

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

    var rig = rig(dir, null, Settings.DEFAULT.withMcpServer(true).withMcpPort(41243), pg);
    try {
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
      var ex1 = json(
          call2026(s, McpProtocol.TOOL_EXECUTE, executeArgs(session, pg.id(), "shop", insert1)));
      int ex1Req = ex1.at(POINTER_REQUEST).intValue();
      Script.run(
          """
          press role=button label="Agents"
          """ + OPENED + """
          press #approve-request-%d
          frame
          """.formatted(ex1Req) + SETTLE_CONNECT + AWAIT_FRAME, rig.app, rig.out);
      assertFalse(awaitDone(rig, session, ex1).at(POINTER_IS_ERROR).asBoolean());

      // 1. Waiting request is withdrawn by rollback (no approval needed for rollback).
      var waiting2 =
          json(call2026(s, McpProtocol.TOOL_EXECUTE, executeArgs(session, pg.id(), null, insert2)));
      int waiting2Req = waiting2.at(POINTER_REQUEST).intValue();
      assertEquals(1, s.agents.waitingRequests().size());

      var rbCall = json(call2026(s, McpProtocol.TOOL_ROLLBACK, connArgs(session, pg.id())));
      assertTrue(s.agents.waitingRequests().isEmpty(), "waiting request must be withdrawn");
      var withdrawnOut = json(call2026(s, TOOL_AWAIT_APPROVAL, awaitArgs(session, waiting2Req)));
      assertTrue(withdrawnOut.at(POINTER_IS_ERROR).asBoolean(), withdrawnOut.toString());
      assertTrue(
          withdrawnOut.at(POINTER_TEXT).stringValue().contains("withdrawn"),
          withdrawnOut.toString());

      var rbOut = awaitDone(rig, session, rbCall);
      assertFalse(rbOut.at(POINTER_IS_ERROR).asBoolean(), rbOut.toString());
      assertTrue(rbOut.at("/result/structuredContent/rolledBack").booleanValue());
      assertTrue(rig.servers.calls.contains("run " + PG_HOST + " ROLLBACK"));
      assertFalse(rig.servers.calls.contains("run " + PG_HOST + " COMMIT"));
      assertEquals(0, s.agents.openTransactionCount());

      // 2. Rollback waits for a running execute to settle before sending ROLLBACK.
      rig.servers.calls.clear();
      String slowKey = "run " + PG_HOST + " " + slowInsert;
      rig.servers.hold(slowKey);
      var exSlow = json(
          call2026(s, McpProtocol.TOOL_EXECUTE, executeArgs(session, pg.id(), "shop", slowInsert)));
      int exSlowReq = exSlow.at(POINTER_REQUEST).intValue();
      Script.run(OPENED + "press #approve-request-" + exSlowReq + "\nframe\n", rig.app, rig.out);
      assertTrue(rig.servers.awaitCall(slowKey, Duration.ofSeconds(5)), "slow execute started");

      var rbWaiting = json(call2026(s, McpProtocol.TOOL_ROLLBACK, connArgs(session, pg.id())));
      assertFalse(
          rig.servers.calls.contains("run " + PG_HOST + " ROLLBACK"),
          "ROLLBACK must wait until running execute settles");

      rig.servers.openAll();
      assertFalse(awaitDone(rig, session, exSlow).at(POINTER_IS_ERROR).asBoolean());
      var rbAfterSlow = awaitDone(rig, session, rbWaiting);
      assertFalse(rbAfterSlow.at(POINTER_IS_ERROR).asBoolean(), rbAfterSlow.toString());
      assertTrue(rig.servers.calls.contains("run " + PG_HOST + " ROLLBACK"));

      // 3. Rollback is refused while a commit is running, and Agents tab buttons are disabled.
      rig.servers.calls.clear();
      var ex3 = json(
          call2026(s, McpProtocol.TOOL_EXECUTE, executeArgs(session, pg.id(), "shop", insert1)));
      int ex3Req = ex3.at(POINTER_REQUEST).intValue();
      Script.run(
          OPENED + "press #approve-request-" + ex3Req + "\n" + AWAIT_FRAME, rig.app, rig.out);
      assertFalse(awaitDone(rig, session, ex3).at(POINTER_IS_ERROR).asBoolean());

      String commitKey = "run " + PG_HOST + " COMMIT";
      rig.servers.hold(commitKey);
      var cCall = json(call2026(s, McpProtocol.TOOL_COMMIT, connArgs(session, pg.id())));
      assertFalse(cCall.at(POINTER_IS_ERROR).asBoolean(), cCall.toString());
      int cReq = cCall.at(POINTER_REQUEST).intValue();
      Script.run(OPENED + "press #approve-request-" + cReq + "\nframe\n", rig.app, rig.out);
      assertTrue(rig.servers.awaitCall(commitKey, Duration.ofSeconds(5)), "commit started");

      var rbDuringCommit = json(call2026(s, McpProtocol.TOOL_ROLLBACK, connArgs(session, pg.id())));
      assertTrue(rbDuringCommit.at(POINTER_IS_ERROR).asBoolean(), rbDuringCommit.toString());
      assertTrue(
          rbDuringCommit.at(POINTER_TEXT).stringValue().contains("commit is running"),
          rbDuringCommit.toString());

      var ws = s.agents.sessions().getFirst().writeSession(pg.id());
      assertFalse(ws.canCommit());
      assertFalse(ws.canRollback());

      rig.servers.openAll();
      assertFalse(awaitDone(rig, session, cCall).at(POINTER_IS_ERROR).asBoolean());

      // 4. Uncertain commit (connection lost during COMMIT) is reported and goes to notices.
      var ex4 = json(
          call2026(s, McpProtocol.TOOL_EXECUTE, executeArgs(session, pg.id(), "shop", insert1)));
      int ex4Req = ex4.at(POINTER_REQUEST).intValue();
      Script.run(
          OPENED + "press #approve-request-" + ex4Req + "\n" + AWAIT_FRAME, rig.app, rig.out);
      assertFalse(awaitDone(rig, session, ex4).at(POINTER_IS_ERROR).asBoolean());

      rig.servers.statement(AgentExecute.COMMIT_SQL, List.of(Failure.connectionLost()));
      var lostCommit = json(call2026(s, McpProtocol.TOOL_COMMIT, connArgs(session, pg.id())));
      int lostReq = lostCommit.at(POINTER_REQUEST).intValue();
      Script.run(
          OPENED + "press #approve-request-" + lostReq + "\n" + AWAIT_FRAME, rig.app, rig.out);
      var lostOut = awaitDone(rig, session, lostCommit);
      assertTrue(lostOut.at(POINTER_IS_ERROR).asBoolean(), lostOut.toString());
      assertTrue(lostOut.at(POINTER_TEXT).stringValue().contains("uncertain"), lostOut.toString());
      assertTrue(
          s.notices.stream().anyMatch(n -> n.what().contains("uncertain") && n.failure()),
          "uncertain commit must go to notices: " + s.notices);
    } finally {
      closeRig(rig);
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

    var rig = rig(dir, null, Settings.DEFAULT.withMcpServer(true).withMcpPort(41244), pg);
    try {
      var s = rig.app.state();
      var clock = new MutableClock(Instant.parse("2026-06-01T12:00:00Z"));
      s.agents.clock = clock;
      rig.secrets.store(pg.id(), "pg-secret".toCharArray());

      String insert1 = "INSERT INTO orders VALUES (10)";
      rig.servers.statement(insert1, List.of(new Result.Count(1)));

      var session1 = openSession2026(s, "Claude Code");
      approveExecute(rig, session1, pg.id(), "shop", insert1);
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
      var pausedCall = json(call2026(s, "list_connections", "{}"));
      assertTrue(pausedCall.at(POINTER_IS_ERROR).asBoolean(), "requests refused while paused");
      Script.run(OPENED + "press #answer-cancel\nframe\n", rig.app, rig.out);
      assertFalse(s.agents.allPaused(s), "Cancel resumes agent requests");
      assertFalse(
          json(call2026(s, "list_connections", "{}")).at(POINTER_IS_ERROR).asBoolean());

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
      approveExecute(rig, sessionEnd, pg.id(), "shop", insert1);
      assertEquals(1, s.agents.openTransactionCount());
      var ended = json(call2026(s, "end_session", "{\"session\":\"%s\"}".formatted(sessionEnd)));
      assertFalse(ended.at(POINTER_IS_ERROR).asBoolean(), ended.toString());
      pumpUntil(rig.app, () -> rig.servers.calls.contains("run " + PG_HOST + " ROLLBACK"));
      assertFalse(rig.servers.calls.contains("run " + PG_HOST + " COMMIT"));

      // 6. Exit asks while a transaction is open; Cancel keeps open; Roll back rolls back & exits.
      rig.servers.calls.clear();
      var session2 = openSession2026(s, "Codex");
      approveExecute(rig, session2, pg.id(), "shop", insert1);
      String unsent = "INSERT INTO orders VALUES (11)";
      rig.servers.statement(unsent, List.of(new Result.Count(1)));
      var waiting2 =
          json(call2026(s, McpProtocol.TOOL_EXECUTE, executeArgs(session2, pg.id(), null, unsent)));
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
    } finally {
      closeRig(rig);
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

    var rig = rig(dir, null, Settings.DEFAULT.withMcpServer(true).withMcpPort(41246), pg);
    try {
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
      var exRet = json(call2026(
          s, McpProtocol.TOOL_EXECUTE, executeArgs(session, pg.id(), "shop", returningSql)));
      int exRetReq = exRet.at(POINTER_REQUEST).intValue();
      Script.run(
          """
          press role=button label="Agents"
          """ + OPENED + """
          press #approve-request-%d
          frame
          """.formatted(exRetReq) + SETTLE_CONNECT + AWAIT_FRAME, rig.app, rig.out);
      var retOut = awaitDone(rig, session, exRet);
      assertFalse(retOut.at(POINTER_IS_ERROR).asBoolean(), retOut.toString());
      assertEquals(42, retOut.at("/result/structuredContent/rows/0/0").intValue());
      assertEquals("open", retOut.at("/result/structuredContent/transaction").stringValue());
      var agentSession = s.agents.sessions().getFirst();
      assertTrue(
          agentSession.history.rows(agentSession.history.actions().getLast()) != null,
          "returning execute keeps rows for tab");

      // Queue a waiting execute, then press the Agents tab Commit button.
      var waitingBeforeCommit =
          json(call2026(s, McpProtocol.TOOL_EXECUTE, executeArgs(session, pg.id(), null, slowSql)));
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
          json(call2026(s, TOOL_AWAIT_APPROVAL, awaitArgs(session, waitingCommitReq)));
      assertTrue(withdrawnByTab.at(POINTER_IS_ERROR).asBoolean(), withdrawnByTab.toString());

      // 2. Failed PG transaction: commit is refused, tab Commit is disabled, tab Rollback recovers
      // and withdraws any waiting request.
      approveExecute(rig, session, pg.id(), "shop", returningSql);
      var exBad =
          json(call2026(s, McpProtocol.TOOL_EXECUTE, executeArgs(session, pg.id(), null, badSql)));
      int exBadReq = exBad.at(POINTER_REQUEST).intValue();
      Script.run(OPENED + "press #approve-request-" + exBadReq + "\nframe\n", rig.app, rig.out);
      var badOut = awaitDone(rig, session, exBad);
      assertTrue(badOut.at(POINTER_IS_ERROR).asBoolean(), badOut.toString());
      var ws = agentSession.writeSession(pg.id());
      assertTrue(ws.failed(), "PG error inside open tx must mark transaction failed");
      assertFalse(ws.canCommit(), "failed tx cannot commit");
      assertTrue(ws.canRollback(), "failed tx can roll back");
      var commitFailed = json(call2026(s, McpProtocol.TOOL_COMMIT, connArgs(session, pg.id())));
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
      approveExecute(rig, session, pg.id(), "shop", returningSql);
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
      assertTrue(json(call2026(s, TOOL_AWAIT_APPROVAL, awaitArgs(legacySession, waitLegacyReq)))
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
      var settledLegacy = awaitDone(rig, legacySession, json(runLegacy));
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
    } finally {
      closeRig(rig);
    }
  }

  @Test
  void aLostTransactionIsToldOutcomesOutliveRevocationAndRollbacksWaitForAnswers(@TempDir Path dir)
      throws Exception {
    var pg = ConnectionProfile.of(Provider.POSTGRESQL)
        .withName(SHOP_PG)
        .withHost(PG_HOST)
        .withDatabase("shop")
        .withUser("secret_pg_user")
        .withAgentAccess(AgentAccess.READ_WRITE);
    var rig = rig(dir, null, Settings.DEFAULT.withMcpServer(true).withMcpPort(41247), pg);
    try {
      var s = rig.app.state();
      rig.secrets.store(pg.id(), "pg-secret".toCharArray());
      String insert = "INSERT INTO orders VALUES (1)";
      String lost = "INSERT INTO orders VALUES (2)";
      String slow = "INSERT INTO orders VALUES (3)";
      rig.servers.statement(insert, List.of(new Result.Count(1)));
      rig.servers.statement(lost, List.of(Failure.connectionLost()));
      rig.servers.statement(slow, List.of(new Result.Count(1)));
      String rollbackKey = "run " + PG_HOST + " ROLLBACK";
      var session = openSession2026(s, "Claude Code");

      // A statement that loses the connection says that the earlier one went with it.
      approveExecute(rig, session, pg.id(), "shop", insert);
      var lostCall =
          json(call2026(s, McpProtocol.TOOL_EXECUTE, executeArgs(session, pg.id(), null, lost)));
      Script.run(
          OPENED + "press #approve-request-" + lostCall.at(POINTER_REQUEST).intValue() + "\n"
              + AWAIT_FRAME,
          rig.app,
          rig.out);
      var lostOut = awaitDone(rig, session, lostCall);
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
      approveExecute(rig, session, pg.id(), "shop", insert);
      var cappedCall =
          json(call2026(s, McpProtocol.TOOL_EXECUTE, executeArgs(session, pg.id(), null, capped)));
      Script.run(
          OPENED + "press #approve-request-" + cappedCall.at(POINTER_REQUEST).intValue() + "\n"
              + AWAIT_FRAME,
          rig.app,
          rig.out);
      var cappedOut = awaitDone(rig, session, cappedCall);
      assertFalse(cappedOut.at(POINTER_IS_ERROR).asBoolean(), cappedOut.toString());
      assertTrue(cappedOut.at(POINTER_STRUCTURED + "/truncated").asBoolean());
      assertEquals(100, cappedOut.at(POINTER_STRUCTURED + "/rowCount").intValue());
      var cappedRolledBack =
          json(call2026(s, McpProtocol.TOOL_ROLLBACK, connArgs(session, pg.id())));
      assertFalse(awaitDone(rig, session, cappedRolledBack).at(POINTER_IS_ERROR).asBoolean());
      assertEquals(0, s.agents.openTransactionCount());

      // A rollback behind a running write waits while a question pauses the connection, and runs
      // once it is cancelled.
      approveExecute(rig, session, pg.id(), "shop", insert);
      String slowKey = "run " + PG_HOST + " " + slow;
      rig.servers.hold(slowKey);
      var slowCall =
          json(call2026(s, McpProtocol.TOOL_EXECUTE, executeArgs(session, pg.id(), null, slow)));
      Script.run(
          OPENED + "press #approve-request-" + slowCall.at(POINTER_REQUEST).intValue()
              + "\nframe\n",
          rig.app,
          rig.out);
      assertTrue(rig.servers.awaitCall(slowKey, Duration.ofSeconds(5)));
      var rbCall = json(call2026(s, McpProtocol.TOOL_ROLLBACK, connArgs(session, pg.id())));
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
      var refused =
          json(call2026(s, McpProtocol.TOOL_EXECUTE, executeArgs(session, pg.id(), null, insert)));
      approveWaiting(s, refused.at(POINTER_REQUEST).intValue());
      var refusedOut = awaitDone(rig, session, refused);
      assertTrue(refusedOut.at(POINTER_IS_ERROR).asBoolean(), refusedOut.toString());
      assertTrue(
          refusedOut.at(POINTER_TEXT).stringValue().contains(AgentWrites.ROLLBACK_FINISHING),
          refusedOut.toString());
      assertFalse(awaitDone(rig, session, rbCall).at(POINTER_IS_ERROR).asBoolean());
      assertTrue(rig.servers.calls.contains(rollbackKey), rig.servers.calls.toString());
      assertFalse(rig.servers.calls.contains(afterKey), "the refused write is not sent");
      assertNull(ws.pinnedDatabase);
      assertTrue(ws.statements.isEmpty());
      var afterCall = json(
          call2026(s, McpProtocol.TOOL_EXECUTE, executeArgs(session, pg.id(), "shop", insert)));
      approveWaiting(s, afterCall.at(POINTER_REQUEST).intValue());
      assertFalse(awaitDone(rig, session, afterCall).at(POINTER_IS_ERROR).asBoolean());
      assertTrue(rig.servers.calls.contains(afterKey), rig.servers.calls.toString());
      assertEquals(List.of(insert), ws.statements);
      assertEquals("shop", ws.pinnedDatabase);
      assertEquals(1, s.agents.openTransactionCount(), "the later write stays open");
      assertTrue(s.catalog.connected(pg.id()), "Cancel keeps the connection");

      // Revoking the connection keeps what a write came to for await_approval.
      var kept =
          json(call2026(s, McpProtocol.TOOL_EXECUTE, executeArgs(session, pg.id(), null, insert)));
      int keptReq = kept.at(POINTER_REQUEST).intValue();
      Script.run(
          OPENED + "press #approve-request-" + keptReq + "\n" + AWAIT_FRAME, rig.app, rig.out);
      assertFalse(awaitDone(rig, session, kept).at(POINTER_IS_ERROR).asBoolean());
      s.agents.revoke(s, pg.id(), "The connection was changed.");
      var afterRevoke = json(call2026(s, TOOL_AWAIT_APPROVAL, awaitArgs(session, keptReq)));
      assertFalse(afterRevoke.at(POINTER_IS_ERROR).asBoolean(), afterRevoke.toString());
    } finally {
      closeRig(rig);
    }
  }

  @Test
  void aWriteTimesOutAfterItsSessionEndsATeardownIsBoundedAndRestoreAsksOnce(@TempDir Path dir)
      throws Exception {
    var pg = ConnectionProfile.of(Provider.POSTGRESQL)
        .withName(SHOP_PG)
        .withHost(PG_HOST)
        .withDatabase("shop")
        .withUser("secret_pg_user")
        .withAgentAccess(AgentAccess.READ_WRITE);
    var rig = rig(dir, null, Settings.DEFAULT.withMcpServer(true).withMcpPort(41248), pg);
    try {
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
      approveExecute(rig, first, pg.id(), "shop", insert);
      rig.servers.hold(slowKey);
      var slowCall =
          json(call2026(s, McpProtocol.TOOL_EXECUTE, executeArgs(first, pg.id(), null, slow)));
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
      approveExecute(rig, second, pg.id(), "shop", insert);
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
      approveExecute(rig, third, pg.id(), "shop", insert);
      s.choose(SettingsWindow.restore(s, SettingsWindow.Page.AGENTS));
      assertTrue(s.settings.mcpServer(), "the server stays on while the question waits");
      s.choose(s.settings.withLook(Settings.Look.DARK)); // an edit while the question waits
      Script.run(OPENED + "press #answer-rollback\n" + AWAIT_FRAME, rig.app, rig.out);
      pumpUntil(rig.app, () -> !s.settings.mcpServer() && s.settings.mcpPort() == null);
      assertEquals(Settings.Look.DARK, s.settings.look(), "the answer keeps what changed since");
    } finally {
      closeRig(rig);
    }
  }

  @Test
  void aWritesWarningsShowAndACommitThatRunsAsItsSessionEndsKeepsItsOutcome(@TempDir Path dir)
      throws Exception {
    var pg = ConnectionProfile.of(Provider.POSTGRESQL)
        .withName(SHOP_PG)
        .withHost(PG_HOST)
        .withDatabase("shop")
        .withUser("secret_pg_user")
        .withAgentAccess(AgentAccess.READ_WRITE);
    var rig = rig(dir, null, Settings.DEFAULT.withMcpServer(true).withMcpPort(41249), pg);
    try {
      var s = rig.app.state();
      rig.secrets.store(pg.id(), "pg-secret".toCharArray());
      String insert = "INSERT INTO orders VALUES (1)";
      String warning = "value too long, cut to fit";
      rig.servers.statement(insert, List.of(new Result.Count(1)), new Message(warning, "01000", 0));

      // A write that succeeds with the server's warnings says so to the agent and the user.
      var session = openSession2026(s, "Claude Code");
      var ex = json(
          call2026(s, McpProtocol.TOOL_EXECUTE, executeArgs(session, pg.id(), "shop", insert)));
      Script.run(
          "press role=button label=\"Agents\"\n" + OPENED + "press #approve-request-"
              + ex.at(POINTER_REQUEST).intValue() + "\nframe\n" + SETTLE_CONNECT + AWAIT_FRAME,
          rig.app,
          rig.out);
      var exOut = awaitDone(rig, session, ex);
      assertFalse(exOut.at(POINTER_IS_ERROR).asBoolean(), exOut.toString());
      assertEquals(warning, exOut.at(POINTER_STRUCTURED + "/warnings/0").stringValue());
      assertTrue(exOut.at(POINTER_TEXT).stringValue().contains(warning), exOut.toString());
      var action = s.agents.sessions().getFirst().history.actions().getLast();
      assertEquals("OK, 1 warning", action.summary().outcome());
      assertEquals(warning, action.summary().warnings());

      // A commit that runs as its session ends reports its own outcome, and no rollback.
      String commitKey = "run " + PG_HOST + " COMMIT";
      rig.servers.hold(commitKey);
      var commit = json(call2026(s, McpProtocol.TOOL_COMMIT, connArgs(session, pg.id())));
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
    } finally {
      closeRig(rig);
    }
  }

  @Test
  void doneRequestsAreLetGoPastAnUnfinishedOneThatStaysAddressable() {
    var session = new Agents.AgentSession(1, "handle", "client", null, Instant.EPOCH);
    session.requests.put(1, request(session, 1, Agents.RequestState.WAITING));
    for (int n = 2; n <= Agents.KEPT_REQUESTS * 2; n++) {
      var req = request(session, n, Agents.RequestState.RUNNING);
      session.requests.put(n, req);
      req.state = Agents.RequestState.DONE;
    }
    assertTrue(session.requests.size() <= Agents.KEPT_REQUESTS + 1, "done ones are trimmed");
    assertTrue(session.requests.containsKey(1), "the waiting one stays addressable");
    assertTrue(session.requests.containsKey(Agents.KEPT_REQUESTS * 2), "the newest stays");

    // Many that waited, as rollbacks behind a write, end together: their ends trim too.
    var waited = new Agents.AgentSession(2, "handle2", "client", null, Instant.EPOCH);
    for (int n = 1; n <= Agents.KEPT_REQUESTS * 2; n++) {
      waited.requests.put(n, request(waited, n, Agents.RequestState.RUNNING));
    }
    assertEquals(Agents.KEPT_REQUESTS * 2, waited.requests.size(), "unfinished ones all stay");
    waited.requests.values().forEach(r -> r.state = Agents.RequestState.DONE);
    waited.trimRequests();
    assertEquals(Agents.KEPT_REQUESTS, waited.requests.size());
    assertTrue(waited.requests.containsKey(Agents.KEPT_REQUESTS * 2), "the newest stays");
  }

  private static Agents.AgentRequest request(
      Agents.AgentSession session, int number, Agents.RequestState state) {
    return new Agents.AgentRequest(
        number,
        session,
        null,
        Agents.RequestKind.COMMIT,
        null,
        null,
        AgentExecute.ROLLBACK_SQL,
        AgentExecute.ROLLBACK_SQL,
        0,
        null,
        null,
        Instant.EPOCH,
        Instant.EPOCH,
        state);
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
    var rig = rig(dir, null, Settings.DEFAULT.withMcpServer(true).withMcpPort(41250), pg);
    try {
      var s = rig.app.state();
      rig.secrets.store(pg.id(), "pg-secret".toCharArray());
      String insert = "INSERT INTO orders VALUES (1)";
      String slow = "INSERT INTO orders VALUES (3)";
      for (var sql : List.of(insert, slow)) {
        rig.servers.statement(sql, List.of(new Result.Count(1)));
      }

      var session = openSession2026(s, "Claude Code");
      approveExecute(rig, session, pg.id(), "shop", insert);

      // A rollback that waits for a write as its session ends answers what the teardown did.
      String slowKey = "run " + PG_HOST + " " + slow;
      rig.servers.hold(slowKey);
      var slowCall =
          json(call2026(s, McpProtocol.TOOL_EXECUTE, executeArgs(session, pg.id(), null, slow)));
      approveWaiting(s, slowCall.at(POINTER_REQUEST).intValue());
      assertTrue(rig.servers.awaitCall(slowKey, Duration.ofSeconds(5)));
      var rb = json(call2026(s, McpProtocol.TOOL_ROLLBACK, connArgs(session, pg.id())));
      var rbReq =
          s.agents.sessions().getFirst().requests.get(rb.at(POINTER_REQUEST).intValue());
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
      approveExecute(rig, second, pg.id(), "shop", insert);
      rig.servers.calls.clear();
      String statusKey = "transaction " + PG_HOST;
      rig.servers.fail(statusKey, FakeServers.queryFailure(QueryException.Failure.CONNECTION_LOST));
      var commit = json(call2026(s, McpProtocol.TOOL_COMMIT, connArgs(second, pg.id())));
      approveWaiting(s, commit.at(POINTER_REQUEST).intValue());
      Script.run(AWAIT_FRAME + AWAIT_FRAME, rig.app, rig.out);
      var commitOut = awaitDone(rig, second, commit);
      rig.servers.heal(statusKey);
      String text = commitOut.at(POINTER_TEXT).stringValue();
      assertTrue(commitOut.at(POINTER_IS_ERROR).asBoolean(), commitOut.toString());
      assertTrue(text.contains("COMMIT was not sent"), text);
      assertFalse(text.contains("uncertain"), text);
      assertFalse(rig.servers.calls.contains("run " + PG_HOST + " COMMIT"));
    } finally {
      closeRig(rig);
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
    var rig = rig(dir, null, Settings.DEFAULT.withMcpServer(true).withMcpPort(41251), maria);
    try {
      var s = rig.app.state();
      rig.secrets.store(maria.id(), "maria-secret".toCharArray());
      String insert = "INSERT INTO items VALUES (1)";
      rig.servers.statement(insert, List.of(new Result.Count(1)));
      var session = openSession2026(s, "Claude Code");
      approveExecute(rig, session, maria.id(), "inventory", insert);
      var rolledBack = json(call2026(s, McpProtocol.TOOL_ROLLBACK, connArgs(session, maria.id())));
      assertFalse(awaitDone(rig, session, rolledBack).at(POINTER_IS_ERROR).asBoolean());

      // It switches to mysql, then fails before its statement as the status read fails.
      String statusKey = "transaction " + MARIA_HOST;
      rig.servers.fail(statusKey, FakeServers.queryFailure(QueryException.Failure.OTHER));
      var failed = json(
          call2026(s, McpProtocol.TOOL_EXECUTE, executeArgs(session, maria.id(), "mysql", insert)));
      approveWaiting(s, failed.at(POINTER_REQUEST).intValue());
      Script.run(AWAIT_FRAME + AWAIT_FRAME, rig.app, rig.out);
      assertTrue(awaitDone(rig, session, failed).at(POINTER_IS_ERROR).asBoolean());
      assertTrue(rig.servers.calls.contains("use " + MARIA_HOST + " mysql"));
      rig.servers.heal(statusKey);
      var cleared = json(call2026(s, McpProtocol.TOOL_ROLLBACK, connArgs(session, maria.id())));
      awaitDone(rig, session, cleared);

      // Back on inventory, it switches again rather than trust a database it may have left.
      rig.servers.calls.clear();
      approveExecute(rig, session, maria.id(), "inventory", insert);
      assertTrue(
          rig.servers.calls.contains("use " + MARIA_HOST + " inventory"),
          rig.servers.calls.toString());
    } finally {
      closeRig(rig);
    }
  }

  @Test
  void visualReviewAgentsWritesAndTransactions(@TempDir Path dir) throws Exception {
    var pg = ConnectionProfile.of(Provider.POSTGRESQL)
        .withName("shop-prod")
        .withHost(PG_HOST)
        .withDatabase("shop")
        .withUser("shop_user")
        .withColor(Color.BLUE)
        .withAgentAccess(AgentAccess.READ_WRITE);
    var mysql = ConnectionProfile.of(Provider.MYSQL)
        .withName("analytics-mysql")
        .withHost("mysql.internal")
        .withDatabase("analytics")
        .withUser("analytics_user")
        .withColor(Color.AMBER)
        .withAgentAccess(AgentAccess.READ_WRITE);

    var reviewDir = Path.of("target/agents-review");
    Files.createDirectories(reviewDir);

    var rig = rig(dir, null, Settings.DEFAULT.withMcpServer(true).withMcpPort(41245), pg, mysql);
    try {
      var s = rig.app.state();
      rig.secrets.store(pg.id(), "pg-secret".toCharArray());
      rig.secrets.store(mysql.id(), "my-secret".toCharArray());

      String stmt1 = "INSERT INTO orders (customer, total_cents) VALUES ('Acme Corp', 42000)";
      String stmt2 = "UPDATE inventory SET reserved = reserved + 1 WHERE sku = 'WIDGET-100'";
      String mysqlUpdate = "UPDATE daily_metrics SET visits = 0";
      rig.servers.statement(stmt1, List.of(new Result.Count(1)));
      rig.servers.statement(stmt2, List.of(new Result.Count(1)));
      rig.servers.statement(mysqlUpdate, List.of(new Result.Count(5)));

      // Session 1: open transaction with 2 statements + waiting commit card listing both.
      var s1 = openSession2026(s, "Claude Code");
      approveExecute(rig, s1, pg.id(), "shop", stmt1);
      approveExecute(rig, s1, pg.id(), null, stmt2);
      call2026(s, McpProtocol.TOOL_COMMIT, connArgs(s1, pg.id()));

      // Session 2: waiting execute card on MySQL with every-row + non-transactional warnings.
      var s2 = openSession2026(s, "Codex");
      call2026(s, McpProtocol.TOOL_EXECUTE, executeArgs(s2, mysql.id(), "analytics", mysqlUpdate));

      s.choose(s.settings.withLook(Settings.Look.DARK));
      Script.run("""
          size 1280 1080
          press role=button label="Agents"
          """ + OPENED + """
          snap agents-writes-dark
          """, rig.app, reviewDir);

      s.choose(s.settings.withLook(Settings.Look.LIGHT));
      Script.run("""
          size 1280 1080
          frame
          advance 1
          frame
          snap agents-writes-light
          """, rig.app, reviewDir);

      assertTrue(Files.exists(reviewDir.resolve("agents-writes-dark.png")));
      assertTrue(Files.exists(reviewDir.resolve("agents-writes-light.png")));
    } finally {
      closeRig(rig);
    }
  }

  private static void approveExecute(
      Rig rig, String session, UUID connectionId, String database, String sql) throws Exception {
    var s = rig.app.state();
    var call = json(
        call2026(s, McpProtocol.TOOL_EXECUTE, executeArgs(session, connectionId, database, sql)));
    assertFalse(call.at(POINTER_IS_ERROR).asBoolean(), call.toString());
    int req = call.at(POINTER_REQUEST).intValue();
    boolean alreadyOpen = s.tabs.groups().stream()
        .flatMap(g -> g.tabs().stream())
        .anyMatch(AgentsTab.class::isInstance);
    String openCmd = alreadyOpen ? OPENED : "press role=button label=\"Agents\"\n" + OPENED;
    Script.run(
        openCmd + "press #approve-request-" + req + "\nframe\n" + SETTLE_CONNECT + AWAIT_FRAME,
        rig.app,
        rig.out);
    var out = awaitDone(rig, session, call);
    assertFalse(out.at(POINTER_IS_ERROR).asBoolean(), out.toString());
  }

  private static void approveWaiting(State s, int number) {
    s.agents.approve(
        s,
        s.agents.waitingRequests().stream()
            .filter(r -> r.number == number)
            .findFirst()
            .orElseThrow());
  }

  private static JsonNode awaitDone(Rig rig, String session, JsonNode initial)
      throws InterruptedException {
    var s = rig.app.state();
    var initStatus = initial.at(POINTER_STATUS);
    if (!initStatus.isString() || !"pending".equals(initStatus.stringValue())) {
      return initial;
    }
    int req = initial.at(POINTER_REQUEST).intValue();
    var holder = new java.util.concurrent.atomic.AtomicReference<JsonNode>();
    pumpUntil(rig.app, () -> {
      var res = json(call2026(s, TOOL_AWAIT_APPROVAL, awaitArgs(session, req)));
      var st = res.at(POINTER_STATUS);
      if (!st.isString() || !"pending".equals(st.stringValue())) {
        holder.set(res);
        return true;
      }
      return false;
    });
    return holder.get();
  }

  private static String executeArgs(String session, UUID connection, String database, String sql) {
    var obj = McpProtocol.newObject()
        .put("session", session)
        .put("connection", connection.toString())
        .put("statement", sql);
    if (database != null) {
      obj.put("database", database);
    }
    return obj.toString();
  }

  private static int linkOfRun(FakeServers servers, String sql) {
    String suffix = " run " + PG_HOST + " " + sql;
    return servers.linked.stream()
        .filter(e -> e.endsWith(suffix))
        .findFirst()
        .map(e -> Integer.parseInt(e.substring(0, e.indexOf(' '))))
        .orElseThrow(() -> new AssertionError("no run for " + sql + " in " + servers.linked));
  }

  private static int lastLinkOfRun(FakeServers servers, String sql) {
    String suffix = " run " + PG_HOST + " " + sql;
    var matches = servers.linked.stream().filter(e -> e.endsWith(suffix)).toList();
    assertFalse(matches.isEmpty(), "no run for " + sql + " in " + servers.linked);
    String last = matches.getLast();
    return Integer.parseInt(last.substring(0, last.indexOf(' ')));
  }

  private static String queryArgs(String session, UUID connection, String sql, Integer maxRows) {
    var obj = McpProtocol.newObject()
        .put("session", session)
        .put("connection", connection.toString())
        .put("statement", sql);
    if (maxRows != null) {
      obj.put("max_rows", maxRows);
    }
    return obj.toString();
  }

  private static JsonNode awaitCompleted(State s, String session, JsonNode initial) {
    if ("pending".equals(initial.at(POINTER_STATUS).stringValue())) {
      int req = initial.at(POINTER_REQUEST).intValue();
      return json(call2026(s, TOOL_AWAIT_APPROVAL, awaitArgs(session, req)));
    }
    return initial;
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

  private static void pumpUntil(App<State> app, java.util.function.BooleanSupplier condition)
      throws InterruptedException {
    var wake = new java.util.concurrent.Semaphore(0);
    app.onPost(wake::release);
    try {
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
      while (!condition.getAsBoolean()) {
        app.frame();
        if (condition.getAsBoolean()) {
          return;
        }
        long left = deadline - System.nanoTime();
        if (left <= 0) {
          break;
        }
        wake.tryAcquire(Math.min(left, TimeUnit.MILLISECONDS.toNanos(25)), TimeUnit.NANOSECONDS);
      }
      assertTrue(condition.getAsBoolean(), "timed out waiting for MCP socket operation");
    } finally {
      app.onPost(null);
    }
  }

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

    var rig =
        rig(dir, null, Settings.DEFAULT.withMcpServer(true).withMcpPort(41251), mongoRw, mongoRo);
    try {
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
      var withSchema = json(call2026(
          s,
          TOOL_DESCRIBE,
          "{\"session\":\"%s\",\"connection\":\"%s\",\"database\":\"shop\",\"schema\":\"public\",\"table\":\"users\"}"
              .formatted(session, mongoRw.id())));
      assertTrue(withSchema.at(POINTER_IS_ERROR).asBoolean());

      for (var badQuery : List.of(
          "use admin",
          "db.users.insertOne({ a: 1 })",
          "db.users.find(); db.users.countDocuments({})")) {
        var refused = json(
            call2026(s, McpProtocol.TOOL_QUERY, queryArgs(session, mongoRw.id(), badQuery, null)));
        assertTrue(refused.at(POINTER_IS_ERROR).asBoolean(), "query must refuse: " + badQuery);
      }

      var roExec = json(call2026(
          s, McpProtocol.TOOL_EXECUTE, executeArgs(session, mongoRo.id(), "shop", updateAllStmt)));
      assertTrue(roExec.at(POINTER_IS_ERROR).asBoolean());

      var commitRes = json(call2026(s, McpProtocol.TOOL_COMMIT, connArgs(session, mongoRw.id())));
      assertTrue(commitRes.at(POINTER_IS_ERROR).asBoolean());
      assertTrue(
          commitRes.at(POINTER_TEXT).stringValue().contains("no transactions"),
          commitRes.toString());

      var rollbackRes =
          json(call2026(s, McpProtocol.TOOL_ROLLBACK, connArgs(session, mongoRw.id())));
      assertTrue(rollbackRes.at(POINTER_IS_ERROR).asBoolean());
      assertTrue(
          rollbackRes.at(POINTER_TEXT).stringValue().contains("no transactions"),
          rollbackRes.toString());

      assertTrue(rig.servers.calls.isEmpty(), "nothing sent before approval");
      assertTrue(s.agents.waitingRequests().isEmpty());

      // 2. list_objects (databases) -> waits for approval, nothing sent before Approve.
      var listDbsPending = json(call2026(s, TOOL_LIST_OBJECTS, connArgs(session, mongoRw.id())));
      int listDbsReq = listDbsPending.at(POINTER_REQUEST).intValue();
      assertTrue(rig.servers.calls.isEmpty(), "nothing connected or sent before approval");

      Script.run(
          "press role=button label=\"Agents\"\n" + OPENED + "press #approve-request-" + listDbsReq
              + "\nframe\n" + SETTLE_CONNECT,
          rig.app,
          rig.out);
      var listDbs = json(call2026(s, TOOL_AWAIT_APPROVAL, awaitArgs(session, listDbsReq)));
      assertFalse(listDbs.at(POINTER_IS_ERROR).asBoolean(), listDbs.toString());
      assertEquals(
          "shop", listDbs.at("/result/structuredContent/databases/0/name").stringValue());

      // 3. list_objects (collections) and describe (sampled fields + indexes, no foreignKeys).
      var listColls = json(call2026(
          s,
          TOOL_LIST_OBJECTS,
          "{\"session\":\"%s\",\"connection\":\"%s\",\"database\":\"shop\"}"
              .formatted(session, mongoRw.id())));
      int listCollsReq = listColls.at(POINTER_REQUEST).intValue();
      Script.run(AWAIT_FRAME, rig.app, rig.out);
      var collsOut = json(call2026(s, TOOL_AWAIT_APPROVAL, awaitArgs(session, listCollsReq)));
      assertEquals(
          "users", collsOut.at("/result/structuredContent/objects/0/name").stringValue());
      assertEquals(
          "collection", collsOut.at("/result/structuredContent/objects/0/kind").stringValue());

      var descCall = json(call2026(
          s,
          TOOL_DESCRIBE,
          "{\"session\":\"%s\",\"connection\":\"%s\",\"database\":\"shop\",\"table\":\"users\"}"
              .formatted(session, mongoRw.id())));
      int descReq = descCall.at(POINTER_REQUEST).intValue();
      Script.run(AWAIT_FRAME, rig.app, rig.out);
      var descOut = json(call2026(s, TOOL_AWAIT_APPROVAL, awaitArgs(session, descReq)));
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
          json(call2026(s, McpProtocol.TOOL_QUERY, queryArgs(session, mongoRw.id(), findStmt, 10)));
      int queryReq = queryCall.at(POINTER_REQUEST).intValue();
      Script.run(OPENED + "snap mongo-query-card\n", rig.app, rig.out);
      var queryTree = Files.readString(rig.out.resolve("mongo-query-card.tree.txt"));
      assertTrue(queryTree.contains("read-only session"), queryTree);
      assertTrue(queryTree.contains("Allow reads of this connection for this session"), queryTree);
      assertFalse(queryTree.contains("rolled back"), queryTree);

      Script.run(
          "press #grant-reads-" + queryReq + "\nframe\npress #approve-request-" + queryReq
              + "\nframe\n" + AWAIT_FRAME + AWAIT_FRAME,
          rig.app,
          rig.out);
      var queryOut = json(call2026(s, TOOL_AWAIT_APPROVAL, awaitArgs(session, queryReq)));
      assertFalse(queryOut.at(POINTER_IS_ERROR).asBoolean(), queryOut.toString());
      var qStructured = queryOut.at("/result/structuredContent");
      assertEquals(2, qStructured.get("rowCount").intValue());
      assertEquals(
          "5f1d7a3b9c1e4b2a8d6f0e12", qStructured.at("/documents/0/_id/$oid").stringValue());
      assertEquals("42.50", qStructured.at("/documents/0/total/$numberDecimal").stringValue());

      // Second query runs immediately under the session read grant without an approval card.
      var grantedCall = json(
          call2026(s, McpProtocol.TOOL_QUERY, queryArgs(session, mongoRw.id(), countStmt, 10)));
      int grantedReq = grantedCall.at(POINTER_REQUEST).intValue();
      assertTrue(s.agents.waitingRequests().isEmpty(), "read grant skips approval");
      Script.run(AWAIT_FRAME, rig.app, rig.out);
      var grantedOut = json(call2026(s, TOOL_AWAIT_APPROVAL, awaitArgs(session, grantedReq)));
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
              + "press #action-rows-%d-%d\nframe\nsnap mongo-grid\n"
                  .formatted(agentSession.number, findAction.number()),
          rig.app,
          rig.out);
      var gridTree = Files.readString(rig.out.resolve("mongo-grid.tree.txt"));
      assertTrue(gridTree.contains("Ada"), gridTree);

      // 5. execute with empty filter: card marks Commands.every warning and cannot be rolled back;
      // nothing is sent until Approve, and after execute there is still no open transaction.
      var execCall = json(call2026(
          s, McpProtocol.TOOL_EXECUTE, executeArgs(session, mongoRw.id(), "shop", updateAllStmt)));
      int execReq = execCall.at(POINTER_REQUEST).intValue();
      assertFalse(
          rig.servers.calls.stream().anyMatch(c -> c.contains(updateAllStmt)),
          "write must not be sent before approval");
      Script.run(OPENED + "snap mongo-exec-card\n", rig.app, rig.out);
      var execTree = Files.readString(rig.out.resolve("mongo-exec-card.tree.txt"));
      assertTrue(execTree.contains("cannot be rolled back"), execTree);
      assertTrue(execTree.contains("empty filter may affect every document"), execTree);

      Script.run(
          "press #approve-request-" + execReq + "\nframe\n" + AWAIT_FRAME + AWAIT_FRAME,
          rig.app,
          rig.out);
      var execOut = json(call2026(s, TOOL_AWAIT_APPROVAL, awaitArgs(session, execReq)));
      assertFalse(execOut.at(POINTER_IS_ERROR).asBoolean(), execOut.toString());
      assertEquals(2, execOut.at("/result/structuredContent/affectedRows").intValue());
      assertFalse(execOut.at("/result/structuredContent").has("transaction"));
      assertEquals(0, s.agents.openTransactionCount(), "MongoDB holds no open transactions");
      assertFalse(s.agents.hasTransactionAtStake());

      // 6. execute with pwd field: password is masked on the card, in action history, and in log.
      var secretCall = json(call2026(
          s, McpProtocol.TOOL_EXECUTE, executeArgs(session, mongoRw.id(), "shop", secretCmd)));
      int secretReq = secretCall.at(POINTER_REQUEST).intValue();
      Script.run(OPENED + "snap mongo-secret-card\n", rig.app, rig.out);
      var secretTree = Files.readString(rig.out.resolve("mongo-secret-card.tree.txt"));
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
    } finally {
      closeRig(rig);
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
    var rig = rig(dir, null, Settings.DEFAULT.withMcpServer(true).withMcpPort(41252), mongo);
    try {
      var s = rig.app.state();
      var session = openSession2026(s, "Claude Code");
      String sibling = "db.getSiblingDB('audit').log.insertOne({ a: 1 })";
      var call = json(
          call2026(s, McpProtocol.TOOL_EXECUTE, executeArgs(session, mongo.id(), "shop", sibling)));
      assertFalse(call.at(POINTER_IS_ERROR).asBoolean(), call.toString());
      Script.run(
          "press role=button label=\"Agents\"\n" + OPENED + "snap sibling-card\n",
          rig.app,
          rig.out);
      var tree = Files.readString(rig.out.resolve("sibling-card.tree.txt"));
      assertTrue(tree.contains("· audit"), tree);
      assertFalse(tree.contains("· shop"), tree);
    } finally {
      closeRig(rig);
    }
  }

  @Test
  void mongoDbCommitAndRollbackWithdrawWaitingRequestsBeforeAnswering(@TempDir Path dir)
      throws Exception {
    var mongo = mongoReadWrite();
    var rig = rig(dir, null, Settings.DEFAULT.withMcpServer(true).withMcpPort(41253), mongo);
    try {
      var s = rig.app.state();
      var session = openSession2026(s, "Claude Code");
      for (var tool : List.of(McpProtocol.TOOL_COMMIT, McpProtocol.TOOL_ROLLBACK)) {
        var call = json(call2026(
            s,
            McpProtocol.TOOL_EXECUTE,
            executeArgs(session, mongo.id(), "shop", "db.users.deleteOne({ _id: 1 })")));
        int req = call.at(POINTER_REQUEST).intValue();
        var answer = json(call2026(s, tool, connArgs(session, mongo.id())));
        assertTrue(answer.at(POINTER_TEXT).stringValue().contains("no transactions"));
        assertTrue(s.agents.waitingRequests().isEmpty(), tool);
        var withdrawn = json(call2026(s, TOOL_AWAIT_APPROVAL, awaitArgs(session, req)));
        assertTrue(
            withdrawn.at(POINTER_TEXT).stringValue().contains("withdrawn by " + tool),
            withdrawn.toString());
      }
      assertTrue(rig.servers.calls.isEmpty(), "nothing sent");
    } finally {
      closeRig(rig);
    }
  }

  @Test
  void aMongoDbWriteSettlesBeforeADisconnectClosesItsLane(@TempDir Path dir) throws Exception {
    var mongo = mongoReadWrite();
    var rig = rig(dir, null, Settings.DEFAULT.withMcpServer(true).withMcpPort(41254), mongo);
    try {
      var s = rig.app.state();
      rig.secrets.store(mongo.id(), "mongo-secret".toCharArray());
      String first = "db.users.insertOne({ _id: 4, name: 'Kay' })";
      String held = "db.users.insertOne({ _id: 5, name: 'Lin' })";
      rig.servers.statement(first, List.of(new Result.Count(1)));
      rig.servers.statement(held, List.of(new Result.Count(1)));
      var session = openSession2026(s, "Claude Code");
      approveExecute(rig, session, mongo.id(), "shop", first);

      String key = "run " + MONGO_HOST + " " + held;
      rig.servers.hold(key);
      var call = json(
          call2026(s, McpProtocol.TOOL_EXECUTE, executeArgs(session, mongo.id(), "shop", held)));
      approveWaiting(s, call.at(POINTER_REQUEST).intValue());
      assertTrue(rig.servers.awaitCall(key, Duration.ofSeconds(5)));
      s.catalog.disconnect(s, mongo.id());
      assertFalse(s.catalog.connected(mongo.id()));
      rig.servers.openAll();
      var out = awaitDone(rig, session, call);
      assertFalse(out.at(POINTER_IS_ERROR).asBoolean(), out.toString());
      assertEquals(1, out.at(POINTER_STRUCTURED + "/affectedRows").intValue());
    } finally {
      closeRig(rig);
    }
  }

  @Test
  void aMongoDbWriteWhoseReplyTheConnectionLostMayHaveTakenEffect(@TempDir Path dir)
      throws Exception {
    var mongo = mongoReadWrite();
    var rig = rig(dir, null, Settings.DEFAULT.withMcpServer(true).withMcpPort(41258), mongo);
    try {
      var s = rig.app.state();
      rig.secrets.store(mongo.id(), "mongo-secret".toCharArray());
      String bump = "db.users.updateOne({ _id: 1 }, { $inc: { visits: 1 } })";
      rig.servers.statement(
          bump, List.of(FakeServers.serverError(Failure.Kind.CONNECTION_LOST, "socket closed")));
      String first = "db.users.insertOne({ _id: 4, name: 'Kay' })";
      rig.servers.statement(first, List.of(new Result.Count(1)));
      var session = openSession2026(s, "Claude Code");
      approveExecute(rig, session, mongo.id(), "shop", first);
      var call = json(
          call2026(s, McpProtocol.TOOL_EXECUTE, executeArgs(session, mongo.id(), "shop", bump)));
      approveWaiting(s, call.at(POINTER_REQUEST).intValue());
      var out = awaitDone(rig, session, call);
      String text = out.at(POINTER_TEXT).stringValue();
      assertTrue(out.at(POINTER_IS_ERROR).asBoolean(), out.toString());
      assertTrue(text.contains("the connection was lost"), text);
      assertTrue(text.contains(AgentWrites.UNCERTAIN_ADVICE), text);
    } finally {
      closeRig(rig);
    }
  }

  @Test
  void aMongoDbWriteAsItsSessionEndsAnswersItsOwnOutcomeOrThatItIsUnknown(@TempDir Path dir)
      throws Exception {
    var mongo = mongoReadWrite();
    var rig = rig(dir, null, Settings.DEFAULT.withMcpServer(true).withMcpPort(41255), mongo);
    try {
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
      approveExecute(rig, session, mongo.id(), "shop", first);
      var settled = heldWriteAsSessionEnds(rig, session, mongo.id(), settles);
      rig.servers.openAll();
      pumpUntil(rig.app, settled.outcome::isDone);
      var settledOut = settled.outcome.get();
      assertFalse(settledOut.isError(), settledOut.text());
      assertEquals(1, settledOut.structured().get("affectedRows").intValue());

      // One the teardown gives up is neither OK nor cancelled: whether it took effect is unknown.
      var other = openSession2026(s, "Claude Code");
      approveExecute(rig, other, mongo.id(), "shop", first);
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
    } finally {
      closeRig(rig);
    }
  }

  @Test
  void aMongoDbWriteAfterADisconnectAnswersItsOwnOutcomeAsItsSessionEnds(@TempDir Path dir)
      throws Exception {
    var mongo = mongoReadWrite();
    var rig = rig(dir, null, Settings.DEFAULT.withMcpServer(true).withMcpPort(41258), mongo);
    try {
      var s = rig.app.state();
      rig.secrets.store(mongo.id(), "mongo-secret".toCharArray());
      String first = "db.users.insertOne({ _id: 4, name: 'Kay' })";
      String held = "db.users.insertOne({ _id: 5, name: 'Lin' })";
      rig.servers.statement(first, List.of(new Result.Count(1)));
      rig.servers.statement(held, List.of(new Result.Count(1)));
      var session = openSession2026(s, "Claude Code");
      approveExecute(rig, session, mongo.id(), "shop", first);
      // The disconnect takes the write session away while the write settles.
      var request = heldWriteAsSessionEnds(
          rig, session, mongo.id(), held, () -> s.catalog.disconnect(s, mongo.id()));
      rig.servers.openAll();
      pumpUntil(rig.app, request.outcome::isDone);
      var out = request.outcome.get();
      assertFalse(out.isError(), out.text());
      assertEquals(1, out.structured().get("affectedRows").intValue());
    } finally {
      closeRig(rig);
    }
  }

  @Test
  void aMongoDbWriteStoppedAtItsDeadlineSaysWhetherItTookEffectIsUnknown(@TempDir Path dir)
      throws Exception {
    var mongo = mongoReadWrite();
    var rig = rig(dir, null, Settings.DEFAULT.withMcpServer(true).withMcpPort(41259), mongo);
    try {
      var s = rig.app.state();
      s.agents.queryTimeout = Duration.ofSeconds(2);
      rig.secrets.store(mongo.id(), "mongo-secret".toCharArray());
      String first = "db.users.insertOne({ _id: 4, name: 'Kay' })";
      String held = "db.users.insertOne({ _id: 5, name: 'Lin' })";
      rig.servers.statement(first, List.of(new Result.Count(1)));
      rig.servers.statement(held, List.of(new Result.Count(1)));
      var session = openSession2026(s, "Claude Code");
      approveExecute(rig, session, mongo.id(), "shop", first);
      String key = "run " + MONGO_HOST + " " + held;
      rig.servers.hold(key);
      var call = json(
          call2026(s, McpProtocol.TOOL_EXECUTE, executeArgs(session, mongo.id(), "shop", held)));
      approveWaiting(s, call.at(POINTER_REQUEST).intValue());
      assertTrue(rig.servers.awaitCall(key, Duration.ofSeconds(5)));
      Script.run("advance 3\nframe\n" + AWAIT_FRAME, rig.app, rig.out);
      var out = awaitDone(rig, session, call);
      String text = out.at(POINTER_TEXT).stringValue();
      assertTrue(out.at(POINTER_IS_ERROR).asBoolean(), out.toString());
      assertTrue(text.contains("timed out"), text);
      assertTrue(text.contains("unknown"), text);
      assertTrue(text.contains("Do not repeat"), text);
      rig.servers.openAll();
    } finally {
      closeRig(rig);
    }
  }

  // Approves a write held at the server, then ends its session while it runs.
  private static Agents.AgentRequest heldWriteAsSessionEnds(
      Rig rig, String session, UUID connectionId, String statement) throws Exception {
    return heldWriteAsSessionEnds(rig, session, connectionId, statement, () -> {});
  }

  private static Agents.AgentRequest heldWriteAsSessionEnds(
      Rig rig, String session, UUID connectionId, String statement, Runnable beforeEnd)
      throws Exception {
    var s = rig.app.state();
    String key = "run " + MONGO_HOST + " " + statement;
    rig.servers.hold(key);
    var call = json(call2026(
        s, McpProtocol.TOOL_EXECUTE, executeArgs(session, connectionId, "shop", statement)));
    int number = call.at(POINTER_REQUEST).intValue();
    var request = s.agents.sessions().stream()
        .map(each -> each.requests.get(number))
        .filter(r -> r != null && r.statement.equals(statement))
        .findFirst()
        .orElseThrow();
    approveWaiting(s, number);
    assertTrue(rig.servers.awaitCall(key, Duration.ofSeconds(5)));
    beforeEnd.run();
    call2026(s, "end_session", "{\"session\":\"%s\"}".formatted(session));
    assertFalse(request.outcome.isDone(), "the write answers, not the session's end");
    return request;
  }

  @Test
  void aRepeatNoticeNamesOnlyAStatementOfTheSameDatabase(@TempDir Path dir) throws Exception {
    var mongo = mongoReadWrite();
    var rig = rig(dir, null, Settings.DEFAULT.withMcpServer(true).withMcpPort(41256), mongo);
    try {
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
      approveExecute(rig, session, mongo.id(), "shop", audit);
      var call = json(
          call2026(s, McpProtocol.TOOL_EXECUTE, executeArgs(session, mongo.id(), "shop", other)));
      int req = call.at(POINTER_REQUEST).intValue();
      Script.run(OPENED + "snap other-card\n", rig.app, rig.out);
      var tree = Files.readString(rig.out.resolve("other-card.tree.txt"));
      assertTrue(tree.contains("· other"), tree);
      assertFalse(tree.contains("repeat-notice-" + req), tree);
      assertFalse(tree.contains("Same statement ran"), tree);
    } finally {
      closeRig(rig);
    }
  }

  @Test
  void aPasswordTheCommandDroppedStaysOutOfTheCard(@TempDir Path dir) throws Exception {
    var mongo = mongoReadWrite();
    var rig = rig(dir, null, Settings.DEFAULT.withMcpServer(true).withMcpPort(41257), mongo);
    try {
      var s = rig.app.state();
      for (var text : List.of(
          "db.c.insertOne({ x: { pwd: 's3cret' }, x: 1 })",
          "db.c.insertOne({ x: { 'pwd': 's3cret' }, x: 1 })",
          "db.c.insertOne({ x: { 'p\\x77d': 's3cret' }, x: 1 })",
          "db.c.insertOne({ x: { \"p\\u0077d\": 's3cret' }, x: 1 })",
          "db.c.insertOne({ x: { pwd: 's3cret' }",
          "db.c.updateOne({}, [{ $replaceWith: { $setField: { field: 'pwd', input: '$$ROOT',"
              + " value: 's3cret' } } }])")) {
        var masked = AgentQueries.maskStatement(
            s, mongo.id(), Provider.MONGODB, text, AgentQueries.parsed(Provider.MONGODB, text));
        assertFalse(masked.contains("s3cret"), text + " -> " + masked);
      }
      String plain = "db.c.insertOne({ password: 1 })";
      assertEquals(
          plain,
          AgentQueries.maskStatement(
              s,
              mongo.id(),
              Provider.MONGODB,
              plain,
              AgentQueries.parsed(Provider.MONGODB, plain)));
    } finally {
      closeRig(rig);
    }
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
