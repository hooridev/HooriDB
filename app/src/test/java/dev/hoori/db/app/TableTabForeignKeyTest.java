package dev.hoori.db.app;

import static dev.hoori.db.app.CatalogTreeTest.INVENTORY;
import static dev.hoori.db.app.CatalogTreeTest.MARIA;
import static dev.hoori.db.app.CatalogTreeTest.PG;
import static dev.hoori.db.app.CatalogTreeTest.SETTLE;
import static dev.hoori.db.app.CatalogTreeTest.START;
import static dev.hoori.db.app.CatalogTreeTest.eventually;
import static dev.hoori.db.app.CatalogTreeTest.menu;
import static dev.hoori.db.app.CatalogTreeTest.open;
import static dev.hoori.db.app.ConnectionsTest.line;
import static dev.hoori.db.app.ConsoleTransactions.OPENED;
import static dev.hoori.db.app.TableTabTest.cell;
import static dev.hoori.db.app.TableTabTest.table;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rethinkj.ui.App;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.data.Binary;
import dev.hoori.db.core.data.Cut;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.OptionalLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Following foreign keys from a SQL table tab's grid context menu: outgoing, incoming, composite,
 * cross-database, multiple keys on one column, disabled states, reused tabs with pending edits,
 * kept ORDER BY, and self-references.
 */
class TableTabForeignKeyTest {

  private static final String SHOWN = "frame\nadvance 1\nframe\n";
  private static final String ORDERS = PG + "/shop.public.orders";
  private static final String CUSTOMERS = PG + "/shop.public.customers";
  private static final String REGIONS = PG + "/shop.billing.regions";
  private static final String ORDER_ITEMS = PG + "/shop.public.order_items";
  private static final String NOTES = PG + "/shop.public.notes";
  private static final String TAGS = PG + "/shop.public.tags";

  private static final String FK_OUTLINE = """
      shop
        public
          customers
            *id: integer
            name: text
          partners
            *id: integer
            name: text
          orders
            *id: bigint
            total: numeric(12,2)
            customer_id: integer > customers.id on delete cascade
            parent_id: bigint > orders.id on update set null
            region_a: integer > region_fk: billing.regions.a on delete restrict
            region_b: text > region_fk: billing.regions.b
            dual_id: integer > fk_cust: customers.id > fk_part: partners.id
          order_items
            *order_id: bigint > orders.id on delete cascade
            *line: integer
          notes
            *id: integer
            tag_code: text > tags.code
            raw_key: bytea > blobs.k
          tags
            *code: text
            label: text
          blobs
            *k: bytea
            note: text
        billing
          regions
            *a: integer
            *b: text
            label: text
      """;

  @TempDir
  Path dir;

  private final TableTabTest t = new TableTabTest();
  private CatalogTreeTest c;
  private FakeServers servers;

  @BeforeEach
  void setUp() throws Exception {
    t.dir = dir;
    t.setUp();
    c = t.c;
    servers = t.servers;
    servers.serve(PG, Provider.POSTGRESQL, "16.4", FK_OUTLINE);
    servers.values(CUSTOMERS, List.of(List.of(10L, "Alice"), List.of(20L, "Bob")));
    servers.values(CUSTOMERS + " WHERE \"id\" = 10", List.of(List.of(10L, "Alice")));
    servers.values(CUSTOMERS + " WHERE \"id\" = 20", List.of(List.of(20L, "Bob")));
    servers.values(
        CUSTOMERS + " WHERE \"id\" = 20 ORDER BY \"name\" DESC", List.of(List.of(20L, "Bob")));
    servers.values(
        CUSTOMERS + " ORDER BY \"name\" DESC", List.of(List.of(20L, "Bob"), List.of(10L, "Alice")));
    servers.values(
        ORDERS,
        List.of(
            Arrays.asList(1L, "50.00", 10L, 2L, 100L, "eu", 20L),
            Arrays.asList(2L, "25.00", null, null, 100L, null, 10L)));
    servers.values(
        ORDERS + " WHERE \"id\" = 2",
        List.of(Arrays.asList(2L, "25.00", null, null, 100L, null, 10L)));
    servers.values(
        ORDERS + " WHERE \"parent_id\" = 1",
        List.of(Arrays.asList(3L, "10.00", 10L, 1L, 100L, "eu", 10L)));
    servers.values(
        REGIONS + " WHERE \"a\" = 100 AND \"b\" = 'eu'", List.of(List.of(100L, "eu", "Europe")));
    servers.values(
        ORDERS + " WHERE \"region_a\" = 100 AND \"region_b\" = 'eu'",
        List.of(Arrays.asList(1L, "50.00", 10L, 2L, 100L, "eu", 20L)));
    servers.values(
        ORDER_ITEMS + " WHERE \"order_id\" = 1", List.of(List.of(1L, 1L), List.of(1L, 2L)));
    servers.values(
        NOTES,
        List.of(
            Arrays.asList(1L, "vip", new Binary(new byte[] {0x01, 0x02}, 2)),
            Arrays.asList(
                2L,
                new Cut("x".repeat(1024), OptionalLong.of(2000)),
                new Binary(new byte[] {0x01}, 2000))));
    servers.values(TAGS + " WHERE \"code\" = 'vip'", List.of(List.of("vip", "VIP")));
  }

  @AfterEach
  void tearDown() throws Exception {
    t.tearDown();
  }

  private App<State> openOrders() throws Exception {
    var app = t.shop();
    c.run(app, open("orders") + SETTLE + table("orders") + SETTLE);
    return app;
  }

  private static String rightClick(int row, int col) {
    return "press #cell-" + row + "-" + col + " right\n" + SHOWN;
  }

  private TableTab tabNamed(App<State> app, String tableName) {
    return app.state().tables(null).stream()
        .filter(x -> x.table.name().equals(tableName))
        .findFirst()
        .orElseThrow();
  }

  @Test
  void previewReadsOnlyOnRequestAndReturnsToTheSameCell() throws Exception {
    var app = t.shop();
    c.run(app, table("orders") + SETTLE + "press #cell-0-2\n" + SHOWN);
    var tab = tabNamed(app, "orders");
    assertFalse(servers.calls.contains("foreign keys " + ORDERS));
    c.run(app, "key Q control\n" + SHOWN + SETTLE + "snap preview\n");
    String preview = c.tree("preview");
    assertTrue(line(preview, "role=listitem label=\"name\"").contains("value=\"Alice\""), preview);
    assertTrue(
        servers.calls.contains("read " + CUSTOMERS + " 0-2 WHERE \"id\" = 10"),
        servers.calls.toString());
    assertEquals(1, app.state().tables(null).size());
    c.run(app, "key Escape\n" + SHOWN + "snap back\n");
    assertFalse(c.tree("back").contains("#related-close"));
    assertEquals(0, tab.selection.row());
    assertEquals(2, tab.selection.column());
    c.run(app, "key ArrowRight\n" + SHOWN);
    assertEquals(3, tab.selection.column());
    assertEquals(
        1, servers.calls.stream().filter(x -> x.startsWith("read " + CUSTOMERS)).count());
  }

  @Test
  void previewAndHeaderInfoFollowTheVisibleColumnWhenAnEarlierOneIsHidden() throws Exception {
    var app = openOrders();
    c.run(
        app,
        TableTabTest.header(1, "Column layout", "Hide column")
            + "press #cell-0-1\nkey ArrowUp alt\n" + SHOWN + "snap header-info\n");
    String header = c.tree("header-info");
    assertTrue(header.contains("role=dialog label=\"customer_id integer\""), header);
    c.run(
        app,
        "key Escape\n" + SHOWN + "key Q control\n" + SHOWN + SETTLE
            + "snap customer-after-hide\npress #related-close\n" + SHOWN);
    String customer = c.tree("customer-after-hide");
    assertTrue(customer.contains("value=\"Alice\""), customer);
    var tab = tabNamed(app, "orders");
    assertEquals(1, tab.selection.column());
    assertEquals(2, tab.layout.column(tab.selection.column()));
  }

  @Test
  void closingWhileTheKeysLoadNeverStartsTheTargetRead() throws Exception {
    var app = t.shop();
    c.run(app, table("orders") + SETTLE);
    var request = "foreign keys " + ORDERS;
    var gate = servers.hold(request);
    try {
      c.run(app, "press #cell-0-2\nkey Q control\n" + SHOWN);
      eventually(() -> servers.calls.contains(request));
      c.run(app, "key Escape\n" + SHOWN);
    } finally {
      gate.countDown();
    }
    c.run(app, SETTLE + "snap after-keys\n");
    assertFalse(c.tree("after-keys").contains("#related-close"));
    assertFalse(servers.calls.stream().anyMatch(x -> x.startsWith("read " + CUSTOMERS)));
  }

  @Test
  void aNarrowPreviewUsesTheGridSpaceAndRestoresKeyboardFocus() throws Exception {
    var app = openOrders();
    c.run(
        app,
        "size 640 400\nframe\npress #cell-0-2\nkey Q control\n" + SHOWN + SETTLE
            + "snap narrow-preview\nkey Escape\n" + SHOWN
            + "key ArrowDown\nframe\nsnap restored\n");
    String preview = c.tree("narrow-preview");
    assertTrue(preview.contains("value=\"Alice\""), preview);
    assertFalse(preview.contains("#grid role=grid"), preview);
    assertTrue(line(c.tree("restored"), "#grid role=grid").contains("focused"), c.tree("restored"));
    assertEquals(1, tabNamed(app, "orders").selection.row());
    assertEquals(2, tabNamed(app, "orders").selection.column());
  }

  @Test
  void compositePreviewDraftsAQuotedJoinWithoutRunningIt() throws Exception {
    var app = openOrders();
    c.run(
        app,
        "press #cell-0-4\n" + SHOWN + "press #related-0-4\n" + SHOWN + SETTLE + "snap region\n");
    String region = c.tree("region");
    assertTrue(region.contains("value=\"Europe\""), region);
    c.run(app, "press #related-join\n" + SHOWN + SETTLE);
    var tab = tabNamed(app, "orders");
    var console = app.state().consoles(tab.id).getFirst();
    assertEquals("shop", console.database);
    assertEquals("""
        SELECT src.*, ref.*
        FROM "public"."orders" AS src
        JOIN "billing"."regions" AS ref
          ON src."region_a" = ref."a"
          AND src."region_b" = ref."b"
        """.stripTrailing(), console.text);
    assertTrue(console.outputs.isEmpty());
    assertEquals(app.state().tabs.groupOf(tab), app.state().tabs.groupOf(console));
  }

  @Test
  void nullAndAmbiguousKeysDoNotGuessATarget() throws Exception {
    var app = openOrders();
    c.run(app, "press #cell-1-2\nkey Q control\n" + SHOWN + SETTLE + "snap missing\n");
    assertTrue(c.tree("missing").contains("complete, committed key"), c.tree("missing"));
    c.run(
        app,
        "key Escape\n" + SHOWN + rightClick(0, 6)
            + "press role=menuitem label=\"Preview related row\"\n" + SHOWN + SETTLE
            + "snap choices\n");
    String choices = c.tree("choices");
    assertTrue(choices.contains("(dual_id) → customers(id)"), choices);
    assertTrue(choices.contains("(dual_id) → partners(id)"), choices);
    assertFalse(servers.calls.stream().anyMatch(x -> x.startsWith("read " + CUSTOMERS)));
    c.run(
        app,
        "press role=button label=\"(dual_id) → customers(id)\"\n" + SHOWN + SETTLE
            + "press #related-open\n" + SHOWN + SETTLE);
    assertEquals("\"id\" = 20", tabNamed(app, "customers").filter.where());
  }

  @Test
  void movingAwayFromAPendingPreviewDiscardsTheRead() throws Exception {
    var app = openOrders();
    String call = "read " + CUSTOMERS + " 0-2 WHERE \"id\" = 10";
    var gate = servers.hold(call);
    try {
      c.run(app, "press #cell-0-2\nkey Q control\n" + SHOWN);
      eventually(() -> servers.calls.contains(call));
      c.run(app, "key ArrowDown\n" + SHOWN);
    } finally {
      gate.countDown();
    }
    c.run(app, SETTLE + "snap moved\n");
    assertFalse(c.tree("moved").contains("#related-close"), c.tree("moved"));
    assertEquals(1, tabNamed(app, "orders").selection.row());
    assertEquals(
        1, servers.calls.stream().filter(x -> x.startsWith("read " + CUSTOMERS)).count());
  }

  @Test
  void contextMenuShowsOutgoingAndIncomingKeysAndReadsMissingKeysOnDemand() throws Exception {
    // Open orders WITHOUT expanding it in the tree: opening the tab does not read foreign keys.
    var app = t.shop();
    c.run(app, table("orders") + SETTLE);
    assertFalse(
        servers.calls.stream().anyMatch(call -> call.startsWith("foreign keys ")),
        servers.calls.toString());

    // Right-clicking customer_id (col 2) triggers reading foreign keys on demand; once settled,
    // both "Go to customers" and "Referenced by" appear in the open menu.
    c.run(app, rightClick(0, 2) + SETTLE + "snap key-col\n");
    String keyCol = c.tree("key-col");
    assertTrue(servers.calls.contains("foreign keys " + ORDERS), servers.calls.toString());
    assertFalse(
        line(keyCol, "role=menuitem label=\"Go to customers\"").contains("disabled"), keyCol);
    assertTrue(keyCol.contains("role=menuitem label=\"Referenced by\""), keyCol);
    assertTrue(keyCol.contains("role=menuitem label=\"Refresh\""), keyCol);

    // Open Referenced by submenu: shows both incoming keys with referencing columns.
    c.run(app, "press role=menuitem label=\"Referenced by\"\n" + SHOWN + "snap incoming\n");
    String incoming = c.tree("incoming");
    assertTrue(incoming.contains("role=menuitem label=\"order_items (order_id → id)\""), incoming);
    assertTrue(incoming.contains("role=menuitem label=\"orders (parent_id → id)\""), incoming);

    // Choose order_items (order_id → id): opens order_items tab filtered to "order_id" = 1.
    c.run(
        app,
        "press role=menuitem label=\"order_items (order_id → id)\"\n" + SHOWN + SETTLE
            + "snap items-tab\n");
    String itemsTree = c.tree("items-tab");
    assertTrue(line(itemsTree, "role=tab label=\"order_items\"").contains("selected"), itemsTree);
    assertEquals("\"order_id\" = 1", tabNamed(app, "order_items").filter.where());
    assertTrue(
        servers.calls.contains("read " + ORDER_ITEMS + " 0-200 WHERE \"order_id\" = 1"),
        servers.calls.toString());
    assertFalse(
        servers.calls.contains("read " + ORDER_ITEMS + " 0-200"),
        "must not read unfiltered first: " + servers.calls);

    // Back to orders, right-click non-FK column `total` (col 1): no Go to, still has Referenced by.
    c.run(app, "press role=tab label=\"orders\"\n" + SHOWN + rightClick(0, 1) + "snap plain-col\n");
    String plain = c.tree("plain-col");
    assertFalse(plain.contains("label=\"Go to"), plain);
    assertTrue(plain.contains("role=menuitem label=\"Referenced by\""), plain);

    // Right-click `dual_id` (col 6, in TWO outgoing FKs): shows "Go to" submenu with both targets.
    c.run(app, "key Escape\n" + SHOWN + rightClick(0, 6) + "snap multi-fk\n");
    String multi = c.tree("multi-fk");
    assertTrue(multi.contains("role=menuitem label=\"Go to\""), multi);
    c.run(app, "press role=menuitem label=\"Go to\"\n" + SHOWN + "snap multi-sub\n");
    String multiSub = c.tree("multi-sub");
    assertTrue(multiSub.contains("role=menuitem label=\"customers (dual_id → id)\""), multiSub);
    assertTrue(multiSub.contains("role=menuitem label=\"partners (dual_id → id)\""), multiSub);

    // Choose customers (dual_id → id) from the Go to submenu: opens customers filtered to "id" =
    // 20.
    c.run(
        app,
        "press role=menuitem label=\"customers (dual_id → id)\"\n" + SHOWN + SETTLE
            + "snap cust-tab\n");
    assertEquals("\"id\" = 20", tabNamed(app, "customers").filter.where());
    assertTrue(cell(c.tree("cust-tab"), 0, 1).contains("\"Bob\""), c.tree("cust-tab"));
  }

  @Test
  void contextMenuFollowsTheCellOrRowItOpenedOn() throws Exception {
    var app = openOrders();

    // Rows 0 and 1 selected, active cell in row 1 (customer_id = NULL): pressing row 0's cell
    // follows row 0 (customer_id = 10), not the active cell.
    c.run(
        app,
        "press #cell-0-2\nframe\npress #cell-1-2 shift\nframe\n" + rightClick(0, 2)
            + "snap two-rows\n");
    String twoRows = c.tree("two-rows");
    assertFalse(
        line(twoRows, "role=menuitem label=\"Go to customers\"").contains("disabled"), twoRows);
    assertTrue(twoRows.contains("role=menuitem label=\"Referenced by\""), twoRows);
    c.run(
        app,
        "press role=menuitem label=\"Go to customers\"\n" + SHOWN + SETTLE + "snap two-rows-go\n");
    assertEquals("\"id\" = 10", tabNamed(app, "customers").filter.where());
    assertTrue(cell(c.tree("two-rows-go"), 0, 1).contains("\"Alice\""), c.tree("two-rows-go"));

    // Row 1 deselected with Ctrl while active cell stays at row 1: pressing row 0 still follows
    // row 0.
    c.run(
        app,
        "press role=tab label=\"orders\"\n" + SHOWN + "press #cell-0-2\nframe\n"
            + "press #cell-1-2 shift\nframe\npress #cell-1-2 control\nframe\n"
            + rightClick(0, 2) + "snap deselected\n");
    String deselected = c.tree("deselected");
    assertFalse(
        line(deselected, "role=menuitem label=\"Go to customers\"").contains("disabled"),
        deselected);

    // Back to orders, row 0 selected, right-click row 1's number: shows all outgoing keys in
    // "Go to" plus "Referenced by", acting on row 1 (customer_id NULL -> disabled; dual_id = 10 ->
    // enabled and filters customers to "id" = 10).
    c.run(
        app,
        "press role=tab label=\"orders\"\n" + SHOWN + "press #cell-0-2\nframe\n"
            + "press #number-1 right\n" + SHOWN + "snap row-number\n");
    String rowNumber = c.tree("row-number");
    assertTrue(rowNumber.contains("role=menuitem label=\"Go to\""), rowNumber);
    assertTrue(rowNumber.contains("role=menuitem label=\"Referenced by\""), rowNumber);
    c.run(app, "press role=menuitem label=\"Go to\"\n" + SHOWN + "snap row-number-go\n");
    String rowNumberGo = c.tree("row-number-go");
    assertTrue(
        line(rowNumberGo, "role=menuitem label=\"customers (customer_id → id)\"")
            .contains("disabled"),
        rowNumberGo);
    assertFalse(
        line(rowNumberGo, "role=menuitem label=\"customers (dual_id → id)\"").contains("disabled"),
        rowNumberGo);
    assertTrue(
        rowNumberGo.contains("role=menuitem label=\"billing.regions (region_a, region_b → a, b)\""),
        rowNumberGo);
    c.run(
        app,
        "press role=menuitem label=\"customers (dual_id → id)\"\n" + SHOWN + SETTLE
            + "snap row-number-target\n");
    assertEquals("\"id\" = 10", tabNamed(app, "customers").filter.where());
    assertTrue(
        cell(c.tree("row-number-target"), 0, 1).contains("\"Alice\""), c.tree("row-number-target"));

    // Nothing selected, right-click row 0's number: still acts on row 0 (dual_id = 20).
    c.run(app, "press role=tab label=\"orders\"\n" + SHOWN);
    tabNamed(app, "orders").selection.clear();
    c.run(
        app,
        "frame\npress #number-0 right\n" + SHOWN + "press role=menuitem label=\"Go to\"\n" + SHOWN
            + "press role=menuitem label=\"customers (dual_id → id)\"\n" + SHOWN + SETTLE
            + "snap cleared-number\n");
    assertEquals("\"id\" = 20", tabNamed(app, "customers").filter.where());
    assertTrue(cell(c.tree("cleared-number"), 0, 1).contains("\"Bob\""), c.tree("cleared-number"));

    // On a table with a single outgoing key (order_items), right-clicking a row number offers
    // "Go to orders" directly (no submenu).
    c.run(
        app,
        table("order_items") + SETTLE + "press #number-0 right\n" + SHOWN + SETTLE
            + "snap single-out-number\n");
    String singleOut = c.tree("single-out-number");
    assertTrue(singleOut.contains("role=menuitem label=\"Go to orders\""), singleOut);
    assertFalse(singleOut.contains("label=\"Referenced by\""), singleOut);
    c.run(app, "key Escape\n" + SHOWN);

    // Menu key (ContextMenu) acts on the focused cell: select row 0 customer_id (10) and open via
    // ContextMenu key -> follows "id" = 10.
    c.run(
        app,
        "press role=tab label=\"orders\"\n" + SHOWN + "press #cell-0-2\nframe\n"
            + "key ContextMenu\n" + SHOWN + "snap menu-key\n");
    String menuKey = c.tree("menu-key");
    assertFalse(
        line(menuKey, "role=menuitem label=\"Go to customers\"").contains("disabled"), menuKey);
    assertTrue(menuKey.contains("role=menuitem label=\"Referenced by\""), menuKey);
    c.run(
        app,
        "press role=menuitem label=\"Go to customers\"\n" + SHOWN + SETTLE
            + "snap menu-key-target\n");
    assertEquals("\"id\" = 10", tabNamed(app, "customers").filter.where());
    assertTrue(
        cell(c.tree("menu-key-target"), 0, 1).contains("\"Alice\""), c.tree("menu-key-target"));

    // Nothing selected and Menu key pressed (no cell, row -1): menu has Refresh alone.
    c.run(app, "press role=tab label=\"orders\"\n" + SHOWN);
    tabNamed(app, "orders").selection.clear();
    c.run(app, "frame\nkey ContextMenu\n" + SHOWN + "snap no-cell\n");
    assertFalse(c.tree("no-cell").contains("label=\"Go to"), c.tree("no-cell"));
    assertFalse(c.tree("no-cell").contains("label=\"Referenced by\""), c.tree("no-cell"));
    assertTrue(c.tree("no-cell").contains("role=menuitem label=\"Refresh\""), c.tree("no-cell"));
  }

  @Test
  void compositeAndCrossDatabaseForeignKeysFilterBothDirections() throws Exception {
    // 1. Composite cross-schema FK on PostgreSQL: (region_a, region_b) -> billing.regions(a, b).
    var app = openOrders();
    c.run(app, rightClick(0, 4) + "snap comp-menu\n");
    String compMenu = c.tree("comp-menu");
    assertTrue(compMenu.contains("role=menuitem label=\"Go to billing.regions\""), compMenu);
    c.run(
        app,
        "press role=menuitem label=\"Go to billing.regions\"\n" + SHOWN + SETTLE
            + "snap regions-tab\n");
    String regionsTree = c.tree("regions-tab");
    assertTrue(line(regionsTree, "role=tab label=\"regions\"").contains("selected"), regionsTree);
    assertEquals("\"a\" = 100 AND \"b\" = 'eu'", tabNamed(app, "regions").filter.where());
    assertTrue(cell(regionsTree, 0, 2).contains("\"Europe\""), regionsTree);

    // Follow Referenced by back from billing.regions to public.orders (composite incoming key).
    c.run(
        app,
        rightClick(0, 0) + SETTLE + "press role=menuitem label=\"Referenced by\"\n" + SHOWN
            + "snap rev-comp\n");
    String revComp = c.tree("rev-comp");
    assertTrue(
        revComp.contains("role=menuitem label=\"public.orders (region_a, region_b → a, b)\""),
        revComp);
    c.run(
        app,
        "press role=menuitem label=\"public.orders (region_a, region_b → a, b)\"\n" + SHOWN + SETTLE
            + "snap back-orders\n");
    assertTrue(
        line(c.tree("back-orders"), "role=tab label=\"orders\"").contains("selected"),
        c.tree("back-orders"));
    assertEquals(
        "\"region_a\" = 100 AND \"region_b\" = 'eu'",
        tabNamed(app, "orders").filter.where());

    // 2. Cross-database FK on MariaDB: shop.orders.account_id -> billing.accounts.id.
    servers.serve(MARIA, Provider.MARIADB, "11.4.2-MariaDB", """
        shop
          orders
            *id: int
            account_id: int > billing.accounts.id
        billing
          accounts
            *id: int
            owner: varchar(64)
        """);
    String mariaOrders = MARIA + "/shop.orders";
    String mariaAccounts = MARIA + "/billing.accounts";
    servers.values(mariaOrders, List.of(List.of(1L, 7L)));
    servers.values(mariaAccounts + " WHERE `id` = 7", List.of(List.of(7L, "Acme")));
    servers.values(mariaOrders + " WHERE `account_id` = 7", List.of(List.of(1L, 7L)));

    var maria = c.app(INVENTORY);
    c.ready(maria, INVENTORY);
    c.run(
        maria,
        START
            + open("inventory")
            + SETTLE
            + open("shop")
            + SETTLE
            + open("orders")
            + SETTLE
            + table("orders")
            + SETTLE
            + rightClick(0, 1)
            + "snap maria-out\n");
    String mariaOut = c.tree("maria-out");
    assertTrue(mariaOut.contains("role=menuitem label=\"Go to billing.accounts\""), mariaOut);
    c.run(
        maria,
        "press role=menuitem label=\"Go to billing.accounts\"\n" + SHOWN + SETTLE
            + "snap maria-acc\n");
    assertEquals("`id` = 7", tabNamed(maria, "accounts").filter.where());
    assertTrue(cell(c.tree("maria-acc"), 0, 1).contains("\"Acme\""), c.tree("maria-acc"));

    // Incoming cross-database key from billing.accounts back to shop.orders.
    c.run(
        maria,
        rightClick(0, 0) + SETTLE + "press role=menuitem label=\"Referenced by\"\n" + SHOWN
            + "snap maria-in\n");
    assertTrue(
        c.tree("maria-in").contains("role=menuitem label=\"shop.orders (account_id → id)\""),
        c.tree("maria-in"));
    c.run(maria, "press role=menuitem label=\"shop.orders (account_id → id)\"\n" + SHOWN + SETTLE);
    assertEquals("`account_id` = 7", tabNamed(maria, "orders").filter.where());
  }

  @Test
  void itemsAreDisabledForNullCutValuesAndPendingEdits() throws Exception {
    var app = openOrders();

    // Row 1: customer_id (col 2) is NULL -> Go to customers disabled.
    c.run(app, rightClick(1, 2) + "snap null-key\n");
    assertTrue(
        line(c.tree("null-key"), "role=menuitem label=\"Go to customers\"").contains("disabled"),
        c.tree("null-key"));

    // Row 1: composite region_fk has region_a=100, region_b=NULL -> disabled even from region_a.
    c.run(app, "key Escape\n" + SHOWN + rightClick(1, 4) + "snap null-comp\n");
    assertTrue(
        line(c.tree("null-comp"), "role=menuitem label=\"Go to billing.regions\"")
            .contains("disabled"),
        c.tree("null-comp"));

    // Pending edit on non-key column `total` (row 0, col 1) leaves Go to customers enabled.
    c.run(app, "key Escape\n" + SHOWN + "press #cell-0-1\ntype \"99.00\"\nkey Enter\nframe\n");
    c.run(app, rightClick(0, 2) + "snap other-edited\n");
    assertFalse(
        line(c.tree("other-edited"), "role=menuitem label=\"Go to customers\"")
            .contains("disabled"),
        c.tree("other-edited"));

    // Pending edit on `customer_id` itself (row 0, col 2) disables Go to customers.
    c.run(
        app,
        "key Escape\n" + SHOWN + "press #cell-0-2\ntype \"20\"\nkey Enter\nframe\n"
            + rightClick(0, 2) + "snap key-edited\n");
    assertTrue(
        line(c.tree("key-edited"), "role=menuitem label=\"Go to customers\"").contains("disabled"),
        c.tree("key-edited"));

    // Pending edit on `id` (row 0, col 0) disables incoming Referenced by items for this row.
    c.run(
        app,
        "key Escape\n" + SHOWN + "press #cell-0-0\ntype \"99\"\nkey Enter\nframe\n"
            + rightClick(0, 0) + "press role=menuitem label=\"Referenced by\"\n" + SHOWN
            + "snap pk-edited\n");
    assertTrue(
        line(c.tree("pk-edited"), "role=menuitem label=\"order_items (order_id → id)\"")
            .contains("disabled"),
        c.tree("pk-edited"));

    // Staged new row (Insert): Go to customers is disabled.
    c.run(
        app,
        "key Escape\n" + SHOWN + "press #cell-0-2\nkey Insert\nframe\n" + rightClick(1, 2)
            + "snap new-row\n");
    assertTrue(
        line(c.tree("new-row"), "role=menuitem label=\"Go to customers\"").contains("disabled"),
        c.tree("new-row"));

    // Cut text and cut binary in `notes`: cut values disabled, whole values enabled.
    c.run(app, "key Escape\n" + SHOWN + table("notes") + SETTLE);
    c.run(app, rightClick(1, 1) + SETTLE + "snap cut-text\n");
    assertTrue(
        line(c.tree("cut-text"), "role=menuitem label=\"Go to tags\"").contains("disabled"),
        c.tree("cut-text"));
    c.run(app, "key Escape\n" + SHOWN + rightClick(1, 2) + "snap cut-bin\n");
    assertTrue(
        line(c.tree("cut-bin"), "role=menuitem label=\"Go to blobs\"").contains("disabled"),
        c.tree("cut-bin"));
    c.run(app, "key Escape\n" + SHOWN + rightClick(0, 2) + "snap whole-bin\n");
    assertFalse(
        line(c.tree("whole-bin"), "role=menuitem label=\"Go to blobs\"").contains("disabled"),
        c.tree("whole-bin"));
  }

  @Test
  void openTargetTabIsReusedKeepsOrderByAndAsksAboutPendingEdits() throws Exception {
    var app = openOrders();
    // Open customers, sort by name DESC, and stage an uncommitted edit on row 0.
    c.run(app, table("customers") + SETTLE);
    c.run(
        app,
        "press role=textbox label=\"ORDER BY\"\nclipboard \"\\\"name\\\" DESC\"\nkey V control\n"
            + "key Enter\nframe\n" + SETTLE
            + "press #cell-0-1\ntype \"Bobby\"\nkey Enter\nframe\n");
    assertEquals("\"name\" DESC", tabNamed(app, "customers").filter.order());
    assertEquals(1, tabNamed(app, "customers").pendingChanges());

    // Switch to orders and follow dual_id = 20 -> customers (dual_id → id).
    c.run(
        app,
        "press role=tab label=\"orders\"\n" + SHOWN + rightClick(0, 6)
            + "press role=menuitem label=\"Go to\"\n" + SHOWN
            + "press role=menuitem label=\"customers (dual_id → id)\"\n" + SHOWN + OPENED
            + "snap asked\n");
    String asked = c.tree("asked");
    assertEquals(2, app.state().tables(null).size(), "must reuse existing customers tab");
    assertTrue(line(asked, "role=tab label=\"customers\"").contains("selected"), asked);
    assertTrue(asked.contains("role=dialog label=\"Discard 1 change?\""), asked);

    // Cancel keeps the pending edit and leaves WHERE untouched.
    c.run(app, "press #answer-cancel\n" + SHOWN + OPENED + SETTLE);
    assertEquals(1, tabNamed(app, "customers").pendingChanges());
    assertEquals("", tabNamed(app, "customers").filter.where());
    assertEquals("\"name\" DESC", tabNamed(app, "customers").filter.order());

    // Follow again and Discard: drops edit, applies WHERE "id" = 20, and keeps ORDER BY.
    c.run(
        app,
        "press role=tab label=\"orders\"\n" + SHOWN + rightClick(0, 6)
            + "press role=menuitem label=\"Go to\"\n" + SHOWN
            + "press role=menuitem label=\"customers (dual_id → id)\"\n" + SHOWN + OPENED
            + "press #answer-discard\n" + SHOWN + OPENED + SETTLE + "snap reused\n");
    var customers = tabNamed(app, "customers");
    assertEquals(0, customers.pendingChanges());
    assertEquals("\"id\" = 20", customers.filter.where());
    assertEquals("\"name\" DESC", customers.filter.order());
    assertTrue(cell(c.tree("reused"), 0, 1).contains("\"Bob\""), c.tree("reused"));
  }

  @Test
  void selfReferenceFiltersItsOwnTabAfterPendingEditsQuestion() throws Exception {
    var app = openOrders();
    // Edit non-key column `total` (col 1) so the tab has a pending edit while parent_id is clean.
    c.run(app, "press #cell-0-1\ntype \"88.00\"\nkey Enter\nframe\n");

    // Follow self-reference on parent_id (col 3, value 2) -> asks before filtering orders itself.
    c.run(
        app,
        rightClick(0, 3) + "press role=menuitem label=\"Go to orders\"\n" + SHOWN + OPENED
            + "snap self-asked\n");
    String selfAsked = c.tree("self-asked");
    assertEquals(1, app.state().tables(null).size(), "must filter its own tab");
    assertTrue(selfAsked.contains("role=dialog label=\"Discard 1 change?\""), selfAsked);

    // Cancel keeps the edit and leaves orders unfiltered.
    c.run(app, "press #answer-cancel\n" + SHOWN + OPENED + SETTLE);
    assertEquals(1, tabNamed(app, "orders").pendingChanges());
    assertEquals("", tabNamed(app, "orders").filter.where());

    // Follow again and Discard: filters orders to "id" = 2.
    c.run(
        app,
        rightClick(0, 3) + "press role=menuitem label=\"Go to orders\"\n" + SHOWN + OPENED
            + "press #answer-discard\n" + SHOWN + OPENED + SETTLE + "snap self-filtered\n");
    assertEquals(1, app.state().tables(null).size());
    assertEquals(0, tabNamed(app, "orders").pendingChanges());
    assertEquals("\"id\" = 2", tabNamed(app, "orders").filter.where());
    assertTrue(cell(c.tree("self-filtered"), 0, 0).contains("\"2\""), c.tree("self-filtered"));
  }

  @Test
  void refreshDropsCachedForeignKeysAndCancelsInFlightKeyRead() throws Exception {
    var app = openOrders();
    var orders = tabNamed(app, "orders");

    // Context menu offers the cached outgoing key on customer_id (col 2).
    c.run(app, rightClick(0, 2) + "snap before-refresh\n");
    assertTrue(
        c.tree("before-refresh").contains("role=menuitem label=\"Go to customers\""),
        c.tree("before-refresh"));

    // Drop the customer_id foreign key on the server and Refresh from the grid's context menu.
    String withoutCustomerFk = FK_OUTLINE.replace(
        "customer_id: integer > customers.id on delete cascade", "customer_id: integer");
    assertNotEquals(FK_OUTLINE, withoutCustomerFk);
    servers.serve(PG, Provider.POSTGRESQL, "16.4", withoutCustomerFk);
    long keysBefore = servers.calls.stream()
        .filter(call -> call.equals("foreign keys " + ORDERS))
        .count();
    c.run(app, "press role=menuitem label=\"Refresh\"\n" + SHOWN + SETTLE);
    assertNull(app.state().catalog.foreignKeys(orders.id, orders.table));

    // Reopening the context menu reads keys anew: the dropped key is gone, Referenced by remains.
    c.run(app, rightClick(0, 2) + SETTLE + "snap after-refresh\n");
    String afterRefresh = c.tree("after-refresh");
    assertEquals(
        keysBefore + 1,
        servers.calls.stream()
            .filter(call -> call.equals("foreign keys " + ORDERS))
            .count(),
        servers.calls.toString());
    assertFalse(afterRefresh.contains("label=\"Go to customers\""), afterRefresh);
    assertTrue(afterRefresh.contains("role=menuitem label=\"Referenced by\""), afterRefresh);

    // An in-flight key read cancelled by Refresh must not write stale keys back into the cache.
    c.run(app, "key Escape\n" + SHOWN);
    app.state().catalog.forgetForeignKeys(orders.id, orders.table);
    var key = "foreign keys " + ORDERS;
    var gate = servers.hold(key);
    servers.dead = true;
    try {
      c.run(app, rightClick(0, 3));
      eventually(() -> servers.calls.stream().filter(key::equals).count() == keysBefore + 2);
      c.run(app, "press role=menuitem label=\"Refresh\"\n" + SHOWN);
      gate.countDown();
      c.run(app, SETTLE);
    } finally {
      servers.dead = false;
    }
    assertNull(
        app.state().catalog.foreignKeys(orders.id, orders.table),
        "stale in-flight key read must not repopulate cache after Refresh");

    // Next context menu reads the latest keys after another key is dropped too.
    String withoutParentFk = withoutCustomerFk.replace(
        "parent_id: bigint > orders.id on update set null", "parent_id: bigint");
    servers.serve(PG, Provider.POSTGRESQL, "16.4", withoutParentFk);
    c.run(app, rightClick(0, 3) + SETTLE + "snap after-inflight\n");
    assertFalse(
        c.tree("after-inflight").contains("label=\"Go to orders\""), c.tree("after-inflight"));
  }

  @Test
  void gridRefreshIgnoresInFlightTreeForeignKeyRead() throws Exception {
    var app = t.shop();
    c.run(app, table("orders") + SETTLE);
    var orders = tabNamed(app, "orders");

    var key = "foreign keys " + ORDERS;
    var gate = servers.hold(key);
    try {
      // Expand orders in the tree; its read fetches the old keys and blocks at the gate.
      c.run(app, open("orders"));
      eventually(() -> servers.calls.contains(key));

      // Drop the customer_id foreign key on the server and Refresh the grid while the tree read
      // is still in flight.
      String withoutCustomerFk = FK_OUTLINE.replace(
          "customer_id: integer > customers.id on delete cascade", "customer_id: integer");
      assertNotEquals(FK_OUTLINE, withoutCustomerFk);
      servers.serve(PG, Provider.POSTGRESQL, "16.4", withoutCustomerFk);
      c.run(app, rightClick(0, 2) + "press role=menuitem label=\"Refresh\"\n" + SHOWN);
    } finally {
      gate.countDown();
    }
    c.run(app, SETTLE);

    assertNull(
        app.state().catalog.foreignKeys(orders.id, orders.table),
        "in-flight tree read must not restore stale keys after grid Refresh");
    assertNotNull(
        app.state().catalog.indexes(orders.id, orders.table),
        "a grid Refresh forgets keys alone, so the tree read's indexes stay");

    // Next context menu reads keys anew and does not offer the dropped key.
    c.run(app, rightClick(0, 2) + SETTLE + "snap after-tree-race\n");
    String after = c.tree("after-tree-race");
    assertEquals(2, servers.calls.stream().filter(key::equals).count(), servers.calls.toString());
    assertFalse(after.contains("label=\"Go to customers\""), after);
    assertTrue(after.contains("role=menuitem label=\"Referenced by\""), after);
  }

  @Test
  void gridRefreshOfAnotherTableKeepsInFlightTreeForeignKeyRead() throws Exception {
    var app = t.shop();
    c.run(app, table("customers") + SETTLE);
    var customers = tabNamed(app, "customers");
    var orders = new Table(customers.table.container(), "orders", Table.Kind.TABLE);

    // The tree's read of orders is in flight while the customers grid is refreshed.
    var gate = servers.hold("foreign keys " + ORDERS);
    try {
      c.run(app, open("orders"));
      eventually(() -> servers.calls.contains("foreign keys " + ORDERS));
      c.run(app, rightClick(0, 1) + "press role=menuitem label=\"Refresh\"\n" + SHOWN);
    } finally {
      gate.countDown();
    }
    c.run(app, SETTLE);

    assertNotNull(
        app.state().catalog.foreignKeys(customers.id, orders),
        "a Refresh of customers must not drop the keys read for orders");
  }

  @Test
  void treeRefreshIgnoresInFlightTableTabForeignKeyRead() throws Exception {
    var app = t.shop();
    c.run(app, table("orders") + SETTLE);
    var orders = tabNamed(app, "orders");

    var key = "foreign keys " + ORDERS;
    var gate = servers.hold(key);
    try {
      // Open the grid context menu; the tab's key read fetches the old keys and blocks at the gate.
      c.run(app, rightClick(0, 2));
      eventually(() -> servers.calls.contains(key));

      // Drop the customer_id foreign key on the server and Refresh the schema in the tree while
      // the tab's key read is still in flight.
      String withoutCustomerFk = FK_OUTLINE.replace(
          "customer_id: integer > customers.id on delete cascade", "customer_id: integer");
      assertNotEquals(FK_OUTLINE, withoutCustomerFk);
      servers.serve(PG, Provider.POSTGRESQL, "16.4", withoutCustomerFk);
      c.run(app, "key Escape\n" + SHOWN + menu("public", "Refresh"));
    } finally {
      gate.countDown();
    }
    c.run(app, SETTLE);

    assertNull(
        app.state().catalog.foreignKeys(orders.id, orders.table),
        "in-flight table-tab read must not restore stale keys after tree Refresh");

    // Next context menu reads keys anew and does not offer the dropped key.
    c.run(app, rightClick(0, 2) + SETTLE + "snap after-tab-race\n");
    String after = c.tree("after-tab-race");
    assertEquals(2, servers.calls.stream().filter(key::equals).count(), servers.calls.toString());
    assertFalse(after.contains("label=\"Go to customers\""), after);
    assertTrue(after.contains("role=menuitem label=\"Referenced by\""), after);
  }

  @Test
  void followingKeyWhileTargetDmlPreviewIsOpenShowsCalloutAndKeepsClauseInWhere() throws Exception {
    var app = openOrders();
    // Open customers, tear it off into its own window, edit a cell, and leave DML Preview open.
    c.run(
        app,
        table("customers")
            + SETTLE
            + "press role=tab label=\"customers\" right\n"
            + SHOWN
            + "press role=menuitem label=\"Move to new window\"\n"
            + SHOWN);
    c.run(
        app,
        "window \"customers\"\n"
            + "press #cell-0-1\ntype \"Alicia\"\nkey Enter\nframe\n"
            + "press #commit-changes\nframe\n"
            + OPENED);
    var customers = tabNamed(app, "customers");
    assertNotNull(customers.preview, "DML Preview must be open");

    // From orders in the main window, follow customer_id = 10 -> customers.
    int callsBefore = servers.calls.size();
    c.run(
        app,
        "window main\nframe\n"
            + rightClick(0, 2)
            + "press role=menuitem label=\"Go to customers\"\n"
            + SHOWN
            + SETTLE
            + "snap blocked\n");
    assertEquals(
        callsBefore,
        servers.calls.size(),
        "must not read target with new filter while DML Preview is open: "
            + servers.calls.stream().skip(callsBefore).toList());
    assertEquals("", customers.filter.where(), "applied filter must stay untouched");
    assertEquals(1, customers.pendingChanges());
    assertNotNull(customers.preview, "DML Preview must stay open");

    // Dismiss DML Preview in the detached window: WHERE holds the clause and the callout shows.
    c.run(
        app,
        "window \"customers\"\n"
            + "press #preview-cancel\nframe\n"
            + OPENED
            + "snap after-preview\n");
    String afterPreview = c.tree("customers-after-preview");
    assertTrue(afterPreview.contains("Filter not applied"), afterPreview);
    assertTrue(afterPreview.contains("DML Preview"), afterPreview);
    assertTrue(
        line(afterPreview, "#where role=textbox").contains("\"\\\"id\\\" = 10\""), afterPreview);

    // Cancelling the question about the pending edit keeps the notice: nothing was applied.
    c.run(
        app,
        "window \"customers\"\n"
            + "press role=textbox label=\"WHERE\"\nkey Enter\nframe\n"
            + OPENED
            + "press #answer-cancel\nframe\n"
            + OPENED
            + "snap cancelled\n");
    assertTrue(c.tree("customers-cancelled").contains("Filter not applied"));
    assertEquals("", customers.filter.where());

    // Pressing Enter in WHERE (and discarding the pending edit) applies the filter and clears the
    // notice.
    c.run(
        app,
        "window \"customers\"\n"
            + "press role=textbox label=\"WHERE\"\nkey Enter\nframe\n"
            + OPENED
            + "press #answer-discard\nframe\n"
            + OPENED
            + SETTLE
            + "snap applied\n");
    String applied = c.tree("customers-applied");
    assertFalse(applied.contains("Filter not applied"), applied);
    assertEquals("\"id\" = 10", customers.filter.where());
    assertTrue(
        servers.calls.contains("read " + CUSTOMERS + " 0-200 WHERE \"id\" = 10"),
        servers.calls.toString());
    assertTrue(cell(applied, 0, 1).contains("\"Alice\""), applied);
  }
}
