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
import com.rethinkj.ui.kit.DataGrid;
import com.rethinkj.ui.kit.Divider;
import com.rethinkj.ui.kit.Label;
import com.rethinkj.ui.kit.Menu;
import com.rethinkj.ui.kit.Progress;
import com.rethinkj.ui.kit.Symbol;
import com.rethinkj.ui.kit.TextField;
import com.rethinkj.ui.kit.Theme;
import com.rethinkj.ui.kit.Toolbar;
import com.rethinkj.ui.kit.Tooltip;
import dev.hoori.db.core.catalog.Column;
import dev.hoori.db.core.catalog.Schema;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.data.Export;
import dev.hoori.db.core.data.Rows;
import dev.hoori.db.core.document.Document;
import dev.hoori.db.core.document.Shell;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Builds the table's controls, filter editors, document actions and status line. */
final class TableView {
  private final TableTab tab;
  private final Breadcrumb.State breadcrumb = new Breadcrumb.State();
  private final Menu.State exportMenu = new Menu.State();
  private final Toolbar.State tools = new Toolbar.State();
  private boolean stackedFilters;
  private boolean filtersHidden;
  final Clause where;
  final Clause order;

  TableView(TableTab tab) {
    this.tab = tab;
    where = new Clause(tab, "where", "WHERE", "Filter");
    order = new Clause(tab, "order", "ORDER BY", "Sort");
  }

  void close() {
    where.close();
    order.close();
  }

  void closeCompletions() {
    where.completion.close();
    order.completion.close();
  }

  /** One clause field (WHERE/ORDER BY or Filter/Sort) with its caret and completions. */
  static final class Clause {
    final String key;
    final String sqlKeyword;
    final String documentLabel;
    private String text = "";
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

    String text() {
      return text.strip();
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

  /** The tab's content: its toolbar, why it cannot read, the grid or documents, and its status line. */
  El render(State s, App<State> app) {
    Theme t = Theme.CURRENT.get();
    var connected = s.catalog.connected(tab.id);
    var profile = s.profile(tab.id);
    boolean ofDocuments = profile != null && Language.of(profile.provider()).documents();
    // The active document must be known before the toolbar decides which actions to enable.
    var presented = tab.present(s, app, ofDocuments);
    El top = toolbar(s, connected, ofDocuments, showsGrid(presented, ofDocuments));
    El line = ConnectionColors.line(s.color(tab.id));
    El content = col().grow(1).minSize(0, 0).child(top);
    filtersHidden &= canHideFilters();
    if (!filtersHidden) {
      content.child(Card.filters(filters(s, app, ofDocuments)).shrink(0));
    }
    addFilterBar(content, s, ofDocuments);
    content.child(line == null ? Divider.divider() : line);
    El note = tab.note(s, connected, ofDocuments);
    if (note != null) {
      content.child(col().padding(t.space().m()).shrink(0).child(note));
    }
    El writeProblem = ResultEdits.writeProblemCallout(tab.edits);
    if (writeProblem != null) {
      content.child(writeProblem);
    }
    content.child(documentProblem(t));
    content.child(presented != null ? presented.body() : openingBody());
    String count = tab.rowsText(ofDocuments);
    El rowsStatus = Label.label(Label.Variant.MUTED, count).key("rows-status").ellipsis();
    var countFailure = tab.countProblem();
    if (countFailure != null) {
      rowsStatus = Tooltip.tooltip(rowsStatus, CatalogTree.join(count, countFailure));
    }
    // What the rows rest on keeps half the footer, so the texts at its end give way first; a
    // longer status, such as an estimate, is still cut and leaves the paging inside the card.
    rowsStatus.style().minWidth = Len.percent(0.5f);
    var edited = tab.edits.barShown(tab) ? new ArrayList<El>() : null;
    var footer = footer(s, ofDocuments, presented, edited);
    if (edited != null) {
      ResultEdits.addBar(content, edited);
    }
    return content.child(Card.footer(rowsStatus, footer.toArray(El[]::new)));
  }

  /** Adds the header filter chips above the view while header filters are active. */
  private void addFilterBar(El content, State s, boolean ofDocuments) {
    var active = tab.columns == null ? List.<DataGrid.Filter>of() : tab.activeFilters(ofDocuments);
    if (active.isEmpty()) {
      return;
    }
    var cols = tab.columns.stream()
        .map(c -> new DataGrid.Column(c.name(), 0, DataGrid.DataType.TEXT, _ -> ""))
        .toList();
    content.child(
        Card.filters(DataGrid.filterBar(cols, active, next -> tab.applyHeaderFilters(s, next)))
            .shrink(0));
  }

  private boolean canHideFilters() {
    return where.text.isBlank() && order.text.isBlank() && tab.filter.empty();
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
    return presented != null && (!ofDocuments || tab.presentation.isGrid());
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
      bar.child(tab.layout.button().shrink(0));
    }
    if (ofDocuments) {
      bar.child(tab.presentation.switcher("shown", v -> tab.show(s, v)).shrink(0));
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
        Breadcrumb.crumb(tab.table.name(), null).icon(CatalogModel.tableIcon(s, tab.id, tab.table));
    return switch (tab.table.container()) {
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
    var live = s.catalog.live(tab.id);
    if (live == null) {
      return List.of();
    }
    Node parent = switch (tab.table.container()) {
      case Schema x -> new Node.OfSchema(tab.id, x);
      case dev.hoori.db.core.catalog.Database d -> new Node.OfDatabase(tab.id, d);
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
    var group = s.tabs.groupOf(tab);
    var target = group == null ? s.tabs.main().active() : group;
    var items = new ArrayList<Menu.Item>(tables.size());
    for (var candidate : tables) {
      items.add(Menu.item(candidate.name(), () -> s.openTable(tab.id, candidate, target))
          .icon(CatalogModel.tableIcon(s, tab.id, candidate))
          .checked(candidate.equals(tab.table)));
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
      var profile = s.profile(tab.id);
      boolean enabled = tab.canApply(s) && profile != null && tab.columns != null;
      group.child(
          button(GHOST, Symbol.FILTER, "Conditions…", enabled ? () -> tab.openConditions(s) : null)
              .key("conditions")
              .shrink(0));
    }
    return group;
  }

  private El clauseField(State s, App<State> app, Clause clause, boolean ofDocuments) {
    Theme t = Theme.CURRENT.get();
    var profile = s.profile(tab.id);
    boolean connected = profile != null && s.catalog.connected(tab.id);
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
        .onSelect((caret, _) -> clause.caret = caret)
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
        tab.apply(s);
        return true;
      }
      return false;
    });
    clause.completion.openAfter(Language.of(provider).opensCompletion());
    var prefix = completionPrefix(provider, clause);
    var database = tab.table.container().database().name();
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
      var target = "db.getCollection(" + Shell.quote(tab.table.name()) + ")";
      return clause == where ? target + ".find(" : target + ".find({}).sort(";
    }
    return "SELECT * FROM " + Rows.qualified(provider, tab.table) + " AS " + Rows.ALIAS + " "
        + clause.sqlKeyword + " ";
  }

  // Why an edit, copy or delete dialog did not open, until dismissed; or null.
  private El documentProblem(Theme t) {
    if (tab.documentProblem == null) {
      return null;
    }
    return col()
        .padding(t.space().s())
        .shrink(0)
        .child(Callout.callout(
                Callout.Kind.DANGER,
                tab.documentProblem.title(),
                tab.documentProblem.text(),
                button(SECONDARY, "Dismiss", () -> tab.documentProblem = null)
                    .key("dismiss-document-problem"))
            .key("document-tab-problem"));
  }

  private void layoutActions(State s, boolean ofDocuments, List<Toolbar.Item> items) {
    if (tab.layout.customized()) {
      items.add(
          Toolbar.button(Symbol.ARROW_UNDO, "Reset table layout", () -> tab.layout.reset(s, tab)));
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
    if (ofDocuments && tab.canEditDocuments(s)) {
      items.addAll(documentActions(s, connected));
    }
    if (ofDocuments) {
      items.add(Toolbar.button(
          Symbol.FLASH, "Explain", connected ? () -> tab.explainInConsole(s) : null));
    } else {
      if (tab.table.kind() == Table.Kind.TABLE) {
        items.add(tab.related.tool(s));
      }
      items.add(exportMenu(s));
    }
    items.add(Toolbar.button(Symbol.CODE, "Open in console", () -> tab.openInConsole(s)));
    items.add(
        Toolbar.button(Symbol.ARROW_CLOCKWISE, "Refresh", connected ? () -> tab.refresh(s) : null)
            .options(Button.options()
                .state(tab.opening != null && connected ? Button.State.BUSY : Button.State.READY)));
    return items;
  }

  // Insert, and Edit, Copy and Delete of the current document.
  private List<Toolbar.Item> documentActions(State s, boolean connected) {
    boolean free = connected && tab.documentDialog == null && s.guard.locked(tab) == null;
    Document current = free ? tab.currentDocument() : null;
    return List.of(
        Toolbar.button(
            Symbol.ADD, "Insert document", free ? () -> tab.openInsertDocument(s) : null),
        Toolbar.button(
            Symbol.EDIT,
            "Edit document",
            current != null ? () -> tab.openEditDocument(s, current) : null),
        Toolbar.button(
            Symbol.COPY,
            "Copy document",
            current != null ? () -> tab.openCopyDocument(s, current) : null),
        Toolbar.button(
            Symbol.DELETE,
            "Delete document",
            current != null ? () -> tab.openDeleteDocument(s, current) : null));
  }

  /** Placeholder body before columns are known: skeleton while opening, else empty. */
  private El openingBody() {
    if (tab.opening != null) {
      return Skeletons.grid("Reading " + tab.table.name());
    }
    return col().grow(1);
  }

  /** The status line after the number of rows: what it says, the last read, edits, and paging. */
  private List<El> footer(
      State s, boolean ofDocuments, DocumentPresentation.View presented, List<El> edited) {
    var end = new ArrayList<El>();
    if (tab.said != null) {
      end.add(Label.label(Label.Variant.MUTED, tab.said).key("said"));
    }
    // The spinner apart from its text, so that the footer can shorten the text in a narrow tab.
    if (tab.busy()) {
      end.add(Progress.spinner().label("Reading"));
    }
    String read = tab.busy() ? "Reading rows…" : tab.readText(ofDocuments);
    end.add(Label.label(Label.Variant.MUTED, read).key("read-status"));
    if (!ofDocuments && tab.fields() != null) {
      ResultEdits.editControls(s, tab, tab, end, edited);
    } else if (tab.fields() != null) {
      String why = tab.documentReadOnlyReason(s);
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
    boolean ready = tab.columns != null && !tab.pages.isEmpty();
    var profile = s.profile(tab.id);
    var provider = profile == null ? null : profile.provider();
    var cols = tab.columns == null
        ? List.<String>of()
        : tab.columns.stream().map(Column::name).toList();
    var target = provider == null ? tab.table.name() : Rows.qualified(provider, tab.table);
    var moments = Cells.Moments.of(s);
    var items = ready
        ? List.of(
            Menu.item(
                "Copy as CSV",
                () -> tab.copyExport(
                    s, "CSV", loaded -> Export.csv(cols, loaded, v -> Cells.text(v, moments)))),
            Menu.item(
                "Copy as JSON",
                () -> tab.copyExport(
                    s, "JSON", loaded -> Export.json(cols, loaded, v -> Cells.text(v, moments)))),
            Menu.item(
                "Copy as Markdown",
                () -> tab.copyExport(
                    s,
                    "Markdown",
                    loaded -> Export.markdown(cols, loaded, v -> Cells.text(v, moments)))),
            Menu.item(
                "Copy as SQL INSERT",
                () -> tab.copyExport(
                    s,
                    "SQL INSERT",
                    loaded -> Export.sqlInsertsForFields(
                        target, provider, tab.fields(), loaded, v -> Cells.text(v, moments)))))
        : List.<Menu.Item>of();
    return Toolbar.menu(Symbol.ARROW_EXPORT_LTR, "Export", exportMenu, items)
        .options(Button.options()
            .state(ready ? Button.State.READY : Button.State.DISABLED)
            .opens(Side.BOTTOM, Style.Align.END));
  }
}
