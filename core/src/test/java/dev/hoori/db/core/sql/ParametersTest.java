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
}
