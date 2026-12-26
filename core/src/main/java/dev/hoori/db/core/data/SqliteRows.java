package dev.hoori.db.core.data;

import dev.hoori.db.core.catalog.Column;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.temporal.TemporalAccessor;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;

/** Declared types guide editing. The actual storage class can differ from row to row. */
public final class SqliteRows extends EmbeddedRows {
  /** Affinity in SQLite's precedence order, with text input for unconstrained columns. */
  public static Kind kind(String type) {
    var t = type.toUpperCase(Locale.ROOT);
    if (t.contains("INT")) return Kind.INTEGER;
    if (t.contains("CHAR")
        || t.contains("CLOB")
        || t.contains("TEXT")
        || t.isEmpty()
        || t.equals("ANY")) return Kind.TEXT;
    if (t.contains("BLOB")) return Kind.BINARY;
    if (t.contains("REAL")
        || t.contains("FLOA")
        || t.contains("DOUB")
        || t.contains("NUM")
        || t.contains("DEC")) return Kind.DECIMAL;
    return Kind.TEXT;
  }

  @Override
  Rows.Read read(Rows.Source source) {
    var field = Rows.field(source, kind(source.type()));
    if (source.sql() == null) {
      return new Rows.Read(field, null, List.of(), (r, i) -> value(r, i, false));
    }
    return new Rows.Read(field, source.sql(), List.of(source.sql()), (r, i) -> {
      var v = value(r, i, source.whole());
      if (source.whole()) return v;
      return Rows.shown(v);
    });
  }

  private static Object value(ResultSet rows, int i, boolean wholeBinary) throws SQLException {
    var value = rows.getObject(i);
    return switch (value) {
      case Integer n -> n.longValue();
      case byte[] bytes ->
        wholeBinary ? new Binary(bytes, bytes.length) : Rows.binaryPreview(bytes);
      case null, default -> value;
    };
  }

  @Override
  String textOrder(String column) {
    return column + " COLLATE BINARY";
  }

  @Override
  String keyEquality() {
    return "COLLATE BINARY =";
  }

  @Override
  public Object into(Column column, Object value) {
    return value;
  }

  @Override
  void bind(PreparedStatement statement, int index, Object value) throws SQLException {
    switch (value) {
      case Binary data -> statement.setBytes(index, data.bytes());
      case TemporalAccessor time -> statement.setString(index, time.toString());
      case null, default -> statement.setObject(index, value);
    }
  }

  @Override
  public String literal(Object value) {
    return switch (value) {
      case null -> "NULL";
      case Binary data -> blob(data.bytes());
      case String s
      when s.indexOf('\0') >= 0 -> "CAST(" + blob(s.getBytes(StandardCharsets.UTF_8)) + " AS TEXT)";
      case String s -> "'" + s.replace("'", "''") + "'";
      case Boolean b -> b ? "1" : "0";
      case TemporalAccessor time -> literal(time.toString());
      case BigInteger _, BigDecimal _, Long _, Integer _, Double _, Float _ -> value.toString();
      default -> throw new IllegalArgumentException("Unknown value type");
    };
  }

  private static String blob(byte[] bytes) {
    return "X'" + HexFormat.of().formatHex(bytes) + "'";
  }

  @Override
  String like(String column, Field field, String pattern) {
    return column + " LIKE " + literal(pattern) + " ESCAPE '!'";
  }

  @Override
  String likeExactly(String column, Field field, String pattern) {
    var glob = new StringBuilder();
    for (int i = 0; i < pattern.length(); i++) {
      char c = pattern.charAt(i);
      if (c == '!') glob.append(pattern.charAt(++i));
      else
        glob.append(
            switch (c) {
              case '%' -> "*";
              case '_' -> "?";
              case '*', '?', '[' -> "[" + c + "]";
              default -> String.valueOf(c);
            });
    }
    return column + " GLOB " + literal(glob.toString());
  }

  @Override
  String equalsIgnoringCase(String column, Field field, String value) {
    return column + " COLLATE NOCASE = " + literal(value);
  }

  @Override
  String equalsExactly(String column, Field field, String value) {
    return column + " COLLATE BINARY = " + literal(value);
  }

  @Override
  public boolean regularExpressions() {
    // SQLite recognizes REGEXP but Xerial supplies no regexp() function.
    return false;
  }

  @Override
  String matches(String column, Field field, String expression) {
    return column + " REGEXP " + literal(expression);
  }

  @Override
  String matchesExactly(String column, Field field, String expression) {
    return matches(column, field, expression);
  }

  @Override
  String parameter(Object value) {
    return "?";
  }

  @Override
  String unchanged(String column, Object value, Function<Object, String> parameter) {
    return column + " COLLATE BINARY IS " + parameter.apply(value);
  }

  @Override
  String lockRows() {
    return "";
  }

  @Override
  int parameters() {
    return 32766;
  }
}
