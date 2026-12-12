package dev.hoori.db.core.data;

import dev.hoori.db.core.catalog.Column;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.time.OffsetTime;
import java.time.temporal.TemporalAccessor;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;

/** H2's information schema and JDBC metadata both use SQL type names. */
public final class H2Rows extends EmbeddedRows {
  private static final String ESCAPE = " ESCAPE '!'";

  /** A catalog type, possibly with length, precision or scale. */
  public static String base(String type) {
    var name = type.toUpperCase(Locale.ROOT);
    if (name.endsWith(" ARRAY") || name.endsWith("]")) return "ARRAY";
    int start = name.indexOf('(');
    if (start < 0) return name;
    int end = name.lastIndexOf(')');
    return name.substring(0, start) + name.substring(end + 1);
  }

  public static Kind kind(String type) {
    return switch (base(type)) {
      case "TINYINT", "SMALLINT", "INTEGER", "BIGINT" -> Kind.INTEGER;
      case "NUMERIC", "DECIMAL", "DECFLOAT", "REAL", "DOUBLE PRECISION" -> Kind.DECIMAL;
      case "BOOLEAN" -> Kind.BOOLEAN;
      case "DATE" -> Kind.DATE;
      case "TIME", "TIME WITH TIME ZONE" -> Kind.TIME;
      case "TIMESTAMP" -> Kind.DATE_TIME;
      case "TIMESTAMP WITH TIME ZONE" -> Kind.DATE_TIME_ZONED;
      case "BINARY", "BINARY VARYING", "BINARY LARGE OBJECT" -> Kind.BINARY;
      case "CHARACTER", "CHARACTER VARYING", "VARCHAR_IGNORECASE", "CHARACTER LARGE OBJECT" ->
        Kind.TEXT;
      case "JSON" -> Kind.JSON;
      default -> Kind.OTHER;
    };
  }

  @Override
  Rows.Read read(Rows.Source source) {
    var type = base(source.type());
    var kind = kind(type);
    return switch (kind) {
      case INTEGER -> Rows.plain(source, kind, Long::valueOf);
      case DECIMAL ->
        Rows.plain(source, kind, value -> switch (type) {
          case "REAL" -> Float.valueOf(value);
          case "DOUBLE PRECISION" -> Double.valueOf(value);
          default -> new BigDecimal(value);
        });
      case BOOLEAN -> Rows.plain(source, kind, Boolean::valueOf);
      case DATE -> Rows.plain(source, kind, Rows::date);
      case TIME -> Rows.plain(source, kind, type.equals("TIME") ? Rows::time : OffsetTime::parse);
      case DATE_TIME -> Rows.plain(source, kind, Rows::dateTime);
      case DATE_TIME_ZONED ->
        Rows.plain(source, kind, value -> OffsetDateTime.parse(value.replace(' ', 'T')));
      case BINARY ->
        Rows.binary(source, c -> "SUBSTRING(" + c + ",1," + Rows.LIMIT + ")", "OCTET_LENGTH");
      case TEXT, JSON, OTHER -> text(source, kind);
    };
  }

  private static Rows.Read text(Rows.Source source, Kind kind) {
    if (source.sql() == null) return Rows.whole(source, kind);
    // H2 counts UTF-16 units. Fetch enough for a full page of supplementary characters.
    String column = source.sql();
    String expr = source.whole() || kind == Kind.OTHER
        ? column
        : "SUBSTRING(CAST(" + column + " AS VARCHAR),1," + (2 * Rows.LIMIT + 1) + ")";
    return new Rows.Read(Rows.field(source, kind), column, List.of(expr), (rows, i) -> {
      var value = rows.getString(i);
      return source.whole() ? value : Rows.shown(value);
    });
  }

  @Override
  String textOrder(String column) {
    return "STRINGTOUTF8(" + column + ")";
  }

  @Override
  String keyEquality() {
    return "=";
  }

  @Override
  String overriding() {
    return " OVERRIDING SYSTEM VALUE";
  }

  // H2 treats a string assigned to JSON as a JSON string unless FORMAT JSON is present.
  private record Json(String text) {}

  @Override
  public Object into(Column column, Object value) {
    return value instanceof String text && kind(column.type()) == Kind.JSON
        ? new Json(text)
        : value;
  }

  @Override
  String copiedJson(String text) {
    return literal(new Json(text));
  }

  @Override
  void bind(PreparedStatement statement, int index, Object value) throws SQLException {
    switch (value) {
      case Binary data -> statement.setBytes(index, data.bytes());
      case Json json -> statement.setString(index, json.text());
      case null, default -> statement.setObject(index, value);
    }
  }

  @Override
  public String literal(Object value) {
    return switch (value) {
      case null -> "NULL";
      case Binary data -> "X'" + HexFormat.of().formatHex(data.bytes()) + "'";
      case Json json -> literal(json.text()) + " FORMAT JSON";
      case String s -> "'" + s.replace("'", "''") + "'";
      case Boolean b -> b ? "TRUE" : "FALSE";
      case TemporalAccessor time -> literal(time.toString());
      case BigInteger _, BigDecimal _, Long _, Integer _, Double _, Float _ -> value.toString();
      default -> throw new IllegalArgumentException("Unknown value type");
    };
  }

  @Override
  String like(String column, Field field, String pattern) {
    return column + " ILIKE " + literal(pattern) + ESCAPE;
  }

  @Override
  String likeExactly(String column, Field field, String pattern) {
    return column + " LIKE " + literal(pattern) + ESCAPE;
  }

  @Override
  String equalsIgnoringCase(String column, Field field, String value) {
    return "LOWER(" + column + ") = LOWER(" + literal(value) + ")";
  }

  @Override
  String equalsExactly(String column, Field field, String value) {
    return column + " = " + literal(value);
  }

  @Override
  String matches(String column, Field field, String expression) {
    return "REGEXP_LIKE(" + column + "," + literal(expression) + ",'i')";
  }

  @Override
  String matchesExactly(String column, Field field, String expression) {
    return "REGEXP_LIKE(" + column + "," + literal(expression) + ",'c')";
  }

  @Override
  String parameter(Object value) {
    return value instanceof Json ? "? FORMAT JSON" : "?";
  }

  @Override
  String unchanged(String column, Object value, Function<Object, String> parameter) {
    // JSON and other non-character types are displayed as text. Compare that same
    // representation, including case, instead of coercing a string back to the column type.
    if (value instanceof String)
      return "STRINGTOUTF8(CAST(" + column + " AS VARCHAR)) = STRINGTOUTF8("
          + parameter.apply(value) + ")";
    return column + " IS NOT DISTINCT FROM " + parameter.apply(value);
  }

  @Override
  int parameters() {
    return 100000;
  }
}
