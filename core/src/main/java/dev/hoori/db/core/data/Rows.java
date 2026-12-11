package dev.hoori.db.core.data;

import dev.hoori.db.core.catalog.Column;
import dev.hoori.db.core.catalog.Container;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.connection.Capability;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.connection.ServerVersion;
import dev.hoori.db.core.dialect.ErrorDialect;
import dev.hoori.db.core.log.Journal;
import dev.hoori.db.core.log.Outcome;
import dev.hoori.db.core.log.Purpose;
import dev.hoori.db.core.query.Query;
import dev.hoori.db.core.query.QueryException;
import dev.hoori.db.core.sql.Clauses;
import java.io.IOException;
import java.io.Serial;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.OffsetTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.StringJoiner;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads the rows of a table or view, a page at a time, and how many there are.
 *
 * <p>A page holds the rows from one position to another, from 0, in an order that gives each
 * position the same row while the table does not change: by the primary key where there is one,
 * and on PostgreSQL then by the table and place of each row, as the children of a table that
 * inherit from it may repeat its keys. Without a key, a PostgreSQL table is read in the order of
 * its rows' tables and physical places, which an update or a {@code VACUUM FULL} changes; anything
 * else, a foreign table among them, by all its columns but those of kind {@link Kind#OTHER} or
 * {@link Kind#JSON}, which may have no order, and then by the bytes of its texts, so that texts a
 * collation takes for equal keep their order; rows alike in all those columns may swap places
 * between two reads. That order sorts the whole table for every page.
 *
 * <p>Values are typed as {@link Kind} says. They are read from the server's own text rather than
 * through the drivers' conversions to Java types, which shift a time in a daylight saving gap of
 * the JVM's zone, and turn zero dates and times beyond a day into other values or fail on them. A
 * text that is no value of its kind is kept as it is, and no failure carries a value. Text and
 * binary data are cut to {@link #LIMIT} on the server, so that a long value costs no more than
 * that here.
 *
 * <p>The statements are plain ones, without parameters or JDBC escapes, so that no driver reads
 * anything into the names in them; every column is named through an alias of the table, and every
 * function, operator, type and collation of PostgreSQL with its schema, so that nothing a user
 * has created under the same names runs.
 *
 * <p>Each call blocks, and runs through {@link Query}: an interrupt of the calling thread ends it
 * with {@link QueryException.Failure#CANCELLED}, or {@link QueryException.Failure#ABORTED} where
 * the connection had to be given up. On PostgreSQL a connection reads only the tables of its own
 * database.
 */
public final class Rows {

  /** How many characters of a text, and how many bytes of binary data, a page holds. */
  public static final int LIMIT = 1024;

  /**
   * The most characters of one text that a statement's result or a document's value keeps whole
   * for the value panel; a longer one is cut to {@link #LIMIT}, as the panel lays it out whole.
   */
  public static final int WHOLE_LIMIT = 1024 * 1024;

  // A date, and a date and time, as PostgreSQL writes them with DateStyle ISO, which pgjdbc sets,
  // and as MariaDB and MySQL write them; PostgreSQL's years go beyond 9999, and before the common
  // era they end in BC. A timestamp with time zone of a statement's result has the offset of the
  // session's zone.
  static final Pattern MOMENT = Pattern.compile(
      "(\\d{4,7})-(\\d\\d)-(\\d\\d)(?: (\\d\\d):(\\d\\d):(\\d\\d)(?:\\.(\\d{1,9}))?)?"
          + "([+-]\\d\\d(?::\\d\\d){0,2})?( BC)?");
  // PostgreSQL writes an offset in hours, then minutes and seconds where they are not 0.
  private static final Pattern TIME =
      Pattern.compile("(\\d\\d):(\\d\\d):(\\d\\d)(?:\\.(\\d{1,9}))?([+-]\\d\\d(?::\\d\\d){0,2})?");
  // The rows of a plan's node, "rows=900" in PostgreSQL's and "rows=238e+6" in MySQL's tree.
  private static final DateTimeFormatter OFFSET = DateTimeFormatter.ofPattern("xxxxx");
  private static final DateTimeFormatter ANY_OFFSET_TIME = new DateTimeFormatterBuilder()
      .append(DateTimeFormatter.ISO_LOCAL_TIME)
      .parseLenient()
      .appendOffset("+HH:MM:ss", "Z")
      .toFormatter(Locale.ROOT)
      .withResolverStyle(ResolverStyle.STRICT);
  private static final DateTimeFormatter ANY_OFFSET_DATE_TIME = new DateTimeFormatterBuilder()
      .append(DateTimeFormatter.ISO_LOCAL_DATE)
      .appendLiteral('T')
      .append(DateTimeFormatter.ISO_LOCAL_TIME)
      .parseLenient()
      .appendOffset("+HH:MM:ss", "Z")
      .toFormatter(Locale.ROOT)
      .withResolverStyle(ResolverStyle.STRICT);
  private static final String AND = " AND ";
  private static final String OR = " OR ";
  private static final Pattern FILTER_INTEGER = Pattern.compile("[+-]?\\d+");
  private static final Pattern FILTER_DECIMAL =
      Pattern.compile("[+-]?(?:\\d+(?:\\.\\d*)?|\\.\\d+)(?:[eE][+-]?\\d+)?");
  private static final Pattern PLAN_ROWS =
      Pattern.compile("[( ]rows=(\\d+(?:\\.\\d+)?(?:e[+-]?\\d+)?)[ )]");

  // The alias of the table in every statement that reads its rows, and of the table joined to it
  // whose columns say what the table's are now.
  /** The alias by which a read names the table, which the clauses of a {@link Filter} may use. */
  public static final String ALIAS = "r";

  private static final String WITNESS = "w";

  private Rows() {}

  /**
   * How a table's rows are narrowed and ordered on the server, as the user typed the SQL clauses:
   * each is empty or blank for none.
   *
   * @param where the condition of a {@code WHERE} clause, without {@code WHERE}
   * @param order the expressions of an {@code ORDER BY} clause, without {@code ORDER BY}
   * @param now of a server of documents, what a date or id without an argument in them stands for,
   *     fixed as they are applied so that each read of them means the same, or null for the moment
   *     each is read
   */
  public record Filter(String where, String order, Instant now) {

    /** No filter and no user order. */
    public static final Filter NONE = new Filter("", "");

    public Filter(String where, String order) {
      this(where, order, null);
    }

    public Filter {
      where = where == null ? "" : where;
      order = order == null ? "" : order;
    }

    public boolean hasWhere() {
      return !where.isBlank();
    }

    public boolean hasOrder() {
      return !order.isBlank();
    }

    public boolean empty() {
      return !hasWhere() && !hasOrder();
    }
  }

  interface Value {
    Object read(ResultSet rows, int index) throws SQLException;
  }

  // How a column is read: the expressions it takes in the select list, and how its value is made
  // from them, the first one at the index given; and, of a table's column, its name through the
  // alias, and an expression of its bytes for an order beyond its collation, or null. A column of a
  // statement's result takes no expressions: it is read as it comes, at its own index.
  record Read(Field field, String column, List<String> sql, Value value, String bytes) {

    Read(Field field, String column, List<String> sql, Value value) {
      this(field, column, sql, value, null);
    }

    Read withBytes(String bytes) {
      return new Read(field, column, sql, value, bytes);
    }

    Read withOrigin(Origin origin) {
      return new Read(
          new Field(field.name(), field.type(), field.kind(), origin, field.nondeterministic()),
          column,
          sql,
          value,
          bytes);
    }
  }

  // What a column is read from: the name and type its field shows, and its name through the alias,
  // or null for a column of a statement's result; whether a table's column is read whole, as a
  // keyed read compares and writes it, rather than cut to LIMIT as a page shows it; and whether its
  // collation is nondeterministic, as its field says.
  record Source(String name, String type, String sql, boolean whole, boolean nondeterministic) {

    Source(String name, String type, String sql) {
      this(name, type, sql, false, false);
    }
  }

  /**
   * The number of rows of the table or view as the server's planner estimates it, without reading
   * them; empty where it has no estimate, as MariaDB and MySQL have none for a view. It can be far
   * off: PostgreSQL takes an empty table that was never analyzed for one of ten pages, and every
   * server reports at least 1 for an empty table; after many rows were inserted or deleted, it
   * lags behind until the server gathers its statistics again.
   */
  public static OptionalLong estimate(Connection connection, Provider provider, Table table)
      throws QueryException {
    return estimate(connection, provider, table, Filter.NONE, false);
  }

  /**
   * As {@link #estimate(Connection, Provider, Table)}, narrowed by the filter's {@code WHERE}
   * clause where given.
   *
   * @param readOnly whether the session is read-only, where each clause is also checked with
   *     {@link dev.hoori.db.core.sql.ReadWrite}
   * @throws QueryException {@link QueryException.Failure#CLAUSE_REFUSED} before anything is sent
   *     where a clause of the filter is refused by {@link Clauses}
   */
  public static OptionalLong estimate(
      Connection connection, Provider provider, Table table, Filter filter, boolean readOnly)
      throws QueryException {
    check(provider, filter, readOnly);
    requireConnectedTo(connection, provider, table);
    var select = "SELECT * FROM " + filtered(provider, table, filter);
    return provider
        .dialect()
        .rows()
        .estimate(connection, provider, table, select, filter.hasWhere());
  }

  /**
   * The rows the top of a plan estimates, from its first line as PostgreSQL's {@code EXPLAIN} and
   * MySQL's {@code EXPLAIN FORMAT=TREE} write it, such as {@code Limit  (cost=0.00..0.14 rows=10
   * width=8)}; empty where it says none.
   */
  public static OptionalLong planned(String plan) {
    var matcher = PLAN_ROWS.matcher(plan.lines().findFirst().orElse(""));
    return matcher.find()
        ? OptionalLong.of((long) Double.parseDouble(matcher.group(1)))
        : OptionalLong.empty();
  }

  /** The exact number of rows of the table or view, which the server counts one by one. */
  public static long count(Connection connection, Provider provider, Table table)
      throws QueryException {
    return count(connection, provider, table, Filter.NONE, false);
  }

  /**
   * As {@link #count(Connection, Provider, Table)}, narrowed by the filter's {@code WHERE} clause
   * where given.
   *
   * @param readOnly whether the session is read-only, where each clause is also checked with
   *     {@link dev.hoori.db.core.sql.ReadWrite}
   * @throws QueryException {@link QueryException.Failure#CLAUSE_REFUSED} before anything is sent
   *     where a clause of the filter is refused by {@link Clauses}
   */
  public static long count(
      Connection connection, Provider provider, Table table, Filter filter, boolean readOnly)
      throws QueryException {
    check(provider, filter, readOnly);
    requireConnectedTo(connection, provider, table);
    var sql = "SELECT " + provider.dialect().rows().count() + " FROM "
        + filtered(provider, table, filter);
    return Journal.sql(
        provider,
        Purpose.ROWS,
        sql,
        n -> Outcome.rows(1),
        () -> Query.query(connection, provider, sql, rows -> {
          rows.next();
          return rows.getLong(1);
        }));
  }

  /**
   * The rows from the position {@code from} up to, not including, {@code to}, fewer where the
   * table ends before, with the given columns.
   *
   * <p>Each page is read on its own, in a snapshot of its own: rows inserted, deleted or given
   * other keys before a position between two reads move the rows after it, so that the next page
   * can repeat or leave out a row, and a count and the pages need not agree. A position names a
   * row only for as long as the table does not change.
   *
   * <p>The columns may have changed since they were read. The read notices it from what the
   * server reports with the rows, without asking anything more, and fails with {@link
   * QueryException.Failure#COLUMNS_CHANGED} where their names, number or order differ, or on
   * MariaDB and MySQL where a column's type is now read another way: of another kind, apart from
   * {@link Kind#JSON} and {@link Kind#TEXT}, which are read alike, or a {@code bigint} that became
   * unsigned or signed. A type that keeps how its values are read, such as a longer {@code
   * varchar}, is not told apart, and on MySQL neither are {@code tinyint(1)} and {@code bit(1)},
   * which its driver reports alike. PostgreSQL's values are read by the types the server reports
   * for that very read, so a page's fields give the kinds the columns have now; on MariaDB, a
   * column its catalog calls {@code longtext} is of kind {@link Kind#JSON} where the rows say so.
   *
   * @param columns all the table's columns, in their order, as {@link
   *     dev.hoori.db.core.catalog.Catalog#columns} read them, which give the primary key
   * @throws IllegalArgumentException if the positions are not {@code 0 <= from <= to}, a column is
   *     not the table's, or a PostgreSQL connection is to another database than the table's
   */
  public static Page read(
      Connection connection,
      Provider provider,
      Table table,
      List<Column> columns,
      long from,
      long to)
      throws QueryException {
    return read(connection, provider, table, columns, from, to, Filter.NONE, false);
  }

  /**
   * As {@link #read(Connection, Provider, Table, List, long, long)}, narrowed by the filter's
   * {@code WHERE} clause and ordered by its {@code ORDER BY} clause first, then by the table's own
   * order so that paging stays stable.
   *
   * @param readOnly whether the session is read-only, where each clause is also checked with
   *     {@link dev.hoori.db.core.sql.ReadWrite}
   * @throws QueryException {@link QueryException.Failure#CLAUSE_REFUSED} before anything is sent
   *     where a clause of the filter is refused by {@link Clauses}
   */
  public static Page read(
      Connection connection,
      Provider provider,
      Table table,
      List<Column> columns,
      long from,
      long to,
      Filter filter,
      boolean readOnly)
      throws QueryException {
    if (from < 0 || to < from) {
      throw new IllegalArgumentException("Rows from " + from + " to " + to);
    }
    requireColumnsOf(table, columns);
    check(provider, filter, readOnly);
    requireConnectedTo(connection, provider, table);
    var dialect = provider.dialect().rows();
    var described = dialect.describe(connection, provider, table, columns, false);
    var reads = described.reads();
    var key = columns.stream().anyMatch(column -> column.keyPosition() > 0);
    var places = dialect.places(table);
    // The table of a primary key and the places of its rows, where children inherit from it,
    // which may repeat its keys: elsewhere they would slow a page far into the table by half.
    var children =
        !places.isEmpty() && key && dialect.children(connection, provider, described.table());
    var witness = dialect.witness();
    var selected = reads.stream().flatMap(r -> r.sql().stream()).toList();
    var named = orderColumn(columns);
    var expressions = new ArrayList<String>();
    for (var i = 0; i < selected.size(); i++) {
      // A bare name in a user order beside the select list names one of its outputs first: those
      // of expressions, as substr, get names that no column has.
      expressions.add(
          filter.hasOrder() && !witness
              ? selected.get(i) + " AS " + provider.quote(named + i)
              : selected.get(i));
    }
    if (witness) {
      expressions.add(WITNESS + ".*");
    }
    var sql = page(
        expressions,
        qualified(provider, table),
        witness,
        filter,
        orderTerms(provider, columns, reads, places, children),
        provider.quote(named),
        " LIMIT " + (to - from) + " OFFSET " + from);
    var fields = reads.stream().map(Read::field).toList();
    Page page;
    try {
      page = Journal.sql(
          provider,
          Purpose.ROWS,
          sql,
          read -> read == null ? Outcome.DONE : Outcome.rows(read.rows().size()),
          () -> Query.query(connection, provider, sql, result -> {
            var shown = witness
                ? dialect.witnessed(columns, reads, result.getMetaData(), selected.size())
                : fields;
            return shown == null ? null : new Page(shown, List.copyOf(rows(result, reads)));
          }));
    } catch (QueryException e) {
      if (columnGone(provider, e)) {
        if (filter.empty()) {
          throw changed(table);
        }
        // An unknown column may be the user's clause's or one the table lost, also since describe()
        // compared them: no rows read without the filter fail as changed in the latter case.
        read(connection, provider, table, columns, from, from, Filter.NONE, false);
      }
      throw e;
    }
    if (page == null) {
      throw changed(table);
    }
    return page;
  }

  /** What takes the rows of a table as {@link #each} reads them, one after another. */
  public interface Each {

    /** The fields of the rows to come, before the first. */
    void fields(List<Field> fields) throws IOException;

    /** The values of a row, of the Java types the fields' kinds say, whole. */
    void row(List<Object> values) throws IOException;
  }

  /** How many rows a portion of {@link #each} brings from the server. */
  static final int PORTION = 1000;

  /**
   * Reads all the rows of the table or view, in no particular order, with the chosen columns, and
   * hands them to {@code each} as they come, never all at once: in one statement whose rows the
   * driver brings in portions or streams, where the server sends them in portions only within a
   * transaction in one of its own, which ends as the read does. Values are whole, unlike a page's:
   * a text, JSON, any other value as the server writes it and binary data, however long.
   *
   * <p>The call blocks; an interrupt of the calling thread cancels it, as {@link Query} does, and
   * also where {@code each} fails, the transaction of its own ends within {@link
   * dev.hoori.db.core.execution.Execution#ENDING}. The connection must have auto-commit on and no
   * transaction open, as one that only reads has.
   *
   * @param columns all the table's columns, in their order, as {@link #read} takes them
   * @param chosen the indexes of the columns to read among them, in the order their values come
   * @return the number of rows read
   * @throws IOException where {@code each} failed so, after the read was given up
   * @throws IllegalArgumentException if no column, or one twice or out of range, is chosen, a
   *     column is not the table's, or a PostgreSQL connection is to another database than the
   *     table's
   */
  public static long each(
      Connection connection,
      Provider provider,
      Table table,
      List<Column> columns,
      List<Integer> chosen,
      Each each)
      throws QueryException, IOException {
    requireColumnsOf(table, columns);
    if (chosen.isEmpty()
        || chosen.stream().distinct().count() != chosen.size()
        || chosen.stream().anyMatch(i -> i < 0 || i >= columns.size())) {
      throw new IllegalArgumentException("Columns " + chosen + " of " + columns.size());
    }
    requireConnectedTo(connection, provider, table);
    var dialect = provider.dialect().rows();
    var session = provider.dialect().session();
    // The columns are described in the read's transaction, where it has one of its own, so that
    // they stay as described until its last row.
    var own = !session.queriesInOwnTransaction().isEmpty();
    if (own) {
      Transactions.begin(connection, provider);
    }
    long read;
    try {
      var reads = dialect.describe(connection, provider, table, columns, true).reads();
      var picked = chosen.stream().map(reads::get).toList();
      var selected = picked.stream().flatMap(r -> r.sql().stream()).toList();
      // Where the columns as they are now come with the rows, from a join to none of them, they
      // tell the fields' kinds, as a page's do.
      var witness = dialect.witness();
      var expressions = new ArrayList<>(selected);
      if (witness) {
        expressions.add(WITNESS + ".*");
      }
      var from = qualified(provider, table);
      var sql = "SELECT " + String.join(", ", expressions) + " FROM " + from + " AS " + ALIAS
          + (witness
              ? " LEFT JOIN (SELECT * FROM " + from + " LIMIT 0) AS " + WITNESS + " ON FALSE"
              : "");
      read = Journal.sql(
          provider,
          Purpose.EXPORT,
          sql,
          Outcome::rows,
          () -> Query.stream(connection, provider, sql, session.fetchSize(PORTION), result -> {
            try {
              var shown = witness
                  ? dialect.witnessed(columns, reads, result.getMetaData(), selected.size())
                  : reads.stream().map(Read::field).toList();
              if (shown == null) {
                throw changed(table);
              }
              each.fields(chosen.stream().map(shown::get).toList());
              var n = 0L;
              while (result.next()) {
                each.row(row(result, picked));
                n++;
              }
              return n;
            } catch (IOException | QueryException e) {
              throw new Unread(unread(connection, provider, result, e));
            } catch (SQLException e) {
              throw unread(connection, provider, result, e);
            } catch (RuntimeException e) {
              throw unread(connection, provider, result, e);
            }
          }));
    } catch (QueryException | RuntimeException e) {
      // The failure of each's or of the statement's, with what ending the transaction met.
      var failure = e.getCause() instanceof Unread unread ? unread.getCause() : e;
      if (own) {
        try {
          Transactions.end(connection, provider, false);
        } catch (QueryException ended) {
          failure.addSuppressed(ended);
        }
      }
      switch (failure) {
        case IOException f -> throw f;
        case QueryException f -> throw f;
        default -> throw e;
      }
    }
    if (own) {
      Transactions.end(connection, provider, false);
    }
    return read;
  }

  // The failure, once the rows the result has not given yet are cancelled where they would come
  // to their end as it closes, which reads them all first; a cancel's failure goes with it. Not
  // where the statement was cancelled already, or the connection is lost, which ends them.
  private static <E extends Exception> E unread(
      Connection connection, Provider provider, ResultSet result, E failure) {
    var session = provider.dialect().session();
    var ended = failure instanceof SQLException e
        && switch (Query.failure(connection, provider, e).failure()) {
          case CANCELLED, CONNECTION_LOST -> true;
          default -> false;
        };
    if (session.pendingRowsHoldConnection() && !ended) {
      try {
        Journal.call(Purpose.EXPORT, Journal.CANCEL, () -> {
          session.cancel(connection, result.getStatement());
          return null;
        });
      } catch (SQLException | RuntimeException cancel) {
        failure.addSuppressed(cancel);
      }
    }
    return failure;
  }

  // What ended a read of each's before its last row, through the worker of Query.
  private static final class Unread extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    Unread(Exception failure) {
      super(failure);
    }
  }

  // The values of the row the result is on, read as the reads say, each from its first column.
  private static List<Object> row(ResultSet result, List<Read> reads) throws SQLException {
    var values = new Object[reads.size()];
    var index = 1;
    for (var i = 0; i < values.length; i++) {
      values[i] = reads.get(i).value().read(result, index);
      index += reads.get(i).sql().size();
    }
    return Collections.unmodifiableList(Arrays.asList(values));
  }

  /**
   * The whole text of the column of the row that has the values of the given row, as it was read,
   * in its primary key, as the driver gives it; null for NULL. It reads what a page holds only in
   * part, a {@link Cut}, of a text, JSON or any other value as the server writes it.
   *
   * @param columns all the table's columns, as {@link #read} takes them
   * @param row a row of a page of the table, with those columns
   * @param column the column's index among them
   * @throws QueryException as {@link Query} reports it; {@link QueryException.Failure#NOT_FOUND}
   *     also where no row has the key's values now, or more than one, as children that inherit
   *     from a PostgreSQL table may
   * @throws IllegalArgumentException if no column is in a primary key, a column is not the table's,
   *     the row has a value for another number of columns, a value of its key cannot name it, as
   *     NULL or one read in part, or a PostgreSQL connection is to another database than the
   *     table's
   */
  public static String whole(
      Connection connection,
      Provider provider,
      Table table,
      List<Column> columns,
      List<Object> row,
      int column)
      throws QueryException {
    // A row named by all its values could not be by a value it holds in part.
    if (!Changes.keyed(columns)) {
      throw new IllegalArgumentException(table.name() + " has no primary key");
    }
    var keyed = new Changes(table, columns, List.of());
    Changes.requireRow(columns, row);
    requireConnectedTo(connection, provider, table);
    var dialect = provider.dialect().rows();
    var values = new ArrayList<Object>();
    // shortcut: on MariaDB and MySQL a moment of the key in an hour that the session's zone repeats
    // can name the other moment's row, as Changes.write refuses; check it if such keys show up.
    var sql = "SELECT " + provider.quote(columns.get(column).name()) + " FROM "
        + qualified(provider, table)
        + keyed.where(provider, row, true, Changes.parameters(dialect, values));
    var texts = Journal.sql(
        provider,
        Purpose.ROWS,
        sql,
        read -> Outcome.rows(read.size()),
        () -> Query.run(connection, provider, sql, statement -> {
          for (var i = 0; i < values.size(); i++) {
            dialect.bind(statement, i + 1, values.get(i));
          }
          var read = new ArrayList<String>();
          try (var rows = statement.executeQuery()) {
            while (read.size() < 2 && rows.next()) {
              read.add(rows.getString(1));
            }
          }
          return read;
        }));
    if (texts.size() != 1) {
      throw QueryException.of(
          QueryException.Failure.NOT_FOUND,
          (texts.isEmpty() ? "No row" : "More than one row") + " of " + table.name()
              + " has the key");
    }
    return texts.getFirst();
  }

  private static List<List<Object>> rows(ResultSet result, List<Read> reads) throws SQLException {
    var read = new ArrayList<List<Object>>();
    while (result.next()) {
      read.add(row(result, reads));
    }
    return read;
  }

  static QueryException changed(Table table) {
    return QueryException.of(
        QueryException.Failure.COLUMNS_CHANGED, "The columns of " + table.name() + " changed");
  }

  // A column named in the statement is gone.
  private static boolean columnGone(Provider provider, QueryException e) {
    return e.failure() == QueryException.Failure.NOT_FOUND
        && e.getCause() instanceof SQLException sql
        && ErrorDialect.Condition.COLUMN_GONE.in(
            provider, sql.getSQLState() == null ? "" : sql.getSQLState(), sql.getErrorCode());
  }

  /**
   * Checks the filter's clauses against {@link Clauses}, as {@link #read}, {@link #count} and
   * {@link #estimate} do before sending anything to the server.
   *
   * @param readOnly whether the session is read-only, where each clause is also checked with
   *     {@link dev.hoori.db.core.sql.ReadWrite}
   * @throws QueryException {@link QueryException.Failure#CLAUSE_REFUSED} where a clause is refused
   */
  public static void check(Provider provider, Filter filter, boolean readOnly)
      throws QueryException {
    checkClause("WHERE", filter.where(), provider, readOnly);
    refuse("ORDER BY", Clauses.orderProblem(filter.order(), provider, readOnly));
  }

  private static void checkClause(String name, String clause, Provider provider, boolean readOnly)
      throws QueryException {
    refuse(name, Clauses.problem(clause, provider, readOnly));
  }

  private static void refuse(String name, Optional<Clauses.Problem> problem) throws QueryException {
    if (problem.isPresent()) {
      var detail = switch (problem.get()) {
        case MULTIPLE -> "The " + name + " clause holds more than one statement";
        case UNCLOSED -> "The " + name + " clause leaves a string or comment open";
        case PARENTHESES -> "The " + name + " clause has unbalanced parentheses";
        case READ_ONLY -> "The session is read-only, and the " + name + " clause may turn that off";
        // The server would take it for a place in the page's select list.
        case POSITION -> "The " + name + " clause orders by a position: name the column instead";
        case LOCKING -> "The " + name + " clause holds a locking clause";
      };
      throw QueryException.of(QueryException.Failure.CLAUSE_REFUSED, detail);
    }
  }

  // The filter's WHERE clause, on lines of its own in parentheses, or nothing.
  static String where(Filter filter) {
    return filter.hasWhere() ? " WHERE (\n" + filter.where() + "\n)" : "";
  }

  // The table and its rows' condition, the table by the alias that a page reads it by, so that a
  // clause names the same in a count and an estimate.
  private static String filtered(Provider provider, Table table, Filter filter) {
    return qualified(provider, table) + (filter.hasWhere() ? " AS " + ALIAS + where(filter) : "");
  }

  // The statement of a page: without a filter as ever. Where the server has a witness, whose names
  // a clause's bare names would clash with, the clauses go in a derived table of the table's rows;
  // with a user order, that is the page, which an index may give, its rows numbered in that order.
  private static String page(
      List<String> expressions,
      String table,
      boolean witness,
      Filter filter,
      List<String> tieBreakers,
      String number,
      String limit) {
    var source = table + " AS " + ALIAS + where(filter);
    List<String> order = new ArrayList<>();
    if (filter.hasOrder()) {
      // Not in parentheses, as "(a DESC, b)" is no order; on lines of its own, bounded by Clauses.
      order.add("\n" + filter.order() + "\n");
    }
    order.addAll(tieBreakers);
    var rest = limit;
    if (witness && filter.hasOrder()) {
      var by = String.join(", ", order);
      source = "(SELECT " + ALIAS + ".*, ROW_NUMBER() OVER (ORDER BY " + by + ") AS " + number
          + " FROM (SELECT " + ALIAS + ".* FROM " + source + " ORDER BY " + by + limit + ") AS "
          + ALIAS + ") AS " + ALIAS;
      order = List.of(ALIAS + "." + number);
      rest = "";
    } else if (witness && filter.hasWhere()) {
      source = "(SELECT " + ALIAS + ".* FROM " + source + ") AS " + ALIAS;
    }
    return "SELECT " + String.join(", ", expressions) + " FROM " + source
        + (witness
            ? " LEFT JOIN (SELECT * FROM " + table + " LIMIT 0) AS " + WITNESS + " ON FALSE"
            : "")
        + (order.isEmpty() ? "" : " ORDER BY " + String.join(", ", order))
        + rest;
  }

  // A name for the rows' number that begins none of the table's columns' names, as the server
  // compares names, so that it also names the select list's expressions with a number after it.
  private static String orderColumn(List<Column> columns) {
    var name = new StringBuilder("__hoori_order");
    while (columns.stream()
        .anyMatch(
            column -> column.name().regionMatches(true, 0, name.toString(), 0, name.length()))) {
      name.append('_');
    }
    return name.toString();
  }

  private static List<String> orderTerms(
      Provider provider,
      List<Column> columns,
      List<Read> reads,
      List<String> places,
      boolean children) {
    var order = new ArrayList<>(columns.stream()
        .filter(column -> column.keyPosition() > 0)
        .sorted(Comparator.comparingInt(Column::keyPosition))
        .map(column -> column(provider, column.name()))
        .toList());
    if (!places.isEmpty() && (order.isEmpty() || children)) {
      order.addAll(places);
    } else if (order.isEmpty() && places.isEmpty()) {
      for (var read : reads) {
        if (read.field().kind() != Kind.OTHER && read.field().kind() != Kind.JSON) {
          order.add(read.column());
        }
      }
      reads.stream().map(Read::bytes).filter(Objects::nonNull).forEach(order::add);
    }
    return order;
  }

  // How a table's columns are read, and the table as the dialect's children() names it, or 0.
  record Described(List<Read> reads, long table) {}

  /**
   * How the columns of a statement's result are read, as {@link #read} reads a table's where the
   * metadata of the result tells as much as the catalog: see {@link RowReader}.
   */
  static List<Read> reads(Provider provider, ResultSetMetaData metadata) throws SQLException {
    var dialect = provider.dialect().rows();
    var reads = new ArrayList<Read>();
    for (var i = 1; i <= metadata.getColumnCount(); i++) {
      var type = metadata.getColumnTypeName(i);
      var read = dialect.read(new Source(metadata.getColumnLabel(i), type, null), metadata, i);
      var origin = dialect.origin(metadata, i);
      reads.add(origin == null ? read : read.withOrigin(origin));
    }
    return reads;
  }

  static Source source(Provider provider, Column column, boolean whole) {
    return new Source(
        column.name(),
        column.type(),
        column(provider, column.name()),
        whole,
        column.nondeterministic());
  }

  private static String column(Provider provider, String name) {
    return ALIAS + "." + provider.quote(name);
  }

  // A table's column as its bytes, for an order beyond its collation.
  static String bytes(Source source, UnaryOperator<String> bytes) {
    return source.sql() == null ? null : bytes.apply(source.sql());
  }

  interface Text {
    String read(ResultSet rows, int index) throws SQLException;
  }

  static Field field(Source source, Kind kind) {
    return new Field(source.name(), source.type(), kind, null, source.nondeterministic());
  }

  static Read plain(Source source, Kind kind, Function<String, Object> parse) {
    return plain(source, kind, name -> name, parse);
  }

  static Read plain(
      Source source, Kind kind, UnaryOperator<String> sql, Function<String, Object> parse) {
    return plain(source, kind, sql, ResultSet::getString, parse);
  }

  // The table's column is read as the text of the expression, a statement's as the text the
  // given way gives. A text that is no value of the kind stays text, and never fails the page.
  static Read plain(
      Source source,
      Kind kind,
      UnaryOperator<String> sql,
      Text text,
      Function<String, Object> parse) {
    var table = source.sql() != null;
    return new Read(
        field(source, kind),
        source.sql(),
        table ? List.of(sql.apply(source.sql())) : List.of(),
        (rows, i) -> {
          var read = table ? rows.getString(i) : text.read(rows, i);
          if (read == null) {
            return null;
          }
          try {
            return parse.apply(read);
          } catch (RuntimeException _) {
            return read;
          }
        });
  }

  // One character more than the limit tells that there is more; the server counts characters, as
  // code points, where Java counts UTF-16 units. A NULL has no length, also where the start, such
  // as concat()'s, is an empty text. A statement's result reads the whole text, which RowReader
  // cuts beyond its budget; a table's column read whole, all of it from the first character.
  static Read text(Source source, Kind kind, UnaryOperator<String> start, String length) {
    if (source.sql() == null) {
      return whole(source, kind);
    }
    if (source.whole()) {
      // From the first character on, which is all of it; the length tells NULL apart, also where
      // the start, such as concat()'s, gives an empty text for it.
      return new Read(
          field(source, kind),
          source.sql(),
          List.of(start.apply(source.sql()) + ", 1)", length + source.sql() + ")"),
          (rows, index) -> rows.getString(index + 1) == null ? null : rows.getString(index));
    }
    return new Read(
        field(source, kind),
        source.sql(),
        List.of(
            start.apply(source.sql()) + ", 1, " + (LIMIT + 1) + ")", length + source.sql() + ")"),
        (rows, index) ->
            rows.getString(index + 1) == null ? null : cut(rows.getString(index), rows, index + 1));
  }

  /** Reads a column of a statement's result as its whole text, which {@link RowReader} bounds. */
  static final Value WHOLE_TEXT = ResultSet::getString;

  /**
   * A column of a statement's result read whole as text; {@link RowReader} keeps a value longer
   * than {@link #LIMIT} code points whole while its budget allows and cuts the rest.
   */
  static Read whole(Source source, Kind kind) {
    return new Read(field(source, kind), null, List.of(), WHOLE_TEXT);
  }

  static Object cut(String text, ResultSet rows, int length) throws SQLException {
    return tooLong(text) ? new Cut(start(text), OptionalLong.of(rows.getLong(length))) : text;
  }

  static Cut cut(String text) {
    return new Cut(start(text), OptionalLong.empty());
  }

  static boolean tooLong(String text) {
    return text != null
        && text.length() > LIMIT
        && (text.length() > 2 * LIMIT || text.codePointCount(0, text.length()) > LIMIT);
  }

  private static String start(String text) {
    return text.substring(0, text.offsetByCodePoints(0, LIMIT));
  }

  /**
   * The value as a page holds it: a text longer than {@link #LIMIT} code points cut to a {@link
   * Cut} of them, whose length in bytes is not known, and binary data to its first {@link #LIMIT}
   * bytes, with its whole length; any other value as it is.
   */
  public static Object shown(Object value) {
    return switch (value) {
      case String text when tooLong(text) -> cut(text);
      case Binary binary
      when !binary.cut() && binary.length() > LIMIT ->
        new Binary(Arrays.copyOf(binary.bytes(), LIMIT), binary.length());
      case null, default -> value;
    };
  }

  /**
   * About how many characters the value holds in memory: a text's, a cut text's start, as many as
   * binary data has bytes read, and one for any other value.
   */
  public static long characters(Object value) {
    return switch (value) {
      case String text -> text.length();
      case Cut cut -> cut.start().length();
      case Binary binary -> binary.cut() ? LIMIT : binary.length();
      case null, default -> 1;
    };
  }

  /** About how many characters the values hold in memory, as {@link #characters(Object)}. */
  public static long characters(Collection<?> values) {
    long all = 0;
    for (var value : values) {
      all += characters(value);
    }
    return all;
  }

  // A table's column read whole is the column itself.
  static Read binary(Source source, UnaryOperator<String> sql, String length) {
    if (source.whole()) {
      return new Read(
          field(source, Kind.BINARY), source.sql(), List.of(source.sql()), (rows, i) -> {
            var bytes = rows.getBytes(i);
            return bytes == null ? null : new Binary(bytes, bytes.length);
          });
    }
    if (source.sql() == null) {
      return new Read(field(source, Kind.BINARY), null, List.of(), (rows, index) -> {
        var bytes = rows.getBytes(index);
        return bytes == null
            ? null
            : new Binary(Arrays.copyOf(bytes, Math.min(bytes.length, LIMIT)), bytes.length);
      });
    }
    return new Read(
        field(source, Kind.BINARY),
        source.sql(),
        List.of(sql.apply(source.sql()), length + "(" + source.sql() + ")"),
        (rows, index) -> {
          var bytes = rows.getBytes(index);
          return bytes == null ? null : new Binary(bytes, rows.getLong(index + 1));
        });
  }

  static Object date(String text) {
    return parsed(
        text, MOMENT, m -> m.group(4) == null && m.group(8) == null ? localDate(m) : null);
  }

  static Object dateTime(String text) {
    return parsed(
        text,
        MOMENT,
        m -> m.group(4) == null || m.group(8) != null
            ? null
            : LocalDateTime.of(localDate(m), localTime(m, 4)));
  }

  static Object time(String text) {
    return parsed(text, TIME, m -> {
      var time = localTime(m, 1);
      return m.group(5) == null ? time : OffsetTime.of(time, ZoneOffset.of(m.group(5)));
    });
  }

  // The value, or the text where it is none that the Java type can hold.
  static Object parsed(String text, Pattern pattern, Function<Matcher, Object> value) {
    var matcher = pattern.matcher(text);
    if (!matcher.matches()) {
      return text;
    }
    try {
      var parsed = value.apply(matcher);
      return parsed == null ? text : parsed;
    } catch (DateTimeException _) {
      return text;
    }
  }

  // 1 BC is the year 0, 2 BC the year -1.
  static LocalDate localDate(Matcher m) {
    var year = Integer.parseInt(m.group(1));
    return LocalDate.of(
        m.group(9) == null ? year : 1 - year,
        Integer.parseInt(m.group(2)),
        Integer.parseInt(m.group(3)));
  }

  static LocalTime localTime(Matcher m, int hour) {
    var fraction = m.group(hour + 3);
    return LocalTime.of(
        Integer.parseInt(m.group(hour)),
        Integer.parseInt(m.group(hour + 1)),
        Integer.parseInt(m.group(hour + 2)),
        fraction == null ? 0 : Integer.parseInt((fraction + "00000000").substring(0, 9)));
  }

  // A value of a kind's Java type as the servers write it, which they read back as that value: a
  // float as named() says, a moment in UTC, with its offset; with eras, a year before the common
  // era as PostgreSQL writes it, the year 0 as 1 BC.
  static String text(Object value, boolean eras) {
    return switch (value) {
      case String text -> text;
      case Long number -> number.toString();
      case BigInteger number -> number.toString();
      case BigDecimal number -> number.toPlainString();
      case Float number -> Double.toString(named(number));
      case Double number -> number.toString();
      case Boolean truth -> truth.toString();
      case LocalDate date -> date(date, eras) + era(date, eras);
      case LocalTime time -> DateTimeFormatter.ISO_LOCAL_TIME.format(time);
      case OffsetTime time ->
        DateTimeFormatter.ISO_LOCAL_TIME.format(time.toLocalTime()) + OFFSET.format(time);
      case LocalDateTime moment -> dateTime(moment, eras, "");
      case OffsetDateTime moment ->
        dateTime(moment.withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime(), eras, "+00:00");
      default ->
        throw new IllegalArgumentException(
            "A value of " + value.getClass().getName() + " cannot be written");
    };
  }

  // The double of the float's shortest text, which names it also to a server that reads a number
  // as a double and rounds that to a float, as MariaDB and MySQL do, but where that double rounds
  // to the next float, as 7.038531E-26's does, or lies beyond the largest float, which they refuse,
  // as 3.4028235E38 does: then the float itself.
  static double named(Float number) {
    var shortest = Double.parseDouble(number.toString());
    return (float) shortest == number && Math.abs(shortest) <= Float.MAX_VALUE ? shortest : number;
  }

  private static String dateTime(LocalDateTime moment, boolean eras, String offset) {
    return date(moment.toLocalDate(), eras)
        + " "
        + DateTimeFormatter.ISO_LOCAL_TIME.format(moment.toLocalTime())
        + offset
        + era(moment.toLocalDate(), eras);
  }

  private static String date(LocalDate date, boolean eras) {
    var year = eras && date.getYear() <= 0 ? 1 - date.getYear() : date.getYear();
    return String.format(
        Locale.ROOT, "%04d-%02d-%02d", year, date.getMonthValue(), date.getDayOfMonth());
  }

  private static String era(LocalDate date, boolean eras) {
    return eras && date.getYear() <= 0 ? " BC" : "";
  }

  /** The table's qualified SQL name: its container and name, each quoted for the provider. */
  public static String qualified(Provider provider, Table table) {
    return qualified(provider, table.container(), table.name());
  }

  /** The qualified SQL name of an object of the schema, or database, as of a table. */
  public static String qualified(Provider provider, Container container, String name) {
    return provider.quote(container.name()) + "." + provider.quote(name);
  }

  /**
   * A {@code WHERE} condition (without {@code WHERE}) matching each column to its value, quoted
   * and formatted as a literal of the provider's SQL, joined with {@code AND}.
   *
   * @throws IllegalArgumentException if {@code columns} is empty, has another size than {@code
   *     values}, names an empty column, or a value is {@code null}, {@link Missing#FIELD}, read
   *     only in part ({@link Cut} or a {@link Binary#cut} value), or of no kind's Java type
   * @throws IllegalStateException for a provider whose servers do not speak SQL
   */
  public static String where(Provider provider, List<String> columns, List<Object> values) {
    Objects.requireNonNull(provider, "provider");
    Objects.requireNonNull(columns, "columns");
    Objects.requireNonNull(values, "values");
    if (columns.isEmpty() || columns.size() != values.size()) {
      throw new IllegalArgumentException("Expected at least one column and one value per column");
    }
    var dialect = provider.dialect().rows();
    var condition = new StringJoiner(AND);
    for (var i = 0; i < columns.size(); i++) {
      var column = columns.get(i);
      var value = values.get(i);
      if (column == null || column.isEmpty()) {
        throw new IllegalArgumentException("Column name cannot be empty");
      }
      if (value == null || value == Missing.FIELD || !Changes.whole(value) || !exact(value)) {
        throw new IllegalArgumentException("A value of column " + column + " cannot filter rows");
      }
      condition.add(provider.quote(column) + " = " + dialect.literal(value));
    }
    return condition.toString();
  }

  /**
   * The condition that the expression, text of the field's type, holds the text anywhere, as a
   * header filter's Contains writes it: whatever the case, or case and all.
   *
   * @throws IllegalStateException for a provider whose servers do not speak SQL
   */
  public static String contains(
      Provider provider, String expression, Field field, String text, boolean caseSensitive) {
    var dialect = provider.dialect().rows();
    var pattern = "%" + escapeLike(text) + "%";
    return caseSensitive
        ? dialect.likeExactly(expression, field, pattern)
        : dialect.like(expression, field, pattern);
  }

  /**
   * The condition that the expression, text of the field's type, is the text whole, as a header
   * filter's Equals and Equals exactly write it.
   *
   * @throws IllegalStateException for a provider whose servers do not speak SQL
   */
  public static String equalsText(
      Provider provider, String expression, Field field, String text, boolean caseSensitive) {
    var dialect = provider.dialect().rows();
    return caseSensitive
        ? dialect.equalsExactly(expression, field, text)
        : dialect.equalsIgnoringCase(expression, field, text);
  }

  /**
   * The condition that the server's regular expression matches in the expression, text of the
   * field's type, as a header filter's writes it.
   *
   * @throws IllegalStateException for a provider whose servers do not speak SQL
   */
  public static String matches(
      Provider provider,
      String expression,
      Field field,
      String regularExpression,
      boolean caseSensitive) {
    var dialect = provider.dialect().rows();
    return caseSensitive
        ? dialect.matchesExactly(expression, field, regularExpression)
        : dialect.matches(expression, field, regularExpression);
  }

  /**
   * The value as a literal of the provider's SQL, as the filters write theirs.
   *
   * @throws IllegalArgumentException if it is of no kind's type
   * @throws IllegalStateException for a provider whose servers do not speak SQL
   */
  public static String literal(Provider provider, Object value) {
    return provider.dialect().rows().literal(value);
  }

  // shortcut: refuses values whose literal may not equal what is stored (a FLOAT's decimal, a
  // moment's offset, a backslash under either escape mode); compare them as unchanged() does
  // where such keys turn up.
  private static boolean exact(Object value) {
    return !(value instanceof Float)
        && !(value instanceof OffsetDateTime)
        && !(value instanceof String text && text.contains("\\"));
  }

  /**
   * The condition builder operators the provider's dialect offers for {@code field}, in display
   * order.
   *
   * @throws IllegalStateException for a provider whose servers do not speak SQL
   */
  public static List<ColumnFilter.Operator> operators(Provider provider, Field field) {
    Objects.requireNonNull(provider, "provider");
    Objects.requireNonNull(field, "field");
    return provider.dialect().rows().operators(field);
  }

  /**
   * A {@code WHERE} condition (without {@code WHERE}) for the given column filters, formatted in
   * the provider's SQL dialect and joined with {@code AND}; empty when {@code filters} is empty.
   *
   * @throws QueryException {@link QueryException.Failure#CLAUSE_REFUSED} when a column cannot be
   *     filtered or a value is invalid for the column's kind
   * @throws IllegalStateException for a provider whose servers do not speak SQL
   */
  public static String where(Provider provider, List<ColumnFilter> filters, ZoneId zone)
      throws QueryException {
    return where(provider, "", filters, zone);
  }

  /**
   * As {@link #where(Provider, List, ZoneId)}, joining {@code filters} onto an optional
   * hand-written {@code base} clause with {@code (<base>) AND <conditions>}.
   *
   * @throws QueryException {@link QueryException.Failure#CLAUSE_REFUSED} when {@code base} is
   *     refused by {@link Clauses} or any column filter is invalid
   * @throws IllegalStateException for a provider whose servers do not speak SQL
   */
  public static String where(
      Provider provider, String base, List<ColumnFilter> filters, ZoneId zone)
      throws QueryException {
    Objects.requireNonNull(filters, "filters");
    return where(provider, base, Condition.Group.and(filters), zone);
  }

  /**
   * A {@code WHERE} condition (without {@code WHERE}) for {@code condition}, formatted in the
   * provider's SQL dialect; empty when {@code condition} is an empty group.
   *
   * @throws QueryException {@link QueryException.Failure#CLAUSE_REFUSED} when a column cannot be
   *     filtered or a value is invalid for the column's kind
   * @throws IllegalStateException for a provider whose servers do not speak SQL
   */
  public static String where(Provider provider, Condition condition, ZoneId zone)
      throws QueryException {
    return where(provider, "", condition, zone);
  }

  /**
   * As {@link #where(Provider, Condition, ZoneId)}, joining {@code condition} onto an optional
   * hand-written {@code base} clause with {@code (<base>) AND <conditions>}, parenthesizing a
   * top-level {@code OR} group so precedence is preserved.
   *
   * @throws QueryException {@link QueryException.Failure#CLAUSE_REFUSED} when {@code base} is
   *     refused by {@link Clauses} or any filter is invalid
   * @throws IllegalStateException for a provider whose servers do not speak SQL
   */
  public static String where(Provider provider, String base, Condition condition, ZoneId zone)
      throws QueryException {
    Objects.requireNonNull(provider, "provider");
    Objects.requireNonNull(condition, "condition");
    Objects.requireNonNull(zone, "zone");
    var dialect = provider.dialect().rows();
    var trimmed = base == null ? "" : base.strip();
    var rendered = render(provider, dialect, condition, zone);
    if (rendered.sql().isEmpty()) {
      return trimmed;
    }
    if (!trimmed.isEmpty()) {
      checkClause("WHERE", trimmed, provider, true);
    }
    if (trimmed.isEmpty()) {
      return rendered.sql();
    }
    var added = rendered.disjunction() ? "(" + rendered.sql() + ")" : rendered.sql();
    // A line comment at the end takes in what follows, which the check refuses; a line break ends
    // it. MySQL's bare -- at the end, which needs the break it lost to strip(), passes the check.
    var joined = "(" + trimmed + ")" + AND + added;
    try {
      if (!trimmed.endsWith("--")) {
        checkClause("WHERE", joined, provider, true);
        return joined;
      }
    } catch (QueryException _) {
      // Ended below.
    }
    return "(" + trimmed + "\n)" + AND + added;
  }

  // Rendered SQL and whether it is a multi-term group or a top-level OR disjunction.
  private record Rendered(String sql, boolean group, boolean disjunction, boolean compound) {
    static final Rendered EMPTY = new Rendered("", false, false, false);
  }

  private static Rendered render(
      Provider provider, RowsDialect dialect, Condition condition, ZoneId zone)
      throws QueryException {
    return switch (condition) {
      case ColumnFilter filter -> {
        var sql = condition(provider, dialect, filter, zone);
        boolean twoBound = filter.spec() instanceof ColumnFilter.Between(var from, var to)
            && !from.isBlank()
            && !to.isBlank();
        yield new Rendered(sql, false, false, twoBound);
      }
      case Condition.Group(boolean any, var children) -> {
        var parts = new ArrayList<Rendered>(children.size());
        for (var child : children) {
          var rendered = render(provider, dialect, child, zone);
          if (!rendered.sql().isEmpty()) {
            parts.add(rendered);
          }
        }
        if (parts.isEmpty()) {
          yield Rendered.EMPTY;
        }
        if (parts.size() == 1) {
          yield parts.getFirst();
        }
        var joiner = new StringJoiner(any ? OR : AND);
        for (var part : parts) {
          boolean wrap = part.group() || (any && part.compound());
          joiner.add(wrap ? "(" + part.sql() + ")" : part.sql());
        }
        yield new Rendered(joiner.toString(), true, any, true);
      }
    };
  }

  private static String condition(
      Provider provider, RowsDialect dialect, ColumnFilter filter, ZoneId zone)
      throws QueryException {
    var field = filter.field();
    var name = field.name();
    if (name == null || name.isEmpty()) {
      throw refused("Column name cannot be empty");
    }
    var quoted = provider.quote(name);
    var kind = field.kind();
    if (filter.spec() instanceof ColumnFilter.Null(boolean isNull)) {
      return quoted + (isNull ? " IS NULL" : " IS NOT NULL");
    }
    if (filter.spec() instanceof ColumnFilter.Exists) {
      throw refused(name, "does not support existence checks");
    }
    if (filter.spec() instanceof ColumnFilter.Not(var inner)) {
      return "NOT (" + condition(provider, dialect, new ColumnFilter(field, inner), zone) + ")";
    }
    // Binary data shows as hex, which no text of the server's matches.
    if (kind == null || kind == Kind.JSON || kind == Kind.OTHER || kind == Kind.BINARY) {
      throw refused(name, "cannot be filtered");
    }
    return switch (filter.spec()) {
      case ColumnFilter.Null _, ColumnFilter.Exists _, ColumnFilter.Not _ ->
        throw new AssertionError();
      case ColumnFilter.Text(var match, var value) ->
        textCondition(dialect, quoted, field, match, value, zone);
      case ColumnFilter.Regex(var expression) -> {
        if (!dialect.regularExpressions()) {
          throw refused(provider.displayName() + " has no regular expression filters.");
        }
        if (expression.isEmpty()) {
          throw refused("Regular expression for " + name + " cannot be empty");
        }
        yield dialect.matches(quoted, field, expression);
      }
      case ColumnFilter.Between(var from, var to) ->
        betweenCondition(dialect, quoted, field, from, to, zone);
      case ColumnFilter.OneOf(var values) -> oneOfCondition(dialect, quoted, field, values, zone);
    };
  }

  private static String textCondition(
      RowsDialect dialect,
      String quoted,
      Field field,
      ColumnFilter.Match match,
      String value,
      ZoneId zone)
      throws QueryException {
    var kind = field.kind();
    return switch (match) {
      case CONTAINS -> dialect.like(quoted, field, "%" + escapeLike(value) + "%");
      case STARTS_WITH -> dialect.like(quoted, field, escapeLike(value) + "%");
      case EQUALS, EXACTLY -> {
        if (kind == Kind.TEXT) {
          yield match == ColumnFilter.Match.EXACTLY
              ? dialect.equalsExactly(quoted, field, value)
              : dialect.equalsIgnoringCase(quoted, field, value);
        }
        yield dialect.compare(quoted, field, "=", parseFilterValue(field, value, zone));
      }
    };
  }

  private static String betweenCondition(
      RowsDialect dialect, String quoted, Field field, String from, String to, ZoneId zone)
      throws QueryException {
    var kind = field.kind();
    if (kind == Kind.BOOLEAN) {
      throw refused(field.name(), "does not support range filters");
    }
    var lo = from.strip();
    var hi = to.strip();
    if (lo.isEmpty() && hi.isEmpty()) {
      throw refused("Range filter on " + field.name() + " needs at least one bound");
    }
    var parts = new StringJoiner(AND);
    if (!lo.isEmpty()) {
      parts.add(dialect.compare(quoted, field, ">=", parseFilterValue(field, lo, zone)));
    }
    if (!hi.isEmpty()) {
      parts.add(dialect.compare(quoted, field, "<=", parseFilterValue(field, hi, zone)));
    }
    return parts.toString();
  }

  private static String oneOfCondition(
      RowsDialect dialect, String quoted, Field field, List<String> values, ZoneId zone)
      throws QueryException {
    if (values.isEmpty()) {
      return "FALSE";
    }
    var items = new StringJoiner(", ");
    for (var value : values) {
      items.add(dialect.literal(parseFilterValue(field, value, zone)));
    }
    return quoted + " IN (" + items + ")";
  }

  private static Object parseFilterValue(Field field, String raw, ZoneId zone)
      throws QueryException {
    var name = field.name();
    return switch (field.kind()) {
      case TEXT -> raw;
      case INTEGER -> {
        var s = raw.strip();
        if (!FILTER_INTEGER.matcher(s).matches()) {
          throw refused(name, "expects a whole number: " + raw);
        }
        yield new BigInteger(s);
      }
      case DECIMAL -> {
        var s = raw.strip();
        if (s.length() > 100 || !FILTER_DECIMAL.matcher(s).matches()) {
          throw refused(name, "expects a decimal number: " + raw);
        }
        try {
          var decimal = new BigDecimal(s);
          if (Math.abs(decimal.scale()) > 1000) {
            throw refused(name, "number exponent is too large: " + raw);
          }
          yield decimal;
        } catch (NumberFormatException _) {
          throw refused(name, "expects a decimal number: " + raw);
        }
      }
      case BOOLEAN -> parseBoolean(name, raw);
      case DATE -> {
        try {
          yield LocalDate.parse(raw.strip());
        } catch (DateTimeParseException _) {
          throw refused(name, "expects a date (YYYY-MM-DD): " + raw);
        }
      }
      case TIME -> parseFilterTime(name, raw);
      case DATE_TIME -> parseFilterDateTime(name, raw);
      case DATE_TIME_ZONED -> parseMoment(name, raw, zone);
      case BINARY, JSON, OTHER -> throw refused(name, "cannot be filtered");
    };
  }

  private static Object parseFilterTime(String name, String raw) throws QueryException {
    var s = raw.strip();
    try {
      return LocalTime.parse(s);
    } catch (DateTimeParseException _) {
      try {
        return OffsetTime.parse(s, ANY_OFFSET_TIME);
      } catch (DateTimeParseException _) {
        throw refused(name, "expects a time (HH:MM:SS): " + raw);
      }
    }
  }

  private static LocalDateTime parseFilterDateTime(String name, String raw) throws QueryException {
    var s = raw.strip();
    try {
      return LocalDateTime.parse(s.replace(' ', 'T'));
    } catch (DateTimeParseException _) {
      try {
        return LocalDate.parse(s).atStartOfDay();
      } catch (DateTimeParseException _) {
        throw refused(name, "expects a date and time without an offset: " + raw);
      }
    }
  }

  /**
   * Parses a boolean filter value ({@code true}/{@code false} and common shorthands), throwing
   * {@link QueryException.Failure#CLAUSE_REFUSED} otherwise.
   */
  public static Boolean parseBoolean(String name, String raw) throws QueryException {
    return switch (raw.strip().toLowerCase(Locale.ROOT)) {
      case "true", "t", "1", "yes", "y", "on" -> Boolean.TRUE;
      case "false", "f", "0", "no", "n", "off" -> Boolean.FALSE;
      default -> throw refused(name, "expects true or false: " + raw);
    };
  }

  /**
   * Parses a timestamp-with-time-zone filter value (with offset, or local in {@code zone}) into an
   * {@link OffsetDateTime} in UTC, throwing {@link QueryException.Failure#CLAUSE_REFUSED}
   * otherwise.
   */
  public static OffsetDateTime parseMoment(String name, String raw, ZoneId zone)
      throws QueryException {
    var s = raw.strip();
    var iso = s.replace(' ', 'T');
    try {
      return OffsetDateTime.parse(iso, ANY_OFFSET_DATE_TIME).withOffsetSameInstant(ZoneOffset.UTC);
    } catch (DateTimeParseException _) {
      // Try without offset, in the user's zone.
    }
    try {
      var local = LocalDateTime.parse(iso);
      if (zone.getRules().getValidOffsets(local).size() != 1) {
        throw refused("Time on " + name + " is skipped or repeated in " + zone.getId()
            + "; add an offset such as +01:00");
      }
      return local.atZone(zone).toOffsetDateTime().withOffsetSameInstant(ZoneOffset.UTC);
    } catch (DateTimeParseException _) {
      // Try date-only at start of day in the user's zone.
    }
    try {
      return LocalDate.parse(s)
          .atStartOfDay(zone)
          .toOffsetDateTime()
          .withOffsetSameInstant(ZoneOffset.UTC);
    } catch (DateTimeParseException _) {
      throw refused(name, "expects a date and time: " + raw);
    }
  }

  private static String escapeLike(String value) {
    var out = new StringBuilder(value.length());
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      if (c == '!' || c == '%' || c == '_') {
        out.append('!');
      }
      out.append(c);
    }
    return out.toString();
  }

  private static QueryException refused(String detail) {
    return QueryException.of(QueryException.Failure.CLAUSE_REFUSED, detail);
  }

  private static QueryException refused(String column, String detail) {
    return refused("Column " + column + " " + detail);
  }

  static void requireColumnsOf(Table table, List<Column> columns) {
    for (var column : columns) {
      if (!column.table().equals(table)) {
        throw new IllegalArgumentException(column.name() + " is not a column of " + table.name());
      }
    }
  }

  // A connection to one database would read a table of the same name in its own.
  static void requireConnectedTo(Connection connection, Provider provider, Table table)
      throws QueryException {
    if (!provider.supports(Capability.CONNECTION_PER_DATABASE, ServerVersion.UNKNOWN)) {
      return;
    }
    String current;
    try {
      current = provider.dialect().connecting().catalog(connection);
    } catch (SQLException e) {
      throw Query.failure(connection, provider, e);
    }
    var database = table.container().database().name();
    if (!database.equals(current)) {
      throw new IllegalArgumentException(
          "A table of " + database + " on a connection to " + current);
    }
  }
}
