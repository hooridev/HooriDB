package dev.hoori.db.core.document;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * What a reply of {@code explain} tells in brief: the stages of the winning plan, from those that
 * read to the one that gives the documents, the indexes it reads, whether it reads the whole
 * collection, and, where the reply has execution statistics, the keys and documents examined, the
 * documents returned and the time.
 *
 * <p>It reads the shapes the servers give: a plan of stages, each with its {@code inputStage} or
 * {@code inputStages}, as the classic engine gives it; the same plan as {@code queryPlan} beside a
 * {@code slotBasedPlan}, as the slot-based engine gives it from version 7; a sharded plan's {@code
 * shards}, each with its own plan; an aggregate whose pipeline the query layer does not take whole,
 * whose {@code stages} start with a {@code $cursor}, or a {@code $geoNearCursor}, that holds the
 * plan and statistics of what it reads, and where a {@code $lookup} counts what it reads itself;
 * and a sharded aggregate, whose router gives each shard's reply by its name in {@code shards} and
 * the stages that merge theirs in its {@code splitPipeline}, but no count returned nor time.
 *
 * @param stages the stages of the winning plan, those that read first; a pipeline's own after them
 * @param indexes the names of the indexes the plan reads, each once
 * @param collectionScan whether a stage reads a whole collection
 * @param keysExamined the index keys examined, or null without execution statistics
 * @param documentsExamined the documents examined, or null without execution statistics
 * @param returned the documents returned, or null without execution statistics
 * @param millis the time it took in milliseconds, or null without execution statistics
 * @param estimated whether that time is the estimate of a pipeline's stage rather than measured
 * @param stopped why the run it explains stopped before its end, as its time limit, in the server's
 *     words, which leaves the counts short; or null where it ran to its end or did not run
 */
public record PlanSummary(
    List<String> stages,
    List<String> indexes,
    boolean collectionScan,
    Long keysExamined,
    Long documentsExamined,
    Long returned,
    Long millis,
    boolean estimated,
    String stopped) {

  private static final String COLLECTION_SCAN = "COLLSCAN";
  private static final String EXECUTION_STATS = "executionStats";
  private static final String QUERY_PLANNER = "queryPlanner";
  private static final String N_RETURNED = "nReturned";
  private static final String WINNING_PLAN = "winningPlan";
  private static final String SHARDS = "shards";

  public PlanSummary {
    stages = List.copyOf(stages);
    indexes = List.copyOf(indexes);
  }

  /** The summary of the reply, or none where it is no reply of {@code explain} that it reads. */
  public static Optional<PlanSummary> of(Document reply) {
    var reading = new Reading();
    if (!reading.reply(reply) || reading.stages.isEmpty()) {
      return Optional.empty();
    }
    return Optional.of(new PlanSummary(
        reading.stages,
        List.copyOf(reading.indexes),
        reading.scans || reading.stages.contains(COLLECTION_SCAN),
        reading.keys,
        reading.documents,
        reading.returned,
        reading.millis,
        reading.estimated,
        reading.stopped));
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
    count(parts, millis, estimated ? "ms estimated" : "ms");
    if (stopped != null) {
      parts.add("stopped: " + stopped);
    }
    return String.join(" · ", parts);
  }

  private static void count(List<String> parts, Long value, String what) {
    if (value != null) {
      parts.add(String.format(Locale.ROOT, "%,d %s", value, what));
    }
  }

  /** The stages, indexes and counts of a reply, as it is read. */
  private static final class Reading {
    final List<String> stages = new ArrayList<>();
    final Set<String> indexes = new LinkedHashSet<>();
    Long keys;
    Long documents;
    Long returned;
    Long millis;
    boolean estimated;
    String stopped;
    boolean scans; // whether a stage of the pipeline, as $lookup, read a whole collection

    // Whether it is a reply it reads: of a plan, of a pipeline after its cursor, or of shards.
    boolean reply(Document reply) {
      if (reply.get(QUERY_PLANNER) instanceof Document planner) {
        plan(planner.get(WINNING_PLAN));
        var statistics = document(reply.get(EXECUTION_STATS));
        count(statistics);
        returned = number(statistics, N_RETURNED);
        millis = number(statistics, "executionTimeMillis");
        estimated = false;
        return true;
      }
      if (reply.get("stages") instanceof List<?> pipeline && !pipeline.isEmpty()) {
        pipeline(pipeline, document(cursor(pipeline.getFirst())));
        return true;
      }
      return reply.get(SHARDS) instanceof Document shards && shards(reply, shards);
    }

    // A pipeline after the cursor it reads with, or whole where it starts with a stage of its own,
    // as $collStats.
    private void pipeline(List<?> pipeline, Document cursor) {
      if (cursor != null) {
        if (cursor.get(QUERY_PLANNER) instanceof Document planner) {
          plan(planner.get(WINNING_PLAN));
        }
        count(document(cursor.get(EXECUTION_STATS)));
      }
      for (var stage : pipeline.subList(cursor == null ? 0 : 1, pipeline.size())) {
        stage(stage);
      }
      // Each stage's time includes the time of those before it, as the stage estimates it.
      var last = document(pipeline.getLast());
      returned = number(last, N_RETURNED);
      millis = number(last, "executionTimeMillisEstimate");
      estimated = millis != null;
    }

    // Each shard's reply in turn, then the stages that merge what they give.
    private boolean shards(Document reply, Document shards) {
      boolean read = false;
      for (var name : shards.names()) {
        read |= shards.get(name) instanceof Document shard && reply(shard);
      }
      if (document(reply.get("splitPipeline")) instanceof Document split) {
        for (var stage : list(split.get("mergerPart"))) {
          stage(stage);
        }
      }
      returned = null; // the router counts neither what the merge returns nor its time
      millis = null;
      estimated = false;
      return read;
    }

    // The stages of a plan, those it reads from first, and the indexes they read.
    void plan(Object node) {
      if (!(node instanceof Document plan)) {
        return;
      }
      plan(plan.get("queryPlan"));
      plan(plan.get("inputStage"));
      for (var input : list(plan.get("inputStages"))) {
        plan(input);
      }
      for (var shard : list(plan.get(SHARDS))) {
        if (shard instanceof Document of) {
          plan(of.get(WINNING_PLAN));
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

    // A stage of the pipeline after what it reads with, which $lookup's reads are counted in.
    void stage(Object stage) {
      if (!(stage instanceof Document named) || named.names().isEmpty()) {
        return;
      }
      stages.add(named.first());
      count(named);
      var collectionScans = number(named, "collectionScans");
      scans |= collectionScans != null && collectionScans > 0;
      for (var index : list(named.get("indexesUsed"))) {
        if (index instanceof String name) {
          indexes.add(name);
        }
      }
    }

    void count(Document statistics) {
      keys = sum(keys, number(statistics, "totalKeysExamined"));
      documents = sum(documents, number(statistics, "totalDocsExamined"));
      stopped(statistics);
    }

    // Why the run stopped before its end, its own or a shard's, as a router's statistics hold them.
    private void stopped(Document statistics) {
      if (statistics == null) {
        return;
      }
      if (Boolean.FALSE.equals(statistics.get("executionSuccess"))) {
        stopped = statistics.get("errorMessage") instanceof String message ? message : "error";
      }
      if (statistics.get("executionStages") instanceof Document execution) {
        for (var shard : list(execution.get(SHARDS))) {
          stopped(document(shard));
        }
      }
    }

    private static List<?> list(Object value) {
      return value instanceof List<?> list ? list : List.of();
    }

    private static Long sum(Long a, Long b) {
      if (a == null) {
        return b;
      }
      return b == null ? a : a + b;
    }

    // What a pipeline's first stage reads with, where the query layer does not take it whole.
    private static Object cursor(Object first) {
      if (!(first instanceof Document stage)) {
        return null;
      }
      return stage.get(stage.has("$cursor") ? "$cursor" : "$geoNearCursor");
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
}
