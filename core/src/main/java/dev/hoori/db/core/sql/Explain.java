package dev.hoori.db.core.sql;

import dev.hoori.db.core.connection.Provider;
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
      if (tempRead > 0) {
        parts.add(String.format(Locale.ROOT, "temp read %,d", tempRead));
      }
      if (tempWritten > 0) {
        parts.add(String.format(Locale.ROOT, "temp written %,d", tempWritten));
      }
      return String.join(" · ", parts);
    }
  }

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
      Long actualRows,
      Long actualLoops,
      Long rowsRemovedByFilter,
      Double filteredPercent,
      Buffers buffers,
      boolean diskSpill,
      boolean joinBuffer,
      boolean warning,
      List<Detail> details,
      List<Node> children) {

    /** Concise single-line label for tree views. */
    public String title() {
      return relation == null || relation.isEmpty() ? operation : operation + " on " + relation;
    }

    /** Total actual rows produced across all loops, or null when not analyzed. */
    public Long totalActualRows() {
      if (actualRows == null) {
        return null;
      }
      long loops = actualLoops == null ? 1L : actualLoops;
      return loops == 0 ? 0L : actualRows * loops;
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
      if (selfTimeMs != null && actualTimeMs != null) {
        if (actualTimeMs - selfTimeMs >= 0.05) {
          parts.add(
              String.format(Locale.ROOT, "%.2f ms (total %.2f ms)", selfTimeMs, actualTimeMs));
        } else {
          parts.add(String.format(Locale.ROOT, "%.2f ms", actualTimeMs));
        }
      } else if (actualTimeMs != null) {
        parts.add(String.format(Locale.ROOT, "%.2f ms", actualTimeMs));
      } else if (totalCost != null) {
        if (selfCost != null && totalCost - selfCost >= 0.5) {
          parts.add(String.format(Locale.ROOT, "self %.1f / cost %.1f", selfCost, totalCost));
        } else {
          parts.add(String.format(Locale.ROOT, "cost %.1f", totalCost));
        }
      }
      if (actualRows != null) {
        var totalRows = totalActualRows();
        var loopsSuffix = actualLoops != null && actualLoops > 1
            ? String.format(Locale.ROOT, " ×%,d", actualLoops)
            : "";
        parts.add(String.format(Locale.ROOT, "%,d rows%s", totalRows, loopsSuffix));
      } else if (planRows != null) {
        parts.add(String.format(Locale.ROOT, "~%,d rows", planRows));
      }
      if (detail != null && !detail.isEmpty()) {
        parts.add(detail.length() > 64 ? detail.substring(0, 61) + "…" : detail);
      }
      return String.join(" · ", parts);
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
      int warnings) {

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
        sb.append(" [!]");
      }
      sb.append('\n');
      for (var child : node.children()) {
        appendText(sb, child, depth + 1);
      }
    }
  }

  private Explain() {}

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
        boolean warn = line.contains("Seq Scan") || line.contains("ALL");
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
            warn,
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
            false,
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
