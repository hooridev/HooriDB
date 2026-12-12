package dev.hoori.db.app;

import static dev.hoori.db.app.CatalogTreeTest.PG;
import static dev.hoori.db.app.CatalogTreeTest.SETTLE;
import static dev.hoori.db.app.CatalogTreeTest.SHOP;
import static dev.hoori.db.app.CatalogTreeTest.START;
import static dev.hoori.db.app.CatalogTreeTest.menu;
import static dev.hoori.db.app.CatalogTreeTest.open;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rethinkj.ui.App;
import dev.hoori.db.core.nullability.Verdict;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * UI tests for {@link NullabilityTab} against {@link FakeServers}: catalog metadata loading on a
 * read-only session, pre-unchecking large tables, statistics re-check override, empty tables,
 * single-table entry points, and cancelling mid-scan.
 */
class NullabilityTabTest {

  private static final String CHECK_TITLE = NullabilityTab.TITLE;

  @TempDir
  Path dir;

  final CatalogTreeTest c = new CatalogTreeTest();

  @BeforeEach
  void setUp() throws Exception {
    c.dir = dir;
    c.setUp();
  }

  @AfterEach
  void tearDown() throws Exception {
    c.tearDown();
  }

  private App<State> openPublicCheck() throws Exception {
    var app = c.app(SHOP);
    c.ready(app, SHOP);
    c.run(app, START + open("shop-prod") + SETTLE + open("shop") + SETTLE);
    c.run(app, menu("public", "Structure", CHECK_TITLE) + SETTLE);
    return app;
  }

  private static NullabilityTab tab(App<State> app) {
    for (var group : app.state().tabs.groups()) {
      for (var t : group.tabs()) {
        if (t instanceof NullabilityTab x) {
          return x;
        }
      }
    }
    throw new AssertionError("No NullabilityTab open");
  }

  @Test
  void preUnchecksLargeTablesExcludesViewsAndChecksChosenOnReadOnlySession() throws Exception {
    var customersPath = PG + "/shop.public.customers";
    var ordersPath = PG + "/shop.public.orders";
    c.servers
        .rows(customersPath, 2L, OptionalLong.of(2L))
        .rows(ordersPath, 3L, OptionalLong.of(5_000_000L))
        .values(
            customersPath,
            List.of(
                List.of(1L, "Ada", "ada@example.com"), List.of(2L, "Linus", "linus@example.com")))
        .nullabilityDefault(customersPath + ".name", "'anonymous'")
        .nullabilityStats(
            customersPath + ".email", Optional.of(Instant.parse("2026-04-01T10:00:00Z")))
        .nullabilityBlockedFk(ordersPath + ".customer_id");

    var app = openPublicCheck();
    var view = tab(app);
    // Views (order_totals) are excluded; only regular tables customers and orders are listed.
    assertEquals(
        List.of("customers", "orders"),
        view.candidates.stream().map(t -> t.table().name()).toList());
    // customers is checked by default; orders (> 1,000,000 est. rows) is left unchecked.
    assertTrue(view.chosen[0]);
    assertFalse(view.chosen[1]);
    assertTrue(view.sizesSummary().contains("1 large table unchecked"), view.sizesSummary());

    // Run Check: only customers is scanned, never the unchecked 5M-row orders table.
    c.run(app, """
        press role=button label="Check"
        frame
        """ + SETTLE + "frame\n");
    assertTrue(c.servers.calls.contains("nullability check " + customersPath));
    assertFalse(c.servers.calls.contains("nullability check " + ordersPath));

    // name is proven NOT NULL (2 rows); email is initially ruled out by statistics.
    assertEquals(
        2,
        view.results.size(),
        "problem=" + view.problem + " status=" + view.tableStatus + " calls=" + c.servers.calls);
    assertEquals(
        new Verdict.CouldBeNotNull(Verdict.CouldBeNotNull.Source.SCAN, OptionalLong.of(2)),
        view.results.get(0).verdict());
    var emailStats =
        assertInstanceOf(Verdict.HasNulls.class, view.results.get(1).verdict());
    assertEquals(Verdict.HasNulls.Evidence.STATISTICS, emailStats.evidence());

    // Enable "Re-check statistics" and run again: email is now proven NOT NULL against rows.
    c.run(app, """
        press role=checkbox label="Re-check statistics"
        frame
        press role=button label="Check"
        frame
        """ + SETTLE + "frame\n");
    assertEquals(
        new Verdict.CouldBeNotNull(Verdict.CouldBeNotNull.Source.SCAN, OptionalLong.of(2)),
        view.results.get(1).verdict());

    // Ran on its own read-only session (link 2, separate from the tree's link 1).
    assertTrue(c.servers.readOnly(2));
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void cancellingOrDisconnectingMidScanKeepsCompletedTables(boolean disconnect) throws Exception {
    var customersPath = PG + "/shop.public.customers";
    var ordersPath = PG + "/shop.public.orders";
    var ordersKey = "nullability check " + ordersPath;
    c.servers.values(customersPath, List.of(List.of(1L, "Ada", "ada@example.com")));
    var gate = c.servers.hold(ordersKey);

    var app = openPublicCheck();
    // Press Check: first frame fires click & starts customers; await finishes customers;
    // next frame delivers customers' outcome and starts orders (which blocks on gate).
    c.run(app, """
        press role=button label="Check"
        frame
        await
        frame
        """);
    try {
      CatalogTreeTest.eventually(() -> c.servers.calls.contains(ordersKey));
      var stop = disconnect
          ? menu("shop-prod", "Disconnect")
          : "press role=button label=\"Cancel\"\nframe\n";
      c.run(app, "frame\nadvance 1\nframe\nframe\n" + stop);
    } finally {
      gate.countDown();
    }
    c.run(app, SETTLE + "frame\n");

    var view = tab(app);
    assertTrue(view.cancelled);
    assertFalse(view.busy());
    // Completed results from customers are preserved; orders is marked Cancelled.
    assertEquals(2, view.results.size());
    assertEquals("Cancelled", view.tableStatus.get(view.candidates.get(1).table()));
  }

  @Test
  void emptyTableReportsEmptyDistinctFromNotNullAndTableMenuScopesToOneTable() throws Exception {
    var customersPath = PG + "/shop.public.customers";
    c.servers.rows(customersPath, 0L, OptionalLong.of(0L));

    var app = c.app(SHOP);
    c.ready(app, SHOP);
    c.run(
        app,
        START
            + open("shop-prod")
            + SETTLE
            + open("shop")
            + SETTLE
            + open("public")
            + SETTLE
            + menu("customers", "Structure", CHECK_TITLE)
            + SETTLE);

    var view = tab(app);
    assertEquals(
        List.of("customers"),
        view.candidates.stream().map(t -> t.table().name()).toList());

    c.run(app, """
        press role=button label="Check"
        frame
        """ + SETTLE);
    assertEquals(
        2,
        view.results.size(),
        "problem=" + view.problem + " status=" + view.tableStatus + " calls=" + c.servers.calls);
    assertInstanceOf(Verdict.EmptyTable.class, view.results.get(0).verdict());
    assertInstanceOf(Verdict.EmptyTable.class, view.results.get(1).verdict());
  }
}
