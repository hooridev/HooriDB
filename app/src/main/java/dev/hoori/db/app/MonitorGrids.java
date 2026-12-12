package dev.hoori.db.app;

import static com.rethinkj.ui.El.col;

import com.rethinkj.ui.App;
import com.rethinkj.ui.El;
import com.rethinkj.ui.kit.Card;
import com.rethinkj.ui.kit.DataGrid;
import com.rethinkj.ui.kit.Format;
import com.rethinkj.ui.kit.GridTable;
import com.rethinkj.ui.kit.Icon;
import com.rethinkj.ui.kit.Symbol;
import com.rethinkj.ui.kit.Theme;
import dev.hoori.db.core.monitor.Block;
import dev.hoori.db.core.monitor.Counter;
import dev.hoori.db.core.monitor.ServerSession;
import dev.hoori.db.core.monitor.ServerVariable;
import java.math.BigDecimal;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.function.UnaryOperator;

/**
 * The grids of a server monitor's views: its sessions, variables, status counters and locks. Their
 * columns are typed, so that a header sorts ids and times as numbers and filters by the type; the
 * tab keeps each grid's widths, fitted once to the first rows, its sort keys and its filters, which
 * hold across reads.
 */
final class MonitorGrids {

  private MonitorGrids() {}

  /** The sessions' columns; the monitor's own session is marked. */
  static List<DataGrid.Column> sessionColumns(
      GridTable<ServerSession> table, GridColumns w, Theme t) {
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

  /** A session's key, by which a grid follows it: its id and start, as a server reuses ids. */
  static String key(ServerSession session) {
    return session.id() + "\n" + session.started();
  }

  /** The variables' columns, with where each comes from where the server tells. */
  static List<DataGrid.Column> variableColumns(
      GridTable<ServerVariable> table, GridColumns w, Theme t) {
    w.size(3);
    return List.of(
        table.column("Name", w.width(0, 12, t), Format.TEXT, ServerVariable::name),
        table.column("Value", w.width(1, 14, t), Format.TEXT, ServerVariable::value),
        table.column("Source", w.width(2, 8, t), Format.TEXT, ServerVariable::source));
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
  static List<DataGrid.Column> counterColumns(GridTable<Counter> table, GridColumns w, Theme t) {
    w.size(2);
    return List.of(
        table.column("Name", w.width(0, 12, t), Format.TEXT, Counter::name),
        table.column("Value", w.width(1, 8, t), COUNTER_VALUE, c -> CounterValue.of(c.value())));
  }

  /** The columns of the sessions that wait for a lock, beside the one that blocks each. */
  static List<DataGrid.Column> lockColumns(GridTable<Block> table, GridColumns w, Theme t) {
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

  static String key(Block block) {
    return String.join("\n", block.waiting(), block.blocking(), block.object(), block.mode());
  }

  static <T> El grid(MonitorPage<T> page, App<State> app) {
    return grid(page, app, UnaryOperator.identity());
  }

  /** Render the same ordered and filtered rows used by the count and selection. */
  static <T> El grid(
      MonitorPage<T> page, App<State> app, UnaryOperator<DataGrid.Options> customize) {
    var theme = Theme.CURRENT.get();
    var shown = page.shown(theme);
    var columns = page.columns(shown, theme);
    var grid = DataGrid.dataGrid(columns, shown.size(), customize.apply(page.options(app, shown)))
        .key(page.kind.name().toLowerCase(Locale.ROOT))
        .label(page.kind.title);
    var view = col().grow(1).minSize(0, 0).key("grid");
    var bar = DataGrid.filterBar(columns, page.filters, filters -> page.filters = filters);
    if (bar != null) {
      view.child(Card.filters(bar).shrink(0).key("filters"));
    }
    return view.child(grid.grow(1).defaultFocus());
  }

  /** The text as a whole number, null where it is none. */
  static Long number(String text) {
    return Format.LONG.parse(text).value();
  }

  /** A whole number grouped by thousands, as "1,234,567"; any other value as it is. */
  private static String grouped(String value) {
    var number = Format.BIG_INTEGER.parse(value).value();
    return number == null ? value : String.format(Locale.ROOT, "%,d", number);
  }
}
