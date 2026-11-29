package dev.hoori.db.core.sql;

import dev.hoori.db.core.connection.Provider;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Builds dialect-specific {@code EXPLAIN} statements and parses JSON or text plans into a
 * structured tree of {@link Node}s for display in the console.
 */
public final class Explain {

  private static final JsonMapper JSON = JsonMapper.builder().build();

  /** One operator node in an execution plan tree. */
  public record Node(
      String operation,
      String relation,
      String detail,
      Double totalCost,
      Long planRows,
      Double actualTimeMs,
      Long actualRows,
      boolean warning,
      List<Node> children) {

    /** Concise single-line label for tree views. */
    public String title() {
      return relation == null || relation.isEmpty() ? operation : operation + " on " + relation;
    }

    /** Right-hand metrics summary (cost, rows, actual time). */
    public String metrics() {
      var parts = new ArrayList<String>();
      if (totalCost != null) {
        parts.add(String.format(Locale.ROOT, "cost %.1f", totalCost));
      }
      if (actualRows != null) {
        parts.add(String.format(Locale.ROOT, "%,d actual rows", actualRows));
      } else if (planRows != null) {
        parts.add(String.format(Locale.ROOT, "~%,d rows", planRows));
      }
      if (actualTimeMs != null) {
        parts.add(String.format(Locale.ROOT, "%.2f ms", actualTimeMs));
      }
      if (detail != null && !detail.isEmpty()) {
        parts.add(detail);
      }
      return String.join(" · ", parts);
    }
  }

  /** A parsed execution plan with its root node, optional timing summary, and raw text. */
  public record Plan(
      Node root,
      Double planningTimeMs,
      Double executionTimeMs,
      String raw,
      String formattedRaw,
      boolean json,
      int warnings) {

    public String summary() {
      var parts = new ArrayList<String>();
      if (root.totalCost() != null) {
        parts.add(String.format(Locale.ROOT, "Total cost %.1f", root.totalCost()));
      }
      if (planningTimeMs != null) {
        parts.add(String.format(Locale.ROOT, "Planning %.2f ms", planningTimeMs));
      }
      if (executionTimeMs != null) {
        parts.add(String.format(Locale.ROOT, "Execution %.2f ms", executionTimeMs));
      }
      if (warnings > 0) {
        parts.add(warnings == 1 ? "1 full scan" : warnings + " full scans");
      }
      return parts.isEmpty() ? "Execution plan" : String.join(" · ", parts);
    }

    /** Indented plain-text rendering of the execution plan tree and timing summary. */
    public String asText() {
      var sb = new StringBuilder();
      appendText(sb, root, 0);
      if (planningTimeMs != null) {
        sb.append(String.format(Locale.ROOT, "Planning Time: %.2f ms%n", planningTimeMs));
      }
      if (executionTimeMs != null) {
        sb.append(String.format(Locale.ROOT, "Execution Time: %.2f ms%n", executionTimeMs));
      }
      return sb.toString().stripTrailing();
    }

    private static void appendText(StringBuilder sb, Node node, int depth) {
      if (depth > 0) {
        sb.append("  ".repeat(depth - 1)).append("-> ");
      }
      sb.append(node.title());
      var metrics = node.metrics();
      if (!metrics.isEmpty()) {
        sb.append(" (").append(metrics).append(')');
      }
      if (node.warning()) {
        sb.append(" [!]");
      }
      sb.append('\n');
      for (var child : node.children()) {
        appendText(sb, child, depth + 1);
      }
    }
  }

  private Explain() {}

  private static final String COST_INFO = "cost_info";
  private static final String TABLE = "table";
  private static final String NESTED_LOOP = "nested_loop";
  private static final String ORDERING = "ordering_operation";
  private static final String GROUPING = "grouping_operation";

  /**
   * Whether {@code sql} already begins with an {@code EXPLAIN} statement (ignoring leading
   * whitespace and comments).
   */
  public static boolean isExplain(String sql, Provider provider) {
    if (sql == null || sql.isBlank() || provider == null || provider.keepsDocuments()) {
      return false;
    }
    var tokens = Tokens.of(sql, provider, Tokens.readings(provider).getFirst());
    return !tokens.isEmpty() && tokens.getFirst().is("EXPLAIN");
  }

  /** Builds a read-only {@code EXPLAIN} command for {@code sql} on {@code provider}. */
  public static String command(String sql, Provider provider) {
    var trimmed = sql.strip();
    if (trimmed.endsWith(";")) {
      trimmed = trimmed.substring(0, trimmed.length() - 1).stripTrailing();
    }
    if (isExplain(trimmed, provider)) {
      return trimmed;
    }
    return provider.dialect().plan().explainJson(trimmed);
  }

  /**
   * Parses the rows returned by {@link #command} into a structured {@link Plan}, or empty when
   * {@code rows} is empty.
   */
  public static Optional<Plan> parse(List<List<Object>> rows) {
    if (rows == null || rows.isEmpty()) {
      return Optional.empty();
    }
    var raw = collectText(rows);
    if (raw.isEmpty()) {
      return Optional.empty();
    }
    var json = parseJson(raw);
    if (json.isPresent()) {
      return json;
    }
    var children = new ArrayList<Node>();
    for (var line : raw.lines().toList()) {
      if (!line.isBlank()) {
        boolean warn = line.contains("Seq Scan") || line.contains("ALL");
        children.add(new Node(line.strip(), null, null, null, null, null, null, warn, List.of()));
      }
    }
    if (children.isEmpty()) {
      return Optional.empty();
    }
    var root = children.size() == 1
        ? children.getFirst()
        : new Node("Query Plan", null, null, null, null, null, null, false, children);
    return Optional.of(new Plan(root, null, null, raw, raw, false, countWarnings(root)));
  }

  /** The plan of PostgreSQL's or MariaDB's and MySQL's JSON, or empty where it is not one. */
  private static Optional<Plan> parseJson(String raw) {
    try {
      var tree = JSON.readTree(raw);
      var pretty = JSON.writerWithDefaultPrettyPrinter().writeValueAsString(tree);
      // PostgreSQL's plan is an array of objects with a Plan; MariaDB's and MySQL's an object.
      if (tree.isArray() && !tree.isEmpty()) {
        var first = tree.get(0);
        if (first.has("Plan")) {
          var root = parsePostgresNode(first.get("Plan"));
          var planning = optDouble(first, "Planning Time");
          var execution = optDouble(first, "Execution Time");
          return Optional.of(
              new Plan(root, planning, execution, raw, pretty, true, countWarnings(root)));
        }
      }
      if (tree.isObject() && tree.has("query_block")) {
        var root = parseMySqlBlock(tree.get("query_block"));
        return Optional.of(new Plan(root, null, null, raw, pretty, true, countWarnings(root)));
      }
    } catch (Exception _) {
      // Fall through to plain text representation.
    }
    return Optional.empty();
  }

  private static String collectText(List<List<Object>> rows) {
    var sb = new StringBuilder();
    for (var row : rows) {
      if (row == null || row.isEmpty()) {
        continue;
      }
      var cell = row.getFirst();
      if (cell != null) {
        if (!sb.isEmpty()) {
          sb.append('\n');
        }
        sb.append(cell);
      }
    }
    return sb.toString().strip();
  }

  private static Node parsePostgresNode(JsonNode json) {
    var op = text(json, "Node Type", "Step");
    var relation = optText(json, "Relation Name");
    var alias = optText(json, "Alias");
    if (relation != null && alias != null && !alias.equals(relation)) {
      relation = relation + " (" + alias + ")";
    }
    var details = new ArrayList<String>();
    var index = optText(json, "Index Name");
    if (index != null) {
      details.add("index " + index);
    }
    var joinType = optText(json, "Join Type");
    if (joinType != null) {
      details.add(joinType);
    }
    var filter = optText(json, "Filter");
    if (filter != null) {
      details.add("filter: " + filter);
    }
    var cond = optText(json, "Index Cond");
    if (cond != null) {
      details.add("cond: " + cond);
    }
    var cost = optDouble(json, "Total Cost");
    var rows = optLong(json, "Plan Rows");
    var actualTime = optDouble(json, "Actual Total Time");
    var actualRows = optLong(json, "Actual Rows");
    boolean warning = "Seq Scan".equals(op)
        && ((rows != null && rows >= 1_000) || (cost != null && cost >= 100.0));
    var children = new ArrayList<Node>();
    var plans = json.get("Plans");
    if (plans != null && plans.isArray()) {
      for (var child : plans) {
        children.add(parsePostgresNode(child));
      }
    }
    return new Node(
        op,
        relation,
        String.join(", ", details),
        cost,
        rows,
        actualTime,
        actualRows,
        warning,
        List.copyOf(children));
  }

  private static Node parseMySqlBlock(JsonNode block) {
    var cost = block.has(COST_INFO) ? optDouble(block.get(COST_INFO), "query_cost") : null;
    var children = new ArrayList<Node>();
    collectMySqlChildren(block, children);
    return new Node(
        "Query Block", null, null, cost, null, null, null, false, List.copyOf(children));
  }

  private static void collectMySqlChildren(JsonNode node, List<Node> into) {
    if (node == null || !node.isObject()) {
      return;
    }
    if (node.has(TABLE)) {
      into.add(parseMySqlTable(node.get(TABLE)));
    }
    if (node.has(NESTED_LOOP) && node.get(NESTED_LOOP).isArray()) {
      for (var item : node.get(NESTED_LOOP)) {
        collectMySqlChildren(item, into);
      }
    }
    if (node.has(ORDERING)) {
      var inner = new ArrayList<Node>();
      collectMySqlChildren(node.get(ORDERING), inner);
      into.add(new Node("Sort", null, null, null, null, null, null, false, List.copyOf(inner)));
    }
    if (node.has(GROUPING)) {
      var inner = new ArrayList<Node>();
      collectMySqlChildren(node.get(GROUPING), inner);
      into.add(new Node("Group", null, null, null, null, null, null, false, List.copyOf(inner)));
    }
    // Other operators, as MariaDB's filesort and read_sorted_file, hold their tables within.
    for (var field : node.properties()) {
      if (!KNOWN_MYSQL.contains(field.getKey())) {
        collectMySqlValue(field.getValue(), into);
      }
    }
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

  private static final Set<String> KNOWN_MYSQL =
      Set.of(TABLE, NESTED_LOOP, ORDERING, GROUPING, COST_INFO);

  private static Node parseMySqlTable(JsonNode t) {
    var access = text(t, "access_type", "scan");
    var name = optText(t, "table_name");
    var key = optText(t, "key");
    var detail = key != null ? "key " + key : optText(t, "attached_condition");
    var rows = optLong(t, "rows_examined_per_scan");
    if (rows == null) {
      rows = optLong(t, "rows");
    }
    Double cost = t.has(COST_INFO) ? optDouble(t.get(COST_INFO), "read_cost") : null;
    boolean warn = "ALL".equalsIgnoreCase(access);
    // A derived table's own query, as MySQL materializes it, is planned within the table.
    var inner = new ArrayList<Node>();
    collectMySqlChildren(t.get("materialized_from_subquery"), inner);
    collectMySqlChildren(t.get("materialized"), inner); // MariaDB's
    return new Node(
        warn ? "Full Table Scan (ALL)" : "Scan (" + access + ")",
        name,
        detail,
        cost,
        rows,
        null,
        null,
        warn,
        List.copyOf(inner));
  }

  private static int countWarnings(Node node) {
    int count = node.warning() ? 1 : 0;
    for (var child : node.children()) {
      count += countWarnings(child);
    }
    return count;
  }

  private static String text(JsonNode node, String field, String fallback) {
    var v = optText(node, field);
    return v == null ? fallback : v;
  }

  private static String optText(JsonNode node, String field) {
    var v = node.get(field);
    return v != null && !v.isNull() ? v.asString() : null;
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
    return v != null && v.isNumber() ? v.asLong() : null;
  }
}
