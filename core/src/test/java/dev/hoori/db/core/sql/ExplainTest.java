package dev.hoori.db.core.sql;

import static dev.hoori.db.core.connection.Provider.MARIADB;
import static dev.hoori.db.core.connection.Provider.MYSQL;
import static dev.hoori.db.core.connection.Provider.POSTGRESQL;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/** Dialect EXPLAIN command generation and PostgreSQL/MySQL JSON plan parsing. */
class ExplainTest {

  @Test
  void buildsDialectExplainCommand() {
    assertEquals(
        "EXPLAIN (FORMAT JSON) SELECT * FROM orders",
        Explain.command("SELECT * FROM orders;", POSTGRESQL));
    assertEquals(
        "EXPLAIN FORMAT=JSON SELECT * FROM orders",
        Explain.command("SELECT * FROM orders;", MYSQL));
    assertEquals("EXPLAIN FORMAT=JSON SELECT 1", Explain.command("SELECT 1", MARIADB));
  }

  @Test
  void doesNotDoubleWrapExistingExplain() {
    assertTrue(Explain.isExplain("EXPLAIN SELECT 1", POSTGRESQL));
    assertTrue(Explain.isExplain("/* note */ explain (analyze) select 1", POSTGRESQL));
    assertFalse(Explain.isExplain("SELECT 1", POSTGRESQL));
    assertEquals(
        "EXPLAIN (ANALYZE, FORMAT JSON) SELECT * FROM orders",
        Explain.command("EXPLAIN (ANALYZE, FORMAT JSON) SELECT * FROM orders;", POSTGRESQL));
    assertEquals(
        "EXPLAIN FORMAT=JSON SELECT 1", Explain.command("EXPLAIN FORMAT=JSON SELECT 1;", MYSQL));
  }

  @Test
  void parsesPostgresJsonPlanAndFlagsLargeSeqScan() {
    var json = """
        [
          {
            "Plan": {
              "Node Type": "Hash Join",
              "Join Type": "Inner",
              "Total Cost": 1420.5,
              "Plan Rows": 1200,
              "Plans": [
                {
                  "Node Type": "Seq Scan",
                  "Relation Name": "orders",
                  "Alias": "o",
                  "Total Cost": 950.0,
                  "Plan Rows": 48000,
                  "Filter": "(status = 'delivered')"
                },
                {
                  "Node Type": "Index Scan",
                  "Relation Name": "customers",
                  "Alias": "c",
                  "Index Name": "customers_pkey",
                  "Total Cost": 12.4,
                  "Plan Rows": 100
                }
              ]
            },
            "Planning Time": 0.45,
            "Execution Time": 12.3
          }
        ]""";
    var plan = Explain.parse(List.of(List.of(json))).orElseThrow();
    assertEquals("Hash Join", plan.root().operation());
    assertEquals(1420.5, plan.root().totalCost());
    assertEquals(1, plan.warnings());
    assertEquals(2, plan.root().children().size());
    assertTrue(plan.root().children().get(0).warning());
    assertEquals("Seq Scan on orders (o)", plan.root().children().get(0).title());
    assertFalse(plan.root().children().get(1).warning());
    assertTrue(plan.summary().contains("1 full scan"));
    assertTrue(plan.json());
    assertTrue(plan.formattedRaw().contains("\"Node Type\" : \"Hash Join\""));
    var text = plan.asText();
    assertTrue(text.contains("Hash Join"), text);
    assertTrue(text.contains("-> Seq Scan on orders (o)"), text);
    assertTrue(text.contains("Planning Time: 0.45 ms"), text);
    assertTrue(text.contains("Execution Time: 12.30 ms"), text);
  }

  @Test
  void parsesMySqlJsonPlan() {
    var json = """
        {
          "query_block": {
            "select_id": 1,
            "cost_info": { "query_cost": "42.50" },
            "table": {
              "table_name": "orders",
              "access_type": "ALL",
              "rows_examined_per_scan": 500
            }
          }
        }""";
    var plan = Explain.parse(List.of(List.of(json))).orElseThrow();
    assertEquals(42.5, plan.root().totalCost());
    assertEquals(1, plan.warnings());
    assertEquals(
        "Full Table Scan (ALL) on orders", plan.root().children().getFirst().title());
  }

  @Test
  void findsTheScanUnderMariaDbsFilesort() {
    var json = """
        {
          "query_block": {
            "select_id": 1,
            "read_sorted_file": {
              "filesort": {
                "sort_key": "t1.a",
                "table": { "table_name": "t1", "access_type": "ALL", "rows": 10 }
              }
            }
          }
        }""";
    var plan = Explain.parse(List.of(List.of(json))).orElseThrow();
    assertEquals(1, plan.warnings());
    assertEquals(
        "Full Table Scan (ALL) on t1", plan.root().children().getFirst().title());
  }

  @Test
  void findsTheScanInAMaterializedSubquery() {
    var json = """
        {
          "query_block": {
            "table": {
              "table_name": "d",
              "access_type": "ALL",
              "materialized_from_subquery": {
                "query_block": {
                  "table": { "table_name": "orders", "access_type": "ALL", "rows": 900 }
                }
              }
            }
          }
        }""";
    var plan = Explain.parse(List.of(List.of(json))).orElseThrow();
    assertEquals(2, plan.warnings());
    assertEquals(
        "Full Table Scan (ALL) on orders",
        plan.root().children().getFirst().children().getFirst().title());
  }

  @Test
  void findsTheScanInAMariaDbMaterializedTable() {
    var json = """
        {
          "query_block": {
            "table": {
              "table_name": "<derived2>",
              "access_type": "ALL",
              "materialized": {
                "query_block": {
                  "table": { "table_name": "orders", "access_type": "ALL", "rows": 900 }
                }
              }
            }
          }
        }""";
    var plan = Explain.parse(List.of(List.of(json))).orElseThrow();
    assertEquals(2, plan.warnings());
    assertEquals(
        "Full Table Scan (ALL) on orders",
        plan.root().children().getFirst().children().getFirst().title());
  }
}
