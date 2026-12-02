package dev.hoori.db.app;

import static com.rethinkj.ui.El.el;
import static com.rethinkj.ui.El.row;

import com.rethinkj.ui.El;
import com.rethinkj.ui.Style;
import com.rethinkj.ui.kit.Icon;
import com.rethinkj.ui.kit.Progress;
import com.rethinkj.ui.kit.Symbol;
import com.rethinkj.ui.kit.Theme;
import com.rethinkj.ui.kit.Tree;
import dev.hoori.db.core.catalog.Container;
import dev.hoori.db.core.catalog.Database;
import dev.hoori.db.core.catalog.Routine;
import dev.hoori.db.core.catalog.Schema;
import dev.hoori.db.core.catalog.Table;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * The catalog's rows for the kit's tree, as the state holds them: the workspace's folders and
 * connections, and below a connection what the tree read of its server, or why it could not.
 */
record CatalogModel(Theme t, State s) implements Tree.Model<Node> {

  @Override
  public List<Node> roots() {
    return s.workspace().entries().stream().map(Node::of).toList();
  }

  @Override
  public Tree.Children<Node> children(Node node) {
    if (node instanceof Node.Folder(var id)) {
      var folder = s.folder(id);
      return Tree.ready(
          folder == null ? List.of() : folder.entries().stream().map(Node::of).toList());
    }
    if (node instanceof Node.Query || node instanceof Node.Diagram) {
      return Tree.ready(List.of());
    }
    var c = s.catalog;
    var live = c.lives.get(node.id());
    if (live == null) {
      return Tree.ready(List.of());
    }
    if (node instanceof Node.ForeignKeys(var id, var table)) {
      var keys = live.keys.get(table);
      var groups = new ArrayList<Node>(2);
      if (!ForeignKeys.outgoing(table, keys).isEmpty()) {
        groups.add(new Node.KeyGroup(id, table, false));
      }
      if (!ForeignKeys.incoming(table, keys).isEmpty()) {
        groups.add(new Node.KeyGroup(id, table, true));
      }
      return Tree.ready(groups);
    }
    if (node instanceof Node.KeyGroup(var id, var table, var incoming)) {
      var keys = live.keys.get(table);
      var matching =
          incoming ? ForeignKeys.incoming(table, keys) : ForeignKeys.outgoing(table, keys);
      return Tree.ready(matching.stream()
          .map(k -> (Node) new Node.OfKey(id, table, k, incoming))
          .toList());
    }
    if (node instanceof Node.OfKey) {
      return Tree.ready(List.of());
    }
    if (node instanceof Node.Indexes(var id, var table)) {
      var indexes = live.indexes.get(table);
      return Tree.ready(
          indexes == null
              ? List.of()
              : indexes.stream().map(i -> (Node) new Node.OfIndex(id, table, i)).toList());
    }
    if (node instanceof Node.OfIndex) {
      return Tree.ready(List.of());
    }
    if (CatalogTree.failedWhole(live, node)) {
      return CatalogTree.ended(live.phase)
          ? Tree.ready(List.of(new Node.Problem(node)))
          : Tree.loading(loading(node));
    }
    var level = live.levels.get(node);
    if (level instanceof CatalogTree.Read(var children)
        && CatalogTree.routines(live, node) instanceof Node.OfRoutines routines) {
      var all = new ArrayList<Node>(children.size() + 1);
      all.addAll(children);
      all.add(routines);
      return Tree.ready(all);
    }
    if (level instanceof CatalogTree.Read(var children)) {
      if (node instanceof Node.OfTable(var id, var table)) {
        var keys = live.keys.get(table);
        var indexes = live.indexes.get(table);
        boolean hasKeys = keys != null && !keys.isEmpty();
        boolean hasIndexes = indexes != null && !indexes.isEmpty();
        if (hasKeys || hasIndexes) {
          var all = new ArrayList<Node>(children.size() + 2);
          all.addAll(children);
          if (hasKeys) {
            all.add(new Node.ForeignKeys(id, table));
          }
          if (hasIndexes) {
            all.add(new Node.Indexes(id, table));
          }
          return Tree.ready(all);
        }
      }
      return Tree.ready(children);
    }
    if (level instanceof CatalogTree.NotRead || level instanceof CatalogTree.NotOpened) {
      return Tree.failed(c.problem(s, node).title(), CatalogTree.TRY_AGAIN, () -> c.retry(s, node));
    }
    return Tree.loading(loading(node));
  }

  @Override
  public boolean muted(Node node) {
    return switch (node) {
      case Node.OfDatabase n -> n.database().system();
      case Node.OfSchema n -> n.schema().system();
      case Node.OfTable n -> system(n.table());
      case Node.OfRoutines n -> system(n.container());
      case Node.OfRoutine n -> system(n.routine().container());
      default -> false;
    };
  }

  @Override
  public boolean isLeaf(Node node) {
    return node instanceof Node.Query
        || node instanceof Node.Diagram
        || node instanceof Node.OfColumn
        || node instanceof Node.OfKey
        || node instanceof Node.OfIndex
        || node instanceof Node.OfRoutine
        || node instanceof Node.Problem;
  }

  @Override
  public String label(Node node) {
    return s.catalog.label(s, node);
  }

  @Override
  public String detail(Node node) {
    return s.catalog.detail(s, node);
  }

  /** The text of the row below an open node whose children are on their way. */
  private String loading(Node node) {
    var live = s.catalog.lives.get(node.id());
    if (!(node instanceof Node.Connection) || live == null) {
      return "Loading…";
    }
    return switch (live.phase) {
      case Live.ForDriver _ -> "Waiting for the driver…";
      case Live.ForKeyring _ -> "Looking for the system keyring…";
      case Live.ReadingPassword _ -> "Reading the password…";
      case Live.ForPassword _ -> "Waiting for the password…";
      case Live.Connecting _ -> "Connecting…";
      default -> "Loading…";
    };
  }

  @Override
  public El icon(Node node) {
    return switch (node) {
      case Node.Folder(var id) ->
        icon(s.folderOpen(id) ? Symbol.FOLDER_OPEN : Symbol.FOLDER, false);
      case Node.Connection n -> connection(n);
      case Node.Query(var id) -> icon(Glyphs.query(s.query(id).language()), false);
      case Node.Diagram _ -> icon(Symbol.SHAPES, false);
      case Node.OfDatabase n -> icon(Symbol.DATABASE, n.database().system());
      case Node.OfSchema n -> icon(Glyphs.SCHEMA, n.schema().system());
      case Node.OfTable n -> icon(tableIcon(s, n.id(), n.table()), system(n.table()));
      case Node.OfColumn n -> columnIcon(n);
      case Node.ForeignKeys _ -> icon(Symbol.LINK, false);
      case Node.KeyGroup n -> icon(n.incoming() ? Symbol.ARROW_LEFT : Symbol.ARROW_RIGHT, false);
      case Node.OfKey _ -> icon(Symbol.LINK, false);
      case Node.Indexes _ -> icon(Symbol.KEY_MULTIPLE, false);
      case Node.OfIndex n ->
        n.index().primary()
            ? Icon.icon(Symbol.KEY, Icon.Variant.WARNING)
            : icon(Symbol.KEY_MULTIPLE, false);
      case Node.OfRoutines n -> icon(Symbol.BRACES, system(n.container()));
      case Node.OfRoutine n ->
        icon(
            n.routine().kind() == Routine.Kind.PROCEDURE ? Symbol.CODE : Symbol.MATH_FORMULA,
            system(n.routine().container()));
      case Node.Problem n -> Icon.icon(Symbol.ERROR_CIRCLE, Icon.Variant.DANGER);
    };
  }

  /** A table's icon, in the tree and on its tab: its kind's, or a collection's. */
  static Icon tableIcon(State s, UUID id, Table table) {
    var profile = s.profile(id);
    return table.kind() == Table.Kind.TABLE
            && profile != null
            && profile.provider().keepsDocuments()
        ? Glyphs.COLLECTION
        : Glyphs.table(table.kind());
  }

  // The key's color says the primary key, the blue arrow at its corner a foreign key.
  private El columnIcon(Node.OfColumn n) {
    boolean primary = n.column().keyPosition() > 0;
    if (ForeignKeys.isOutgoingColumn(
        n.column(), s.catalog.foreignKeys(n.id(), n.column().table()))) {
      return Icon.icon(Glyphs.foreignKey(), primary ? Icon.Variant.WARNING : Icon.Variant.MUTED);
    }
    if (primary) {
      return Icon.icon(Symbol.KEY, Icon.Variant.WARNING);
    }
    // A field of documents that holds only subdocuments or only arrays, where it has a value.
    return switch (n.column().type().replace(" | null", "")) {
      case "object" -> icon(Symbol.BRACES, false);
      case "array" -> icon(Glyphs.ARRAY, false);
      default -> icon(Symbol.COLUMN_SINGLE, false);
    };
  }

  // A system object's icon is quieter too, as its name is muted.
  private El icon(Icon symbol, boolean system) {
    return Icon.icon(symbol, system ? Icon.Variant.DISABLED : Icon.Variant.MUTED);
  }

  private static boolean system(Table table) {
    return system(table.container());
  }

  private static boolean system(Container container) {
    return switch (container) {
      case Database d -> d.system();
      case Schema x -> x.system();
    };
  }

  // The kind of server is the row's muted text; the logo stays calm while the trailing mark says
  // whether the connection is live or connecting.
  El connection(Node.Connection n) {
    var live = s.catalog.lives.get(n.id());
    Live.Phase phase = live == null ? null : live.phase;
    var profile = s.profile(n.id());
    Icon logo = profile == null ? Symbol.SERVER : Logos.plain(profile.provider());
    El icon = switch (phase) {
      case Live.Connected _ -> Icon.icon(logo, Icon.Variant.NORMAL);
      case Live.Failed _, Live.Lost _ -> Icon.icon(logo, Icon.Variant.DANGER);
      case null, default -> Icon.icon(logo, Icon.Variant.MUTED);
    };
    return row()
        .gap(t.space().s())
        .align(Style.Align.CENTER)
        .child(ConnectionColors.mark(s.color(n.id())))
        .child(icon);
  }

  @Override
  public El trailing(Node node) {
    if (!(node instanceof Node.Connection n)) {
      return null;
    }
    var live = s.catalog.lives.get(n.id());
    if (live == null) {
      return null;
    }
    float dot = Math.max(t.size().dot() + t.space().xs(), 6);
    return switch (live.phase) {
      case Live.Connected _ ->
        el().size(dot, dot).radius(dot / 2).fill(t.status().success()).shrink(0);
      case Live.Failed _, Live.Lost _ ->
        el().size(dot, dot).radius(dot / 2).fill(t.status().danger()).shrink(0);
      default -> CatalogTree.ended(live.phase) ? null : Progress.spinner().label("Connecting");
    };
  }
}
