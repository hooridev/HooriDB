package dev.hoori.db.app;

import static dev.hoori.db.app.CatalogRig.SETTLE;
import static dev.hoori.db.app.CatalogRig.menu;
import static dev.hoori.db.app.CatalogRig.open;
import static dev.hoori.db.app.ConsoleEditorTest.COMPLETE;
import static dev.hoori.db.app.ConsoleHistoryTest.CLEAR;
import static dev.hoori.db.app.ConsoleHistoryTest.HISTORY;
import static dev.hoori.db.app.ConsoleRig.RUN;
import static dev.hoori.db.app.ConsoleRig.RUN_ALL;
import static dev.hoori.db.app.ConsoleRig.type;
import static dev.hoori.db.app.ConsoleTransactions.MANUAL;
import static dev.hoori.db.app.DriversTest.OPEN_DRIVERS;
import static dev.hoori.db.app.FakeSecrets.PASSWORD;
import static dev.hoori.db.app.FakeServers.session;
import static dev.hoori.db.app.FoldersTest.SHOWN;
import static dev.hoori.db.app.FoldersTest.folder;
import static dev.hoori.db.app.PaletteTest.GO_TO;
import static dev.hoori.db.app.PaletteTest.PALETTE;
import static dev.hoori.db.app.TableRig.scroll;
import static dev.hoori.db.app.TableRig.table;

import com.rethinkj.ui.App;
import com.rethinkj.ui.render.Png;
import dev.hoori.db.core.catalog.Database;
import dev.hoori.db.core.catalog.Routine;
import dev.hoori.db.core.catalog.Schema;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.connection.Color;
import dev.hoori.db.core.connection.ConnectionProfile;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.connection.Tls;
import dev.hoori.db.core.connection.Workspace;
import dev.hoori.db.core.data.Field;
import dev.hoori.db.core.definition.Item;
import dev.hoori.db.core.definition.Listed;
import dev.hoori.db.core.definition.Reference;
import dev.hoori.db.core.definition.References;
import dev.hoori.db.core.document.Bson;
import dev.hoori.db.core.document.Document;
import dev.hoori.db.core.driver.Driver;
import dev.hoori.db.core.driver.DriverStore;
import dev.hoori.db.core.execution.Failure;
import dev.hoori.db.core.execution.Result;
import dev.hoori.db.core.find.Found;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.text.Normalizer;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.OptionalLong;
import java.util.Random;
import java.util.jar.JarEntry;
import java.util.jar.JarInputStream;
import java.util.jar.JarOutputStream;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The screenshots of the website, each in the dark and the light theme, into {@code
 * docs/public/shots}, and the app's icon into {@code docs/public/logo.png}. Only with {@code
 * -Dshots}:
 *
 * <pre>
 * mvn -pl app -am verify -Dshots -Dtest=DocsShotsTest -Dsurefire.failIfNoSpecifiedTests=false
 * bun --cwd=docs run shots
 * </pre>
 */
@EnabledIfSystemProperty(named = "shots", matches = ".*")
class DocsShotsTest {

  static final Path DOCS = Path.of(System.getProperty("basedir", ""))
      .toAbsolutePath()
      .getParent()
      .resolve("docs/public");

  static final String PROD = "shop-db.example.com";
  static final String STAGING = "shop-db.staging.example.com";
  static final String LOCAL = "localhost";
  static final String ANALYTICS = "analytics.example.com";
  static final String CRM = "crm.example.com";

  static final ConnectionProfile SHOP = ConnectionProfile.of(Provider.POSTGRESQL)
      .withName("shop-prod")
      .withHost(PROD)
      .withDatabase("shop")
      .withUser("shop_app")
      .withTls(Tls.VERIFIED)
      .withColor(Color.RED);
  static final ConnectionProfile SHOP_STAGING = ConnectionProfile.of(Provider.POSTGRESQL)
      .withName("shop-staging")
      .withHost(STAGING)
      .withDatabase("shop")
      .withUser("shop_app")
      .withColor(Color.AMBER);
  static final ConnectionProfile SHOP_LOCAL = ConnectionProfile.of(Provider.POSTGRESQL)
      .withName("shop-local")
      .withHost(LOCAL)
      .withDatabase("shop")
      .withUser("postgres")
      .withColor(Color.GREEN);
  static final ConnectionProfile STATS = ConnectionProfile.of(Provider.MYSQL)
      .withName("analytics")
      .withHost(ANALYTICS)
      .withUser("analyst")
      .withColor(Color.VIOLET);
  static final ConnectionProfile STATS_STAGING = ConnectionProfile.of(Provider.MYSQL)
      .withName("analytics-staging")
      .withHost("analytics.staging.example.com")
      .withUser("analyst")
      .withColor(Color.AMBER);
  static final ConnectionProfile CRM_LOCAL = ConnectionProfile.of(Provider.MARIADB)
      .withName("crm-dev")
      .withHost("127.0.0.1")
      .withUser("root");
  static final ConnectionProfile CRM_DB = ConnectionProfile.of(Provider.MARIADB)
      .withName("legacy-crm")
      .withHost(CRM)
      .withUser("crm")
      .withColor(Color.ORANGE);

  static final String SHOP_OUTLINE = """
      shop
        public
          customers
            *id: integer
            email: character varying(255)
            first_name: text
            last_name: text
            country: character(2)
            created_at: timestamp with time zone
            newsletter: boolean
          inventory
            *product_id: integer
            *warehouse: text
            quantity: integer
            updated_at: timestamp with time zone
          order_items
            *order_id: bigint
            *line: integer
            product_id: integer
            quantity: integer
            unit_price: numeric(10,2)
          orders
            *id: bigint
            customer_id: integer
            status: text
            placed_at: timestamp with time zone
            shipped_at: timestamp with time zone
            total: numeric(12,2)
            currency: character(3)
          products
            *id: integer
            name: text
            attributes: jsonb
            price: numeric(10,2)
            sku: character varying(32)
            active: boolean
          @order_totals
            customer_id: integer
            orders: bigint
            total: numeric
        billing
          invoices
            *id: bigint
            order_id: bigint
            issued_at: timestamp with time zone
            amount: numeric(12,2)
          payments
            *id: bigint
            invoice_id: bigint
            method: text
            amount: numeric(12,2)
        ~information_schema
          @columns
            table_name: name
        ~pg_catalog
          pg_class
            oid: oid
      postgres
        public
      ~template0
      ~template1
      """;

  static final String STATS_OUTLINE = """
      analytics
        daily_revenue
          *day: date
          orders: int
          revenue: decimal(14,2)
        events
          *id: bigint
          kind: varchar(32)
          at: datetime
        sessions
          *id: bigint
          started_at: datetime
      ~information_schema
      ~mysql
      ~performance_schema
      ~sys
      """;

  static final String CRM_OUTLINE = """
      crm
        accounts
          *id: int(11)
          name: varchar(200)
        contacts
          *id: int(11)
          account_id: int(11)
          email: varchar(255)
        deals
          *id: int(11)
          stage: varchar(32)
      ~information_schema
      ~mysql
      ~performance_schema
      """;

  @TempDir
  Path dir;

  @AutoClose
  private CatalogRig c;

  FakeServers servers;

  @BeforeEach
  void setUp() throws Exception {
    c = new CatalogRig(dir);
    c.version = "0.1.0";
    servers = c.servers
        .serve(PROD, Provider.POSTGRESQL, "17.2", SHOP_OUTLINE)
        .serve(STAGING, Provider.POSTGRESQL, "17.2", SHOP_OUTLINE)
        .serve(LOCAL, Provider.POSTGRESQL, "17.2", SHOP_OUTLINE)
        .serve(ANALYTICS, Provider.MYSQL, "8.4.3", STATS_OUTLINE)
        .serve(CRM, Provider.MARIADB, "10.11.9-MariaDB", CRM_OUTLINE)
        .values(PROD + "/shop.public.orders", rows(48_213, DocsShotsTest::order))
        .values(PROD + "/shop.public.customers", rows(12_408, DocsShotsTest::customer))
        .values(PROD + "/shop.public.products", rows(1_240, DocsShotsTest::product))
        .statement(REVENUE, List.of(revenue()))
        .statement(PENDING, List.of(rows("pending: bigint", List.of(List.of(37L)))))
        .statement(TYPO, List.of(typo()))
        .statement(RESERVE, List.of(new Result.Count(1)))
        .statement(TOP, List.of(top()))
        .statement(BY_STATUS, List.of(FakeServers.made(5, "status: text", "count: bigint")))
        .statement(OF_CUSTOMER, List.of(FakeServers.made(12, "id: bigint", "total: numeric")))
        .statement(UNSUBSCRIBE, List.of(new Result.Count(1)));
  }

  // The workspace: folders, one nested, and connections of each kind, most with a color.
  static Workspace workspace() {
    return new Workspace(List.of(
        folder("Production", true, SHOP, STATS, folder("Archive", true, CRM_DB)),
        folder("Staging", true, SHOP_STAGING, STATS_STAGING),
        folder("Local", true, SHOP_LOCAL, CRM_LOCAL)));
  }

  static final String START = """
      size 1280 800 scale 2
      frame
      await
      frame
      await
      frame
      advance 1
      frame
      """;

  /** The tree with shop's public schema open. */
  static final String SHOP_TREE =
      open("shop-prod") + SETTLE + open("shop") + SETTLE + open("public") + SETTLE;

  App<State> app(String look) throws Exception {
    var app = start(look);
    c.ready(app, SHOP, STATS, CRM_DB, SHOP_STAGING, STATS_STAGING, SHOP_LOCAL, CRM_LOCAL);
    return app;
  }

  App<State> start(String look) throws Exception {
    var app = c.app(workspace());
    app.state().theme = look.equals("dark") ? Keeping.DARK : Keeping.LIGHT;
    return app;
  }

  /** Closes the row's children in the tree, as read before. */
  static String close(String label) {
    return "press role=treeitem label=\"" + label + "\"\nkey ArrowLeft\nframe\n";
  }

  /** Runs the script, snaps and keeps its image as {@code <name>-<look>.png}. */
  void shot(App<State> app, String script, String name, String look) throws Exception {
    c.run(app, script + "snap " + name + "\n");
    keepShot(name, name, look);
  }

  private void keepShot(String snap, String name, String look) throws Exception {
    var shots = Files.createDirectories(DOCS.resolve("shots"));
    Files.copy(
        dir.resolve("out").resolve(snap + ".png"),
        shots.resolve(name + "-" + look + ".png"),
        StandardCopyOption.REPLACE_EXISTING);
  }

  @Test
  void logo() throws Exception {
    Files.createDirectories(DOCS);
    Files.write(DOCS.resolve("logo.png"), Png.encode(HooriDb.ICON.image(256)));
  }

  @ParameterizedTest
  @ValueSource(strings = {"dark", "light"})
  void overview(String look) throws Exception {
    var app = app(look);
    shot(
        app,
        START + open("analytics") + SETTLE + "key ArrowLeft\nframe\n" + SHOP_TREE
            + table("customers")
            + SETTLE + menu("shop-prod", "New console") + SETTLE + type(REVENUE + ";")
            + "frame\n" + table("orders") + SETTLE,
        "overview",
        look);
  }

  @ParameterizedTest
  @ValueSource(strings = {"dark", "light"})
  void connectionDialog(String look) throws Exception {
    c.secrets.stored.put(SHOP.id(), PASSWORD);
    var app = app(look);
    shot(
        app,
        START + menu("shop-prod", "Profile", "Edit…") + "await\nframe\nadvance 1\nframe\n",
        "connection-dialog",
        look);
  }

  @ParameterizedTest
  @ValueSource(strings = {"dark", "light"})
  void workspace(String look) throws Exception {
    var app = app(look);
    shot(
        app,
        START + SHOP_TREE + table("orders") + SETTLE + close("shop-prod")
            + "press role=treeitem label=\"crm-dev\" at right-8 right\n" + SHOWN
            + "press role=menuitem label=\"Move to\"\n" + SHOWN,
        "workspace",
        look);
  }

  @ParameterizedTest
  @ValueSource(strings = {"dark", "light"})
  void tree(String look) throws Exception {
    var app = app(look);
    shot(
        app,
        START + SHOP_TREE + open("orders") + SETTLE + open("order_items") + SETTLE + table("orders")
            + SETTLE + "press role=treeitem label=\"placed_at\"\nframe\n",
        "tree",
        look);
  }

  @ParameterizedTest
  @ValueSource(strings = {"dark", "light"})
  void grid(String look) throws Exception {
    var app = app(look);
    shot(
        app,
        START + SHOP_TREE + table("customers") + SETTLE + scroll(5_000) + SETTLE
            + "press #cell-5004-1\nframe\n",
        "table",
        look);
  }

  @ParameterizedTest
  @ValueSource(strings = {"dark", "light"})
  void relatedRow(String look) throws Exception {
    servers.serve(
        PROD,
        Provider.POSTGRESQL,
        "17.2",
        SHOP_OUTLINE.replace("customer_id: integer", "customer_id: integer > customers.id"));
    long id = (long) order(4).get(1);
    servers.values(
        PROD + "/shop.public.customers WHERE \"id\" = " + id,
        List.of(customer(Math.toIntExact(id - 1001))));
    var app = app(look);
    shot(
        app,
        START + SHOP_TREE + table("orders") + SETTLE + "press #cell-4-1\nkey Q control\n" + SHOWN
            + SETTLE,
        "related-row",
        look);
  }

  @ParameterizedTest
  @ValueSource(strings = {"dark", "light"})
  void reviewEdits(String look) throws Exception {
    var app = app(look);
    shot(
        app,
        START + SHOP_TREE + table("orders") + SETTLE + """
            press #cell-4-2
            type "delivered"
            key Enter
            frame
            press #cell-7-2
            type "cancelled"
            key Enter
            frame
            press #cell-11-5
            type "129.90"
            key Enter
            frame
            press #cell-17-2
            type "refunded"
            key Enter
            frame
            press #cell-17-5
            type "54.00"
            key Enter
            frame
            press #cell-19-2
            key - control
            frame
            press #cell-7-2
            key Insert
            frame
            press #cell-8-0
            clipboard "160214\\t3564\\tpending\\t2026-09-03 07:18:00+00\\t\\t89.90\\tEUR"
            key V control
            frame
            press #commit-changes
            """ + SHOWN + SETTLE,
        "review-edits",
        look);
  }

  @ParameterizedTest
  @ValueSource(strings = {"dark", "light"})
  void valuePanel(String look) throws Exception {
    var app = app(look);
    shot(
        app,
        START + SHOP_TREE + table("products") + SETTLE + "press #cell-2-2\nkey Enter shift\n"
            + SHOWN + SETTLE,
        "value-panel",
        look);
  }

  /** A console on shop-prod, its tree open to shop's public schema. */
  App<State> withConsole(String look) throws Exception {
    var app = app(look);
    c.run(app, START + SHOP_TREE + menu("shop-prod", "New console") + SETTLE);
    return app;
  }

  @ParameterizedTest
  @ValueSource(strings = {"dark", "light"})
  void resultChart(String look) throws Exception {
    var app = withConsole(look);
    shot(
        app,
        type(REVENUE) + RUN
            + "press #chart-toggle\nframe\nframe\nadvance 1\nframe\npress #bar-2-0\nframe\n",
        "result-chart",
        look);
  }

  @ParameterizedTest
  @ValueSource(strings = {"dark", "light"})
  void consoleShot(String look) throws Exception {
    var app = withConsole(look);
    shot(app, type(PENDING + ";\n\n" + REVENUE + ";") + RUN_ALL, "console", look);
  }

  @ParameterizedTest
  @ValueSource(strings = {"dark", "light"})
  void completion(String look) throws Exception {
    var app = withConsole(look);
    shot(
        app,
        type(PENDING + ";")
            + RUN
            // At the end of the text, where the caret is, not where a press would put it.
            + type("""


                    SELECT o.id, o.total, o.placed_at
                    FROM orders o
                    JOIN customers c ON c.id = o.customer_id
                    WHERE c.""").replace("press #sql\n", "key End control\n")
            + (COMPLETE + SETTLE).repeat(3)
            + COMPLETE,
        "completion",
        look);
  }

  @ParameterizedTest
  @ValueSource(strings = {"dark", "light"})
  void consoleError(String look) throws Exception {
    var app = withConsole(look);
    shot(app, type(TYPO + ";") + RUN, "console-error", look);
  }

  @ParameterizedTest
  @ValueSource(strings = {"dark", "light"})
  void transaction(String look) throws Exception {
    var app = withConsole(look);
    shot(app, MANUAL + type(RESERVE + ";") + RUN, "transaction", look);
  }

  @ParameterizedTest
  @ValueSource(strings = {"dark", "light"})
  void historyShot(String look) throws Exception {
    var app = withConsole(look);
    c.run(
        app,
        type(BY_STATUS)
            + RUN
            + CLEAR
            + type(OF_CUSTOMER)
            + RUN
            + CLEAR
            + type(UNSUBSCRIBE)
            + RUN
            + CLEAR
            + type(TOP)
            + RUN
            + CLEAR
            + type(TYPO)
            + RUN
            + CLEAR
            + type(REVENUE)
            + RUN
            + CLEAR
            + type(PENDING)
            + RUN
            + CLEAR
            + type(RESERVE)
            + RUN
            + CLEAR);
    shot(app, HISTORY, "history", look);
  }

  @ParameterizedTest
  @ValueSource(strings = {"dark", "light"})
  void savedQueriesShot(String look) throws Exception {
    var reports = folder(
        "Queries",
        true,
        new Workspace.Query(
            java.util.UUID.randomUUID(), "Orders by status", BY_STATUS, Workspace.Language.SQL),
        new Workspace.Query(
            java.util.UUID.randomUUID(),
            "Revenue by country, 30 days",
            REVENUE,
            Workspace.Language.SQL),
        new Workspace.Query(
            java.util.UUID.randomUUID(), "Pending orders", PENDING, Workspace.Language.SQL),
        new Workspace.Query(
            java.util.UUID.randomUUID(), "Top products", TOP, Workspace.Language.SQL));
    var app = c.app(new Workspace(List.of(
        folder("Production", true, SHOP, STATS),
        folder("Staging", true, SHOP_STAGING, STATS_STAGING),
        reports)));
    app.state().theme = look.equals("dark") ? Keeping.DARK : Keeping.LIGHT;
    c.ready(app, SHOP, SHOP_STAGING);
    shot(
        app,
        START + open("shop-prod") + SETTLE + open("shop-staging") + SETTLE
            + "press role=treeitem label=\"Revenue by country, 30 days\"\nkey Enter\nframe\n"
            + "key Enter control\n" + SHOWN,
        "saved-queries",
        look);
  }

  @ParameterizedTest
  @ValueSource(strings = {"dark", "light"})
  void palette(String look) throws Exception {
    var app = app(look);
    shot(app, START + SHOP_TREE + table("orders") + SETTLE + PALETTE, "palette", look);
  }

  @ParameterizedTest
  @ValueSource(strings = {"dark", "light"})
  void paletteTables(String look) throws Exception {
    var app = app(look);
    shot(
        app,
        START + SHOP_TREE + open("billing") + SETTLE + table("orders") + SETTLE + GO_TO
            + "type \"ord\"\nframe\nframe\n",
        "palette-tables",
        look);
  }

  @ParameterizedTest
  @ValueSource(strings = {"dark", "light"})
  void drivers(String look) throws Exception {
    // Drivers of each kind as Maven Central has them, downloaded, of their real sizes.
    publish(Provider.POSTGRESQL, "42.7.11", 1_093_000);
    publish(Provider.POSTGRESQL, FakeDrivers.VERSION, 1_118_000);
    publish(Provider.MARIADB, "3.5.6", 742_000);
    publish(Provider.MYSQL, "9.4.0", 2_571_000);
    var store = new DriverStore(dir.resolve("drivers"), c.repository);
    store.download(Driver.of(Provider.POSTGRESQL), "42.7.11", DriverStore.Progress.NONE);
    store.download(Driver.of(Provider.POSTGRESQL), FakeDrivers.VERSION, DriverStore.Progress.NONE);
    store.download(Driver.of(Provider.MARIADB), "3.5.6", DriverStore.Progress.NONE);
    store.download(Driver.of(Provider.MYSQL), "9.4.0", DriverStore.Progress.NONE);
    var app = start(look);
    var s = app.state();
    s.drivers.recommend(Driver.of(Provider.POSTGRESQL), FakeDrivers.VERSION);
    s.drivers.load(app, Driver.of(Provider.POSTGRESQL), FakeDrivers.VERSION, d -> {}, e -> {});
    s.rememberPassword(SHOP.id(), PASSWORD.toCharArray());
    c.run(app, START + SHOP_TREE + table("orders") + SETTLE + OPEN_DRIVERS + "snap drivers\n");
    keepShot("settings-drivers", "drivers", look);
  }

  /**
   * Puts the version of the provider's made-up driver into the repository, padded to the size,
   * as the only one of its kind there but PostgreSQL's.
   */
  void publish(Provider provider, String version, int size) throws Exception {
    var driver = Driver.of(provider);
    var artifact =
        c.repository.root.resolve(driver.group().replace('.', '/')).resolve(driver.artifact());
    if (provider != Provider.POSTGRESQL && Files.exists(artifact.resolve(FakeDrivers.VERSION))) {
      try (var old = Files.walk(artifact.resolve(FakeDrivers.VERSION))) {
        for (var path : old.sorted(Comparator.reverseOrder()).toList()) {
          Files.delete(path);
        }
      }
    }
    var bytes = new ByteArrayOutputStream();
    try (var in = new JarInputStream(new ByteArrayInputStream(FakeDrivers.jar(driver)));
        var out = new JarOutputStream(bytes)) {
      for (JarEntry entry; (entry = in.getNextJarEntry()) != null; ) {
        out.putNextEntry(new JarEntry(entry.getName()));
        in.transferTo(out);
        out.closeEntry();
      }
      var padding = new byte[size];
      new Random(size).nextBytes(padding);
      out.putNextEntry(new JarEntry("padding.bin"));
      out.write(padding);
      out.closeEntry();
    }
    var jar = bytes.toByteArray();
    var file = Files.createDirectories(artifact.resolve(version))
        .resolve(driver.artifact() + "-" + version + ".jar");
    Files.write(file, jar);
    Files.setLastModifiedTime(file, FileTime.from(FakeDrivers.PUBLISHED));
    Files.writeString(
        file.resolveSibling(file.getFileName() + ".sha256"),
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(jar)));
    var versions = new StringBuilder();
    try (var entries = Files.list(artifact)) {
      entries
          .filter(Files::isDirectory)
          .forEach(v -> versions.append("<version>").append(v.getFileName()).append("</version>"));
    }
    Files.writeString(
        artifact.resolve("maven-metadata.xml"),
        "<?xml version=\"1.0\"?><metadata><versioning><versions>" + versions
            + "</versions></versioning></metadata>");
  }

  @ParameterizedTest
  @ValueSource(strings = {"dark", "light"})
  void about(String look) throws Exception {
    var app = app(look);
    shot(
        app,
        START + SHOP_TREE + table("orders") + SETTLE
            + "press #main-menu\nframe\nadvance 1\nframe\npress role=menuitem label=\"Help\"\n"
            + SHOWN + "press role=menuitem label=\"About HooriDB\"\n" + SHOWN,
        "about",
        look);
  }

  // The database tools.

  static final Database SHOP_DB = new Database("shop", false);
  static final Schema PUBLIC = new Schema(SHOP_DB, "public", false);
  static final Schema BILLING = new Schema(SHOP_DB, "billing", false);

  static final String ORDER_TOTALS = """
      CREATE VIEW public.order_totals AS
       SELECT o.customer_id,
          count(*) AS orders,
          sum(o.total) AS total
         FROM public.orders o
        WHERE o.status <> 'cancelled'::text
        GROUP BY o.customer_id""";

  @ParameterizedTest
  @ValueSource(strings = {"dark", "light"})
  void views(String look) throws Exception {
    servers.view(
        PROD + "/shop.public.order_totals",
        List.of(ORDER_TOTALS, "COMMENT ON VIEW public.order_totals IS 'Revenue per customer'"),
        new References(
            List.of(new Reference(PUBLIC, Reference.Kind.TABLE, "orders", "")),
            List.of(
                new Reference(PUBLIC, Reference.Kind.VIEW, "top_customers", ""),
                new Reference(BILLING, Reference.Kind.FUNCTION, "dunning_level", "integer"))),
        false);
    var app = app(look);
    shot(
        app,
        START + SHOP_TREE + menu("order_totals", "Definition") + SETTLE,
        "view-definition",
        look);
  }

  static final Routine ORDER_TOTAL = new Routine(
      PUBLIC,
      "order_total",
      "p_order_id bigint",
      Routine.Kind.FUNCTION,
      "numeric",
      List.of(new Routine.Parameter("p_order_id", "bigint", Routine.Mode.IN)));
  static final Routine ARCHIVE_ORDERS = new Routine(
      PUBLIC,
      "archive_orders",
      "p_before date",
      Routine.Kind.PROCEDURE,
      "",
      List.of(new Routine.Parameter("p_before", "date", Routine.Mode.IN)));
  static final Routine RESTOCK = new Routine(
      PUBLIC,
      "restock",
      "p_product_id integer, p_warehouse text, p_quantity integer",
      Routine.Kind.PROCEDURE,
      "",
      List.of(
          new Routine.Parameter("p_product_id", "integer", Routine.Mode.IN),
          new Routine.Parameter("p_warehouse", "text", Routine.Mode.IN),
          new Routine.Parameter("p_quantity", "integer", Routine.Mode.IN)));

  @ParameterizedTest
  @ValueSource(strings = {"dark", "light"})
  void routines(String look) throws Exception {
    servers
        .routine(
            PROD,
            ARCHIVE_ORDERS,
            "CREATE OR REPLACE PROCEDURE public.archive_orders(p_before date) …")
        .routine(PROD, ORDER_TOTAL, """
            CREATE OR REPLACE FUNCTION public.order_total(p_order_id bigint)
             RETURNS numeric
             LANGUAGE plpgsql
             STABLE
            AS $function$
            DECLARE
              v_total numeric(12,2);
            BEGIN
              SELECT coalesce(sum(i.quantity * i.unit_price), 0)
                INTO v_total
                FROM public.order_items i
               WHERE i.order_id = p_order_id;
              RETURN v_total;
            END;
            $function$""")
        .routine(
            PROD, RESTOCK, "CREATE OR REPLACE PROCEDURE public.restock(p_product_id integer, …) …");
    var app = app(look);
    shot(
        app,
        START + SHOP_TREE + close("customers") + open("Routines") + SETTLE
            + "press role=treeitem label=\"order_total(bigint)\"\nkey Enter\n" + SETTLE,
        "routine",
        look);
  }

  @ParameterizedTest
  @ValueSource(strings = {"dark", "light"})
  void serverMonitor(String look) throws Exception {
    servers.sessions(
        PROD,
        session(
            "18342",
            "shop_app",
            "active",
            "shop-api (10.0.4.21:51734)",
            """
                UPDATE inventory
                SET quantity = quantity - $1,
                    updated_at = now()
                WHERE product_id = $2
                  AND warehouse = $3""",
            2,
            "Lock: transactionid"),
        session("18344", "shop_app", "idle", "shop-api (10.0.4.21:51740)", "", 41, ""),
        session("18351", "shop_app", "active", "shop-api (10.0.4.22:40112)", """
                UPDATE inventory SET quantity = quantity - $1, updated_at = now() \
                WHERE product_id = $2 AND warehouse = $3""", 1, ""),
        session(
            "18377",
            "reporting",
            "active",
            "metabase (10.0.7.3:39022)",
            REVENUE.replace('\n', ' ').replaceAll(" +", " "),
            74,
            ""),
        session(
            "18402",
            "shop_worker",
            "idle in transaction",
            "order-worker (10.0.4.30:58810)",
            "SELECT id FROM orders WHERE status = 'pending' FOR UPDATE SKIP LOCKED",
            12,
            ""),
        session("18419", "shop_worker", "idle", "order-worker (10.0.4.31:58902)", "", 305, ""),
        session("18433", "backup", "active", "pg_dump (10.0.9.2:44310)", """
                COPY public.order_items (order_id, line, product_id, quantity, unit_price) \
                TO stdout;""", 196, ""),
        session("18450", "analyst", "idle", "psql (10.0.7.15:50418)", "", 1_840, ""));
    var app = app(look);
    shot(
        app,
        START + open("shop-prod") + SETTLE + menu("shop-prod", "Server tools", "Server monitor")
            + SETTLE
            // The session that waits for a lock, which Cancel statement and End session act on.
            + "press #cell-1-1\nframe\nmove 4,4\nadvance 2\nframe\nadvance 1\nframe\n",
        "server-monitor",
        look);
  }

  @ParameterizedTest
  @ValueSource(strings = {"dark", "light"})
  void statementLog(String look) throws Exception {
    var app = withConsole(look);
    shot(
        app,
        type(PENDING + ";\n\n" + REVENUE + ";\n\n" + TOP + ";\n\n" + TYPO + ";")
            + RUN_ALL
            + StatementLogTest.TOGGLE
            + SETTLE
            + StatementLogTest.filter("Part", "Console")
            // The second entry, the statement that reads the revenue, whole beside the list.
            + "press #statement-log-entries at left+200,top+30\nkey ArrowDown\nframe\n",
        "statement-log",
        look);
  }

  @ParameterizedTest
  @ValueSource(strings = {"dark", "light"})
  void copyTables(String look) throws Exception {
    for (var table : List.of("customers", "orders", "products")) {
      servers.values(LOCAL + "/shop.public." + table, List.of());
    }
    var app = app(look);
    shot(
        app,
        START + open("shop-prod") + SETTLE + menu("shop", "Data", "Copy tables…") + SETTLE
            + TransferTabTest.choose("Target connection", "shop-local") + SETTLE
            + "press #target\nframe\nadvance 1\nframe\npress role=button label=\"Connect shop-local\"\nframe\n"
            + SETTLE + TransferTabTest.DONE
            + TransferTabTest.choose("Target database", "shop") + SETTLE
            + "press role=button label=\"Check no table\"\nframe\n"
            + "press role=checkbox label=\"customers\"\nframe\n"
            + "press role=checkbox label=\"orders\"\nframe\n"
            + "press role=checkbox label=\"products\"\nframe\n"
            // This year's orders go into a table of their own, which the copy creates.
            + "press role=textbox label=\"orders in the target\"\nframe\n"
            + "key A control\ntype \"orders_2025\"\nframe\n"
            + TransferTabTest.choose("At an error", "Skip the row")
            + "focus #tab-0\nframe\nadvance 1\nframe\n",
        "copy-tables",
        look);
    shot(app, TransferTabTest.COPY + SETTLE, "copy-tables-result", look);
  }

  @ParameterizedTest
  @ValueSource(strings = {"dark", "light"})
  void compareData(String look) throws Exception {
    // Staging lags behind: the newest orders are not there yet, some changed since, and two
    // test orders are there alone.
    int newest = 48_213;
    int lags = 9;
    var staging = rows(newest - lags + 2, i -> {
      if (i < 2) {
        var test = new ArrayList<>(order(i));
        test.set(0, 99_998L + i);
        test.set(1, 1001L);
        test.set(2, "pending");
        test.set(4, null);
        return test;
      }
      var row = new ArrayList<>(order(i - 2));
      if ((i - 2) % 3_917 == 1_204) {
        row.set(2, "shipped");
        row.set(4, null);
      } else if ((i - 2) % 5_101 == 2_330) {
        row.set(5, ((BigDecimal) row.get(5)).add(BigDecimal.TEN));
      }
      return row;
    });
    servers.values(STAGING + "/shop.public.orders", staging);
    var app = app(look);
    shot(
        app,
        START + open("shop-staging") + SETTLE + open("shop") + SETTLE + open("public") + SETTLE
            + close("shop-staging") + SHOP_TREE + menu("orders", "Data", SyncTab.COMPARE_DATA)
            + SETTLE
            + SyncTabTest.choose("shop-staging · shop.public.orders") + SETTLE
            + SyncTabTest.COMPARE
            + "frame\nframe\npress #cell-2-3\nframe\nmove 4,4\nadvance 1\nframe\n",
        "compare-data",
        look);
  }

  @ParameterizedTest
  @ValueSource(strings = {"dark", "light"})
  void find(String look) throws Exception {
    servers.defined(
        PROD,
        new FakeServers.Defined(Found.Kind.PROCEDURE, PUBLIC, null, "merge_customers", """
          CREATE PROCEDURE public.merge_customers(
              p_keep integer, p_drop integer
          )
          LANGUAGE SQL
          AS $$
            UPDATE orders
            SET customer_id = p_keep
            WHERE customer_id = p_drop;
          $$;"""),
        new FakeServers.Defined(
            Found.Kind.VIEW,
            PUBLIC,
            new Table(PUBLIC, "order_totals", Table.Kind.VIEW),
            "order_totals",
            """
          SELECT
              customer_id,
              count(*)   AS orders,
              sum(total) AS total
          FROM public.orders
          WHERE status <> 'cancelled'
          GROUP BY customer_id;"""),
        new FakeServers.Defined(Found.Kind.FUNCTION, PUBLIC, null, "lifetime_value", """
          CREATE FUNCTION public.lifetime_value(
              p_id bigint
          ) RETURNS numeric AS $$
            SELECT coalesce(sum(total), 0)
            FROM public.orders
            WHERE customer_id = p_id
              AND status = 'delivered'
          $$ LANGUAGE SQL STABLE;"""));

    var app = app(look);
    shot(
        app,
        START
            + open("shop-prod")
            + SETTLE
            + open("shop")
            + SETTLE
            + menu("public", "Find…")
            + SETTLE
            + FindTabTest.search("customer")
            + "press #object-4\nframe\nadvance 1\nframe\n",
        "find",
        look);
  }

  // A file of the module's own folder, by its relative name alone, as the dialogs show its path.
  // Each is created with CREATE_NEW or createDirectory, so a shot fails on a path a developer
  // already has there instead of overwriting it, and deletes only what it created itself.
  static Path local(String name) {
    return Path.of(name);
  }

  static void delete(Path path) throws Exception {
    if (Files.exists(path)) {
      try (var all = Files.walk(path)) {
        for (var each : all.sorted(Comparator.reverseOrder()).toList()) {
          Files.delete(each);
        }
      }
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"dark", "light"})
  void exportData(String look) throws Exception {
    servers.values(
        PROD + "/shop.public.order_totals",
        rows(
            9,
            i -> List.of(
                1001L + i, 1L + mix(i) % 12, BigDecimal.valueOf(2390 + mix(i + 1) % 75000, 2))));
    var app = app(look);
    shot(
        app,
        START + SHOP_TREE + menu("public", "Data", CatalogTree.EXPORT) + SETTLE + """
        press #tables-none
        frame
        press role=checkbox label="customers"
        frame
        press role=checkbox label="orders"
        frame
        press role=checkbox label="order_totals"
        frame
        advance 1
        frame
        press role=button label="Preview order_totals"
        frame
        dialog "exports"
        press #choose-folder
        frame
        move 4,4
        """ + SETTLE,
        "export-data",
        look);
  }

  @ParameterizedTest
  @ValueSource(strings = {"dark", "light"})
  void importData(String look) throws Exception {
    var file = local("newsletter-signups.csv");
    var csv = new StringBuilder("email,first_name,last_name,country,newsletter\n");
    for (int i = 0; i < 40; i++) {
      var row = customer(20_000 + i * 13);
      csv.append(row.get(1))
          .append(',')
          .append(row.get(2))
          .append(',')
          .append(row.get(3))
          .append(',')
          .append(row.get(4))
          .append(",true\n");
    }
    Files.writeString(file, csv, StandardOpenOption.CREATE_NEW);
    try {
      var app = app(look);
      shot(
          app,
          START + SHOP_TREE + menu("customers", "Data", CatalogTree.IMPORT) + SETTLE + "dialog \""
              + file + "\"\npress #choose-file\nframe\n" + SETTLE,
          "import-data",
          look);
    } finally {
      delete(file);
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"dark", "light"})
  void exportSql(String look) throws Exception {
    servers
        .rows(PROD + "/shop.public.orders", 48_213, OptionalLong.of(48_000))
        .rows(PROD + "/shop.public.customers", 12_408, OptionalLong.of(12_400))
        .rows(PROD + "/shop.public.products", 1_240, OptionalLong.of(1_240))
        .rows(PROD + "/shop.public.order_items", 131_877, OptionalLong.of(132_000))
        .rows(PROD + "/shop.public.inventory", 3_720, OptionalLong.of(3_700))
        .objects(
            PROD,
            Listed.of(new Item(PUBLIC, Item.Kind.FUNCTION, "order_total", "bigint", "")),
            Listed.of(new Item(PUBLIC, Item.Kind.PROCEDURE, "archive_orders", "date", "")),
            Listed.of(new Item(PUBLIC, Item.Kind.TRIGGER, "stamp_updated_at", "", "inventory")));
    var app = app(look);
    shot(
        app,
        START + SHOP_TREE + menu("public", "Data", "Export to SQL…") + SETTLE,
        "export-sql",
        look);
    shot(
        app,
        ExportDialogTest.NEXT
            + ExportDialogTest.choose(local("exports").resolve("shop-public.sql"))
            + SETTLE,
        "export-sql-options",
        look);
  }

  static final String SEED = """
      -- Promotions for the winter sale, on staging first.
      CREATE TABLE IF NOT EXISTS promo_codes (
        code text PRIMARY KEY,
        percent integer NOT NULL,
        valid_until date NOT NULL
      );

      INSERT INTO promo_codes VALUES ('WINTER25', 25, '2027-01-31');
      INSERT INTO promo_codes VALUES ('WELCOME10', 10, '2027-12-31');

      COPY promo_codes (code, percent, valid_until) FROM stdin;
      SNOW15\t15\t2027-01-15
      GIFT20\t20\t2026-12-24
      \\.

      UPDATE products SET price = round(price * 0.85, 2) WHERE sku LIKE 'WS-%';
      INSERT INTO promo_codes VALUES ('WINTER25', 30, '2027-02-28');
      UPDATE customers SET newsletter = true WHERE country IN ('AT', 'CH');
      """;

  @ParameterizedTest
  @ValueSource(strings = {"dark", "light"})
  void runSqlFile(String look) throws Exception {
    servers
        .statement("""
            CREATE TABLE IF NOT EXISTS promo_codes (
              code text PRIMARY KEY,
              percent integer NOT NULL,
              valid_until date NOT NULL
            )""", List.of(new Result.Count(0)))
        .statement(
            "INSERT INTO promo_codes VALUES ('WINTER25', 25, '2027-01-31')",
            List.of(new Result.Count(1)))
        .statement(
            "INSERT INTO promo_codes VALUES ('WELCOME10', 10, '2027-12-31')",
            List.of(new Result.Count(1)))
        .statement(
            "UPDATE products SET price = round(price * 0.85, 2) WHERE sku LIKE 'WS-%'",
            List.of(new Result.Count(84)))
        .statement(
            "INSERT INTO promo_codes VALUES ('WINTER25', 30, '2027-02-28')",
            List.of(new Failure(
                Failure.Kind.CONSTRAINT,
                "duplicate key value violates unique constraint \"promo_codes_pkey\"",
                "23505",
                0,
                0,
                "",
                0,
                0,
                "",
                "Key (code)=(WINTER25) already exists.",
                "",
                "")))
        .statement(
            "UPDATE customers SET newsletter = true WHERE country IN ('AT', 'CH')",
            List.of(new Result.Count(1_164)));
    var file = local("winter-sale.sql");
    Files.writeString(file, SEED, StandardOpenOption.CREATE_NEW);
    try {
      var app = app(look);
      shot(
          app,
          START + open("shop-staging") + SETTLE
              + menu("shop-staging", "Server tools", CatalogTree.FILE_RUN)
              + "dialog \"" + file
              + "\"\npress role=button label=\"Choose…\"\nframe\nawait\nframe\n"
              + "press label=\"Go on\"\nframe\nadvance 1\nframe\n"
              + "press role=button label=\"Run\"\n" + SETTLE,
          "run-sql-file",
          look);
    } finally {
      delete(file);
    }
  }

  // Statements of the console.

  static final String REVENUE = """
      SELECT c.country,
             count(*)     AS orders,
             sum(o.total) AS revenue
      FROM orders o
      JOIN customers c ON c.id = o.customer_id
      WHERE o.placed_at >= now() - interval '30 days'
      GROUP BY c.country
      ORDER BY revenue DESC""";

  static final String PENDING = "SELECT count(*) AS pending FROM orders WHERE status = 'pending'";

  static final String TYPO = """
      SELECT id, email, created_at
      FROM customers
      WHERE created_at > now() - interval '7 days'
      ORDER BY create_at DESC""";

  static final String RESERVE = """
      UPDATE inventory
      SET quantity = quantity - 3, updated_at = now()
      WHERE product_id = 1042 AND warehouse = 'BER-1'""";

  static final String BY_STATUS =
      "SELECT status, count(*) FROM orders GROUP BY status ORDER BY 2 DESC";
  static final String OF_CUSTOMER =
      "SELECT * FROM orders WHERE customer_id = 4821 ORDER BY placed_at DESC";
  static final String UNSUBSCRIBE =
      "UPDATE customers SET newsletter = false WHERE email = 'nora.bakker@example.net'";

  static final String TOP = """
      SELECT sku, name, price
      FROM products
      WHERE active
      ORDER BY price DESC
      LIMIT 20""";

  static Result.Rows rows(String columns, List<List<Object>> rows) {
    var fields = Arrays.stream(columns.split(", "))
        .map(f -> f.split(": ", 2))
        .map(f -> new Field(f[0], f[1], FakeServers.kind(f[1])))
        .toList();
    return new Result.Rows(fields, 0, rows);
  }

  static Result.Rows revenue() {
    Object[][] by = {
      {"DE", 1_842L, "214380.55"}, {"FR", 1_207L, "141962.10"}, {"NL", 864L, "98415.30"},
      {"AT", 702L, "81233.90"}, {"IT", 655L, "72118.45"}, {"ES", 590L, "63770.20"},
      {"BE", 412L, "47905.65"}, {"PL", 336L, "33512.80"}, {"SE", 241L, "29874.15"},
      {"DK", 188L, "22406.70"}, {"CH", 154L, "21980.35"}, {"IE", 97L, "11342.60"}
    };
    var rows = new ArrayList<List<Object>>();
    for (var row : by) {
      rows.add(List.of(row[0], row[1], new BigDecimal((String) row[2])));
    }
    return rows("country: character(2), orders: bigint, revenue: numeric", rows);
  }

  static Result.Rows top() {
    var rows = new ArrayList<List<Object>>();
    for (int i = 0; i < 20; i++) {
      var p = product(i * 37 % 1240);
      rows.add(List.of(p.get(4), p.get(1), p.get(3)));
    }
    return rows("sku: character varying(32), name: text, price: numeric(10,2)", rows);
  }

  static Failure typo() {
    return new Failure(
        Failure.Kind.INVALID,
        "column \"create_at\" does not exist",
        "42703",
        0,
        TYPO.indexOf("create_at") + 1,
        "",
        0,
        0,
        "",
        "",
        "Perhaps you meant to reference the column \"customers.created_at\".",
        "");
  }

  // Rows made up from their position, the same each time, as a real shop's might be.

  interface Row {
    List<Object> at(int i);
  }

  static List<List<Object>> rows(int count, Row row) {
    return new AbstractList<>() {
      @Override
      public List<Object> get(int i) {
        return row.at(i);
      }

      @Override
      public int size() {
        return count;
      }
    };
  }

  static int mix(long i) {
    long x = i * 0x9E3779B97F4A7C15L;
    x ^= x >>> 31;
    x *= 0xBF58476D1CE4E5B9L;
    return (int) ((x ^ (x >>> 29)) & 0x7fffffff);
  }

  static <T> T pick(T[] from, long i) {
    return from[mix(i) % from.length];
  }

  static final String[] FIRST = {
    "Emma", "Liam", "Sofia", "Noah", "Mia", "Lukas", "Aiko", "Mateo", "Chloé", "Jonas", "Elif",
    "Oskar", "Lena", "Hugo", "Amara", "Finn", "Clara", "Tomás", "Ines", "Leon", "Nora", "Jakub"
  };
  static final String[] LAST = {
    "Schmidt", "Rossi", "Dubois", "Nowak", "García", "Jensen", "Tanaka", "Silva", "Müller",
    "Kowalski", "Bakker", "Lindqvist", "Moreau", "Fischer", "Novak", "Costa", "Weber", "Hansen"
  };
  static final String[] COUNTRIES = {"DE", "DE", "DE", "FR", "FR", "NL", "AT", "IT", "ES", "BE"};
  static final String[] MAIL = {"example.com", "example.org", "example.net"};

  static final OffsetDateTime SINCE = LocalDateTime.of(2024, 3, 4, 8, 12).atOffset(ZoneOffset.UTC);

  static List<Object> customer(int i) {
    var first = pick(FIRST, i);
    var last = pick(LAST, i + 7);
    var email = Normalizer.normalize(first + "." + last, Normalizer.Form.NFD)
            .replaceAll("\\p{M}", "")
            .toLowerCase(java.util.Locale.ROOT)
        + "@" + pick(MAIL, i + 3);
    return Arrays.asList(
        1001L + i,
        email,
        first,
        last,
        pick(COUNTRIES, i + 11),
        SINCE.plusMinutes(i * 61L + mix(i) % 50),
        mix(i + 5) % 3 != 0);
  }

  static final String[] STATUS = {
    "delivered",
    "delivered",
    "delivered",
    "delivered",
    "delivered",
    "shipped",
    "refunded",
    "cancelled",
    "delivered",
    "delivered"
  };

  static List<Object> order(int i) {
    var status = pick(STATUS, i + 1);
    // From August 2025 to November 2026.
    var placed = SINCE.plusDays(522).plusMinutes(i * 14L + mix(i) % 13);
    var shipped = status.equals("cancelled") ? null : placed.plusHours(20 + mix(i + 2) % 30);
    return Arrays.asList(
        100_001L + i,
        1001L + mix(i + 9) % 12_408,
        status,
        placed,
        shipped,
        BigDecimal.valueOf(1_290 + mix(i + 4) % 38_000, 2),
        mix(i + 6) % 9 == 0 ? "CHF" : "EUR");
  }

  static final String[] ITEMS = {
    "Linen Shirt", "Merino Sweater", "Canvas Tote", "Leather Belt", "Wool Scarf", "Denim Jacket",
    "Running Shoe", "Rain Jacket", "Cotton Tee", "Chino Trousers", "Knit Beanie", "Weekender Bag"
  };
  static final String[] COLORS = {"Sand", "Navy", "Olive", "Charcoal", "Rust", "Ivory", "Black"};
  static final String[] MATERIALS = {
    "linen",
    "merino wool",
    "cotton canvas",
    "leather",
    "wool",
    "denim",
    "recycled polyester",
    "recycled nylon",
    "organic cotton",
    "cotton twill",
    "merino wool",
    "waxed canvas"
  };

  static List<Object> product(int i) {
    var item = ITEMS[i % ITEMS.length];
    var color = COLORS[(i / ITEMS.length) % COLORS.length];
    var sku = item.replaceAll("[^A-Z]", "") + "-" + color.substring(0, 3).toUpperCase() + "-"
        + (1000 + i);
    var attributes = """
        {"color": "%s", "material": "%s", "sizes": ["S", "M", "L", "XL"], \
        "fit": "%s", "weight_g": %d, "care": {"wash_c": %d, "tumble_dry": %s}, \
        "tags": ["%s", "new-in"], "origin": {"country": "PT", "factory": "F-%03d"}}""".formatted(
            color,
            MATERIALS[i % ITEMS.length],
            mix(i) % 2 == 0 ? "regular" : "relaxed",
            180 + mix(i + 1) % 600,
            mix(i + 2) % 2 == 0 ? 30 : 40,
            mix(i + 3) % 3 == 0,
            mix(i + 4) % 2 == 0 ? "bestseller" : "autumn",
            mix(i + 5) % 120);
    return Arrays.asList(
        1L + i,
        item + ", " + color,
        attributes,
        BigDecimal.valueOf(1_990 + (mix(i + 6) % 180) * 100 + 90, 2),
        sku,
        mix(i + 7) % 11 != 0);
  }

  @ParameterizedTest
  @ValueSource(strings = {"dark", "light"})
  void typescriptTypes(String look) throws Exception {
    servers
        .comment(PROD + "/shop.public.customers", "Everyone who has ordered or signed up.")
        .comment(PROD + "/shop.public.customers.email", "Where receipts and the newsletter go.")
        .comment(PROD + "/shop.public.orders.total", "In the order's currency, with tax.");
    var app = app(look);
    shot(
        app,
        START + SHOP_TREE + menu("public", "Structure", TypesTab.TITLE) + SETTLE,
        "typescript-types",
        look);
  }

  @ParameterizedTest
  @ValueSource(strings = {"dark", "light"})
  void typescriptTypeOptions(String look) throws Exception {
    var app = app(look);
    app.state()
        .choose(app.state()
            .settings
            .withTypeScript(new dev.hoori.db.core.types.TypeScript.Options(
                dev.hoori.db.core.types.TypeScript.Form.TYPE,
                true,
                dev.hoori.db.core.types.TypeScript.Nullable.OPTIONAL,
                dev.hoori.db.core.types.TypeScript.BigIntegers.BIGINT,
                dev.hoori.db.core.types.TypeScript.Decimals.NUMBER,
                dev.hoori.db.core.types.TypeScript.Moments.DATE)));
    shot(
        app,
        START + SHOP_TREE + menu("public", "Structure", TypesTab.TITLE) + SETTLE,
        "typescript-types-options",
        look);
  }

  @ParameterizedTest
  @ValueSource(strings = {"dark", "light"})
  void typescriptTypesMongoDb(String look) throws Exception {
    var host = "catalog-db.example.com";
    var catalog = ConnectionProfile.of(Provider.MONGODB)
        .withName("catalog")
        .withHost(host)
        .withDatabase("store")
        .withUser("catalog_app")
        .withColor(Color.TEAL);
    servers.serve(host, Provider.MONGODB, "8.0.4", """
        store
          products
            *_id: objectId
            name: string
          reviews
            *_id: objectId
        """);
    var products = new ArrayList<Document>();
    for (int i = 0; i < 1_000; i++) {
      var product = Document.of(
          "_id",
          new Bson.ObjectId(String.format(Locale.ROOT, "65a1f0c2e4b0%012x", i)),
          "name",
          "Linen shirt " + i,
          "price",
          i % 4 == 0 ? (Object) new Bson.Decimal128("49.90") : (Object) 49.9,
          "tags",
          List.of("linen", "summer"),
          "stock",
          Document.of("warehouse", "Graz", "count", i % 40),
          "variants",
          List.of(Document.of("size", "M", "color", "sand")));
      products.add(i % 3 == 0 ? product.with("discontinued", i % 2 == 0 ? null : true) : product);
    }
    servers.documents(host + "/store.products", products);
    var app = c.app(catalog);
    app.state().theme = look.equals("dark") ? Keeping.DARK : Keeping.LIGHT;
    c.ready(app, catalog);
    shot(
        app,
        START
            + open("catalog")
            + SETTLE
            + open("store")
            + SETTLE
            + menu("products", TypesTab.TITLE)
            + SETTLE
            + SETTLE,
        "typescript-types-mongodb",
        look);
  }

  /** The shop with its foreign keys and a few indexes, for the ER diagram. */
  static final String KEYED_OUTLINE = SHOP_OUTLINE
      .replace(
          "newsletter: boolean\n",
          "newsletter: boolean\n      #customers_email_key (email) unique\n")
      .replace("*product_id: integer", "*product_id: integer > products.id")
      .replace("*order_id: bigint", "*order_id: bigint > orders.id on delete cascade")
      .replace("      product_id: integer\n", "      product_id: integer > products.id\n")
      .replace(
          "customer_id: integer\n      status: text",
          "customer_id: integer > customers.id\n      status: text")
      .replace(
          "currency: character(3)\n",
          "currency: character(3)\n      #orders_customer_idx (customer_id)\n")
      .replace(
          "order_id: bigint\n      issued_at",
          "order_id: bigint > public.orders.id\n      issued_at")
      .replace("invoice_id: bigint", "invoice_id: bigint > invoices.id");

  @ParameterizedTest
  @ValueSource(strings = {"dark", "light"})
  void erDiagram(String look) throws Exception {
    servers.serve(PROD, Provider.POSTGRESQL, "17.2", KEYED_OUTLINE);
    var app = app(look);
    shot(
        app,
        START + SHOP_TREE + menu("orders", "Structure", DiagramTab.TITLE) + SETTLE
            + "advance 1\nframe\n",
        "er-diagram",
        look);
  }

  @ParameterizedTest
  @ValueSource(strings = {"dark", "light"})
  void erDiagramOfSchema(String look) throws Exception {
    servers.serve(PROD, Provider.POSTGRESQL, "17.2", KEYED_OUTLINE);
    var app = app(look);
    shot(
        app,
        START + SHOP_TREE + menu("public", "Structure", DiagramTab.TITLE) + SETTLE
            + "advance 1\nframe\n",
        "er-diagram-schema",
        look);
  }
}
