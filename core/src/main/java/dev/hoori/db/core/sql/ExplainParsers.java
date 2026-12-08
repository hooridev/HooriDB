package dev.hoori.db.core.sql;

import dev.hoori.db.core.sql.Explain.Buffers;
import dev.hoori.db.core.sql.Explain.Detail;
import dev.hoori.db.core.sql.Explain.Finding;
import dev.hoori.db.core.sql.Explain.FindingKind;
import dev.hoori.db.core.sql.Explain.Node;
import dev.hoori.db.core.sql.Explain.Plan;
import dev.hoori.db.core.sql.Explain.Severity;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Parsers for PostgreSQL JSON, MySQL/MariaDB JSON, and MySQL TREE execution plans. */
final class ExplainParsers {

  private static final JsonMapper JSON = JsonMapper.builder().build();

  private static final String COST_INFO = "cost_info";
  private static final String TABLE = "table";
  private static final String NESTED_LOOP = "nested_loop";
  private static final String ORDERING = "ordering_operation";
  private static final String GROUPING = "grouping_operation";
  private static final String FILESORT = "filesort";
  private static final String READ_SORTED_FILE = "read_sorted_file";
  private static final String TEMPORARY_TABLE = "temporary_table";
  private static final String DUPLICATES_REMOVAL = "duplicates_removal";
  private static final String UNION_RESULT = "union_result";
  private static final String BUFFER_RESULT = "buffer_result";
  private static final String WINDOWING = "windowing";
  private static final String BLOCK_NL_JOIN = "block-nl-join";
  private static final String R_LOOPS = "r_loops";
  private static final String R_TOTAL_TIME = "r_total_time_ms";
  private static final String USING_JOIN_BUFFER = "using_join_buffer";
  private static final String FILTER_PREFIX = "filter: ";
  private static final String FILESORT_LABEL = "Filesort";
  private static final String NEVER_EXECUTED = "(never executed)";

  private static final Set<String> KNOWN_MYSQL = Set.of(
      TABLE,
      NESTED_LOOP,
      ORDERING,
      GROUPING,
      FILESORT,
      READ_SORTED_FILE,
      TEMPORARY_TABLE,
      DUPLICATES_REMOVAL,
      UNION_RESULT,
      BUFFER_RESULT,
      WINDOWING,
      BLOCK_NL_JOIN,
      COST_INFO);

  private static final String GROUP_OPERATION = "Operation";
  private static final String GROUP_CONDITIONS = "Conditions";
  private static final String GROUP_INDEX = "Index";
  private static final String GROUP_SORT = "Sort & Memory";
  private static final String GROUP_PARALLEL = "Parallel";
  private static final String GROUP_COST = "Cost";

  private static final Pattern TREE_LINE = Pattern.compile("^(\\s*+)->\\s++(.*+)$");
  private static final String NUMBER = "([-+]?\\d+(?:\\.\\d+)?(?:[eE][-+]?\\d+)?)";
  // A line's estimates and actuals are at its end, where the text of a condition cannot be.
  private static final Pattern TREE_COST =
      Pattern.compile("\\(cost=" + NUMBER + "(?:\\.\\." + NUMBER + ")?\\s+rows=" + NUMBER + "\\)$");
  private static final Pattern TREE_ACTUAL = Pattern.compile("\\(actual time=" + NUMBER + "\\.\\."
      + NUMBER + "\\s+rows=" + NUMBER + "\\s+loops=" + NUMBER + "\\)$");
  // Matched from each "on" after white space: the operation is what comes before the first one.
  private static final Pattern TREE_RELATION =
      Pattern.compile("on\\s++([^\\s('].*+)", Pattern.DOTALL);
  // What MySQL puts after a name, which it writes unquoted, so that the name ends where it begins.
  private static final Pattern AFTER_NAME =
      Pattern.compile(",\\s(?:with|activating|child)\\s|\\s(?:using|over|in)\\s|\\s\\(");
  // Where a condition may begin, whose text may hold an "on" of its own.
  private static final Pattern CONDITION = Pattern.compile("[(']");
  // MySQL 8.0's note after a line's figures, as "[other sub-iterators not shown]".
  private static final Pattern TREE_NOTE = Pattern.compile("\\[[^\\[\\]]*+\\]$");
  // The lines MySQL writes above an input as its heading, with no figures of their own.
  private static final Pattern HEADING =
      Pattern.compile("Hash|Batch input rows|Select #\\d++ \\(subquery in .*\\)");

  private ExplainParsers() {}

  /** Parses PostgreSQL, MySQL, or MariaDB JSON plans, or empty when {@code raw} is not JSON. */
  static Optional<Plan> parseJson(String raw) {
    try {
      var tree = JSON.readTree(raw);
      var pretty = JSON.writerWithDefaultPrettyPrinter().writeValueAsString(tree);
      if (tree.isArray() && !tree.isEmpty()) {
        var first = tree.get(0);
        if (first.has("Plan")) {
          var root = parsePostgresNode(first.get("Plan"), 1);
          var planning = optDouble(first, "Planning Time");
          var execution = optDouble(first, "Execution Time");
          return Optional.of(finalizePlan(root, planning, execution, raw, pretty, true));
        }
      }
      if (tree.isObject() && tree.path("json_schema_version").asString("").startsWith("2.")) {
        return parseMySqlPlan(tree.path("query_plan"), raw, pretty);
      }
      if (tree.isObject() && tree.has("query_block")) {
        var block = tree.get("query_block");
        var root = parseMySqlBlock(block);
        var execution = optDouble(block, R_TOTAL_TIME);
        return Optional.of(finalizePlan(root, null, execution, raw, pretty, true));
      }
    } catch (Exception _) {
      // Fall through to tree or plain text parsing.
    }
    return Optional.empty();
  }

  /**
   * Parses MySQL's JSON of version 2, the default from 9.5, whose nodes are the tree's lines: each
   * its operation with its estimates and actuals, a heading such as "Hash" as a node above it, its
   * inputs below it and the subqueries of its select list beside it.
   */
  private static Optional<Plan> parseMySqlPlan(JsonNode plan, String raw, String pretty) {
    var roots = planNodes(plan);
    Node root = roots.size() == 1 ? roots.getFirst().toNode() : queryPlan(roots);
    return Optional.of(finalizePlan(root, null, root.actualTimeMs(), raw, pretty, true));
  }

  // The node, under its heading, with its inputs, and the subqueries of its select list after it,
  // as EXPLAIN FORMAT=TREE places them.
  private static List<MutableTreeNode> planNodes(JsonNode node) {
    var operation = node.path("operation");
    if (!operation.isString() || operation.asString().isBlank()) {
      throw new IllegalArgumentException("A node of the plan has no operation");
    }
    var cost = planCost(node);
    var actual = planActual(node);
    var made = new MutableTreeNode(treeLabel(operation.asString()), cost, actual);
    for (var input : node.path("inputs")) {
      made.children.addAll(planNodes(input));
    }
    var top = made;
    if (node.path("heading").isString()) {
      // As the one it heads costs, so that its parent's own cost leaves out what is below.
      top = new MutableTreeNode(treeLabel(node.get("heading").asString()), cost, actual);
      top.children.add(made);
    }
    var nodes = new ArrayList<MutableTreeNode>();
    nodes.add(top);
    for (var subquery : node.path("inputs_from_select_list")) {
      nodes.addAll(planNodes(subquery));
    }
    return nodes;
  }

  private static TreeCost planCost(JsonNode node) {
    var total = node.path("estimated_total_cost");
    var rows = node.path("estimated_rows");
    if (!total.isNumber() || !rows.isNumber()) {
      return TreeCost.NONE;
    }
    var first = node.path("estimated_first_row_cost");
    return new TreeCost(
        first.isNumber() ? first.asDouble() : null, total.asDouble(), Math.round(rows.asDouble()));
  }

  // Over all its loops, as a tree line's; a node of an analysis that did not run ran no loop.
  private static TreeActual planActual(JsonNode node) {
    if (!node.has("actual_loops")) {
      return TreeActual.NONE;
    }
    var loops = node.get("actual_loops");
    var last = node.path("actual_last_row_ms");
    if (!loops.isNumber() || loops.asLong() == 0 || !last.isNumber()) {
      return new TreeActual(null, 0.0, 0.0, 0L);
    }
    long n = loops.asLong();
    return new TreeActual(
        node.path("actual_first_row_ms").asDouble() * n,
        last.asDouble() * n,
        node.path("actual_rows").asDouble(),
        n);
  }

  /** Parses MySQL 8 {@code EXPLAIN ANALYZE} or {@code EXPLAIN FORMAT=TREE} output. */
  static Optional<Plan> parseMySqlTree(String raw) {
    var lines = raw.lines().filter(l -> !l.isBlank()).toList();
    if (lines.isEmpty() || !TREE_LINE.matcher(lines.getFirst()).matches()) {
      return Optional.empty();
    }
    var roots = treeRoots(lines);
    if (roots.isEmpty()) {
      return Optional.empty();
    }
    Node root = roots.size() == 1 ? roots.getFirst().toNode() : queryPlan(roots);
    return Optional.of(finalizePlan(root, null, root.actualTimeMs(), raw, raw, false));
  }

  // The nodes at the top of the tree's lines, each with the nodes indented below it.
  private static List<MutableTreeNode> treeRoots(List<String> lines) {
    record Frame(int indent, MutableTreeNode node) {}
    var stack = new ArrayDeque<Frame>();
    var roots = new ArrayList<MutableTreeNode>();
    for (var line : lines) {
      var m = TREE_LINE.matcher(line);
      if (!m.matches()) {
        if (!stack.isEmpty()) {
          // Continuation line of the previous node (e.g. multi-line filter).
          stack.peek().node().extraLines.add(line.strip());
        }
        continue;
      }
      int indent = m.group(1).length();
      var parsed = parseTreeLine(m.group(2).strip());
      while (!stack.isEmpty() && stack.peek().indent() >= indent) {
        stack.pop();
      }
      if (stack.isEmpty()) {
        roots.add(parsed);
      } else {
        stack.peek().node().children.add(parsed);
      }
      stack.push(new Frame(indent, parsed));
    }
    return roots;
  }

  // Several top nodes under one.
  private static Node queryPlan(List<MutableTreeNode> roots) {
    return withSelf(
        new Node(
            "Query Plan",
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            false,
            false,
            List.of(),
            List.of(),
            roots.stream().map(MutableTreeNode::toNode).toList()),
        false);
  }

  /** Computes self metrics, normalized shares, total buffers, and diagnostic findings for a plan. */
  static Plan finalizePlan(
      Node root,
      Double planningTimeMs,
      Double executionTimeMs,
      String raw,
      String formattedRaw,
      boolean json) {
    boolean analyzed = executionTimeMs != null || hasActuals(root);
    double totalTime = totalTime(root, executionTimeMs);
    double totalCost =
        root.totalCost() != null && root.totalCost() > 0 ? root.totalCost() : sumSelfCost(root);
    var allFindings = new ArrayList<Finding>();
    var normalized = applySharesAndFindings(root, totalTime, totalCost, allFindings);
    var buffers = root.buffers() != null && root.buffers().any() ? root.buffers() : null;
    return new Plan(
        normalized,
        planningTimeMs,
        executionTimeMs,
        buffers,
        analyzed,
        raw,
        formattedRaw,
        json,
        List.copyOf(allFindings));
  }

  // The time shares are of: the execution's, else the root's, else the sum of the nodes' own.
  private static double totalTime(Node root, Double executionTimeMs) {
    if (executionTimeMs != null && executionTimeMs > 0) {
      return executionTimeMs;
    }
    if (root.actualTimeMs() != null && root.actualTimeMs() > 0) {
      return root.actualTimeMs();
    }
    return sumSelfTime(root);
  }

  private static Node parsePostgresNode(JsonNode json, int parallelDivisor) {
    var op = text(json, "Node Type", "Step");
    var details = new ArrayList<Detail>();
    var summaryParts = new ArrayList<String>();
    addPostgresOperation(json, details, summaryParts);
    addPostgresConditions(json, details, summaryParts);
    addPostgresSortAndMemory(json, details);
    var workersLaunched = addPostgresParallel(json, details);

    var actualLoops = optLong(json, "Actual Loops");
    double loopFactor =
        actualLoops != null ? (double) actualLoops / Math.max(1, parallelDivisor) : 1.0;
    var removed = sumOptionalLongs(
        optLong(json, "Rows Removed by Filter"),
        optLong(json, "Rows Removed by Join Filter"),
        optLong(json, "Rows Removed by Index Recheck"));
    var buffers = parsePostgresBuffers(json);

    int childDivisor = ("Gather".equals(op) || "Gather Merge".equals(op)) && workersLaunched != null
        ? (int) workersLaunched.longValue() + 1
        : parallelDivisor;
    var children = new ArrayList<Node>();
    var plans = json.get("Plans");
    if (plans != null && plans.isArray()) {
      for (var child : plans) {
        children.add(parsePostgresNode(child, childDivisor));
      }
    }
    var hashBatches = optLong(json, "Hash Batches");
    boolean diskSpill = "Disk".equalsIgnoreCase(optText(json, "Sort Space Type"))
        || spillsTempBlocks(buffers, children)
        || (hashBatches != null && hashBatches > 1);

    var rawNode = new Node(
        op,
        postgresRelation(json),
        String.join(", ", summaryParts),
        optDouble(json, "Startup Cost"),
        optDouble(json, "Total Cost"),
        null,
        null,
        optLong(json, "Plan Rows"),
        optInt(json, "Plan Width"),
        timesLoops(optDouble(json, "Actual Startup Time"), loopFactor),
        timesLoops(optDouble(json, "Actual Total Time"), loopFactor),
        null,
        null,
        optDouble(json, "Actual Rows"),
        actualLoops,
        removed,
        null,
        buffers,
        diskSpill,
        false,
        List.of(),
        List.copyOf(details),
        List.copyOf(children));
    return withSelf(rawNode, false);
  }

  // The relation with its alias where the alias differs.
  private static String postgresRelation(JsonNode json) {
    var relation = optText(json, "Relation Name");
    var alias = optText(json, "Alias");
    if (relation != null && alias != null && !alias.equals(relation)) {
      relation = relation + " (" + alias + ")";
    }
    return relation;
  }

  private static Double timesLoops(Double perLoop, double loopFactor) {
    return perLoop != null ? perLoop * loopFactor : null;
  }

  private static void addPostgresOperation(
      JsonNode json, List<Detail> details, List<String> summaryParts) {
    addDetail(details, GROUP_OPERATION, "Schema", optText(json, "Schema"));
    addDetail(details, GROUP_OPERATION, "Strategy", optText(json, "Strategy"));
    addDetail(details, GROUP_OPERATION, "Subplan", optText(json, "Subplan Name"));
    addDetail(details, GROUP_OPERATION, "Relationship", optText(json, "Parent Relationship"));

    var index = optText(json, "Index Name");
    if (index != null) {
      summaryParts.add("index " + index);
      details.add(new Detail(GROUP_INDEX, GROUP_INDEX, index));
    }
    addDetail(details, GROUP_INDEX, "Scan direction", optText(json, "Scan Direction"));
    addLongDetail(details, GROUP_INDEX, "Heap fetches", optLong(json, "Heap Fetches"));

    var joinType = optText(json, "Join Type");
    if (joinType != null) {
      summaryParts.add(joinType);
      details.add(new Detail(GROUP_OPERATION, "Join type", joinType));
    }
  }

  private static void addPostgresConditions(
      JsonNode json, List<Detail> details, List<String> summaryParts) {
    var filter = optText(json, "Filter");
    if (filter != null) {
      summaryParts.add(FILTER_PREFIX + filter);
      details.add(new Detail(GROUP_CONDITIONS, "Filter", filter));
    }
    var indexCond = optText(json, "Index Cond");
    if (indexCond != null) {
      summaryParts.add("cond: " + indexCond);
      details.add(new Detail(GROUP_CONDITIONS, "Index condition", indexCond));
    }
    addDetail(details, GROUP_CONDITIONS, "Hash condition", optText(json, "Hash Cond"));
    addDetail(details, GROUP_CONDITIONS, "Merge condition", optText(json, "Merge Cond"));
    addDetail(details, GROUP_CONDITIONS, "Join filter", optText(json, "Join Filter"));
    addDetail(details, GROUP_CONDITIONS, "Recheck condition", optText(json, "Recheck Cond"));
    addDetail(details, GROUP_CONDITIONS, "One-time filter", optText(json, "One-Time Filter"));
    addArrayDetail(details, GROUP_CONDITIONS, "Group key", json.get("Group Key"));
    addArrayDetail(details, GROUP_CONDITIONS, "Output", json.get("Output"));
  }

  private static void addPostgresSortAndMemory(JsonNode json, List<Detail> details) {
    addArrayDetail(details, GROUP_SORT, "Sort key", json.get("Sort Key"));
    addDetail(details, GROUP_SORT, "Sort method", optText(json, "Sort Method"));
    var sortSpaceType = optText(json, "Sort Space Type");
    var sortSpaceUsed = optLong(json, "Sort Space Used");
    if (sortSpaceType != null || sortSpaceUsed != null) {
      details.add(new Detail(GROUP_SORT, "Sort space", sortSpace(sortSpaceUsed, sortSpaceType)));
    }
    addLongDetail(details, GROUP_SORT, "Hash batches", optLong(json, "Hash Batches"));
    addLongDetail(details, GROUP_SORT, "Hash buckets", optLong(json, "Hash Buckets"));
    var peakMemory = optLong(json, "Peak Memory Usage");
    if (peakMemory != null) {
      details.add(new Detail(GROUP_SORT, "Peak memory", formatLong(peakMemory) + " kB"));
    }
  }

  // As "4,096 kB (Disk)", "4,096 kB" or "Disk".
  private static String sortSpace(Long used, String type) {
    if (used == null) {
      return type;
    }
    var space = formatLong(used) + " kB";
    return type != null ? space + " (" + type + ")" : space;
  }

  // The workers launched, which a Gather divides its children's loops by.
  private static Long addPostgresParallel(JsonNode json, List<Detail> details) {
    var workersLaunched = optLong(json, "Workers Launched");
    addLongDetail(details, GROUP_PARALLEL, "Workers planned", optLong(json, "Workers Planned"));
    addLongDetail(details, GROUP_PARALLEL, "Workers launched", workersLaunched);
    if (optBool(json, "Parallel Aware")) {
      details.add(new Detail(GROUP_PARALLEL, "Parallel aware", "Yes"));
    }
    return workersLaunched;
  }

  // A node's buffers count its children's too: only temp blocks of its own are its spill.
  private static boolean spillsTempBlocks(Buffers buffers, List<Node> children) {
    if (buffers == null) {
      return false;
    }
    long childTemp = 0;
    for (var child : children) {
      if (child.buffers() != null) {
        childTemp += child.buffers().tempRead() + child.buffers().tempWritten();
      }
    }
    return buffers.tempRead() + buffers.tempWritten() > childTemp;
  }

  private static Buffers parsePostgresBuffers(JsonNode json) {
    long sharedHit = zeroLong(json, "Shared Hit Blocks");
    long sharedRead = zeroLong(json, "Shared Read Blocks");
    long sharedDirtied = zeroLong(json, "Shared Dirtied Blocks");
    long sharedWritten = zeroLong(json, "Shared Written Blocks");
    long localHit = zeroLong(json, "Local Hit Blocks");
    long localRead = zeroLong(json, "Local Read Blocks");
    long tempRead = zeroLong(json, "Temp Read Blocks");
    long tempWritten = zeroLong(json, "Temp Written Blocks");
    var buffers = new Buffers(
        sharedHit,
        sharedRead,
        sharedDirtied,
        sharedWritten,
        localHit,
        localRead,
        tempRead,
        tempWritten);
    return buffers.any() ? buffers : null;
  }

  private static Node parseMySqlBlock(JsonNode block) {
    var cost = block.has(COST_INFO) ? optDouble(block.get(COST_INFO), "query_cost") : null;
    var actualTime = optDouble(block, R_TOTAL_TIME);
    var loops = optLong(block, R_LOOPS);
    var details = new ArrayList<Detail>();
    var selectId = optLong(block, "select_id");
    if (selectId != null) {
      details.add(new Detail(GROUP_OPERATION, "Select ID", formatLong(selectId)));
    }
    var children = new ArrayList<Node>();
    collectMySqlChildren(block, children);
    var node = new Node(
        "Query Block",
        null,
        null,
        null,
        cost,
        null,
        null,
        null,
        null,
        null,
        actualTime,
        null,
        null,
        null,
        loops,
        null,
        null,
        null,
        false,
        false,
        List.of(),
        List.copyOf(details),
        List.copyOf(children));
    return withSelf(node, true);
  }

  private static void collectMySqlChildren(JsonNode node, List<Node> into) {
    if (node == null || !node.isObject()) {
      return;
    }
    if (node.has(TABLE)) {
      into.add(parseMySqlTable(node.get(TABLE), null));
    }
    if (node.has(BLOCK_NL_JOIN)) {
      into.add(parseMariaDbJoinBuffer(node.get(BLOCK_NL_JOIN)));
    }
    if (node.has(NESTED_LOOP) && node.get(NESTED_LOOP).isArray()) {
      collectMySqlNestedLoop(node.get(NESTED_LOOP), into);
    }
    collectMySqlOperators(node, into);
    for (var field : node.properties()) {
      if (!KNOWN_MYSQL.contains(field.getKey())) {
        collectMySqlValue(field.getValue(), into);
      }
    }
  }

  // The tables joined, under a Nested Loop where they are more than one.
  private static void collectMySqlNestedLoop(JsonNode items, List<Node> into) {
    var joined = new ArrayList<Node>();
    // MySQL's prefix_cost is the cost of the join so far: each table's own is its increment.
    double previous = 0;
    Double prefixTotal = null;
    for (var item : items) {
      var table = item.get(TABLE);
      var prefix = table != null && table.has(COST_INFO)
          ? optDouble(table.get(COST_INFO), "prefix_cost")
          : null;
      if (prefix != null) {
        joined.add(parseMySqlTable(table, prefix - previous));
        previous = prefix;
        prefixTotal = prefix;
      } else {
        collectMySqlChildren(item, joined);
      }
    }
    if (joined.size() > 1) {
      into.add(withSelf(
          new Node(
              "Nested Loop",
              null,
              null,
              null,
              prefixTotal != null ? prefixTotal : sumTotalCost(joined),
              0.0,
              null,
              null,
              null,
              null,
              sumActualTime(joined),
              0.0,
              null,
              null,
              null,
              null,
              null,
              null,
              false,
              false,
              List.of(),
              List.of(),
              List.copyOf(joined)),
          true));
    } else {
      into.addAll(joined);
    }
  }

  private static void collectMySqlOperators(JsonNode node, List<Node> into) {
    if (node.has(ORDERING)) {
      into.add(parseMySqlOperator("Sort", node.get(ORDERING), false));
    }
    if (node.has(GROUPING)) {
      into.add(parseMySqlOperator("Group", node.get(GROUPING), false));
    }
    if (node.has(FILESORT)) {
      into.add(parseMySqlFilesort(node.get(FILESORT)));
    }
    if (node.has(READ_SORTED_FILE)) {
      collectMySqlChildren(node.get(READ_SORTED_FILE), into);
    }
    if (node.has(TEMPORARY_TABLE)) {
      into.add(parseMySqlOperator("Temporary Table", node.get(TEMPORARY_TABLE), true));
    }
    if (node.has(DUPLICATES_REMOVAL)) {
      into.add(parseMySqlOperator("Distinct", node.get(DUPLICATES_REMOVAL), false));
    }
    if (node.has(UNION_RESULT)) {
      into.add(parseMySqlOperator("Union", node.get(UNION_RESULT), false));
    }
    if (node.has(BUFFER_RESULT)) {
      into.add(parseMySqlOperator("Buffer Result", node.get(BUFFER_RESULT), false));
    }
    if (node.has(WINDOWING)) {
      into.add(parseMySqlOperator("Window", node.get(WINDOWING), false));
    }
  }

  private static Node parseMySqlOperator(String op, JsonNode json, boolean alwaysTemp) {
    var details = new ArrayList<Detail>();
    var summary = new ArrayList<String>();
    boolean filesort = optBool(json, "using_filesort");
    boolean temp = alwaysTemp || optBool(json, "using_temporary_table");
    if (filesort) {
      summary.add(FILESORT);
      details.add(new Detail(GROUP_SORT, FILESORT_LABEL, "Yes"));
    }
    if (temp) {
      summary.add("temporary table");
      details.add(new Detail(GROUP_SORT, "Temporary table", "Yes"));
    }
    var sortCost = json.has(COST_INFO) ? optDouble(json.get(COST_INFO), "sort_cost") : null;
    if (sortCost != null) {
      details.add(
          new Detail(GROUP_COST, "Sort cost", String.format(Locale.ROOT, "%.2f", sortCost)));
    }
    var actualTime = optDouble(json, R_TOTAL_TIME);
    var loops = optLong(json, R_LOOPS);
    var inner = new ArrayList<Node>();
    collectMySqlChildren(json, inner);
    var node = new Node(
        op,
        null,
        String.join(", ", summary),
        null,
        sortCost,
        sortCost,
        null,
        null,
        null,
        null,
        actualTime,
        null,
        null,
        null,
        loops,
        null,
        null,
        null,
        false, // a temporary table may stay in memory: no evidence of a spill
        false,
        List.of(),
        List.copyOf(details),
        List.copyOf(inner));
    return withSelf(node, true);
  }

  // MariaDB's join of a table through a join buffer: the buffer's condition, loops and time, with
  // the table it joins below it.
  private static Node parseMariaDbJoinBuffer(JsonNode json) {
    var details = new ArrayList<Detail>();
    var summary = new ArrayList<String>();
    var joinType = optText(json, "join_type");
    addDetail(details, GROUP_OPERATION, "Join type", joinType);
    addDetail(details, GROUP_SORT, "Buffer type", optText(json, "buffer_type"));
    addDetail(details, GROUP_SORT, "Buffer size", optText(json, "buffer_size"));
    addDetail(details, GROUP_INDEX, "MRR type", optText(json, "mrr_type"));
    var cond = optText(json, "attached_condition");
    if (cond != null) {
      summary.add(FILTER_PREFIX + cond);
      details.add(new Detail(GROUP_CONDITIONS, "Attached condition", cond));
    }
    // Its r_loops counts the row combinations that came in, not scans of the table.
    var incoming = optLong(json, R_LOOPS);
    if (incoming != null) {
      details.add(new Detail(GROUP_OPERATION, "Incoming row combinations", formatLong(incoming)));
    }
    var effective = optDouble(json, "r_effective_rows");
    if (effective != null) {
      details.add(new Detail(
          GROUP_OPERATION, "Effective rows", String.format(Locale.ROOT, "%.2f", effective)));
    }
    var unpack = optDouble(json, "r_unpack_time_ms");
    var other = optDouble(json, "r_other_time_ms");
    var selfTime = sumOptionalDoubles(unpack, other);
    var inner = new ArrayList<Node>();
    collectMySqlChildren(json, inner);
    var innerTime = sumActualTime(inner);
    var actualTime = sumOptionalDoubles(selfTime, innerTime);
    // Batched Key Access joins by an index; the others find none for the join.
    boolean bka = joinType != null && joinType.startsWith("BKA");
    var node = new Node(
        bka ? "Batched Key Access" : "Block Nested Loop",
        null,
        String.join(", ", summary),
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        actualTime,
        selfTime,
        null,
        null,
        null,
        null,
        optDouble(json, "r_filtered"),
        null,
        false,
        !bka,
        List.of(),
        List.copyOf(details),
        List.copyOf(inner));
    return withSelf(node, true);
  }

  private static Node parseMySqlFilesort(JsonNode json) {
    var details = new ArrayList<Detail>();
    var summary = new ArrayList<String>();
    var sortKey = optText(json, "sort_key");
    if (sortKey != null) {
      summary.add("by " + sortKey);
      details.add(new Detail(GROUP_SORT, "Sort key", sortKey));
    }
    if (optBool(json, "r_used_priority_queue")) {
      details.add(new Detail(GROUP_SORT, "Priority queue", "Yes"));
    }
    var limit = optLong(json, "r_limit");
    if (limit != null) {
      details.add(new Detail(GROUP_SORT, "Limit", formatLong(limit)));
    }
    var actualTime = optDouble(json, R_TOTAL_TIME);
    var loops = optLong(json, R_LOOPS);
    var outputRows = optDouble(json, "r_output_rows");
    var inner = new ArrayList<Node>();
    collectMySqlChildren(json, inner);
    var node = new Node(
        FILESORT_LABEL,
        null,
        String.join(", ", summary),
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        actualTime,
        null,
        null,
        outputRows,
        loops,
        null,
        null,
        null,
        false,
        false,
        List.of(),
        List.copyOf(details),
        List.copyOf(inner));
    return withSelf(node, true);
  }

  private static void collectMySqlValue(JsonNode value, List<Node> into) {
    if (value.isArray()) {
      for (var item : value) {
        collectMySqlChildren(item, into);
      }
    } else {
      collectMySqlChildren(value, into);
    }
  }

  // ownCost, where not null, is the table's share of its join's prefix cost.
  private static Node parseMySqlTable(JsonNode t, Double ownCost) {
    var access = text(t, "access_type", "scan");
    var details = new ArrayList<Detail>();
    var summaryParts = new ArrayList<String>();

    details.add(new Detail(GROUP_OPERATION, "Access type", access));
    addMySqlTableIndex(t, details, summaryParts);
    var attachedCond = optText(t, "attached_condition");
    if (attachedCond != null) {
      summaryParts.add(FILTER_PREFIX + attachedCond);
      details.add(new Detail(GROUP_CONDITIONS, "Attached condition", attachedCond));
    }
    addDetail(details, GROUP_OPERATION, "Message", optText(t, "message"));
    boolean joinBuffer = addMySqlTableExtras(t, details, summaryParts);

    var rows = optLong(t, "rows_examined_per_scan");
    if (rows == null) {
      rows = optLong(t, "rows");
    }
    var filtered = optDouble(t, "r_filtered");
    if (filtered == null) {
      filtered = optDouble(t, "filtered");
    }
    var actualTime = optDouble(t, R_TOTAL_TIME);
    if (actualTime == null) {
      actualTime = optDouble(t, "r_table_time_ms");
    }
    var costs = mySqlTableCosts(t, ownCost, details);

    var inner = new ArrayList<Node>();
    collectMySqlChildren(t.get("materialized_from_subquery"), inner);
    collectMySqlChildren(t.get("materialized"), inner);
    if (t.has("attached_subqueries")) {
      collectMySqlValue(t.get("attached_subqueries"), inner);
    }

    return new Node(
        "ALL".equalsIgnoreCase(access) ? "Full Table Scan (ALL)" : "Scan (" + access + ")",
        optText(t, "table_name"),
        String.join(", ", summaryParts),
        null,
        costs.total(),
        costs.self(),
        null,
        rows,
        null,
        null,
        actualTime,
        actualTime,
        null,
        optDouble(t, "r_rows"),
        optLong(t, R_LOOPS),
        null,
        filtered,
        null,
        false, // a temporary table may stay in memory: no evidence of a spill
        joinBuffer,
        List.of(),
        List.copyOf(details),
        List.copyOf(inner));
  }

  private static void addMySqlTableIndex(
      JsonNode t, List<Detail> details, List<String> summaryParts) {
    var key = optText(t, "key");
    if (key != null) {
      summaryParts.add("key " + key);
      details.add(new Detail(GROUP_INDEX, "Key", key));
    }
    addArrayDetail(details, GROUP_INDEX, "Used key parts", t.get("used_key_parts"));
    addArrayDetail(details, GROUP_INDEX, "Possible keys", t.get("possible_keys"));
    addDetail(details, GROUP_INDEX, "Key length", optText(t, "key_length"));
    addArrayDetail(details, GROUP_INDEX, "Ref", t.get("ref"));
    if (optBool(t, "using_index")) {
      summaryParts.add("covering index");
      details.add(new Detail(GROUP_INDEX, "Covering index", "Yes"));
    }
  }

  // Filesort, temporary table and join buffer; whether it joins through a join buffer for want of
  // an index.
  private static boolean addMySqlTableExtras(
      JsonNode t, List<Detail> details, List<String> summaryParts) {
    if (optBool(t, "using_filesort")) {
      summaryParts.add(FILESORT);
      details.add(new Detail(GROUP_SORT, FILESORT_LABEL, "Yes"));
    }
    if (optBool(t, "using_temporary_table")) {
      summaryParts.add("temporary table");
      details.add(new Detail(GROUP_SORT, "Temporary table", "Yes"));
    }
    var joinBufText = optText(t, USING_JOIN_BUFFER);
    boolean joinBuffer = joinBufText != null || optBool(t, USING_JOIN_BUFFER);
    if (joinBuffer) {
      summaryParts.add("join buffer");
      details.add(new Detail(GROUP_SORT, "Join buffer", joinBufText != null ? joinBufText : "Yes"));
    }
    // Batched Key Access buffers the rows it looks up by an index.
    return joinBuffer && (joinBufText == null || !joinBufText.contains("Batched Key Access"));
  }

  private record Costs(Double self, Double total) {}

  // The table's own cost and its total, with cost_info's parts as details.
  private static Costs mySqlTableCosts(JsonNode t, Double ownCost, List<Detail> details) {
    Double selfCost = null;
    Double totalCost = null;
    if (t.has(COST_INFO)) {
      var ci = t.get(COST_INFO);
      var readCost = optDouble(ci, "read_cost");
      var evalCost = optDouble(ci, "eval_cost");
      var prefixCost = optDouble(ci, "prefix_cost");
      addCostDetail(details, "Read cost", readCost);
      addCostDetail(details, "Eval cost", evalCost);
      addCostDetail(details, "Prefix cost", prefixCost);
      addDetail(details, GROUP_COST, "Data read per join", optText(ci, "data_read_per_join"));
      selfCost = sumOptionalDoubles(readCost, evalCost);
      totalCost = prefixCost != null ? prefixCost : selfCost;
    }
    if (ownCost != null) {
      // Its prefix cost, the join's so far, stays a detail.
      return new Costs(ownCost, ownCost);
    }
    return new Costs(selfCost, totalCost);
  }

  private static void addCostDetail(List<Detail> details, String name, Double cost) {
    if (cost != null) {
      details.add(new Detail(GROUP_COST, name, String.format(Locale.ROOT, "%.2f", cost)));
    }
  }

  // A tree line's estimate: its cost, startup to total, and the rows it gives.
  private record TreeCost(Double startup, Double total, Long rows) {
    static final TreeCost NONE = new TreeCost(null, null, null);
  }

  // A tree line's measures over all its loops; its rows an average per loop.
  private record TreeActual(Double startup, Double total, Double rows, Long loops) {
    static final TreeActual NONE = new TreeActual(null, null, null, null);
  }

  // A tree line's operation, with the relation it reads and what else it says.
  private record TreeLabel(
      String operation, String relation, String detail, List<Detail> details) {}

  private static final class MutableTreeNode {
    final TreeLabel label;
    final TreeCost cost;
    final TreeActual actual;
    final List<String> extraLines = new ArrayList<>();
    final List<MutableTreeNode> children = new ArrayList<>();

    MutableTreeNode(TreeLabel label, TreeCost cost, TreeActual actual) {
      this.label = label;
      this.cost = cost;
      this.actual = actual;
    }

    // A heading of no figures of its own over one line, as "-> Hash", has that line's figures, as
    // a heading of version 2's JSON, so that its parent's own share leaves out what is below.
    private boolean heading() {
      return cost.equals(TreeCost.NONE)
          && actual.equals(TreeActual.NONE)
          && children.size() == 1
          && HEADING.matcher(label.operation()).matches();
    }

    private TreeCost estimate() {
      return heading() ? children.getFirst().estimate() : cost;
    }

    private TreeActual measured() {
      return heading() ? children.getFirst().measured() : actual;
    }

    Node toNode() {
      var allDetails = new ArrayList<>(label.details());
      if (!extraLines.isEmpty()) {
        allDetails.add(new Detail(GROUP_CONDITIONS, "Details", String.join(" ", extraLines)));
      }
      var kids = children.stream().map(MutableTreeNode::toNode).toList();
      var estimated = estimate();
      var ran = measured();
      var node = new Node(
          label.operation(),
          label.relation(),
          label.detail(),
          estimated.startup(),
          estimated.total(),
          null,
          null,
          estimated.rows(),
          null,
          ran.startup(),
          ran.total(),
          null,
          null,
          ran.rows(),
          ran.loops(),
          null,
          null,
          null,
          false,
          false,
          List.of(),
          List.copyOf(allDetails),
          kids);
      return withSelf(node, false);
    }
  }

  private static MutableTreeNode parseTreeLine(String body) {
    var desc = body;
    var note = "";
    var noted = TREE_NOTE.matcher(desc);
    if (noted.find()) {
      note = " " + noted.group();
      desc = desc.substring(0, noted.start()).strip();
    }
    var actual = TreeActual.NONE;
    var actualMatcher = TREE_ACTUAL.matcher(desc);
    if (actualMatcher.find()) {
      actual = treeActual(actualMatcher);
      desc = without(desc, actualMatcher);
    } else if (desc.endsWith(NEVER_EXECUTED)) {
      actual = new TreeActual(null, 0.0, 0.0, 0L);
      desc = desc.substring(0, desc.length() - NEVER_EXECUTED.length()).strip();
    }
    var cost = TreeCost.NONE;
    var costMatcher = TREE_COST.matcher(desc);
    if (costMatcher.find()) {
      cost = treeCost(costMatcher);
      desc = without(desc, costMatcher);
    }
    return new MutableTreeNode(treeLabel(desc + note), cost, actual);
  }

  // The text without what the matcher found.
  private static String without(String desc, Matcher found) {
    return (desc.substring(0, found.start()) + desc.substring(found.end())).strip();
  }

  private static TreeActual treeActual(Matcher m) {
    double startPerLoop = parseDoubleSafe(m.group(1));
    double totalPerLoop = parseDoubleSafe(m.group(2));
    var rows = parseDoubleSafe(m.group(3)); // an average, as 0.1 over 1000 loops
    long loops = Math.round(parseDoubleSafe(m.group(4))); // 1e+06 from a million on
    return new TreeActual(startPerLoop * loops, totalPerLoop * loops, rows, loops);
  }

  private static TreeCost treeCost(Matcher m) {
    long rows = Math.round(parseDoubleSafe(m.group(3)));
    return m.group(2) != null
        ? new TreeCost(parseDoubleSafe(m.group(1)), parseDoubleSafe(m.group(2)), rows)
        : new TreeCost(null, parseDoubleSafe(m.group(1)), rows);
  }

  private static TreeLabel treeLabel(String desc) {
    int colon = desc.indexOf(':');
    if (colon > 0
        && (desc.startsWith("Filter:")
            || desc.startsWith("Sort:")
            || desc.startsWith("Limit:")
            || desc.startsWith("Aggregate:")
            || desc.startsWith("Group aggregate:"))) {
      var operation = desc.substring(0, colon).strip();
      var detail = desc.substring(colon + 1).strip();
      return new TreeLabel(
          operation, null, detail, List.of(new Detail(GROUP_CONDITIONS, operation, detail)));
    }
    var relMatcher = relation(desc);
    if (relMatcher == null) {
      return new TreeLabel(desc, null, null, List.of());
    }
    var operation = desc.substring(0, relMatcher.regionStart()).strip();
    var named = relMatcher.group(1);
    int end = nameEnd(named);
    var relation = named.substring(0, end).strip();
    var access = named.substring(end).replaceFirst("^[,\\s]++", "");
    if (access.isBlank()) {
      return new TreeLabel(operation, relation, null, List.of());
    }
    var detail = access.strip();
    return new TreeLabel(
        operation, relation, detail, List.of(new Detail(GROUP_INDEX, "Access", detail)));
  }

  // Where a name ends: at its ">" where it is one of MySQL's own, as <temporary>, else where what
  // MySQL puts after a name begins, or at the end.
  private static int nameEnd(String named) {
    int close = named.indexOf('>');
    if (named.startsWith("<") && close > 0) {
      return close + 1;
    }
    var after = AFTER_NAME.matcher(named);
    return after.find() ? after.start() : named.length();
  }

  // The first "on <name>" after white space and before any condition, or null.
  private static Matcher relation(String desc) {
    var matcher = TREE_RELATION.matcher(desc);
    var condition = CONDITION.matcher(desc);
    int conditions = condition.find() ? condition.start() : desc.length();
    for (int at = desc.indexOf("on", 1);
        at > 0 && at < conditions;
        at = desc.indexOf("on", at + 1)) {
      if (Character.isWhitespace(desc.charAt(at - 1))
          && matcher.region(at, desc.length()).matches()) {
        return matcher;
      }
    }
    return null;
  }

  private static Node withSelf(Node node, boolean keepExistingSelf) {
    var selfCost = keepExistingSelf && node.selfCost() != null
        ? node.selfCost()
        : exclusive(node.totalCost(), node.children().stream().map(Node::totalCost));
    var selfTime = keepExistingSelf && node.selfTimeMs() != null
        ? node.selfTimeMs()
        : exclusive(node.actualTimeMs(), node.children().stream().map(Node::actualTimeMs));
    return new Node(
        node.operation(),
        node.relation(),
        node.detail(),
        node.startupCost(),
        node.totalCost(),
        selfCost,
        node.costShare(),
        node.planRows(),
        node.planWidth(),
        node.actualStartupTimeMs(),
        node.actualTimeMs(),
        selfTime,
        node.timeShare(),
        node.actualRows(),
        node.actualLoops(),
        node.rowsRemovedByFilter(),
        node.filteredPercent(),
        node.buffers(),
        node.diskSpill(),
        node.joinBuffer(),
        node.findings(),
        node.details(),
        node.children());
  }

  // What of the total is the node's own, past its children's; null without a total.
  private static Double exclusive(Double total, Stream<Double> children) {
    if (total == null) {
      return null;
    }
    return Math.max(
        0.0,
        total
            - children.filter(Objects::nonNull).mapToDouble(Double::doubleValue).sum());
  }

  private static Node applySharesAndFindings(
      Node node, double totalTime, double totalCost, List<Finding> allFindings) {
    Double timeShare = node.selfTimeMs() != null && totalTime > 0
        ? Math.clamp(node.selfTimeMs() / totalTime, 0.0, 1.0)
        : null;
    Double costShare = node.selfCost() != null && totalCost > 0
        ? Math.clamp(node.selfCost() / totalCost, 0.0, 1.0)
        : null;
    var children = node.children().stream()
        .map(c -> applySharesAndFindings(c, totalTime, totalCost, allFindings))
        .toList();
    var withShares = new Node(
        node.operation(),
        node.relation(),
        node.detail(),
        node.startupCost(),
        node.totalCost(),
        node.selfCost(),
        costShare,
        node.planRows(),
        node.planWidth(),
        node.actualStartupTimeMs(),
        node.actualTimeMs(),
        node.selfTimeMs(),
        timeShare,
        node.actualRows(),
        node.actualLoops(),
        node.rowsRemovedByFilter(),
        node.filteredPercent(),
        node.buffers(),
        node.diskSpill(),
        node.joinBuffer(),
        List.of(),
        node.details(),
        children);
    var findings = diagnose(withShares);
    allFindings.addAll(findings);
    return new Node(
        withShares.operation(),
        withShares.relation(),
        withShares.detail(),
        withShares.startupCost(),
        withShares.totalCost(),
        withShares.selfCost(),
        withShares.costShare(),
        withShares.planRows(),
        withShares.planWidth(),
        withShares.actualStartupTimeMs(),
        withShares.actualTimeMs(),
        withShares.selfTimeMs(),
        withShares.timeShare(),
        withShares.actualRows(),
        withShares.actualLoops(),
        withShares.rowsRemovedByFilter(),
        withShares.filteredPercent(),
        withShares.buffers(),
        withShares.diskSpill(),
        withShares.joinBuffer(),
        List.copyOf(findings),
        withShares.details(),
        children);
  }

  private static List<Finding> diagnose(Node node) {
    var findings = new ArrayList<Finding>();
    diagnoseFullScan(node, findings);
    diagnoseDiskSpill(node, findings);
    diagnoseRowEstimate(node, findings);
    diagnoseFilterDiscard(node, findings);
    diagnoseHighLoops(node, findings);
    if (node.joinBuffer()) {
      findings.add(new Finding(
          Severity.WARNING,
          FindingKind.JOIN_BUFFER,
          "Join without index",
          "Uses a join buffer because no usable index was found on the join column."));
    }
    return findings;
  }

  private static void diagnoseFullScan(Node node, List<Finding> findings) {
    var op = node.operation();
    var lower = op.toLowerCase(Locale.ROOT);
    boolean fullTable = "Seq Scan".equals(op)
        || "Full Table Scan (ALL)".equals(op)
        || lower.contains("table scan")
        || op.contains("Seq Scan");
    boolean fullIndex = "Scan (index)".equals(op) || lower.contains("full index scan");
    if (!fullTable && !fullIndex) {
      return;
    }
    Long rows = node.totalActualRows() != null ? node.totalActualRows() : node.planRows();
    boolean largeRows = rows != null && rows >= 1_000;
    boolean largeCost = node.totalCost() != null && node.totalCost() >= 100.0;
    boolean noMetrics = rows == null && node.totalCost() == null;
    if (!largeRows && !largeCost && !noMetrics) {
      return;
    }
    var share = node.primaryShare();
    var severity = (share != null && share >= 0.5 && rows != null && rows >= 10_000)
        ? Severity.CRITICAL
        : Severity.WARNING;
    var what = fullIndex ? "Full index scan" : "Full table scan";
    var detail = rows != null
        ? String.format(
            Locale.ROOT,
            "Reads %,d rows sequentially; check selective WHERE or JOIN columns for an index.",
            rows)
        : "Reads the relation sequentially without an index.";
    findings.add(new Finding(severity, FindingKind.FULL_SCAN, what, detail));
  }

  private static void diagnoseDiskSpill(Node node, List<Finding> findings) {
    if (!node.diskSpill()) {
      return;
    }
    var buffers = node.buffers();
    String detail;
    if (buffers != null && buffers.tempSpill()) {
      detail = String.format(
          Locale.ROOT,
          "Spilled temporary data to disk (temp read %,d, written %,d blocks); consider increasing"
              + " work_mem or reducing input rows.",
          buffers.tempRead(),
          buffers.tempWritten());
    } else {
      detail = "Spilled sort or hash state to disk; consider increasing work_mem or indexing"
          + " sort/join keys.";
    }
    findings.add(new Finding(Severity.CRITICAL, FindingKind.DISK_SPILL, "Spills to disk", detail));
  }

  private static void diagnoseRowEstimate(Node node, List<Finding> findings) {
    // A node never executed, as an inner side never reached, has no rows to compare.
    if (node.planRows() == null
        || node.actualRows() == null
        || (node.actualLoops() != null && node.actualLoops() == 0)) {
      return;
    }
    long est = node.planRows();
    long act = Math.round(node.actualRows());
    if (Math.max(est, act) < 100) {
      return;
    }
    double ratio = Math.max(
        (double) Math.max(1L, act) / Math.max(1L, est),
        (double) Math.max(1L, est) / Math.max(1L, act));
    if (ratio < 10.0) {
      return;
    }
    boolean under = act > est;
    var severity = ratio >= 100.0 ? Severity.CRITICAL : Severity.WARNING;
    findings.add(new Finding(
        severity,
        FindingKind.ROW_ESTIMATE,
        under ? "Row count underestimated" : "Row count overestimated",
        String.format(
            Locale.ROOT,
            "Estimated %,d rows, actual %,d (%.0f× %s); table statistics may be stale — consider"
                + " running ANALYZE.",
            est,
            act,
            ratio,
            under ? "underestimated" : "overestimated")));
  }

  private static void diagnoseFilterDiscard(Node node, List<Finding> findings) {
    // PostgreSQL removes rows per loop, as it keeps them: both over all loops here.
    long loops = node.actualLoops() != null ? node.actualLoops() : 1L;
    long removed = node.rowsRemovedByFilter() != null ? node.rowsRemovedByFilter() * loops : 0L;
    if (removed >= 1_000) {
      long kept = node.totalActualRows() != null ? node.totalActualRows() : 0L;
      if (removed >= 10L * Math.max(1L, kept)) {
        long read = removed + kept;
        double pct = read > 0 ? (100.0 * removed / read) : 100.0;
        findings.add(new Finding(
            Severity.WARNING,
            FindingKind.FILTER_DISCARD,
            "Filter discards most rows",
            String.format(
                Locale.ROOT,
                "Removed %,d rows (%.0f%% of rows read); a more selective or composite index may"
                    + " eliminate this work.",
                removed,
                pct)));
        return;
      }
    }
    Long rows = node.totalActualRows() != null ? node.totalActualRows() : node.planRows();
    if (node.filteredPercent() != null
        && node.filteredPercent() <= 20.0
        && rows != null
        && rows >= 1_000) {
      findings.add(new Finding(
          Severity.WARNING,
          FindingKind.FILTER_DISCARD,
          "Low filter selectivity",
          String.format(
              Locale.ROOT,
              "Only %.1f%% of %,d scanned rows match the filter; consider indexing the filtered"
                  + " columns.",
              node.filteredPercent(),
              rows)));
    }
  }

  private static void diagnoseHighLoops(Node node, List<Finding> findings) {
    if (node.actualLoops() == null || node.actualLoops() < 1_000) {
      return;
    }
    boolean noticeable = node.selfTimeMs() == null
        || node.selfTimeMs() >= 1.0
        || (node.timeShare() != null && node.timeShare() >= 0.15);
    if (!noticeable) {
      return;
    }
    var severity =
        node.actualLoops() >= 10_000 || (node.timeShare() != null && node.timeShare() >= 0.40)
            ? Severity.CRITICAL
            : Severity.WARNING;
    var timeNote = node.actualTimeMs() != null
        ? String.format(Locale.ROOT, " (total %.2f ms)", node.actualTimeMs())
        : "";
    findings.add(new Finding(
        severity,
        FindingKind.HIGH_LOOPS,
        "High loop count",
        String.format(
            Locale.ROOT,
            "Executed %,d times%s; a hash or merge join may avoid repeated lookups.",
            node.actualLoops(),
            timeNote)));
  }

  private static boolean hasActuals(Node node) {
    if (node.actualTimeMs() != null || node.actualRows() != null) {
      return true;
    }
    for (var c : node.children()) {
      if (hasActuals(c)) {
        return true;
      }
    }
    return false;
  }

  private static double sumSelfTime(Node node) {
    double sum = node.selfTimeMs() != null ? node.selfTimeMs() : 0.0;
    for (var c : node.children()) {
      sum += sumSelfTime(c);
    }
    return sum;
  }

  private static double sumSelfCost(Node node) {
    double sum = node.selfCost() != null ? node.selfCost() : 0.0;
    for (var c : node.children()) {
      sum += sumSelfCost(c);
    }
    return sum;
  }

  private static Double sumTotalCost(List<Node> nodes) {
    double sum = 0;
    boolean any = false;
    for (var n : nodes) {
      if (n.totalCost() != null) {
        sum += n.totalCost();
        any = true;
      }
    }
    return any ? sum : null;
  }

  private static Double sumActualTime(List<Node> nodes) {
    double sum = 0;
    boolean any = false;
    for (var n : nodes) {
      if (n.actualTimeMs() != null) {
        sum += n.actualTimeMs();
        any = true;
      }
    }
    return any ? sum : null;
  }

  private static void addDetail(List<Detail> list, String group, String name, String value) {
    if (value != null && !value.isEmpty()) {
      list.add(new Detail(group, name, value));
    }
  }

  private static void addLongDetail(List<Detail> list, String group, String name, Long value) {
    if (value != null) {
      list.add(new Detail(group, name, formatLong(value)));
    }
  }

  private static void addArrayDetail(List<Detail> list, String group, String name, JsonNode arr) {
    if (arr == null || !arr.isArray() || arr.isEmpty()) {
      return;
    }
    var parts = new ArrayList<String>();
    for (var item : arr) {
      if (!item.isNull()) {
        parts.add(item.asString());
      }
    }
    if (!parts.isEmpty()) {
      list.add(new Detail(group, name, String.join(", ", parts)));
    }
  }

  private static String formatLong(long n) {
    return String.format(Locale.ROOT, "%,d", n);
  }

  private static String text(JsonNode node, String field, String fallback) {
    var v = optText(node, field);
    return v == null ? fallback : v;
  }

  private static String optText(JsonNode node, String field) {
    var v = node.get(field);
    return v != null && !v.isNull() && v.isValueNode() ? v.asString() : null;
  }

  private static boolean optBool(JsonNode node, String field) {
    var v = node.get(field);
    return v != null && v.isBoolean() && v.asBoolean();
  }

  private static Double optDouble(JsonNode node, String field) {
    var v = node.get(field);
    if (v == null || v.isNull()) {
      return null;
    }
    if (v.isNumber()) {
      return v.asDouble();
    }
    try {
      return Double.parseDouble(v.asString());
    } catch (NumberFormatException _) {
      return null;
    }
  }

  private static Long optLong(JsonNode node, String field) {
    var v = node.get(field);
    if (v == null || v.isNull()) {
      return null;
    }
    if (v.isNumber()) {
      return v.isIntegralNumber() ? v.asLong() : Math.round(v.asDouble());
    }
    try {
      return Math.round(Double.parseDouble(v.asString()));
    } catch (NumberFormatException _) {
      return null;
    }
  }

  private static Integer optInt(JsonNode node, String field) {
    var v = optLong(node, field);
    return v == null ? null : v.intValue();
  }

  private static long zeroLong(JsonNode node, String field) {
    var v = optLong(node, field);
    return v == null ? 0L : v;
  }

  private static Long sumOptionalLongs(Long... values) {
    long sum = 0;
    boolean any = false;
    for (var v : values) {
      if (v != null) {
        sum += v;
        any = true;
      }
    }
    return any ? sum : null;
  }

  private static Double sumOptionalDoubles(Double... values) {
    double sum = 0;
    boolean any = false;
    for (var v : values) {
      if (v != null) {
        sum += v;
        any = true;
      }
    }
    return any ? sum : null;
  }

  private static double parseDoubleSafe(String s) {
    try {
      return Double.parseDouble(s);
    } catch (NumberFormatException _) {
      return 0.0;
    }
  }
}
