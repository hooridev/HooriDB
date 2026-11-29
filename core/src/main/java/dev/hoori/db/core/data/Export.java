package dev.hoori.db.core.data;

import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.sql.Names;
import java.math.BigDecimal;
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
        cells.add(val == null ? "" : format.apply(val));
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
    ArrayNode array = PRETTY_JSON.createArrayNode();
    for (var row : rows) {
      ObjectNode obj = PRETTY_JSON.createObjectNode();
      for (int c = 0; c < columns.size(); c++) {
        var name = columns.get(c);
        Object val = c < row.size() ? row.get(c) : null;
        switch (val) {
          case null -> obj.putNull(name);
          case Boolean b -> obj.put(name, b);
          case Integer n -> obj.put(name, n);
          case Long n -> obj.put(name, n);
          case Double d -> obj.put(name, d);
          case Float f -> obj.put(name, f);
          case BigDecimal d -> obj.put(name, d);
          default -> obj.put(name, format.apply(val));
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
        cells.add(val == null ? "NULL" : format.apply(val));
      }
      appendMdRow(sb, cells);
    }
    return sb.toString();
  }

  private static void appendMdRow(StringBuilder sb, List<String> cells) {
    sb.append('|');
    for (var cell : cells) {
      var clean = cell.replace("\r\n", " ").replace("\n", " ").replace("|", "\\|");
      sb.append(' ').append(clean).append(" |");
    }
  }

  /** SQL {@code INSERT INTO} statements for each row. */
  public static String sqlInserts(
      String table,
      Provider provider,
      List<String> columns,
      List<List<Object>> rows,
      Function<Object, String> format) {
    var target = table == null || table.isBlank()
        ? "results"
        : (provider == null ? table : Names.quoted(table, provider));
    var colList = columns.stream()
        .map(c -> provider == null ? c : Names.quoted(c, provider))
        .collect(java.util.stream.Collectors.joining(", "));
    boolean escapeBackslash = provider != null && provider.dialect().syntax().backslashEscapes();
    var sb = new StringBuilder();
    for (int r = 0; r < rows.size(); r++) {
      if (r > 0) {
        sb.append('\n');
      }
      var row = rows.get(r);
      sb.append("INSERT INTO ").append(target).append(" (").append(colList).append(") VALUES (");
      for (int c = 0; c < columns.size(); c++) {
        if (c > 0) {
          sb.append(", ");
        }
        Object val = c < row.size() ? row.get(c) : null;
        sb.append(sqlValue(val, format, escapeBackslash));
      }
      sb.append(");");
    }
    return sb.toString();
  }

  private static String sqlValue(
      Object val, Function<Object, String> format, boolean escapeBackslash) {
    return switch (val) {
      case null -> "NULL";
      case Boolean b -> b ? "TRUE" : "FALSE";
      case Number n -> n.toString();
      default -> {
        var text = format.apply(val);
        var escaped = escapeBackslash ? text.replace("\\", "\\\\") : text;
        yield "'" + escaped.replace("'", "''") + "'";
      }
    };
  }
}
