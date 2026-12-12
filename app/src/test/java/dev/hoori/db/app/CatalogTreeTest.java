package dev.hoori.db.app;

import static dev.hoori.db.app.CatalogRig.FK_OUTLINE;
import static dev.hoori.db.app.CatalogRig.INDEX_OUTLINE;
import static dev.hoori.db.app.CatalogRig.INVENTORY;
import static dev.hoori.db.app.CatalogRig.LEGACY;
import static dev.hoori.db.app.CatalogRig.MARIA;
import static dev.hoori.db.app.CatalogRig.MONGO_INDEX_OUTLINE;
import static dev.hoori.db.app.CatalogRig.MYSQL;
import static dev.hoori.db.app.CatalogRig.PG;
import static dev.hoori.db.app.CatalogRig.PG_OUTLINE;
import static dev.hoori.db.app.CatalogRig.SETTLE;
import static dev.hoori.db.app.CatalogRig.SHOP;
import static dev.hoori.db.app.CatalogRig.START;
import static dev.hoori.db.app.CatalogRig.eventually;
import static dev.hoori.db.app.CatalogRig.menu;
import static dev.hoori.db.app.CatalogRig.menuPath;
import static dev.hoori.db.app.CatalogRig.open;
import static dev.hoori.db.app.FakeSecrets.PASSWORD;
import static dev.hoori.db.app.TreeText.line;
import static dev.hoori.db.app.TreeText.message;
import static dev.hoori.db.app.TreeText.row;
import static dev.hoori.db.app.TreeText.rows;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rethinkj.ui.kit.Symbol;
import dev.hoori.db.core.catalog.CatalogException;
import dev.hoori.db.core.connect.ConnectionException;
import dev.hoori.db.core.connect.ConnectionException.Failure;
import dev.hoori.db.core.connection.ConnectionProfile;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.connection.Settings;
import dev.hoori.db.core.connection.SettingsStore;
import dev.hoori.db.core.driver.Driver;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The catalog: connections that open onto what their servers hold. */
class CatalogTreeTest {
  @TempDir
  Path dir;

  @AutoClose
  private CatalogRig rig;

  @BeforeEach
  void setUp() throws Exception {
    rig = new CatalogRig(dir);
  }

  @Test
  void openingAConnectionShowsItsDatabases() throws Exception {
    rig.downloaded(SHOP);
    rig.secrets.stored.put(SHOP.id(), PASSWORD);
    var app = rig.app(SHOP);
    var held = rig.servers.hold("open " + PG + "/shop");
    rig.run(app, START + open("shop-prod") + "await\nframe\n".repeat(3) + "snap connecting\n");
    String connecting = rig.tree("connecting");
    assertTrue(row(connecting, "shop-prod").contains("role=progressbar label=\"Connecting\""));
    assertTrue(connecting.contains("\"Connecting…\""), connecting);
    String bar = line(connecting, "#connected"); // the status bar's part
    assertTrue(bar.contains("label=\"Connecting…\"") && bar.contains("value=\"busy\""), bar);
    held.countDown();
    rig.run(app, SETTLE + "snap connected\n");
    var connected = rig.tree("connected");
    assertEquals(
        List.of("shop-prod", "  shop", "  analytics", "  postgres", "  template0", "  template1"),
        rows(connected));
    assertFalse(row(connected, "shop-prod").contains("progressbar"), connected);
    assertTrue(message(connected).contains("\"Connected to shop-prod\""), connected);
    assertEquals(List.of(PASSWORD), rig.servers.passwords);
    rig.noPassword();
  }

  @Test
  void h2ConsoleAndBrowserShareTheNamedDatabaseAndCompleteItsColumns() throws Exception {
    var app = rig.connectedH2("orders");
    rig.run(
        app,
        menu("local", "New console") + SETTLE
            + ConsoleRig.type(
                "CREATE TABLE items(item_id BIGINT PRIMARY KEY); INSERT INTO items VALUES (42);")
            + ConsoleRig.RUN_ALL + "snap created\n");
    assertTrue(rows(rig.tree("created")).contains("  ORDERS"), rig.tree("created"));
    rig.run(
        app,
        open("ORDERS") + SETTLE + open("PUBLIC") + SETTLE + open("ITEMS") + SETTLE
            + "press #sql\nkey A control\n" + ConsoleRig.type("SELECT * FROM items i WHERE i.")
            + ConsoleEditorTest.COMPLETE + SETTLE + "snap columns\n");
    var options = ConsoleEditorTest.options(rig.tree("columns"));
    assertTrue(options.contains("ITEM_ID"), options.toString());

    rig.run(
        app,
        "key Escape\nframe\n" + menu("ORDERS") + "snap database\nkey Escape\nframe\n"
            + menu("PUBLIC") + "snap schema\n");
    var database = rig.tree("database");
    assertTrue(database.contains("role=menuitem label=\"Run SQL file…\""), database);
    assertFalse(database.contains("role=menuitem label=\"Data\""), database);
    assertFalse(database.contains("role=menuitem label=\"Structure\""), database);
    var schema = rig.tree("schema");
    assertTrue(schema.contains("role=menuitem label=\"Export data…\""), schema);
    assertTrue(schema.contains("role=menuitem label=\"Structure\""), schema);
    assertFalse(schema.contains("role=menuitem label=\"Data\""), schema);
  }

  @Test
  void thePasswordKeptForTheSessionComesFirst() throws Exception {
    rig.downloaded(SHOP);
    rig.secrets.stored.put(SHOP.id(), "from-the-keyring");
    var app = rig.app(SHOP);
    app.state().rememberPassword(SHOP.id(), PASSWORD.toCharArray());
    rig.run(app, START + open("shop-prod") + SETTLE + "snap end\n");
    assertEquals(List.of(PASSWORD), rig.servers.passwords);
    assertTrue(rows(rig.tree("end")).contains("  shop"));
  }

  @Test
  void withoutAPasswordTheAppAsksForIt() throws Exception {
    rig.downloaded(SHOP);
    var app = rig.app(SHOP);
    rig.run(app, START + open("shop-prod") + SETTLE + """
        snap asked
        press role=textbox label="Password"
        type "hunter2"
        press role=checkbox label="Keep it until HooriDB closes"
        frame
        snap typed
        press role=button label="Show password"
        frame
        snap shown
        press role=button label="Connect"
        frame
        advance 1
        frame
        """ + SETTLE + "snap end\n");
    String asked = rig.tree("asked");
    assertTrue(line(asked, "role=dialog").contains("label=\"Password for shop-prod\""), asked);
    assertTrue(asked.contains("\"Enter the password of shop_app on pg.example.com.\""), asked);
    assertTrue(row(asked, "shop-prod").contains("progressbar"), "it waits: " + asked);
    assertTrue(asked.contains("\"Waiting for the password…\""), asked);
    assertTrue(rig.tree("typed").contains("\"" + "•".repeat(7) + "\""), rig.tree("typed"));
    var shown = line(rig.tree("shown"), "label=\"Password\"");
    assertTrue(shown.contains("\"" + "•".repeat(7) + "\"") && shown.contains("password revealed"));
    assertEquals(List.of(PASSWORD), rig.servers.passwords);
    assertTrue(rows(rig.tree("end")).contains("  shop"), rig.tree("end"));
    assertTrue(app.state().remembers(SHOP.id()), "kept for this session");
    assertTrue(rig.secrets.stored.isEmpty(), "the keyring was not written");
    rig.noPassword();
  }

  @Test
  void aPasswordNotKeptIsAskedForAgain() throws Exception {
    rig.downloaded(SHOP);
    var app = rig.app(SHOP);
    rig.run(
        app,
        START + open("shop-prod") + SETTLE + """
        press role=textbox label="Password"
        type "hunter2"
        key Enter
        frame
        advance 1
        frame
        """ + SETTLE + menu("shop-prod", "Disconnect")
            + open("shop-prod") + SETTLE + "snap end\n");
    assertFalse(app.state().remembers(SHOP.id()));
    assertTrue(line(rig.tree("end"), "role=dialog").contains("\"Password for shop-prod\""));
  }

  @Test
  void aMissingDriverIsAskedAboutAndDownloaded() throws Exception {
    rig.secrets.stored.put(SHOP.id(), PASSWORD);
    rig.secrets.stored.put(LEGACY.id(), PASSWORD);
    var app = rig.app(SHOP, LEGACY);
    rig.run(
        app,
        START + open("shop-prod") + SETTLE + """
        snap asked
        press role=button label="Download"
        frame
        snap downloading
        """ + SETTLE + SETTLE + "snap downloaded\n"
            + open("legacy") + SETTLE + """
        snap mysql
        press role=button label="Not now"
        frame
        advance 1
        frame
        snap declined
        """);
    String asked = rig.tree("asked");
    assertTrue(line(asked, "role=dialog").contains("label=\"Driver needed\""), asked);
    assertTrue(
        line(asked, "role=note").contains("label=\"Download PostgreSQL JDBC 42.7.14?\""), asked);
    assertTrue(asked.contains("\"Waiting for the driver…\""), asked);
    String downloading = rig.tree("downloading");
    assertTrue(line(downloading, "role=dialog").contains("label=\"Driver needed\""), downloading);
    assertTrue(downloading.contains("label=\"Downloading PostgreSQL JDBC\""), downloading);
    String downloaded = rig.tree("downloaded");
    assertFalse(downloaded.contains("role=dialog"), downloaded);
    assertTrue(rows(downloaded).contains("  shop"), downloaded);
    assertTrue(
        line(rig.tree("mysql"), "role=note").contains("\"Download MySQL Connector/J 42.7.14?\""));
    String declined = rig.tree("declined");
    assertFalse(declined.contains("role=dialog"), declined);
    assertTrue(row(declined, "legacy").contains("expanded=false"), declined);
    assertTrue(
        message(declined).contains("legacy not connected, as MySQL Connector/J is not downloaded."),
        declined);
  }

  /** A failure, and the words that show for it below the tree. */
  record Case(Failure failure, String title, String text) {}

  @Test
  void eachConnectFailureShowsAtTheNode() throws Exception {
    var app = rig.app(SHOP);
    rig.ready(app, SHOP);
    var key = "open " + PG + "/shop";
    var cases = List.of(
        new Case(
            Failure.LOGIN_REFUSED,
            "Login refused",
            "The server refused this user name and password."),
        new Case(
            Failure.NO_SUCH_DATABASE,
            "No such database",
            "The server has no database named shop, or this user may not open it."),
        new Case(
            Failure.UNREACHABLE,
            "The server cannot be reached",
            "Nothing answered at pg.example.com, port 5432. Check the host and the port, and that"
                + " the server is running."),
        new Case(
            Failure.TIMED_OUT,
            "No answer in time",
            "pg.example.com did not answer on port 5432 within 10 seconds. Check the host and the"
                + " port; a firewall may be in the way."),
        new Case(
            Failure.TLS_UNAVAILABLE,
            "The server offers no TLS",
            "The server offers no TLS. Off connects without it, and password and data go over the"
                + " network as they are."),
        new Case(
            Failure.CERTIFICATE_REJECTED,
            "The certificate was not accepted",
            "The server's certificate is not trusted, or not for pg.example.com. “Encrypted, any"
                + " certificate” accepts it, without verifying the server."),
        new Case(
            Failure.UNFIT,
            "The connection failed",
            "Its settings cannot connect as they are. Edit the connection to complete them."),
        new Case(Failure.OTHER, "The connection failed", "FATAL: the server's words for OTHER"));
    rig.run(app, START);
    boolean first = true;
    for (var c : cases) {
      rig.servers.fail(key, FakeServers.notConnected(c.failure()));
      String name = c.failure().name().toLowerCase();
      rig.run(
          app,
          (first ? open("shop-prod") : "press role=button label=\"Try again\"\nframe\n") + SETTLE
              + "snap " + name + "\n");
      first = false;
      String tree = rig.tree(name);
      assertEquals(List.of("shop-prod", "  " + c.title()), rows(tree), tree);
      assertTrue(row(tree, c.title()).contains("label=\"error_circle\""), tree);
      assertTrue(line(tree, "role=note").contains("label=\"" + c.title() + "\""), tree);
      assertTrue(tree.contains(c.text()), tree);
      assertTrue(tree.contains("role=button label=\"Try again\""), tree);
      assertEquals(
          c.failure() == Failure.LOGIN_REFUSED,
          tree.contains("role=button label=\"Enter password…\""),
          tree);
      String toast = message(tree);
      assertTrue(toast.contains("shop-prod") && toast.contains(c.title()), tree);
      rig.run(app, "advance 5\nframe\nadvance 1\nframe\n");
    }
    rig.servers.heal(key);
    rig.run(app, "press role=button label=\"Try again\"\nframe\n" + SETTLE + "snap end\n");
    assertTrue(rows(rig.tree("end")).contains("  shop"), rig.tree("end"));
    assertFalse(rig.tree("end").contains("role=note"), rig.tree("end"));
    rig.noPassword();
  }

  @Test
  void aRefusedLoginLeadsBackToThePassword() throws Exception {
    rig.downloaded(SHOP);
    rig.servers.serve(PG, Provider.POSTGRESQL, "16.4", PG_OUTLINE, "s3cret");
    rig.secrets.stored.put(SHOP.id(), PASSWORD);
    var app = rig.app(SHOP);
    rig.run(app, START + open("shop-prod") + SETTLE + """
        snap refused
        press role=button label="Enter password…"
        frame
        advance 1
        frame
        press role=textbox label="Password"
        type "s3cret"
        press role=button label="Connect"
        frame
        advance 1
        frame
        """ + SETTLE + "snap end\n");
    assertTrue(rig.tree("refused").contains("\"Login refused\""), rig.tree("refused"));
    assertEquals(List.of(PASSWORD, "s3cret"), rig.servers.passwords);
    assertTrue(rows(rig.tree("end")).contains("  shop"), rig.tree("end"));
    assertFalse(rig.tree("end").contains("s3cret"));
    rig.noPassword();
  }

  @Test
  void eachLevelOpensWithItsLoadingRow() throws Exception {
    var app = rig.app(SHOP);
    rig.ready(app, SHOP);
    rig.run(app, START + open("shop-prod") + SETTLE);
    var schemas = rig.servers.hold("schemas " + PG + "/shop");
    rig.run(app, open("shop") + "snap loading\n");
    String loading = rig.tree("loading");
    assertTrue(loading.contains("\"Loading…\""), loading);
    schemas.countDown();
    rig.run(
        app,
        SETTLE + "snap schemas\n" + open("public") + SETTLE + "snap tables\n" + open("orders")
            + SETTLE + "snap columns\n");
    assertEquals(
        List.of(
            "shop-prod",
            "  shop",
            "    public",
            "    sales",
            "    information_schema",
            "    pg_catalog",
            "    pg_toast",
            "  analytics",
            "  postgres",
            "  template0",
            "  template1"),
        rows(rig.tree("schemas")));
    String tables = rig.tree("tables");
    assertEquals(
        List.of("      customers", "      orders", "      order_totals"),
        rows(tables).subList(3, 6));
    assertTrue(row(tables, "customers").contains("label=\"table\""), tables);
    assertTrue(row(tables, "order_totals").contains("label=\"view\""), tables);
    assertTrue(row(tables, "shop").contains("label=\"database\""), tables);
    assertTrue(row(tables, "public").contains("label=\"schema\""), tables);
    String columns = rig.tree("columns");
    assertEquals(
        List.of("        id", "        customer_id", "        placed_at", "        total"),
        rows(columns).subList(5, 9));
    // The type is the row's muted text, after its name.
    assertTrue(line(columns, "label=\"id\"").contains("value=\"bigint\""), columns);
    assertTrue(
        line(columns, "label=\"placed_at\"").contains("value=\"timestamp with time zone\""),
        columns);
    assertTrue(row(columns, "id").contains("label=\"key\""), columns);
    assertTrue(row(columns, "total").contains("label=\"column_single\""), columns);
    assertTrue(line(columns, "label=\"id\"").contains("level=5"), columns);
  }

  @Test
  void typingOnATableSkipsColumnsAndOtherSchemasUntilEnterOpensTheMatch() throws Exception {
    var app = rig.app(SHOP);
    rig.ready(app, SHOP);
    rig.run(
        app,
        START
            + open("shop-prod")
            + SETTLE
            + open("shop")
            + SETTLE
            + open("public")
            + SETTLE
            + open("sales")
            + SETTLE
            + open("orders")
            + SETTLE);
    var calls = List.copyOf(rig.servers.calls);
    assertNotNull(app.inputArea(), "The window needs text input before the first key arrives");
    // The next C in the tree is orders.customer_id. The table is above orders.
    rig.run(app, "type \"C\"\nframe\nsnap wrapped\n");
    assertTrue(line(rig.tree("wrapped"), "label=\"customers\"").contains("selected"));
    // Only sales has invoices. A miss leaves the selection where it was.
    rig.run(app, "key Escape\ntype \"inv\"\nframe\nsnap missed\n");
    assertTrue(line(rig.tree("missed"), "label=\"customers\"").contains("selected"));
    rig.run(app, "advance 1\ntype \"o\"\nframe\nsnap first\ntype \"O\"\nframe\nsnap next\n");
    assertTrue(line(rig.tree("first"), "label=\"orders\"").contains("selected"));
    assertTrue(line(rig.tree("next"), "label=\"order_totals\"").contains("selected"));
    assertTrue(app.state().tables(null).isEmpty());
    assertEquals(calls, rig.servers.calls);
    rig.run(app, "key Enter\nframe\n" + SETTLE);
    assertEquals("order_totals", app.state().tables(null).getFirst().table.name());
  }

  @Test
  void typingMoreOfANameRevealsATableOutsideTheVisibleRows() throws Exception {
    var outline = new StringBuilder("store\n  accounts\n  saved_archives\n  active\n");
    for (int i = 0; i < 50; i++) {
      outline.append("  item_").append(i).append('\n');
    }
    rig.servers.serve(MARIA, Provider.MARIADB, "11.4.2-MariaDB", outline + "  archives\n");
    var app = rig.app(INVENTORY);
    rig.ready(app, INVENTORY);
    rig.run(app, START + open("inventory") + SETTLE + open("store") + SETTLE + """
            press role=treeitem label="accounts"
            frame
            type "a"
            frame
            snap prefix
            advance 0.3
            type "R"
            frame
            snap refined
            key Escape
            type "ved"
            frame
            snap part
            """);
    assertTrue(line(rig.tree("prefix"), "label=\"active\"").contains("selected"));
    assertFalse(rig.tree("prefix").contains("label=\"archives\""));
    assertTrue(line(rig.tree("refined"), "label=\"archives\"").contains("selected"));
    assertTrue(line(rig.tree("part"), "label=\"saved_archives\"").contains("selected"));
    rig.run(app, "key Tab\nframe\nkey 0 control\nframe\ntype \"a\"\nframe\nsnap back\n");
    assertTrue(line(rig.tree("back"), "label=\"active\"").contains("selected"));
  }

  @Test
  void aServerWithoutSchemasHasItsTablesUnderTheDatabase() throws Exception {
    var app = rig.app(INVENTORY);
    rig.ready(app, INVENTORY);
    rig.run(app, START + open("inventory") + SETTLE + "snap databases\n");
    // The connection and its database share the name: the database is the second row.
    rig.run(
        app,
        "press #row-1\nkey ArrowRight\nframe\n" + SETTLE + open("stock") + SETTLE + "snap end\n");
    assertEquals(
        List.of(
            "inventory", "  inventory", "  information_schema", "  mysql", "  performance_schema"),
        rows(rig.tree("databases")));
    assertEquals(
        List.of(
            "inventory",
            "  inventory",
            "    items",
            "    stock",
            "      item_id",
            "      warehouse",
            "      quantity",
            "    low_stock",
            "    Routines",
            "  information_schema",
            "  mysql",
            "  performance_schema"),
        rows(rig.tree("end")));
    String end = rig.tree("end");
    assertTrue(row(end, "warehouse").contains("label=\"key\""), end);
    assertTrue(row(end, "low_stock").contains("label=\"view\""), end);
    assertFalse(rig.servers.calls.stream().anyMatch(c -> c.startsWith("schemas")), "no schemas");
  }

  @Test
  void aSecondDatabaseOpensASecondConnection() throws Exception {
    var app = rig.app(SHOP);
    rig.ready(app, SHOP);
    rig.run(
        app,
        START + open("shop-prod") + SETTLE + open("analytics") + SETTLE + open("tracking") + SETTLE
            + "snap end\n");
    assertEquals(
        List.of(
            "shop-prod",
            "  shop",
            "  analytics",
            "    tracking",
            "      events",
            "      Routines",
            "  postgres",
            "  template0",
            "  template1"),
        rows(rig.tree("end")));
    assertEquals(
        List.of(
            "open " + PG + "/shop",
            "databases " + PG,
            "open " + PG + "/analytics",
            "schemas " + PG + "/analytics",
            "tables " + PG + "/analytics.tracking"),
        rig.servers.calls);
    assertEquals(List.of(PASSWORD, PASSWORD), rig.servers.passwords);
  }

  @Test
  void aDatabaseThatCannotBeOpenedFailsAlone() throws Exception {
    var app = rig.app(SHOP);
    rig.ready(app, SHOP);
    rig.servers.fail(
        "open " + PG + "/postgres", FakeServers.notConnected(Failure.NO_SUCH_DATABASE));
    rig.run(
        app,
        START + open("shop-prod") + SETTLE + open("postgres") + SETTLE
            + "press role=treeitem label=\"The database could not be opened\"\nframe\nsnap failed\n"
            + open("analytics") + SETTLE + open("shop") + SETTLE + "snap end\n");
    String failed = rig.tree("failed");
    assertTrue(
        line(failed, "role=note").contains("label=\"The database could not be opened\""), failed);
    assertTrue(
        line(failed, "role=treeitem label=\"The database could not be opened\"")
            .contains(" invalid"),
        failed);
    assertTrue(
        failed.contains("The server has no database named postgres, or this user may not open it."),
        failed);
    List<String> end = rows(rig.tree("end"));
    assertTrue(end.contains("    tracking"), rig.tree("end"));
    assertTrue(end.contains("    public"), rig.tree("end"));
    assertTrue(end.contains("    The database could not be opened"), rig.tree("end"));
    rig.servers.heal("open " + PG + "/postgres");
    rig.run(
        app,
        "press role=treeitem label=\"The database could not be opened\"\nframe\n"
            + "press role=button label=\"Try again\"\nframe\n" + SETTLE + "snap again\n");
    assertTrue(rows(rig.tree("again")).contains("    reports"), rig.tree("again"));
  }

  @Test
  void twoConnectionsDoNotWaitForEachOther() throws Exception {
    var app = rig.app(SHOP, LEGACY);
    rig.ready(app, SHOP, LEGACY);
    var slow = rig.servers.hold("databases " + PG);
    rig.run(app, START + open("shop-prod") + open("legacy") + "snap both\n");
    // The other server's databases were read while the first still had not answered.
    eventually(() -> rig.servers.done.contains("databases " + MYSQL));
    assertEquals(1, slow.getCount());
    assertFalse(rig.servers.done.contains("databases " + PG));
    slow.countDown();
    rig.run(app, SETTLE + "snap end\n");
    assertEquals(
        List.of(
            "shop-prod",
            "  shop",
            "  analytics",
            "  postgres",
            "  template0",
            "  template1",
            "legacy",
            "  legacy",
            "  mysql",
            "  sys"),
        rows(rig.tree("end")));
  }

  @Test
  void readsOnOneConnectionNeverOverlapAndKeepTheirOrder() throws Exception {
    var app = rig.app(SHOP);
    rig.ready(app, SHOP);
    rig.run(
        app,
        START
            + open("shop-prod")
            + SETTLE
            + open("shop")
            + SETTLE
            + open("sales")
            + SETTLE
            + open("public")
            + SETTLE);
    var first = rig.servers.hold("columns " + PG + "/shop.public.customers");
    rig.run(
        app,
        open("customers") + open("orders") + open("order_totals") + open("invoices")
            + "snap asked\n");
    // The first call is in the server, held, while the others are asked for behind it.
    eventually(() -> rig.servers.calls.contains("columns " + PG + "/shop.public.customers"));
    first.countDown();
    rig.run(app, SETTLE + "snap end\n");
    assertFalse(rig.servers.overlapped, "two calls ran at once on one connection");
    var columns =
        rig.servers.calls.stream().filter(c -> c.startsWith("columns")).toList();
    assertEquals(
        List.of(
            "columns " + PG + "/shop.public.customers",
            "columns " + PG + "/shop.public.orders",
            "columns " + PG + "/shop.public.order_totals",
            "columns " + PG + "/shop.sales.invoices"),
        columns);
    assertTrue(rows(rig.tree("end")).contains("        amount"), rig.tree("end"));
  }

  @Test
  void eachCatalogFailureShowsAtItsNode() throws Exception {
    var app = rig.app(SHOP);
    rig.ready(app, SHOP);
    var key = "tables " + PG + "/shop.sales";
    var cases = List.of(
        new String[] {"NOT_FOUND", "Not found", "sales is no longer there, or this user may not"},
        new String[] {"ACCESS_DENIED", "Access denied", "The server does not let this user read"},
        new String[] {"WRONG_DATABASE", "Wrong database", "The connection is to another database"},
        new String[] {"CANCELLED", "Cancelled", "The server cancelled the read."},
        new String[] {"OTHER", "Could not be read", "The server could not tell what sales holds."});
    rig.run(app, START + open("shop-prod") + SETTLE + open("shop") + SETTLE);
    boolean first = true;
    for (var c : cases) {
      var failure = dev.hoori.db.core.catalog.CatalogException.Failure.valueOf(c[0]);
      rig.servers.fail(key, FakeServers.notRead(failure));
      String name = c[0].toLowerCase();
      rig.run(
          app,
          (first
                  ? open("sales") + SETTLE + "press role=treeitem label=\"" + c[1] + "\"\nframe\n"
                  : "press role=button label=\"Try again\"\nframe\n" + SETTLE)
              + "snap " + name + "\n");
      first = false;
      String tree = rig.tree(name);
      assertTrue(rows(tree).contains("      " + c[1]), tree);
      assertTrue(line(tree, "role=note").contains("label=\"" + c[1] + "\""), tree);
      assertTrue(tree.contains(c[2]), tree);
      assertTrue(tree.contains("the server's words for " + c[0]), tree);
      assertTrue(rows(tree).contains("    public"), "the rest stays: " + tree);
    }
    rig.servers.heal(key);
    rig.run(app, "press role=button label=\"Try again\"\nframe\n" + SETTLE + "snap end\n");
    assertTrue(rows(rig.tree("end")).contains("      invoices"), rig.tree("end"));
  }

  @Test
  void aLostConnectionMarksTheConnectionDisconnected() throws Exception {
    var app = rig.app(SHOP);
    rig.ready(app, SHOP);
    var key = "tables " + PG + "/shop.public";
    rig.servers.fail(key, FakeServers.notRead(CatalogException.Failure.CONNECTION_LOST));
    rig.run(
        app,
        START + open("shop-prod") + SETTLE + open("shop") + SETTLE + open("analytics") + SETTLE
            + open("public") + SETTLE + "snap lost\n");
    String lost = rig.tree("lost");
    assertEquals(List.of("shop-prod", "  Disconnected"), rows(lost));
    String lostToast = message(lost);
    assertTrue(
        lostToast.contains("shop-prod") && lostToast.contains("The connection was lost."), lost);
    assertTrue(
        lost.contains("The connection was lost: the server closed it, or the network to it"), lost);
    eventually(() -> rig.servers.closed.containsAll(List.of(PG + "/shop", PG + "/analytics")));
    rig.servers.heal(key);
    rig.run(app, "press role=button label=\"Try again\"\nframe\n" + SETTLE + "snap end\n");
    assertTrue(rows(rig.tree("end")).contains("  shop"), rig.tree("end"));
  }

  @Test
  void refreshReadsAgainAndForgetsWhatWasBelow() throws Exception {
    var app = rig.app(SHOP);
    rig.ready(app, SHOP);
    rig.run(
        app,
        START
            + open("shop-prod")
            + SETTLE
            + open("shop")
            + SETTLE
            + open("public")
            + SETTLE
            + open("orders")
            + SETTLE);
    rig.servers.serve(
        PG, Provider.POSTGRESQL, "16.4", PG_OUTLINE.replace("    orders\n", "    refunds\n"));
    rig.run(app, menu("public", "Refresh") + SETTLE + "snap end\n");
    var end = rows(rig.tree("end"));
    assertTrue(end.contains("      refunds"), rig.tree("end"));
    assertFalse(end.contains("      orders"), rig.tree("end"));
    assertFalse(end.stream().anyMatch(r -> r.contains("bigint")), "what was below went");
  }

  @Test
  void aConnectionWithOneToolShowsItDirectly() throws Exception {
    var local = ConnectionProfile.of(Provider.SQLITE)
        .withName("local")
        .withHost(dir.resolve("local.sqlite").toString())
        .withDatabase("main");
    var app = rig.app(local, DocumentConsoleTest.DOCS);
    rig.run(
        app,
        START + menu("local") + "snap file\nkey Escape\nframe\n" + menu("docs") + "snap docs\n");
    var file = rig.tree("file");
    var docs = rig.tree("docs");
    assertTrue(file.contains("role=menuitem label=\"Run SQL file…\""), file);
    assertFalse(file.contains("role=menuitem label=\"Server monitor\""), file);
    assertTrue(docs.contains("role=menuitem label=\"Server monitor\""), docs);
    assertFalse(docs.contains("role=menuitem label=\"Run SQL file…\""), docs);
    for (var menu : List.of(file, docs)) {
      assertFalse(menu.contains("role=menuitem label=\"Server tools\""), menu);
      assertFalse(menu.contains("role=menuitem label=\"Copy tables…\""), menu);
    }
  }

  @Test
  void aClosedConnectionCanConnectFromItsMenuAndTheSwitcherUsesTheSameProfile() throws Exception {
    var app = rig.app(SHOP);
    rig.ready(app, SHOP);
    rig.run(
        app,
        START + menu("shop-prod", "Connect") + SETTLE
            + menu("shop-prod", "New console") + SETTLE
            + "press #connection-switcher\nframe\nadvance 1\nframe\nsnap connected\n"
            + menuPath("Profile", "Copy name") + "snap copied\n");
    String connected = rig.tree("connected");
    assertTrue(connected.contains("role=menuitem label=\"Disconnect\""), connected);
    assertFalse(connected.contains("role=menuitem label=\"Connect\""), connected);
    assertEquals(
        "shop-prod", Files.readString(dir.resolve("out/copied.clipboard.txt")).strip());
  }

  @Test
  void copyNameCopiesTheNameAlone() throws Exception {
    var app = rig.app(SHOP);
    rig.ready(app, SHOP);
    rig.run(
        app,
        START + open("shop-prod") + SETTLE + open("shop") + SETTLE + open("public") + SETTLE
            + open("orders") + SETTLE + menu("placed_at", "Copy name")
            + "snap column\n" + menu("shop-prod", "Profile", "Copy name") + "snap connection\n");
    assertEquals(
        "placed_at",
        Files.readString(dir.resolve("out").resolve("column.clipboard.txt")).strip());
    assertEquals(
        "shop-prod",
        Files.readString(dir.resolve("out").resolve("connection.clipboard.txt")).strip());
  }

  /** The status bar counts the connections open, and turns while one more connects. */
  @Test
  void theStatusBarCountsTheConnectionsAndTurnsWhileOneConnects() throws Exception {
    var app = rig.app(SHOP, INVENTORY);
    rig.ready(app, SHOP, INVENTORY);
    var held = rig.servers.hold("open " + MARIA);
    rig.run(
        app,
        START + open("shop-prod") + SETTLE + open("inventory") + "frame\n".repeat(3)
            + "snap one\n");
    String one = line(rig.tree("one"), "#connected");
    assertTrue(one.contains("label=\"1 connected\"") && one.contains("value=\"busy\""), one);
    held.countDown();
    rig.run(app, SETTLE + "snap two\n");
    String two = line(rig.tree("two"), "#connected");
    assertTrue(two.contains("label=\"2 connected\"") && two.contains("value=\"ok\""), two);
  }

  @Test
  void disconnectClosesTheConnectionsAndFoldsTheNode() throws Exception {
    var app = rig.app(SHOP);
    rig.ready(app, SHOP);
    rig.run(app, START + open("shop-prod") + SETTLE + open("analytics") + SETTLE + "snap menu\n");
    rig.run(app, menu("shop-prod", "Disconnect") + "snap end\n");
    String end = rig.tree("end");
    assertEquals(List.of("shop-prod"), rows(end));
    assertTrue(row(end, "shop-prod").contains("expanded=false"), end);
    assertTrue(message(end).contains("Disconnected from shop-prod"), end);
    eventually(() -> rig.servers.closed.containsAll(List.of(PG + "/shop", PG + "/analytics")));
    assertFalse(app.state().catalog.active(SHOP.id()));
  }

  @Test
  void editingOrDeletingAConnectedConnectionAsksToDisconnectFirst() throws Exception {
    var app = rig.app(SHOP);
    rig.ready(app, SHOP);
    rig.run(
        app,
        START + open("shop-prod") + SETTLE + menu("shop-prod", "Profile", "Edit…") + "snap asked\n"
            + "press role=button label=\"Disconnect\"\nframe\nadvance 1\nframe\nawait\nframe\n"
            + "snap editing\nkey Escape\nframe\nadvance 1\nframe\n" + open("shop-prod") + SETTLE
            + menu("shop-prod", "Delete…") + "snap delete\n"
            + "press role=button label=\"Disconnect\"\nframe\nadvance 1\nframe\nsnap deleting\n");
    String asked = rig.tree("asked");
    assertTrue(line(asked, "role=dialog").contains("label=\"Disconnect shop-prod?\""), asked);
    assertTrue(asked.contains("shop-prod is connected. To edit it, HooriDB disconnects it first."));
    String editing = rig.tree("editing");
    assertTrue(line(editing, "role=dialog").contains("\"Edit connection\""), editing);
    assertEquals(List.of("shop-prod"), rows(editing));
    assertTrue(rig.tree("delete").contains("To delete it, HooriDB disconnects it first."));
    assertTrue(line(rig.tree("deleting"), "role=dialog").contains("\"Delete connection\""));
    assertFalse(app.state().catalog.active(SHOP.id()));
  }

  @Test
  void aResultForANodeRefreshedMeanwhileIsIgnored() throws Exception {
    var app = rig.app(SHOP);
    rig.ready(app, SHOP);
    rig.run(app, START + open("shop-prod") + SETTLE + open("shop") + SETTLE);
    rig.servers.dead = true; // the first read answers once the gate opens, cancelled or not
    var gate = rig.servers.hold("tables " + PG + "/shop.public");
    rig.run(app, open("public"));
    eventually(() -> rig.servers.calls.contains("tables " + PG + "/shop.public"));
    rig.servers.serve(
        PG, Provider.POSTGRESQL, "16.4", PG_OUTLINE.replace("    orders\n", "    refunds\n"));
    rig.run(app, menu("public", "Refresh"));
    gate.countDown();
    rig.run(app, SETTLE + "snap end\n");
    var end = rows(rig.tree("end"));
    // The first read answered with orders, after the refresh; only the second one counts.
    assertEquals(
        2, rig.servers.done.stream().filter(c -> c.startsWith("tables")).count());
    assertTrue(end.contains("      refunds"), rig.tree("end"));
    assertFalse(end.contains("      orders"), rig.tree("end"));
    assertFalse(rig.servers.overlapped);
  }

  @Test
  void aRefreshNeverStartsTheReadsItGivesUp() throws Exception {
    var app = rig.app(SHOP);
    rig.ready(app, SHOP);
    rig.run(
        app, START + open("shop-prod") + SETTLE + open("shop") + SETTLE + open("public") + SETTLE);
    var customers = "columns " + PG + "/shop.public.customers";
    var gate = rig.servers.hold(customers);
    rig.run(app, open("customers"));
    eventually(() -> rig.servers.calls.contains(customers));
    rig.run(app, open("orders") + menu("public", "Refresh"));
    // The read that runs is interrupted, which lets the lane go on at once: the one behind it has
    // left the lane by then.
    eventually(() -> rig.servers.interrupted.contains(customers));
    gate.countDown();
    rig.run(app, SETTLE);
    assertFalse(
        rig.servers.calls.contains("columns " + PG + "/shop.public.orders"),
        rig.servers.calls.toString());
  }

  @Test
  void closingTheWindowDoesNotWaitForAServer() throws Exception {
    var app = rig.app(SHOP);
    rig.ready(app, SHOP);
    rig.servers.dead = true; // the read does not even end when it is interrupted
    rig.servers.hold("databases " + PG);
    rig.run(app, START + open("shop-prod"));
    eventually(() -> rig.servers.calls.contains("databases " + PG)); // the read is in the server
    rig.run(app, "close\nframe\n");
    assertTrue(app.windows().all().isEmpty());
    app.await(Duration.ofSeconds(1)); // nothing of the app waits for the server
    assertTrue(rig.servers.closed.isEmpty(), "the connection closes once the read has ended");
  }

  /**
   * Shows that a cancel interrupts the lane's thread in the call, which the made-up server sees.
   * It does not show that a cancel goes through core to the server: the made-up server stands
   * where {@code Catalog} would, and core's own tests show its cancel against real rig.servers.
   */
  @Test
  void aRunningReadIsCancelledOnTheServer() throws Exception {
    var app = rig.app(SHOP);
    rig.ready(app, SHOP);
    rig.run(app, START + open("shop-prod") + SETTLE);
    var schemas = "schemas " + PG + "/shop";
    rig.servers.hold(schemas);
    rig.run(app, open("shop"));
    assertTrue(rig.servers.awaitCall(schemas, Duration.ofSeconds(5)), "the schema read started");
    rig.run(app, menu("shop-prod", "Disconnect"));
    eventually(() -> rig.servers.interrupted.contains(schemas));
    eventually(() -> rig.servers.closed.contains(PG + "/shop"));
  }

  /** Every node that cannot be read shows why, the connection's own databases too. */
  @Test
  void aFailedReadOfTheDatabasesShowsAtTheConnection() throws Exception {
    var app = rig.app(SHOP);
    rig.ready(app, SHOP);
    var key = "databases " + PG;
    rig.servers.fail(key, FakeServers.notRead(CatalogException.Failure.ACCESS_DENIED));
    rig.run(app, START + open("shop-prod") + SETTLE + "snap denied\n");
    String denied = rig.tree("denied");
    assertEquals(List.of("shop-prod", "  Access denied"), rows(denied));
    assertTrue(line(denied, "role=note").contains("label=\"Access denied\""), denied);
    assertTrue(denied.contains("The server does not let this user read what shop-prod holds."));
    rig.servers.heal(key);
    rig.run(app, "press role=button label=\"Try again\"\nframe\n" + SETTLE + "snap end\n");
    assertTrue(rows(rig.tree("end")).contains("  shop"), rig.tree("end"));
  }

  /** What a server says is checked against the password before anything of it is kept. */
  @Test
  void noFailureKeepsThePassword() throws Exception {
    var app = rig.app(SHOP);
    rig.ready(app, SHOP);
    var words = "the server repeats " + PASSWORD;
    rig.servers.fail(
        "tables " + PG + "/shop.public",
        dev.hoori.db.core.catalog.CatalogException.of(
            CatalogException.Failure.ACCESS_DENIED, words));
    rig.servers.fail(
        "open " + PG + "/analytics",
        dev.hoori.db.core.connect.ConnectionException.of(Failure.NO_SUCH_DATABASE, words));
    rig.servers.fail(
        "tables " + PG + "/shop.sales",
        dev.hoori.db.core.catalog.CatalogException.of(
            CatalogException.Failure.CONNECTION_LOST, words));
    rig.run(
        app,
        START + open("shop-prod") + SETTLE + open("shop") + SETTLE + open("public") + SETTLE
            + "press role=treeitem label=\"Access denied\"\nframe\nsnap denied\n"
            + open("analytics") + SETTLE
            + "press role=treeitem label=\"The database could not be opened\"\nframe\n"
            + "snap unopened\n");
    var kept = new StringBuilder();
    for (var live : app.state().catalog.lives.values()) {
      kept.append(live.phase).append(live.levels);
    }
    rig.run(app, open("sales") + SETTLE + "snap lost\n");
    for (var live : app.state().catalog.lives.values()) {
      kept.append(live.phase).append(live.levels);
    }
    assertTrue(rig.tree("denied").contains(ConnectionException.WITHHELD), rig.tree("denied"));
    assertTrue(rig.tree("unopened").contains(ConnectionException.WITHHELD), rig.tree("unopened"));
    assertTrue(rig.tree("lost").contains(ConnectionException.WITHHELD), rig.tree("lost"));
    assertTrue(kept.toString().contains("Lost["), kept.toString());
    assertFalse(kept.toString().contains(PASSWORD), kept.toString());
    rig.noPassword();
  }

  /** A refresh closes the connections to the databases it throws away, openings included. */
  @Test
  void aRefreshClosesAConnectionStillOpening() throws Exception {
    var app = rig.app(SHOP);
    rig.ready(app, SHOP);
    var key = "open " + PG + "/analytics";
    var opening = rig.servers.hold(key);
    rig.servers.fail(key, FakeServers.notConnected(Failure.NO_SUCH_DATABASE));
    rig.run(app, START + open("shop-prod") + SETTLE + open("analytics"));
    eventually(() -> rig.servers.calls.contains(key));
    rig.run(app, menu("shop-prod", "Refresh"));
    eventually(() -> rig.servers.interrupted.contains(key));
    opening.countDown();
    rig.servers.heal(key);
    rig.run(app, SETTLE + open("analytics") + SETTLE + "snap end\n");
    assertTrue(rows(rig.tree("end")).contains("    tracking"), rig.tree("end"));
    assertEquals(2, rig.servers.calls.stream().filter(key::equals).count());
  }

  /** A password from the keyring is wiped also when its delivery is cancelled. */
  @Test
  void aPasswordReadForADisconnectedConnectionIsWiped() throws Exception {
    rig.downloaded(SHOP);
    rig.secrets.stored.put(SHOP.id(), PASSWORD);
    var app = rig.app(SHOP);
    app.state().drivers.recommend(Driver.of(Provider.POSTGRESQL), FakeDrivers.VERSION);
    app.state()
        .drivers
        .load(app, Driver.of(Provider.POSTGRESQL), FakeDrivers.VERSION, d -> {}, e -> {});
    rig.run(app, START + open("shop-prod"));
    eventually(
        () -> rig.secrets.given.size() == 1); // the keyring answered; the app has not taken it
    rig.run(app, menu("shop-prod", "Disconnect") + SETTLE);
    var given = rig.secrets.given.getFirst();
    eventually(() -> new String(given).equals("\0".repeat(PASSWORD.length())));
    assertTrue(rig.servers.passwords.isEmpty(), "nothing connected");
  }

  /** A connection reported as gone is not used again, not even by the calls asked for behind. */
  @Test
  void aConnectionReportedAsGoneIsNotUsedAgain() throws Exception {
    var app = rig.app(SHOP);
    rig.ready(app, SHOP);
    rig.run(
        app, START + open("shop-prod") + SETTLE + open("shop") + SETTLE + open("public") + SETTLE);
    var first = "columns " + PG + "/shop.public.customers";
    var gate = rig.servers.hold(first);
    rig.servers.fail(first, FakeServers.notRead(CatalogException.Failure.CONNECTION_LOST));
    rig.run(app, open("customers") + open("orders"));
    eventually(() -> rig.servers.calls.contains(first));
    gate.countDown();
    rig.run(app, SETTLE + "snap end\n");
    assertEquals(List.of("shop-prod", "  Disconnected"), rows(rig.tree("end")));
    assertFalse(rig.servers.calls.contains("columns " + PG + "/shop.public.orders"), "used again");
    eventually(() -> rig.servers.closed.contains(PG + "/shop"));
  }

  /** A held open fails after the configured connect timeout, and the note names it. */
  @Test
  void aHeldOpenFailsAfterTheConfiguredConnectTimeout() throws Exception {
    new SettingsStore(dir.resolve("config"))
        .save(Settings.DEFAULT.withConnectTimeout(Duration.ofSeconds(1)));
    var app = rig.app(SHOP);
    rig.ready(app, SHOP);
    rig.servers.hold("open " + PG + "/shop");
    rig.run(app, START + open("shop-prod") + SETTLE + "snap timed\n");
    String timed = rig.tree("timed");
    assertTrue(timed.contains("No answer in time"), timed);
    assertTrue(timed.contains("did not answer on port 5432 within 1 second."), timed);
    assertEquals(List.of(Duration.ofSeconds(1)), rig.servers.timeouts);
  }

  @Test
  void foreignKeysShowOnColumnsAndUnderForeignKeysNodeAndEnterOpensRelatedTable() throws Exception {
    rig.servers.serve(PG, Provider.POSTGRESQL, "16.4", FK_OUTLINE);
    var app = rig.app(SHOP);
    rig.ready(app, SHOP);
    rig.run(
        app,
        START
            + open("shop-prod")
            + SETTLE
            + open("shop")
            + SETTLE
            + open("public")
            + SETTLE
            + open("orders")
            + SETTLE
            + open("Foreign keys")
            + open("References")
            + open("Referenced by")
            + "snap foreign-keys-tree\n");
    var fkTree = rig.tree("foreign-keys-tree");
    assertEquals(
        List.of(
            "shop-prod",
            "  shop",
            "    public",
            "      customers",
            "      orders",
            "        id",
            "        customer_id",
            "        parent_id",
            "        region_a",
            "        region_b",
            "        total",
            "        Foreign keys",
            "          References",
            "            orders_customer_id_fkey",
            "            orders_parent_id_fkey",
            "            region_fk",
            "          Referenced by",
            "            order_items_order_id_fkey",
            "            orders_parent_id_fkey",
            "      order_items",
            "      order_totals",
            "      Routines",
            "    billing"),
        rows(fkTree));

    // Column icons and details: key columns show link icon and target(s), plain columns only type.
    assertTrue(
        row(fkTree, "id").contains("label=\"" + Symbol.KEY.label() + "\""), row(fkTree, "id"));
    assertTrue(row(fkTree, "id").contains("\"bigint\""), row(fkTree, "id"));
    assertFalse(row(fkTree, "id").contains("→"), row(fkTree, "id"));
    assertTrue(
        row(fkTree, "customer_id").contains("label=\"foreign key\""), row(fkTree, "customer_id"));
    assertTrue(
        row(fkTree, "customer_id").contains("\"integer → customers.id\""),
        row(fkTree, "customer_id"));
    assertTrue(
        row(fkTree, "parent_id").contains("label=\"foreign key\""), row(fkTree, "parent_id"));
    assertTrue(
        row(fkTree, "parent_id").contains("\"bigint → orders.id\""), row(fkTree, "parent_id"));
    assertTrue(
        row(fkTree, "region_a").contains("\"integer → billing.regions.a\""),
        row(fkTree, "region_a"));
    assertTrue(
        row(fkTree, "region_b").contains("\"integer → billing.regions.b\""),
        row(fkTree, "region_b"));
    assertTrue(
        row(fkTree, "total").contains("label=\"" + Symbol.COLUMN_SINGLE.label() + "\""),
        row(fkTree, "total"));
    assertTrue(row(fkTree, "total").contains("\"numeric(12,2)\""), row(fkTree, "total"));

    // Foreign keys node, group icons, and constraint rows with mapping and non-default rules.
    assertTrue(
        row(fkTree, "Foreign keys").contains("label=\"" + Symbol.LINK.label() + "\""),
        row(fkTree, "Foreign keys"));
    assertTrue(
        row(fkTree, "References").contains("label=\"" + Symbol.ARROW_RIGHT.label() + "\""),
        row(fkTree, "References"));
    assertTrue(
        row(fkTree, "Referenced by").contains("label=\"" + Symbol.ARROW_LEFT.label() + "\""),
        row(fkTree, "Referenced by"));
    assertTrue(
        row(fkTree, "orders_customer_id_fkey").contains("label=\"" + Symbol.LINK.label() + "\""),
        row(fkTree, "orders_customer_id_fkey"));
    assertTrue(
        row(fkTree, "orders_customer_id_fkey")
            .contains("\"(customer_id) → customers(id) · ON DELETE CASCADE\""),
        row(fkTree, "orders_customer_id_fkey"));
    assertTrue(
        row(fkTree, "region_fk")
            .contains("\"(region_a, region_b) → billing.regions(a, b) · ON DELETE RESTRICT\""),
        row(fkTree, "region_fk"));
    assertTrue(
        row(fkTree, "order_items_order_id_fkey")
            .contains("\"order_items(order_id) → (id) · ON DELETE CASCADE\""),
        row(fkTree, "order_items_order_id_fkey"));

    // Enter on an outgoing entry opens the referenced table; Enter on incoming opens referencing.
    rig.run(
        app,
        "press role=treeitem label=\"orders_customer_id_fkey\"\nkey Enter\nframe\n"
            + SETTLE
            + "snap opened-ref\n");
    assertTrue(
        line(rig.tree("opened-ref"), "role=tab label=\"customers\"").contains("selected"),
        rig.tree("opened-ref"));

    rig.run(
        app,
        "press role=treeitem label=\"order_items_order_id_fkey\"\nkey Enter\nframe\n"
            + SETTLE
            + "snap opened-inc\n");
    assertTrue(
        line(rig.tree("opened-inc"), "role=tab label=\"order_items\"").contains("selected"),
        rig.tree("opened-inc"));

    // A column that is both primary key and foreign key shows the foreign key's icon, in the
    // primary key's color, and its target.
    rig.run(app, open("order_items") + SETTLE + "snap pk-fk\n");
    var pkFk = rig.tree("pk-fk");
    assertTrue(row(pkFk, "order_id").contains("label=\"foreign key\""), row(pkFk, "order_id"));
    assertTrue(row(pkFk, "order_id").contains("\"bigint → orders.id\""), row(pkFk, "order_id"));
  }

  @Test
  void mariadbHidesRestrictRuleAsDefaultInTree() throws Exception {
    rig.servers.serve(MARIA, Provider.MARIADB, "11.4.2-MariaDB", """
        warehouse
          items
            *id: int(11)
          stock
            *item_id: int(11) > items.id on delete restrict on update cascade
        """);
    var app = rig.app(INVENTORY);
    rig.ready(app, INVENTORY);
    rig.run(
        app,
        START
            + open("inventory")
            + SETTLE
            + open("warehouse")
            + SETTLE
            + open("stock")
            + SETTLE
            + open("Foreign keys")
            + open("References")
            + "snap maria-fk\n");
    var mariaFk = row(rig.tree("maria-fk"), "stock_item_id_fkey");
    assertTrue(mariaFk.contains("\"(item_id) → items(id) · ON UPDATE CASCADE\""), mariaFk);
    assertFalse(mariaFk.contains("RESTRICT"), mariaFk);
  }

  @Test
  void refreshReadsForeignKeysAgainAndKeyFailureKeepsColumns() throws Exception {
    rig.servers.serve(PG, Provider.POSTGRESQL, "16.4", FK_OUTLINE);
    var app = rig.app(SHOP);
    rig.ready(app, SHOP);
    var ordersKey = "foreign keys " + PG + "/shop.public.orders";
    var customersKey = "foreign keys " + PG + "/shop.public.customers";
    rig.servers.fail(customersKey, FakeServers.notRead(CatalogException.Failure.ACCESS_DENIED));
    rig.run(
        app,
        START
            + open("shop-prod")
            + SETTLE
            + open("shop")
            + SETTLE
            + open("public")
            + SETTLE
            + open("orders")
            + SETTLE
            + open("customers")
            + SETTLE
            + "snap initial\n");
    assertEquals(
        1,
        rig.servers.calls.stream().filter(ordersKey::equals).count(),
        rig.servers.calls.toString());
    // customers' key read failed alone: its columns are still shown, no Foreign keys node, not
    // cached.
    var initial = rig.tree("initial");
    assertTrue(rows(initial).contains("        name"), initial);
    assertEquals(
        1, rows(initial).stream().filter("        Foreign keys"::equals).count(), initial);
    var pub = new dev.hoori.db.core.catalog.Schema(
        new dev.hoori.db.core.catalog.Database("shop", false), "public", false);
    var customers = new dev.hoori.db.core.catalog.Table(
        pub, "customers", dev.hoori.db.core.catalog.Table.Kind.TABLE);
    assertEquals(null, app.state().catalog.foreignKeys(SHOP.id(), customers));

    // Refresh on orders reads its foreign keys again.
    rig.run(app, menu("orders", "Refresh") + SETTLE);
    assertEquals(
        2,
        rig.servers.calls.stream().filter(ordersKey::equals).count(),
        rig.servers.calls.toString());

    // Healing customers and refreshing it reads and caches its keys.
    rig.servers.heal(customersKey);
    rig.run(app, menu("customers", "Refresh") + SETTLE);
    assertEquals(1, app.state().catalog.foreignKeys(SHOP.id(), customers).size());
  }

  @Test
  void openingATableTabAndExpandingAViewReadNoForeignKeys() throws Exception {
    rig.servers.serve(PG, Provider.POSTGRESQL, "16.4", FK_OUTLINE);
    var app = rig.app(SHOP);
    rig.ready(app, SHOP);
    rig.run(
        app,
        START
            + open("shop-prod")
            + SETTLE
            + open("shop")
            + SETTLE
            + open("public")
            + SETTLE
            + "press role=treeitem label=\"orders\"\nkey Enter\nframe\n"
            + SETTLE
            // A double press opens the table's tab and leaves its columns shut.
            + "press role=treeitem label=\"customers\" clicks 2\nframe\n"
            + SETTLE
            + open("order_totals")
            + SETTLE
            + "snap end\n");
    assertTrue(
        rig.servers.calls.stream()
            .anyMatch(c -> c.startsWith("read " + PG + "/shop.public.orders ")),
        rig.servers.calls.toString());
    assertTrue(
        rig.servers.calls.stream()
            .anyMatch(c -> c.startsWith("read " + PG + "/shop.public.customers ")),
        rig.servers.calls.toString());
    assertTrue(
        rig.servers.calls.contains("columns " + PG + "/shop.public.order_totals"),
        rig.servers.calls.toString());
    assertFalse(
        rig.servers.calls.stream().anyMatch(c -> c.startsWith("foreign keys ")),
        rig.servers.calls.toString());
    assertFalse(
        rig.servers.calls.stream().anyMatch(c -> c.startsWith("indexes ")),
        rig.servers.calls.toString());
  }

  @Test
  void indexesShowUnderIndexesNodeBesideForeignKeysWithDetailsIconsAndCopyName() throws Exception {
    rig.servers.serve(PG, Provider.POSTGRESQL, "16.4", INDEX_OUTLINE);
    var app = rig.app(SHOP);
    rig.ready(app, SHOP);
    rig.run(
        app,
        START
            + open("shop-prod")
            + SETTLE
            + open("shop")
            + SETTLE
            + open("public")
            + SETTLE
            + open("orders")
            + SETTLE
            + open("Indexes")
            + open("notes")
            + SETTLE
            + "snap indexes-tree\n");
    var idxTree = rig.tree("indexes-tree");
    assertEquals(
        List.of(
            "shop-prod",
            "  shop",
            "    public",
            "      customers",
            "      orders",
            "        id",
            "        customer_id",
            "        placed_at",
            "        code",
            "        Foreign keys",
            "        Indexes",
            "          orders_pkey",
            "          orders_code_expr_idx",
            "          orders_customer_placed_idx",
            "      notes",
            "        body",
            "      Routines"),
        rows(idxTree));

    // Icons and muted details for Indexes and its leaf entries.
    assertTrue(
        row(idxTree, "Indexes").contains("label=\"" + Symbol.KEY_MULTIPLE.label() + "\""),
        row(idxTree, "Indexes"));
    assertTrue(
        row(idxTree, "orders_pkey").contains("label=\"" + Symbol.KEY.label() + "\""),
        row(idxTree, "orders_pkey"));
    assertTrue(
        row(idxTree, "orders_pkey").contains("\"(id) · primary key\""),
        row(idxTree, "orders_pkey"));
    assertTrue(
        row(idxTree, "orders_code_expr_idx")
            .contains("label=\"" + Symbol.KEY_MULTIPLE.label() + "\""),
        row(idxTree, "orders_code_expr_idx"));
    assertTrue(
        row(idxTree, "orders_code_expr_idx").contains("\"(lower(code)) · unique\""),
        row(idxTree, "orders_code_expr_idx"));
    assertTrue(
        row(idxTree, "orders_customer_placed_idx").contains("\"(customer_id, placed_at)\""),
        row(idxTree, "orders_customer_placed_idx"));

    // Enter on an index row opens no tab; Copy name copies the index name.
    int tabsBefore = app.state().tabs.main().active().tabs().size();
    rig.run(
        app,
        "press role=treeitem label=\"orders_customer_placed_idx\"\nkey Enter\nframe\n"
            + menu("orders_customer_placed_idx", "Copy name"));
    assertEquals(tabsBefore, app.state().tabs.main().active().tabs().size());
    assertEquals("orders_customer_placed_idx", app.clipboard().read());

    // Refresh on Indexes refreshes the parent table and re-reads its indexes.
    var ordersIdx = "indexes " + PG + "/shop.public.orders";
    assertEquals(
        1,
        rig.servers.calls.stream().filter(ordersIdx::equals).count(),
        rig.servers.calls.toString());
    rig.run(app, menu("Indexes", "Refresh") + SETTLE);
    assertEquals(
        2,
        rig.servers.calls.stream().filter(ordersIdx::equals).count(),
        rig.servers.calls.toString());
  }

  @Test
  void refreshReadsIndexesAgainAndIndexFailureKeepsColumnsAndForeignKeys() throws Exception {
    rig.servers.serve(PG, Provider.POSTGRESQL, "16.4", INDEX_OUTLINE);
    var app = rig.app(SHOP);
    rig.ready(app, SHOP);
    var customersIdx = "indexes " + PG + "/shop.public.customers";
    rig.servers.fail(customersIdx, FakeServers.notRead(CatalogException.Failure.ACCESS_DENIED));
    rig.run(
        app,
        START
            + open("shop-prod")
            + SETTLE
            + open("shop")
            + SETTLE
            + open("public")
            + SETTLE
            + open("customers")
            + SETTLE
            + "snap initial\n");
    var initial = rig.tree("initial");
    assertTrue(rows(initial).contains("        email"), initial);
    assertTrue(rows(initial).contains("        Foreign keys"), initial);
    assertFalse(rows(initial).contains("        Indexes"), initial);
    var pub = new dev.hoori.db.core.catalog.Schema(
        new dev.hoori.db.core.catalog.Database("shop", false), "public", false);
    var customers = new dev.hoori.db.core.catalog.Table(
        pub, "customers", dev.hoori.db.core.catalog.Table.Kind.TABLE);
    assertEquals(null, app.state().catalog.indexes(SHOP.id(), customers));

    rig.servers.heal(customersIdx);
    rig.run(app, menu("customers", "Refresh") + SETTLE + "snap healed\n");
    assertEquals(2, app.state().catalog.indexes(SHOP.id(), customers).size());
    assertTrue(rows(rig.tree("healed")).contains("        Indexes"), rig.tree("healed"));
  }

  @Test
  void mongoDbIndexesShowUnderIndexesNodeWithDetailsAndRefusedReadKeepsFields() throws Exception {
    rig.servers.serve(DocumentConsoleTest.MONGO, Provider.MONGODB, "8.0.4", MONGO_INDEX_OUTLINE);
    var customersIdx = "indexes " + DocumentConsoleTest.MONGO + "/hoori.customers";
    rig.servers.fail(customersIdx, FakeServers.notRead(CatalogException.Failure.ACCESS_DENIED));
    var docs = DocumentConsoleTest.DOCS;
    var app = rig.app(docs);
    rig.ready(app, docs);
    rig.run(
        app,
        START
            + open(docs.name())
            + SETTLE
            + open("hoori")
            + SETTLE
            + open("orders")
            + SETTLE
            + open("Indexes")
            + open("customers")
            + SETTLE
            + open("paid_orders")
            + SETTLE
            + "snap mongo-indexes\n");
    var idxTree = rig.tree("mongo-indexes");
    assertEquals(
        List.of(
            "docs",
            "  hoori",
            "    orders",
            "      _id",
            "      customer",
            "      total",
            "      expiresAt",
            "      Indexes",
            "        _id_",
            "        customer_1_total_-1",
            "        expiresAt_1",
            "    customers",
            "      _id",
            "      name",
            "      email",
            "      tags",
            "    paid_orders",
            "      _id",
            "      total"),
        rows(idxTree));

    assertTrue(
        row(idxTree, "_id_").contains("label=\"" + Symbol.KEY.label() + "\""),
        row(idxTree, "_id_"));
    assertTrue(row(idxTree, "_id_").contains("\"(_id: 1) · primary key\""), row(idxTree, "_id_"));
    assertTrue(
        row(idxTree, "customer_1_total_-1").contains("\"(customer: 1, total: -1) · partial\""),
        row(idxTree, "customer_1_total_-1"));
    assertTrue(
        row(idxTree, "expiresAt_1").contains("\"(expiresAt: 1) · TTL 3600 s\""),
        row(idxTree, "expiresAt_1"));
    assertFalse(
        rig.servers.calls.contains("indexes " + DocumentConsoleTest.MONGO + "/hoori.paid_orders"),
        rig.servers.calls.toString());

    // Healing customers' index read and refreshing shows unique, sparse and text indexes.
    rig.servers.heal(customersIdx);
    rig.run(
        app,
        "press role=treeitem label=\"orders\"\nkey ArrowLeft\nframe\n"
            + menu("customers", "Refresh")
            + SETTLE
            + open("Indexes")
            + "snap healed\n");
    var healed = rig.tree("healed");
    assertTrue(
        row(healed, "email_1").contains("\"(email: 1) · unique · sparse\""),
        row(healed, "email_1"));
    assertTrue(
        row(healed, "name_text_tags_text").contains("\"(name: text, tags: text)\""),
        row(healed, "name_text_tags_text"));
  }
}
