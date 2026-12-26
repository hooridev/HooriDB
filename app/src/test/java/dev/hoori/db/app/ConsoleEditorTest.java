package dev.hoori.db.app;

import static dev.hoori.db.app.CatalogRig.INVENTORY;
import static dev.hoori.db.app.CatalogRig.PG;
import static dev.hoori.db.app.CatalogRig.SETTLE;
import static dev.hoori.db.app.CatalogRig.SHOP;
import static dev.hoori.db.app.CatalogRig.open;
import static dev.hoori.db.app.ConsoleRig.COUNT;
import static dev.hoori.db.app.ConsoleRig.RUN;
import static dev.hoori.db.app.ConsoleRig.RUN_ALL;
import static dev.hoori.db.app.ConsoleRig.type;
import static dev.hoori.db.app.TreeText.line;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rethinkj.ui.App;
import com.rethinkj.ui.Cursor;
import com.rethinkj.ui.El;
import dev.hoori.db.core.catalog.CatalogException;
import dev.hoori.db.core.catalog.Database;
import dev.hoori.db.core.catalog.Routine;
import dev.hoori.db.core.catalog.Schema;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.connect.ConnectionException;
import dev.hoori.db.core.connection.ConnectionProfile;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.connection.Settings;
import dev.hoori.db.core.execution.Failure;
import dev.hoori.db.core.execution.Result;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.AbstractList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A console's editor: where an error is, and what it suggests at the caret. */
class ConsoleEditorTest {

  private static final Pattern CARET = Pattern.compile(" caret (\\d+)");
  private static final Pattern OPTION = Pattern.compile(" label=\"((?:[^\"\\\\]|\\\\.)*+)\"");

  static final String WRONG = "SELECT id\nFROM orders\nWHERE WHERE id = 1";
  static final String ITEMS = "SELECT count(*) FROM items";
  static final String MARIA_WRONG = "SELECT sku,\n  name\nFROM items\nWHERE sku IN ('a',, 'b')";

  @TempDir
  Path dir;

  @AutoClose
  private ConsoleRig console;

  FakeServers servers;

  @BeforeEach
  void setUp() throws Exception {
    console = new ConsoleRig(dir);
    servers = console
        .servers
        .statement(ITEMS, List.of(FakeServers.made(1, "count: bigint")))
        .statement(
            WRONG,
            List.of(new Failure(
                Failure.Kind.INVALID,
                "syntax error at or near \"WHERE\"",
                "42601",
                0,
                WRONG.indexOf("WHERE id") + 1,
                "",
                0,
                0,
                "",
                "",
                "",
                "")))
        .statement(
            MARIA_WRONG,
            List.of(new Failure(
                Failure.Kind.INVALID,
                "You have an error in your SQL syntax; check the manual that corresponds to your"
                    + " MariaDB server version for the right syntax to use near ' 'b')' at line 4",
                "42000",
                1064,
                0,
                "",
                0,
                4,
                " 'b')",
                "",
                "",
                "")));
  }

  /** What the console's editor underlines in the last frame, or null for nothing. */
  Failure.Place underlined(App<State> app) throws Exception {
    var underlinedTree = app.tree().dump();
    var underline =
        Pattern.compile(" squiggle (\\d+)-(\\d+)").matcher(line(underlinedTree, "#sql"));
    return underline.find()
        ? new Failure.Place(
            Integer.parseInt(underline.group(1)), Integer.parseInt(underline.group(2)))
        : null;
  }

  static String caret(String tree) {
    var l = line(tree, "#sql");
    return CARET.matcher(l).results().map(r -> r.group(1)).findFirst().orElse(l);
  }

  @Test
  void anErrorOfAStatementWithParametersIsUnderlinedInTheTextTheyWereBoundInto() throws Exception {
    var template = "SELECT id\nFROM orders\nWHERE status = :status WHERE id = 1";
    var bound = "SELECT id\nFROM orders\nWHERE status = 'paid' WHERE id = 1";
    servers.statement(
        bound,
        List.of(new Failure(
            Failure.Kind.INVALID,
            "syntax error at or near \"WHERE\"",
            "42601",
            0,
            bound.indexOf("WHERE id") + 1,
            "",
            0,
            0,
            "",
            "",
            "",
            "")));
    var app = console.console(SHOP);
    console.c.run(
        app,
        type(template) + "key Enter control\nframe\nadvance 1\nframe\n"
            + "press #param-status\nframe\ntype \"paid\"\nframe\n"
            + "press #parameters-run\nframe\nadvance 1\nframe\n" + SETTLE);
    int at = template.indexOf("WHERE id");
    assertEquals(new Failure.Place(at, at + 5), underlined(app));
  }

  @Test
  void anErrorInTheSecondStatementIsUnderlinedWhereTheServerSaysAndTheCaretGoesThere()
      throws Exception {
    var app = console.console(SHOP);
    var text = COUNT + ";\n" + WRONG + ";";
    int at = text.indexOf(WRONG) + WRONG.indexOf("WHERE id");
    String failed = console.c.view(app, type(text) + RUN_ALL);
    assertEquals(new Failure.Place(at, at + 5), underlined(app));
    assertEquals(String.valueOf(at), caret(failed), line(failed, "#sql"));
    assertTrue(line(failed, "#sql").contains("squiggle " + at + "-" + (at + 5)), failed);
    assertTrue(failed.contains("\"syntax error at or near \\\"WHERE\\\"\""), failed);
    assertTrue(line(failed, "#end-3").contains("syntax error at or near"), failed);
    // Typing before it moves the underline and keeps its inline message.
    var typedTree = console.c.view(app, "type \" \"\nframe\n");
    assertEquals(new Failure.Place(at + 1, at + 6), underlined(app));
    assertTrue(line(typedTree, "#end-3").contains("syntax error at or near"));
    // Inserting a line above moves the underline and its inline message down a line.
    var shiftedTree = console.c.view(app, "key Home control\nkey Enter\nframe\n");
    assertEquals(new Failure.Place(at + 2, at + 7), underlined(app));
    assertTrue(line(shiftedTree, "#end-4").contains("syntax error at or near"));
    // Editing the underlined text itself drops the underline and inline message.
    console.c.run(app, "key Z control\nframe\n");
    console.tab(app).editor.select(at + 2, at + 2);
    app.invalidate();
    var editedTree = console.c.view(app, "frame\ntype \"X\"\nframe\n");
    assertNull(underlined(app));
    assertFalse(editedTree.contains("#end-"), editedTree);
    // Undoing back to the sent text restores the underline; while a new run runs, it is gone.
    console.c.run(app, "key Z control\nframe\nkey Z control\nframe\n");
    assertEquals(new Failure.Place(at, at + 5), underlined(app));
    var held = servers.hold("run " + PG + " " + COUNT);
    console.c.run(app, "key Home control\nkey Enter control\nframe\n");
    assertNull(underlined(app));
    held.countDown();
    console.c.run(app, SETTLE);
    assertNull(underlined(app));
  }

  /** The sixth review's sixth finding: a Run refused while one runs leaves that one's underline. */
  @Test
  void aRunRefusedWhileOneRunsLeavesItsUnderline() throws Exception {
    var app = console.console(SHOP);
    var text = COUNT + ";\n" + WRONG + ";";
    int at = text.indexOf(WRONG) + WRONG.indexOf("WHERE id");
    var key = "run " + PG + " " + WRONG;
    console.c.run(app, type(COUNT + ";") + RUN); // the session is open
    var held = servers.hold(key);
    console.c.run(app, type("\n" + WRONG + ";") + "key Enter control\nframe\nframe\n");
    CatalogRig.eventually(() -> servers.calls.contains(key));
    // Another statement, refused: something runs.
    console.c.run(app, "key Home control\nkey Enter control\nframe\n");
    held.countDown();
    console.c.run(app, SETTLE);
    assertEquals(new Failure.Place(at, at + 5), underlined(app));
  }

  /** An error that comes while another tab is shown puts the caret there all the same. */
  @Test
  void anErrorWhileAnotherTabIsShownPutsTheCaretThereAsTheTabIsShown() throws Exception {
    var app = console.console(SHOP);
    var text = COUNT + ";\n" + WRONG + ";";
    int at = text.indexOf(WRONG) + WRONG.indexOf("WHERE id");
    var key = "run " + PG + " " + WRONG;
    console.c.run(app, type(COUNT + ";") + RUN); // the session is open
    var held = servers.hold(key);
    console.c.run(app, type("\n" + WRONG + ";") + "key Enter control\nframe\nframe\n");
    CatalogRig.eventually(() -> servers.calls.contains(key));
    var other = console.c.view(app, "key N control\nframe\nadvance 1\nframe\n");
    held.countDown();
    var shownTree = console.c.view(app, SETTLE + "key PageUp control\nframe\nadvance 1\nframe\n");
    assertEquals(2, app.state().consoles(null).size(), other);
    assertEquals(new Failure.Place(at, at + 5), underlined(app));
    var shown = shownTree;
    assertEquals(String.valueOf(at), caret(shown), line(shown, "#sql"));
  }

  /** In Manual a statement is read whole in its one call; its error is underlined all the same. */
  @Test
  void anErrorInManualIsUnderlinedToo() throws Exception {
    var app = console.console(SHOP);
    int at = WRONG.indexOf("WHERE id");
    console.c.run(app, ConsoleTransactions.MANUAL + type(WRONG) + RUN);
    assertEquals(new Failure.Place(at, at + 5), underlined(app));
  }

  static final String LATE = "SELECT id / (300 - id) FROM orders";

  /** An error in a later portion of a read, as the grid scrolls, is underlined where it is. */
  @Test
  void anErrorInALaterPortionIsUnderlined() throws Exception {
    int at = LATE.indexOf("/");
    servers.statement(
        LATE,
        List.of(
            FakeServers.made(250, "id: bigint"),
            new Failure(
                Failure.Kind.OTHER,
                "division by zero",
                "22012",
                0,
                at + 1,
                "",
                0,
                0,
                "",
                "",
                "",
                "")));
    var app = console.console(SHOP);
    console.c.run(app, type(LATE) + RUN + "scroll #grid row 180\nframe\nframe\n" + SETTLE);
    assertEquals(new Failure.Place(at, at + 1), underlined(app));
  }

  @Test
  void mariadbsLineAndNearTextFindThePlaceInASelectedStatement() throws Exception {
    var app = console.console(INVENTORY);
    var text = ITEMS + ";\n" + MARIA_WRONG + ";";
    // The second comma of the last line: MariaDB's text begins after it.
    int at = text.indexOf(",, 'b'") + 1;
    // Selected from the start of the second line to the end.
    String failed = console.c.view(
        app, type(text) + "key Home control\nkey ArrowDown\nkey End control shift\nframe\n" + RUN);
    assertEquals(new Failure.Place(at, at + 1), underlined(app));
    assertEquals(String.valueOf(at), caret(failed), line(failed, "#sql"));
  }

  static final String QUOTED = "quoted.example.com";
  static final ConnectionProfile ODD = ConnectionProfile.of(Provider.POSTGRESQL)
      .withName("odd")
      .withHost(QUOTED)
      .withDatabase("shop")
      .withUser("shop_app");

  /** The tree's connection open, and the tables of its schema public with their columns. */
  static final String TREE = open("shop-prod")
      + SETTLE
      + open("shop")
      + SETTLE
      + open("public")
      + SETTLE
      + open("orders")
      + SETTLE;

  static final String COMPLETE = "key Space control\nframe\nadvance 1\nframe\n";

  /** The labels of the completions shown, in order. */
  static List<String> options(String tree) {
    return tree.lines()
        .dropWhile(l -> !l.contains("#completions"))
        .filter(l -> l.contains("role=option"))
        .map(l -> OPTION
            .matcher(l)
            .results()
            .map(r -> r.group(1))
            .findFirst()
            .orElse(l)
            .replace("\\\"", "\""))
        .toList();
  }

  @Test
  void afterAnAliasAndADotTheColumnsOfItsTableAlsoWhereItsFromComesLater() throws Exception {
    var app = console.console(SHOP);
    // The caret right after "SELECT " of the statement.
    var columnsTree = console.c.view(
        app,
        TREE + type("SELECT  FROM orders o") + "key Home\n" + "key ArrowRight\n".repeat(7)
            + "type \"o.\"\n" + COMPLETE);
    var columns = options(columnsTree);
    assertEquals(List.of("customer_id", "id", "placed_at", "total"), columns);
    // Typed on: those that start with it.
    var typedTree = console.c.view(app, "type \"t\"\nframe\n");
    assertEquals(List.of("total", "customer_id", "placed_at"), options(typedTree));
    console.c.run(app, "key Enter\nframe\n");
    assertEquals("SELECT o.total FROM orders o", console.tab(app).text);
  }

  @Test
  void afterASchemaAndADotItsTablesAndViews() throws Exception {
    var app = console.console(SHOP);
    var tablesTree = console.c.view(app, TREE + type("SELECT * FROM public.") + COMPLETE);
    assertEquals(List.of("customers", "order_totals", "orders"), options(tablesTree));
  }

  /** A dot typed after a schema or an alias opens the list at once; one after a number does not. */
  @Test
  void aDotTypedOpensTheListOfWhatComesAfterIt() throws Exception {
    var app = console.console(SHOP);
    console.c.trees(
        app,
        TREE + type("SELECT * FROM public") + "type \".\"\nframe\nadvance 1\nframe\nsnap tables\n"
            + "key A control\nkey Delete\n" + type("SELECT  FROM orders o") + "key Home\n"
            + "key ArrowRight\n".repeat(7) + "type \"o.\"\nframe\nadvance 1\nframe\nsnap columns\n"
            + "key Escape\nkey A control\nkey Delete\n" + type("SELECT 1")
            + "type \".\"\nframe\nadvance 1\nframe\n" + SETTLE + "snap number\n");
    assertEquals(List.of("customers", "order_totals", "orders"), options(console.c.tree("tables")));
    assertEquals(
        List.of("customer_id", "id", "placed_at", "total"), options(console.c.tree("columns")));
    assertFalse(console.c.tree("number").contains("#completions"), console.c.tree("number"));
  }

  @Test
  void whatIsNotReadYetIsReadOnTheTreesConnectionWhileTheListWaitsOnItsLoadingRow()
      throws Exception {
    var app = console.console(SHOP);
    var tables = "all tables " + PG + "/shop";
    var held = servers.hold(tables);
    var unreadTree = console.c.view(
        app,
        open("shop-prod") + SETTLE + type("SELECT * FROM o") + "type \"r\"\n"
            + "frame\nadvance 1\nframe\n");
    // Nothing of shop is read yet: the list stays open on its loading row while it is read.
    var unread = unreadTree;
    assertEquals(List.of(), options(unread));
    assertTrue(unread.contains("#completions") && unread.contains("#loading"), unread);
    held.countDown();
    // What the read brought shows without another keystroke.
    var arrived = console.c.view(app, SETTLE + "frame\n");
    assertEquals(List.of("order_totals", "orders"), options(arrived).subList(0, 2));
    assertFalse(arrived.contains("#loading"), arrived);
    var readTree = console.c.view(app, "type \"d\"\nframe\nadvance 1\nframe\n");
    assertEquals(List.of("order_totals", "orders"), options(readTree));
    assertEquals(
        1, servers.calls.stream().filter(tables::equals).count(), servers.calls.toString());
    // On the tree's connection, not on the console's, which is not even open.
    assertEquals(
        1, servers.calls.stream().filter(("open " + PG + "/shop")::equals).count());
    // The columns of a table of the statement, as soon as it is one.
    var columnsTree = console.c.view(
        app,
        "key Escape\ntype \"ers o WHERE \"\n" + COMPLETE + SETTLE
            + "type \"t\"\ntype \"o\"\nframe\n" + "advance 1\nframe\n");
    assertTrue(
        servers.calls.contains("columns " + PG + "/shop.public.orders"), servers.calls.toString());
    assertEquals("total", options(columnsTree).getFirst());
  }

  @Test
  void aFailedReadEndsTheLoadingRowAndLeavesWhatTheListHas() throws Exception {
    var app = console.console(SHOP);
    servers.fail(
        "all tables " + PG + "/shop", FakeServers.notRead(CatalogException.Failure.ACCESS_DENIED));
    var failed = console.c.view(
        app, open("shop-prod") + SETTLE + type("SELECT o") + "type \"r\"\n" + SETTLE + "frame\n");
    assertTrue(options(failed).contains("ORDER"), failed);
    assertFalse(failed.contains("#loading"), failed);
  }

  @Test
  void aReadThatBringsLessThanItWantedIsNotAskedAgainByItself() throws Exception {
    var keys = "foreign keys " + PG + "/shop.public.orders";
    servers.fail(keys, FakeServers.notRead(CatalogException.Failure.ACCESS_DENIED));
    var app = console.console(SHOP);
    console.c.trees(
        app,
        TREE + type("SELECT * FROM orders JOIN o") + "type \"r\"\nframe\nadvance 1\nframe\n"
            + SETTLE + SETTLE + "snap settled\n");
    long asked = servers.calls.stream().filter(keys::equals).count();
    var laterTree = console.c.view(app, SETTLE + SETTLE + SETTLE);
    assertEquals(
        asked, servers.calls.stream().filter(keys::equals).count(), servers.calls.toString());
    var later = laterTree;
    assertTrue(options(later).contains("orders"), later);
    assertFalse(later.contains("#loading"), later);
  }

  @Test
  void theHighlightedTableShowsItsDocumentationBesideTheList() throws Exception {
    var app = console.console(SHOP);
    var orders = console.c.view(
        app,
        TREE + type("SELECT * FROM or") + "type \"d\"\nframe\nadvance 1\nframe\n"
            + "key ArrowDown\nframe\n" + DOCUMENTED);
    assertEquals(List.of("order_totals", "orders"), options(orders));
    assertTrue(orders.contains("#documentation"), orders);
    assertTrue(orders.contains("Table public.orders"), orders);
    assertTrue(orders.contains("total numeric(12,2)"), orders);
  }

  @Test
  void theDocumentationOfATableWhoseColumnsWereUnreadShowsThemWhileTheHighlightStays()
      throws Exception {
    var app = console.console(SHOP);
    // The table at first, which reads its columns, and once they are, its columns.
    var readTree = console.c.view(
        app,
        TREE + type("SELECT * FROM cu") + "type \"s\"\n" + "frame\nadvance 1\nframe\n" + DOCUMENTED
            + DOCUMENTED);
    assertTrue(
        servers.calls.contains("columns " + PG + "/shop.public.customers"),
        servers.calls.toString());
    var read = readTree;
    assertTrue(read.contains("email character varying(255)"), read);
  }

  /** The documentation's delay, its work, and the frame that shows it. */
  static final String DOCUMENTED = "advance 1\nframe\nawait\nframe\nadvance 1\nframe\n";

  @Test
  void aColumnOfTwoTablesIsListedForEachWithItsTable() throws Exception {
    var app = console.console(SHOP);
    var sql = "SELECT i FROM orders o JOIN customers c";
    var repeated = console.c.view(
        app,
        TREE + type(sql) + "key Home\n" + "key ArrowRight\n".repeat(8) + "type \"d\"\n" + READ);
    assertEquals(List.of("id", "id"), options(repeated).subList(0, 2));
    var list = repeated.substring(repeated.indexOf("#completions"));
    // The alias names the table, and the documentation follows the highlight.
    assertTrue(list.contains("text \"o\"") && list.contains("text \"c\""), list);
    console.c.trees(
        app, DOCUMENTED + "snap first\nkey ArrowDown\nframe\n" + DOCUMENTED + "snap second\n");
    assertTrue(console.c.tree("first").contains("In table public.orders"), console.c.tree("first"));
    var second = console.c.tree("second");
    assertTrue(second.contains("In table public.customers"), second);
    console.c.run(app, "key Enter\nframe\n");
    assertEquals("SELECT c.id FROM orders o JOIN customers c", console.tab(app).text);
  }

  @Test
  void anAliasOfTwoTablesInAUnionNamesEachColumnByItsTable() throws Exception {
    var app = console.console(SHOP);
    var sql = "SELECT i FROM orders t UNION ALL SELECT id FROM customers t";
    console.c.trees(
        app,
        TREE + type(sql) + "key Home\n" + "key ArrowRight\n".repeat(8) + "type \"d\"\n" + READ
            + DOCUMENTED + "snap first\nkey ArrowDown\nframe\n" + DOCUMENTED + "snap second\n");
    var first = console.c.tree("first");
    assertEquals(List.of("id", "id"), options(first).subList(0, 2));
    var list = first.substring(first.indexOf("#completions"));
    assertTrue(list.contains("text \"orders\"") && list.contains("text \"customers\""), list);
    assertTrue(first.contains("In table public.orders"), first);
    var second = console.c.tree("second");
    assertTrue(second.contains("In table public.customers"), second);
  }

  @Test
  void anAliasThatIsAnotherTablesNameNamesEachColumnByItsTable() throws Exception {
    var app = console.console(SHOP);
    var sql = "SELECT i FROM customers orders UNION ALL SELECT id FROM orders";
    var named = console.c.view(
        app,
        TREE + type(sql) + "key Home\n" + "key ArrowRight\n".repeat(8) + "type \"d\"\n" + READ);
    assertEquals(List.of("id", "id"), options(named).subList(0, 2));
    var list = named.substring(named.indexOf("#completions"));
    assertTrue(list.contains("text \"orders\"") && list.contains("text \"customers\""), list);
  }

  @Test
  void aColumnOfATableJoinedToItselfIsListedForEachAlias() throws Exception {
    var app = console.console(SHOP);
    var sql = "SELECT i FROM orders parent JOIN orders child";
    var self = console.c.view(
        app,
        TREE + type(sql) + "key Home\n" + "key ArrowRight\n".repeat(8) + "type \"d\"\n" + READ);
    assertEquals(List.of("id", "id"), options(self).subList(0, 2));
    var list = self.substring(self.indexOf("#completions"));
    assertTrue(list.contains("text \"parent\"") && list.contains("text \"child\""), list);
    // Two entries, so the documentation of the second is asked for anew.
    var child = console.c.view(app, "key ArrowDown\nframe\n" + DOCUMENTED);
    assertTrue(
        child.contains("option-1 role=option label=\"id\"") && child.contains("selected"), child);
    assertTrue(child.contains("In table public.orders"), child);
  }

  @Test
  void aColumnOfTwoTablesGoesInBareWhereSqlTakesNoTableBeforeIt() throws Exception {
    var app = console.console(SHOP);
    var using = "SELECT * FROM orders o JOIN customers c USING (";
    var usingTree = console.c.view(app, TREE + type(using + "i") + "type \"d\"\n" + READ);
    assertEquals(List.of("id", "id"), options(usingTree).subList(0, 2));
    console.c.run(app, "key ArrowDown\nframe\nkey Enter\nframe\n");
    assertEquals(using + "id", console.tab(app).text);
    // The target of SET, though its value may name a table.
    var set = "UPDATE orders o SET i FROM customers c";
    console.c.run(
        app,
        "key A control\nkey Delete\n" + type(set) + "key Home\n"
            + "key ArrowRight\n".repeat(set.indexOf(" FROM")) + "type \"d\"\n" + READ
            + "key ArrowDown\nframe\nkey Enter\nframe\n" + "type \" = i\"\ntype \"d\"\n" + READ
            + "key ArrowDown\nframe\nkey Enter\nframe\n");
    assertEquals("UPDATE orders o SET id = c.id FROM customers c", console.tab(app).text);
    // A column of a derived table has no table of the catalog, but its alias to go in after.
    var derived = "SELECT i FROM (SELECT 1 AS id) a, (SELECT 2 AS id) b";
    console.c.run(
        app,
        "key A control\nkey Delete\n" + type(derived) + "key Home\n"
            + "key ArrowRight\n".repeat(8) + "type \"d\"\n" + READ
            + "key ArrowDown\nframe\nkey Enter\nframe\n");
    assertEquals("SELECT b.id FROM (SELECT 1 AS id) a, (SELECT 2 AS id) b", console.tab(app).text);
  }

  /** A name that needs quotes is listed as it is and put in quoted. */
  @Test
  void aNameThatNeedsQuotesIsInsertedQuoted() throws Exception {
    servers.serve(QUOTED, Provider.POSTGRESQL, "16.4", """
        shop
          public
            Order Items
              *id: integer
            user
              name: text
          Sales
            Invoices
              *id: integer
        """);
    var app = console.console(ODD);
    console.c.trees(
        app,
        open("odd") + SETTLE + type("SELECT * FROM O") + "type \"r\"\nframe\n" + SETTLE
            + "type \"d\"\n" + "frame\nadvance 1\nframe\nsnap odd\nkey Enter\nframe\n");
    assertEquals(List.of("Order Items"), options(console.c.tree("odd")));
    assertEquals("SELECT * FROM \"Order Items\"", console.tab(app).text);
    console.c.run(app, "type \" JOIN u\"\ntype \"s\"\nframe\nadvance 1\nframe\nkey Enter\nframe\n");
    assertEquals("SELECT * FROM \"Order Items\" JOIN \"user\"", console.tab(app).text);
    // Off the search path, with its schema.
    console.c.trees(
        app,
        "type \" JOIN I\"\ntype \"n\"\nframe\nadvance 1\nframe\nsnap other\nkey Enter\nframe\n");
    assertEquals(List.of("Sales.Invoices"), options(console.c.tree("other")));
    assertEquals(
        "SELECT * FROM \"Order Items\" JOIN \"user\" JOIN \"Sales\".\"Invoices\"",
        console.tab(app).text);
  }

  @Test
  void closingTheConsoleGivesUpItsRead() throws Exception {
    var app = console.console(SHOP);
    var tables = "all tables " + PG + "/shop";
    var held = servers.hold(tables);
    console.c.run(
        app, open("shop-prod") + SETTLE + type("SELECT * FROM o") + "type \"r\"\n" + "frame\n");
    CatalogRig.eventually(() -> servers.calls.contains(tables));
    console.c.trees(app, "key W control\nframe\n" + SETTLE + "snap closed\n");
    CatalogRig.eventually(() -> servers.interrupted.contains(tables));
    assertFalse(servers.done.contains(tables), servers.done.toString());
    held.countDown();
  }

  @Test
  void aMariadbConsoleOffersMariadbsKeywordsAndNotPostgresqls() throws Exception {
    var app = console.console(INVENTORY);
    console.c.trees(
        app,
        type("SELECT * FROM items ST") + "type \"R\"\nframe\nadvance 1\nframe\nsnap join\n"
            + "key Escape\ntype \";\"\nkey Enter\ntype \"V\"\ntype \"A\"\nframe\nadvance 1\nframe\nsnap va\n");
    // STRAIGHT_JOIN is MariaDB's; VACUUM is PostgreSQL's only, VALUES everyone's.
    assertTrue(options(console.c.tree("join")).contains("STRAIGHT_JOIN"), console.c.tree("join"));
    var va = options(console.c.tree("va"));
    assertTrue(va.contains("VALUES"), va.toString());
    assertFalse(va.contains("VACUUM"), va.toString());
  }

  static final String PATHS = "paths.example.com";
  static final ConnectionProfile AUDITED = ConnectionProfile.of(Provider.POSTGRESQL)
      .withName("audited")
      .withHost(PATHS)
      .withDatabase("shop")
      .withUser("shop_app");

  /** Control+Space, and what that reads let in, until the database and its columns are read. */
  static final String READ = (COMPLETE + SETTLE).repeat(3) + COMPLETE;

  @Test
  void aCommentGetsNoCompletionsAndEnterMakesANewLine() throws Exception {
    var app = console.console(SHOP);
    console.c.trees(
        app,
        TREE + type("SELECT 1 -- se") + "type \"l\"\nframe\nadvance 1\nframe\nsnap comment\n"
            + "key Enter\nframe\n");
    assertEquals(List.of(), options(console.c.tree("comment")));
    assertEquals("SELECT 1 -- sel\n", console.tab(app).text);
    console.c.trees(
        app, "type \"-- se\"\ntype \"l\"\nframe\nadvance 1\nframe\nsnap alone\nkey Enter\nframe\n");
    assertEquals(List.of(), options(console.c.tree("alone")));
    assertEquals("SELECT 1 -- sel\n-- sel\n", console.tab(app).text);
  }

  @Test
  void aNameWithoutSchemaIsWhereTheSearchPathFindsItAndOthersAreInsertedQualified()
      throws Exception {
    servers.serve(PATHS, Provider.POSTGRESQL, "16.4", """
        shop
          audit
            orders
              *id: integer
              changed_by: text
            events
              *id: bigint
          public
            orders
              *id: bigint
              total: numeric(12,2)
        """);
    var app = console.console(AUDITED);
    var columnsTree = console.c.view(
        app,
        open("audited") + SETTLE + type("SELECT  FROM orders o") + "key Home\n"
            + "key ArrowRight\n".repeat(7) + "type \"o.\"\n" + READ);
    assertEquals(List.of("id", "total"), options(columnsTree));
    console.c.trees(app, """
            key Escape
            key A control
            type "SELECT * FROM e"
            type "v"
            frame
            advance 1
            frame
            snap events
            key Enter
            frame
            """);
    assertEquals(List.of("audit.events"), options(console.c.tree("events")));
    assertEquals("SELECT * FROM audit.events", console.tab(app).text);
    // The name of two tables: the one the server finds says its schema.
    var orders = console.c.view(app, """
        key A control
        type "SELECT * FROM o"
        type "r"
        frame
        advance 1
        frame
        """);
    assertEquals(List.of("orders", "audit.orders"), options(orders).subList(0, 2));
    var list = orders.substring(orders.indexOf("#completions"));
    assertTrue(list.contains("text \"public\""), list);
    assertFalse(list.contains("text \"audit\""), "audit.orders says its schema already: " + list);
  }

  @Test
  void aTableThatAnEarlierSchemaOnTheSearchPathShadowsIsInsertedWithItsSchema() throws Exception {
    servers.serve(PATHS, Provider.POSTGRESQL, "16.4", """
        shop
          shop_app
            orders
              *id: integer
          public
            @orders
              total: numeric
        """);
    var app = console.console(AUDITED);
    var shadowed = console.c.view(
        app, open("audited") + SETTLE + type("SELECT * FROM o") + "type \"r\"\n" + READ);
    assertEquals(List.of("orders", "public.orders"), options(shadowed).subList(0, 2));
    // The bare name is the table the server takes for it, which its detail names.
    var list = shadowed.substring(shadowed.indexOf("#completions"));
    assertTrue(list.contains("text \"shop_app\""), list);
    console.c.run(app, "key ArrowDown\nframe\nkey Enter\nframe\n");
    assertEquals("SELECT * FROM public.orders", console.tab(app).text);
  }

  @Test
  void aBareTableNameClaimsNoSchemaWhileAnEarlierOneOnTheSearchPathIsRead() throws Exception {
    servers.serve(PATHS, Provider.POSTGRESQL, "16.4", """
        shop
          shop_app
            orders
              *id: integer
          audit
            orders
              *id: integer
          public
            orders
              *id: bigint
        """);
    var app = console.console(AUDITED);
    // The tree read public and audit, not shop_app, which comes first on the search path.
    console.c.run(
        app,
        open("audited")
            + SETTLE
            + open("shop")
            + SETTLE
            + open("audit")
            + SETTLE
            + open("public")
            + SETTLE);
    var held = servers.hold("all tables " + PATHS + "/shop");
    var unread =
        console.c.view(app, type("SELECT * FROM o") + "type \"r\"\nframe\nadvance 1\nframe\n");
    assertEquals(List.of("orders", "audit.orders"), options(unread).subList(0, 2));
    var list = unread.substring(unread.indexOf("#completions"));
    assertFalse(list.contains("text \"public\""), list);
    held.countDown();
    var read = console.c.view(app, SETTLE + "frame\n");
    assertTrue(read.substring(read.indexOf("#completions")).contains("text \"shop_app\""), read);
  }

  @Test
  void aBareTableNameIsDocumentedOnceAnEarlierSchemaOnTheSearchPathIsReadEmpty() throws Exception {
    servers.serve(PATHS, Provider.POSTGRESQL, "16.4", """
        shop
          shop_app
          public
            orders
              *id: bigint
            zorro
              *id: bigint
        """);
    var app = console.console(AUDITED);
    // The tree read public and orders, whose documentation then changes by its target alone.
    console.c.run(
        app,
        open("audited")
            + SETTLE
            + open("shop")
            + SETTLE
            + open("public")
            + SETTLE
            + open("orders")
            + SETTLE);
    var held = servers.hold("all tables " + PATHS + "/shop");
    console.c.run(
        app,
        type("SELECT * FROM o") + "type \"r\"\nframe\nadvance 1\nframe\n"
            // Back on orders, the list asks for its documentation: none yet.
            + "key ArrowDown\nframe\nkey ArrowUp\nframe\nadvance 1\nframe\n");
    held.countDown();
    // shop_app has no orders: the bare name is public's, documented without reopening the list.
    var read = console.c.view(app, SETTLE + DOCUMENTED);
    assertEquals(List.of("orders", "zorro"), options(read));
    assertTrue(read.contains("Table public.orders"), read);
  }

  @Test
  void theColumnsOfATableAreReadOnceWhileTheTreeReadsThem() throws Exception {
    var app = console.console(SHOP);
    var key = "columns " + PG + "/shop.public.orders";
    console.c.run(
        app, open("shop-prod") + SETTLE + open("shop") + SETTLE + open("public") + SETTLE);
    var held = servers.hold(key);
    // The tree reads the columns of orders, held; the console wants them too meanwhile.
    console.c.run(
        app, open("orders") + type("SELECT * FROM orders o WHERE ") + COMPLETE + "frame\n");
    CatalogRig.eventually(() -> servers.calls.contains(key));
    held.countDown();
    var readTree = console.c.view(app, SETTLE + COMPLETE);
    assertEquals(1, servers.calls.stream().filter(key::equals).count(), servers.calls.toString());
    assertTrue(options(readTree).contains("total"), readTree);
  }

  @Test
  void theTreeReadingColumnsTheConsoleReadsGivesUpTheConsolesRead() throws Exception {
    var app = console.console(SHOP);
    var key = "columns " + PG + "/shop.public.customers";
    console.c.run(
        app, open("shop-prod") + SETTLE + open("shop") + SETTLE + open("public") + SETTLE);
    var held = servers.hold(key);
    console.c.run(app, type("SELECT * FROM customers c WHERE ") + COMPLETE + "frame\n");
    CatalogRig.eventually(() -> servers.calls.contains(key));
    console.c.run(app, "key Escape\n" + open("customers"));
    CatalogRig.eventually(() -> servers.interrupted.contains(key));
    held.countDown();
    var treeTree = console.c.view(app, SETTLE);
    assertTrue(treeTree.contains("role=treeitem label=\"email\""));
    assertFalse(servers.overlapped, "two calls ran at once on one connection");
  }

  @Test
  void theListIsMadeAgainOnlyWhenTheTextOrTheCaretChanged() throws Exception {
    var app = console.console(SHOP);
    console.c.run(app, TREE + type("SELECT * FROM or") + "type \"d\"\nframe\nadvance 1\nframe\n");
    var suggestions = console.tab(app).help.suggestions;
    int made = suggestions.made;
    var movedTree =
        console.c.view(app, "key ArrowDown\nframe\nkey ArrowDown\nframe\nkey ArrowUp\nframe\n");
    assertEquals(made, suggestions.made);
    assertEquals(List.of("order_totals", "orders"), options(movedTree));
    console.c.run(app, "type \"e\"\nframe\n");
    assertEquals(made + 1, suggestions.made);
  }

  @Test
  void aMariadbConsoleCompletesTheTablesOfADatabaseAndTheColumnsOfAnAlias() throws Exception {
    var app = console.console(INVENTORY);
    var tablesTree =
        console.c.view(app, open("inventory") + SETTLE + type("SELECT * FROM inventory.") + READ);
    assertEquals(List.of("items", "low_stock", "stock"), options(tablesTree));
    var columnsTree = console.c.view(
        app,
        "key Escape\nkey A control\ntype \"SELECT i. FROM inventory.items i\"\nkey Home\n"
            + "key ArrowRight\n".repeat(9) + READ);
    assertEquals(List.of("id", "name", "sku"), options(columnsTree));
  }

  @Test
  void aConsoleInASecondWindowCompletesAndMarksItsErrorThere() throws Exception {
    var app = console.console(SHOP);
    console.c.run(app, TREE);
    var s = app.state();
    var tab = console.tab(app);
    var group = s.tabs.groupOf(tab);
    s.tabs.toNewWindow(group, group.tabs().indexOf(tab));
    var text = COUNT + ";\n" + WRONG + ";";
    int at = text.indexOf(WRONG) + WRONG.indexOf("WHERE id");
    console.c.run(
        app,
        "frame\nwindow \"shop-prod: shop\"\nframe\n" + type("SELECT * FROM or")
            + "type \"d\"\nframe\nadvance 1\nframe\nsnap there\nkey Escape\nkey A control\n"
            + type(text).replaceFirst("press #sql\n", "") + RUN_ALL + "snap failed\n");
    assertEquals(List.of("order_totals", "orders"), options(window("there")));
    assertTrue(
        line(window("failed"), "#sql").contains("squiggle " + at + "-" + (at + 5)),
        window("failed"));
    assertEquals(String.valueOf(at), caret(window("failed")), line(window("failed"), "#sql"));
  }

  /**
   * Turning off highlightOccurrences drops the highlight of matching words in open SQL and MongoDB
   * consoles without losing their text or caret, and turning it back on restores it.
   */
  @Test
  void highlightOccurrencesTogglesOnOpenSqlAndMongodbConsolesWithoutLosingTextOrCaret()
      throws Exception {
    var out = dir.resolve("out");

    var sql = console.console(SHOP);
    var query = "SELECT orders.id FROM orders";
    console.c.run(
        sql,
        type(query) + "key Home\n" + "key ArrowRight\n".repeat(9) + "frame\nsnap occurrences-on\n");
    var onTree = console.c.tree("occurrences-on");
    var onPng = Files.readAllBytes(out.resolve("occurrences-on.png"));
    assertEquals("9", caret(onTree), line(onTree, "#sql"));

    sql.state().choose(sql.state().settings.withHighlightOccurrences(false));

    sql.invalidate(); // as the handler of a choice would
    console.c.run(sql, "frame\nsnap occurrences-off\n");
    var offTree = console.c.tree("occurrences-off");
    var offPng = Files.readAllBytes(out.resolve("occurrences-off.png"));
    assertEquals(query, console.tab(sql).text);
    assertEquals(line(onTree, "#sql"), line(offTree, "#sql"));
    assertFalse(Arrays.equals(onPng, offPng), "highlight disappeared when turned off");

    sql.state().choose(sql.state().settings.withHighlightOccurrences(true));

    sql.invalidate(); // as the handler of a choice would
    console.c.run(sql, "frame\nsnap occurrences-back\n");
    var backTree = console.c.tree("occurrences-back");
    var backPng = Files.readAllBytes(out.resolve("occurrences-back.png"));
    assertEquals(query, console.tab(sql).text);
    assertEquals(line(onTree, "#sql"), line(backTree, "#sql"));
    assertArrayEquals(onPng, backPng);

    servers.serve(DocumentConsoleTest.MONGO, Provider.MONGODB, "8.0.4", """
        hoori
          orders
            _id: objectId
        """);
    var mongo = console.console(DocumentConsoleTest.DOCS);
    var shell = "db.orders.find({ orders: 1 })";
    console.c.run(
        mongo,
        type(shell)
            + "key Home\n"
            + "key ArrowRight\n".repeat(5)
            + "frame\nsnap mongo-occurrences-on\n");
    var mongoOnTree = console.c.tree("mongo-occurrences-on");
    var mongoOnPng = Files.readAllBytes(out.resolve("mongo-occurrences-on.png"));
    assertEquals("5", caret(mongoOnTree), line(mongoOnTree, "#sql"));

    mongo.state().choose(mongo.state().settings.withHighlightOccurrences(false));

    mongo.invalidate(); // as the handler of a choice would
    console.c.run(mongo, "frame\nsnap mongo-occurrences-off\n");
    var mongoOffTree = console.c.tree("mongo-occurrences-off");
    var mongoOffPng = Files.readAllBytes(out.resolve("mongo-occurrences-off.png"));
    assertEquals(shell, console.tab(mongo).text);
    assertEquals(line(mongoOnTree, "#sql"), line(mongoOffTree, "#sql"));
    assertFalse(Arrays.equals(mongoOnPng, mongoOffPng), "MongoDB highlight disappeared");

    mongo.state().choose(mongo.state().settings.withHighlightOccurrences(true));

    mongo.invalidate(); // as the handler of a choice would
    console.c.run(mongo, "frame\nsnap mongo-occurrences-back\n");
    assertArrayEquals(mongoOnPng, Files.readAllBytes(out.resolve("mongo-occurrences-back.png")));
  }

  /** SQL keyword completions follow keywordCase: UPPER by default, LOWER when chosen. */
  @Test
  void keywordCaseChangesSqlCompletionsBetweenUpperAndLower() throws Exception {
    var app = console.console(SHOP);
    console.c.trees(
        app, "press #sql\ntype \"sel\"\nframe\nadvance 1\nframe\nsnap upper\nkey Enter\nframe\n");
    var upper = options(console.c.tree("upper"));
    assertEquals("SELECT", upper.getFirst(), upper.toString());
    assertEquals("SELECT", console.tab(app).text);

    app.state().choose(app.state().settings.withKeywordCase(Settings.KeywordCase.LOWER));
    console.c.trees(app, """
        key A control
        key Delete
        type "sel"
        frame
        advance 1
        frame
        snap lower
        key Enter
        frame
        """);
    var lower = options(console.c.tree("lower"));
    assertEquals("select", lower.getFirst(), lower.toString());
    assertFalse(lower.contains("SELECT"), lower.toString());
    assertEquals("select", console.tab(app).text);

    app.state().choose(app.state().settings.withKeywordCase(Settings.KeywordCase.UPPER));
    console.c.run(
        app,
        "key A control\nkey Delete\ntype \"sel\"\nframe\nadvance 1\nframe\nkey Enter\nframe\n");
    assertEquals("SELECT", console.tab(app).text);
  }

  /** Finds an element with {@code key} in the tree, storing its window origin in {@code origin}. */
  static El find(El el, String key, float[] origin) {
    if (el == null) {
      return null;
    }
    float x = origin[0] + el.x();
    float y = origin[1] + el.y();
    if (key.equals(el.key())) {
      origin[0] = x;
      origin[1] = y;
      return el;
    }
    for (var child : el.children()) {
      float[] childOrigin = {x, y};
      var found = find(child, key, childOrigin);
      if (found != null) {
        origin[0] = childOrigin[0];
        origin[1] = childOrigin[1];
        return found;
      }
    }
    return null;
  }

  /** Finds logical window coordinates inside {@code #sql} whose text offset is {@code offset}. */
  static String pointAt(App<State> app, int offset) {
    float[] origin = new float[2];
    var sql = find(app.tree(), "sql", origin);
    for (int y = 4; y < sql.height() - 4; y += 6) {
      for (int x = 4; x < sql.width() - 4; x += 2) {
        if (sql.textPositionAt(x, y) == offset) {
          return Math.round(origin[0] + x) + "," + Math.round(origin[1] + y);
        }
      }
    }
    throw new AssertionError("No point for offset " + offset + " in " + sql);
  }

  /** The portion of the tree dump for the gutter line {@code #line-<index>}. */
  static String gutterLine(String tree, int index) {
    var lines = tree.lines().toList();
    String key = "#line-" + index + " ";
    for (int i = 0; i < lines.size(); i++) {
      if (lines.get(i).contains(key)) {
        int end = i + 1;
        while (end < lines.size()) {
          String next = lines.get(end);
          int nextIndent = next.length() - next.stripLeading().length();
          if (nextIndent <= lines.get(i).length() - lines.get(i).stripLeading().length()) {
            break;
          }
          end++;
        }
        return String.join("\n", lines.subList(i, end));
      }
    }
    throw new AssertionError("No #line-" + index + " in\n" + tree);
  }

  @Test
  void quickDocumentationShowsTableAndColumnInfoAndReadsWhatIsMissing() throws Exception {
    var app = console.console(SHOP);
    var sql = "SELECT o.total, customer_id FROM orders o";
    console.c.run(app, TREE + type(sql) + "frame\n");

    // Hover over table name `orders`: shows kind, schema and columns with types.
    String ordersPt = pointAt(app, sql.indexOf("orders") + 2);
    String tableDoc = console.c.view(
        app, "move " + ordersPt + "\nframe\nadvance 1\nframe\nawait\nframe\nadvance 1\nframe\n");
    assertTrue(tableDoc.contains("#documentation"), tableDoc);
    assertTrue(tableDoc.contains("Table public.orders"), tableDoc);
    assertTrue(tableDoc.contains("id bigint"), tableDoc);
    assertTrue(tableDoc.contains("total numeric(12,2)"), tableDoc);

    // Move away and hover over qualified column `o.total`: shows type and table.
    String totalPt = pointAt(app, sql.indexOf("total") + 2);
    String colDoc = console.c.view(
        app,
        "leave\nframe\nadvance 1\nframe\nframe\nadvance 1\nframe\nmove " + totalPt
            + "\nframe\nadvance 1\nframe\nawait\nframe\nadvance 1\nframe\n");
    assertTrue(colDoc.contains("#documentation"), colDoc);
    assertTrue(colDoc.contains("Column total numeric(12,2)"), colDoc);
    assertTrue(colDoc.contains("In table public.orders"), colDoc);

    // Ctrl+Q on unqualified column `customer_id` shows its documentation too.
    console.tab(app).editor.select(sql.indexOf("customer_id") + 2, sql.indexOf("customer_id") + 2);
    app.invalidate();
    String keyDoc =
        console.c.view(app, "frame\nkey Q control\nframe\nawait\nframe\nadvance 1\nframe\n");
    assertTrue(keyDoc.contains("#documentation"), keyDoc);
    assertTrue(keyDoc.contains("Column customer_id integer"), keyDoc);
    assertTrue(keyDoc.contains("In table public.orders"), keyDoc);

    // Unread table (`customers` has no columns read yet): the first hover waits for its columns,
    // read on the tree's connection, which the tree keeps.
    var customersSql = "SELECT * FROM customers";
    console.c.run(app, "key Escape\nkey A control\nkey Delete\n" + type(customersSql) + "frame\n");
    String custPt = pointAt(app, customersSql.indexOf("customers") + 2);
    String custFirst = console.c.view(
        app, "move " + custPt + "\nframe\nadvance 1\nframe\nawait\nframe\nadvance 1\nframe\n");
    assertTrue(custFirst.contains("Table public.customers"), custFirst);
    assertTrue(custFirst.contains("email character varying(255)"), custFirst);
    assertTrue(
        servers.calls.contains("columns " + PG + "/shop.public.customers"),
        servers.calls.toString());
    var customers = new Table(
        new Schema(new Database("shop", false), "public", false), "customers", Table.Kind.TABLE);
    assertNotNull(app.state().catalog.columns(SHOP.id(), customers));
  }

  @Test
  void quickDocumentationOfAQualifiedTableReadsTheSchemasFirst() throws Exception {
    var app = console.console(SHOP);
    var sql = "SELECT * FROM public.orders";
    // The connection's databases are read, but not the schemas of shop.
    console.c.run(app, open("shop-prod") + SETTLE + type(sql) + "frame\n");
    String at = pointAt(app, sql.indexOf("orders") + 2);
    String hover = "move " + at + "\nframe\nadvance 1\nframe\nadvance 1\nframe\n";
    String first = console.c.view(app, hover + "await\nframe\nadvance 1\nframe\n");
    assertTrue(first.contains("Table public.orders"), first);
    assertTrue(first.contains("id bigint"), first);
  }

  @Test
  void aLookupReadsTheOtherTablesWhereOneFails() throws Exception {
    var app = console.console(SHOP);
    var sql = "SELECT email FROM order_totals CROSS JOIN customers";
    console.c.run(app, TREE + type(sql) + "frame\n");
    servers.fail(
        "columns " + PG + "/shop.public.order_totals",
        FakeServers.notRead(CatalogException.Failure.ACCESS_DENIED));
    console.tab(app).editor.select(sql.indexOf("email") + 2, sql.indexOf("email") + 2);
    app.invalidate();
    var doc = console.c.view(app, "frame\nkey Q control\nframe\nawait\nframe\nadvance 1\nframe\n");
    assertTrue(doc.contains("Column email character varying(255)"), doc);
    assertTrue(doc.contains("In table public.customers"), doc);
  }

  /**
   * A derived source is not the catalog's table of its name: a column alias list renames the
   * table's columns, a derived table's alias or a CTE names no table, and a set operation's other
   * arm may name the catalog's table the same, so neither is described as one.
   */
  @Test
  void quickDocumentationTakesNoDerivedSourceForTheTableOfItsName() throws Exception {
    var app = console.console(SHOP);
    console.c.run(app, TREE);
    var union = "SELECT orders.%s FROM (SELECT 1 AS id) orders"
        + " UNION ALL SELECT orders.%s FROM public.orders";
    for (var marked : List.of(
        "SELECT o.customer_|id FROM orders AS o(customer_id, buyer_id)",
        "SELECT orders.i|d FROM (SELECT 1 AS id) orders",
        "SELECT orders.i|d FROM (VALUES (1)) AS orders(id)",
        "SELECT order|s.id FROM (SELECT 1 AS id) orders",
        "SELECT ord|ers FROM (SELECT 1 AS orders) d",
        "WITH orders AS (SELECT 1 AS id) SELECT |o.id FROM orders AS o(id)",
        union.formatted("i|d", "id"),
        "SELECT 1 FROM public.orders AS x WHERE EXISTS"
            + " (SELECT 1 FROM (SELECT 1 AS id) AS x WHERE EXISTS (SELECT x.i|d))")) {
      String doc = quickDocOf(app, marked);
      assertFalse(doc.contains("#documentation"), marked + "\n" + doc);
    }
    String column = quickDocOf(app, union.formatted("id", "i|d"));
    assertTrue(column.contains("Column id bigint"), column);
    // A parenthesized join hides the aliases within it.
    String hidden = quickDocOf(
        app,
        "SELECT orders.i|d FROM (customers c CROSS JOIN LATERAL (SELECT c.id AS n) orders) j"
            + " CROSS JOIN public.orders");
    assertTrue(hidden.contains("Column id bigint"), hidden);
    String table = quickDocOf(app, "SELECT o.customer_id FROM ord|ers AS o(customer_id, buyer_id)");
    assertTrue(table.contains("Table public.orders"), table);
  }

  // The documentation of the name at the mark | in the statement, which replaces the console's
  // text.
  private String quickDocOf(App<State> app, String marked) throws IOException {
    int at = marked.indexOf('|');
    console.c.run(
        app,
        "key Escape\npress #sql\nkey A control\nkey Delete\n" + type(marked.replace("|", ""))
            + "frame\n");
    console.tab(app).editor.select(at, at);
    app.invalidate();
    return console.c.view(app, "frame\nkey Q control\nframe\nawait\nframe\nadvance 1\nframe\n");
  }

  @Test
  void whatALookupReadOfATableRefreshedMeanwhileStaysOutOfTheTree() throws Exception {
    var app = console.console(SHOP);
    var sql = "SELECT * FROM customers";
    console.c.run(app, TREE + type(sql) + "frame\n");
    var key = "columns " + PG + "/shop.public.customers";
    var gate = servers.hold(key);
    console.tab(app).editor.select(sql.indexOf("customers") + 2, sql.indexOf("customers") + 2);
    app.invalidate();
    console.c.run(app, "frame\nkey Q control\nframe\n");
    CatalogRig.eventually(() -> servers.calls.contains(key));
    var shop = new Database("shop", false);
    var s = app.state();
    s.catalog.refresh(s, new Node.OfSchema(SHOP.id(), new Schema(shop, "public", false)));
    gate.countDown();
    console.c.run(app, SETTLE);
    var customers = new Table(new Schema(shop, "public", false), "customers", Table.Kind.TABLE);
    assertNull(app.state().catalog.columns(SHOP.id(), customers));
  }

  static final String ANALYTICS = """
      press #database
      frame
      advance 1
      frame
      press role=menuitem label="analytics"
      frame
      advance 1
      frame
      """;

  @Test
  void theFirstLookupOnASecondDatabaseReadsThereOnTheConnectionOpenedAhead() throws Exception {
    var app = console.console(SHOP);
    console.c.run(app, open("shop-prod") + SETTLE + ANALYTICS);
    CatalogRig.eventually(() -> servers.calls.contains("open " + PG + "/analytics"));
    var sql = "SELECT * FROM tracking.events";
    console.c.run(app, type(sql) + "frame\n");
    String at = pointAt(app, sql.indexOf("events") + 2);
    String doc = console.c.view(
        app, "move " + at + "\nframe\nadvance 1\nframe\nawait\nframe\nadvance 1\nframe\n");
    assertTrue(doc.contains("Table tracking.events"), doc);
    assertTrue(doc.contains("kind text"), doc);
  }

  @Test
  void aCatalogConnectionThatFailedToOpenAheadIsNotOpenedOnEachBuild() throws Exception {
    var app = console.console(SHOP);
    var key = "open " + PG + "/analytics";
    servers.fail(key, FakeServers.notConnected(ConnectionException.Failure.NO_SUCH_DATABASE));
    console.c.run(app, open("shop-prod") + SETTLE + ANALYTICS);
    CatalogRig.eventually(() -> servers.failed.contains(key));
    for (int i = 0; i < 3; i++) {
      app.invalidate();
      console.c.run(app, "frame\n");
    }
    assertEquals(1, servers.calls.stream().filter(key::equals).count(), servers.calls.toString());
    // Once it can be opened, a lookup has the tree open it anew, for the next lookup.
    servers.heal(key);
    var sql = "SELECT * FROM tracking.events";
    console.c.run(app, type(sql) + "frame\n");
    String at = pointAt(app, sql.indexOf("events") + 2);
    String hover = "move " + at + "\nframe\nadvance 1\nframe\nawait\nframe\nadvance 1\nframe\n";
    String away = "leave\nframe\nadvance 1\nframe\nframe\nadvance 1\nframe\n";
    var docTree = console.c.view(app, hover + SETTLE + away + hover);
    assertEquals(2, servers.calls.stream().filter(key::equals).count(), servers.calls.toString());
    String doc = docTree;
    assertTrue(doc.contains("kind text"), doc);
  }

  @Test
  void closingTheConsoleGivesUpItsLookupsRead() throws Exception {
    var app = console.console(SHOP);
    var sql = "SELECT * FROM customers";
    console.c.run(app, TREE + type(sql) + "frame\n");
    var key = "columns " + PG + "/shop.public.customers";
    var gate = servers.hold(key);
    console.tab(app).editor.select(sql.indexOf("customers") + 2, sql.indexOf("customers") + 2);
    app.invalidate();
    console.c.run(app, "frame\nkey Q control\nframe\n");
    CatalogRig.eventually(() -> servers.calls.contains(key));
    console.c.run(app, "key W control\nframe\n");
    CatalogRig.eventually(() -> servers.interrupted.contains(key));
    gate.countDown();
  }

  @Test
  void aLookupInFlightAsTheDatabaseSwitchesShowsNoPopover() throws Exception {
    var app = whileLookingUp("SELECT * FROM customers", "customers", "Q");
    String switched = console.c.view(app, "await\nframe\nadvance 1\nframe\n");
    assertFalse(switched.contains("#documentation"), switched);
  }

  @Test
  void aLookupInFlightAsTheDatabaseSwitchesOpensNoTab() throws Exception {
    var app = whileLookingUp("SELECT email FROM customers", "email", "B");
    String switched = console.c.view(app, "await\nframe\n" + SETTLE);
    assertFalse(switched.contains("role=tab label=\"customers\""), switched);
  }

  /**
   * A console on shop whose lookup at the word, by Control and the key, waits for the columns of
   * customers, while the console switches to analytics; the read is let go after.
   */
  private App<State> whileLookingUp(String sql, String word, String key) throws Exception {
    var app = console.console(SHOP);
    console.c.run(app, TREE + type(sql) + "frame\n");
    var read = "columns " + PG + "/shop.public.customers";
    var gate = servers.hold(read);
    console.tab(app).editor.select(sql.indexOf(word) + 2, sql.indexOf(word) + 2);
    app.invalidate();
    console.c.run(app, "frame\nkey " + key + " control\nframe\n");
    CatalogRig.eventually(() -> servers.calls.contains(read));
    console.tab(app).use(app.state(), "analytics");
    app.invalidate();
    console.c.run(app, "frame\n");
    gate.countDown();
    return app;
  }

  @Test
  void goToTableOpensTheTableOnControlBAndControlClick() throws Exception {
    var app = console.console(SHOP);
    var sql = "SELECT o.total, c.email FROM orders o JOIN customers c ON c.id = o.customer_id";
    console.c.run(app, TREE + type(sql) + "frame\n");

    // Ctrl+B on table name `orders` opens its table tab.
    int ordersAt = sql.indexOf("orders") + 2;
    console.tab(app).editor.select(ordersAt, ordersAt);
    app.invalidate();
    String ordersTab = console.c.view(app, "frame\nkey B control\nframe\n" + SETTLE);
    assertTrue(line(ordersTab, "role=tab label=\"orders\"").contains("selected"), ordersTab);

    // Switch back to the console; Ctrl+B on column `o.total` opens its table (`orders`).
    console.c.run(
        app,
        "press role=tab label=\"shop-prod: shop\"\nframe\nadvance 1\nframe\npress #sql\nframe\n");
    int totalAt = sql.indexOf("total") + 2;
    console.tab(app).editor.select(totalAt, totalAt);
    app.invalidate();
    var colTab = console.c.view(app, "frame\nkey B control\nframe\n" + SETTLE);
    assertTrue(line(colTab, "role=tab label=\"orders\"").contains("selected"), colTab);

    // Switch back to the console; Ctrl+hover marks `customers` navigable, Ctrl+click opens it.
    console.c.run(app, "press role=tab label=\"shop-prod: shop\"\nframe\nadvance 1\nframe\n");
    String customersPt = pointAt(app, sql.indexOf("customers") + 2);
    console.c.run(app, "move " + customersPt + " control\nframe\nadvance 1\nframe\nawait\nframe\n");
    assertEquals(Cursor.POINTER, app.cursor());
    String clickTab = console.c.view(app, "press " + customersPt + " control\nframe\n" + SETTLE);
    assertTrue(line(clickTab, "role=tab label=\"customers\"").contains("selected"), clickTab);
  }

  @Test
  void aCallsSourceOpensNoTableOfTheCallsName() throws Exception {
    var app = console.console(SHOP);
    // The call orders() is no table orders: Control+B on a column of its alias opens nothing.
    var sql = "SELECT g.total FROM orders(1) AS g(total)";
    console.c.run(app, TREE + type(sql) + "frame\n");
    int at = sql.indexOf("total") + 2;
    console.tab(app).editor.select(at, at);
    app.invalidate();
    var tree = console.c.view(app, "frame\nkey B control\nframe\n" + SETTLE);
    assertFalse(tree.contains("role=tab label=\"orders\""), tree);
    // An inner table behind an outer derived table's alias still opens.
    var inner = "SELECT * FROM (SELECT 1 AS id) o WHERE EXISTS (SELECT o.total FROM orders o)";
    console.c.run(app, "key Escape\nkey A control\nkey Delete\n" + type(inner) + "frame\n");
    int total = inner.indexOf("total") + 2;
    console.tab(app).editor.select(total, total);
    app.invalidate();
    var opened = console.c.view(app, "frame\nkey B control\nframe\n" + SETTLE);
    assertTrue(line(opened, "role=tab label=\"orders\"").contains("selected"), opened);
  }

  @Test
  void controlBOnColumnFollowsSingleOutgoingForeignKeyAndFallsBackForNoneOrSeveral()
      throws Exception {
    servers.serve(PG, Provider.POSTGRESQL, "16.4", """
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
              customer_id: integer > customers.id on delete cascade
              dual_id: integer > fk_cust: customers.id > fk_part: partners.id
              region_a: integer > region_fk: billing.regions.a
              region_b: integer > region_fk: billing.regions.b
              total: numeric(12,2)
            order_items
              *order_id: bigint > orders.id
              *line: integer
          billing
            regions
              *a: integer
              *b: integer
        """);
    var app = console.console(SHOP);
    var sql = "SELECT o.id, o.customer_id, o.region_a, o.dual_id, o.total FROM orders o";
    console.c.run(app, TREE + type(sql) + "frame\n");

    // Single outgoing FK (`o.customer_id` -> `customers`): Ctrl+B opens `customers`.
    int custAt = sql.indexOf("customer_id") + 2;
    console.tab(app).editor.select(custAt, custAt);
    app.invalidate();
    var fkOne = console.c.view(app, "frame\nkey B control\nframe\n" + SETTLE);
    assertTrue(line(fkOne, "role=tab label=\"customers\"").contains("selected"), fkOne);

    // Column in a single composite cross-schema FK (`o.region_a` -> `billing.regions`): Ctrl+click
    // opens `regions`.
    console.c.run(app, "press role=tab label=\"shop-prod: shop\"\nframe\nadvance 1\nframe\n");
    String regionPt = pointAt(app, sql.indexOf("region_a") + 2);
    var fkComposite = console.c.view(app, "press " + regionPt + " control\nframe\n" + SETTLE);
    assertTrue(line(fkComposite, "role=tab label=\"regions\"").contains("selected"), fkComposite);

    // Column in TWO outgoing FKs (`o.dual_id`): Ctrl+B opens its own table (`orders`).
    console.c.run(
        app,
        "press role=tab label=\"shop-prod: shop\"\nframe\nadvance 1\nframe\npress #sql\nframe\n");
    int dualAt = sql.indexOf("dual_id") + 2;
    console.tab(app).editor.select(dualAt, dualAt);
    app.invalidate();
    var fkMulti = console.c.view(app, "frame\nkey B control\nframe\n" + SETTLE);
    assertTrue(line(fkMulti, "role=tab label=\"orders\"").contains("selected"), fkMulti);

    // Column with NO outgoing FK (only incoming: `o.id`, and plain: `o.total`): opens `orders`.
    console.c.run(
        app,
        "press role=tab label=\"shop-prod: shop\"\nframe\nadvance 1\nframe\npress #sql\nframe\n");
    int idAt = sql.indexOf("o.id") + 3;
    console.tab(app).editor.select(idAt, idAt);
    app.invalidate();
    var fkIncomingOnly = console.c.view(app, "frame\nkey B control\nframe\n" + SETTLE);
    assertTrue(
        line(fkIncomingOnly, "role=tab label=\"orders\"").contains("selected"), fkIncomingOnly);
  }

  @Test
  void gutterMarkersRunEachStatementShowLastOutcomeAndMoveWithEdits() throws Exception {
    servers.statement(ConsoleRig.PAY, List.of(new Result.Count(3)));
    var app = console.console(SHOP);
    var text = COUNT + ";\n" + WRONG + ";\n" + ConsoleRig.PAY + ";";
    String before = console.c.view(app, type(text) + "frame\n");
    assertTrue(gutterLine(before, 0).contains("role=button label=\"Run statement\""), before);
    assertTrue(gutterLine(before, 1).contains("role=button label=\"Run statement\""), before);
    assertTrue(gutterLine(before, 4).contains("role=button label=\"Run statement\""), before);

    // Markers are not rebuilt on frames when text, provider and outcomes are unchanged.
    int builtBefore = console.tab(app).help.markersBuilt;
    console.c.run(app, "key ArrowLeft\nframe\nkey ArrowRight\nframe\n");
    assertEquals(builtBefore, console.tab(app).help.markersBuilt);

    // Run statement 1 and statement 2 with Run all: line 0 succeeds, line 1 fails, line 4 unrun.
    String ran = console.c.view(app, RUN_ALL);
    assertTrue(
        gutterLine(ran, 0).contains("role=button label=\"Ran in 4.0 ms · 1 row\""),
        gutterLine(ran, 0));
    assertTrue(
        gutterLine(ran, 1).contains("role=button label=\"Failed after 4.0 ms\""),
        gutterLine(ran, 1));
    assertTrue(
        gutterLine(ran, 4).contains("role=button label=\"Run statement\""), gutterLine(ran, 4));

    // Pressing line 4's unique "Run statement" marker runs the UPDATE statement alone.
    String pay = console.c.view(app, "press role=button label=\"Run statement\"\nframe\n" + SETTLE);
    assertTrue(
        gutterLine(pay, 4).contains("role=button label=\"Ran in 4.0 ms · 3 rows changed\""),
        gutterLine(pay, 4));

    // Inserting a line at the top moves every marker down by one line.
    String moved = console.c.view(app, "press #sql\nkey Home control\nkey Enter\nframe\n");
    assertTrue(
        gutterLine(moved, 1).contains("role=button label=\"Ran in 4.0 ms · 1 row\""),
        gutterLine(moved, 1));
    assertTrue(
        gutterLine(moved, 2).contains("role=button label=\"Failed after 4.0 ms\""),
        gutterLine(moved, 2));
    assertTrue(
        gutterLine(moved, 5).contains("role=button label=\"Ran in 4.0 ms · 3 rows changed\""),
        gutterLine(moved, 5));

    // Clicking the moved succeeded marker runs statement 1 again at its current offsets.
    long runsBefore =
        servers.calls.stream().filter(("run " + PG + " " + COUNT)::equals).count();
    console.c.run(app, "press role=button label=\"Ran in 4.0 ms · 1 row\"\nframe\n" + SETTLE);
    long runsAfter =
        servers.calls.stream().filter(("run " + PG + " " + COUNT)::equals).count();
    assertEquals(runsBefore + 1, runsAfter, servers.calls.toString());

    // Editing inside statement 1 changes its text and resets its gutter marker to Run statement.
    int countEnd = console.tab(app).text.indexOf(COUNT) + COUNT.length();
    console.tab(app).editor.select(countEnd, countEnd);
    app.invalidate();
    String editedStmt = console.c.view(app, "frame\ntype \" o\"\nframe\n");
    assertTrue(
        gutterLine(editedStmt, 1).contains("role=button label=\"Run statement\""),
        gutterLine(editedStmt, 1));
    assertTrue(
        gutterLine(editedStmt, 2).contains("role=button label=\"Failed after 4.0 ms\""),
        gutterLine(editedStmt, 2));
  }

  @Test
  void quickDocumentationShowsForeignKeysForTableAndColumnInBothDirections() throws Exception {
    servers.serve(PG, Provider.POSTGRESQL, "16.4", CatalogRig.FK_OUTLINE);
    var app = console.console(SHOP);
    var sql = "SELECT o.id, o.customer_id FROM orders o JOIN order_items oi ON oi.order_id = o.id";
    console.c.run(app, TREE + type(sql) + "frame\n");

    // Hover over table `orders`: lists References (with rules + composite cross-schema) and
    // Referenced by.
    String ordersPt = pointAt(app, sql.indexOf("orders") + 2);
    String tableDoc = console.c.view(
        app, "move " + ordersPt + "\nframe\nadvance 1\nframe\nawait\nframe\nadvance 1\nframe\n");
    assertTrue(tableDoc.contains("#documentation"), tableDoc);
    assertTrue(tableDoc.contains("Table public.orders"), tableDoc);
    assertTrue(tableDoc.contains("References"), tableDoc);
    assertTrue(tableDoc.contains("orders_customer_id_fkey"), tableDoc);
    assertTrue(tableDoc.contains("(customer_id) → customers(id) · ON DELETE CASCADE"), tableDoc);
    assertTrue(tableDoc.contains("region_fk"), tableDoc);
    assertTrue(
        tableDoc.contains("(region_a, region_b) → billing.regions(a, b) · ON DELETE RESTRICT"),
        tableDoc);
    assertTrue(tableDoc.contains("Referenced by"), tableDoc);
    assertTrue(tableDoc.contains("order_items_order_id_fkey"), tableDoc);
    assertTrue(tableDoc.contains("order_items(order_id) → (id) · ON DELETE CASCADE"), tableDoc);

    // Ctrl+Q on outgoing key column `o.customer_id`: lists its target and non-default rule.
    console.tab(app).editor.select(sql.indexOf("customer_id") + 2, sql.indexOf("customer_id") + 2);
    app.invalidate();
    String outColDoc =
        console.c.view(app, "frame\nkey Q control\nframe\nawait\nframe\nadvance 1\nframe\n");
    assertTrue(outColDoc.contains("Column customer_id integer"), outColDoc);
    assertTrue(outColDoc.contains("References"), outColDoc);
    assertTrue(outColDoc.contains("→ customers.id · ON DELETE CASCADE"), outColDoc);

    // Ctrl+Q on referenced key column `o.id`: lists incoming keys that reference it.
    console.tab(app).editor.select(sql.indexOf("o.id") + 3, sql.indexOf("o.id") + 3);
    app.invalidate();
    String inColDoc =
        console.c.view(app, "frame\nkey Q control\nframe\nawait\nframe\nadvance 1\nframe\n");
    assertTrue(inColDoc.contains("Column id bigint"), inColDoc);
    assertTrue(inColDoc.contains("Referenced by"), inColDoc);
    assertTrue(inColDoc.contains("order_items_order_id_fkey"), inColDoc);
    assertTrue(inColDoc.contains("order_items(order_id) → (id) · ON DELETE CASCADE"), inColDoc);
    assertTrue(inColDoc.contains("orders_parent_id_fkey"), inColDoc);

    // Unread table (`customers`): the first hover waits for its columns and foreign keys.
    var custSql = "SELECT c.id FROM customers c";
    console.c.run(app, "key Escape\nkey A control\nkey Delete\n" + type(custSql) + "frame\n");
    String custPt = pointAt(app, custSql.indexOf("customers") + 2);
    String cust = console.c.view(
        app, "move " + custPt + "\nframe\nadvance 1\nframe\nawait\nframe\nadvance 1\nframe\n");
    assertTrue(cust.contains("Referenced by"), cust);
    assertTrue(cust.contains("orders_customer_id_fkey"), cust);
    assertTrue(cust.contains("orders(customer_id) → (id) · ON DELETE CASCADE"), cust);
  }

  @Test
  void
      quickDocumentationReadsKeysWhenColumnsWereAlreadyReadWithoutThemAndShowsBothDirectionsOnColumn()
          throws Exception {
    servers.serve(PG, Provider.POSTGRESQL, "16.4", """
        shop
          public
            customers
              *id: integer
            orders
              *id: integer > customers.id on delete cascade
            payments
              *id: integer
              order_id: integer > orders.id on delete restrict
        """);
    var keysCall = "foreign keys " + PG + "/shop.public.orders";
    servers.fail(
        keysCall,
        FakeServers.notRead(dev.hoori.db.core.catalog.CatalogException.Failure.ACCESS_DENIED));
    var app = console.console(SHOP);
    var sql = "SELECT o.id FROM orders o";
    // Opening orders in the tree reads its columns while its foreign key read fails alone.
    console.c.run(app, TREE + type(sql) + "frame\n");
    servers.heal(keysCall);

    // Ctrl+Q on `o.id` sees its columns read, waits for the keys they lack, and shows both
    // outgoing and incoming keys for the column.
    console.tab(app).editor.select(sql.indexOf("o.id") + 3, sql.indexOf("o.id") + 3);
    app.invalidate();
    var bothCol =
        console.c.view(app, "frame\nkey Q control\nframe\nawait\nframe\nadvance 1\nframe\n");
    assertEquals(
        2, servers.calls.stream().filter(keysCall::equals).count(), servers.calls.toString());
    String both = bothCol;
    assertTrue(both.contains("Column id integer"), both);
    assertTrue(both.contains("References"), both);
    assertTrue(both.contains("→ customers.id · ON DELETE CASCADE"), both);
    assertTrue(both.contains("Referenced by"), both);
    assertTrue(both.contains("payments_order_id_fkey"), both);
    assertTrue(both.contains("payments(order_id) → (id) · ON DELETE RESTRICT"), both);
  }

  @Test
  void quickDocumentationShowsIndexesForTableAndReadsWhenMissing() throws Exception {
    servers.serve(PG, Provider.POSTGRESQL, "16.4", CatalogRig.INDEX_OUTLINE);
    var app = console.console(SHOP);
    var sql = "SELECT o.id FROM orders o";
    console.c.run(app, TREE + type(sql) + "frame\n");

    // Hover over already-read table `orders`: lists Indexes with columns and unique / primary key.
    String ordersPt = pointAt(app, sql.indexOf("orders") + 2);
    String ordersTree = console.c.view(
        app, "move " + ordersPt + "\nframe\nadvance 1\nframe\nawait\nframe\nadvance 1\nframe\n");
    assertTrue(ordersTree.contains("#documentation"), ordersTree);
    String ordersDoc = ordersTree.substring(ordersTree.indexOf("#documentation"));
    assertTrue(ordersDoc.contains("References"), ordersDoc);
    assertTrue(ordersDoc.contains("Indexes"), ordersDoc);
    assertTrue(ordersDoc.indexOf("References") < ordersDoc.indexOf("Indexes"), ordersDoc);
    assertTrue(ordersDoc.contains("orders_pkey (id) · primary key"), ordersDoc);
    assertTrue(ordersDoc.contains("orders_code_expr_idx (lower(code)) · unique"), ordersDoc);
    assertTrue(
        ordersDoc.contains("orders_customer_placed_idx (customer_id, placed_at)"), ordersDoc);

    // Unread table (`customers`): the first hover waits for its columns, keys and indexes.
    var custSql = "SELECT c.id FROM customers c";
    console.c.run(app, "key Escape\nkey A control\nkey Delete\n" + type(custSql) + "frame\n");
    String custPt = pointAt(app, custSql.indexOf("customers") + 2);
    String custTree = console.c.view(
        app, "move " + custPt + "\nframe\nadvance 1\nframe\nawait\nframe\nadvance 1\nframe\n");
    String cust = custTree.substring(custTree.indexOf("#documentation"));
    assertTrue(cust.contains("Indexes"), cust);
    assertTrue(cust.contains("customers_pkey (id) · primary key"), cust);
    assertTrue(cust.contains("customers_email_uidx (email) · unique"), cust);
  }

  @Test
  void quickDocumentationReadsIndexesWhenColumnsWereAlreadyReadWithoutThem() throws Exception {
    servers.serve(PG, Provider.POSTGRESQL, "16.4", CatalogRig.INDEX_OUTLINE);
    var idxCall = "indexes " + PG + "/shop.public.orders";
    servers.fail(
        idxCall,
        FakeServers.notRead(dev.hoori.db.core.catalog.CatalogException.Failure.ACCESS_DENIED));
    var app = console.console(SHOP);
    var sql = "SELECT o.id FROM orders o";
    // Opening orders in the tree reads columns and foreign keys while indexes fails alone.
    console.c.run(app, TREE + type(sql) + "frame\n");
    servers.heal(idxCall);

    // Ctrl+Q on `orders` waits for the indexes its columns lack and shows them.
    console.tab(app).editor.select(sql.indexOf("orders") + 2, sql.indexOf("orders") + 2);
    app.invalidate();
    var idxLoaded =
        console.c.view(app, "frame\nkey Q control\nframe\nawait\nframe\nadvance 1\nframe\n");
    assertEquals(
        2, servers.calls.stream().filter(idxCall::equals).count(), servers.calls.toString());
    String loadedTree = idxLoaded;
    String loaded = loadedTree.substring(loadedTree.indexOf("#documentation"));
    assertTrue(loaded.contains("Indexes"), loaded);
    assertTrue(loaded.contains("orders_pkey (id) · primary key"), loaded);
  }

  @Test
  void quickDocumentationShowsIndexDetailAfterUniqueOrAlone() throws Exception {
    servers.serve(PG, Provider.POSTGRESQL, "16.4", """
        shop
          public
            orders
              *id: bigint
              email: text
              expires_at: timestamp
              #orders_pkey (id) primary
              #orders_email_uidx (email) unique | sparse
              #orders_ttl_idx (expires_at) | TTL 3600 s · partial
        """);
    var app = console.console(SHOP);
    var sql = "SELECT id FROM orders";
    console.c.run(app, TREE + type(sql) + "frame\n");
    console.tab(app).editor.select(sql.indexOf("orders") + 2, sql.indexOf("orders") + 2);
    app.invalidate();
    String docTree =
        console.c.view(app, "frame\nkey Q control\nframe\nawait\nframe\nadvance 1\nframe\n");
    String doc = docTree.substring(docTree.indexOf("#documentation"));
    assertTrue(doc.contains("orders_pkey (id) · primary key"), doc);
    assertTrue(doc.contains("orders_email_uidx (email) · unique · sparse"), doc);
    assertTrue(doc.contains("orders_ttl_idx (expires_at) · TTL 3600 s · partial"), doc);
  }

  /** The tree of the snap of the window other than the main one. */
  String window(String snap) throws IOException {
    try (var files = Files.list(dir.resolve("out"))) {
      var file = files
          .filter(f -> f.getFileName().toString().endsWith("-" + snap + ".tree.txt"))
          .findFirst()
          .orElseThrow();
      return Files.readString(file);
    }
  }

  @Test
  void cteDerivedTableInsertColumnsWildcardExpansionAndFunctionsComplete() throws Exception {
    var app = console.console(SHOP);
    // CTE columns and CTE shadowing of a real table.
    var cteTree = console.c.view(
        app,
        TREE
            + type("WITH orders AS (SELECT 1 AS cte_only) SELECT o. FROM orders o")
            + "key Home\n"
            + "key ArrowRight\n".repeat(47)
            + COMPLETE);
    assertEquals(List.of("cte_only"), options(cteTree));

    // INSERT INTO orders (|) lists only unused columns of orders.
    var insertTree = console.c.view(
        app,
        "key A control\nkey Backspace\n"
            + type("INSERT INTO orders (id, ) VALUES (1, 2)")
            + "key Home\n"
            + "key ArrowRight\n".repeat(24)
            + COMPLETE);
    assertEquals(List.of("customer_id", "placed_at", "total"), options(insertTree));

    // SELECT *| expands all columns of the referenced table.
    console.c.trees(
        app,
        "key A control\nkey Backspace\n"
            + type("SELECT * FROM orders")
            + "key Home\n"
            + "key ArrowRight\n".repeat(8)
            + COMPLETE
            + "snap expand\nkey Enter\nframe\n");
    assertTrue(options(console.c.tree("expand")).getFirst().contains("expand columns"));
    assertEquals("SELECT id, customer_id, placed_at, total FROM orders", console.tab(app).text);

    // SQL dialect functions appear with signature and documentation.
    console.c.trees(
        app,
        "key A control\nkey Backspace\n"
            + type("SELECT date_tr")
            + COMPLETE
            + DOCUMENTED
            + "snap fn\nkey Enter\nframe\n");
    assertTrue(options(console.c.tree("fn")).contains("date_trunc"), console.c.tree("fn"));
    assertTrue(
        console.c.tree("fn").contains("Truncates a timestamp to precision."), console.c.tree("fn"));
    assertEquals("SELECT date_trunc()", console.tab(app).text);
  }

  @Test
  void starsExpandWhereAListOfColumnsFitsOverTheSourcesTheyMean() throws Exception {
    var app = console.console(SHOP);
    console.c.run(app, TREE);
    // A star among a call's arguments is one value: no expansion.
    assertEquals(
        List.of(), expansions(app, "SELECT json_build_object('order', o.*) FROM orders o", "o.*"));
    assertEquals(
        List.of(), expansions(app, "SELECT count(DISTINCT o.*) FROM orders o", "DISTINCT o.*"));
    // Nor is one after a name or a string, which it multiplies.
    assertEquals(
        List.of(),
        expansions(app, "SELECT DISTINCT ON (id) \"total\" * 2 FROM orders", "\"total\" *"));
    // After DISTINCT ON (…), in a subquery, a CTE's body and an arm of a UNION, over the tables
    // of its own query.
    assertExpands(
        app,
        "SELECT DISTINCT ON (id) * FROM orders",
        "(id) *",
        "SELECT DISTINCT ON (id) id, customer_id, placed_at, total FROM orders");
    assertExpands(
        app,
        "SELECT * FROM customers c WHERE EXISTS (SELECT * FROM orders o)",
        "(SELECT *",
        "SELECT * FROM customers c WHERE EXISTS"
            + " (SELECT id, customer_id, placed_at, total FROM orders o)");
    assertExpands(
        app,
        "WITH x AS (SELECT * FROM orders) SELECT * FROM x",
        "(SELECT *",
        "WITH x AS (SELECT id, customer_id, placed_at, total FROM orders) SELECT * FROM x");
    assertExpands(
        app,
        "SELECT * FROM orders UNION ALL SELECT * FROM customers",
        "SELECT *",
        "SELECT id, customer_id, placed_at, total FROM orders UNION ALL SELECT * FROM customers");
    // A later CTE's star over a CTE named like a table takes the CTE's columns.
    assertExpands(
        app,
        "WITH orders AS (SELECT 1 AS cte_only), later AS (SELECT * FROM orders)"
            + " SELECT * FROM later",
        "orders) SELECT *",
        "WITH orders AS (SELECT 1 AS cte_only), later AS (SELECT * FROM orders)"
            + " SELECT cte_only FROM later");
  }

  @Test
  void aQualifiedStarExpandsByTheNameTheServerReads() throws Exception {
    var app = console.console(SHOP);
    console.c.run(app, TREE);
    // PostgreSQL folds an unquoted qualifier and takes a quoted one as it is.
    assertExpands(
        app,
        "SELECT O.* FROM orders O",
        "O.*",
        "SELECT o.id, o.customer_id, o.placed_at, o.total FROM orders O");
    assertExpands(
        app,
        "SELECT \"O\".* FROM orders \"O\"",
        "\"O\".*",
        "SELECT \"O\".id, \"O\".customer_id, \"O\".placed_at, \"O\".total FROM orders \"O\"");
    // A qualifier names the innermost source of its name alone.
    assertExpands(
        app,
        "SELECT 1 FROM (SELECT 2 AS fake) \"O\" WHERE EXISTS (SELECT \"O\".* FROM orders \"O\")",
        "\"O\".*",
        "SELECT 1 FROM (SELECT 2 AS fake) \"O\" WHERE EXISTS (SELECT \"O\".id,"
            + " \"O\".customer_id, \"O\".placed_at, \"O\".total FROM orders \"O\")");
    // A column alias list renames the table's first columns, which it completes and expands in
    // their place, and its alias is no table to join.
    var renamed = "SELECT o. FROM orders AS o(order_no)";
    console.c.run(app, "key Escape\nkey A control\nkey Delete\n" + type(renamed) + "frame\n");
    caretAfter(app, renamed, "o.");
    var renamedTree = console.c.view(app, "frame\n" + COMPLETE);
    assertEquals(
        List.of("customer_id", "order_no", "placed_at", "total"),
        options(renamedTree).stream().sorted().toList());
    assertExpands(
        app,
        "SELECT o.* FROM orders AS o(order_no)",
        "o.*",
        "SELECT o.order_no, o.customer_id, o.placed_at, o.total FROM orders AS o(order_no)");
    // Not where the list gives a name twice, or more names than the table has columns.
    assertEquals(List.of(), expansions(app, "SELECT o.* FROM orders AS o(customer_id)", "o.*"));
    assertEquals(List.of(), expansions(app, "SELECT o.* FROM orders AS o(a, b, c, d, e)", "o.*"));
    // A CTE's star alone over a renamed table keeps the names in their place.
    assertExpands(
        app,
        "WITH x AS (SELECT * FROM orders AS o(order_no)) SELECT x.* FROM x",
        "x.*",
        "WITH x AS (SELECT * FROM orders AS o(order_no))"
            + " SELECT x.order_no, x.customer_id, x.placed_at, x.total FROM x");
    // Beside other items, the star's renamed columns go by their new names alone.
    var beside = "WITH x AS (SELECT 1 AS k, * FROM orders AS o(order_no)) SELECT x. FROM x";
    console.c.run(app, "key Escape\nkey A control\nkey Delete\n" + type(beside) + "frame\n");
    caretAfter(app, beside, "SELECT x.");
    var besideTree = console.c.view(app, "frame\n" + COMPLETE);
    assertEquals(
        List.of("customer_id", "k", "order_no", "placed_at", "total"),
        options(besideTree).stream().sorted().toList());
    // A bare star that also takes a subquery without an alias does not expand.
    assertEquals(
        List.of(), expansions(app, "SELECT * FROM orders CROSS JOIN (SELECT 2 AS b)", "SELECT *"));
    var join = "SELECT * FROM orders AS o(order_no) JOIN ";
    console.c.run(app, "key Escape\nkey A control\nkey Delete\n" + type(join) + "frame\n");
    caretAfter(app, join, join);
    var joinRenamed = console.c.view(app, "frame\n" + COMPLETE);
    assertFalse(options(joinRenamed).contains("o"));
  }

  @Test
  void columnsOfDerivedTablesGoInByTheirFromItem() throws Exception {
    var app = console.console(SHOP);
    // A derived table named like the table does not take the place of the table behind o.
    var shadowed = "SELECT o. FROM orders o, (SELECT 1 AS fake) orders";
    console.c.run(app, TREE + type(shadowed) + "frame\n");
    caretAfter(app, shadowed, "o.");
    var derivedAlias = console.c.view(app, "frame\n" + COMPLETE);
    assertEquals(
        List.of("customer_id", "id", "placed_at", "total"),
        options(derivedAlias).stream().sorted().toList());

    // A name two derived tables have goes in after the table it is chosen of.
    var twice = "SELECT i FROM (SELECT 1 AS id) a, (SELECT 2 AS id) b";
    console.c.run(app, "key Escape\nkey A control\nkey Delete\n" + type(twice) + "frame\n");
    caretAfter(app, twice, "SELECT i");
    console.c.trees(app, "frame\n" + COMPLETE + "snap derived-twice\nkey Enter\nframe\n");
    assertEquals(List.of("id", "id"), options(console.c.tree("derived-twice")).subList(0, 2));
    assertEquals("SELECT a.id FROM (SELECT 1 AS id) a, (SELECT 2 AS id) b", console.tab(app).text);
  }

  // The completions offered with the caret right after the first {@code before} in {@code sql},
  // which replaces the console's text: the first's label where it expands a star, else none.
  private List<String> expansions(App<State> app, String sql, String before) throws Exception {
    console.c.run(app, "key Escape\nkey A control\nkey Delete\n" + type(sql) + "frame\n");
    caretAfter(app, sql, before);
    var starTree = console.c.view(app, "frame\n" + COMPLETE);
    var shown = options(starTree);
    return shown.isEmpty() || !shown.getFirst().contains("expand columns")
        ? List.of()
        : List.of(shown.getFirst());
  }

  private void assertExpands(App<State> app, String sql, String before, String expanded)
      throws Exception {
    assertEquals(1, expansions(app, sql, before).size(), sql);
    console.c.run(app, "key Enter\nframe\n");
    assertEquals(expanded, console.tab(app).text);
  }

  private void caretAfter(App<State> app, String sql, String before) {
    int at = sql.indexOf(before) + before.length();
    console.tab(app).editor.select(at, at);
    app.invalidate();
  }

  @Test
  void aFoldEndsBeforeTheLineTheNextStatementBeginsOn() {
    // "SELECT 1\nFROM a; SELECT 2\nFROM b;": the first statement keeps its last line open.
    assertEquals(
        List.of(new El.Fold(1, 2)),
        ConsoleEditor.folds(List.of(new ConsoleEditor.Lines(0, 1), new ConsoleEditor.Lines(1, 2))));
    assertEquals(
        List.of(new El.Fold(0, 2), new El.Fold(3, 4)),
        ConsoleEditor.folds(List.of(
            new ConsoleEditor.Lines(0, 3),
            new ConsoleEditor.Lines(3, 4),
            new ConsoleEditor.Lines(5, 5))));
  }

  @Test
  void linesBreakAsTheEditorBreaksThem() {
    var text = "SELECT 1\r\n+ 1;\rSELECT 2;\n";
    assertEquals(2, ConsoleEditor.lines(text, 0, text.indexOf("SELECT 2")));
    assertEquals(0, ConsoleEditor.lines(text, 0, text.indexOf('\n')));
  }

  @Test
  void liveChecksStatementFoldingNavigationAndCommentToggleWorkInConsole() throws Exception {
    var app = console.console(SHOP);
    // 1. Live warning on UPDATE without WHERE before running, cleared once WHERE is added.
    console.c.trees(app, type("UPDATE orders SET total = 0") + "frame\nsnap unbounded\n");
    assertEquals(new Failure.Place(0, 6), underlined(app));
    console.c.run(app, "type \" WHERE id = 1\"\nframe\n");
    assertNull(underlined(app));

    // 2. Live warning on unknown qualified column once table columns are cached.
    console.c.trees(
        app,
        TREE
            + open("orders")
            + SETTLE
            + "press #sql\nframe\nkey A control\nkey Backspace\nframe\n"
            + type("SELECT o.nope FROM orders o")
            + "frame\nsnap unknown\n");
    assertEquals(new Failure.Place(9, 13), underlined(app));

    // 3. Multi-line SQL statement folding and Alt+Up/Alt+Down statement navigation.
    var multi = "SELECT id\nFROM orders;\nSELECT id\nFROM customers;";
    var foldedTree = console.c.view(
        app,
        "key A control\nkey Backspace\n"
            + type(multi)
            + "frame\n"
            + "key Home control\nframe\n"
            + "move #line-0\nframe\npress #fold-line-0\nframe\n");
    assertTrue(foldedTree.contains("#fold-0"), foldedTree);
    // Unfold, then jump between statements with Ctrl+Alt+ArrowDown and Ctrl+Alt+ArrowUp.
    console.c.trees(app, """
        press #fold-0
        frame
        key Home control
        frame
        key ArrowDown control alt
        frame
        snap nextStmt
        key ArrowUp control alt
        frame
        snap prevStmt
        """);
    assertEquals(
        String.valueOf(multi.indexOf("SELECT id\nFROM customers")),
        caret(console.c.tree("nextStmt")));
    assertEquals("0", caret(console.c.tree("prevStmt")));

    // 4. Ctrl+/ toggles SQL line comments.
    console.c.run(app, "key Home control\nkey / control\nframe\n");
    assertTrue(console.tab(app).text.startsWith("-- SELECT id"), console.tab(app).text);
    console.c.run(app, "key / control\nframe\n");
    assertTrue(console.tab(app).text.startsWith("SELECT id"), console.tab(app).text);
  }

  @Test
  void functionCompletionPlacesCaretInsideParensAndAvoidsDoublingExistingParens() throws Exception {
    var app = console.console(SHOP);
    var withArgs =
        console.c.view(app, "press #sql\n" + type("SELECT cou") + COMPLETE + "key Enter\nframe\n");
    assertEquals("SELECT count()", console.tab(app).text);
    assertEquals(String.valueOf("SELECT count(".length()), caret(withArgs), line(withArgs, "#sql"));

    // Zero-arg function places caret after the closing parenthesis.
    var zeroArg = console.c.view(
        app, "key A control\nkey Delete\n" + type("SELECT now") + COMPLETE + "key Enter\nframe\n");
    assertEquals("SELECT now()", console.tab(app).text);
    assertEquals(String.valueOf("SELECT now()".length()), caret(zeroArg), line(zeroArg, "#sql"));

    // Existing opening parenthesis is not doubled when replacing the function name.
    console.c.run(
        app,
        "key A control\nkey Delete\n" + type("SELECT cou(id)") + "key Home\n"
            + "key ArrowRight\n".repeat("SELECT cou".length()) + COMPLETE + "key Enter\nframe\n");
    assertEquals("SELECT count(id)", console.tab(app).text);
  }

  @Test
  void columnCompletionDetailShowsPrimaryKeyAndForeignKeyTarget() throws Exception {
    servers.serve(PG, Provider.POSTGRESQL, "16.4", """
        shop
          public
            customers
              *id: integer
              email: text
            orders
              *id: bigint
              customer_id: integer > customers.id
              total: numeric(12,2)
        """);
    var app = console.console(SHOP);
    var cols = console.c.view(
        app,
        TREE + type("SELECT o. FROM orders o") + "key Home\n"
            + "key ArrowRight\n".repeat("SELECT o.".length()) + COMPLETE);
    var list = cols.substring(cols.indexOf("#completions"));
    assertTrue(list.contains("text \"PK\""), list);
    assertTrue(list.contains("text \"→ customers.id\""), list);
  }

  @Test
  void inlayHintsShowInsertColumnNamesAndFunctionParametersInConsole() throws Exception {
    var app = console.console(SHOP);
    var sql = "INSERT INTO orders (customer_id, total) VALUES (42, 99.5);\n"
        + "SELECT date_trunc('day', created_at) FROM orders";
    var tree = console.c.view(app, type(sql) + "frame\n");
    assertTrue(tree.contains("customer_id:"), tree);
    assertTrue(tree.contains("total:"), tree);
    assertTrue(tree.contains("field:"), tree);
    assertTrue(tree.contains("source:"), tree);
  }

  @Test
  void liveChecksReuseUnchangedStatementsUntilTheColumnsAreReadAnew() throws Exception {
    var app = console.console(SHOP);
    console.c.run(app, TREE);
    var tab = console.tab(app);
    var live = app.state().catalog.live(SHOP.id());
    var schema = new Schema(new Database("shop", false), "public", false);
    var orders = new Node.OfTable(SHOP.id(), new Table(schema, "orders", Table.Kind.TABLE));
    var children = ((CatalogTree.Read) live.levels.get(orders)).children();
    var columns = new AbstractList<Node>() {
      boolean read;

      @Override
      public Node get(int index) {
        read = true;
        return children.get(index);
      }

      @Override
      public int size() {
        return children.size();
      }
    };
    live.levels.put(orders, new CatalogTree.Read(columns));
    var sql = Language.of(Provider.POSTGRESQL);
    var prefix = "SELECT o.total FROM orders o; SELECT ";
    tab.text = prefix + 0;
    tab.help.prepare(app.state(), sql, Provider.POSTGRESQL);
    assertTrue(columns.read);

    columns.read = false;
    for (int i = 1; i < 300; i++) {
      tab.text = prefix + i;
      tab.help.prepare(app.state(), sql, Provider.POSTGRESQL);
    }
    assertFalse(columns.read);
    live.levels.put(orders, new CatalogTree.Read(columns));
    tab.help.prepare(app.state(), sql, Provider.POSTGRESQL);
    assertTrue(columns.read);
  }

  @Test
  void liveChecksAttachQuickFixesForColumnTypoAndMissingWhere() throws Exception {
    var app = console.console(SHOP);
    var typo = "SELECT o.totla FROM orders o";
    console.c.run(app, TREE + type(typo) + "frame\n");
    int at = typo.indexOf("totla") + 2;
    console.tab(app).editor.select(at, at);
    app.invalidate();
    var fixMenu = console.c.view(app, "frame\nkey Enter alt\nframe\nadvance 1\nframe\n");
    assertTrue(fixMenu.contains("Replace with 'total'"), fixMenu);
    console.c.run(app, "key Enter\nframe\n");
    assertEquals("SELECT o.total FROM orders o", console.tab(app).text);

    // UPDATE without WHERE offers Add WHERE clause quick fix.
    var del = "DELETE FROM orders";
    console.c.run(app, "key A control\nkey Delete\n" + type(del) + "frame\n");
    console.tab(app).editor.select(2, 2);
    app.invalidate();
    var whereMenu = console.c.view(app, "frame\nkey Enter alt\nframe\nadvance 1\nframe\n");
    assertTrue(whereMenu.contains("Add WHERE clause"), whereMenu);
    console.c.run(app, "key Enter\nframe\n");
    assertEquals("DELETE FROM orders WHERE ", console.tab(app).text);
  }

  @Test
  void completesDataTypesAfterDoubleColonAndCastAndSelectAliasesInOrderBy() throws Exception {
    var app = console.console(SHOP);
    // Single colon does not auto-open completion; second colon (::) opens PostgreSQL types.
    var singleTree = console.c.view(
        app, "press #sql\n" + type("SELECT id") + "type \":\"\nframe\nadvance 1\nframe\n");
    assertFalse(singleTree.contains("#completions"), singleTree);
    var castTypesTree = console.c.view(app, "type \":\"\nframe\nadvance 1\nframe\n");
    var castTypes = options(castTypesTree);
    assertTrue(castTypes.containsAll(List.of("bigint", "boolean", "bytea")), castTypes.toString());
    var castJson = console.c.view(app, "type \"js\"\nframe\n");
    assertTrue(options(castJson).contains("jsonb"));

    // CAST(id AS ...) offers types too.
    var castAsTree = console.c.view(
        app, "key Escape\nkey A control\nkey Delete\n" + type("SELECT CAST(id AS time") + COMPLETE);
    var castAs = options(castAsTree);
    assertTrue(castAs.containsAll(List.of("time", "timestamp", "timestamptz")), castAs.toString());

    // SELECT aliases are offered in ORDER BY.
    var aliasOrder = console.c.view(
        app,
        "key Escape\nkey A control\nkey Delete\n"
            + type("SELECT sum(total) AS revenue FROM orders ORDER BY rev")
            + COMPLETE);
    assertEquals("revenue", options(aliasOrder).getFirst());
  }

  @Test
  void completesDocumentsAndNavigatesToStoredRoutines() throws Exception {
    var pub = new Schema(new Database("shop", false), "public", false);
    var addFn = new Routine(
        pub,
        "calc_tax",
        "amount numeric",
        Routine.Kind.FUNCTION,
        "numeric",
        List.of(new Routine.Parameter("amount", "numeric", Routine.Mode.IN)));
    var archiveProc = new Routine(
        pub,
        "archive_orders",
        "days integer",
        Routine.Kind.PROCEDURE,
        "",
        List.of(new Routine.Parameter("days", "integer", Routine.Mode.IN)));
    servers.routine(
        PG,
        addFn,
        "CREATE FUNCTION public.calc_tax(amount numeric) RETURNS numeric AS $$ SELECT amount * 0.2 $$ LANGUAGE sql");
    servers.routine(
        PG,
        archiveProc,
        "CREATE PROCEDURE public.archive_orders(days integer) LANGUAGE sql AS $$ SELECT 1 $$");

    var app = console.console(SHOP);
    // CALL triggers loading procedures and completes archive_orders with caret inside ().
    console.c.trees(
        app,
        open("shop-prod")
            + SETTLE
            + open("shop")
            + SETTLE
            + type("CALL arch")
            + READ
            + "snap call-proc\nkey Enter\nframe\nsnap called\n");
    assertEquals("archive_orders", options(console.c.tree("call-proc")).getFirst());
    assertEquals("CALL archive_orders()", console.tab(app).text);
    assertEquals(String.valueOf("CALL archive_orders(".length()), caret(console.c.tree("called")));

    // Once routines are loaded, functions complete in SELECT, show Quick Doc, and open on Ctrl+B.
    console.c.trees(
        app,
        "key A control\nkey Delete\n" + type("SELECT calc_") + COMPLETE + DOCUMENTED
            + "snap fn-comp\nkey Enter\nframe\n");
    var fnComp = console.c.tree("fn-comp");
    assertEquals("calc_tax", options(fnComp).getFirst());
    assertTrue(fnComp.contains("Returns"), fnComp);
    assertEquals("SELECT calc_tax()", console.tab(app).text);
    // A derived table of the routine's name does not hide it.
    var call = quickDocOf(app, "SELECT calc_t|ax(100) FROM (SELECT 1) calc_tax");
    assertTrue(call.contains("Function public.calc_tax(numeric)"), call);
    // A CTE or an alias of its name with a column list is no call.
    for (var declared : List.of(
        "WITH calc_t|ax(calc_tax) AS (SELECT 1) SELECT * FROM calc_tax",
        "SELECT * FROM (SELECT 1) AS calc_t|ax(calc_tax)")) {
      var doc = quickDocOf(app, declared);
      assertFalse(doc.contains("Function public.calc_tax"), declared + "\n" + doc);
    }
    // A derived column of its name does not hide a call of it either.
    var column = quickDocOf(app, "SELECT calc_t|ax(100) FROM (SELECT 1 AS calc_tax) AS v");
    assertTrue(column.contains("Function public.calc_tax(numeric)"), column);

    // Ctrl+B on the call opens its RoutineTab, past the derived column of its name.
    int fnAt = console.tab(app).text.indexOf("calc_tax") + 2;
    console.tab(app).editor.select(fnAt, fnAt);
    app.invalidate();
    var routineOpened = console.c.view(app, "frame\nkey B control\nframe\n" + SETTLE);
    assertEquals(1, app.state().routines(null).size(), routineOpened);
    assertEquals("calc_tax", app.state().routines(null).getFirst().routine.name());
  }
}
