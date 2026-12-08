package dev.hoori.db.core.sql;

import static dev.hoori.db.core.connection.Provider.MARIADB;
import static dev.hoori.db.core.connection.Provider.MYSQL;
import static dev.hoori.db.core.connection.Provider.POSTGRESQL;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.dialect.SyntaxDialect;
import dev.hoori.db.core.sql.Context.Asked;
import dev.hoori.db.core.sql.Context.Clause;
import dev.hoori.db.core.sql.Context.Reference;
import dev.hoori.db.core.sql.Context.Symbol;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import org.junit.jupiter.api.Test;

/** What a caret asks for, the tables of a statement, their order and how names are written. */
class ContextTest {

  /** The context at the "|" of the text, which is taken out. */
  static Context at(String text, Provider provider) {
    int caret = text.indexOf('|');
    return Context.at(text.replace("|", ""), provider, caret);
  }

  static Reference ref(String schema, String name, String alias) {
    return new Reference(schema, name, alias);
  }

  /** A derived table's reference, or a table's whose column alias list renames its columns. */
  static Reference derived(String name, String alias) {
    return new Reference(null, name, alias, true);
  }

  @Test
  void theTablesOfAStatementWithTheirSchemasAndAliases() {
    assertEquals(
        List.of(ref(null, "orders", "o"), ref("public", "customers", "c")),
        Context.tables(
            "SELECT * FROM orders o JOIN public.customers AS c ON c.id = o.customer_id",
            POSTGRESQL));
    // Quoted names keep their case; unquoted ones fold on PostgreSQL only.
    assertEquals(
        List.of(ref("Sales", "Order Items", "oi"), ref(null, "invoices", null)),
        Context.tables(
            "select * from \"Sales\".\"Order Items\" oi left join Invoices where 1 = 1",
            POSTGRESQL));
    assertEquals(
        List.of(ref("Shop", "Order Items", "OI"), ref(null, "Stock", null)),
        Context.tables("SELECT * FROM `Shop`.`Order Items` OI, Stock ORDER BY 1", MARIADB));
    // A list after FROM, UPDATE and INSERT, and none in strings or comments.
    assertEquals(
        List.of(ref(null, "a", "x"), ref(null, "b", null), ref(null, "c", "y")),
        Context.tables("SELECT 1 FROM a x, b, c AS y WHERE 'FROM d' -- FROM e", POSTGRESQL));
    assertEquals(
        List.of(ref(null, "items", null)), Context.tables("UPDATE items SET a = 1", MYSQL));
    assertEquals(
        List.of(ref(null, "items", null)),
        Context.tables("INSERT INTO items (a) VALUES (1)", MYSQL));
    assertEquals(List.of(), Context.tables("SELECT 1", POSTGRESQL));
    // A name still being written is none.
    assertEquals(List.of(), Context.tables("SELECT * FROM public.", POSTGRESQL));
    assertEquals(List.of(), at("SELECT * FROM public.|", POSTGRESQL).tables());
  }

  @Test
  void whatTheCaretAsksFor() {
    var columns = at("SELECT o.| FROM orders o", POSTGRESQL);
    assertEquals(Asked.MEMBER, columns.asked());
    assertEquals(List.of("o"), columns.path());
    assertEquals("", columns.typed());
    assertEquals(List.of(ref(null, "orders", "o")), columns.tables());
    var typed = at("SELECT O.cu| FROM orders o", POSTGRESQL);
    assertEquals(List.of("o"), typed.path());
    assertEquals("cu", typed.typed());
    assertEquals(List.of("public"), at("SELECT * FROM public.|", POSTGRESQL).path());
    assertEquals(
        List.of("Shop", "Order Items"),
        at("SELECT `Shop`.`Order Items`.na|", MYSQL).path());
    assertEquals(Asked.TABLE, at("SELECT * FROM ord|", POSTGRESQL).asked());
    assertEquals("ord", at("SELECT * FROM ord|", POSTGRESQL).typed());
    assertEquals(Asked.JOIN, at("SELECT * FROM orders JOIN |", POSTGRESQL).asked());
    assertEquals(Asked.ANY, at("SEL|", POSTGRESQL).asked());
    assertEquals(Asked.ANY, at("SELECT id, |", POSTGRESQL).asked());
    assertEquals(Asked.ANY, at("|", POSTGRESQL).asked());
    // In a string, a comment or a quoted name: nothing.
    assertEquals(Asked.NOTHING, at("SELECT 'o.|", POSTGRESQL).asked());
    assertEquals(Asked.NOTHING, at("SELECT 1 -- o.|", POSTGRESQL).asked());
    assertEquals(Asked.NOTHING, at("SELECT \"o|", POSTGRESQL).asked());
    assertEquals(Asked.NOTHING, at("SELECT \"o.|", MYSQL).asked());
    assertEquals(Asked.NOTHING, at("SELECT 1 # o.|", MARIADB).asked());
    assertEquals(Asked.NOTHING, at("SELECT $$ o.|", POSTGRESQL).asked());
    assertEquals(Asked.ANY, at("SELECT $$ o $$, |", POSTGRESQL).asked());
  }

  record Named(String name, boolean ofStatement) {}

  @Test
  void whatStartsWithTheTypedTextComesFirstThenTheStatementsColumns() {
    var candidates = List.of(
        new Named("ORDER", false),
        new Named("orders", false),
        new Named("order_id", true),
        new Named("customer_id", true),
        new Named("record", false),
        new Named("Ordinal", false),
        new Named("total", true));
    assertEquals(
        List.of("order_id", "ORDER", "orders", "Ordinal", "record"),
        Ranking.rank(candidates, Named::name, c -> c.ofStatement() ? 1 : 0, "ord").stream()
            .map(Named::name)
            .toList());
    assertEquals(
        List.of("customer_id", "order_id", "total", "ORDER", "orders", "Ordinal", "record"),
        Ranking.rank(candidates, Named::name, c -> c.ofStatement() ? 1 : 0, "").stream()
            .map(Named::name)
            .toList());
  }

  @Test
  void aNameIsQuotedWhereTheServerWouldNotTakeItAsItIs() {
    assertEquals("orders", Names.quoted("orders", POSTGRESQL));
    assertEquals("order_2", Names.quoted("order_2", POSTGRESQL));
    assertEquals("\"Orders\"", Names.quoted("Orders", POSTGRESQL));
    assertEquals("\"order\"", Names.quoted("order", POSTGRESQL));
    assertEquals("\"order items\"", Names.quoted("order items", POSTGRESQL));
    assertEquals("\"2fa\"", Names.quoted("2fa", POSTGRESQL));
    assertEquals("\"say \"\"hi\"\"\"", Names.quoted("say \"hi\"", POSTGRESQL));
    assertEquals("Orders", Names.quoted("Orders", MARIADB));
    assertEquals("`order`", Names.quoted("order", MARIADB));
    assertEquals("`Order`", Names.quoted("Order", MYSQL));
    assertEquals("`low-stock`", Names.quoted("low-stock", MYSQL));
    assertEquals("`a``b`", Names.quoted("a`b", MYSQL));
    assertEquals("`größe`", Names.quoted("größe", MYSQL));
  }

  @Test
  void anUnfinishedQuotedNameIsNoName() {
    assertEquals(Asked.NOTHING, at("SELECT * FROM \"|", POSTGRESQL).asked());
    assertEquals(Asked.NOTHING, at("SELECT * FROM `|", MYSQL).asked());
    var before = at("SELECT co| FROM \"", POSTGRESQL);
    assertEquals(Asked.ANY, before.asked());
    assertEquals("co", before.typed());
    assertEquals(List.of(), before.tables());
    assertEquals(Asked.ANY, at("SELECT co| FROM `", MARIADB).asked());
  }

  /**
   * Every prefix and many cuts of real statements, with every caret: nothing throws, what is typed
   * ends at the caret, and the part around it lies in the text.
   */
  @Test
  void whateverIsTypedNothingThrows() {
    var statements = List.of(
        "SELECT o.id, \"Order Items\".x FROM public.orders AS o JOIN \"a\"\"b\" ab ON ab.id = o.id",
        "SELECT E'it\\'s', $$ FROM $$, $tag$ x $tag$ /* a /* b */ c */ -- d\nFROM t",
        "WITH x AS (SELECT 1) SELECT * FROM x, (SELECT 2) y WHERE 'it''s' <> \"q\"",
        "SELECT `a``b`.c, 'it\\'s', \"str\" # c\nFROM `db`.`t` t /*! STRAIGHT_JOIN */ -- x",
        "UPDATE 𝒜bc SET \"𝒜\" = '😀' WHERE id IN (1, 2) RETURNING *",
        "INSERT INTO t (a) VALUES ($1, $2::text, U&'\\0041', B'01', X'1F')");
    var random = new Random(7);
    for (var provider : Provider.SQL) {
      for (var sql : statements) {
        var texts = new ArrayList<String>();
        for (int end = 0; end <= sql.length(); end++) {
          texts.add(sql.substring(0, end));
        }
        for (int k = 0; k < 200; k++) {
          int a = random.nextInt(sql.length() + 1);
          int b = random.nextInt(sql.length() + 1);
          texts.add(sql.substring(Math.min(a, b), Math.max(a, b)));
        }
        for (var text : texts) {
          Context.tables(text, provider);
          var split = Statements.of(text, provider);
          for (int caret = -1; caret <= text.length() + 1; caret++) {
            var before = text.substring(0, Math.clamp(caret, 0, text.length()));
            var typed = Context.at(text, provider, caret).typed();
            assertTrue(before.endsWith(typed), () -> provider + ": " + text);
            Context.symbol(text, provider, caret);
            var around = split.around(caret);
            assertTrue(
                0 <= around.start()
                    && around.start() <= around.end()
                    && around.end() <= text.length(),
                () -> provider + ": " + text);
          }
        }
      }
    }
  }

  @Test
  void ctesAndSubqueriesResolveInTheirOwnScope() {
    // A CTE shadows a real table of the same name and exposes its projected column.
    var cte = at("WITH orders AS (SELECT 1 AS cte_only) SELECT o.| FROM orders o", POSTGRESQL);
    assertEquals(Asked.MEMBER, cte.asked());
    assertEquals(List.of("o"), cte.path());
    assertEquals(List.of(ref(null, "orders", "o")), cte.tables());
    assertEquals(
        List.of(new Context.Virtual("orders", List.of("cte_only"), List.of(), false, true)),
        cte.virtuals());

    // An outer query ignores inner subquery aliases, while a subquery sees its own and outer
    // tables.
    var outer = at("SELECT o.| FROM orders o WHERE o.id IN (SELECT o.id FROM items o)", MYSQL);
    assertEquals(Asked.MEMBER, outer.asked());
    assertEquals(List.of(ref(null, "orders", "o")), outer.tables());

    var correlated = at(
        "SELECT * FROM orders o WHERE EXISTS (SELECT 1 FROM items i WHERE i.order_id = o.|)",
        POSTGRESQL);
    assertEquals(Asked.MEMBER, correlated.asked());
    assertEquals(List.of("o"), correlated.path());
    assertEquals(List.of(ref(null, "items", "i"), ref(null, "orders", "o")), correlated.tables());

    // Derived tables expose their projected aliases and wildcard sources.
    var derived =
        at("SELECT s.| FROM (SELECT id, sum(total) AS rev FROM orders GROUP BY id) s", POSTGRESQL);
    assertEquals(Asked.MEMBER, derived.asked());
    assertEquals(List.of("s"), derived.path());
    assertEquals(
        List.of(new Context.Virtual("s", List.of("id", "rev"), List.of(), true, true)),
        derived.virtuals());

    // CTEs with SELECT * retain wildcard references to their source tables.
    var wildcardCte = at(
        "WITH recent AS (SELECT * FROM orders WHERE total > 10) SELECT r.| FROM recent r",
        POSTGRESQL);
    assertEquals(
        List.of(new Context.Virtual(
            "recent", List.of(), List.of(ref(null, "orders", null)), false, true)),
        wildcardCte.virtuals());

    // Explicit CTE column lists override SELECT projection names.
    var explicitCols =
        at("WITH totals(cid, amt) AS (SELECT 1, 2) SELECT t.| FROM totals t", POSTGRESQL);
    assertEquals(
        List.of(new Context.Virtual("totals", List.of("cid", "amt"), List.of(), false, true)),
        explicitCols.virtuals());
  }

  @Test
  void starsAndNamesFindTheSourceTheyMean() {
    // A later CTE's star over an earlier CTE takes its columns, which shadows the table orders, in
    // the order of its list; a CTE's own name in its body is still the table.
    var later = at(
        "WITH orders AS (SELECT 1 AS cte_only), later AS (SELECT 2 AS extra, * FROM orders)"
            + " SELECT l.| FROM later l",
        POSTGRESQL);
    assertEquals(
        new Context.Virtual("later", List.of("extra", "cte_only"), List.of(), false, true),
        later.virtuals().getFirst());
    assertEquals(
        List.of(new Context.Virtual(
            "orders", List.of(), List.of(ref(null, "orders", null)), false, true)),
        at("WITH orders AS (SELECT * FROM orders) SELECT o.| FROM orders o", POSTGRESQL)
            .virtuals());
    // CTE names and a star's qualifier compare as the server compares them.
    assertEquals(
        List.of(ref(null, "orders", null)),
        at(
                "WITH \"Orders\" AS (SELECT 1 AS fake), x AS (SELECT * FROM orders)"
                    + " SELECT x.| FROM x",
                POSTGRESQL)
            .virtuals()
            .getFirst()
            .wildcards());
    assertEquals(
        List.of("fake"),
        at(
                "WITH Orders AS (SELECT 1 AS fake), x AS (SELECT * FROM orders) SELECT x.| FROM x",
                MYSQL)
            .virtuals()
            .getFirst()
            .columns());
    assertEquals(
        List.of(ref(null, "orders", "a")),
        at("WITH x AS (SELECT a.* FROM orders a, customers \"A\") SELECT x.| FROM x", POSTGRESQL)
            .virtuals()
            .getFirst()
            .wildcards());
    // A star twice over a CTE that does the same keeps each table once, not twice as many.
    var chain = new StringBuilder("WITH c0 AS (SELECT * FROM orders)");
    for (int i = 1; i <= 40; i++) {
      chain
          .append(", c")
          .append(i)
          .append(" AS (SELECT *, * FROM c")
          .append(i - 1)
          .append(')');
    }
    var last = at(chain + " SELECT c40.| FROM c40", POSTGRESQL).virtuals().getFirst();
    assertEquals(List.of(ref(null, "orders", null)), last.wildcards());
    assertEquals(false, last.ordered());
    // Only a UNION's first arm names its columns.
    assertEquals(
        List.of(new Context.Virtual("x", List.of(), List.of(ref(null, "a", null)), false, true)),
        at("WITH x AS (SELECT * FROM a UNION ALL SELECT * FROM b) SELECT x.| FROM x", POSTGRESQL)
            .virtuals());

    // A star over a join's merged columns, or a list with an item of no name or two of one name,
    // does not give the columns in their order.
    assertEquals(
        false,
        at(
                "WITH a(total, id) AS (SELECT 1, 2), b(id) AS (SELECT 2),"
                    + " x AS (SELECT * FROM a JOIN b USING (id)) SELECT x.| FROM x",
                POSTGRESQL)
            .virtuals()
            .getFirst()
            .ordered());
    var unnamed = at("WITH x AS (SELECT 1 + 1, 2 AS id) SELECT x.| FROM x", POSTGRESQL);
    assertEquals(
        new Context.Virtual("x", List.of("id"), List.of(), false, false),
        unnamed.virtuals().getFirst());
    // A CTE's body sees the CTEs of its own WITH first, and a recursive one its first arm's.
    assertEquals(
        List.of("new_id"),
        at(
                "WITH x(old_id) AS (SELECT 1), y AS (WITH x(new_id) AS (SELECT 2) SELECT * FROM x)"
                    + " SELECT y.| FROM y",
                POSTGRESQL)
            .virtuals()
            .getFirst()
            .columns());
    var recursive = at(
        "WITH RECURSIVE r AS (SELECT 1 AS n UNION ALL SELECT r.| + 1 FROM r) SELECT * FROM r",
        POSTGRESQL);
    assertEquals(
        List.of("n"),
        recursive.virtual(ref(null, "r", null), String::equals).orElseThrow().columns());

    // A bare star in a subquery, a CTE's body or an arm of a UNION takes the tables of its own
    // query alone.
    assertEquals(
        List.of(ref(null, "a", null)),
        at("WITH x AS (SELECT *| FROM a UNION ALL SELECT * FROM b) SELECT * FROM x", POSTGRESQL)
            .own());
    assertEquals(
        List.of(ref(null, "b", null)),
        at("SELECT * FROM a UNION SELECT *| FROM b", POSTGRESQL).own());
    var sub = at("SELECT * FROM orders o WHERE EXISTS (SELECT *| FROM items i)", POSTGRESQL);
    assertEquals(List.of(ref(null, "items", "i"), ref(null, "orders", "o")), sub.tables());
    assertEquals(List.of(ref(null, "items", "i")), sub.own());
    assertEquals(
        List.of(ref(null, "a", null)),
        at("WITH x AS (SELECT *| FROM a) SELECT * FROM x", POSTGRESQL).own());

    // A derived table is the source of its own FROM item alone, not of a table of its name.
    var derived = at("SELECT o.| FROM orders o, (SELECT 1 AS fake) orders", POSTGRESQL);
    assertEquals(Optional.empty(), derived.virtual(ref(null, "orders", "o"), String::equals));
    assertEquals(
        List.of("fake"),
        derived.virtual(derived("orders", null), String::equals).orElseThrow().columns());
    var cte = at("WITH orders AS (SELECT 1 AS c) SELECT o.| FROM orders o", POSTGRESQL);
    assertEquals(
        List.of("c"),
        cte.virtual(ref(null, "orders", "o"), String::equals).orElseThrow().columns());
    assertEquals(Optional.empty(), cte.virtual(ref("public", "orders", "o"), String::equals));

    // A nested CTE shadows an outer one of its name.
    var nested = at(
        "WITH x(outer_id) AS (SELECT 1) SELECT EXISTS (WITH x(inner_id) AS (SELECT 2)"
            + " SELECT x.| FROM x)",
        POSTGRESQL);
    assertEquals(
        List.of("inner_id"),
        nested.virtual(ref(null, "x", null), String::equals).orElseThrow().columns());

    // Keywords, plain tables and parenthesized IN lists still work.
    assertEquals(
        Asked.TABLE, at("WITH x AS (SELECT 1) SELECT * FROM ord|", POSTGRESQL).asked());
    assertEquals(
        Asked.ANY, at("SELECT * FROM t WHERE id IN (SELECT 1) OR|", POSTGRESQL).asked());
    assertEquals(
        Asked.MEMBER,
        at("SELECT o.| FROM orders o WHERE o.id IN (1, 2)", POSTGRESQL).asked());
  }

  @Test
  void aCallsAliasNamesItsListsColumns() {
    var call = at("SELECT g.| FROM generate_series(1, 3) AS g(n)", POSTGRESQL);
    assertEquals(List.of(derived("generate_series", "g")), call.tables());
    // The list names the first of the result's columns, which may have more.
    assertEquals(
        new Context.Virtual("g", List.of("n"), List.of(), true, false),
        call.virtual(call.tables().getFirst(), String::equals).orElseThrow());
    // Without a list, the alias still names the call's source, whose columns are not known.
    var bare = at("SELECT g.| FROM generate_series(1, 3) g", POSTGRESQL);
    assertEquals(List.of(derived("generate_series", "g")), bare.tables());
    assertEquals(
        List.of(),
        bare.virtual(bare.tables().getFirst(), String::equals).orElseThrow().columns());
    // Without an alias, the call's name names its source, no table of that name.
    var unaliased = at("SELECT generate_series.| FROM generate_series(1, 3)", POSTGRESQL);
    assertEquals(List.of(derived("generate_series", null)), unaliased.tables());
    assertTrue(unaliased.virtual(unaliased.tables().getFirst(), String::equals).isPresent());
    // A column definition list gives each column's name, not its type.
    assertEquals(
        List.of("id", "total"),
        at(
                "SELECT r.| FROM json_to_record('{}') AS r(id integer, total numeric(10, 2))",
                POSTGRESQL)
            .virtuals()
            .getFirst()
            .columns());
    // LATERAL before a call, and WITH ORDINALITY after it.
    var lateral =
        at("SELECT g.| FROM orders o, LATERAL generate_series(1, o.id) AS g(n)", POSTGRESQL);
    assertEquals(
        List.of(ref(null, "orders", "o"), derived("generate_series", "g")), lateral.tables());
    assertEquals(List.of("n"), lateral.virtuals().getFirst().columns());
    assertEquals(
        List.of("n", "pos"),
        at("SELECT g.| FROM generate_series(1, 3) WITH ORDINALITY AS g(n, pos)", POSTGRESQL)
            .virtuals()
            .getFirst()
            .columns());
  }

  @Test
  void aStarOverANestedDerivedTableTakesItsColumns() {
    var nested = at("WITH x AS (SELECT * FROM (SELECT 1 AS a) d) SELECT x.| FROM x", POSTGRESQL);
    assertEquals(
        new Context.Virtual("x", List.of("a"), List.of(), false, true),
        nested.virtuals().getFirst());
    // One over a renamed table takes the list's names and the table's columns after them.
    assertEquals(
        new Context.Virtual("x", List.of("n"), List.of(ref(null, "orders", null)), false, true, 1),
        at("WITH x AS (SELECT * FROM orders AS o(n)) SELECT x.| FROM x", POSTGRESQL)
            .virtuals()
            .getFirst());
    // A bare star over a subquery without an alias takes columns it cannot name.
    assertFalse(at(
            "WITH x AS (SELECT * FROM (SELECT 1 AS a) d CROSS JOIN (SELECT 2 AS b))"
                + " SELECT x.| FROM x",
            POSTGRESQL)
        .virtuals()
        .getFirst()
        .ordered());
    // So does one of the query itself, not one of a query within it.
    assertTrue(
        at("SELECT *| FROM orders CROSS JOIN (SELECT 2 AS b)", POSTGRESQL).unnamed());
    assertFalse(
        at("SELECT *| FROM orders CROSS JOIN (SELECT 2 AS b) d", POSTGRESQL).unnamed());
    assertFalse(at("SELECT * FROM (SELECT *| FROM orders) d CROSS JOIN (SELECT 2 AS b)", POSTGRESQL)
        .unnamed());
    // Also first in a parenthesized join, but not in another arm of a UNION.
    assertTrue(at(
            "SELECT *| FROM orders o CROSS JOIN (LATERAL (SELECT 2 AS b) JOIN orders i ON TRUE)",
            POSTGRESQL)
        .unnamed());
    assertFalse(
        at("SELECT *| FROM orders UNION ALL SELECT * FROM (SELECT * FROM orders)", POSTGRESQL)
            .unnamed());
    // A star beside other items keeps the first columns its source renames, in no order.
    assertEquals(
        new Context.Virtual(
            "x", List.of("k", "order_no"), List.of(ref(null, "orders", null)), false, false, 1),
        at("WITH x AS (SELECT 1 AS k, * FROM orders AS o(order_no)) SELECT x.| FROM x", POSTGRESQL)
            .virtuals()
            .getFirst());
    // So does one over a CTE that renames them.
    assertEquals(
        new Context.Virtual(
            "x", List.of("n", "k"), List.of(ref(null, "orders", null)), false, false, 1),
        at(
                "WITH base AS (SELECT * FROM orders AS r(n)), x AS (SELECT *, 1 AS k FROM base)"
                    + " SELECT x.| FROM x",
                POSTGRESQL)
            .virtuals()
            .getFirst());
  }

  @Test
  void aDerivedTableIsNoSourceWithinItsOwnBody() {
    var own = at("SELECT * FROM orders o CROSS JOIN LATERAL (SELECT i|d) AS v(id)", POSTGRESQL);
    assertEquals(List.of(ref(null, "orders", "o")), own.tables());
    assertTrue(own.virtuals().stream().noneMatch(v -> v.name().equals("v")));
    // Without LATERAL too, and one nested deeper still sees the others of the outer scope.
    var nested =
        at("SELECT * FROM (SELECT 1 AS a) d, (SELECT * FROM (SELECT d.|) x) v", POSTGRESQL);
    assertEquals(List.of(derived("d", null)), nested.tables());
    assertEquals(
        List.of("a"),
        nested.virtual(derived("d", null), String::equals).orElseThrow().columns());
    // A subquery that is no FROM item still sees the derived table around it.
    var where = at("SELECT * FROM (SELECT 1 AS a) d WHERE EXISTS (SELECT d.|)", POSTGRESQL);
    assertEquals(List.of(derived("d", null)), where.tables());
    // Parentheses around a join group are no body of their own: what is beside the group stays.
    var group = at(
        "SELECT * FROM (SELECT 1 AS id) v CROSS JOIN (orders o CROSS JOIN LATERAL (SELECT v.|) q)",
        POSTGRESQL);
    assertEquals(List.of(derived("v", null), ref(null, "orders", "o")), group.tables());
    // Only the caret's arm of the outer scope is read.
    var arm = at(
        "SELECT * FROM (SELECT 1 AS id) v, LATERAL (SELECT * FROM (SELECT 2 AS bogus) v"
            + " UNION ALL SELECT * FROM LATERAL (SELECT v.|id) v) q",
        POSTGRESQL);
    assertEquals(List.of(derived("v", null)), arm.tables());
    assertEquals(
        List.of("id"),
        arm.virtual(derived("v", null), String::equals).orElseThrow().columns());
    // A group of queries is the body too, and so is a VALUES list.
    var queries = at("SELECT * FROM ((SELECT 1 AS a) UNION (SELECT d.|)) d", POSTGRESQL);
    assertTrue(queries.tables().isEmpty(), queries.tables().toString());
    var values =
        at("SELECT * FROM orders o CROSS JOIN LATERAL (VALUES (i|d)) AS v(id)", POSTGRESQL);
    assertEquals(List.of(ref(null, "orders", "o")), values.tables());
  }

  @Test
  void aJoinGroupWithoutAnAliasNamesTablesOfItsScope() {
    for (var q : List.of(
        "SELECT * FROM customers o WHERE EXISTS (SELECT * FROM LATERAL (SELECT o.|id) q CROSS JOIN orders o)",
        "SELECT * FROM customers c WHERE EXISTS (SELECT 1 FROM orders c CROSS JOIN (categories ca JOIN order_items i ON i.order_id = c.|id))",
        "SELECT * FROM customers c WHERE EXISTS (SELECT 1 FROM orders c CROSS JOIN categories ca JOIN order_items i ON i.order_id = c.|id)",
        "SELECT 0 FROM orders o UNION ALL SELECT o.|id FROM customers o")) {
      var c = at(q, POSTGRESQL);
    }
    // Its first table, also to a subquery within or after the group.
    assertEquals(
        List.of(ref(null, "orders", "o"), ref(null, "items", "i")),
        at("SELECT o.| FROM (orders o CROSS JOIN items i)", POSTGRESQL).tables());
    assertEquals(
        List.of(ref(null, "orders", "o")),
        at("SELECT * FROM (orders o CROSS JOIN LATERAL (SELECT o.| AS n) q)", POSTGRESQL)
            .tables());
    assertEquals(
        List.of(ref(null, "orders", "o"), ref(null, "items", "i")),
        at("SELECT * FROM (orders o CROSS JOIN items i) WHERE EXISTS (SELECT o.|)", POSTGRESQL)
            .tables());
    // A derived table that opens the group gives its columns, also to a LATERAL beside it.
    var first = at("SELECT v.| FROM ((SELECT 1 AS id) v CROSS JOIN orders o)", POSTGRESQL);
    assertEquals(List.of(derived("v", null), ref(null, "orders", "o")), first.tables());
    assertEquals(
        List.of("id"),
        first.virtual(derived("v", null), String::equals).orElseThrow().columns());
    var lateral = at(
        "SELECT * FROM ((SELECT 1 AS id) v CROSS JOIN LATERAL (SELECT v.|id AS n) q) w",
        POSTGRESQL);
    assertEquals(
        List.of("id"),
        lateral.virtual(derived("v", null), String::equals).orElseThrow().columns());
    // An alias hides them outside its group alone, also one of a group around them.
    var inside =
        at("SELECT * FROM ((SELECT 1 AS id) v JOIN orders o ON o.id = v.|) AS w", POSTGRESQL);
    assertEquals(
        List.of("id"),
        inside.virtual(derived("v", null), String::equals).orElseThrow().columns());
    var hidden = at(
        "SELECT * FROM ((orders o CROSS JOIN items i) AS g CROSS JOIN users u) WHERE o.|",
        POSTGRESQL);
    assertFalse(
        hidden.tables().contains(ref(null, "orders", "o")), hidden.tables().toString());
    assertTrue(hidden.parenthesized().contains(ref(null, "orders", "o")));
    var nested = at(
        "SELECT o.| FROM (customers c JOIN (orders o JOIN items i ON true) ON true) AS g",
        POSTGRESQL);
    assertFalse(
        nested.tables().contains(ref(null, "orders", "o")), nested.tables().toString());
  }

  @Test
  void aValuesListInFromIsADerivedTableOfItsListsNames() {
    var sql = "SELECT orders.id FROM (VALUES (1, 'a')) AS orders(id, name)";
    var symbol = Context.symbol(sql, POSTGRESQL, sql.indexOf("id")).orElseThrow();
    assertEquals(List.of(derived("orders", null)), symbol.tables());
    assertEquals(
        List.of("id", "name"),
        symbol.virtual(symbol.tables().getFirst(), String::equals).orElseThrow().columns());
    // MySQL's VALUES lists its rows by ROW.
    var rows = at("SELECT t.| FROM (VALUES ROW(1, 2), ROW(3, 4)) AS t(a, b)", MYSQL);
    assertEquals(List.of(derived("t", null)), rows.tables());
    assertEquals(
        List.of("a", "b"),
        rows.virtual(rows.tables().getFirst(), String::equals).orElseThrow().columns());
    // An INSERT's VALUES is no derived table, nor is a column named values.
    assertEquals(
        List.of(ref(null, "orders", null)),
        Context.tables("INSERT INTO orders (id) VALUES (1)", POSTGRESQL));
    var column = at("INSERT INTO orders (values, |id) VALUES (1, 2)", POSTGRESQL);
    assertEquals(Clause.INSERT_COLUMNS, column.clause());
    assertTrue(column.usedColumns().contains("values"), column.usedColumns().toString());
    // A group that joins a parenthesized query to a table is a join, whose table is the scope's.
    for (var first : List.of("(VALUES (1)) AS v(n)", "(SELECT 1) AS v")) {
      var grouped = at("SELECT o.| FROM (" + first + " CROSS JOIN orders AS o)", POSTGRESQL);
      assertTrue(
          grouped.tables().contains(ref(null, "orders", "o")), grouped.tables().toString());
    }
    // A group of queries, or of one query with its order, is still a query.
    assertEquals(
        List.of(derived("d", null)),
        at("SELECT d.| FROM ((SELECT 1 AS a) UNION (SELECT 2)) d", POSTGRESQL).tables());
    assertEquals(
        List.of(derived("d", null)),
        at("SELECT d.| FROM ((VALUES (1)) ORDER BY 1) AS d(a)", POSTGRESQL).tables());
    assertEquals(
        List.of(derived("d", null)),
        at("SELECT d.| FROM ((SELECT id FROM orders) FOR UPDATE) d", POSTGRESQL).tables());
  }

  @Test
  void aValuesListNamesTheColumnsNoListNamesAsItsServerDoes() {
    // PostgreSQL's column1, column2…, the first of them renamed by an alias list.
    assertEquals(
        List.of("first", "column2"),
        columnsOf(at("SELECT v.| FROM (VALUES (1, f(2, 3)), (4, 5)) AS v(first)", POSTGRESQL)));
    assertEquals(
        List.of("column1", "column2"),
        columnsOf(at("SELECT v.| FROM (VALUES (1, 2)) AS v", POSTGRESQL)));
    assertEquals(
        List.of("column1"), columnsOf(at("WITH v AS (VALUES (1)) SELECT v.| FROM v", POSTGRESQL)));
    assertEquals(
        List.of("first", "column2"),
        columnsOf(at("WITH v(first) AS (VALUES (1, 2)) SELECT v.| FROM v", POSTGRESQL)));
    // A body whose columns are not known by their place leaves the list alone to name them.
    assertEquals(
        List.of("x", "y"),
        columnsOf(at("WITH c(x, y) AS (SELECT 1 + 1, 2 AS old) SELECT c.| FROM c", POSTGRESQL)));
    // A row's value that expands to several columns leaves them unknown.
    assertEquals(
        List.of(), columnsOf(at("SELECT v.| FROM (VALUES ((ROW(1, 2)).*)) AS v", POSTGRESQL)));
    // MySQL's column_0, column_1…
    assertEquals(
        List.of("column_0", "column_1"),
        columnsOf(at("SELECT t.| FROM (VALUES ROW(1, 2), ROW(3, 4)) AS t", MYSQL)));
    // MariaDB's first row's values as written, a string's without its quotes.
    assertEquals(
        List.of("1", "a'b", "1 + 2"),
        columnsOf(at("SELECT t.| FROM (VALUES (1, 'a''b', 1 + 2)) AS t", MARIADB)));
    // A string it names otherwise leaves them unknown: joined to another, escaped or prefixed.
    for (var value : List.of("'ab' /* c */ 'cd'", "'x\\'y'", "N'a'", "_utf8mb4'a'")) {
      assertEquals(
          List.of(),
          columnsOf(at("SELECT t.| FROM (VALUES (1, " + value + ")) AS t", MARIADB)),
          value);
    }
    // The standard leaves them to the server.
    var standard = Context.at(
        "SELECT v. FROM (VALUES (1, 2)) AS v(a)", SyntaxDialect.STANDARD, "SELECT v.".length());
    assertEquals(List.of("a"), columnsOf(standard));
  }

  private static List<String> columnsOf(Context context) {
    return context
        .virtual(context.tables().getFirst(), String::equals)
        .orElseThrow()
        .columns();
  }

  @Test
  void derivedSourcesAndColumnAliasListsGiveTheirOwnColumns() {
    // A derived table's alias is no source of a nested query's table of that name.
    var nested = at(
        "SELECT 1 FROM (SELECT 2 AS fake) orders WHERE EXISTS (SELECT orders.| FROM orders)",
        POSTGRESQL);
    assertEquals(List.of(ref(null, "orders", null), derived("orders", null)), nested.tables());
    assertEquals(Optional.empty(), nested.virtual(nested.tables().getFirst(), String::equals));
    assertEquals(
        List.of("fake"),
        nested.virtual(nested.tables().getLast(), String::equals).orElseThrow().columns());
    // A derived table's star takes a CTE of the name the body reads, as the server does.
    var lateral = at(
        "WITH orders AS (SELECT 1 AS n) SELECT d.| FROM LATERAL (SELECT * FROM orders) d",
        POSTGRESQL);
    assertEquals(
        new Context.Virtual("d", List.of("n"), List.of(), true, true),
        lateral.virtual(derived("d", null), String::equals).orElseThrow());
    // A column alias list renames a table's first columns: its names, then the table's after as
    // many; an INSERT's list names the columns it fills.
    var renamed = at("SELECT o.| FROM orders AS o(order_no)", POSTGRESQL);
    assertEquals(List.of(derived("orders", "o")), renamed.tables());
    assertEquals(
        new Context.Virtual(
            "o", List.of("order_no"), List.of(ref(null, "orders", null)), true, true, 1),
        renamed.virtual(renamed.tables().getFirst(), String::equals).orElseThrow());
    var insert = at("INSERT INTO orders AS o (id) VALUES (1) RETURNING o.|", POSTGRESQL);
    assertEquals(List.of(ref(null, "orders", "o")), insert.tables());
    assertEquals(List.of(), insert.virtuals());
    var overriding =
        at("INSERT INTO orders (id) OVERRIDING SYSTEM VALUE VALUES (1) RETURNING |", POSTGRESQL);
    assertEquals(List.of(ref(null, "orders", null)), overriding.tables());
    assertEquals(List.of(), overriding.virtuals());
    // A list over a CTE whose columns are known renames them in order.
    var cte = at(
        "WITH orders AS (SELECT 1 AS id, 2 AS total) SELECT o.| FROM orders AS o(order_no)",
        POSTGRESQL);
    assertEquals(
        new Context.Virtual("o", List.of("order_no", "total"), List.of(), true, true),
        cte.virtual(cte.tables().getFirst(), String::equals).orElseThrow());
    // A derived table's list renames its first columns and keeps the rest.
    assertEquals(
        new Context.Virtual("d", List.of("x", "b"), List.of(), true, true),
        at("SELECT d.| FROM (SELECT 1 AS a, 2 AS b) d(x)", POSTGRESQL)
            .virtuals()
            .getFirst());
    assertEquals(
        new Context.Virtual("d", List.of("x", "tail"), List.of(), true, false),
        at("SELECT d.| FROM (SELECT 1 + 1, 2 AS tail) d(x)", POSTGRESQL)
            .virtuals()
            .getFirst());
    assertEquals(
        new Context.Virtual("d", List.of("x"), List.of(ref(null, "orders", null)), true, true, 1),
        at("SELECT d.| FROM (SELECT * FROM orders) d(x)", POSTGRESQL).virtuals().getFirst());
    // A star over nothing the body names keeps no order.
    assertFalse(
        at("SELECT d.| FROM (SELECT 1 AS a, 2 AS b) o, LATERAL (SELECT o.*) d(x)", POSTGRESQL)
            .virtual(derived("d", null), String::equals)
            .orElseThrow()
            .ordered());
    // The caret's arm finds its own source of an alias another arm also has.
    var arms = at(
        "WITH base AS (SELECT 2 AS id) SELECT * FROM (SELECT 1 AS bogus) AS d"
            + " UNION ALL SELECT d.| FROM base AS d(id)",
        POSTGRESQL);
    assertEquals(
        List.of("id"),
        arms.virtual(arms.own().getFirst(), String::equals).orElseThrow().columns());
    // A star over a CTE behind a column alias list takes the CTE's columns.
    assertEquals(
        List.of("id", "total"),
        at(
                "WITH a AS (SELECT 1 AS id, 2 AS total), b AS (SELECT r.* FROM a AS r(id))"
                    + " SELECT b.| FROM b",
                POSTGRESQL)
            .virtuals()
            .getFirst()
            .columns());
  }

  @Test
  void activeClauseAndInsertColumnsAreTracked() {
    assertEquals(Context.Clause.SELECT, at("SELECT | FROM orders", POSTGRESQL).clause());
    assertEquals(Context.Clause.FROM, at("SELECT * FROM |", POSTGRESQL).clause());
    assertEquals(
        Context.Clause.WHERE, at("SELECT * FROM orders WHERE |", POSTGRESQL).clause());
    assertEquals(
        Context.Clause.GROUP_BY,
        at("SELECT * FROM orders GROUP BY |", POSTGRESQL).clause());
    assertEquals(
        Context.Clause.HAVING,
        at("SELECT customer_id FROM orders GROUP BY customer_id HAVING |", POSTGRESQL)
            .clause());
    assertEquals(
        Context.Clause.ORDER_BY,
        at("SELECT * FROM orders ORDER BY id |", POSTGRESQL).clause());
    assertEquals(Context.Clause.SET, at("UPDATE orders SET |", POSTGRESQL).clause());

    var insert = at("INSERT INTO orders (customer_id, |) VALUES (1, 2)", POSTGRESQL);
    assertEquals(Context.Clause.INSERT_COLUMNS, insert.clause());
    assertEquals(java.util.Set.of("customer_id"), insert.usedColumns());
    assertEquals(
        Context.Clause.SELECT,
        at("INSERT INTO archive SELECT coalesce(|) FROM orders", POSTGRESQL).clause());
  }

  @Test
  void aColumnStaysBareWhereSqlTakesNoTableBeforeIt() {
    var join = "SELECT * FROM orders o JOIN customers c USING (";
    assertTrue(at(join + "|", POSTGRESQL).bare());
    assertTrue(at(join + "id, |)", MYSQL).bare());
    assertTrue(at("INSERT INTO t SELECT * FROM a JOIN b ON a.id = b.id ON CONFLICT (|", POSTGRESQL)
        .bare());
    // UPDATE's SET names a column of its table bare, but its values may name a table.
    var update = "UPDATE orders o SET %s FROM customers c";
    assertTrue(at(update.formatted("|"), POSTGRESQL).bare());
    assertTrue(at(update.formatted("total = 1, |"), POSTGRESQL).bare());
    assertTrue(at(update.formatted("(total, |) = (1, 2)"), POSTGRESQL).bare());
    assertFalse(at(update.formatted("total = |"), POSTGRESQL).bare());
    assertFalse(at(update.formatted("total = coalesce(|, 0)"), POSTGRESQL).bare());
    assertFalse(at(update.formatted("(total, note) = (|"), POSTGRESQL).bare());
    assertFalse(at(update.formatted("totals[|] = 1"), POSTGRESQL).bare());
    assertFalse(at("UPDATE orders SET total = 1 RETURNING id, |", POSTGRESQL).bare());
    // MySQL's UPDATE of a join tells its tables apart in SET.
    assertFalse(at("UPDATE orders o JOIN customers c ON c.id = o.customer_id SET |", MYSQL)
        .bare());
    assertFalse(at("SELECT | FROM orders o JOIN customers c", POSTGRESQL).bare());
    assertFalse(at("SELECT * FROM orders o JOIN customers c ON (|", POSTGRESQL).bare());
    assertFalse(at("SELECT * FROM orders o JOIN customers c USING (id) WHERE |", POSTGRESQL)
        .bare());
    // A set operation sorts by the names of its result.
    var union = "SELECT id FROM orders o UNION ALL SELECT id FROM customers c ORDER BY |";
    assertTrue(at(union, POSTGRESQL).bare());
    assertTrue(at(union, MYSQL).bare());
    assertFalse(
        at("SELECT id FROM orders o JOIN customers c ORDER BY |", POSTGRESQL).bare());
    assertFalse(at(
            "SELECT * FROM (SELECT id FROM a UNION SELECT id FROM b) x JOIN c ORDER BY |",
            POSTGRESQL)
        .bare());
  }

  @Test
  void aNameOfManyLikeWordStartsIsRejectedQuickly() {
    var name = "a_".repeat(27) + "z";
    long began = System.nanoTime();
    assertFalse(Ranking.boundaryMatch(name, "a".repeat(13) + "b"));
    assertTrue(System.nanoTime() - began < 1_000_000_000L, "took too long");
  }

  @Test
  void wordBoundaryAcronymMatchingFindsSnakeCaseAndCamelCaseNames() {
    var candidates = List.of(
        new Named("customer_id", true),
        new Named("order_items", false),
        new Named("placed_at", true),
        new Named("createdAt", true),
        new Named("total", true));
    assertEquals(
        List.of("customer_id"),
        Ranking.rank(candidates, Named::name, c -> c.ofStatement() ? 1 : 0, "cid").stream()
            .map(Named::name)
            .toList());
    assertEquals(
        List.of("order_items"),
        Ranking.rank(candidates, Named::name, c -> c.ofStatement() ? 1 : 0, "oi").stream()
            .map(Named::name)
            .toList());
    assertEquals(
        List.of("placed_at"),
        Ranking.rank(candidates, Named::name, c -> c.ofStatement() ? 1 : 0, "pat").stream()
            .map(Named::name)
            .toList());
    assertEquals(
        List.of("createdAt"),
        Ranking.rank(candidates, Named::name, c -> c.ofStatement() ? 1 : 0, "cA").stream()
            .map(Named::name)
            .toList());
  }

  @Test
  void aCommentOrAStringGetsNoCompletionsWhereverItStands() {
    assertEquals(Asked.NOTHING, at("-- se|", POSTGRESQL).asked());
    assertEquals(Asked.NOTHING, at("SELECT 1 -- se|", POSTGRESQL).asked());
    assertEquals(Asked.NOTHING, at("SELECT 1 -- se|\nFROM t", POSTGRESQL).asked());
    assertEquals(Asked.NOTHING, at("# se|", MARIADB).asked());
    assertEquals(Asked.NOTHING, at("/* se|", MYSQL).asked());
    assertEquals(Asked.NOTHING, at("SELECT 'se|'", POSTGRESQL).asked());
    assertEquals(Asked.ANY, at("SELECT 1 /* x */ se|", POSTGRESQL).asked());
    assertEquals(Asked.ANY, at("-- x\nse|", POSTGRESQL).asked());
    assertEquals(Asked.ANY, at("SELECT 'x' |", POSTGRESQL).asked());
  }

  @Test
  void postgresqlsNestedCommentsEscapedStringsAndDollarQuotes() {
    var nested = at("SELECT /* a /* b */ FROM x */ o.| FROM orders o", POSTGRESQL);
    assertEquals(Asked.MEMBER, nested.asked());
    assertEquals(List.of(ref(null, "orders", "o")), nested.tables());
    var escaped = at("SELECT E'it\\'s FROM x', o.| FROM orders o", POSTGRESQL);
    assertEquals(Asked.MEMBER, escaped.asked());
    assertEquals(List.of(ref(null, "orders", "o")), escaped.tables());
    var dollar = at("SELECT $q$ FROM x $q$, o.| FROM orders o", POSTGRESQL);
    assertEquals(List.of(ref(null, "orders", "o")), dollar.tables());
    // On MariaDB "/* a /* b */" is a comment that ends at the first "*/".
    assertEquals(
        List.of(ref(null, "x", null), ref(null, "orders", "o")),
        Context.tables("SELECT /* a /* b */ 1 FROM x */ FROM orders o", MARIADB));
  }

  @Test
  void theColumnsOfTheStatementComeBeforeTheRestAlsoWhereTheyDoNotStartWithTheText() {
    var candidates = List.of(
        new Named("paid", false),
        new Named("customer_id", true),
        new Named("idle", false),
        new Named("id", true),
        new Named("void", false));
    assertEquals(
        List.of("id", "idle", "customer_id", "paid", "void"),
        Ranking.rank(candidates, Named::name, c -> c.ofStatement() ? 1 : 0, "id").stream()
            .map(Named::name)
            .toList());
  }

  /** The symbol at the "|" of the text, which is taken out. */
  static Optional<Symbol> symbolAt(String text, Provider provider) {
    int offset = text.indexOf('|');
    return Context.symbol(text.replace("|", ""), provider, offset);
  }

  @Test
  void symbolFindsIdentifiersWithQualifiersAndTableReferences() {
    var col = symbolAt("SELECT o.to|tal FROM public.orders o", POSTGRESQL).orElseThrow();
    assertEquals(List.of("o"), col.path());
    assertEquals("total", col.name());
    assertEquals(false, col.table());
    assertEquals(false, col.qualifier());
    assertEquals(List.of(ref("public", "orders", "o")), col.tables());

    var alias = symbolAt("SELECT |o.total FROM public.orders o", POSTGRESQL).orElseThrow();
    assertEquals(List.of(), alias.path());
    assertEquals("o", alias.name());
    assertEquals(true, alias.qualifier());

    var schema = symbolAt("SELECT o.total FROM pub|lic.orders o", POSTGRESQL).orElseThrow();
    assertEquals("public", schema.name());
    assertEquals(true, schema.qualifier());
    assertEquals(false, schema.table());

    var table = symbolAt("SELECT o.total FROM public.ord|ers o", POSTGRESQL).orElseThrow();
    assertEquals(List.of("public"), table.path());
    assertEquals("orders", table.name());
    assertEquals(true, table.table());
    assertEquals(false, table.qualifier());
  }

  @Test
  void theFromOfIsDistinctFromNamesNoTable() {
    var column = symbolAt(
            "SELECT o.total IS DISTINCT FROM o.custo|mer_id FROM orders o", POSTGRESQL)
        .orElseThrow();
    assertEquals(false, column.table());
    assertEquals(List.of(ref(null, "orders", "o")), column.tables());
    var not = symbolAt("SELECT a IS NOT DISTINCT FROM o.b|c FROM orders o", POSTGRESQL);
    assertEquals(false, not.orElseThrow().table());
    // A column labeled distinct is followed by a FROM that names tables.
    assertEquals(
        List.of(ref(null, "orders", "o")),
        Context.tables("SELECT o.total AS distinct FROM orders o", POSTGRESQL));
    assertEquals(
        List.of(ref(null, "orders", "o")),
        at("SELECT o.total AS distinct FROM orders o WHERE o.|", POSTGRESQL).tables());
  }

  @Test
  void theFromOfACallNamesNoTable() {
    var orders = List.of(ref(null, "orders", "o"));
    // Completion asks for a column there, closed or still being typed.
    var closed = at("SELECT EXTRACT(YEAR FROM |) FROM orders o", POSTGRESQL);
    assertEquals(Asked.ANY, closed.asked());
    assertEquals(orders, closed.tables());
    assertEquals(Asked.ANY, at("SELECT EXTRACT(YEAR FROM |", POSTGRESQL).asked());
    var typed = at("SELECT EXTRACT(YEAR FROM o.cr| FROM orders o", POSTGRESQL);
    assertEquals(Asked.MEMBER, typed.asked());
    assertEquals(orders, typed.tables());
    assertEquals(orders, at("SELECT TRIM(BOTH FROM | FROM orders o", POSTGRESQL).tables());
    // A call typed before the statement's FROM ends at the caret, so that FROM names a table.
    var trim = at("SELECT TRIM(o.| FROM orders o", POSTGRESQL);
    assertEquals(Asked.MEMBER, trim.asked());
    assertEquals(orders, trim.tables());
    assertEquals(orders, at("SELECT SUBSTRING(o.name, o.| FROM orders o", MYSQL).tables());
    assertEquals(orders, at("SELECT lower(TRIM(o.na| FROM orders o", POSTGRESQL).tables());
    assertEquals(
        Asked.TABLE, at("SELECT EXTRACT(YEAR FROM d) FROM |", POSTGRESQL).asked());
    // Each call that takes one, of any provider.
    assertEquals(
        orders,
        Context.tables(
            "SELECT EXTRACT(YEAR FROM created_at), SUBSTRING(name FROM 2 FOR 3),"
                + " TRIM(BOTH 'x' FROM name), TRIM(FROM name),"
                + " OVERLAY(name PLACING 'x' FROM 2),"
                + " TRIM(CASE WHEN a IS DISTINCT FROM b THEN 'x' END FROM name) FROM orders o"
                + " WHERE pg_catalog.extract(MONTH FROM created_at) = 1",
            POSTGRESQL));
    assertEquals(
        orders,
        Context.tables(
            "SELECT SUBSTR(name FROM 2), MID(name FROM 2), TRIM_ORACLE(BOTH FROM name)"
                + " FROM orders o",
            MARIADB));
    // Quick documentation and Ctrl+B take the name for a column, and the field for no name, so
    // that no table named so shows.
    assertEquals(
        Optional.empty(),
        symbolAt("SELECT EXTRACT(YE|AR FROM created_at) FROM orders", POSTGRESQL));
    assertEquals(
        Optional.empty(),
        symbolAt("SELECT EXTRACT(\"ye|ar\" FROM created_at) FROM orders", POSTGRESQL));
    // PostgreSQL's function extract(text, timestamp) takes a column of text as its field.
    assertEquals(
        "year",
        symbolAt("SELECT pg_catalog.extract(ye|ar, created_at) FROM orders", POSTGRESQL)
            .orElseThrow()
            .name());
    assertEquals(
        "year", symbolAt("SELECT ye|ar FROM t", POSTGRESQL).orElseThrow().name());
    assertEquals(
        "year",
        symbolAt("SELECT extract_part(ye|ar) FROM t", POSTGRESQL).orElseThrow().name());
    var column = symbolAt("SELECT EXTRACT(YEAR FROM created|_at) FROM orders o", POSTGRESQL)
        .orElseThrow();
    assertEquals(false, column.table());
    assertEquals(orders, column.tables());
    assertEquals(
        false,
        symbolAt("SELECT * FROM orders WHERE SUBSTRING(na|me FROM 2) = 'x'", MYSQL)
            .orElseThrow()
            .table());
  }

  @Test
  void theFromFirstOfNthValueNamesNoTable() {
    var orders = List.of(ref(null, "orders", "o"));
    assertEquals(
        orders,
        Context.tables(
            "SELECT NTH_VALUE(total, 2) FROM FIRST OVER w FROM orders o WINDOW w AS (ORDER BY id)",
            MYSQL));
    assertEquals(
        orders,
        Context.tables(
            "SELECT nth_value(total, 2) FROM LAST IGNORE NULLS OVER (ORDER BY id) FROM orders o",
            POSTGRESQL));
    // Completion offers no table after it, nor takes FIRST for one, and the clause stays SELECT.
    assertEquals(Asked.ANY, at("SELECT NTH_VALUE(total, 2) FROM |", MYSQL).asked());
    var after = at("SELECT NTH_VALUE(o.total, 2) FROM FIRST OVER w FROM orders o WHERE o.|", MYSQL);
    assertEquals(orders, after.tables());
    assertEquals(
        Clause.SELECT, at("SELECT NTH_VALUE(total, 2) FROM FIRST|", MYSQL).clause());
    assertEquals(
        Asked.TABLE,
        at("SELECT NTH_VALUE(total, 2) FROM FIRST OVER w FROM |", MYSQL).asked());
    // Nor does it end the SELECT list, whose aliases ORDER BY and a CTE's columns take.
    assertEquals(
        List.of("second_total", "n"),
        at(
                "SELECT NTH_VALUE(total, 2) FROM FIRST OVER (ORDER BY id) AS second_total,"
                    + " id AS n FROM orders ORDER BY |",
                MYSQL)
            .selectAliases());
    assertEquals(
        List.of(new Context.Virtual("x", List.of("second_total"), List.of(), false, true)),
        at(
                "WITH x AS (SELECT NTH_VALUE(total, 2) FROM FIRST OVER (ORDER BY id) AS"
                    + " second_total FROM orders) SELECT * FROM x WHERE |",
                MYSQL)
            .virtuals());
    assertEquals(
        List.of("changed"),
        at("SELECT a IS DISTINCT FROM b AS changed FROM t ORDER BY |", POSTGRESQL)
            .selectAliases());
    // Quick documentation and Ctrl+B take FIRST for no name, so that no table named so shows.
    assertEquals(
        Optional.empty(),
        symbolAt("SELECT NTH_VALUE(total, 2) FROM FI|RST OVER w FROM orders", MYSQL));
    // A table named first or last after an ordinary FROM, also one after a call or a window.
    assertEquals(
        List.of(ref(null, "first", null)), Context.tables("SELECT count(*) FROM first", MYSQL));
    assertEquals(
        List.of(ref(null, "last", "l")), Context.tables("SELECT max(a) FROM `last` l", MARIADB));
    assertEquals(
        List.of(ref(null, "first", null)),
        Context.tables("SELECT NTH_VALUE(a, 2) OVER (ORDER BY id) FROM first", MYSQL));
    assertEquals(Asked.TABLE, at("SELECT count(*) FROM |", MYSQL).asked());
    assertEquals(
        true, symbolAt("SELECT count(*) FROM fi|rst", MYSQL).orElseThrow().table());
    // A stored function of a schema's named nth_value is an ordinary call.
    assertEquals(
        List.of(ref(null, "first", null)),
        Context.tables("SELECT app.nth_value(1, 2) FROM first", MYSQL));
    assertEquals(
        true,
        symbolAt("SELECT app.nth_value(1, 2) FROM fi|rst", MYSQL).orElseThrow().table());
  }

  @Test
  void aFromInParenthesesThatAreNoSuchCallNamesATable() {
    // A query within a call's arguments, or around the call, names its tables.
    assertEquals(
        true,
        symbolAt("SELECT SUBSTRING((SELECT name FROM custo|mers) FROM 2)", POSTGRESQL)
            .orElseThrow()
            .table());
    assertEquals(
        true,
        symbolAt("SELECT EXTRACT(YEAR FROM (SELECT max(d) FROM ite|ms))", POSTGRESQL)
            .orElseThrow()
            .table());
    assertEquals(
        List.of(ref(null, "items", "i"), ref(null, "orders", "o")),
        at("SELECT (SELECT EXTRACT(YEAR FROM i.|) FROM items i) FROM orders o", POSTGRESQL)
            .tables());
    // Subqueries after IN and EXISTS, derived tables, CTEs and INSERT … SELECT.
    assertEquals(
        true,
        symbolAt("SELECT * FROM orders WHERE id IN (SELECT order_id FROM ite|ms)", POSTGRESQL)
            .orElseThrow()
            .table());
    assertEquals(
        Asked.TABLE,
        at("SELECT * FROM orders o WHERE EXISTS (SELECT 1 FROM |)", POSTGRESQL).asked());
    assertEquals(
        List.of(ref(null, "items", "i")),
        at("SELECT * FROM (SELECT * FROM items i WHERE i.|) d", POSTGRESQL).tables());
    assertEquals(
        List.of(ref(null, "items", null)),
        at("WITH x AS (SELECT * FROM items WHERE |) SELECT * FROM x", POSTGRESQL)
            .tables());
    assertEquals(
        true,
        symbolAt("INSERT INTO items (SELECT * FROM ord|ers)", POSTGRESQL)
            .orElseThrow()
            .table());
    assertEquals(
        Asked.TABLE, at("WITH d AS (DELETE FROM |) SELECT * FROM d", POSTGRESQL).asked());
    // A table named as such a call.
    assertEquals(
        true,
        symbolAt("INSERT INTO substr (SELECT * FROM ord|ers)", POSTGRESQL)
            .orElseThrow()
            .table());
    assertEquals(
        Asked.TABLE, at("INSERT INTO trim (SELECT * FROM |", POSTGRESQL).asked());
  }

  @Test
  void symbolReadsListsQuotedNamesAndNothingOutsideAName() {
    // Second table in a comma-separated FROM list is also in table position.
    var second = symbolAt("SELECT id FROM orders, cust|omers", POSTGRESQL).orElseThrow();
    assertEquals("customers", second.name());
    assertEquals(true, second.table());

    // Quoted identifiers keep their case and mark quoted=true.
    var quoted =
        symbolAt("SELECT * FROM \"Sales\".\"Order |Items\"", POSTGRESQL).orElseThrow();
    assertEquals(List.of("Sales"), quoted.path());
    assertEquals("Order Items", quoted.name());
    assertEquals(true, quoted.quoted());
    assertEquals(true, quoted.table());

    // MariaDB backtick-quoted identifiers.
    var maria =
        symbolAt("SELECT `i`.`sk|u` FROM `inventory`.`items` i", MARIADB).orElseThrow();
    assertEquals(List.of("i"), maria.path());
    assertEquals("sku", maria.name());
    assertEquals(true, maria.quoted());

    // Comments, strings, numbers, punctuation and whitespace give empty.
    assertTrue(symbolAt("SELECT 1 -- ord|ers", POSTGRESQL).isEmpty());
    assertTrue(symbolAt("SELECT 'ord|ers'", POSTGRESQL).isEmpty());
    assertTrue(symbolAt("SELECT 1|23 FROM orders", POSTGRESQL).isEmpty());
    assertTrue(symbolAt("SELECT | FROM orders", POSTGRESQL).isEmpty());
    assertTrue(symbolAt("SELECT o|.total FROM orders o", POSTGRESQL).isEmpty());
  }

  @Test
  void joinSlotDistinguishesConditionalJoinsFromCrossNaturalAndOtherTableSlots() {
    // Conditional joins ask for JOIN.
    for (var join : List.of(
        "JOIN",
        "INNER JOIN",
        "LEFT JOIN",
        "LEFT OUTER JOIN",
        "RIGHT JOIN",
        "RIGHT OUTER JOIN",
        "FULL JOIN",
        "FULL OUTER JOIN")) {
      var ctx = at("SELECT * FROM orders o " + join + " |", POSTGRESQL);
      assertEquals(Asked.JOIN, ctx.asked(), join);
      assertEquals(1, ctx.left().size(), join);
      assertEquals(List.of(ref(null, "orders", "o")), ctx.tables(), join);
    }
    // Typing in a JOIN slot is not one of the tables to the left.
    var typing = at("SELECT * FROM orders o JOIN cu|", POSTGRESQL);
    assertEquals(Asked.JOIN, typing.asked());
    assertEquals("cu", typing.typed());
    assertEquals(1, typing.left().size());
    assertEquals(List.of(ref(null, "orders", "o")), typing.left());

    // Tables after the caret are not to the left.
    var middle =
        at("SELECT * FROM orders o JOIN | JOIN customers c ON c.id = o.customer_id", POSTGRESQL);
    assertEquals(Asked.JOIN, middle.asked());
    assertEquals(1, middle.left().size());
    assertEquals(List.of(ref(null, "orders", "o")), middle.left());

    // CROSS JOIN, NATURAL […] JOIN, FROM, INTO and UPDATE stay TABLE.
    for (var sql : List.of(
        "SELECT * FROM |",
        "INSERT INTO |",
        "UPDATE |",
        "SELECT * FROM orders o CROSS JOIN |",
        "SELECT * FROM orders o CROSS JOIN cu|",
        "SELECT * FROM orders o NATURAL JOIN |",
        "SELECT * FROM orders o NATURAL INNER JOIN |",
        "SELECT * FROM orders o NATURAL LEFT JOIN |",
        "SELECT * FROM orders o NATURAL LEFT OUTER JOIN |",
        "SELECT * FROM orders o NATURAL RIGHT JOIN |",
        "SELECT * FROM orders o NATURAL RIGHT OUTER JOIN |",
        "SELECT * FROM orders o NATURAL FULL JOIN |",
        "SELECT * FROM orders o NATURAL FULL OUTER JOIN |")) {
      assertEquals(Asked.TABLE, at(sql, POSTGRESQL).asked(), sql);
    }

    // Schema-qualified typing after JOIN still asks for MEMBER.
    var qualified = at("SELECT * FROM orders o JOIN public.cu|", POSTGRESQL);
    assertEquals(Asked.MEMBER, qualified.asked());
    assertEquals(List.of("public"), qualified.path());
    assertEquals(1, qualified.left().size());
  }

  @Test
  void onSlotMatchesOnlyRightAfterTheOnOfAConditionalJoin() {
    var aliased = at("SELECT * FROM orders o JOIN customers c ON |", POSTGRESQL);
    assertEquals(Asked.ON, aliased.asked());
    assertEquals(2, aliased.left().size());
    assertEquals(List.of(ref(null, "orders", "o"), ref(null, "customers", "c")), aliased.tables());

    var typed = at("SELECT * FROM orders o JOIN customers c ON c|", POSTGRESQL);
    assertEquals(Asked.ON, typed.asked());
    assertEquals("c", typed.typed());
    assertEquals(2, typed.left().size());

    var unaliased = at("SELECT * FROM orders LEFT OUTER JOIN public.customers ON |", POSTGRESQL);
    assertEquals(Asked.ON, unaliased.asked());
    assertEquals(2, unaliased.left().size());

    var withAs = at("SELECT * FROM orders o JOIN public.customers AS c ON |", POSTGRESQL);
    assertEquals(Asked.ON, withAs.asked());
    assertEquals(2, withAs.left().size());

    var chained = at(
        "SELECT * FROM orders o JOIN customers c ON c.id = o.customer_id"
            + " JOIN order_items oi ON |",
        POSTGRESQL);
    assertEquals(Asked.ON, chained.asked());
    assertEquals(3, chained.left().size());

    // A later JOIN after the caret is not to the left.
    var beforeLater = at(
        "SELECT * FROM orders o JOIN customers c ON | JOIN order_items oi ON oi.order_id = o.id",
        POSTGRESQL);
    assertEquals(Asked.ON, beforeLater.asked());
    assertEquals(2, beforeLater.left().size());
    assertEquals(
        List.of(ref(null, "orders", "o"), ref(null, "customers", "c")), beforeLater.left());

    // Dot after ON asks for MEMBER, not ON.
    assertEquals(
        Asked.MEMBER,
        at("SELECT * FROM orders o JOIN customers c ON c.|", POSTGRESQL).asked());

    // Anything else after ON or non-join ON asks for ANY.
    for (var sql : List.of(
        "SELECT * FROM orders o JOIN customers c ON|",
        "SELECT * FROM orders o JOIN customers c ON c.id = |",
        "SELECT * FROM orders o JOIN customers c ON c.id = o.customer_id AND |",
        "SELECT * FROM orders o JOIN customers c ON |TRUE",
        "SELECT * FROM orders o JOIN customers c ON | LEFT(o.code, 1) = 'A'",
        "SELECT * FROM orders o CROSS JOIN customers c ON |",
        "SELECT * FROM orders o NATURAL JOIN customers c ON |",
        "SELECT * FROM orders o ON |",
        "CREATE INDEX idx ON |",
        "INSERT INTO orders (id) VALUES (1) ON |")) {
      assertEquals(Asked.ANY, at(sql, POSTGRESQL).asked(), sql);
    }
  }

  @Test
  void aJoinOrOnThatHasItsConditionAlreadyAsksForNoNewOne() {
    for (var sql : List.of(
        "SELECT * FROM orders o JOIN cu|stomers c ON c.id = o.customer_id",
        "SELECT * FROM orders o JOIN | customers c USING (id)",
        "SELECT * FROM orders o JOIN cu| AS buyer")) {
      assertEquals(Asked.TABLE, at(sql, POSTGRESQL).asked(), sql);
    }
    assertEquals(
        Asked.ANY,
        at("SELECT * FROM orders o JOIN order_items oi ON oi|.order_id = o.id", POSTGRESQL)
            .asked());
    assertEquals(
        Asked.ANY,
        at("SELECT * FROM orders o JOIN order_items oi ON |oi.order_id = o.id", POSTGRESQL)
            .asked());
    assertEquals(
        Asked.ON,
        at("SELECT * FROM orders o JOIN order_items oi ON | WHERE o.id = 1", POSTGRESQL)
            .asked());
    assertEquals(
        Asked.ON,
        at("SELECT * FROM orders o JOIN order_items oi ON |;", POSTGRESQL).asked());
    assertEquals(
        Asked.ON,
        at("SELECT * FROM orders o JOIN order_items oi ON | LEFT JOIN items i ON true", POSTGRESQL)
            .asked());
    assertEquals(
        Asked.ON,
        at("SELECT * FROM orders o JOIN order_items oi ON | WHERE (o.id = 1)", POSTGRESQL)
            .asked());
    assertEquals(
        Asked.TABLE,
        at("SELECT * FROM orders o JOIN | ON o.customer_id = 1", POSTGRESQL).asked());
  }

  @Test
  void theTablesToTheLeftAreThoseOfTheFromItemTheCaretIsIn() {
    assertEquals(
        List.of(ref(null, "categories", "ca"), ref(null, "customers", "c")),
        at("SELECT * FROM orders o, categories ca JOIN customers c ON |", POSTGRESQL)
            .left());
    assertEquals(
        List.of(ref(null, "orders", "o")),
        at("SELECT * FROM items i UNION ALL SELECT * FROM orders o JOIN |", POSTGRESQL)
            .left());
    assertEquals(
        List.of(ref(null, "orders", "o")),
        at("INSERT INTO archive SELECT * FROM orders o JOIN |", POSTGRESQL).left());
    // A FROM list continued after a join's ON reads the next item and leaves out the earlier ones.
    var afterOn = at("SELECT * FROM a JOIN b ON a.id = b.a_id, c JOIN d ON |", POSTGRESQL);
    assertEquals(Asked.ON, afterOn.asked());
    assertEquals(List.of(ref(null, "c", null), ref(null, "d", null)), afterOn.left());
    var afterOnJoin = at("SELECT * FROM a JOIN b ON a.id = b.a_id, c JOIN |", POSTGRESQL);
    assertEquals(Asked.JOIN, afterOnJoin.asked());
    assertEquals(List.of(ref(null, "c", null)), afterOnJoin.left());
    assertEquals(
        List.of(ref(null, "d", null), ref(null, "e", null)),
        at("SELECT * FROM a JOIN b ON a.id = b.a_id, c, d JOIN e ON |", POSTGRESQL)
            .left());
    assertEquals(
        List.of(ref(null, "c", null), ref(null, "d", null)),
        at("SELECT * FROM a JOIN b ON a.offset = b.offset, c JOIN d ON |", POSTGRESQL)
            .left());
    // A column named as a non-reserved word, such as lock or MySQL's offset, does not end the FROM
    // clause.
    assertEquals(
        List.of(ref(null, "c", null), ref(null, "d", null)),
        at("SELECT * FROM a JOIN b ON a.id = b.a_id AND offset = 0, c JOIN d ON |", MYSQL)
            .left());
    assertEquals(
        List.of(ref(null, "c", null), ref(null, "d", null)),
        at("SELECT * FROM a JOIN b ON a.id = b.a_id AND returning = 1, c JOIN d ON |", MYSQL)
            .left());
    // Where the server reserves it, RETURNING ends the FROM list.
    assertEquals(
        List.of(ref(null, "t", null)), Context.tables("DELETE FROM t RETURNING a, b", POSTGRESQL));
    assertEquals(
        List.of(ref(null, "c", null), ref(null, "d", null)),
        at("SELECT * FROM a JOIN b ON a.id = b.a_id AND lock IS NULL, c JOIN d ON |", POSTGRESQL)
            .left());
    // A table may be named as a non-reserved word.
    assertEquals(
        List.of(ref(null, "lock", "l")),
        at("SELECT * FROM lock l JOIN |", POSTGRESQL).left());
    assertEquals(
        List.of(ref("partition", "orders", "o")),
        at("SELECT * FROM partition.orders o JOIN |", POSTGRESQL).left());
    // LATERAL names no table: its call's source goes by the call's alias.
    assertEquals(
        List.of(
            ref(null, "a", null),
            ref(null, "b", null),
            derived("customers", "feed"),
            ref(null, "orders", "customers")),
        Context.tables(
            "SELECT * FROM a JOIN b ON true, LATERAL customers() AS feed"
                + " JOIN orders AS customers ON true",
            POSTGRESQL));
    // Commas after clauses that end FROM are never read as tables.
    assertEquals(
        List.of(ref(null, "a", null), ref(null, "b", null)),
        Context.tables("SELECT * FROM a, b GROUP BY a.id, b.id ORDER BY a.id, b.id", POSTGRESQL));
    assertEquals(
        List.of(ref(null, "a", null), ref(null, "b", null)),
        Context.tables(
            "SELECT * FROM a JOIN b ON a.id = b.a_id WHERE a.x = 1 ORDER BY c, d", POSTGRESQL));
    assertEquals(
        List.of(ref(null, "a", null)),
        Context.tables("SELECT * FROM a HAVING count(*) > 1, b", POSTGRESQL));
    assertEquals(
        List.of(ref(null, "a", null)), Context.tables("SELECT * FROM a LIMIT 1, 2", MYSQL));
    assertEquals(
        List.of(ref(null, "a", null), ref(null, "b", null)),
        Context.tables("SELECT * FROM a UNION SELECT x, y FROM b", POSTGRESQL));
    assertEquals(
        List.of(ref(null, "a", null)),
        Context.tables("SELECT * FROM a FOR UPDATE OF a, b", POSTGRESQL));
    assertEquals(
        List.of(ref(null, "a", null), ref(null, "b", null)),
        at("SELECT * FROM a JOIN b ON a.id IN (1, 2) JOIN |", POSTGRESQL).left());
    assertEquals(
        List.of(ref(null, "a", null), ref(null, "b", null)),
        at("SELECT * FROM a JOIN b ON ARRAY[a.id, 2] = ARRAY[1, 2] JOIN |", POSTGRESQL)
            .left());
    assertEquals(
        List.of(ref(null, "a", null), ref(null, "b", null)),
        at("SELECT * FROM a JOIN b ON EXTRACT(YEAR FROM a.at) = 2020 JOIN |", POSTGRESQL)
            .left());
    // A FROM after a call still being typed names its tables.
    assertEquals(
        List.of(ref(null, "orders", "o")),
        at("SELECT COUNT(o.| FROM orders o", POSTGRESQL).tables());
  }

  @Test
  void columnAliasListsAreKeptOutOfLeftWhileReadingContinues() {
    var withAs = at("SELECT * FROM customers AS c(customer_pk) JOIN |", POSTGRESQL);
    assertEquals(Asked.JOIN, withAs.asked());
    assertEquals(List.of(), withAs.left());

    var withoutAs = at("SELECT * FROM customers c(customer_pk, full_name) JOIN |", POSTGRESQL);
    assertEquals(Asked.JOIN, withoutAs.asked());
    assertEquals(List.of(), withoutAs.left());

    // A later FROM item after the column alias list is still read.
    var nextItem = at("SELECT * FROM customers AS c(customer_pk), orders o JOIN |", POSTGRESQL);
    assertEquals(Asked.JOIN, nextItem.asked());
    assertEquals(List.of(ref(null, "orders", "o")), nextItem.left());

    // A non-aliased table in the same FROM item stays in left; the column-aliased one does not.
    var mixed = at(
        "SELECT * FROM orders o JOIN customers AS c(customer_pk) ON c.customer_pk = o.customer_id"
            + " JOIN |",
        POSTGRESQL);
    assertEquals(Asked.JOIN, mixed.asked());
    assertEquals(List.of(ref(null, "orders", "o")), mixed.left());

    // Joining a table with a column alias list does not offer an ON condition for an earlier table.
    var joinedWithCols = at(
        "SELECT * FROM orders o JOIN categories ca ON ca.id = o.category_id"
            + " JOIN customers AS c(customer_pk) ON |",
        POSTGRESQL);
    assertEquals(Asked.ANY, joinedWithCols.asked());
    assertEquals(
        List.of(ref(null, "orders", "o"), ref(null, "categories", "ca")), joinedWithCols.left());

    // A function that returns a table is no table to join, also after a comma.
    assertEquals(
        List.of(), at("SELECT * FROM customers() AS c JOIN |", POSTGRESQL).left());
    assertEquals(
        List.of(),
        at("SELECT * FROM orders o, customers() AS c JOIN |", POSTGRESQL).left());

    // Unclosed column alias list while typing does not throw.
    assertEquals(
        List.of(), at("SELECT * FROM customers AS c(customer_pk|", POSTGRESQL).left());
  }

  @Test
  void aliasedParenthesizedJoinsHideTheirInnerTablesFromLeft() {
    var withAs = at(
        "SELECT * FROM (orders o JOIN customers c ON c.id = o.customer_id) AS j JOIN |",
        POSTGRESQL);
    assertEquals(Asked.JOIN, withAs.asked());
    assertEquals(List.of(), withAs.left());

    var withoutAs = at(
        "SELECT * FROM (orders o JOIN customers c ON c.id = o.customer_id) j JOIN |", POSTGRESQL);
    assertEquals(Asked.JOIN, withoutAs.asked());
    assertEquals(List.of(), withoutAs.left());

    // Nested aliased parenthesized join hides all inner tables.
    assertEquals(
        List.of(),
        at(
                "SELECT * FROM ((orders o JOIN customers c ON c.id = o.customer_id)"
                    + " JOIN categories ca ON ca.id = o.category_id) AS j JOIN |",
                POSTGRESQL)
            .left());

    // A table outside the aliased group stays in left.
    assertEquals(
        List.of(ref(null, "categories", "ca")),
        at(
                "SELECT * FROM categories ca"
                    + " JOIN (orders o JOIN customers c ON c.id = o.customer_id) AS j"
                    + " ON j.category_id = ca.id JOIN |",
                POSTGRESQL)
            .left());

    // A parenthesized join without an alias keeps its tables.
    var unaliased =
        at("SELECT * FROM (orders o JOIN customers c ON c.id = o.customer_id) JOIN |", POSTGRESQL);
    assertEquals(Asked.JOIN, unaliased.asked());
    assertEquals(List.of(ref(null, "orders", "o"), ref(null, "customers", "c")), unaliased.left());

    // Inside a group, its own tables alone: the ON there cannot see those before the group.
    var insideOn = at(
        "SELECT * FROM orders o JOIN (categories ca JOIN order_items oi ON |) AS j ON true",
        POSTGRESQL);
    assertEquals(Asked.ON, insideOn.asked());
    assertEquals(
        List.of(ref(null, "categories", "ca"), ref(null, "order_items", "oi")), insideOn.left());
  }

  @Test
  void parenthesizedFromItemsKeepGroupAliasesAndTheTablesTheyHideOutOfTables() {
    var groupAlias = at(
        "SELECT * FROM (orders io JOIN customers ic ON ic.id = io.customer_id) AS c"
            + " JOIN orders o ON o.customer_id = c.id JOIN cu|",
        POSTGRESQL);
    assertEquals(
        List.of(ref(null, "customers", "ic"), ref(null, "orders", "o")), groupAlias.tables());
    assertEquals(
        List.of(ref(null, null, "c"), ref(null, "orders", "io")), groupAlias.parenthesized());

    // Without AS, the group's alias is still collected.
    assertEquals(
        List.of(ref(null, null, "c"), ref(null, "orders", "io")),
        at(
                "SELECT * FROM (orders io JOIN customers ic ON ic.id = io.customer_id) c JOIN |",
                POSTGRESQL)
            .parenthesized());

    // Without an alias, the table right after "(" is one of the scope's, with or without its own.
    var unaliasedGroup =
        at("SELECT * FROM (orders o JOIN customers c ON c.id = o.customer_id) JOIN |", POSTGRESQL);
    assertEquals(
        List.of(ref(null, "orders", "o"), ref(null, "customers", "c")), unaliasedGroup.tables());
    assertEquals(List.of(), unaliasedGroup.parenthesized());
    assertEquals(
        List.of(ref(null, "orders", null), ref(null, "customers", null)),
        at(
                "SELECT * FROM (orders JOIN customers ON customers.id = orders.customer_id) JOIN |",
                POSTGRESQL)
            .tables());

    // MySQL's UPDATE ( and a group's own comma list, in the order they are named.
    var update =
        at("UPDATE (orders o JOIN customers c ON c.id = o.customer_id) JOIN | SET x = 1", MYSQL);
    assertTrue(
        update.tables().contains(ref(null, "orders", "o")), update.tables().toString());
    assertEquals(List.of(), update.parenthesized());
    var list =
        at("SELECT * FROM customers c LEFT JOIN (categories ca, orders o) ON true JOIN |", MYSQL);
    assertEquals(
        List.of(
            ref(null, "customers", "c"), ref(null, "categories", "ca"), ref(null, "orders", "o")),
        list.tables());
    assertEquals(List.of(), list.parenthesized());
    // A JOIN within the group's list joins the item after its last comma alone.
    assertEquals(
        List.of(ref(null, "categories", "ca"), ref(null, "order_items", "oi")),
        at("SELECT * FROM (orders o, categories ca JOIN order_items oi ON |)", MYSQL)
            .left());

    // Nested parentheses, JOIN (, and a parenthesized FROM-list item after a comma.
    assertEquals(
        List.of(ref(null, null, "j2"), ref(null, null, "j1"), ref(null, "orders", "o")),
        at(
                "SELECT * FROM ((orders o JOIN customers c ON c.id = o.customer_id) AS j1"
                    + " JOIN categories ca ON ca.id = j1.id) j2 JOIN |",
                POSTGRESQL)
            .parenthesized());
    assertEquals(
        List.of(
            ref(null, null, "outer_j"),
            ref(null, "orders", "o"),
            ref(null, null, "inner_j"),
            ref(null, "customers", "c")),
        at(
                "SELECT * FROM categories ca,"
                    + " (orders o JOIN (customers c JOIN order_items oi ON oi.order_id = c.id)"
                    + " AS inner_j ON true) AS outer_j JOIN |",
                POSTGRESQL)
            .parenthesized());

    // Parentheses outside FROM items (expressions, IN, ON, EXTRACT, column alias lists) are not.
    assertEquals(
        List.of(),
        at(
                "SELECT (a + b) AS c FROM orders o JOIN customers c ON (c.id = o.customer_id)"
                    + " WHERE o.id IN (1, 2) AND EXTRACT(YEAR FROM (o.created_at)) = 2020 JOIN |",
                POSTGRESQL)
            .parenthesized());
    assertEquals(
        List.of(),
        at("SELECT * FROM customers AS c(customer_pk) JOIN |", POSTGRESQL).parenthesized());
  }

  @Test
  void nonReservedClauseWordsAreReadAsAliasesAfterAsAndAsTablesAtJoinSlots() {
    // PostgreSQL does not reserve LOCK, PARTITION, SET or VALUES: after AS they are aliases, so
    // a column alias list hides the table and a plain alias is kept.
    var colAlias = at("SELECT * FROM customers AS lock(customer_pk) JOIN |", POSTGRESQL);
    assertEquals(Asked.JOIN, colAlias.asked());
    assertEquals(List.of(new Reference(null, "customers", "lock", true)), colAlias.tables());
    assertEquals(List.of(), colAlias.left());

    var plainAlias = at("SELECT * FROM a JOIN b ON true, lock AS partition JOIN |", POSTGRESQL);
    assertEquals(Asked.JOIN, plainAlias.asked());
    assertEquals(List.of(ref(null, "lock", "partition")), plainAlias.left());

    assertEquals(
        List.of(ref(null, "orders", "set")),
        at("SELECT * FROM orders AS set JOIN |", POSTGRESQL).left());
    assertEquals(
        List.of(ref(null, "orders", "values")),
        at("SELECT * FROM orders AS values JOIN |", POSTGRESQL).left());

    // Parenthesized group aliased to a non-reserved word hides its inner tables and records its
    // alias.
    var parenAlias = at(
        "SELECT * FROM (orders o JOIN customers c ON c.id = o.customer_id) AS lock JOIN |",
        POSTGRESQL);
    assertEquals(List.of(), parenAlias.left());
    assertEquals(
        List.of(ref(null, null, "lock"), ref(null, "orders", "o")), parenAlias.parenthesized());

    // Without AS, clause words still end the table reference instead of becoming an alias.
    assertEquals(
        List.of(ref(null, "customers", null)),
        at("SELECT * FROM customers lock JOIN |", POSTGRESQL).left());
    assertEquals(
        List.of(ref(null, "customers", null)),
        at("SELECT * FROM customers PARTITION (p0) JOIN |", MYSQL).left());

    // A table named like a non-reserved clause word before USING or ON is already conditioned.
    var usingLock = at("SELECT * FROM a JOIN b ON true, lock l JOIN |lock USING (id)", POSTGRESQL);
    assertEquals(Asked.TABLE, usingLock.asked());
    assertEquals(List.of(ref(null, "lock", "l")), usingLock.left());
    assertEquals(
        Asked.TABLE,
        at("SELECT * FROM a JOIN b ON true, lock l JOIN |lock ON lock.id = l.id", POSTGRESQL)
            .asked());
    assertEquals(
        Asked.JOIN,
        at("SELECT * FROM a JOIN b ON true, lock l JOIN |lock", POSTGRESQL).asked());

    // Reserved words are still not read as unquoted aliases or tables (quoted ones always are).
    assertEquals(
        List.of(ref(null, "customers", null)),
        at("SELECT * FROM customers AS where JOIN |", POSTGRESQL).left());
    assertEquals(
        List.of(ref(null, "customers", "where")),
        at("SELECT * FROM customers AS \"where\" JOIN |", POSTGRESQL).left());

    // MySQL reserves LOCK and PARTITION, so they are not taken as unquoted aliases or as a table
    // at the JOIN slot.
    assertEquals(
        List.of(ref(null, "customers", null)),
        at("SELECT * FROM customers AS lock(customer_pk) JOIN |", MYSQL).tables());
    assertEquals(
        List.of(ref(null, "customers", null)),
        at("SELECT * FROM customers AS partition JOIN |", MYSQL).left());
    assertEquals(
        List.of(ref(null, "customers", "lock")),
        at("SELECT * FROM customers AS `lock` JOIN |", MYSQL).left());
    assertEquals(
        Asked.JOIN,
        at("SELECT * FROM a JOIN b ON true, lock l JOIN |lock USING (id)", MYSQL)
            .asked());
    // MySQL reserves lock, which is then no alias that hides the group's tables.
    assertEquals(
        List.of(ref(null, "orders", "o"), ref(null, "customers", "c")),
        at(
                "SELECT * FROM (orders o JOIN customers c ON c.id = o.customer_id) AS lock JOIN |",
                MYSQL)
            .tables());
  }

  @Test
  void tableModifiersOnlyAndStarKeepTheTableAndItsAlias() {
    var only = at("SELECT * FROM ONLY orders o JOIN |", POSTGRESQL);
    assertEquals(Asked.JOIN, only.asked());
    assertEquals(List.of(ref(null, "orders", "o")), only.tables());
    assertEquals(List.of(ref(null, "orders", "o")), only.left());

    var star = at("SELECT * FROM orders * o JOIN |", POSTGRESQL);
    assertEquals(Asked.JOIN, star.asked());
    assertEquals(List.of(ref(null, "orders", "o")), star.tables());
    assertEquals(List.of(ref(null, "orders", "o")), star.left());

    assertEquals(
        List.of(ref("public", "orders", "o")),
        at("SELECT * FROM ONLY public.orders * AS o JOIN |", POSTGRESQL).left());
    assertEquals(
        Asked.TABLE,
        at("SELECT * FROM orders o JOIN |ONLY customers c ON c.id = o.customer_id", POSTGRESQL)
            .asked());
    assertEquals(
        Asked.TABLE,
        at("SELECT * FROM orders o JOIN |ONLY customers", POSTGRESQL).asked());
    var starOn = at("SELECT * FROM orders o JOIN customers * ON |", POSTGRESQL);
    assertEquals(Asked.ON, starOn.asked());
    assertEquals(List.of(ref(null, "orders", "o"), ref(null, "customers", null)), starOn.left());

    // Quoted "only" on PostgreSQL and unquoted only on MySQL (which does not reserve ONLY) stay
    // table names.
    assertEquals(
        List.of(ref(null, "only", "o")),
        at("SELECT * FROM \"only\" o JOIN |", POSTGRESQL).left());
    assertEquals(
        List.of(ref(null, "only", "o")),
        at("SELECT * FROM only o JOIN |", MYSQL).left());
  }

  @Test
  void typeCastAndProcedureAndSelectAliasContextsAreDetected() {
    assertEquals(Asked.TYPE, at("SELECT id::|", POSTGRESQL).asked());
    assertEquals(Asked.TYPE, at("SELECT id::te|", POSTGRESQL).asked());
    assertEquals(Asked.ANY, at("SELECT id::|", MYSQL).asked());
    assertEquals(Asked.TYPE, at("SELECT CAST(id AS |)", POSTGRESQL).asked());
    assertEquals(Asked.TYPE, at("SELECT CAST(id AS si|)", MYSQL).asked());
    assertEquals(Asked.ANY, at("SELECT id AS | FROM orders", POSTGRESQL).asked());
    assertEquals(Asked.ANY, at("SELECT :param|", POSTGRESQL).asked());

    assertEquals(Asked.PROCEDURE, at("CALL |", POSTGRESQL).asked());
    assertEquals(Asked.PROCEDURE, at("CALL re|", MYSQL).asked());
    var callMember = at("CALL public.|", POSTGRESQL);
    assertEquals(Asked.MEMBER, callMember.asked());
    assertEquals(Context.Clause.CALL, callMember.clause());

    var orderBy = at(
        "SELECT o.id, sum(o.total) AS revenue, count(*) cnt FROM orders o GROUP BY o.id ORDER BY |",
        POSTGRESQL);
    assertEquals(List.of("revenue", "cnt"), orderBy.selectAliases());
    assertEquals(
        List.of("revenue", "cnt"),
        at("SELECT sum(total) AS revenue, count(*) cnt FROM orders GROUP BY |", POSTGRESQL)
            .selectAliases());
    // PostgreSQL does not allow output aliases in HAVING; MySQL does.
    assertEquals(
        List.of(),
        at("SELECT sum(total) AS revenue FROM orders HAVING |", POSTGRESQL).selectAliases());
    assertEquals(
        List.of("revenue"),
        at("SELECT sum(total) AS revenue FROM orders HAVING |", MYSQL).selectAliases());
    assertEquals(
        List.of(),
        at("SELECT sum(total) AS revenue FROM orders WHERE |", POSTGRESQL).selectAliases());

    // Reserved-word expression tails are never mistaken for implicit SELECT aliases.
    var falsePositives = at(
        "SELECT CASE WHEN a THEN 1 END, a IS NULL, NOT flag, a COLLATE \"C\", sum(x) total"
            + " FROM orders ORDER BY |",
        POSTGRESQL);
    assertEquals(List.of("total"), falsePositives.selectAliases());

    // MySQL and MariaDB CAST types exclude invalid types like varchar/bigint/boolean.
    var mysqlTypes = DataTypes.of(MYSQL).stream().map(DataTypes.DataType::name).toList();
    assertTrue(mysqlTypes.containsAll(List.of("signed", "unsigned", "char", "decimal")));
    assertFalse(mysqlTypes.contains("varchar"));
    assertFalse(mysqlTypes.contains("bigint"));
    var mariaTypes =
        DataTypes.of(Provider.MARIADB).stream().map(DataTypes.DataType::name).toList();
    assertTrue(mariaTypes.contains("integer"));
    assertFalse(mariaTypes.contains("varchar"));
  }
}
