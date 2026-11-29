package dev.hoori.db.core.execution;

import dev.hoori.db.core.connection.Capability;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.connection.ServerVersion;
import dev.hoori.db.core.data.Rows;
import dev.hoori.db.core.log.Journal;
import dev.hoori.db.core.log.Outcome;
import dev.hoori.db.core.log.Purpose;
import dev.hoori.db.core.query.Query;
import dev.hoori.db.core.query.QueryException;
import dev.hoori.db.core.sql.Explain;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.OptionalLong;

/**
 * How many rows a statement gives, as the server's planner estimates it from the statement's plan,
 * which {@code EXPLAIN} shows without running it. It can be far off, as {@link Rows#estimate} says
 * of a table's.
 */
public final class Plan {

  /**
   * How long an estimate may take, waiting for a lock among it, before it is given up: a lock that
   * the user's own transaction holds on another connection would make it wait for good.
   */
  public static final Duration LIMIT = Duration.ofSeconds(2);

  /** How long an explicit {@link #text} explain may take before it is given up. */
  public static final Duration EXPLAIN_LIMIT = Duration.ofSeconds(30);

  private Plan() {}

  /**
   * The rows the statement gives as the planner estimates them; empty where its plan says none, as
   * MySQL's for an aggregate. On PostgreSQL and MySQL it is the top of the plan's own; on MariaDB,
   * whose plan gives only the rows read of each table, the product over the tables of each select
   * of the outermost UNION, summed, at most its LIMIT: the size of their join before a condition or
   * a grouping cuts it down.
   *
   * <p>It is for a connection of the app's own in auto-commit, on which nothing else runs: it
   * runs in a read-only transaction of its own that it rolls back, also where the {@code EXPLAIN}
   * fails or is interrupted. Planning may run the user's functions, as PostgreSQL folds an
   * immutable or stable one and MariaDB and MySQL fill a derived table or a constant subquery; one
   * that writes then fails, also to a MyISAM table, while what one sets in the session, such as a
   * variable, stays with that connection. Where the server has functions that may reach beyond the
   * transaction, as through another connection, it gives no estimate. It is given up after {@link
   * #LIMIT}.
   *
   * <p>On MariaDB and MySQL it puts the connection on {@code database}, where the statement's
   * names are read, and leaves it there.
   *
   * @param database where the statement's names are read; null for the connection's own, as on
   *     PostgreSQL, whose connection is on one database for good
   * @throws QueryException as {@link Query} reports it, such as for a statement that has no plan,
   *     one whose plan ran a function that wrote, or one that took too long
   */
  public static OptionalLong rows(
      Connection connection, Provider provider, String database, String sql) throws QueryException {
    return readOnly(
        connection,
        provider,
        database,
        () -> callsOut(connection, provider)
            ? OptionalLong.empty()
            : explain(connection, provider, sql));
  }

  /**
   * The statement's plan as the server gives it, without running it: the {@link Explain#command},
   * JSON on PostgreSQL, MariaDB and MySQL, its rows' first cells joined by lines. It runs in a
   * read-only transaction of its own that it rolls back, given up after {@link #EXPLAIN_LIMIT}.
   * Unlike background {@link #rows} estimates, an explicit explain is not refused merely because
   * the database contains user functions.
   *
   * @param database as {@link #rows} takes it
   * @throws QueryException as {@link #rows} throws it
   */
  public static String text(Connection connection, Provider provider, String database, String sql)
      throws QueryException {
    return readOnly(connection, provider, database, () -> {
      var explain = Explain.command(sql, provider);
      return readPlanText(connection, provider, explain, EXPLAIN_LIMIT);
    });
  }

  /**
   * Runs {@link Explain#analyzeCommand} to execute the statement and collect real timings, row
   * counts, and buffers (where supported). Always executes inside a transaction that is rolled back
   * afterwards (read-only when {@code readOnly} is true, read-write otherwise) and is uncapped by
   * a short timeout so slow queries can be analyzed and cancelled by the user. Rolling back does
   * not undo what a sequence, a trigger or a function did outside the transaction.
   *
   * @throws QueryException also, with nothing sent, where {@code readOnly} is false and the
   *     dialect's rollback may leave writes in place ({@link
   *     dev.hoori.db.core.dialect.PlanDialect#rollsBackWrites})
   */
  public static String analyze(
      Connection connection, Provider provider, String database, String sql, boolean readOnly)
      throws QueryException {
    var plan = provider.dialect().plan();
    if (!readOnly && !plan.rollsBackWrites()) {
      throw QueryException.of(
          QueryException.Failure.OTHER,
          "This server may not roll back the statement's writes, so it was not analyzed");
    }
    var begin = readOnly ? plan.beginReadOnly() : plan.beginReadWrite();
    return inTransaction(connection, provider, database, begin, () -> {
      var explain = Explain.analyzeCommand(sql, provider);
      return readPlanText(connection, provider, explain, Duration.ZERO);
    });
  }

  private static String readPlanText(
      Connection connection, Provider provider, String explain, Duration limit)
      throws QueryException {
    return Journal.sql(
        provider,
        Purpose.ESTIMATE,
        explain,
        text -> Outcome.rows(1),
        () -> query(connection, provider, explain, limit, rows -> {
          var text = new StringBuilder();
          while (rows.next()) {
            if (!text.isEmpty()) {
              text.append('\n');
            }
            text.append(rows.getString(1));
          }
          return text.toString();
        }));
  }

  // On the database given, in a read-only transaction that is rolled back whatever planned does.
  private static <T> T readOnly(
      Connection connection,
      Provider provider,
      String database,
      Journal.Call<T, QueryException> planned)
      throws QueryException {
    return inTransaction(
        connection, provider, database, provider.dialect().plan().beginReadOnly(), planned);
  }

  // On the database given, inside a transaction started with {@code begin} that is always rolled
  // back.
  private static <T> T inTransaction(
      Connection connection,
      Provider provider,
      String database,
      String begin,
      Journal.Call<T, QueryException> planned)
      throws QueryException {
    var plan = provider.dialect().plan();
    if (!provider.supports(Capability.CONNECTION_PER_DATABASE, ServerVersion.UNKNOWN)
        && database != null
        && !database.isEmpty()) {
      Journal.call(
          Purpose.ESTIMATE,
          Journal.catalog(database),
          () -> Query.run(connection, provider, () -> {
            connection.setCatalog(database);
            return null;
          }));
    }
    // Not cut short by an interrupt, so that the transaction it begins always reaches its end.
    Journal.sql(
        provider,
        Purpose.ESTIMATE,
        begin,
        done -> Outcome.DONE,
        () -> Query.within(connection, provider, Query.GRACE, () -> execute(connection, begin)));
    try {
      return planned.call();
    } finally {
      var rollback = plan.rollback();
      Journal.sql(
          provider,
          Purpose.ESTIMATE,
          rollback,
          done -> Outcome.DONE,
          () ->
              Query.within(connection, provider, Query.GRACE, () -> execute(connection, rollback)));
    }
  }

  /**
   * Whether planning may run code of the user's that reaches beyond the read-only transaction, as
   * through another connection: on PostgreSQL a function outside the system's schemas that the
   * planner evaluates, immutable or stable, in a language that can call other code, as one that
   * calls dblink_exec, unless an extension owns it; on MariaDB and MySQL any stored function outside the system's schemas,
   * which may call a loadable function. A write to a table of any engine, FEDERATED among them,
   * the read-only transaction fails by itself.
   */
  // shortcut: PostgreSQL's C and internal functions and those an extension owns, such as
  // PostGIS's in SQL, a loadable function of MariaDB or MySQL used as it is, and a stored function
  // only a view's definer may see are not counted: what an administrator installed and writes
  // behind its label is its extension's bug. Check for them where one turns up.
  private static boolean callsOut(Connection connection, Provider provider) throws QueryException {
    var sql = provider.dialect().plan().callsOut();
    return Journal.sql(
        provider,
        Purpose.ESTIMATE,
        sql,
        calls -> Outcome.rows(calls ? 1 : 0),
        () -> query(connection, provider, sql, ResultSet::next));
  }

  private static Void execute(Connection connection, String sql) throws SQLException {
    try (var statement = connection.createStatement()) {
      statement.execute(sql);
    }
    return null;
  }

  // The text as a plain query, read so, given up after limit by the driver's own timeout.
  private static <T> T query(
      Connection connection, Provider provider, String sql, Query.Result<T> result)
      throws QueryException {
    return query(connection, provider, sql, LIMIT, result);
  }

  private static <T> T query(
      Connection connection, Provider provider, String sql, Duration limit, Query.Result<T> result)
      throws QueryException {
    try (var statement = connection.createStatement()) {
      statement.setEscapeProcessing(false);
      if (!limit.isZero() && !limit.isNegative()) {
        statement.setQueryTimeout((int) limit.toSeconds());
      }
      return Query.run(
          connection,
          provider,
          statement::cancel,
          () -> {
            try (var rows = statement.executeQuery(sql)) {
              return result.read(rows);
            }
          },
          value -> false);
    } catch (SQLException e) {
      throw Query.failure(connection, provider, e);
    }
  }

  private static OptionalLong explain(Connection connection, Provider provider, String sql)
      throws QueryException {
    var plan = provider.dialect().plan();
    var explain = plan.explain(sql);
    return Journal.sql(
        provider,
        Purpose.ESTIMATE,
        explain,
        rows -> Outcome.rows(rows.isPresent() ? 1 : 0),
        () -> query(connection, provider, explain, rows -> plan.rows(rows, sql, provider)));
  }
}
