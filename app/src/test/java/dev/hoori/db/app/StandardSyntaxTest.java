package dev.hoori.db.app;

import static dev.hoori.db.app.ShellSyntaxTest.CODE;
import static dev.hoori.db.app.ShellSyntaxTest.colored;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import org.junit.jupiter.api.Test;

/** The colors of a workspace query's SQL before it has a target, by the standard's rules alone. */
class StandardSyntaxTest {

  private static final StandardSyntax SYNTAX = new StandardSyntax(CODE);

  @Test
  void h2HighlightsItsKeywordsFunctionsDollarStringsAndNestedComments() {
    var syntax = new StandardSyntax(CODE, dev.hoori.db.core.connection.Provider.H2);
    assertEquals(
        List.of(
            "keyword CREATE",
            "keyword ALIAS",
            "keyword AS",
            "string $$int f() {",
            "string return 1; }$$",
            "operator ;",
            "comment // SELECT",
            "comment /* one /*",
            "comment two */ MERGE */",
            "keyword MERGE",
            "keyword INTO",
            "keyword KEY",
            "keyword UUID",
            "keyword RANDOM_UUID",
            "operator (",
            "operator )",
            "number 0xff",
            "string X'AB'",
            "number ?1",
            "number $2"),
        colored(
            syntax,
            "CREATE ALIAS f AS $$int f() {",
            "return 1; }$$; // SELECT",
            "/* one /*",
            "two */ MERGE */ MERGE INTO `SELECT` KEY UUID RANDOM_UUID() 0xff X'AB' ?1 $2"));
  }

  @Test
  void sqliteKnowsPragmasQuotedNamesBlobsAndParameters() {
    var provider = dev.hoori.db.core.connection.Provider.SQLITE;
    var syntax = new StandardSyntax(CODE, provider.dialect().syntax());
    assertEquals(
        List.of(
            "keyword PRAGMA",
            "keyword RETURNING",
            "keyword SELECT",
            "string X'ff'",
            "number 0x10",
            "number :a",
            "number @b",
            "number $c",
            "number ?7",
            "number :a$b",
            "number $a::b(suffix)",
            "number @n::x(a;?b)",
            "comment --tail"),
        colored(
            syntax,
            "PRAGMA [SELECT",
            "FROM] `WHERE` RETURNING SELECT X'ff' 0x10 :a @b $c ?7 :a$b $a::b(suffix) @n::x(a;?b) --tail"));
  }

  @Test
  void wordsStringsNumbersAndComments() {
    assertEquals(
        List.of(
            "keyword SELECT",
            "string 'it''s'",
            "operator ,",
            "number 1.5e3",
            "keyword FROM",
            "comment -- the best"),
        colored(SYNTAX, "SELECT 'it''s', 1.5e3 FROM \"order\" -- the best"));
  }

  @Test
  void theStandardsWordsAlsoWhereAServerTakesThemAsNames() {
    assertEquals(
        List.of(
            "keyword CASE",
            "keyword WHEN",
            "keyword THEN",
            "number 1",
            "keyword END",
            "keyword OVER",
            "operator (",
            "operator )"),
        colored(SYNTAX, "CASE WHEN x THEN 1 END OVER ()"));
  }

  @Test
  void dollarQuotesBackticksAndHashesAreNotTheStandards() {
    // As the neutral splitter reads it: two statements, and no string.
    assertEquals(
        List.of("keyword SELECT", "operator ;", "operator #"), colored(SYNTAX, "SELECT $$a;b$$ #"));
  }

  @Test
  void stringsAndBlockCommentsGoOnOverLines() {
    assertEquals(
        List.of("string 'a", "string ''b'", "comment /* c", "comment d */", "keyword SELECT"),
        colored(SYNTAX, "'a", "''b' /* c", "d */ SELECT"));
  }
}
