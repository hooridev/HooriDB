package dev.hoori.db.core.transfer;

import dev.hoori.db.core.catalog.Catalog;
import dev.hoori.db.core.catalog.CatalogException;
import dev.hoori.db.core.catalog.ForeignKey;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.connection.Capability;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.connection.ServerVersion;
import dev.hoori.db.core.data.Rows;
import dev.hoori.db.core.data.Transactions;
import dev.hoori.db.core.dialect.ErrorDialect.Condition;
import dev.hoori.db.core.execution.Execution;
import dev.hoori.db.core.log.Journal;
import dev.hoori.db.core.log.Outcome;
import dev.hoori.db.core.log.Purpose;
import dev.hoori.db.core.query.Query;
import dev.hoori.db.core.query.QueryException;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A target on a connection to a server of SQL, which writes through {@link Query}, so that an
 * interrupt cancels what runs on the server, and records what it sends with {@link Journal}. The
 * rows of a batch go in one {@code INSERT} of many rows, as far as its parameters allow, which on
 * every server is several times faster than a JDBC batch of single-row ones; a transaction's end
 * runs within {@link Execution#ENDING}, an interrupt or not. The connection serves nothing else
 * while a call runs.
 *
 * @param version the server's version, which tells what its {@code INSERT} can do
 * @param readOnly whether the connection is of a read-only profile, which may not write
 */
public record SqlTarget(
    Connection connection, Provider provider, ServerVersion version, boolean readOnly)
    implements Target {

  /**
   * The most parameters an {@code INSERT} has, which PostgreSQL's protocol counts in two bytes
   * that pgjdbc reads as signed.
   */
  static final int MOST_PARAMETERS = Short.MAX_VALUE;

  // The checks of foreign keys are turned on, which a run before may have left off where it
  // failed to turn them on again.
  @Override
  public void prepare() throws QueryException {
    new SqlSource(connection, provider).prepare();
    keyChecks(true);
  }

  @Override
  public String identity() throws QueryException {
    return SqlSource.identity(connection, provider);
  }

  @Override
  public OptionalLong statementLimit() throws QueryException {
    var limit = provider.dialect().transfer().statementLimit();
    if (limit.isEmpty()) {
      return OptionalLong.empty();
    }
    var sql = limit.get();
    return Journal.sql(
        provider,
        Purpose.TRANSFER,
        sql,
        most -> Outcome.rows(1),
        () -> Query.query(connection, provider, sql, rows -> {
          if (!rows.next()) {
            return OptionalLong.empty();
          }
          var most = rows.getLong(1);
          return rows.wasNull() ? OptionalLong.empty() : OptionalLong.of(most);
        }));
  }

  @Override
  public Shape shape(Table table) throws CatalogException, QueryException {
    var columns = Catalog.columns(connection, provider, table);
    var sql = provider.dialect().transfer().generated();
    var generated = Journal.sql(
        provider,
        Purpose.CATALOG,
        sql,
        names -> Outcome.rows(names.size()),
        () -> Query.run(connection, provider, sql, statement -> {
          statement.setString(1, table.container().name());
          statement.setString(2, table.name());
          var names = new HashSet<String>();
          try (var rows = statement.executeQuery()) {
            while (rows.next()) {
              names.add(rows.getString(1));
            }
          }
          return names;
        }));
    return new Shape(columns, generated);
  }

  @Override
  public List<ForeignKey> foreignKeys(Table table) throws CatalogException {
    return Catalog.foreignKeys(connection, provider, table);
  }

  @Override
  public boolean hasRows(Table table) throws QueryException {
    var sql = "SELECT 1 FROM " + Rows.qualified(provider, table) + " LIMIT 1";
    return Journal.sql(
        provider,
        Purpose.TRANSFER,
        sql,
        any -> Outcome.rows(any ? 1 : 0),
        () -> Query.query(connection, provider, sql, rows -> rows.next()));
  }

  @Override
  public boolean keyChecks(boolean on) throws QueryException {
    var statements = provider.dialect().transfer().keyChecks(on);
    for (var sql : statements) {
      Journal.sql(
          provider,
          Purpose.TRANSFER,
          sql,
          done -> Outcome.DONE,
          () -> Query.run(connection, provider, sql, statement -> statement.execute()));
    }
    return !statements.isEmpty();
  }

  @Override
  public long unmatched(ForeignKey key) throws QueryException {
    var sql = new StringBuilder("SELECT COUNT(*) FROM ")
        .append(Rows.qualified(provider, key.table()))
        .append(" c WHERE ");
    var matched = new ArrayList<String>();
    for (var i = 0; i < key.columns().size(); i++) {
      var column = "c." + provider.quote(key.columns().get(i));
      sql.append(i == 0 ? "" : " AND ").append(column).append(" IS NOT NULL");
      matched.add("p." + provider.quote(key.referencedColumns().get(i)) + " = " + column);
    }
    sql.append(" AND NOT EXISTS (SELECT 1 FROM ")
        .append(Rows.qualified(provider, key.referenced()))
        .append(" p WHERE ")
        .append(String.join(" AND ", matched))
        .append(')');
    var text = sql.toString();
    return Journal.sql(
        provider,
        Purpose.TRANSFER,
        text,
        count -> Outcome.rows(1),
        () -> Query.query(connection, provider, text, rows -> rows.next() ? rows.getLong(1) : 0L));
  }

  @Override
  public Set<String> taken(Table table) throws QueryException {
    var sql = provider.dialect().transfer().taken();
    return Journal.sql(
        provider,
        Purpose.CATALOG,
        sql,
        names -> Outcome.rows(names.size()),
        () -> Query.run(connection, provider, sql, statement -> {
          statement.setString(1, table.container().name());
          statement.setString(2, table.name());
          var names = new HashSet<String>();
          try (var rows = statement.executeQuery()) {
            while (rows.next()) {
              names.add(rows.getString(1));
            }
          }
          return names;
        }));
  }

  @Override
  public boolean transactional(Table table) throws QueryException {
    var query = provider.dialect().transfer().transactional();
    if (query.isEmpty()) {
      return true;
    }
    var sql = query.get();
    return Journal.sql(
        provider,
        Purpose.CATALOG,
        sql,
        is -> Outcome.rows(1),
        () -> Query.run(connection, provider, sql, statement -> {
          statement.setString(1, table.container().name());
          statement.setString(2, table.name());
          try (var rows = statement.executeQuery()) {
            return !rows.next() || rows.getBoolean(1);
          }
        }));
  }

  @Override
  public void begin() throws QueryException {
    autoCommit(false);
  }

  @Override
  public long empty(Table table) throws QueryException {
    var sql = "DELETE FROM " + Rows.qualified(provider, table);
    return Journal.written(
        provider,
        Purpose.TRANSFER,
        sql,
        Outcome.Changed::new,
        () -> Query.run(connection, provider, sql, statement -> statement.executeLargeUpdate()));
  }

  @Override
  public long write(Table table, List<String> columns, List<List<Object>> rows)
      throws QueryException {
    for (var row : rows) {
      if (row.size() != columns.size()) {
        throw new IllegalArgumentException(
            "A row of " + row.size() + " values for " + columns.size() + " columns");
      }
    }
    return insertAll(insertInto(table, columns), columns.size(), rows);
  }

  // The INSERT into the table's columns up to its VALUES.
  private String insertInto(Table table, List<String> columns) {
    return provider
        .dialect()
        .transfer()
        .insertInto(
            Rows.qualified(provider, table),
            columns.stream().map(provider::quote).toList(),
            provider.supports(Capability.IDENTITY_OVERRIDE, version));
  }

  // The rows in as few INSERTs as their parameters allow.
  private long insertAll(String into, int columns, List<List<Object>> rows) throws QueryException {
    var each = Math.max(1, MOST_PARAMETERS / columns);
    long written = 0;
    for (var from = 0; from < rows.size(); from += each) {
      written += insert(into, columns, rows.subList(from, Math.min(rows.size(), from + each)));
    }
    return written;
  }

  // As an import does: the batch within a savepoint, and where it fails, each row within one; into
  // a table without transactions, each row alone from the first.
  @Override
  public Written writeEach(
      Table table, List<String> columns, List<List<Object>> rows, boolean transactional)
      throws QueryException {
    for (var row : rows) {
      if (row.size() != columns.size()) {
        throw new IllegalArgumentException(
            "A row of " + row.size() + " values for " + columns.size() + " columns");
      }
    }
    var into = insertInto(table, columns);
    var all = transactional ? wroteAll(into, columns.size(), rows) : -1;
    if (all >= 0) {
      return new Written(all, List.of());
    }
    long written = 0;
    var refused = new ArrayList<Refused>();
    for (var i = 0; i < rows.size(); i++) {
      var failure = transactional
          ? insertOne(into, columns.size(), rows.get(i))
          : insertAlone(into, columns.size(), rows.get(i));
      if (failure == null) {
        written++;
      } else {
        refused.add(new Refused(
            i,
            failure.detail().isEmpty() ? failure.getMessage() : failure.detail(),
            kind(failure)));
      }
    }
    return new Written(written, refused);
  }

  // Inserts the rows within a savepoint; how many went in, or -1 where the server refused one and
  // the savepoint undid them. A failure not of a row is thrown.
  private long wroteAll(String into, int columns, List<List<Object>> rows) throws QueryException {
    var savepoint = Transactions.savepoint(connection, provider, Purpose.TRANSFER);
    try {
      var written = insertAll(into, columns, rows);
      Transactions.release(connection, provider, Purpose.TRANSFER, savepoint);
      return written;
    } catch (QueryException e) {
      if (!ofRow(e)) {
        throw e;
      }
      Transactions.rollBack(connection, provider, Purpose.TRANSFER, savepoint);
      return -1;
    }
  }

  // Inserts the row within a savepoint of its own; the server's refusal of it, or null.
  private QueryException insertOne(String into, int columns, List<Object> row)
      throws QueryException {
    var savepoint = Transactions.savepoint(connection, provider, Purpose.TRANSFER);
    var failure = insertAlone(into, columns, row);
    if (failure == null) {
      Transactions.release(connection, provider, Purpose.TRANSFER, savepoint);
    } else {
      Transactions.rollBack(connection, provider, Purpose.TRANSFER, savepoint);
    }
    return failure;
  }

  // Inserts the row in a statement of its own; the server's refusal of it, or null. A failure not
  // of a row is thrown.
  private QueryException insertAlone(String into, int columns, List<Object> row)
      throws QueryException {
    try {
      insert(into, columns, List.of(row));
      return null;
    } catch (QueryException e) {
      if (!ofRow(e)) {
        throw e;
      }
      return e;
    }
  }

  // Whether the failure may be the row's, as an import tells them apart: not one of the session
  // or the table.
  private static boolean ofRow(QueryException e) {
    return switch (e.failure()) {
      case CONNECTION_LOST, ABORTED, CANCELLED, ACCESS_DENIED, NOT_FOUND -> false;
      case COLUMNS_CHANGED, CLAUSE_REFUSED, OTHER -> true;
    };
  }

  // The kind of a row's refusal by its SQLSTATE and error code, where it may not be the row's
  // own; null where it surely is: a value or a constraint that the row breaks.
  private String kind(QueryException e) {
    if (!(e.getCause() instanceof SQLException sql)) {
      return e.failure() + " " + e.detail();
    }
    var state = sql.getSQLState() == null ? "" : sql.getSQLState();
    var code = sql.getErrorCode();
    if (state.startsWith("22")
        || state.startsWith("23")
        || Condition.CONSTRAINT.in(provider, state, code)
        || Condition.VALUE.in(provider, state, code)) {
      return null;
    }
    return state + " " + code;
  }

  // Each as a plain statement, as the server writes it, which may hold a question mark, as
  // PostgreSQL's operators of jsonb do, that a prepared one would take for a parameter.
  @Override
  public void execute(Table table, List<String> statements) throws QueryException {
    for (var sql : statements) {
      var running = new AtomicReference<Statement>();
      Journal.sql(
          provider,
          Purpose.TRANSFER,
          sql,
          done -> Outcome.DONE,
          () -> Query.run(
              connection,
              provider,
              () -> {
                var statement = running.get();
                if (statement != null) {
                  statement.cancel();
                }
              },
              () -> {
                try (var statement = connection.createStatement()) {
                  running.set(statement);
                  statement.setEscapeProcessing(false);
                  return statement.execute(sql);
                }
              },
              done -> false));
    }
  }

  // One INSERT of the rows, recorded by the text of its first row and how many rows it has, as the
  // whole would fill the log with parameters.
  private long insert(String into, int columns, List<List<Object>> rows) throws QueryException {
    var row = "(" + String.join(", ", Collections.nCopies(columns, "?")) + ")";
    var sql = into + " " + String.join(", ", Collections.nCopies(rows.size(), row));
    var shown = into + " " + row + (rows.size() > 1 ? " /* " + rows.size() + " rows */" : "");
    var dialect = provider.dialect().transfer();
    return Journal.written(
        provider,
        Purpose.TRANSFER,
        shown,
        Outcome.Changed::new,
        () -> Query.run(connection, provider, sql, statement -> {
          var index = 1;
          for (var values : rows) {
            for (var value : values) {
              dialect.bind(statement, index++, value);
            }
          }
          return statement.executeLargeUpdate();
        }));
  }

  @Override
  public void written(Table table, List<String> columns) throws QueryException {
    provider.dialect().transfer().written(connection, provider, table, columns);
  }

  @Override
  public void commit() throws QueryException {
    ending(() -> Journal.callWithheld(Purpose.TRANSACTION, Journal.COMMIT, () -> {
      connection.commit();
      return null;
    }));
  }

  @Override
  public void rollback() throws QueryException {
    ending(() -> {
      if (!connection.getAutoCommit()) {
        Journal.call(Purpose.TRANSACTION, Journal.ROLLBACK, () -> {
          connection.rollback();
          return null;
        });
      }
      return null;
    });
  }

  @Override
  public void end() throws QueryException {
    rollback();
    autoCommit(true);
  }

  private void autoCommit(boolean on) throws QueryException {
    ending(() -> {
      if (connection.getAutoCommit() != on) {
        Journal.call(Purpose.TRANSACTION, Journal.autoCommit(on), () -> {
          connection.setAutoCommit(on);
          return null;
        });
      }
      return null;
    });
  }

  // A step of the transaction, which must end, an interrupt or not.
  private void ending(Query.Step<Void> step) throws QueryException {
    Query.within(connection, provider, Execution.ENDING, step);
  }
}
