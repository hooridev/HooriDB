package dev.hoori.db.core.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.hoori.db.core.TestServer;
import dev.hoori.db.core.connect.Connector;
import dev.hoori.db.core.connect.DocumentConnector;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.document.Bson;
import dev.hoori.db.core.document.Document;
import dev.hoori.db.core.document.DocumentSession;
import dev.hoori.db.core.document.Script;
import dev.hoori.db.core.execution.Transaction;
import dev.hoori.db.core.log.Journal;
import dev.hoori.db.core.log.Purpose;
import dev.hoori.db.core.log.Sent;
import dev.hoori.db.core.sql.TransactionControl;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Real-server tests of {@link AgentExecute} against PostgreSQL, MariaDB, and MySQL {@link
 * TestServer}s: commit and rollback of an agent's transaction, reading uncommitted writes inside
 * the transaction, and verifying {@code MySqlFamily}'s completed implicit-commit statements.
 */
class AgentExecuteServerTest {

  private static final Duration TIMEOUT = Duration.ofSeconds(10);

  @ParameterizedTest
  @MethodSource("dev.hoori.db.core.TestServer#sql")
  void commitAndRollbackOfAnAgentsTransaction(Provider provider) throws Exception {
    try (var admin = openAdmin(provider)) {
      execute(admin, "DROP TABLE IF EXISTS agent_tx_test");
      execute(admin, "CREATE TABLE agent_tx_test (id integer PRIMARY KEY, name varchar(64))");
      try (var agent = openAgent(provider)) {
        // 1. Write inside an open transaction: unseen by another connection, seen by execute.
        var inserted = assertInstanceOf(
            AgentExecute.Outcome.Count.class,
            AgentExecute.run(
                agent,
                provider,
                "INSERT INTO agent_tx_test (id, name) VALUES (1, 'uncommitted')",
                false));
        assertEquals(1, inserted.affectedRows());
        assertEquals(Transaction.OPEN, inserted.transaction());
        assertEquals(0, count(admin, "agent_tx_test"), "must not commit before approval");

        var seenInside = assertInstanceOf(
            AgentExecute.Outcome.Rows.class,
            AgentExecute.run(agent, provider, "SELECT name FROM agent_tx_test WHERE id = 1", true));
        assertEquals(1, seenInside.rows().size());
        assertEquals("uncommitted", seenInside.json().at("/rows/0/0").stringValue());

        // 2. Rollback undoes the uncommitted write and closes the transaction.
        var rolled = assertInstanceOf(
            AgentExecute.EndOutcome.RolledBack.class, AgentExecute.rollback(agent, provider));
        assertEquals(Transaction.NONE, rolled.after());
        assertFalse(rolled.incomplete());
        assertEquals(0, count(admin, "agent_tx_test"));

        // 3. Commit checks status first; when no transaction is open it refuses without committing.
        var notOpen = assertInstanceOf(
            AgentExecute.EndOutcome.NotOpen.class, AgentExecute.commit(agent, provider));
        assertEquals(Transaction.NONE, notOpen.before());

        // 4. Write two statements and commit: both become visible to another connection.
        assertInstanceOf(
            AgentExecute.Outcome.Count.class,
            AgentExecute.run(
                agent,
                provider,
                "INSERT INTO agent_tx_test (id, name) VALUES (10, 'alpha')",
                false));
        assertInstanceOf(
            AgentExecute.Outcome.Count.class,
            AgentExecute.run(
                agent, provider, "INSERT INTO agent_tx_test (id, name) VALUES (20, 'beta')", true));
        assertEquals(0, count(admin, "agent_tx_test"));

        var committed = assertInstanceOf(
            AgentExecute.EndOutcome.Committed.class, AgentExecute.commit(agent, provider));
        assertEquals(Transaction.NONE, committed.after());
        assertEquals(2, count(admin, "agent_tx_test"));
      } finally {
        execute(admin, "DROP TABLE IF EXISTS agent_tx_test");
      }
    }
  }

  @ParameterizedTest
  @MethodSource("dev.hoori.db.core.TestServer#sql")
  void completedImplicitCommitListMatchesServerBehavior(Provider provider) throws Exception {
    if (provider == Provider.POSTGRESQL) {
      // PostgreSQL DDL is transactional: rolling back undoes CREATE TABLE.
      try (var admin = openAdmin(provider);
          var agent = openAgent(provider)) {
        execute(admin, "DROP TABLE IF EXISTS agent_pg_ddl_tx");
        assertFalse(TransactionControl.commits("CREATE TABLE agent_pg_ddl_tx (id int)", provider));
        var created = assertInstanceOf(
            AgentExecute.Outcome.Count.class,
            AgentExecute.run(agent, provider, "CREATE TABLE agent_pg_ddl_tx (id int)", false));
        assertEquals(Transaction.OPEN, created.transaction());
        assertInstanceOf(
            AgentExecute.EndOutcome.RolledBack.class, AgentExecute.rollback(agent, provider));
        assertFalse(tableExists(admin, "agent_pg_ddl_tx"));
      }
      return;
    }

    // MariaDB and MySQL: statements in the completed implicit-commit list are refused unsent while
    // a transaction holds statements, and actually cause an implicit commit on the server if sent
    // directly on a raw session with an open transaction.
    try (var admin = openAdmin(provider)) {
      execute(admin, "DROP TABLE IF EXISTS agent_ic_rows");
      execute(admin, "DROP TABLE IF EXISTS agent_ic_ddl");
      execute(admin, "CREATE TABLE agent_ic_rows (id integer PRIMARY KEY)");
      try (var agent = openAgent(provider)) {
        assertInstanceOf(
            AgentExecute.Outcome.Count.class,
            AgentExecute.run(agent, provider, "INSERT INTO agent_ic_rows VALUES (1)", false));

        for (var sql : List.of(
            "CREATE TABLE agent_ic_ddl (id int)",
            "FLUSH TABLES",
            "INSTALL PLUGIN nonexistent SONAME 'none.so'",
            "RESET MASTER",
            "PURGE BINARY LOGS BEFORE '2000-01-01 00:00:00'",
            "START REPLICA",
            "STOP REPLICA",
            "CHANGE REPLICATION SOURCE TO SOURCE_HOST = '127.0.0.1'")) {
          assertTrue(TransactionControl.commits(sql, provider), provider + ": " + sql);
          assertInstanceOf(
              AgentExecute.Outcome.Refused.class,
              AgentExecute.run(agent, provider, sql, true),
              "must be refused unsent while transaction holds statements: " + sql);
        }
        // None of the refused statements ran or committed row 1.
        assertEquals(0, count(admin, "agent_ic_rows"));
        assertInstanceOf(
            AgentExecute.EndOutcome.RolledBack.class, AgentExecute.rollback(agent, provider));
        assertEquals(0, count(admin, "agent_ic_rows"));

        // Verify on the real server that an implicit-commit statement (e.g. ANALYZE TABLE /
        // CREATE TABLE) actually commits an open transaction if executed directly.
        agent.setAutoCommit(false);
        execute(agent, "INSERT INTO agent_ic_rows VALUES (99)");
        assertEquals(0, count(admin, "agent_ic_rows"));
        execute(agent, "CREATE TABLE agent_ic_ddl (id int)");
        assertEquals(
            1,
            count(admin, "agent_ic_rows"),
            "DDL implicitly commits prior uncommitted writes on " + provider);
        agent.rollback();
        assertEquals(1, count(admin, "agent_ic_rows"));
      } finally {
        execute(admin, "DROP TABLE IF EXISTS agent_ic_ddl");
        execute(admin, "DROP TABLE IF EXISTS agent_ic_rows");
      }
    }
  }

  @ParameterizedTest
  @MethodSource("dev.hoori.db.core.TestServer#sql")
  void commitAndRollbackEndTheTransactionWhateverCompletionType(Provider provider)
      throws Exception {
    if (provider == Provider.POSTGRESQL) {
      return; // MariaDB's and MySQL's completion_type alone chains or releases
    }
    try (var admin = openAdmin(provider)) {
      execute(admin, "DROP TABLE IF EXISTS agent_completion");
      execute(admin, "CREATE TABLE agent_completion (id integer PRIMARY KEY)");
      try (var agent = openAgent(provider)) {
        int id = 0;
        for (var completion : List.of("CHAIN", "RELEASE")) {
          execute(agent, "SET SESSION completion_type = '" + completion + "'");
          for (boolean commit : new boolean[] {true, false}) {
            var sql = "INSERT INTO agent_completion VALUES (" + ++id + ")";
            assertInstanceOf(
                AgentExecute.Outcome.Count.class, AgentExecute.run(agent, provider, sql, false));
            var after = commit
                ? assertInstanceOf(
                        AgentExecute.EndOutcome.Committed.class,
                        AgentExecute.commit(agent, provider),
                        completion)
                    .after()
                : assertInstanceOf(
                        AgentExecute.EndOutcome.RolledBack.class,
                        AgentExecute.rollback(agent, provider),
                        completion)
                    .after();
            assertEquals(Transaction.NONE, after, completion + " chains no transaction");
            assertTrue(agent.isValid(5), completion + " keeps the session");
          }
        }
        assertEquals(
            List.of(1, 3), ids(admin, "agent_completion"), "the commits wrote, the rollbacks not");
      } finally {
        execute(admin, "DROP TABLE IF EXISTS agent_completion");
      }
    }
  }

  @ParameterizedTest
  @MethodSource("dev.hoori.db.core.TestServer#sql")
  void aWriteStreamedWithItsRowsRunsToItsEndBeyondTheRowsKept(Provider provider) throws Exception {
    if (provider != Provider.POSTGRESQL) {
      return; // a function that writes, called once per row of a SELECT
    }
    try (var admin = openAdmin(provider)) {
      execute(admin, "DROP TABLE IF EXISTS agent_streamed");
      execute(admin, "CREATE TABLE agent_streamed (id integer PRIMARY KEY)");
      execute(admin, """
          CREATE OR REPLACE FUNCTION agent_write_one(i integer) RETURNS integer
          LANGUAGE sql AS 'INSERT INTO agent_streamed VALUES (i) RETURNING id'""");
      try (var agent = openAgent(provider)) {
        var rows = assertInstanceOf(
            AgentExecute.Outcome.Rows.class,
            AgentExecute.run(
                agent,
                provider,
                "SELECT agent_write_one(i) FROM generate_series(1, 1000) i",
                false));
        assertEquals(AgentQuery.DEFAULT_MAX_ROWS, rows.rows().size());
        assertTrue(rows.truncated());
        assertInstanceOf(
            AgentExecute.EndOutcome.Committed.class, AgentExecute.commit(agent, provider));
        assertEquals(1000, count(admin, "agent_streamed"), "every row's write ran");
      } finally {
        execute(admin, "DROP FUNCTION IF EXISTS agent_write_one(integer)");
        execute(admin, "DROP TABLE IF EXISTS agent_streamed");
      }
    }
  }

  @Test
  void mongoDbExecuteWritesImmediatelyReturnsDocumentsAndLogsMaskedAgent() throws Exception {
    var server = TestServer.of(Provider.MONGODB);
    var rwOpened =
        DocumentConnector.open(server.profile(), TestServer.password(), server.driver(), TIMEOUT);
    var roOpened = DocumentConnector.open(
        server.profile().withReadOnly(true), TestServer.password(), server.driver(), TIMEOUT);
    try (var writable =
            new DocumentSession(rwOpened.client(), Provider.MONGODB.documents(), false);
        var reader = new DocumentSession(roOpened.client(), Provider.MONGODB.documents(), true)) {
      AgentExecute.run(writable, "hoori", "db.agent_exec_test.drop()");
      try {
        var logged = new ArrayList<Sent>();
        var inserted = Journal.recording(
            logged::add,
            () -> assertInstanceOf(
                AgentExecute.Outcome.Count.class,
                AgentExecute.run(
                    writable,
                    "hoori",
                    "db.agent_exec_test.insertMany([{ _id: 1, n: 10 }, { _id: 2, n: 20 }])")));
        assertEquals(2L, inserted.affectedRows());
        assertEquals(Transaction.NONE, inserted.transaction());
        assertFalse(inserted.json().has("transaction"));
        assertTrue(logged.stream().anyMatch(s -> s.purpose() == Purpose.AGENT));

        // Immediately visible to another read-only session (no commit step on MongoDB).
        var seen = assertInstanceOf(
            AgentQuery.Outcome.Rows.class,
            AgentQuery.run(reader, "hoori", "db.agent_exec_test.find().sort({ _id: 1 })", 10));
        assertEquals(2, seen.rows().size());
        assertEquals(10, seen.json().at("/documents/0/n").intValue());

        var updated = assertInstanceOf(
            AgentExecute.Outcome.Count.class,
            AgentExecute.run(
                writable, "hoori", "db.agent_exec_test.updateMany({}, { $inc: { n: 5 } })"));
        assertEquals(2L, updated.affectedRows());

        var modified = assertInstanceOf(
            AgentExecute.Outcome.Rows.class,
            AgentExecute.run(
                writable,
                "hoori",
                "db.agent_exec_test.findOneAndUpdate({ _id: 1 }, { $set: { tag: 'ok' } },"
                    + " { returnDocument: 'after' })"));
        assertEquals(1, modified.rows().size());
        assertEquals("ok", modified.json().at("/documents/0/value/tag").stringValue());
        assertEquals(15, modified.json().at("/documents/0/value/n").intValue());
        assertFalse(modified.json().has("transaction"));

        var deleted = assertInstanceOf(
            AgentExecute.Outcome.Count.class,
            AgentExecute.run(writable, "hoori", "db.agent_exec_test.deleteOne({ _id: 2 })"));
        assertEquals(1L, deleted.affectedRows());

        assertMaskedCommand(writable);
        assertGeneratedId(writable, reader);
        assertPartialWrites(writable);
      } finally {
        AgentExecute.run(writable, "hoori", "db.agent_exec_test.drop()");
      }
    }
  }

  private static void assertMaskedCommand(DocumentSession writable) {
    var secretLog = new ArrayList<Sent>();
    Journal.recording(
        secretLog::add,
        () -> AgentExecute.run(
            writable,
            "hoori",
            "db.runCommand({ updateUser: 'no_such_user', pwd: 'mongo-secret-value' })"));
    assertFalse(secretLog.isEmpty());
    assertEquals(Purpose.AGENT, secretLog.getFirst().purpose());
    assertFalse(
        secretLog.getFirst().text().contains("mongo-secret-value"),
        secretLog.getFirst().text());
    assertTrue(secretLog.getFirst().text().contains("***"));
  }

  private static void assertGeneratedId(DocumentSession writable, DocumentSession reader) {
    var parsed = Script.Parsed.of("db.agent_exec_test.insertOne({ n: 30 })");
    var generated = (Document) ((List<?>) parsed.request().command().get("documents")).getFirst();
    assertInstanceOf(AgentExecute.Outcome.Count.class, AgentExecute.run(writable, "hoori", parsed));
    var stored = assertInstanceOf(
        AgentQuery.Outcome.Rows.class,
        AgentQuery.run(reader, "hoori", "db.agent_exec_test.find({ n: 30 })", 10));
    assertEquals(
        ((Bson.ObjectId) generated.get("_id")).hex(),
        stored.json().at("/documents/0/_id/$oid").stringValue());
  }

  private static void assertPartialWrites(DocumentSession writable) {
    // An ordered insertMany that fails at a duplicate key tells what it inserted before.
    var partly = assertInstanceOf(
        AgentExecute.Outcome.Failed.class,
        AgentExecute.run(
            writable,
            "hoori",
            "db.agent_exec_test.insertMany([{ _id: 7 }, { _id: 8 }, { _id: 7 }, { _id: 9 }])"));
    assertEquals(2L, partly.affectedRows());

    // So does the same write sent as a raw command.
    var raw = assertInstanceOf(
        AgentExecute.Outcome.Failed.class,
        AgentExecute.run(
            writable,
            "hoori",
            "db.runCommand({ insert: 'agent_exec_test', documents: [{ _id: 21 }, { _id: 21 }] })"));
    assertEquals(1L, raw.affectedRows());
  }

  private static List<Integer> ids(Connection conn, String table) throws SQLException {
    var ids = new java.util.ArrayList<Integer>();
    try (var st = conn.createStatement();
        var rs = st.executeQuery("SELECT id FROM " + table + " ORDER BY id")) {
      while (rs.next()) {
        ids.add(rs.getInt(1));
      }
    }
    return ids;
  }

  private static Connection openAgent(Provider provider) throws Exception {
    var server = TestServer.of(provider);
    return Connector.openForAgent(server.profile(), TestServer.password(), server.driver(), TIMEOUT)
        .connection();
  }

  private static Connection openAdmin(Provider provider) throws Exception {
    var server = TestServer.of(provider);
    return Connector.open(server.profile(), TestServer.password(), server.driver(), TIMEOUT)
        .connection();
  }

  private static void execute(Connection conn, String sql) throws SQLException {
    try (var st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static int count(Connection conn, String table) throws SQLException {
    try (var st = conn.createStatement();
        var rs = st.executeQuery("SELECT count(*) FROM " + table)) {
      assertTrue(rs.next());
      return rs.getInt(1);
    }
  }

  private static boolean tableExists(Connection conn, String table) throws SQLException {
    try (var st = conn.createStatement();
        var rs = st.executeQuery(
            "SELECT 1 FROM information_schema.tables WHERE table_name = '" + table + "'")) {
      return rs.next();
    }
  }
}
