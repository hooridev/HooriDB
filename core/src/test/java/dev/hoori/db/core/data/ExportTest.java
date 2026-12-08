package dev.hoori.db.core.data;

import static dev.hoori.db.core.connection.Provider.MARIADB;
import static dev.hoori.db.core.connection.Provider.MYSQL;
import static dev.hoori.db.core.connection.Provider.POSTGRESQL;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Result export formatting: CSV, JSON, Markdown and SQL INSERT statements. */
class ExportTest {

  private static final List<String> COLS = List.of("id", "name", "total", "active");
  private static final List<List<Object>> ROWS = List.of(
      Arrays.asList(1, "Ada, \"L\"", new BigDecimal("19.50"), true),
      Arrays.asList(2, "O'Brien | Co", null, false));

  @Test
  void formatsCsvJsonMarkdownAndSqlInserts() {
    var csv = Export.csv(COLS, ROWS, Object::toString);
    assertEquals("""
        id,name,total,active
        1,"Ada, ""L\""",19.50,true
        2,O'Brien | Co,,false""", csv);

    var json = Export.json(COLS, ROWS, Object::toString);
    assertTrue(json.contains("\"id\" : 1"));
    assertTrue(json.contains("\"total\" : null"));
    assertTrue(json.contains("\"active\" : true"));

    var md = Export.markdown(COLS, ROWS, Object::toString);
    assertTrue(md.contains("| id | name | total | active |"));
    assertTrue(md.contains("| 2 | O'Brien \\| Co | NULL | false |"));

    var sql = Export.sqlInserts("orders", POSTGRESQL, COLS, ROWS, Object::toString);
    assertEquals("""
        INSERT INTO orders (id, name, total, active) VALUES (1, 'Ada, "L"', 19.50, TRUE);
        INSERT INTO orders (id, name, total, active) VALUES (2, 'O''Brien | Co', NULL, FALSE);""", sql);
  }

  @Test
  void keepsEveryColumnOfOneNameAndRefusesWhatWasReadInPart() {
    var json =
        Export.json(List.of("id", "id", "id_2"), List.of(List.of(1, 2, 3)), Object::toString);
    assertTrue(json.contains("\"id\" : 1"), json);
    assertTrue(json.contains("\"id_3\" : 2"), json);
    assertTrue(json.contains("\"id_2\" : 3"), json);

    var whole = new Binary(new byte[] {(byte) 0xCA, (byte) 0xFE}, 2);
    assertEquals("b\n0xcafe", Export.csv(List.of("b"), List.of(List.of(whole)), Object::toString));
    assertNull(Export.refusal(List.of(List.of(whole)), false));
    assertNotNull(Export.refusal(List.of(List.of(whole)), true));
    var cut = new Cut("abc", java.util.OptionalLong.empty());
    assertNotNull(Export.refusal(List.of(List.of(cut)), false));
  }

  @Test
  void writesBigIntegersAsNumbersAndInfinityAsText() {
    var row =
        List.<List<Object>>of(List.of(new java.math.BigInteger("42"), Double.POSITIVE_INFINITY));
    assertTrue(Export.json(List.of("n", "d"), row, Object::toString).contains("\"n\" : 42"));
    assertEquals(
        "INSERT INTO t (n, d) VALUES (42, 'Infinity');",
        Export.sqlInserts("t", POSTGRESQL, List.of("n", "d"), row, Object::toString));
    // A float that MariaDB and MySQL read as the next float from its shortest text, as itself.
    assertEquals(
        "INSERT INTO t (f) VALUES (7.038530691851209E-26);",
        Export.sqlInserts(
            "t", POSTGRESQL, List.of("f"), List.of(List.of(7.038531E-26f)), Object::toString));
  }

  @Test
  void keepsAMarkdownCellOnOneLineAndRefusesNulInSql() {
    assertTrue(Export.markdown(List.of("t"), List.of(List.of("a\rb")), Object::toString)
        .endsWith("| a b |"));
    assertNotNull(Export.refusal(List.of(List.of("a\0b")), true));
    assertNull(Export.refusal(List.of(List.of("a\0b")), false));
  }

  // A moment as its server reads it back in any session, not as the grid shows it: MariaDB reads
  // no offset in a literal, MySQL none of a whole hour without its minutes.
  @Test
  void writesAMomentAsItsServerReadsItInAnySession() {
    var moment = OffsetDateTime.of(2026, 1, 15, 11, 30, 0, 123_456_000, ZoneOffset.ofHours(1));
    List<List<Object>> row = List.of(List.of(moment));
    var columns = List.of("m");
    java.util.function.Function<Object, String> shown = _ -> "2026-01-15 11:30:00.123456+01";
    assertEquals(
        "INSERT INTO t (m) VALUES ('2026-01-15 10:30:00.123456+00:00');",
        Export.sqlInserts("t", POSTGRESQL, columns, row, shown));
    // MySQL reads the offset as the moment, MariaDB the seconds since 1970 as it.
    assertEquals(
        "INSERT INTO t (m) VALUES ('2026-01-15 10:30:00.123456+00:00');",
        Export.sqlInserts("t", MYSQL, columns, row, shown));
    assertEquals(
        "INSERT INTO t (m) VALUES (FROM_UNIXTIME(1768473000.123456000));",
        Export.sqlInserts("t", MARIADB, columns, row, shown));
    assertEquals(
        "INSERT INTO t (m) VALUES ('2026-01-15 11:30:00.123456+01');",
        Export.sqlInserts("t", null, columns, row, shown));
  }
}
