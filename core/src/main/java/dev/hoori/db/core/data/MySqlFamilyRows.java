package dev.hoori.db.core.data;

import static dev.hoori.db.core.data.Rows.ALIAS;
import static dev.hoori.db.core.data.Rows.LIMIT;

import dev.hoori.db.core.catalog.Column;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.log.Journal;
import dev.hoori.db.core.log.Outcome;
import dev.hoori.db.core.log.Purpose;
import dev.hoori.db.core.query.Query;
import dev.hoori.db.core.query.QueryException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalLong;
import java.util.Set;
import java.util.function.Function;
import java.util.function.UnaryOperator;

/** How MariaDB's and MySQL's tables and results are read alike; their drivers differ. */
abstract class MySqlFamilyRows extends RowsDialect {

  // The farthest an offset goes from UTC, in seconds, as ZoneOffset takes it.
  private static final int MOST_OFFSET = 18 * 60 * 60;
  // The most moments that one statement of shifted() asks about.
  private static final int ASKED = 1000;

  /** The {@code EXPLAIN} whose result has a column {@code rows}. */
  abstract String tabularExplain();

  /** How the driver gives the server's text of a value of a statement's result. */
  abstract Rows.Text raw();

  /** How the driver gives the server's text of a datetime of a statement's result. */
  abstract Rows.Text dateTime();

  /** Whether the driver reports a {@code tinyint(1)} and a {@code bit(1)} alike, as a BIT(1). */
  abstract boolean bitLikeTinyint();

  // Rather than information_schema.TABLES.TABLE_ROWS, which MySQL keeps for a day.
  @Override
  OptionalLong estimate(
      Connection connection, Provider provider, Table table, String select, boolean narrowed)
      throws QueryException {
    if (table.kind() == Table.Kind.VIEW) {
      return OptionalLong.empty();
    }
    var sql = tabularExplain() + select;
    return Journal.sql(
        provider,
        Purpose.ROWS,
        sql,
        estimate -> Outcome.rows(1),
        () -> Query.query(connection, provider, sql, rows -> {
          if (!rows.next()) {
            return OptionalLong.empty();
          }
          var examined = examined(rows);
          if (examined.isEmpty()) {
            return examined;
          }
          var estimate = examined.getAsLong();
          var filtered = filtered(rows);
          if (filtered.isPresent()) {
            return OptionalLong.of(Math.round(estimate * filtered.getAsDouble() / 100));
          }
          // The rows a scan of the whole table examines say nothing of those a condition keeps.
          return narrowed && scans(rows) ? OptionalLong.empty() : OptionalLong.of(estimate);
        }));
  }

  // The rows the plan examines, if it says: MySQL answers a plain EXPLAIN, as MariaDB's, as a tree
  // where its explain_format says so, without a column of them.
  private static OptionalLong examined(ResultSet rows) {
    try {
      var examined = rows.getLong("rows");
      return rows.wasNull() ? OptionalLong.empty() : OptionalLong.of(examined);
    } catch (SQLException _) {
      return OptionalLong.empty();
    }
  }

  // The percent of the rows examined that a condition keeps, where the plan says, as MySQL's does.
  // shortcut: MariaDB's EXPLAIN has no such column, and its EXPLAIN EXTENDED says 100 without the
  // statistics of ANALYZE TABLE … PERSISTENT FOR ALL, so a range's rows stand for those a condition
  // keeps, more where more of it holds beyond the range; ask its optimizer if that matters.
  private static OptionalDouble filtered(ResultSet rows) {
    try {
      var filtered = rows.getDouble("filtered");
      return rows.wasNull() ? OptionalDouble.empty() : OptionalDouble.of(filtered);
    } catch (SQLException _) {
      return OptionalDouble.empty();
    }
  }

  // Whether the plan reads every row of the table, or of an index of it.
  private static boolean scans(ResultSet rows) throws SQLException {
    var type = rows.getString("type");
    return "ALL".equalsIgnoreCase(type) || "index".equalsIgnoreCase(type);
  }

  @Override
  String count() {
    return "count(*)";
  }

  // MariaDB's and MySQL's catalog names each type exactly, where their drivers report tinyint(1),
  // bit(1) and bit(8) alike as BIT.
  @Override
  Rows.Described describe(
      Connection connection, Provider provider, Table table, List<Column> columns, boolean whole) {
    return new Rows.Described(
        columns.stream()
            .map(column -> read(Rows.source(provider, column, whole), column.type()))
            .toList(),
        0);
  }

  // On MariaDB and MySQL the table's columns as they are now come with the rows, from a join to
  // none of its rows, whose columns only say what they are.
  @Override
  boolean witness() {
    return true;
  }

  // MariaDB's catalog calls its json longtext, which its driver tells apart: a field has the kind
  // the witness says, of the two read alike.
  @Override
  List<Field> witnessed(
      List<Column> columns, List<Rows.Read> reads, ResultSetMetaData metadata, int selected)
      throws SQLException {
    if (metadata.getColumnCount() - selected != columns.size()) {
      return null;
    }
    var fields = new ArrayList<Field>();
    for (var i = 0; i < columns.size(); i++) {
      var at = selected + i + 1;
      var type = metadata.getColumnTypeName(at);
      var given = columns.get(i).type().toLowerCase(Locale.ROOT);
      var precision = metadata.getPrecision(at);
      // MySQL Connector/J reports tinyint(1) and bit(1) alike.
      var bit = bitLikeTinyint()
          && type.equalsIgnoreCase("bit")
          && precision == 1
          && (given.equals("bit(1)") || given.startsWith("tinyint(1)"));
      var now = read(
              new Rows.Source(metadata.getColumnLabel(at), type, ALIAS),
              catalogType(type, precision))
          .field()
          .kind();
      var was = reads.get(i).field();
      if (!metadata.getColumnLabel(at).equals(columns.get(i).name())
          || !bit && !alike(now, was.kind())
          || unsignedBigint(type.toLowerCase(Locale.ROOT)) != unsignedBigint(given)) {
        return null;
      }
      fields.add(now == was.kind() || bit ? was : new Field(was.name(), was.type(), now));
    }
    return List.copyOf(fields);
  }

  // JSON is read as text is.
  private static boolean alike(Kind now, Kind was) {
    return now == was || Set.of(Kind.TEXT, Kind.JSON).containsAll(List.of(now, was));
  }

  private static boolean unsignedBigint(String type) {
    return type.startsWith("bigint") && type.contains("unsigned");
  }

  @Override
  List<String> places(Table table) {
    return List.of();
  }

  @Override
  boolean children(Connection connection, Provider provider, long table) {
    return false;
  }

  @Override
  Rows.Read read(Rows.Source source, ResultSetMetaData metadata, int column) throws SQLException {
    return read(source, catalogType(source.type(), metadata.getPrecision(column)));
  }

  // Both drivers give the original catalog, table and column names from the wire metadata without
  // querying the server; an empty table name marks an expression or union column.
  @Override
  Origin origin(ResultSetMetaData metadata, int column) throws SQLException {
    var table = metadata.getTableName(column);
    if (table == null || table.isEmpty()) {
      return null;
    }
    var catalog = metadata.getCatalogName(column);
    var name = metadata.getColumnName(column);
    if (catalog == null || catalog.isEmpty() || name == null || name.isEmpty()) {
      return null;
    }
    return new Origin.Named(catalog, table, name);
  }

  // A session's temporary table reports the same catalog and table name as a permanent table of
  // that name, so another session cannot tell them apart and would write into the permanent one.
  @Override
  boolean temporaryTablesShadow() {
    return true;
  }

  // A statement's result has a FLOAT as the server's text of six digits, which need not name the
  // value stored: it neither edits the column nor names its row.
  @Override
  boolean edits(Field result, Kind table) {
    return !isFloat(result.type()) && super.edits(result, table);
  }

  @Override
  Optional<Resolved> resolve(Connection connection, Provider provider, Origin sample)
      throws QueryException {
    if (!(sample instanceof Origin.Named named)) {
      return Optional.empty();
    }
    var sql = "SELECT TABLE_SCHEMA, TABLE_NAME FROM information_schema.TABLES"
        + " WHERE TABLE_SCHEMA = CAST(? AS BINARY) AND TABLE_NAME = CAST(? AS BINARY)"
        + " AND TABLE_TYPE = 'BASE TABLE'";
    var catalog = provider.dialect().catalog();
    var table = Journal.sql(
        provider,
        Purpose.CATALOG,
        sql,
        found -> Outcome.rows(found == null ? 0 : 1),
        () -> Query.run(connection, provider, sql, statement -> {
          statement.setString(1, named.catalog());
          statement.setString(2, named.table());
          try (var rows = statement.executeQuery()) {
            return rows.next()
                ? new Table(catalog.database(rows), rows.getString(2), Table.Kind.TABLE)
                : null;
          }
        }));
    if (table == null) {
      return Optional.empty();
    }
    return Optional.of(new Resolved(
        table, origin -> origin instanceof Origin.Named col ? col.column() : null));
  }

  // The type as the catalog would name it, from what the driver reports: MariaDB Connector/J
  // names tinyint(1) BOOLEAN, and its json JSON as MySQL's, which its catalog calls longtext,
  // while MySQL Connector/J reports tinyint(1) and bit(1) alike as a BIT of precision 1, which is
  // taken for the tinyint(1), as a whole number holds either.
  private String catalogType(String type, int precision) {
    return switch (type.toLowerCase(Locale.ROOT)) {
      case "boolean" -> "tinyint(1)";
      case "bit" -> bitLikeTinyint() && precision == 1 ? "tinyint(1)" : "bit(" + precision + ")";
      case String other -> other;
    };
  }

  private Rows.Read read(Rows.Source source, String catalogType) {
    var type = catalogType.toLowerCase(Locale.ROOT);
    UnaryOperator<String> asText = name -> "CAST(" + name + " AS CHAR)";
    Rows.Text raw = raw();
    Rows.Text dateTime = dateTime();
    UnaryOperator<String> start = name -> "SUBSTRING(" + name;
    var length = "LENGTH(";
    return switch (type.split("[( ]", 2)[0]) {
      case "tinyint", "smallint", "mediumint", "int", "integer" ->
        Rows.plain(source, Kind.INTEGER, Long::valueOf);
      case "bigint" ->
        Rows.plain(
            source, Kind.INTEGER, type.contains("unsigned") ? BigInteger::new : Long::valueOf);
      // MySQL Connector/J's getString() writes a year as a date.
      case "year" ->
        Rows.plain(
            source, Kind.INTEGER, name -> "CAST(" + name + " AS UNSIGNED)", raw, Long::valueOf);
      // Of a statement's result, MariaDB Connector/J's getString() writes true or false.
      case "bit" ->
        type.equals("bit(1)")
            ? Rows.plain(
                source, Kind.BOOLEAN, name -> name + " + 0", MySqlFamilyRows::bit, "1"::equals)
            : Rows.binary(source, name -> name, "LENGTH");
      case "decimal", "numeric" -> Rows.plain(source, Kind.DECIMAL, BigDecimal::new);
      // As a double, which holds it exactly: the servers write a float with six digits, which
      // need not name it, and a double with as many as name it.
      case "float" -> Rows.plain(source, Kind.DECIMAL, name -> name + " + 0e0", Float::valueOf);
      case "double", "real" -> Rows.plain(source, Kind.DECIMAL, Double::valueOf);
      // As the server writes them.
      case "date" -> Rows.plain(source, Kind.DATE, asText, raw, Rows::date);
      case "time" -> Rows.plain(source, Kind.TIME, asText, raw, Rows::time);
      case "datetime" -> Rows.plain(source, Kind.DATE_TIME, asText, dateTime, Rows::dateTime);
      // The server writes a timestamp in the session's zone; UNIX_TIMESTAMP() gives the moment it
      // stores, and 0 for a zero date, which no timestamp is otherwise. A statement's result has
      // only the text, which is the time in the session's zone.
      case "timestamp" ->
        source.sql() == null
            ? Rows.plain(source, Kind.DATE_TIME, asText, dateTime, Rows::dateTime)
            : new Rows.Read(
                Rows.field(source, Kind.DATE_TIME_ZONED),
                source.sql(),
                List.of(asText.apply(source.sql()), unixTimestamp(source.sql())),
                MySqlFamilyRows::timestamp);
      case "json" -> Rows.text(source, Kind.JSON, start, length);
      case "char", "varchar", "tinytext", "text", "mediumtext", "longtext", "enum", "set" ->
        Rows.text(source, Kind.TEXT, start, length)
            .withBytes(Rows.bytes(source, MySqlFamilyRows::bytes));
      // The spatial types are sent as the server stores them: an SRID and the geometry's WKB.
      case "binary",
          "varbinary",
          "tinyblob",
          "blob",
          "mediumblob",
          "longblob",
          "geometry",
          "point",
          "linestring",
          "polygon",
          "multipoint",
          "multilinestring",
          "multipolygon",
          "geometrycollection",
          "geomcollection" ->
        Rows.binary(source, name -> "SUBSTRING(" + name + ", 1, " + LIMIT + ")", "LENGTH");
      default -> Rows.text(source, Kind.OTHER, start, length);
    };
  }

  // The text in utf8mb4, whose bytes go as its code points do, of whatever type and character set.
  @Override
  String textOrder(String column) {
    return bytes(utf8("CAST(" + column + " AS CHAR)"));
  }

  @Override
  String keyEquality() {
    return "=";
  }

  // Numbers as numbers, as the servers compare a number with a text as floating point, a float as
  // the double that names it; binary data as bytes, and anything else as the server's text, which
  // it reads as the column's type.
  @Override
  void bind(PreparedStatement statement, int index, Object value) throws SQLException {
    switch (value) {
      case null -> statement.setNull(index, Types.NULL);
      case Long number -> statement.setLong(index, number);
      case BigInteger number -> statement.setBigDecimal(index, new BigDecimal(number));
      case BigDecimal number -> statement.setBigDecimal(index, number);
      case Float number -> statement.setDouble(index, Rows.named(number));
      case Double number -> statement.setDouble(index, number);
      case Boolean truth -> statement.setBoolean(index, truth);
      case Binary binary -> statement.setBytes(index, binary.bytes());
      case OffsetDateTime moment -> statement.setBigDecimal(index, seconds(moment));
      default -> statement.setString(index, Rows.text(value, false));
    }
  }

  // An AUTO_INCREMENT moves past a value written into it by itself. MariaDB's sequences, which a
  // default may take a value of, are left as they are, as a copy of rows leaves them.
  @Override
  List<String> afterWrites(Provider provider, Table table) {
    return List.of();
  }

  // A text as the servers read it unless their SQL mode says NO_BACKSLASH_ESCAPES, a NUL as an
  // escape that clients read in any text, and a moment with its offset, as MySQL reads it, which
  // tells that it is in UTC.
  @Override
  public String literal(Object value) {
    return switch (value) {
      case null -> "NULL";
      case Boolean truth -> truth.booleanValue() ? "TRUE" : "FALSE";
      case Long number -> Rows.text(number, false);
      case BigInteger number -> Rows.text(number, false);
      case BigDecimal number -> Rows.text(number, false);
      case Float number -> Rows.text(number, false);
      case Double number -> Rows.text(number, false);
      case Binary binary -> "X'" + HexFormat.of().formatHex(binary.bytes()) + "'";
      default ->
        "'"
            + Rows.text(value, false).replace("\\", "\\\\").replace("'", "''").replace("\0", "\\0")
            + "'";
    };
  }

  // A moment as parameter() binds it, as the seconds since 1970 that FROM_UNIXTIME() takes in the
  // session's zone, as MariaDB reads no offset in a literal; in an hour that the zone repeats it
  // can be the other moment, which a script cannot ask the server first, as changeable() does.
  @Override
  String scriptLiteral(Object value) {
    return value instanceof OffsetDateTime moment
        ? "FROM_UNIXTIME(" + literal(seconds(moment)) + ")"
        : literal(value);
  }

  // A backslash in a literal is an escape, as literal() writes it, but in the SQL mode
  // NO_BACKSLASH_ESCAPES, which some servers and sessions have: a script takes that out of the
  // session's mode for its run, and puts the mode back after it.
  @Override
  List<String> scriptOpens() {
    return List.of("SET @hooridb_sql_mode = @@SESSION.sql_mode, SESSION sql_mode = TRIM(BOTH ','"
        + " FROM REPLACE(CONCAT(',', @@SESSION.sql_mode, ','), ',NO_BACKSLASH_ESCAPES,', ','))");
  }

  @Override
  List<String> scriptCloses() {
    return List.of("SET SESSION sql_mode = @hooridb_sql_mode");
  }

  // Text in UTF-8 compared by its bytes, as unchanged() does, so that no collation makes accents
  // or, where it should count, case alike.
  private String bytes(String column, String value, boolean lower) {
    var left = utf8(column);
    var right = utf8Text(value);
    return lower
        ? bytes("LOWER(" + left + ")") + " = " + bytes("LOWER(" + right + ")")
        : bytes(left) + " = " + bytes(right);
  }

  @Override
  String like(String column, Field field, String pattern) {
    return "LOWER(" + utf8(column) + ") LIKE LOWER(" + utf8Text(pattern)
        + ") COLLATE utf8mb4_bin ESCAPE '!'";
  }

  @Override
  String likeExactly(String column, Field field, String pattern) {
    return utf8(column) + " LIKE " + utf8Text(pattern) + " COLLATE utf8mb4_bin ESCAPE '!'";
  }

  @Override
  String equalsIgnoringCase(String column, Field field, String value) {
    return bytes(column, value, true);
  }

  @Override
  String equalsExactly(String column, Field field, String value) {
    return bytes(column, value, false);
  }

  @Override
  String matches(String column, Field field, String expression) {
    return utf8(column) + " REGEXP " + text("(?i)" + expression);
  }

  // By a binary collation, which no collation of the column's makes case-insensitive.
  @Override
  String matchesExactly(String column, Field field, String expression) {
    return utf8(column) + " COLLATE utf8mb4_bin REGEXP " + text(expression);
  }

  // A text that the conditions compare with, read alike whatever the SQL mode says: with a
  // backslash, which NO_BACKSLASH_ESCAPES takes as itself and otherwise escapes, as its UTF-8
  // bytes in hexadecimal, read as text in utf8mb4.
  private String text(String value) {
    return value.indexOf('\\') < 0 ? literal(value) : utf8(hex(value));
  }

  // The text in utf8mb4, as text() reads it.
  private String utf8Text(String value) {
    return utf8(value.indexOf('\\') < 0 ? literal(value) : hex(value));
  }

  private static String hex(String value) {
    return "X'" + HexFormat.of().formatHex(value.getBytes(StandardCharsets.UTF_8)) + "'";
  }

  // A moment as the seconds it stores, as unchanged() compares it: MariaDB reads no offset in a
  // literal. A FLOAT with the float the number names, as a table's rows show it, as a float.
  @Override
  String compare(String column, Field field, String operator, Object value) {
    if (value instanceof OffsetDateTime moment) {
      return unixTimestamp(column) + " " + operator + " " + literal(seconds(moment));
    }
    if (isFloat(field.type())
        && value instanceof BigDecimal number
        && Float.isFinite(number.floatValue())) {
      return column + " " + operator + " " + asFloat(literal(number.floatValue()));
    }
    return super.compare(column, field, operator, value);
  }

  // A moment as the seconds since 1970, as UNIX_TIMESTAMP() reads it: the server takes a text of a
  // timestamp in the session's zone, and the session must keep it, which a DATETIME's DEFAULT
  // CURRENT_TIMESTAMP is written in. FROM_UNIXTIME() gives the time in that zone, which in an
  // hour that the zone repeats can be the other moment's, as changeable() asks.
  @Override
  String parameter(Object value) {
    return value instanceof OffsetDateTime ? "FROM_UNIXTIME(?)" : "?";
  }

  // Texts compare by their UTF-8 bytes so no collation or PAD SPACE blurs them; binary values
  // (including bit(n) and spatial types) compare as bytes, as MariaDB compares BIT with a bound
  // binary value numerically otherwise; a FLOAT exactly, as a table's rows have it whole and a
  // statement's result edits none (see edits()).
  @Override
  String unchanged(String column, Object value, Function<Object, String> parameter) {
    if (value == null) {
      return column + " IS NULL";
    }
    if (value instanceof String) {
      return bytes(utf8(column)) + " = " + bytes(parameter.apply(value));
    }
    if (value instanceof Binary) {
      return bytes(column) + " = " + bytes(parameter.apply(value));
    }
    // As the moment it stores, which the session's zone may show alike for two.
    if (value instanceof OffsetDateTime moment) {
      return unixTimestamp(column) + " = " + parameter.apply(seconds(moment));
    }
    if (value instanceof Float) {
      return column + " = " + asFloat(parameter.apply(value));
    }
    return column + " = " + parameter.apply(value);
  }

  private static String asFloat(String expression) {
    return "CAST(" + expression + " AS FLOAT)";
  }

  private static boolean isFloat(String type) {
    return type != null && type.toLowerCase(Locale.ROOT).startsWith("float");
  }

  // A number for a FLOAT as the float it names, as the grid shows it, which bind() and literal()
  // send as Rows.named() says: as a decimal or a text the servers read it as a double first, which
  // can round to the next float, as 7.038531E-26's does. A text that is no number stays as it is,
  // for the server to read or refuse, and so does a number for a FLOAT(M,D), which the server
  // rounds
  // to its scale before the float.
  @Override
  public Object into(Column column, Object value) {
    var number = switch (value) {
      case BigDecimal decimal -> decimal;
      case String text -> decimal(text);
      case null, default -> null;
    };
    if (!isFloat(column.type())
        || column.type().indexOf('(') >= 0
        || number == null
        || !Float.isFinite(number.floatValue())) {
      return value;
    }
    return number.floatValue();
  }

  private static BigDecimal decimal(String text) {
    try {
      return new BigDecimal(text.strip());
    } catch (NumberFormatException _) {
      return null;
    }
  }

  private static String utf8(String expression) {
    return "CONVERT(" + expression + " USING utf8mb4)";
  }

  private static String unixTimestamp(String expression) {
    return "UNIX_TIMESTAMP(" + expression + ")";
  }

  private static String bytes(String expression) {
    return "CAST(" + expression + " AS BINARY)";
  }

  // A moment must come back as itself from the session's time, and the table keep transactions.
  @Override
  boolean changeable(Connection connection, Provider provider, Table table, List<Object> values)
      throws QueryException {
    var checked = new HashSet<OffsetDateTime>();
    for (var value : values) {
      if (value instanceof OffsetDateTime moment && checked.add(moment)) {
        var seconds = seconds(moment);
        var roundTrip = "SELECT UNIX_TIMESTAMP(FROM_UNIXTIME(?))";
        var back = Journal.sql(
            provider,
            Purpose.CHANGES,
            roundTrip,
            b -> Outcome.rows(1),
            () -> Query.run(connection, provider, roundTrip, statement -> {
              statement.setBigDecimal(1, seconds);
              try (var rows = statement.executeQuery()) {
                rows.next();
                return rows.getBigDecimal(1);
              }
            }));
        if (back == null || back.compareTo(seconds) != 0) {
          return false;
        }
      }
    }
    return transactional(connection, provider, table, Purpose.CHANGES);
  }

  // A moment goes in as FROM_UNIXTIME() of its seconds, as parameter() says: those whose whole
  // seconds do not come back as themselves from the session's time, or not at all where they are
  // out of its range, a statement for each thousand.
  @Override
  Set<OffsetDateTime> shifted(
      Connection connection, Provider provider, Purpose purpose, Collection<OffsetDateTime> moments)
      throws QueryException {
    var distinct = List.copyOf(new LinkedHashSet<>(moments));
    var shifted = new HashSet<OffsetDateTime>();
    for (var from = 0; from < distinct.size(); from += ASKED) {
      var asked = distinct.subList(from, Math.min(distinct.size(), from + ASKED));
      var sql = "SELECT "
          + String.join(
              ", ", Collections.nCopies(asked.size(), "UNIX_TIMESTAMP(FROM_UNIXTIME(?))"));
      Journal.sql(
          provider,
          purpose,
          sql,
          s -> Outcome.rows(1),
          () -> Query.run(connection, provider, sql, statement -> {
            for (var i = 0; i < asked.size(); i++) {
              statement.setLong(i + 1, asked.get(i).toEpochSecond());
            }
            try (var rows = statement.executeQuery()) {
              rows.next();
              for (var i = 0; i < asked.size(); i++) {
                var back = rows.getLong(i + 1);
                if (rows.wasNull() || back != asked.get(i).toEpochSecond()) {
                  shifted.add(asked.get(i));
                }
              }
            }
            return null;
          }));
    }
    return shifted;
  }

  // The most placeholders of a prepared statement, which the server counts in 16 bits.
  @Override
  int parameters() {
    return 65_535;
  }

  // Engines such as MyISAM, MEMORY and Aria keep no transactions; a table that is not found fails
  // the statement that names it.
  @Override
  boolean transactional(Connection connection, Provider provider, Table table, Purpose purpose)
      throws QueryException {
    var sql = "SELECT e.TRANSACTIONS FROM information_schema.TABLES t"
        + " JOIN information_schema.ENGINES e ON e.ENGINE = t.ENGINE"
        + " WHERE t.TABLE_SCHEMA = ? AND t.TABLE_NAME = ?";
    return Journal.sql(
        provider,
        purpose,
        sql,
        ok -> Outcome.rows(1),
        () -> Query.run(connection, provider, sql, statement -> {
          statement.setString(1, table.container().name());
          statement.setString(2, table.name());
          try (var rows = statement.executeQuery()) {
            return !rows.next() || "YES".equalsIgnoreCase(rows.getString(1));
          }
        }));
  }

  private static BigDecimal seconds(OffsetDateTime moment) {
    return BigDecimal.valueOf(moment.toEpochSecond()).add(BigDecimal.valueOf(moment.getNano(), 9));
  }

  private static String bit(ResultSet rows, int index) throws SQLException {
    var bytes = rows.getBytes(index);
    if (bytes == null) {
      return null;
    }
    return bytes.length == 1 && bytes[0] == 1 ? "1" : "0";
  }

  // The moment of a timestamp's seconds since 1970, with the offset of its text in the session's
  // zone; its text where they are 0, a zero date.
  private static Object timestamp(ResultSet rows, int index) throws SQLException {
    var text = rows.getString(index);
    if (text == null) {
      return null;
    }
    try {
      var seconds = new BigDecimal(rows.getString(index + 1));
      if (seconds.signum() == 0) {
        return text;
      }
      var nanos = seconds.remainder(BigDecimal.ONE).movePointRight(9).longValue();
      return written(
          Instant.ofEpochSecond(seconds.longValue(), nanos).atOffset(ZoneOffset.UTC),
          Rows.dateTime(text));
    } catch (RuntimeException _) {
      return text;
    }
  }

  /**
   * The moment, given in UTC, with the offset at which the session's zone wrote it as {@code
   * local}; as it is where {@code local} is no time or no offset would write it so.
   */
  static OffsetDateTime written(OffsetDateTime moment, Object local) {
    if (!(local instanceof LocalDateTime time)) {
      return moment;
    }
    // The seconds the text runs ahead of the moment's own in UTC: in whole minutes since 1970, as
    // offsets are, where a zone that counts leap seconds is not.
    long offset = time.toEpochSecond(ZoneOffset.UTC) - moment.toEpochSecond();
    return time.getNano() == moment.getNano() && offset % 60 == 0 && Math.abs(offset) <= MOST_OFFSET
        ? moment.withOffsetSameInstant(ZoneOffset.ofTotalSeconds((int) offset))
        : moment;
  }
}
