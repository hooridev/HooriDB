package dev.hoori.db.core.dialect;

import dev.hoori.db.core.data.Field;
import dev.hoori.db.core.execution.Status;
import dev.hoori.db.core.execution.Transaction;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * What a driver does on an open connection beyond JDBC: where the transaction and auto-commit are
 * kept, how a statement's rows come and are given up, and how it is cancelled. Its classes are
 * reached by reflection, as the drivers are loaded in a class loader of their own; where a method
 * is missing, as in a version that lacks it, the answer is the one JDBC alone gives.
 */
public interface SessionDialect {

  /**
   * The server status that the driver last read, or -1 where it reads none. It is current only
   * right after a result ended well.
   */
  int status(Connection connection);

  /** The transaction and auto-commit from the same observation of the driver or server. */
  Status snapshot(Connection connection, int status);

  /**
   * The transaction as the one who keeps it has it: the driver, from the connection, or the server,
   * from the status; unknown where neither tells.
   */
  default Transaction transaction(Connection connection, int status) {
    return snapshot(connection, status).transaction();
  }

  /** Whether auto-commit is on, kept as {@link #transaction}; null where it is not known. */
  default Boolean autoCommit(Connection connection, int status) {
    return snapshot(connection, status).autoCommit();
  }

  /**
   * The statement that does nothing and starts no transaction, whose answer carries the server's
   * status; empty where the driver keeps the status itself, current without a round trip.
   */
  default Optional<String> statusQuery() {
    return Optional.empty();
  }

  /**
   * Has the driver's own idea of auto-commit say what the status says, where a statement may
   * change it on the server behind the driver's back.
   */
  default void followAutoCommit(Connection connection, int status) throws SQLException {
    // Most drivers track auto-commit themselves.
  }

  /** Follows transaction changes only after the statement and all its rows have closed. */
  default void afterStatement(Connection connection, int status, String sql, boolean succeeded)
      throws SQLException {
    if (succeeded) followAutoCommit(connection, status);
  }

  /** Keeps the driver from changing the session's time limits as it streams rows. */
  default void keepWriteTimeout(Connection connection) {
    // Most drivers leave the session timeouts alone.
  }

  /**
   * Cancels on the server what runs on the connection for the statement, also while its rows are
   * read.
   */
  default void cancel(Connection connection, Statement statement) throws SQLException {
    statement.cancel();
  }

  /**
   * Whether the driver's cancel returns only once the server has answered it, so that a cancel
   * that returned has arrived.
   */
  boolean cancelAnswered();

  /** The fetch size that has the driver read {@code count} rows at a time, or stream them. */
  int fetchSize(int count);

  /** On a long read the caller reads to its end, tune the driver's fetch of this result only. */
  default void fetchForDrain(Connection connection, ResultSet rows, List<Field> fields, String sql)
      throws SQLException {
    // Most drivers keep streaming as they began.
  }

  /**
   * The first words of a statement that may read its rows in a transaction of its own, where the
   * server sends rows in portions only within a transaction; empty where it sends them anyway.
   */
  Set<String> queriesInOwnTransaction();

  /**
   * Whether the driver keeps the server's warnings as they come, on the statement and its result
   * set alike, so that they can be read while rows are on their way and after a failure.
   */
  boolean warningsKeptByDriver();

  /**
   * Whether rows that a statement did not read hold the connection: the server sends them until
   * they are read, so that a statement given up is cancelled and read to its end.
   */
  boolean pendingRowsHoldConnection();

  /**
   * Whether the driver closes streamed rows with a statement of its own, which it refuses while a
   * procedure has more results, so that they are kept open until the last.
   */
  boolean streamedRowsClosedLast();
}
