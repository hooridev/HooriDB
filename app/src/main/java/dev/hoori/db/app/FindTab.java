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
import com.rethinkj.ui.kit.TextField;
import com.rethinkj.ui.kit.Theme;
import com.rethinkj.ui.kit.Tooltip;
import dev.hoori.db.core.catalog.Container;
import dev.hoori.db.core.catalog.Database;
import dev.hoori.db.core.catalog.Schema;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.find.Candidate;
import dev.hoori.db.core.find.Finder;
import dev.hoori.db.core.find.Found;
import dev.hoori.db.core.find.Search;
import dev.hoori.db.core.query.QueryException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

/**
 * A search of a database or schema of a connection: the names and definitions of its objects, or
 * the values in its tables, on a session of the tab's own, which it opens for its first search,
 * read-only at a server of SQL as the tree's, and which nothing else uses. A search in data reads
 * the tables and their estimated sizes first, which the user chooses from, and then searches one
 * table after another, each in one query, at most {@link Search#LIMIT} rows of it counted; it can
 * be cancelled between and in its queries. A column's hits open as its table filtered.
 */
final class FindTab extends BrowsingTab {

  private static final DataGrid.Align LEFT = DataGrid.Align.LEFT;
  private static final DataGrid.Align RIGHT = DataGrid.Align.RIGHT;

  /** What is searched. */
  enum In {
    OBJECTS("Objects"),
    DATA("Data");

    final String title;

    In(String title) {
      this.title = title;
    }
  }

  static final List<In> INS = List.of(In.values());
  static final List<Search.Match> MATCHES = List.of(Search.Match.values());

  private static final String TABLE = "Table";
  private static final String NO_HITS = "no-hits";

  /** Why a call failed: a title and what the server said. */
  record Problem(String title, String text) {}

  /** A row of the results of a search in data: a column's hits, or a table not searched. */
  sealed interface Result permits Hit, Skipped {
    Candidate table();
  }

  /**
   * A column's hits: the rows counted, and whether the table had more; of a collection's field,
   * the filter that counted them, which opening it applies.
   */
  record Hit(Candidate table, String column, int rows, boolean more, Optional<String> filter)
      implements Result {}

  /** A table that was not searched, and why, as the server said. */
  record Skipped(Candidate table, String why) implements Result {}

  final Container scope;
  In in = In.OBJECTS;
  String text = "";
  Search.Match match = Search.Match.CONTAINS;
  boolean caseSensitive;
  boolean others; // other types as their text, in data
  final Menu.State matchMenu = new Menu.State();

  private final FindResults found = new FindResults(this);
  private boolean narrow;
  Search searched; // the last search in data that ran or runs, or null
  boolean searchedOthers;
  List<Candidate> candidates; // the tables to choose from, null until read
  boolean[] chosen = new boolean[0]; // by candidate
  final List<Result> hits = new ArrayList<>(); // of the last search in data
  List<Candidate> queue = List.of(); // the tables of the search in data under way or last
  int done; // of them searched
  boolean cancelled; // the last search in data was cancelled
  private boolean searching;
  private String asking; // what it is, as the status line says it
  Problem problem; // why the last call failed, or null
  boolean tried; // the user tried to search with what cannot be searched for
  String said; // what the tab says for a while in its status line, or null
  private int says;

  final DataGrid.Selection results = new DataGrid.Selection(DataGrid.Mode.ROWS);
  final DataGrid.Selection tables = new DataGrid.Selection(DataGrid.Mode.CELLS);
  private final GridColumns hitWidths = new GridColumns();
  private final GridColumns tableWidths = new GridColumns();

  /** A search of the scope, with this text in its field to start with. */
  FindTab(State state, UUID id, Container scope, String text) {
    super(state, id, scope.database().name(), "the search's session");
    this.scope = scope;
    this.text = text;
  }

  /** Whether the server is one of documents, whose search in data has no other types to choose. */
  private boolean documents(State s) {
    var profile = s.profile(id);
    return profile != null && profile.provider().keepsDocuments();
  }

  @Override
  public String tabTitle(State s) {
    return withConnection(s, "Find in " + place());
  }

  /** The schema or database as its name tells it, with the database before a schema. */
  String place() {
    return place(scope);
  }

  /** The schema or database as its name tells it, with the database before a schema. */
  static String place(Container scope) {
    return switch (scope) {
      case Schema x -> x.database().name() + "." + x.name();
      case Database x -> x.name();
    };
  }

  /** A table as the results name it: with its schema where the search spans a database's. */
  String name(Table table) {
    return scope instanceof Database && table.container() instanceof Schema x
        ? x.name() + "." + table.name()
        : table.name();
  }

  // Handlers

  /** Shows the objects or the data; the data's tables are read the first time. */
  private void show(In next) {
    in = next;
    if (!availableMatches().contains(match)) match = Search.Match.CONTAINS;
    tried = false;
    if (next == In.DATA && candidates == null && !busy()) {
      readTables();
    }
  }

  private List<Search.Match> availableMatches() {
    var profile = state.profile(id);
    if (in == In.DATA
        && profile != null
        && !profile.provider().keepsDocuments()
        && !profile.provider().dialect().rows().regularExpressions()) {
      return List.of(Search.Match.CONTAINS, Search.Match.EQUALS);
    }
    return MATCHES;
  }

  /** Reads the tables and views to choose from, with their sizes; the tables are chosen. */
  private void readTables() {
    if (busy()) {
      return;
    }
    // Where it has no session, the note says that it is not connected.
    lane().ifPresent(session -> {
      problem = null;
      asking = "Reading the tables of " + place() + "…";
      request(
          session,
          "read the tables to search",
          link -> link.candidates(scope),
          read -> {
            candidates = read;
            chosen = new boolean[read.size()];
            for (int i = 0; i < chosen.length; i++) {
              chosen[i] = read.get(i).table().kind() == Table.Kind.TABLE;
            }
            tables.reset();
          },
          error -> failed(error, "The tables could not be read"));
    });
  }

  /** Chooses all tables to search, or none. */
  void chooseAll(boolean all) {
    Arrays.fill(chosen, all);
  }

  /**
   * Why the search cannot start, as a sentence; empty where it can. A pattern in data is the
   * server's to read.
   */
  Optional<String> why() {
    var reader = in == In.DATA ? Search.Reader.SERVER : Search.Reader.HOORIDB;
    var invalid = Search.problem(text, match, reader);
    if (invalid.isEmpty() && in == In.DATA && candidates != null && chosen().isEmpty()) {
      return Optional.of("Choose a table to search.");
    }
    return invalid;
  }

  private List<Candidate> chosen() {
    var list = new ArrayList<Candidate>();
    for (int i = 0; candidates != null && i < candidates.size(); i++) {
      if (chosen[i]) {
        list.add(candidates.get(i));
      }
    }
    return list;
  }

  /**
   * Searches the objects for the text, as Find does with it in the field; while a call is under
   * way, the tab keeps what it has.
   */
  void findObjects(State s, String text) {
    if (busy()) {
      return;
    }
    this.text = text;
    in = In.OBJECTS;
    find(s);
  }

  /** Find: searches the objects, or the chosen tables one after another. */
  void find(State s) {
    if (busy()) {
      return;
    }
    if (why().isPresent()) {
      tried = true;
      return;
    }
    tried = false;
    if (in == In.DATA && candidates == null) {
      readTables();
      return;
    }
    lane().ifPresent(session -> find(s, session));
  }

  private void find(State s, Lane session) {
    problem = null;
    var search = new Search(text, match, caseSensitive);
    if (in == In.OBJECTS) {
      asking = "Searching the objects of " + place() + "…";
      request(
          session,
          "find in the objects",
          link -> link.objects(scope, search),
          read -> found.show(search.text(), read),
          error -> failed(error, "The objects could not be searched"));
      return;
    }
    // Set apart from a search of objects, which leaves the hits and how they were found.
    results.reset();
    searched = search;
    searchedOthers = others && !documents(s);
    queue = chosen();
    done = 0;
    cancelled = false;
    hits.clear();
    next(s, session);
  }

  // Searches the next table of the queue, or ends.
  private void next(State s, Lane session) {
    if (done >= queue.size()) {
      int with = (int) hits.stream()
          .filter(Hit.class::isInstance)
          .map(Result::table)
          .distinct()
          .count();
      say(s, "Hits in " + tableCount(with) + " of " + queue.size());
      return;
    }
    var table = queue.get(done);
    var search = searched;
    boolean as = searchedOthers;
    asking = "Searching " + name(table.table());
    searching = true;
    request(
        session,
        "search " + table.table().name(),
        link -> link.search(table, search, as),
        got -> {
          searching = false;
          for (var hit : got.columns()) {
            hits.add(new Hit(table, hit.column(), hit.rows(), got.more(), hit.filter()));
          }
          done++;
          next(s, session);
        },
        error -> {
          searching = false;
          if (error instanceof InterruptedException) {
            return; // cancelled, or its session ended under it
          }
          // A table the user may not read, or that is gone, is passed over; anything else stops.
          if (error instanceof QueryException q
              && (q.failure() == QueryException.Failure.ACCESS_DENIED
                  || q.failure() == QueryException.Failure.NOT_FOUND)) {
            hits.add(new Skipped(table, detail(q)));
            done++;
            next(s, session);
            return;
          }
          failed(error, "The search stopped at " + name(table.table()));
        });
  }

  /** Cancel: what runs is cancelled on the server, and what was found stays. */
  void cancel(State s) {
    if (cancelRequest() && searching) {
      disconnecting();
      say(s, "Cancelled after " + done + " of " + tableCount(queue.size()));
    }
  }

  private void failed(Exception error, String title) {
    if (error instanceof InterruptedException) {
      return; // cancelled, or its session ended under it
    }
    problem = new Problem(title, detail(error));
    discardBroken();
  }

  private void open(State s, int row) {
    if (row >= 0 && row < hits.size() && hits.get(row) instanceof Hit hit) {
      open(s, hit);
    }
  }

  void open(State s, Found f) {
    if (f.showsDefinition()) {
      // Beside the search, in whichever window it is.
      s.openDefinition(
          id,
          scope.database().name(),
          f.definition(),
          f.inDefinition() ? f.start() : 0,
          f.inDefinition() ? f.end() : 0,
          beside(s));
      return;
    }
    if (f.table() == null) {
      return;
    }
    s.catalog.reveal(
        s, new Node.OfTable(id, f.table()), f.kind() == Found.Kind.COLUMN ? f.name() : null);
    // The tree is the main window's, which may lie behind.
    s.raise(s.tabs.main().active());
  }

  // Its table's tab, filtered to the rows the search counted, beside the search.
  private void open(State s, Hit hit) {
    var profile = s.profile(id);
    if (searched == null || profile == null) {
      return;
    }
    var provider = profile.provider();
    // A collection's documents as the search counted them, by the types its sample held.
    var where = provider.keepsDocuments()
        ? hit.filter()
        : Finder.where(provider, hit.table(), hit.column(), searched, searchedOthers);
    where.ifPresent(w -> s.openWhere(id, hit.table().table(), w, beside(s)));
  }

  // The tabs this search is among, or the main window's where it is in none.
  private TabGroups.Group<Tab> beside(State s) {
    var group = s.tabs.groupOf(this);
    return group == null ? s.tabs.main().active() : group;
  }

  /** Says something in the tab's status line for a while. */
  void say(State s, String text) {
    said = text;
    int at = ++says;
    s.app.after(4, () -> {
      if (says == at) {
        said = null;
      }
    });
  }

  @Override
  void disconnecting() {
    cancelled |= searching;
    searching = false;
  }

  // The view

  /** The search controls stay in place when switching between object and data searches. */
  El view(State s, App<State> app) {
    Theme t = Theme.CURRENT.get();
    El line = ConnectionColors.line(s.color(id));
    El content = col()
        .grow(1)
        .minSize(0, 0)
        .fill(t.surface().panel())
        .onResize((w, _) -> narrow = w < 460)
        .children(toolbar(s, t), line == null ? Divider.divider() : line);
    El note = note(s);
    if (note != null) {
      content.child(col().padding(t.space().m()).shrink(0).child(note).key("note"));
    }
    if (in == In.OBJECTS) return content.child(objects(app, t));
    El count = Label.label(Label.Variant.MUTED, summary()).key("count").ellipsis();
    return content.children(data(s, app, t), Card.footer(count, footer(t)).key("footer"));
  }

  private El toolbar(State s, Theme t) {
    var top = row().align(Style.Align.CENTER).gap(10);
    boolean otherTypes = in == In.DATA && !documents(s);
    if (!narrow || !otherTypes) top.child(trail(s));
    var bar = col().shrink(0).gap(narrow ? 8 : 13).padding(narrow ? 8 : 14, narrow ? 10 : 18);
    if (otherTypes) {
      top.child(Checkbox.checkbox(others, "Other types as text", () -> others = !others)
          .key("others"));
      if (narrow) top.child(El.el().grow(1));
    }
    top.child(Segmented.segmented(INS, in, x -> x.title, this::show).key("in").label("Find in"));
    var controls = row().align(Style.Align.CENTER).gap(narrow ? 5 : 10);
    controls.children(
        searchField(s),
        Select.select(availableMatches(), match, FindTab::title, matchMenu, m -> {
              match = m;
              tried = false;
            })
            .key("match")
            .label("Match")
            .w(4 * t.size().control()),
        Button.toggleIcon(
                Symbol.TEXT_CASE_TITLE, "Match case", caseSensitive, on -> caseSensitive = on)
            .key("case"),
        submit(s));
    return bar.children(top, controls);
  }

  private El submit(State s) {
    var variant = busy() ? SECONDARY : PRIMARY;
    var symbol = busy() ? Symbol.DISMISS : Symbol.SEARCH;
    String title = busy() ? "Cancel" : "Find";
    Runnable run = busy() ? () -> cancel(s) : () -> find(s);
    return (narrow ? Button.icon(variant, symbol, title, run) : button(variant, symbol, title, run))
        .key(busy() ? "cancel" : "find");
  }

  private El trail(State s) {
    var path = row().align(Style.Align.CENTER).gap(6).minSize(0, 0).grow(1);
    var profile = s.profile(id);
    if (profile != null) {
      path.child(Icon.icon(Logos.plain(profile.provider()), Icon.Variant.MUTED, 16));
      if (!narrow) path.children(part(State.name(profile), false), chevron());
    }
    if (!narrow && scope instanceof Schema)
      path.children(part(scope.database().name(), false), chevron());
    return path.child(part(scope.name(), true));
  }

  private static El part(String name, boolean last) {
    return Tooltip.whenShortened(
        Label.label(last ? Label.Variant.STRONG : Label.Variant.MUTED, name)
            .fontSize(13)
            .minSize(0, 0)
            .ellipsis(),
        name);
  }

  private static El chevron() {
    return Icon.icon(Symbol.CHEVRON_RIGHT, Icon.Variant.MUTED, 14);
  }

  private El searchField(State s) {
    String hint = in == In.OBJECTS ? "Search names and definitions" : "Search values";
    El field = TextField.searchField(text, hint, this::edit)
        .key("find-text")
        .label("Find")
        .grow(1)
        .minSize(0, 0);
    if (tried && why().isPresent()) field = TextField.invalid(field);
    return row().grow(1).basis(0).minSize(0, 0).child(field).onKey(k -> {
      if (k.name().equals("Enter") && k.modifiers() == 0) {
        find(s);
        return true;
      }
      return false;
    });
  }

  private void edit(String value) {
    text = value;
    tried = false;
  }

  static String title(Search.Match match) {
    return switch (match) {
      case CONTAINS -> "Contains";
      case EQUALS -> "Equals";
      case PATTERN -> "Pattern";
    };
  }

  /** Why it cannot search, or what failed, with what the user can do; null where nothing did. */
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
    var invalid = why();
    if (tried && invalid.isPresent()) {
      return Callout.callout(Callout.Kind.WARNING, invalid.get(), "").key("invalid");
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

  private El objects(App<State> app, Theme t) {
    if (!found.isEmpty()) return found.view(app, t);
    var waiting = waiting(t);
    if (waiting.isPresent()) return waiting.get();
    if (found.query == null) {
      return EmptyState.emptyState(
              Symbol.SEARCH,
              "Find objects by name or definition",
              documents(state)
                  ? "Search collections, views and field paths in " + place() + "."
                  : "Search tables, views, columns, routines and triggers in " + place() + ".",
              null)
          .key("no-objects");
    }
    String title = "No matches for “" + found.query + "”";
    return col()
        .grow(1)
        .minSize(0, 0)
        .center()
        .gap(13)
        .padding(16)
        .key("no-objects")
        .role("status")
        .label(title)
        .children(
            El.el()
                .size(54, 54)
                .radius(15)
                .fill(StatementList.tint(t))
                .center()
                .child(Icon.icon(Symbol.SEARCH, Icon.Variant.ACCENT, 28)),
            Tooltip.whenShortened(
                Label.label(Label.Variant.STRONG, title)
                    .fontSize(17)
                    .wFull()
                    .textAlign(Style.Align.CENTER)
                    .ellipsis(),
                title),
            Label.label(Label.Variant.MUTED, "Try a shorter name or search in another schema.")
                .wFull()
                .wrapText()
                .textAlign(Style.Align.CENTER),
            button(SECONDARY, "Clear search", () -> {
                  edit("");
                  found.show(null, List.of());
                })
                .key("clear-empty"));
  }

  // The tables to choose from above, what was found below.
  private El data(State s, App<State> app, Theme t) {
    if (candidates == null) {
      return waiting(t)
          .orElseGet(() -> EmptyState.emptyState(
                  Symbol.TABLE,
                  "No tables read",
                  "The tables of " + place() + " are read before a search of their data.",
                  button(SECONDARY, "Read tables", this::readTables).key("read-tables"))
              .key("no-tables"));
    }
    return col()
        .grow(1)
        .minSize(0, 0)
        .child(chooser(s, app, t))
        .child(Divider.divider())
        .child(col().grow(1).minSize(0, 0).child(dataFound(s, app)));
  }

  // What a table is called: a collection on a server of documents.
  private String tableTitle(State s) {
    return documents(s) ? "Collection" : TABLE;
  }

  // The tables, each with whether it is searched and its size, and the buttons that choose them.
  private El chooser(State s, App<State> app, Theme t) {
    var shown = List.copyOf(candidates);
    var w = tableWidths.size(4);
    var columns = new ArrayList<DataGrid.Column>();
    columns.add(w.column(0, "Search", 4, LEFT, shown, _ -> "")
        .view(i -> Checkbox.checkbox(
                i < chosen.length && chosen[i], busy() ? null : () -> chosen[i] = !chosen[i])
            .label("Search " + name(shown.get(i).table()))));
    columns.add(w.column(1, tableTitle(s), 12, LEFT, shown, x -> name(x.table()))
        .cellIcon(i -> DataGrid.CellIcon.before(
            CatalogModel.tableIcon(s, id, shown.get(i).table()), Icon.Variant.MUTED)));
    columns.add(w.column(
        2,
        "Rows",
        5,
        RIGHT,
        shown,
        x -> x.rows().stream()
            .mapToObj(n -> String.format(Locale.ROOT, "%,d", n))
            .findFirst()
            .orElse("")));
    columns.add(w.column(
        3,
        "Size",
        4,
        RIGHT,
        shown,
        x -> x.bytes().stream().mapToObj(Fetch::size).findFirst().orElse("")));
    String summary = sizes();
    var options = w.options(tables, app, shown, x -> name(x.table()));
    return col()
        .grow(1)
        .minSize(0, 0)
        .child(row()
            .padding(t.space().s(), t.space().m())
            .gap(t.space().s())
            .align(Style.Align.CENTER)
            .child(Tooltip.whenShortened(
                Label.label(Label.Variant.MUTED, summary)
                    .key("sizes")
                    .grow(1)
                    .minSize(0, 0)
                    .ellipsis(),
                summary))
            .child(
                button(SECONDARY, "All", busy() ? null : () -> chooseAll(true)).key("all-tables"))
            .child(button(SECONDARY, "None", busy() ? null : () -> chooseAll(false))
                .key("no-tables"))
            .child(button(
                    SECONDARY,
                    "Refresh",
                    busy() ? null : this::readTables,
                    Button.options().icon(Symbol.ARROW_CLOCKWISE))
                .key("refresh-tables")))
        .child(DataGrid.dataGrid(columns, shown.size(), options)
            .key("tables")
            .label("Tables")
            .grow(1));
  }

  // What the search in data found, or that it found nothing.
  private El dataFound(State s, App<State> app) {
    if (searched == null || queue.isEmpty()) {
      if (narrow)
        return col()
            .grow(1)
            .center()
            .key(NO_HITS)
            .child(Label.label(Label.Variant.MUTED, "Find values in the data"));
      return EmptyState.emptyState(
              Symbol.SEARCH,
              "Find values in the data",
              "Each table chosen is searched in the columns that can hold the value: text for a"
                  + " text, numbers for a number, and the others as text where chosen.",
              null)
          .key(NO_HITS);
    }
    if (hits.isEmpty()) {
      return col()
          .grow(1)
          .center()
          .key(NO_HITS)
          .child(Label.label(
              Label.Variant.MUTED,
              busy() ? "Nothing found yet" : "Nothing found in " + tableCount(done)));
    }
    var shown = List.copyOf(hits);
    var h = hitWidths.size(3);
    var columns = new ArrayList<DataGrid.Column>();
    columns.add(h.column(0, tableTitle(s), 12, LEFT, shown, x -> name(x.table().table())));
    columns.add(h.column(1, documents(s) ? "Field" : "Column", 10, LEFT, shown, x -> switch (x) {
          case Hit hit -> hit.column();
          case Skipped skipped -> "Not searched: " + skipped.why();
        })
        .cellIcon(i -> shown.get(i) instanceof Skipped
            ? DataGrid.CellIcon.before(Symbol.WARNING, Icon.Variant.WARNING)
            : null));
    columns.add(h.column(2, "Hits", 4, RIGHT, shown, FindTab::hitText));
    Function<Result, String> key = x -> name(x.table().table()) + "\n"
        + switch (x) {
          case Hit hit -> hit.column();
          case Skipped _ -> "";
        };
    var options = h.options(results, app, shown, key).onActivate(r -> open(s, r));
    return DataGrid.dataGrid(columns, shown.size(), options)
        .key("results")
        .label("Results")
        .grow(1);
  }

  /** A column's hits, with a + where the table had more matching rows than were counted. */
  static String hitText(Result result) {
    if (!(result instanceof Hit hit)) {
      return "";
    }
    var rows = String.format(Locale.ROOT, "%,d", hit.rows());
    return hit.more() ? rows + "+" : rows;
  }

  /** The tables chosen, and their estimated size. */
  String sizes() {
    var list = chosen();
    long rows = 0;
    long bytes = 0;
    boolean unknownRows = false;
    boolean unknownBytes = false;
    for (var c : list) {
      if (c.rows().isPresent()) {
        rows += c.rows().getAsLong();
      } else {
        unknownRows = true;
      }
      if (c.bytes().isPresent()) {
        bytes += c.bytes().getAsLong();
      } else {
        unknownBytes = true;
      }
    }
    var out = new StringBuilder(list.size() + " of " + tableCount(candidates.size()) + " chosen");
    if (!list.isEmpty()) {
      out.append(", about ")
          .append(String.format(Locale.ROOT, "%,d", rows))
          .append(rows == 1 ? " row" : " rows");
      if (bytes > 0) {
        out.append(" in ").append(Fetch.size(bytes));
      }
      if (unknownRows || unknownBytes) {
        out.append(" and more not estimated");
      }
    }
    return out.toString();
  }

  // While a call runs and nothing was found yet: what it does.
  private Optional<El> waiting(Theme t) {
    if (!busy()) {
      return Optional.empty();
    }
    return Optional.of(col()
        .grow(1)
        .center()
        .gap(t.space().m())
        .role("status")
        .label(asking)
        .key("waiting")
        .child(Progress.spinner())
        .child(Label.label(Label.Variant.MUTED, asking)));
  }

  private String summary() {
    if (candidates == null) {
      return "";
    }
    if (searched == null || queue.isEmpty()) {
      return tableCount(candidates.size());
    }
    long columns = hits.stream().filter(Hit.class::isInstance).count();
    return count((int) columns, "column", "columns") + " with hits, " + done + " of "
        + tableCount(queue.size()) + " searched"
        + (cancelled ? ", cancelled" : "");
  }

  private El[] footer(Theme t) {
    var end = new ArrayList<El>();
    if (said != null) {
      end.add(Label.label(Label.Variant.MUTED, said).key("said"));
    }
    if (busy() && in == In.DATA && searched != null && done < queue.size()) {
      end.add(Progress.labeled(
              asking,
              queue.isEmpty() ? 0 : (double) done / queue.size(),
              done + " of " + queue.size())
          .key("progress")
          .w(10 * t.size().control()));
    }
    return end.toArray(El[]::new);
  }

  static String count(int n, String one, String many) {
    return String.format(Locale.ROOT, "%,d", n) + " " + (n == 1 ? one : many);
  }

  private static String tableCount(int n) {
    return count(n, "table", "tables");
  }
}
