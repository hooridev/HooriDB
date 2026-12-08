package dev.hoori.db.core.sql;

import static dev.hoori.db.core.connection.Provider.MARIADB;
import static dev.hoori.db.core.connection.Provider.MYSQL;
import static dev.hoori.db.core.connection.Provider.POSTGRESQL;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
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
        "EXPLAIN FORMAT=TREE SELECT * FROM orders",
        Explain.command("SELECT * FROM orders;", MYSQL));
    assertEquals("EXPLAIN FORMAT=JSON SELECT 1", Explain.command("SELECT 1", MARIADB));
    assertEquals(
        "EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) SELECT * FROM orders",
        Explain.analyzeCommand("SELECT * FROM orders;", POSTGRESQL));
    assertEquals(
        "ANALYZE FORMAT=JSON SELECT * FROM orders",
        Explain.analyzeCommand("SELECT * FROM orders;", MARIADB));
    assertEquals(
        "EXPLAIN ANALYZE SELECT * FROM orders",
        Explain.analyzeCommand("SELECT * FROM orders;", MYSQL));
  }

  @Test
  void doesNotDoubleWrapExistingExplain() {
    assertTrue(Explain.isExplain("EXPLAIN SELECT 1", POSTGRESQL));
    assertTrue(Explain.isExplain("/* note */ explain (analyze) select 1", POSTGRESQL));
    assertTrue(Explain.isExplain("ANALYZE FORMAT=JSON SELECT 1", MARIADB));
    assertTrue(Explain.isExplain("ANALYZE SELECT 1", MARIADB));
    assertFalse(Explain.isExplain("ANALYZE TABLE orders", MARIADB));
    assertFalse(Explain.isExplain("ANALYZE orders", POSTGRESQL));
    assertFalse(Explain.isExplain("SELECT 1", POSTGRESQL));
    assertEquals(
        "EXPLAIN (ANALYZE, FORMAT JSON) SELECT * FROM orders",
        Explain.command("EXPLAIN (ANALYZE, FORMAT JSON) SELECT * FROM orders;", POSTGRESQL));
    assertEquals(
        "EXPLAIN FORMAT=JSON SELECT 1", Explain.command("EXPLAIN FORMAT=JSON SELECT 1;", MYSQL));
    assertEquals(
        "ANALYZE FORMAT=JSON SELECT 1",
        Explain.analyzeCommand("ANALYZE FORMAT=JSON SELECT 1;", MARIADB));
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
            "cost_info": { "query_cost": "142.50" },
            "table": {
              "table_name": "orders",
              "access_type": "ALL",
              "rows_examined_per_scan": 5000
            }
          }
        }""";
    var plan = Explain.parse(List.of(List.of(json))).orElseThrow();
    assertEquals(142.5, plan.root().totalCost());
    assertEquals(1, plan.warnings());
    assertEquals(Explain.FindingKind.FULL_SCAN, plan.findings().getFirst().kind());
    assertEquals(
        "Full Table Scan (ALL) on orders", plan.root().children().getFirst().title());
  }

  @Test
  void findsTheScanUnderMariaDbsFilesortAndSkipsTinyScanWarning() {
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
    assertEquals("Filesort", plan.root().children().getFirst().operation());
    assertEquals(0, plan.warnings());
    assertEquals(
        "Full Table Scan (ALL) on t1",
        plan.root().children().getFirst().children().getFirst().title());
  }

  @Test
  void computesSelfTimeLoopsBuffersAndDetailsForPostgresAnalyze() {
    var json = """
        [
          {
            "Plan": {
              "Node Type": "Nested Loop",
              "Join Type": "Inner",
              "Startup Cost": 0.43,
              "Total Cost": 250.0,
              "Plan Rows": 100,
              "Plan Width": 40,
              "Actual Startup Time": 0.10,
              "Actual Total Time": 50.0,
              "Actual Rows": 500,
              "Actual Loops": 1,
              "Shared Hit Blocks": 1200,
              "Shared Read Blocks": 300,
              "Temp Written Blocks": 12,
              "Plans": [
                {
                  "Node Type": "Seq Scan",
                  "Relation Name": "orders",
                  "Total Cost": 100.0,
                  "Plan Rows": 100,
                  "Actual Startup Time": 0.05,
                  "Actual Total Time": 10.0,
                  "Actual Rows": 100,
                  "Actual Loops": 1,
                  "Filter": "(status = 'open')",
                  "Rows Removed by Filter": 9900
                },
                {
                  "Node Type": "Index Scan",
                  "Relation Name": "items",
                  "Index Name": "items_order_idx",
                  "Index Cond": "(order_id = orders.id)",
                  "Total Cost": 1.2,
                  "Plan Rows": 5,
                  "Actual Startup Time": 0.02,
                  "Actual Total Time": 0.30,
                  "Actual Rows": 5,
                  "Actual Loops": 100
                }
              ]
            },
            "Planning Time": 0.5,
            "Execution Time": 50.0
          }
        ]""";
    var plan = Explain.parse(List.of(List.of(json))).orElseThrow();
    assertTrue(plan.analyzed());
    var root = plan.root();
    var scan = root.children().get(0);
    var idx = root.children().get(1);
    // Index scan: 0.30 ms * 100 loops = 30.0 ms; seq scan: 10.0 ms; root self: 50 - 40 = 10.0 ms.
    assertEquals(30.0, idx.actualTimeMs(), 0.01);
    assertEquals(30.0, idx.selfTimeMs(), 0.01);
    assertEquals(0.60, idx.timeShare(), 0.01);
    assertEquals(500L, idx.totalActualRows());
    assertEquals(10.0, root.selfTimeMs(), 0.01);
    assertEquals(0.20, root.timeShare(), 0.01);
    assertEquals(9900L, scan.rowsRemovedByFilter());
    assertTrue(root.diskSpill());
    assertEquals(0.80, plan.totalBuffers().cacheHitRatio(), 0.01);
    assertTrue(idx.details().stream().anyMatch(d -> d.name().equals("Index condition")));
  }

  @Test
  void preservesAttachedConditionBesideKeyAndParsesMariaDbAnalyze() {
    var json = """
        {
          "query_block": {
            "select_id": 1,
            "r_total_time_ms": 14.5,
            "nested_loop": [
              {
                "table": {
                  "table_name": "orders",
                  "access_type": "ref",
                  "key": "idx_status",
                  "possible_keys": ["idx_status", "idx_customer"],
                  "attached_condition": "orders.total > 100",
                  "rows": 200,
                  "r_loops": 1,
                  "r_rows": 180,
                  "r_total_time_ms": 4.5,
                  "r_filtered": 25.0
                }
              },
              {
                "table": {
                  "table_name": "customers",
                  "access_type": "eq_ref",
                  "key": "PRIMARY",
                  "using_join_buffer": "flat, BNL join",
                  "rows": 1,
                  "r_loops": 180,
                  "r_rows": 1,
                  "r_total_time_ms": 9.0
                }
              }
            ]
          }
        }""";
    var plan = Explain.parse(List.of(List.of(json))).orElseThrow();
    assertTrue(plan.analyzed());
    assertEquals(14.5, plan.executionTimeMs(), 0.01);
    var join = plan.root().children().getFirst();
    assertEquals("Nested Loop", join.operation());
    var orders = join.children().get(0);
    var customers = join.children().get(1);
    assertTrue(orders.detail().contains("key idx_status"), orders.detail());
    assertTrue(orders.detail().contains("orders.total > 100"), orders.detail());
    assertEquals(25.0, orders.filteredPercent(), 0.01);
    assertEquals(180.0, orders.actualRows(), 0.001);
    assertTrue(customers.joinBuffer());
    assertEquals(180L, customers.totalActualRows());
  }

  @Test
  void parsesMySqlExplainAnalyzeTreeFormat() {
    var tree = """
        -> Nested loop inner join  (cost=12.4 rows=50) (actual time=0.045..1.200 rows=42 loops=1)
            -> Table scan on orders  (cost=4.25 rows=100) (actual time=0.020..0.300 rows=100 loops=1)
            -> Index lookup on customers using PRIMARY (id=orders.customer_id)  (cost=0.25 rows=1) (actual time=0.005..0.008 rows=1 loops=100)
        """;
    var plan = Explain.parse(List.of(List.of(tree))).orElseThrow();
    assertFalse(plan.json());
    // MySQL's plan view asks for the tree: its raw view shows the text as the server gave it.
    assertEquals(tree.strip(), plan.formattedRaw());
    assertTrue(plan.analyzed());
    assertEquals("Nested loop inner join", plan.root().operation());
    assertEquals(1.200, plan.root().actualTimeMs(), 0.001);
    var scan = plan.root().children().get(0);
    var lookup = plan.root().children().get(1);
    assertEquals("Table scan on orders", scan.title());
    assertEquals(0.300, scan.selfTimeMs(), 0.001);
    assertEquals("Index lookup on customers", lookup.title());
    assertEquals(0.800, lookup.actualTimeMs(), 0.001);
    assertEquals(100L, lookup.totalActualRows());
    // Root self time = 1.200 - (0.300 + 0.800) = 0.100 ms.
    assertEquals(0.100, plan.root().selfTimeMs(), 0.001);
  }

  @Test
  void parsesMySqlJsonOfVersionTwo() {
    // EXPLAIN ANALYZE FORMAT=JSON of MySQL 9.7, whose default explain_json_format_version is 2.
    var json = """
        {"query": "select `u`.`User` AS `User` from `mysql`.`user` `u` join `mysql`.`db` `d`",
         "query_plan": {"inputs": [
           {"inputs": [{"alias": "u", "operation": "Covering index scan on u using PRIMARY",
              "table_name": "user", "access_type": "index", "actual_rows": 5.0,
              "actual_loops": 1, "estimated_rows": 5.0, "actual_last_row_ms": 0.042162,
              "actual_first_row_ms": 0.038373, "estimated_total_cost": 0.17509155347943306}],
            "condition": "(u.`Host` <> 'x')", "operation": "Filter: (u.`Host` <> 'x')",
            "access_type": "filter", "actual_rows": 5.0, "actual_loops": 1,
            "estimated_rows": 1.0000000149011612, "actual_last_row_ms": 0.049825,
            "actual_first_row_ms": 0.045353, "estimated_total_cost": 0.17509155347943306},
           {"alias": "d", "heading": "Hash", "operation": "Covering index scan on d using User",
            "table_name": "db", "access_type": "index", "actual_rows": 2.0, "actual_loops": 1,
            "estimated_rows": 2.0, "actual_last_row_ms": 0.019754, "actual_first_row_ms": 0.015915,
            "estimated_total_cost": 0.45}],
          "join_type": "inner join", "operation": "Inner hash join (u.`User` = d.`User`)",
          "access_type": "join", "actual_rows": 2.0, "actual_loops": 1,
          "estimated_rows": 0.40000001192092904, "actual_last_row_ms": 3.789572,
          "actual_first_row_ms": 3.785771, "estimated_total_cost": 0.9001831084489822},
         "query_type": "select", "json_schema_version": "2.0"}
        """;
    var plan = Explain.parse(List.of(List.of(json))).orElseThrow();
    assertTrue(plan.json());
    assertTrue(plan.analyzed());
    var root = plan.root();
    assertEquals("Inner hash join (u.`User` = d.`User`)", root.operation());
    assertEquals(3.789572, root.actualTimeMs(), 0.000001);
    assertEquals(0.9001831084489822, root.totalCost(), 0.000001);
    var filter = root.children().get(0);
    assertEquals("Filter", filter.operation());
    assertEquals("Covering index scan on u", filter.children().getFirst().title());
    assertEquals(5L, filter.children().getFirst().totalActualRows());
    // A heading is a node above the one it heads, and costs what that does.
    var hash = root.children().get(1);
    assertEquals("Hash", hash.operation());
    assertEquals(0.45, hash.totalCost(), 0.000001);
    assertEquals("Covering index scan on d", hash.children().getFirst().title());
  }

  @Test
  void readsWhatMySqlJsonOfVersionTwoPlacesBesideAndBelow() {
    // A subquery of the select list beside its query, a branch of a union that did not run, and
    // names that hold a line's end or the text of an actual.
    var json = """
        {"query_plan": {"operation": "Limit: 1 row(s)", "actual_rows": 1.0, "actual_loops": 1,
          "actual_last_row_ms": 0.5, "actual_first_row_ms": 0.4,
          "inputs": [{"operation": "Append", "actual_rows": 1.0, "actual_loops": 1,
            "actual_last_row_ms": 0.3, "actual_first_row_ms": 0.2, "inputs": [
              {"operation": "Table scan on `a\\nb`", "actual_rows": 1.0, "actual_loops": 1,
               "actual_last_row_ms": 0.1, "actual_first_row_ms": 0.1},
              {"operation": "Filter: (d.`User` = '(actual time=1..2 rows=3 loops=1)')",
               "actual_rows": null, "actual_loops": null, "actual_last_row_ms": null,
               "actual_first_row_ms": null}]}],
          "inputs_from_select_list": [{"heading": "Select #2 (subquery in projection)",
            "operation": "Aggregate: max(db.Db)", "actual_rows": 1.0, "actual_loops": 1,
            "actual_last_row_ms": 0.05, "actual_first_row_ms": 0.05}]},
         "json_schema_version": "2.0"}
        """;
    var root = Explain.parse(List.of(List.of(json))).orElseThrow().root();
    assertEquals("Query Plan", root.operation());
    assertEquals("Select #2 (subquery in projection)", root.children().get(1).operation());
    var append = root.children().getFirst().children().getFirst();
    assertEquals(2, append.children().size());
    assertEquals("Table scan", append.children().getFirst().operation());
    var notRun = append.children().get(1);
    assertEquals(0L, notRun.actualLoops());
    assertTrue(notRun.detail().contains("(actual time=1..2 rows=3 loops=1)"));
  }

  @Test
  void leavesJsonThatIsNoPlanOfVersionTwoToTheText() {
    assertTrue(ExplainParsers.parseJson("{\"query_plan\": {\"operation\": \"Refresh\"}}")
        .isEmpty());
    assertTrue(ExplainParsers.parseJson("{\"json_schema_version\": \"2.0\", \"query_plan\": {}}")
        .isEmpty());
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
                  "table": { "table_name": "orders", "access_type": "ALL", "rows": 2500 }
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
                  "table": { "table_name": "orders", "access_type": "ALL", "rows": 2500 }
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
  void detectsSpillsEstimateMismatchFilterDiscardAndHighLoops() {
    var json = """
        [
          {
            "Plan": {
              "Node Type": "Sort",
              "Sort Key": ["created_at"],
              "Sort Method": "external merge",
              "Sort Space Type": "Disk",
              "Sort Space Used": 4096,
              "Total Cost": 500.0,
              "Plan Rows": 10,
              "Actual Total Time": 80.0,
              "Actual Rows": 2500,
              "Actual Loops": 1,
              "Plans": [
                {
                  "Node Type": "Index Scan",
                  "Relation Name": "events",
                  "Index Name": "events_kind_idx",
                  "Total Cost": 120.0,
                  "Plan Rows": 50,
                  "Actual Total Time": 0.02,
                  "Actual Rows": 2,
                  "Actual Loops": 2000,
                  "Rows Removed by Filter": 50000
                }
              ]
            },
            "Execution Time": 80.0
          }
        ]""";
    var plan = Explain.parse(List.of(List.of(json))).orElseThrow();
    var kinds = plan.findings().stream().map(Explain.Finding::kind).toList();
    assertTrue(kinds.contains(Explain.FindingKind.DISK_SPILL), kinds.toString());
    assertTrue(kinds.contains(Explain.FindingKind.ROW_ESTIMATE), kinds.toString());
    assertTrue(kinds.contains(Explain.FindingKind.FILTER_DISCARD), kinds.toString());
    assertTrue(kinds.contains(Explain.FindingKind.HIGH_LOOPS), kinds.toString());
    assertEquals(Explain.Severity.CRITICAL, plan.maxSeverity());
    assertTrue(plan.findingSummary().contains("critical"), plan.findingSummary());
  }

  /** A write analyzed in a transaction is one statement under every reading of its strings. */
  @Test
  void aStatementIsSingleUnderEveryReading() {
    assertTrue(Reads.single("UPDATE t SET a = 1;", POSTGRESQL));
    assertTrue(Reads.single("UPDATE t SET a = ';'", MARIADB));
    assertFalse(Reads.single("UPDATE t SET a = 1; COMMIT", POSTGRESQL));
    assertFalse(Reads.single("UPDATE t SET a = 'x\\'; COMMIT; --'", POSTGRESQL));
    // One statement where a backslash does not escape, two where it does.
    assertFalse(Reads.single("UPDATE t SET a = 'x\\' WHERE '; COMMIT; --'", POSTGRESQL));
    assertFalse(Reads.single("UPDATE t SET a = 1 /*!50000 ; COMMIT */", MYSQL));
  }

  /** Temp blocks count a node's children's: only the node that wrote them spills. */
  @Test
  void aSpillIsFoundOnTheNodeThatWroteTheTempBlocks() {
    var json = """
        [
          {
            "Plan": {
              "Node Type": "Limit",
              "Total Cost": 900.0,
              "Plan Rows": 10,
              "Actual Total Time": 80.0,
              "Actual Rows": 10,
              "Actual Loops": 1,
              "Temp Read Blocks": 300,
              "Temp Written Blocks": 300,
              "Plans": [
                {
                  "Node Type": "Sort",
                  "Sort Key": ["created_at"],
                  "Total Cost": 880.0,
                  "Plan Rows": 10,
                  "Actual Total Time": 79.0,
                  "Actual Rows": 10,
                  "Actual Loops": 1,
                  "Temp Read Blocks": 300,
                  "Temp Written Blocks": 300,
                  "Plans": [
                    {
                      "Node Type": "Index Scan",
                      "Relation Name": "events",
                      "Index Name": "events_pkey",
                      "Total Cost": 50.0,
                      "Plan Rows": 10,
                      "Actual Total Time": 5.0,
                      "Actual Rows": 10,
                      "Actual Loops": 1
                    }
                  ]
                }
              ]
            },
            "Execution Time": 80.0
          }
        ]""";
    var plan = Explain.parse(List.of(List.of(json))).orElseThrow();
    var spills = plan.findings().stream()
        .filter(f -> f.kind() == Explain.FindingKind.DISK_SPILL)
        .count();
    assertEquals(1, spills, plan.findings().toString());
    assertFalse(plan.root().diskSpill());
    assertTrue(plan.root().children().getFirst().diskSpill());
    // The buffers shown stay as the server reported them.
    assertEquals(300, plan.root().buffers().tempWritten());
  }

  /** MySQL's and MariaDB's temporary table may stay in memory: a detail, not a spill. */
  @Test
  void aTemporaryTableIsNoSpill() {
    var json = """
        {
          "query_block": {
            "grouping_operation": {
              "using_temporary_table": true,
              "table": { "table_name": "t", "access_type": "index", "rows": 10 }
            },
            "temporary_table": {
              "table": { "table_name": "u", "access_type": "ref", "rows": 10 }
            }
          }
        }""";
    var plan = Explain.parse(List.of(List.of(json))).orElseThrow();
    assertTrue(
        plan.findings().stream().noneMatch(f -> f.kind() == Explain.FindingKind.DISK_SPILL),
        plan.findings().toString());
    var group = plan.root().children().getFirst();
    assertTrue(group.details().stream().anyMatch(d -> d.name().equals("Temporary table")));
  }

  /** Rows are the average per loop times the loops, rounded once at the end. */
  @Test
  void rowsOfManyLoopsAreRoundedAtTheEnd() {
    var tree = """
        -> Nested loop inner join  (actual time=0.1..9.0 rows=100 loops=1)
            -> Table scan on a  (actual time=0.01..1.0 rows=1000 loops=1)
            -> Index lookup on b using k (x=a.x)  (actual time=0.001..0.002 rows=0.1 loops=1000)
        """;
    var plan = Explain.parse(List.of(List.of(tree))).orElseThrow();
    assertEquals(100L, plan.root().children().get(1).totalActualRows());
    var maria = """
        {
          "query_block": {
            "table": { "table_name": "t", "access_type": "ref", "r_loops": 10, "r_rows": 0.5 }
          }
        }""";
    var table =
        Explain.parse(List.of(List.of(maria))).orElseThrow().root().children().getFirst();
    assertEquals(5L, table.totalActualRows());
  }

  /** PostgreSQL's rows removed by a filter are per loop, as its rows kept are. */
  @Test
  void rowsRemovedAndKeptCompareOverAllLoops() {
    var json = """
        [
          {
            "Plan": {
              "Node Type": "Index Scan",
              "Relation Name": "items",
              "Index Name": "items_order_idx",
              "Total Cost": 1.2,
              "Plan Rows": 50,
              "Actual Total Time": 0.01,
              "Actual Rows": 50,
              "Actual Loops": 100,
              "Filter": "(kind = 1)",
              "Rows Removed by Filter": 2000
            },
            "Execution Time": 1.0
          }
        ]""";
    var plan = Explain.parse(List.of(List.of(json))).orElseThrow();
    var discard = plan.findings().stream()
        .filter(f -> f.kind() == Explain.FindingKind.FILTER_DISCARD)
        .findFirst()
        .orElseThrow(() -> new AssertionError(plan.findings().toString()));
    assertTrue(discard.detail().contains("200,000"), discard.detail());
  }

  /** MariaDB's join buffer is a join node over the table it joins, with its own measures. */
  @Test
  void aMariaDbJoinBufferIsAJoinNode() {
    var json = """
        {
          "query_block": {
            "select_id": 1,
            "r_total_time_ms": 20.0,
            "nested_loop": [
              {
                "table": {
                  "table_name": "t1", "access_type": "ALL", "rows": 10,
                  "r_loops": 1, "r_rows": 10, "r_table_time_ms": 1.0
                }
              },
              {
                "block-nl-join": {
                  "table": {
                    "table_name": "t2", "access_type": "ALL", "rows": 10,
                    "r_loops": 1, "r_rows": 10, "r_table_time_ms": 2.0
                  },
                  "buffer_type": "flat",
                  "buffer_size": "256Kb",
                  "join_type": "BNL",
                  "attached_condition": "t2.a = t1.a",
                  "r_loops": 1,
                  "r_filtered": 10,
                  "r_unpack_time_ms": 3.0,
                  "r_other_time_ms": 4.0,
                  "r_effective_rows": 10
                }
              }
            ]
          }
        }""";
    var plan = Explain.parse(List.of(List.of(json))).orElseThrow();
    var join = plan.root().children().getFirst().children().get(1);
    assertEquals("Block Nested Loop", join.operation());
    assertEquals("t2", join.children().getFirst().relation());
    assertTrue(join.detail().contains("t2.a = t1.a"), join.detail());
    assertNull(join.actualLoops());
    assertEquals(10.0, join.filteredPercent(), 0.001);
    assertEquals(7.0, join.selfTimeMs(), 0.001);
    assertEquals(9.0, join.actualTimeMs(), 0.001);
    assertTrue(join.findings().stream().anyMatch(f -> f.kind() == Explain.FindingKind.JOIN_BUFFER));
  }

  /** MySQL's prefix_cost is cumulative: the join costs its last, each table its increment. */
  @Test
  void aMySqlJoinCostsItsLastPrefix() {
    var json = """
        {
          "query_block": {
            "cost_info": { "query_cost": "30.00" },
            "nested_loop": [
              {
                "table": {
                  "table_name": "a", "access_type": "ALL", "rows_examined_per_scan": 10,
                  "cost_info": { "read_cost": "8.00", "eval_cost": "2.00", "prefix_cost": "10.00" }
                }
              },
              {
                "table": {
                  "table_name": "b", "access_type": "ref", "rows_examined_per_scan": 1,
                  "cost_info": { "read_cost": "15.00", "eval_cost": "1.00", "prefix_cost": "30.00" }
                }
              }
            ]
          }
        }""";
    var plan = Explain.parse(List.of(List.of(json))).orElseThrow();
    var join = plan.root().children().getFirst();
    assertEquals("Nested Loop", join.operation());
    assertEquals(30.0, join.totalCost(), 0.001);
    assertEquals(10.0, join.children().get(0).selfCost(), 0.001);
    assertEquals(20.0, join.children().get(1).selfCost(), 0.001);
  }

  /** A table of a MySQL join costs its increment; the join's prefix cost so far is a detail. */
  @Test
  void aMySqlInnerScanCostsItsOwnShare() {
    var json = """
        {
          "query_block": {
            "cost_info": { "query_cost": "125.00" },
            "nested_loop": [
              {
                "table": {
                  "table_name": "a", "access_type": "ref", "key": "k", "rows_examined_per_scan": 10,
                  "cost_info": { "read_cost": "100.00", "eval_cost": "20.00", "prefix_cost": "120.00" }
                }
              },
              {
                "table": {
                  "table_name": "b", "access_type": "ALL", "rows_examined_per_scan": 1,
                  "cost_info": { "read_cost": "4.00", "eval_cost": "1.00", "prefix_cost": "125.00" }
                }
              }
            ]
          }
        }""";
    var plan = Explain.parse(List.of(List.of(json))).orElseThrow();
    var scan = plan.root().children().getFirst().children().get(1);
    assertEquals(5.0, scan.totalCost(), 0.001);
    assertTrue(scan.details().stream()
        .anyMatch(d -> d.name().equals("Prefix cost") && d.value().equals("125.00")));
    assertTrue(
        plan.findings().stream().noneMatch(f -> f.kind() == Explain.FindingKind.FULL_SCAN),
        plan.findings().toString());
  }

  /** A tree's cost with a startup part reads both numbers. */
  @Test
  void aTreeCostReadsStartupAndTotal() {
    var tree = """
        -> Index lookup on t using PRIMARY (id=1)  (cost=0.85..0.85 rows=1) (actual time=1.5e-3..0.002 rows=1 loops=1)
        """;
    var root = Explain.parse(List.of(List.of(tree))).orElseThrow().root();
    assertEquals(0.85, root.startupCost(), 0.001);
    assertEquals(0.85, root.totalCost(), 0.001);
    assertEquals(0.002, root.actualTimeMs(), 0.0001);
    assertEquals(0.0015, root.actualStartupTimeMs(), 0.0001);
  }

  /** A tree line's estimates and actuals are those at its end, not the text of a literal. */
  @Test
  void aTreeLineReadsItsFiguresAtItsEndNotInALiteral() {
    var tree = """
        -> Filter: ((u.`User` = '(actual time=1..2 rows=3 loops=1)') and (u.`Host` = '(cost=9 rows=9)') and (u.`plugin` = '(never executed)'))  (cost=0.35 rows=1)
            -> Table scan on u  (cost=0.35 rows=1)
        """;
    var plan = Explain.parse(List.of(List.of(tree))).orElseThrow();
    assertFalse(plan.analyzed());
    var filter = plan.root();
    assertNull(filter.actualTimeMs());
    assertNull(filter.actualLoops());
    assertEquals(0.35, filter.totalCost(), 0.001);
    assertEquals(1L, filter.planRows());
    assertEquals(
        "((u.`User` = '(actual time=1..2 rows=3 loops=1)') and (u.`Host` = '(cost=9 rows=9)')"
            + " and (u.`plugin` = '(never executed)'))",
        filter.detail());
  }

  /** MySQL 8.0 writes a note after a line's figures, which stays in its text. */
  @Test
  void aTreeLineReadsItsFiguresBeforeANote() {
    // MySQL 8.0.26's explain_tree.result.
    var tree = """
        -> Sort: alias1.f1
            -> Filter: <nop>((alias1.f1 <= (select #3)))  (cost=2.62 rows=2) [other sub-iterators not shown]
                -> Table scan on alias1  (cost=2.62 rows=2)
        """;
    var filter =
        Explain.parse(List.of(List.of(tree))).orElseThrow().root().children().getFirst();
    assertEquals(2.62, filter.totalCost(), 0.001);
    assertEquals(2L, filter.planRows());
    assertEquals(
        "<nop>((alias1.f1 <= (select #3))) [other sub-iterators not shown]", filter.detail());

    var analyzed = """
        -> Filter: (a.x > 1)  (cost=2.62 rows=2) (actual time=0.1..2 rows=1 loops=1) [other sub-iterators not shown]
            -> Table scan on a  (cost=2.62 rows=2) (actual time=0.1..1 rows=2 loops=1)
        """;
    var root = Explain.parse(List.of(List.of(analyzed))).orElseThrow().root();
    assertEquals(2.0, root.actualTimeMs(), 0.001);
    assertEquals(1.0, root.selfTimeMs(), 0.001);
  }

  /** MySQL writes a count from a million on with an exponent, also of loops. */
  @Test
  void aTreeLineReadsLoopsWrittenWithAnExponent() {
    var tree = """
        -> Nested loop inner join  (cost=1.1e+06 rows=1e+06) (actual time=0.05..900 rows=1e+06 loops=1)
            -> Table scan on a  (cost=101e+03 rows=1e+06) (actual time=0.02..300 rows=1e+06 loops=1)
            -> Single-row index lookup on b using PRIMARY (id=a.id)  (cost=0.25 rows=1) (actual time=250e-6..500e-6 rows=1 loops=1e+06)
        """;
    var join = Explain.parse(List.of(List.of(tree))).orElseThrow().root();
    var lookup = join.children().get(1);
    assertEquals(1_000_000L, lookup.actualLoops());
    assertEquals(1_000_000L, lookup.totalActualRows());
    assertEquals(500.0, lookup.actualTimeMs(), 0.001);
    assertEquals(100.0, join.selfTimeMs(), 0.001);
  }

  /** A name holds white space, and one in angle brackets, as a temporary table's, is read whole. */
  @Test
  void aTreeLineReadsANameWithWhiteSpaceOrInAngleBrackets() {
    var tree = """
        -> Nested loop inner join  (cost=1.05 rows=2)
            -> Table scan on a b  (cost=0.45 rows=2)
            -> Single-row index lookup on c d using PRIMARY (id=`a b`.id)  (cost=0.3 rows=1)
        """;
    var join = Explain.parse(List.of(List.of(tree))).orElseThrow().root();
    var scan = join.children().getFirst();
    assertEquals("Table scan", scan.operation());
    assertEquals("a b", scan.relation());
    var lookup = join.children().get(1);
    assertEquals("Single-row index lookup", lookup.operation());
    assertEquals("c d", lookup.relation());
    assertEquals("using PRIMARY (id=`a b`.id)", lookup.detail());

    var union = """
        -> Table scan on <union temporary>  (cost=2.5..2.5 rows=2)
            -> Union materialize with deduplication  (cost=0.2..0.2 rows=2)
                -> Rows fetched before execution  (cost=0..0 rows=1)
                -> Rows fetched before execution  (cost=0..0 rows=1)
        """;
    var root = Explain.parse(List.of(List.of(union))).orElseThrow().root();
    assertEquals("Table scan", root.operation());
    assertEquals("<union temporary>", root.relation());

    // A comma ends a name only where MySQL puts what follows it, and an "on" in a condition is no
    // relation's.
    var commas = """
        -> Left hash join (b.id = a.id), extra conditions: (concat(a.s,b.s) like '% on %, off %')  (cost=1.2 rows=2)
            -> Table scan on orders, archived  (cost=0.45 rows=2)
            -> Hash
                -> Index range scan on b using idx over (2 < s), with index condition: (b.s > 1)  (cost=0.45 rows=1)
        """;
    var hashJoin = Explain.parse(List.of(List.of(commas))).orElseThrow().root();
    assertNull(hashJoin.relation());
    assertEquals(
        "Left hash join (b.id = a.id), extra conditions: (concat(a.s,b.s) like '% on %, off %')",
        hashJoin.operation());
    assertEquals("orders, archived", hashJoin.children().getFirst().relation());
    var range = hashJoin.children().get(1).children().getFirst();
    assertEquals("b", range.relation());
    assertEquals("using idx over (2 < s), with index condition: (b.s > 1)", range.detail());
  }

  /** "Hash" has no cost of its own: it costs what it heads, so the shares add up to the whole. */
  @Test
  void aHashCostsWhatItHeads() {
    var tree = """
        -> Inner hash join (t2.a = t1.a)  (cost=10.5 rows=10) (actual time=0.5..4 rows=10 loops=1)
            -> Table scan on t2  (cost=1.5 rows=10) (actual time=0.1..1 rows=10 loops=1)
            -> Hash
                -> Table scan on t1  (cost=2.5 rows=5) (actual time=0.1..2 rows=5 loops=1)
        """;
    var join = Explain.parse(List.of(List.of(tree))).orElseThrow().root();
    var hash = join.children().get(1);
    assertEquals("Hash", hash.operation());
    assertEquals(2.5, hash.totalCost(), 0.001);
    assertEquals(0.0, hash.selfCost(), 0.001);
    assertEquals(2.0, hash.actualTimeMs(), 0.001);
    assertEquals(6.5, join.selfCost(), 0.001);
    assertEquals(1.0, join.selfTimeMs(), 0.001);
    assertEquals(1.0, costShares(join), 0.001);
  }

  /** An operator that writes no figures, as an aggregate into a temporary table, takes none. */
  @Test
  void anOperatorWithoutFiguresTakesNoneOfItsInput() {
    // MySQL's group_by.result, and an analysis of an INSERT as explain_tree.result has it.
    var tree = """
        -> Table scan on <temporary>
            -> Aggregate using temporary table
                -> Nested loop inner join  (cost=2.05 rows=4)
                    -> Filter: (t1.userID is not null)  (cost=0.65 rows=4)
                        -> Table scan on t1  (cost=0.65 rows=4)
                    -> Single-row covering index lookup on t2 using PRIMARY (userID = t1.userID)  (cost=0.275 rows=1)
        """;
    var scan = Explain.parse(List.of(List.of(tree))).orElseThrow().root();
    assertNull(scan.totalCost());
    assertNull(scan.planRows());
    assertNull(scan.children().getFirst().totalCost());
    var insert = """
        -> Insert into t1
            -> Limit: 2 row(s)  (actual time=0.1..0.2 rows=2 loops=1)
                -> Table scan on t1  (cost=1.15 rows=9) (actual time=0.01..0.05 rows=9 loops=1)
        """;
    assertNull(Explain.parse(List.of(List.of(insert))).orElseThrow().root().actualTimeMs());
  }

  private static double costShares(Explain.Node node) {
    double own = node.costShare() == null ? 0.0 : node.costShare();
    return own + node.children().stream().mapToDouble(ExplainTest::costShares).sum();
  }

  /** MariaDB's join buffer counts row combinations that came in, which are no loops. */
  @Test
  void aMariaDbJoinBuffersCombinationsAreNoLoops() {
    var json = """
        {
          "query_block": {
            "nested_loop": [
              { "table": { "table_name": "t1", "access_type": "ref", "key": "k", "rows": 10 } },
              {
                "block-nl-join": {
                  "table": { "table_name": "t2", "access_type": "ref", "key": "k", "rows": 10 },
                  "join_type": "BNL",
                  "r_loops": 12000,
                  "r_unpack_time_ms": 30.0,
                  "r_other_time_ms": 40.0
                }
              }
            ]
          }
        }""";
    var plan = Explain.parse(List.of(List.of(json))).orElseThrow();
    var join = plan.root().children().getFirst().children().get(1);
    assertTrue(join.details().stream()
        .anyMatch(d -> d.name().equals("Incoming row combinations") && d.value().equals("12,000")));
    assertTrue(
        plan.findings().stream().noneMatch(f -> f.kind() == Explain.FindingKind.HIGH_LOOPS),
        plan.findings().toString());
  }

  /** Whether a statement already shows a plan is the dialect's: MariaDB's ANALYZE of a query. */
  @Test
  void theDialectTellsAStatementThatShowsAPlan() {
    assertTrue(MARIADB.dialect().plan().plans("ANALYZE", "SELECT"));
    assertTrue(MARIADB.dialect().plan().plans("ANALYZE", "("));
    assertFalse(MARIADB.dialect().plan().plans("ANALYZE", "TABLE"));
    assertFalse(MARIADB.dialect().plan().plans("ANALYZE", null));
    assertFalse(MYSQL.dialect().plan().plans("ANALYZE", "SELECT"));
    assertTrue(POSTGRESQL.dialect().plan().plans("EXPLAIN", "("));
    assertFalse(Explain.isExplain("ANALYZE SELECT 1", MYSQL));
    assertFalse(Explain.isExplain("ANALYZE", MARIADB));
  }

  /** A node never executed has no rows to hold against its estimate. */
  @Test
  void aNodeNeverExecutedHasNoEstimateMismatch() {
    var json = """
        [
          {
            "Plan": {
              "Node Type": "Nested Loop",
              "Total Cost": 50.0,
              "Plan Rows": 10,
              "Actual Total Time": 0.05,
              "Actual Rows": 0,
              "Actual Loops": 1,
              "Plans": [
                {
                  "Node Type": "Index Scan",
                  "Relation Name": "a",
                  "Index Name": "a_pkey",
                  "Total Cost": 8.0,
                  "Plan Rows": 1,
                  "Actual Total Time": 0.01,
                  "Actual Rows": 0,
                  "Actual Loops": 1
                },
                {
                  "Node Type": "Index Scan",
                  "Relation Name": "b",
                  "Index Name": "b_pkey",
                  "Total Cost": 40.0,
                  "Plan Rows": 500,
                  "Actual Total Time": 0.0,
                  "Actual Rows": 0,
                  "Actual Loops": 0
                }
              ]
            },
            "Execution Time": 0.1
          }
        ]""";
    var plan = Explain.parse(List.of(List.of(json))).orElseThrow();
    assertTrue(
        plan.findings().stream().noneMatch(f -> f.kind() == Explain.FindingKind.ROW_ESTIMATE),
        plan.findings().toString());
    var tree = """
        -> Nested loop inner join  (cost=60 rows=500) (actual time=0.01..0.01 rows=0 loops=1)
            -> Index lookup on a using k (x=1)  (cost=0.35 rows=1) (actual time=0.01..0.01 rows=0 loops=1)
            -> Index lookup on b using k (y=a.y)  (cost=50 rows=500) (never executed)
        """;
    var mysql = Explain.parse(List.of(List.of(tree))).orElseThrow();
    var b = mysql.root().children().get(1);
    assertTrue(b.findings().stream().noneMatch(f -> f.kind() == Explain.FindingKind.ROW_ESTIMATE));
  }

  /** Local buffers alone are counted in the plan's text too. */
  @Test
  void localBuffersAloneAreCounted() {
    var buffers = new Explain.Buffers(0, 0, 0, 0, 5, 2, 0, 0);
    assertTrue(buffers.any());
    assertEquals("local hit 5 · local read 2", buffers.summary());
  }

  /** A write is not analyzed where the server's rollback may leave it in place. */
  @Test
  void aWriteIsNotAnalyzedWhereTheRollbackMayNotUndoIt() {
    for (var provider : List.of(MYSQL, MARIADB)) {
      // Refused before the connection is used: there is none.
      var refused = assertThrows(
          dev.hoori.db.core.query.QueryException.class,
          () -> dev.hoori.db.core.execution.Plan.analyze(
              null, provider, null, "UPDATE t SET a = 1", false));
      assertTrue(refused.detail().contains("not analyzed"), refused.detail());
    }
  }

  /** MySQL's Batched Key Access buffers rows it looks up by an index: no join-buffer finding. */
  @Test
  void batchedKeyAccessIsNoJoinWithoutAnIndex() {
    var json = """
        {
          "query_block": {
            "nested_loop": [
              { "table": { "table_name": "a", "access_type": "ref", "key": "k", "rows": 10 } },
              {
                "table": {
                  "table_name": "b", "access_type": "ref", "key": "PRIMARY", "rows": 1,
                  "using_join_buffer": "Batched Key Access"
                }
              },
              {
                "table": {
                  "table_name": "c", "access_type": "ALL", "rows": 5,
                  "using_join_buffer": "hash join"
                }
              }
            ]
          }
        }""";
    var join =
        Explain.parse(List.of(List.of(json))).orElseThrow().root().children().getFirst();
    var bka = join.children().get(1);
    assertFalse(bka.joinBuffer());
    assertTrue(bka.details().stream()
        .anyMatch(d -> d.name().equals("Join buffer") && d.value().equals("Batched Key Access")));
    assertTrue(join.children().get(2).findings().stream()
        .anyMatch(f -> f.kind() == Explain.FindingKind.JOIN_BUFFER));
  }

  /** MariaDB's estimated join buffer, without measures, is a join node without times. */
  @Test
  void anEstimatedMariaDbJoinBufferHasNoTimes() {
    var json = """
        {
          "query_block": {
            "select_id": 1,
            "nested_loop": [
              { "table": { "table_name": "t1", "access_type": "ALL", "rows": 10 } },
              {
                "block-nl-join": {
                  "table": { "table_name": "t2", "access_type": "ALL", "rows": 10 },
                  "buffer_type": "flat",
                  "buffer_size": "256Kb",
                  "join_type": "BNL",
                  "attached_condition": "t2.a = t1.a"
                }
              }
            ]
          }
        }""";
    var plan = Explain.parse(List.of(List.of(json))).orElseThrow();
    assertTrue(plan.json());
    var join = plan.root().children().getFirst().children().get(1);
    assertEquals("Block Nested Loop", join.operation());
    assertNull(join.actualTimeMs());
    assertNull(join.selfTimeMs());
    assertEquals("t2", join.children().getFirst().relation());
  }
}
