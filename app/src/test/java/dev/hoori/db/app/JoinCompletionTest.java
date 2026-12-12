package dev.hoori.db.app;

import static dev.hoori.db.app.CatalogRig.INVENTORY;
import static dev.hoori.db.app.CatalogRig.MARIA;
import static dev.hoori.db.app.CatalogRig.PG;
import static dev.hoori.db.app.CatalogRig.SETTLE;
import static dev.hoori.db.app.CatalogRig.SHOP;
import static dev.hoori.db.app.CatalogRig.open;
import static dev.hoori.db.app.ConsoleEditorTest.COMPLETE;
import static dev.hoori.db.app.ConsoleEditorTest.ODD;
import static dev.hoori.db.app.ConsoleEditorTest.QUOTED;
import static dev.hoori.db.app.ConsoleEditorTest.READ;
import static dev.hoori.db.app.ConsoleEditorTest.TREE;
import static dev.hoori.db.app.ConsoleEditorTest.options;
import static dev.hoori.db.app.ConsoleRig.type;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.connection.Settings;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Foreign-key JOIN and ON completions in the SQL console editor. */
class JoinCompletionTest {

  private static final String OUTLINE = """
      shop
        public
          categories
            *id: integer
            name: text
          customers
            *id: integer
            name: text
          orders
            *id: bigint
            customer_id: integer > customers.id on delete cascade
            category_id: integer > categories.id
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

  @TempDir
  Path dir;

  @AutoClose
  private ConsoleRig console;

  FakeServers servers;

  @BeforeEach
  void setUp() throws Exception {
    console = new ConsoleRig(dir);
    servers = console.servers;
    servers.serve(PG, Provider.POSTGRESQL, "16.4", OUTLINE);
  }

  @Test
  void joinOffersForeignKeysInBothDirectionsWithAliasesAbovePlainTables() throws Exception {
    var app = console.console(SHOP);
    var joinCompletion =
        console.c.view(app, TREE + type("SELECT * FROM orders o JOIN ") + COMPLETE);
    var opts = options(joinCompletion);
    // Foreign-key joins rank ahead of plain tables and schemas: both outgoing and incoming,
    // including composite off-path and both directions of the self-reference.
    var expectedJoins = List.of(
        "categories c ON c.id = o.category_id",
        "customers c ON c.id = o.customer_id",
        "order_items oi ON oi.order_id = o.id",
        "orders o2 ON o2.id = o.parent_id",
        "orders o2 ON o2.parent_id = o.id",
        "billing.regions r ON r.a = o.region_a AND r.b = o.region_b");
    assertEquals(expectedJoins, opts.subList(0, expectedJoins.size()), opts.toString());
    // Plain tables stay listed below the join candidates.
    assertTrue(
        opts.subList(expectedJoins.size(), opts.size()).contains("customers"), opts.toString());

    // Filtering by table name narrows to the matching join first, then the plain table; Enter
    // inserts the full join.
    console.c.run(app, "type \"cu\"\nframe\nsnap filtered\nkey Enter\nframe\n");
    assertEquals(
        List.of("customers c ON c.id = o.customer_id", "customers"),
        options(console.c.tree("filtered")));
    assertEquals(
        "SELECT * FROM orders o JOIN customers c ON c.id = o.customer_id", console.tab(app).text);
  }

  @Test
  void joinWithoutAliasesWritesFullNamesExceptSelfReferenceWhichGetsAnAlias() throws Exception {
    var app = console.console(SHOP);
    var unaliasedTree = console.c.view(app, TREE + type("SELECT * FROM orders JOIN ") + COMPLETE);
    var opts = options(unaliasedTree);
    var expectedJoins = List.of(
        "categories ON categories.id = orders.category_id",
        "customers ON customers.id = orders.customer_id",
        "order_items ON order_items.order_id = orders.id",
        "orders o ON o.id = orders.parent_id",
        "orders o ON o.parent_id = orders.id",
        "billing.regions ON billing.regions.a = orders.region_a"
            + " AND billing.regions.b = orders.region_b");
    assertEquals(expectedJoins, opts.subList(0, expectedJoins.size()), opts.toString());

    // When the statement wrote the schema without an alias, the condition keeps schema.name.
    var qualifiedTree = console.c.view(
        app,
        "key Escape\nkey A control\nkey Delete\n"
            + type("SELECT * FROM public.orders JOIN ")
            + COMPLETE);
    var qualified = options(qualifiedTree);
    assertTrue(
        qualified.contains("customers ON customers.id = public.orders.customer_id"),
        qualified.toString());
  }

  @Test
  void aliasClashAppendsANumberAgainstExistingAliasesAndUnaliasedTableNames() throws Exception {
    var app = console.console(SHOP);
    // Alias "c" is already taken by categories: customers gets "c2".
    var clashTree = console.c.view(
        app,
        TREE
            + type("SELECT * FROM orders o JOIN categories c ON c.id = o.category_id JOIN cu")
            + COMPLETE);
    assertEquals(List.of("customers c2 ON c2.id = o.customer_id", "customers"), options(clashTree));

    // Existing alias on orders is "c", so customers also gets "c2" and uses c.customer_id.
    var sameAlias = console.c.view(
        app,
        "key Escape\nkey A control\nkey Delete\n"
            + type("SELECT * FROM orders c JOIN cu")
            + COMPLETE);
    assertEquals(List.of("customers c2 ON c2.id = c.customer_id", "customers"), options(sameAlias));
  }

  @Test
  void lowerCaseKeywordSettingAppliesToOnAndAndInJoinsAndConditions() throws Exception {
    var app = console.console(SHOP);
    app.state().choose(app.state().settings.withKeywordCase(Settings.KeywordCase.LOWER));
    var lowerJoin = console.c.view(
        app, TREE + open("billing") + SETTLE + type("SELECT * FROM orders o JOIN re") + COMPLETE);
    assertEquals(
        List.of("billing.regions r on r.a = o.region_a and r.b = o.region_b", "billing.regions"),
        options(lowerJoin));

    var lowerOn = console.c.view(
        app,
        "key Escape\nkey A control\nkey Delete\n"
            + type("SELECT * FROM orders o JOIN billing.regions r ON ")
            + COMPLETE);
    assertEquals("r.a = o.region_a and r.b = o.region_b", options(lowerOn).getFirst());
  }

  @Test
  void afterOnConditionsComeFirstBesideUsualCandidates() throws Exception {
    var app = console.console(SHOP);
    // Incoming key: order_items.order_id -> orders.id.
    var onIncoming = console.c.view(
        app, TREE + type("SELECT * FROM orders o JOIN order_items oi ON ") + COMPLETE);
    var incoming = options(onIncoming);
    assertEquals("oi.order_id = o.id", incoming.getFirst(), incoming.toString());
    // Usual candidates (columns and keywords) remain available below the condition.
    assertTrue(incoming.contains("customer_id"), incoming.toString());
    assertTrue(incoming.contains("ACTION"), incoming.toString());

    // Enter inserts the condition.
    console.c.run(app, "key Enter\nframe\n");
    assertEquals(
        "SELECT * FROM orders o JOIN order_items oi ON oi.order_id = o.id", console.tab(app).text);

    // Unaliased ON condition: typing "cu" ranks the condition above customer_id and customers.
    var onUnaliased = console.c.view(
        app,
        "key A control\nkey Delete\n"
            + type("SELECT * FROM orders JOIN customers ON cu")
            + COMPLETE);
    var unaliased = options(onUnaliased);
    assertEquals("customers.id = orders.customer_id", unaliased.getFirst(), unaliased.toString());
    assertTrue(unaliased.contains("customer_id"), unaliased.toString());
    assertTrue(unaliased.contains("customers"), unaliased.toString());

    // Self-reference ON offers both directions.
    var onSelf = console.c.view(
        app,
        "key Escape\nkey A control\nkey Delete\n"
            + type("SELECT * FROM orders o JOIN orders p ON ")
            + COMPLETE);
    var self = options(onSelf);
    assertEquals(
        List.of("p.id = o.parent_id", "p.parent_id = o.id"), self.subList(0, 2), self.toString());

    // Composite key off search path after ON.
    var onComposite = console.c.view(
        app,
        "key Escape\nkey A control\nkey Delete\n"
            + type("SELECT * FROM orders o JOIN billing.regions r ON ")
            + COMPLETE);
    assertEquals("r.a = o.region_a AND r.b = o.region_b", options(onComposite).getFirst());
  }

  @Test
  void aCteNamedLikeATableJoinsByAKeyOnlyWhereItHasTheKeysColumns() throws Exception {
    var app = console.console(SHOP);
    // A CTE orders without id takes no condition from order_items' key to orders.id.
    var cteWithout = console.c.view(
        app,
        TREE
            + type("WITH orders AS (SELECT 1 AS n) SELECT * FROM orders o JOIN order_items oi ON ")
            + READ);
    var without = options(cteWithout);
    assertFalse(without.contains("oi.order_id = o.id"), without.toString());

    // One that passes the table's columns on takes it.
    var cteWith = console.c.view(
        app,
        "key Escape\nkey A control\nkey Delete\n"
            + type("WITH orders AS (SELECT * FROM orders) SELECT * FROM orders o"
                + " JOIN order_items oi ON ")
            + READ);
    var with = options(cteWith);
    assertEquals("oi.order_id = o.id", with.getFirst(), with.toString());

    // A table that a CTE of its name would take the place of goes in with its schema.
    var cteShadows = console.c.view(
        app,
        "key Escape\nkey A control\nkey Delete\n"
            + type("WITH orders AS (SELECT 1 AS n) SELECT * FROM order_items oi JOIN ")
            + READ);
    var shadows = options(cteShadows);
    assertTrue(shadows.contains("public.orders o ON o.id = oi.order_id"), shadows.toString());
    assertFalse(shadows.contains("orders o ON o.id = oi.order_id"), shadows.toString());
  }

  @Test
  void crossAndNaturalJoinOfferPlainTablesOnly() throws Exception {
    var app = console.console(SHOP);
    var crossTree =
        console.c.view(app, TREE + type("SELECT * FROM orders o CROSS JOIN cu") + COMPLETE);
    assertEquals(List.of("customers"), options(crossTree));

    var naturalTree = console.c.view(
        app,
        "key Escape\nkey A control\nkey Delete\n"
            + type("SELECT * FROM orders o NATURAL LEFT JOIN cu")
            + COMPLETE);
    assertEquals(List.of("customers"), options(naturalTree));
  }

  @Test
  void unreadForeignKeysAreLoadedInTheBackgroundAndShownAtNextKeystroke() throws Exception {
    var app = console.console(SHOP);
    // Open the database and schema only; orders' columns and foreign keys are not read yet.
    var beforeRead = console.c.view(
        app,
        open("shop-prod")
            + SETTLE
            + open("shop")
            + SETTLE
            + open("public")
            + SETTLE
            + type("SELECT * FROM orders o JOIN c")
            + "type \"u\"\nframe\nadvance 1\nframe\n");
    // Before keys load, only the plain table appears; the background read has started.
    assertEquals(List.of("customers"), options(beforeRead));
    var afterRead = console.c.view(app, SETTLE + "type \"s\"\nframe\nadvance 1\nframe\n");
    assertEquals(List.of("customers c ON c.id = o.customer_id", "customers"), options(afterRead));
  }

  @Test
  void quotedIdentifiersAreQuotedPerDialect() throws Exception {
    servers.serve(QUOTED, Provider.POSTGRESQL, "16.4", """
        shop
          public
            Order Items
              *Order ID: bigint > Orders.ID
            Orders
              *ID: bigint
        """);
    var pg = console.console(ODD);
    var pgQuoted = console.c.view(
        pg,
        open("odd")
            + SETTLE
            + open("shop")
            + SETTLE
            + open("public")
            + SETTLE
            + open("Order Items")
            + SETTLE
            + type("SELECT * FROM \"Order Items\" oi JOIN ")
            + COMPLETE);
    assertEquals("\"Orders\" o ON o.\"ID\" = oi.\"Order ID\"", options(pgQuoted).getFirst());

    servers.serve(MARIA, Provider.MARIADB, "11.4", """
        inventory
          order
            *id: int
          order_items
            *order_id: int > order.id
        """);
    var maria = console.console(INVENTORY.withName("maria"));
    var mariaQuoted = console.c.view(
        maria,
        open("maria")
            + SETTLE
            + open("inventory")
            + SETTLE
            + open("order_items")
            + SETTLE
            + type("SELECT * FROM order_items oi JOIN ")
            + COMPLETE);
    assertEquals("`order` o ON o.id = oi.order_id", options(mariaQuoted).getFirst());
  }

  @Test
  void theNewAliasAvoidsAliasesAfterTheCaretAndJoinsRankFirstWhateverTheirPrefix()
      throws Exception {
    var app = console.console(SHOP);
    var laterAlias = console.c.view(
        app,
        TREE
            + type("SELECT * FROM orders o JOIN cu JOIN categories c ON c.id = o.category_id")
            + "key Home\n"
            + "key ArrowRight\n".repeat(30)
            + COMPLETE);
    assertEquals("customers c2 ON c2.id = o.customer_id", options(laterAlias).getFirst());

    // The condition holds "id" without starting with it, and still ranks above the column id.
    var innerMatch = console.c.view(
        app,
        "key Escape\nkey A control\nkey Delete\n"
            + type("SELECT * FROM orders o JOIN order_items oi ON id")
            + COMPLETE);
    assertEquals("oi.order_id = o.id", options(innerMatch).getFirst());

    // A table the FROM list names apart from the join's operands still takes the name.
    var listedTree = console.c.view(
        app,
        "key Escape\nkey A control\nkey Delete\n"
            + type("SELECT * FROM customers, orders JOIN cu")
            + COMPLETE);
    assertEquals("customers c ON c.id = orders.customer_id", options(listedTree).getFirst());

    // The word typed in the slot is no table of the statement, even where it names one fully.
    var typedWhole = console.c.view(
        app,
        "key Escape\nkey A control\nkey Delete\n"
            + type("SELECT * FROM orders JOIN orders")
            + COMPLETE);
    assertEquals("orders o ON o.id = orders.parent_id", options(typedWhole).getFirst());

    // An alias anywhere in the statement makes the new table take one.
    var aliasedElsewhere = console.c.view(
        app,
        "key Escape\nkey A control\nkey Delete\n"
            + type("SELECT * FROM categories customers, orders JOIN cu")
            + COMPLETE);
    assertEquals(
        "customers c ON c.id = orders.customer_id", options(aliasedElsewhere).getFirst());
  }

  @Test
  void aTargetElsewhereOnThePathIsWrittenWithItsSchemaAndANameTwiceTakesAnAlias() throws Exception {
    servers.serve(QUOTED, Provider.POSTGRESQL, "16.4", """
        shop
          shop_app
            customers
              *id: integer
          public
            customers
              *id: integer
            orders
              *id: bigint
              customer_id: integer > customers.id
              archive_id: bigint > archive.orders.id
          archive
            orders
              *id: bigint
        """);
    var app = console.console(ODD);
    var shadowedTree = console.c.view(
        app,
        open("odd")
            + SETTLE
            + open("shop")
            + SETTLE
            + open("shop_app")
            + SETTLE
            + open("public")
            + SETTLE
            + open("orders")
            + SETTLE
            + open("archive")
            + SETTLE
            + type("SELECT * FROM orders o JOIN ")
            + COMPLETE);
    assertEquals(
        "public.customers c ON c.id = o.customer_id", options(shadowedTree).getFirst());

    // Two tables named orders: the new one takes an alias, as the server would not tell them apart.
    var twiceTree = console.c.view(
        app,
        "key Escape\nkey A control\nkey Delete\n" + type("SELECT * FROM orders JOIN ") + COMPLETE);
    var twice = options(twiceTree);
    assertTrue(twice.contains("archive.orders o ON o.id = orders.archive_id"), twice.toString());
  }

  @Test
  void columnAliasesAliasedParenJoinsAndContinuedFromListsBehaveSafely() throws Exception {
    var app = console.console(SHOP);
    // Column alias list hides base column names: no FK join candidate is offered.
    var colAliasTree = console.c.view(
        app,
        TREE
            + open("customers")
            + SETTLE
            + type("SELECT * FROM customers AS c(customer_pk) JOIN ")
            + COMPLETE);
    var colAlias = options(colAliasTree);
    assertFalse(colAlias.stream().anyMatch(o -> o.contains(" ON ")), colAlias.toString());
    assertTrue(colAlias.contains("orders"), colAlias.toString());

    // A column-aliased table's alias is still reserved when joining another table in the item.
    var colAliasReserved = console.c.view(
        app,
        "key Escape\nkey A control\nkey Delete\n"
            + type("SELECT * FROM orders o JOIN customers AS c(customer_pk)"
                + " ON c.customer_pk = o.customer_id JOIN ca")
            + COMPLETE);
    assertEquals(
        List.of("categories c2 ON c2.id = o.category_id", "categories"), options(colAliasReserved));

    // Alias on a parenthesized join hides its inner tables: no FK join candidate is offered.
    var parenAliasedTree = console.c.view(
        app,
        "key Escape\nkey A control\nkey Delete\n"
            + type("SELECT * FROM (orders o JOIN customers c ON c.id = o.customer_id) AS j JOIN ")
            + COMPLETE);
    var parenAliased = options(parenAliasedTree);
    assertFalse(parenAliased.stream().anyMatch(o -> o.contains(" ON ")), parenAliased.toString());

    // Without an alias, a parenthesized join keeps the tables its JOINs name.
    var parenUnaliasedTree = console.c.view(
        app,
        "key Escape\nkey A control\nkey Delete\n"
            + type("SELECT * FROM (orders o JOIN customers c ON c.id = o.customer_id) JOIN ")
            + COMPLETE);
    var parenUnaliased = options(parenUnaliasedTree);
    assertTrue(
        parenUnaliased.stream().anyMatch(o -> o.endsWith(" = c.id")), parenUnaliased.toString());

    // FROM list continued after ON offers the condition for the new item only, never earlier ones.
    var fromContinued = console.c.view(
        app,
        "key Escape\nkey A control\nkey Delete\n"
            + type("SELECT * FROM orders o JOIN categories ca ON ca.id = o.category_id,"
                + " customers c JOIN orders o2 ON ")
            + COMPLETE);
    var continued = options(fromContinued);
    assertEquals("o2.customer_id = c.id", continued.getFirst(), continued.toString());
    assertFalse(
        continued.stream().anyMatch(o -> o.contains(" = o.") || o.contains(" = ca.")),
        continued.toString());
  }

  @Test
  void joinAliasesAvoidParenthesizedGroupAliasesAndFirstTables() throws Exception {
    var app = console.console(SHOP);
    // Group alias "c" is taken: customers gets "c2".
    var parenGroupAlias = console.c.view(
        app,
        TREE
            + open("customers")
            + SETTLE
            + type("SELECT * FROM (orders io JOIN customers ic ON ic.id = io.customer_id) AS c"
                + " JOIN orders o ON o.customer_id = c.id JOIN cu")
            + COMPLETE);
    assertEquals(
        List.of("customers c2 ON c2.id = o.customer_id", "customers"), options(parenGroupAlias));

    // First table inside the parenthesis already takes "o": orders gets "o2".
    var parenFirstAlias = console.c.view(
        app,
        "key Escape\nkey A control\nkey Delete\n"
            + type("SELECT * FROM (orders o JOIN customers c ON c.id = o.customer_id) JOIN ")
            + COMPLETE);
    var firstAlias = options(parenFirstAlias);
    assertTrue(firstAlias.contains("orders o2 ON o2.customer_id = c.id"), firstAlias.toString());
    assertTrue(
        firstAlias.stream().noneMatch(o -> o.startsWith("orders o ")), firstAlias.toString());

    // Unaliased first table inside the parenthesis counts as already unaliased: new orders gets
    // an alias.
    var parenFirstUnaliased = console.c.view(
        app,
        "key Escape\nkey A control\nkey Delete\n"
            + type("SELECT * FROM (orders JOIN customers ON customers.id = orders.customer_id)"
                + " JOIN ")
            + COMPLETE);
    var firstUnaliased = options(parenFirstUnaliased);
    assertTrue(
        firstUnaliased.contains("orders o ON o.customer_id = customers.id"),
        firstUnaliased.toString());
    assertTrue(
        firstUnaliased.stream().noneMatch(o -> o.startsWith("orders ON ")),
        firstUnaliased.toString());

    // A group alias alone marks the statement as aliased, so a new join takes an alias.
    var parenOnlyAlias = console.c.view(
        app,
        "key Escape\nkey A control\nkey Delete\n"
            + type("SELECT * FROM (categories JOIN orders ON orders.category_id = categories.id)"
                + " AS j JOIN orders ON orders.id = j.id JOIN cu")
            + COMPLETE);
    assertEquals(
        List.of("customers c ON c.id = orders.customer_id", "customers"), options(parenOnlyAlias));
  }

  @Test
  void anUnreadEarlierSchemaOnTheSearchPathPreventsFallingThroughToALaterSchema() throws Exception {
    servers.serve(QUOTED, Provider.POSTGRESQL, "16.4", """
        shop
          shop_app
            customers
              *id: integer
          public
            customers
              *id: integer
            orders
              *id: bigint
              customer_id: integer > customers.id
        """);
    var app = console.console(ODD);
    // Open public and public.orders, leaving shop_app unread.
    console.c.run(
        app,
        open("odd")
            + SETTLE
            + open("shop")
            + SETTLE
            + open("public")
            + SETTLE
            + open("orders")
            + SETTLE);
    var allTables = "all tables " + QUOTED + "/shop";
    var held = servers.hold(allTables);
    try {
      // Bare "orders" must not resolve to public.orders while shop_app is still unread.
      var unreadBare = console.c.view(app, type("SELECT * FROM orders o JOIN ") + COMPLETE);
      var bare = options(unreadBare);
      assertFalse(bare.stream().anyMatch(o -> o.contains(" ON ")), bare.toString());

      // Qualified "public.orders" knows its own FK, and writes "public.customers" rather than bare
      // "customers" while shop_app is unread.
      var unreadQualified = console.c.view(
          app,
          "key Escape\nkey A control\nkey Delete\n"
              + type("SELECT * FROM public.orders o JOIN ")
              + COMPLETE);
      assertEquals(
          "public.customers c ON c.id = o.customer_id", options(unreadQualified).getFirst());

      // After ON with bare "customers", must not match public.customers while shop_app is unread.
      var unreadOn = console.c.view(
          app,
          "key Escape\nkey A control\nkey Delete\n"
              + type("SELECT * FROM public.orders o JOIN customers c ON ")
              + COMPLETE);
      var on = options(unreadOn);
      assertFalse(on.contains("c.id = o.customer_id"), on.toString());
    } finally {
      held.countDown();
    }
    // Once shop_app is read, bare "orders" resolves to public.orders (shop_app has no orders),
    // while public.customers stays schema-qualified because shop_app.customers shadows it.
    var readAfter = console.c.view(
        app,
        SETTLE
            + "key Escape\nkey A control\nkey Delete\n"
            + type("SELECT * FROM orders o JOIN ")
            + COMPLETE);
    assertEquals(
        "public.customers c ON c.id = o.customer_id", options(readAfter).getFirst());
  }
}
