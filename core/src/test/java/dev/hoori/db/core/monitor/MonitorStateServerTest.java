package dev.hoori.db.core.monitor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.hoori.db.core.Await;
import dev.hoori.db.core.TestServer;
import dev.hoori.db.core.connect.Connector;
import dev.hoori.db.core.connection.Provider;
import java.sql.Connection;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** The variables, status and locks of real servers. */
class MonitorStateServerTest {

  private static final Duration TIMEOUT = Duration.ofSeconds(10);

  @ParameterizedTest
  @MethodSource("dev.hoori.db.core.TestServer#sql")
  void theVariablesHaveTheirValuesAndSources(Provider provider) throws Exception {
    var server = TestServer.of(provider);
    try (var connection = server.open()) {
      var variables = new SqlMonitor(connection, provider).variables();
      var name = "max_connections";
      var found = variables.stream()
          .filter(v -> v.name().equals(name))
          .findFirst()
          .orElseThrow(() -> new AssertionError(variables.size() + " variables"));
      assertTrue(Integer.parseInt(found.value()) > 0, found.toString());
      // Every server tells where it comes from, MySQL from performance_schema.
      assertFalse(found.source().isEmpty(), found.toString());
    }
  }

  @ParameterizedTest
  @MethodSource("dev.hoori.db.core.TestServer#sql")
  void theStatusCountsWhatTheServerDid(Provider provider) throws Exception {
    var server = TestServer.of(provider);
    try (var connection = server.open()) {
      var status = new SqlMonitor(connection, provider).status();
      var name = provider == Provider.POSTGRESQL ? "commits" : "Questions";
      var found = status.stream()
          .filter(c -> c.name().equals(name))
          .findFirst()
          .orElseThrow(() -> new AssertionError(status.toString()));
      assertTrue(Long.parseLong(found.value()) > 0, found.toString());
    }
  }

  @ParameterizedTest
  @MethodSource("dev.hoori.db.core.TestServer#sql")
  void aSessionThatWaitsForARowLockShowsBesideTheOneThatHoldsIt(Provider provider)
      throws Exception {
    var server = TestServer.of(provider);
    try (var monitor = privileged(server);
        var holder = server.open();
        var waiter = server.open()) {
      var holding = String.valueOf(MonitorServerTest.id(holder, provider));
      var block = blocked(
          new SqlMonitor(monitor, provider),
          holder,
          waiter,
          "UPDATE customer SET name = name WHERE id = 1");
      assertEquals(holding, block.blocking());
      assertNotEquals(holding, block.waiting());
      // PostgreSQL's row lock is a wait for the transaction that holds the row.
      var on = provider == Provider.POSTGRESQL ? "transactionid" : "customer";
      assertTrue(block.object().contains(on), block.toString());
      assertFalse(block.mode().isEmpty(), block.toString());
    }
  }

  @Test
  void postgreSqlTellsAnOrdinaryRoleWhoBlocksWhomAmongOtherRoles() throws Exception {
    var provider = Provider.POSTGRESQL;
    var server = TestServer.of(provider);
    try (var admin = server.open();
        var statement = admin.createStatement()) {
      for (var role : List.of("lock_holder", "lock_waiter", "lock_reader")) {
        statement.execute("DO $$ BEGIN CREATE ROLE " + role + " LOGIN PASSWORD 'Pw-" + role
            + "'; EXCEPTION WHEN duplicate_object THEN NULL; END $$");
      }
      statement.execute("CREATE TABLE IF NOT EXISTS lock_probe (id int PRIMARY KEY)");
      statement.execute("INSERT INTO lock_probe VALUES (1) ON CONFLICT DO NOTHING");
      statement.execute("GRANT SELECT, UPDATE ON lock_probe TO lock_holder, lock_waiter");
    }
    try (var reader = as(server, "lock_reader");
        var holder = as(server, "lock_holder");
        var waiter = as(server, "lock_waiter")) {
      var holding = String.valueOf(MonitorServerTest.id(holder, provider));
      var block = blocked(
          new SqlMonitor(reader, provider),
          holder,
          waiter,
          "UPDATE lock_probe SET id = id WHERE id = 1");
      assertEquals(holding, block.blocking());
    }
  }

  private static Block blocked(SqlMonitor monitor, Connection holder, Connection waiter, String sql)
      throws Exception {
    var waits = String.valueOf(MonitorServerTest.id(waiter, monitor.provider()));
    holder.setAutoCommit(false);
    try (var statement = holder.createStatement()) {
      statement.executeUpdate(sql);
    }
    var waiting = new FutureTask<>(() -> {
      try (var statement = waiter.createStatement()) {
        return statement.executeUpdate(sql);
      }
    });
    Thread.ofVirtual().start(waiting);
    try {
      // Rapid reads of MariaDB's InnoDB lock tables can keep returning the same snapshot,
      // including a previous session's wait. Look for this waiter before checking its blocker.
      var blocks = Await.until(
          TIMEOUT,
          Duration.ofMillis(200),
          "a row lock blocking session " + waits,
          () -> monitor.locks().orElseThrow().stream()
              .filter(block -> block.waiting().equals(waits))
              .toList(),
          found -> !found.isEmpty());
      assertEquals(1, blocks.size(), blocks.toString());
      return blocks.getFirst();
    } finally {
      holder.rollback();
      waiting.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
    }
  }

  private static Connection as(TestServer server, String role) throws Exception {
    return Connector.open(
            server.profile().withUser(role), ("Pw-" + role).toCharArray(), server.driver(), TIMEOUT)
        .connection();
  }

  @Test
  void mongoDbTellsVariablesAndStatusButNoLocks() throws Exception {
    var server = TestServer.of(Provider.MONGODB);
    try (var session = DocumentMonitorServerTest.session(server.profile(), true)) {
      var monitor = new DocumentMonitor(session);
      var variables = monitor.variables();
      assertTrue(
          variables.stream().anyMatch(v -> v.name().equals("featureCompatibilityVersion")),
          variables.toString());
      var status = monitor.status();
      assertTrue(
          status.stream().anyMatch(c -> c.name().equals("connections.current")), status.toString());
      assertTrue(
          status.stream().anyMatch(c -> c.name().equals("opcounters.query")), status.toString());
      assertTrue(monitor.locks().isEmpty());
    }
  }

  // Who blocks whom takes the PROCESS privilege on MariaDB, and on MySQL the reading of
  // performance_schema, which the server's root has.
  private static Connection privileged(TestServer server) throws Exception {
    if (server.provider() == Provider.POSTGRESQL) {
      return server.open();
    }
    return Connector.open(
            server.profile().withUser("root"),
            ("root-" + TestServer.PASSWORD).toCharArray(),
            server.driver(),
            TIMEOUT)
        .connection();
  }
}
