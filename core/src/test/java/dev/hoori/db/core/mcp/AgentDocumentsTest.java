package dev.hoori.db.core.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.data.Missing;
import dev.hoori.db.core.document.Document;
import dev.hoori.db.core.document.DocumentClient;
import dev.hoori.db.core.document.DocumentRun;
import dev.hoori.db.core.document.DocumentSession;
import dev.hoori.db.core.document.Script;
import dev.hoori.db.core.execution.Failure;
import dev.hoori.db.core.execution.Result;
import dev.hoori.db.core.log.Purpose;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

class AgentDocumentsTest {
  @Test
  void aQueryBuildsOneBoundedGridAcrossPortionsAndClosesTheLastCursor() {
    var first = new ArrayList<Document>();
    first.add(Document.of("value", 1, "value", 2, "nullable", null, "_id", 0));
    for (int i = 1; i < 100; i++) {
      first.add(Document.of("_id", i, "metric" + i, i));
    }
    var sent = new ArrayList<Document>();
    var session = session(true, command -> {
      sent.add(command);
      return switch (command.first()) {
        case "find" -> cursor(42, "firstBatch", first);
        case "getMore" -> cursor(43, "nextBatch", List.of(Document.of("_id", 100, "late", 7)));
        case "killCursors" -> Document.of("ok", 1);
        default -> throw new AssertionError(command);
      };
    });

    var rows = assertInstanceOf(
        AgentQuery.Outcome.Rows.class, AgentQuery.run(session, "hoori", "db.items.find()", 101));
    assertEquals(
        List.of(
            Document.of("find", "items"),
            Document.of("getMore", 42L, "collection", "items", "batchSize", 1),
            Document.of("killCursors", "items", "cursors", List.of(43L))),
        sent);
    assertEquals(AgentQuery.REASON_MAX_ROWS, rows.truncatedReason());
    assertEquals(101, rows.rows().size());
    assertEquals(AgentQuery.MAX_GRID_FIELDS + 1, rows.fields().size());
    assertEquals("(53 more fields not shown)", rows.fields().getLast().name());
    assertEquals(1L, rows.rows().getFirst().get(1));
    assertEquals(2, rows.json().at("/documents/0/value").intValue());
    assertNull(rows.rows().getFirst().get(2));
    assertEquals(Missing.FIELD, rows.rows().getLast().get(2));
    assertEquals(7, rows.json().at("/documents/100/late").intValue());
  }

  @Test
  void loggingAsAnAgentAloneStillGivesTheConsoleItsGrid() {
    var documents = List.of(Document.of("a", 1), Document.of("b", 2));
    var session = session(true, _ -> cursor(0, "firstBatch", documents));
    var statement = Script.Parsed.of("db.items.find()");
    var batches = new ArrayList<List<Document>>();
    var run = AgentDocuments.run(session, "hoori", statement, batches::add);
    assertTrue(run.next(2).results().isEmpty());
    assertEquals(List.of(documents), batches);

    var grid = new DocumentRun(session, "hoori", statement, _ -> {}, Purpose.AGENT);
    var first = (Result.Rows) grid.next(1).results().getFirst();
    var second = (Result.Rows) grid.next(1).results().getFirst();
    assertEquals(List.of(List.of(1L)), first.rows());
    assertEquals(first.fields(), second.fields());
    assertEquals(1, second.from());
    assertEquals(List.of(List.of(Missing.FIELD)), second.rows());
    assertEquals(List.of(documents.getLast()), second.documents());
  }

  @Test
  void anEmptyFindStillReturnsRowsForExecute() {
    var session = session(false, _ -> cursor(0, "firstBatch", List.of()));
    var rows = assertInstanceOf(
        AgentExecute.Outcome.Rows.class, AgentExecute.run(session, "hoori", "db.items.find()"));
    assertTrue(rows.rows().isEmpty());
  }

  @Test
  void aFailedRawWriteCountsUpsertsFromItsWholeReplyEvenWhenItDoesNotFit() {
    var reply = Document.of(
        "n",
        4,
        "nModified",
        2,
        "upserted",
        List.of(Document.of("_id", "a".repeat(1200))),
        "writeErrors",
        List.of(Document.of("code", 11000, "errmsg", "duplicate")));
    var entries = new ArrayList<>(reply.entries());
    for (int i = 0; i < 100; i++) {
      entries.add(new Document.Entry("detail" + i, "x".repeat(1000)));
    }
    var whole = new Document(entries);
    assertFalse(new AgentQuery.DocumentBuilder(1).addDocument(whole));
    var failed = assertInstanceOf(
        AgentExecute.Outcome.Failed.class,
        AgentExecute.run(
            session(false, _ -> whole),
            "hoori",
            "db.runCommand({ update: 'items', updates: [{ q: {}, u: { $set: { a: 1 } },"
                + " multi: true }] })"));
    assertEquals(Failure.Kind.CONSTRAINT, failed.failure().kind());
    assertEquals(3, failed.affectedRows());
  }

  private static Document cursor(long id, String key, List<Document> batch) {
    return Document.of("cursor", Document.of("id", id, "ns", "hoori.items", key, batch));
  }

  private static DocumentSession session(boolean readOnly, Function<Document, Document> reply) {
    var client = new DocumentClient() {
      @Override
      public Document command(String database, Document command) {
        return reply.apply(command);
      }

      @Override
      public void close() {
        // No server.
      }
    };
    return new DocumentSession(client, Provider.MONGODB.documents(), readOnly);
  }
}
