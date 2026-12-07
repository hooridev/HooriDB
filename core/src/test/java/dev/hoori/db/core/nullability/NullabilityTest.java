package dev.hoori.db.core.nullability;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.hoori.db.core.catalog.Database;
import dev.hoori.db.core.catalog.Schema;
import dev.hoori.db.core.connection.Provider;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class NullabilityTest {

  private static ColumnInfo col(String name) {
    return new ColumnInfo(name, "text", Optional.empty(), false, false, Optional.empty());
  }

  private static Connection unusedConnection() {
    return (Connection) Proxy.newProxyInstance(
        Connection.class.getClassLoader(), new Class<?>[] {Connection.class}, (_, _, _) -> {
          throw new AssertionError("Should not touch connection");
        });
  }

  @Test
  void probeQueryProjectsOnlyLightweightNullnessFlags() {
    var sql = Nullability.probeQuery(
        Provider.POSTGRESQL, "\"public\".\"events\"", List.of(col("payload"), col("note")), 10_000);
    assertEquals(
        "SELECT COUNT(*), COUNT(n0), COUNT(n1) FROM (SELECT CASE WHEN \"payload\" IS NULL THEN"
            + " NULL ELSE 1 END AS n0, CASE WHEN \"note\" IS NULL THEN NULL ELSE 1 END AS n1"
            + " FROM \"public\".\"events\" LIMIT 10000) AS hooridb_probe",
        sql);
  }

  @Test
  void scanQueryCoversAllOpenColumnsInOnePass() {
    var sql =
        Nullability.scanQuery(Provider.MYSQL, "`app`.`orders`", List.of(col("note"), col("code")));
    assertEquals("SELECT COUNT(*), COUNT(`note`), COUNT(`code`) FROM `app`.`orders`", sql);
  }

  @Test
  void mySqlAndMariaDbApplyPerStatementTimeouts() {
    var mysql = MySqlFamilyNullability.mysql();
    assertEquals(
        "SELECT /*+ MAX_EXECUTION_TIME(30000) */ COUNT(*) FROM `t`",
        mysql.applyTimeout("SELECT COUNT(*) FROM `t`", Duration.ofSeconds(30)));

    var mariadb = MySqlFamilyNullability.mariadb();
    assertEquals(
        "SET STATEMENT max_statement_time = 30 FOR SELECT COUNT(*) FROM `t`",
        mariadb.applyTimeout("SELECT COUNT(*) FROM `t`", Duration.ofSeconds(30)));
    assertEquals(
        "SET STATEMENT max_statement_time = 0.250 FOR SELECT COUNT(*) FROM `t`",
        mariadb.applyTimeout("SELECT COUNT(*) FROM `t`", Duration.ofMillis(250)));
  }

  @Test
  void parsesMySqlHistogramTimestamp() {
    assertEquals(
        Optional.of(Instant.parse("2026-04-05T12:34:56.123456Z")),
        MySqlFamilyNullability.parseHistogramTime("2026-04-05 12:34:56.123456"));
    assertTrue(MySqlFamilyNullability.parseHistogramTime(null).isEmpty());
    assertTrue(MySqlFamilyNullability.parseHistogramTime("not a date").isEmpty());
  }

  @Test
  void validatesCheckOptions() {
    var negative = Duration.ofSeconds(-1);
    assertThrows(IllegalArgumentException.class, () -> new CheckOptions(negative, false, 100));
    assertThrows(IllegalArgumentException.class, () -> new CheckOptions(Duration.ZERO, false, -1));
    assertFalse(CheckOptions.DEFAULT.ignoreStatistics());
    assertEquals(10_000, CheckOptions.DEFAULT.probeLimit());
  }

  @Test
  void listRejectsMongoDbAndMismatchedContainers() {
    var conn = unusedConnection();
    var db = new Database("app", false);
    var schema = new Schema(db, "public", false);
    assertThrows(
        IllegalArgumentException.class,
        () -> Nullability.list(conn, Provider.MONGODB, db, Optional.empty()));
    assertThrows(
        IllegalArgumentException.class,
        () -> Nullability.list(conn, Provider.POSTGRESQL, db, Optional.empty()));
    assertThrows(
        IllegalArgumentException.class,
        () -> Nullability.list(conn, Provider.MYSQL, schema, Optional.empty()));
  }
}
