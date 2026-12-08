package dev.hoori.db.app;

import static dev.hoori.db.core.connection.Provider.MYSQL;
import static dev.hoori.db.core.connection.Provider.POSTGRESQL;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rethinkj.ui.TextEdit;
import com.rethinkj.ui.kit.Completion;
import com.rethinkj.ui.kit.Symbol;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Unit tests for call-completion ranges, routine body slicing, and trigger suppression. */
class CompletionUnitsTest {

  @Test
  void callCandidateReplacesWholeWordAvoidsDoubleParensAndHandlesEmptyWord() {
    // Mid-word with arguments: replaces full word and places ')' after it so caret lands inside.
    var mid = Suggestions.callCandidate(
        "count",
        "count",
        "count",
        Symbol.CODE,
        "function",
        0,
        null,
        true,
        "SELECT cou_x",
        10,
        "cou");
    assertEquals("count(", mid.text());
    assertEquals(7, mid.from());
    assertEquals(12, mid.to());
    assertEquals(List.of(new TextEdit(12, 12, ")")), mid.additionalEdits());

    // Mid-word before existing '(': replaces full word without adding parens.
    var beforeParen = Suggestions.callCandidate(
        "count",
        "count",
        "count",
        Symbol.CODE,
        "function",
        0,
        null,
        true,
        "SELECT count(id)",
        10,
        "cou");
    assertEquals("count", beforeParen.text());
    assertEquals(7, beforeParen.from());
    assertEquals(12, beforeParen.to());
    assertEquals(List.of(), beforeParen.additionalEdits());

    // Empty word with arguments: falls back to "count()" without additionalEdits.
    var empty = Suggestions.callCandidate(
        "count", "count", "count", Symbol.CODE, "function", 0, null, true, "SELECT ", 7, "");
    assertEquals("count()", empty.text());
    assertEquals(-1, empty.from());
    assertEquals(List.of(), empty.additionalEdits());

    // Zero-arg mid-word: replaces full word with "now()".
    var zeroMid = Suggestions.callCandidate(
        "now", "now", "now", Symbol.CODE, "function", 0, null, false, "SELECT nowx", 9, "no");
    assertEquals("now()", zeroMid.text());
    assertEquals(7, zeroMid.from());
    assertEquals(11, zeroMid.to());
    assertEquals(List.of(), zeroMid.additionalEdits());
  }

  @Test
  void sqlAssistSlicesDollarQuotedRoutineBodies() {
    var pg = """
        CREATE FUNCTION f() RETURNS int LANGUAGE sql AS $body$
        SELECT 1;
        SELECT o.total FROM orders o;
        $body$""";
    int inSecond = pg.indexOf("o.total") + 2;
    var slice = SqlAssist.slice(pg, POSTGRESQL, inSecond, true);
    assertEquals("SELECT o.total FROM orders o;", slice.text().strip());
    assertTrue(slice.start() <= pg.indexOf("SELECT o.total") && inSecond < slice.end());

    // Outside the dollar-quoted body, the outer statement stays intact.
    var header = SqlAssist.slice(pg, POSTGRESQL, 5, true);
    assertEquals(0, header.start());

    // Unclosed dollar-quoted body while typing still unwraps cleanly.
    var unclosed = "CREATE FUNCTION f() AS $$\nSELECT * FROM orders";
    var openSlice = SqlAssist.slice(unclosed, POSTGRESQL, unclosed.length(), true);
    assertEquals("SELECT * FROM orders", openSlice.text().strip());

    // MySQL does not use dollar quotes.
    var mysql = "CREATE FUNCTION f() RETURNS INT BEGIN SELECT 1; END";
    var mySlice = SqlAssist.slice(mysql, MYSQL, mysql.indexOf("SELECT") + 2, true);
    assertEquals(0, mySlice.start());
  }

  @Test
  void suppressTriggerBlocksSingleColonAndAllowsDoubleColonAndDot() {
    assertTrue(SqlAssist.suppressTrigger(
        new Completion.Context("SELECT :", 8, 8, 8, Completion.Trigger.OPEN_AFTER, ":")));
    assertFalse(SqlAssist.suppressTrigger(
        new Completion.Context("SELECT id::", 11, 11, 11, Completion.Trigger.OPEN_AFTER, ":")));
    assertFalse(SqlAssist.suppressTrigger(
        new Completion.Context("SELECT o.", 9, 9, 9, Completion.Trigger.OPEN_AFTER, ".")));
    assertFalse(SqlAssist.suppressTrigger(
        new Completion.Context("SELECT :", 8, 8, 8, Completion.Trigger.INVOKED, ":")));
  }

  @Test
  void shellFieldNamesAreEscapedForTheirQuote() {
    assertEquals("customer\\'s", ShellCompletion.escaped("customer's", '\''));
    assertEquals("customer's", ShellCompletion.escaped("customer's", '"'));
    assertEquals("a\\\\b\\\"c", ShellCompletion.escaped("a\\b\"c", '"'));
  }

  @Test
  void aShellCollectionIsFoundByItsNameAtTheOffset() {
    var text = "db.orders.find({ a: 'db.x' }); db.getCollection('a.b').count(); db.stats()";
    assertEquals("orders", ShellCompletion.collectionAt(text, text.indexOf("orders")));
    assertNull(ShellCompletion.collectionAt(text, text.indexOf("find")));
    assertNull(ShellCompletion.collectionAt(text, text.indexOf("db.x") + 3));
    assertEquals("a.b", ShellCompletion.collectionAt(text, text.indexOf("'a.b'")));
    // A method of db is no collection, even where one has its name.
    assertNull(ShellCompletion.collectionAt(text, text.indexOf("stats")));
  }
}
