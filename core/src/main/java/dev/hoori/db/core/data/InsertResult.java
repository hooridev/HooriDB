package dev.hoori.db.core.data;

import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.log.Journal;
import dev.hoori.db.core.log.Purpose;
import dev.hoori.db.core.query.QueryException;
import java.sql.Connection;

/**
 * An import or table copy can retry a rejected batch one row at a time.
 * Failures of the session, table or savepoint always escape to the owner of the transaction.
 */
public sealed interface InsertResult {
  record Written(long count) implements InsertResult {}

  record Refused(QueryException cause) implements InsertResult {
    public String message() {
      return cause.detail().isEmpty() ? cause.getMessage() : cause.detail();
    }
  }

  /** Releases a successful insert or undoes a row error before the caller tries the next row. */
  static InsertResult atSavepoint(
      Connection connection,
      Provider provider,
      Purpose purpose,
      Journal.Call<Long, QueryException> insert)
      throws QueryException {
    var point = Transactions.savepoint(connection, provider, purpose);
    var result = attempt(insert);
    switch (result) {
      case Written _ -> Transactions.release(connection, provider, purpose, point);
      case Refused _ -> Transactions.rollBack(connection, provider, purpose, point);
    }
    return result;
  }

  /** Classifies the insert alone, also used for individual rows on nontransactional tables. */
  static InsertResult attempt(Journal.Call<Long, QueryException> insert) throws QueryException {
    try {
      return new Written(insert.call());
    } catch (QueryException e) {
      return switch (e.failure()) {
        case CONNECTION_LOST, ABORTED, CANCELLED, ACCESS_DENIED, NOT_FOUND -> throw e;
        case COLUMNS_CHANGED, CLAUSE_REFUSED, OTHER -> new Refused(e);
      };
    }
  }
}
