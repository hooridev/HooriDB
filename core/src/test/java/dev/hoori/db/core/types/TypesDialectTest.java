package dev.hoori.db.core.types;

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.types.ValueType.ArrayOf;
import dev.hoori.db.core.types.ValueType.Basic;
import dev.hoori.db.core.types.ValueType.OneOf;
import dev.hoori.db.core.types.ValueType.Unknown;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** The types each dialect names, as its catalog writes them, without a server. */
class TypesDialectTest {

  private static final PostgreSqlTypes PG =
      (PostgreSqlTypes) Provider.POSTGRESQL.dialect().types();

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "smallint | INTEGER",
        "integer | INTEGER",
        "bigint | BIG_INTEGER",
        "real | FLOAT",
        "double precision | FLOAT",
        "numeric(12,2) | DECIMAL",
        "numeric | DECIMAL",
        "text | TEXT",
        "character varying(255) | TEXT",
        "character(1) | TEXT",
        "\"char\" | TEXT",
        "uuid | TEXT",
        "interval | TEXT",
        "interval(3) | TEXT",
        "interval day to second | TEXT",
        "interval year to month | TEXT",
        "interval second(3) | TEXT",
        "boolean | BOOLEAN",
        "date | DATE",
        "timestamp without time zone | TIMESTAMP",
        "timestamp(3) with time zone | TIMESTAMP",
        "time(6) without time zone | TIME",
        "json | JSON",
        "jsonb | JSON",
        "bytea | BINARY"
      })
  void postgreSqlNamesItsOwnTypes(String type, Basic expected) {
    assertEquals(expected, PG.type(type));
  }

  @Test
  void postgreSqlArraysEnumerationsAndDomainsAreReadThroughTheCatalogsTypes() {
    assertEquals(new ArrayOf(Basic.INTEGER), PG.type("integer[]"));
    assertEquals(new ArrayOf(Basic.TEXT), PG.type("character varying(10)[]"));
    assertEquals(new Unknown("point"), PG.type("point"));
    assertEquals(new ArrayOf(new Unknown("mood")), PG.type("mood[]"));
    Map<String, PostgreSqlTypes.Defined> defined = Map.of(
        "mood", new PostgreSqlTypes.Enumeration("mood", List.of("sad", "ok")),
        "other.\"Mood\"", new PostgreSqlTypes.Enumeration("Mood", List.of("x")),
        "email", new PostgreSqlTypes.Domain("email", "text"),
        "work_email", new PostgreSqlTypes.Domain("work_email", "email"),
        "moods", new PostgreSqlTypes.Domain("moods", "mood[]"),
        "loop", new PostgreSqlTypes.Domain("loop", "loop"));
    var mood = new OneOf("mood", List.of("sad", "ok"));
    assertEquals(mood, PG.type("mood", defined));
    assertEquals(new ArrayOf(mood), PG.type("mood[]", defined));
    assertEquals(new OneOf("Mood", List.of("x")), PG.type("other.\"Mood\"", defined));
    assertEquals(Basic.TEXT, PG.type("email", defined));
    assertEquals(Basic.TEXT, PG.type("work_email", defined));
    assertEquals(new ArrayOf(mood), PG.type("moods", defined));
    assertEquals(new Unknown("loop"), PG.type("loop", defined));
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "MARIADB | int(11) | INTEGER",
        "MYSQL | int | INTEGER",
        "MYSQL | int unsigned | INTEGER",
        "MARIADB | mediumint(8) unsigned zerofill | INTEGER",
        "MYSQL | bigint | BIG_INTEGER",
        "MARIADB | bigint(20) unsigned | BIG_INTEGER",
        "MYSQL | tinyint(1) | BOOLEAN",
        "MYSQL | tinyint(1) unsigned | INTEGER",
        "MYSQL | tinyint | INTEGER",
        "MYSQL | year | INTEGER",
        "MYSQL | float | FLOAT",
        "MYSQL | double | FLOAT",
        "MYSQL | decimal(12,2) | DECIMAL",
        "MYSQL | varchar(255) | TEXT",
        "MARIADB | longtext | TEXT",
        "MYSQL | set('a','b') | TEXT",
        "MARIADB | uuid | TEXT",
        "MYSQL | date | DATE",
        "MYSQL | datetime(3) | TIMESTAMP",
        "MYSQL | timestamp | TIMESTAMP",
        "MYSQL | time | TIME",
        "MYSQL | json | JSON",
        "MYSQL | varbinary(16) | BINARY",
        "MYSQL | bit(1) | BINARY",
        "MYSQL | blob | BINARY"
      })
  void mariaDbAndMySqlNameTheirTypes(Provider provider, String type, Basic expected) {
    assertEquals(expected, provider.dialect().types().type(type));
  }

  @Test
  void anEnumOfMariaDbOrMySqlIsAUnionOfItsValues() {
    var types = Provider.MYSQL.dialect().types();
    assertEquals(
        new OneOf("", List.of("small", "it's", "a,b", "(x)", "", "back\\slash", "line\nnext")),
        types.type("enum('small','it''s','a,b','(x)','','back\\\\slash','line\\nnext')"));
    assertEquals(new Unknown("geometry"), types.type("geometry"));
    assertEquals(new Unknown("point"), Provider.MARIADB.dialect().types().type("point"));
  }
}
