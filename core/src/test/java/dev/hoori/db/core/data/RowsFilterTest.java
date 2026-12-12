package dev.hoori.db.core.data;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.query.QueryException;
import java.time.ZoneId;
import java.util.List;
import org.junit.jupiter.api.Test;

/** SQL emitted by the condition builder, including hand-written WHERE clauses. */
class RowsFilterTest {
  private static final ZoneId BERLIN = ZoneId.of("Europe/Berlin");
  private static final Field ESCAPED = new Field("na\"me", "text", Kind.TEXT);
  private static final Field NAME = new Field("name", "character varying(64)", Kind.TEXT);
  private static final Field ID = new Field("id", "bigint", Kind.INTEGER);
  private static final Field TOTAL = new Field("total", "numeric", Kind.DECIMAL);
  private static final Field PAID = new Field("paid", "boolean", Kind.BOOLEAN);
  private static final Field DUE = new Field("due", "date", Kind.DATE);
  private static final Field AT = new Field("at", "time", Kind.TIME);
  private static final Field LOCAL = new Field("local", "timestamp", Kind.DATE_TIME);
  private static final Field MOMENT =
      new Field("moment", "timestamp with time zone", Kind.DATE_TIME_ZONED);
  private static final Field DOC = new Field("doc", "jsonb", Kind.JSON);
  private static final Field OTHER = new Field("shape", "box", Kind.OTHER);
  private static final Field BIN = new Field("photo", "bytea", Kind.BINARY);

  private static ColumnFilter equal(Field field, String value) {
    return new ColumnFilter(field, new ColumnFilter.Text(ColumnFilter.Match.EQUALS, value));
  }

  @Test
  void postgresEscapesPatternsAndCastsEnums() throws QueryException {
    assertEquals(
        "\"na\"\"me\" ILIKE E'%O''Reilly 50!%!_!!\\\\x%' ESCAPE '!'",
        Rows.where(
            Provider.POSTGRESQL,
            List.of(new ColumnFilter(
                ESCAPED, new ColumnFilter.Text(ColumnFilter.Match.CONTAINS, "O'Reilly 50%_!\\x"))),
            BERLIN));
    assertEquals(
        "\"name\" ILIKE 'Ada!%%' ESCAPE '!'",
        Rows.where(
            Provider.POSTGRESQL,
            List.of(new ColumnFilter(
                NAME, new ColumnFilter.Text(ColumnFilter.Match.STARTS_WITH, "Ada%"))),
            BERLIN));
    assertEquals(
        "LOWER(\"name\") = LOWER('Ada')",
        Rows.where(Provider.POSTGRESQL, List.of(equal(NAME, "Ada")), BERLIN));
    assertEquals(
        "\"name\" ~* '^ada.*$'",
        Rows.where(
            Provider.POSTGRESQL,
            List.of(new ColumnFilter(NAME, new ColumnFilter.Regex("^ada.*$"))),
            BERLIN));
    // An enum, a TEXT of the grid, is text to ILIKE only once cast.
    assertEquals(
        "CAST(\"mood\" AS pg_catalog.text) ILIKE '%ok%' ESCAPE '!'",
        Rows.where(
            Provider.POSTGRESQL,
            List.of(new ColumnFilter(
                new Field("mood", "mood", Kind.TEXT),
                new ColumnFilter.Text(ColumnFilter.Match.CONTAINS, "ok"))),
            BERLIN));
  }

  @Test
  void postgresConvertsTypedValuesInTheChosenZone() throws QueryException {
    assertEquals(
        "\"id\" = 42 AND \"total\" >= '10.50' AND \"total\" <= '99.95'"
            + " AND \"paid\" IN (TRUE) AND \"due\" = '2026-05-14'"
            + " AND \"at\" = '13:45:05' AND \"local\" = '2026-05-14 14:30:00'"
            + " AND \"moment\" = '2026-05-14 12:30:00+00:00'",
        Rows.where(
            Provider.POSTGRESQL,
            List.of(
                equal(ID, "42"),
                new ColumnFilter(TOTAL, new ColumnFilter.Between("10.50", "99.95")),
                new ColumnFilter(PAID, new ColumnFilter.OneOf(List.of("true"))),
                equal(DUE, "2026-05-14"),
                equal(AT, "13:45:05"),
                equal(LOCAL, "2026-05-14 14:30:00"),
                equal(MOMENT, "2026-05-14 14:30:00")),
            BERLIN));
  }

  @Test
  void openBoundsEmptySetsAndNullChecksJoinWithAnd() throws QueryException {
    assertEquals(
        "\"id\" >= 10 AND \"total\" <= '50' AND FALSE AND \"name\" IS NULL AND \"paid\" IS NOT NULL",
        Rows.where(
            Provider.POSTGRESQL,
            List.of(
                new ColumnFilter(ID, new ColumnFilter.Between("10", "")),
                new ColumnFilter(TOTAL, new ColumnFilter.Between("", "50")),
                new ColumnFilter(PAID, new ColumnFilter.OneOf(List.of())),
                new ColumnFilter(NAME, new ColumnFilter.Null(true)),
                new ColumnFilter(PAID, new ColumnFilter.Null(false))),
            BERLIN));
  }

  @Test
  void wrappingBasePreservesPrecedenceAndEndsTrailingComments() throws QueryException {
    var joined = Rows.where(
        Provider.POSTGRESQL,
        "total > 20 OR id = 1",
        List.of(new ColumnFilter(NAME, new ColumnFilter.Text(ColumnFilter.Match.CONTAINS, "ada"))),
        BERLIN);
    assertEquals("(total > 20 OR id = 1) AND \"name\" ILIKE '%ada%' ESCAPE '!'", joined);
    Rows.check(Provider.POSTGRESQL, new Rows.Filter(joined, ""), true);
    var commented = Rows.where(
        Provider.POSTGRESQL,
        "id > 0 -- active rows",
        List.of(new ColumnFilter(NAME, new ColumnFilter.Null(false))),
        BERLIN);
    assertEquals("(id > 0 -- active rows\n) AND \"name\" IS NOT NULL", commented);
    Rows.check(Provider.POSTGRESQL, new Rows.Filter(commented, ""), true);
    assertEquals(
        "(id > 0 --\n) AND `name` IS NOT NULL",
        Rows.where(
            Provider.MYSQL,
            "id > 0 --",
            List.of(new ColumnFilter(NAME, new ColumnFilter.Null(false))),
            BERLIN));
    assertEquals(
        "(note = 'a--b') AND \"name\" IS NOT NULL",
        Rows.where(
            Provider.POSTGRESQL,
            "note = 'a--b'",
            List.of(new ColumnFilter(NAME, new ColumnFilter.Null(false))),
            BERLIN));
  }

  @Test
  void mysqlAndMariaDbCompareTextAsUtf8AndTimesAsSeconds() throws QueryException {
    var tick = new Field("na`me", "varchar(64)", Kind.TEXT);
    for (var provider : List.of(Provider.MYSQL, Provider.MARIADB)) {
      var like = Rows.where(
          provider,
          List.of(new ColumnFilter(
              tick, new ColumnFilter.Text(ColumnFilter.Match.CONTAINS, "50%_!\\x"))),
          BERLIN);
      // A text with a backslash as its UTF-8 bytes, read alike with NO_BACKSLASH_ESCAPES or not.
      assertEquals(
          "LOWER(CONVERT(`na``me` USING utf8mb4)) LIKE LOWER(CONVERT(X'2535302125215f21215c7825'"
              + " USING utf8mb4)) COLLATE utf8mb4_bin ESCAPE '!'",
          like);
      Rows.check(provider, new Rows.Filter(like, ""), true);

      var regex = Rows.where(
          provider, List.of(new ColumnFilter(NAME, new ColumnFilter.Regex("^ada"))), BERLIN);
      assertEquals("CONVERT(`name` USING utf8mb4) REGEXP '(?i)^ada'", regex);
      Rows.check(provider, new Rows.Filter(regex, ""), true);

      // Equals ignores case, Equals exactly does not, both by UTF-8 bytes; a moment as the
      // seconds it stores, as MariaDB reads no offset; a FLOAT with the float the number names.
      var real = new Field("ratio", "float", Kind.DECIMAL);
      var exact = Rows.where(
          provider,
          List.of(
              equal(NAME, "Ada"),
              new ColumnFilter(NAME, new ColumnFilter.Text(ColumnFilter.Match.EXACTLY, "Ada")),
              equal(MOMENT, "2026-05-14 14:30"),
              new ColumnFilter(real, new ColumnFilter.Between("", "0.1"))),
          BERLIN);
      assertEquals(
          "CAST(LOWER(CONVERT(`name` USING utf8mb4)) AS BINARY) = CAST(LOWER(CONVERT('Ada' USING"
              + " utf8mb4)) AS BINARY) AND CAST(CONVERT(`name` USING utf8mb4) AS BINARY) ="
              + " CAST(CONVERT('Ada' USING utf8mb4) AS BINARY) AND UNIX_TIMESTAMP(`moment`) ="
              + " 1778761800.000000000 AND `ratio` <= CAST(0.1 AS FLOAT)",
          exact);
      Rows.check(provider, new Rows.Filter(exact, ""), true);
    }
  }

  @Test
  void postgresComparesTextExactlyAndUsesRealPrecision() throws QueryException {
    var exact = Rows.where(
        Provider.POSTGRESQL,
        List.of(
            new ColumnFilter(NAME, new ColumnFilter.Text(ColumnFilter.Match.EXACTLY, "a\\")),
            equal(new Field("ratio", "real", Kind.DECIMAL), "0.1")),
        BERLIN);
    assertEquals("\"name\" COLLATE pg_catalog.\"C\" = E'a\\\\' AND \"ratio\" = '0.1'", exact);
    Rows.check(Provider.POSTGRESQL, new Rows.Filter(exact, ""), true);
  }

  @Test
  void invalidValuesAndUnsupportedFiltersAreRefused() {
    List<ColumnFilter> bad = List.of(
        new ColumnFilter(ID, new ColumnFilter.Exists(true)),
        equal(ID, "abc"),
        equal(ID, "1.5"),
        new ColumnFilter(TOTAL, new ColumnFilter.Between("abc", "10")),
        new ColumnFilter(PAID, new ColumnFilter.OneOf(List.of("maybe"))),
        equal(DUE, "2026-02-30"),
        equal(AT, "25:00:00"),
        equal(LOCAL, "2026-05-14 10:00:00+02:00"),
        equal(MOMENT, "2026-03-29 02:30:00"),
        new ColumnFilter(ID, new ColumnFilter.Between("", "  ")),
        new ColumnFilter(NAME, new ColumnFilter.Regex("")),
        new ColumnFilter(DOC, new ColumnFilter.Text(ColumnFilter.Match.CONTAINS, "a")),
        new ColumnFilter(BIN, new ColumnFilter.Text(ColumnFilter.Match.CONTAINS, "0x41")),
        equal(OTHER, "a"));
    for (var filter : bad) {
      assertEquals(
          QueryException.Failure.CLAUSE_REFUSED,
          assertThrows(
                  QueryException.class,
                  () -> Rows.where(Provider.POSTGRESQL, List.of(filter), BERLIN))
              .failure(),
          filter.toString());
    }
  }

  @Test
  void invalidBaseIsRefusedBeforeWrapping() {
    var valid = equal(ID, "1");
    for (var badBase : List.of("1=1; DROP TABLE x", "1=1) OR (1=1")) {
      assertEquals(
          QueryException.Failure.CLAUSE_REFUSED,
          assertThrows(
                  QueryException.class,
                  () -> Rows.where(Provider.POSTGRESQL, badBase, List.of(valid), BERLIN))
              .failure(),
          badBase);
    }
  }

  @Test
  void columnKindDeterminesAvailableOperators() {
    assertEquals(
        List.of(
            ColumnFilter.Operator.EQUALS,
            ColumnFilter.Operator.NOT_EQUAL,
            ColumnFilter.Operator.CONTAINS,
            ColumnFilter.Operator.STARTS_WITH,
            ColumnFilter.Operator.IS_NULL,
            ColumnFilter.Operator.IS_NOT_NULL),
        Rows.operators(Provider.POSTGRESQL, NAME));
    assertEquals(
        List.of(
            ColumnFilter.Operator.EQUALS,
            ColumnFilter.Operator.NOT_EQUAL,
            ColumnFilter.Operator.AT_LEAST,
            ColumnFilter.Operator.AT_MOST,
            ColumnFilter.Operator.BETWEEN,
            ColumnFilter.Operator.IS_NULL,
            ColumnFilter.Operator.IS_NOT_NULL),
        Rows.operators(Provider.MYSQL, ID));
    assertEquals(
        List.of(
            ColumnFilter.Operator.EQUALS,
            ColumnFilter.Operator.NOT_EQUAL,
            ColumnFilter.Operator.IS_NULL,
            ColumnFilter.Operator.IS_NOT_NULL),
        Rows.operators(Provider.MARIADB, PAID));
    for (var unsupported : List.of(DOC, BIN, OTHER)) {
      assertEquals(
          List.of(ColumnFilter.Operator.IS_NULL, ColumnFilter.Operator.IS_NOT_NULL),
          Rows.operators(Provider.POSTGRESQL, unsupported));
    }
  }

  @Test
  void nestedGroupsKeepTheirPrecedenceWhenJoinedToABase() throws QueryException {
    var condition = Condition.Group.or(List.of(
        new ColumnFilter(NAME, ColumnFilter.Operator.NOT_EQUAL.spec(List.of("Grace"))),
        Condition.Group.and(List.of(
            new ColumnFilter(ID, ColumnFilter.Operator.AT_LEAST.spec(List.of("10"))),
            new ColumnFilter(PAID, ColumnFilter.Operator.EQUALS.spec(List.of("true")))))));
    var pgWhere = Rows.where(Provider.POSTGRESQL, condition, BERLIN);
    assertEquals(
        "NOT (LOWER(\"name\") = LOWER('Grace')) OR (\"id\" >= 10 AND \"paid\" = TRUE)", pgWhere);
    Rows.check(Provider.POSTGRESQL, new Rows.Filter(pgWhere, ""), true);

    // Joining a top-level OR condition onto hand-written base parenthesizes the OR group.
    var joinedOr = Rows.where(Provider.POSTGRESQL, "id > 0", condition, BERLIN);
    assertEquals(
        "(id > 0) AND (NOT (LOWER(\"name\") = LOWER('Grace')) OR (\"id\" >= 10 AND \"paid\" ="
            + " TRUE))",
        joinedOr);
    Rows.check(Provider.POSTGRESQL, new Rows.Filter(joinedOr, ""), true);
  }

  @Test
  void twoBoundsStayTogetherAndEmptyGroupsDropOut() throws QueryException {
    var rangeOr = Condition.Group.or(List.of(
        new ColumnFilter(ID, ColumnFilter.Operator.BETWEEN.spec(List.of("1", "5"))),
        new ColumnFilter(ID, ColumnFilter.Operator.AT_MOST.spec(List.of("0"))),
        Condition.Group.and(List.of())));
    assertEquals(
        "(\"id\" >= 1 AND \"id\" <= 5) OR \"id\" <= 0",
        Rows.where(Provider.POSTGRESQL, rangeOr, BERLIN));
    assertEquals("", Rows.where(Provider.POSTGRESQL, Condition.Group.or(List.of()), BERLIN));
    assertEquals(
        "id > 0",
        Rows.where(Provider.POSTGRESQL, "id > 0", Condition.Group.and(List.of()), BERLIN));
  }

  @Test
  void mysqlQuotesNestedAndNegatedConditions() throws QueryException {
    var mysqlWhere = Rows.where(
        Provider.MYSQL,
        Condition.Group.and(List.of(
            new ColumnFilter(ID, ColumnFilter.Operator.NOT_EQUAL.spec(List.of("7"))),
            Condition.Group.or(List.of(
                new ColumnFilter(PAID, ColumnFilter.Operator.IS_NULL.spec(List.of())),
                new ColumnFilter(PAID, ColumnFilter.Operator.EQUALS.spec(List.of("false"))))))),
        BERLIN);
    assertEquals("NOT (`id` = 7) AND (`paid` IS NULL OR `paid` = FALSE)", mysqlWhere);
    Rows.check(Provider.MYSQL, new Rows.Filter(mysqlWhere, ""), true);
  }
}
