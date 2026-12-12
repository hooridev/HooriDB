package dev.hoori.db.core.transfer;

import static dev.hoori.db.core.TestJdbc.fake;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.hoori.db.core.catalog.Database;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.connection.ServerVersion;
import dev.hoori.db.core.query.QueryException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class SqlTargetTest {
  @Test
  void failedSavepointReleaseDoesNotReplayASuccessfulInsert() {
    var inserts = new AtomicInteger();
    var releases = new AtomicInteger();
    var statement = fake(PreparedStatement.class, (method, _) -> switch (method) {
      case "executeLargeUpdate" -> {
        inserts.incrementAndGet();
        yield 1L;
      }
      default -> null;
    });
    var connection = fake(Connection.class, (method, _) -> switch (method) {
      case "setSavepoint" -> fake(Savepoint.class, (_, _) -> null);
      case "prepareStatement" -> statement;
      case "releaseSavepoint" -> {
        if (releases.incrementAndGet() == 1) {
          throw new SQLException("release failed");
        }
        yield null;
      }
      default -> null;
    });
    var target = new SqlTarget(connection, Provider.MYSQL, ServerVersion.UNKNOWN, false);
    var table = new Table(new Database("shop", false), "orders", Table.Kind.TABLE);
    var failure = assertThrows(
        QueryException.class,
        () -> target.writeEach(table, List.of("item"), List.of(List.of("mug")), true));
    assertEquals("release failed", failure.detail());
    assertEquals(1, inserts.get());
  }
}
