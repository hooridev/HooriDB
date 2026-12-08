package dev.hoori.db.core.document;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * What a reply of {@code explain} tells in brief: the stages of the winning plan, from those that
 * read to the one that gives the documents, the indexes it reads, whether it reads the whole
 * collection, and, where the reply has execution statistics, the keys and documents examined, the
 * documents returned and the time.
 *
 * <p>It reads the shapes the servers give: a plan of stages, each with its {@code inputStage} or
 * {@code inputStages}, as the classic engine gives it; the same plan as {@code queryPlan} beside a
 * {@code slotBasedPlan}, as the slot-based engine gives it from version 7; a sharded plan's {@code
 * shards}, each with its own plan; and an aggregate whose pipeline the query layer does not take
 * whole, whose {@code stages} start with a {@code $cursor} that holds the plan and statistics of
 * what it reads.
 *
 * @param stages the stages of the winning plan, those that read first; a pipeline's own after them
 * @param indexes the names of the indexes the plan reads, each once
 * @param collectionScan whether a stage reads the whole collection
 * @param keysExamined the index keys examined, or null without execution statistics
 * @param documentsExamined the documents examined, or null without execution statistics
 * @param returned the documents returned, or null without execution statistics
 * @param millis the time it took in milliseconds, or null without execution statistics
 */
public record PlanSummary(
    List<String> stages,
    List<String> indexes,
    boolean collectionScan,
    Long keysExamined,
    Long documentsExamined,
    Long returned,
    Long millis) {

  private static final String COLLECTION_SCAN = "COLLSCAN";
  private static final String EXECUTION_STATS = "executionStats";
  private static final String QUERY_PLANNER = "queryPlanner";
  private static final String RETURNED = "nReturned";

  public PlanSummary {
    stages = List.copyOf(stages);
    indexes = List.copyOf(indexes);
  }

  /** The summary of the reply, or none where it is no reply of {@code explain} that it reads. */
  public static Optional<PlanSummary> of(Document reply) {
    var stages = new ArrayList<String>();
    var indexes = new LinkedHashSet<String>();
    Document statistics;
    Long returned;
    Long millis;
    if (reply.get(QUERY_PLANNER) instanceof Document planner) {
      plan(planner.get("winningPlan"), stages, indexes);
      statistics = document(reply.get(EXECUTION_STATS));
      returned = number(statistics, RETURNED);
      millis = number(statistics, "executionTimeMillis");
    } else if (reply.get("stages") instanceof List<?> pipeline
        && !pipeline.isEmpty()
        && pipeline.getFirst() instanceof Document first
        && first.get("$cursor") instanceof Document cursor) {
      if (cursor.get(QUERY_PLANNER) instanceof Document planner) {
        plan(planner.get("winningPlan"), stages, indexes);
      }
      for (var stage : pipeline.subList(1, pipeline.size())) {
        if (stage instanceof Document named && !named.names().isEmpty()) {
          stages.add(named.first());
        }
      }
      statistics = document(cursor.get(EXECUTION_STATS));
      // Each stage's time includes the time of those before it.
      var last = document(pipeline.getLast());
      returned = number(last, RETURNED);
      millis = number(last, "executionTimeMillisEstimate");
    } else {
      return Optional.empty();
    }
    if (stages.isEmpty()) {
      return Optional.empty();
    }
    return Optional.of(new PlanSummary(
        stages,
        List.copyOf(indexes),
        stages.contains(COLLECTION_SCAN),
        number(statistics, "totalKeysExamined"),
        number(statistics, "totalDocsExamined"),
        returned,
        millis));
  }

  /**
   * In a line: the stages, the indexes, and what the statistics count, as {@code IXSCAN → FETCH ·
   * index customer_1 · 84 keys examined · 84 documents examined · 84 returned · 4 ms}.
   */
  public String text() {
    var parts = new ArrayList<String>();
    parts.add(String.join(" → ", stages));
    if (!indexes.isEmpty()) {
      parts.add((indexes.size() == 1 ? "index " : "indexes ") + String.join(", ", indexes));
    }
    count(parts, keysExamined, "keys examined");
    count(parts, documentsExamined, "documents examined");
    count(parts, returned, "returned");
    count(parts, millis, "ms");
    return String.join(" · ", parts);
  }

  private static void count(List<String> parts, Long value, String what) {
    if (value != null) {
      parts.add(String.format(Locale.ROOT, "%,d %s", value, what));
    }
  }

  // The stages of a plan, those it reads from first, and the indexes they read.
  private static void plan(Object node, List<String> stages, LinkedHashSet<String> indexes) {
    if (!(node instanceof Document plan)) {
      return;
    }
    plan(plan.get("queryPlan"), stages, indexes);
    plan(plan.get("inputStage"), stages, indexes);
    for (var input : list(plan.get("inputStages"))) {
      plan(input, stages, indexes);
    }
    for (var shard : list(plan.get("shards"))) {
      if (shard instanceof Document of) {
        plan(of.get("winningPlan"), stages, indexes);
      }
    }
    if (plan.get("stage") instanceof String stage) {
      stages.add(stage);
      if (plan.get("indexName") instanceof String index) {
        indexes.add(index);
      } else if (stage.equals("IDHACK")) {
        indexes.add("_id_"); // the stage that finds a document by its _id, in _id's index
      }
    }
  }

  private static List<?> list(Object value) {
    return value instanceof List<?> list ? list : List.of();
  }

  private static Document document(Object value) {
    return value instanceof Document document ? document : null;
  }

  private static Long number(Document document, String name) {
    return document != null && document.get(name) instanceof Number number
        ? number.longValue()
        : null;
  }
}
