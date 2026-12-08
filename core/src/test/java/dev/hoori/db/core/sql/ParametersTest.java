package dev.hoori.db.core.sql;

import static dev.hoori.db.core.connection.Provider.MYSQL;
import static dev.hoori.db.core.connection.Provider.POSTGRESQL;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Named SQL parameters: extraction, cast ignoring and literal binding. */
class ParametersTest {

  @Test
  void findsColonAndBraceParametersWhileIgnoringCastsStringsAndComments() {
    var sql = """
        -- :ignored_comment
        SELECT id::text, total::numeric(10,2), ':ignored_string'
        FROM orders
        WHERE customer_id = :customer_id
          AND status = ${status}
          AND total > :min_total
          AND customer_id = :customer_id""";
    assertEquals(List.of("customer_id", "status", "min_total"), Parameters.names(sql, POSTGRESQL));
  }

  @Test
  void bindsNumbersBooleansNullAndQuotedStringsSafely() {
    var sql = "SELECT * FROM orders WHERE customer_id = :cid AND status = :status"
        + " AND active = :active AND note = :note";
    var bound = Parameters.bind(
        sql,
        POSTGRESQL,
        Map.of("cid", "42", "status", "O'Brien", "active", "true", "note", "null"));
    assertEquals(
        "SELECT * FROM orders WHERE customer_id = 42 AND status = 'O''Brien'"
            + " AND active = TRUE AND note = NULL",
        bound);

    // MySQL escapes backslashes in string literals.
    assertEquals("SELECT 'a\\\\b'", Parameters.bind("SELECT :path", MYSQL, Map.of("path", "a\\b")));
  }

  @Test
  void keepsSignedNumbersAndQuotedTextFromChangingTheStatement() {
    assertEquals(
        "SELECT 100-(-3)", Parameters.bind("SELECT 100-:n", POSTGRESQL, Map.of("n", "-3")));
    assertEquals(
        "SELECT 'it''s'", Parameters.bind("SELECT :t", POSTGRESQL, Map.of("t", "'it''s'")));
    // Two literals are text to quote, not one to keep.
    assertEquals(
        "SELECT '''a'' OR ''1''=''1'''",
        Parameters.bind("SELECT :t", POSTGRESQL, Map.of("t", "'a' OR '1'='1'")));
  }

  @Test
  void leavesArraySlicesAlone() {
    assertEquals(List.of(), Parameters.names("SELECT vals[:upper] FROM t", POSTGRESQL));
    assertEquals(List.of(), Parameters.names("SELECT vals[ :upper] FROM t", POSTGRESQL));
    assertEquals(
        List.of("first", "second"), Parameters.names("SELECT ARRAY[ :first, :second]", POSTGRESQL));
    // After a lower bound too, but a name after an operator in a subscript, or outside one, is one.
    assertEquals(
        List.of(),
        Parameters.names("SELECT vals[1 :upper], vals[lo :hi], m[1][(2) :n] FROM t", POSTGRESQL));
    assertEquals(
        List.of("i", "n"),
        Parameters.names("SELECT vals[1 + :i] FROM t WHERE x[1] = 2 LIMIT :n", POSTGRESQL));
  }
}
