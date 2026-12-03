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
  void validatesPlainReadsAndRefusesEverythingElse(Provider provider) {
    assertNull(AgentQuery.validate("SELECT 1", provider));
    assertNull(AgentQuery.validate("SELECT * FROM orders WHERE id = 1;", provider));
    assertNull(AgentQuery.validate("WITH cte AS (SELECT 1) SELECT * FROM cte", provider));
    assertNull(AgentQuery.validate("SHOW TABLES", provider));
    assertNull(AgentQuery.validate("VALUES (1, 2)", provider));
    assertNull(AgentQuery.validate("TABLE orders", provider));

    assertNotNull(AgentQuery.validate("", provider));
    assertNotNull(AgentQuery.validate("   -- comment only", provider));
    assertNotNull(AgentQuery.validate("SELECT 1; SELECT 2", provider));
    assertNotNull(AgentQuery.validate("USE shop", provider));
    assertNotNull(AgentQuery.validate("SET work_mem = '1MB'", provider));
    assertNotNull(AgentQuery.validate("BEGIN", provider));
    assertNotNull(AgentQuery.validate("COMMIT", provider));
    assertNotNull(AgentQuery.validate("ROLLBACK", provider));
    assertNotNull(AgentQuery.validate("INSERT INTO t VALUES (1)", provider));
    assertNotNull(AgentQuery.validate("UPDATE t SET a = 1", provider));
    assertNotNull(AgentQuery.validate("DELETE FROM t", provider));
    assertNotNull(AgentQuery.validate("CREATE TABLE t (id int)", provider));
    assertNotNull(AgentQuery.validate("SELECT * INTO copy FROM orders", provider));
    assertNotNull(AgentQuery.validate("EXPLAIN ANALYZE SELECT 1", provider));
    assertNotNull(AgentQuery.validate("CALL proc()", provider));
    assertNotNull(
        AgentQuery.validate("LOAD DATA LOCAL INFILE '/etc/passwd' INTO TABLE t", provider));
  }

  @Test
  void validatesMongoDbReadOnlyShellStatementsAndRefusesWritesUseAndMulti() {
    var mongo = Provider.MONGODB;
    assertNull(AgentQuery.validate("db.orders.find({ paid: true }).limit(5)", mongo));
    assertNull(AgentQuery.validate("db.orders.findOne({ _id: 1 });", mongo));
    assertNull(AgentQuery.validate(
        "db.orders.aggregate([{ $match: { paid: true } }, { $count: 'n' }])", mongo));
    assertNull(AgentQuery.validate("db.orders.countDocuments({})", mongo));
    assertNull(AgentQuery.validate("db.orders.estimatedDocumentCount()", mongo));
    assertNull(AgentQuery.validate("db.orders.distinct('customer')", mongo));
    assertNull(AgentQuery.validate("show dbs", mongo));
    assertNull(AgentQuery.validate("show collections", mongo));
    assertNull(AgentQuery.validate("db.getName()", mongo));
    assertNull(AgentQuery.validate("db.runCommand({ ping: 1 })", mongo));
    assertNull(AgentQuery.validate("db.runCommand({ explain: { find: 'orders' } })", mongo));

    assertNotNull(AgentQuery.validate("", mongo));
    assertNotNull(AgentQuery.validate("   // comment only", mongo));
    assertNotNull(AgentQuery.validate("use admin", mongo));
    assertNotNull(AgentQuery.validate("db.a.find(); db.b.find()", mongo));
    assertNotNull(AgentQuery.validate("db.a.find()\ndb.b.find()", mongo));
    assertNotNull(AgentQuery.validate("db.orders.find({ bad: })", mongo));
    assertNotNull(AgentQuery.validate("db.orders.insertOne({ a: 1 })", mongo));
    assertNotNull(AgentQuery.validate("db.orders.updateMany({}, { $set: { a: 1 } })", mongo));
    assertNotNull(AgentQuery.validate("db.orders.deleteOne({ _id: 1 })", mongo));
    assertNotNull(AgentQuery.validate("db.orders.drop()", mongo));
    assertNotNull(AgentQuery.validate("db.orders.aggregate([{ $out: 'copy' }])", mongo));
    assertNotNull(
        AgentQuery.validate("db.orders.aggregate([{ $merge: { into: 'copy' } }])", mongo));
    assertNotNull(
        AgentQuery.validate("db.runCommand({ createUser: 'a', pwd: 'x', roles: [] })", mongo));
    assertNotNull(AgentQuery.validate(
        "db.runCommand({ explain: { delete: 'orders', deletes: [] } })", mongo));
    assertNotNull(AgentQuery.validate("db.runCommand({ unknownCommand: 1 })", mongo));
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
    assertTrue(added > 50 && added < 100, "expected truncation around ~80 docs, got " + added);
    var sizedOut = sized.finish(Duration.ofMillis(5), false);
    assertTrue(sizedOut.truncated());
    assertEquals(AgentQuery.REASON_RESPONSE_SIZE, sizedOut.truncatedReason());
    var json = MAPPER.writeValueAsString(sizedOut.json());
    var text = MAPPER.writeValueAsString(json);
    int bytes = (json + text).getBytes(StandardCharsets.UTF_8).length;
    assertTrue(bytes <= AgentQuery.MAX_RESPONSE_BYTES, "response exceeded 256 KiB: " + bytes);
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
  void formatsAllValueTypesAndCutsCellsAt1000Chars() {
    var fields = List.of(
        new Field("safe_long", "int8", Kind.INTEGER),
        new Field("unsafe_long", "int8", Kind.INTEGER),
        new Field("unsafe_big", "bigint unsigned", Kind.INTEGER),
        new Field("fit_dec", "numeric", Kind.DECIMAL),
        new Field("exact_dec", "numeric", Kind.DECIMAL),
        new Field("huge_dec", "numeric", Kind.DECIMAL),
        new Field("nan_dbl", "float8", Kind.DECIMAL),
        new Field("flag", "bool", Kind.BOOLEAN),
        new Field("d", "date", Kind.DATE),
        new Field("tm", "time", Kind.TIME),
        new Field("otm", "timetz", Kind.TIME),
        new Field("dt", "timestamp", Kind.DATE_TIME),
        new Field("moment", "timestamptz", Kind.DATE_TIME_ZONED),
        new Field("bin_short", "bytea", Kind.BINARY),
        new Field("bin_long", "bytea", Kind.BINARY),
        new Field("long_text", "text", Kind.TEXT),
        new Field("cut_text", "text", Kind.TEXT),
        new Field("empty_null", "text", Kind.TEXT));

    byte[] bigBytes = new byte[600];
    Arrays.fill(bigBytes, (byte) 0xab);
    String longText = "a".repeat(1_200);

    var builder = new AgentQuery.Builder(100);
    builder.fields(fields);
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
        new Binary(new byte[] {0x01, (byte) 0xff}, 2),
        new Binary(bigBytes, 600),
        longText,
        new Cut("x".repeat(1_024), OptionalLong.of(5000)),
        null)));

    var result = builder.finish(Duration.ofMillis(5), false);
    assertFalse(result.truncated());
    assertTrue(result.cellsTruncated());
    var row = result.json().at("/rows/0");
    assertTrue(row.get(0).isIntegralNumber());
    assertEquals(9_007_199_254_740_991L, row.get(0).longValue());
    assertTrue(row.get(1).isString());
    assertEquals("9007199254740992", row.get(1).stringValue());
    assertTrue(row.get(2).isString());
    assertEquals("18446744073709551615", row.get(2).stringValue());
    assertTrue(row.get(3).isNumber());
    assertEquals(19.99, row.get(3).doubleValue(), 1e-9);
    assertTrue(row.get(4).isString());
    assertEquals("12345678901234567890.123456789", row.get(4).stringValue());
    assertTrue(row.get(5).isString());
    assertEquals("1E+1000000", row.get(5).stringValue());
    assertTrue(row.get(6).isString());
    assertEquals("NaN", row.get(6).stringValue());
    assertTrue(row.get(7).isBoolean());
    assertTrue(row.get(7).booleanValue());
    assertEquals("2026-06-15", row.get(8).stringValue());
    assertEquals("14:30:05", row.get(9).stringValue());
    assertEquals("14:30:05Z", row.get(10).stringValue());
    assertEquals("2026-06-15T14:30:05", row.get(11).stringValue());
    assertEquals("2026-06-15T14:30:05+00:00", row.get(12).stringValue());
    assertEquals("01ff", row.get(13).stringValue());
    assertEquals("ab".repeat(500) + AgentQuery.TRUNCATED_MARKER, row.get(14).stringValue());
    assertEquals("a".repeat(1_000) + AgentQuery.TRUNCATED_MARKER, row.get(15).stringValue());
    assertEquals("x".repeat(1_000) + AgentQuery.TRUNCATED_MARKER, row.get(16).stringValue());
    assertTrue(row.get(17).isNull());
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
    // A third of 256 KiB, as the result goes out as JSON and again as escaped text.
    assertTrue(added > 50 && added < 100, "expected truncation around ~85 rows, got " + added);
    var result = builder.finish(Duration.ofMillis(10), false);
    assertTrue(result.truncated());
    assertEquals(AgentQuery.REASON_RESPONSE_SIZE, result.truncatedReason());
    assertEquals(added, result.rows().size());
    assertEquals(3, result.json().at("/columns").size());
    assertEquals("id", result.json().at("/columns/0/name").stringValue());
    assertEquals("id", result.json().at("/columns/1/name").stringValue());
    // As the tool's result carries it: the JSON once, and once more as a JSON string.
    var json = MAPPER.writeValueAsString(result.json());
    var text = MAPPER.writeValueAsString(json);
    int bytes = (json + text).getBytes(StandardCharsets.UTF_8).length;
    assertTrue(bytes <= AgentQuery.MAX_RESPONSE_BYTES, "response exceeded 256 KiB: " + bytes);
  }
}
