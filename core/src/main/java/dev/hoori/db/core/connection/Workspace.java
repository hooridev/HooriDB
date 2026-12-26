package dev.hoori.db.core.connection;

import dev.hoori.db.core.catalog.Neighborhood;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * What the user keeps in HooriDB: a tree of entries, connections, queries, ER diagrams and folders
 * of entries, each level in its order. An id is unique in the whole tree, among folders,
 * connections, queries and diagrams alike. A change makes a new workspace, which rebuilds the
 * folders on the way to what changed.
 */
public record Workspace(List<Workspace.Entry> entries) {

  public static final Workspace EMPTY = new Workspace(List.of());

  /**
   * How deep folders nest at most, counting a folder at the top as one: a save takes this many
   * and a few more ({@link WorkspaceStore}), so that a change within it never fails to be saved.
   */
  public static final int DEPTH = 240;

  /** Where an entry goes from the one it is moved to. */
  public enum Place {
    /** Before it, in its folder. */
    BEFORE,
    /** After it, in its folder. */
    AFTER,
    /** Last in it, a folder. */
    INTO
  }

  /** The language a query is written in: SQL, or the shell of a server of documents. */
  public enum Language {
    SQL,
    SHELL;

    /** The language of the provider's statements. */
    public static Language of(Provider provider) {
      return provider.keepsDocuments() ? SHELL : SQL;
    }
  }

  /** A part of the workspace: a folder, a connection, a query or an ER diagram. */
  public sealed interface Entry permits Folder, ConnectionProfile, Query, Diagram {
    UUID id();
  }

  /** A folder with a name, open or closed in the tree, of entries, folders among them. */
  public record Folder(UUID id, String name, boolean open, List<Entry> entries) implements Entry {
    public Folder {
      Objects.requireNonNull(id, "id");
      Objects.requireNonNull(name, "name");
      entries = List.copyOf(entries);
    }

    /** The connections it holds, its folders' too, from the top down. */
    public List<ConnectionProfile> connections() {
      return ofType(entries, ConnectionProfile.class);
    }

    /** The queries it holds, its folders' too, from the top down. */
    public List<Query> queries() {
      return ofType(entries, Query.class);
    }

    /** The ER diagrams it holds, its folders' too, from the top down. */
    public List<Diagram> diagrams() {
      return ofType(entries, Diagram.class);
    }
  }

  /** A query kept in the workspace, not bound to a connection, in SQL or the MongoDB shell. */
  public record Query(UUID id, String name, String text, Language language) implements Entry {
    public Query {
      Objects.requireNonNull(id, "id");
      Objects.requireNonNull(name, "name");
      Objects.requireNonNull(text, "text");
      Objects.requireNonNull(language, "language");
    }

    public Query withName(String name) {
      return new Query(id, name, text, language);
    }

    public Query withText(String text) {
      return new Query(id, name, text, language);
    }
  }

  /**
   * An ER diagram kept in the workspace, bound to a connection and either a start table or a whole
   * schema or database (when {@code table} is empty), with its depth, pinned table positions and
   * display modes.
   */
  public record Diagram(
      UUID id,
      String name,
      UUID connection,
      String database,
      String schema,
      String table,
      int depth,
      Map<String, Pin> pins,
      Mode mode,
      Map<String, Mode> modes)
      implements Entry {

    /** Where the user placed a table, in diagram coordinates. */
    public record Pin(double x, double y) {
      public Pin {
        if (!Double.isFinite(x) || !Double.isFinite(y)) {
          throw new IllegalArgumentException("a pin must be finite, was " + x + ", " + y);
        }
      }
    }

    /** How much of a table shows in the diagram: all columns, keys only or collapsed. */
    public enum Mode {
      ALL,
      KEYS,
      COLLAPSED
    }

    public Diagram {
      Objects.requireNonNull(id, "id");
      Objects.requireNonNull(name, "name");
      Objects.requireNonNull(connection, "connection");
      Objects.requireNonNull(database, "database");
      Objects.requireNonNull(schema, "schema");
      Objects.requireNonNull(table, "table");
      if (depth < Neighborhood.MIN_DEPTH || depth > Neighborhood.MAX_DEPTH) {
        throw new IllegalArgumentException("depth must be between "
            + Neighborhood.MIN_DEPTH
            + " and "
            + Neighborhood.MAX_DEPTH
            + ", was "
            + depth);
      }
      Objects.requireNonNull(pins, "pins");
      Objects.requireNonNull(mode, "mode");
      Objects.requireNonNull(modes, "modes");
      var copiedPins = LinkedHashMap.<String, Pin>newLinkedHashMap(pins.size());
      pins.forEach((k, v) ->
          copiedPins.put(Objects.requireNonNull(k, "pin key"), Objects.requireNonNull(v, "pin")));
      pins = Collections.unmodifiableMap(copiedPins);
      var copiedModes = LinkedHashMap.<String, Mode>newLinkedHashMap(modes.size());
      modes.forEach((k, v) -> {
        var key = Objects.requireNonNull(k, "mode key");
        var val = Objects.requireNonNull(v, "mode");
        if (val != mode) {
          copiedModes.put(key, val);
        }
      });
      modes = Collections.unmodifiableMap(copiedModes);
    }

    public Diagram withName(String name) {
      return new Diagram(id, name, connection, database, schema, table, depth, pins, mode, modes);
    }

    public Diagram withLayout(
        int depth, Map<String, Pin> pins, Mode mode, Map<String, Mode> modes) {
      return new Diagram(id, name, connection, database, schema, table, depth, pins, mode, modes);
    }
  }

  /**
   * @throws IllegalArgumentException if two entries have the same id
   */
  public Workspace {
    entries = List.copyOf(entries);
    var ids = all(entries).map(Entry::id).toList();
    if (new HashSet<>(ids).size() != ids.size()) {
      throw new IllegalArgumentException("Two entries have the same id");
    }
  }

  /** The connections from the top of the tree down: a folder's after the entries before it. */
  public List<ConnectionProfile> connections() {
    return ofType(entries, ConnectionProfile.class);
  }

  /** The queries from the top of the tree down: a folder's after the entries before it. */
  public List<Query> queries() {
    return ofType(entries, Query.class);
  }

  /** The ER diagrams from the top of the tree down: a folder's after the entries before it. */
  public List<Diagram> diagrams() {
    return ofType(entries, Diagram.class);
  }

  /** The workspace with the entry in place of the one of its id, or else last at the top. */
  public Workspace put(ConnectionProfile profile) {
    return putEntry(profile);
  }

  /** The workspace with the query in place of the entry of its id, or else last at the top. */
  public Workspace put(Query query) {
    return putEntry(query);
  }

  /** The workspace with the diagram in place of the entry of its id, or else last at the top. */
  public Workspace put(Diagram diagram) {
    return putEntry(diagram);
  }

  private Workspace putEntry(Entry entry) {
    var found = locate(entry.id());
    return found.isPresent() ? replace(found.get(), List.of(entry)) : append(entry);
  }

  private Workspace append(Entry entry) {
    var list = new ArrayList<>(entries);
    list.add(entry);
    return new Workspace(list);
  }

  /**
   * The workspace with the entry right after the one of the id, in its folder.
   *
   * @throws IllegalArgumentException if no entry has the id
   */
  public Workspace after(UUID id, Entry entry) {
    var at = require(id);
    return replace(at, List.of(at.entry(), entry));
  }

  /** Removes the entry and, for a folder, its contents. */
  public Workspace remove(UUID id) {
    return locate(id).map(at -> replace(at, List.of())).orElse(this);
  }

  /** The folder of the id, or null where no folder has it. */
  public Folder folder(UUID id) {
    return entry(id) instanceof Folder folder ? folder : null;
  }

  /** The query of the id, or null where no query has it. */
  public Query query(UUID id) {
    return entry(id) instanceof Query query ? query : null;
  }

  /** The ER diagram of the id, or null where no diagram has it. */
  public Diagram diagram(UUID id) {
    return entry(id) instanceof Diagram diagram ? diagram : null;
  }

  /**
   * The folders the entry of the id is in, from the top down: none for an entry at the top, null
   * where no entry has the id.
   */
  public List<Folder> path(UUID id) {
    return locate(id).map(Location::parents).orElse(null);
  }

  /** The containing folder, or null at the top level and for missing entries. */
  public UUID parentId(UUID id) {
    return locate(id).map(Location::parentId).orElse(null);
  }

  /** Opens all ancestors in one edit so the entry is visible in the tree. */
  public Workspace reveal(UUID id) {
    var at = require(id);
    if (at.parents().stream().allMatch(Folder::open)) {
      return this;
    }
    return rebuild(at, List.of(at.entry()), true);
  }

  /**
   * Whether the entry may go into the folder of the id, or at the top where the id is null,
   * without folders nesting deeper than {@link #DEPTH}; never where no folder has the id.
   */
  public boolean fits(UUID folder, Entry entry) {
    if (folder == null) {
      return fitsAt(0, height(entry));
    }
    return locate(folder).filter(at -> at.accepts(entry, Place.INTO)).isPresent();
  }

  /**
   * The workspace with the entry last in the folder of the id, or last at the top where it is
   * null.
   *
   * @throws IllegalArgumentException if no folder has the id, or folders would nest deeper than
   *     {@link #DEPTH}
   */
  public Workspace into(UUID folder, Entry entry) {
    if (folder == null && fits(null, entry)) {
      return append(entry);
    }
    var at = locate(folder)
        .filter(found -> found.accepts(entry, Place.INTO))
        .orElseThrow(() -> new IllegalArgumentException("The entry does not fit into " + folder));
    var parent = (Folder) at.entry();
    var children = new ArrayList<>(parent.entries());
    children.add(entry);
    return replace(at, List.of(new Folder(parent.id(), parent.name(), parent.open(), children)));
  }

  /**
   * A destination for {@link Place#INTO}, with its folder names from the top down. The top has
   * a null id and an empty path. An entry can fit even where it already is.
   */
  public record MoveTarget(UUID id, List<String> path, boolean current, boolean fits) {
    public MoveTarget {
      path = List.copyOf(path);
    }
  }

  /**
   * The top and every folder outside the entry's subtree, in workspace order. No targets for a
   * missing entry. Find the entry and measure its height once for all the destinations.
   */
  public List<MoveTarget> moveTargets(UUID id) {
    var targets = new ArrayList<MoveTarget>();
    locate(id)
        .ifPresent(from ->
            from.collectTargets(null, entries, height(from.entry()), new ArrayList<>(), targets));
    return List.copyOf(targets);
  }

  /**
   * Whether the entry of the id may go to the place at the target, which is null for the top with
   * {@link Place#INTO} alone: not to itself or into a folder of its own, into a folder only, and
   * without folders nesting deeper than {@link #DEPTH}.
   */
  public boolean canMove(UUID id, UUID target, Place place) {
    return locate(id).filter(at -> canMove(at.entry(), target, place)).isPresent();
  }

  private boolean canMove(Entry entry, UUID target, Place place) {
    if (target == null) {
      return place == Place.INTO && fits(null, entry);
    }
    if (entry.id().equals(target)) {
      return false;
    }
    return locate(target)
        .filter(at -> at.parents().stream().noneMatch(parent -> parent.id().equals(entry.id())))
        .filter(at -> at.accepts(entry, place))
        .isPresent();
  }

  /**
   * The workspace with the entry of the id moved to the place at the target, as {@link #canMove}
   * allows; with what it holds, where it is a folder.
   *
   * @throws IllegalArgumentException if it cannot move there
   */
  public Workspace move(UUID id, UUID target, Place place) {
    var from = locate(id)
        .filter(at -> canMove(at.entry(), target, place))
        .orElseThrow(() -> new IllegalArgumentException("The entry " + id + " cannot move there"));
    var entry = from.entry();
    var without = replace(from, List.of());
    return switch (place) {
      case BEFORE -> {
        var before = without.require(target);
        yield without.replace(before, List.of(entry, before.entry()));
      }
      case AFTER -> without.after(target, entry);
      case INTO -> without.into(target, entry);
    };
  }

  /**
   * The workspace with the folder of the id open or closed in the tree.
   *
   * @throws IllegalArgumentException if no folder has the id
   */
  public Workspace open(UUID id, boolean open) {
    var at = requireFolder(id);
    var folder = (Folder) at.entry();
    return replace(at, List.of(new Folder(id, folder.name(), open, folder.entries())));
  }

  /** Renames a folder, query or diagram without moving it. */
  public Workspace rename(UUID id, String name) {
    var at = require(id);
    Entry renamed = switch (at.entry()) {
      case Folder f -> new Folder(id, name, f.open(), f.entries());
      case Query q -> q.withName(name);
      case Diagram d -> d.withName(name);
      case ConnectionProfile _ ->
        throw new IllegalArgumentException("No folder, query or diagram has the id " + id);
    };
    return replace(at, List.of(renamed));
  }

  /** Replaces a folder with its children in their current order. */
  public Workspace dissolve(UUID id) {
    var at = requireFolder(id);
    return replace(at, ((Folder) at.entry()).entries());
  }

  private Location require(UUID id) {
    return locate(id).orElseThrow(() -> new IllegalArgumentException("No entry has the id " + id));
  }

  private Location requireFolder(UUID id) {
    return locate(id)
        .filter(at -> at.entry() instanceof Folder)
        .orElseThrow(() -> new IllegalArgumentException("No folder has the id " + id));
  }

  private Entry entry(UUID id) {
    return locate(id).map(Location::entry).orElse(null);
  }

  private record Location(Entry entry, List<Folder> parents) {
    UUID parentId() {
      return parents.isEmpty() ? null : parents.getLast().id();
    }

    boolean accepts(Entry child, Place place) {
      boolean into = place == Place.INTO;
      return (!into || entry instanceof Folder)
          && fitsAt(parents.size() + (into ? 1 : 0), height(child));
    }

    void collectTargets(
        UUID target,
        List<Entry> children,
        int height,
        List<String> path,
        List<MoveTarget> targets) {
      targets.add(new MoveTarget(
          target, path, Objects.equals(target, parentId()), fitsAt(path.size(), height)));
      for (var child : children) {
        if (child instanceof Folder folder && !folder.id().equals(entry.id())) {
          path.add(folder.name());
          collectTargets(folder.id(), folder.entries(), height, path, targets);
          path.removeLast();
        }
      }
    }
  }

  private static boolean fitsAt(int depth, int height) {
    return depth + height <= DEPTH;
  }

  private Optional<Location> locate(UUID id) {
    return id == null ? Optional.empty() : locate(entries, id, new ArrayList<>());
  }

  private static Optional<Location> locate(List<Entry> entries, UUID id, List<Folder> parents) {
    for (var entry : entries) {
      if (entry.id().equals(id)) {
        return Optional.of(new Location(entry, List.copyOf(parents)));
      }
      if (entry instanceof Folder folder) {
        parents.add(folder);
        var found = locate(folder.entries(), id, parents);
        if (found.isPresent()) {
          return found;
        }
        parents.removeLast();
      }
    }
    return Optional.empty();
  }

  // How many folders deep the entry reaches: none for a connection, one for an empty folder.
  private static int height(Entry entry) {
    return entry instanceof Folder f
        ? 1 + f.entries().stream().mapToInt(Workspace::height).max().orElse(0)
        : 0;
  }

  // Each entry, a folder before what it holds.
  private static Stream<Entry> all(List<Entry> entries) {
    return entries.stream()
        .flatMap(e -> e instanceof Folder folder
            ? Stream.concat(Stream.of(folder), all(folder.entries()))
            : Stream.of(e));
  }

  private static <T extends Entry> List<T> ofType(List<Entry> entries, Class<T> type) {
    return all(entries).filter(type::isInstance).map(type::cast).toList();
  }

  private Workspace replace(Location at, List<Entry> replacement) {
    return rebuild(at, replacement, false);
  }

  // Rebuild only the path to the root. Siblings outside this path keep their existing subtrees.
  private Workspace rebuild(Location at, List<Entry> replacement, boolean reveal) {
    Entry original = at.entry();
    for (var folder : at.parents().reversed()) {
      var children = splice(folder.entries(), original, replacement);
      replacement =
          List.of(new Folder(folder.id(), folder.name(), reveal || folder.open(), children));
      original = folder;
    }
    return new Workspace(splice(entries, original, replacement));
  }

  private static List<Entry> splice(List<Entry> entries, Entry original, List<Entry> replacement) {
    int index = entries.indexOf(original);
    var result = new ArrayList<>(entries);
    result.remove(index);
    result.addAll(index, replacement);
    return result;
  }
}
