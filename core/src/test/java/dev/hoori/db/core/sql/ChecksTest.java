package dev.hoori.db.core.sql;

import static dev.hoori.db.core.connection.Provider.MYSQL;
import static dev.hoori.db.core.connection.Provider.POSTGRESQL;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/** Live SQL checks: unclosed literals, unmatched parens, unbounded writes and unknown columns. */
class ChecksTest {

  @Test
  void flagsUnclosedStringsQuotesAndComments() {
    var str = Checks.check("SELECT 'hello", POSTGRESQL, null);
    assertEquals(1, str.size());
    assertEquals(Checks.Level.ERROR, str.getFirst().level());
    assertTrue(str.getFirst().message().contains("string"));

    var comment = Checks.check("SELECT 1 /* open", POSTGRESQL, null);
    assertEquals(1, comment.size());
    assertEquals(Checks.Level.ERROR, comment.getFirst().level());
    assertTrue(comment.getFirst().message().contains("comment"));

    assertEquals(List.of(), Checks.check("SELECT (1) -- done", POSTGRESQL, null));

    var quoted = Checks.check("SELECT \"col FROM orders", POSTGRESQL, null);
    assertEquals(1, quoted.size());
    assertEquals(Checks.Level.ERROR, quoted.getFirst().level());
    assertTrue(quoted.getFirst().message().contains("identifier"));
  }

  @Test
  void flagsUnmatchedParentheses() {
    var extraClose = Checks.check("SELECT count(*)) FROM orders", POSTGRESQL, null);
    assertEquals(1, extraClose.size());
    assertEquals(Checks.Level.ERROR, extraClose.getFirst().level());
    assertTrue(extraClose.getFirst().message().contains("Unmatched"));

    var unclosed = Checks.check("SELECT (1 + 2 FROM orders", POSTGRESQL, null);
    assertEquals(1, unclosed.size());
    assertEquals(Checks.Level.ERROR, unclosed.getFirst().level());
    assertTrue(unclosed.getFirst().message().contains("Unclosed parenthesis"));

    assertEquals(
        List.of(), Checks.check("SELECT (1 + 2) FROM orders WHERE name = ')'", POSTGRESQL, null));
  }

  @Test
  void flagsUpdateAndDeleteWithoutWhere() {
    var update = Checks.check("UPDATE orders SET status = 'cancelled'", POSTGRESQL, null);
    assertEquals(1, update.size());
    assertEquals(Checks.Level.WARNING, update.getFirst().level());
    assertEquals(0, update.getFirst().start());
    assertEquals(6, update.getFirst().end());
    assertTrue(update.getFirst().message().contains("UPDATE without WHERE"));

    var delete = Checks.check("DELETE FROM orders", MYSQL, null);
    assertEquals(1, delete.size());
    assertEquals(Checks.Level.WARNING, delete.getFirst().level());
    assertTrue(delete.getFirst().message().contains("DELETE without WHERE"));
    assertEquals(1, delete.getFirst().fixes().size());
    var whereFix = delete.getFirst().fixes().getFirst();
    assertEquals("Add WHERE clause", whereFix.label());
    assertEquals(" WHERE ", whereFix.text());
    assertEquals("DELETE FROM orders".length(), whereFix.from());

    var returning = Checks.check("DELETE FROM orders RETURNING id", POSTGRESQL, null);
    var retFix = returning.getFirst().fixes().getFirst();
    assertEquals("DELETE FROM orders".length(), retFix.from());
    assertEquals(" WHERE", retFix.text());

    assertEquals(
        List.of(),
        Checks.check("UPDATE orders SET status = 'cancelled' WHERE id = 1", POSTGRESQL, null));
  }

  @Test
  void flagsUnknownQualifiedColumnsWhenCached() {
    var sql = "SELECT o.id, o.missing_col FROM orders o";
    var findings = Checks.check(
        sql,
        POSTGRESQL,
        ref -> ref.name().equals("orders") ? List.of("id", "customer_id", "total") : null);
    assertEquals(1, findings.size());
    assertEquals(Checks.Level.WARNING, findings.getFirst().level());
    assertEquals(
        "missing_col",
        sql.substring(findings.getFirst().start(), findings.getFirst().end()));
    assertTrue(findings.getFirst().message().contains("missing_col"));
    assertEquals(List.of(), findings.getFirst().fixes());

    // Close typo offers a quick fix replacing the unknown column.
    var typoSql = "SELECT o.custmer_id FROM orders o";
    var typo = Checks.check(
        typoSql,
        POSTGRESQL,
        ref -> ref.name().equals("orders") ? List.of("id", "customer_id", "total") : null);
    assertEquals(1, typo.size());
    assertEquals(1, typo.getFirst().fixes().size());
    var fix = typo.getFirst().fixes().getFirst();
    assertEquals("Replace with 'customer_id'", fix.label());
    assertEquals("customer_id", fix.text());
    assertEquals("custmer_id", typoSql.substring(fix.from(), fix.to()));

    // Uncached tables produce no warning.
    assertEquals(List.of(), Checks.check(sql, POSTGRESQL, ref -> null));

    // CTEs are skipped rather than checked against a real table of the same name.
    assertEquals(
        List.of(),
        Checks.check(
            "WITH orders AS (SELECT 1 AS cte_col) SELECT o.cte_col FROM orders o",
            POSTGRESQL,
            ref -> List.of("id")));
  }

  @Test
  void editingOneOfManyStatementsReusesTheOthersAndMovesTheirFixes() {
    var known = new HashMap<String, List<Checks.Finding>>();
    var read = new ArrayList<String>();
    Function<Context.Reference, List<String>> columns = ref -> {
      read.add(ref.name());
      return List.of("id", "total");
    };
    var rest = new StringBuilder();
    for (int i = 0; i < 255; i++) {
      rest.append("SELECT o.id FROM orders o WHERE id = ").append(i).append(";\n");
    }
    rest.append("SELECT o.totla FROM orders o");
    Checks.check("SELECT i.id FROM items i;\n" + rest, POSTGRESQL, columns, known);
    assertEquals(257, read.size());

    read.clear();
    var edited = "SELECT c.id FROM customers c;\n" + rest;
    var found = Checks.check(edited, POSTGRESQL, columns, known);
    assertEquals(List.of("customers"), read);
    assertEquals(257, known.size());
    assertEquals(Checks.check(edited, POSTGRESQL, columns), found);
    var fix = found.getFirst().fixes().getFirst();
    assertEquals("totla", edited.substring(fix.from(), fix.to()));
    assertEquals("total", fix.text());
  }

  @Test
  void boundsTheHistoryOfEditsToOneStatement() {
    var known = new HashMap<String, List<Checks.Finding>>();
    for (int i = 0; i < 300; i++) {
      var text = "SELECT o.id FROM orders o WHERE id = " + i;
      Checks.check(text, POSTGRESQL, _ -> List.of("id"), known);
    }
    assertTrue(known.size() <= 256);
  }

  @Test
  void checksColumnsAfterSchemaAndTableAndNotTablesOrDerivedNames() {
    Function<Context.Reference, List<String>> columns =
        ref -> ref.name().equals("orders") ? List.of("id", "total") : null;
    // A column after its schema and table, which the statement names so.
    var qualified = "SELECT public.orders.missing_col, public.orders.id FROM public.orders";
    var found = Checks.check(qualified, POSTGRESQL, columns);
    assertEquals(1, found.size(), found.toString());
    assertEquals(
        "missing_col",
        qualified.substring(found.getFirst().start(), found.getFirst().end()));
    // A table after a schema of its name is no column.
    assertEquals(
        List.of(), Checks.check("SELECT orders.id FROM orders.orders", POSTGRESQL, columns));
    // A derived table named like the table does not hide the table behind its alias.
    var derived = "SELECT o.fake FROM orders o, (SELECT 1 AS fake) orders";
    found = Checks.check(derived, POSTGRESQL, columns);
    assertEquals(1, found.size(), found.toString());
    assertEquals(
        "fake", derived.substring(found.getFirst().start(), found.getFirst().end()));
    // A call's source is no table of its name, with an alias or without.
    Function<Context.Reference, List<String>> series =
        ref -> ref.name().equals("generate_series") ? List.of("n") : null;
    assertEquals(
        List.of(),
        Checks.check(
            "SELECT generate_series.generate_series FROM generate_series(1, 3)",
            POSTGRESQL,
            series));
    assertEquals(
        List.of(),
        Checks.check("SELECT g.x FROM generate_series(1, 3) AS g(x)", POSTGRESQL, series));
  }

  @Test
  void aColumnAliasListsNamesAreNoUnknownColumns() {
    Function<Context.Reference, List<String>> columns =
        ref -> ref.name().equals("orders") ? List.of("id", "total") : null;
    assertEquals(
        List.of(),
        Checks.check("SELECT o.order_no FROM orders AS o(order_no)", POSTGRESQL, columns));
    // Without the list, the column is still checked against the table's.
    assertEquals(
        1,
        Checks.check("SELECT o.order_no FROM orders AS o", POSTGRESQL, columns).size());
  }
}
