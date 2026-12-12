package dev.hoori.db.core.mcp;

import static dev.hoori.db.core.connection.Provider.MARIADB;
import static dev.hoori.db.core.connection.Provider.MONGODB;
import static dev.hoori.db.core.connection.Provider.POSTGRESQL;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.data.Field;
import dev.hoori.db.core.data.Kind;
import dev.hoori.db.core.document.Bson;
import dev.hoori.db.core.document.Document;
import dev.hoori.db.core.execution.Abandoned;
import dev.hoori.db.core.execution.Failure;
import dev.hoori.db.core.execution.Message;
import dev.hoori.db.core.execution.Portion;
import dev.hoori.db.core.execution.Result;
import dev.hoori.db.core.execution.Status;
import dev.hoori.db.core.execution.Transaction;
import dev.hoori.db.core.log.Purpose;
import dev.hoori.db.core.query.QueryException;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** Unit tests of {@link AgentExecute} validation and result collection. */
class AgentExecuteTest {

  @ParameterizedTest
  @EnumSource(
      value = Provider.class,
      names = {"POSTGRESQL", "MARIADB", "MYSQL"})
  void acceptsSingleSqlStatementsAndSavepointsButRejectsTransactionControl(Provider provider) {
    assertNull(AgentExecute.validate("INSERT INTO t VALUES (1)", provider, false));
    for (var statement : List.of(
        "UPDATE t SET v = 1 WHERE id = 2",
        "DELETE FROM t WHERE id = 3;",
        "SELECT * FROM t",
        "SAVEPOINT s1",
        "ROLLBACK TO SAVEPOINT s1")) {
      assertNull(AgentExecute.validate(statement, provider, true), statement);
    }
    for (var statement : List.of(
        "",
        "   -- only a comment",
        "INSERT INTO t VALUES (1); DELETE FROM t",
        "USE other_db",
        "BEGIN",
        "START TRANSACTION")) {
      assertNotNull(AgentExecute.validate(statement, provider, false), statement);
    }
    for (var statement : List.of("use `other_db`", "COMMIT", "ROLLBACK")) {
      assertNotNull(AgentExecute.validate(statement, provider, true), statement);
    }
  }

  @Test
  void acceptsSingleMongoDbCommandsWithoutSwitchingDatabase() {
    for (var statement : List.of(
        "db.t.insertOne({ a: 1 })",
        "db.t.updateMany({}, { $set: { a: 2 } });",
        "db.t.deleteMany({})",
        "db.t.createIndex({ a: 1 })",
        "db.t.drop()",
        "db.t.aggregate([{ $out: 'copy' }])",
        "db.runCommand({ ping: 1 })")) {
      assertNull(AgentExecute.validate(statement, MONGODB, false), statement);
    }
    for (var statement : List.of(
        "",
        "  // only comment",
        "use admin",
        "db.t.insertOne({}); db.t.drop()",
        "db.t.insertOne({})\ndb.t.drop()",
        "db.t.insertOne({ broken: })")) {
      assertNotNull(AgentExecute.validate(statement, MONGODB, false), statement);
    }
  }

  @Test
  void mariaDbChecksTheStatementInsideSetStatementFor() {
    for (var statement : List.of(
        "SET STATEMENT max_statement_time=1 FOR USE other_db",
        "set statement a=(select 1 for update), b=2 for use other_db")) {
      assertNotNull(AgentExecute.validate(statement, MARIADB, false), statement);
    }
    assertNull(AgentExecute.validate(
        "SET STATEMENT max_statement_time=1 FOR UPDATE t SET v = 1 WHERE id = 2", MARIADB, true));
    assertNull(
        AgentExecute.validate("SET STATEMENT max_statement_time=1 FOR SELECT 1", MARIADB, false));
  }

  @Test
  void postgresAllowsTransactionalDdlAndRefusesTransactionAliases() {
    for (var statement : List.of("END", "ABORT", "PREPARE TRANSACTION 'x'")) {
      assertNotNull(AgentExecute.validate(statement, POSTGRESQL, true), statement);
    }
    for (var statement : List.of("CREATE TABLE t (id int)", "CALL p()")) {
      assertNull(AgentExecute.validate(statement, POSTGRESQL, true), statement);
    }
  }

  @ParameterizedTest
  @EnumSource(
      value = Provider.class,
      names = {"MARIADB", "MYSQL"})
  void rejectsHiddenSessionChangesAndTableLocks(Provider provider) {
    for (var statement : List.of(
        "/*! USE other_db */",
        "XA START 'x'",
        "CALL p()",
        "EXECUTE stmt",
        "LOCK TABLES t WRITE",
        "UNLOCK TABLES")) {
      assertNotNull(AgentExecute.validate(statement, provider, false), statement);
    }
    for (var statement : List.of("SET autocommit = 1", "UNLOCK TABLES")) {
      assertNotNull(AgentExecute.validate(statement, provider, true), statement);
    }
  }

  @ParameterizedTest
  @EnumSource(
      value = Provider.class,
      names = {"MARIADB", "MYSQL"})
  void implicitCommitsAreAllowedOnlyWithoutPendingStatements(Provider provider) {
    // Implicit-commit statements are allowed alone, refused while the transaction holds work.
    for (var ddl : List.of(
        "CREATE TABLE t (id int)",
        "ALTER TABLE t ADD c int",
        "DROP TABLE t",
        "TRUNCATE TABLE t",
        "FLUSH TABLES",
        "INSTALL PLUGIN p SONAME 'p.so'",
        "UNINSTALL PLUGIN p",
        "RESET MASTER",
        "PURGE BINARY LOGS BEFORE '2026-01-01 00:00:00'",
        "START REPLICA",
        "STOP REPLICA",
        "CHANGE REPLICATION SOURCE TO SOURCE_HOST = 'h'")) {
      assertNull(AgentExecute.validate(ddl, provider, false), provider + " alone: " + ddl);
      assertNotNull(AgentExecute.validate(ddl, provider, true), provider + " in tx: " + ddl);
    }

    // Temporary tables do not commit implicitly.
    assertNull(AgentExecute.validate("CREATE TEMPORARY TABLE tmp (id int)", provider, true));
    assertNull(AgentExecute.validate("DROP TEMPORARY TABLE tmp", provider, true));
  }

  @Test
  void collectorBuildsCountAndRowOutcomesWithTransactionState() {
    var countCollector = new AgentExecute.Collector();
    assertNull(countCollector.apply(new Portion(
        List.of(new Result.Count(3)),
        List.of(),
        false,
        Duration.ofMillis(5),
        Transaction.OPEN,
        false)));
    var countOutcome = assertInstanceOf(
        AgentExecute.Outcome.Count.class,
        countCollector.finish(Transaction.OPEN, Duration.ofMillis(5), false));
    assertEquals(3, countOutcome.affectedRows());
    assertEquals(3, countOutcome.json().get("affectedRows").longValue());
    assertEquals("open", countOutcome.json().get("transaction").stringValue());

    var rowCollector = new AgentExecute.Collector();
    var fields = List.of(new Field("id", "integer", Kind.INTEGER, null));
    assertNull(rowCollector.apply(new Portion(
        List.of(new Result.Rows(fields, 0, List.of(List.of(1L), List.of(2L)))),
        List.of(),
        false,
        Duration.ofMillis(7),
        Transaction.OPEN,
        false)));
    var rowsOutcome = assertInstanceOf(
        AgentExecute.Outcome.Rows.class,
        rowCollector.finish(Transaction.OPEN, Duration.ofMillis(7), false));
    assertEquals(2, rowsOutcome.rows().size());
    assertFalse(rowsOutcome.truncated());
    assertEquals("open", rowsOutcome.json().get("transaction").stringValue());
    assertEquals(2, rowsOutcome.json().get("rowCount").intValue());
    assertTrue(rowsOutcome.json().has("columns"));
  }

  @Test
  void aCountWithWarningsSucceedsOnlyIfTheWriteSessionSurvives() throws QueryException {
    var warning = new Message("Data truncated for column 'name' at row 1", "01000", 1265);
    var portion = new Portion(
        List.of(new Result.Count(1)),
        List.of(warning),
        false,
        Duration.ZERO,
        Transaction.OPEN,
        false);
    String sql = "UPDATE t SET name = 'long'";
    var manual = new Status(Transaction.OPEN, false);
    var success =
        AgentSql.execute(new Write(manual, portion, Abandoned.NOTHING), sql, System.nanoTime());
    assertInstanceOf(AgentExecute.Outcome.Count.class, success.outcome());
    assertEquals(List.of(warning), success.messages());

    var lost = new Abandoned(Optional.of(Failure.connectionLost()), List.of());
    var result = AgentSql.execute(new Write(manual, portion, lost), sql, System.nanoTime());
    var failed = assertInstanceOf(AgentExecute.Outcome.Failed.class, result.outcome());
    assertEquals(Failure.Kind.CONNECTION_LOST, failed.failure().kind());
    assertTrue(failed.connectionLost());
  }

  @Test
  void anUnknownAutoCommitStateRefusesTheWrite() throws QueryException {
    var unknown = new Status(Transaction.NONE, null);
    var session =
        new Write(unknown, portion(List.of(new Result.Count(1)), false), Abandoned.NOTHING);
    var result = AgentSql.execute(session, "DELETE FROM t", System.nanoTime());
    var failed = assertInstanceOf(AgentExecute.Outcome.Failed.class, result.outcome());
    assertEquals(AgentExecute.UNVERIFIABLE_AUTOCOMMIT, failed.failure().message());
    assertEquals(Transaction.UNKNOWN, failed.transaction());
  }

  private record Write(Status status, Portion reply, Abandoned close)
      implements AgentSql.Session, AgentSql.Run {
    @Override
    public void manual(boolean manual) {
      throw new AssertionError("Unexpected change to manual mode");
    }

    @Override
    public AgentSql.Run run(String sql, Purpose purpose) {
      return this;
    }

    @Override
    public Portion next(int count) {
      return reply;
    }
  }

  @Test
  void aLossAfterAnotherFailureIsToldAndTheFirstFailureIsReported() {
    var sqlError = Failure.of(Failure.Kind.OTHER, "duplicate key");
    var step = AgentExecute.readAll(
        _ -> portion(List.of(sqlError, Failure.connectionLost()), false),
        new AgentExecute.Collector());
    assertEquals(sqlError, step.failure());
    assertTrue(step.connectionLost());

    var read = new AgentQuery.Builder(1)
        .read(
            _ -> portion(List.of(sqlError, Failure.connectionLost()), false),
            () -> Abandoned.NOTHING);
    assertEquals(sqlError, read.failure());
    assertTrue(read.connectionLost());

    var alone =
        AgentExecute.readAll(_ -> portion(List.of(sqlError), false), new AgentExecute.Collector());
    assertEquals(sqlError, alone.failure());
    assertFalse(alone.connectionLost());

    // A COMMIT's or ROLLBACK's portion is judged the same way: a loss behind its error is told.
    var lost = Failure.connectionLost();
    var ending = portion(List.of(Failure.cancelled(), sqlError, lost), false);
    assertEquals(sqlError, ending.failure());
    assertEquals(lost, ending.connectionLoss());
    assertNull(portion(List.of(sqlError), false).connectionLoss());
  }

  @Test
  void aStreamedWriteIsReadToItsEndBeyondTheLimitsAndALaterFailureIsTold() {
    var fields = List.of(new Field("write_one", "integer", Kind.INTEGER, null));
    var asked = new java.util.concurrent.atomic.AtomicInteger();
    int portions = 12; // 1,200 rows, past the 100 kept
    var collector = new AgentExecute.Collector();
    var step = AgentExecute.readAll(
        count -> {
          int n = asked.incrementAndGet();
          var rows = new java.util.ArrayList<List<Object>>();
          for (int i = 0; i < count; i++) {
            rows.add(List.of((long) i));
          }
          return portion(List.of(new Result.Rows(fields, 0, rows)), n < portions);
        },
        collector);
    assertEquals(portions, asked.get(), "every portion is read");
    assertNull(step.failure());
    var rows = assertInstanceOf(
        AgentExecute.Outcome.Rows.class, collector.finish(Transaction.OPEN, Duration.ZERO, false));
    assertEquals(AgentQuery.DEFAULT_MAX_ROWS, rows.rows().size());
    assertTrue(rows.truncated());

    asked.set(0);
    var late = Failure.of(Failure.Kind.OTHER, "division by zero");
    var failed = AgentExecute.readAll(
        _ -> asked.incrementAndGet() < portions
            ? portion(List.of(new Result.Rows(fields, 0, List.of(List.of(1L)))), true)
            : portion(List.of(late), false),
        new AgentExecute.Collector());
    assertEquals(late, failed.failure());
  }

  @Test
  void documentCollectorBuildsCountsAndRelaxedExtendedJsonWithoutTransaction() {
    var countCollector = new AgentExecute.DocumentCollector();
    assertNull(countCollector.apply(new Portion(
        List.of(new Result.Count(4)),
        List.of(),
        false,
        Duration.ofMillis(3),
        Transaction.NONE,
        true)));
    var countOutcome = assertInstanceOf(
        AgentExecute.Outcome.Count.class, countCollector.finish(Duration.ofMillis(3), false));
    assertEquals(4, countOutcome.affectedRows());
    assertEquals(4, countOutcome.json().get("affectedRows").longValue());
    assertFalse(countOutcome.json().has("transaction"));

    var doc = Document.of("_id", Bson.ObjectId.of("5f1d7a3b9c1e4b2a8d6f0e12"), "ok", true);
    var rowsCollector = new AgentExecute.DocumentCollector();
    assertNull(rowsCollector.apply(new Portion(
        List.of(new Result.Rows(
            List.of(
                new Field("_id", "objectId", Kind.OTHER), new Field("ok", "bool", Kind.BOOLEAN)),
            0,
            List.of(List.of("ObjectId(\"5f1d7a3b9c1e4b2a8d6f0e12\")", true)),
            List.of(doc))),
        List.of(),
        false,
        Duration.ofMillis(4),
        Transaction.NONE,
        true)));
    var rowsOutcome = assertInstanceOf(
        AgentExecute.Outcome.Rows.class, rowsCollector.finish(Duration.ofMillis(4), false));
    assertEquals(1, rowsOutcome.rows().size());
    assertEquals(
        "5f1d7a3b9c1e4b2a8d6f0e12",
        rowsOutcome.json().at("/documents/0/_id/$oid").stringValue());
    assertFalse(rowsOutcome.json().has("transaction"));
  }

  private static Portion portion(List<Result> results, boolean more) {
    return new Portion(results, List.of(), more, Duration.ZERO, Transaction.OPEN, false);
  }
}
