package dev.hoori.db.core.data;

import dev.hoori.db.core.catalog.Column;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.log.Purpose;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.time.temporal.TemporalAccessor;
import java.util.Collection;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.function.Function;

/** Declared types guide editing. The actual storage class can differ from row to row. */
public final class SqliteRows extends RowsDialect {
  @Override
  List<String> afterWrites(Provider provider, Table table) {
    return List.of();
  }

  @Override
  OptionalLong estimate(
      Connection connection, Provider provider, Table table, String select, boolean narrowed) {
    return OptionalLong.empty();
  }

  @Override
  String count() {
    return "count(*)";
  }

  @Override
  Rows.Described describe(
      Connection connection, Provider provider, Table table, List<Column> columns, boolean whole) {
    return new Rows.Described(
        columns.stream().map(c -> read(Rows.source(provider, c, whole))).toList(), 0);
  }

  @Override
  boolean witness() {
    return true;
  }

  @Override
  List<Field> witnessed(
      List<Column> columns, List<Rows.Read> reads, ResultSetMetaData metadata, int selected)
      throws SQLException {
    return sameColumns(columns, metadata, selected)
        ? reads.stream().map(Rows.Read::field).toList()
        : null;
  }

  private static boolean sameColumns(List<Column> columns, ResultSetMetaData metadata, int selected)
      throws SQLException {
    if (metadata.getColumnCount() != selected + columns.size()) return false;
    for (int i = 0; i < columns.size(); i++) {
      if (!columns.get(i).name().equals(metadata.getColumnLabel(selected + i + 1))) return false;
    }
    return true;
  }

  @Override
  List<String> places(Table table) {
    return List.of();
  }

  @Override
  boolean children(Connection connection, Provider provider, long table) {
    return false;
  }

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
  Rows.Read read(Rows.Source source, ResultSetMetaData metadata, int column) {
    return read(source);
  }

  private static Rows.Read read(Rows.Source source) {
    var field = Rows.field(source, kind(source.type()));
    if (source.sql() == null) return new Rows.Read(field, null, List.of(), SqliteRows::value);
    return new Rows.Read(field, source.sql(), List.of(source.sql()), (r, i) -> {
      var v = value(r, i);
      if (source.whole()) return v;
      return Rows.shown(v);
    });
  }

  private static Object value(ResultSet rows, int i) throws SQLException {
    var value = rows.getObject(i);
    return switch (value) {
      case Integer n -> n.longValue();
      case byte[] bytes -> new Binary(bytes, bytes.length);
      case null, default -> value;
    };
  }

  // JDBC labels do not establish which attached file or temporary table a result came from.
  @Override
  Origin origin(ResultSetMetaData metadata, int column) {
    return null;
  }

  @Override
  boolean temporaryTablesShadow() {
    return true;
  }

  @Override
  Optional<Resolved> resolve(Connection connection, Provider provider, Origin sample) {
    return Optional.empty();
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
  String defaults(String table, String firstColumn) {
    return "INSERT INTO " + table + " DEFAULT VALUES";
  }

  @Override
  boolean changeable(Connection connection, Provider provider, Table table, List<Object> values) {
    return true;
  }

  @Override
  Set<OffsetDateTime> shifted(
      Connection connection,
      Provider provider,
      Purpose purpose,
      Collection<OffsetDateTime> moments) {
    return Set.of();
  }

  @Override
  int parameters() {
    return 32766;
  }

  @Override
  boolean transactional(Connection connection, Provider provider, Table table, Purpose purpose) {
    return true;
  }
}
