package dev.hoori.db.app;

import static dev.hoori.db.app.FakeSecrets.PASSWORD;
import static dev.hoori.db.app.TreeText.row;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.rethinkj.ui.App;
import com.rethinkj.ui.Script;
import dev.hoori.db.core.Await;
import dev.hoori.db.core.TestServer;
import dev.hoori.db.core.connection.ConnectionProfile;
import dev.hoori.db.core.connection.ConsoleStore;
import dev.hoori.db.core.connection.HistoryStore;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.connection.Workspace;
import dev.hoori.db.core.connection.WorkspaceStore;
import dev.hoori.db.core.driver.DriverException;
import dev.hoori.db.core.secret.Keyring;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

/** Creates independent desktop sessions or restarts them with the same temporary workspace. */
final class CatalogRig implements AutoCloseable {

  static final String PG = "pg.example.com";
  static final String MARIA = "maria.example.com";
  static final String MYSQL = "mysql.example.com";

  static final String PG_OUTLINE = """
      shop
        public
          customers
            *id: integer
            name: text
            email: character varying(255)
          orders
            *id: bigint
            customer_id: integer
            placed_at: timestamp with time zone
            total: numeric(12,2)
          @order_totals
            customer_id: integer
            total: numeric
        sales
          invoices
            *id: integer
            amount: numeric(12,2)
        ~information_schema
          @columns
            table_name: name
        ~pg_catalog
          pg_class
            oid: oid
        ~pg_toast
      analytics
        tracking
          events
            *id: bigint
            kind: text
      postgres
        reports
      ~template0
      ~template1
      """;

  static final String MARIA_OUTLINE = """
      inventory
        items
          *id: int(11)
          sku: varchar(32)
          name: varchar(200)
        stock
          *item_id: int(11)
          *warehouse: varchar(8)
          quantity: int(11)
        @low_stock
          item_id: int(11)
      ~information_schema
      ~mysql
      ~performance_schema
      """;

  static final String MYSQL_OUTLINE = """
      legacy
        accounts
          *id: int
          login: varchar(64)
      ~mysql
      ~sys
      """;

  static final String FK_OUTLINE = """
      shop
        public
          customers
            *id: integer
            name: text
          orders
            *id: bigint
            customer_id: integer > customers.id on delete cascade
            parent_id: bigint > orders.id on update set null
            region_a: integer > region_fk: billing.regions.a on delete restrict
            region_b: integer > region_fk: billing.regions.b
            total: numeric(12,2)
          order_items
            *order_id: bigint > orders.id on delete cascade
            *line: integer
          @order_totals
            customer_id: integer
            total: numeric
        billing
          regions
            *a: integer
            *b: integer
      """;

  static final String INDEX_OUTLINE = """
      shop
        public
          customers
            *id: integer
            email: text
            #customers_email_uidx (email) unique
            #customers_pkey (id) primary
          orders
            *id: bigint
            customer_id: integer > customers.id on delete cascade
            placed_at: timestamp
            code: text
            #orders_customer_placed_idx (customer_id, placed_at)
            #orders_code_expr_idx (lower(code)) unique
            #orders_pkey (id) primary
          notes
            body: text
      """;

  static final String MONGO_INDEX_OUTLINE = """
      hoori
        orders
          *_id: objectId
          customer: int
          total: decimal
          expiresAt: date
          #customer_1_total_-1 (customer: 1, total: -1) | partial
          #expiresAt_1 (expiresAt: 1) | TTL 3600 s
          #_id_ (_id: 1) primary
        customers
          *_id: objectId
          name: string
          email: string
          tags: array
          #email_1 (email: 1) unique | sparse
          #name_text_tags_text (name: text, tags: text)
          #_id_ (_id: 1) primary
        @paid_orders
          _id: objectId
          total: decimal
      """;

  private final Path dir;

  final FakeSecrets secrets = new FakeSecrets();
  final FakeServers servers = new FakeServers()
      .serve(PG, Provider.POSTGRESQL, "16.4", PG_OUTLINE)
      .serve(MARIA, Provider.MARIADB, "11.4.2-MariaDB", MARIA_OUTLINE)
      .serve(MYSQL, Provider.MYSQL, "8.4.3", MYSQL_OUTLINE);
  final FakeDrivers repository;
  final List<App<State>> apps = new ArrayList<>();
  Updater updater; // what the next app updates itself with, or null for none
  String version = HooriDb.version(); // the version the next app runs as

  static final ConnectionProfile SHOP = ConnectionProfile.of(Provider.POSTGRESQL)
      .withName("shop-prod")
      .withHost(PG)
      .withDatabase("shop")
      .withUser("shop_app");
  static final ConnectionProfile INVENTORY = ConnectionProfile.of(Provider.MARIADB)
      .withName("inventory")
      .withHost(MARIA)
      .withUser("inv");
  static final ConnectionProfile LEGACY =
      ConnectionProfile.of(Provider.MYSQL).withName("legacy").withHost(MYSQL).withUser("app");

  CatalogRig(Path dir) throws Exception {
    this.dir = dir;
    repository = new FakeDrivers(Files.createDirectories(dir.resolve("repository"))).publishAll();
  }

  @Override
  public void close() throws IOException {
    servers.openAll();
    secrets.release();
    try {
      settled();
    } finally {
      for (var app : apps) {
        app.state().catalog.closeAll(app.state());
        app.state().drivers.close();
      }
    }
  }

  /** Install the selected drivers without preloading them into an app. */
  void downloaded(ConnectionProfile... profiles) throws DriverException {
    repository.install(dir.resolve("drivers"), profiles);
  }

  /** The app with these connections, the made-up servers and the keyring in memory. */
  App<State> app(ConnectionProfile... profiles) throws IOException {
    return app(servers, () -> new Keyring.Available(secrets), profiles);
  }

  /** The app with these connections, servers and way of finding the keyring. */
  App<State> app(Servers servers, Callable<Keyring> keyring, ConnectionProfile... profiles)
      throws IOException {
    fresh();
    return again(servers, keyring, profiles);
  }

  /** The app with this workspace, the made-up servers and the keyring in memory. */
  App<State> app(Workspace workspace) throws IOException {
    fresh();
    new WorkspaceStore(dir.resolve("config")).save(workspace);
    return start(servers, () -> new Keyring.Available(secrets));
  }

  /** The app started again with what the apps before it saved, once they are done. */
  App<State> restarted() throws IOException {
    settled();
    return start(servers, () -> new Keyring.Available(secrets));
  }

  // A start of its own: what an app before it kept of its consoles is not restored.
  private void fresh() throws IOException {
    settled();
    Files.deleteIfExists(dir.resolve("config").resolve(ConsoleStore.FILE));
    Files.deleteIfExists(dir.resolve("config").resolve(HistoryStore.FILE));
  }

  private void settled() throws IOException {
    try {
      for (var earlier : apps) {
        earlier.await(Duration.ofSeconds(10));
      }
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
      throw new InterruptedIOException();
    }
  }

  /** The app started again with these connections, and the consoles and history kept before. */
  App<State> again(ConnectionProfile... profiles) throws IOException {
    return again(servers, () -> new Keyring.Available(secrets), profiles);
  }

  private App<State> again(
      Servers servers, Callable<Keyring> keyring, ConnectionProfile... profiles)
      throws IOException {
    new WorkspaceStore(dir.resolve("config")).save(new Workspace(List.of(profiles)));
    return start(servers, keyring);
  }

  private App<State> start(Servers servers, Callable<Keyring> keyring) {
    var app = HooriDb.app(
        dir.resolve("config"),
        keyring,
        repository.drivers(dir.resolve("drivers")),
        Tester.SERVER,
        servers,
        updater,
        version);
    app.state().zone = ZONE;
    apps.add(app);
    return app;
  }

  /** The zone in which moments show, whatever the machine's: an hour from UTC, two in summer. */
  static final ZoneId ZONE = ZoneId.of("Europe/Berlin");

  static final String START = """
      size 1200 760
      frame
      await
      frame
      await
      frame
      advance 1
      frame
      """;

  /** Lets in what the work delivers, and what that starts, several times over. */
  static final String SETTLE = "await\nframe\n".repeat(6) + "advance 1\nframe\n";

  /** Selects the row and opens it. */
  static String open(String label) {
    return "press role=treeitem label=\"" + label + "\"\nkey ArrowRight\nframe\n";
  }

  static String menu(String row, String... path) {
    return "press role=treeitem label=\"" + row + "\" right\nframe\nadvance 1\nframe\n"
        + menuPath(path);
  }

  static String menuPath(String... path) {
    var script = new StringBuilder();
    for (String item : path) {
      script
          .append("press role=menuitem label=\"")
          .append(item)
          .append("\"\nframe\nadvance 1\nframe\n");
    }
    return script.toString();
  }

  void run(App<State> app, String script) throws IOException {
    Script.run(script, app, dir.resolve("out"));
  }

  /** Save only the main window's text trees at snapshots after a frame. */
  void trees(App<State> app, String script) throws IOException {
    TreeText.run(script, app, dir.resolve("out"));
  }

  /** Inspect the last frame in the main window without rendering or writing an image. */
  String view(App<State> app, String script) throws IOException {
    run(app, script);
    return app.tree().dump();
  }

  String tree(String snap) throws IOException {
    return Files.readString(dir.resolve("out").resolve(snap + ".tree.txt"));
  }

  void noPassword() throws IOException {
    try (Stream<Path> files = Files.list(dir.resolve("out"))) {
      for (var file : files.filter(f -> f.toString().endsWith(".tree.txt")).toList()) {
        assertFalse(Files.readString(file).contains(PASSWORD), file.toString());
      }
    }
  }

  static void eventually(BooleanSupplier condition) throws InterruptedException {
    Await.until(
        Duration.ofSeconds(5),
        "the application condition",
        condition::getAsBoolean,
        Boolean.TRUE::equals);
  }

  /** Load the drivers and remember the passwords used by the fake servers. */
  void ready(App<State> app, ConnectionProfile... profiles) throws DriverException {
    load(app, profiles);
    for (var profile : profiles) {
      app.state().rememberPassword(profile.id(), PASSWORD.toCharArray());
    }
  }

  /** Show the test repository in the UI and connect with the real server's driver. */
  App<State> app(TestServer server, ConnectionProfile profile) throws DriverException, IOException {
    Servers real =
        (p, password, _, timeout) -> Servers.SERVER.open(p, password, server.driver(), timeout);
    var app = app(real, () -> new Keyring.Available(secrets), profile);
    load(app, profile);
    app.state().rememberPassword(profile.id(), TestServer.password());
    return app;
  }

  private void load(App<State> app, ConnectionProfile... profiles) throws DriverException {
    var drivers = app.state().drivers;
    for (var driver : repository.install(dir.resolve("drivers"), profiles)) {
      drivers.recommend(driver, FakeDrivers.VERSION);
      drivers.load(app, driver, FakeDrivers.VERSION, _ -> {}, _ -> {});
    }
  }

  App<State> connectedH2(String database) throws Exception {
    var profile = ConnectionProfile.of(Provider.H2).withHost("mem:" + database).withName("local");
    Servers real = (p, password, driver, timeout) ->
        Servers.SERVER.open(p, password, TestServer.driver(Provider.H2), timeout);
    var app = app(real, () -> new Keyring.Available(secrets), profile);
    ready(app, profile);
    run(app, START + open("local") + SETTLE);
    return app;
  }
}
