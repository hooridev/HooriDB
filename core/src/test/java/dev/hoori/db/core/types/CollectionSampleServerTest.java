package dev.hoori.db.core.types;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.hoori.db.core.TestServer;
import dev.hoori.db.core.catalog.Database;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.connect.DocumentConnector;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.document.DocumentSession;
import java.time.Duration;
import java.util.List;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/** The types of a real MongoDB's collections, from samples read in batches on a read-only session. */
class CollectionSampleServerTest {

  private static final Duration TIMEOUT = Duration.ofSeconds(10);
  private static final Database HOORI = new Database(TestServer.DATABASE, false);

  private static DocumentSession session() throws Exception {
    var server = TestServer.of(Provider.MONGODB);
    var opened =
        DocumentConnector.open(server.profile(), TestServer.password(), server.driver(), TIMEOUT);
    return new DocumentSession(opened.client(), Provider.MONGODB.documents(), true);
  }

  // Reads the sample to its end in batches of the size, and says how many steps it took.
  private static CollectionSample.Step all(CollectionSample sample, int batch, int[] steps)
      throws Exception {
    var step = sample.step();
    while (!sample.done()) {
      step = sample.next(batch);
      steps[0]++;
    }
    return step;
  }

  @Test
  void aSampleThatCoversTheCollectionDeclaresAllItsDocuments() throws Exception {
    try (var session = session()) {
      var customers = new Table(HOORI, "customers", Table.Kind.TABLE);
      var sample = CollectionSample.open(session, customers, OptionalLong.of(1_000), 2);
      var step = all(sample, 2, new int[1]);
      assertEquals(3, step.read());
      assertEquals(
          """
          /** From 3 documents. */
          export interface Customers {
            _id: number;
            name: string;
            email?: string | null;
            born: string;
            tags?: string[];
            address?: {
              city: string;
              zip: string;
            };
            score?: bigint;
          }
          """,
          new TypeScript(TypeScript.Options.DEFAULT.withBigIntegers(TypeScript.BigIntegers.BIGINT))
              .declare(List.of(step.type())));
    }
  }

  @Test
  void aSmallerSampleIsReadAtRandomInBatchesOnAReadOnlySession() throws Exception {
    try (var session = session()) {
      var orders = new Table(HOORI, "orders", Table.Kind.TABLE);
      var sample = CollectionSample.open(session, orders, OptionalLong.of(100), 30);
      var steps = new int[1];
      var step = all(sample, 30, steps);
      assertEquals(100, step.read());
      assertEquals(4, steps[0]);
      assertEquals("From a sample of 100 of about 250 documents.", step.type().comment());
      assertEquals(
          List.of("_id", "customer", "total", "items", "paid"),
          step.type().columns().stream().map(f -> f.column().name()).toList());
      assertTrue(step.type().columns().stream().noneMatch(TableType.Field::optional));
    }
  }

  @Test
  void aViewIsSampledAndAnEmptyCollectionHasNoFields() throws Exception {
    try (var session = session()) {
      var paid = new Table(HOORI, "paid_orders", Table.Kind.VIEW);
      var step =
          all(CollectionSample.open(session, paid, OptionalLong.of(10), 500), 500, new int[1]);
      assertEquals(10, step.read());
      assertEquals("From 10 documents.", step.type().comment());

      var empty = new Table(HOORI, "empty", Table.Kind.TABLE);
      var none =
          all(CollectionSample.open(session, empty, OptionalLong.empty(), 500), 500, new int[1]);
      assertEquals(0, none.read());
      assertEquals(List.of(), none.type().columns());
    }
  }

  @Test
  void stoppingASampleFreesItsCursorAndTheSessionGoesOn() throws Exception {
    try (var session = session()) {
      var orders = new Table(HOORI, "orders", Table.Kind.TABLE);
      var sample = CollectionSample.open(session, orders, OptionalLong.empty(), 50);
      sample.next(50);
      sample.close();
      assertEquals(50, sample.step().read());
      assertEquals(3, session.count(new Table(HOORI, "customers", Table.Kind.TABLE)));
    }
  }
}
