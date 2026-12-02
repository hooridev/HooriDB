package dev.hoori.db.core.connection;

import dev.hoori.db.core.catalog.Neighborhood;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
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
      return Workspace.connections(entries);
    }

    /** The queries it holds, its folders' too, from the top down. */
    public List<Query> queries() {
      return Workspace.queries(entries);
    }

    /** The ER diagrams it holds, its folders' too, from the top down. */
    public List<Diagram> diagrams() {
      return Workspace.diagrams(entries);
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
    return connections(entries);
  }

  private static List<ConnectionProfile> connections(List<Entry> entries) {
    return all(entries)
        .filter(ConnectionProfile.class::isInstance)
        .map(ConnectionProfile.class::cast)
        .toList();
  }

  /** The queries from the top of the tree down: a folder's after the entries before it. */
  public List<Query> queries() {
    return queries(entries);
  }

  private static List<Query> queries(List<Entry> entries) {
    return all(entries).filter(Query.class::isInstance).map(Query.class::cast).toList();
  }

  /** The ER diagrams from the top of the tree down: a folder's after the entries before it. */
  public List<Diagram> diagrams() {
    return diagrams(entries);
  }

  private static List<Diagram> diagrams(List<Entry> entries) {
    return all(entries)
        .filter(Diagram.class::isInstance)
        .map(Diagram.class::cast)
        .toList();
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
    if (!contains(entry.id())) {
      var list = new ArrayList<>(entries);
      list.add(entry);
      return new Workspace(list);
    }
    return replace(entry.id(), old -> List.of(entry));
  }

  /**
   * The workspace with the entry right after the one of the id, in its folder.
   *
   * @throws IllegalArgumentException if no entry has the id
   */
  public Workspace after(UUID id, Entry entry) {
    if (!contains(id)) {
      throw new IllegalArgumentException("No entry has the id " + id);
    }
    return replace(id, old -> List.of(old, entry));
  }

  /** The workspace without the entry of the id, and without what it holds where it is a folder. */
  public Workspace remove(UUID id) {
    return replace(id, old -> List.of());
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
    return path(entries, id, new ArrayList<>());
  }

  /**
   * Whether the entry may go into the folder of the id, or at the top where the id is null,
   * without folders nesting deeper than {@link #DEPTH}; never where no folder has the id.
   */
  public boolean fits(UUID folder, Entry entry) {
    if (folder == null) {
      return height(entry) <= DEPTH;
    }
    var path = path(folder);
    return path != null && folder(folder) != null && path.size() + 1 + height(entry) <= DEPTH;
  }

  /**
   * The workspace with the entry last in the folder of the id, or last at the top where it is
   * null.
   *
   * @throws IllegalArgumentException if no folder has the id, or folders would nest deeper than
   *     {@link #DEPTH}
   */
  public Workspace into(UUID folder, Entry entry) {
    if (!fits(folder, entry)) {
      throw new IllegalArgumentException("The entry does not fit into " + folder);
    }
    if (folder == null) {
      var list = new ArrayList<>(entries);
      list.add(entry);
      return new Workspace(list);
    }
    return replace(folder, old -> {
      var f = (Folder) old;
      var list = new ArrayList<>(f.entries());
      list.add(entry);
      return List.of(new Folder(f.id(), f.name(), f.open(), list));
    });
  }

  /**
   * Whether the entry of the id may go to the place at the target, which is null for the top with
   * {@link Place#INTO} alone: not to itself or into a folder of its own, into a folder only, and
   * without folders nesting deeper than {@link #DEPTH}.
   */
  public boolean canMove(UUID id, UUID target, Place place) {
    var entry = entry(id);
    if (entry == null || id.equals(target) || target == null && place != Place.INTO) {
      return false;
    }
    UUID into = target;
    if (place != Place.INTO) {
      var path = path(target);
      if (path == null) {
        return false;
      }
      into = path.isEmpty() ? null : path.getLast().id();
    }
    if (into != null) {
      var above = path(into);
      if (above == null
          || into.equals(id)
          || above.stream().anyMatch(f -> f.id().equals(id))) {
        return false;
      }
    }
    return fits(into, entry);
  }

  /**
   * The workspace with the entry of the id moved to the place at the target, as {@link #canMove}
   * allows; with what it holds, where it is a folder.
   *
   * @throws IllegalArgumentException if it cannot move there
   */
  public Workspace move(UUID id, UUID target, Place place) {
    if (!canMove(id, target, place)) {
      throw new IllegalArgumentException("The entry " + id + " cannot move there");
    }
    var entry = entry(id);
    var without = remove(id);
    return switch (place) {
      case BEFORE -> without.replace(target, old -> List.of(entry, old));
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
    var f = existing(id);
    return replace(id, old -> List.of(new Folder(id, f.name(), open, f.entries())));
  }

  /**
   * The workspace with the folder, query or diagram of the id named anew.
   *
   * @throws IllegalArgumentException if no folder, query or diagram has the id
   */
  public Workspace rename(UUID id, String name) {
    return switch (entry(id)) {
      case Folder f -> replace(id, old -> List.of(new Folder(id, name, f.open(), f.entries())));
      case Query q -> replace(id, old -> List.of(q.withName(name)));
      case Diagram d -> replace(id, old -> List.of(d.withName(name)));
      case null, default ->
        throw new IllegalArgumentException("No folder, query or diagram has the id " + id);
    };
  }

  /**
   * The workspace without the folder of the id, and what it held in its place, one level up.
   *
   * @throws IllegalArgumentException if no folder has the id
   */
  public Workspace dissolve(UUID id) {
    var f = existing(id);
    return replace(id, old -> f.entries());
  }

  private Folder existing(UUID id) {
    var folder = folder(id);
    if (folder == null) {
      throw new IllegalArgumentException("No folder has the id " + id);
    }
    return folder;
  }

  private boolean contains(UUID id) {
    return entry(id) != null;
  }

  private Entry entry(UUID id) {
    return all(entries).filter(e -> e.id().equals(id)).findFirst().orElse(null);
  }

  // The folders above the entry of the id, after those above the entries; null where none has it,
  // as an empty list is the path of an entry at the top.
  private static List<Folder> path(List<Entry> entries, UUID id, List<Folder> above) {
    for (var entry : entries) {
      if (entry.id().equals(id)) {
        return List.copyOf(above);
      }
      if (entry instanceof Folder f) {
        above.add(f);
        var found = path(f.entries(), id, above);
        if (found != null) {
          return found;
        }
        above.removeLast();
      }
    }
    return null;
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

  // The entry of the id in its place, at any depth, replaced by what the function makes of it.
  private Workspace replace(UUID id, Function<Entry, List<Entry>> with) {
    return new Workspace(replace(entries, id, with));
  }

  private static List<Entry> replace(
      List<Entry> entries, UUID id, Function<Entry, List<Entry>> with) {
    var list = new ArrayList<Entry>();
    for (var entry : entries) {
      if (entry.id().equals(id)) {
        list.addAll(with.apply(entry));
      } else if (entry instanceof Folder(var folder, var name, var open, var inner)) {
        list.add(new Folder(folder, name, open, replace(inner, id, with)));
      } else {
        list.add(entry);
      }
    }
    return list;
  }
}
