package dev.hoori.db.core.data;

import dev.hoori.db.core.catalog.Column;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.query.QueryException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.Connection;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.OffsetTime;
import java.util.HashSet;
import java.util.List;
import java.util.StringJoiner;

/**
 * A read of every row of a table, whole, in the order of a key, as a comparison of two tables
 * merges them. Each column of the key orders the rows by its value, and a text of any type, of
 * kind {@link Kind#TEXT}, {@link Kind#JSON} or {@link Kind#OTHER}, by the code points of its text
 * rather than by the column's collation, so that {@link #compare} puts the keys of two tables,
 * also of two servers, in the order their reads give them.
 *
 * <p>The values are of the kinds that {@link Rows#read} gives the columns, but read whole: no text
 * or binary data is cut, so that each can be compared and written back as it is. The read is one
 * statement, without parameters, which {@link dev.hoori.db.core.execution.Execution} runs and reads
 * a portion at a time, with this {@link #reader}, each portion of at most {@link #PORTION}
 * characters.
 */
public final class KeyedRead {

  /**
   * About how many characters of values a portion of the read holds at most, as {@link
   * Rows#characters(java.util.Collection)} counts them, beyond its first row: so that a table of long values is
   * read in fewer rows a portion than one of short ones.
   */
  public static final long PORTION = 8L * 1024 * 1024;

  private final String sql;
  private final List<Rows.Read> reads;

  private KeyedRead(String sql, List<Rows.Read> reads) {
    this.sql = sql;
    this.reads = reads;
  }

  /**
   * The read of the table's rows in the order of the key, which is not sent yet; on PostgreSQL the
   * server is asked how the columns' types are read, which fails as {@link
   * QueryException.Failure#COLUMNS_CHANGED} where they are not the given ones.
   *
   * @param columns all the table's columns, in their order, as {@link
   *     dev.hoori.db.core.catalog.Catalog#columns} read them
   * @param key the indexes among them of the columns of a key whose values name each row once, in
   *     the key's order
   * @throws IllegalArgumentException if the key is empty, names a column twice or one out of
   *     range, a column is not the table's, or a PostgreSQL connection is to another database than
   *     the table's
   */
  public static KeyedRead of(
      Connection connection,
      Provider provider,
      Table table,
      List<Column> columns,
      List<Integer> key)
      throws QueryException {
    return of(connection, provider, table, columns, key, "", false);
  }

  /**
   * As {@link #of(Connection, Provider, Table, List, List)}, of the rows for which the condition
   * of a {@code WHERE} clause holds, as the user typed it, without {@code WHERE}; blank for all.
   * It names the table's columns as a page's {@link Rows.Filter} does, through {@link Rows#ALIAS}.
   *
   * @param readOnly whether the session is read-only, where the condition is also checked with
   *     {@link dev.hoori.db.core.sql.ReadWrite}
   * @throws QueryException {@link QueryException.Failure#CLAUSE_REFUSED} before anything is sent
   *     where the condition is refused, as {@link Rows#check} refuses a page's
   */
  public static KeyedRead of(
      Connection connection,
      Provider provider,
      Table table,
      List<Column> columns,
      List<Integer> key,
      String where,
      boolean readOnly)
      throws QueryException {
    var filter = new Rows.Filter(where, "");
    Rows.check(provider, filter, readOnly);
    Rows.requireColumnsOf(table, columns);
    if (key.isEmpty()
        || new HashSet<>(key).size() != key.size()
        || key.stream().anyMatch(i -> i < 0 || i >= columns.size())) {
      throw new IllegalArgumentException("No key of the columns: " + key);
    }
    Rows.requireConnectedTo(connection, provider, table);
    var dialect = provider.dialect().rows();
    var reads = dialect.describe(connection, provider, table, columns, true).reads();
    var order = new StringJoiner(", ");
    for (var i : key) {
      var read = reads.get(i);
      order.add(textual(read.field().kind()) ? dialect.textOrder(read.column()) : read.column());
    }
    var selected = reads.stream().flatMap(read -> read.sql().stream()).toList();
    var sql = "SELECT " + String.join(", ", selected) + " FROM " + Rows.qualified(provider, table)
        + " AS " + Rows.ALIAS + Rows.where(filter) + " ORDER BY " + order;
    return new KeyedRead(sql, List.copyOf(reads));
  }

  /** The statement that reads the rows. */
  public String sql() {
    return sql;
  }

  /** The table's columns, as the rows' values are read. */
  public List<Field> fields() {
    return reads.stream().map(Rows.Read::field).toList();
  }

  /** How a row of the statement's result is read, with a value per column of the table. */
  public RowReader reader() {
    return RowReader.of(reads);
  }

  /** Whether the values of the kind are ordered by the code points of their text. */
  public static boolean textual(Kind kind) {
    return kind == Kind.TEXT || kind == Kind.JSON || kind == Kind.OTHER;
  }

  /**
   * The order of the values of a key's column, as a keyed read gives them: texts by their code
   * points, numbers by their value, whatever their Java type, with the infinities beyond every
   * finite number and NaN above all others as PostgreSQL has it; booleans false first; dates, times
   * and moments by when they are, and times of a day with an offset that are at the same time in
   * UTC with the greater offset first, as PostgreSQL orders them; binary data by its bytes,
   * unsigned. Values of other types, such as the text a server writes for a date that the Java type
   * cannot hold, come by their type and then by their text, which need not be the server's order: a
   * merge finds that in keys out of order.
   */
  public static int compare(Object a, Object b) {
    return switch (a) {
      case String x when b instanceof String y -> codePoints(x, y);
      case Long x when b instanceof Long y -> Long.compare(x, y);
      case Number x when b instanceof Number y -> numbers(x, y);
      case Boolean x when b instanceof Boolean y -> Boolean.compare(x, y);
      case LocalDate x when b instanceof LocalDate y -> x.compareTo(y);
      case LocalTime x when b instanceof LocalTime y -> x.compareTo(y);
      case LocalDateTime x when b instanceof LocalDateTime y -> x.compareTo(y);
      // ZoneOffset orders the greater offset first, where OffsetTime orders it last.
      case OffsetTime x
      when b instanceof OffsetTime y ->
        x.isEqual(y) ? x.getOffset().compareTo(y.getOffset()) : x.compareTo(y);
      // By the moment alone, whatever offset each server wrote it in.
      case OffsetDateTime x
      when b instanceof OffsetDateTime y -> x.toInstant().compareTo(y.toInstant());
      case Binary x when b instanceof Binary y -> x.compareBytes(y);
      case null, default -> {
        var by = String.valueOf(a == null ? null : a.getClass().getName())
            .compareTo(String.valueOf(b == null ? null : b.getClass().getName()));
        yield by == 0 ? codePoints(String.valueOf(a), String.valueOf(b)) : by;
      }
    };
  }

  // By code points, as UTF-8's bytes go, where String.compareTo puts a surrogate before U+E000.
  private static int codePoints(String a, String b) {
    int i = 0;
    int j = 0;
    while (i < a.length() && j < b.length()) {
      int x = a.codePointAt(i);
      int y = b.codePointAt(j);
      if (x != y) {
        return Integer.compare(x, y);
      }
      i += Character.charCount(x);
      j += Character.charCount(y);
    }
    return Boolean.compare(i < a.length(), j < b.length());
  }

  // Exactly, as decimals; infinities beyond them, and NaN above all. A decimal too great for a
  // double is finite all the same, which its doubleValue would make an infinity.
  private static int numbers(Number a, Number b) {
    int by = Integer.compare(rank(a), rank(b));
    return by != 0 || rank(a) != 0 ? by : decimal(a).compareTo(decimal(b));
  }

  // Where the number stands among all: -1 for minus infinity, 0 for a finite one, 1 for
  // infinity, 2 for NaN.
  private static int rank(Number value) {
    double d = switch (value) {
      case Double x -> x;
      case Float x -> x;
      default -> 0;
    };
    if (Double.isNaN(d)) {
      return 2;
    }
    return Double.isInfinite(d) ? (int) Math.signum(d) : 0;
  }

  /** The number as a decimal; a finite one of floating point as the shortest text that is it. */
  public static BigDecimal decimal(Number value) {
    return switch (value) {
      case BigDecimal d -> d;
      case BigInteger i -> new BigDecimal(i);
      case Long l -> BigDecimal.valueOf(l);
      case Integer i -> BigDecimal.valueOf(i);
      case Double d -> new BigDecimal(Double.toString(d));
      case Float f -> new BigDecimal(Float.toString(f));
      default -> new BigDecimal(value.toString());
    };
  }
}
