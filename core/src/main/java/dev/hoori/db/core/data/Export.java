package dev.hoori.db.core.data;

import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.sql.Names;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.OffsetDateTime;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.function.Function;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Formats query result rows for clipboard or file export: CSV (RFC 4180), pretty JSON, GitHub
 * Flavored Markdown tables, and SQL {@code INSERT} statements.
 */
public final class Export {

  private static final JsonMapper PRETTY_JSON =
      JsonMapper.builder().enable(SerializationFeature.INDENT_OUTPUT).build();

  private Export() {}

  /**
   * Why {@code rows} cannot be exported as they are, or null: a value read only in part, or, for
   * SQL, binary data, whose text would not be the same data.
   */
  public static String refusal(List<List<Object>> rows, boolean sql) {
    for (var row : rows) {
      for (var value : row) {
        var why = refusal(value, sql);
        if (why != null) {
          return why;
        }
      }
    }
    return null;
  }

  private static String refusal(Object value, boolean sql) {
    if (value instanceof Cut || value instanceof Binary b && b.cut()) {
      return "some values were read only in part";
    }
    if (sql && value instanceof Binary) {
      return "binary data cannot be written as SQL text";
    }
    // A client such as mysql ends a quoted string at a NUL character.
    if (sql && value instanceof String text && text.indexOf('\0') >= 0) {
      return "a text holds a NUL character, which SQL text cannot carry";
    }
    return null;
  }

  /** A value's text: whole binary data in hex, else as {@code format} says. */
  private static String text(Object value, Function<Object, String> format) {
    return value instanceof Binary b
        ? "0x" + HexFormat.of().formatHex(b.bytes())
        : format.apply(value);
  }

  /** RFC 4180 CSV with header row. */
  public static String csv(
      List<String> columns, List<List<Object>> rows, Function<Object, String> format) {
    var sb = new StringBuilder();
    appendCsvRow(sb, columns);
    for (var row : rows) {
      sb.append('\n');
      var cells = new java.util.ArrayList<String>(columns.size());
      for (int c = 0; c < columns.size(); c++) {
        Object val = c < row.size() ? row.get(c) : null;
        cells.add(val == null ? "" : text(val, format));
      }
      appendCsvRow(sb, cells);
    }
    return sb.toString();
  }

  private static void appendCsvRow(StringBuilder sb, List<String> cells) {
    for (int i = 0; i < cells.size(); i++) {
      if (i > 0) {
        sb.append(',');
      }
      var cell = cells.get(i);
      if (cell.indexOf(',') >= 0
          || cell.indexOf('"') >= 0
          || cell.indexOf('\n') >= 0
          || cell.indexOf('\r') >= 0) {
        sb.append('"').append(cell.replace("\"", "\"\"")).append('"');
      } else {
        sb.append(cell);
      }
    }
  }

  /** Pretty-printed JSON array of objects, keeping numbers, booleans and nulls typed. */
  public static String json(
      List<String> columns, List<List<Object>> rows, Function<Object, String> format) {
    // Two columns of one name, as orders.id and customers.id, would leave one key.
    var names = new java.util.ArrayList<String>(columns.size());
    var given = new HashSet<>(columns);
    var used = new HashSet<String>();
    for (var name : columns) {
      var unique = name;
      for (int n = 2;
          used.contains(unique) || !unique.equals(name) && given.contains(unique);
          n++) {
        unique = name + "_" + n;
      }
      used.add(unique);
      names.add(unique);
    }
    ArrayNode array = PRETTY_JSON.createArrayNode();
    for (var row : rows) {
      ObjectNode obj = PRETTY_JSON.createObjectNode();
      for (int c = 0; c < columns.size(); c++) {
        var name = names.get(c);
        Object val = c < row.size() ? row.get(c) : null;
        switch (val) {
          case null -> obj.putNull(name);
          case Boolean b -> obj.put(name, b);
          case Integer n -> obj.put(name, n);
          case Long n -> obj.put(name, n);
          case Double d -> obj.put(name, d);
          case Float f -> obj.put(name, f);
          case BigDecimal d -> obj.put(name, d);
          case BigInteger n -> obj.put(name, n);
          default -> obj.put(name, text(val, format));
        }
      }
      array.add(obj);
    }
    return PRETTY_JSON.writeValueAsString(array);
  }

  /** GitHub Flavored Markdown table. */
  public static String markdown(
      List<String> columns, List<List<Object>> rows, Function<Object, String> format) {
    var sb = new StringBuilder();
    appendMdRow(sb, columns);
    sb.append('\n');
    sb.append('|');
    for (int i = 0; i < columns.size(); i++) {
      sb.append(" --- |");
    }
    for (var row : rows) {
      sb.append('\n');
      var cells = new java.util.ArrayList<String>(columns.size());
      for (int c = 0; c < columns.size(); c++) {
        Object val = c < row.size() ? row.get(c) : null;
        cells.add(val == null ? "NULL" : text(val, format));
      }
      appendMdRow(sb, cells);
    }
    return sb.toString();
  }

  private static void appendMdRow(StringBuilder sb, List<String> cells) {
    sb.append('|');
    for (var cell : cells) {
      var clean =
          cell.replace("\r\n", " ").replace("\n", " ").replace("\r", " ").replace("|", "\\|");
      sb.append(' ').append(clean).append(" |");
    }
  }

  /**
   * SQL {@code INSERT INTO} statements for each row, into {@code target} as SQL names it. A moment
   * is written as the provider's server reads it back in any session, not as {@code format} shows
   * it, where a provider is given.
   */
  public static String sqlInserts(
      String target,
      Provider provider,
      List<String> columns,
      List<List<Object>> rows,
      Function<Object, String> format) {
    var fields = columns.stream().map(name -> new Field(name, null, Kind.OTHER)).toList();
    return sqlInsertsForFields(target, provider, fields, rows, format);
  }

  /** Copies a table page or query result with the type information needed to restore JSON. */
  public static String sqlInsertsForFields(
      String target,
      Provider provider,
      List<Field> fields,
      List<List<Object>> rows,
      Function<Object, String> format) {
    var colList = fields.stream()
        .map(Field::name)
        .map(c -> provider == null ? c : Names.quoted(c, provider))
        .collect(java.util.stream.Collectors.joining(", "));
    boolean escapeBackslash = provider != null && provider.dialect().syntax().backslashEscapes();
    var literals = provider == null ? null : provider.dialect().rows();
    var sb = new StringBuilder();
    for (int r = 0; r < rows.size(); r++) {
      if (r > 0) {
        sb.append('\n');
      }
      var row = rows.get(r);
      sb.append("INSERT INTO ").append(target).append(" (").append(colList).append(") VALUES (");
      for (int c = 0; c < fields.size(); c++) {
        if (c > 0) {
          sb.append(", ");
        }
        Object val = c < row.size() ? row.get(c) : null;
        sb.append(sqlValue(val, fields.get(c).kind(), format, escapeBackslash, literals));
      }
      sb.append(");");
    }
    return sb.toString();
  }

  private static String sqlValue(
      Object val,
      Kind kind,
      Function<Object, String> format,
      boolean escapeBackslash,
      RowsDialect literals) {
    return switch (val) {
      case null -> "NULL";
      // Not the grid's text, in a zone of its own and with an offset the server may not read.
      case OffsetDateTime moment when literals != null -> literals.copiedLiteral(moment);
      case String text when kind == Kind.JSON && literals != null -> literals.copiedJson(text);
      case Boolean b -> b.booleanValue() ? "TRUE" : "FALSE";
      // Infinity and NaN are no SQL numbers; PostgreSQL takes them as quoted text.
      case Double d when !Double.isFinite(d) -> "'" + d + "'";
      case Float f when !Float.isFinite(f) -> "'" + f + "'";
      case Float f -> Rows.text(f, false);
      case Number n -> n.toString();
      default -> {
        var text = format.apply(val);
        var escaped = escapeBackslash ? text.replace("\\", "\\\\") : text;
        yield "'" + escaped.replace("'", "''") + "'";
      }
    };
  }
}
