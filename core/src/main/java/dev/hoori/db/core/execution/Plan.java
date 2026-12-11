package dev.hoori.db.core.execution;

import dev.hoori.db.core.connection.Capability;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.connection.ServerVersion;
import dev.hoori.db.core.data.Rows;
import dev.hoori.db.core.dialect.ErrorDialect.Condition;
import dev.hoori.db.core.log.Journal;
import dev.hoori.db.core.log.Outcome;
import dev.hoori.db.core.log.Purpose;
import dev.hoori.db.core.query.Query;
import dev.hoori.db.core.query.QueryException;
import dev.hoori.db.core.sql.Explain;
import dev.hoori.db.core.sql.Reads;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Objects;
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

  // Why a change is not planned, as the server refuses to plan it in a read-only transaction.
  private static final String CHANGE =
      "The server plans a change only outside a read-only transaction";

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
    if (!provider.dialect().plan().estimatesRows()) {
      return OptionalLong.empty();
    }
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
   * <p>A change that the server refuses to plan in a read-only transaction, as MariaDB and MySQL
   * do, is planned again by {@link Explain#changeCommands} in a read-write transaction that it rolls
   * back, but only where nothing that planning may run can write what the rollback leaves in place
   * ({@link dev.hoori.db.core.dialect.PlanDialect#writesWhilePlanning}), the connection is not
   * read-only, and the text is one statement, neither a plain read, whose refusal says that its
   * planning wrote, nor an EXPLAIN of its own, which the server might run.
   *
   * @param version the server's, which a change's plan may be asked for by
   * @param database as {@link #rows} takes it
   * @param readOnly whether the connection is read-only, which plans nothing read-write
   * @throws QueryException as {@link #rows} throws it, and where a change is not planned
   */
  public static String text(
      Connection connection,
      Provider provider,
      ServerVersion version,
      String database,
      String sql,
      boolean readOnly)
      throws QueryException {
    try {
      return readOnly(connection, provider, database, () -> {
        var explain = Explain.command(sql, provider);
        return readPlanText(connection, provider, explain, EXPLAIN_LIMIT);
      });
    } catch (QueryException e) {
      var writes = provider.dialect().plan().writesWhilePlanning();
      if (writes.isEmpty()
          || !refusedReadOnly(provider, e)
          || Reads.plain(sql, provider)
          || Explain.isExplain(sql, provider)
          || !Reads.single(sql, provider)) {
        throw e;
      }
      if (readOnly) {
        throw QueryException.of(
            QueryException.Failure.OTHER, CHANGE + ", and the connection is read-only");
      }
      return change(connection, provider, version, database, sql, writes.get());
    }
  }

  // The plan of a change in a read-write transaction, where nothing planning may run can write.
  // shortcut: a function, view or sequence made between the check and the EXPLAIN, a round trip
  // apart, is not seen, as nothing locks the catalog; close that where a server offers a lock.
  private static String change(
      Connection connection,
      Provider provider,
      ServerVersion version,
      String database,
      String sql,
      String writes)
      throws QueryException {
    var begin = provider.dialect().plan().beginReadWrite();
    return inTransaction(connection, provider, database, begin, () -> {
      if (found(connection, provider, writes)) {
        throw QueryException.of(
            QueryException.Failure.OTHER,
            CHANGE
                + ", where planning may run a stored function, a view of another user or a"
                + " sequence, whose writes a rollback does not undo");
      }
      var commands = Explain.changeCommands(sql, provider, version);
      for (var setup : commands.subList(0, commands.size() - 1)) {
        run(connection, provider, setup);
      }
      return readPlanText(connection, provider, commands.getLast(), EXPLAIN_LIMIT);
    });
  }

  // Whether the server refused the statement as one that writes in a read-only transaction.
  private static boolean refusedReadOnly(Provider provider, QueryException e) {
    return e.getCause() instanceof SQLException s
        && Condition.READ_ONLY.in(
            provider, Objects.requireNonNullElse(s.getSQLState(), ""), s.getErrorCode());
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
            text.append(provider.dialect().plan().line(rows));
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
    run(connection, provider, begin);
    try {
      return planned.call();
    } finally {
      run(connection, provider, plan.rollback());
    }
  }

  // The statement, which gives no rows, not cut short by an interrupt but within a grace.
  private static void run(Connection connection, Provider provider, String sql)
      throws QueryException {
    Journal.sql(
        provider,
        Purpose.ESTIMATE,
        sql,
        done -> Outcome.DONE,
        () -> Query.within(connection, provider, Query.GRACE, () -> execute(connection, sql)));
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
    return found(connection, provider, provider.dialect().plan().callsOut());
  }

  // Whether the query gives a row.
  private static boolean found(Connection connection, Provider provider, String sql)
      throws QueryException {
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
