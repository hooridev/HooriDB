package dev.hoori.db.core.dialect;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class PostgreSqlShortTypeTest {

  private static final CatalogDialect PG = PostgreSql.INSTANCE.catalog();

  @ParameterizedTest
  @CsvSource({
    "character varying, varchar",
    "character varying(255), varchar(255)",
    "character varying[], varchar[]",
    "character varying(20)[], varchar(20)[]",
    "character varying(20)[][], varchar(20)[][]",
    "character, char",
    "character(3), char(3)",
    "character[], char[]",
    "character(3)[], char(3)[]",
    "timestamp with time zone, timestamptz",
    "timestamp(3) with time zone, timestamptz(3)",
    "timestamp with time zone[], timestamptz[]",
    "timestamp(6) with time zone[], timestamptz(6)[]",
    "timestamp without time zone, timestamp",
    "timestamp(3) without time zone, timestamp(3)",
    "timestamp without time zone[], timestamp[]",
    "timestamp(0) without time zone[], timestamp(0)[]",
    "time with time zone, timetz",
    "time(6) with time zone, timetz(6)",
    "time with time zone[], timetz[]",
    "time(2) with time zone[], timetz(2)[]",
    "time without time zone, time",
    "time(6) without time zone, time(6)",
    "time without time zone[], time[]",
    "double precision, float8",
    "double precision[], float8[]",
    "bit varying, varbit",
    "bit varying(8), varbit(8)",
    "bit varying(8)[], varbit(8)[]"
  })
  void postgresqlAliasesShortenEquivalents(String raw, String expected) {
    assertEquals(expected, PG.shortType(raw));
  }

  @ParameterizedTest
  @CsvSource({
    "integer",
    "bigint",
    "smallint",
    "boolean",
    "text",
    "numeric(12,2)",
    "uuid",
    "jsonb",
    "bit(8)",
    "character_set",
    "time_range",
    "my_timestamp with time zone",
    "\"char\""
  })
  void postgresqlLeavesOtherTypesUnchanged(String type) {
    assertEquals(type, PG.shortType(type));
  }

  @Test
  void nullAndEmptyAndOtherDialectsStayUnchanged() {
    assertNull(PG.shortType(null));
    assertEquals("", PG.shortType(""));
    assertEquals(
        "character varying(20)", MySql.INSTANCE.catalog().shortType("character varying(20)"));
    assertEquals(
        "timestamp with time zone",
        MariaDb.INSTANCE.catalog().shortType("timestamp with time zone"));
  }
}
