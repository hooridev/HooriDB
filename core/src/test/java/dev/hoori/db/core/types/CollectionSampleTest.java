package dev.hoori.db.core.types;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.hoori.db.core.catalog.Database;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.document.Document;
import dev.hoori.db.core.document.DocumentClient;
import dev.hoori.db.core.document.DocumentException;
import dev.hoori.db.core.document.DocumentSession;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/** A sample read in batches from a made-up server that answers as MongoDB's does. */
class CollectionSampleTest {

  private static final Table ORDERS =
      new Table(new Database("shop", false), "orders", Table.Kind.TABLE);
  private static final Table VIEW = new Table(new Database("shop", false), "paid", Table.Kind.VIEW);

  /** A server of the documents, whose collection holds as many as it says it has. */
  private static final class Server implements DocumentClient {

    final List<Document> documents;
    final long count;
    final boolean samples;
    final List<Document> sent = new ArrayList<>();
    private List<Document> left = List.of();

    Server(long count, boolean samples, List<Document> documents) {
      this.count = count;
      this.samples = samples;
      this.documents = documents;
    }

    @Override
    public Document command(String database, Document command) throws DocumentException {
      sent.add(command);
      return switch (command.first()) {
        case "count" -> {
          if (count < 0) {
            throw DocumentException.server(13, "Unauthorized", "not authorized to count");
          }
          yield Document.of("n", count, "ok", 1);
        }
        case "aggregate" -> {
          if (!samples) {
            throw DocumentException.server(40602, "Location40602", "no $sample here");
          }
          yield cursor("firstBatch", batch(command.get("cursor")));
        }
        case "find" -> {
          long limit = command.get("limit") instanceof Number n ? n.longValue() : Long.MAX_VALUE;
          left = documents.subList(0, (int) Math.min(limit, documents.size()));
          yield cursor("firstBatch", ((Number) command.get("batchSize")).intValue());
        }
        case "getMore" -> cursor("nextBatch", ((Number) command.get("batchSize")).intValue());
        case "killCursors" -> Document.of("ok", 1);
        default -> throw new IllegalStateException(command.first());
      };
    }

    private int batch(Object cursor) {
      left = documents;
      return ((Number) ((Document) cursor).get("batchSize")).intValue();
    }

    private Document cursor(String name, int size) {
      var batch = left.subList(0, Math.min(size, left.size()));
      left = left.subList(batch.size(), left.size());
      long id = left.isEmpty() ? 0 : 7;
      return Document.of(
          "cursor", Document.of("id", id, "ns", "shop.orders", name, List.copyOf(batch)), "ok", 1);
    }

    @Override
    public void close() {
      // Nothing to end.
    }
  }

  private static List<Document> documents(int n) {
    var list = new ArrayList<Document>();
    for (int i = 0; i < n; i++) {
      list.add(i % 2 == 0 ? Document.of("_id", i, "a", "x") : Document.of("_id", i, "b", true));
    }
    return list;
  }

  private static DocumentSession session(Server server) {
    return new DocumentSession(server, Provider.MONGODB.documents(), true);
  }

  @Test
  void aSampleSmallerThanTheCollectionIsReadAtRandomInBatchesAndTheTypesGrow() throws Exception {
    var server = new Server(1_000, true, documents(5));
    var sample = CollectionSample.open(session(server), ORDERS, OptionalLong.of(5), 2);
    assertEquals("aggregate", server.sent.get(1).first());

    var first = sample.next(2);
    assertEquals(2, first.read());
    assertEquals(OptionalLong.of(5), first.of());
    assertFalse(first.done());
    assertEquals(3, first.type().columns().size());
    assertEquals("From a sample of 2 of about 1,000 documents.", first.type().comment());

    sample.next(2);
    var last = sample.next(2);
    assertEquals(5, last.read());
    assertTrue(last.done());
    assertTrue(sample.done());
    assertEquals("From a sample of 5 of about 1,000 documents.", last.type().comment());
    // At its end, the server's cursor was used up: none is left to free.
    assertTrue(server.sent.stream().noneMatch(c -> c.first().equals("killCursors")));
  }

  @Test
  void aSampleThatCoversTheCollectionReadsItInOrderAndSaysHowMany() throws Exception {
    var server = new Server(3, true, documents(3));
    var sample = CollectionSample.open(session(server), ORDERS, OptionalLong.of(100), 500);
    assertEquals("find", server.sent.get(1).first());
    var step = sample.next(500);
    assertTrue(step.done());
    assertEquals(OptionalLong.of(3), step.of());
    assertEquals("From 3 documents.", step.type().comment());
  }

  @Test
  void allDocumentsAreReadWithoutALimit() throws Exception {
    var server = new Server(4, true, documents(4));
    var sample = CollectionSample.open(session(server), ORDERS, OptionalLong.empty(), 3);
    var find = server.sent.get(1);
    assertEquals("find", find.first());
    assertFalse(find.has("limit"));
    assertEquals(OptionalLong.of(4), sample.next(3).of());
    assertEquals(4, sample.next(3).read());
    assertTrue(sample.done());
  }

  @Test
  void aServerThatCannotSampleGivesItsFirstDocuments() throws Exception {
    var server = new Server(1_000, false, documents(10));
    var sample = CollectionSample.open(session(server), ORDERS, OptionalLong.of(4), 10);
    var find = server.sent.get(2);
    assertEquals("find", find.first());
    assertEquals(4L, ((Number) find.get("limit")).longValue());
    var step = sample.next(10);
    assertEquals(4, step.read());
    assertTrue(step.done());
  }

  @Test
  void aViewHasNoEstimateAndIsSampledToTheSizeAsked() throws Exception {
    var server = new Server(0, true, documents(10));
    var sample = CollectionSample.open(session(server), VIEW, OptionalLong.of(4), 2);
    assertEquals("aggregate", server.sent.getFirst().first());
    var step = sample.next(2);
    assertEquals(OptionalLong.of(4), step.of());
    assertEquals("From 2 documents.", step.type().comment());
  }

  @Test
  void aCountTheServerRefusesLeavesTheSampleWithoutAnEstimate() throws Exception {
    var server = new Server(-1, true, documents(4)); // which $sample gives whole here
    var sample = CollectionSample.open(session(server), ORDERS, OptionalLong.of(4), 10);
    assertEquals("aggregate", server.sent.get(1).first());
    var step = sample.next(10);
    assertEquals(4, step.read());
    assertEquals("From 4 documents.", step.type().comment());
  }

  @Test
  void closingASampleNotReadToItsEndFreesTheCursorAndKeepsWhatWasRead() throws Exception {
    var server = new Server(1_000, true, documents(6));
    var sample = CollectionSample.open(session(server), ORDERS, OptionalLong.of(6), 2);
    sample.next(2);
    sample.close();
    assertEquals("killCursors", server.sent.getLast().first());
    var step = sample.step();
    assertTrue(step.done());
    assertEquals(2, step.read());
    assertEquals(OptionalLong.of(2), step.of());
  }
}
