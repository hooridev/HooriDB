package dev.hoori.db.app;

import com.rethinkj.ui.App;
import com.rethinkj.ui.El;
import com.rethinkj.ui.kit.Icon;
import com.rethinkj.ui.kit.Symbol;
import com.rethinkj.ui.kit.Tabs;
import dev.hoori.db.core.catalog.Routine;
import dev.hoori.db.core.catalog.Table;
import java.util.UUID;

/** Content, tab labels and workspace targets for all tab types. */
final class WindowTabs {
  private WindowTabs() {}

  static El content(State s, App<State> app, Tab tab, boolean modal) {
    return switch (tab) {
      case null -> null;
      case TableTab x -> x.view(s, app);
      case ConsoleTab x -> x.view(s, app);
      case MonitorTab x -> x.view(s, app);
      case ViewTab x -> x.content(s, app);
      case TransferTab x -> x.view(s, app);
      case SyncTab x -> x.view(s, app);
      case RoutineTab x -> x.view(s, app);
      case FindTab x -> x.view(s, app);
      case TypesTab x -> x.view(s, app);
      case DiagramTab x -> x.view(s);
      case NullabilityTab x -> x.view(s, app);
      case AgentsTab x -> x.view(s, modal);
    };
  }

  static Tabs.Tab header(State s, Tab tab) {
    return switch (tab) {
      case TableTab x ->
        header(
            s,
            x,
            CatalogModel.tableIcon(s, x.id, x.table),
            x.atStake(),
            x.opening != null || x.counting != null || x.writingChanges(),
            x.path());
      case ConsoleTab x ->
        header(
            s,
            x,
            x.isQuery() ? Glyphs.query(x.queryLanguage) : Symbol.CODE,
            x.atStake(),
            x.busy(),
            x.database);
      case MonitorTab x -> header(s, x, Symbol.SERVER, false, x.busy());
      case ViewTab x -> viewHeader(s, x);
      case TransferTab x ->
        header(s, x, Symbol.COPY, false, x.busy(), x.source.database, x.source.schema);
      case SyncTab x ->
        header(
            s,
            x,
            Symbol.ARROW_SYNC,
            false,
            x.busy(),
            FindTab.place(x.table.container()),
            x.table.name());
      case RoutineTab x -> routineHeader(s, x);
      case FindTab x -> header(s, x, Symbol.SEARCH, false, x.busy(), x.place());
      case TypesTab x ->
        header(
            s,
            x,
            Symbol.BRACES,
            false,
            x.busy(),
            FindTab.place(x.container),
            x.table.map(Table::name).orElse(""));
      case DiagramTab x ->
        header(s, x, Symbol.SHAPES, false, x.busy(), x.database, x.schema, x.tableName);
      case NullabilityTab x ->
        header(
            s,
            x,
            Symbol.CHECKMARK_CIRCLE,
            false,
            x.busy(),
            FindTab.place(x.container),
            x.table.map(Table::name).orElse(""));
      case AgentsTab x -> new Tabs.Tab(x.tabTitle(s)).icon(Symbol.PLUG_CONNECTED);
    };
  }

  private static Tabs.Tab viewHeader(State s, ViewTab tab) {
    return header(
        s,
        tab,
        tab.view == null ? Glyphs.VIEW : Glyphs.table(tab.view.kind()),
        tab.edited(),
        tab.busy(),
        FindTab.place(tab.container),
        tab.view == null ? tab.name.strip() : tab.view.name());
  }

  private static Tabs.Tab routineHeader(State s, RoutineTab tab) {
    return header(
        s,
        tab,
        tab.routine != null && tab.routine.kind() == Routine.Kind.PROCEDURE
            ? Symbol.CODE
            : Symbol.MATH_FORMULA,
        tab.atStake(Guard.Scope.BOTH),
        tab.busy(),
        tab.path(),
        tab.routine == null ? "" : tab.name());
  }

  private static Tabs.Tab header(
      State s, Tab tab, Icon icon, boolean modified, boolean busy, String... path) {
    var id = tab.connectionId();
    return new Tabs.Tab(
        tab.tabTitle(s),
        true,
        modified,
        icon,
        ConnectionColors.hue(s.color(id)),
        busy,
        tip(s, id, path));
  }

  /**
   * A tab's tooltip: its connection's name, which alone of the connection it shows, and where in it
   * the tab is, the names joined by dots; either alone where the other is not known, as for a
   * connection that is gone; null for neither.
   */
  private static String tip(State s, UUID id, String... names) {
    var profile = s.profile(id);
    var label = new StringBuilder(profile == null ? "" : State.name(profile));
    var separator = label.isEmpty() ? "" : " · ";
    for (var name : names) {
      if (!name.isEmpty()) {
        label.append(separator).append(name);
        separator = ".";
      }
    }
    return label.isEmpty() ? null : label.toString();
  }

  // The tree's node of what the tab shows: its query, diagram, table or view, else its connection.
  static Node shown(Tab tab) {
    if (tab instanceof ConsoleTab console && console.queryId != null) {
      return new Node.Query(console.queryId);
    }
    if (tab.diagramId() != null) {
      return new Node.Diagram(tab.diagramId());
    }
    if (tab instanceof TableTab table) {
      return new Node.OfTable(table.id, table.table);
    }
    if (tab instanceof ViewTab view && view.view != null) {
      return new Node.OfTable(view.id, view.view);
    }
    var id = Tab.connectionOf(tab);
    return id == null ? null : new Node.Connection(id);
  }
}
