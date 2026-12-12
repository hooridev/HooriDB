package dev.hoori.db.app;

import static dev.hoori.db.app.CatalogTreeTest.PG;
import static dev.hoori.db.app.CatalogTreeTest.SETTLE;
import static dev.hoori.db.app.CatalogTreeTest.SHOP;
import static dev.hoori.db.app.CatalogTreeTest.START;
import static dev.hoori.db.app.CatalogTreeTest.menu;
import static dev.hoori.db.app.CatalogTreeTest.open;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rethinkj.ui.App;
import com.rethinkj.ui.diagram.er.ErDiagram;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.connection.Workspace;
import dev.hoori.db.core.connection.WorkspaceStore;
import dev.hoori.db.core.log.Purpose;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** ER diagram tab: reading a table's neighborhood, saving to workspace, pins/depth/modes. */
class DiagramTabTest {

  private static final String ER_OUTLINE = """
      shop
        public
          customers
            *id: integer
            email: text
            #customers_pkey (id) primary
            #customers_email_uq (email) unique
          orders
            *id: bigint
            customer_id: integer > customers.id on delete cascade
            #orders_pkey (id) primary
          order_items
            *id: bigint
            order_id: bigint > orders.id
            product_id: integer > products.id
            #order_items_pkey (id) primary
          products
            *id: integer
            category_id: integer > billing.categories.id
            #products_pkey (id) primary
          @order_totals
            customer_id: integer
            total: numeric
        billing
          categories
            *id: integer
            name: text
            #categories_pkey (id) primary
      """;

  @TempDir
  Path dir;

  final CatalogTreeTest c = new CatalogTreeTest();

  @BeforeEach
  void setUp() throws Exception {
    c.dir = dir;
    c.setUp();
    c.servers.serve(PG, Provider.POSTGRESQL, "16.4", ER_OUTLINE);
  }

  @AfterEach
  void tearDown() throws Exception {
    c.tearDown();
  }

  private static DiagramTab diagramTab(App<State> app) {
    for (var group : app.state().tabs.groups()) {
      for (var tab : group.tabs()) {
        if (tab instanceof DiagramTab d) {
          return d;
        }
      }
    }
    throw new AssertionError("No DiagramTab open");
  }

  private App<State> connected(Workspace ws) throws Exception {
    var app = c.app(ws);
    c.ready(app, SHOP);
    c.run(
        app, START + open("shop-prod") + SETTLE + open("shop") + SETTLE + open("public") + SETTLE);
    return app;
  }

  @Test
  void openingADiagramReadsTwoLevelsAndLetsTheKeyboardOpenARowsTab() throws Exception {
    var app = connected(new Workspace(List.of(SHOP)));
    c.run(app, """
        press role=treeitem label="order_totals" right
        frame
        advance 1
        frame
        snap viewmenu
        key Escape
        frame
        """);
    assertFalse(
        c.tree("viewmenu").contains("role=menuitem label=\"" + DiagramTab.TITLE + "\""),
        c.tree("viewmenu"));

    c.run(app, menu("orders", "Structure", DiagramTab.TITLE) + SETTLE + "snap er\n");
    var tab = diagramTab(app);
    // Default depth 2: orders (0), customers & order_items (1), products (2); not
    // billing.categories (3).
    assertEquals(
        List.of("orders", "customers", "order_items", "products"),
        tab.found.members().stream().map(m -> m.table().name()).toList());
    // Start table is selected on open.
    assertEquals(ErDiagram.key("public", "orders"), tab.diagram.selected());
    // Read on a read-only session of its own (link 2) and logged as catalog.
    assertTrue(c.servers.readOnly(2));
    assertTrue(
        app.state().statements.entries().stream()
            .anyMatch(e -> e.sent().text().equals("columns " + PG + "/shop.public.orders")
                && e.sent().purpose() == Purpose.CATALOG),
        app.state().statements.entries().toString());
    // Non-primary indexes appear in the tree dump; primary-key indexes are omitted.
    assertTrue(c.tree("er").contains("customers_email_uq"), c.tree("er"));
    assertFalse(c.tree("er").contains("orders_pkey"), c.tree("er"));

    // Pressing a table card focuses the canvas and selects it; Space opens its rows tab.
    c.run(app, "press #public.orders\nframe\nkey Space\nframe\n" + SETTLE);
    assertEquals(1, app.state().tables(SHOP.id()).size());
    assertEquals("orders", app.state().tables(SHOP.id()).getFirst().table.name());
  }

  @Test
  void savedLayoutSurvivesDepthChangesReopeningAndDisconnection() throws Exception {
    var folderId = UUID.randomUUID();
    var ws = new Workspace(List.of(new Workspace.Folder(folderId, "Shop", true, List.of(SHOP))));
    var app = connected(ws);
    c.run(app, menu("orders", "Structure", DiagramTab.TITLE) + SETTLE);
    var tab = diagramTab(app);

    c.run(
        app,
        "press role=button label=\"Save to workspace…\"\nframe\nadvance 1\nframe\n"
            + "press role=button label=\"Save\"\nframe\nadvance 1\nframe\n" + SETTLE
            + "snap saved\n");
    var saved = app.state().diagram(tab.diagramId);
    assertEquals("orders", saved.name());
    assertEquals(folderId, app.state().workspace().parentId(saved.id()));

    // Pin a depth-2 table (public.products) and give it a per-table mode, then change depth 2 -> 1
    // -> 2.
    var productsKey = ErDiagram.key("public", "products");
    var ordersKey = ErDiagram.key("public", "orders");
    tab.diagram.pins(Map.of(
        productsKey, new ErDiagram.Pin(320.0, 140.0),
        ordersKey, new ErDiagram.Pin(40.0, 20.0)));
    tab.diagram.mode(productsKey, ErDiagram.Mode.COLLAPSED);
    tab.layoutChanged(app.state());
    c.run(app, SETTLE);

    // Switch to depth 1 (public.products leaves scope).
    c.run(app, "press role=radio label=\"1\"\nframe\n" + SETTLE);
    assertEquals(
        List.of("orders", "customers", "order_items"),
        tab.found.members().stream().map(m -> m.table().name()).toList());
    // Switching depth autosaved depth = 1 while keeping public.products' pin and mode.
    var atDepth1 = new WorkspaceStore(dir.resolve("config")).load().diagram(saved.id());
    assertEquals(1, atDepth1.depth());
    assertEquals(new Workspace.Diagram.Pin(320.0, 140.0), atDepth1.pins().get(productsKey));
    assertEquals(Workspace.Diagram.Mode.COLLAPSED, atDepth1.modes().get(productsKey));

    // Switch back to depth 2: public.products returns with its pin and mode restored!
    c.run(app, "press role=radio label=\"2\"\nframe\n" + SETTLE + "frame\n");
    assertKept(tab, productsKey);

    // Palette finds the saved diagram by name.
    var foundInPalette = GoTo.entries(app.state(), app.state().tabs.main().active(), "orders");
    assertTrue(
        foundInPalette.stream().anyMatch(e -> ("diagram\0" + saved.id()).equals(e.key())),
        foundInPalette.toString());

    // Disconnecting with the saved tab open and opening the diagram again connects it.
    var main = app.state().tabs.main().active();
    c.run(app, menu("shop-prod", "Disconnect") + SETTLE);
    DiagramTab.openSaved(app.state(), saved.id(), main);
    c.run(app, SETTLE + SETTLE + "frame\n");
    assertTrue(app.state().catalog.connected(SHOP.id()));

    // Closing the tab, disconnecting and reopening the saved diagram connects and restores layout.
    app.state().tabs.close(main, main.tabs().indexOf(tab));
    c.run(app, menu("shop-prod", "Disconnect") + SETTLE);
    assertFalse(app.state().catalog.connected(SHOP.id()));
    DiagramTab.openSaved(app.state(), saved.id(), main);
    c.run(app, SETTLE + SETTLE + "frame\n");
    var reopened = diagramTab(app);
    assertTrue(app.state().catalog.connected(SHOP.id()));
    assertEquals(2, reopened.depth);
    assertKept(reopened, productsKey);

    // Deleting the connection leaves the diagram in the workspace and its tab says the connection
    // is gone.
    app.state().discard(SHOP);
    c.run(app, SETTLE + "frame\n");
    assertNotNull(app.state().diagram(saved.id()));
    app.state().tabs.select(main, main.tabs().indexOf(reopened));
    c.run(app, "frame\nsnap diagram-gone\n");
    assertTrue(c.tree("diagram-gone").contains("Connection deleted"), c.tree("diagram-gone"));
  }

  @Test
  void schemaDiagramDiagramOfSelectedAndCancel() throws Exception {
    var ws = new Workspace(List.of(SHOP));
    var app = c.app(ws);
    c.ready(app, SHOP);

    // Connect and expand shop -> public.
    c.run(
        app, START + open("shop-prod") + SETTLE + open("shop") + SETTLE + open("public") + SETTLE);
    var main = app.state().tabs.main().active();

    // Selecting shop (a PostgreSQL database with schemas) offers no ER diagram target; selecting
    // public (a schema) offers the container target; selecting a view offers none.
    c.run(app, "press role=treeitem label=\"shop\"\nframe\n");
    assertNull(DiagramTab.targetFor(app.state(), main));
    c.run(app, "press role=treeitem label=\"public\"\nframe\n");
    var schemaTarget = DiagramTab.targetFor(app.state(), main);
    assertNotNull(schemaTarget);
    assertNull(schemaTarget.table());
    assertEquals("public", schemaTarget.container().name());
    c.run(app, "press role=treeitem label=\"order_totals\"\nframe\n");
    assertNull(DiagramTab.targetFor(app.state(), main));

    // Open the ER diagram of schema public from its context menu: regular tables only, no Depth.
    c.run(app, menu("public", "Structure", DiagramTab.TITLE) + SETTLE + "snap schema-er\n");
    var schemaTab = diagramTab(app);
    assertTrue(schemaTab.wholeContainer());
    assertEquals("shop-prod: ER diagram of public", schemaTab.tabTitle(app.state()));
    assertEquals(
        List.of("customers", "order_items", "orders", "products"),
        schemaTab.found.members().stream().map(m -> m.table().name()).toList());
    assertFalse(c.tree("schema-er").contains("label=\"Depth\""), c.tree("schema-er"));
    assertTrue(
        app.state().statements.entries().stream()
            .anyMatch(e -> e.sent()
                .text()
                .equals("columns " + PG + "/shop.public customers,order_items,orders,products")),
        app.state().statements.entries().toString());

    // Reopening the same schema reuses the unsaved tab.
    DiagramTab.open(app.state(), SHOP.id(), schemaTarget.container(), main);
    assertEquals(1, main.tabs().size());

    // Select a table in the schema diagram and open "Diagram of selected" -> new tab for orders.
    c.run(
        app,
        "press #public.orders\nframe\npress role=button label=\"Diagram of selected\"\nframe\n"
            + SETTLE + "snap walked\n");
    assertEquals(2, main.tabs().size(), c.tree("walked"));
    var ordersTab = (DiagramTab) main.activeTab();
    assertFalse(ordersTab.wholeContainer());
    assertEquals("orders", ordersTab.tableName);
    // Start table is selected on open, so "Diagram of selected" is disabled until another table is
    // chosen.
    assertTrue(
        c.tree("walked")
            .lines()
            .anyMatch(l -> l.contains("label=\"Diagram of selected\"") && l.contains("disabled")),
        c.tree("walked"));

    // Hold a new diagram read and cancel it -> empty state with Try again; cancel a refresh ->
    // keeps previous diagram.
    var gate = c.servers.hold("columns " + PG + "/shop.public.customers");
    c.run(
        app,
        menu("customers", "Structure", DiagramTab.TITLE)
            + "frame\nadvance 1\nframe\nsnap reading\n");
    assertTrue(c.tree("reading").contains("role=button label=\"Cancel\""), c.tree("reading"));
    c.run(app, "press role=button label=\"Cancel\"\nframe\nadvance 1\nframe\nsnap cancelled\n");
    gate.countDown();
    c.run(app, SETTLE);
    assertTrue(c.tree("cancelled").contains("Reading cancelled"), c.tree("cancelled"));
    assertTrue(
        c.tree("cancelled").contains("role=button label=\"Try again\""), c.tree("cancelled"));

    // Cancelling a refresh of an already-loaded diagram restores the previous diagram.
    var refreshGate = c.servers.hold("columns " + PG + "/shop.public.orders");
    c.run(app, """
        press role=tab label="shop-prod: ER diagram of orders"
        frame
        advance 1
        frame
        press role=button label="Refresh"
        frame
        advance 1
        frame
        """);
    assertTrue(ordersTab.busy());
    c.run(app, "press role=button label=\"Cancel\"\nframe\nadvance 1\nframe\nsnap kept\n");
    refreshGate.countDown();
    c.run(app, SETTLE);
    assertFalse(ordersTab.busy());
    assertNotNull(ordersTab.found);
    assertTrue(c.tree("kept").contains("customers_email_uq"), c.tree("kept"));
  }

  /** The pin and the mode given to the products table, as kept. */
  private static void assertKept(DiagramTab tab, String key) {
    assertEquals(new ErDiagram.Pin(320.0, 140.0), tab.diagram.pins().get(key));
    assertEquals(ErDiagram.Mode.COLLAPSED, tab.diagram.modes().get(key));
  }
}
