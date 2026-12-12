package dev.hoori.db.core.mcp;

import static dev.hoori.db.core.mcp.AgentQuery.MAX_CELL_CHARS;
import static dev.hoori.db.core.mcp.AgentQuery.TRUNCATED_MARKER;

import dev.hoori.db.core.Texts;
import dev.hoori.db.core.data.Binary;
import dev.hoori.db.core.data.Cut;
import dev.hoori.db.core.document.Bson;
import dev.hoori.db.core.document.Document;
import dev.hoori.db.core.document.ExtendedJson;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.OffsetTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import tools.jackson.databind.node.ArrayNode;

/** Caps a result row once for both the agent's JSON and the desktop grid. */
final class AgentValues {
  private static final int MAX_BINARY_BYTES = (MAX_CELL_CHARS / 4) * 3;
  private static final long MAX_SAFE_INTEGER = (1L << 53) - 1;
  private static final BigInteger MAX_SAFE_BIG = BigInteger.valueOf(MAX_SAFE_INTEGER);
  private static final BigInteger MIN_SAFE_BIG = BigInteger.valueOf(-MAX_SAFE_INTEGER);
  private static final HexFormat HEX = HexFormat.of();

  private boolean truncated;

  boolean truncated() {
    return truncated;
  }

  Document document(Document document) {
    var entries = new ArrayList<Document.Entry>(document.size());
    for (var entry : document.entries()) {
      entries.add(new Document.Entry(entry.name(), field(entry.value())));
    }
    return new Document(entries);
  }

  // A nested document or an array occupies a single cell, measured as Relaxed Extended JSON.
  private Object field(Object value) {
    return switch (value) {
      case Document _, List<?> _ -> {
        var json = ExtendedJson.of(value);
        yield json.length() <= MAX_CELL_CHARS ? value : truncate(json);
      }
      case String s -> text(s);
      case Bson.Binary b -> {
        var prefix = b.prefix(MAX_BINARY_BYTES);
        truncated |= prefix != b;
        yield prefix;
      }
      case Bson.Code(var code, var scope) ->
        new Bson.Code(text(code), scope == null ? null : document(scope));
      case Bson.Regex(var pattern, var options) -> new Bson.Regex(text(pattern), text(options));
      case Bson.Symbol(var symbol) -> new Bson.Symbol(text(symbol));
      case Bson.DbPointer(var ns, var id) -> new Bson.DbPointer(text(ns), id);
      case null, default -> value;
    };
  }

  List<Object> row(List<Object> values) {
    var bounded = new ArrayList<Object>(values.size());
    for (var value : values) {
      bounded.add(cell(value));
    }
    return bounded;
  }

  private Object cell(Object value) {
    return switch (value) {
      case Cut c -> truncate(c.start());
      case String s -> text(s);
      case Binary b -> {
        var prefix = b.prefix(MAX_CELL_CHARS / 2);
        truncated |= prefix.cut();
        yield prefix;
      }
      case BigDecimal n -> {
        var digits = decimalString(n);
        yield digits.length() <= MAX_CELL_CHARS && fitsDouble(n) ? n : text(digits);
      }
      case BigInteger n -> {
        var digits = n.toString();
        yield digits.length() <= MAX_CELL_CHARS ? n : truncate(digits);
      }
      case null, default -> value;
    };
  }

  private String text(String value) {
    return value.length() <= MAX_CELL_CHARS ? value : truncate(value);
  }

  private String truncate(String value) {
    truncated = true;
    return Texts.start(value, MAX_CELL_CHARS) + TRUNCATED_MARKER;
  }

  // Use strings for numbers whose exact values a JSON client might not preserve.
  void write(ArrayNode out, List<Object> cells) {
    for (var value : cells) {
      switch (value) {
        case null -> out.addNull();
        case Boolean b -> out.add(b);
        case Long n when n >= -MAX_SAFE_INTEGER && n <= MAX_SAFE_INTEGER -> out.add(n);
        case BigInteger n
        when n.compareTo(MIN_SAFE_BIG) >= 0 && n.compareTo(MAX_SAFE_BIG) <= 0 ->
          out.add(n.longValueExact());
        case BigDecimal n -> out.add(n);
        case Float f when Float.isFinite(f) -> out.add(f);
        case Double d when Double.isFinite(d) -> out.add(d);
        case String s -> out.add(s);
        case LocalDate _, LocalTime _, OffsetTime _, LocalDateTime _, OffsetDateTime _ ->
          out.add(dev.hoori.db.core.file.Texts.of(value));
        case Binary b -> out.add(HEX.formatHex(b.bytes()) + (b.cut() ? TRUNCATED_MARKER : ""));
        default -> out.add(text(value.toString()));
      }
    }
  }

  private static boolean fitsDouble(BigDecimal value) {
    double asDouble = value.doubleValue();
    return Double.isFinite(asDouble)
        && new BigDecimal(Double.toString(asDouble)).compareTo(value) == 0;
  }

  // Avoids OOM from toPlainString() on extreme exponents (e.g. 1E1000000).
  private static String decimalString(BigDecimal value) {
    long plainLength = Math.max((long) value.precision(), Math.abs((long) value.scale()));
    return plainLength > MAX_CELL_CHARS + 16L ? value.toString() : value.toPlainString();
  }
}
