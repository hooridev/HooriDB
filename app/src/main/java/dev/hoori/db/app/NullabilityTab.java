package dev.hoori.db.app;

import static com.rethinkj.ui.El.col;
import static com.rethinkj.ui.El.row;
import static com.rethinkj.ui.kit.Button.Variant.PRIMARY;
import static com.rethinkj.ui.kit.Button.Variant.SECONDARY;
import static com.rethinkj.ui.kit.Button.button;

import com.rethinkj.ui.App;
import com.rethinkj.ui.El;
import com.rethinkj.ui.Style;
import com.rethinkj.ui.kit.Button;
import com.rethinkj.ui.kit.Callout;
import com.rethinkj.ui.kit.Card;
import com.rethinkj.ui.kit.Checkbox;
import com.rethinkj.ui.kit.DataGrid;
import com.rethinkj.ui.kit.Divider;
import com.rethinkj.ui.kit.EmptyState;
import com.rethinkj.ui.kit.Icon;
import com.rethinkj.ui.kit.Label;
import com.rethinkj.ui.kit.Menu;
import com.rethinkj.ui.kit.Progress;
import com.rethinkj.ui.kit.Segmented;
import com.rethinkj.ui.kit.Select;
import com.rethinkj.ui.kit.Symbol;
import com.rethinkj.ui.kit.TabGroups;
import com.rethinkj.ui.kit.Theme;
import dev.hoori.db.core.catalog.Container;
import dev.hoori.db.core.catalog.Database;
import dev.hoori.db.core.catalog.Schema;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.connect.ConnectionException;
import dev.hoori.db.core.nullability.CheckOptions;
import dev.hoori.db.core.nullability.ColumnInfo;
import dev.hoori.db.core.nullability.TableCandidate;
import dev.hoori.db.core.nullability.TableOutcome;
import dev.hoori.db.core.nullability.Verdict;
import dev.hoori.db.core.query.QueryException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Finds nullable columns of SQL tables that hold no {@code NULL} values, on a read-only session of
 * its own: lists tables with estimated sizes from the catalog first, leaves large tables unchecked
 * by default, and checks chosen tables one after another with per-statement timeouts, progress, and
 * immediate cancel.
 */
final class NullabilityTab implements Tab {

  static final String TITLE = "Check NOT NULL";

  private static final DataGrid.Align LEFT = MonitorGrids.LEFT;
  private static final DataGrid.Align RIGHT = MonitorGrids.RIGHT;
  private static final String TABLE = "Table";
  private static final String TIMED_OUT = "Timed out";
  private static final String CANCELLED = "Cancelled";
  private static final String FAILED = "Failed";

  /** Estimated rows above which a table is left unchecked by default. */
  static final long LARGE_TABLE_ROWS = 1_000_000L;

  /** Size above which a table whose rows the server does not estimate is left unchecked. */
  static final long LARGE_TABLE_BYTES = 256L * 1024 * 1024;

  private static final DateTimeFormatter ANALYZED_TIME =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ROOT);

  /** Selectable per-statement timeout choices. */
  enum Timeout {
    TEN_SECONDS("10 s", Duration.ofSeconds(10)),
    THIRTY_SECONDS("30 s", Duration.ofSeconds(30)),
    ONE_MINUTE("60 s", Duration.ofSeconds(60)),
    FIVE_MINUTES("5 min", Duration.ofMinutes(5)),
    NONE("No limit", Duration.ZERO);

    final String label;
    final Duration duration;

    Timeout(String label, Duration duration) {
      this.label = label;
      this.duration = duration;
    }
  }

  /** Filter over the checked column verdicts. */
  enum Filter {
    ALL("All"),
    CANDIDATES("Could be NOT NULL"),
    HAS_NULLS("Has NULLs"),
    OTHER("Blocked / Empty");

    final String title;

    Filter(String title) {
      this.title = title;
    }
  }

  static final List<Timeout> TIMEOUTS = List.of(Timeout.values());
  static final List<Filter> FILTERS = List.of(Filter.values());

  /** Why a call failed: a title and detail text. */
  record Problem(String title, String text) {}

  /** Target resolved for File menu / command palette invocation. */
  record Target(UUID id, Container container, Optional<Table> table) {}

  final UUID id;
  final Container container;
  final Optional<Table> table;

  Timeout timeout = Timeout.THIRTY_SECONDS;
  boolean ignoreStatistics;
  Filter filter = Filter.ALL;
  private final Menu.State timeoutMenu = new Menu.State();

  List<TableCandidate> candidates; // null until read
  boolean[] chosen = new boolean[0];
  final Map<Table, String> tableStatus = new LinkedHashMap<>();
  final List<TableOutcome.ColumnResult> results = new ArrayList<>();
  List<TableCandidate> queue = List.of();
  int done;
  boolean checked;
  boolean cancelled;
  boolean tried;
  Lane.Asked asked;
  private Lane.Asked checking;
  private String asking;
  Problem problem;

  final DataGrid.Selection tableSelection = new DataGrid.Selection(DataGrid.Mode.CELLS);
  final DataGrid.Selection resultSelection = new DataGrid.Selection(DataGrid.Mode.ROWS);
  private final MonitorGrids.GridState tableWidths = new MonitorGrids.GridState();
  private final MonitorGrids.GridState resultWidths = new MonitorGrids.GridState();

  private Lane lane;
  private char[] password;
  private boolean closed;
  private final State state;

  private NullabilityTab(State state, UUID id, Container container, Optional<Table> table) {
    this.state = state;
    this.id = id;
    this.container = container;
    this.table = table;
  }

  /** Opens or focuses the nullability check tab for a schema, schemaless database, or SQL table. */
  static NullabilityTab open(
      State s, UUID id, Container container, Optional<Table> table, TabGroups.Group<Tab> group) {
    for (var each : s.tabs.groups()) {
      for (int i = 0; i < each.tabs().size(); i++) {
        if (each.tabs().get(i) instanceof NullabilityTab x && x.matches(id, container, table)) {
          s.tabs.select(each, i);
          return x;
        }
      }
    }
    var targetGroup = group == null ? s.tabs.main().active() : group;
    var tab = new NullabilityTab(s, id, container, table);
    s.tabs.add(targetGroup, targetGroup.tabs().size(), tab);
    tab.readTables(s);
    return tab;
  }

  /** Opens from a resolved File / palette target. */
  static NullabilityTab open(State s, Target target, TabGroups.Group<Tab> group) {
    return open(s, target.id(), target.container(), target.table(), group);
  }

  /**
   * Resolves what File menu / command palette "Check NOT NULL" acts on: the selected regular SQL
   * table, schema, or schemaless database in the tree, or the active SQL table tab; {@code null}
   * when none is connected or applicable (never views, foreign tables, PG databases, or MongoDB).
   */
  static Target targetFor(State s, TabGroups.Group<Tab> group) {
    Target target = null;
    for (var node = group == s.tabs.main().active() ? s.selected : null;
        node != null && target == null;
        node = node.parent()) {
      target = switch (node) {
        case Node.OfTable(var connId, var tbl)
        when tbl.kind() == Table.Kind.TABLE ->
          new Target(connId, tbl.container(), Optional.of(tbl));
        case Node.OfSchema(var connId, var schema) -> new Target(connId, schema, Optional.empty());
        case Node.OfDatabase(var connId, var db)
        when !s.catalog.schemas(connId) -> new Target(connId, db, Optional.empty());
        default -> null;
      };
    }
    if (target == null
        && group.activeTab() instanceof TableTab x
        && x.table.kind() == Table.Kind.TABLE) {
      target = new Target(x.id, x.table.container(), Optional.of(x.table));
    }
    if (target == null) {
      return null;
    }
    var profile = s.profile(target.id());
    if (profile == null
        || profile.provider().keepsDocuments()
        || !s.catalog.connected(target.id())) {
      return null;
    }
    return target;
  }

  private boolean matches(UUID otherId, Container otherContainer, Optional<Table> otherTable) {
    return id.equals(otherId) && container.equals(otherContainer) && table.equals(otherTable);
  }

  String tabTitle(State s) {
    var profile = s.profile(id);
    return (profile == null ? "" : State.name(profile) + ": ") + TITLE + " – " + place();
  }

  String place() {
    if (table.isPresent()) {
      return container.name() + "." + table.get().name();
    }
    return switch (container) {
      case Schema(Database(var database, var _), var schema, var _) -> database + "." + schema;
      case Database(var database, var _) -> database;
    };
  }

  private String tableName(Table tbl) {
    return container instanceof Database && tbl.container() instanceof Schema(var _, var of, var _)
        ? of + "." + tbl.name()
        : tbl.name();
  }

  boolean busy() {
    return asked != null;
  }

  // Self-managed Tab hooks

  @Override
  public UUID managedConnection() {
    return id;
  }

  @Override
  public void endManaged(State s) {
    end(s);
  }

  @Override
  public void connectedManaged(State s, UUID connectedId) {
    if (id.equals(connectedId) && candidates == null) {
      readTables(s);
    }
  }

  @Override
  public void close() {
    closed = true;
    end(state);
  }

  // Session management

  private Optional<Lane> lane(State s) {
    if (lane != null && lane.broken()) {
      closeSession(s);
    }
    if (lane == null && !closed) {
      var session = s.catalog.browsingSession(s, id, container.database().name());
      if (session == null) {
        return Optional.empty();
      }
      password = session.password();
      lane = session.lane();
    }
    return Optional.ofNullable(lane);
  }

  void end(State s) {
    if (asked != null) {
      cancelled |= asked == checking;
      asked.cancel();
      asked = null;
      checking = null;
    }
    closeSession(s);
  }

  private void closeSession(State s) {
    if (lane != null) {
      s.close(lane, id, password, "the NOT NULL check session");
      lane = null;
      Arrays.fill(password, '\0');
      password = null;
    }
  }

  // Actions

  void readTables(State s) {
    if (asked != null) {
      return;
    }
    lane(s).ifPresent(session -> {
      problem = null;
      tried = false;
      asking = "Reading catalog metadata of " + place() + "…";
      var named = table.map(Table::name);
      asked = session.ask(
          s.app,
          "read nullability candidates of " + place(),
          Lane.Priority.VIEW,
          link -> link.nullabilityCandidates(container, named),
          read -> {
            asked = null;
            candidates = read;
            chosen = new boolean[read.size()];
            tableStatus.clear();
            for (int i = 0; i < read.size(); i++) {
              var c = read.get(i);
              chosen[i] = !c.columns().isEmpty() && !isLarge(c);
              tableStatus.put(c.table(), initialStatus(c));
            }
            tableSelection.reset();
          },
          error -> failed(s, error, "Could not read tables"));
    });
  }

  // A table the server has not estimated yet, as PostgreSQL's before its first ANALYZE, goes by its
  // size, and one of neither estimate counts as large.
  static boolean isLarge(TableCandidate candidate) {
    var rows = candidate.estimatedRows();
    if (rows.isPresent()) {
      return rows.getAsLong() > LARGE_TABLE_ROWS;
    }
    return candidate.estimatedBytes().orElse(Long.MAX_VALUE) > LARGE_TABLE_BYTES;
  }

  private static String initialStatus(TableCandidate candidate) {
    if (candidate.columns().isEmpty()) {
      return "No nullable columns";
    }
    if (isLarge(candidate)) {
      return "Large (unchecked)";
    }
    long statsRuledOut =
        candidate.columns().stream().filter(c -> c.statsNulls().isPresent()).count();
    long blocked =
        candidate.columns().stream().filter(ColumnInfo::blockedByForeignKey).count();
    if (statsRuledOut == 0 && blocked == 0) {
      return "Ready";
    }
    var parts = new ArrayList<String>();
    if (statsRuledOut > 0) {
      parts.add(statsRuledOut + " via stats");
    }
    if (blocked > 0) {
      parts.add(blocked + " FK blocked");
    }
    return String.join(", ", parts);
  }

  void chooseAll(boolean all) {
    if (candidates == null) {
      return;
    }
    for (int i = 0; i < chosen.length; i++) {
      chosen[i] = all && !candidates.get(i).columns().isEmpty();
    }
    tried = false;
  }

  private List<TableCandidate> chosenTables() {
    var list = new ArrayList<TableCandidate>();
    for (int i = 0; candidates != null && i < candidates.size(); i++) {
      if (chosen[i]) {
        list.add(candidates.get(i));
      }
    }
    return list;
  }

  void startCheck(State s) {
    if (asked != null) {
      return;
    }
    if (candidates == null) {
      readTables(s);
      return;
    }
    var selected = chosenTables();
    if (selected.isEmpty()) {
      tried = true;
      return;
    }
    tried = false;
    lane(s).ifPresent(session -> {
      problem = null;
      checked = true;
      cancelled = false;
      queue = selected;
      done = 0;
      results.clear();
      resultSelection.reset();
      for (var c : selected) {
        tableStatus.put(c.table(), "Queued");
      }
      var options =
          new CheckOptions(timeout.duration, ignoreStatistics, CheckOptions.DEFAULT_PROBE_LIMIT);
      nextTable(s, session, options);
    });
  }

  private void nextTable(State s, Lane session, CheckOptions options) {
    if (done >= queue.size()) {
      asked = null;
      checking = null;
      return;
    }
    var current = queue.get(done);
    tableStatus.put(current.table(), "Checking…");
    asking =
        "Checking " + tableName(current.table()) + " (" + (done + 1) + " of " + queue.size() + ")…";
    checking = session.ask(
        s.app,
        "check nullability of " + tableName(current.table()),
        Lane.Priority.VIEW,
        link -> link.checkNullability(current, options),
        outcome -> {
          results.addAll(outcome.results());
          tableStatus.put(current.table(), statusOf(outcome));
          done++;
          nextTable(s, session, options);
        },
        error -> failedCheck(s, current, error));
    asked = checking;
  }

  private static String statusOf(TableOutcome outcome) {
    if (outcome.error().isPresent()) {
      boolean timedOut = outcome.results().stream()
          .anyMatch(r -> r.verdict() instanceof Verdict.NotChecked(var reason, var _)
              && reason == Verdict.NotChecked.Reason.TIMED_OUT);
      return timedOut ? TIMED_OUT : FAILED;
    }
    long couldBe = outcome.results().stream()
        .filter(r -> r.verdict() instanceof Verdict.CouldBeNotNull)
        .count();
    return couldBe == 0 ? "Done" : "Done (" + couldBe + " NOT NULL)";
  }

  void cancel() {
    if (asked == null) {
      return;
    }
    boolean wasChecking = asked == checking;
    asked.cancel();
    asked = null;
    checking = null;
    if (wasChecking) {
      cancelled = true;
      for (int i = done; i < queue.size(); i++) {
        tableStatus.put(queue.get(i).table(), CANCELLED);
      }
    }
  }

  private void failedCheck(State s, TableCandidate current, Exception error) {
    if (error instanceof InterruptedException
        || (error instanceof QueryException qe
            && qe.failure() == QueryException.Failure.CANCELLED)) {
      asked = null;
      checking = null;
      cancelled = true;
      for (int i = done; i < queue.size(); i++) {
        tableStatus.put(queue.get(i).table(), CANCELLED);
      }
      return;
    }
    tableStatus.put(current.table(), FAILED);
    for (int i = done + 1; i < queue.size(); i++) {
      tableStatus.put(queue.get(i).table(), "Not checked");
    }
    failed(s, error, "Check failed on " + tableName(current.table()));
  }

  private void failed(State s, Exception error, String title) {
    asked = null;
    checking = null;
    if (error instanceof InterruptedException
        || (error instanceof QueryException qe
            && qe.failure() == QueryException.Failure.CANCELLED)) {
      return;
    }
    problem = new Problem(title, detail(error));
    if (lane != null && lane.broken()) {
      closeSession(s);
    }
  }

  private String detail(Exception error) {
    return ConsoleTab.words(
        password,
        switch (error) {
          case QueryException q -> q.detail().isEmpty() ? q.failure().toString() : q.detail();
          case ConnectionException c -> c.detail().isEmpty() ? c.failure().toString() : c.detail();
          default -> error.getMessage() == null ? error.toString() : error.getMessage();
        });
  }

  // View

  El view(State s, App<State> app) {
    Theme t = Theme.CURRENT.get();
    var profile = s.profile(id);
    String where = profile == null ? place() : State.name(profile) + ": " + place();
    El top = Card.toolbar(where, null, actions(s, t).toArray(El[]::new));
    El line = ConnectionColors.line(s.color(id));
    El content =
        col().grow(1).minSize(0, 0).child(top).child(line == null ? Divider.divider() : line);
    El note = note(s);
    if (note != null) {
      content.child(col().padding(t.space().m()).shrink(0).child(note).key("note"));
    }
    content.child(body(s, app, t));
    El count = Label.label(Label.Variant.MUTED, summary()).key("count").ellipsis();
    return content.child(Card.footer(count, footer(t)).key("footer"));
  }

  private List<El> actions(State s, Theme t) {
    var controls = new ArrayList<El>();
    controls.add(Select.select(TIMEOUTS, timeout, x -> x.label, timeoutMenu, x -> timeout = x)
        .key("timeout")
        .label("Timeout")
        .w(4 * t.size().control()));
    controls.add(Checkbox.checkbox(
            ignoreStatistics,
            "Re-check statistics",
            asked == null ? () -> ignoreStatistics = !ignoreStatistics : null)
        .key("ignore-stats"));
    controls.add(
        asked != null
            ? button(SECONDARY, "Cancel", this::cancel, Button.options().icon(Symbol.DISMISS))
                .key("cancel")
            : button(
                    PRIMARY,
                    "Check",
                    () -> startCheck(s),
                    Button.options().icon(Symbol.CHECKMARK_CIRCLE))
                .key("check"));
    return controls;
  }

  private El note(State s) {
    if (!s.catalog.connected(id)) {
      boolean connecting = s.catalog.active(id);
      var lost = s.catalog.lost(id);
      return Callout.callout(
          Callout.Kind.WARNING,
          connecting ? "Connecting…" : "Disconnected",
          lost != null ? CatalogTree.why(lost) : "Its connection is closed.",
          connecting
              ? new El[0]
              : new El[] {button(SECONDARY, "Connect", () -> s.catalog.connect(s, id))});
    }
    if (tried && chosenTables().isEmpty()) {
      return Callout.callout(
              Callout.Kind.WARNING, "Choose at least one table with nullable columns to check.", "")
          .key("invalid");
    }
    if (problem != null) {
      return Callout.callout(
              Callout.Kind.DANGER,
              problem.title(),
              problem.text(),
              button(SECONDARY, "Dismiss", () -> problem = null))
          .key("problem");
    }
    return null;
  }

  private El body(State s, App<State> app, Theme t) {
    if (candidates == null) {
      if (asked != null) {
        return col()
            .grow(1)
            .center()
            .gap(t.space().m())
            .role("status")
            .label(asking == null ? "Reading…" : asking)
            .key("waiting")
            .child(Progress.spinner())
            .child(Label.label(Label.Variant.MUTED, asking == null ? "Reading…" : asking));
      }
      return EmptyState.emptyState(
              Symbol.TABLE,
              "No tables read",
              "Tables and catalog metadata of " + place() + " are read before checking.",
              button(SECONDARY, "Read tables", () -> readTables(s)).key("read-tables"))
          .key("no-tables");
    }
    return col()
        .grow(1)
        .minSize(0, 0)
        .child(chooser(s, app, t))
        .child(Divider.divider())
        .child(col().grow(1).minSize(0, 0).child(resultsView(s, app, t)));
  }

  private El chooser(State s, App<State> app, Theme t) {
    var shown = List.copyOf(candidates);
    var w = tableWidths.size(6);
    var columns = new ArrayList<DataGrid.Column>();
    columns.add(MonitorGrids.column(w, 0, "Check", 4, LEFT, shown, _ -> "").view(i -> {
      var c = shown.get(i);
      boolean canToggle = asked == null && !c.columns().isEmpty();
      return Checkbox.checkbox(
              i < chosen.length && chosen[i],
              canToggle
                  ? () -> {
                    chosen[i] = !chosen[i];
                    tried = false;
                  }
                  : null)
          .label("Check " + tableName(c.table()));
    }));
    columns.add(MonitorGrids.column(w, 1, TABLE, 12, LEFT, shown, x -> tableName(x.table()))
        .cellIcon(i -> DataGrid.CellIcon.before(
            CatalogModel.tableIcon(s, id, shown.get(i).table()), Icon.Variant.MUTED)));
    columns.add(MonitorGrids.column(
        w, 2, "Nullable", 6, RIGHT, shown, x -> Integer.toString(x.columns().size())));
    columns.add(MonitorGrids.column(
        w,
        3,
        "Est. rows",
        7,
        RIGHT,
        shown,
        x -> x.estimatedRows().stream()
            .mapToObj(NullabilityTab::count)
            .findFirst()
            .orElse("")));
    columns.add(MonitorGrids.column(
        w,
        4,
        "Size",
        5,
        RIGHT,
        shown,
        x -> x.estimatedBytes().stream().mapToObj(Fetch::size).findFirst().orElse("")));
    columns.add(MonitorGrids.column(
        w, 5, "Status", 10, LEFT, shown, x -> tableStatus.getOrDefault(x.table(), "")));
    var options = MonitorGrids.options(w, tableSelection, app, shown, x -> tableName(x.table()));
    return col()
        .grow(1)
        .minSize(0, 0)
        .child(row()
            .padding(t.space().s(), t.space().m())
            .gap(t.space().s())
            .align(Style.Align.CENTER)
            .child(Label.label(Label.Variant.MUTED, sizesSummary())
                .key("sizes")
                .grow(1)
                .ellipsis())
            .child(button(SECONDARY, "All", asked == null ? () -> chooseAll(true) : null)
                .key("all-tables"))
            .child(button(SECONDARY, "None", asked == null ? () -> chooseAll(false) : null)
                .key("no-tables"))
            .child(button(
                    SECONDARY,
                    "Refresh",
                    asked == null ? () -> readTables(s) : null,
                    Button.options().icon(Symbol.ARROW_CLOCKWISE))
                .key("refresh-tables")))
        .child(DataGrid.dataGrid(columns, shown.size(), options)
            .key("tables")
            .label("Tables")
            .grow(1));
  }

  private El resultsView(State s, App<State> app, Theme t) {
    if (!checked) {
      return EmptyState.emptyState(
              Symbol.CHECKMARK_CIRCLE,
              "Find nullable columns that hold no NULL",
              "Uses catalog metadata, statistics, B-tree indexes, and a fast sample probe before"
                  + " scanning each chosen table at most once. Results hold only as of the scan.",
              null)
          .key("no-results");
    }
    var filtered = filteredResults();
    var header = row()
        .padding(t.space().s(), t.space().m())
        .gap(t.space().s())
        .align(Style.Align.CENTER)
        .child(Segmented.segmented(FILTERS, filter, x -> x.title, x -> filter = x)
            .key("filter")
            .label("Filter results"))
        .child(Label.label(
                Label.Variant.MUTED,
                "Results hold only as of the scan; HooriDB cannot see whether an application"
                    + " still writes NULL.")
            .grow(1)
            .ellipsis());
    if (filtered.isEmpty()) {
      return col()
          .grow(1)
          .minSize(0, 0)
          .child(header)
          .child(col()
              .grow(1)
              .center()
              .key("empty-results")
              .child(Label.label(
                  Label.Variant.MUTED,
                  asked != null ? "Checking tables…" : "No columns match this filter.")));
    }
    var h = resultWidths.size(5);
    var columns = new ArrayList<DataGrid.Column>();
    columns.add(MonitorGrids.column(h, 0, TABLE, 12, LEFT, filtered, x -> tableName(x.table())));
    columns.add(
        MonitorGrids.column(h, 1, "Column", 12, LEFT, filtered, x -> x.column().name()));
    columns.add(
        MonitorGrids.column(h, 2, "Type", 10, LEFT, filtered, x -> x.column().type()));
    columns.add(
        MonitorGrids.column(h, 3, "Default", 10, LEFT, filtered, NullabilityTab::defaultText)
            .cellIcon(i -> defaultIcon(filtered.get(i))));
    columns.add(MonitorGrids.column(
            h, 4, "Result", 18, LEFT, filtered, x -> verdictText(x.verdict(), s.zone))
        .cellIcon(i -> verdictIcon(filtered.get(i).verdict())));
    var options = MonitorGrids.options(
        h,
        resultSelection,
        app,
        filtered,
        x -> tableName(x.table()) + "\n" + x.column().name());
    return col()
        .grow(1)
        .minSize(0, 0)
        .child(header)
        .child(DataGrid.dataGrid(columns, filtered.size(), options)
            .key("results")
            .label("Results")
            .grow(1));
  }

  private List<TableOutcome.ColumnResult> filteredResults() {
    var out = new ArrayList<TableOutcome.ColumnResult>();
    for (var row : results) {
      if (matchesFilter(row.verdict())) {
        out.add(row);
      }
    }
    return List.copyOf(out);
  }

  private boolean matchesFilter(Verdict verdict) {
    return switch (filter) {
      case ALL -> true;
      case CANDIDATES -> verdict instanceof Verdict.CouldBeNotNull;
      case HAS_NULLS -> verdict instanceof Verdict.HasNulls;
      case OTHER ->
        verdict instanceof Verdict.BlockedByForeignKey
            || verdict instanceof Verdict.EmptyTable
            || verdict instanceof Verdict.NotChecked;
    };
  }

  private static String defaultText(TableOutcome.ColumnResult row) {
    return row.column().defaultValue().orElse("None");
  }

  private static DataGrid.CellIcon defaultIcon(TableOutcome.ColumnResult row) {
    if (row.verdict() instanceof Verdict.CouldBeNotNull
        && row.column().defaultValue().isEmpty()) {
      return DataGrid.CellIcon.before(Symbol.WARNING, Icon.Variant.WARNING);
    }
    return null;
  }

  static String verdictText(Verdict verdict, ZoneId zone) {
    return switch (verdict) {
      case Verdict.CouldBeNotNull(var source, var rows) -> couldBeText(source, rows.orElse(0));
      case Verdict.EmptyTable _ -> "Empty table (0 rows)";
      case Verdict.BlockedByForeignKey _ -> "Blocked by FK (SET NULL)";
      case Verdict.HasNulls(var evidence, var nulls, var analyzedAt) ->
        hasNullsText(evidence, nulls.orElse(0), analyzedAt, zone);
      case Verdict.NotChecked(var reason, var detail) -> notCheckedText(reason, detail);
    };
  }

  private static String couldBeText(Verdict.CouldBeNotNull.Source source, long rows) {
    return switch (source) {
      case SCAN -> "Could be NOT NULL (" + count(rows) + (rows == 1 ? " row)" : " rows)");
      case INDEX -> "Could be NOT NULL (index)";
    };
  }

  private static String hasNullsText(
      Verdict.HasNulls.Evidence evidence, long nulls, Optional<Instant> analyzedAt, ZoneId zone) {
    return switch (evidence) {
      case SCAN -> "Has NULLs (" + count(nulls) + ")";
      case PROBE -> "Has NULLs (probe)";
      case INDEX -> "Has NULLs (index)";
      case STATISTICS ->
        analyzedAt
            .map(at -> "Has NULLs (statistics, " + ANALYZED_TIME.format(at.atZone(zone)) + ")")
            .orElse("Has NULLs (statistics)");
    };
  }

  private static String notCheckedText(Verdict.NotChecked.Reason reason, String detail) {
    return switch (reason) {
      case UNCHECKED -> "Not checked";
      case TIMED_OUT -> TIMED_OUT;
      case CANCELLED -> CANCELLED;
      case FAILED -> detail.isEmpty() ? FAILED : FAILED + ": " + detail;
    };
  }

  // A number with its thousands grouped, as the estimates show.
  private static String count(long n) {
    return String.format(Locale.ROOT, "%,d", n);
  }

  private static DataGrid.CellIcon verdictIcon(Verdict verdict) {
    return switch (verdict) {
      case Verdict.CouldBeNotNull _ ->
        DataGrid.CellIcon.before(Symbol.CHECKMARK_CIRCLE, Icon.Variant.ACCENT);
      case Verdict.BlockedByForeignKey _, Verdict.EmptyTable _, Verdict.NotChecked _ ->
        DataGrid.CellIcon.before(Symbol.WARNING, Icon.Variant.WARNING);
      case Verdict.HasNulls _ -> null;
    };
  }

  String sizesSummary() {
    var selected = chosenTables();
    long rows = 0;
    long bytes = 0;
    long largeUnchecked = 0;
    for (int i = 0; candidates != null && i < candidates.size(); i++) {
      var c = candidates.get(i);
      if (chosen[i]) {
        rows += c.estimatedRows().orElse(0);
        bytes += c.estimatedBytes().orElse(0);
      } else if (isLarge(c)) {
        largeUnchecked++;
      }
    }
    var out = new StringBuilder(selected.size() + " of " + candidates.size() + " chosen");
    if (rows > 0) {
      out.append(", about ").append(count(rows)).append(" rows");
    }
    if (bytes > 0) {
      out.append(" in ").append(Fetch.size(bytes));
    }
    if (largeUnchecked > 0) {
      out.append(" (")
          .append(largeUnchecked)
          .append(largeUnchecked == 1 ? " large table unchecked)" : " large tables unchecked)");
    }
    return out.toString();
  }

  private String summary() {
    if (asked != null && asking != null) {
      return asking;
    }
    if (!checked) {
      return candidates == null ? "" : candidates.size() + " tables ready";
    }
    long couldBe = results.stream()
        .filter(r -> r.verdict() instanceof Verdict.CouldBeNotNull)
        .count();
    long withNulls =
        results.stream().filter(r -> r.verdict() instanceof Verdict.HasNulls).count();
    var text = couldBe + " could be NOT NULL · " + withNulls + " with NULLs";
    return cancelled ? text + " · Cancelled" : text;
  }

  private El[] footer(Theme t) {
    if (asked != null && checking != null && !queue.isEmpty() && done < queue.size()) {
      return new El[] {
        Progress.labeled(asking, (double) done / queue.size(), done + " of " + queue.size())
            .key("progress")
            .w(10 * t.size().control())
      };
    }
    return new El[0];
  }
}
