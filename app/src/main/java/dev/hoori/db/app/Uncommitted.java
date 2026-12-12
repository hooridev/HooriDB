package dev.hoori.db.app;

import java.util.ArrayList;

/** The status of pending work and the first place that needs attention. */
record Uncommitted(Guard.Guarded first, String text) {
  static Uncommitted of(State s) {
    var tabs = s.guarded(null).stream().filter(t -> t.atStake(Guard.Scope.BOTH)).toList();
    if (tabs.isEmpty()) {
      return null;
    }
    int consoles = 0;
    int tables = 0;
    int routines = 0;
    int views = 0;
    int copies = 0;
    boolean run = false;
    int agentTx = 0;
    for (var tab : tabs) {
      switch (tab) {
        case ConsoleTab _ -> consoles++;
        case TableTab _ -> tables++;
        case RoutineTab _ -> routines++;
        case ViewTab _ -> views++;
        case TransferTab _ -> copies++;
        case FileRunDialog _ -> run = true;
        case Agents a -> agentTx = a.openTransactionCount();
      }
    }
    return new Uncommitted(
        tabs.getFirst(), describe(consoles, tables, routines, views, copies, run, agentTx));
  }

  /**
   * What the consoles, tables, routines, views, copies of tables, a file's run and agent
   * transactions that may hold uncommitted work, or run, say.
   */
  private static String describe(
      int consoles, int tables, int routines, int views, int copies, boolean run, int agentTx) {
    int n = consoles + tables + routines + views + copies;
    if (n == 0 && !run && agentTx > 0) {
      return agentTx == 1
          ? "1 agent transaction may hold uncommitted work"
          : agentTx + " agent transactions may hold uncommitted work";
    }
    if (n == 0 && agentTx == 0) {
      return "A file that runs in one transaction holds uncommitted work";
    }
    var alike = run || agentTx > 0 ? null : alike(n, consoles, tables, routines, views, copies);
    return alike != null ? alike : mixed(n, run, agentTx);
  }

  // What tabs of several kinds, a file's run and agent transactions at stake say together.
  private static String mixed(int n, boolean run, int agentTx) {
    var parts = new ArrayList<String>(3);
    if (n > 0) {
      parts.add(n + (n == 1 ? " tab" : " tabs"));
    }
    if (run) {
      parts.add("a file's run");
    }
    if (agentTx > 0) {
      parts.add(agentTx == 1 ? "1 agent transaction" : agentTx + " agent transactions");
    }
    return String.join(" and ", parts) + " may hold uncommitted work";
  }

  // What the n tabs at stake say where all of them are of one kind; null where they are not.
  private static String alike(
      int n, int consoles, int tables, int routines, int views, int copies) {
    if (n == consoles) {
      return consoles + (consoles == 1 ? " console may" : " consoles may")
          + " hold uncommitted work";
    }
    if (n == tables) {
      return tables + (tables == 1 ? " table has" : " tables have") + " uncommitted changes";
    }
    if (n == routines) {
      return routines + (routines == 1 ? " routine has" : " routines have") + " unsaved edits";
    }
    if (n == views) {
      return views + (views == 1 ? " view has" : " views have") + " edits not saved";
    }
    if (n == copies) {
      return copies == 1 ? "A copy of tables runs" : copies + " copies of tables run";
    }
    return null;
  }
}
