package dev.hoori.db.core.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.hoori.db.core.TestServer;
import dev.hoori.db.core.connect.Connector;
import dev.hoori.db.core.connect.DocumentConnector;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.document.Document;
import dev.hoori.db.core.document.DocumentSession;
import dev.hoori.db.core.execution.Execution;
import dev.hoori.db.core.execution.Failure;
import dev.hoori.db.core.log.Journal;
import dev.hoori.db.core.log.Purpose;
import dev.hoori.db.core.log.Sent;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.json.JsonMapper;

/**
 * Real-server tests of {@link AgentQuery} and {@link Connector#openForAgent} against PostgreSQL,
 * MariaDB, and MySQL {@link TestServer}s: server-enforced read-only writes refusal, rolled-back
 * session settings, driver-enforced {@code LOAD DATA LOCAL} refusal, and cursor/size limits.
 */
class AgentQueryServerTest {

  private static final Duration TIMEOUT = Duration.ofSeconds(10);
  private static final JsonMapper MAPPER = JsonMapper.builder().build();

  @ParameterizedTest
  @MethodSource("dev.hoori.db.core.TestServer#sql")
  void queryReadsValuesTruncatesAndClosesCursor(Provider provider) throws Exception {
    try (var conn = openAgent(provider, true)) {
      var limited = assertInstanceOf(
          AgentQuery.Outcome.Rows.class,
          AgentQuery.run(conn, provider, "SELECT id, label, amount FROM reading ORDER BY id", 5));
      assertEquals(5, limited.rows().size());
      assertTrue(limited.truncated());
      assertEquals(AgentQuery.REASON_MAX_ROWS, limited.truncatedReason());
      assertFalse(limited.connectionLost());

      // Cursor was closed and transaction rolled back, so the next query runs cleanly.
      var exact = assertInstanceOf(
          AgentQuery.Outcome.Rows.class,
          AgentQuery.run(
              conn,
              provider,
              "SELECT 9007199254740993 AS big_n, 12345678901234567890.12345 AS dec_n,"
                  + " REPEAT('a', 1200) AS long_t",
              10));
      assertEquals(1, exact.rows().size());
      assertFalse(exact.truncated());
      assertTrue(exact.cellsTruncated());
      var row = exact.json().at("/rows/0");
      assertTrue(row.get(0).isString(), "integer beyond 2^53 must be string: " + row);
      assertEquals("9007199254740993", row.get(0).stringValue());
      assertTrue(row.get(1).isString(), "high-precision decimal must be string: " + row);
      assertEquals("12345678901234567890.12345", row.get(1).stringValue());
      assertEquals("a".repeat(1_000) + AgentQuery.TRUNCATED_MARKER, row.get(2).stringValue());

      // 256 KiB response size limit enforced while building, leaving connection reusable.
      var sized = assertInstanceOf(
          AgentQuery.Outcome.Rows.class,
          AgentQuery.run(
              conn,
              provider,
              "SELECT id, REPEAT('x', 1000) AS pad FROM reading ORDER BY id",
              AgentQuery.MAX_ROWS_LIMIT));
      assertTrue(sized.truncated());
      assertEquals(AgentQuery.REASON_RESPONSE_SIZE, sized.truncatedReason());
      byte[] bytes = MAPPER.writeValueAsString(sized.json()).getBytes(StandardCharsets.UTF_8);
      assertTrue(bytes.length <= AgentQuery.MAX_RESPONSE_BYTES, "bytes=" + bytes.length);

      var after = assertInstanceOf(
          AgentQuery.Outcome.Rows.class, AgentQuery.run(conn, provider, "SELECT 1 AS ok", 10));
      assertEquals(1, after.rows().size());
    }
  }

  @ParameterizedTest
  @MethodSource("dev.hoori.db.core.TestServer#sql")
  void aWriteThroughQueryIsRefusedByTheServer(Provider provider) throws Exception {
    boolean pg = provider == Provider.POSTGRESQL;
    try (var admin = openAdmin(provider)) {
      execute(admin, "DROP TABLE IF EXISTS agent_write_guard");
      execute(admin, "CREATE TABLE agent_write_guard (id integer PRIMARY KEY)");
      if (pg) {
        execute(admin, """
            CREATE OR REPLACE FUNCTION agent_try_write() RETURNS integer LANGUAGE plpgsql AS $$
            BEGIN
              INSERT INTO agent_write_guard VALUES (1);
              RETURN 1;
            END $$""");
      } else {
        execute(admin, "DROP FUNCTION IF EXISTS agent_try_write");
        execute(admin, """
            CREATE FUNCTION agent_try_write() RETURNS integer MODIFIES SQL DATA
            BEGIN
              INSERT INTO agent_write_guard VALUES (1);
              RETURN 1;
            END""");
      }
      try (var agent = openAgent(provider, true)) {
        // Direct write is refused unsent by Reads.plain.
        assertInstanceOf(
            AgentQuery.Outcome.Refused.class,
            AgentQuery.run(agent, provider, "INSERT INTO agent_write_guard VALUES (1)", 10));
        // A write hidden inside a function called by SELECT is refused by the server's read-only
        // transaction.
        var failed = assertInstanceOf(
            AgentQuery.Outcome.Failed.class,
            AgentQuery.run(agent, provider, "SELECT agent_try_write()", 10));
        assertNotEquals(Failure.Kind.CONNECTION_LOST, failed.failure().kind());
        assertFalse(failed.connectionLost());
        // Session stays usable and rolled back cleanly; zero rows written.
        assertEquals(0, count(admin, "agent_write_guard"));
        var stillOk = assertInstanceOf(
            AgentQuery.Outcome.Rows.class, AgentQuery.run(agent, provider, "SELECT 1", 10));
        assertEquals(1, stillOk.rows().size());
      } finally {
        execute(
            admin,
            pg
                ? "DROP FUNCTION IF EXISTS agent_try_write()"
                : "DROP FUNCTION IF EXISTS agent_try_write");
        execute(admin, "DROP TABLE IF EXISTS agent_write_guard");
      }
    }
  }

  @ParameterizedTest
  @MethodSource("dev.hoori.db.core.TestServer#sql")
  void aSessionSettingChangedInAQueryDoesNotOutliveIt(Provider provider) throws Exception {
    try (var agent = openAgent(provider, true)) {
      if (provider == Provider.POSTGRESQL) {
        // set_config(..., false) changes a session setting, which rolling back the query's
        // transaction undoes.
        var before = singleString(agent, provider, "SELECT current_setting('application_name')");
        assertNotEquals("agent_leaked_name", before);
        var set = assertInstanceOf(
            AgentQuery.Outcome.Rows.class,
            AgentQuery.run(
                agent,
                provider,
                "SELECT set_config('application_name', 'agent_leaked_name', false)",
                10));
        assertEquals("agent_leaked_name", set.json().at("/rows/0/0").stringValue());
        var after = singleString(agent, provider, "SELECT current_setting('application_name')");
        assertEquals(before, after, "rolled-back query must not leak session setting");

        // Trying to turn off read-only via set_config is refused unsent by Execution's ReadWrite
        // guard.
        var readOnlyAttempt = assertInstanceOf(
            AgentQuery.Outcome.Failed.class,
            AgentQuery.run(
                agent,
                provider,
                "SELECT set_config('default_transaction_read_only', 'off', false)",
                10));
        assertEquals(Failure.Kind.ACCESS_DENIED, readOnlyAttempt.failure().kind());
      } else {
        // SET is refused unsent by Reads.plain on MariaDB and MySQL.
        assertInstanceOf(
            AgentQuery.Outcome.Refused.class,
            AgentQuery.run(agent, provider, "SET SESSION sort_buffer_size = 1048576", 10));
        // Auto-commit stays on after the query's rolled-back transaction, and any per-query
        // optimizer setting does not outlive the query.
        var before = singleString(agent, provider, "SELECT CAST(@@sort_buffer_size AS CHAR)");
        if (provider == Provider.MYSQL) {
          var during = singleString(
              agent,
              provider,
              "SELECT /*+ SET_VAR(sort_buffer_size=1048576) */ CAST(@@sort_buffer_size AS CHAR)");
          assertEquals("1048576", during);
        } else {
          assertInstanceOf(
              AgentQuery.Outcome.Refused.class,
              AgentQuery.run(
                  agent,
                  provider,
                  "SET STATEMENT sort_buffer_size = 1048576 FOR SELECT @@sort_buffer_size",
                  10));
        }
        var after = singleString(agent, provider, "SELECT CAST(@@sort_buffer_size AS CHAR)");
        assertEquals(before, after);
        assertTrue(agent.getAutoCommit(), "autoCommit must be restored after query rollback");
      }
    }
  }

  @ParameterizedTest
  @MethodSource("dev.hoori.db.core.TestServer#sql")
  void loadDataLocalFailsAtTheDriver(Provider provider, @TempDir Path dir) throws Exception {
    Path file = dir.resolve("secret.txt");
    Files.writeString(file, "1\tleaked\n", StandardCharsets.UTF_8);
    String path = file.toAbsolutePath().toString().replace("\\", "/").replace("'", "''");
    try (var admin = openAdmin(provider)) {
      execute(admin, "DROP TABLE IF EXISTS agent_infile_guard");
      execute(admin, "CREATE TABLE agent_infile_guard (id integer, v varchar(64))");
      // Open a WRITABLE agent connection to prove the driver itself blocks local file loading,
      // not merely read-only mode.
      try (var agent = openAgent(provider, false)) {
        String sql = provider == Provider.POSTGRESQL
            ? "COPY agent_infile_guard FROM '" + path + "'"
            : "LOAD DATA LOCAL INFILE '" + path + "' INTO TABLE agent_infile_guard";
        // Refused unsent by AgentQuery.
        assertInstanceOf(
            AgentQuery.Outcome.Refused.class, AgentQuery.run(agent, provider, sql, 10));
        // Even sent directly on an agent connection (as execute would), driver/server refuses it.
        try (var execution = new Execution(agent, provider, sql, false, Purpose.AGENT)) {
          var portion = execution.next(10);
          assertTrue(
              portion.results().stream().anyMatch(Failure.class::isInstance),
              "expected failure for local file load on " + provider + ": " + portion.results());
        }
        assertEquals(0, count(admin, "agent_infile_guard"));
      } finally {
        execute(admin, "DROP TABLE IF EXISTS agent_infile_guard");
      }
    }
  }

  @Test
  void mongoDbQueryReadsRelaxedExtendedJsonTruncatesRefusesWritesAndLogsAgent() throws Exception {
    var server = TestServer.of(Provider.MONGODB);
    var roProfile = server.profile().withReadOnly(true);
    var opened = DocumentConnector.open(roProfile, TestServer.password(), server.driver(), TIMEOUT);
    try (var session =
        new DocumentSession(opened.client(), Provider.MONGODB.documents(), roProfile.readOnly())) {
      assertTrue(session.readOnly());
      var logged = new ArrayList<Sent>();
      var limited = Journal.recording(
          logged::add,
          () -> assertInstanceOf(
              AgentQuery.Outcome.Rows.class,
              AgentQuery.run(
                  session, "hoori", "db.orders.find({ paid: true }).sort({ _id: 1 })", 5)));
      assertEquals(5, limited.rows().size());
      assertTrue(limited.truncated());
      assertEquals(AgentQuery.REASON_MAX_ROWS, limited.truncatedReason());
      assertFalse(limited.connectionLost());
      assertTrue(limited.json().at("/documents/0/total/$numberDecimal").isString());
      assertTrue(
          logged.stream().allMatch(s -> s.purpose() == Purpose.AGENT),
          "every command and killCursors must log under Purpose.AGENT: " + logged);
      assertFalse(logged.isEmpty());

      // Refuses writes, use, and multi-statement unsent — even though the server user can write.
      logged.clear();
      for (var refused : List.of(
          "db.agent_mongo_guard.insertOne({ _id: 1 })",
          "db.orders.updateMany({}, { $set: { paid: false } })",
          "db.orders.deleteOne({ _id: 1 })",
          "db.orders.aggregate([{ $out: 'agent_mongo_guard' }])",
          "db.runCommand({ insert: 'agent_mongo_guard', documents: [{ _id: 1 }] })",
          "use admin",
          "db.orders.findOne(); db.customers.findOne()")) {
        assertInstanceOf(
            AgentQuery.Outcome.Refused.class,
            Journal.recording(logged::add, () -> AgentQuery.run(session, "hoori", refused, 10)),
            "must refuse unsent: " + refused);
      }
      assertTrue(logged.isEmpty(), "refused statements must send nothing: " + logged);

      // Verify zero documents were written.
      var check = assertInstanceOf(
          AgentQuery.Outcome.Rows.class,
          AgentQuery.run(session, "hoori", "db.agent_mongo_guard.countDocuments({})", 10));
      assertEquals(0, check.json().at("/documents/0/count").longValue());
    }
    // Even if given a writable DocumentSession directly, AgentQuery refuses it unsent.
    var rwOpened =
        DocumentConnector.open(server.profile(), TestServer.password(), server.driver(), TIMEOUT);
    try (var writable =
        new DocumentSession(rwOpened.client(), Provider.MONGODB.documents(), false)) {
      assertInstanceOf(
          AgentQuery.Outcome.Refused.class,
          AgentQuery.run(writable, "hoori", "db.orders.findOne()", 10));
      var direct = writable.command("hoori", Document.of("count", "agent_mongo_guard"));
      assertEquals(0L, ((Number) direct.get("n")).longValue());
    }
  }

  private static String singleString(Connection conn, Provider provider, String sql) {
    var rows =
        assertInstanceOf(AgentQuery.Outcome.Rows.class, AgentQuery.run(conn, provider, sql, 10));
    return rows.json().at("/rows/0/0").stringValue();
  }

  private static Connection openAgent(Provider provider, boolean readOnly) throws Exception {
    var server = TestServer.of(provider);
    var profile = readOnly ? server.profile().withReadOnly(true) : server.profile();
    return Connector.openForAgent(profile, TestServer.password(), server.driver(), TIMEOUT)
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
}
