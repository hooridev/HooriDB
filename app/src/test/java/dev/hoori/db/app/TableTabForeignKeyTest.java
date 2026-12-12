package dev.hoori.db.app;

import static dev.hoori.db.app.CatalogRig.INVENTORY;
import static dev.hoori.db.app.CatalogRig.MARIA;
import static dev.hoori.db.app.CatalogRig.PG;
import static dev.hoori.db.app.CatalogRig.SETTLE;
import static dev.hoori.db.app.CatalogRig.START;
import static dev.hoori.db.app.CatalogRig.eventually;
import static dev.hoori.db.app.CatalogRig.menu;
import static dev.hoori.db.app.CatalogRig.open;
import static dev.hoori.db.app.ConsoleTransactions.OPENED;
import static dev.hoori.db.app.TableRig.cell;
import static dev.hoori.db.app.TableRig.table;
import static dev.hoori.db.app.TreeText.line;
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
import org.junit.jupiter.api.AutoClose;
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

  @AutoClose
  private TableRig t;

  private CatalogRig c;
  private FakeServers servers;

  @BeforeEach
  void setUp() throws Exception {
    t = new TableRig(dir);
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
    String preview = c.view(app, "key Q control\n" + SHOWN + SETTLE);
    assertTrue(line(preview, "role=listitem label=\"name\"").contains("value=\"Alice\""), preview);
    assertTrue(
        servers.calls.contains("read " + CUSTOMERS + " 0-2 WHERE \"id\" = 10"),
        servers.calls.toString());
    assertEquals(1, app.state().tables(null).size());
    var backTree = c.view(app, "key Escape\n" + SHOWN);
    assertFalse(backTree.contains("#related-close"));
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
    String header = c.view(
        app,
        TableRig.header(1, "Column layout", "Hide column") + "press #cell-0-1\nkey ArrowUp alt\n"
            + SHOWN);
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
    var afterKeys = c.view(app, SETTLE);
    assertFalse(afterKeys.contains("#related-close"));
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
    String region =
        c.view(app, "press #cell-0-4\n" + SHOWN + "press #related-0-4\n" + SHOWN + SETTLE);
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
    var missingTree = c.view(app, "press #cell-1-2\nkey Q control\n" + SHOWN + SETTLE);
    assertTrue(missingTree.contains("complete, committed key"), missingTree);
    String choices = c.view(
        app,
        "key Escape\n" + SHOWN + rightClick(0, 6)
            + "press role=menuitem label=\"Preview related row\"\n" + SHOWN + SETTLE);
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
    var movedTree = c.view(app, SETTLE);
    assertFalse(movedTree.contains("#related-close"), movedTree);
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
    String keyCol = c.view(app, rightClick(0, 2) + SETTLE);
    assertTrue(servers.calls.contains("foreign keys " + ORDERS), servers.calls.toString());
    assertFalse(
        line(keyCol, "role=menuitem label=\"Go to customers\"").contains("disabled"), keyCol);
    assertTrue(keyCol.contains("role=menuitem label=\"Referenced by\""), keyCol);
    assertTrue(keyCol.contains("role=menuitem label=\"Refresh\""), keyCol);

    // Open Referenced by submenu: shows both incoming keys with referencing columns.
    String incoming = c.view(app, "press role=menuitem label=\"Referenced by\"\n" + SHOWN);
    assertTrue(incoming.contains("role=menuitem label=\"order_items (order_id → id)\""), incoming);
    assertTrue(incoming.contains("role=menuitem label=\"orders (parent_id → id)\""), incoming);

    // Choose order_items (order_id → id): opens order_items tab filtered to "order_id" = 1.
    String itemsTree =
        c.view(app, "press role=menuitem label=\"order_items (order_id → id)\"\n" + SHOWN + SETTLE);
    assertTrue(line(itemsTree, "role=tab label=\"order_items\"").contains("selected"), itemsTree);
    assertEquals("\"order_id\" = 1", tabNamed(app, "order_items").filter.where());
    assertTrue(
        servers.calls.contains("read " + ORDER_ITEMS + " 0-200 WHERE \"order_id\" = 1"),
        servers.calls.toString());
    assertFalse(
        servers.calls.contains("read " + ORDER_ITEMS + " 0-200"),
        "must not read unfiltered first: " + servers.calls);

    // Back to orders, right-click non-FK column `total` (col 1): no Go to, still has Referenced by.
    String plain = c.view(app, "press role=tab label=\"orders\"\n" + SHOWN + rightClick(0, 1));
    assertFalse(plain.contains("label=\"Go to"), plain);
    assertTrue(plain.contains("role=menuitem label=\"Referenced by\""), plain);

    // Right-click `dual_id` (col 6, in TWO outgoing FKs): shows "Go to" submenu with both targets.
    String multi = c.view(app, "key Escape\n" + SHOWN + rightClick(0, 6));
    assertTrue(multi.contains("role=menuitem label=\"Go to\""), multi);
    String multiSub = c.view(app, "press role=menuitem label=\"Go to\"\n" + SHOWN);
    assertTrue(multiSub.contains("role=menuitem label=\"customers (dual_id → id)\""), multiSub);
    assertTrue(multiSub.contains("role=menuitem label=\"partners (dual_id → id)\""), multiSub);

    // Choose customers (dual_id → id) from the Go to submenu: opens customers filtered to "id" =
    // 20.
    var custTab =
        c.view(app, "press role=menuitem label=\"customers (dual_id → id)\"\n" + SHOWN + SETTLE);
    assertEquals("\"id\" = 20", tabNamed(app, "customers").filter.where());
    assertTrue(cell(custTab, 0, 1).contains("\"Bob\""), custTab);
  }

  @Test
  void contextMenuFollowsTheCellOrRowItOpenedOn() throws Exception {
    var app = openOrders();

    // Rows 0 and 1 selected, active cell in row 1 (customer_id = NULL): pressing row 0's cell
    // follows row 0 (customer_id = 10), not the active cell.
    String twoRows =
        c.view(app, "press #cell-0-2\nframe\npress #cell-1-2 shift\nframe\n" + rightClick(0, 2));
    assertFalse(
        line(twoRows, "role=menuitem label=\"Go to customers\"").contains("disabled"), twoRows);
    assertTrue(twoRows.contains("role=menuitem label=\"Referenced by\""), twoRows);
    var twoRowsGo = c.view(app, "press role=menuitem label=\"Go to customers\"\n" + SHOWN + SETTLE);
    assertEquals("\"id\" = 10", tabNamed(app, "customers").filter.where());
    assertTrue(cell(twoRowsGo, 0, 1).contains("\"Alice\""), twoRowsGo);

    // Row 1 deselected with Ctrl while active cell stays at row 1: pressing row 0 still follows
    // row 0.
    String deselected = c.view(
        app,
        "press role=tab label=\"orders\"\n" + SHOWN + "press #cell-0-2\nframe\n"
            + "press #cell-1-2 shift\nframe\npress #cell-1-2 control\nframe\n"
            + rightClick(0, 2));
    assertFalse(
        line(deselected, "role=menuitem label=\"Go to customers\"").contains("disabled"),
        deselected);

    // Back to orders, row 0 selected, right-click row 1's number: shows all outgoing keys in
    // "Go to" plus "Referenced by", acting on row 1 (customer_id NULL -> disabled; dual_id = 10 ->
    // enabled and filters customers to "id" = 10).
    String rowNumber = c.view(
        app,
        "press role=tab label=\"orders\"\n" + SHOWN + "press #cell-0-2\nframe\n"
            + "press #number-1 right\n" + SHOWN);
    assertTrue(rowNumber.contains("role=menuitem label=\"Go to\""), rowNumber);
    assertTrue(rowNumber.contains("role=menuitem label=\"Referenced by\""), rowNumber);
    String rowNumberGo = c.view(app, "press role=menuitem label=\"Go to\"\n" + SHOWN);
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
    var rowNumberTarget =
        c.view(app, "press role=menuitem label=\"customers (dual_id → id)\"\n" + SHOWN + SETTLE);
    assertEquals("\"id\" = 10", tabNamed(app, "customers").filter.where());
    assertTrue(cell(rowNumberTarget, 0, 1).contains("\"Alice\""), rowNumberTarget);

    // Nothing selected, right-click row 0's number: still acts on row 0 (dual_id = 20).
    c.run(app, "press role=tab label=\"orders\"\n" + SHOWN);
    tabNamed(app, "orders").selection.clear();
    var clearedNumber = c.view(
        app,
        "frame\npress #number-0 right\n" + SHOWN + "press role=menuitem label=\"Go to\"\n" + SHOWN
            + "press role=menuitem label=\"customers (dual_id → id)\"\n" + SHOWN + SETTLE);
    assertEquals("\"id\" = 20", tabNamed(app, "customers").filter.where());
    assertTrue(cell(clearedNumber, 0, 1).contains("\"Bob\""), clearedNumber);

    // On a table with a single outgoing key (order_items), right-clicking a row number offers
    // "Go to orders" directly (no submenu).
    String singleOut =
        c.view(app, table("order_items") + SETTLE + "press #number-0 right\n" + SHOWN + SETTLE);
    assertTrue(singleOut.contains("role=menuitem label=\"Go to orders\""), singleOut);
    assertFalse(singleOut.contains("label=\"Referenced by\""), singleOut);
    c.run(app, "key Escape\n" + SHOWN);

    // Menu key (ContextMenu) acts on the focused cell: select row 0 customer_id (10) and open via
    // ContextMenu key -> follows "id" = 10.
    String menuKey = c.view(
        app,
        "press role=tab label=\"orders\"\n" + SHOWN + "press #cell-0-2\nframe\n"
            + "key ContextMenu\n" + SHOWN);
    assertFalse(
        line(menuKey, "role=menuitem label=\"Go to customers\"").contains("disabled"), menuKey);
    assertTrue(menuKey.contains("role=menuitem label=\"Referenced by\""), menuKey);
    var menuKeyTarget =
        c.view(app, "press role=menuitem label=\"Go to customers\"\n" + SHOWN + SETTLE);
    assertEquals("\"id\" = 10", tabNamed(app, "customers").filter.where());
    assertTrue(cell(menuKeyTarget, 0, 1).contains("\"Alice\""), menuKeyTarget);

    // Nothing selected and Menu key pressed (no cell, row -1): menu has Refresh alone.
    c.run(app, "press role=tab label=\"orders\"\n" + SHOWN);
    tabNamed(app, "orders").selection.clear();
    var noCell = c.view(app, "frame\nkey ContextMenu\n" + SHOWN);
    assertFalse(noCell.contains("label=\"Go to"), noCell);
    assertFalse(noCell.contains("label=\"Referenced by\""), noCell);
    assertTrue(noCell.contains("role=menuitem label=\"Refresh\""), noCell);
  }

  @Test
  void compositeAndCrossDatabaseForeignKeysFilterBothDirections() throws Exception {
    // 1. Composite cross-schema FK on PostgreSQL: (region_a, region_b) -> billing.regions(a, b).
    var app = openOrders();
    String compMenu = c.view(app, rightClick(0, 4));
    assertTrue(compMenu.contains("role=menuitem label=\"Go to billing.regions\""), compMenu);
    String regionsTree =
        c.view(app, "press role=menuitem label=\"Go to billing.regions\"\n" + SHOWN + SETTLE);
    assertTrue(line(regionsTree, "role=tab label=\"regions\"").contains("selected"), regionsTree);
    assertEquals("\"a\" = 100 AND \"b\" = 'eu'", tabNamed(app, "regions").filter.where());
    assertTrue(cell(regionsTree, 0, 2).contains("\"Europe\""), regionsTree);

    // Follow Referenced by back from billing.regions to public.orders (composite incoming key).
    String revComp = c.view(
        app, rightClick(0, 0) + SETTLE + "press role=menuitem label=\"Referenced by\"\n" + SHOWN);
    assertTrue(
        revComp.contains("role=menuitem label=\"public.orders (region_a, region_b → a, b)\""),
        revComp);
    var backOrders = c.view(
        app,
        "press role=menuitem label=\"public.orders (region_a, region_b → a, b)\"\n" + SHOWN
            + SETTLE);
    assertTrue(line(backOrders, "role=tab label=\"orders\"").contains("selected"), backOrders);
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
    String mariaOut = c.view(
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
            + rightClick(0, 1));
    assertTrue(mariaOut.contains("role=menuitem label=\"Go to billing.accounts\""), mariaOut);
    var mariaAcc =
        c.view(maria, "press role=menuitem label=\"Go to billing.accounts\"\n" + SHOWN + SETTLE);
    assertEquals("`id` = 7", tabNamed(maria, "accounts").filter.where());
    assertTrue(cell(mariaAcc, 0, 1).contains("\"Acme\""), mariaAcc);

    // Incoming cross-database key from billing.accounts back to shop.orders.
    var mariaIn = c.view(
        maria, rightClick(0, 0) + SETTLE + "press role=menuitem label=\"Referenced by\"\n" + SHOWN);
    assertTrue(mariaIn.contains("role=menuitem label=\"shop.orders (account_id → id)\""), mariaIn);
    c.run(maria, "press role=menuitem label=\"shop.orders (account_id → id)\"\n" + SHOWN + SETTLE);
    assertEquals("`account_id` = 7", tabNamed(maria, "orders").filter.where());
  }

  @Test
  void itemsAreDisabledForNullCutValuesAndPendingEdits() throws Exception {
    var app = openOrders();

    // Row 1: customer_id (col 2) is NULL -> Go to customers disabled.
    var nullKey = c.view(app, rightClick(1, 2));
    assertTrue(
        line(nullKey, "role=menuitem label=\"Go to customers\"").contains("disabled"), nullKey);

    // Row 1: composite region_fk has region_a=100, region_b=NULL -> disabled even from region_a.
    var nullComp = c.view(app, "key Escape\n" + SHOWN + rightClick(1, 4));
    assertTrue(
        line(nullComp, "role=menuitem label=\"Go to billing.regions\"").contains("disabled"),
        nullComp);

    // Pending edit on non-key column `total` (row 0, col 1) leaves Go to customers enabled.
    c.run(app, "key Escape\n" + SHOWN + "press #cell-0-1\ntype \"99.00\"\nkey Enter\nframe\n");
    var otherEdited = c.view(app, rightClick(0, 2));
    assertFalse(
        line(otherEdited, "role=menuitem label=\"Go to customers\"").contains("disabled"),
        otherEdited);

    // Pending edit on `customer_id` itself (row 0, col 2) disables Go to customers.
    var keyEdited = c.view(
        app,
        "key Escape\n" + SHOWN + "press #cell-0-2\ntype \"20\"\nkey Enter\nframe\n"
            + rightClick(0, 2));
    assertTrue(
        line(keyEdited, "role=menuitem label=\"Go to customers\"").contains("disabled"), keyEdited);

    // Pending edit on `id` (row 0, col 0) disables incoming Referenced by items for this row.
    var pkEdited = c.view(
        app,
        "key Escape\n" + SHOWN + "press #cell-0-0\ntype \"99\"\nkey Enter\nframe\n"
            + rightClick(0, 0) + "press role=menuitem label=\"Referenced by\"\n" + SHOWN);
    assertTrue(
        line(pkEdited, "role=menuitem label=\"order_items (order_id → id)\"").contains("disabled"),
        pkEdited);

    // Staged new row (Insert): Go to customers is disabled.
    var newRow = c.view(
        app, "key Escape\n" + SHOWN + "press #cell-0-2\nkey Insert\nframe\n" + rightClick(1, 2));
    assertTrue(
        line(newRow, "role=menuitem label=\"Go to customers\"").contains("disabled"), newRow);

    // Cut text and cut binary in `notes`: cut values disabled, whole values enabled.
    c.run(app, "key Escape\n" + SHOWN + table("notes") + SETTLE);
    var cutText = c.view(app, rightClick(1, 1) + SETTLE);
    assertTrue(line(cutText, "role=menuitem label=\"Go to tags\"").contains("disabled"), cutText);
    var cutBin = c.view(app, "key Escape\n" + SHOWN + rightClick(1, 2));
    assertTrue(line(cutBin, "role=menuitem label=\"Go to blobs\"").contains("disabled"), cutBin);
    var wholeBin = c.view(app, "key Escape\n" + SHOWN + rightClick(0, 2));
    assertFalse(
        line(wholeBin, "role=menuitem label=\"Go to blobs\"").contains("disabled"), wholeBin);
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
    String asked = c.view(
        app,
        "press role=tab label=\"orders\"\n" + SHOWN + rightClick(0, 6)
            + "press role=menuitem label=\"Go to\"\n" + SHOWN
            + "press role=menuitem label=\"customers (dual_id → id)\"\n" + SHOWN + OPENED);
    assertEquals(2, app.state().tables(null).size(), "must reuse existing customers tab");
    assertTrue(line(asked, "role=tab label=\"customers\"").contains("selected"), asked);
    assertTrue(asked.contains("role=dialog label=\"Discard 1 change?\""), asked);

    // Cancel keeps the pending edit and leaves WHERE untouched.
    c.run(app, "press #answer-cancel\n" + SHOWN + OPENED + SETTLE);
    assertEquals(1, tabNamed(app, "customers").pendingChanges());
    assertEquals("", tabNamed(app, "customers").filter.where());
    assertEquals("\"name\" DESC", tabNamed(app, "customers").filter.order());

    // Follow again and Discard: drops edit, applies WHERE "id" = 20, and keeps ORDER BY.
    var reusedTree = c.view(
        app,
        "press role=tab label=\"orders\"\n" + SHOWN + rightClick(0, 6)
            + "press role=menuitem label=\"Go to\"\n" + SHOWN
            + "press role=menuitem label=\"customers (dual_id → id)\"\n" + SHOWN + OPENED
            + "press #answer-discard\n" + SHOWN + OPENED + SETTLE);
    var customers = tabNamed(app, "customers");
    assertEquals(0, customers.pendingChanges());
    assertEquals("\"id\" = 20", customers.filter.where());
    assertEquals("\"name\" DESC", customers.filter.order());
    assertTrue(cell(reusedTree, 0, 1).contains("\"Bob\""), reusedTree);
  }

  @Test
  void selfReferenceFiltersItsOwnTabAfterPendingEditsQuestion() throws Exception {
    var app = openOrders();
    // Edit non-key column `total` (col 1) so the tab has a pending edit while parent_id is clean.
    c.run(app, "press #cell-0-1\ntype \"88.00\"\nkey Enter\nframe\n");

    // Follow self-reference on parent_id (col 3, value 2) -> asks before filtering orders itself.
    String selfAsked = c.view(
        app, rightClick(0, 3) + "press role=menuitem label=\"Go to orders\"\n" + SHOWN + OPENED);
    assertEquals(1, app.state().tables(null).size(), "must filter its own tab");
    assertTrue(selfAsked.contains("role=dialog label=\"Discard 1 change?\""), selfAsked);

    // Cancel keeps the edit and leaves orders unfiltered.
    c.run(app, "press #answer-cancel\n" + SHOWN + OPENED + SETTLE);
    assertEquals(1, tabNamed(app, "orders").pendingChanges());
    assertEquals("", tabNamed(app, "orders").filter.where());

    // Follow again and Discard: filters orders to "id" = 2.
    var selfFiltered = c.view(
        app,
        rightClick(0, 3) + "press role=menuitem label=\"Go to orders\"\n" + SHOWN + OPENED
            + "press #answer-discard\n" + SHOWN + OPENED + SETTLE);
    assertEquals(1, app.state().tables(null).size());
    assertEquals(0, tabNamed(app, "orders").pendingChanges());
    assertEquals("\"id\" = 2", tabNamed(app, "orders").filter.where());
    assertTrue(cell(selfFiltered, 0, 0).contains("\"2\""), selfFiltered);
  }

  @Test
  void refreshDropsCachedForeignKeysAndCancelsInFlightKeyRead() throws Exception {
    var app = openOrders();
    var orders = tabNamed(app, "orders");

    // Context menu offers the cached outgoing key on customer_id (col 2).
    var beforeRefresh = c.view(app, rightClick(0, 2));
    assertTrue(beforeRefresh.contains("role=menuitem label=\"Go to customers\""), beforeRefresh);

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
    String afterRefresh = c.view(app, rightClick(0, 2) + SETTLE);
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
    var afterInflight = c.view(app, rightClick(0, 3) + SETTLE);
    assertFalse(afterInflight.contains("label=\"Go to orders\""), afterInflight);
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
    String after = c.view(app, rightClick(0, 2) + SETTLE);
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
    String after = c.view(app, rightClick(0, 2) + SETTLE);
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
