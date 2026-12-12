package dev.hoori.db.app;

import static dev.hoori.db.app.CatalogRig.PG;
import static dev.hoori.db.app.CatalogRig.SETTLE;
import static dev.hoori.db.app.CatalogRig.SHOP;
import static dev.hoori.db.app.CatalogRig.START;
import static dev.hoori.db.app.CatalogRig.menu;
import static dev.hoori.db.app.CatalogRig.open;
import static dev.hoori.db.app.MonitorTabTest.line;
import static dev.hoori.db.app.TableRig.table;
import static org.junit.jupiter.api.Assertions.*;

import com.rethinkj.ui.App;
import dev.hoori.db.core.TestServer;
import dev.hoori.db.core.connect.Connector;
import dev.hoori.db.core.connection.Provider;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TableDialogTest {
  private static final String EDIT = menu("orders", "Edit table…") + SETTLE;
  private static final String SHOW = "frame\nadvance 1\nframe\n";
  private static final String PREVIEW = "press #table-preview\n" + SHOW;
  private static final String BACK = "press #table-back\n" + SHOW;
  private static final String ADD = "press #add-column\nframe\ntype \"notes\"\nframe\n";

  @AutoClose
  private CatalogRig c;

  @TempDir
  Path dir;

  @BeforeEach
  void setUp() throws Exception {
    c = new CatalogRig(dir);
  }

  private App<State> opened(boolean readOnly) throws Exception {
    c.servers.serve(PG, Provider.POSTGRESQL, "16.4", CatalogRig.PG_OUTLINE);
    var profile = SHOP.withReadOnly(readOnly);
    var app = c.app(profile);
    c.ready(app, profile);
    c.run(
        app,
        START + open(profile.name()) + SETTLE + open("shop") + SETTLE + open("public") + SETTLE);
    return app;
  }

  @Test
  void readOnlyDisablesTheCommandAndViewsHaveTheirOwnMenu() throws Exception {
    var app = opened(true);
    c.run(
        app,
        "press role=treeitem label=\"orders\" right\n" + SHOW + "snap menu\nkey Escape\n" + SHOW
            + "press role=treeitem label=\"order_totals\" right\n" + SHOW + "snap view\n");
    assertTrue(line(c.tree("menu"), "Edit table…").contains("disabled"));
    assertFalse(c.tree("view").contains("Edit table…"));
    assertNull(app.state().dialogs.table);
  }

  @Test
  void unchangedInvalidAndDiscardedDraftsSendNoDdl() throws Exception {
    var app = opened(false);
    c.run(
        app,
        EDIT + "snap initial\n" + ADD + "press #column-name\nkey A control\ntype \"total\"\nframe\n"
            + PREVIEW + "snap invalid\npress #reset-column\nframe\nsnap reset\n" + ADD
            + "press #table-cancel\n" + SHOW + "snap discard\npress #ok\n" + SETTLE);
    assertTrue(line(c.tree("initial"), "#table-preview").contains("disabled"));
    assertTrue(c.tree("invalid").contains("already in use"));
    assertTrue(line(c.tree("reset"), "#table-preview").contains("disabled"));
    assertTrue(c.tree("discard").contains("Discard table edits?"));
    assertNull(app.state().dialogs.table);
    assertFalse(c.servers.calls.stream().anyMatch(x -> x.startsWith("ddl ")));
  }

  @Test
  void inlineSqlIsOptInForEachDialogAndNeverExecutes() throws Exception {
    var app = opened(false);
    var initial = c.view(app, EDIT + ADD);
    assertTrue(line(initial, "#show-sql").contains("checked=false"));
    assertFalse(initial.contains("#draft-ddl"));
    var shown = c.view(app, "press #show-sql\n" + SHOW + "press #copy-ddl\nframe\n");
    assertTrue(shown.contains("#draft-ddl"));
    assertFalse(shown.contains("#execute-ddl"));
    assertTrue(app.clipboard().read().contains("ADD COLUMN \"notes\" text"));
    var invalid = c.view(app, "press #column-name\nkey A control\ntype \"total\"\n" + SHOW);
    assertTrue(invalid.contains("already in use"));
    assertFalse(invalid.contains("#copy-ddl"));
    var reopened =
        c.view(app, "press #reset-column\n" + SHOW + "press #table-cancel\n" + SETTLE + EDIT);
    assertTrue(line(reopened, "#show-sql").contains("checked=false"));
    assertFalse(c.servers.calls.stream().anyMatch(x -> x.startsWith("ddl ")));
  }

  @Test
  void filteredRowsKeepTheirEditsWhenCollapsedAndClearingTheFilter() throws Exception {
    var app = opened(false);
    var filtered = c.view(app, menu("customers", "Edit table…") + SETTLE + """
        press #column-filter
        type "MAIL"
        frame
        press role=button label="email"
        frame
        press role=spinbutton label="Length"
        key A control
        type "320"
        frame
        press #column-name
        key A control
        type "contact"
        frame
        """);
    assertFalse(filtered.contains("role=button label=\"id\""));
    assertTrue(line(filtered, "role=button label=\"contact\"").contains("expanded"));
    var collapsed = c.view(app, "press role=button label=\"contact\"\n" + SHOW);
    assertFalse(collapsed.contains("#column-name"));
    c.run(app, "press #column-filter\nkey Escape\n" + SHOW + PREVIEW + "press #copy-ddl\nframe\n");
    var sql = app.clipboard().read();
    assertTrue(sql.contains("ALTER COLUMN \"email\" TYPE character varying(320)"), sql);
    assertTrue(sql.contains("RENAME COLUMN \"email\" TO \"contact\""), sql);
  }

  @Test
  void sectionCountsFollowTheDraft() throws Exception {
    var app = opened(false);
    c.run(app, EDIT);
    assertCounts(app, 4, 0, 0, 0);
    c.run(app, ADD);
    assertCounts(app, 5, 0, 0, 0);
    c.run(app, "press #reset-column\nframe\npress #drop-column\n" + SHOW);
    assertCounts(app, 3, 0, 0, 0);
    c.run(app, "press role=button label=\"Undo drop\"\n" + SHOW + create("Unique keys"));
    assertCounts(app, 4, 0, 1, 0);
    c.run(app, "press #remove-key\n" + SHOW);
    assertCounts(app, 4, 0, 0, 0);
  }

  private static void assertCounts(
      App<State> app, int columns, int indexes, int unique, int foreign) {
    var tree = app.tree().dump();
    assertCount(tree, "Columns", columns);
    assertCount(tree, "Indexes", indexes);
    assertCount(tree, "Unique keys", unique);
    assertCount(tree, "Foreign keys", foreign);
  }

  private static void assertCount(String tree, String page, int count) {
    var choice = TreeText.block(tree, "role=option label=\"" + page + "\"");
    assertTrue(choice.contains("label=\"" + count + "\""), choice);
  }

  @Test
  void aNarrowWindowKeepsTheDraftWhenTheUserGoesBack() throws Exception {
    var app = opened(false);
    c.run(
        app,
        EDIT + "size 640 400\n" + SHOW + ADD + SHOW + PREVIEW + BACK + "press #table-cancel\n"
            + SHOW + "press #cancel\n" + SHOW + PREVIEW + "press #copy-ddl\nframe\n");
    assertTrue(app.clipboard().read().contains("ADD COLUMN \"notes\" text"));
    app.state().dialogs.table.close(app.state());
  }

  private static String create(String page) {
    return "press role=option label=\"" + page + "\"\n" + SHOW + "press #add-key\n" + SETTLE;
  }

  private static String choose(String field, String name) {
    return "press #key-" + field + "\n" + SHOW + "press role=option label=\"" + name + "\"\n"
        + SHOW;
  }

  private static String addKeys() {
    return create("Indexes") + choose("local-0", "placed_at") + "press #add-pair\nframe\n"
        + choose("local-1", "customer_id") + "press #move-up-1\n" + SHOW
        + create("Unique keys") + choose("local-0", "reference")
        + create("Foreign keys") + choose("table", "public.customers") + SETTLE
        + choose("local-0", "customer_id") + choose("target-0", "id")
        + "press #key-update\n" + SHOW + "press role=menuitem label=\"CASCADE\"\n" + SHOW;
  }

  @Test
  void reviewBackAndExecuteRefreshTheOpenTableOnPostgres() throws Exception {
    var server = TestServer.of(Provider.POSTGRESQL);
    var profile = server.profile().withName("shop-local");
    try (var connection = Connector.open(
                profile, TestServer.password(), server.driver(), Duration.ofSeconds(10))
            .connection();
        var statement = connection.createStatement()) {
      statement.execute("""
          CREATE TABLE orders (
            id bigint PRIMARY KEY, customer_id bigint NOT NULL, placed_at timestamp,
            total numeric(12,2), status text, reference varchar(40))
          """);
      try {
        statement.execute("CREATE TABLE customers (id bigint PRIMARY KEY)");
        statement.execute("INSERT INTO customers VALUES (24), (36), (81)");
        statement.execute("""
            INSERT INTO orders VALUES
              (1038, 24, '2026-03-04 10:18:00', 129.90, 'shipped', 'WEB-1038'),
              (1039, 36, '2026-03-05 11:24:00', 48.00, 'paid', 'WEB-1039'),
              (1040, 81, '2026-03-05 12:45:00', 79.50, 'pending', 'WEB-1040')
            """);
        var app = c.app(server, profile);
        c.run(
            app,
            START + open(profile.name()) + SETTLE + open(TestServer.DATABASE) + SETTLE
                + open("public") + SETTLE + open("customers") + SETTLE
                + table("orders") + SETTLE + EDIT + ADD + """
            press role=button label="reference"
            frame
            press #column-type
            key A control
            type "varchar(80)"
            frame
            advance 1
            frame
            """ + PREVIEW
                + "press #copy-ddl\nframe\n");
        assertEquals("""
            ALTER TABLE "public"."orders"
              ALTER COLUMN "reference" TYPE varchar(80),
              ADD COLUMN "notes" text;""", app.clipboard().read());
        assertEquals(6, app.state().tables(profile.id()).getFirst().columns.size());
        c.run(
            app,
            BACK + "press role=button label=\"status\"\nframe\npress #drop-column\n" + SHOW
                + PREVIEW);
        assertTrue(line(app.tree().dump(), "#execute-ddl").contains("disabled"));
        c.run(app, "press #confirm-drop\nframe\n");
        assertFalse(line(app.tree().dump(), "#execute-ddl").contains("disabled"));
        c.run(
            app,
            BACK + "press role=button label=\"Undo drop\"\n" + SHOW + addKeys() + PREVIEW
                + "press #copy-ddl\nframe\npress #execute-ddl\n" + SETTLE);
        var ddl = app.clipboard().read();
        assertTrue(ddl.contains("CREATE INDEX \"ix_orders_customer_id_placed_at\""), ddl);
        assertTrue(ddl.contains("UNIQUE (\"reference\")"), ddl);
        assertTrue(
            ddl.contains("REFERENCES \"public\".\"customers\" (\"id\") ON UPDATE CASCADE"), ddl);
        assertNull(app.state().dialogs.table);
        var tab = app.state().tables(profile.id()).getFirst();
        assertEquals("notes", tab.columns.getLast().name());
        assertEquals(tab.columns, app.state().catalog.columns(profile.id(), tab.table));
        assertTrue(app.state().catalog.indexes(profile.id(), tab.table).stream()
            .anyMatch(i -> i.name().equals("uq_orders_reference") && i.unique()));
        var foreign = app.state().catalog.foreignKeys(profile.id(), tab.table).getFirst();
        assertEquals("customers", foreign.referenced().name());
        assertTrue(
            app.state().catalog.foreignKeys(profile.id(), foreign.referenced()).contains(foreign));
        c.run(app, EDIT);
        assertCounts(app, 7, 2, 1, 1);
        app.state().dialogs.table.close(app.state());
        try (var result =
            statement.executeQuery("SELECT reference,notes,status FROM orders WHERE id=1038")) {
          assertEquals(80, result.getMetaData().getPrecision(1));
          assertTrue(result.next());
          assertEquals("WEB-1038", result.getString(1));
          assertNull(result.getString(2));
          assertEquals("shipped", result.getString(3));
        }
      } finally {
        statement.execute("DROP TABLE orders");
        statement.execute("DROP TABLE IF EXISTS customers");
      }
    }
  }
}
