package dev.hoori.db.core.catalog;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * The tables and foreign keys of an ER diagram: either the neighborhood of a SQL table along its
 * foreign keys (hop 1 in both directions, hops 2 up to {@code depth} outgoing only, capped at
 * {@link #LIMIT}), or all regular tables of one schema or schemaless database (when {@link #start}
 * is {@code null}, capped at {@link #CONTAINER_LIMIT}). Within each hop, outgoing keys come before
 * incoming ones and each group is sorted by schema (or database) and name, so the cut is
 * deterministic and falls on the outer ring; {@link #omitted} names the tables cut in that order.
 */
public record Neighborhood(
    Container container,
    Table start,
    int depth,
    List<Member> members,
    List<Table> unreadable,
    List<Table> omitted) {

  /** The smallest depth an ER diagram takes: direct neighbors of the start table. */
  public static final int MIN_DEPTH = 1;

  /** The largest depth an ER diagram takes. */
  public static final int MAX_DEPTH = 3;

  /** The depth an ER diagram opens with. */
  public static final int DEFAULT_DEPTH = 2;

  /** The maximum number of tables in one table-neighborhood diagram. */
  public static final int LIMIT = 50;

  /** The maximum number of tables in one schema or database diagram. */
  public static final int CONTAINER_LIMIT = 100;

  private static final Comparator<Table> TABLE_ORDER =
      Comparator.comparing((Table t) -> t.container().name()).thenComparing(Table::name);

  public Neighborhood {
    Objects.requireNonNull(container, "container");
    members = List.copyOf(members);
    unreadable = List.copyOf(unreadable);
    omitted = List.copyOf(omitted);
  }

  /**
   * Reads tables, columns, foreign keys and indexes from a catalog, per table (for the start table
   * with incoming keys and for single-table fallback) and in batches per container.
   */
  public interface Reader {

    List<Table> tables(Container container) throws CatalogException;

    List<Column> columns(Table table) throws CatalogException;

    List<ForeignKey> foreignKeys(Table table) throws CatalogException;

    List<Index> indexes(Table table) throws CatalogException;

    Map<String, List<Column>> columns(Container container, List<Table> tables)
        throws CatalogException;

    Map<String, List<ForeignKey>> outgoingKeys(Container container, List<Table> tables)
        throws CatalogException;

    Map<String, List<Index>> indexes(Container container, List<Table> tables)
        throws CatalogException;
  }

  /** Reports how many tables have been read out of the tables known so far. */
  @FunctionalInterface
  public interface Progress {

    Progress NONE = (_, _) -> {
      // No progress observer.
    };

    void at(int read, int total);
  }

  /**
   * One table in the neighborhood with its columns, outgoing foreign keys, indexes and the names of
   * columns covered alone by a non-partial unique index.
   */
  public record Member(
      Table table,
      List<Column> columns,
      List<ForeignKey> outgoing,
      List<Index> indexes,
      Set<String> uniqueColumns) {

    public Member {
      Objects.requireNonNull(table, "table");
      columns = List.copyOf(columns);
      outgoing = List.copyOf(outgoing);
      indexes = List.copyOf(indexes);
      uniqueColumns = Set.copyOf(uniqueColumns);
    }
  }

  // Identity by database, container and table name, independent of system flags or table kind.
  private record TableId(String database, String container, String name) {
    static TableId of(Table table) {
      return new TableId(
          table.container().database().name(), table.container().name(), table.name());
    }
  }

  private record Read(Member member, List<ForeignKey> allKeys) {}

  /**
   * Reads the neighborhood of {@code start} up to {@code depth} hops, capped at {@link #LIMIT}
   * tables.
   *
   * @throws IllegalArgumentException if {@code depth} is outside {@link #MIN_DEPTH}..{@link
   *     #MAX_DEPTH}
   * @throws CatalogException if reading {@code start} fails, or if a connection loss, cancellation
   *     or abort occurs while reading a neighbor
   */
  public static Neighborhood read(Reader reader, Table start, int depth) throws CatalogException {
    return read(reader, start, depth, LIMIT, Progress.NONE);
  }

  /**
   * As {@link #read(Reader, Table, int)}, with a caller-chosen table limit.
   *
   * @throws IllegalArgumentException if {@code depth} is outside {@link #MIN_DEPTH}..{@link
   *     #MAX_DEPTH} or {@code limit} is less than 1
   */
  public static Neighborhood read(Reader reader, Table start, int depth, int limit)
      throws CatalogException {
    return read(reader, start, depth, limit, Progress.NONE);
  }

  /**
   * As {@link #read(Reader, Table, int, int)}, reporting table progress as each batch completes.
   */
  public static Neighborhood read(
      Reader reader, Table start, int depth, int limit, Progress progress) throws CatalogException {
    Objects.requireNonNull(reader, "reader");
    Objects.requireNonNull(start, "start");
    Objects.requireNonNull(progress, "progress");
    if (depth < MIN_DEPTH || depth > MAX_DEPTH) {
      throw new IllegalArgumentException(
          "depth must be between " + MIN_DEPTH + " and " + MAX_DEPTH + ", was " + depth);
    }
    requireLimit(limit);

    progress.at(0, 1);
    var startRead = readMember(reader, start);
    var startId = TableId.of(start);
    var seen = new HashSet<TableId>();
    seen.add(startId);

    var members = new ArrayList<Member>();
    members.add(startRead.member());
    var unreadable = new ArrayList<Table>();
    var omitted = new LinkedHashMap<TableId, Table>();
    int done = 1;

    var frontier = List.of(startRead.member());
    for (int hop = 1; hop <= depth && !frontier.isEmpty(); hop++) {
      var candidates = candidates(hop, startId, startRead.allKeys(), frontier, seen);
      var next = new ArrayList<Member>();
      done = readCandidates(
          reader, candidates, limit, seen, members, next, unreadable, omitted, progress, done);
      frontier = next;
    }

    return new Neighborhood(
        start.container(), start, depth, members, unreadable, List.copyOf(omitted.values()));
  }

  /**
   * Reads all regular tables of {@code container}, sorted by name and capped at {@link
   * #CONTAINER_LIMIT}, with their outgoing foreign keys and indexes read in batches.
   */
  public static Neighborhood read(Reader reader, Container container) throws CatalogException {
    return read(reader, container, CONTAINER_LIMIT, Progress.NONE);
  }

  /**
   * As {@link #read(Reader, Container)}, with a caller-chosen table limit.
   *
   * @throws IllegalArgumentException if {@code limit} is less than 1
   */
  public static Neighborhood read(Reader reader, Container container, int limit)
      throws CatalogException {
    return read(reader, container, limit, Progress.NONE);
  }

  /**
   * As {@link #read(Reader, Container, int)}, reporting table progress as the read advances.
   */
  public static Neighborhood read(Reader reader, Container container, int limit, Progress progress)
      throws CatalogException {
    Objects.requireNonNull(reader, "reader");
    Objects.requireNonNull(container, "container");
    Objects.requireNonNull(progress, "progress");
    requireLimit(limit);

    checkInterrupted();
    var regular = reader.tables(container).stream()
        .filter(t -> t.kind() == Table.Kind.TABLE)
        .sorted(TABLE_ORDER)
        .toList();
    var seen = new HashSet<TableId>();
    var members = new ArrayList<Member>();
    var unreadable = new ArrayList<Table>();
    var omitted = new LinkedHashMap<TableId, Table>();
    readCandidates(reader, regular, limit, seen, members, null, unreadable, omitted, progress, 0);
    return new Neighborhood(container, null, 0, members, unreadable, List.copyOf(omitted.values()));
  }

  /** The ER diagram frame name for {@code table} relative to this diagram's container. */
  public String frame(Table table) {
    return frame(container, table);
  }

  /**
   * The ER diagram frame name for {@code table} when {@code container} is the diagram's container:
   * the schema name where the server has schemas, or empty for {@code container}'s own database and
   * the database name for any other database where the server has no schemas.
   */
  public static String frame(Container container, Table table) {
    if (container instanceof Schema) {
      return table.container().name();
    }
    return container.name().equals(table.container().name())
        ? ""
        : table.container().name();
  }

  /**
   * The ER diagram frame name for {@code table} when {@code start} is the start table, delegating
   * to {@link #frame(Container, Table)}.
   */
  public static String frame(Table start, Table table) {
    return frame(start.container(), table);
  }

  private static void requireLimit(int limit) {
    if (limit < 1) {
      throw new IllegalArgumentException("limit must be at least 1, was " + limit);
    }
  }

  // Reads candidates in batches up to the remaining table limit, recording anything beyond it as
  // omitted. Loops only when an unreadable table frees a slot while further candidates remain.
  private static int readCandidates(
      Reader reader,
      List<Table> candidates,
      int limit,
      Set<TableId> seen,
      List<Member> members,
      List<Member> next,
      List<Table> unreadable,
      Map<TableId, Table> omitted,
      Progress progress,
      int doneBefore)
      throws CatalogException {
    int done = doneBefore;
    int index = 0;
    while (index < candidates.size() && members.size() < limit) {
      int take = Math.min(limit - members.size(), candidates.size() - index);
      var slice = candidates.subList(index, index + take);
      index += take;
      for (var table : slice) {
        seen.add(TableId.of(table));
      }
      int total = done + slice.size();
      progress.at(done, total);
      done = readSlice(reader, slice, members, next, unreadable, progress, done, total);
    }
    for (int i = index; i < candidates.size(); i++) {
      var candidate = candidates.get(i);
      var id = TableId.of(candidate);
      seen.add(id);
      omitted.putIfAbsent(id, candidate);
    }
    return done;
  }

  // Reads a slice grouped by container via batch queries, then appends results in slice order.
  private static int readSlice(
      Reader reader,
      List<Table> slice,
      List<Member> members,
      List<Member> next,
      List<Table> unreadable,
      Progress progress,
      int doneBefore,
      int total)
      throws CatalogException {
    var byContainer = new LinkedHashMap<Container, List<Table>>();
    for (var table : slice) {
      byContainer.computeIfAbsent(table.container(), _ -> new ArrayList<>()).add(table);
    }
    var byId = new HashMap<TableId, Member>();
    int done = doneBefore;
    for (var entry : byContainer.entrySet()) {
      readBatch(reader, entry.getKey(), entry.getValue(), byId, unreadable, progress, done, total);
      done += entry.getValue().size();
      progress.at(done, total);
    }
    for (var table : slice) {
      var member = byId.get(TableId.of(table));
      if (member != null) {
        members.add(member);
        if (next != null) {
          next.add(member);
        }
      }
    }
    return done;
  }

  private static void readBatch(
      Reader reader,
      Container container,
      List<Table> batch,
      Map<TableId, Member> read,
      List<Table> unreadable,
      Progress progress,
      int doneBefore,
      int total)
      throws CatalogException {
    checkInterrupted();
    try {
      var cols = reader.columns(container, batch);
      var keys = reader.outgoingKeys(container, batch);
      var idxs = reader.indexes(container, batch);
      for (var table : batch) {
        var tableCols = cols.get(table.name());
        if (tableCols == null) {
          unreadable.add(table);
        } else {
          var tableKeys = keys.getOrDefault(table.name(), List.of());
          var tableIdxs = idxs.getOrDefault(table.name(), List.of());
          read.put(
              TableId.of(table),
              new Member(
                  table, tableCols, tableKeys, tableIdxs, uniqueColumns(tableCols, tableIdxs)));
        }
      }
    } catch (CatalogException e) {
      if (fatal(e) || Thread.currentThread().isInterrupted()) {
        throw e;
      }
      readIndividually(reader, batch, read, unreadable, progress, doneBefore, total);
    }
  }

  private static void readIndividually(
      Reader reader,
      List<Table> batch,
      Map<TableId, Member> read,
      List<Table> unreadable,
      Progress progress,
      int doneBefore,
      int total)
      throws CatalogException {
    int done = doneBefore;
    for (var table : batch) {
      var member = readNeighbor(reader, table, unreadable);
      if (member != null) {
        read.put(TableId.of(table), member);
      }
      progress.at(++done, total);
    }
  }

  // Next hop's tables not yet seen: outgoing keys first, then (at hop 1) incoming keys, each
  // group sorted by schema/database and name.
  private static List<Table> candidates(
      int hop,
      TableId startId,
      List<ForeignKey> startKeys,
      List<Member> frontier,
      Set<TableId> seen) {
    Map<TableId, Table> outgoing = new LinkedHashMap<>();
    for (var member : frontier) {
      for (var fk : member.outgoing()) {
        var target = fk.referenced();
        var id = TableId.of(target);
        if (!seen.contains(id)) {
          outgoing.putIfAbsent(id, target);
        }
      }
    }
    var ordered = new ArrayList<>(outgoing.values());
    ordered.sort(TABLE_ORDER);

    if (hop == 1) {
      ordered.addAll(incoming(startId, startKeys, seen, outgoing.keySet()));
    }
    return ordered;
  }

  // The tables that refer to the start table, not yet seen nor referred to, sorted.
  private static List<Table> incoming(
      TableId startId, List<ForeignKey> startKeys, Set<TableId> seen, Set<TableId> outgoing) {
    Map<TableId, Table> incoming = new LinkedHashMap<>();
    for (var fk : startKeys) {
      var id = TableId.of(fk.table());
      if (TableId.of(fk.referenced()).equals(startId)
          && !seen.contains(id)
          && !outgoing.contains(id)) {
        incoming.putIfAbsent(id, fk.table());
      }
    }
    var ordered = new ArrayList<>(incoming.values());
    ordered.sort(TABLE_ORDER);
    return ordered;
  }

  private static Read readMember(Reader reader, Table table) throws CatalogException {
    checkInterrupted();
    var columns = reader.columns(table);
    var keys = reader.foreignKeys(table);
    var indexes = reader.indexes(table);
    var tableId = TableId.of(table);
    var outgoing =
        keys.stream().filter(k -> TableId.of(k.table()).equals(tableId)).toList();
    var unique = uniqueColumns(columns, indexes);
    return new Read(new Member(table, columns, outgoing, indexes, unique), keys);
  }

  private static Member readNeighbor(Reader reader, Table table, List<Table> unreadable)
      throws CatalogException {
    checkInterrupted();
    try {
      return readMember(reader, table).member();
    } catch (CatalogException e) {
      if (fatal(e) || Thread.currentThread().isInterrupted()) {
        throw e;
      }
      unreadable.add(table);
      return null;
    }
  }

  private static void checkInterrupted() throws CatalogException {
    if (Thread.currentThread().isInterrupted()) {
      throw CatalogException.of(CatalogException.Failure.CANCELLED, "Cancelled");
    }
  }

  private static boolean fatal(CatalogException e) {
    return e.failure() == CatalogException.Failure.CONNECTION_LOST
        || e.failure() == CatalogException.Failure.CANCELLED
        || e.failure() == CatalogException.Failure.ABORTED;
  }

  private static Set<String> uniqueColumns(List<Column> columns, List<Index> indexes) {
    var names = HashSet.<String>newHashSet(columns.size());
    for (var column : columns) {
      names.add(column.name());
    }
    var unique = new LinkedHashSet<String>();
    for (var index : indexes) {
      if (index.unique()
          && !index.partial()
          && index.columns().size() == 1
          && names.contains(index.columns().getFirst())) {
        unique.add(index.columns().getFirst());
      }
    }
    return unique;
  }
}
