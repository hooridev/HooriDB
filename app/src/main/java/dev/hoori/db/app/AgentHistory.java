package dev.hoori.db.app;

import com.rethinkj.ui.kit.DataGrid;
import dev.hoori.db.core.data.Field;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Completed actions for one session. Grid rows expire independently of their summaries. */
final class AgentHistory {
  private static final int KEPT_ROWS = 20;
  private static final int KEPT_ACTIONS = 200;
  static final String FAILED = "Failed";
  static final String CANCELLED = "Cancelled";
  static final String REJECTED = "Rejected";
  static final String EXPIRED = "Expired";
  static final String WITHDRAWN = "Withdrawn";
  static final String REFUSED = "Refused";
  private static final Set<String> UNSENT = Set.of(REJECTED, EXPIRED, WITHDRAWN, REFUSED);

  record Target(UUID connectionId, String database, String tool, String statement) {}

  record Summary(
      String outcome,
      int rowCount,
      long affectedRows,
      boolean truncated,
      Duration duration,
      String warnings) {
    Summary(String outcome, Duration duration) {
      this(outcome, -1, -1, false, duration, null);
    }
  }

  record Action(int number, Target target, Summary summary, Instant at, boolean autoApproved) {}

  static final class Grid {
    final List<Field> fields;
    final List<List<Object>> rows;
    final float[] widths;
    final DataGrid.Selection selection = new DataGrid.Selection(DataGrid.Mode.CELLS);
    final DataGrid.Fit fit = new DataGrid.Fit();
    final DataGrid.Find find = new DataGrid.Find();
    Cells.Moments momentsShown;

    Grid(List<Field> fields, List<List<Object>> rows) {
      this.fields = List.copyOf(fields);
      this.rows = List.copyOf(rows);
      widths = new float[this.fields.size()];
      Arrays.fill(widths, -1);
    }
  }

  private final List<Action> actions = new ArrayList<>();
  private final LinkedHashMap<Integer, Grid> grids = new LinkedHashMap<>();
  private int sequence;
  private int opened;

  List<Action> actions() {
    return Collections.unmodifiableList(actions);
  }

  void add(Target target, Summary summary, Instant at, boolean autoApproved, Grid rows) {
    var action = new Action(++sequence, target, summary, at, autoApproved);
    actions.add(action);
    if (rows != null) {
      grids.put(action.number(), rows);
      if (grids.size() > KEPT_ROWS) {
        release(grids.firstEntry().getKey());
      }
    }
    if (actions.size() > KEPT_ACTIONS) {
      release(actions.removeFirst().number());
    }
  }

  private void release(int number) {
    grids.remove(number);
    if (opened == number) {
      closeRows();
    }
  }

  Grid rows(Action action) {
    return grids.get(action.number());
  }

  boolean opened(Action action) {
    return action.number() == opened;
  }

  void toggle(Action action) {
    opened = opened(action) || rows(action) == null ? 0 : action.number();
  }

  void closeRows() {
    opened = 0;
  }

  /** Only a statement that reached the server can be a previous occurrence. */
  Action previous(Target target) {
    if (target.statement() != null) {
      for (var action : actions.reversed()) {
        if (target.equals(action.target()) && !UNSENT.contains(action.summary().outcome())) {
          return action;
        }
      }
    }
    return null;
  }

  void clear() {
    actions.clear();
    grids.clear();
    closeRows();
  }
}
