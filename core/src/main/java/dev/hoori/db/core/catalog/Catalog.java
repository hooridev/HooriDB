package dev.hoori.db.core.catalog;

import dev.hoori.db.core.catalog.CatalogException.Failure;
import dev.hoori.db.core.connection.Capability;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.connection.ServerVersion;
import dev.hoori.db.core.dialect.CatalogDialect;
import dev.hoori.db.core.dialect.RoutineDialect;
import dev.hoori.db.core.log.Journal;
import dev.hoori.db.core.log.Outcome;
import dev.hoori.db.core.log.Purpose;
import dev.hoori.db.core.query.Query;
import dev.hoori.db.core.query.QueryException;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Predicate;

/**
 * Reads what a server holds, one level at a time: its databases, the schemas of a database where
 * the provider has {@link Capability#SCHEMAS}, the tables and views of a schema or, without
 * schemas, of a database, and the columns of a table or view; beside the tables, the functions and
 * procedures, and the source of one. Names come in the order the server
 * compares them, user objects before system ones.
 *
 * <p>Each call blocks, without a time limit, and runs a query of the server's own catalog on the
 * given connection. A connection serves one call at a time: the caller does not use it for anything
 * else until the call returns. On PostgreSQL a connection sees only its own database, so the
 * children of a database are read on a connection to it; MariaDB and MySQL read every database on
 * any connection.
 *
 * <p>An interrupt of the calling thread ends a call with {@link Failure#CANCELLED}, and leaves the
 * thread interrupted. The query is cancelled on the server and the connection stays usable; only
 * if the driver cannot stop it within {@link #GRACE}, as when the server no longer answers, or a
 * cancel may still be on its way, is the connection closed, with {@link Failure#ABORTED}, as
 * {@link Query} says. On PostgreSQL with auto-commit off, a cancelled query fails the transaction,
 * which the caller then rolls back.
 */
public final class Catalog {

  /** How long a cancelled query has to end before its connection is aborted. */
  public static final Duration GRACE = Query.GRACE;

  /** How many table names one batched catalog query takes at most. */
  private static final int BATCH_SIZE = 100;

  private Catalog() {}

  interface Row<T> {
    T read(ResultSet rows) throws SQLException;
  }

  private record ReadKey(ForeignKey key, boolean maybePartial) {}

  private record Named<T>(String table, T value) {}

  /** The databases of the server. */
  public static List<Database> databases(Connection connection, Provider provider)
      throws CatalogException {
    var catalog = provider.dialect().catalog();
    var databases = query(connection, provider, catalog.databases(), catalog::database);
    return systemLast(databases, Database::system);
  }

  /**
   * The schemas of the database, on a connection to it.
   *
   * @throws IllegalArgumentException if the provider has no schemas
   */
  public static List<Schema> schemas(Connection connection, Provider provider, Database database)
      throws CatalogException {
    if (!hasSchemas(provider)) {
      throw new IllegalArgumentException(provider.displayName() + " has no schemas");
    }
    requireConnectedTo(connection, provider, database);
    var catalog = provider.dialect().catalog();
    var schemas = query(connection, provider, catalog.schemas(), rows -> {
      var name = rows.getString(1);
      return new Schema(database, name, catalog.systemSchema(name));
    });
    return systemLast(schemas, Schema::system);
  }

  /**
   * The tables and views of the schema, or of the database where the provider has no schemas.
   *
   * @throws IllegalArgumentException if the container is a database where the provider has
   *     schemas, or a schema where it has none
   */
  public static List<Table> tables(Connection connection, Provider provider, Container container)
      throws CatalogException {
    requireContainer(provider, container);
    requireConnectedTo(connection, provider, container.database());
    Row<Table> table = rows -> new Table(
        container,
        rows.getString(1),
        switch (rows.getString(2)) {
          case "v" -> Table.Kind.VIEW;
          case "m" -> Table.Kind.MATERIALIZED;
          case "f" -> Table.Kind.FOREIGN;
          default -> Table.Kind.TABLE;
        });
    var catalog = provider.dialect().catalog();
    var tables = query(connection, provider, catalog.tables(), table, container.name());
    if (tables.isEmpty()) {
      requireExists(connection, provider, catalog.containerExists(), container.name());
    }
    return tables;
  }

  /**
   * The tables and views of every schema of the database that is not the system's, in one query,
   * by schema and then by name, each with its schema as its container; where the provider has no
   * schemas, those of the database, as {@link #tables} reads them. One query instead of one per
   * schema, for finding a table by name in a database of many schemas. A schema without tables
   * gives none; the schemas themselves come from {@link #schemas}.
   */
  public static List<Table> allTables(Connection connection, Provider provider, Database database)
      throws CatalogException {
    if (!hasSchemas(provider)) {
      return tables(connection, provider, database);
    }
    requireConnectedTo(connection, provider, database);
    return query(
        connection,
        provider,
        provider.dialect().catalog().allTables(),
        rows -> new Table(
            new Schema(database, rows.getString(1), false),
            rows.getString(2),
            switch (rows.getString(3)) {
              case "v" -> Table.Kind.VIEW;
              case "m" -> Table.Kind.MATERIALIZED;
              case "f" -> Table.Kind.FOREIGN;
              default -> Table.Kind.TABLE;
            }));
  }

  /**
   * The columns of the table or view, in their order, with their primary key and default. Where
   * column privileges hide a column of the primary key, no column has a key position: the
   * visible part of the key could name several rows.
   */
  public static List<Column> columns(Connection connection, Provider provider, Table table)
      throws CatalogException {
    requireConnectedTo(connection, provider, table.container().database());
    var schema = table.container().name();
    var catalog = provider.dialect().catalog();
    var columns = query(
        connection,
        provider,
        catalog.columns(),
        rows -> readColumn(rows, 0, table),
        catalog.columnsParameters(schema, table.name()));
    // A PostgreSQL table may have no columns at all.
    if (columns.isEmpty()) {
      requireExists(connection, provider, catalog.tableExists(), schema, table.name());
    }
    return mayCutKey(catalog, columns)
        ? wholeKey(columns, indexes(connection, provider, table))
        : columns;
  }

  /**
   * The columns of several tables of one schema or database, keyed by table name, in batches of up
   * to {@value #BATCH_SIZE} tables per statement, each table's as {@link #columns(Connection,
   * Provider, Table)} reads them.
   *
   * @throws IllegalArgumentException if {@code container} does not fit the provider, or a table is
   *     not in {@code container}
   */
  public static Map<String, List<Column>> columns(
      Connection connection, Provider provider, Container container, List<Table> tables)
      throws CatalogException {
    requireContainer(provider, container);
    var byName = indexTables(container, tables);
    if (byName.isEmpty()) {
      return Map.of();
    }
    requireConnectedTo(connection, provider, container.database());
    var catalog = provider.dialect().catalog();
    var grouped = new LinkedHashMap<String, List<Column>>();
    byName.keySet().forEach(name -> grouped.put(name, new ArrayList<>()));
    var unique = List.copyOf(byName.values());
    for (int from = 0; from < unique.size(); from += BATCH_SIZE) {
      var slice = unique.subList(from, Math.min(from + BATCH_SIZE, unique.size()));
      var read = query(
          connection,
          provider,
          catalog.columnsOf(slice.size()),
          rows -> {
            var name = rows.getString(1);
            var table = byName.get(name);
            return table == null ? null : new Named<>(name, readColumn(rows, 1, table));
          },
          catalog.columnsParameters(batchParameters(container, slice)));
      for (var item : read) {
        if (item != null) {
          grouped.get(item.table()).add(item.value());
        }
      }
    }
    var result = LinkedHashMap.<String, List<Column>>newLinkedHashMap(grouped.size());
    for (var entry : grouped.entrySet()) {
      if (entry.getValue().isEmpty()) {
        requireExists(
            connection, provider, catalog.tableExists(), container.name(), entry.getKey());
      }
      result.put(entry.getKey(), List.copyOf(entry.getValue()));
    }
    return Collections.unmodifiableMap(wholeKeys(connection, provider, container, byName, result));
  }

  // Whether the columns may hold a part of their table's primary key that column privileges cut
  // short.
  private static boolean mayCutKey(CatalogDialect catalog, List<Column> columns) {
    return catalog.listsPrivilegedColumnsOnly()
        && columns.stream().anyMatch(column -> column.keyPosition() > 0);
  }

  // The columns, none of them in the key where the primary key's index holds a column that they
  // lack: what is left of a key that column privileges cut short may name several rows.
  private static List<Column> wholeKey(List<Column> columns, List<Index> indexes) {
    var names = columns.stream().map(Column::name).toList();
    var whole =
        indexes.stream().filter(Index::primary).anyMatch(key -> names.containsAll(key.columns()));
    return whole
        ? columns
        : columns.stream()
            .map(c -> new Column(
                c.table(),
                c.name(),
                c.type(),
                c.nullable(),
                0,
                c.defaultValue(),
                c.nondeterministic()))
            .toList();
  }

  // As wholeKey for the tables of one container, reading the indexes of those that may need it.
  private static Map<String, List<Column>> wholeKeys(
      Connection connection,
      Provider provider,
      Container container,
      Map<String, Table> tables,
      Map<String, List<Column>> columns)
      throws CatalogException {
    var catalog = provider.dialect().catalog();
    var keyed = tables.entrySet().stream()
        .filter(entry -> mayCutKey(catalog, columns.get(entry.getKey())))
        .map(Map.Entry::getValue)
        .toList();
    if (keyed.isEmpty()) {
      return columns;
    }
    var result = new LinkedHashMap<>(columns);
    indexes(connection, provider, container, keyed)
        .forEach((name, indexes) -> result.put(name, wholeKey(columns.get(name), indexes)));
    return result;
  }

  /**
   * The foreign keys whose referencing or referenced table is {@code table}, each once (a
   * self-reference appears once), ordered by constraint name and then referencing table. Views and
   * foreign tables have none and return an empty list without querying the server.
   *
   * <p>Where column privileges on MySQL hide part of a composite key, that key is left out rather
   * than returned partial. Because MySQL does not expose a key's hidden columns, a whole key is
   * also left out under column privileges when every one of its columns shares an index on the
   * referencing table with a column the user cannot see.
   */
  public static List<ForeignKey> foreignKeys(Connection connection, Provider provider, Table table)
      throws CatalogException {
    if (table.kind() != Table.Kind.TABLE) {
      return List.of();
    }
    requireConnectedTo(connection, provider, table.container().database());
    var catalog = provider.dialect().catalog();
    var schemas = hasSchemas(provider);
    var database = table.container().database();
    var container = table.container().name();
    var pairs = query(
        connection,
        provider,
        catalog.foreignKeys(),
        rows -> readForeignKey(rows, 0, schemas, database, catalog),
        container,
        table.name(),
        container,
        table.name());
    return mergeForeignKeys(pairs);
  }

  /**
   * The outgoing foreign keys of several tables of one schema or database, keyed by table name, in
   * batches of up to {@value #BATCH_SIZE} tables per statement. Views and foreign tables get an
   * empty list without querying the server.
   *
   * @throws IllegalArgumentException if {@code container} does not fit the provider, or a table is
   *     not in {@code container}
   */
  public static Map<String, List<ForeignKey>> outgoingKeys(
      Connection connection, Provider provider, Container container, List<Table> tables)
      throws CatalogException {
    requireContainer(provider, container);
    var byName = indexTables(container, tables);
    if (byName.isEmpty()) {
      return Map.of();
    }
    var regular =
        byName.values().stream().filter(t -> t.kind() == Table.Kind.TABLE).toList();
    if (regular.isEmpty()) {
      return emptyEntries(byName.keySet());
    }
    requireConnectedTo(connection, provider, container.database());
    var catalog = provider.dialect().catalog();
    var schemas = hasSchemas(provider);
    var database = container.database();
    var grouped = new LinkedHashMap<String, List<ReadKey>>();
    for (int from = 0; from < regular.size(); from += BATCH_SIZE) {
      var slice = regular.subList(from, Math.min(from + BATCH_SIZE, regular.size()));
      var read = query(
          connection,
          provider,
          catalog.outgoingKeysOf(slice.size()),
          rows ->
              new Named<>(rows.getString(1), readForeignKey(rows, 1, schemas, database, catalog)),
          batchParameters(container, slice));
      for (var item : read) {
        if (byName.containsKey(item.table())) {
          grouped.computeIfAbsent(item.table(), _ -> new ArrayList<>()).add(item.value());
        }
      }
    }
    var result = LinkedHashMap.<String, List<ForeignKey>>newLinkedHashMap(byName.size());
    for (var name : byName.keySet()) {
      var pairs = grouped.get(name);
      result.put(name, pairs == null ? List.of() : mergeForeignKeys(pairs));
    }
    return Collections.unmodifiableMap(result);
  }

  /**
   * The indexes of {@code table}, primary key first and then by name, each with its key columns or
   * expressions in key order, and whether it holds for only some rows. Views and foreign tables have none and return an empty list without
   * querying the server.
   */
  public static List<Index> indexes(Connection connection, Provider provider, Table table)
      throws CatalogException {
    if (table.kind() != Table.Kind.TABLE) {
      return List.of();
    }
    requireConnectedTo(connection, provider, table.container().database());
    var catalog = provider.dialect().catalog();
    var parts = query(
        connection,
        provider,
        catalog.indexes(),
        rows -> readIndex(rows, 0, table),
        table.container().name(),
        table.name());
    return mergeIndexes(parts);
  }

  /**
   * The indexes of several tables of one schema or database, keyed by table name, in batches of up
   * to {@value #BATCH_SIZE} tables per statement. Views and foreign tables get an empty list
   * without querying the server.
   *
   * @throws IllegalArgumentException if {@code container} does not fit the provider, or a table is
   *     not in {@code container}
   */
  public static Map<String, List<Index>> indexes(
      Connection connection, Provider provider, Container container, List<Table> tables)
      throws CatalogException {
    requireContainer(provider, container);
    var byName = indexTables(container, tables);
    if (byName.isEmpty()) {
      return Map.of();
    }
    var regular =
        byName.values().stream().filter(t -> t.kind() == Table.Kind.TABLE).toList();
    if (regular.isEmpty()) {
      return emptyEntries(byName.keySet());
    }
    requireConnectedTo(connection, provider, container.database());
    var catalog = provider.dialect().catalog();
    var grouped = new LinkedHashMap<String, List<Index>>();
    for (int from = 0; from < regular.size(); from += BATCH_SIZE) {
      var slice = regular.subList(from, Math.min(from + BATCH_SIZE, regular.size()));
      var read = query(
          connection,
          provider,
          catalog.indexesOf(slice.size()),
          rows -> {
            var name = rows.getString(1);
            var table = byName.get(name);
            return table == null ? null : new Named<>(name, readIndex(rows, 1, table));
          },
          batchParameters(container, slice));
      for (var item : read) {
        if (item != null) {
          grouped.computeIfAbsent(item.table(), _ -> new ArrayList<>()).add(item.value());
        }
      }
    }
    var result = LinkedHashMap.<String, List<Index>>newLinkedHashMap(byName.size());
    for (var name : byName.keySet()) {
      var parts = grouped.get(name);
      result.put(name, parts == null ? List.of() : mergeIndexes(parts));
    }
    return Collections.unmodifiableMap(result);
  }

  private static Column readColumn(ResultSet rows, int offset, Table table) throws SQLException {
    return new Column(
        table,
        rows.getString(offset + 1),
        rows.getString(offset + 2),
        rows.getBoolean(offset + 3),
        rows.getInt(offset + 4),
        rows.getString(offset + 5),
        rows.getBoolean(offset + 6));
  }

  private static ReadKey readForeignKey(
      ResultSet rows, int offset, boolean schemas, Database database, CatalogDialect catalog)
      throws SQLException {
    return new ReadKey(
        new ForeignKey(
            rows.getString(offset + 1),
            tableOf(
                schemas, database, catalog, rows.getString(offset + 2), rows.getString(offset + 3)),
            List.of(rows.getString(offset + 6)),
            tableOf(
                schemas, database, catalog, rows.getString(offset + 4), rows.getString(offset + 5)),
            List.of(rows.getString(offset + 7)),
            rule(rows.getString(offset + 8)),
            rule(rows.getString(offset + 9))),
        rows.getBoolean(offset + 10));
  }

  // A key of several columns comes as consecutive rows, one per pair of columns.
  private static List<ForeignKey> mergeForeignKeys(List<ReadKey> pairs) {
    var merged = new ArrayList<ReadKey>();
    for (var next : pairs) {
      var last = merged.isEmpty() ? null : merged.getLast();
      if (last != null
          && last.key().name().equals(next.key().name())
          && last.key().table().equals(next.key().table())) {
        merged.set(
            merged.size() - 1,
            new ReadKey(
                new ForeignKey(
                    last.key().name(),
                    last.key().table(),
                    concat(last.key().columns(), next.key().columns()),
                    last.key().referenced(),
                    concat(last.key().referencedColumns(), next.key().referencedColumns()),
                    last.key().onUpdate(),
                    last.key().onDelete()),
                last.maybePartial() && next.maybePartial()));
      } else {
        merged.add(next);
      }
    }
    return merged.stream()
        .filter(read -> !read.maybePartial())
        .map(ReadKey::key)
        .toList();
  }

  private static Index readIndex(ResultSet rows, int offset, Table table) throws SQLException {
    var column = rows.getString(offset + 2);
    return new Index(
        rows.getString(offset + 1),
        table,
        column == null ? List.of() : List.of(column),
        rows.getBoolean(offset + 3),
        rows.getBoolean(offset + 4),
        "",
        rows.getBoolean(offset + 5));
  }

  // An index of several columns comes as consecutive rows, one per key position.
  private static List<Index> mergeIndexes(List<Index> parts) {
    var merged = new ArrayList<Index>();
    for (var next : parts) {
      var last = merged.isEmpty() ? null : merged.getLast();
      if (last != null && last.name().equals(next.name())) {
        merged.set(
            merged.size() - 1,
            new Index(
                last.name(),
                last.table(),
                concat(last.columns(), next.columns()),
                last.unique(),
                last.primary(),
                last.detail(),
                last.partial()));
      } else {
        merged.add(next);
      }
    }
    return List.copyOf(merged);
  }

  private static void requireContainer(Provider provider, Container container) {
    if (hasSchemas(provider) != container instanceof Schema) {
      throw new IllegalArgumentException(provider.displayName() + " holds no tables in a "
          + container.getClass().getSimpleName());
    }
  }

  private static Map<String, Table> indexTables(Container container, List<Table> tables) {
    var byName = LinkedHashMap.<String, Table>newLinkedHashMap(tables.size());
    for (var table : tables) {
      if (!table.container().equals(container)) {
        throw new IllegalArgumentException(table.name() + " is not in " + container.name());
      }
      byName.putIfAbsent(table.name(), table);
    }
    return byName;
  }

  private static String[] batchParameters(Container container, List<Table> slice) {
    var parameters = new String[1 + slice.size()];
    parameters[0] = container.name();
    for (int i = 0; i < slice.size(); i++) {
      parameters[i + 1] = slice.get(i).name();
    }
    return parameters;
  }

  private static <T> Map<String, List<T>> emptyEntries(Iterable<String> names) {
    var map = new LinkedHashMap<String, List<T>>();
    for (var name : names) {
      map.put(name, List.of());
    }
    return Collections.unmodifiableMap(map);
  }

  /**
   * The functions and procedures of the schema, or of the database where the provider has no
   * schemas, by name and then by signature, each with its parameters in their order.
   *
   * @throws IllegalArgumentException as {@link #tables} does
   */
  public static List<Routine> routines(
      Connection connection, Provider provider, Container container) throws CatalogException {
    if (hasSchemas(provider) != container instanceof Schema) {
      throw new IllegalArgumentException(provider.displayName() + " holds no routines in a "
          + container.getClass().getSimpleName());
    }
    requireConnectedTo(connection, provider, container.database());
    if (!provider.sqlServer()) {
      return List.of();
    }
    record Part(String key, Routine routine, Routine.Parameter parameter) {}
    Row<Part> part = rows -> {
      var mode = rows.getString(8);
      var parameter = mode == null
          ? null
          : new Routine.Parameter(
              Objects.requireNonNullElse(rows.getString(6), ""),
              rows.getString(7),
              Routine.Mode.valueOf(mode));
      var routine = new Routine(
          container,
          rows.getString(1),
          Objects.requireNonNullElse(rows.getString(2), ""),
          switch (rows.getString(3)) {
            case "p" -> Routine.Kind.PROCEDURE;
            case "a" -> Routine.Kind.AGGREGATE;
            case "w" -> Routine.Kind.WINDOW;
            default -> Routine.Kind.FUNCTION;
          },
          Objects.requireNonNullElse(rows.getString(4), ""),
          List.of());
      return new Part(rows.getString(5), routine, parameter);
    };
    var parts = query(
        connection, provider, provider.dialect().routines().routines(), part, container.name());
    if (parts.isEmpty()) {
      requireExists(
          connection, provider, provider.dialect().catalog().containerExists(), container.name());
    }
    // A routine comes as consecutive rows, one per parameter.
    var routines = new ArrayList<Routine>();
    var parameters = new ArrayList<Routine.Parameter>();
    for (int i = 0; i < parts.size(); i++) {
      var next = parts.get(i);
      if (next.parameter() != null) {
        parameters.add(next.parameter());
      }
      if (i + 1 == parts.size() || !parts.get(i + 1).key().equals(next.key())) {
        var r = next.routine();
        routines.add(
            new Routine(r.container(), r.name(), r.signature(), r.kind(), r.returns(), parameters));
        parameters.clear();
      }
    }
    return List.copyOf(routines);
  }

  /**
   * The routine's source, its CREATE statement and the settings it was created under, as {@link
   * RoutineDialect#created} gives it, read as {@link Purpose#DEFINITION}.
   *
   * @throws CatalogException {@link Failure#NOT_FOUND} where the routine is no longer there, and
   *     {@link Failure#ACCESS_DENIED} where the server does not show its source to the user
   */
  public static Routine.Source source(Connection connection, Provider provider, Routine routine)
      throws CatalogException {
    requireConnectedTo(connection, provider, routine.container().database());
    var routines = provider.dialect().routines();
    var lookup = routines.source(routine);
    // A source withheld is a row whose statement is null; Optional keeps it apart from no row.
    var found = query(
        connection,
        provider,
        Purpose.DEFINITION,
        lookup.sql(),
        rows -> Optional.ofNullable(routines.created(rows)),
        lookup.parameters().toArray(String[]::new));
    if (found.isEmpty()) {
      throw new CatalogException(Failure.NOT_FOUND, routine.label(), null);
    }
    return found
        .getFirst()
        .orElseThrow(() -> new CatalogException(
            Failure.ACCESS_DENIED,
            "The server does not show the source of " + routine.label() + " to this user",
            null));
  }

  private static ForeignKey.Rule rule(String word) {
    return word == null ? null : ForeignKey.Rule.valueOf(word.replace(' ', '_'));
  }

  private static List<String> concat(List<String> first, List<String> second) {
    var both = new ArrayList<>(first);
    both.addAll(second);
    return both;
  }

  private static Table tableOf(
      boolean schemas, Database database, CatalogDialect catalog, String container, String name) {
    Container holder = schemas
        ? new Schema(database, container, catalog.systemSchema(container))
        : new Database(container, catalog.systemDatabase(container));
    return new Table(holder, name, Table.Kind.TABLE);
  }

  private static boolean hasSchemas(Provider provider) {
    return provider.supports(Capability.SCHEMAS, ServerVersion.UNKNOWN);
  }

  private static <T> List<T> systemLast(List<T> items, Predicate<T> system) {
    var sorted = new ArrayList<>(items);
    // A stable sort, so that the server's order holds within each part.
    sorted.sort(Comparator.comparing(system::test));
    return List.copyOf(sorted);
  }

  // A connection to one database would read its own database's content in place of the one
  // asked about.
  private static void requireConnectedTo(
      Connection connection, Provider provider, Database database) throws CatalogException {
    if (!provider.supports(Capability.CONNECTION_PER_DATABASE, ServerVersion.UNKNOWN)) {
      return;
    }
    String current;
    try {
      current = provider.dialect().connecting().catalog(connection);
    } catch (SQLException e) {
      throw failure(connection, provider, e);
    }
    if (!database.name().equals(current)) {
      throw new CatalogException(
          Failure.WRONG_DATABASE,
          "asked about " + database.name() + ", connected to " + current,
          null);
    }
  }

  private static void requireExists(
      Connection connection, Provider provider, String sql, String... names)
      throws CatalogException {
    if (query(connection, provider, sql, rows -> true, names).isEmpty()) {
      throw new CatalogException(Failure.NOT_FOUND, String.join(".", names), null);
    }
  }

  static <T> List<T> query(
      Connection connection, Provider provider, String sql, Row<T> row, String... parameters)
      throws CatalogException {
    return query(connection, provider, Purpose.CATALOG, sql, row, parameters);
  }

  // As the query above, recorded for the purpose given.
  private static <T> List<T> query(
      Connection connection,
      Provider provider,
      Purpose purpose,
      String sql,
      Row<T> row,
      String... parameters)
      throws CatalogException {
    try {
      return Journal.sql(
          provider,
          purpose,
          sql,
          read -> Outcome.rows(read.size()),
          () -> Query.run(connection, provider, sql, statement -> {
            for (var i = 0; i < parameters.length; i++) {
              statement.setString(i + 1, parameters[i]);
            }
            try (var rows = statement.executeQuery()) {
              var read = new ArrayList<T>();
              while (rows.next()) {
                read.add(row.read(rows));
              }
              return read;
            }
          }));
    } catch (QueryException e) {
      throw failure(e);
    }
  }

  private static CatalogException failure(
      Connection connection, Provider provider, SQLException thrown) {
    return failure(Query.failure(connection, provider, thrown));
  }

  private static CatalogException failure(QueryException e) {
    var failure = switch (e.failure()) {
      case CONNECTION_LOST -> Failure.CONNECTION_LOST;
      case NOT_FOUND -> Failure.NOT_FOUND;
      case ACCESS_DENIED -> Failure.ACCESS_DENIED;
      case CANCELLED -> Failure.CANCELLED;
      case ABORTED -> Failure.ABORTED;
      case COLUMNS_CHANGED, CLAUSE_REFUSED, OTHER -> Failure.OTHER;
    };
    return new CatalogException(failure, e.detail(), e.getCause());
  }
}
