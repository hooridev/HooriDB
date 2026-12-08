package dev.hoori.db.core.document;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.hoori.db.core.catalog.CatalogException;
import dev.hoori.db.core.catalog.Database;
import dev.hoori.db.core.catalog.Index;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.data.Field;
import dev.hoori.db.core.data.Kind;
import dev.hoori.db.core.log.Journal;
import dev.hoori.db.core.log.Purpose;
import dev.hoori.db.core.log.Sent;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Index mapping and error handling of {@link DocumentSession} without a server. */
class DocumentSessionTest {

  private static final Database HOORI = new Database("hoori", false);
  private static final Table ORDERS = new Table(HOORI, "orders", Table.Kind.TABLE);
  private static final Table VIEW = new Table(HOORI, "paid_orders", Table.Kind.VIEW);

  @Test
  void aNameADocumentRepeatsIsSampledOnceAsItsFirst() {
    var table = new Table(new Database("hoori", false), "items", Table.Kind.TABLE);
    var repeated = new Document(List.of(
        new Document.Entry("_id", 1),
        new Document.Entry("score", 42),
        new Document.Entry("score", "legacy"),
        new Document.Entry(
            "a", new Document(List.of(new Document.Entry("b", 1), new Document.Entry("b", "x")))),
        new Document.Entry("a", 5)));
    var first = Document.of("_id", 1, "score", 42, "a", Document.of("b", 1));
    var other = Document.of("_id", 2);
    assertEquals(
        DocumentSession.fields(table, List.of(first, other)),
        DocumentSession.fields(table, List.of(repeated, other)));
    assertEquals(
        DocumentSession.paths(List.of(first, other)),
        DocumentSession.paths(List.of(repeated, other)));
  }

  @Test
  void mapsIndexKeysTextWeightsDetailsAndOrder() {
    var docs = List.of(
        Document.of(
            "name",
            "z_compound",
            "key",
            Document.of(
                "customer", 2.0, "createdAt", -0.5, "location", "2dsphere", "shard", "hashed")),
        Document.of(
            "name", "email_uidx", "key", Document.of("email", 1), "unique", true, "sparse", true),
        Document.of(
            "name",
            "expire_ttl",
            "key",
            Document.of("expireAt", 1),
            "expireAfterSeconds",
            0,
            "partialFilterExpression",
            Document.of("active", true),
            "sparse",
            false),
        Document.of(
            "name",
            "full_detail",
            "key",
            Document.of("ts", 1),
            "expireAfterSeconds",
            3600L,
            "partialFilterExpression",
            Document.of("kind", "log"),
            "sparse",
            true),
        Document.of(
            "name",
            "search_text",
            "key",
            Document.of("tenant", 1, "_fts", "text", "_ftsx", 1, "createdAt", -1),
            "weights",
            Document.of("title", 10, "body", 5)),
        Document.of(
            "name",
            "plain_empty_partial",
            "key",
            Document.of("a", 1),
            "partialFilterExpression",
            Document.EMPTY),
        Document.of("name", "_id_", "key", Document.of("_id", 1)));

    assertEquals(
        List.of(
            new Index("_id_", ORDERS, List.of("_id: 1"), true, true, ""),
            new Index("email_uidx", ORDERS, List.of("email: 1"), true, false, "sparse"),
            new Index(
                "expire_ttl", ORDERS, List.of("expireAt: 1"), false, false, "TTL 0 s · partial"),
            new Index(
                "full_detail",
                ORDERS,
                List.of("ts: 1"),
                false,
                false,
                "TTL 3600 s · partial · sparse"),
            new Index("plain_empty_partial", ORDERS, List.of("a: 1"), false, false, "partial"),
            new Index(
                "search_text",
                ORDERS,
                List.of("tenant: 1", "title: text", "body: text", "createdAt: -1"),
                false,
                false,
                ""),
            new Index(
                "z_compound",
                ORDERS,
                List.of("customer: 1", "createdAt: -1", "location: 2dsphere", "shard: hashed"),
                false,
                false,
                "")),
        DocumentSession.indexes(ORDERS, docs));
  }

  @Test
  void viewReturnsEmptyWithoutSendingAndMissingCollectionReturnsEmpty() throws Exception {
    var sent = new ArrayList<Document>();
    var client = new DocumentClient() {
      @Override
      public Document command(String database, Document command) throws DocumentException {
        sent.add(command);
        throw DocumentException.server(
            DocumentException.NAMESPACE_NOT_FOUND, "NamespaceNotFound", "ns does not exist");
      }

      @Override
      public void close() {
        // A made-up client holds nothing to release.
      }
    };
    try (var session = new DocumentSession(client, Provider.MONGODB.documents(), true)) {
      assertEquals(List.of(), session.indexes(VIEW));
      assertTrue(sent.isEmpty(), sent.toString());

      assertEquals(List.of(), session.indexes(ORDERS));
      assertEquals(1, sent.size());
      assertEquals(Document.of("listIndexes", "orders", "cursor", Document.EMPTY), sent.getFirst());
    }
  }

  @Test
  void unauthorizedMapsToAccessDeniedAndReadOnlyCursorLogsUnderCatalog() throws Exception {
    var unauthorized = new DocumentClient() {
      @Override
      public Document command(String database, Document command) throws DocumentException {
        throw DocumentException.server(
            DocumentException.UNAUTHORIZED, "Unauthorized", "not authorized");
      }

      @Override
      public void close() {
        // A made-up client holds nothing to release.
      }
    };
    try (var session = new DocumentSession(unauthorized, Provider.MONGODB.documents(), true)) {
      var error = assertThrows(CatalogException.class, () -> session.indexes(ORDERS));
      assertEquals(CatalogException.Failure.ACCESS_DENIED, error.failure());
    }

    var paged = new DocumentClient() {
      @Override
      public Document command(String database, Document command) {
        if (command.has("listIndexes")) {
          return Document.of(
              "ok",
              1,
              "cursor",
              Document.of(
                  "id",
                  42L,
                  "ns",
                  "hoori.orders",
                  "firstBatch",
                  Document.array(
                      Document.of("name", "customer_1", "key", Document.of("customer", 1)))));
        }
        return Document.of(
            "ok",
            1,
            "cursor",
            Document.of(
                "id",
                0L,
                "ns",
                "hoori.orders",
                "nextBatch",
                Document.array(Document.of("name", "_id_", "key", Document.of("_id", 1)))));
      }

      @Override
      public void close() {
        // A made-up client holds nothing to release.
      }
    };
    var logged = new ArrayList<Sent>();
    try (var session = new DocumentSession(paged, Provider.MONGODB.documents(), true)) {
      var indexes = Journal.recording(logged::add, () -> session.indexes(ORDERS));
      assertEquals(
          List.of(
              new Index("_id_", ORDERS, List.of("_id: 1"), true, true, ""),
              new Index("customer_1", ORDERS, List.of("customer: 1"), false, false, "")),
          indexes);
    }
    assertEquals(2, logged.size());
    assertTrue(logged.stream().allMatch(s -> s.purpose() == Purpose.CATALOG), logged.toString());
  }

  @Test
  void aCursorReadsOnAcrossBatchesAndStopsAtAnEmptyOneWhileTheServerHasMore() throws Exception {
    // Each getMore answers with the next of these, the last of which ends the cursor.
    var batches = new ArrayDeque<>(List.of(
        List.of(3, 4), List.<Integer>of(), List.of(5, 6))); // 3 and 4 in one: 4 waits behind
    var asked = new ArrayList<Object>();
    var client = new DocumentClient() {
      @Override
      public Document command(String database, Document command) {
        asked.add(command.get("batchSize"));
        var batch = batches.removeFirst();
        return Document.of(
            "ok",
            1,
            "cursor",
            Document.of(
                "id",
                batches.isEmpty() ? 0L : 42L,
                "ns",
                "hoori.orders",
                "nextBatch",
                Document.array(batch.stream().map(n -> Document.of("n", n)).toList())));
      }

      @Override
      public void close() {
        // A made-up client holds nothing to release.
      }
    };
    var reply = Document.of(
        "ok",
        1,
        "cursor",
        Document.of(
            "id",
            42L,
            "ns",
            "hoori.orders",
            "firstBatch",
            Document.array(Document.of("n", 1), Document.of("n", 2))));
    try (var session = new DocumentSession(client, Provider.MONGODB.documents(), true)) {
      var cursor = session.cursor("hoori", reply);
      assertEquals(numbers(1, 2, 3), cursor.next(3));
      assertEquals(numbers(4), cursor.next(1));
      // An empty batch while the server keeps the cursor, as a tailable one's for now.
      assertEquals(List.of(), cursor.next(5));
      assertTrue(cursor.more());
      assertEquals(numbers(5, 6), cursor.next(5));
      assertFalse(cursor.more());
      assertEquals(List.of(), cursor.next(5));
    }
    assertEquals(List.of(1, 5, 5), asked);
  }

  private static List<Document> numbers(int... values) {
    return Arrays.stream(values).mapToObj(n -> Document.of("n", n)).toList();
  }

  @Test
  void samplesNestedFieldPathsBoundedByDepthAndCountSkippingInvalidKeys() {
    var oid1 = new Bson.ObjectId("507f1f77bcf86cd799439011");
    var oid2 = new Bson.ObjectId("507f1f77bcf86cd799439012");
    var d1 = Document.of(
        "customer",
        "Ada",
        "_id",
        oid1,
        "meta.tag",
        "skip-dot",
        "$score",
        1.5,
        "address",
        Document.of(
            "city",
            "Berlin",
            "zip",
            10115,
            "bad.key",
            "x",
            "$op",
            1,
            "geo",
            Document.of("lat", 52.5, "tooDeep", Document.of("x", 1))));
    var d2 =
        Document.of("_id", oid2, "customer", "Grace", "address", Document.of("city", "Vienna"));

    var paths = DocumentSession.paths(List.of(d1, d2));
    assertEquals(
        List.of(
            sampled(new Field("_id", "objectId", Kind.OTHER), 2, 2),
            sampled(new Field("customer", "string", Kind.TEXT), 2, 2),
            sampled(new Field("address", "object", Kind.JSON), 2, 2),
            sampled(new Field("address.city", "string", Kind.TEXT), 2, 2),
            sampled(new Field("address.zip", "int | null", Kind.INTEGER), 1, 2),
            sampled(new Field("address.geo", "object | null", Kind.JSON), 1, 2),
            sampled(new Field("address.geo.lat", "double | null", Kind.DECIMAL), 1, 2),
            sampled(new Field("address.geo.tooDeep", "object | null", Kind.JSON), 1, 2)),
        paths);

    // Count bound caps the total number of sampled paths.
    var capped = DocumentSession.paths(List.of(d1, d2), DocumentSession.MAX_PATH_DEPTH, 4);
    assertEquals(
        List.of("_id", "customer", "address", "address.city"),
        capped.stream().map(p -> p.field().name()).toList());

    // Empty sample yields _id as fields() does, which none of no documents has.
    assertEquals(
        List.of(sampled(new Field("_id", "objectId", Kind.OTHER), 0, 0)),
        DocumentSession.paths(List.of()));
  }

  private static DocumentSession.SampledPath sampled(Field field, int present, int sampled) {
    return new DocumentSession.SampledPath(field, present, sampled);
  }
}
