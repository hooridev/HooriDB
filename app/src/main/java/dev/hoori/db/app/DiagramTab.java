package dev.hoori.db.app;

import static com.rethinkj.ui.El.col;
import static com.rethinkj.ui.El.row;
import static com.rethinkj.ui.kit.Button.Variant.GHOST;
import static com.rethinkj.ui.kit.Button.Variant.SECONDARY;
import static com.rethinkj.ui.kit.Button.button;

import com.rethinkj.ui.El;
import com.rethinkj.ui.FileDialog;
import com.rethinkj.ui.Style;
import com.rethinkj.ui.Work;
import com.rethinkj.ui.diagram.er.ErDiagram;
import com.rethinkj.ui.diagram.er.ErStyle;
import com.rethinkj.ui.kit.Button;
import com.rethinkj.ui.kit.Callout;
import com.rethinkj.ui.kit.Card;
import com.rethinkj.ui.kit.EmptyState;
import com.rethinkj.ui.kit.Label;
import com.rethinkj.ui.kit.Progress;
import com.rethinkj.ui.kit.Segmented;
import com.rethinkj.ui.kit.Symbol;
import com.rethinkj.ui.kit.TabGroups;
import com.rethinkj.ui.kit.Theme;
import dev.hoori.db.core.catalog.CatalogException;
import dev.hoori.db.core.catalog.Column;
import dev.hoori.db.core.catalog.Database;
import dev.hoori.db.core.catalog.ForeignKey;
import dev.hoori.db.core.catalog.Index;
import dev.hoori.db.core.catalog.Neighborhood;
import dev.hoori.db.core.catalog.Schema;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.connect.ConnectionException;
import dev.hoori.db.core.connection.Capability;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.connection.ServerVersion;
import dev.hoori.db.core.connection.Workspace;
import dev.hoori.db.core.query.QueryException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * An ER diagram of a SQL table and its foreign-key neighborhood: read on a read-only session of the
 * tab's own via {@link Neighborhood}, drawn with {@link ErDiagram}, and optionally saved to the
 * workspace where depth, pinned positions and table modes autosave.
 */
final class DiagramTab implements Tab {

  static final String TITLE = "ER diagram";

  static final List<Integer> DEPTHS = List.of(1, 2, 3);

  /** Wider table cards than the kit's 240 so column names and types stay readable. */
  static final ErStyle STYLE = new ErStyle(
      300,
      ErStyle.DEFAULT.header(),
      ErStyle.DEFAULT.row(),
      ErStyle.DEFAULT.frame(),
      ErStyle.DEFAULT.frameLabel(),
      ErStyle.DEFAULT.nudge(),
      ErStyle.DEFAULT.dimming(),
      ErStyle.DEFAULT.skeleton(),
      ErStyle.DEFAULT.names(),
      ErStyle.DEFAULT.barHeight(),
      ErStyle.DEFAULT.barShare(),
      ErStyle.DEFAULT.barPerCharacter(),
      ErStyle.DEFAULT.readable());

  private static final String PNG = ".png";
  private static final String GONE_TITLE = "Connection deleted";
  private static final String GONE_TEXT =
      "The connection this diagram belongs to is no longer in the workspace.";

  /** Why a read failed: a title and detail text. */
  record Problem(String title, String text) {}

  final UUID id; // connection id
  UUID diagramId; // workspace diagram id, or null while unsaved
  final String database;
  final String schema; // empty when the server has no schemas
  final String tableName;
  int depth;

  final ErDiagram.State diagram = new ErDiagram.State();
  // Kept across depth changes so pins and modes of tables outside the current scope survive.
  final Map<String, Workspace.Diagram.Pin> pins = new LinkedHashMap<>();
  Workspace.Diagram.Mode mode = Workspace.Diagram.Mode.ALL;
  final Map<String, Workspace.Diagram.Mode> modes = new LinkedHashMap<>();

  Neighborhood found; // last successful read, or null
  List<com.rethinkj.ui.diagram.er.Schema> schemas = List.of();
  Map<String, Table> tablesByKey = Map.of();
  private boolean initialSelect = true;
  private int loadedDepth;

  Lane.Asked asked;
  private int reads;
  Problem problem;
  private Work exporting;
  private Path exportFile;

  private Lane lane;
  private char[] password;
  private boolean closed;
  private final State state;

  /** A tab of the diagram, bound to its workspace entry where saved, else unsaved. */
  private DiagramTab(State state, Workspace.Diagram from, boolean saved) {
    this.state = state;
    this.id = from.connection();
    this.diagramId = saved ? from.id() : null;
    this.database = from.database();
    this.schema = from.schema();
    this.tableName = from.table();
    this.depth = from.depth();
    this.pins.putAll(from.pins());
    this.mode = from.mode();
    this.modes.putAll(from.modes());
  }

  /** Whether an ER diagram can open for the table on this connection: SQL regular tables alone. */
  static boolean canOpen(State s, UUID id, Table table) {
    var profile = s.profile(id);
    return table != null
        && table.kind() == Table.Kind.TABLE
        && s.catalog.connected(id)
        && profile != null
        && !profile.provider().keepsDocuments();
  }

  /**
   * The SQL table that File / palette "ER diagram" opens for in the window: the tree's selection in
   * the main window (table or child of a table), else the active table tab; null for none, views,
   * foreign tables, MongoDB or disconnected connections.
   */
  static Node.OfTable targetFor(State s, TabGroups.Group<Tab> group) {
    Node.OfTable target = null;
    for (var node = group == s.tabs.main().active() ? s.selected : null;
        node != null && target == null;
        node = node.parent()) {
      if (node instanceof Node.OfTable t) {
        target = t;
      }
    }
    if (target == null && group.activeTab() instanceof TableTab x) {
      target = new Node.OfTable(x.id, x.table);
    }
    return target != null && canOpen(s, target.id(), target.table()) ? target : null;
  }

  /** Opens an unsaved ER diagram for the table, or raises an already open unsaved tab for it. */
  static TabGroups.Group<Tab> open(State s, UUID id, Table table, TabGroups.Group<Tab> group) {
    var profile = s.profile(id);
    if (profile == null
        || profile.provider().keepsDocuments()
        || table.kind() != Table.Kind.TABLE) {
      return null;
    }
    var db = table.container().database().name();
    var sch = table.container() instanceof Schema x ? x.name() : "";
    for (var each : s.tabs.groups()) {
      for (int i = 0; i < each.tabs().size(); i++) {
        if (each.tabs().get(i) instanceof DiagramTab x && x.matchesUnsaved(id, db, sch, table)) {
          s.tabs.select(each, i);
          s.raise(each);
          return each;
        }
      }
    }
    var tab = new DiagramTab(
        s,
        new Workspace.Diagram(
            UUID.randomUUID(),
            table.name(),
            id,
            db,
            sch,
            table.name(),
            Neighborhood.DEFAULT_DEPTH,
            Map.of(),
            Workspace.Diagram.Mode.ALL,
            Map.of()),
        false);
    s.tabs.add(group, group.tabs().size(), tab);
    tab.read(s);
    return group;
  }

  private boolean matchesUnsaved(UUID connId, String db, String sch, Table table) {
    return diagramId == null
        && id.equals(connId)
        && database.equals(db)
        && schema.equals(sch)
        && tableName.equals(table.name());
  }

  /**
   * Opens a saved workspace diagram (one tab per diagram), connecting its connection if needed so
   * the tab reads as soon as it connects.
   */
  static TabGroups.Group<Tab> openSaved(State s, UUID savedId, TabGroups.Group<Tab> group) {
    return openSaved(s, savedId, group, true);
  }

  /** Reopens a saved workspace diagram at start without connecting its connection. */
  static TabGroups.Group<Tab> restoreSaved(State s, UUID savedId, TabGroups.Group<Tab> group) {
    return openSaved(s, savedId, group, false);
  }

  private static TabGroups.Group<Tab> openSaved(
      State s, UUID savedId, TabGroups.Group<Tab> group, boolean connect) {
    var entry = s.diagram(savedId);
    if (entry == null) {
      return null;
    }
    var conn = entry.connection();
    var profile = s.profile(conn);
    boolean sql = profile != null && !profile.provider().keepsDocuments();
    var existing = s.diagramTab(savedId);
    if (existing != null) {
      var in = s.tabs.groupOf(existing);
      s.tabs.select(in, in.tabs().indexOf(existing));
      s.raise(in);
      // An open tab of a connection ended since reads again once Open connects it.
      if (connect && sql && !s.catalog.connected(conn) && !s.catalog.active(conn)) {
        s.catalog.connect(s, conn);
      }
      return in;
    }
    var tab = new DiagramTab(s, entry, true);
    s.tabs.add(group, group.tabs().size(), tab);
    if (connect) {
      s.keeping.persist(s.keeping.consolesKept);
    }
    if (sql) {
      if (s.catalog.connected(conn)) {
        tab.read(s);
      } else if (connect && !s.catalog.active(conn)) {
        s.catalog.connect(s, conn);
      }
    }
    return group;
  }

  /** The tab's title: the saved diagram's name, or the connection and start table while unsaved. */
  String tabTitle(State s) {
    if (diagramId != null) {
      var saved = s.diagram(diagramId);
      if (saved != null) {
        return saved.name();
      }
    }
    var profile = s.profile(id);
    return (profile == null ? "" : State.name(profile) + ": ") + "ER diagram of " + tableName;
  }

  /** The qualified start table name for messages and the toolbar. */
  String place() {
    return schema.isEmpty() ? database + "." + tableName : schema + "." + tableName;
  }

  boolean busy() {
    return asked != null;
  }

  @Override
  public UUID diagramId() {
    return diagramId;
  }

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
    if (id.equals(connectedId)) {
      read(s);
    }
  }

  // The session

  private Optional<Lane> lane(State s) {
    if (lane != null && lane.broken()) {
      closeSession(s);
    }
    if (lane == null && !closed) {
      var session = s.catalog.browsingSession(s, id, database);
      if (session == null) {
        return Optional.empty();
      }
      password = session.password();
      lane = session.lane();
    }
    return Optional.ofNullable(lane);
  }

  // Handlers

  /** Cancels any in-flight read and reads the start table's neighborhood anew at the current depth. */
  void read(State s) {
    var profile = s.profile(id);
    if (profile == null || profile.provider().keepsDocuments()) {
      return;
    }
    if (asked != null) {
      asked.cancel();
      asked = null;
    }
    // A connection changed to a server of another kind no longer fits the saved place.
    if (schema.isEmpty()
        == profile.provider().supports(Capability.SCHEMAS, ServerVersion.UNKNOWN)) {
      found = null;
      schemas = List.of();
      tablesByKey = Map.of();
      problem =
          new Problem("Table not found", place() + " is not a place on this connection's server.");
      return;
    }
    lane(s).ifPresent(session -> {
      problem = null;
      int at = ++reads;
      var provider = profile.provider();
      var start = startTable(s, id, provider, database, schema, tableName);
      int targetDepth = depth;
      asked = session.ask(
          s.app,
          "read the ER diagram of " + place(),
          Lane.Priority.VIEW,
          link -> Neighborhood.read(reader(link), start, targetDepth),
          got -> {
            if (reads == at && !closed) {
              loaded(got, provider);
            }
          },
          error -> {
            if (reads == at && !closed) {
              failed(s, error);
            }
          });
    });
  }

  private void loaded(Neighborhood got, Provider provider) {
    asked = null;
    found = got;
    var byKey = new LinkedHashMap<String, Table>();
    schemas = buildSchemas(got, provider, byKey);
    tablesByKey = Map.copyOf(byKey);
    diagram.pins(erPins(pins));
    diagram.modes(erMode(mode), erModes(modes));
    if (loadedDepth != got.depth()) {
      loadedDepth = got.depth();
      diagram.viewport().fit();
    }
    if (initialSelect) {
      initialSelect = false;
      diagram.select(ErDiagram.key(
          Neighborhood.frame(got.start(), got.start()), got.start().name()));
    }
  }

  private void failed(State s, Exception error) {
    asked = null;
    // A read this tab gave up tells nothing; a cancel that comes, as a server's timeout, shows.
    if (error instanceof InterruptedException) {
      return;
    }
    if (error instanceof CatalogException c && c.failure() == CatalogException.Failure.NOT_FOUND) {
      found = null;
      schemas = List.of();
      tablesByKey = Map.of();
      problem = new Problem(
          "Table not found", place() + " is no longer there, or this user may not see it.");
    } else {
      problem = new Problem("The ER diagram could not be read", detail(error));
    }
    if (lane != null && lane.broken()) {
      closeSession(s);
    }
  }

  private String detail(Exception error) {
    return ConsoleTab.words(
        password,
        switch (error) {
          case CatalogException c -> c.detail().isEmpty() ? c.failure().toString() : c.detail();
          case QueryException q -> q.detail().isEmpty() ? q.failure().toString() : q.detail();
          case ConnectionException c -> c.detail().isEmpty() ? c.failure().toString() : c.detail();
          default -> error.getMessage() == null ? error.toString() : error.getMessage();
        });
  }

  /** Reads anew at the view as it is: a fit still running ends, so that no notice changes it. */
  private void refresh(State s) {
    var viewport = diagram.viewport();
    viewport.panTo(viewport.left(), viewport.top());
    read(s);
  }

  /** Changes depth, autosaving if bound to a workspace diagram, and reads anew. */
  void setDepth(State s, int next) {
    if (next == depth || next < Neighborhood.MIN_DEPTH || next > Neighborhood.MAX_DEPTH) {
      return;
    }
    if (s.profile(id) == null) {
      return;
    }
    depth = next;
    persistIfSaved(s);
    read(s);
  }

  /** Merges pins and modes from the current scope with kept outside-scope entries, and autosaves. */
  void layoutChanged(State s) {
    if (found == null) {
      return;
    }
    var inScope = tablesByKey.keySet();
    pins.keySet().removeAll(inScope);
    diagram.pins().forEach((k, p) -> pins.put(k, new Workspace.Diagram.Pin(p.x(), p.y())));
    mode = coreMode(diagram.mode());
    modes.keySet().removeAll(inScope);
    diagram.modes().forEach((k, m) -> modes.put(k, coreMode(m)));
    modes.values().removeIf(m -> m == mode);
    persistIfSaved(s);
  }

  /** Opens the Save to workspace dialog and binds this tab to the saved diagram on confirm. */
  void saveToWorkspace(State s) {
    if (diagramId != null || !s.canChange() || s.profile(id) == null) {
      return;
    }
    s.saveDiagram(id, tableName, chosenName -> {
      var saved = s.createSavedDiagram(new Workspace.Diagram(
          UUID.randomUUID(),
          chosenName,
          id,
          database,
          schema,
          tableName,
          depth,
          pins,
          mode,
          modes));
      if (saved != null) {
        diagramId = saved.id();
        s.keeping.persist(s.keeping.consolesKept);
      }
    });
  }

  /** Opens the system's save dialog and writes the whole diagram as a PNG off the app's thread. */
  void exportPng(State s) {
    if (found == null || exporting != null) {
      return;
    }
    var saved = diagramId == null ? null : s.diagram(diagramId);
    // A file name alone, valid on Windows too, which the system's dialog takes.
    var base = (saved != null ? saved.name() : place()).replaceAll("[<>:\"/\\\\|?*\\p{Cc}]", "-");
    var suggested = base.endsWith(PNG) ? base : base + PNG;
    var dialog = FileDialog.save("Export ER diagram").fileName(suggested).filter("PNG", "png");
    if (exportFile != null && exportFile.getParent() != null) {
      dialog = dialog.in(exportFile.getParent());
    }
    s.app.fileDialog(
        dialog,
        choice -> {
          if (!choice.cancelled()) {
            writePng(s, choice.path());
          }
        },
        error -> s.tell("The system's file dialog did not open: " + error));
  }

  private void writePng(State s, Path chosen) {
    if (closed || found == null || exporting != null) {
      return;
    }
    byte[] bytes;
    // The whole diagram, not only the tables the filter shows.
    var filter = diagram.filter();
    diagram.filter("");
    try {
      bytes = Theme.CURRENT.with(
          s.theme, () -> ErStyle.CURRENT.with(STYLE, () -> ErDiagram.png(diagram, schemas)));
    } catch (IllegalArgumentException e) {
      s.tell("The ER diagram could not be exported: " + State.messageOf(e));
      return;
    } finally {
      diagram.filter(filter);
    }
    exporting = s.app.background(
        "export the ER diagram",
        () -> {
          // The path as the dialog confirmed it, replaced only once the image is whole: a move that
          // is not atomic may delete the file and then fail.
          var temporary =
              Files.createTempFile(chosen.toAbsolutePath().getParent(), ".hooridb-", PNG);
          try {
            Files.write(temporary, bytes);
            if (Thread.currentThread().isInterrupted()) {
              throw new InterruptedException(
                  "The tab closed before the image took the file's place");
            }
            Files.move(
                temporary,
                chosen,
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING);
          } finally {
            Files.deleteIfExists(temporary);
          }
          return chosen;
        },
        wrote -> {
          exporting = null;
          exportFile = wrote;
          s.tell("Exported the ER diagram to " + wrote.getFileName());
        },
        error -> {
          exporting = null;
          s.tell("The ER diagram could not be exported: " + State.messageOf(error));
        });
  }

  private void persistIfSaved(State s) {
    if (diagramId != null) {
      s.updateDiagram(diagramId, depth, pins, mode, modes);
    }
  }

  private void openTable(State s, String key) {
    var table = tablesByKey.get(key);
    if (table == null || s.profile(id) == null) {
      return;
    }
    var group = s.tabs.groupOf(this);
    s.openTable(id, table, group == null ? s.tabs.main().active() : group);
  }

  /** Ends the tab's session on disconnect or exit; what was already read stays visible. */
  void end(State s) {
    reads++;
    if (asked != null) {
      asked.cancel();
      asked = null;
    }
    closeSession(s);
  }

  private void closeSession(State s) {
    if (lane != null) {
      s.close(lane, id, password, "the ER diagram's session");
      lane = null;
      Arrays.fill(password, '\0');
      password = null;
    }
  }

  @Override
  public void close() {
    closed = true;
    if (exporting != null) {
      exporting.cancel();
      exporting = null;
    }
    end(state);
  }

  // Mapping between core catalog/workspace records and ErDiagram records

  private static Neighborhood.Reader reader(Servers.Link link) {
    return new Neighborhood.Reader() {
      @Override
      public List<Column> columns(Table table) throws CatalogException {
        return link.columns(table);
      }

      @Override
      public List<ForeignKey> foreignKeys(Table table) throws CatalogException {
        return link.foreignKeys(table);
      }

      @Override
      public List<Index> indexes(Table table) throws CatalogException {
        return link.indexes(table);
      }
    };
  }

  private static Table startTable(
      State s, UUID id, Provider provider, String database, String schema, String tableName) {
    var catalog = provider.dialect().catalog();
    if (schema.isEmpty()) {
      return new Table(
          new Database(database, catalog.systemDatabase(database)), tableName, Table.Kind.TABLE);
    }
    var db = s.catalog.databasesRead(id).stream()
        .filter(d -> d.name().equals(database))
        .findFirst()
        .orElse(new Database(database, false));
    return new Table(
        new Schema(db, schema, catalog.systemSchema(schema)), tableName, Table.Kind.TABLE);
  }

  private static List<com.rethinkj.ui.diagram.er.Schema> buildSchemas(
      Neighborhood neighborhood, Provider provider, Map<String, Table> byKey) {
    var start = neighborhood.start();
    var grouped = new LinkedHashMap<String, List<com.rethinkj.ui.diagram.er.Table>>();
    for (var member : neighborhood.members()) {
      var tableFrame = Neighborhood.frame(start, member.table());
      byKey.put(ErDiagram.key(tableFrame, member.table().name()), member.table());
      grouped
          .computeIfAbsent(tableFrame, _ -> new ArrayList<>())
          .add(erTable(start, tableFrame, member, provider));
    }
    var result = new ArrayList<com.rethinkj.ui.diagram.er.Schema>(grouped.size());
    grouped.forEach(
        (name, tables) -> result.add(new com.rethinkj.ui.diagram.er.Schema(name, tables)));
    return List.copyOf(result);
  }

  private static com.rethinkj.ui.diagram.er.Table erTable(
      Table start, String tableFrame, Neighborhood.Member member, Provider provider) {
    var catalog = provider.dialect().catalog();
    var cols = new ArrayList<com.rethinkj.ui.diagram.er.Column>(member.columns().size());
    for (var c : member.columns()) {
      cols.add(new com.rethinkj.ui.diagram.er.Column(
          c.name(),
          catalog.shortType(c.type()),
          c.nullable(),
          c.keyPosition() > 0,
          member.uniqueColumns().contains(c.name()),
          c.defaultValue()));
    }
    var fks =
        new ArrayList<com.rethinkj.ui.diagram.er.ForeignKey>(member.outgoing().size());
    for (var fk : member.outgoing()) {
      if (fk.columns().isEmpty()
          || fk.columns().size() != fk.referencedColumns().size()) {
        continue;
      }
      var refFrame = Neighborhood.frame(start, fk.referenced());
      var fkSchema = refFrame.equals(tableFrame) ? null : refFrame;
      fks.add(new com.rethinkj.ui.diagram.er.ForeignKey(
          fk.name(),
          fk.columns(),
          fkSchema,
          fk.referenced().name(),
          fk.referencedColumns(),
          onDelete(fk.onDelete(), provider)));
    }
    var idxs = new ArrayList<com.rethinkj.ui.diagram.er.Index>(member.indexes().size());
    for (var idx : member.indexes()) {
      if (!idx.primary() && !idx.columns().isEmpty()) {
        idxs.add(new com.rethinkj.ui.diagram.er.Index(
            idx.name(), idx.columns(), idx.unique() && !idx.partial()));
      }
    }
    return new com.rethinkj.ui.diagram.er.Table(member.table().name(), cols, fks, idxs);
  }

  private static String onDelete(ForeignKey.Rule rule, Provider provider) {
    if (rule == null || rule == ForeignKey.Rule.NO_ACTION) {
      return null;
    }
    if (rule == ForeignKey.Rule.RESTRICT
        && provider != null
        && !provider.keepsDocuments()
        && provider.dialect().catalog().restrictIsNoAction()) {
      return null;
    }
    return switch (rule) {
      case NO_ACTION -> null;
      case RESTRICT -> "RESTRICT";
      case CASCADE -> "CASCADE";
      case SET_NULL -> "SET NULL";
      case SET_DEFAULT -> "SET DEFAULT";
    };
  }

  private static Map<String, ErDiagram.Pin> erPins(Map<String, Workspace.Diagram.Pin> stored) {
    var out = LinkedHashMap.<String, ErDiagram.Pin>newLinkedHashMap(stored.size());
    stored.forEach((k, p) -> out.put(k, new ErDiagram.Pin(p.x(), p.y())));
    return out;
  }

  private static ErDiagram.Mode erMode(Workspace.Diagram.Mode m) {
    return switch (m) {
      case ALL -> ErDiagram.Mode.ALL;
      case KEYS -> ErDiagram.Mode.KEYS;
      case COLLAPSED -> ErDiagram.Mode.COLLAPSED;
    };
  }

  private static Map<String, ErDiagram.Mode> erModes(Map<String, Workspace.Diagram.Mode> stored) {
    var out = LinkedHashMap.<String, ErDiagram.Mode>newLinkedHashMap(stored.size());
    stored.forEach((k, m) -> out.put(k, erMode(m)));
    return out;
  }

  private static Workspace.Diagram.Mode coreMode(ErDiagram.Mode m) {
    return switch (m) {
      case ALL -> Workspace.Diagram.Mode.ALL;
      case KEYS -> Workspace.Diagram.Mode.KEYS;
      case COLLAPSED -> Workspace.Diagram.Mode.COLLAPSED;
    };
  }

  // The view

  El view(State s) {
    Theme t = Theme.CURRENT.get();
    El content = col().grow(1).minSize(0, 0);
    El line = ConnectionColors.line(s.color(id));
    if (line != null) {
      content.child(line);
    }
    var notices = notices(s);
    if (!notices.isEmpty()) {
      El strip = col().padding(t.space().m()).gap(t.space().s()).shrink(0).key("notes");
      notices.forEach(strip::child);
      content.child(strip);
    }
    content.child(body(s, t));
    El count = Label.label(Label.Variant.MUTED, summary()).key("count").ellipsis();
    El footer = found == null ? Card.footer(count) : Card.footer(count, zoomControls(t));
    return content.child(footer.key("footer"));
  }

  private El[] actions(State s, Theme t) {
    var profile = s.profile(id);
    boolean sql = profile != null && !profile.provider().keepsDocuments();
    El depthControl = row()
        .gap(t.space().s())
        .align(Style.Align.CENTER)
        .child(Label.label(Label.Variant.MUTED, "Depth"))
        .child(Segmented.segmented(DEPTHS, depth, String::valueOf, d -> setDepth(s, d))
            .key("diagram-depth")
            .label("Depth"));
    var list = new ArrayList<El>();
    list.add(depthControl);
    list.add(button(
            GHOST,
            "Refresh",
            sql && s.catalog.connected(id) ? () -> refresh(s) : null,
            Button.options().icon(Symbol.ARROW_CLOCKWISE))
        .key("diagram-refresh"));
    if (diagramId == null) {
      list.add(button(
              GHOST,
              "Save to workspace…",
              sql && s.canChange() ? () -> saveToWorkspace(s) : null,
              Button.options().icon(Symbol.SAVE))
          .key("diagram-save"));
    }
    list.add(button(
            GHOST,
            "Export PNG…",
            found != null && exporting == null ? () -> exportPng(s) : null,
            Button.options().icon(Symbol.IMAGE))
        .key("diagram-export"));
    return list.toArray(El[]::new);
  }

  private El zoomControls(Theme t) {
    var viewport = diagram.viewport();
    var small = Button.options().size(Button.Size.SMALL);
    return row()
        .gap(t.space().xs())
        .align(Style.Align.CENTER)
        .key("zoom")
        .child(Label.label(Label.Variant.MUTED, Math.round(viewport.zoom() * 100) + " %")
            .key("diagram-zoom"))
        .child(Button.icon(GHOST, Symbol.SUBTRACT, "Zoom out", viewport::zoomOut, small))
        .child(Button.icon(GHOST, Symbol.ADD, "Zoom in", viewport::zoomIn, small))
        .child(button(GHOST, "Fit", viewport::fit, small));
  }

  private List<El> notices(State s) {
    var list = new ArrayList<El>();
    var profile = s.profile(id);
    if (profile == null) {
      if (found != null) {
        list.add(Callout.callout(Callout.Kind.WARNING, GONE_TITLE, GONE_TEXT).key("diagram-gone"));
      }
      return list;
    }
    if (profile.provider().keepsDocuments()) {
      list.add(Callout.callout(
              Callout.Kind.WARNING,
              "Not a SQL connection",
              "ER diagrams are only available for SQL connections.")
          .key("diagram-non-sql"));
      return list;
    }
    if (!s.catalog.connected(id) && found == null) {
      list.add(disconnectedCallout(s));
    }
    if (problem != null) {
      list.add(problemCallout(s));
    }
    addScopeNotices(list);
    return list;
  }

  private El disconnectedCallout(State s) {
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

  private El problemCallout(State s) {
    var buttons = new ArrayList<El>();
    if (s.catalog.connected(id)) {
      buttons.add(button(SECONDARY, CatalogTree.TRY_AGAIN, () -> read(s)));
    }
    buttons.add(button(SECONDARY, "Dismiss", () -> problem = null));
    return Callout.callout(
            Callout.Kind.DANGER, problem.title(), problem.text(), buttons.toArray(El[]::new))
        .key("problem");
  }

  private void addScopeNotices(List<El> list) {
    if (found == null) {
      return;
    }
    if (found.omitted() > 0) {
      int leftOut = found.omitted();
      list.add(Callout.callout(
              Callout.Kind.INFO,
              "Showing " + found.members().size() + " tables",
              "Reached the limit of "
                  + Neighborhood.LIMIT
                  + " tables; "
                  + leftOut
                  + (leftOut == 1 ? " table was left out." : " tables were left out."))
          .key("diagram-cut"));
    }
    if (!found.unreadable().isEmpty()) {
      int count = found.unreadable().size();
      var names =
          found.unreadable().stream().map(t -> formatNeighbor(found.start(), t)).toList();
      list.add(Callout.callout(
              Callout.Kind.WARNING,
              count == 1 ? "1 table could not be read" : count + " tables could not be read",
              "Left out: " + String.join(", ", names))
          .key("diagram-unreadable"));
    }
  }

  private static String formatNeighbor(Table start, Table neighbor) {
    return neighbor.container().equals(start.container())
        ? neighbor.name()
        : neighbor.container().name() + "." + neighbor.name();
  }

  private El body(State s, Theme t) {
    if (s.profile(id) == null && found == null) {
      return EmptyState.emptyState(Symbol.PLUG_DISCONNECTED, GONE_TITLE, GONE_TEXT, null)
          .key("diagram-gone");
    }
    if (found == null) {
      if (asked == null) {
        return col().grow(1).key("diagram-none");
      }
      var reading = "Reading the ER diagram of " + place() + "…";
      return col()
          .grow(1)
          .center()
          .gap(t.space().m())
          .role("status")
          .label(reading)
          .key("diagram-reading")
          .child(Progress.spinner())
          .child(Label.label(Label.Variant.MUTED, reading));
    }
    return ErDiagram.erDiagram(
            diagram, schemas, () -> layoutChanged(s), key -> openTable(s, key), actions(s, t))
        .grow(1)
        .minSize(0, 0)
        .key("diagram-canvas");
  }

  private String summary() {
    if (found == null) {
      return asked != null ? "Reading…" : "";
    }
    int count = found.members().size();
    var text = new StringBuilder();
    text.append(count)
        .append(count == 1 ? " table" : " tables")
        .append(" · depth ")
        .append(found.depth());
    if (found.omitted() > 0) {
      text.append(" · ").append(found.omitted()).append(" left out");
    }
    if (!found.unreadable().isEmpty()) {
      text.append(" · ").append(found.unreadable().size()).append(" unreadable");
    }
    return text.toString();
  }
}
