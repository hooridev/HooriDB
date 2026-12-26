package dev.hoori.db.core.dialect;

import static dev.hoori.db.core.TestJdbc.fake;
import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.data.Field;
import dev.hoori.db.core.data.Kind;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;

class PostgreSqlSessionTest {

  private static final SessionDialect SESSION = Provider.POSTGRESQL.dialect().session();
  private static final Field ID = new Field("id", "int4", Kind.INTEGER);
  private static final String SELECT = "SELECT id FROM t";

  @Test
  void onlyASingleNarrowSelectChecksTimeoutsAndGetsALargerFetch() throws SQLException {
    var untouched = fake(Connection.class, (method, _) -> {
      throw new AssertionError(method);
    });
    var sizes = new ArrayList<Integer>();
    var rows = fake(ResultSet.class, (method, args) -> {
      assertEquals("setFetchSize", method);
      sizes.add((int) args[0]);
      return null;
    });
    for (var kind : Kind.values()) {
      if (kind != Kind.INTEGER && kind != Kind.BOOLEAN) {
        // A type's name alone cannot tell a built-in from a user's type.
        SESSION.fetchForDrain(
            untouched, rows, List.of(ID, new Field("other", "int4", kind)), SELECT);
      }
    }
    SESSION.fetchForDrain(untouched, rows, Collections.nCopies(9, ID), SELECT);
    for (var sql : List.of("CALL p()", SELECT + "; SELECT 2", SELECT + " FOR UPDATE")) {
      SESSION.fetchForDrain(untouched, rows, List.of(ID), sql);
    }
    assertEquals(List.of(), sizes);
    SESSION.fetchForDrain(
        unlimited(), rows, List.of(ID, new Field("active", "bool", Kind.BOOLEAN)), SELECT);
    assertEquals(List.of(4096), sizes);
  }

  @Test
  void aDriverMayRefuseTheHint() throws SQLException {
    var rows = fake(ResultSet.class, (method, _) -> {
      assertEquals("setFetchSize", method);
      throw new SQLFeatureNotSupportedException();
    });
    SESSION.fetchForDrain(unlimited(), rows, List.of(ID), SELECT);
  }

  private static Connection unlimited() {
    var setting = fake(ResultSet.class, (method, _) -> switch (method) {
      case "next" -> true;
      case "getString" -> "0";
      default -> null;
    });
    var statement = fake(Statement.class, (method, _) -> switch (method) {
      case "execute", "getMoreResults" -> true;
      case "getResultSet" -> setting;
      default -> null;
    });
    return fake(Connection.class, (method, _) -> switch (method) {
      case "getMetaData" -> fake(DatabaseMetaData.class, (_, _) -> 18);
      case "createStatement" -> statement;
      default -> throw new AssertionError(method);
    });
  }
}
