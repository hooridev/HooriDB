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
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.OffsetTime;
import java.time.ZoneOffset;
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
  void mongodbRefusedUntilPart5() {
    assertNotNull(AgentQuery.validate("SELECT 1", Provider.MONGODB));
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
