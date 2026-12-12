package dev.hoori.db.app;

import static dev.hoori.db.app.CatalogTreeTest.MONGO_INDEX_OUTLINE;
import static dev.hoori.db.app.CatalogTreeTest.SETTLE;
import static dev.hoori.db.app.CatalogTreeTest.START;
import static dev.hoori.db.app.CatalogTreeTest.menu;
import static dev.hoori.db.app.CatalogTreeTest.open;
import static dev.hoori.db.app.DocumentConsoleTest.DOCS;
import static dev.hoori.db.app.DocumentConsoleTest.MONGO;
import static dev.hoori.db.app.TypesTabTest.TYPES;
import static dev.hoori.db.app.TypesTabTest.choose;
import static dev.hoori.db.app.TypesTabTest.tab;
import static dev.hoori.db.app.TypesTabTest.text;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rethinkj.ui.App;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.document.Bson;
import dev.hoori.db.core.document.Document;
import dev.hoori.db.core.log.Purpose;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/** TypeScript types of MongoDB's collections, from samples of their documents read in batches. */
class DocumentTypesTabTest {

  private static final String ORDERS = MONGO + "/hoori.orders";

  @TempDir
  Path dir;

  final CatalogTreeTest c = new CatalogTreeTest();

  @BeforeEach
  void setUp() throws Exception {
    c.dir = dir;
    c.setUp();
    c.servers.serve(MONGO, Provider.MONGODB, "8.0.4", MONGO_INDEX_OUTLINE);
    // The first 500 orders have no note, the later ones have one: a batch adds it.
    var orders = new ArrayList<Document>();
    for (int i = 0; i < 1_200; i++) {
      var order = Document.of("_id", id(i), "customer", i % 7, "total", new Bson.Decimal128("1.5"));
      orders.add(i < 500 ? order : order.with("note", "late"));
    }
    c.servers.documents(ORDERS, orders);
    c.servers.documents(
        MONGO + "/hoori.customers",
        List.of(
            Document.of("_id", id(1), "name", "Ada", "address", Document.of("city", "London")),
            Document.of("_id", id(2), "name", "Grace", "email", null)));
  }

  @AfterEach
  void tearDown() throws Exception {
    c.tearDown();
  }

  private static Bson.ObjectId id(int n) {
    return new Bson.ObjectId(String.format(Locale.ROOT, "%024x", n));
  }

  /** The app with docs connected and its database hoori open in the tree. */
  private App<State> app() throws Exception {
    var app = c.app(DOCS);
    c.ready(app, DOCS);
    c.run(app, START + open(DOCS.name()) + SETTLE + open("hoori") + SETTLE);
    return app;
  }

  @Test
  void aDatabasesMenuSamplesEachCollectionInBatchesOnASessionOfItsOwn() throws Exception {
    var app = app();
    c.run(app, menu("hoori", TYPES) + SETTLE + SETTLE + "snap database\n");
    var tree = c.tree("database");
    assertTrue(tree.contains("\"2 collections and 1 view · TypeScript\""), tree);
    var text = text(app);
    assertTrue(text.contains("""
        /** From 1,000 documents. */
        export interface Orders {
          _id: string;
          customer: number;
          total: string;
          note?: string;
        }
        """), text);
    assertTrue(text.contains("""
        /** From 2 documents. */
        export interface Customers {
          _id: string;
          name: string;
          address?: {
            city: string;
          };
          email?: null;
        }
        """), text);
    assertTrue(text.contains("export interface PaidOrders {}"), text);
    // The sample of 1,000 of the 1,200 orders in two batches, on the tab's own link, not the
    // tree's, logged as reads of the catalog.
    var calls = c.servers.calls;
    assertTrue(calls.contains("sample " + ORDERS + " 0"), calls.toString());
    assertTrue(calls.contains("sample " + ORDERS + " 500"), calls.toString());
    assertFalse(calls.contains("sample " + ORDERS + " 1000"), calls.toString());
    var linked = c.servers.linked;
    assertTrue(linked.contains("1 tables " + MONGO + "/hoori"), linked.toString());
    assertTrue(linked.contains("2 sample " + ORDERS), linked.toString());
    assertTrue(
        app.state().statements.entries().stream()
            .anyMatch(e -> e.sent().text().equals("sample " + ORDERS + " 500")
                && e.sent().purpose() == Purpose.CATALOG),
        app.state().statements.entries().toString());
  }

  @Test
  @Timeout(120)
  void theTypesGrowWithEachBatchAndStopKeepsWhatWasRead() throws Exception {
    var app = app();
    var gate = c.servers.hold("sample " + ORDERS + " 500");
    // Stop while the second batch is held. The first is already visible at that point.
    c.run(app, menu("orders", TYPES) + "await\nframe\nadvance 1\nframe\nsnap first\n");
    CatalogTreeTest.eventually(() -> c.servers.calls.contains("sample " + ORDERS + " 500"));
    var first = c.tree("first");
    // The first batch shows while the second is read.
    assertTrue(first.contains("Sampling orders"), first);
    assertTrue(first.contains("500 of 1,000 documents"), first);
    assertTrue(first.contains("role=button label=\"Stop\""), first);
    assertTrue(text(app).contains("customer: number;"), text(app));
    assertFalse(text(app).contains("note"), text(app));

    c.run(app, "press role=button label=\"Stop\"\nframe\nadvance 1\nframe\n");
    gate.countDown();
    c.run(app, SETTLE + "snap stopped\n");
    var stopped = c.tree("stopped");
    assertTrue(stopped.contains("\"Stopped · 1 collection · TypeScript\""), stopped);
    assertTrue(stopped.contains("role=button label=\"Refresh\""), stopped);
    assertFalse(text(app).contains("note"), text(app));
    assertFalse(tab(app).busy());
    // The cursor of the sample it stopped is freed on its session.
    assertTrue(c.servers.calls.contains("sample " + ORDERS + " close"), c.servers.calls.toString());

    // Read anew, to its end: the later documents' field comes in.
    c.run(app, "press role=button label=\"Refresh\"\nframe\n" + SETTLE + SETTLE);
    assertTrue(text(app).contains("note?: string;"), text(app));
  }

  @Test
  @Timeout(120)
  void aStopBeforeTheFirstBatchShowsNothingRatherThanNoCollections() throws Exception {
    var app = app();
    var gate = c.servers.hold("sample " + ORDERS + " 0");
    c.run(app, menu("orders", TYPES) + "frame\nadvance 1\nframe\n");
    CatalogTreeTest.eventually(() -> c.servers.calls.contains("sample " + ORDERS + " 0"));
    c.run(app, "press role=button label=\"Stop\"\nframe\nadvance 1\nframe\n");
    gate.countDown();
    c.run(app, SETTLE + "snap stopped\n");
    var stopped = c.tree("stopped");
    assertFalse(stopped.contains("Nothing to declare"), stopped);
    assertTrue(stopped.contains("\"Stopped\""), stopped);
    assertTrue(stopped.contains("role=button label=\"Refresh\""), stopped);
    assertTrue(c.servers.calls.contains("sample " + ORDERS + " close"), c.servers.calls.toString());
    assertEquals("", text(app));
    assertFalse(tab(app).busy());
  }

  @Test
  void theSampleSizeReadsAnewAndIdsCanBeTheDriversObjectId() throws Exception {
    var app = app();
    c.run(app, menu("orders", TYPES) + SETTLE + SETTLE);
    c.run(app, choose("Documents", "100") + SETTLE + "snap hundred\n");
    assertEquals(TypesTab.Sample.of(100), tab(app).sample);
    assertTrue(text(app).contains("From 100 documents."), text(app));
    assertFalse(text(app).contains("note"), text(app));

    c.run(app, """
        press #types-settings
        frame
        advance 1
        frame
        window "Settings"
        frame
        press role=radio label="ObjectId"
        frame
        window main
        frame
        snap ids
        """);
    assertTrue(text(app).startsWith("""
        import type { ObjectId } from "mongodb";

        /** From 100 documents. */
        export interface Orders {
          _id: ObjectId;
        """), text(app));
    assertEquals(
        dev.hoori.db.core.types.TypeScript.ObjectIds.OBJECT_ID,
        app.state().settings.typeScript().objectIds());

    c.run(app, choose("Documents", "All") + SETTLE + SETTLE);
    assertTrue(text(app).contains("From 1,200 documents."), text(app));
    assertTrue(text(app).contains("note?: string;"), text(app));
  }
}
