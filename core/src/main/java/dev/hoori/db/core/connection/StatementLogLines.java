package dev.hoori.db.core.connection;

import dev.hoori.db.core.log.Logged;
import dev.hoori.db.core.log.Outcome;
import dev.hoori.db.core.log.Purpose;
import dev.hoori.db.core.log.Sent;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectWriter;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.node.ObjectNode;

/** The UTF-8 JSON Lines format shared by both generations of the statement log. */
final class StatementLogLines {
  private static final String DATABASE = "database";
  private static final String RESULT = "outcome";
  private static final String COUNT = "count";

  // The first read or write initializes Jackson off the app thread.
  private static final ObjectWriter WRITER =
      JsonFile.Json.MAPPER.writer().without(SerializationFeature.INDENT_OUTPUT);

  private StatementLogLines() {}

  // The entry's line, with its line break; without its text, or its message, where it is too long.
  static byte[] encode(Logged entry) {
    var line = jsonLine(entry);
    if (line.length <= StatementLogStore.LIMIT) {
      return line;
    }
    var sent = entry.sent();
    var outcome = sent.outcome() instanceof Outcome.Failed
        ? new Outcome.Failed(StatementLogStore.TOO_LONG)
        : sent.outcome();
    return jsonLine(new Logged(
        entry.connection(),
        new Sent(
            sent.at(),
            sent.purpose(),
            sent.database(),
            StatementLogStore.TOO_LONG,
            sent.took(),
            outcome)));
  }

  private static byte[] jsonLine(Logged entry) {
    var json = WRITER.writeValueAsBytes(node(entry));
    var line = Arrays.copyOf(json, json.length + 1);
    line[json.length] = '\n';
    return line;
  }

  // Decode each line independently. A truncated character only invalidates its own entry.
  static void readBackwards(JsonFile file, byte[] bytes, List<Logged> last, int most) {
    int end = bytes.length;
    while (end > 0 && last.size() < most) {
      int start = end;
      while (start > 0 && bytes[start - 1] != '\n') {
        start--;
      }
      var entry = parse(file, decoded(bytes, start, end));
      if (entry != null) {
        last.add(entry);
      }
      end = start - 1;
    }
  }

  // The line's text, or null where it is not UTF-8.
  private static String decoded(byte[] bytes, int from, int to) {
    try {
      return StandardCharsets.UTF_8
          .newDecoder()
          .onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT)
          .decode(ByteBuffer.wrap(bytes, from, to - from))
          .toString();
    } catch (CharacterCodingException _) {
      return null;
    }
  }

  // The names in the file, spelled out so that renaming a record cannot change it.
  private static ObjectNode node(Logged entry) {
    var sent = entry.sent();
    var node = JsonFile.Json.MAPPER
        .createObjectNode()
        .put("connection", entry.connection().toString())
        .put("at", sent.at().toString())
        .put("purpose", sent.purpose().name().toLowerCase(Locale.ROOT))
        .put("text", sent.text())
        .put("took", sent.took().toString());
    if (sent.database() != null) {
      node.put(DATABASE, sent.database());
    }
    switch (sent.outcome()) {
      case Outcome.Rows(long count, boolean more) ->
        node.put(RESULT, "rows").put(COUNT, Math.max(0, count)).put("more", more);
      case Outcome.Changed(long count) ->
        node.put(RESULT, "changed").put(COUNT, Math.max(0, count));
      case Outcome.Done() -> node.put(RESULT, "done");
      case Outcome.Failed(String message) -> node.put(RESULT, "failed").put("message", message);
      case Outcome.Cancelled() -> node.put(RESULT, "cancelled");
    }
    return node;
  }

  // The entry of a line, or null where it cannot be understood.
  private static Logged parse(JsonFile file, String line) {
    if (line == null || line.isBlank()) {
      return null;
    }
    try {
      var node = JsonFile.Json.MAPPER.readTree(line);
      if (!node.isObject()) {
        return null;
      }
      var where = "an entry";
      var database = node.has(DATABASE) ? file.text(node, where, DATABASE) : null;
      var sent = new Sent(
          Instant.parse(file.text(node, where, "at")),
          purpose(file.text(node, where, "purpose")),
          database,
          file.text(node, where, "text"),
          Duration.parse(file.text(node, where, "took")),
          outcome(file, node, where));
      return new Logged(file.uuid(node, where, "connection"), sent);
    } catch (JacksonException
        | WorkspaceStore.UnreadableException
        | DateTimeParseException
        | IllegalArgumentException _) {
      return null;
    }
  }

  private static Purpose purpose(String name) {
    return Purpose.valueOf(name.toUpperCase(Locale.ROOT));
  }

  private static Outcome outcome(JsonFile file, JsonNode node, String where)
      throws WorkspaceStore.UnreadableException {
    return switch (file.text(node, where, RESULT)) {
      case "rows" ->
        new Outcome.Rows(file.count(node, where, COUNT), file.bool(node, where, "more"));
      case "changed" -> new Outcome.Changed(file.count(node, where, COUNT));
      case "done" -> Outcome.DONE;
      case "failed" -> new Outcome.Failed(file.text(node, where, "message"));
      case "cancelled" -> new Outcome.Cancelled();
      default -> throw file.unreadable("in " + where + ", \"outcome\" is not one HooriDB knows");
    };
  }
}
