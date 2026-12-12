package dev.hoori.db.app;

import static dev.hoori.db.app.CatalogTreeTest.LEGACY;
import static dev.hoori.db.app.CatalogTreeTest.MYSQL;
import static dev.hoori.db.app.CatalogTreeTest.PG;
import static dev.hoori.db.app.CatalogTreeTest.SETTLE;
import static dev.hoori.db.app.CatalogTreeTest.SHOP;
import static dev.hoori.db.app.CatalogTreeTest.START;
import static dev.hoori.db.app.CatalogTreeTest.menu;
import static dev.hoori.db.app.CatalogTreeTest.open;
import static dev.hoori.db.app.MonitorTabTest.line;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rethinkj.ui.App;
import dev.hoori.db.core.connection.SettingsStore;
import dev.hoori.db.core.log.Purpose;
import dev.hoori.db.core.query.QueryException;
import dev.hoori.db.core.types.TypeScript;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** TypeScript types of a schema's, a database's or one table's columns, in a tab of their own. */
class TypesTabTest {

  static final String TYPES = "TypeScript types";

  @TempDir
  Path dir;

  final CatalogTreeTest c = new CatalogTreeTest();

  @BeforeEach
  void setUp() throws Exception {
    c.dir = dir;
    c.setUp();
    c.servers
        .comment(PG + "/shop.public.customers", "Everyone who ordered.")
        .comment(PG + "/shop.public.customers.email", "Where receipts go.");
  }

  @AfterEach
  void tearDown() throws Exception {
    c.tearDown();
  }

  /** The app with shop-prod connected and the types of its schema public open. */
  App<State> types() throws Exception {
    var app = c.app(SHOP);
    c.ready(app, SHOP);
    c.run(app, START + open("shop-prod") + SETTLE + open("shop") + SETTLE);
    c.run(app, menu("public", "Structure", TYPES) + SETTLE);
    return app;
  }

  private static List<TypesTab> openTypes(App<State> app) {
    return app.state().tabs.groups().stream()
        .flatMap(group -> group.tabs().stream())
        .filter(TypesTab.class::isInstance)
        .map(TypesTab.class::cast)
        .toList();
  }

  static TypesTab tab(App<State> app) {
    return openTypes(app).getFirst();
  }

  static String text(App<State> app) {
    return tab(app).text(app.state());
  }

  /** Chooses the option's value from its list. */
  static String choose(String option, String value) {
    return """
        press role=combobox label="%s"
        frame
        advance 1
        frame
        press role=menuitem label="%s"
        frame
        advance 1
        frame
        """.formatted(option, value);
  }

  static String path(Path file) {
    return file.toString().replace("\\", "\\\\");
  }

  @Test
  void aSchemasMenuDeclaresItsTablesAndViewsOnASessionOfItsOwn() throws Exception {
    var app = types();
    c.run(app, "snap types\n");
    var tree = c.tree("types");
    assertTrue(tree.contains("label=\"shop-prod: Types of shop.public\""), tree);
    assertTrue(tree.contains("\"2 tables and 1 view · TypeScript\""), tree);
    // The permanent options bar is gone; TypeScript formatting lives in Settings.
    assertFalse(tree.contains("#types-options"), tree);
    assertTrue(tree.contains("#types-settings"), tree);
    assertFalse(tree.contains("label=\"Documents\""), tree);
    assertEquals("""
        /** Everyone who ordered. */
        export interface Customers {
          id: number;
          name: string | null;
          /** Where receipts go. */
          email: string | null;
        }

        export interface Orders {
          id: string;
          customer_id: number | null;
          placed_at: string | null;
          total: string | null;
        }

        export interface OrderTotals {
          customer_id: number | null;
          total: string | null;
        }
        """, text(app));
    // Read anew on the second link, the tab's own, read-only as the tree's, and logged as a
    // read of the catalog.
    assertTrue(
        c.servers.linked.contains("2 types " + PG + "/shop.public"), c.servers.linked.toString());
    assertTrue(c.servers.readOnly(2));
    assertTrue(
        app.state().statements.entries().stream()
            .anyMatch(e -> e.sent().text().equals("types " + PG + "/shop.public")
                && e.sent().purpose() == Purpose.CATALOG),
        app.state().statements.entries().toString());
    // Opened again, it goes to the tab it has.
    c.run(app, menu("public", "Structure", TYPES) + SETTLE);
    assertEquals(1, openTypes(app).size());
  }

  @Test
  void theOptionsInSettingsApplyAtOnceAndAreKept() throws Exception {
    var app = types();
    c.run(app, """
        press #types-settings
        frame
        advance 1
        frame
        window "Settings"
        frame
        press role=radio label="type"
        frame
        press role=switch label="Export declarations"
        frame
        press role=radio label="?"
        frame
        press role=radio label="bigint"
        frame
        wheel #page-TYPESCRIPT 0 400
        frame
        press role=radio label="Date"
        frame
        window main
        frame
        advance 2
        frame
        await
        frame
        snap options
        """);
    var text = text(app);
    assertTrue(text.contains("""
            type Orders = {
              id: bigint;
              customer_id?: number;
              placed_at?: Date;
              total?: string;
            };
            """), text);
    assertFalse(text.contains("export"), text);
    var options = new TypeScript.Options(
        TypeScript.Form.TYPE,
        false,
        TypeScript.Nullable.OPTIONAL,
        TypeScript.BigIntegers.BIGINT,
        TypeScript.Decimals.STRING,
        TypeScript.Moments.DATE);
    assertEquals(options, app.state().settings.typeScript());
    assertEquals(
        options, new SettingsStore(dir.resolve("config")).load().settings().typeScript());
    // A table's types are written with the same Settings too.
    c.run(
        app,
        open("public") + SETTLE + menu("customers", "Structure", TYPES) + SETTLE + "snap table\n");
    var tree = c.tree("table");
    assertTrue(tree.contains("label=\"shop-prod: Types of customers\""), tree);
    var table =
        openTypes(app).stream().filter(x -> x.table.isPresent()).findFirst().orElseThrow();
    assertTrue(
        table.text(app.state()).startsWith("/** Everyone who ordered. */\ntype Customers = {"),
        table.text(app.state()));
    assertTrue(c.servers.calls.contains("types " + PG + "/shop.public.customers"));
  }

  @Test
  void copyPutsTheDeclarationsOnTheClipboard() throws Exception {
    var app = types();
    c.run(app, "press role=button label=\"Copy\"\nframe\nsnap copied\n");
    assertEquals(text(app), app.clipboard().read());
    assertTrue(c.tree("copied").contains("Copied to the clipboard"), c.tree("copied"));
  }

  @Test
  void nothingToDeclareHasNothingToCopyOrSave() throws Exception {
    var app = types();
    tab(app).found = List.of();
    app.invalidate();
    c.run(app, "frame\nsnap empty\n");
    var empty = c.tree("empty");
    assertTrue(empty.contains("Nothing to declare"), empty);
    assertTrue(line(empty, "role=button label=\"Copy\"").contains("disabled"), empty);
    assertTrue(line(empty, "role=button label=\"Save as…\"").contains("disabled"), empty);
  }

  @Test
  void saveAsWritesATsFileAndAsksBeforeReplacingOneItsNameGainedTs() throws Exception {
    var app = types();
    var file = dir.resolve("shop.ts");
    c.run(
        app,
        "dialog \"" + path(file) + "\"\npress role=button label=\"Save as…\"\nframe\n" + SETTLE
            + "snap saved\n");
    assertEquals(text(app), Files.readString(file));
    assertTrue(c.tree("saved").contains("Saved as shop.ts"), c.tree("saved"));
    // A name without an extension gets .ts; where that file exists, it waits to be let replace it.
    var named = dir.resolve("models.ts");
    Files.writeString(named, "old");
    boolean posix = dir.getFileSystem().supportedFileAttributeViews().contains("posix");
    var shared = PosixFilePermissions.fromString("rw-r-----");
    if (posix) {
      Files.setPosixFilePermissions(named, shared);
    }
    c.run(
        app,
        "dialog \"" + path(dir.resolve("models")) + "\"\npress role=button label=\"Save as…\"\n"
            + "frame\n" + SETTLE + "snap asked\n");
    var asked = c.tree("asked");
    assertTrue(asked.contains("models.ts exists already"), asked);
    assertEquals("old", Files.readString(named));
    c.run(app, "press role=button label=\"Replace it\"\nframe\n" + SETTLE + "snap replaced\n");
    assertEquals(text(app), Files.readString(named));
    if (posix) {
      assertEquals(shared, Files.getPosixFilePermissions(named));
      var regular = Files.createFile(dir.resolve("regular"));
      assertEquals(Files.getPosixFilePermissions(regular), Files.getPosixFilePermissions(file));
    }
  }

  @Test
  void aDatabaseWithoutSchemasHasTypesAndOneWithSchemasHasNone() throws Exception {
    var app = c.app(SHOP, LEGACY);
    c.ready(app, SHOP, LEGACY);
    // The connection's row is named legacy too; the database's is the one below it.
    c.run(
        app,
        START + open("legacy") + SETTLE
            + "press role=treeitem label=\"legacy\" level=2 right\nframe\nadvance 1\nframe\n"
            + CatalogTreeTest.menuPath("Structure", TYPES) + SETTLE
            + "snap mysql\n");
    var types = openTypes(app);
    assertEquals(1, types.size(), c.tree("mysql"));
    assertEquals("""
        export interface Accounts {
          id: number;
          login: string | null;
        }
        """, types.getFirst().text(app.state()));
    assertTrue(c.servers.calls.contains("types " + MYSQL + "/legacy"), c.servers.calls.toString());
    // PostgreSQL's database holds schemas, whose menus have it.
    c.run(
        app,
        open("shop-prod") + SETTLE + "press role=treeitem label=\"shop\" right\nframe\nadvance 1\n"
            + "frame\nsnap shop\nkey Escape\nframe\n");
    assertFalse(c.tree("shop").contains("role=menuitem label=\"Structure\""), c.tree("shop"));
  }

  @Test
  void aFailedReadSaysWhyAndRefreshReadsAgain() throws Exception {
    c.servers.fail(
        "types " + PG + "/shop.public", FakeServers.queryFailure(QueryException.Failure.OTHER));
    var app = types();
    c.run(app, "snap failed\n");
    var failed = c.tree("failed");
    assertTrue(failed.contains("The types could not be read"), failed);
    assertTrue(line(failed, "role=button label=\"Copy\"").contains("disabled"), failed);
    c.servers.heal("types " + PG + "/shop.public");
    c.run(app, "press role=button label=\"Refresh\"\nframe\n" + SETTLE + "snap read\n");
    assertTrue(text(app).contains("export interface Customers {"), text(app));
  }

  @Test
  void reconnectRetriesTypesWithoutRepeatingAnOpenSearch() throws Exception {
    c.servers.fail(
        "types " + PG + "/shop.public", FakeServers.queryFailure(QueryException.Failure.OTHER));
    var app = types();
    c.run(app, menu("public", "Find…") + SETTLE + FindTabTest.search("cust"));
    var query = "objects " + PG + "/shop.public";
    assertTrue(c.servers.calls.contains(query), c.servers.calls.toString());

    c.run(app, menu("shop-prod", "Disconnect") + SETTLE);
    c.servers.heal("types " + PG + "/shop.public");
    c.run(app, open("shop-prod") + SETTLE + SETTLE + "snap reconnected\n");
    assertTrue(text(app).contains("export interface Customers {"), text(app));
    assertEquals(1, c.servers.calls.stream().filter(query::equals).count());
    assertTrue(FindTabTest.results(c.tree("reconnected")).contains("customers"));
  }

  @Test
  void theFileMenuDeclaresTheTableSelectedInTheTree() throws Exception {
    var app = c.app(SHOP);
    c.ready(app, SHOP);
    c.run(
        app,
        START + open("shop-prod") + SETTLE + open("shop") + SETTLE + open("public") + SETTLE
            + "press role=treeitem label=\"orders\"\nframe\n"
            + "key P control shift\nframe\nadvance 1\nframe\n"
            + "type \"TypeScript\"\nframe\nkey Enter\nframe\nadvance 1\nframe\n" + SETTLE
            + "snap palette\n");
    var tree = c.tree("palette");
    assertTrue(tree.contains("label=\"shop-prod: Types of orders\""), tree);
    assertTrue(text(app).startsWith("export interface Orders {"), text(app));
  }
}
