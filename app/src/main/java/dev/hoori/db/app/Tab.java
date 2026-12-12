package dev.hoori.db.app;

import com.rethinkj.ui.App;
import com.rethinkj.ui.El;
import java.util.UUID;

/**
 * What a tab holds: the rows of a table, a console's statements and their results, a server's
 * monitor, a comparison of two tables' rows, a routine's source, a view's definition, a search of
 * a database or schema, a copy of tables, the TypeScript types of tables, an ER diagram, or MCP
 * agents.
 */
sealed interface Tab extends ConnectionTarget
    permits TableTab,
        ConsoleTab,
        MonitorTab,
        SyncTab,
        RoutineTab,
        ViewTab,
        TransferTab,
        BrowsingTab,
        AgentsTab {

  /** A group can have no active tab, and some tabs have no single connection. */
  static UUID connectionOf(Tab tab) {
    return tab == null ? null : tab.connectionId();
  }

  /** A tab can report a modal dialog before its window is ready to build it. */
  @FunctionalInterface
  interface Overlay {
    El view(State state, App<State> app);
  }

  /** The next dialog to show when this tab is in front, or null while none is open. */
  default Overlay overlay() {
    return null;
  }

  /** The tab was closed: what it has under way ends, and nothing of it arrives any more. */
  void close();

  /** The workspace diagram id this tab is bound to, or null if not a saved diagram tab. */
  default UUID diagramId() {
    return null;
  }

  /**
   * The connection id of a self-managed browsing tab (such as a diagram) for lifecycle hooks in
   * {@link State}, or null for tabs that {@link State} manages directly.
   */
  default UUID managedConnection() {
    return null;
  }

  /** Ends any session held by a self-managed tab, on disconnect or exit. */
  default void endManaged() {
    // Only self-managed tabs hold sessions ended through this hook.
  }

  /** Notifies a self-managed tab that its connection connected anew. */
  default void connectedManaged(State s) {
    // Only self-managed tabs react through this hook.
  }
}
