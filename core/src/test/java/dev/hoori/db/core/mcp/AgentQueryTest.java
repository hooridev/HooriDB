package dev.hoori.db.core.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.data.Binary;
import dev.hoori.db.core.data.Cut;
import dev.hoori.db.core.data.Field;
import dev.hoori.db.core.data.Kind;
import dev.hoori.db.core.data.Missing;
import dev.hoori.db.core.document.Bson;
import dev.hoori.db.core.document.Document;
import dev.hoori.db.core.document.Script;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.OffsetTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import tools.jackson.databind.json.JsonMapper;

/** Unit tests of {@link AgentQuery} validation, value JSON rendering, cell cutting, and limits. */
class AgentQueryTest {

  private static final JsonMapper MAPPER = JsonMapper.builder().build();

  @ParameterizedTest
  @EnumSource(
      value = Provider.class,
      names = {"POSTGRESQL", "MARIADB", "MYSQL"})
  void acceptsOnlySinglePlainReads(Provider provider) {
    for (var sql : List.of(
        "SELECT 1",
        "SELECT * FROM orders WHERE id = 1;",
        "WITH cte AS (SELECT 1) SELECT * FROM cte",
        "SHOW TABLES",
        "VALUES (1, 2)",
        "TABLE orders")) {
      assertNull(AgentQuery.validate(sql, provider), sql);
    }
    for (var sql : List.of(
        "",
        "   -- comment only",
        "SELECT 1; SELECT 2",
        "USE shop",
        "SET work_mem = '1MB'",
        "BEGIN",
        "COMMIT",
        "ROLLBACK",
        "INSERT INTO t VALUES (1)",
        "UPDATE t SET a = 1",
        "DELETE FROM t",
        "CREATE TABLE t (id int)",
        "SELECT * INTO copy FROM orders",
        "EXPLAIN ANALYZE SELECT 1",
        "CALL proc()",
        "LOAD DATA LOCAL INFILE '/etc/passwd' INTO TABLE t")) {
      assertNotNull(AgentQuery.validate(sql, provider), sql);
    }
  }

  @Test
  void acceptsOnlySingleReadOnlyShellCommands() {
    var mongo = Provider.MONGODB;
    for (var statement : List.of(
        "db.orders.find({ paid: true }).limit(5)",
        "db.orders.findOne({ _id: 1 });",
        "db.orders.aggregate([{ $match: { paid: true } }, { $count: 'n' }])",
        "db.orders.countDocuments({})",
        "db.orders.estimatedDocumentCount()",
        "db.orders.distinct('customer')",
        "show dbs",
        "show collections",
        "db.getName()",
        "db.runCommand({ ping: 1 })",
        "db.runCommand({ explain: { find: 'orders' } })")) {
      assertNull(AgentQuery.validate(statement, mongo), statement);
    }
    for (var statement : List.of(
        "",
        "   // comment only",
        "use admin",
        "db.a.find(); db.b.find()",
        "db.a.find()\ndb.b.find()",
        "db.orders.find({ bad: })",
        "db.orders.insertOne({ a: 1 })",
        "db.orders.updateMany({}, { $set: { a: 1 } })",
        "db.orders.deleteOne({ _id: 1 })",
        "db.orders.drop()",
        "db.orders.aggregate([{ $out: 'copy' }])",
        "db.orders.aggregate([{ $merge: { into: 'copy' } }])",
        "db.runCommand({ createUser: 'a', pwd: 'x', roles: [] })",
        "db.runCommand({ explain: { delete: 'orders', deletes: [] } })",
        "db.runCommand({ unknownCommand: 1 })")) {
      assertNotNull(AgentQuery.validate(statement, mongo), statement);
    }
  }

  @Test
  void refusesMongoDbSessionControlsAndRawCursorCommandsUnsent() {
    var mongo = Provider.MONGODB;
    // A name written twice is read as JavaScript reads it, its last value in its first place:
    // the command classified is the one sent, and its change of every document is told.
    var twice = Script.Parsed.of("db.runCommand({ delete: 'orders', deletes: [{ q: { a: 1 },"
        + " limit: 1 }], deletes: [{ q: {}, limit: 0 }] })");
    assertEquals(
        List.of("delete", "deletes"),
        twice.request().command().entries().stream().map(Document.Entry::name).toList());
    assertTrue(twice.every().isPresent());

    for (var control : List.of(
        "db.adminCommand({ commitTransaction: 1 })",
        "db.adminCommand({ abortTransaction: 1 })",
        "db.adminCommand({ endSessions: [] })",
        "db.runCommand({ insert: 'orders', documents: [{ a: 1 }], lsid: { id: 1 }, txnNumber: 1,"
            + " startTransaction: true, autocommit: false })")) {
      var refused = AgentExecute.validate(control, mongo, false);
      assertTrue(refused != null && refused.contains("transactions"), control + ": " + refused);
    }
    assertNotNull(
        AgentQuery.validate("db.runCommand({ count: 'orders', lsid: { id: 1 } })", mongo));
    assertNotNull(AgentQuery.validate(
        "db.runCommand({ explain: { count: 'orders', startTransaction: true } })", mongo));

    // A raw command's reply holds its whole first batch and leaves its cursor open.
    for (var raw : List.of(
        "db.runCommand({ find: 'orders', batchSize: 2 })",
        "db.runCommand({ aggregate: 'orders', pipeline: [], cursor: {} })",
        "db.runCommand({ listCollections: 1 })",
        "db.runCommand({ getMore: NumberLong(1), collection: 'orders' })")) {
      var refused = AgentQuery.validate(raw, mongo);
      assertTrue(refused != null && refused.contains("cursor"), raw + ": " + refused);
    }
    var bulk = AgentExecute.validate(
        "db.adminCommand({ bulkWrite: 1, ops: [{ insert: 0, document: { a: 1 } }],"
            + " nsInfo: [{ ns: 'shop.orders' }] })",
        mongo,
        false);
    assertTrue(bulk != null && bulk.contains("bulkWrite"), bulk);
    var watch = AgentQuery.validate("db.orders.aggregate([{ $changeStream: {} }])", mongo);
    assertTrue(watch != null && watch.contains("$changeStream"), watch);
    assertNotNull(AgentExecute.validate(
        "db.runCommand({ aggregate: 'orders', pipeline: [{ $out: 'copy' }], cursor: {} })",
        mongo,
        false));
    assertNull(AgentQuery.validate("db.orders.find().batchSize(2)", mongo));
    assertNull(AgentExecute.validate("db.orders.aggregate([{ $out: 'copy' }])", mongo, false));
  }

  @Test
  void documentBuilderCutsAWholeArrayFieldAsOneCellAndCapsTheGridsFields() {
    var items = new ArrayList<Object>();
    for (int i = 0; i < 300; i++) {
      items.add("abcdef");
    }
    var builder = new AgentQuery.DocumentBuilder(10);
    assertTrue(
        builder.addDocument(Document.of("_id", 1, "list", items, "small", Document.of("a", 1))));
    var outcome = builder.finish(Duration.ZERO, false);
    assertTrue(outcome.cellsTruncated());
    var cell = outcome.json().at("/documents/0/list");
    assertTrue(cell.isString(), cell.toString());
    assertEquals(
        AgentQuery.MAX_CELL_CHARS + AgentQuery.TRUNCATED_MARKER.length(),
        cell.stringValue().length());
    assertTrue(cell.stringValue().endsWith(AgentQuery.TRUNCATED_MARKER));
    assertEquals(1, outcome.json().at("/documents/0/small/a").intValue());
    int list = outcome.fields().stream().map(Field::name).toList().indexOf("list");
    assertTrue(
        String.valueOf(outcome.rows().getFirst().get(list)).endsWith(AgentQuery.TRUNCATED_MARKER));

    // Sparse documents keep the grid's fields few, the last saying how many more there are.
    var sparse = new AgentQuery.DocumentBuilder(100);
    for (int i = 0; i < 60; i++) {
      assertTrue(sparse.addDocument(Document.of("_id", i, "f" + i, i)));
    }
    var wide = sparse.finish(Duration.ZERO, false);
    assertEquals(AgentQuery.MAX_GRID_FIELDS + 1, wide.fields().size());
    assertEquals("(11 more fields not shown)", wide.fields().getLast().name());
    assertTrue(wide.rows().stream().allMatch(r -> r.size() == AgentQuery.MAX_GRID_FIELDS + 1));
    assertEquals(60, wide.json().get("rowCount").intValue());
  }

  @Test
  void documentBuilderFormatsRelaxedExtendedJsonCutsCellsAndEnforcesLimits() {
    byte[] bigBin = new byte[800];
    Arrays.fill(bigBin, (byte) 0x5a);
    String longText = "m".repeat(1_200);
    var doc = Document.of(
        "_id",
        Bson.ObjectId.of("5f1d7a3b9c1e4b2a8d6f0e12"),
        "dec",
        new Bson.Decimal128("19.90"),
        "when",
        Instant.parse("2026-06-15T14:30:05Z"),
        "nan",
        Double.NaN,
        "text",
        longText,
        "bin",
        new Bson.Binary(0, bigBin),
        "nullable",
        null);
    var second = Document.of("_id", Bson.ObjectId.of("5f1d7a3b9c1e4b2a8d6f0e13"), "extra", 42);

    var builder = new AgentQuery.DocumentBuilder(10);
    assertTrue(builder.addDocument(doc));
    assertTrue(builder.addDocument(second));
    var outcome = builder.finish(Duration.ofMillis(7), false);

    assertFalse(outcome.truncated());
    assertTrue(outcome.cellsTruncated());
    assertEquals(2, outcome.json().get("rowCount").intValue());
    var first = outcome.json().at("/documents/0");
    assertEquals("5f1d7a3b9c1e4b2a8d6f0e12", first.at("/_id/$oid").stringValue());
    assertEquals("19.90", first.at("/dec/$numberDecimal").stringValue());
    assertEquals("2026-06-15T14:30:05.000Z", first.at("/when/$date").stringValue());
    assertEquals("NaN", first.at("/nan/$numberDouble").stringValue());
    assertEquals(
        "m".repeat(1_000) + AgentQuery.TRUNCATED_MARKER, first.get("text").stringValue());
    assertEquals(1_000, first.at("/bin/$binary/base64").stringValue().length());
    assertTrue(first.get("nullable").isNull());
    // Second document lacks 'nullable' (absent in JSON, Missing.FIELD in grid row).
    var secondJson = outcome.json().at("/documents/1");
    assertFalse(secondJson.has("nullable"));
    assertEquals(42, secondJson.get("extra").intValue());
    int nullableIdx = outcome.fields().stream().map(Field::name).toList().indexOf("nullable");
    assertNull(outcome.rows().get(0).get(nullableIdx));
    assertEquals(Missing.FIELD, outcome.rows().get(1).get(nullableIdx));

    // 256 KiB response size limit enforced while building.
    var sized = new AgentQuery.DocumentBuilder(AgentQuery.MAX_ROWS_LIMIT);
    String pad = "z".repeat(1_000);
    int added = 0;
    while (added < 1_000 && sized.addDocument(Document.of("_id", added, "pad", pad))) {
      added++;
    }
    assertResponseLimit(sized.finish(Duration.ZERO, false), added);
  }

  @Test
  void dialectsDisableLocalFileLoadingForAgentSessions() {
    assertEquals(
        "false", Provider.MARIADB.dialect().connecting().noLocalFiles().get("allowLocalInfile"));
    assertEquals(
        "false", Provider.MYSQL.dialect().connecting().noLocalFiles().get("allowLoadLocalInfile"));
    assertTrue(Provider.POSTGRESQL.dialect().connecting().noLocalFiles().isEmpty());
  }

  @Test
  void preservesExactNumbersAndEncodesDatesAndSpecialValues() {
    var builder = new AgentQuery.Builder(1);
    assertTrue(builder.addRow(Arrays.asList(
        9_007_199_254_740_991L,
        9_007_199_254_740_992L,
        new BigInteger("18446744073709551615"),
        new BigDecimal("19.99"),
        new BigDecimal("12345678901234567890.123456789"),
        new BigDecimal("1E1000000"),
        Double.NaN,
        Boolean.TRUE,
        LocalDate.of(2026, 6, 15),
        LocalTime.of(14, 30, 5),
        OffsetTime.of(14, 30, 5, 0, ZoneOffset.UTC),
        LocalDateTime.of(2026, 6, 15, 14, 30, 5),
        OffsetDateTime.of(2026, 6, 15, 14, 30, 5, 0, ZoneOffset.UTC),
        null)));

    var result = builder.finish(Duration.ZERO, false);
    assertFalse(result.cellsTruncated());
    var expected = MAPPER.readTree("""
        [9007199254740991, "9007199254740992", "18446744073709551615",
         19.99, "12345678901234567890.123456789", "1E+1000000", "NaN", true,
         "2026-06-15", "14:30:05", "14:30:05Z", "2026-06-15T14:30:05",
         "2026-06-15T14:30:05+00:00", null]
        """);
    assertEquals(
        expected, MAPPER.readTree(MAPPER.writeValueAsBytes(result.json().at("/rows/0"))));
  }

  @Test
  void cutsBinaryAndTextCellsForBothJsonAndGrid() {
    var bytes = new byte[600];
    Arrays.fill(bytes, (byte) 0xab);
    var builder = new AgentQuery.Builder(1);
    assertTrue(builder.addRow(List.of(
        new Binary(new byte[] {0x01, (byte) 0xff}, 2),
        new Binary(bytes, 600),
        "a".repeat(1_200),
        new Cut("x".repeat(1_024), OptionalLong.of(5000)))));
    var result = builder.finish(Duration.ZERO, false);
    assertFalse(result.truncated());
    assertTrue(result.cellsTruncated());
    var json = result.json().at("/rows/0");
    assertEquals("01ff", json.get(0).stringValue());
    assertEquals("ab".repeat(500) + AgentQuery.TRUNCATED_MARKER, json.get(1).stringValue());
    assertEquals("a".repeat(1_000) + AgentQuery.TRUNCATED_MARKER, json.get(2).stringValue());
    assertEquals("x".repeat(1_000) + AgentQuery.TRUNCATED_MARKER, json.get(3).stringValue());
    var grid = result.rows().getFirst();
    assertEquals(new Binary(Arrays.copyOf(bytes, 500), 600), grid.get(1));
    assertEquals(json.get(2).stringValue(), grid.get(2));
    assertEquals(json.get(3).stringValue(), grid.get(3));
  }

  @Test
  void columnsThatAloneExceedTheBudgetAreNotSent() {
    var fields = new java.util.ArrayList<Field>();
    for (int i = 0; i < 1_600; i++) {
      fields.add(new Field("a_rather_long_column_name_number_" + i, "text", Kind.TEXT));
    }
    var builder = new AgentQuery.Builder(10);
    builder.fields(fields);
    assertFalse(builder.addRow(java.util.Collections.nCopies(1_600, "x")));
    var result = builder.finish(Duration.ZERO, false);
    assertEquals(AgentQuery.REASON_TOO_WIDE, result.truncatedReason());
    assertEquals(0, result.json().at("/columns").size());
    var json = MAPPER.writeValueAsString(result.json());
    assertTrue(json.length() < 1_000, json);
  }

  @Test
  void enforces256KiBResponseLimitWhileBuildingAndPreservesDuplicateColumnNames() {
    var fields = List.of(
        new Field("id", "int4", Kind.INTEGER),
        new Field("id", "text", Kind.TEXT), // duplicate column name!
        new Field("payload", "text", Kind.TEXT));
    var builder = new AgentQuery.Builder(AgentQuery.MAX_ROWS_LIMIT);
    builder.fields(fields);
    String chunk = "z".repeat(1_000);
    int added = 0;
    while (added < 1_000 && builder.addRow(List.of((long) added, "row-" + added, chunk))) {
      added++;
    }
    var result = builder.finish(Duration.ZERO, false);
    assertResponseLimit(result, added);
    assertEquals(3, result.json().at("/columns").size());
    assertEquals("id", result.json().at("/columns/0/name").stringValue());
    assertEquals("id", result.json().at("/columns/1/name").stringValue());
  }

  private static void assertResponseLimit(AgentQuery.Outcome.Rows result, int added) {
    assertTrue(result.truncated());
    assertEquals(AgentQuery.REASON_RESPONSE_SIZE, result.truncatedReason());
    assertEquals(added, result.rows().size());
    assertTrue(added > 50 && added < 100, "expected about 80 one-kilobyte rows, got " + added);
    // Each response contains JSON and its escaped text.
    var json = MAPPER.writeValueAsString(result.json());
    var text = MAPPER.writeValueAsString(json);
    int bytes = (json + text).getBytes(StandardCharsets.UTF_8).length;
    assertTrue(bytes <= AgentQuery.MAX_RESPONSE_BYTES, "response exceeded 256 KiB: " + bytes);
  }
}
