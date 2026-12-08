package dev.hoori.db.core.data;

import static dev.hoori.db.core.data.Rows.ALIAS;
import static dev.hoori.db.core.data.Rows.LIMIT;

import dev.hoori.db.core.catalog.Column;
import dev.hoori.db.core.catalog.Schema;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.dialect.CatalogDialect;
import dev.hoori.db.core.log.Journal;
import dev.hoori.db.core.log.Outcome;
import dev.hoori.db.core.log.Purpose;
import dev.hoori.db.core.query.Query;
import dev.hoori.db.core.query.QueryException;
import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Types;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.function.Function;

/** How PostgreSQL's tables and results are read, with pgjdbc. */
public final class PostgreSqlRows extends RowsDialect {

  private static final String NUM_NULLS = "pg_catalog.num_nulls(";

  // PostgreSQL's built-in types, by the OIDs it gives them for good; a user's type may have any of
  // their names.
  private static final int BOOL = 16;
  private static final int BYTEA = 17;
  private static final int NAME = 19;
  private static final int INT8 = 20;
  private static final int INT2 = 21;
  private static final int INT4 = 23;
  private static final int TEXT = 25;
  private static final int OID = 26;
  private static final int JSON = 114;
  private static final int FLOAT4 = 700;
  private static final int FLOAT8 = 701;
  private static final int BPCHAR = 1042;
  private static final int VARCHAR = 1043;
  private static final int DATE = 1082;
  private static final int TIME_OF_DAY = 1083;
  private static final int TIMESTAMP = 1114;
  private static final int TIMESTAMPTZ = 1184;
  private static final int TIMETZ = 1266;
  private static final int NUMERIC = 1700;
  private static final int JSONB = 3802;

  public PostgreSqlRows() {
    // Nothing to set up.
  }

  // The first line of the plan is its top: "Seq Scan on t  (cost=0.00..19.00 rows=900 ...".
  @Override
  OptionalLong estimate(
      Connection connection, Provider provider, Table table, String select, boolean narrowed)
      throws QueryException {
    var sql = "EXPLAIN " + select;
    return Journal.sql(
        provider,
        Purpose.ROWS,
        sql,
        estimate -> Outcome.rows(1),
        () -> Query.query(
            connection, provider, sql, rows -> Rows.planned(rows.next() ? rows.getString(1) : "")));
  }

  @Override
  String count() {
    return "pg_catalog.count(*)";
  }

  // PostgreSQL's types are told from what pgjdbc reports of a query that reads no row, which is
  // the base type of a domain.
  @Override
  Rows.Described describe(
      Connection connection, Provider provider, Table table, List<Column> columns, boolean whole)
      throws QueryException {
    // All the table's columns, so that the given ones can be told to be them still.
    var sql = "SELECT " + ALIAS + ".* FROM " + Rows.qualified(provider, table) + " AS " + ALIAS
        + " WHERE false";
    var described = Journal.sql(
        provider,
        Purpose.ROWS,
        sql,
        d -> Outcome.rows(0),
        () -> Query.query(connection, provider, sql, rows -> {
          var metadata = rows.getMetaData();
          if (metadata.getColumnCount() != columns.size()) {
            return null;
          }
          for (var i = 0; i < columns.size(); i++) {
            if (!metadata.getColumnLabel(i + 1).equals(columns.get(i).name())) {
              return null;
            }
          }
          if (columns.isEmpty()) {
            return new Rows.Described(List.of(), 0);
          }
          var reads = new ArrayList<Rows.Read>();
          for (var i = 0; i < columns.size(); i++) {
            reads.add(read(Rows.source(provider, columns.get(i), whole), metadata, i + 1));
          }
          return new Rows.Described(
              reads, Integer.toUnsignedLong(field(metadata, 1, "getTableOid")));
        }));
    if (described == null) {
      throw Rows.changed(table);
    }
    return described;
  }

  // PostgreSQL's values are read by the types the server reports for that very read.
  @Override
  boolean witness() {
    return false;
  }

  @Override
  List<Field> witnessed(
      List<Column> columns, List<Rows.Read> reads, ResultSetMetaData metadata, int selected) {
    return reads.stream().map(Rows.Read::field).toList(); // never asked, without a witness
  }

  // Real places of rows: a foreign table's may all be the same, and a view has none.
  @Override
  List<String> places(Table table) {
    return table.kind() == Table.Kind.TABLE
        ? List.of(ALIAS + ".tableoid", ALIAS + ".ctid")
        : List.of();
  }

  // Whether the PostgreSQL table has or had children, or may have, where its OID is not known.
  @Override
  boolean children(Connection connection, Provider provider, long table) throws QueryException {
    if (table == 0) {
      return true;
    }
    var sql = "SELECT c.relhassubclass AND c.relkind OPERATOR(pg_catalog.=) 'r'"
        + " FROM pg_catalog.pg_class c WHERE c.oid OPERATOR(pg_catalog.=) " + table;
    return Journal.sql(
        provider,
        Purpose.ROWS,
        sql,
        has -> Outcome.rows(1),
        () -> Query.query(connection, provider, sql, rows -> !rows.next() || rows.getBoolean(1)));
  }

  @Override
  Rows.Read read(Rows.Source source, ResultSetMetaData metadata, int column) throws SQLException {
    return read(source, field(metadata, column, "getOID"), metadata.getColumnType(column));
  }

  // pgjdbc's Field holds the table OID and column position without querying the server; a position
  // of 0 or below marks an expression or a system column such as ctid.
  @Override
  Origin origin(ResultSetMetaData metadata, int column) {
    var table = Integer.toUnsignedLong(field(metadata, column, "getTableOid"));
    var position = field(metadata, column, "getPositionInTable");
    return table == 0 || position <= 0 ? null : new Origin.Oid(table, position);
  }

  // PostgreSQL tells temporary tables apart by relpersistence on the OID itself.
  @Override
  boolean temporaryTablesShadow() {
    return false;
  }

  @Override
  Optional<Resolved> resolve(Connection connection, Provider provider, Origin sample)
      throws QueryException {
    if (!(sample instanceof Origin.Oid oid)) {
      return Optional.empty();
    }
    var sql = "SELECT d.datname, d.datistemplate, n.nspname, c.relname, a.attnum, a.attname"
        + " FROM pg_catalog.pg_class c"
        + " JOIN pg_catalog.pg_namespace n ON n.oid OPERATOR(pg_catalog.=) c.relnamespace"
        + " JOIN pg_catalog.pg_database d"
        + " ON d.datname OPERATOR(pg_catalog.=) pg_catalog.current_database()"
        + " JOIN pg_catalog.pg_attribute a ON a.attrelid OPERATOR(pg_catalog.=) c.oid"
        + " WHERE c.oid OPERATOR(pg_catalog.=) '" + oid.table() + "'::pg_catalog.oid"
        + " AND c.relkind OPERATOR(pg_catalog.=) ANY ('{r,p}'::pg_catalog.\"char\"[])"
        + " AND c.relpersistence OPERATOR(pg_catalog.<>) 't'"
        + " AND a.attnum OPERATOR(pg_catalog.>) 0"
        + " AND NOT a.attisdropped";
    var catalog = provider.dialect().catalog();
    var found = Journal.sql(
        provider,
        Purpose.CATALOG,
        sql,
        columns -> Outcome.rows(columns == null ? 0 : columns.names().size()),
        () -> Query.query(connection, provider, sql, rows -> found(rows, catalog)));
    if (found == null) {
      return Optional.empty();
    }
    var names = found.names();
    return Optional.of(new Resolved(
        found.table(),
        origin -> origin instanceof Origin.Oid col ? names.get(col.position()) : null));
  }

  private record Found(Table table, Map<Integer, String> names) {}

  // The table of the rows, one per column, with its columns' names by position; null without rows.
  private static Found found(ResultSet rows, CatalogDialect catalog) throws SQLException {
    Table table = null;
    var names = new HashMap<Integer, String>();
    while (rows.next()) {
      if (table == null) {
        var schemaName = rows.getString(3);
        var schema =
            new Schema(catalog.database(rows), schemaName, catalog.systemSchema(schemaName));
        table = new Table(schema, rows.getString(4), Table.Kind.TABLE);
      }
      names.put(rows.getInt(5), rows.getString(6));
    }
    return table == null ? null : new Found(table, Map.copyOf(names));
  }

  // pgjdbc's own field of the result has the OIDs of the column's type and table, which JDBC does
  // not give; where they cannot be read, 0 makes every column text, and a table one with children.
  private static int field(ResultSetMetaData metadata, int column, String getter) {
    try {
      var field = getField(metadata.getClass());
      field.setAccessible(true);
      var value = field.invoke(metadata, column);
      return (int) value.getClass().getMethod(getter).invoke(value);
    } catch (ReflectiveOperationException | RuntimeException _) {
      return 0;
    }
  }

  // The getField(int) of the type or of the nearest superclass that declares it.
  private static Method getField(Class<?> type) throws NoSuchMethodException {
    for (Class<?> declaring = type; declaring != null; declaring = declaring.getSuperclass()) {
      try {
        return declaring.getDeclaredMethod("getField", int.class);
      } catch (NoSuchMethodException _) {
        // Declared further up, if at all.
      }
    }
    throw new NoSuchMethodException("getField(int)");
  }

  private static Rows.Read read(Rows.Source source, int oid, int jdbcType) {
    return switch (oid) {
      case INT2, INT4, INT8, OID -> Rows.plain(source, Kind.INTEGER, Long::valueOf);
      case NUMERIC -> Rows.plain(source, Kind.DECIMAL, PostgreSqlRows::decimal);
      // shortcut: a float loses digits if a statement on the connection lowered pgjdbc's
      // extra_float_digits; read it in binary if the app ever lets users set it.
      case FLOAT4 -> Rows.plain(source, Kind.DECIMAL, Float::valueOf);
      case FLOAT8 -> Rows.plain(source, Kind.DECIMAL, Double::valueOf);
      case BOOL -> Rows.plain(source, Kind.BOOLEAN, "t"::equals);
      case TEXT, VARCHAR, NAME ->
        Rows.text(
                source, Kind.TEXT, name -> "pg_catalog.substr(" + name, "pg_catalog.octet_length(")
            .withBytes(Rows.bytes(source, name -> name + " COLLATE pg_catalog.\"C\""));
      // As the server writes it, with the spaces it is padded with, which a cast to text drops.
      case BPCHAR ->
        Rows.text(
                source,
                Kind.TEXT,
                name -> "pg_catalog.substr(pg_catalog.concat(" + name + ")",
                "pg_catalog.octet_length(")
            .withBytes(Rows.bytes(source, name -> name + " COLLATE pg_catalog.\"C\""));
      case BYTEA ->
        Rows.binary(
            source,
            name -> "pg_catalog.substr(" + name + ", 1, " + LIMIT + ")",
            "pg_catalog.octet_length");
      case DATE -> Rows.plain(source, Kind.DATE, Rows::date);
      case TIME_OF_DAY, TIMETZ -> Rows.plain(source, Kind.TIME, Rows::time);
      case TIMESTAMP -> Rows.plain(source, Kind.DATE_TIME, Rows::dateTime);
      // In UTC rather than in the session's zone, whose offsets in the past have seconds; a
      // statement's result has them, and they are taken off here.
      case TIMESTAMPTZ ->
        Rows.plain(
            source,
            Kind.DATE_TIME_ZONED,
            name -> "(" + name + " AT TIME ZONE 'UTC')",
            ResultSet::getString,
            PostgreSqlRows::utc);
      case JSON, JSONB -> anyText(source, Kind.JSON);
      // Any other type as its own output function writes it, which a cast may not: concat() calls
      // that, where a cast to text can be a user's function; it gives NULL as an empty text, which
      // num_nulls() tells apart. pgjdbc reports an enum as VARCHAR, and money as DOUBLE, which it
      // is not.
      default ->
        anyText(
            source, jdbcType == Types.VARCHAR || jdbcType == Types.CHAR ? Kind.TEXT : Kind.OTHER);
    };
  }

  // The type's output function's text, as anyText() reads it, in the collation of bytes, whose
  // order is that of the code points in a database of UTF8.
  @Override
  String textOrder(String column) {
    return "pg_catalog.concat(" + column + ") COLLATE pg_catalog.\"C\"";
  }

  @Override
  String keyEquality() {
    return "OPERATOR(pg_catalog.=)";
  }

  // As it is: the server reads a number's text as the column's type, a real's too.
  @Override
  public Object into(Column column, Object value) {
    return value;
  }

  // As the server's own text, of no type, which it reads as the type of the column it goes into or
  // is compared with: what was read goes back as it came.
  @Override
  void bind(PreparedStatement statement, int index, Object value) throws SQLException {
    if (value == null) {
      statement.setNull(index, Types.OTHER);
    } else {
      statement.setObject(index, text(value), Types.OTHER);
    }
  }

  // One block, so that it runs alike from a script, for each sequence of an identity or serial
  // column: moved to the column's highest value, or its lowest where the sequence counts down,
  // where that is within its bounds and its next value is not past it already, so that its next
  // value is the one after, as a copy of rows moves them.
  @Override
  String overriding() {
    return " OVERRIDING SYSTEM VALUE";
  }

  @Override
  List<String> afterWrites(Provider provider, Table table) {
    var named = literal(Rows.qualified(provider, table));
    var body = """
        DECLARE
          c record;
          m bigint;
        BEGIN
          FOR c IN
            SELECT a.attname, s.id, p.seqincrement OPERATOR(pg_catalog.>) 0 AS up, p.seqmin,
              p.seqmax, p.seqstart, pg_catalog.pg_sequence_last_value(s.id) AS v
            FROM pg_catalog.pg_attribute a
            CROSS JOIN LATERAL (SELECT CAST(pg_catalog.pg_get_serial_sequence(%1$s, a.attname)
              AS pg_catalog.regclass) AS id) s
            JOIN pg_catalog.pg_sequence p ON p.seqrelid OPERATOR(pg_catalog.=) s.id
            WHERE a.attrelid OPERATOR(pg_catalog.=) CAST(%1$s AS pg_catalog.regclass)
            AND a.attnum OPERATOR(pg_catalog.>) 0 AND NOT a.attisdropped
          LOOP
            EXECUTE pg_catalog.format('SELECT pg_catalog.%%s(%%I) FROM %%s',
              CASE WHEN c.up THEN 'max' ELSE 'min' END, c.attname, %1$s) INTO m;
            IF m OPERATOR(pg_catalog.>=) c.seqmin AND m OPERATOR(pg_catalog.<=) c.seqmax
              AND (CASE WHEN c.up
                THEN m OPERATOR(pg_catalog.>) c.v
                  OR c.v IS NULL AND m OPERATOR(pg_catalog.>=) c.seqstart
                ELSE m OPERATOR(pg_catalog.<) c.v
                  OR c.v IS NULL AND m OPERATOR(pg_catalog.<=) c.seqstart END) THEN
              PERFORM pg_catalog.setval(c.id, m);
            END IF;
          END LOOP;
        END
        """.formatted(named);
    // A tag of the dollar quote that the table's name does not hold.
    var tag = "$sequences$";
    for (int n = 1; body.contains(tag); n++) {
      tag = "$sequences" + n + "$";
    }
    return List.of("DO " + tag + "\n" + body + tag);
  }

  @Override
  public String literal(Object value) {
    return switch (value) {
      case null -> "NULL";
      case Boolean truth -> truth.booleanValue() ? "TRUE" : "FALSE";
      case Long number -> text(number);
      case BigInteger number -> text(number);
      case BigDecimal number -> text(number);
      case Float number when Float.isFinite(number) -> text(number);
      case Double number when Double.isFinite(number) -> text(number);
      // E'…' reads alike whatever standard_conforming_strings says.
      default -> {
        var text = text(value);
        yield !(value instanceof String) || text.indexOf('\\') < 0
            ? "'" + text.replace("'", "''") + "'"
            : "E'" + text.replace("\\", "\\\\").replace("'", "''") + "'";
      }
    };
  }

  // A column of a built-in text type as it is; another, as an enum or a domain, as text, which
  // LOWER, ILIKE and ~* take.
  private static String asText(String column, Field field) {
    var type = field.type() == null ? "" : field.type().toLowerCase(Locale.ROOT);
    int length = type.indexOf('(');
    return switch (length < 0 ? type : type.substring(0, length).strip()) {
      // As the catalog's format_type() and the driver write them.
      case "text", "character varying", "varchar", "character", "bpchar", "name" -> column;
      default -> "CAST(" + column + " AS pg_catalog.text)";
    };
  }

  // In the database's collation where the column's is nondeterministic, which ILIKE and regular
  // expressions refuse and under which = may take texts for equal that differ in more than case.
  private static String inDefault(String column, Field field) {
    var text = asText(column, field);
    return field.nondeterministic() ? text + " COLLATE pg_catalog.\"default\"" : text;
  }

  @Override
  String like(String column, Field field, String pattern) {
    return inDefault(column, field) + " ILIKE " + literal(pattern) + " ESCAPE '!'";
  }

  // By bytes, as equalsExactly compares, which in LIKE match characters alike.
  @Override
  String likeExactly(String column, Field field, String pattern) {
    return asText(column, field) + " COLLATE pg_catalog.\"C\" LIKE " + literal(pattern)
        + " ESCAPE '!'";
  }

  @Override
  String equalsIgnoringCase(String column, Field field, String value) {
    return "LOWER(" + inDefault(column, field) + ") = LOWER(" + literal(value) + ")";
  }

  // By bytes, as a case-insensitive collation of the column would make cases alike.
  @Override
  String equalsExactly(String column, Field field, String value) {
    return asText(column, field) + " COLLATE pg_catalog.\"C\" = " + literal(value);
  }

  @Override
  String matches(String column, Field field, String expression) {
    return inDefault(column, field) + " ~* " + literal(expression);
  }

  // In the column's collation, whose classes of characters a pattern's [[:alpha:]] and \w are,
  // unless it is nondeterministic.
  @Override
  String matchesExactly(String column, Field field, String expression) {
    return inDefault(column, field) + " ~ " + literal(expression);
  }

  // A number as an untyped literal, which the server reads as the column's type: a real, also
  // behind a domain, keeps fewer digits than a numeric literal compared as double precision.
  @Override
  String compare(String column, Field field, String operator, Object value) {
    var operand = value instanceof BigDecimal number ? "'" + text(number) + "'" : literal(value);
    return column + " " + operator + " " + operand;
  }

  private static String text(Object value) {
    return value instanceof Binary binary
        ? "\\x" + HexFormat.of().formatHex(binary.bytes())
        : Rows.text(value, true);
  }

  @Override
  String parameter(Object value) {
    return "?";
  }

  // Texts (including json, other types and server texts such as infinity) compare byte-wise
  // through the type's output function, as the read reads them, which covers types without '=' and
  // catches differences a collation or '=' would blur. NULL is told as the read tells it, by
  // num_nulls(), as IS NULL holds for a composite whose fields are all NULL and concat() gives ''.
  @Override
  String unchanged(String column, Object value, Function<Object, String> parameter) {
    var nulls = NUM_NULLS + column + ") " + keyEquality();
    if (value == null) {
      return nulls + " 1";
    }
    if (value instanceof String) {
      return nulls + " 0 AND pg_catalog.concat(" + column + ") COLLATE pg_catalog.\"C\" "
          + keyEquality() + " " + parameter.apply(value);
    }
    return column + " " + keyEquality() + " " + parameter.apply(value);
  }

  // The protocol counts a statement's parameters in 16 bits, which pgjdbc before 42.4 and older
  // servers take as signed.
  @Override
  int parameters() {
    return Short.MAX_VALUE;
  }

  // A moment is bound with its offset, as itself.
  @Override
  Set<OffsetDateTime> shifted(
      Connection connection,
      Provider provider,
      Purpose purpose,
      Collection<OffsetDateTime> moments) {
    return Set.of();
  }

  // Every table keeps transactions, an unlogged one too.
  @Override
  boolean transactional(Connection connection, Provider provider, Table table, Purpose purpose) {
    return true;
  }

  // An UPDATE or DELETE of a table that others inherit from meets their rows too, whose keys may
  // be its own; a partitioned table's keys are unique across its partitions.
  @Override
  boolean changeable(Connection connection, Provider provider, Table table, List<Object> values)
      throws QueryException {
    var sql = "SELECT c.relhassubclass AND c.relkind OPERATOR(pg_catalog.=) 'r'"
        + " FROM pg_catalog.pg_class c"
        + " WHERE c.oid OPERATOR(pg_catalog.=) pg_catalog.to_regclass(?)";
    return Journal.sql(
        provider,
        Purpose.CHANGES,
        sql,
        ok -> Outcome.rows(1),
        () -> Query.run(connection, provider, sql, statement -> {
          statement.setString(1, Rows.qualified(provider, table));
          try (var rows = statement.executeQuery()) {
            return !rows.next() || !rows.getBoolean(1);
          }
        }));
  }

  // The output function's text of a PostgreSQL value of any type, which counts as NULL where
  // num_nulls() says so.
  private static Rows.Read anyText(Rows.Source source, Kind kind) {
    if (source.sql() == null) {
      return Rows.whole(source, kind);
    }
    var text = "pg_catalog.concat(" + source.sql() + ")";
    if (source.whole()) {
      return new Rows.Read(
          Rows.field(source, kind),
          source.sql(),
          List.of(text, NUM_NULLS + source.sql() + ")"),
          (rows, index) -> rows.getInt(index + 1) == 1 ? null : rows.getString(index));
    }
    return new Rows.Read(
        Rows.field(source, kind),
        source.sql(),
        List.of(
            "pg_catalog.substr(" + text + ", 1, " + (LIMIT + 1) + ")",
            "pg_catalog.octet_length(" + text + ")",
            NUM_NULLS + source.sql() + ")"),
        (rows, index) ->
            rows.getInt(index + 2) == 1 ? null : Rows.cut(rows.getString(index), rows, index + 1));
  }

  private static Object decimal(String text) {
    return switch (text) {
      case "NaN" -> Double.NaN;
      case "Infinity" -> Double.POSITIVE_INFINITY;
      case "-Infinity" -> Double.NEGATIVE_INFINITY;
      default -> new BigDecimal(text);
    };
  }

  // A moment in UTC, or with the offset it was written in.
  private static Object utc(String text) {
    return Rows.parsed(text, Rows.MOMENT, m -> {
      if (m.group(4) == null) {
        return null;
      }
      var offset = m.group(8) == null ? ZoneOffset.UTC : ZoneOffset.of(m.group(8));
      return LocalDateTime.of(Rows.localDate(m), Rows.localTime(m, 4))
          .atOffset(offset)
          .withOffsetSameInstant(ZoneOffset.UTC);
    });
  }
}
