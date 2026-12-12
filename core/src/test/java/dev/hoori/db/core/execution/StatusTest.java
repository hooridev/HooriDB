package dev.hoori.db.core.execution;

import static dev.hoori.db.core.TestJdbc.fake;
import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.hoori.db.core.connection.Provider;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class StatusTest {
  @ParameterizedTest
  @EnumSource(
      value = Provider.class,
      names = {"H2", "SQLITE"})
  void aDisconnectAfterReadingTheModeCannotSplitAnEmbeddedStatus(Provider provider)
      throws Exception {
    var disconnected = new AtomicBoolean();
    var connection = fake(Connection.class, (method, _) -> {
      if (!"getAutoCommit".equals(method)) throw new AssertionError(method);
      if (disconnected.getAndSet(true)) throw new SQLException("closed");
      return false;
    });
    assertEquals(new Status(Transaction.OPEN, false), Status.of(connection, provider));
    assertEquals(new Status(Transaction.UNKNOWN, null), Status.of(connection, provider));
  }

  @Test
  void postgresReportsJdbcModeEvenWithoutTheDriverTransactionApi() throws Exception {
    var connection = fake(Connection.class, (method, _) -> "getAutoCommit".equals(method));
    assertEquals(new Status(Transaction.UNKNOWN, true), Status.of(connection, Provider.POSTGRESQL));
  }
}
