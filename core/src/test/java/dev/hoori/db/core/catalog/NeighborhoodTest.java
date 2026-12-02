package dev.hoori.db.core.catalog;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashMap;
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
    final Map<Table, List<Column>> columns = new HashMap<>();
    final List<ForeignKey> keys = new ArrayList<>();
    final Map<Table, List<Index>> indexes = new HashMap<>();
    final Map<Table, CatalogException> failures = new HashMap<>();
    final List<Table> readOrder = new ArrayList<>();

    FakeReader add(Table table, String... colNames) {
      var list = new ArrayList<Column>();
      for (int i = 0; i < colNames.length; i++) {
        list.add(new Column(table, colNames[i], "bigint", i > 0, i == 0 ? 1 : 0));
      }
      columns.put(table, list);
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

    @Override
    public List<Column> columns(Table table) throws CatalogException {
      readOrder.add(table);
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
    assertEquals(List.of("orders", "users", "order_items"), names(d1));
    assertEquals(0, d1.omitted());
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
    assertEquals(0, n.omitted());
    assertEquals(List.of(employees, teams), reader.readOrder);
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
  }

  @Test
  void deterministicCutOrdersOutgoingBeforeIncomingThenByContainerAndName()
      throws CatalogException {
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
    // (billing.bills).
    // public.audits is left out.
    var cut1 = Neighborhood.read(reader, start, 1, 4);
    assertEquals(List.of("orders", "accounts", "zones", "bills"), names(cut1));
    assertEquals(1, cut1.omitted());

    // Limit 3 at depth 2: start + billing.accounts + public.zones fill the limit at hop 1.
    // Remaining hop 1 (billing.bills, public.audits) AND hop 2 (public.currencies) are counted as
    // omitted.
    var cut2 = Neighborhood.read(reader, start, 2, 3);
    assertEquals(List.of("orders", "accounts", "zones"), names(cut2));
    assertEquals(3, cut2.omitted());

    // Default limit 50 cuts 60 neighbors down to 50 tables total (11 left out).
    var hub = table(PUBLIC, "hub");
    var big = new FakeReader().add(hub, "id");
    for (int i = 1; i <= 60; i++) {
      var child = table(PUBLIC, String.format("child_%02d", i));
      big.add(child, "id", "hub_id").fk(child, "hub_id", hub, "id");
    }
    var capped = Neighborhood.read(big, hub, 1);
    assertEquals(Neighborhood.LIMIT, capped.members().size());
    assertEquals(11, capped.omitted());
    assertEquals("child_49", capped.members().getLast().table().name());
  }

  @Test
  void unreadableNeighborsAreLeftOutAndNamedWhileStartOrFatalFailureThrows()
      throws CatalogException {
    var orders = table(PUBLIC, "orders");
    var hidden = table(SECRET, "secrets");
    var customers = table(PUBLIC, "customers");

    var reader = new FakeReader()
        .add(orders, "id", "secret_id", "customer_id")
        .add(customers, "id")
        .fk(orders, "secret_id", hidden, "id")
        .fk(orders, "customer_id", customers, "id")
        .fail(hidden, CatalogException.Failure.ACCESS_DENIED);

    var n = Neighborhood.read(reader, orders, 2);
    assertEquals(List.of("orders", "customers"), names(n));
    assertEquals(List.of(hidden), n.unreadable());
    assertEquals(0, n.omitted());

    // Start table failure fails the whole read.
    var brokenStart = new FakeReader().fail(orders, CatalogException.Failure.NOT_FOUND);
    var err = assertThrows(CatalogException.class, () -> Neighborhood.read(brokenStart, orders, 2));
    assertEquals(CatalogException.Failure.NOT_FOUND, err.failure());

    // Fatal connection error on a neighbor propagates instead of skipping.
    var lost = new FakeReader()
        .add(orders, "id", "customer_id")
        .fk(orders, "customer_id", customers, "id")
        .fail(customers, CatalogException.Failure.CONNECTION_LOST);
    var lostErr = assertThrows(CatalogException.class, () -> Neighborhood.read(lost, orders, 2));
    assertEquals(CatalogException.Failure.CONNECTION_LOST, lostErr.failure());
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
    assertTrue(Neighborhood.DEFAULT_DEPTH >= Neighborhood.MIN_DEPTH
        && Neighborhood.DEFAULT_DEPTH <= Neighborhood.MAX_DEPTH);
  }
}
