package dev.hoori.db.app;

import dev.hoori.db.app.AgentHistory.Rows;
import dev.hoori.db.app.AgentHistory.Summary;
import dev.hoori.db.core.data.Field;
import dev.hoori.db.core.mcp.McpTools.ToolResult;
import java.time.Duration;
import java.util.List;
import tools.jackson.databind.node.ObjectNode;

/** A query or execute reply and the part kept in the user's action history. */
record AgentRun(ToolResult result, Summary summary, Rows rows, String loss) {
  static AgentRun notConnected() {
    return failed("The connection is not connected.", AgentHistory.FAILED, Duration.ZERO);
  }

  static AgentRun failed(String message, String label, Duration took) {
    return new AgentRun(ToolResult.error(message), new Summary(label, took), null, null);
  }

  static AgentRun rows(
      ObjectNode json,
      List<Field> fields,
      List<List<Object>> rows,
      boolean truncated,
      Duration took,
      List<String> warnings) {
    var summary = summary(rows.size(), -1, truncated, took, warnings);
    return new AgentRun(
        ToolResult.ok(json), summary, fields.isEmpty() ? null : new Rows(fields, rows), null);
  }

  static AgentRun changed(ObjectNode json, long affected, Duration took, List<String> warnings) {
    return new AgentRun(
        ToolResult.ok(json), summary(-1, affected, false, took, warnings), null, null);
  }

  private static Summary summary(
      int count, long affected, boolean truncated, Duration took, List<String> warnings) {
    String label = truncated ? "Truncated" : "OK";
    if (!warnings.isEmpty()) {
      label += ", " + warnings.size() + (warnings.size() == 1 ? " warning" : " warnings");
    }
    return new Summary(
        label,
        count,
        affected,
        truncated,
        took,
        warnings.isEmpty() ? null : String.join("\n", warnings));
  }

  static AgentRun partial(String message, String label, Duration took, long written) {
    return new AgentRun(
        ToolResult.error(message), new Summary(label, -1, written, false, took, null), null, null);
  }

  AgentRun withLoss(String detail) {
    return new AgentRun(ToolResult.error(result.text() + " " + detail), summary, null, detail);
  }
}
