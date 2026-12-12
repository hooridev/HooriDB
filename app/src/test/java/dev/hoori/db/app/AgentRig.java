package dev.hoori.db.app;

import static dev.hoori.db.app.AgentCalls.POINTER_IS_ERROR;
import static dev.hoori.db.app.AgentCalls.POINTER_REQUEST;
import static dev.hoori.db.app.AgentCalls.POINTER_STATUS;
import static dev.hoori.db.app.AgentCalls.awaitArgs;
import static dev.hoori.db.app.AgentCalls.call;
import static dev.hoori.db.app.AgentCalls.executeArgs;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import dev.hoori.db.core.driver.Driver;
import dev.hoori.db.core.driver.DriverStore;
import dev.hoori.db.core.mcp.McpProtocol;
import dev.hoori.db.core.mcp.McpServer;
import dev.hoori.db.core.secret.Keyring;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import tools.jackson.databind.JsonNode;

/** A desktop with isolated storage, simulated database servers and an optional MCP listener. */
final class AgentRig implements AutoCloseable {
  final App<State> app;
  final FakeServers servers;
  final ConnectionsTest.Secrets secrets;
  final MutableClock clock;
  final Path config;
  final Path out;

  static final String OPENED = "frame\nadvance 1\nframe\n";
  static final String SHOP_PG = "shop-pg";
  static final String AWAIT_FRAME = "await\nframe\n";

  static final String SETTLE_CONNECT =
      "await\nframe\nawait\nframe\nawait\nframe\nawait\nframe\nawait\nframe\n";

  static final String PG_HOST = "pg.agents.internal";
  static final String MARIA_HOST = "maria.agents.internal";
  static final String MONGO_HOST = "mongo.agents.internal";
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
  static final String MARIA_CATALOG = """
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

  static final class MutableClock extends Clock {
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

  static ConnectionProfile postgres(AgentAccess access) {
    return ConnectionProfile.of(Provider.POSTGRESQL)
        .withName(SHOP_PG)
        .withHost(PG_HOST)
        .withDatabase("shop")
        .withUser("secret_pg_user")
        .withAgentAccess(access);
  }

  AgentRig(Path dir, ConnectionProfile... profiles) throws Exception {
    this(dir, null, profiles);
  }

  AgentRig(Path dir, McpServer.Starter starter, ConnectionProfile... profiles) throws Exception {
    config = Files.createDirectories(dir.resolve("config"));
    out = dir.resolve("out");
    var repo = new FakeDrivers(Files.createDirectories(dir.resolve("repository"))).publishAll();
    var driverDir = dir.resolve("drivers");
    var store = new DriverStore(driverDir, repo);
    for (var provider :
        Arrays.stream(profiles).map(ConnectionProfile::provider).distinct().toList()) {
      store.download(Driver.of(provider), FakeDrivers.VERSION, DriverStore.Progress.NONE);
    }
    secrets = new ConnectionsTest.Secrets();
    servers = new FakeServers()
        .serve(PG_HOST, Provider.POSTGRESQL, "16.4", PG_CATALOG)
        .serve(MARIA_HOST, Provider.MARIADB, "11.4.2-MariaDB", MARIA_CATALOG)
        .serve("mysql.internal", Provider.MYSQL, "8.4.0", MARIA_CATALOG)
        .serve(MONGO_HOST, Provider.MONGODB, "8.0.0", "shop\n  users\n    _id: ObjectId\n");
    new WorkspaceStore(config).save(new Workspace(List.of(profiles)));
    new SettingsStore(config).save(Settings.DEFAULT.withMcpServer(true));
    app = HooriDb.create(
        config,
        new Services(
            () -> new Keyring.Available(secrets),
            repo.drivers(driverDir),
            Tester.SERVER,
            servers,
            null,
            starter),
        HooriDb.version());
    clock = new MutableClock(Instant.parse("2026-06-01T12:00:00Z"));
    app.state().agents.clock = clock;
    app.state().start();
    Script.run("size 1200 760\nframe\nawait\nframe\nawait\nframe\n", app, out);
    assertTrue(app.state().agents.running(), "MCP server should be running");
  }

  String openAgents() throws IOException {
    return tree(OPENED + "press role=button label=\"Agents\"\n" + OPENED);
  }

  String tree(String steps) throws IOException {
    Script.run(steps, app, out);
    return app.tree().dump();
  }

  @Override
  public void close() throws IOException {
    servers.openAll();
    secrets.release();
    shutdown(app);
  }

  static void shutdown(App<State> app) throws IOException {
    var s = app.state();
    try {
      s.agents.stop(s);
      app.await(Duration.ofSeconds(10));
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IOException("Interrupted waiting for the agent server to stop", interrupted);
    } finally {
      s.catalog.closeAll(s);
      if (s.drivers != null) s.drivers.close();
    }
  }

  JsonNode approveExecute(String session, UUID connectionId, String database, String sql)
      throws Exception {
    var s = app.state();
    var reply =
        call(s, McpProtocol.TOOL_EXECUTE, executeArgs(session, connectionId, database, sql));
    assertFalse(reply.at(POINTER_IS_ERROR).asBoolean(), reply.toString());
    var outcome = approve(session, reply);
    assertFalse(outcome.at(POINTER_IS_ERROR).asBoolean(), outcome.toString());
    return outcome;
  }

  JsonNode approve(String session, JsonNode reply) throws Exception {
    var s = app.state();
    int req = reply.at(POINTER_REQUEST).intValue();
    boolean alreadyOpen = s.tabs.groups().stream()
        .flatMap(g -> g.tabs().stream())
        .anyMatch(AgentsTab.class::isInstance);
    String openCmd = alreadyOpen ? OPENED : "press role=button label=\"Agents\"\n" + OPENED;
    Script.run(
        openCmd + "press #approve-request-" + req + "\nframe\n" + SETTLE_CONNECT + AWAIT_FRAME,
        app,
        out);
    return awaitDone(session, reply);
  }

  JsonNode awaitDone(String session, JsonNode initial) throws InterruptedException {
    return awaitDone(app, session, initial);
  }

  static JsonNode awaitDone(App<State> app, String session, JsonNode initial)
      throws InterruptedException {
    var s = app.state();
    var initStatus = initial.at(POINTER_STATUS);
    if (!initStatus.isString() || !"pending".equals(initStatus.stringValue())) {
      return initial;
    }
    int req = initial.at(POINTER_REQUEST).intValue();
    var holder = new AtomicReference<JsonNode>();
    pumpUntil(app, () -> {
      var res = call(s, McpProtocol.TOOL_AWAIT_APPROVAL, awaitArgs(session, req));
      var st = res.at(POINTER_STATUS);
      if (!st.isString() || !"pending".equals(st.stringValue())) {
        holder.set(res);
        return true;
      }
      return false;
    });
    return holder.get();
  }

  static void pumpUntil(App<State> app, BooleanSupplier condition) throws InterruptedException {
    var wake = new Semaphore(0);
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

  int firstRun(String sql) {
    return links(sql).getFirst();
  }

  int lastRun(String sql) {
    return links(sql).getLast();
  }

  private List<Integer> links(String sql) {
    String suffix = " run " + PG_HOST + " " + sql;
    var ids = servers.linked.stream()
        .filter(e -> e.endsWith(suffix))
        .map(e -> Integer.parseInt(e.substring(0, e.indexOf(' '))))
        .toList();
    assertFalse(ids.isEmpty(), "no run for " + sql + " in " + servers.linked);
    return ids;
  }
}
