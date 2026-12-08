package dev.hoori.db.core.monitor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.hoori.db.core.connection.Provider;
import org.junit.jupiter.api.Test;

class ServerSessionTest {

  static ServerSession masked(String statement) {
    var session = new ServerSession(
        "101", "101", "", "", false, true, "ada", "", "shop", "query", statement, null, "");
    return session.withStatement(Credentials.mask(statement, Provider.MYSQL));
  }

  @Test
  void statementsThatMaskAlikeKeepDigestsOfWhatTheServerTold() {
    var one = masked("SET PASSWORD = 'one'");
    var two = masked("SET PASSWORD = 'two'");
    assertEquals(one.statement(), two.statement());
    assertNotEquals(one.digest(), two.digest());
    assertEquals(one.digest(), masked("SET PASSWORD = 'one'").digest());
  }

  private static ServerSession running(String operation, String transaction, String statement) {
    return new ServerSession(
        "7",
        operation,
        "",
        transaction,
        false,
        true,
        "ada",
        "",
        "shop",
        "active",
        statement,
        null,
        "");
  }

  @Test
  void aStatementRunsAsReadByItsOperationOrByItsTransactionAndText() {
    var read = running("10:00:00.1", "10:00:00.1", "SELECT 1");
    // PostgreSQL moved its start on from parsing it to running it.
    assertTrue(running("10:00:00.2", "10:00:00.1", "SELECT 1").runsAsRead(read));
    // Another statement in the transaction, and the same one run again in another.
    assertFalse(running("10:00:00.2", "10:00:00.1", "SELECT 2").runsAsRead(read));
    assertFalse(running("10:00:01.0", "10:00:01.0", "SELECT 1").runsAsRead(read));
    // A server that tells no transaction goes by the operation alone.
    assertTrue(running("7", "", "SELECT 2").runsAsRead(running("7", "", "SELECT 1")));
    assertFalse(running("8", "", "SELECT 1").runsAsRead(running("7", "", "SELECT 1")));
  }
}
