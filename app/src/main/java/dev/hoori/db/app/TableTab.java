package dev.hoori.db.app;

import static com.rethinkj.ui.El.col;
import static com.rethinkj.ui.El.row;
import static com.rethinkj.ui.kit.Button.Variant.GHOST;
import static com.rethinkj.ui.kit.Button.Variant.SECONDARY;
import static com.rethinkj.ui.kit.Button.button;

import com.rethinkj.ui.App;
import com.rethinkj.ui.El;
import com.rethinkj.ui.FieldState;
import com.rethinkj.ui.Key;
import com.rethinkj.ui.Len;
import com.rethinkj.ui.Side;
import com.rethinkj.ui.Style;
import com.rethinkj.ui.kit.Breadcrumb;
import com.rethinkj.ui.kit.Button;
import com.rethinkj.ui.kit.Callout;
import com.rethinkj.ui.kit.Card;
import com.rethinkj.ui.kit.Completion;
import com.rethinkj.ui.kit.ConditionBuilder;
import com.rethinkj.ui.kit.DataGrid;
import com.rethinkj.ui.kit.Divider;
import com.rethinkj.ui.kit.EmptyState;
import com.rethinkj.ui.kit.Format;
import com.rethinkj.ui.kit.Label;
import com.rethinkj.ui.kit.Menu;
import com.rethinkj.ui.kit.Progress;
import com.rethinkj.ui.kit.Symbol;
import com.rethinkj.ui.kit.TextField;
import com.rethinkj.ui.kit.Theme;
import com.rethinkj.ui.kit.Toolbar;
import com.rethinkj.ui.kit.Tooltip;
import dev.hoori.db.core.catalog.CatalogException;
import dev.hoori.db.core.catalog.Column;
import dev.hoori.db.core.catalog.Index;
import dev.hoori.db.core.catalog.Schema;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.connect.ConnectionException;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.data.Changes;
import dev.hoori.db.core.data.ColumnFilter;
import dev.hoori.db.core.data.Condition;
import dev.hoori.db.core.data.Cut;
import dev.hoori.db.core.data.Editable;
import dev.hoori.db.core.data.Export;
import dev.hoori.db.core.data.Field;
import dev.hoori.db.core.data.Keys;
import dev.hoori.db.core.data.Kind;
import dev.hoori.db.core.data.Page;
import dev.hoori.db.core.data.Rows;
import dev.hoori.db.core.document.Document;
import dev.hoori.db.core.document.DocumentEdit;
import dev.hoori.db.core.document.DocumentFilters;
import dev.hoori.db.core.document.DocumentSession;
import dev.hoori.db.core.document.DocumentSession.SampledPath;
import dev.hoori.db.core.document.Shell;
import dev.hoori.db.core.document.Values;
import dev.hoori.db.core.query.QueryException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.LongPredicate;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * A table's rows in a tab. They are read in pages, on the lane of the table's connection, as the
 * grid builds the rows in view: the pages in view first, one more on each side behind them, and
 * no more than {@link #KEPT} are held. A read the grid has scrolled away from is cancelled. Each
 * page is read on its own, so rows may repeat or go missing while others change the table;
 * Refresh reads it anew. Only the app's thread uses it.
 *
 * <p>A collection of documents shows as a grid of their fields, as a table does, or a page of
 * them at a time, whole: as Extended JSON, or as a tree of their fields.
 */
final class TableTab implements Tab, Guard.Guarded, ResultEdits.Host, ResultEdits.Target {

  /**
   * Rows a page holds: some seven screens. A read far into a table costs the server mostly the
   * rows it skips, so twice the rows cost little more, and the next screens are there already.
   */
  static final int PAGE = 200;

  /**
   * Pages read beyond those in view, on each side, so that scrolling on finds them read; none for a
   * table without a primary key.
   */
  static final int AROUND = 1;

  /** Pages held at most: those in view and around them, the farthest dropped first. */
  static final int KEPT = 10;

  /** An estimate below this is counted exactly at once, which then costs the server little. */
  static final long COUNT_BELOW = 100_000;

  /** What the number of rows rests on. */
  enum Counted {
    /** The server's estimate, before the pages said otherwise. */
    ESTIMATED,
    /** A page reached the number thought, and the rows may go on. */
    AT_LEAST,
    /** Counted, or a page ended before it was full. */
    EXACT
  }

  /** Why the rows could not be read. */
  enum Problem {
    GONE,
    DENIED,
    CHANGED,
    LOST,
    DISCARDED,
    UNOPENED,
    CANCELLED,
    OTHER
  }

  /** @param detail the server's or the driver's words, withheld where they hold the password */
  record Failure(Problem problem, String detail) {}

  private static final String DISCONNECTED = "Disconnected";
  private static final String REFRESH = "refresh";

  final UUID id;
  Table table; // its kind may change, as a table replaced by a view of its name
  List<Column> columns; // as the catalog read them; null until then
  // The columns as a row is named by them, Keys.naming: null where it cannot be, or the table's
  // indexes could not be read.
  private List<Column> naming;
  float[] widths; // of the columns, which the user may change
  // Fits the columns once they show rows, and again when their names change.
  final DataGrid.Fit fit = new DataGrid.Fit();
  private List<Field> fields; // as the last read gave them, which each page has to match
  // The kinds of the columns by name as a read last gave them, kept while a new filter reads.
  private Map<String, Kind> kinds = Map.of();
  long rows; // known to be there, or as estimated
  private boolean more; // a row more in the grid, whose read says whether there are more
  Counted counted = Counted.ESTIMATED;
  final Map<Long, List<List<Object>>> pages = new HashMap<>(); // the rows read, by page
  // A collection's documents of the pages read, whole; none for a table.
  final Map<Long, List<Document>> documents = new HashMap<>();
  final DocumentPresentation presentation;
  final Map<Long, Lane.Asked> reading = new HashMap<>(); // the pages asked for
  Lane.Asked opening; // the columns, the estimate and the first page, or null
  Lane.Asked counting; // the exact count, or null
  private Lane.Asked readingKeys; // the table's foreign keys, read on demand for the context menu
  private boolean keysFailed; // a failed read of the keys is tried again at the menu's next opening
  private List<SampledPath>
      documentPaths; // sampled MongoDB paths (incl. subdocuments); null until read
  private Lane.Asked readingPaths; // background read of documentPaths when the builder opens
  final ConditionsDialog conditions = new ConditionsDialog();
  // The count asked for while the table opened came first: it is newer than the opening's estimate.
  private boolean countedFirst;
  // An empty page past what is known: the count says where the end is, and no page is read until
  // then, so that finding it takes one read and not one per page.
  private boolean ending;
  private boolean toLast; // Last page asked while only a lower bound was known: turns at the count
  private boolean closed;
  private int first; // the rows the grid built last
  private int last = -1;
  Failure failure; // why the last read failed, or null
  private String countFailure; // why the last count failed, or null: the pages go on
  long took = -1; // nanoseconds the last read with rows took on the server, -1 before the first
  int got; // rows of that read
  String said; // what the tab says for a while in its status line, in its own window; or null
  private int says;
  final DataGrid.Selection selection = new DataGrid.Selection(DataGrid.Mode.CELLS);
  // Hides, moves and freezes the columns while they keep their names.
  final GridLayout layout = new GridLayout();
  final DocumentPresentation.Summed summed = new DocumentPresentation.Summed();
  final DataGrid.Find find = new DataGrid.Find();
  private Cells.Moments momentsShown; // as the grid last showed moments
  private final Breadcrumb.State breadcrumb = new Breadcrumb.State();
  final Menu.State menu = new Menu.State();
  final Menu.State treeMenu = new Menu.State();
  private final Menu.State exportMenu = new Menu.State();
  private final Toolbar.State tools = new Toolbar.State(); // what does not fit goes into More
  final ValuePanel value = new ValuePanel();
  final ForeignKeys.Preview related = new ForeignKeys.Preview(this);
  private boolean stackedFilters;
  private boolean filtersHidden;
  Rows.Filter filter = Rows.Filter.NONE; // the clauses applied to reads and counts
  private int query; // counts the applied queries, so that JSON and Tree start anew with each
  private List<Sort> sorted = List.of(); // the header sort that made the applied order
  private List<HeaderFilter> headerFilters = List.of(); // header filters in the applied WHERE
  private String manualWhere = ""; // hand-written WHERE/Filter text joined with headerFilters
  private String refused; // why the clauses last submitted were refused, or null
  private String unapplied; // why a WHERE from foreign key navigation was not applied, or null
  private final Clause where;
  private final Clause order;
  private Whole whole; // the current cell's whole value, for the value panel; or null
  private boolean reread; // a commit changed a key, inserted, or deleted: read the rows anew
  final ResultEdits edits = new ResultEdits();
  ResultEdits.Preview preview; // the DML Preview dialog before committing edits, or null
  DocumentDialog documentDialog; // the edit/insert/copy/delete dialog for a collection, or null
  ConsoleTab.Problem documentProblem; // why an edit/copy/delete dialog could not open, or null
  // Original rows (as read) of edited positions, kept also where a shrunk end trims their page.
  private final TreeMap<Integer, List<Object>> originals = new TreeMap<>();
  // Original rows moved out of originals on undo or Revert while GridChanges can still undo/redo
  // them.
  private final Map<Integer, List<Object>> undone = new HashMap<>();

  /** One clause field (WHERE/ORDER BY or Filter/Sort) with its caret and completions. */
  private static final class Clause {
    final String key;
    final String sqlKeyword;
    final String documentLabel;
    String text = "";
    int caret;
    // Its caret, selection and undo history, kept with the tab when it is hidden or torn off.
    FieldState field = new FieldState();
    final Completion.State completion = new Completion.State().openAfter(".");
    final Suggestions suggestions;

    Clause(TableTab tab, String key, String sqlKeyword, String documentLabel) {
      this.key = key;
      this.sqlKeyword = sqlKeyword;
      this.documentLabel = documentLabel;
      this.suggestions = new Suggestions(tab);
    }

    String label(boolean ofDocuments) {
      return ofDocuments ? documentLabel : sqlKeyword;
    }

    // The text as applied from elsewhere, with the caret at its end. Its undo history starts anew,
    // also where the text is the one it held: what a header filter, the conditions or a key applied
    // is taken back by their chips and arrows, which Control+Z would leave behind.
    void set(String value) {
      text = value;
      caret = value.length();
      field = new FieldState();
      field.select(caret, caret);
      completion.close();
    }

    void close() {
      completion.close();
      suggestions.close();
    }
  }

  /** One column of a header sort, by name, so that its arrow follows the applied order. */
  private record Sort(String column, boolean descending) {}

  /** One column of a header filter, by name, so its funnel and chip follow the applied filter. */
  record HeaderFilter(String column, DataGrid.Filter.Spec spec) {}

  /**
   * What the WHERE/Filter text is made of: hand-written text, the builder's clause beyond the header
   * filters, and the header filters, joined with AND.
   */
  private record Made(List<HeaderFilter> headers, ConditionsDialog.Rest rest, String manual) {
    static final Made NONE = new Made(List.of(), ConditionsDialog.Rest.NONE, "");
  }

  /**
   * The whole value of a cell that a page holds in part, asked for by its row as read: the text,
   * null for NULL, or why it could not be read, once it came.
   */
  private record Whole(
      List<Object> row, int column, Lane.Asked asked, String text, String failure) {}

  TableTab(UUID id, Table table, DocumentPresentation.Mode initial) {
    this.id = id;
    this.table = table;
    this.presentation = new DocumentPresentation(initial);
    this.where = new Clause(this, "where", "WHERE", "Filter");
    this.order = new Clause(this, "order", "ORDER BY", "Sort");
  }

  /** A tab for the table or collection, starting in the configured view for documents. */
  static TableTab of(State s, UUID id, Table table) {
    var profile = s.profile(id);
    var initial = profile != null && Language.of(profile.provider()).documents()
        ? DocumentPresentation.of(s.settings.documentView())
        : DocumentPresentation.Mode.GRID;
    return new TableTab(id, table, initial);
  }

  /**
   * Reads the table: its columns from the catalog, anew unless the tree has them and this is
   * not a refresh, the server's estimate of its rows, and the page at the first row in view, all
   * in one call. The rows read before go; the place in view stays.
   */
  void open(State s, boolean anew) {
    var lane = closed ? null : s.catalog.lane(s, id, table);
    if (lane == null) {
      return; // what was read stays, and the view says that it is not connected
    }
    stop();
    clearEdits();
    documentProblem = null;
    failure = null;
    countFailure = null;
    ending = false;
    countedFirst = false;
    pages.clear();
    documents.clear();
    // The rows go at the same count, as they come anew, which the kit's find does not notice.
    find.refresh();
    if (columns == null) {
      treeColumns(s);
    }
    var live = s.catalog.live(id);
    var known = anew ? null : columns;
    boolean recount = anew && counted == Counted.EXACT; // a refresh counts again what was counted
    var of = table;
    var applied = filter;
    var profile = s.profile(id);
    boolean sql = profile != null && Language.of(profile.provider()) instanceof Language.Sql;
    // The page in view: of the grid, or of the documents JSON and Tree show.
    long from = presentation.isGrid() ? (long) first / PAGE * PAGE : presentation.page() * PAGE;
    opening = lane.ask(
        s.app,
        "open " + table.name(),
        Lane.Priority.VIEW,
        link -> readOpened(link, of, known, sql, applied, from),
        opened -> opened(s, from, recount, live, opened),
        error -> {
          opening = null;
          // Columns the tree read may be old; those read just now are not worth a second try.
          failed(s, error, !anew, live, lane);
        });
  }

  /** The columns as the tree read them, if it has: they show while the rows are on their way. */
  private void treeColumns(State s) {
    columns = s.catalog.columns(id, table);
    if (columns != null) {
      shape(columns);
      rows = PAGE; // loading rows until the estimate comes
    }
  }

  /**
   * What opening the table read in one call: its columns, its indexes where it has no primary key
   * (empty where they could not be read), the estimate, the page in view.
   */
  private record Opened(
      List<Column> columns,
      Optional<List<Index>> indexes,
      OptionalLong estimate,
      Page page,
      long took) {}

  // Opens the table in one call, with the columns known, if any.
  private static Opened readOpened(
      Servers.Link link,
      Table table,
      List<Column> known,
      boolean sql,
      Rows.Filter applied,
      long from)
      throws CatalogException, QueryException {
    var read = known != null ? known : link.columns(table);
    // Without a primary key a unique key may name a row, or else all its values: by the columns
    // and indexes as they are now, as a key or collation may have come since.
    var keyless = sql && table.kind() == Table.Kind.TABLE && !Changes.keyed(read);
    if (keyless && known != null) {
      read = link.columns(table);
    }
    var indexes =
        keyless && !Changes.keyed(read) ? indexes(link, table) : Optional.of(List.<Index>of());
    var estimate = link.estimate(table, applied);
    long start = System.nanoTime();
    var page = link.read(table, read, from, from + PAGE, applied);
    return new Opened(read, indexes, estimate, page, System.nanoTime() - start);
  }

  // The table's indexes; empty where the server refused them or failed, which leaves it read-only.
  private static Optional<List<Index>> indexes(Servers.Link link, Table table)
      throws CatalogException {
    try {
      return Optional.of(link.indexes(table));
    } catch (CatalogException e) {
      if (e.failure() == CatalogException.Failure.ACCESS_DENIED
          || e.failure() == CatalogException.Failure.OTHER) {
        return Optional.empty();
      }
      throw e;
    }
  }

  /**
   * The table opened at the page from the row: its columns, the estimate unless a count came first,
   * and that page; then the pages in view, and a count where it is cheap or a refresh asks for one.
   */
  private void opened(State s, long from, boolean recount, Live live, Opened opened) {
    opening = null;
    if (!opened.columns().equals(columns)) {
      shape(opened.columns());
      s.catalog.columnsRead(id, table, opened.columns());
    }
    columns = opened.columns();
    fields = opened.page().fields();
    kinds = new HashMap<>();
    for (int c = 0; c < fields.size(); c++) {
      kinds.put(columns.get(c).name(), fields.get(c).kind());
    }
    naming = opened.indexes().flatMap(indexes -> Keys.naming(columns, indexes)).orElse(null);
    configureEdits(s, live, opened.indexes().isPresent());
    var estimate = opened.estimate();
    if (!countedFirst) {
      // Without an estimate the place in view stands until its page says more.
      rows = estimate.orElse(from);
      more = false;
      counted = estimate.isPresent() ? Counted.ESTIMATED : Counted.AT_LEAST;
    }
    arrived(s, from / PAGE, opened.page(), opened.took());
    find.refresh();
    want(s, first, last);
    if (!presentation.isGrid()) {
      turn(s, presentation.page()); // as it was turned to while it opened
    }
    // A WHERE's estimate says little of what its count scans: its rows are counted by the pages.
    if (counted != Counted.EXACT
        && (recount
            || !filter.hasWhere() && estimate.isPresent() && estimate.getAsLong() < COUNT_BELOW)) {
      counted(s, recount);
    }
  }

  /** The widths of new columns: those of the same name keep theirs, until the fit is redone. */
  private void shape(List<Column> next) {
    if (columns != null && !names(columns).equals(names(next))) {
      fit.reset();
    }
    var old = new HashMap<String, Float>();
    for (int i = 0; columns != null && widths != null && i < columns.size(); i++) {
      old.put(columns.get(i).name(), widths[i]);
    }
    widths = new float[next.size()];
    for (int i = 0; i < widths.length; i++) {
      widths[i] = old.getOrDefault(next.get(i).name(), -1f);
    }
  }

  private static List<String> names(List<Column> columns) {
    return columns.stream().map(Column::name).toList();
  }

  /** The rows the grid shows: those known, and the one more that asks whether there are more. */
  long shown() {
    return rows + (more ? 1 : 0);
  }

  /**
   * The grid built these rows: the pages they are on are read first, then one on each side, and
   * what is read for rows far from them is given up, but for the page of the value panel's cell.
   */
  void want(State s, int first, int last) {
    this.first = first;
    this.last = last;
    if (closed || columns == null || opening != null || failure != null || ending || last < first) {
      return;
    }
    long top = first / PAGE;
    long bottom = last / PAGE;
    long shown = panelPage();
    giveUp(page -> (page < top - AROUND || page > bottom + AROUND) && page != shown);
    for (long page = top; page <= bottom; page++) {
      var asked = reading.get(page);
      if (asked != null && asked.priority() != Lane.Priority.VIEW) {
        // Asked for ahead, and in view now: it goes before what is asked for ahead still.
        asked.promote(Lane.Priority.VIEW);
      }
      read(s, page, Lane.Priority.VIEW);
    }
    // Without a primary key every read sorts the whole table, so one ahead would hold the lane as
    // long as one in view.
    int around = columns.stream().anyMatch(c -> c.keyPosition() > 0) ? AROUND : 0;
    for (int i = 1; i <= around; i++) {
      read(s, bottom + i, Lane.Priority.AHEAD);
      read(s, top - i, Lane.Priority.AHEAD);
    }
  }

  private void read(State s, long page, Lane.Priority priority) {
    if (page < 0 || page * PAGE >= shown() || reading.containsKey(page)) {
      return;
    }
    // A page read when the table seemed to end in it is read again for the rows now in range.
    var have = pages.get(page);
    if (have != null && have.size() >= Math.min(PAGE, rows - page * PAGE)) {
      return;
    }
    var lane = s.catalog.lane(s, id, table);
    if (lane == null) {
      return;
    }
    var live = s.catalog.live(id);
    var of = table;
    var with = columns;
    var applied = filter;
    long from = page * PAGE;
    record Read(Page page, long took) {}
    var asked = lane.ask(
        s.app,
        "read rows of " + table.name(),
        priority,
        link -> {
          long start = System.nanoTime();
          var read = link.read(of, with, from, from + PAGE, applied);
          return new Read(read, System.nanoTime() - start);
        },
        read -> {
          reading.remove(page);
          arrived(s, page, read.page(), read.took());
        },
        error -> {
          reading.remove(page);
          failed(s, error, true, live, lane);
        });
    reading.put(page, asked);
  }

  /** A page came: it corrects the number of rows where it ends early or reaches beyond it. */
  private void arrived(State s, long page, Page read, long nanos) {
    // On PostgreSQL the kinds are those of the read: one changed since the columns were read.
    if (!read.fields().equals(fields)) {
      if (atStake()) {
        stop();
        failure = new Failure(Problem.CHANGED, "");
      } else {
        open(s, true);
      }
      return;
    }
    int n = read.rows().size();
    if (n > 0 || took < 0) {
      took = nanos; // not the empty read that tells where the end is
      got = n;
    }
    long from = page * PAGE;
    if (n > 0) {
      if (!undone.isEmpty() && hasUndone(page)) {
        forgetHistory(); // rows come back where undo history was, which may be others now
      }
      int editing = selection.isEditing() ? positionOf(selection.editingRow()) : -1;
      // A draft is of the row as shown when it opened: of its original where one is held, else
      // of a row that must come back unchanged, as its values are what the write compares.
      if (editing >= 0 && editing / PAGE == page && !originals.containsKey(editing)) {
        int at = editing % PAGE;
        var was = pageRow(editing);
        if (was == null || at >= n || !was.equals(read.rows().get(at))) {
          selection.cancelEdit(); // its draft is of a row no longer there
          say(s, "The row being edited changed on the server; the edit was cancelled.");
        }
      }
      pages.put(page, read.rows());
      documents.put(page, read.documents());
    } else {
      pages.remove(page);
      documents.remove(page);
    }
    if (n < PAGE) {
      endsIn(s, page, n);
    } else if (from + PAGE > rows || from + PAGE == rows && counted != Counted.EXACT) {
      rows = from + PAGE;
      counted = Counted.AT_LEAST;
      more = true;
    }
    keep();
  }

  /**
   * A page of n rows ended before it was full: the table ends in it, or, where it is empty and the
   * page before it is not read, somewhere before, which the count finds.
   */
  private void endsIn(State s, long page, int n) {
    long from = page * PAGE;
    var before = pages.get(page - 1);
    if (n > 0 || page == 0 || before != null && before.size() == PAGE) {
      rows = from + n;
      counted = Counted.EXACT;
      more = false;
      ending = false; // found here: a count still asked for it no longer holds the pages
      countFailure = null;
    } else {
      // Empty, and what is before it not read: the end is somewhere before.
      rows = Math.min(rows, from);
      more = false;
      ending = true;
      counted(s, true);
    }
    pages.keySet().removeIf(p -> p * PAGE >= rows);
    documents.keySet().retainAll(pages.keySet());
    giveUp(p -> ending || p * PAGE >= rows);
    if (!presentation.isGrid()
        && !ending
        && presentation.page() > 0
        && presentation.page() * PAGE >= rows) {
      turn(s, Math.max(0, (rows - 1) / PAGE));
    }
  }

  /**
   * Drops the pages farthest from those in view, beyond {@link #KEPT}; not that of the cell the
   * value panel shows.
   */
  private void keep() {
    if (pages.size() <= KEPT) {
      return;
    }
    long middle = ((long) first + Math.max(first, last)) / 2 / PAGE;
    var far = new ArrayList<>(pages.keySet());
    far.remove(Long.valueOf(panelPage()));
    if (selection.isEditing()) {
      int editingPos = positionOf(selection.editingRow());
      if (editingPos >= 0) {
        far.remove(Long.valueOf(editingPos / PAGE)); // its draft's row stays
      }
    }
    // Pages with edits, or edits undo may bring back, stay, beside the pages kept: a page read
    // again may hold other rows at those positions, which the undo history, kept by position,
    // would then change.
    var pinned = pinned();
    pinned.retainAll(pages.keySet());
    far.removeAll(pinned);
    if (!presentation.isGrid()) {
      far.remove(Long.valueOf(presentation.page()));
    }
    far.sort(Comparator.comparingLong(p -> -Math.abs(p - middle)));
    for (int i = 0; i < far.size() && pages.size() > KEPT + pinned.size(); i++) {
      pages.remove(far.get(i));
      documents.remove(far.get(i));
    }
  }

  private boolean hasUndone(long page) {
    return undone.keySet().stream().anyMatch(row -> row / PAGE == page);
  }

  /**
   * Drops the undo history and keeps the staged changes: the kit keeps its history by position, so
   * a step must not replay on another row that came to its position.
   */
  private void forgetHistory() {
    undone.clear();
    edits.forgetHistory();
  }

  /** The columns as a row is named by them, or as the catalog read them where it cannot be. */
  private List<Column> naming() {
    return naming != null ? naming : columns;
  }

  /** Whether the new values of these columns change the values that name the row. */
  private boolean changesKey(List<Object> row, Map<Integer, Object> values) {
    var key = Changes.keyColumns(naming());
    for (var value : values.entrySet()) {
      int c = value.getKey();
      if (key.contains(c) && !Objects.equals(row.get(c), value.getValue())) {
        return true;
      }
    }
    return false;
  }

  /** Whether two rows of the table have the same values that name a row. */
  private boolean sameKey(List<Object> a, List<Object> b) {
    for (int c : Changes.keyColumns(naming())) {
      if (!Objects.equals(a.get(c), b.get(c))) {
        return false;
      }
    }
    return true;
  }

  /** The pages of positions with edits or undo history; none while nothing is edited. */
  private Set<Long> pinned() {
    var pinned = new HashSet<Long>();
    originals.keySet().forEach(row -> pinned.add((long) row / PAGE));
    undone.keySet().forEach(row -> pinned.add((long) row / PAGE));
    return pinned;
  }

  /** The page of the cell the open value panel shows, which stays; -1 for none. */
  private long panelPage() {
    if (!value.open) {
      return -1;
    }
    int pos = positionOf(selection.row());
    return pos >= 0 ? pos / PAGE : -1;
  }

  /**
   * Makes sure the rows are counted: a count under way, whoever asked for it, goes on.
   *
   * @param separate whether to run on the database's count connection, for a count that may take
   *     long; false stays on the tree's lane for the cheap count of a small table at opening
   */
  private void counted(State s, boolean separate) {
    counted(s, separate, separate);
  }

  // retry: whether a count connection found gone, as after the server closed it while idle, is
  // replaced by a new one and the count asked again, once.
  private void counted(State s, boolean separate, boolean retry) {
    if (closed || counting != null) {
      return;
    }
    var lane = separate
        ? s.catalog.counter(s, id, table.container().database().name())
        : s.catalog.lane(s, id, table);
    if (lane == null) {
      return;
    }
    countFailure = null;
    var live = s.catalog.live(id);
    var of = table;
    var applied = filter;
    counting = lane.ask(
        s.app,
        "count rows of " + table.name(),
        Lane.Priority.COUNT,
        link -> link.count(of, applied),
        n -> {
          counting = null;
          countFailure = null;
          countedFirst = opening != null;
          ending = false;
          rows = n;
          counted = Counted.EXACT;
          more = false;
          pages.keySet().removeIf(p -> p * PAGE >= n);
          documents.keySet().retainAll(pages.keySet());
          want(s, first, last);
          if (toLast) {
            toEnd(s);
          } else if (!presentation.isGrid()) {
            turn(s, Math.min(presentation.page(), Math.max(0, (n - 1) / PAGE)));
          }
        },
        error -> countFailed(s, error, separate, retry, lane, live));
  }

  private void countFailed(
      State s, Exception error, boolean separate, boolean retry, Lane lane, Live live) {
    counting = null;
    if (closed) {
      return;
    }
    if (retry && lane.broken()) {
      counted(s, true, false);
    } else if (error instanceof InterruptedException
        || !separate
            && Set.of(Problem.LOST, Problem.DISCARDED, Problem.UNOPENED).contains(problem(error))) {
      failed(s, error, false, live, lane); // the tab's own connection, which its pages need too
    } else {
      // The count failed, or the connection of its own, as one the server refused: the tab's
      // connection may be well, so the pages stay and paging goes on.
      toLast = false;
      if (ending) {
        endUnknown(s); // also where a count before was exact, and the table shrank since
      }
      // A page that found the end meanwhile left nothing to count.
      countFailure = counted == Counted.EXACT
          ? null
          : Objects.requireNonNullElse(CatalogTree.words(live, detail(error)), "");
    }
  }

  /**
   * The count that was to find the end failed: the rows of the pages read are all that is known,
   * and those after them are read a page at a time as they come into view, as without an estimate,
   * not by a count again for each page found empty on the way back.
   */
  private void endUnknown(State s) {
    ending = false;
    rows = pages.entrySet().stream()
        .mapToLong(e -> e.getKey() * PAGE + e.getValue().size())
        .max()
        .orElse(0);
    counted = Counted.AT_LEAST;
    more = true;
    if (presentation.isGrid()) {
      want(s, first, last);
    } else {
      turn(s, Math.min(presentation.page(), rows / PAGE));
    }
  }

  /**
   * A read failed. A lane closed under it while connected, as by a refresh in the tree, is asked
   * again; a lost connection marks the connection lost in the tree; a table not found, or whose
   * columns changed, is opened anew where that may help, which says whether it is gone. The
   * failure's words are checked against the password of the connection the read was asked of,
   * and a failure to open it names the time that lane was given to connect in.
   *
   * @param again whether opening anew may help: not after the columns were just read
   */
  private void failed(State s, Exception error, boolean again, Live live, Lane lane) {
    stop();
    if (closed) {
      return;
    }
    if (error instanceof InterruptedException) {
      askAgain(s);
      return;
    }
    var problem = problem(error);
    if (problem == Problem.GONE || problem == Problem.CHANGED) {
      if (again && !atStake()) {
        open(s, true);
        return;
      }
      if (!filter.empty() && error instanceof QueryException && !again) {
        problem = Problem.OTHER; // the columns were just read: the clauses name what is not there
      }
    }
    var detail = CatalogTree.words(live, detail(error));
    if (error instanceof ConnectionException e) {
      detail = CatalogTree.join(unopened(s, e, lane.connectTimeout()), detail);
    }
    failure = new Failure(problem, detail);
    if (problem == Problem.LOST || problem == Problem.DISCARDED) {
      s.catalog.lost(s, live, detail, problem == Problem.DISCARDED);
    }
  }

  /**
   * The connection connected anew under edits, which stay: what failed with the old one is read
   * again on the new one.
   */
  void reconnected(State s) {
    edits.live = s.catalog.live(id); // the same profile, as changing it asks first
    failure = null;
    countFailure = null;
    askAgain(s);
  }

  /** A lane closed under a read while connected, as by a refresh in the tree: it is asked again. */
  private void askAgain(State s) {
    if (!s.catalog.connected(id)) {
      return;
    }
    if (columns == null || fields == null) {
      open(s, false);
    } else if (ending) {
      counted(s, true); // the end was being found: no page past it is read until the count says
    } else if (presentation.isGrid()) {
      want(s, first, last);
    } else {
      turn(s, presentation.page());
    }
  }

  /** What the user can do where the table's database could not be opened, or null. */
  private String unopened(State s, ConnectionException e, Duration timeout) {
    var profile = s.profile(id);
    return profile == null
        ? null
        : Words.note(
            e.failure(), profile.withDatabase(table.container().database().name()), true, timeout);
  }

  static Problem problem(Exception error) {
    return switch (error) {
      case QueryException e ->
        switch (e.failure()) {
          case NOT_FOUND -> Problem.GONE;
          case ACCESS_DENIED -> Problem.DENIED;
          case COLUMNS_CHANGED -> Problem.CHANGED;
          case CONNECTION_LOST -> Problem.LOST;
          case ABORTED -> Problem.DISCARDED;
          case CANCELLED -> Problem.CANCELLED;
          case CLAUSE_REFUSED, OTHER -> Problem.OTHER;
        };
      case CatalogException e ->
        switch (e.failure()) {
          case NOT_FOUND -> Problem.GONE;
          case ACCESS_DENIED -> Problem.DENIED;
          case CONNECTION_LOST -> Problem.LOST;
          case ABORTED -> Problem.DISCARDED;
          case CANCELLED -> Problem.CANCELLED;
          case WRONG_DATABASE, OTHER -> Problem.OTHER;
        };
      case ConnectionException _ -> Problem.UNOPENED;
      default -> Problem.OTHER;
    };
  }

  static String detail(Exception error) {
    return switch (error) {
      case QueryException e -> e.detail();
      case CatalogException e -> e.detail();
      case ConnectionException e -> e.detail();
      default -> State.messageOf(error);
    };
  }

  /**
   * Gives up what is under way; nothing of it arrives. What was read stays: also when the
   * connection it was read on ends, whose work ends with it.
   */
  void stop() {
    var gone = asked(page -> true);
    related.stop(gone);
    if (whole != null && whole.asked() != null) {
      gone.add(whole.asked());
    }
    whole = null; // read anew with the pages
    if (opening != null) {
      gone.add(opening);
      opening = null;
    }
    if (counting != null) {
      gone.add(counting);
      counting = null;
      toLast = false; // its jump to the end goes with the count
    }
    if (readingKeys != null) {
      gone.add(readingKeys);
      readingKeys = null;
    }
    if (readingPaths != null) {
      gone.add(readingPaths);
      readingPaths = null;
    }
    Lane.cancel(gone);
  }

  /** Gives up the pages asked for that the test picks. */
  private void giveUp(LongPredicate which) {
    Lane.cancel(asked(which));
  }

  /** Takes the pages asked for that the test picks out of those asked for. */
  private List<Lane.Asked> asked(LongPredicate which) {
    var gone = new ArrayList<Lane.Asked>();
    reading.entrySet().removeIf(e -> which.test(e.getKey()) && gone.add(e.getValue()));
    return gone;
  }

  @Override
  public void close() {
    closed = true;
    conditions.close();
    stop();
    closeDocumentDialog();
    clearEdits();
    where.close();
    order.close();
    pages.clear();
    documents.clear();
  }

  /** Refreshes the table, asking first while changes are pending or committing. */
  void refresh(State s) {
    if (closed
        || !s.catalog.connected(id)
        || preview != null
        || documentDialog != null
        || s.guard.locked(this) != null) {
      return;
    }
    if (s.guard.asks(
        s,
        new Guard.Act(REFRESH, this),
        table.name() + " is refreshed",
        List.of(this),
        () -> refresh(s),
        Guard.Scope.CHANGES)) {
      return;
    }
    s.catalog.forgetForeignKeys(id, table);
    keysFailed = false;
    documentPaths = null;
    if (filter.now() != null) {
      filter = new Rows.Filter(filter.where(), filter.order(), moment()); // read as of now
    }
    open(s, true); // which gives up a read of the keys under way
  }

  /** Replaces the table metadata (e.g. table became a view) and re-opens, asking first if edited. */
  void replace(State s, Table next) {
    if (closed || preview != null || documentDialog != null || s.guard.locked(this) != null) {
      return;
    }
    if (s.guard.asks(
        s,
        new Guard.Act(REFRESH, this),
        table.name() + " is refreshed",
        List.of(this),
        () -> replace(s, next),
        Guard.Scope.CHANGES)) {
      return;
    }
    table = next;
    open(s, true);
  }

  private boolean canApply(State s) {
    return !closed
        && s.catalog.connected(id)
        && preview == null
        && documentDialog == null
        && s.guard.locked(this) == null;
  }

  /**
   * Applies the clauses in the WHERE/ORDER BY or Filter/Sort fields: asks first while changes are
   * pending, then cancels reads in flight, drops old pages and count, resets to the first row or
   * document, clears the selection, and reads the table again with its known columns.
   */
  void apply(State s) {
    var profile = s.profile(id);
    if (!canApply(s) || profile == null) {
      return;
    }
    var next = new Rows.Filter(where.text.strip(), order.text.strip());
    var keptSort = !sorted.isEmpty() && next.order().equals(orderText(profile.provider(), sorted))
        ? sorted
        : List.<Sort>of();
    apply(s, next, keptSort, owned() ? applied() : Made.NONE, false, false);
  }

  /**
   * Whether the field holds the applied text that header filters or the builder made, and every
   * header filter's column is there to show its mark, as {@link #activeFilters} asks.
   */
  private boolean owned() {
    return (!headerFilters.isEmpty() || !conditions.rest.isEmpty())
        && where.text.strip().equals(filter.where())
        && headerFilters.stream().allMatch(f -> columnIndex(f.column()) >= 0);
  }

  private Made applied() {
    return new Made(headerFilters, conditions.rest, manualWhere);
  }

  /** Applies a WHERE clause from foreign key navigation, keeping the applied ORDER BY. */
  void applyWhere(State s, String clause) {
    var trimmed = clause.strip();
    if (!closed && s.catalog.connected(id) && s.profile(id) != null) {
      var locked = s.guard.locked(this);
      if (preview != null || documentDialog != null || locked != null) {
        where.set(trimmed);
        refused = null;
        if (preview != null) {
          unapplied = "The filter was not applied while DML Preview is open. Press Enter in WHERE"
              + " once it closes to apply it.";
        } else if (documentDialog != null) {
          unapplied = "The filter was not applied while a document dialog is open. Press Enter"
              + " once it closes to apply it.";
        } else {
          unapplied = locked
              + ": the filter was not applied. Press Enter in WHERE once that finishes to apply it.";
        }
        return;
      }
    }
    apply(s, new Rows.Filter(trimmed, filter.order()), sorted, Made.NONE, true, false);
  }

  /** Drops the note of an unapplied WHERE once the WHERE field holds the applied one. */
  private void settleUnapplied() {
    if (where.text.strip().equals(filter.where())) {
      unapplied = null;
    }
  }

  /** Reads this table's foreign keys on its lane in the background on demand. */
  void readForeignKeys(State s) {
    if (closed || keysFailed || readingKeys != null || table.kind() != Table.Kind.TABLE) {
      return;
    }
    var lane = s.catalog.lane(s, id, table);
    if (lane == null) {
      return;
    }
    var live = s.catalog.live(id);
    var asked = live.forgetting;
    var of = table;
    readingKeys = lane.ask(
        s.app,
        "read foreign keys of " + table.name(),
        Lane.Priority.VIEW,
        link -> link.foreignKeys(of),
        keys -> {
          readingKeys = null;
          if (!closed && s.catalog.live(id) == live) {
            s.catalog.foreignKeysRead(id, of, keys, asked);
            related.keysReady(s);
          }
        },
        error -> {
          readingKeys = null;
          if (closed || error instanceof InterruptedException) {
            return;
          }
          var problem = problem(error);
          if (problem == Problem.LOST || problem == Problem.DISCARDED) {
            s.catalog.lost(
                s, live, CatalogTree.words(live, detail(error)), problem == Problem.DISCARDED);
          } else {
            keysFailed = true;
            related.failed(CatalogTree.words(live, detail(error)));
          }
        });
  }

  /** Applies a header sort by writing it into ORDER BY or Sort while keeping the applied filter. */
  private void sort(State s, List<DataGrid.SortKey> keys) {
    var profile = s.profile(id);
    if (!canApply(s) || profile == null || columns == null) {
      return;
    }
    var nextSorted = new ArrayList<Sort>(keys.size());
    for (var key : keys) {
      if (key.column() < 0 || key.column() >= columns.size()) {
        return;
      }
      nextSorted.add(new Sort(columns.get(key.column()).name(), key.descending()));
    }
    var next = new Rows.Filter(filter.where(), orderText(profile.provider(), nextSorted));
    apply(s, next, List.copyOf(nextSorted), applied(), false, true);
  }

  /**
   * Applies header filters by writing them into WHERE or Filter, joined with AND to any
   * hand-written text, while keeping the applied order.
   */
  private void filter(State s, List<DataGrid.Filter> nextList) {
    var profile = s.profile(id);
    if (!canApply(s) || profile == null || columns == null) {
      return;
    }
    var incoming = new ArrayList<HeaderFilter>(nextList.size());
    for (var f : nextList) {
      if (f.column() < 0 || f.column() >= columns.size()) {
        return;
      }
      incoming.add(new HeaderFilter(columns.get(f.column()).name(), f.spec()));
    }
    // The marks show only while the field holds the applied text (activeFilters), so a field
    // edited by hand is new hand-written text, to which every filter the grid gives is joined;
    // else the builder's clause beyond the header filters stays beside them.
    boolean owned = owned();
    String base = owned ? manualWhere : where.text.strip();
    var rest = owned ? conditions.rest : ConditionsDialog.Rest.NONE;
    List<HeaderFilter> nextFilters = List.copyOf(incoming);
    String clause;
    try {
      clause = whereText(profile.provider(), base, rest.condition(), nextFilters, s.zone);
    } catch (QueryException e) {
      refused = e.detail();
      unapplied = null;
      return;
    }
    var next = new Rows.Filter(clause, filter.order());
    boolean none = nextFilters.isEmpty() && rest.isEmpty();
    apply(s, next, sorted, new Made(nextFilters, rest, none ? "" : base), true, false);
  }

  /** Opens the condition builder dialog, starting a background sample of nested paths on MongoDB. */
  private void openConditions(State s) {
    var profile = s.profile(id);
    if (!canApply(s) || profile == null || columns == null) {
      return;
    }
    where.completion.close();
    order.completion.close();
    var provider = profile.provider();
    conditions.start(
        owned()
            ? ConditionsDialog.shown(
                conditions.rest.clause(), headerFilters, provider, n -> fieldByName(n, provider))
            : ConditionsDialog.EMPTY);
    if (Language.of(profile.provider()).documents()) {
      readPaths(s);
    }
  }

  /** Samples filterable field paths (including subdocuments) on the tab's lane for MongoDB. */
  private void readPaths(State s) {
    if (closed || documentPaths != null || readingPaths != null) {
      return;
    }
    var lane = s.catalog.lane(s, id, table);
    if (lane == null) {
      return;
    }
    var live = s.catalog.live(id);
    var of = table;
    readingPaths = lane.ask(
        s.app,
        "read field paths of " + table.name(),
        Lane.Priority.VIEW,
        link -> link.paths(of),
        paths -> {
          readingPaths = null;
          if (!closed && s.catalog.live(id) == live) {
            documentPaths = paths;
            s.catalog.pathsRead(id, of, paths);
          }
        },
        error -> {
          readingPaths = null;
          if (closed || error instanceof InterruptedException) {
            return;
          }
          var problem = problem(error);
          if (problem == Problem.LOST || problem == Problem.DISCARDED) {
            s.catalog.lost(
                s, live, CatalogTree.words(live, detail(error)), problem == Problem.DISCARDED);
          }
        });
  }

  /**
   * The fields offered in the condition builder: the grid's columns (top-level ones on MongoDB), so
   * that an applied header filter keeps its field, then the sampled paths they lack.
   */
  private List<Field> builderFields(Provider provider) {
    boolean ofDocuments = Language.of(provider).documents();
    var list = new ArrayList<Field>(columns.size());
    var names = new HashSet<String>();
    for (int c = 0; c < columns.size(); c++) {
      var name = columns.get(c).name();
      if (!ofDocuments || (!name.isEmpty() && name.indexOf('.') < 0 && !name.startsWith("$"))) {
        list.add(fieldOf(c, provider));
        names.add(name);
      }
    }
    if (ofDocuments && documentPaths != null) {
      documentPaths.stream()
          .map(SampledPath::field)
          .filter(p -> names.add(p.name()))
          .forEach(list::add);
    }
    return list;
  }

  /** The condition builder dialog while it is open, or null. */
  El conditionsDialog(State s) {
    if (!conditions.open) {
      return null;
    }
    var profile = s.profile(id);
    if (!canApply(s) || profile == null || columns == null) {
      closeConditions();
      return null;
    }
    var provider = profile.provider();
    var available = builderFields(provider);
    return conditions.view(
        provider,
        available,
        readingPaths != null,
        () -> applyConditions(s, provider, available),
        this::closeConditions);
  }

  /** Closes the builder and gives up a sample of paths it no longer waits for. */
  private void closeConditions() {
    conditions.close();
    if (readingPaths != null) {
      readingPaths.cancel();
      readingPaths = null;
    }
  }

  /** Translates the builder's applicable conditions into WHERE/Filter and applies them. */
  private void applyConditions(State s, Provider provider, List<Field> available) {
    closeConditions();
    if (!canApply(s) || columns == null) {
      return;
    }
    var kitFields = ConditionsDialog.kitFields(provider, available);
    var applicable = ConditionBuilder.applicable(conditions.draft, kitFields);
    boolean owned = owned();
    if (conditions.draft.conditions().isEmpty() && !owned) {
      return; // the builder adds nothing and owns nothing in the field
    }
    String base = owned ? manualWhere : where.text.strip();
    Function<String, Field> fieldOfName = name -> fieldByName(name, provider);
    // Header filters the builder could not show stay as they are, beside what it gives.
    var kept = owned
        ? headerFilters.stream()
            .filter(f -> ConditionsDialog.comparison(f, provider, fieldOfName) == null)
            .toList()
        : List.<HeaderFilter>of();
    boolean ofDocuments = Language.of(provider).documents();
    var split = ConditionsDialog.split(
        conditions.draft,
        applicable,
        kept.stream().map(HeaderFilter::column).collect(Collectors.toSet()),
        name -> filterable(name, ofDocuments),
        fieldOfName);
    var byName = HashMap.<String, Field>newHashMap(available.size());
    for (var f : available) {
      byName.putIfAbsent(f.name(), f);
    }
    var rest = new ConditionsDialog.Rest(
        split.rest(),
        ConditionsDialog.toCore(ConditionBuilder.applicable(split.rest(), kitFields), byName));
    var headers = new ArrayList<>(split.headers());
    headers.addAll(kept);
    String clause;
    try {
      clause = whereText(provider, base, rest.condition(), headers, s.zone);
    } catch (QueryException e) {
      refused = e.detail();
      unapplied = null;
      return;
    }
    boolean none = headers.isEmpty() && rest.isEmpty();
    var next = new Rows.Filter(clause, filter.order());
    apply(s, next, sorted, new Made(List.copyOf(headers), rest, none ? "" : base), true, false);
  }

  private void apply(
      State s,
      Rows.Filter next,
      List<Sort> nextSorted,
      Made made,
      boolean syncWhere,
      boolean syncOrder) {
    var profile = s.profile(id);
    if (!canApply(s) || profile == null) {
      return;
    }
    Rows.Filter checked;
    try {
      checked = check(profile.provider(), next); // refused before anything is sent
      refused = null;
    } catch (QueryException e) {
      refused = e.detail(); // the applied filter and its reads go on
      unapplied = null;
      return;
    }
    if (checked.equals(filter) && failure == null) {
      if (syncWhere) {
        where.set(checked.where());
        made(made);
      }
      if (syncOrder) {
        order.set(checked.order());
        sorted = nextSorted;
      }
      settleUnapplied();
      return;
    }
    if (s.guard.asks(
        s,
        new Guard.Act("filter", this),
        "the filter is applied",
        List.of(this),
        () -> apply(s, checked, nextSorted, made, syncWhere, syncOrder),
        Guard.Scope.CHANGES)) {
      return;
    }
    if (syncWhere) {
      where.set(checked.where());
    }
    if (syncOrder) {
      order.set(checked.order());
    }
    sorted = nextSorted;
    made(made);
    filter = checked;
    settleUnapplied();
    query++;
    toLast = false;
    fields = null; // read anew, also where the opening is asked again
    took = -1;
    got = 0;
    rows = 0;
    more = false;
    counted = Counted.ESTIMATED;
    countFailure = null;
    first = 0;
    last = -1;
    presentation.page(0);
    selection.clear();
    selection.scrollToRow(0);
    open(s, false);
  }

  private void made(Made made) {
    headerFilters = made.headers();
    conditions.rest = made.rest();
    manualWhere = made.manual();
  }

  /** The text of {@code condition} and the header filters joined with AND onto {@code base}. */
  private String whereText(
      Provider provider, String base, Condition condition, List<HeaderFilter> headers, ZoneId zone)
      throws QueryException {
    var all = new ArrayList<Condition>(headers.size() + 1);
    if (condition instanceof Condition.Group(boolean any, var children) && !any) {
      all.addAll(children);
    } else {
      all.add(condition);
    }
    for (var f : headers) {
      all.add(new ColumnFilter(fieldByName(f.column(), provider), specOf(f.spec())));
    }
    return whereText(provider, base, Condition.Group.and(all), zone);
  }

  private String whereText(Provider provider, String base, Condition condition, ZoneId zone)
      throws QueryException {
    return Language.of(provider).documents()
        ? DocumentFilters.filterText(base, condition, zone)
        : Rows.where(provider, base, condition, zone);
  }

  /** The field of column {@code name}, or null when the table has no such column. */
  private Field fieldByName(String name, Provider provider) {
    int c = columnIndex(name);
    return c >= 0 ? fieldOf(c, provider) : null;
  }

  /** The field of column c, as the last read gave it, or else as the columns say. */
  private Field fieldOf(int c, Provider provider) {
    if (fields != null && c < fields.size()) {
      return fields.get(c);
    }
    var col = columns.get(c);
    var kind = Language.of(provider).documents() ? Values.kind(col.type()) : kinds.get(col.name());
    return new Field(col.name(), col.type(), kind, null, col.nondeterministic());
  }

  private static ColumnFilter.Spec specOf(DataGrid.Filter.Spec spec) {
    return switch (spec) {
      case DataGrid.Filter.TextMatch(var kind, var value) ->
        new ColumnFilter.Text(
            switch (kind) {
              case CONTAINS -> ColumnFilter.Match.CONTAINS;
              case STARTS_WITH -> ColumnFilter.Match.STARTS_WITH;
              case EXACTLY -> ColumnFilter.Match.EXACTLY;
              default -> ColumnFilter.Match.EQUALS;
            },
            value);
      case DataGrid.Filter.RegexMatch regex -> new ColumnFilter.Regex(regex.expression());
      case DataGrid.Filter.Between(var from, var to) -> new ColumnFilter.Between(from, to);
      case DataGrid.Filter.OneOf(var values) -> new ColumnFilter.OneOf(values);
      case DataGrid.Filter.NullCheck(var isNull) -> new ColumnFilter.Null(isNull);
    };
  }

  private Rows.Filter check(Provider provider, Rows.Filter next) throws QueryException {
    if (Language.of(provider).documents()) {
      var parsed = Servers.Documents.parse(next);
      var text = parsed.filter().isEmpty() ? "" : next.where();
      Instant now = null; // what its dates and ids without argument mean, taken as it is applied
      if (!text.isEmpty()) {
        now = text.equals(filter.where()) ? filter.now() : moment();
      }
      return new Rows.Filter(text, parsed.sort().isEmpty() ? "" : next.order(), now);
    }
    // The tree's and counts' SQL lanes are always read-only at the server.
    Rows.check(provider, next, true);
    return next;
  }

  /** Now, in the milliseconds of a date of documents, which Open in console writes in full. */
  private static Instant moment() {
    return Instant.now().truncatedTo(ChronoUnit.MILLIS);
  }

  private static String orderText(Provider provider, List<Sort> keys) {
    if (keys.isEmpty()) {
      return "";
    }
    return Language.of(provider).documents() ? orderDocument(keys) : orderSql(provider, keys);
  }

  private static String orderSql(Provider provider, List<Sort> keys) {
    var text = new StringBuilder();
    for (var key : keys) {
      if (!text.isEmpty()) {
        text.append(", ");
      }
      text.append(provider.quote(key.column())).append(key.descending() ? " DESC" : " ASC");
    }
    return text.toString();
  }

  private static String orderDocument(List<Sort> keys) {
    var text = new StringBuilder("{ ");
    for (int i = 0; i < keys.size(); i++) {
      if (i > 0) {
        text.append(", ");
      }
      var key = keys.get(i);
      text.append(Shell.name(key.column())).append(key.descending() ? ": -1" : ": 1");
    }
    return text.append(" }").toString();
  }

  /** Same orderability rule as {@link Rows} uses for its tie-breaker columns. */
  private static boolean sortable(Kind kind) {
    return kind != null && kind != Kind.JSON && kind != Kind.OTHER;
  }

  /** Whether a column header can sort: SQL by kind, documents for top-level names without . or $. */
  private boolean sortable(String name, boolean ofDocuments) {
    return ofDocuments ? name.indexOf('.') < 0 && !name.startsWith("$") : sortable(kinds.get(name));
  }

  /** Whether a header can filter: as it can sort, but not binary data, which shows as hex. */
  private boolean filterable(String name, boolean ofDocuments) {
    return sortable(name, ofDocuments) && (ofDocuments || kinds.get(name) != Kind.BINARY);
  }

  private List<DataGrid.SortKey> sortKeys(Provider provider) {
    boolean ofDocuments = Language.of(provider).documents();
    if (sorted.isEmpty() || !filter.order().equals(orderText(provider, sorted))) {
      return List.of();
    }
    var keys = new ArrayList<DataGrid.SortKey>(sorted.size());
    for (var key : sorted) {
      int at = columnIndex(key.column());
      if (at < 0 || !sortable(key.column(), ofDocuments)) {
        return List.of();
      }
      keys.add(new DataGrid.SortKey(at, key.descending()));
    }
    return keys;
  }

  private List<DataGrid.Filter> activeFilters(boolean ofDocuments) {
    if (headerFilters.isEmpty() || !where.text.strip().equals(filter.where())) {
      return List.of();
    }
    var active = new ArrayList<DataGrid.Filter>(headerFilters.size());
    for (var f : headerFilters) {
      int at = columnIndex(f.column());
      if (at < 0 || !filterable(f.column(), ofDocuments)) {
        return List.of();
      }
      active.add(new DataGrid.Filter(at, f.spec()));
    }
    return active;
  }

  int columnIndex(String name) {
    if (columns == null) {
      return -1;
    }
    for (int i = 0; i < columns.size(); i++) {
      if (columns.get(i).name().equals(name)) {
        return i;
      }
    }
    return -1;
  }

  /** Shows the documents as asked: whole, the page the grid was at. */
  void show(State s, DocumentPresentation.Mode next) {
    if (next == presentation.mode()) {
      return;
    }
    if (presentation.isGrid()) {
      presentation.page((long) first / PAGE);
    }
    presentation.mode(next);
    if (next == DocumentPresentation.Mode.GRID) {
      // The grid at the page shown last, which it scrolls to as it is built.
      int top = (int) Math.min(presentation.page() * PAGE, DocumentPresentation.GRID_ROWS);
      selection.scrollToRow(top);
      want(s, top, (int)
          Math.min(presentation.page() * PAGE + PAGE - 1, DocumentPresentation.GRID_ROWS));
    } else {
      turn(s, presentation.page());
    }
  }

  /** The last page or rows, counted first where only a lower bound of them is known. */
  private void lastPage(State s) {
    if (counted == Counted.AT_LEAST) {
      toLast = true;
      counted(s, true);
    } else {
      toEnd(s);
    }
  }

  private void toEnd(State s) {
    toLast = false;
    if (presentation.isGrid()) {
      // As Control+End: an estimate too high shows the end once the reads there correct it.
      selection.scrollToRow(gridRowCount());
    } else {
      turn(s, (shown() - 1) / PAGE);
    }
  }

  /** A page the user chose: no jump to the end once counted. */
  private void chosen(State s, long page) {
    toLast = false;
    turn(s, page);
  }

  /** Shows the page of documents whole, read where it is not. */
  void turn(State s, long to) {
    presentation.page(to);
    long page = presentation.page();
    if (closed || columns == null || opening != null || failure != null) {
      return;
    }
    var asked = reading.get(page);
    if (asked != null) {
      asked.promote(Lane.Priority.VIEW);
    }
    read(s, page, Lane.Priority.VIEW);
  }

  /** Whether anything of the tab is read now. */
  boolean busy() {
    return opening != null || !reading.isEmpty();
  }

  /** Says something in the tab's status line, in whichever window it is, for a while. */
  @Override
  public void say(State s, String text) {
    said = text;
    int told = ++says;
    s.app.after(State.MESSAGE_SECONDS, () -> {
      if (says == told) {
        said = null;
      }
    });
  }

  // The view

  /** Where the table lives, from its database or schema on: shop.public.orders. */
  String path() {
    return switch (table.container()) {
      case Schema x -> x.database().name() + "." + x.name() + "." + table.name();
      case dev.hoori.db.core.catalog.Database d -> d.name() + "." + table.name();
    };
  }

  /** The tab's content: its toolbar, why it cannot read, the grid or documents, and its status line. */
  El view(State s, App<State> app) {
    Theme t = Theme.CURRENT.get();
    var connected = s.catalog.connected(id);
    var profile = s.profile(id);
    boolean ofDocuments = profile != null && Language.of(profile.provider()).documents();
    // Loading cells only while something is read, or was: not for a table that failed at once.
    // Built before the toolbar so JSON and Tree views update their active document on the first
    // frame after switching modes or turning pages.
    boolean readable = columns != null && (fields != null || failure == null);
    DocumentPresentation.View presented = readable
        ? presentation.view(
            app,
            Cells.Moments.of(s),
            ofDocuments,
            () -> gridView(s, app, ofDocuments),
            () -> documentPage(s))
        : null;
    El top = toolbar(s, connected, ofDocuments, showsGrid(presented, ofDocuments));
    El line = ConnectionColors.line(s.color(id));
    El content = col().grow(1).minSize(0, 0).child(top);
    filtersHidden &= canHideFilters();
    if (!filtersHidden) {
      content.child(Card.filters(filters(s, app, ofDocuments)).shrink(0));
    }
    addFilterBar(content, s, ofDocuments);
    content.child(line == null ? Divider.divider() : line);
    El note = note(s, connected, ofDocuments);
    if (note != null) {
      content.child(col().padding(t.space().m()).shrink(0).child(note));
    }
    El writeProblem = ResultEdits.writeProblemCallout(edits);
    if (writeProblem != null) {
      content.child(writeProblem);
    }
    content.child(documentProblem(t));
    content.child(presented != null ? presented.body() : openingBody());
    El rowsStatus = Label.label(Label.Variant.MUTED, rowsText(ofDocuments))
        .key("rows-status")
        .ellipsis();
    if (counting == null && countFailure != null) {
      rowsStatus =
          Tooltip.tooltip(rowsStatus, CatalogTree.join(rowsText(ofDocuments), countFailure));
    }
    // What the rows rest on keeps half the footer, so the texts at its end give way first; a
    // longer status, such as an estimate, is still cut and leaves the paging inside the card.
    rowsStatus.style().minWidth = Len.percent(0.5f);
    var edited = edits.barShown(this) ? new ArrayList<El>() : null;
    var footer = footer(s, ofDocuments, presented, edited);
    if (edited != null) {
      ResultEdits.addBar(content, edited);
    }
    return content.child(Card.footer(rowsStatus, footer.toArray(El[]::new)));
  }

  /** Adds the header filter chips above the view while header filters are active. */
  private void addFilterBar(El content, State s, boolean ofDocuments) {
    var active = columns == null ? List.<DataGrid.Filter>of() : activeFilters(ofDocuments);
    if (active.isEmpty()) {
      return;
    }
    var cols = columns.stream()
        .map(c -> new DataGrid.Column(c.name(), 0, DataGrid.DataType.TEXT, row -> ""))
        .toList();
    content.child(
        Card.filters(DataGrid.filterBar(cols, active, next -> filter(s, next))).shrink(0));
  }

  private boolean canHideFilters() {
    return where.text.isBlank() && order.text.isBlank() && filter.empty();
  }

  /** The WHERE/ORDER BY or Filter/Sort fields above the view. */
  private El filters(State s, App<State> app, boolean ofDocuments) {
    Theme t = Theme.CURRENT.get();
    return (stackedFilters ? col() : row().align(Style.Align.CENTER))
        .key("filter-bar")
        .onResize((w, _) -> stackedFilters = w < 20 * t.size().control())
        .grow(1)
        .minSize(0, 0)
        .gap(t.space().m())
        .child(clauseGroup(s, app, where, 3, ofDocuments))
        .child(clauseGroup(s, app, order, 2, ofDocuments));
  }

  /** Whether the tab shows its rows in the grid, whose columns the toolbar then chooses. */
  private boolean showsGrid(DocumentPresentation.View presented, boolean ofDocuments) {
    return presented != null && (!ofDocuments || presentation.isGrid());
  }

  /**
   * The tab's top toolbar: an interactive path breadcrumb at the start, the chooser of the columns
   * and how documents show, and its actions at the end, which move into a More menu where they do
   * not fit.
   */
  private El toolbar(State s, boolean connected, boolean ofDocuments, boolean grid) {
    Theme t = Theme.CURRENT.get();
    var bar =
        row().padding(t.space().m(), t.space().xl()).gap(t.space().m()).align(Style.Align.CENTER);
    bar.style().minHeight = Len.px(t.size().control() + 2 * t.space().m());
    bar.child(Breadcrumb.breadcrumb(breadcrumb, crumbs(s)).minSize(0, 0));
    // No item of the kit's toolbar holds a popover's button or a switcher, so they stay in place.
    if (grid) {
      bar.child(layout.button().shrink(0));
    }
    if (ofDocuments) {
      bar.child(presentation.switcher("shown", v -> show(s, v)).shrink(0));
    }
    // Of no width of its own, it takes what the rest leaves and shows what fits of it, keeping
    // room for More, so that a long path shortens before More goes.
    return bar.child(Toolbar.toolbar(tools, "Table", tools(s, connected, ofDocuments))
        .key("table-actions")
        // The document switcher leaves less space to share with the breadcrumb.
        .grow(ofDocuments ? 2 : 1)
        .basis(0)
        .minSize(t.size().control(), 0));
  }

  private List<Breadcrumb.Crumb> crumbs(State s) {
    var siblings = siblings(s);
    var tableCrumb =
        Breadcrumb.crumb(table.name(), null).icon(CatalogModel.tableIcon(s, id, table));
    return switch (table.container()) {
      case Schema x -> {
        var schemaCrumb = Breadcrumb.crumb(x.name(), null).icon(Glyphs.SCHEMA);
        if (!siblings.isEmpty()) {
          schemaCrumb = schemaCrumb.children(() -> siblingItems(s, siblings));
        }
        yield List.of(
            Breadcrumb.crumb(x.database().name(), null).icon(Symbol.DATABASE),
            schemaCrumb,
            tableCrumb);
      }
      case dev.hoori.db.core.catalog.Database d -> {
        var dbCrumb = Breadcrumb.crumb(d.name(), null).icon(Symbol.DATABASE);
        if (!siblings.isEmpty()) {
          dbCrumb = dbCrumb.children(() -> siblingItems(s, siblings));
        }
        yield List.of(dbCrumb, tableCrumb);
      }
    };
  }

  private List<Table> siblings(State s) {
    var live = s.catalog.live(id);
    if (live == null) {
      return List.of();
    }
    Node parent = switch (table.container()) {
      case Schema x -> new Node.OfSchema(id, x);
      case dev.hoori.db.core.catalog.Database d -> new Node.OfDatabase(id, d);
    };
    if (!(live.levels.get(parent) instanceof CatalogTree.Read(var children))) {
      return List.of();
    }
    var tables = new ArrayList<Table>();
    for (var child : children) {
      if (child instanceof Node.OfTable ofTable) {
        tables.add(ofTable.table());
      }
    }
    return tables;
  }

  private List<Menu.Item> siblingItems(State s, List<Table> tables) {
    var group = s.tabs.groupOf(this);
    var target = group == null ? s.tabs.main().active() : group;
    var items = new ArrayList<Menu.Item>(tables.size());
    for (var candidate : tables) {
      items.add(Menu.item(candidate.name(), () -> s.openTable(id, candidate, target))
          .icon(CatalogModel.tableIcon(s, id, candidate))
          .checked(candidate.equals(table)));
    }
    return items;
  }

  private El clauseGroup(State s, App<State> app, Clause clause, float grow, boolean ofDocuments) {
    Theme t = Theme.CURRENT.get();
    El heading = row()
        .h(t.size().control())
        .padding(0, t.space().s())
        .align(Style.Align.CENTER)
        .radius(t.radius().small())
        .fill(t.surface().band())
        .border(t.size().stroke(), t.border().subtle())
        .shrink(0)
        .child(Label.label(Label.Variant.MUTED, clause.label(ofDocuments).toUpperCase(Locale.ROOT))
            .font(t.type().mono().font().get())
            .fontSize(t.type().small().size()));
    El group = (stackedFilters ? row() : row().grow(grow).basis(0))
        .minSize(0, 0)
        .gap(t.space().xs())
        .align(Style.Align.CENTER)
        .child(heading)
        .child(clauseField(s, app, clause, ofDocuments));
    if (clause == where) {
      var profile = s.profile(id);
      boolean enabled = canApply(s) && profile != null && columns != null;
      group.child(
          button(GHOST, Symbol.FILTER, "Conditions…", enabled ? () -> openConditions(s) : null)
              .key("conditions")
              .shrink(0));
    }
    return group;
  }

  private El clauseField(State s, App<State> app, Clause clause, boolean ofDocuments) {
    Theme t = Theme.CURRENT.get();
    var profile = s.profile(id);
    boolean connected = profile != null && s.catalog.connected(id);
    if (!connected && clause.completion.isOpen()) {
      clause.completion.close();
    }
    El field = TextField.textField(clause.text, null, connected ? v -> clause.text = v : null)
        .key(clause.key)
        .label(clause.label(ofDocuments))
        .font(t.type().mono().font().get())
        .fontSize(t.type().mono().size())
        .codeWords()
        .fieldState(clause.field)
        .onSelect((caret, anchor) -> clause.caret = caret)
        .grow(1)
        .basis(0)
        .minSize(0, 0);
    field.style().width = Len.AUTO;
    if (profile != null) {
      var syntax = Syntax.of(profile.provider());
      field.highlight(syntax, syntax);
    }
    if (!clause.completion.isOpen()) {
      clause.suggestions.forget();
      clause.completion.loading(false);
    }
    return connected ? completing(s, app, profile.provider(), clause, field) : field;
  }

  /**
   * The field applies the clauses with Enter, and completes them as the console does a statement
   * of the table's SELECT or collection's find/sort, whose list takes Enter first while it is open.
   */
  private El completing(State s, App<State> app, Provider provider, Clause clause, El field) {
    field.onKey(k -> {
      if (k.modifiers() == 0 && k.name().equals("Enter")) {
        apply(s);
        return true;
      }
      return false;
    });
    clause.completion.openAfter(Language.of(provider).opensCompletion());
    var prefix = completionPrefix(provider, clause);
    var database = table.container().database().name();
    El completing =
        Completion.completeWithContext(app, field, clause.caret, clause.completion, context -> {
          if (SqlAssist.suppressTrigger(context)) {
            return List.of();
          }
          var entries = clause.suggestions.at(
              s,
              provider,
              database,
              prefix + clause.text,
              prefix.length() + Math.min(clause.caret, clause.text.length()),
              context.word(),
              -prefix.length());
          clause.completion.loading(clause.suggestions.loading(s));
          return entries;
        });
    return completing.onKeyFirst(k -> {
      if (k.name().equals("Space") && k.modifiers() == Key.CONTROL) {
        clause.suggestions.forget();
      }
      return false;
    });
  }

  private String completionPrefix(Provider provider, Clause clause) {
    if (Language.of(provider).documents()) {
      var target = "db.getCollection(" + Shell.quote(table.name()) + ")";
      return clause == where ? target + ".find(" : target + ".find({}).sort(";
    }
    return "SELECT * FROM " + Rows.qualified(provider, table) + " AS " + Rows.ALIAS + " "
        + clause.sqlKeyword + " ";
  }

  // Why an edit, copy or delete dialog did not open, until dismissed; or null.
  private El documentProblem(Theme t) {
    if (documentProblem == null) {
      return null;
    }
    return col()
        .padding(t.space().s())
        .shrink(0)
        .child(Callout.callout(
                Callout.Kind.DANGER,
                documentProblem.title(),
                documentProblem.text(),
                button(SECONDARY, "Dismiss", () -> documentProblem = null)
                    .key("dismiss-document-problem"))
            .key("document-tab-problem"));
  }

  private void layoutActions(State s, boolean ofDocuments, List<Toolbar.Item> items) {
    if (layout.customized()) {
      items.add(
          Toolbar.button(Symbol.ARROW_UNDO, "Reset table layout", () -> layout.reset(s, this)));
    }
    if (!ofDocuments && canHideFilters()) {
      items.add(Toolbar.button(
          Symbol.FILTER,
          filtersHidden ? "Show filters" : "Hide filters",
          () -> filtersHidden = !filtersHidden));
    }
  }

  /** The toolbar's actions, at its end: document edits, Explain, Open in console, and Refresh. */
  private List<Toolbar.Item> tools(State s, boolean connected, boolean ofDocuments) {
    var items = new ArrayList<Toolbar.Item>();
    items.add(Toolbar.spacer());
    layoutActions(s, ofDocuments, items);
    if (ofDocuments && canEditDocuments(s)) {
      items.addAll(documentActions(s, connected));
    }
    if (ofDocuments) {
      items.add(
          Toolbar.button(Symbol.FLASH, "Explain", connected ? () -> explainInConsole(s) : null));
    } else {
      if (table.kind() == Table.Kind.TABLE) {
        items.add(related.tool(s));
      }
      items.add(exportMenu(s));
    }
    items.add(Toolbar.button(Symbol.CODE, "Open in console", () -> openInConsole(s)));
    items.add(Toolbar.button(Symbol.ARROW_CLOCKWISE, "Refresh", connected ? () -> refresh(s) : null)
        .options(Button.options()
            .state(opening != null && connected ? Button.State.BUSY : Button.State.READY)));
    return items;
  }

  // Insert, and Edit, Copy and Delete of the current document.
  private List<Toolbar.Item> documentActions(State s, boolean connected) {
    boolean free = connected && documentDialog == null && s.guard.locked(this) == null;
    Document current = free ? currentDocument() : null;
    return List.of(
        Toolbar.button(Symbol.ADD, "Insert document", free ? () -> openInsertDocument(s) : null),
        Toolbar.button(
            Symbol.EDIT,
            "Edit document",
            current != null ? () -> openEditDocument(s, current) : null),
        Toolbar.button(
            Symbol.COPY,
            "Copy document",
            current != null ? () -> openCopyDocument(s, current) : null),
        Toolbar.button(
            Symbol.DELETE,
            "Delete document",
            current != null ? () -> openDeleteDocument(s, current) : null));
  }

  /**
   * Opens a console on this table's or collection's connection and database with its query and
   * caret at end, or appends it to an open console on that database when the setting reuses one.
   */
  private void openInConsole(State s) {
    var profile = s.profile(id);
    var group = s.tabs.groupOf(this);
    if (profile == null || group == null) {
      return;
    }
    var text = Language.of(profile.provider()).documents()
        ? documentStatement(parsed().sort())
        : sqlStatement(profile.provider());
    s.openInConsole(id, group, table.container().database().name(), text);
  }

  /** Explain: the plan of the applied Filter and Sort, in a console of its own. */
  private void explainInConsole(State s) {
    var group = s.tabs.groupOf(this);
    if (s.profile(id) != null && group != null) {
      // In the order the tab reads its pages in, whose plan it is.
      var statement = documentStatement(DocumentSession.effectiveSort(parsed().sort()));
      s.explainInConsole(id, group, table.container().database().name(), statement);
    }
  }

  private String sqlStatement(Provider provider) {
    // By the alias the grid's reads give the table, each clause on lines of its own, as they read.
    var sql = new StringBuilder("SELECT * FROM ").append(Rows.qualified(provider, table));
    if (!filter.empty()) {
      sql.append(" AS ").append(Rows.ALIAS);
    }
    if (filter.hasWhere()) {
      sql.append("\nWHERE ").append(filter.where());
    }
    if (filter.hasOrder()) {
      sql.append("\nORDER BY ").append(filter.order());
    }
    return sql.toString();
  }

  // The applied Filter and Sort, read.
  private Servers.Documents.Parsed parsed() {
    try {
      return Servers.Documents.parse(filter);
    } catch (QueryException e) { // the applied filter passed check() before it was applied
      throw new IllegalStateException("Applied filter did not parse", e);
    }
  }

  // The find of the applied Filter, in the order given.
  private String documentStatement(Document sort) {
    var statement =
        new StringBuilder("db.getCollection(").append(Shell.quote(table.name())).append(").find(");
    var applied = parsed().filter();
    if (!applied.isEmpty()) {
      statement.append(Shell.pretty(applied));
    }
    statement.append(')');
    if (!sort.isEmpty()) {
      statement.append(".sort(").append(Shell.pretty(sort)).append(')');
    }
    return statement.toString();
  }

  /** Placeholder body before columns are known: skeleton while opening, else empty. */
  private El openingBody() {
    if (opening != null) {
      return Skeletons.grid("Reading " + table.name());
    }
    return col().grow(1);
  }

  /** The status line after the number of rows: what it says, the last read, edits, and paging. */
  private List<El> footer(
      State s, boolean ofDocuments, DocumentPresentation.View presented, List<El> edited) {
    var end = new ArrayList<El>();
    if (said != null) {
      end.add(Label.label(Label.Variant.MUTED, said).key("said"));
    }
    // The spinner apart from its text, so that the footer can shorten the text in a narrow tab.
    if (busy()) {
      end.add(Progress.spinner().label("Reading"));
    }
    String read = busy() ? "Reading rows…" : readText(ofDocuments);
    end.add(Label.label(Label.Variant.MUTED, read).key("read-status"));
    if (!ofDocuments && fields != null) {
      ResultEdits.editControls(s, this, this, end, edited);
    } else if (ofDocuments && fields != null) {
      String why = documentReadOnlyReason(s);
      if (why != null) {
        end.add(Tooltip.whenShortened(
            Label.label(Label.Variant.MUTED, why).key("edit-status").ellipsis(), why));
      }
    }
    if (presented != null) {
      end.addAll(presented.footer());
    }
    return end;
  }

  private Toolbar.Item exportMenu(State s) {
    boolean ready = columns != null && !pages.isEmpty();
    var profile = s.profile(id);
    var provider = profile == null ? null : profile.provider();
    var cols =
        columns == null ? List.<String>of() : columns.stream().map(Column::name).toList();
    var target = provider == null ? table.name() : Rows.qualified(provider, table);
    var moments = Cells.Moments.of(s);
    var items = ready
        ? List.of(
            Menu.item(
                "Copy as CSV",
                () -> copyExport(
                    s, "CSV", loaded -> Export.csv(cols, loaded, v -> Cells.text(v, moments)))),
            Menu.item(
                "Copy as JSON",
                () -> copyExport(
                    s, "JSON", loaded -> Export.json(cols, loaded, v -> Cells.text(v, moments)))),
            Menu.item(
                "Copy as Markdown",
                () -> copyExport(
                    s,
                    "Markdown",
                    loaded -> Export.markdown(cols, loaded, v -> Cells.text(v, moments)))),
            Menu.item(
                "Copy as SQL INSERT",
                () -> copyExport(
                    s,
                    "SQL INSERT",
                    loaded -> Export.sqlInsertsForFields(
                        target, provider, fields, loaded, v -> Cells.text(v, moments)))))
        : List.<Menu.Item>of();
    return Toolbar.menu(Symbol.ARROW_EXPORT_LTR, "Export", exportMenu, items)
        .options(Button.options()
            .state(ready ? Button.State.READY : Button.State.DISABLED)
            .opens(Side.BOTTOM, Style.Align.END));
  }

  private void copyExport(
      State s, String format, java.util.function.Function<List<List<Object>>, String> formatter) {
    var loaded = new ArrayList<List<Object>>();
    pages.entrySet().stream()
        .sorted(Map.Entry.comparingByKey())
        .forEach(e -> loaded.addAll(e.getValue()));
    if (loaded.isEmpty()) {
      return;
    }
    var refusal = Export.refusal(loaded, format.equals("SQL INSERT"));
    if (refusal != null) {
      say(s, "Not copied as " + format + ": " + refusal);
      return;
    }
    s.app.clipboard().write(formatter.apply(loaded));
    say(s, "Copied " + ConsoleTab.rows(loaded.size(), false) + " as " + format);
  }

  /**
   * The grid and value panel input: a cell that a page holds in part is read whole by its row's
   * key as the panel shows it, and given up once it shows another cell or closes.
   */
  private DocumentPresentation.GridView gridView(State s, App<State> app, boolean ofDocuments) {
    layout.of(s, this, names(columns));
    var shows = inPanel(s);
    // What was asked for a cell the panel no longer shows is given up.
    if (!shows.wanted() && whole != null) {
      if (whole.asked() != null) {
        whole.asked().cancel();
      }
      whole = null;
    }
    return new DocumentPresentation.GridView(
        () -> grid(s, app, ofDocuments),
        value,
        shows.cell(),
        shows.note(),
        shows.waiting(),
        () -> inViewText(ofDocuments),
        () -> gridPaging(s),
        summed::summary);
  }

  /**
   * What the value panel shows of the current cell: the cell or none, a note, whether it waits for
   * a read, and whether it wants the cell's whole value, by the row's key.
   */
  private record InPanel(ValuePanel.Cell cell, String note, boolean waiting, boolean wanted) {
    static final InPanel NONE = new InPanel(null, null, false, false);
  }

  // Whether the cell holds a staged value of its own, which the panel shows in place of the row's.
  private boolean staged(int row, int column) {
    var changes = edits.changes;
    if (changes == null || changes.isEmpty()) {
      return false;
    }
    var status = changes.cellStatus(row, column);
    return status == DataGrid.Status.CHANGED || status == DataGrid.Status.ERROR;
  }

  /** Whether the cell (or its row) has an uncommitted staged change or modified open editor. */
  boolean isCellEdited(int row, int column) {
    var changes = edits.changes;
    if (changes == null) {
      return false;
    }
    if (!changes.isEmpty() && changes.cellStatus(row, column) != DataGrid.Status.UNCHANGED) {
      return true;
    }
    return selection.isEditing()
        && selection.editingRow() == row
        && layout.column(selection.editingColumn()) == column
        && !Objects.equals(selection.draft(), changes.cell(row, column));
  }

  /** What the open value panel shows of the current cell, read where its page is not held. */
  private InPanel inPanel(State s) {
    int row = selection.row();
    int column = layout.column(selection.column());
    if (!value.open
        || fields == null
        || row < 0
        || row >= gridRowCount()
        || column < 0
        || column >= columns.size()) {
      return InPanel.NONE;
    }
    var changes = edits.changes;
    if (changes != null && !changes.isEmpty() && changes.isNew(row)) {
      boolean set = ResultEdits.insertedColumns(changes).get(changes.key(row)).contains(column);
      var v = set ? changes.cell(row, column) : ValuePanel.DEFAULT;
      return new InPanel(cell(column, v), null, false, false);
    }
    int pos = positionOf(row);
    if (!loaded(pos)) {
      // Out of the pages held, as after a refresh far from it: read as a page in view.
      long page = pos / PAGE;
      if (!closed && failure == null && opening == null && !ending) {
        read(s, page, Lane.Priority.VIEW);
      }
      boolean waiting = opening != null || reading.containsKey(page);
      return new InPanel(waiting ? cell(column, null) : null, null, waiting, false);
    }
    if (staged(row, column)) {
      return new InPanel(cell(column, changes.cell(row, column)), null, false, false);
    }
    var values = rowValues(pos);
    var v = values.get(column);
    if (!(v instanceof Cut)) {
      return new InPanel(cell(column, v), null, false, false);
    }
    // A row named by all its values cannot be by one it holds in part.
    if (!Changes.keyed(naming()) || !Changes.names(naming(), values)) {
      return new InPanel(
          cell(column, v),
          Cells.icon(v).tooltip()
              + "; without a whole primary or unique key the rest cannot be read",
          false,
          false);
    }
    return partial(s, values, column, v);
  }

  /** A value the row as read holds in part: its whole value, asked for by the row's key. */
  private InPanel partial(State s, List<Object> values, int column, Object v) {
    // The row as read: a page read again may hold another value of the same start.
    if (whole == null || whole.row() != values || whole.column() != column) {
      ask(s, values, column);
    }
    if (whole == null) {
      return new InPanel(cell(column, v), Cells.icon(v).tooltip(), false, true);
    }
    if (whole.asked() != null) {
      return new InPanel(cell(column, v), null, true, true);
    }
    if (whole.failure() != null) {
      return new InPanel(cell(column, v), whole.failure(), false, true);
    }
    return new InPanel(cell(column, whole.text()), null, false, true);
  }

  /** The value panel's cell of the column, with the value. */
  private ValuePanel.Cell cell(int column, Object v) {
    var c = columns.get(column);
    return new ValuePanel.Cell(c.name(), c.type(), fields.get(column).kind(), v);
  }

  /**
   * Asks for the whole value of the row's column, in place of what was asked before; not while
   * the tab cannot read, which leaves nothing asked.
   */
  private void ask(State s, List<Object> row, int column) {
    if (whole != null && whole.asked() != null) {
      whole.asked().cancel();
    }
    whole = null;
    var lane = closed || failure != null || opening != null ? null : s.catalog.lane(s, id, table);
    if (lane == null) {
      return;
    }
    var live = s.catalog.live(id);
    var of = table;
    var with = naming();
    var asked = lane.ask(
        s.app,
        "read a value of " + table.name(),
        Lane.Priority.VIEW,
        link -> Optional.ofNullable(link.whole(of, with, row, column)),
        text -> whole = new Whole(row, column, null, text.orElse(null), null),
        error -> {
          whole = null;
          if (error instanceof InterruptedException) {
            return; // the lane closed under it: asked again as the panel shows it
          }
          if (error instanceof ConnectionException
              || error instanceof QueryException e
                  && (e.failure() == QueryException.Failure.CONNECTION_LOST
                      || e.failure() == QueryException.Failure.ABORTED)) {
            failed(s, error, false, live, lane);
            return;
          }
          var detail = CatalogTree.words(live, detail(error));
          whole = new Whole(
              row,
              column,
              null,
              null,
              "Could not be read whole" + (detail.isEmpty() ? "" : ": " + detail));
        });
    whole = new Whole(row, column, asked, null, null);
  }

  /** The rows wholly in view, as "Rows 201–223"; empty before the grid was laid out. */
  private String inViewText(boolean documents) {
    int top = selection.firstRowInView();
    int bottom = selection.lastRowInView();
    if (top < 0 || bottom < top) {
      return "";
    }
    var changes = edits.changes;
    if (changes != null && !changes.isEmpty()) {
      var at = ResultEdits.positions(changes, top, bottom);
      if (at == null) {
        return "";
      }
      top = at[0];
      bottom = at[1];
    }
    if (top >= rows) {
      return "";
    }
    // Not the row that asks whether there are more, which is not known to be there.
    return DocumentPresentation.range(top + 1L, Math.min(bottom + 1L, rows), documents);
  }

  /**
   * Paging that scrolls the grid a page, the rows in view, back or on, or to its start or end; the
   * selection stays. Each is off where the grid shows its first or last row already.
   */
  private DocumentPresentation.Paging gridPaging(State s) {
    int total = gridRowCount();
    int top = selection.firstRowInView();
    int bottom = selection.lastRowInView();
    return new DocumentPresentation.Paging(
        top > 0,
        bottom >= 0 && bottom < total - 1,
        () -> {
          toLast = false;
          selection.scrollToRow(0);
        },
        () -> {
          toLast = false;
          int from = selection.firstRowInView();
          int to = selection.lastRowInView();
          selection.scrollToRow(Math.max(0, from - (to - from + 1)));
        },
        () -> {
          toLast = false;
          selection.scrollToRow(selection.lastRowInView() + 1);
        },
        () -> lastPage(s));
  }

  /** The page of documents for the JSON and Tree strategies. */
  private DocumentPresentation.DocumentPage documentPage(State s) {
    long page = presentation.page();
    var read = documents.get(page);
    long from = page * PAGE;
    long to = read == null ? Math.min(from + PAGE, shown()) : from + read.size();
    boolean loading = read == null && (reading.containsKey(page) || opening != null);
    var paging = new DocumentPresentation.Paging(
        page > 0,
        (page + 1) * PAGE < shown(),
        () -> chosen(s, 0),
        () -> chosen(s, page - 1),
        () -> chosen(s, page + 1),
        () -> lastPage(s));
    return new DocumentPresentation.DocumentPage(
        "q" + query + "-p" + page,
        read,
        0,
        read == null ? 0 : read.size(),
        from,
        to,
        loading,
        "Documents of " + table.name(),
        paging,
        treeMenu,
        doc -> documentMenu(s, doc));
  }

  /** How many rows, and what the number rests on; empty before the first read. */
  String rowsText() {
    return rowsText(false);
  }

  /** How many rows or documents, and what the number rests on; empty before the first read. */
  String rowsText(boolean documents) {
    if (fields == null) {
      return "";
    }
    var n = ConsoleTab.rows(rows, documents);
    var text = switch (counted) {
      case ESTIMATED -> "About " + n + ", as the server estimates";
      case AT_LEAST -> "At least " + n;
      case EXACT -> n;
    };
    if (rows > DocumentPresentation.GRID_ROWS) {
      text += " · the first "
          + String.format(Locale.ROOT, "%,d", DocumentPresentation.GRID_ROWS)
          + " are shown";
    }
    if (counting != null) {
      // First, as a failure below, so that a narrow line cuts the number short and not this.
      return "Counting… · " + Character.toLowerCase(text.charAt(0)) + text.substring(1);
    }
    if (countFailure != null) {
      // First, so that a narrow line cuts the number short and not this; why is in its tooltip.
      return "Count failed · " + Character.toLowerCase(text.charAt(0)) + text.substring(1);
    }
    return text;
  }

  /** What the last read took. */
  private String readText(boolean documents) {
    if (took < 0) {
      return "";
    }
    return "Read " + ConsoleTab.rows(got, documents) + " in "
        + Format.DURATION.text(Duration.ofNanos(took));
  }

  /** Why the tab cannot read, with what the user can do; null while it can. */
  private El note(State s, boolean connected, boolean ofDocuments) {
    var name = table.name();
    if (!connected) {
      boolean connecting = s.catalog.active(id);
      var lost = s.catalog.lost(id);
      String text = lost != null ? CatalogTree.why(lost) : "Its connection is closed.";
      text += " What shows was read before, and may have changed since.";
      return Callout.callout(
          Callout.Kind.WARNING,
          connecting ? "Connecting…" : DISCONNECTED,
          text,
          connecting
              ? new El[0]
              : new El[] {button(SECONDARY, "Connect", () -> s.catalog.connect(s, id))});
    }
    // The refused or unapplied clauses beside, not in place of, why the applied ones could not be
    // read.
    El clauseNote = null;
    if (refused != null) {
      clauseNote = Callout.callout(
          Callout.Kind.DANGER, ofDocuments ? "Filter refused" : "Clause refused", refused);
    } else if (unapplied != null) {
      clauseNote = Callout.callout(Callout.Kind.WARNING, "Filter not applied", unapplied);
    }
    if (failure == null) {
      return clauseNote;
    }
    var words = switch (failure.problem()) {
      case GONE ->
        new String[] {"Not found", name + " is no longer there, or this user may not see it."};
      case DENIED ->
        new String[] {"Access denied", "The server does not let this user read " + name + "."};
      case CHANGED ->
        new String[] {"Columns changed", "The columns of " + name + " changed while it was read."};
      case LOST ->
        new String[] {
          DISCONNECTED,
          "The connection was lost: the server closed it, or the network to it failed."
        };
      case DISCARDED ->
        new String[] {
          DISCONNECTED, "The connection was closed, as the server did not stop a cancelled read."
        };
      case UNOPENED -> new String[] {"The database could not be opened", null};
      case CANCELLED -> new String[] {"Cancelled", "The server cancelled the read."};
      case OTHER -> new String[] {"Could not be read", "The server could not read " + name + "."};
    };
    var text = CatalogTree.join(words[1], failure.detail());
    El failed = Callout.callout(
        Callout.Kind.DANGER, words[0], text, button(SECONDARY, "Try again", () -> refresh(s)));
    return clauseNote == null
        ? failed
        : col().gap(Theme.CURRENT.get().space().s()).child(clauseNote).child(failed);
  }

  /** The rows in the grid, late: a row not read yet shows the grid's loading cells. */
  private El grid(State s, App<State> app, boolean ofDocuments) {
    var moments = Cells.Moments.of(s);
    momentsShown = Cells.refreshed(find, momentsShown, moments);
    var editable = edits.editable;
    var changes = edits.changes;
    BooleanSupplier free = () ->
        edits.writing == null && s.guard.locked(this) == null && ResultEdits.current(s, this, this);
    boolean edited = editable != null && changes != null;
    int count = edited ? changes.rowCount() : gridRows();
    var inserted = edited ? ResultEdits.insertedColumns(changes) : Map.<Long, Set<Integer>>of();
    var shown = new ArrayList<DataGrid.Column>();
    for (int c = 0; c < columns.size(); c++) {
      var col = column(c, ofDocuments, moments);
      if (edited) {
        col = ResultEdits.editedColumn(this, col, c, free, false, moments, inserted);
      }
      shown.add(related.column(s, col, c));
    }
    keysFailed &= menu.isOpen();
    var options = DataGrid.options()
        .select(selection)
        .rowNumbers()
        .adaptiveHeaders()
        .highlightCrosshair()
        .nullBadge(true)
        .copy(app.clipboard())
        .nullText(Cells.nullText(s.settings.copyNull()))
        .copyLimit(
            100_000, copy -> say(s, "Only rows that were read can be copied; select fewer rows."))
        .compactMenus(true)
        // The user's newer selection, even when nothing scrolls: no jump to the end at the count.
        .onSelect(() -> toLast = false)
        .find(app, find)
        .loading(this::gridRowLoaded, (from, to) -> wantGrid(s, from, to))
        // Nothing to do: the build it causes brings the footer's rows in view along.
        .onRowsInView((from, to) -> {});
    if (ofDocuments) {
      options.contextMenu(menu, (row, _) -> documentMenu(s, documentAt(row)));
    } else {
      options.contextMenu(
          menu,
          (row, column) -> ForeignKeys.gridMenu(s, this, row, column),
          (_, _) -> List.of(refreshItem(s)));
    }
    sorting(s, options);
    filtering(s, options, ofDocuments);
    layout.apply(options, s, this);
    if (noMatches(count)) {
      options.empty(noMatch(s, ofDocuments));
    }
    if (edited) {
      ResultEdits.configureGrid(s, this, options, free, true);
    }
    El grid = DataGrid.dataGrid(shown, count, options)
        .key("grid")
        .label("Rows of " + table.name())
        .defaultFocus()
        // Any user scroll of the grid's rows or columns cancels a pending jump to the end.
        .onUserScroll(() -> toLast = false);
    // After the grid has moved the selection with its rows.
    summed.build(
        layout.shown(shown),
        selection,
        count,
        this::gridRowLoaded,
        selectedPages(count, layout.shownCount()),
        changes,
        edits.revision,
        layout.key());
    if (edited) {
      Predicate<Key> guard = k -> ResultEdits.rejectUnloadedKey(app, this, k);
      grid.onKeyFirst(guard);
    }
    return ofDocuments ? grid : related.around(s, grid);
  }

  // Only once the end is known. A page past the end or an estimate says nothing of it.
  private boolean noMatches(int count) {
    return count == 0
        && counted == Counted.EXACT
        && !filter.where().isEmpty()
        && fields != null
        && opening == null
        && failure == null;
  }

  /** What the grid shows under its header where the applied filter keeps no row. */
  private El noMatch(State s, boolean ofDocuments) {
    return EmptyState.emptyState(
        Symbol.FILTER,
        ofDocuments ? "No documents match" : "No rows match",
        ofDocuments
            ? "Filter and the header filters keep no document of the collection."
            : "WHERE and the header filters keep no row of the table.",
        button(SECONDARY, "Clear filters", canApply(s) ? () -> unfilter(s) : null)
            .key("unfilter"));
  }

  /** Clears WHERE or Filter with its header filters and the builder's clause, keeping the order. */
  private void unfilter(State s) {
    apply(s, new Rows.Filter("", filter.order()), sorted, Made.NONE, true, false);
  }

  /**
   * The pages that hold the selected rows, null where one is not read, which the selection's sum
   * reads; none where it holds more cells than are summed.
   */
  private List<List<List<Object>>> selectedPages(int count, int columns) {
    var ranges = new ArrayList<DataGrid.Range>();
    for (var r : selection.ranges()) {
      if (r.top() < count && r.left() < columns) {
        ranges.add(new DataGrid.Range(
            r.top(), r.left(), Math.min(r.bottom(), count - 1), Math.min(r.right(), columns - 1)));
      }
    }
    if (DataGrid.cellCount(ranges, columns) > DocumentPresentation.SUMMARY_CELLS) {
      return List.of();
    }
    var numbers = new TreeSet<Long>();
    for (var r : ranges) {
      addPages(r, numbers);
    }
    var held = new ArrayList<List<List<Object>>>(numbers.size());
    numbers.forEach(p -> held.add(pages.get(p)));
    return held;
  }

  /** Adds the numbers of the pages that hold the table's rows of the range, past new rows. */
  private void addPages(DataGrid.Range range, Set<Long> numbers) {
    int top = range.top();
    while (top <= range.bottom() && positionOf(top) < 0) {
      top++;
    }
    int bottom = range.bottom();
    while (bottom >= top && positionOf(bottom) < 0) {
      bottom--;
    }
    if (top <= bottom) {
      for (long p = positionOf(top) / PAGE; p <= positionOf(bottom) / PAGE; p++) {
        numbers.add(p);
      }
    }
  }

  /** The grid's column c, sortable from its header where the language and column allow it. */
  private DataGrid.Column column(int c, boolean ofDocuments, Cells.Moments moments) {
    var kind = fields == null ? null : fields.get(c).kind();
    var col = Cells.column(columns.get(c), kind, widths, c, row -> value(row, c), moments);
    return sortable(columns.get(c).name(), ofDocuments) ? col.sortable(true) : col;
  }

  /** The header sort of the grid: its arrows, and presses while the tab can apply. */
  private void sorting(State s, DataGrid.Options options) {
    var profile = s.profile(id);
    var keys = profile == null ? List.<DataGrid.SortKey>of() : sortKeys(profile.provider());
    options.sort(keys, canApply(s) ? next -> sort(s, next) : null);
  }

  /** The header filters of the grid: funnels on filterable columns, and changes while applicable. */
  private void filtering(State s, DataGrid.Options options, boolean ofDocuments) {
    options
        .filterable(
            c -> c >= 0 && c < columns.size() && filterable(columns.get(c).name(), ofDocuments))
        .filters(activeFilters(ofDocuments), canApply(s) ? next -> filter(s, next) : null);
  }

  /** Base table rows in the grid (excluding staged new rows), which counts them in an int. */
  private int gridRows() {
    long n = shown();
    if (!originals.isEmpty()) {
      n = Math.max(n, originals.lastKey() + 1L); // an edited row past a shrunk end
    }
    return (int) Math.min(n, DocumentPresentation.GRID_ROWS);
  }

  /** Total rows shown in the grid, including staged new rows. */
  int gridRowCount() {
    var changes = edits.changes;
    return changes == null || changes.isEmpty() ? gridRows() : changes.rowCount();
  }

  /** Table position for a grid row, or -1 if it is a staged new row or out of range. */
  int positionOf(int gridRow) {
    return ResultEdits.position(edits.changes, gridRow);
  }

  private boolean gridRowLoaded(int gridRow) {
    var changes = edits.changes;
    long key = changes == null ? gridRow : changes.key(gridRow); // a staged new row's is below 0
    return key < 0 || loaded((int) key);
  }

  private void wantGrid(State s, int gridFrom, int gridTo) {
    var changes = edits.changes;
    if (changes == null || changes.isEmpty()) {
      want(s, gridFrom, gridTo);
      return;
    }
    var at = ResultEdits.positions(changes, gridFrom, gridTo);
    if (at == null) {
      want(s, 0, -1);
    } else {
      want(s, at[0], at[1]);
    }
  }

  boolean loaded(int pos) {
    if (!originals.isEmpty() && originals.containsKey(pos)) {
      return true;
    }
    var page = pages.get((long) pos / PAGE);
    return page != null && pos % PAGE < page.size();
  }

  private Object value(int gridRow, int column) {
    int pos = positionOf(gridRow);
    if (pos < 0) {
      return null;
    }
    if (!originals.isEmpty()) {
      var rowValues = originals.get(pos);
      if (rowValues != null) {
        return rowValues.get(column);
      }
    }
    return pages.get((long) pos / PAGE).get(pos % PAGE).get(column);
  }

  List<Object> rowValues(int row) {
    if (!originals.isEmpty()) {
      var rowValues = originals.get(row);
      if (rowValues != null) {
        return rowValues;
      }
    }
    return pageRow(row);
  }

  private List<Object> pageRow(int row) {
    if (row < 0) {
      return null;
    }
    var page = pages.get((long) row / PAGE);
    int offset = row % PAGE;
    return page != null && offset < page.size() ? page.get(offset) : null;
  }

  // Editing and Guard participation

  /** Sets up editing directly from the table, catalog columns, and page fields without a query. */
  private void configureEdits(State s, Live live, boolean checked) {
    clearEdits();
    var profile = s.profile(id);
    if (profile == null || !(Language.of(profile.provider()) instanceof Language.Sql)) {
      return; // MongoDB and deleted connections stay as they were
    }
    if (profile.readOnly()) {
      edits.readOnlyReason = ResultEdits.READ_ONLY_CONNECTION;
      return;
    }
    if (table.kind().isView()) {
      edits.readOnlyReason = ResultEdits.VIEW_READ_ONLY;
      return;
    }
    if (table.kind() != Table.Kind.TABLE) {
      edits.readOnlyReason = ResultEdits.FOREIGN_TABLE_READ_ONLY;
      return;
    }
    if (!checked) {
      edits.readOnlyReason = ResultEdits.CHECK_FAILED;
      return;
    }
    if (naming == null) {
      edits.readOnlyReason =
          columns.isEmpty() ? ResultEdits.NO_COLUMNS : ResultEdits.HIDDEN_PRIMARY_KEY;
      return;
    }
    edits.live = live;
    edits.database = table.container().database().name();
    edits.editable = new Editable(table, naming, naming);
    edits.keyName = Changes.keyed(columns) ? Keys.PRIMARY_KEY : ResultEdits.UNIQUE_KEY;
    edits.changes = ResultEdits.gridChanges(s, this);
  }

  private void clearEdits() {
    edits.stop();
    edits.discard(this);
    edits.editable = null;
    edits.readOnlyReason = null;
    edits.changes = null;
    edits.live = null;
    edits.database = null;
    preview = null;
  }

  boolean hasPendingChanges() {
    return edits.hasPending(this);
  }

  int pendingChanges() {
    return edits.pendingCount(this);
  }

  boolean writingChanges() {
    return edits.writing != null || (documentDialog != null && documentDialog.writing != null);
  }

  /** Whether this tab is a writable MongoDB collection (not a view and not read-only). */
  boolean canEditDocuments(State s) {
    var profile = s.profile(id);
    return profile != null
        && Language.of(profile.provider()).documents()
        && !profile.readOnly()
        && table.kind() == Table.Kind.TABLE;
  }

  private String documentReadOnlyReason(State s) {
    var profile = s.profile(id);
    if (profile == null) {
      return null;
    }
    if (profile.readOnly()) {
      return ResultEdits.READ_ONLY_CONNECTION;
    }
    if (table.kind().isView()) {
      return ResultEdits.VIEW_READ_ONLY;
    }
    return null;
  }

  /** The document at the 0-based collection position in the loaded pages, or null. */
  Document documentAt(int pos) {
    if (pos < 0) {
      return null;
    }
    var page = documents.get((long) pos / PAGE);
    int offset = pos % PAGE;
    return page != null && offset < page.size() ? page.get(offset) : null;
  }

  /** The active document in the current view (Grid row, JSON caret, or Tree selection), or null. */
  Document currentDocument() {
    return presentation.isGrid() ? documentAt(selection.row()) : presentation.currentDocument();
  }

  private Menu.Item refreshItem(State s) {
    return Menu.item("Refresh", () -> refresh(s)).icon(Symbol.ARROW_CLOCKWISE);
  }

  /** Context menu items for a collection's Grid or Tree view. */
  List<Menu.Item> documentMenu(State s, Document doc) {
    var refresh = refreshItem(s);
    if (!canEditDocuments(s)) {
      return List.of(refresh);
    }
    boolean free =
        s.catalog.connected(id) && documentDialog == null && s.guard.locked(this) == null;
    return List.of(
        Menu.item("Edit document…", free && doc != null ? () -> openEditDocument(s, doc) : null)
            .icon(Symbol.EDIT),
        Menu.item("Copy document…", free && doc != null ? () -> openCopyDocument(s, doc) : null)
            .icon(Symbol.COPY),
        Menu.item("Insert document…", free ? () -> openInsertDocument(s) : null).icon(Symbol.ADD),
        Menu.separator(),
        refresh,
        Menu.separator(),
        Menu.item("Delete document…", free && doc != null ? () -> openDeleteDocument(s, doc) : null)
            .icon(Symbol.DELETE)
            .danger());
  }

  void openInsertDocument(State s) {
    if (!canEditDocuments(s)
        || !s.catalog.connected(id)
        || documentDialog != null
        || s.guard.locked(this) != null) {
      return;
    }
    documentProblem = null;
    documentDialog = DocumentDialog.insert(this);
  }

  void openEditDocument(State s, Document original) {
    if (!canEditDocuments(s)
        || !s.catalog.connected(id)
        || documentDialog != null
        || s.guard.locked(this) != null
        || original == null) {
      return;
    }
    documentProblem = null;
    if (!original.has("_id")) {
      documentProblem = new ConsoleTab.Problem(
          "Document cannot be edited", "This document has no _id field and cannot be replaced.");
      return;
    }
    var formatted = DocumentEdit.roundTripped(original);
    if (formatted.isEmpty()) {
      documentProblem = new ConsoleTab.Problem(
          "Document cannot be edited",
          "This document cannot be represented in shell notation without changing its values or"
              + " types, so it was not opened for editing.");
      return;
    }
    documentDialog = DocumentDialog.edit(this, original, formatted.get());
  }

  void openCopyDocument(State s, Document original) {
    if (!canEditDocuments(s)
        || !s.catalog.connected(id)
        || documentDialog != null
        || s.guard.locked(this) != null
        || original == null) {
      return;
    }
    documentProblem = null;
    var formatted = DocumentEdit.roundTripped(original).isPresent()
        ? DocumentEdit.roundTripped(original.without("_id"))
        : Optional.<String>empty();
    if (formatted.isEmpty()) {
      documentProblem = new ConsoleTab.Problem(
          "Document cannot be copied",
          "This document cannot be represented in shell notation without changing its values or"
              + " types, so it was not opened for copying.");
      return;
    }
    documentDialog = DocumentDialog.copy(this, formatted.get());
  }

  void openDeleteDocument(State s, Document original) {
    if (!canEditDocuments(s)
        || !s.catalog.connected(id)
        || documentDialog != null
        || s.guard.locked(this) != null
        || original == null) {
      return;
    }
    documentProblem = null;
    if (!original.has("_id")) {
      documentProblem = new ConsoleTab.Problem(
          "Document cannot be deleted", "This document has no _id field and cannot be deleted.");
      return;
    }
    // The server's equality does not tell every value the shell cannot write apart, such as a
    // DBPointer's namespace: such a document is not deleted by its likeness either.
    if (DocumentEdit.roundTripped(original).isEmpty()) {
      documentProblem = new ConsoleTab.Problem(
          "Document cannot be deleted",
          "This document cannot be represented in shell notation without changing its values or"
              + " types, so it was not opened for deleting.");
      return;
    }
    documentDialog = DocumentDialog.delete(this, original);
  }

  void closeDocumentDialog() {
    if (documentDialog != null) {
      documentDialog.close();
      documentDialog = null;
    }
  }

  void settledFromDocumentEdit(State s, boolean reload) {
    if (!reload && asked(s) != null) {
      // What waited for the write waits no longer: the dialog shows what the write came to.
      s.guard.pending = null;
    } else {
      settle(s);
    }
    if (reload && !closed) {
      open(s, true);
    }
  }

  /** The edit, insert, copy, preview, or delete dialog for a collection, while open; or null. */
  El documentView(State s, App<State> app) {
    return documentDialog == null ? null : documentDialog.view(s, app);
  }

  boolean atStake() {
    return hasPendingChanges() || writingChanges() || documentDraft();
  }

  // An open document dialog whose text the user changed, or that a write left with its text.
  private boolean documentDraft() {
    return documentDialog != null && documentDialog.draft();
  }

  @Override
  public UUID connectionId() {
    return id;
  }

  @Override
  public boolean atStake(Guard.Scope scope) {
    return switch (scope) {
      case BOTH, CHANGES -> atStake();
      case TRANSACTION -> false;
    };
  }

  Guard.Pending.Question asked(State s) {
    return s.guard.pending instanceof Guard.Pending.Question question && question.tab() == this
        ? question
        : null;
  }

  @Override
  public El question(State s) {
    var asked = asked(s);
    if (asked == null) {
      return null;
    }
    return ResultEdits.discardDialog(
        s.title(this),
        asked.what(),
        writingChanges(),
        pendingChanges() + (documentDraft() ? 1 : 0),
        edits.unknown,
        () -> answer(s, null),
        () -> answer(s, ConsoleTab.STOP_WRITES),
        () -> answer(s, ConsoleTab.DISCARD));
  }

  void answer(State s, String choice) {
    var asked = asked(s);
    if (asked == null) {
      return;
    }
    if (choice == null) {
      s.guard.pending = null;
      return;
    }
    switch (choice) {
      case ConsoleTab.DISCARD -> {
        edits.discard(this);
        preview = null;
        closeDocumentDialog();
      }
      case ConsoleTab.STOP_WRITES -> {
        ResultEdits.cancelWrite(s, this, this);
        if (documentDialog != null) {
          documentDialog.cancelWrite(s);
        }
      }
      default -> throw new IllegalArgumentException(choice);
    }
    settle(s);
  }

  private void settle(State s) {
    var asked = asked(s);
    if (asked != null && !atStake(asked.scope())) {
      s.guard.pending = null;
      asked.then().run();
    }
  }

  /** The DML Preview dialog before committing table edits, while it is open; or null. */
  El previewDialog(State s, App<State> app) {
    return ResultEdits.previewDialog(s, this, app);
  }

  @Override
  public Guard.Guarded guarded() {
    return this;
  }

  @Override
  public boolean owns(ResultEdits.Target target) {
    return !closed && target == this;
  }

  @Override
  public ResultEdits.Preview preview() {
    return preview;
  }

  @Override
  public void preview(ResultEdits.Preview next) {
    preview = next;
  }

  @Override
  public String committedHint() {
    return ResultEdits.TABLE_COMMITTED_HINT;
  }

  @Override
  public String connectionChangedReason(State s) {
    return s.catalog.connected(id)
        ? ResultEdits.TABLE_CONNECTION_CHANGED
        : ResultEdits.NOT_CONNECTED;
  }

  @Override
  public void settledFromEdit(State s) {
    settle(s);
    if (reread) {
      reread = false;
      open(s, true); // rows may have moved, been removed, or gained generated keys
    }
  }

  @Override
  public ResultEdits edits() {
    return edits;
  }

  @Override
  public DataGrid.Selection selection() {
    return selection;
  }

  @Override
  public List<Field> fields() {
    return fields;
  }

  @Override
  public GridLayout layout() {
    return layout;
  }

  @Override
  public int rowCount() {
    return gridRows();
  }

  @Override
  public boolean rowLoaded(int row) {
    return row >= 0 && row < gridRows() && loaded(row);
  }

  @Override
  public List<Object> rowAt(int row) {
    return rowValues(row);
  }

  @Override
  public List<Object> tableRow(int rowIndex) {
    return rowValues(rowIndex);
  }

  @Override
  public boolean hasUnloaded() {
    // Up to the last row the grid shows, which may be an edited one past a shrunk end.
    return counted != Counted.EXACT || more || rangeUnloaded(0, gridRows() - 1);
  }

  @Override
  public boolean rangeUnloaded(int top, int bottom) {
    int total = gridRows();
    if (top < 0 || bottom >= total) {
      return true;
    }
    long firstPage = (long) top / PAGE;
    long lastPage = (long) bottom / PAGE;
    for (long p = firstPage; p <= lastPage; p++) {
      var page = pages.get(p);
      int from = (int) Math.max(top, p * PAGE);
      int to = (int) Math.min(bottom, p * PAGE + PAGE - 1);
      int needed = to - (int) (p * PAGE) + 1;
      if (page != null && page.size() >= needed) {
        continue;
      }
      int have = page == null ? 0 : page.size();
      for (int r = Math.max(from, (int) (p * PAGE) + have); r <= to; r++) {
        if (!originals.containsKey(r)) {
          return true;
        }
      }
    }
    return false;
  }

  @Override
  public void beforeStage(State s, int row) {
    if (!originals.containsKey(row)) {
      var shown = pageRow(row);
      var before = undone.remove(row);
      if (before != null && !before.equals(shown)) {
        forgetHistory(); // its steps here are of another row, which must not replay on this one
      }
      if (shown != null) {
        originals.put(row, shown);
      }
    }
  }

  @Override
  public void afterChange() {
    var changes = edits.changes;
    if (changes == null) {
      originals.clear();
      undone.clear();
      return;
    }
    for (var gc : changes.changes()) {
      if (gc.key() >= 0) {
        keepRow((int) gc.key());
      }
    }
    boolean keepHistory = edits.hasHistory();
    var it = originals.entrySet().iterator();
    while (it.hasNext()) {
      var entry = it.next();
      int gridRow = changes.rowOf(entry.getKey());
      if (gridRow < 0 || changes.rowStatus(gridRow) == DataGrid.Status.UNCHANGED) {
        if (keepHistory) {
          undone.put(entry.getKey(), entry.getValue());
        }
        it.remove();
      }
    }
    if (!keepHistory) {
      undone.clear();
    }
  }

  @Override
  public void onCleared() {
    originals.clear();
    undone.clear();
  }

  @Override
  public void applyCommitted(Map<Integer, Map<Integer, Object>> applied, boolean reload) {
    whole = null;
    // A moment as well, which the server gives with an offset of its own; and any row of a table
    // without a primary key, whose rows are in the order of all their values.
    reread = reload
        || !Changes.keyed(columns)
        || applied.entrySet().stream().anyMatch(e -> {
          var original = originals.get(e.getKey());
          return original != null && changesKey(original, e.getValue())
              || e.getValue().values().stream().anyMatch(OffsetDateTime.class::isInstance);
        });
    if (reread) {
      return; // read anew once settled, as the server holds them
    }
    var updatedPages = new HashMap<Long, List<List<Object>>>();
    for (var entry : applied.entrySet()) {
      int rowIndex = entry.getKey();
      long pageKey = (long) rowIndex / PAGE;
      var page = updatedPages.get(pageKey);
      if (page == null) {
        var existing = pages.get(pageKey);
        if (existing == null) {
          continue;
        }
        page = new ArrayList<>(existing);
        updatedPages.put(pageKey, page);
      }
      int offset = rowIndex % PAGE;
      var original = originals.get(rowIndex);
      // Not where the page, read again since, holds another row at the edited row's position.
      if (offset < page.size() && (original == null || sameKey(original, page.get(offset)))) {
        var updated = new ArrayList<>(page.get(offset));
        entry.getValue().forEach(updated::set);
        page.set(offset, Collections.unmodifiableList(updated));
      }
    }
    updatedPages.forEach((p, list) -> pages.put(p, List.copyOf(list)));
  }

  private void keepRow(int row) {
    if (!originals.containsKey(row)) {
      // Undo and redo replay an edit on the row it was made on, also where another shows now.
      var original = undone.get(row);
      if (original == null) {
        original = pageRow(row);
      }
      if (original != null) {
        originals.put(row, original);
      }
    }
  }
}
