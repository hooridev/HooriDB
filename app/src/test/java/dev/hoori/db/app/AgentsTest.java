package dev.hoori.db.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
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
import dev.hoori.db.core.driver.Driver;
import dev.hoori.db.core.driver.DriverStore;
import dev.hoori.db.core.execution.Failure;
import dev.hoori.db.core.execution.Result;
import dev.hoori.db.core.log.Purpose;
import dev.hoori.db.core.mcp.AgentQuery;
import dev.hoori.db.core.mcp.McpProtocol;
import dev.hoori.db.core.mcp.McpResponse;
import dev.hoori.db.core.mcp.McpServer;
import dev.hoori.db.core.mcp.TokenStore;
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

      // MongoDB, hidden connection, and invalid args fail before any approval card is created.
      var mongoRes = json(call2026(s, TOOL_LIST_OBJECTS, connArgs(session1, mongo.id())));
      assertTrue(mongoRes.at(POINTER_IS_ERROR).asBoolean());
      assertTrue(mongoRes.at(POINTER_TEXT).stringValue().contains("not supported yet"));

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
      assertEquals(2, activeSession.actions.size());
      int queryActionNum = activeSession.actions.getFirst().number;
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
      assertTrue(agentSession.actions.size() >= 22);
      long kept = agentSession.actions.stream().filter(a -> a.rowsData != null).count();
      assertEquals(Agents.MAX_KEPT_ROW_RESULTS, kept, "only last 20 row results stay in memory");
      assertTrue(agentSession.actions.get(0).rowsData == null, "oldest row result must be evicted");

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
      assertEquals("Timed out", agentSession.actions.getLast().outcome);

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
