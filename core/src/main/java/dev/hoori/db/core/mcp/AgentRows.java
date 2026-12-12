package dev.hoori.db.core.mcp;

import static dev.hoori.db.core.mcp.AgentQuery.MAX_ROWS_LIMIT;
import static dev.hoori.db.core.mcp.AgentQuery.REASON_MAX_ROWS;
import static dev.hoori.db.core.mcp.AgentQuery.REASON_RESPONSE_SIZE;
import static dev.hoori.db.core.mcp.AgentQuery.REASON_TOO_WIDE;

import dev.hoori.db.core.data.Field;
import dev.hoori.db.core.mcp.AgentQuery.Outcome;
import java.time.Duration;
import java.util.List;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/** The shared size budget and JSON envelope for SQL rows and MongoDB documents. */
abstract sealed class AgentRows permits AgentQuery.Builder, AgentQuery.DocumentBuilder {
  static final JsonMapper COMPACT = JsonMapper.builder().build();
  // A result goes out twice, as JSON and as text, where escaping can double it.
  static final int CONTENT_BYTES = AgentQuery.MAX_RESPONSE_BYTES / 3;

  private final int limit;
  private final int budget;
  private final String key;
  private final ObjectNode header = COMPACT.createObjectNode();
  private final ArrayNode entries = COMPACT.createArrayNode();
  private int used;
  private String reason;
  private boolean cellsTruncated;

  AgentRows(String key, int maxRows, int maxBytes) {
    this.key = key;
    limit = Math.clamp(maxRows, 1, MAX_ROWS_LIMIT);
    budget = maxBytes;
    used = envelopeBytes();
  }

  public final int rowCount() {
    return entries.size();
  }

  public final boolean truncated() {
    return reason != null;
  }

  public final void markMoreRows() {
    if (!truncated()) {
      reason = REASON_MAX_ROWS;
    }
  }

  final boolean keepColumns(ArrayNode names) {
    header.set("columns", names);
    used = envelopeBytes();
    if (used > budget) {
      names.removeAll();
      reason = REASON_TOO_WIDE;
      return false;
    }
    return true;
  }

  final boolean hasRoom() {
    if (rowCount() >= limit) {
      markMoreRows();
    }
    return !truncated();
  }

  final boolean keep(JsonNode entry, boolean cut) {
    int separator = entries.isEmpty() ? 0 : 1;
    int bytes = COMPACT.writeValueAsBytes(entry).length + separator;
    if (bytes > budget - used) {
      reason = REASON_RESPONSE_SIZE;
      return false;
    }
    used += bytes;
    entries.add(entry);
    cellsTruncated |= cut;
    return true;
  }

  final Outcome.Rows result(
      List<Field> fields, List<List<Object>> rows, Duration took, boolean connectionLost) {
    var json = envelope(entries, rowCount(), reason, cellsTruncated);
    return new Outcome.Rows(
        fields, List.copyOf(rows), json, truncated(), reason, cellsTruncated, took, connectionLost);
  }

  // Reserve space for all optional flags and the largest possible count before accepting any rows.
  private int envelopeBytes() {
    var skeleton = envelope(COMPACT.createArrayNode(), limit, REASON_RESPONSE_SIZE, true);
    return COMPACT.writeValueAsBytes(skeleton).length;
  }

  private ObjectNode envelope(ArrayNode data, int count, String truncatedReason, boolean cut) {
    var root = COMPACT.createObjectNode();
    root.setAll(header);
    root.set(key, data);
    root.put("rowCount", count);
    root.put("truncated", truncatedReason != null);
    if (truncatedReason != null) {
      root.put("truncatedReason", truncatedReason);
    }
    if (cut) {
      root.put("cellsTruncated", true);
    }
    return root;
  }
}
