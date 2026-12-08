package dev.hoori.db.core.document;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Replies of {@code explain} with execution statistics as MongoDB 4.4, 6.0 and 8.3 gave them, of a
 * collection of 250 orders with an index on customer (resources {@code /explain/<version>}): the
 * classic engine's plans, 8.3's slot-based plan of a pushed-down $group, the stages of a pipeline
 * after its $cursor, and the ways each version finds a document by its _id. A router's reply of a
 * sharded aggregate ({@code /explain/sharded}) is written as the documentation shows it, with two
 * shards' replies of 6.0's shape.
 */
class PlanSummaryTest {

  private static final List<String> VERSIONS = List.of("mongodb-4.4", "mongodb-6.0", "mongodb-8.3");
  private static final List<String> INDEX = List.of("customer_1");

  @Test
  void aFindByAnIndexReadsItsKeysAndThenItsDocuments() throws Exception {
    for (var version : VERSIONS) {
      var summary = summary(version, "find-index");
      assertEquals(List.of("IXSCAN", "FETCH"), summary.stages(), version);
      assertEquals(INDEX, summary.indexes(), version);
      assertFalse(summary.collectionScan(), version);
      assertEquals(84L, summary.keysExamined(), version);
      assertEquals(84L, summary.documentsExamined(), version);
      assertEquals(84L, summary.returned(), version);
    }
    assertEquals(
        "IXSCAN → FETCH · index customer_1 · 84 keys examined · 84 documents examined"
            + " · 84 returned · 1 ms",
        summary("mongodb-8.3", "find-index").text());
  }

  @Test
  void aFilterNoIndexServesReadsTheWholeCollection() throws Exception {
    for (var version : VERSIONS) {
      var summary = summary(version, "find-collscan");
      assertEquals(
          new PlanSummary(
              List.of("COLLSCAN", "SORT"), List.of(), true, 0L, 250L, 5L, 0L, false, null),
          summary,
          version);
    }
  }

  @Test
  void eachVersionFindsADocumentByItsIdInItsOwnWay() throws Exception {
    assertEquals(List.of("IDHACK"), summary("mongodb-4.4", "find-id").stages());
    assertEquals(List.of("IDHACK"), summary("mongodb-6.0", "find-id").stages());
    assertEquals(List.of("EXPRESS_IXSCAN"), summary("mongodb-8.3", "find-id").stages());
    for (var version : VERSIONS) {
      var summary = summary(version, "find-id");
      assertEquals(List.of("_id_"), summary.indexes(), version);
      assertEquals(1L, summary.returned(), version);
    }
  }

  @Test
  void theSlotBasedEnginesPlanIsItsQueryPlan() throws Exception {
    var summary = summary("mongodb-8.3", "aggregate-group");
    assertEquals(List.of("IXSCAN", "FETCH", "GROUP"), summary.stages());
    assertEquals(INDEX, summary.indexes());
    assertEquals(84L, summary.keysExamined());
    assertEquals(84L, summary.documentsExamined());
    assertEquals(2L, summary.returned());
  }

  @Test
  void aPipelineAfterItsCursorAddsItsStagesAndReturnsWhatItsLastGives() throws Exception {
    for (var version : List.of("mongodb-4.4", "mongodb-6.0")) {
      var summary = summary(version, "aggregate-group");
      assertEquals(
          List.of("IXSCAN", "FETCH", "PROJECTION_SIMPLE", "$group"), summary.stages(), version);
      assertEquals(84L, summary.documentsExamined(), version);
      assertEquals(2L, summary.returned(), version);
    }
    for (var version : VERSIONS) {
      var summary = summary(version, "aggregate-stages");
      assertEquals(
          List.of("IXSCAN", "FETCH", "PROJECTION_SIMPLE", "$bucketAuto"),
          summary.stages(),
          version);
      assertEquals(INDEX, summary.indexes(), version);
      assertEquals(83L, summary.keysExamined(), version);
      assertEquals(3L, summary.returned(), version);
      assertEquals(0L, summary.millis(), version);
      assertTrue(summary.estimated(), version);
    }
    // 4.4's cursor measured 1 ms, which its last stage estimates as 0.
    assertEquals(
        "IXSCAN → FETCH → PROJECTION_SIMPLE → $group · index customer_1 · 84 keys examined"
            + " · 84 documents examined · 2 returned · 0 ms estimated",
        summary("mongodb-4.4", "aggregate-group").text());
    assertFalse(summary("mongodb-8.3", "aggregate-group").estimated());
  }

  @Test
  void aShardedAggregateIsEachShardsPipelineAndThenTheStagesThatMergeThem() throws Exception {
    var summary = summary("sharded", "aggregate-split");
    assertEquals(
        List.of(
            "IXSCAN",
            "FETCH",
            "SHARDING_FILTER",
            "PROJECTION_SIMPLE",
            "$group",
            "COLLSCAN",
            "SHARDING_FILTER",
            "PROJECTION_SIMPLE",
            "$group",
            "$mergeCursors",
            "$group"),
        summary.stages());
    assertEquals(INDEX, summary.indexes());
    assertTrue(summary.collectionScan());
    assertEquals(40L, summary.keysExamined());
    assertEquals(170L, summary.documentsExamined());
    assertNull(summary.returned(), "the router counts nothing it merges");
    assertNull(summary.millis());
    assertFalse(summary.estimated());
    var pushedDown = Shell.document("""
        { mergeType: 'anyShard', splitPipeline: null, shards: { a: {
          queryPlanner: { winningPlan: { queryPlan: { stage: 'GROUP',
            inputStage: { stage: 'COLLSCAN' } } } },
          executionStats: { nReturned: 2, executionTimeMillis: 3, totalKeysExamined: 0,
            totalDocsExamined: 250 } } } }""");
    assertEquals(
        new PlanSummary(
            List.of("COLLSCAN", "GROUP"), List.of(), true, 0L, 250L, null, null, false, null),
        PlanSummary.of(pushedDown).orElseThrow());
    assertEquals(Optional.empty(), PlanSummary.of(Shell.document("{ shards: { a: { ok: 1 } } }")));
    // A pipeline that starts with a stage of its own, on each shard, as $collStats.
    var stats = Shell.document("""
        { splitPipeline: { shardsPart: [], mergerPart: [ { $mergeCursors: {} },
            { $group: { _id: null } } ] },
          shards: { a: { stages: [ { $collStats: { count: {} } } ] },
            b: { stages: [ { $collStats: { count: {} } } ] } } }""");
    assertEquals(
        List.of("$collStats", "$collStats", "$mergeCursors", "$group"),
        PlanSummary.of(stats).orElseThrow().stages());
  }

  @Test
  void aCountAndADistinctReadTheIndexAlone() throws Exception {
    for (var version : VERSIONS) {
      var count = summary(version, "count");
      assertEquals(List.of("COUNT_SCAN", "COUNT"), count.stages(), version);
      assertEquals(INDEX, count.indexes(), version);
      assertEquals(85L, count.keysExamined(), version);
      assertEquals(0L, count.documentsExamined(), version);
      var distinct = summary(version, "distinct");
      assertEquals(List.of("DISTINCT_SCAN", "PROJECTION_COVERED"), distinct.stages(), version);
      assertEquals(3L, distinct.returned(), version);
    }
  }

  @Test
  void thePlanAloneHasNoCounts() throws Exception {
    for (var version : VERSIONS) {
      var summary = summary(version, "find-planner");
      assertEquals(
          new PlanSummary(
              List.of("IXSCAN", "FETCH"), INDEX, false, null, null, null, null, false, null),
          summary,
          version);
      assertEquals("IXSCAN → FETCH · index customer_1", summary.text(), version);
    }
  }

  @Test
  void aShardedPlanIsTheStagesOfEachShard() throws Exception {
    var reply = Shell.document("""
        { queryPlanner: { winningPlan: { stage: 'SHARD_MERGE', shards: [
          { shardName: 'a', winningPlan: { stage: 'FETCH', inputStage: { stage: 'IXSCAN',
            indexName: 'customer_1' } } },
          { shardName: 'b', winningPlan: { queryPlan: { stage: 'COLLSCAN' } } } ] } } }""");
    var summary = PlanSummary.of(reply).orElseThrow();
    assertEquals(List.of("IXSCAN", "FETCH", "COLLSCAN", "SHARD_MERGE"), summary.stages());
    assertTrue(summary.collectionScan());
    assertEquals(INDEX, summary.indexes());
  }

  @Test
  void aLookupCountsWhatItReadsAndAGeoNearCursorIsReadAsACursor() throws Exception {
    var reply = Shell.document("""
        { stages: [
          { $cursor: { queryPlanner: { winningPlan: { stage: 'FETCH', inputStage: {
              stage: 'IXSCAN', indexName: 'customer_1' } } },
            executionStats: { totalKeysExamined: 84, totalDocsExamined: 84 } },
            nReturned: 84 },
          { $lookup: { from: 'customers' }, totalKeysExamined: 0, totalDocsExamined: 840,
            collectionScans: 84, indexesUsed: [], nReturned: 84,
            executionTimeMillisEstimate: 3 } ] }""");
    assertEquals(
        new PlanSummary(
            List.of("IXSCAN", "FETCH", "$lookup"), INDEX, true, 84L, 924L, 84L, 3L, true, null),
        PlanSummary.of(reply).orElseThrow());
    var near = Shell.document("""
        { stages: [ { $geoNearCursor: { queryPlanner: { winningPlan: { stage: 'GEO_NEAR_2DSPHERE',
            indexName: 'place_2dsphere' } } } } ] }""");
    assertEquals(List.of("place_2dsphere"), PlanSummary.of(near).orElseThrow().indexes());
  }

  @Test
  void aRunStoppedBeforeItsEndSaysWhy() throws Exception {
    var reply = Shell.document("""
        { queryPlanner: { winningPlan: { stage: 'COLLSCAN' } },
          executionStats: { executionSuccess: false, errorMessage: 'operation exceeded time limit',
            errorCode: 50, nReturned: 0, executionTimeMillis: 100, totalKeysExamined: 0,
            totalDocsExamined: 20 } }""");
    assertEquals(
        "COLLSCAN · 0 keys examined · 20 documents examined · 0 returned · 100 ms"
            + " · stopped: operation exceeded time limit",
        PlanSummary.of(reply).orElseThrow().text());
    // A router's statistics of a sharded find say it of the shard that stopped.
    var shard = Shell.document("""
        { queryPlanner: { winningPlan: { stage: 'SHARD_MERGE', shards: [
            { shardName: 'a', winningPlan: { stage: 'COLLSCAN' } } ] } },
          executionStats: { nReturned: 3, totalKeysExamined: 0, totalDocsExamined: 9,
            executionStages: { stage: 'SHARD_MERGE', shards: [
              { shardName: 'a', executionSuccess: false, errorMessage: "can't $divide by zero" }
            ] } } }""");
    assertEquals("can't $divide by zero", PlanSummary.of(shard).orElseThrow().stopped());
  }

  @Test
  void aReplyOfAnotherCommandHasNone() throws Exception {
    assertEquals(Optional.empty(), PlanSummary.of(Shell.document("{ ok: 1 }")));
    assertEquals(Optional.empty(), PlanSummary.of(Shell.document("{ stages: [] }")));
    assertEquals(
        Optional.empty(), PlanSummary.of(Shell.document("{ queryPlanner: { winningPlan: {} } }")));
  }

  private static PlanSummary summary(String version, String name) throws Exception {
    var path = "/explain/" + version + "/" + name + ".json";
    try (var in = PlanSummaryTest.class.getResourceAsStream(path)) {
      return PlanSummary.of(Shell.document(new String(in.readAllBytes(), UTF_8)))
          .orElseThrow();
    }
  }
}
