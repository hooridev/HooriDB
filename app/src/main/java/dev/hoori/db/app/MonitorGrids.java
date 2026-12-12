package dev.hoori.db.app;

import static com.rethinkj.ui.El.col;

import com.rethinkj.ui.App;
import com.rethinkj.ui.El;
import com.rethinkj.ui.kit.Card;
import com.rethinkj.ui.kit.DataGrid;
import com.rethinkj.ui.kit.Format;
import com.rethinkj.ui.kit.GridTable;
import com.rethinkj.ui.kit.Icon;
import com.rethinkj.ui.kit.Menu;
import com.rethinkj.ui.kit.Symbol;
import com.rethinkj.ui.kit.Theme;
import dev.hoori.db.core.monitor.Block;
import dev.hoori.db.core.monitor.Counter;
import dev.hoori.db.core.monitor.ServerSession;
import dev.hoori.db.core.monitor.ServerVariable;
import java.math.BigDecimal;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;
import java.util.function.IntConsumer;

/**
 * The grids of a server monitor's views: its sessions, variables, status counters and locks. Their
 * columns are typed, so that a header sorts ids and times as numbers and filters by the type; the
 * tab keeps each grid's widths, fitted once to the first rows, its sort keys and its filters, which
 * hold across reads.
 */
final class MonitorGrids {

  private MonitorGrids() {}

  /**
   * What a grid keeps across builds: its columns' widths, -1 where not set yet, whether they are
   * still to be fitted, and, where the app sorts and filters its rows, its sort keys and filters.
   */
  static final class GridState {
    float[] of;
    final DataGrid.Fit fit = new DataGrid.Fit();
    List<DataGrid.SortKey> sort = List.of();
    List<DataGrid.Filter> filters = List.of();
    // The last arrangement, kept while its rows, which a read replaces, its sort and filters stay.
    private List<?> from;
    private List<DataGrid.SortKey> sortedBy;
    private List<DataGrid.Filter> filteredBy;
    private List<?> arranged = List.of();

    GridState size(int columns) {
      if (of == null || of.length != columns) {
        of = new float[columns];
        Arrays.fill(of, -1);
      }
      return this;
    }

    /** The column's width as the user gave it, else that many controls wide. */
    float width(int index, float controls, Theme t) {
      return of[index] < 0 ? controls * t.size().control() : of[index];
    }

    /**
     * The rows the grid shows: those its filters keep, in the order of its sort keys; built anew
     * only where the rows, the sort keys or the filters changed, as a build asks for it each time.
     */
    @SuppressWarnings("unchecked") // the rows of a grid are always of one type
    <T> List<T> arranged(List<T> rows, Function<GridTable<T>, List<DataGrid.Column>> columns) {
      if (rows != from || !sort.equals(sortedBy) || !filters.equals(filteredBy)) {
        var table = DataGrid.table(rows::get);
        var typed = columns.apply(table);
        arranged = rows.stream()
            .filter(table.filter(typed, filters))
            .sorted(table.comparator(typed, sort))
            .toList();
        from = rows;
        sortedBy = sort;
        filteredBy = filters;
      }
      return (List<T>) arranged;
    }
  }

  /** The sessions' columns; the monitor's own session is marked. */
  static List<DataGrid.Column> sessionColumns(
      GridTable<ServerSession> table, GridState w, Theme t) {
    w.size(8);
    return List.of(
        table
            .column("ID", w.width(0, 4, t), Format.LONG.optional(), x -> number(x.id()))
            .cell(row -> table.row(row).id())
            .cellIcon(row -> table.row(row).own()
                ? DataGrid.CellIcon.before(Symbol.PERSON, Icon.Variant.ACCENT)
                    .tooltip("The monitor's own session")
                : null),
        table.column("User", w.width(1, 5, t), Format.TEXT, ServerSession::user),
        table.column("State", w.width(2, 6, t), Format.TEXT, ServerSession::state),
        table.column("Time", w.width(3, 4, t), Format.DURATION.optional(), ServerSession::elapsed),
        table.column("Statement", w.width(4, 16, t), Format.TEXT, ServerSession::statement),
        table.column("Waiting for", w.width(5, 6, t), Format.TEXT, ServerSession::waiting),
        table.column("Database", w.width(6, 5, t), Format.TEXT, ServerSession::database),
        table.column("Client", w.width(7, 8, t), Format.TEXT, ServerSession::client));
  }

  /** The sessions, a row each, as {@link GridState#arranged} shows them. */
  static El sessions(
      List<ServerSession> shown,
      GridState w,
      DataGrid.Selection selection,
      Runnable onSelect,
      Menu.State menu,
      List<Menu.Item> items,
      App<State> app) {
    var columns = sessionColumns(DataGrid.table(shown::get), w, Theme.CURRENT.get());
    var options = options(w, selection, app, shown, MonitorGrids::key)
        .onSelect(onSelect)
        .contextMenu(menu, items);
    return filtered(
        DataGrid.dataGrid(columns, shown.size(), arranging(options, w))
            .key("sessions")
            .label("Sessions"),
        columns,
        w);
  }

  /** A session's key, by which a grid follows it: its id and start, as a server reuses ids. */
  static String key(ServerSession session) {
    return session.id() + "\n" + session.started();
  }

  /** The variables' columns, with where each comes from where the server tells. */
  static List<DataGrid.Column> variableColumns(
      GridTable<ServerVariable> table, GridState w, Theme t) {
    w.size(3);
    return List.of(
        table.column("Name", w.width(0, 12, t), Format.TEXT, ServerVariable::name),
        table.column("Value", w.width(1, 14, t), Format.TEXT, ServerVariable::value),
        table.column("Source", w.width(2, 8, t), Format.TEXT, ServerVariable::source));
  }

  /** The variables, a row each, as {@link GridState#arranged} shows them. */
  static El variables(
      List<ServerVariable> shown, GridState w, DataGrid.Selection selection, App<State> app) {
    var columns = variableColumns(DataGrid.table(shown::get), w, Theme.CURRENT.get());
    var options = options(w, selection, app, shown, ServerVariable::name);
    return filtered(
        DataGrid.dataGrid(columns, shown.size(), arranging(options, w))
            .key("variables")
            .label("Variables"),
        columns,
        w);
  }

  /**
   * A status counter's value: a number sorts as one, before any text, such as ON, which sorts as
   * text; a filter finds both by their text, as shown.
   */
  record CounterValue(String text, BigDecimal number) implements Comparable<CounterValue> {

    private static final Comparator<CounterValue> ORDER = Comparator.comparing(
            CounterValue::number, Comparator.nullsLast(Comparator.<BigDecimal>naturalOrder()))
        .thenComparing(CounterValue::text);

    static CounterValue of(String text) {
      return new CounterValue(text, Format.DECIMAL.parse(text).value());
    }

    @Override
    public int compareTo(CounterValue other) {
      return ORDER.compare(this, other);
    }
  }

  /** A counter's value as the server tells it, a whole number grouped by thousands. */
  static final Format<CounterValue> COUNTER_VALUE =
      Format.of(v -> grouped(v.text()), CounterValue::of, "Expected a value");

  /** The status counters' columns. */
  static List<DataGrid.Column> counterColumns(GridTable<Counter> table, GridState w, Theme t) {
    w.size(2);
    return List.of(
        table.column("Name", w.width(0, 12, t), Format.TEXT, Counter::name),
        table.column("Value", w.width(1, 8, t), COUNTER_VALUE, c -> CounterValue.of(c.value())));
  }

  /** The status counters, a row each, as {@link GridState#arranged} shows them. */
  static El status(List<Counter> shown, GridState w, DataGrid.Selection selection, App<State> app) {
    var columns = counterColumns(DataGrid.table(shown::get), w, Theme.CURRENT.get());
    var options = options(w, selection, app, shown, Counter::name);
    return filtered(
        DataGrid.dataGrid(columns, shown.size(), arranging(options, w))
            .key("status")
            .label("Status"),
        columns,
        w);
  }

  /** The columns of the sessions that wait for a lock, beside the one that blocks each. */
  static List<DataGrid.Column> lockColumns(GridTable<Block> table, GridState w, Theme t) {
    w.size(4);
    return List.of(
        table
            .column("Waiting", w.width(0, 5, t), Format.LONG.optional(), b -> number(b.waiting()))
            .cell(row -> table.row(row).waiting()),
        table
            .column(
                "Blocked by", w.width(1, 5, t), Format.LONG.optional(), b -> number(b.blocking()))
            .cell(row -> table.row(row).blocking()),
        table.column("On", w.width(2, 12, t), Format.TEXT, Block::object),
        table.column("Mode", w.width(3, 8, t), Format.TEXT, Block::mode));
  }

  /**
   * The sessions that wait for a lock, as {@link GridState#arranged} shows them; activating a row
   * goes to the session that blocks.
   */
  static El locks(
      List<Block> shown,
      GridState w,
      DataGrid.Selection selection,
      IntConsumer onActivate,
      Menu.State menu,
      List<Menu.Item> items,
      App<State> app) {
    var columns = lockColumns(DataGrid.table(shown::get), w, Theme.CURRENT.get());
    Function<Block, String> key =
        b -> b.waiting() + "\n" + b.blocking() + "\n" + b.object() + "\n" + b.mode();
    var options =
        options(w, selection, app, shown, key).onActivate(onActivate).contextMenu(menu, items);
    return filtered(
        DataGrid.dataGrid(columns, shown.size(), arranging(options, w))
            .key("locks")
            .label("Locks"),
        columns,
        w);
  }

  /** The options with the grid's sort keys and filters in its headers, kept by the grid. */
  private static DataGrid.Options arranging(DataGrid.Options options, GridState w) {
    return options.sort(w.sort, keys -> w.sort = keys).filters(w.filters, f -> w.filters = f);
  }

  /**
   * The grid below the badges of its filters, where it has any, always in the same place, so that
   * it stays as it is as the first filter comes or the last goes.
   */
  private static El filtered(El grid, List<DataGrid.Column> columns, GridState w) {
    El view = col().grow(1).minSize(0, 0).key("grid");
    var bar = DataGrid.filterBar(columns, w.filters, f -> w.filters = f);
    if (bar != null) {
      view.child(Card.filters(bar).shrink(0).key("filters"));
    }
    return view.child(grid.grow(1).defaultFocus());
  }

  /** The text as a whole number, null where it is none. */
  static Long number(String text) {
    return Format.LONG.parse(text).value();
  }

  static final DataGrid.Align LEFT = DataGrid.Align.LEFT;
  static final DataGrid.Align RIGHT = DataGrid.Align.RIGHT;

  /**
   * The options of a grid of the items: its selection follows them by their keys as reads,
   * sorts and filters move them, it copies, keeps the widths the user gives, and fits its columns once.
   */
  static <T> DataGrid.Options options(
      GridState w,
      DataGrid.Selection selection,
      App<State> app,
      List<T> shown,
      Function<T, String> key) {
    long[] keys = shown.stream().mapToLong(x -> hash(key.apply(x))).toArray();
    return DataGrid.options()
        .compactMenus(true)
        .select(selection)
        .columnLines(true)
        .rowKey(row -> keys[row])
        .copy(app.clipboard())
        .onResize((c, width) -> w.of[c] = width)
        .fitColumns(w.fit);
  }

  // 64-bit FNV-1a: two items of one read that share it are too unlikely to matter.
  static long hash(String text) {
    long h = 0xcbf29ce484222325L;
    for (int i = 0; i < text.length(); i++) {
      h = (h ^ text.charAt(i)) * 0x100000001b3L;
    }
    return h;
  }

  /**
   * A column of text without a type, so its header shows no type's icon, at its width in the
   * widths, else that many controls wide; it is not sorted.
   */
  static <T> DataGrid.Column column(
      GridState w,
      int index,
      String title,
      float width,
      DataGrid.Align align,
      List<T> shown,
      Function<T, String> text) {
    float at = w.width(index, width, Theme.CURRENT.get());
    return new DataGrid.Column(title, at, align, false, false, row -> text.apply(shown.get(row)));
  }

  /** A whole number grouped by thousands, as "1,234,567"; any other value as it is. */
  static String grouped(String value) {
    var number = Format.BIG_INTEGER.parse(value).value();
    return number == null ? value : String.format(Locale.ROOT, "%,d", number);
  }
}
