package dev.hoori.db.core.dialect;

import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.connection.Tls;
import dev.hoori.db.core.definition.DefinitionDialect;
import dev.hoori.db.core.definition.ViewDialect;
import dev.hoori.db.core.dump.DumpDialect;
import dev.hoori.db.core.execution.Transaction;
import dev.hoori.db.core.nullability.NullabilityDialect;
import java.io.Reader;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.function.Supplier;

/** SQL databases with a single catalog, JDBC transaction state and text-only plans. */
abstract class EmbeddedSql implements Dialect {
  static final String BEGIN = "BEGIN";
  static final String ROLLBACK = "ROLLBACK";

  @Override
  public RoutineDialect routines() {
    throw new UnsupportedOperationException("No stored routines");
  }

  @Override
  public MonitorDialect monitor() {
    throw new UnsupportedOperationException("No server sessions");
  }

  @Override
  public DefinitionDialect definitions() {
    throw new UnsupportedOperationException();
  }

  @Override
  public ViewDialect views() {
    throw new UnsupportedOperationException();
  }

  @Override
  public TransferDialect transfer() {
    throw new UnsupportedOperationException();
  }

  @Override
  public DumpDialect dump() {
    throw new UnsupportedOperationException();
  }

  @Override
  public NullabilityDialect nullability() {
    throw new UnsupportedOperationException();
  }

  abstract static class Connect implements ConnectDialect {
    @Override
    public String ipv6(String address) {
      throw new UnsupportedOperationException();
    }

    @Override
    public Map<String, String> tls(Tls tls) {
      return Map.of();
    }

    @Override
    public Map<String, String> properties() {
      return Map.of();
    }

    @Override
    public Optional<String> databaseProperty() {
      return Optional.empty();
    }

    @Override
    public Map<String, String> timeouts(Duration timeout) {
      return Map.of();
    }

    @Override
    public boolean defaultDatabaseIsUser() {
      return false;
    }
  }

  abstract static class Plan implements PlanDialect {
    @Override
    public String beginReadOnly() {
      return BEGIN;
    }

    @Override
    public String beginReadWrite() {
      return BEGIN;
    }

    @Override
    public String rollback() {
      return ROLLBACK;
    }

    @Override
    public String commit() {
      return "COMMIT";
    }

    @Override
    public String callsOut() {
      return "SELECT 1 WHERE FALSE";
    }

    @Override
    public Optional<String> writesWhilePlanning() {
      return Optional.empty();
    }

    @Override
    public String explainJson(String sql) {
      return explain(sql);
    }

    @Override
    public boolean estimatesRows() {
      return false;
    }

    @Override
    public OptionalLong rows(ResultSet result, String sql, Provider provider) {
      return OptionalLong.empty();
    }
  }

  static class Client implements ClientDialect {
    @Override
    public boolean backslashCommands() {
      return false;
    }

    @Override
    public Set<String> skippedCommands() {
      return Set.of();
    }

    @Override
    public boolean controlsTransaction(List<String> words) {
      return !words.isEmpty()
          && switch (words.getFirst()) {
            case "begin", "commit", "end", "rollback", "savepoint", "release" -> true;
            default -> false;
          };
    }

    @Override
    public boolean commitsImplicitly(List<String> words) {
      return false;
    }

    @Override
    public boolean mayEndUnseen(List<String> words) {
      return false;
    }

    @Override
    public TableLocks tableLocks(List<String> words) {
      return TableLocks.KEEPS;
    }

    @Override
    public boolean copiesFromClient(String first, Supplier<List<String>> words) {
      return false;
    }

    @Override
    public String endOfRows() {
      throw new UnsupportedOperationException();
    }

    @Override
    public long copyIn(Connection connection, String sql, Reader rows) {
      throw new UnsupportedOperationException();
    }
  }

  static class Session implements SessionDialect {
    @Override
    public int status(Connection connection) {
      return -1;
    }

    @Override
    public Transaction transaction(Connection connection, int status) {
      return jdbcAutoCommit(connection)
          .map(auto -> auto ? Transaction.NONE : Transaction.OPEN)
          .orElse(Transaction.UNKNOWN);
    }

    @Override
    public Boolean autoCommit(Connection connection, int status) {
      return jdbcAutoCommit(connection).orElse(null);
    }

    static Optional<Boolean> jdbcAutoCommit(Connection connection) {
      try {
        return Optional.of(connection.getAutoCommit());
      } catch (SQLException _) {
        return Optional.empty();
      }
    }

    @Override
    public Optional<String> statusQuery() {
      return Optional.empty();
    }

    @Override
    public void followAutoCommit(Connection connection, int status) {
      // JDBC keeps the mode.
    }

    @Override
    public void keepWriteTimeout(Connection connection) {
      // No write timeout to adjust.
    }

    @Override
    public void cancel(Connection connection, Statement statement) throws SQLException {
      statement.cancel();
    }

    @Override
    public boolean cancelAnswered() {
      return true;
    }

    @Override
    public int fetchSize(int count) {
      return 0;
    }

    @Override
    public Set<String> queriesInOwnTransaction() {
      return Set.of();
    }

    @Override
    public boolean warningsKeptByDriver() {
      return false;
    }

    @Override
    public boolean pendingRowsHoldConnection() {
      return false;
    }

    @Override
    public boolean streamedRowsClosedLast() {
      return false;
    }
  }
}
