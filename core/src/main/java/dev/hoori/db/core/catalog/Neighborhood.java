package dev.hoori.db.core.catalog;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * The neighborhood of a SQL table along its foreign keys, for an ER diagram: hop 1 follows keys in
 * both directions (what the start table refers to and what refers to it), and hops 2 up to the
 * depth follow only outgoing keys from the tables already in scope. At most {@link #LIMIT} tables
 * are included; within a hop, outgoing keys come before incoming ones and each group is sorted by
 * schema (or database) and name, so the cut is deterministic and falls on the outer ring.
 */
public record Neighborhood(
    Table start, int depth, List<Member> members, List<Table> unreadable, int omitted) {

  /** The smallest depth an ER diagram takes: direct neighbors of the start table. */
  public static final int MIN_DEPTH = 1;

  /** The largest depth an ER diagram takes. */
  public static final int MAX_DEPTH = 3;

  /** The depth an ER diagram opens with. */
  public static final int DEFAULT_DEPTH = 2;

  /** The maximum number of tables in one diagram. */
  public static final int LIMIT = 50;

  private static final Comparator<Table> TABLE_ORDER =
      Comparator.comparing((Table t) -> t.container().name()).thenComparing(Table::name);

  public Neighborhood {
    Objects.requireNonNull(start, "start");
    members = List.copyOf(members);
    unreadable = List.copyOf(unreadable);
  }

  /** Reads one table's columns, foreign keys (both directions) and indexes from a catalog. */
  public interface Reader {

    List<Column> columns(Table table) throws CatalogException;

    List<ForeignKey> foreignKeys(Table table) throws CatalogException;

    List<Index> indexes(Table table) throws CatalogException;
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
    return read(reader, start, depth, LIMIT);
  }

  /**
   * As {@link #read(Reader, Table, int)}, with a caller-chosen table limit.
   *
   * @throws IllegalArgumentException if {@code depth} is outside {@link #MIN_DEPTH}..{@link
   *     #MAX_DEPTH} or {@code limit} is less than 1
   */
  public static Neighborhood read(Reader reader, Table start, int depth, int limit)
      throws CatalogException {
    Objects.requireNonNull(reader, "reader");
    Objects.requireNonNull(start, "start");
    if (depth < MIN_DEPTH || depth > MAX_DEPTH) {
      throw new IllegalArgumentException(
          "depth must be between " + MIN_DEPTH + " and " + MAX_DEPTH + ", was " + depth);
    }
    if (limit < 1) {
      throw new IllegalArgumentException("limit must be at least 1, was " + limit);
    }

    var startRead = readMember(reader, start);
    var startId = TableId.of(start);
    var seen = new HashSet<TableId>();
    seen.add(startId);

    var members = new ArrayList<Member>();
    members.add(startRead.member());
    var unreadable = new ArrayList<Table>();
    var omitted = new LinkedHashSet<TableId>();

    var frontier = List.of(startRead.member());
    for (int hop = 1; hop <= depth && !frontier.isEmpty(); hop++) {
      var candidates = candidates(hop, startId, startRead.allKeys(), frontier, seen);
      var next = new ArrayList<Member>();
      for (var candidate : candidates) {
        var id = TableId.of(candidate);
        seen.add(id);
        if (members.size() >= limit) {
          omitted.add(id);
        } else {
          var member = readNeighbor(reader, candidate, unreadable);
          if (member != null) {
            members.add(member);
            next.add(member);
          }
        }
      }
      frontier = next;
    }

    return new Neighborhood(start, depth, members, unreadable, omitted.size());
  }

  /**
   * The ER diagram frame name for {@code table} when {@code start} is the start table: the schema
   * name where the server has schemas, or empty for the start table's own database and the database
   * name for any other database where the server has no schemas.
   */
  public static String frame(Table start, Table table) {
    if (start.container() instanceof Schema) {
      return table.container().name();
    }
    return start.container().name().equals(table.container().name())
        ? ""
        : table.container().name();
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
    if (Thread.currentThread().isInterrupted()) {
      throw CatalogException.of(CatalogException.Failure.CANCELLED, "Cancelled");
    }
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
