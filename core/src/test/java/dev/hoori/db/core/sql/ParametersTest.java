package dev.hoori.db.core.sql;

import static dev.hoori.db.core.connection.Provider.MARIADB;
import static dev.hoori.db.core.connection.Provider.MYSQL;
import static dev.hoori.db.core.connection.Provider.POSTGRESQL;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.Map;
import java.util.Set;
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

  private static final Quoting NO_ESCAPES = new Quoting(false, false);

  @Test
  void findsParametersAfterANameInBracketsWhereTheSessionQuotesSo() {
    var sql = "SELECT [O'Brien], :p";
    assertEquals(sql, Parameters.bind(sql, MARIADB, Map.of("p", "1")));
    assertEquals(
        "SELECT [O'Brien], 1",
        Parameters.bind(sql, MARIADB, Map.of("p", "1"), new Quoting(true, true)));
  }

  @Test
  void namesParametersAsTheSessionReadsTheText() {
    var sql = "SELECT [O'Brien], :p";
    assertEquals(List.of(), Parameters.names(sql, MARIADB));
    assertEquals(List.of("p"), Parameters.names(sql, MARIADB, new Quoting(true, true)));
  }

  @Test
  void writesABackslashAsTheSessionReadsIt() {
    // As after SET sql_mode = 'NO_BACKSLASH_ESCAPES', where a literal may end in one.
    assertEquals(
        "SELECT 'C:\\tmp'",
        Parameters.bind("SELECT :p", MYSQL, Map.of("p", "C:\\tmp"), NO_ESCAPES));
    assertEquals(
        "SELECT 'C:\\'", Parameters.bind("SELECT :p", MYSQL, Map.of("p", "'C:\\'"), NO_ESCAPES));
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
  void aParameterThatMayGiveAPasswordIsSecret() {
    assertEquals(Set.of("p"), Parameters.secret("ALTER ROLE :who PASSWORD :p", POSTGRESQL));
    assertEquals(Set.of("p"), Parameters.secret("ALTER USER :who IDENTIFIED BY :p", MYSQL));
    assertEquals(Set.of("password"), Parameters.secret("SELECT :password", POSTGRESQL));
    assertEquals(
        Set.of("p"),
        Parameters.secret(
            "CREATE USER MAPPING FOR app SERVER s OPTIONS (\"password\" :p)", POSTGRESQL));
    assertEquals(Set.of(), Parameters.secret("SELECT * FROM t WHERE id = :id", POSTGRESQL));
    // Where the dialect knows no word a password follows, none is.
    assertEquals(Set.of(), Parameters.secret("ALTER ROLE r PASSWORD :p", null));
  }

  @Test
  void anOffsetOfTheBoundTextIsFoundInTheTextItWasBoundFrom() {
    var sql = "SELECT * FROM t WHERE a = :a AND b = :bb";
    var values = Map.of("a", "it's", "bb", "7");
    var bound = Parameters.bind(sql, POSTGRESQL, values);
    assertEquals("SELECT * FROM t WHERE a = 'it''s' AND b = 7", bound);
    int and = bound.indexOf("AND");
    assertEquals(
        sql.indexOf("AND"), Parameters.unbound(sql, POSTGRESQL, values, NO_ESCAPES, and, false));
    // Within a value, its parameter: from the start of its name to its end.
    int quote = bound.indexOf('\'');
    assertEquals(
        sql.indexOf(":a"),
        Parameters.unbound(sql, POSTGRESQL, values, NO_ESCAPES, quote + 2, false));
    assertEquals(
        sql.indexOf(":a") + 2,
        Parameters.unbound(sql, POSTGRESQL, values, NO_ESCAPES, quote + 2, true));
    assertEquals(
        sql.length(),
        Parameters.unbound(sql, POSTGRESQL, values, NO_ESCAPES, bound.length(), true));
    assertEquals(0, Parameters.unbound(sql, POSTGRESQL, values, NO_ESCAPES, 0, false));
  }

  @Test
  void leavesArraySlicesAlone() {
    assertEquals(List.of(), Parameters.names("SELECT vals[:upper] FROM t", POSTGRESQL));
    assertEquals(List.of(), Parameters.names("SELECT vals[ :upper] FROM t", POSTGRESQL));
    assertEquals(
        List.of("first", "second"), Parameters.names("SELECT ARRAY[ :first, :second]", POSTGRESQL));
    // After a lower bound too, past a comment, but a name after an operator or a keyword in a
    // subscript, in a constructor, or outside brackets, is one.
    assertEquals(
        List.of(),
        Parameters.names(
            "SELECT vals[1 :upper], m[1][(2) :n], v[1 /* lower */ :u], v[$$1$$ :u] FROM t",
            POSTGRESQL));
    assertEquals(List.of("lo"), Parameters.names("SELECT vals[${lo} :upper] FROM t", POSTGRESQL));
    assertEquals(
        List.of("i", "flag", "n"),
        Parameters.names(
            "SELECT vals[1 + -- add\n :i], vals[CASE WHEN :flag THEN 1 ELSE 2 END] FROM t"
                + " WHERE x[1] = 2 LIMIT :n",
            POSTGRESQL));
    assertEquals(
        List.of("a", "b", "c"),
        Parameters.names(
            "SELECT ARRAY[[CASE WHEN :a THEN 1 END]], ARRAY /* d */ [ :b], ARRAY[[ :c]]",
            POSTGRESQL));
  }
}
