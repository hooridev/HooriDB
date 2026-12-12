package dev.hoori.db.core.data;

import dev.hoori.db.core.catalog.Column;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.log.Journal;
import dev.hoori.db.core.log.Outcome;
import dev.hoori.db.core.log.Purpose;
import dev.hoori.db.core.query.Query;
import dev.hoori.db.core.query.QueryException;
import java.io.IOException;
import java.io.Serial;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;

/** Streams whole values. Owns the export transaction on providers that need one for a cursor. */
record RowExport(
    Connection connection,
    Provider provider,
    Table table,
    List<Column> columns,
    List<Integer> chosen,
    Rows.Each each) {

  long run() throws QueryException, IOException {
    boolean own = !provider.dialect().session().queriesInOwnTransaction().isEmpty();
    if (own) {
      Transactions.begin(connection, provider);
    }
    long count;
    try {
      count = stream();
    } catch (QueryException | RuntimeException e) {
      var failure = e.getCause() instanceof Unread unread ? unread.getCause() : e;
      if (own) {
        rollback(failure);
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
    return count;
  }

  private void rollback(Throwable failure) {
    try {
      Transactions.end(connection, provider, false);
    } catch (QueryException ended) {
      failure.addSuppressed(ended);
    }
  }

  private long stream() throws QueryException {
    // Describe inside the same transaction so the projection stays valid until its last row.
    var described = provider.dialect().rows().describe(connection, provider, table, columns, true);
    var projection = new RowProjection(provider, table, columns, described, chosen);
    var sql = projection.exportSql();
    var size = provider.dialect().session().fetchSize(Rows.PORTION);
    return Journal.sql(
        provider,
        Purpose.EXPORT,
        sql,
        Outcome::rows,
        () -> Query.stream(connection, provider, sql, size, result -> deliver(projection, result)));
  }

  private long deliver(RowProjection projection, ResultSet result) throws SQLException {
    try {
      var shown = projection.fields(result).orElseThrow(() -> Rows.changed(table));
      each.fields(shown);
      long count = 0;
      while (result.next()) {
        each.row(projection.row(result));
        count++;
      }
      return count;
    } catch (IOException | QueryException e) {
      cancelUnread(result, e);
      throw new Unread(e);
    } catch (SQLException | RuntimeException e) {
      cancelUnread(result, e);
      throw e;
    }
  }

  // Some drivers drain unread rows on close. Cancel those before closing the result,
  // unless the statement has already stopped or the connection is gone.
  private void cancelUnread(ResultSet result, Exception failure) {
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
  }

  // Preserve the sink's failure across the JDBC callback and query worker.
  private static final class Unread extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    Unread(Exception failure) {
      super(failure);
    }
  }
}
