package dev.hoori.db.core.dialect;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.execution.Failure;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class MySqlFamilyTest {

  private static Failure failure(String message, int code) {
    return MariaDb.INSTANCE
        .errors()
        .failure(Failure.Kind.INVALID, new SQLException(message), message, "42000", code);
  }

  @Test
  void aSyntaxErrorSaysWhereItIs() {
    var failure = failure(
        "(conn=7) You have an error in your SQL syntax; check the manual that corresponds to your"
            + " MariaDB server version for the right syntax to use near 'FROM t\nWHERE' at line 2",
        1064);
    assertEquals("FROM t\nWHERE", failure.near());
    assertEquals(2, failure.line());
    assertEquals(
        "You have an error in your SQL syntax; check the manual that corresponds to your MariaDB"
            + " server version for the right syntax to use near 'FROM t\nWHERE' at line 2",
        failure.message());
  }

  @Test
  void theTextFromThereMayHoldQuotesAndBeEmpty() {
    var quoted = failure("... to use near ''a'' at line 3' at line 1", 1064);
    assertEquals("'a'' at line 3", quoted.near());
    assertEquals(1, quoted.line());
    var empty = failure("... to use near '' at line 4", 1064);
    assertEquals("", empty.near());
    assertEquals(4, empty.line());
  }

  @Test
  void anotherErrorOrMessageSaysNothingOfWhere() {
    for (var failure : new Failure[] {
      failure("... to use near 'x' at line 2", 1146),
      failure("... to use near 'x' at line 2\n", 1064),
      failure("... to use near 'x' at line 1234567890", 1064),
      failure("... near 'x' at line 2", 1064),
      failure("' at line 2 to use near 'x", 1064)
    }) {
      assertEquals("", failure.near(), failure.message());
      assertEquals(0, failure.line(), failure.message());
    }
  }

  @Test
  void restrictIsNoActionOnMysqlFamilyOnly() {
    assertTrue(Provider.MYSQL.dialect().catalog().restrictIsNoAction());
    assertTrue(Provider.MARIADB.dialect().catalog().restrictIsNoAction());
    assertFalse(Provider.POSTGRESQL.dialect().catalog().restrictIsNoAction());
  }

  // Which server each one is refused on: only one that surely is the other, never one not known.
  @Test
  void theOtherServerIsRefusedOnlyWhereSurelyKnown() {
    var mariaDb = Provider.MARIADB.dialect().connecting();
    var mySql = Provider.MYSQL.dialect().connecting();
    ConnectDialect.Ask unasked = sql -> fail("asked " + sql);
    // MariaDB names itself in its version, also behind the prefix that it once sent old clients.
    for (var version : new String[] {"12.3.3-MariaDB-ubu2404", "5.5.5-10.6.12-MariaDB-log"}) {
      assertEquals(Optional.empty(), mariaDb.otherServer(version, unasked), version);
      assertEquals(Optional.of(Provider.MARIADB), mySql.otherServer(version, unasked), version);
    }
    // MySQL and its kin are not refused as MySQL by their version alone.
    for (var version : new String[] {"9.7.4", "8.0.36-28", "8.0.11"}) {
      assertEquals(Optional.empty(), mySql.otherServer(version, unasked), version);
    }
    // MariaDB asks what the server says it is, where its version leaves it open.
    var comments = new LinkedHashMap<String, Optional<Provider>>();
    comments.put("MySQL Community Server - GPL", Optional.of(Provider.MYSQL));
    comments.put("MySQL Enterprise Server - Commercial", Optional.of(Provider.MYSQL));
    // ProxySQL, which reports a version of its own, and what it passes on of MariaDB behind it.
    comments.put("(ProxySQL)", Optional.empty());
    comments.put("mariadb.org binary distribution", Optional.empty());
    comments.put("Percona Server (GPL), Release '28', Revision '47601f19'", Optional.empty());
    comments.put("Source distribution", Optional.empty());
    comments.put("", Optional.empty());
    comments.put(null, Optional.empty());
    comments.forEach((comment, other) -> {
      var asked = new ArrayList<String>();
      assertEquals(
          other,
          mariaDb.otherServer("8.0.11", sql -> {
            asked.add(sql);
            return comment;
          }),
          comment);
      assertEquals(List.of("SELECT @@version_comment"), asked);
    });
    // A server that does not answer it is not known.
    assertEquals(Optional.empty(), mariaDb.otherServer("8.0.11", _ -> {
      throw new SQLException("refused");
    }));
  }
}
