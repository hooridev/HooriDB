package dev.hoori.db.core.sql;

import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.connection.ServerVersion;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Builds dialect-specific {@code EXPLAIN} statements and parses JSON, TREE, or text plans into a
 * structured tree of {@link Node}s for display in the console.
 */
public final class Explain {

  /** Buffer and temporary I/O block counts reported by {@code EXPLAIN (ANALYZE, BUFFERS)}. */
  public record Buffers(
      long sharedHit,
      long sharedRead,
      long sharedDirtied,
      long sharedWritten,
      long localHit,
      long localRead,
      long tempRead,
      long tempWritten) {

    public boolean any() {
      return sharedHit > 0
          || sharedRead > 0
          || sharedDirtied > 0
          || sharedWritten > 0
          || localHit > 0
          || localRead > 0
          || tempRead > 0
          || tempWritten > 0;
    }

    public boolean tempSpill() {
      return tempRead > 0 || tempWritten > 0;
    }

    /** Shared buffer cache hit ratio (0.0..1.0), or null when no shared buffers were accessed. */
    public Double cacheHitRatio() {
      long total = sharedHit + sharedRead;
      return total > 0 ? (double) sharedHit / total : null;
    }

    public String summary() {
      var parts = new ArrayList<String>();
      if (sharedHit > 0) {
        parts.add(String.format(Locale.ROOT, "hit %,d", sharedHit));
      }
      if (sharedRead > 0) {
        parts.add(String.format(Locale.ROOT, "read %,d", sharedRead));
      }
      if (sharedDirtied > 0) {
        parts.add(String.format(Locale.ROOT, "dirtied %,d", sharedDirtied));
      }
      if (sharedWritten > 0) {
        parts.add(String.format(Locale.ROOT, "written %,d", sharedWritten));
      }
      if (localHit > 0) {
        parts.add(String.format(Locale.ROOT, "local hit %,d", localHit));
      }
      if (localRead > 0) {
        parts.add(String.format(Locale.ROOT, "local read %,d", localRead));
      }
      if (tempRead > 0) {
        parts.add(String.format(Locale.ROOT, "temp read %,d", tempRead));
      }
      if (tempWritten > 0) {
        parts.add(String.format(Locale.ROOT, "temp written %,d", tempWritten));
      }
      return String.join(" · ", parts);
    }
  }

  /** Severity of a diagnostic finding on a plan node. */
  public enum Severity {
    INFO,
    WARNING,
    CRITICAL
  }

  /** Kind of performance finding detected on a plan node. */
  public enum FindingKind {
    FULL_SCAN("full scan", "full scans"),
    DISK_SPILL("disk spill", "disk spills"),
    ROW_ESTIMATE("estimate mismatch", "estimate mismatches"),
    FILTER_DISCARD("heavy filter", "heavy filters"),
    HIGH_LOOPS("high loop count", "high loop counts"),
    JOIN_BUFFER("join buffer", "join buffers");

    final String singular;
    final String plural;

    FindingKind(String singular, String plural) {
      this.singular = singular;
      this.plural = plural;
    }

    public String countLabel(int count) {
      return count + " " + (count == 1 ? singular : plural);
    }
  }

  /** One actionable diagnostic finding attached to a plan node. */
  public record Finding(Severity severity, FindingKind kind, String title, String detail) {}

  /** One structured key/value detail property belonging to a {@link Node}, grouped for display. */
  public record Detail(String group, String name, String value) {}

  /** One operator node in an execution plan tree. */
  public record Node(
      String operation,
      String relation,
      String detail,
      Double startupCost,
      Double totalCost,
      Double selfCost,
      Double costShare,
      Long planRows,
      Integer planWidth,
      Double actualStartupTimeMs,
      Double actualTimeMs,
      Double selfTimeMs,
      Double timeShare,
      Double actualRows,
      Long actualLoops,
      Long rowsRemovedByFilter,
      Double filteredPercent,
      Buffers buffers,
      boolean diskSpill,
      boolean joinBuffer,
      List<Finding> findings,
      List<Detail> details,
      List<Node> children) {

    /** Whether this node has any diagnostic findings. */
    public boolean warning() {
      return findings != null && !findings.isEmpty();
    }

    /** Highest severity among this node's findings, or null when it has none. */
    public Severity maxSeverity() {
      Severity max = null;
      if (findings != null) {
        for (var f : findings) {
          if (max == null || f.severity().ordinal() > max.ordinal()) {
            max = f.severity();
          }
        }
      }
      return max;
    }

    /** Concise single-line label for tree views. */
    public String title() {
      return relation == null || relation.isEmpty() ? operation : operation + " on " + relation;
    }

    /**
     * Total actual rows produced across all loops, the average per loop times the loops, rounded
     * once at the end; or null when not analyzed.
     */
    public Long totalActualRows() {
      if (actualRows == null) {
        return null;
      }
      long loops = actualLoops == null ? 1L : actualLoops;
      return loops == 0 ? 0L : Math.round(actualRows * loops);
    }

    /** Primary share of plan work (exclusive time share when analyzed, else exclusive cost share). */
    public Double primaryShare() {
      return timeShare != null ? timeShare : costShare;
    }

    /** Right-hand metrics summary (share, self/total time or cost, rows, loops, concise detail). */
    public String metrics() {
      var parts = new ArrayList<String>();
      var share = primaryShare();
      if (share != null && share >= 0.005) {
        parts.add(String.format(Locale.ROOT, "%.0f%%", share * 100.0));
      }
      var timeOrCost = timeOrCost();
      if (timeOrCost != null) {
        parts.add(timeOrCost);
      }
      var rows = rowsText();
      if (rows != null) {
        parts.add(rows);
      }
      if (detail != null && !detail.isEmpty()) {
        parts.add(detail.length() > 64 ? detail.substring(0, 61) + "…" : detail);
      }
      return String.join(" · ", parts);
    }

    // The time measured, its own beside the total, else the cost; null without either.
    private String timeOrCost() {
      if (actualTimeMs != null) {
        return selfTimeMs != null && actualTimeMs - selfTimeMs >= 0.05
            ? String.format(Locale.ROOT, "%.2f ms (total %.2f ms)", selfTimeMs, actualTimeMs)
            : String.format(Locale.ROOT, "%.2f ms", actualTimeMs);
      }
      if (totalCost != null) {
        return selfCost != null && totalCost - selfCost >= 0.5
            ? String.format(Locale.ROOT, "self %.1f / cost %.1f", selfCost, totalCost)
            : String.format(Locale.ROOT, "cost %.1f", totalCost);
      }
      return null;
    }

    // The rows given over all loops, else the rows estimated; null without either.
    private String rowsText() {
      if (actualRows != null) {
        var loopsSuffix = actualLoops != null && actualLoops > 1
            ? String.format(Locale.ROOT, " ×%,d", actualLoops)
            : "";
        return String.format(Locale.ROOT, "%,d rows%s", totalActualRows(), loopsSuffix);
      }
      return planRows != null ? String.format(Locale.ROOT, "~%,d rows", planRows) : null;
    }
  }

  /** A parsed execution plan with its root node, timing/buffer summary, and raw text. */
  public record Plan(
      Node root,
      Double planningTimeMs,
      Double executionTimeMs,
      Buffers totalBuffers,
      boolean analyzed,
      String raw,
      String formattedRaw,
      boolean json,
      List<Finding> findings) {

    /** Total count of diagnostic findings across the plan. */
    public int warnings() {
      return findings.size();
    }

    /** Highest severity across all findings, or null when there are none. */
    public Severity maxSeverity() {
      Severity max = null;
      for (var f : findings) {
        if (max == null || f.severity().ordinal() > max.ordinal()) {
          max = f.severity();
        }
      }
      return max;
    }

    /** Short badge text summarizing the findings, or null when there are none. */
    public String findingSummary() {
      if (findings.isEmpty()) {
        return null;
      }
      var firstKind = findings.getFirst().kind();
      boolean sameKind = findings.stream().allMatch(f -> f.kind() == firstKind);
      if (sameKind) {
        return firstKind.countLabel(findings.size());
      }
      long critical =
          findings.stream().filter(f -> f.severity() == Severity.CRITICAL).count();
      if (critical > 0) {
        return findings.size() + " issues (" + critical + " critical)";
      }
      return findings.size() == 1 ? "1 warning" : findings.size() + " warnings";
    }

    public String summary() {
      var parts = new ArrayList<String>();
      if (executionTimeMs != null) {
        parts.add(String.format(Locale.ROOT, "Execution %.2f ms", executionTimeMs));
      } else if (root.actualTimeMs() != null) {
        parts.add(String.format(Locale.ROOT, "Execution %.2f ms", root.actualTimeMs()));
      }
      if (planningTimeMs != null) {
        parts.add(String.format(Locale.ROOT, "Planning %.2f ms", planningTimeMs));
      }
      if (root.totalCost() != null) {
        parts.add(String.format(Locale.ROOT, "Total cost %.1f", root.totalCost()));
      }
      if (totalBuffers != null && totalBuffers.cacheHitRatio() != null) {
        parts.add(String.format(Locale.ROOT, "Cache %.0f%%", totalBuffers.cacheHitRatio() * 100.0));
      }
      var findingText = findingSummary();
      if (findingText != null) {
        parts.add(findingText);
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
      if (totalBuffers != null && totalBuffers.any()) {
        sb.append("Buffers: ").append(totalBuffers.summary()).append('\n');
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
        var tags = node.findings().stream().map(Finding::title).toList();
        sb.append(" [").append(String.join("; ", tags)).append(']');
      }
      sb.append('\n');
      for (var child : node.children()) {
        appendText(sb, child, depth + 1);
      }
    }
  }

  private Explain() {}

  /**
   * Whether {@code sql} already is a statement that shows a plan, as the dialect's {@link
   * dev.hoori.db.core.dialect.PlanDialect#plans} tells by its first words, ignoring leading
   * whitespace and comments.
   */
  public static boolean isExplain(String sql, Provider provider) {
    if (sql == null || sql.isBlank() || provider == null || provider.keepsDocuments()) {
      return false;
    }
    var tokens = Tokens.of(sql, provider, Tokens.readings(provider).getFirst());
    if (tokens.isEmpty()) {
      return false;
    }
    var first = tokens.getFirst();
    var second = tokens.size() >= 2 && !tokens.get(1).ident()
        ? Tokens.keyword(tokens.get(1).text())
        : null;
    return !first.ident() && provider.dialect().plan().plans(Tokens.keyword(first.text()), second);
  }

  /** Builds a read-only {@code EXPLAIN} command for {@code sql} on {@code provider}. */
  public static String command(String sql, Provider provider) {
    var trimmed = stripSemicolon(sql);
    if (isExplain(trimmed, provider)) {
      return trimmed;
    }
    return provider.dialect().plan().explainJson(trimmed);
  }

  /**
   * Builds the statements that show the plan of the change {@code sql} in a read-write transaction
   * on {@code provider}, as its {@link dev.hoori.db.core.dialect.PlanDialect#explainChange}.
   */
  public static List<String> changeCommands(String sql, Provider provider, ServerVersion version) {
    return provider.dialect().plan().explainChange(stripSemicolon(sql), version);
  }

  /**
   * Builds a measured {@code EXPLAIN ANALYZE} command (with buffers where supported) for {@code
   * sql} on {@code provider}.
   */
  public static String analyzeCommand(String sql, Provider provider) {
    var trimmed = stripSemicolon(sql);
    if (isExplain(trimmed, provider)) {
      return trimmed;
    }
    return provider.dialect().plan().explainAnalyze(trimmed);
  }

  private static String stripSemicolon(String sql) {
    var trimmed = sql.strip();
    if (trimmed.endsWith(";")) {
      trimmed = trimmed.substring(0, trimmed.length() - 1).stripTrailing();
    }
    return trimmed;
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
    var json = ExplainParsers.parseJson(raw);
    if (json.isPresent()) {
      return json;
    }
    var tree = ExplainParsers.parseMySqlTree(raw);
    if (tree.isPresent()) {
      return tree;
    }
    var children = new ArrayList<Node>();
    for (var line : raw.lines().toList()) {
      if (!line.isBlank()) {
        children.add(new Node(
            line.strip(),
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
            List.of()));
      }
    }
    if (children.isEmpty()) {
      return Optional.empty();
    }
    var root = children.size() == 1
        ? children.getFirst()
        : new Node(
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
            children);
    return Optional.of(ExplainParsers.finalizePlan(root, null, null, raw, raw, false));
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
}
