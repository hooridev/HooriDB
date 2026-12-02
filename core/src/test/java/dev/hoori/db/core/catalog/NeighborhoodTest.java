package dev.hoori.db.core.catalog;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class NeighborhoodTest {

  private static final Database SHOP = new Database("shop", false);
  private static final Schema PUBLIC = new Schema(SHOP, "public", false);
  private static final Schema BILLING = new Schema(SHOP, "billing", false);
  private static final Schema SECRET = new Schema(SHOP, "secret", false);

  private static Table table(Container container, String name) {
    return new Table(container, name, Table.Kind.TABLE);
  }

  private static final class FakeReader implements Neighborhood.Reader {
    final Map<Container, List<Table>> containerTables = new HashMap<>();
    final Map<Table, List<Column>> columns = new HashMap<>();
    final List<ForeignKey> keys = new ArrayList<>();
    final Map<Table, List<Index>> indexes = new HashMap<>();
    final Map<Table, CatalogException> failures = new HashMap<>();
    final Map<Container, CatalogException> batchFailures = new HashMap<>();
    final List<Table> singleReads = new ArrayList<>();
    final List<List<Table>> batchReads = new ArrayList<>();

    FakeReader add(Table table, String... colNames) {
      containerTables.computeIfAbsent(table.container(), _ -> new ArrayList<>()).add(table);
      var list = new ArrayList<Column>();
      for (int i = 0; i < colNames.length; i++) {
        list.add(new Column(table, colNames[i], "bigint", i > 0, i == 0 ? 1 : 0));
      }
      columns.put(table, list);
      return this;
    }

    FakeReader addView(Container container, String name) {
      containerTables
          .computeIfAbsent(container, _ -> new ArrayList<>())
          .add(new Table(container, name, Table.Kind.VIEW));
      return this;
    }

    FakeReader fk(Table from, String col, Table to, String refCol) {
      keys.add(new ForeignKey(
          from.name() + "_" + col + "_fk",
          from,
          List.of(col),
          to,
          List.of(refCol),
          ForeignKey.Rule.NO_ACTION,
          ForeignKey.Rule.NO_ACTION));
      return this;
    }

    FakeReader index(
        Table table,
        String name,
        List<String> cols,
        boolean unique,
        boolean primary,
        boolean partial) {
      indexes
          .computeIfAbsent(table, _ -> new ArrayList<>())
          .add(new Index(name, table, cols, unique, primary, "", partial));
      return this;
    }

    FakeReader fail(Table table, CatalogException.Failure failure) {
      failures.put(table, CatalogException.of(failure, "cannot read " + table.name()));
      return this;
    }

    FakeReader failBatch(Container container, CatalogException.Failure failure) {
      batchFailures.put(
          container, CatalogException.of(failure, "batch failed " + container.name()));
      return this;
    }

    @Override
    public List<Table> tables(Container container) {
      return List.copyOf(containerTables.getOrDefault(container, List.of()));
    }

    @Override
    public List<Column> columns(Table table) throws CatalogException {
      singleReads.add(table);
      var failure = failures.get(table);
      if (failure != null) {
        throw failure;
      }
      var list = columns.get(table);
      if (list == null) {
        throw CatalogException.of(CatalogException.Failure.NOT_FOUND, table.name());
      }
      return list;
    }

    @Override
    public List<ForeignKey> foreignKeys(Table table) throws CatalogException {
      var failure = failures.get(table);
      if (failure != null) {
        throw failure;
      }
      return keys.stream()
          .filter(k -> k.table().equals(table) || k.referenced().equals(table))
          .toList();
    }

    @Override
    public List<Index> indexes(Table table) throws CatalogException {
      var failure = failures.get(table);
      if (failure != null) {
        throw failure;
      }
      return indexes.getOrDefault(table, List.of());
    }

    @Override
    public Map<String, List<Column>> columns(Container container, List<Table> tables)
        throws CatalogException {
      batchReads.add(List.copyOf(tables));
      var batchFailure = batchFailures.get(container);
      if (batchFailure != null) {
        throw batchFailure;
      }
      var result = new LinkedHashMap<String, List<Column>>();
      for (var table : tables) {
        var failure = failures.get(table);
        if (failure != null) {
          throw failure;
        }
        var list = columns.get(table);
        if (list == null) {
          throw CatalogException.of(CatalogException.Failure.NOT_FOUND, table.name());
        }
        result.put(table.name(), list);
      }
      return Collections.unmodifiableMap(result);
    }

    @Override
    public Map<String, List<ForeignKey>> outgoingKeys(Container container, List<Table> tables)
        throws CatalogException {
      var batchFailure = batchFailures.get(container);
      if (batchFailure != null) {
        throw batchFailure;
      }
      var result = new LinkedHashMap<String, List<ForeignKey>>();
      for (var table : tables) {
        var failure = failures.get(table);
        if (failure != null) {
          throw failure;
        }
        result.put(
            table.name(), keys.stream().filter(k -> k.table().equals(table)).toList());
      }
      return Collections.unmodifiableMap(result);
    }

    @Override
    public Map<String, List<Index>> indexes(Container container, List<Table> tables)
        throws CatalogException {
      var batchFailure = batchFailures.get(container);
      if (batchFailure != null) {
        throw batchFailure;
      }
      var result = new LinkedHashMap<String, List<Index>>();
      for (var table : tables) {
        var failure = failures.get(table);
        if (failure != null) {
          throw failure;
        }
        result.put(table.name(), indexes.getOrDefault(table, List.of()));
      }
      return Collections.unmodifiableMap(result);
    }
  }

  private static List<String> names(Neighborhood n) {
    return n.members().stream().map(m -> m.table().name()).toList();
  }

  @Test
  void contextRuleFollowsBothDirectionsAtHopOneAndOnlyOutgoingBeyond() throws CatalogException {
    // users <- orders <- order_items -> products -> categories -> departments
    // users <- sessions (must NOT be pulled in when starting from orders)
    // order_items <- returns (must NOT be pulled in at hop 2 when starting from orders)
    var users = table(PUBLIC, "users");
    var sessions = table(PUBLIC, "sessions");
    var orders = table(PUBLIC, "orders");
    var items = table(PUBLIC, "order_items");
    var returns = table(PUBLIC, "returns");
    var products = table(PUBLIC, "products");
    var categories = table(PUBLIC, "categories");
    var departments = table(PUBLIC, "departments");

    var reader = new FakeReader()
        .add(users, "id")
        .add(sessions, "id", "user_id")
        .add(orders, "id", "user_id")
        .add(items, "id", "order_id", "product_id")
        .add(returns, "id", "item_id")
        .add(products, "id", "category_id")
        .add(categories, "id", "department_id")
        .add(departments, "id")
        .fk(orders, "user_id", users, "id")
        .fk(sessions, "user_id", users, "id")
        .fk(items, "order_id", orders, "id")
        .fk(items, "product_id", products, "id")
        .fk(returns, "item_id", items, "id")
        .fk(products, "category_id", categories, "id")
        .fk(categories, "department_id", departments, "id");

    // Depth 1: orders, outgoing users, incoming order_items.
    var d1 = Neighborhood.read(reader, orders, 1);
    assertEquals(PUBLIC, d1.container());
    assertEquals(orders, d1.start());
    assertEquals(List.of("orders", "users", "order_items"), names(d1));
    assertEquals(List.of(), d1.omitted());
    // Start table read individually; hop-1 neighbors (users, order_items) read in one batch.
    assertEquals(List.of(orders), reader.singleReads);
    assertEquals(List.of(List.of(users, items)), reader.batchReads);
    // Outgoing key from order_items -> products stays on member even though products is out of
    // scope.
    var itemsMember = d1.members().get(2);
    assertEquals(2, itemsMember.outgoing().size());

    // Depth 2: adds products (outgoing from order_items), NOT sessions or returns.
    var d2 = Neighborhood.read(reader, orders, 2);
    assertEquals(List.of("orders", "users", "order_items", "products"), names(d2));

    // Depth 3: adds categories (outgoing from products), NOT departments (hop 4).
    var d3 = Neighborhood.read(reader, orders, 3);
    assertEquals(List.of("orders", "users", "order_items", "products", "categories"), names(d3));

    // Starting at hub table users DOES pull in its referrers at hop 1.
    var fromUsers = Neighborhood.read(reader, users, 1);
    assertEquals(List.of("users", "orders", "sessions"), names(fromUsers));
  }

  @Test
  void cyclesAndSelfReferencesDoNotDuplicateTables() throws CatalogException {
    var employees = table(PUBLIC, "employees");
    var teams = table(PUBLIC, "teams");

    var reader = new FakeReader()
        .add(employees, "id", "manager_id", "team_id")
        .add(teams, "id", "lead_id")
        .fk(employees, "manager_id", employees, "id")
        .fk(employees, "team_id", teams, "id")
        .fk(teams, "lead_id", employees, "id");

    var n = Neighborhood.read(reader, employees, 3);
    assertEquals(List.of("employees", "teams"), names(n));
    assertEquals(2, n.members().getFirst().outgoing().size());
    assertEquals(List.of(), n.omitted());
    assertEquals(List.of(employees), reader.singleReads);
    assertEquals(List.of(List.of(teams)), reader.batchReads);
  }

  @Test
  void followsKeysAcrossSchemasAndDatabasesAndNamesFrames() throws CatalogException {
    // PostgreSQL schemas: each schema keeps its name as frame.
    var orders = table(PUBLIC, "orders");
    var invoices = table(BILLING, "invoices");
    var pgReader = new FakeReader()
        .add(orders, "id")
        .add(invoices, "id", "order_id")
        .fk(invoices, "order_id", orders, "id");

    var pg = Neighborhood.read(pgReader, orders, 1);
    assertEquals(
        List.of(orders, invoices),
        pg.members().stream().map(Neighborhood.Member::table).toList());
    assertEquals("public", Neighborhood.frame(orders, orders));
    assertEquals("billing", Neighborhood.frame(orders, invoices));

    // MariaDB / MySQL databases: start table's database has empty frame, other database keeps its
    // name.
    var appDb = new Database("app", false);
    var authDb = new Database("auth", false);
    var localOrders = table(appDb, "orders");
    var localItems = table(appDb, "items");
    var remoteUsers = table(authDb, "users");
    var mysqlReader = new FakeReader()
        .add(localOrders, "id", "user_id")
        .add(localItems, "id", "order_id")
        .add(remoteUsers, "id")
        .fk(localOrders, "user_id", remoteUsers, "id")
        .fk(localItems, "order_id", localOrders, "id");

    var mysql = Neighborhood.read(mysqlReader, localOrders, 1);
    assertEquals(List.of("orders", "users", "items"), names(mysql));
    assertEquals("", Neighborhood.frame(localOrders, localOrders));
    assertEquals("", Neighborhood.frame(localOrders, localItems));
    assertEquals("auth", Neighborhood.frame(localOrders, remoteUsers));
    // Grouped by container per hop: one batch for auth, one for app.
    assertEquals(List.of(List.of(remoteUsers), List.of(localItems)), mysqlReader.batchReads);
  }

  @Test
  void deterministicCutOrdersOutgoingBeforeIncomingAndNamesOmittedTables() throws CatalogException {
    var start = table(PUBLIC, "orders");
    var outBillingA = table(BILLING, "accounts");
    var outPublicZ = table(PUBLIC, "zones");
    var inBillingB = table(BILLING, "bills");
    var inPublicA = table(PUBLIC, "audits");
    var hop2FromOut = table(PUBLIC, "currencies");

    var reader = new FakeReader()
        .add(start, "id", "account_id", "zone_id")
        .add(outBillingA, "id", "currency_id")
        .add(outPublicZ, "id")
        .add(inBillingB, "id", "order_id")
        .add(inPublicA, "id", "order_id")
        .add(hop2FromOut, "id")
        .fk(start, "zone_id", outPublicZ, "id")
        .fk(start, "account_id", outBillingA, "id")
        .fk(inPublicA, "order_id", start, "id")
        .fk(inBillingB, "order_id", start, "id")
        .fk(outBillingA, "currency_id", hop2FromOut, "id");

    // Limit 4 at depth 1: start + outgoing (billing.accounts, public.zones) + first incoming
    // (billing.bills). public.audits is left out.
    var cut1 = Neighborhood.read(reader, start, 1, 4);
    assertEquals(List.of("orders", "accounts", "zones", "bills"), names(cut1));
    assertEquals(List.of(inPublicA), cut1.omitted());

    // Limit 3 at depth 2: start + billing.accounts + public.zones fill the limit at hop 1.
    // Remaining hop 1 (billing.bills, public.audits) AND hop 2 (public.currencies) are named in
    // cut order.
    var cut2 = Neighborhood.read(reader, start, 2, 3);
    assertEquals(List.of("orders", "accounts", "zones"), names(cut2));
    assertEquals(List.of(inBillingB, inPublicA, hop2FromOut), cut2.omitted());

    // Default limit 50 cuts 60 neighbors down to 50 tables total (11 left out).
    var hub = table(PUBLIC, "hub");
    var big = new FakeReader().add(hub, "id");
    for (int i = 1; i <= 60; i++) {
      var child = table(PUBLIC, String.format("child_%02d", i));
      big.add(child, "id", "hub_id").fk(child, "hub_id", hub, "id");
    }
    var capped = Neighborhood.read(big, hub, 1);
    assertEquals(Neighborhood.LIMIT, capped.members().size());
    assertEquals(11, capped.omitted().size());
    assertEquals("child_49", capped.members().getLast().table().name());
    assertEquals("child_50", capped.omitted().getFirst().name());
    assertEquals("child_60", capped.omitted().getLast().name());
  }

  @Test
  void containerReadIncludesRegularTablesSortedInBatchesAndCutsDeterministically()
      throws CatalogException {
    var zeta = table(PUBLIC, "zeta");
    var alpha = table(PUBLIC, "alpha");
    var middle = table(PUBLIC, "middle");
    var external = table(BILLING, "invoices");

    var reader = new FakeReader()
        .add(zeta, "id", "alpha_id")
        .add(alpha, "id")
        .add(middle, "id", "invoice_id")
        .add(external, "id")
        .addView(PUBLIC, "active_alpha")
        .fk(zeta, "alpha_id", alpha, "id")
        .fk(middle, "invoice_id", external, "id");

    var steps = new ArrayList<String>();
    var whole = Neighborhood.read(
        reader,
        PUBLIC,
        Neighborhood.CONTAINER_LIMIT,
        (done, total) -> steps.add(done + "/" + total));
    assertEquals(PUBLIC, whole.container());
    assertNull(whole.start());
    assertEquals(0, whole.depth());
    assertEquals(List.of("alpha", "middle", "zeta"), names(whole));
    assertEquals(List.of(), whole.omitted());
    assertEquals(List.of(), whole.unreadable());
    assertEquals("public", whole.frame(alpha));
    // All three regular tables read in a single batch; no single-table reads.
    assertEquals(List.of(), reader.singleReads);
    assertEquals(List.of(List.of(alpha, middle, zeta)), reader.batchReads);
    assertEquals(List.of("0/3", "3/3"), steps);

    // Cut at limit 2 names zeta as omitted.
    var cut = Neighborhood.read(reader, PUBLIC, 2);
    assertEquals(List.of("alpha", "middle"), names(cut));
    assertEquals(List.of(zeta), cut.omitted());

    // Empty container yields empty diagram without calling batch reads.
    var emptyReader = new FakeReader().addView(PUBLIC, "only_view");
    var empty = Neighborhood.read(emptyReader, PUBLIC);
    assertEquals(List.of(), empty.members());
    assertEquals(List.of(), emptyReader.batchReads);

    // Schemaless database container gives empty frame name for its own tables.
    var appDb = new Database("app", false);
    var orders = table(appDb, "orders");
    var dbReader = new FakeReader().add(orders, "id");
    var dbDiagram = Neighborhood.read(dbReader, appDb);
    assertEquals("", dbDiagram.frame(orders));
    assertEquals(List.of("orders"), names(dbDiagram));
  }

  @Test
  void batchFailureFallsBackPerTableWhileStartOrFatalFailureThrows() throws CatalogException {
    var orders = table(PUBLIC, "orders");
    var hidden = table(PUBLIC, "secrets");
    var customers = table(PUBLIC, "customers");

    // Batch contains both customers and hidden; batch fails with ACCESS_DENIED -> falls back to
    // per-table reads so customers stays and only hidden is marked unreadable.
    var reader = new FakeReader()
        .add(orders, "id", "secret_id", "customer_id")
        .add(customers, "id")
        .add(hidden, "id")
        .fk(orders, "secret_id", hidden, "id")
        .fk(orders, "customer_id", customers, "id")
        .fail(hidden, CatalogException.Failure.ACCESS_DENIED);

    var n = Neighborhood.read(reader, orders, 2);
    assertEquals(List.of("orders", "customers"), names(n));
    assertEquals(List.of(hidden), n.unreadable());
    assertEquals(List.of(), n.omitted());
    assertEquals(List.of(List.of(customers, hidden)), reader.batchReads);
    assertEquals(List.of(orders, customers, hidden), reader.singleReads);

    // Non-fatal container batch failure also falls back cleanly in container diagrams.
    var batchBroken = new FakeReader()
        .add(customers, "id")
        .add(hidden, "id")
        .failBatch(PUBLIC, CatalogException.Failure.OTHER)
        .fail(hidden, CatalogException.Failure.ACCESS_DENIED);
    var containerFallback = Neighborhood.read(batchBroken, PUBLIC);
    assertEquals(List.of("customers"), names(containerFallback));
    assertEquals(List.of(hidden), containerFallback.unreadable());

    // Start table failure fails the whole read.
    var brokenStart = new FakeReader().fail(orders, CatalogException.Failure.NOT_FOUND);
    var err = assertThrows(CatalogException.class, () -> Neighborhood.read(brokenStart, orders, 2));
    assertEquals(CatalogException.Failure.NOT_FOUND, err.failure());

    // Fatal connection error in a batch propagates instead of falling back.
    var lost = new FakeReader()
        .add(orders, "id", "customer_id")
        .add(customers, "id")
        .fk(orders, "customer_id", customers, "id")
        .fail(customers, CatalogException.Failure.CONNECTION_LOST);
    var lostErr = assertThrows(CatalogException.class, () -> Neighborhood.read(lost, orders, 2));
    assertEquals(CatalogException.Failure.CONNECTION_LOST, lostErr.failure());
    assertEquals(List.of(orders), lost.singleReads);
  }

  @Test
  void uniqueColumnsComeOnlyFromNonPartialSingleColumnUniqueIndexes() throws CatalogException {
    var users = table(PUBLIC, "users");
    var reader = new FakeReader()
        .add(users, "id", "email", "handle", "tenant_id", "code", "bio")
        .index(users, "users_pkey", List.of("id"), true, true, false)
        .index(users, "users_email_uq", List.of("email"), true, false, false)
        .index(users, "users_handle_partial_uq", List.of("handle"), true, false, true)
        .index(users, "users_tenant_code_uq", List.of("tenant_id", "code"), true, false, false)
        .index(users, "users_lower_email_uq", List.of("lower(email)"), true, false, false)
        .index(users, "users_bio_idx", List.of("bio"), false, false, false);

    var n = Neighborhood.read(reader, users, 1);
    assertEquals(Set.of("id", "email"), n.members().getFirst().uniqueColumns());
    assertEquals(6, n.members().getFirst().indexes().size());
  }

  @Test
  void invalidDepthOrLimitIsRefused() {
    var reader = new FakeReader();
    var t = table(PUBLIC, "orders");
    assertThrows(IllegalArgumentException.class, () -> Neighborhood.read(reader, t, 0));
    assertThrows(IllegalArgumentException.class, () -> Neighborhood.read(reader, t, 4));
    assertThrows(IllegalArgumentException.class, () -> Neighborhood.read(reader, t, 2, 0));
    assertThrows(IllegalArgumentException.class, () -> Neighborhood.read(reader, PUBLIC, 0));
    assertTrue(Neighborhood.DEFAULT_DEPTH >= Neighborhood.MIN_DEPTH
        && Neighborhood.DEFAULT_DEPTH <= Neighborhood.MAX_DEPTH);
    assertEquals(100, Neighborhood.CONTAINER_LIMIT);
  }
}
