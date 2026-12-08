package dev.hoori.db.app;

import com.rethinkj.ui.kit.CommandPalette;
import com.rethinkj.ui.kit.FilterList;
import com.rethinkj.ui.kit.Icon;
import com.rethinkj.ui.kit.Symbol;
import com.rethinkj.ui.kit.TabGroups;
import dev.hoori.db.core.catalog.Container;
import dev.hoori.db.core.catalog.Database;
import dev.hoori.db.core.catalog.Schema;
import dev.hoori.db.core.connection.Color;
import dev.hoori.db.core.connection.ConnectionProfile;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Find from the palette: where no database is known, Find… asks for a connected connection and
 * then for one of its databases, or schemas, that the tree has read, in the palette's own steps;
 * and a text typed into the palette without a prefix is offered as a search of the objects of the
 * database or schema that Find would search.
 */
final class FindIn {

  /** The heading of the search of the typed text, after the tables and queries. */
  static final String GROUP = "Find";

  /** The first step's placeholder. */
  static final String CONNECTION = "Connection to search";

  /** The detail of the palette's search while the Find it would search in reads or searches. */
  static final String BUSY = "Its search is under way";

  private FindIn() {}

  /** Whether any connection is connected, of which Find… asks where none is known. */
  static boolean any(State s) {
    return !connected(s).isEmpty();
  }

  /** The profiles of the connected connections, in the order the tree has them. */
  private static List<ConnectionProfile> connected(State s) {
    return s.profiles.stream().filter(p -> s.catalog.connected(p.id())).toList();
  }

  /** Find… where no database is known: the palette of the window asks for the connection. */
  static void ask(State s, TabGroups.Group<Tab> group) {
    var connected = connected(s);
    var entries = new ArrayList<FilterList.Entry>(connected.size());
    for (var profile : connected) {
      var id = profile.id();
      var label = GoTo.label(profile, connected);
      var live = s.catalog.lives.get(id);
      var databases = live == null ? null : live.levels.get(new Node.Connection(id));
      Runnable choose = null;
      String detail;
      if (databases instanceof CatalogTree.Read) {
        choose = () -> askWhere(s, group, id, label);
        detail = profile.provider().displayName();
      } else if (databases instanceof CatalogTree.Reading) {
        detail = "Reading its databases…";
      } else {
        detail = "Its databases are not read";
      }
      var color = s.color(id);
      entries.add(FilterList.entry(label, choose)
          .key("connection\0" + id)
          .detail(detail)
          .leading(() -> GoTo.lead(color, Icon.icon(Symbol.DATABASE, Icon.Variant.MUTED))));
    }
    s.palette(group).ask(CommandPalette.Stage.choose(CONNECTION, entries, -1));
  }

  /**
   * The second step: the connection's databases, and the schemas the tree read of them, its own
   * database highlighted; system ones after the others.
   */
  private static void askWhere(State s, TabGroups.Group<Tab> group, UUID id, String label) {
    var own = new ArrayList<FilterList.Entry>();
    var system = new ArrayList<FilterList.Entry>();
    var color = s.color(id);
    String named = s.ownDatabase(id);
    int highlight = -1;
    for (var database : s.catalog.databasesRead(id)) {
      var into = database.system() ? system : own;
      if (database.name().equals(named) && !database.system()) {
        highlight = into.size();
      }
      into.add(where(s, group, id, database, color));
      for (var schema : s.catalog.schemas(id, database)) {
        (database.system() || schema.system() ? system : into)
            .add(where(s, group, id, schema, color));
      }
    }
    own.addAll(system);
    if (own.isEmpty()) {
      own.add(FilterList.entry("No databases", null).symbol(Symbol.INFO));
    }
    String placeholder =
        (s.catalog.schemas(id) ? "Database or schema of " : "Database of ") + label + " to search";
    s.palette(group).ask(CommandPalette.Stage.choose(placeholder, own, highlight));
  }

  private static FilterList.Entry where(
      State s, TabGroups.Group<Tab> group, UUID id, Container scope, Color color) {
    Icon icon = scope instanceof Schema ? Glyphs.SCHEMA : Symbol.DATABASE;
    String what = switch (scope) {
      case Database _ -> "Database";
      case Schema _ -> "Schema";
    };
    // The window's group in front when chosen: the one asked from may have left a split since.
    return FilterList.entry(
            FindTab.place(scope), () -> s.openFind(id, scope, group.frame().active()))
        .key(id + "\0" + FindTab.place(scope))
        .detail(what)
        .leading(() -> GoTo.lead(color, Icon.icon(icon, Icon.Variant.MUTED)));
  }

  /**
   * The palette's row that searches the objects of the scope for the text typed, which it opens
   * Find on, or the window's Find of the scope; not while that one reads or searches.
   */
  static FilterList.Entry entry(
      State s, TabGroups.Group<Tab> group, State.FindScope scope, String text) {
    var profile = s.profile(scope.id());
    var color = s.color(scope.id());
    String place = FindTab.place(scope.scope());
    boolean busy =
        s.finds(scope.id()).stream().anyMatch(x -> x.scope.equals(scope.scope()) && x.busy());
    String detail = profile == null ? "" : GoTo.label(profile, connected(s));
    return FilterList.entry(
            "Find “" + text + "” in " + place,
            busy ? null : () -> s.openFind(scope.id(), scope.scope(), group, text))
        .key("find\0" + scope.id() + "\0" + place)
        .detail(busy ? BUSY : detail)
        .group(GROUP)
        .leading(() -> GoTo.lead(color, Icon.icon(Symbol.SEARCH, Icon.Variant.MUTED)));
  }
}
