package dev.hoori.db.core.data;

import static dev.hoori.db.core.connection.Provider.POSTGRESQL;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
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
    assertEquals(
        "id,name,total,active\n" + "1,\"Ada, \"\"L\"\"\",19.50,true\n" + "2,O'Brien | Co,,false",
        csv);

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
}
