package dev.hoori.db.core.document;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Replies of {@code explain} with execution statistics as MongoDB 4.4, 6.0 and 8.3 gave them, of a
 * collection of 250 orders with an index on customer (resources {@code /explain/<version>}): the
 * classic engine's plans, 8.3's slot-based plan of a pushed-down $group, the stages of a pipeline
 * after its $cursor, and the ways each version finds a document by its _id.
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
          new PlanSummary(List.of("COLLSCAN", "SORT"), List.of(), true, 0L, 250L, 5L, 0L),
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
    }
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
          new PlanSummary(List.of("IXSCAN", "FETCH"), INDEX, false, null, null, null, null),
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
        new PlanSummary(List.of("IXSCAN", "FETCH", "$lookup"), INDEX, true, 84L, 924L, 84L, 3L),
        PlanSummary.of(reply).orElseThrow());
    var near = Shell.document("""
        { stages: [ { $geoNearCursor: { queryPlanner: { winningPlan: { stage: 'GEO_NEAR_2DSPHERE',
            indexName: 'place_2dsphere' } } } } ] }""");
    assertEquals(List.of("place_2dsphere"), PlanSummary.of(near).orElseThrow().indexes());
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
