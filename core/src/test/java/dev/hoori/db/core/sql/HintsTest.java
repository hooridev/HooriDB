package dev.hoori.db.core.sql;

import static dev.hoori.db.core.connection.Provider.MYSQL;
import static dev.hoori.db.core.connection.Provider.POSTGRESQL;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import org.junit.jupiter.api.Test;

/** SQL inlay hints: INSERT VALUES column names and multi-argument call parameter names. */
class HintsTest {

  @Test
  void labelsInsertValuesAcrossMultipleRows() {
    var sql =
        "INSERT INTO orders (customer_id, status, total) VALUES (42, 'paid', 99.5), (7, 'new', total)";
    var hints = Hints.of(sql, POSTGRESQL, null);
    assertEquals(
        List.of(
            new Hints.Hint(sql.indexOf("42"), "customer_id:"),
            new Hints.Hint(sql.indexOf("'paid'"), "status:"),
            new Hints.Hint(sql.indexOf("99.5"), "total:"),
            new Hints.Hint(sql.indexOf("7"), "customer_id:"),
            new Hints.Hint(sql.indexOf("'new'"), "status:")),
        hints);
  }

  @Test
  void skipsSingleColumnInsert() {
    assertEquals(List.of(), Hints.of("INSERT INTO tags (name) VALUES ('a')", POSTGRESQL, null));
  }

  @Test
  void labelsMultiArgumentBuiltinFunctionsAndSkipsSingleArgumentCalls() {
    var sql =
        "SELECT lower(email), date_trunc('day', created_at), substring(email, 1, 5) FROM users";
    var hints = Hints.of(sql, POSTGRESQL, null);
    assertEquals(
        List.of(
            new Hints.Hint(sql.indexOf("'day'"), "field:"),
            new Hints.Hint(sql.indexOf("created_at"), "source:"),
            new Hints.Hint(sql.indexOf("email", sql.indexOf("substring")), "text:"),
            new Hints.Hint(sql.indexOf("1"), "start:"),
            new Hints.Hint(sql.indexOf("5"), "len:")),
        hints);
  }

  @Test
  void labelsUserDefinedRoutinesByArityAndSkipsDeclarations() {
    var sql = "CREATE FUNCTION add(a int, b int) RETURNS int AS 'SELECT 1'; SELECT add(10, 20)";
    var hints = Hints.of(
        sql,
        POSTGRESQL,
        (name, args) -> name.equals("add") && args == 2 ? List.of("a", "b") : List.of());
    assertEquals(
        List.of(new Hints.Hint(sql.indexOf("10"), "a:"), new Hints.Hint(sql.indexOf("20"), "b:")),
        hints);
  }

  @Test
  void ignoresTablesNamedLikeFunctionsInInsert() {
    var sql = "INSERT INTO replace (a, b) VALUES (1, 2)";
    var hints = Hints.of(sql, MYSQL, null);
    assertEquals(
        List.of(new Hints.Hint(sql.indexOf("1"), "a:"), new Hints.Hint(sql.indexOf("2"), "b:")),
        hints);
  }

  @Test
  void avoidsFalsePositivesOnInsertSelectQualifiedDdlAndNonIdentifierParams() {
    assertEquals(List.of(), Hints.of("INSERT INTO orders (a, b) SELECT 1, 2", POSTGRESQL, null));
    assertEquals(
        List.of(), Hints.of("CREATE TABLE public.replace (a int, b int)", POSTGRESQL, null));
    assertEquals(
        List.of(),
        Hints.of("SELECT date_add(created_at, INTERVAL 1 DAY) FROM orders", MYSQL, null));
  }
}
