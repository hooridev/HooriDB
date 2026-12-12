package dev.hoori.db.app;

import com.rethinkj.ui.App;
import com.rethinkj.ui.kit.DataGrid;
import com.rethinkj.ui.kit.GridTable;
import com.rethinkj.ui.kit.Theme;
import dev.hoori.db.core.query.QueryException;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.function.Predicate;

/** A monitor grid and the last successful read on its connection. Only the app thread changes it. */
final class MonitorPage<T> {
  /**
   * Why the view could not be read, in words for the user.
   *
   * @param lasting whether it stays until the user acts, as a lost connection or a refusal, which
   *     a callout says; a passing one, where the view shows what it read before, its status line
   */
  record Problem(String title, String text, boolean lasting) {

    Problem(String title, String text) {
      this(title, text, false);
    }
  }

  enum Kind {
    SESSIONS("Sessions", "sessions", "session"),
    VARIABLES("Variables", "variables", "variable"),
    STATUS("Status", "status counters", "counter"),
    LOCKS("Locks", "locks", "wait");

    final String title;
    final String what;
    final String unit;

    Kind(String title, String what, String unit) {
      this.title = title;
      this.what = what;
      this.unit = unit;
    }
  }

  @FunctionalInterface
  interface Columns<T> {
    List<DataGrid.Column> of(GridTable<T> table, GridColumns grid, Theme theme);
  }

  final Kind kind;
  private final GridColumns grid = new GridColumns();
  final DataGrid.Selection selection;
  private final Columns<T> build;
  private final Function<T, String> key;
  private List<DataGrid.SortKey> sort = List.of();
  private List<DataGrid.Filter> filters = List.of();
  private Predicate<T> group;
  private List<T> matching;
  private List<T> arranged;
  private List<T> rows = List.of();
  private Instant updated;
  private Problem problem;
  private boolean denied;
  private boolean unsupported;

  MonitorPage(Kind kind, DataGrid.Mode mode, Columns<T> build, Function<T, String> key) {
    this.kind = kind;
    this.selection = new DataGrid.Selection(mode);
    this.build = build;
    this.key = key;
  }

  /** A new connection can point at a different server. Keep the grid layout and filters. */
  void reset() {
    rows = List.of();
    matching = null;
    arranged = null;
    selection.clear();
    updated = null;
    problem = null;
    denied = false;
    unsupported = false;
  }

  void received(List<T> result) {
    rows = List.copyOf(result);
    matching = null;
    arranged = null;
    updated = Instant.now();
    problem = null;
    denied = false;
    unsupported = false;
  }

  /** An unsupported view is different from a supported view with no rows. */
  void receivedIfSupported(Optional<List<T>> result) {
    received(result.orElseGet(List::of));
    unsupported = result.isEmpty();
  }

  void failed(Exception error, String detail) {
    problem = switch (error) {
      case QueryException q
      when q.failure() == QueryException.Failure.ACCESS_DENIED -> {
        denied = true;
        yield new Problem(
            "Access denied",
            "The server does not let this user see its " + kind.what + "."
                + (detail.isEmpty() ? "" : "\n" + detail),
            true);
      }
      case QueryException q
      when q.failure() == QueryException.Failure.CANCELLED ->
        new Problem("Cancelled", "The server cancelled the read.");
      default -> new Problem("Could not be read", detail);
    };
  }

  Problem problem() {
    return problem;
  }

  void clearProblem() {
    problem = null;
  }

  Instant updated() {
    return updated;
  }

  boolean loaded() {
    return updated != null;
  }

  boolean unsupported() {
    return unsupported;
  }

  boolean readOnShow() {
    return !denied && (!loaded() || repeats());
  }

  boolean repeats() {
    return !denied && !unsupported && kind != Kind.VARIABLES;
  }

  String scheduleOff() {
    if (kind == Kind.VARIABLES) {
      return "The variables are read when shown first and by Refresh";
    }
    if (denied) {
      return "The server refused the " + kind.what + ". Use Refresh to try again";
    }
    return unsupported ? "The server does not tell who holds a lock" : null;
  }

  List<T> rows() {
    return rows;
  }

  /** Rows matching the column filters, before the session group narrows them. */
  List<T> matching(Theme theme) {
    if (matching == null) {
      var table = DataGrid.table(rows::get);
      var columns = build.of(table, grid, theme);
      matching = rows.stream()
          .filter(table.filter(columns, filters))
          .sorted(table.comparator(columns, sort))
          .toList();
    }
    return matching;
  }

  void group(Predicate<T> include) {
    group = include;
    arranged = null;
  }

  List<T> shown(Theme theme) {
    if (arranged == null) {
      var sorted = matching(theme);
      arranged = group == null ? sorted : sorted.stream().filter(group).toList();
    }
    return arranged;
  }

  List<DataGrid.Column> columns(List<T> shown, Theme theme) {
    return build.of(DataGrid.table(shown::get), grid, theme);
  }

  DataGrid.Options options(App<State> app, List<T> shown) {
    var options = kind == Kind.SESSIONS
        ? grid.resizable(selection, app, shown, key)
        : grid.options(selection, app, shown, key);
    return options.sort(sort, this::sortBy).filters(filters, this::filterBy);
  }

  private void sortBy(List<DataGrid.SortKey> keys) {
    sort = keys;
    matching = null;
    arranged = null;
  }

  List<DataGrid.Filter> filters() {
    return filters;
  }

  void filterBy(List<DataGrid.Filter> selected) {
    filters = selected;
    matching = null;
    arranged = null;
  }

  // The rows that the selection holds, each once. A stale selection has no usable rows.
  List<T> selectedRows(List<T> shown) {
    var indices = new TreeSet<Integer>();
    for (var range : selection.ranges()) {
      if (range.top() < 0 || range.bottom() >= shown.size()) {
        return List.of();
      }
      for (int row = range.top(); row <= range.bottom(); row++) {
        indices.add(row);
      }
    }
    return indices.stream().map(shown::get).toList();
  }

  T onlySelected(List<T> shown) {
    var selected = selectedRows(shown);
    return selected.size() == 1 ? selected.getFirst() : null;
  }

  String count(Theme theme) {
    if (!loaded() || unsupported) {
      return "";
    }
    int visible = shown(theme).size();
    int total = rows.size();
    var prefix = visible == total ? "" : String.format(Locale.ROOT, "%,d of ", visible);
    return prefix
        + String.format(Locale.ROOT, "%,d %s", total, total == 1 ? kind.unit : kind.unit + "s");
  }
}
