package dev.hoori.db.app;

import com.rethinkj.ui.App;
import com.rethinkj.ui.Work;
import com.rethinkj.ui.kit.AppShell;
import com.rethinkj.ui.kit.Callout;
import com.rethinkj.ui.kit.CommandPalette;
import com.rethinkj.ui.kit.Menu;
import com.rethinkj.ui.kit.Rail;
import com.rethinkj.ui.kit.Split;
import com.rethinkj.ui.kit.TabGroups;
import com.rethinkj.ui.kit.Theme;
import com.rethinkj.ui.kit.Toasts;
import com.rethinkj.ui.window.SystemAppearance;
import com.rethinkj.ui.window.Window;
import com.rethinkj.ui.window.Windows;
import dev.hoori.db.core.catalog.Container;
import dev.hoori.db.core.catalog.Database;
import dev.hoori.db.core.catalog.Routine;
import dev.hoori.db.core.catalog.Schema;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.connection.AgentAccess;
import dev.hoori.db.core.connection.Capability;
import dev.hoori.db.core.connection.Color;
import dev.hoori.db.core.connection.ConnectionProfile;
import dev.hoori.db.core.connection.ServerVersion;
import dev.hoori.db.core.connection.Settings;
import dev.hoori.db.core.connection.Workspace;
import dev.hoori.db.core.connection.WorkspaceStore;
import dev.hoori.db.core.dialect.Dialect;
import dev.hoori.db.core.dialect.DocumentDialect;
import dev.hoori.db.core.driver.Driver;
import dev.hoori.db.core.routine.Call;
import dev.hoori.db.core.secret.Keyring;
import dev.hoori.db.core.secret.SecretStore;
import java.nio.file.Path;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/** The app's state, which only the handlers change, on the app's thread. */
final class State {

  // The sidebar at the start and where resetting it puts it: room for a column and its type.
  static final Split.Position DEFAULT_SIDEBAR = Split.Position.first(260);
  static final double MESSAGE_SECONDS = 5; // how long a message stays in the status line
  // How long a change of the keyring may keep its dialog waiting before Cancel gives it up.
  static final double KEYRING_SECONDS = 5;

  App<State> app; // runs the clock and the windows, and says whether the window is maximized
  Settings settings = Settings.DEFAULT;
  Window.Progress taskbar = Window.Progress.NONE; // what the main window's taskbar button shows
  float taskbarFraction; // and how far, from 0 to 1
  SystemAppearance appearance = new SystemAppearance(SystemAppearance.Scheme.UNKNOWN, 0, false);
  Theme theme = Keeping.DARK;
  ZoneId zone = ZoneId.systemDefault(); // the computer's, in which moments show
  Split.Position sidebar = DEFAULT_SIDEBAR;
  final Menu.State mainMenu = new Menu.State(); // the title bar's main menu
  final Rail.State rail = new Rail.State(); // the main window's tool windows
  int panel = Frame.WORKSPACE_PANEL; // the sidebar's open panel, -1 for none
  private int closedPanel = Frame.WORKSPACE_PANEL; // the one the sidebar's divider brings back
  final Menu.State connectionMenu = new Menu.State(); // the title bar's switcher
  // The tabs of every window: the first window's, and those torn off into windows of their own.
  final TabGroups<Tab> tabs = new TabGroups<Tab>(List.of(), this::openWindow)
      .hueIndicator(true)
      .hideEmptyBar(true)
      .splits(true)
      .compactMenus(true)
      .onAdd(this::addConsole)
      .tabMenu((_, tab) -> Frame.tabMenu(this, tab))
      .onCloseTab(this::closeTab)
      .onClosed(this::tabClosed);
  // The command palette of each window, by its tabs, and what Go to table began reading there.
  final Map<TabGroups.Frame<Tab>, Palette> palettes = new HashMap<>();

  static final class Palette {
    final List<Runnable> reads = new ArrayList<>(); // stops what it began reading
    final CommandPalette.State state = new CommandPalette.State().onClose(this::stop);

    void stop() {
      reads.forEach(Runnable::run);
      reads.clear();
    }
  }

  final Toasts toasts = new Toasts();

  private final WorkspaceStore store;
  private final Callable<Keyring> findKeyring;
  // Finds the keyring, and makes every call of it, one after another.
  final KeyringWorker keyringWorker = new KeyringWorker();
  final Drivers drivers; // null in a script run, which downloads none
  final Tester tester;
  final CatalogTree catalog;
  private Workspace workspace = Workspace.EMPTY; // what is saved: the connections in folders
  // The workspace's connections from the top down, in the order shown; set with it in change().
  List<ConnectionProfile> profiles = List.of();
  // Its folders by id, for the tree, which asks for them at every frame; set with it too.
  private Map<UUID, Workspace.Folder> folders = Map.of();
  // Its queries by id, for the tree and open query tabs; set with it too.
  private Map<UUID, Workspace.Query> queries = Map.of();
  // Its saved ER diagrams by id, for the tree and open diagram tabs; set with it too.
  private Map<UUID, Workspace.Diagram> diagrams = Map.of();
  private int queryEdits; // counted for delayed workspace saves on query text edits
  boolean loaded; // whether the workspace was loaded, or failed to
  String loadError; // why the workspace could not be loaded, or null
  // Where what a file that could not be understood held is kept once a save replaced it, or null.
  private String setAside;
  String saveError; // why the workspace could not be saved, or null
  private static final String IS_DELETED = " is deleted";
  private static final String COPY = " (copy)";
  private boolean unsaved; // the workspace differs from what was last written
  Keyring keyring; // null while it is looked up
  private boolean lookingForKeyring;
  // Passwords typed but not saved, for this session only.
  private final Map<UUID, char[]> passwords = new HashMap<>();
  Node selected; // the selected node of the catalog, or null
  final Dialogs dialogs = new Dialogs(); // the main window's dialogs that are open
  final Guard guard = new Guard(); // the one act that waits
  final Removal removal = new Removal(); // the deletion of connections, out of the keyring first
  // What finishing something on a console's session did, failures and warnings, in the order they
  // came, each until the user dismisses it: the app's from the moment it exists.
  final List<Notice> notices = new ArrayList<>();
  private int noticed; // counted, also those dismissed
  private int closing; // consoles' sessions whose closing has not said how it ended
  private int exitAt = -1; // the notices counted when Exit began to wait for the sessions, or -1
  private int exits; // counted, so that a late patience is dropped
  // Sessions that did not say in time how they closed, which the next Exit does not wait for.
  private int waived;
  private Work saving; // the save of the workspace on its way, or null
  private boolean saveAgain; // the workspace changed while it ran
  private boolean quitAnyway; // the last save at the end failed and the user was told

  // What HooriDB sent to servers, and the panel that shows it.
  final StatementLog statements;

  final Keeping keeping; // the consoles, the history and the saved queries

  final String version; // the version that runs, as About shows it
  final Updates updates;
  final Agents agents;

  /**
   * @param folder where the workspace is kept
   * @param services what it reaches outside the app through
   * @param version the version that runs
   */
  State(Path folder, Services services, String version) {
    this.store = new WorkspaceStore(folder);
    this.statements = new StatementLog(folder); // before the layout, which opens its panel
    this.keeping = new Keeping(folder, this);
    this.keeping.restoreLayout();
    this.updates = new Updates(folder, services.updater(), version);
    this.agents = new Agents(folder, services.mcp(), version);
    this.version = version;
    this.findKeyring = services.keyring();
    this.drivers = services.drivers();
    this.tester = services.tester();
    this.catalog = new CatalogTree(new Recorded(services.servers(), statements));
  }

  /**
   * Loads the workspace, then looks up the keyring; and the consoles, the history and what updates
   * keep beside.
   */
  void start() {
    load();
    startUpdates();
    statements.start(app, this::settled);
    keeping.start();
  }

  // Apart, so that what start() calls reads as one list.
  private void startUpdates() {
    updates.start(this);
  }

  /** A tab closed, by the user or with its connection: a console's or diagram's tab is dropped. */
  private void tabClosed(Tab tab) {
    guard.drop(tab);
    tab.close();
    if (tab instanceof ConsoleTab c) {
      keeping.persist(keeping.consolesKept);
      if (c.queryId != null) {
        keeping.queryClosed(c.queryId);
      }
      if (c.queryId != null && unsaved) {
        persist();
      }
    } else if (tab.diagramId() != null) {
      keeping.persist(keeping.consolesKept);
      keeping.diagramClosed(tab.diagramId());
    }
  }

  /** The end of a sentence about what Exit would go without: one thing, or several. */
  static String them(boolean one) {
    return one ? "it." : "them.";
  }

  /** Loads the workspace again after a failure that left the file as it was. */
  void reload() {
    loaded = false;
    loadError = null;
    load();
  }

  private void load() {
    app.background(
        "load connections",
        store::load,
        found -> {
          change(found);
          loaded = true;
          setAside = null;
          lookForKeyring();
          keeping.restore();
        },
        error -> {
          loaded = true;
          loadError = messageOf(error);
          setAside = error instanceof WorkspaceStore.UnreadableException unreadable
              ? WorkspaceStore.kept(unreadable)
              : null;
          lookForKeyring();
        });
  }

  // After the load, so that the list does not wait for it and a script can await the load alone.
  private void lookForKeyring() {
    if (keyring != null || lookingForKeyring) {
      return;
    }
    lookingForKeyring = true;
    var worker = keyringWorker;
    var find = findKeyring;
    app.background(
        "find the system keyring",
        () -> worker.call(find), // its first call: what is asked of it waits behind it
        found -> keyringFound(
            found instanceof Keyring.Available(var secrets)
                ? new Keyring.Available(worker.serial(secrets))
                : found),
        error ->
            keyringFound(new Keyring.Unavailable(Keyring.Reason.NO_SERVICE, messageOf(error))));
  }

  private void keyringFound(Keyring found) {
    keyring = found;
    if (dialogs.dialog != null) {
      dialogs.dialog.lookUp(this);
      dialogs.dialog.probe.keyringFound(this);
    }
    catalog.keyringFound(this);
    if (removal.running) {
      removal.next(this);
    }
  }

  /**
   * Whether the list can change: not after a load that failed for a reason other than a file it
   * could not understand, as a save would replace the file that is still there.
   */
  boolean canChange() {
    return loaded && (loadError == null || setAside != null);
  }

  /** The keyring's store, or null while there is none. */
  SecretStore secrets() {
    return keyring instanceof Keyring.Available(var secrets) ? secrets : null;
  }

  /** Opens the dialog for a new connection, which goes where {@link #folderFor} the selection. */
  void newConnection() {
    dialogs.placing = folderFor(selected);
    dialogs.dialog = ConnectionDialog.create(this);
  }

  /** What is saved: the connections in folders. */
  Workspace workspace() {
    return workspace;
  }

  /** The folder of the id, or null where there is none. */
  Workspace.Folder folder(UUID id) {
    return id == null ? null : folders.get(id);
  }

  /** The query of the id, or null where there is none. */
  Workspace.Query query(UUID id) {
    return id == null ? null : queries.get(id);
  }

  /** The ER diagram of the id, or null where there is none. */
  Workspace.Diagram diagram(UUID id) {
    return id == null ? null : diagrams.get(id);
  }

  /**
   * The folder something new goes into from the node: the node itself where it is a folder, else
   * the folder its connection is in; null for the top.
   */
  UUID folderFor(Node node) {
    if (node instanceof Node.Folder(var id)) {
      return id;
    }
    var path = node == null ? null : workspace.path(node.id());
    return path == null || path.isEmpty() ? null : path.getLast().id();
  }

  private static final Workspace.Folder NEW_FOLDER =
      new Workspace.Folder(new UUID(0, 0), "", true, List.of());

  /** Whether a new folder fits where {@link #folderFor} the selection, folders nesting so deep. */
  boolean canAddFolder() {
    return canChange() && workspace.fits(folderFor(selected), NEW_FOLDER);
  }

  /** Whether the folder of the id is open in the tree; not where there is none. */
  boolean folderOpen(UUID id) {
    var folder = folders.get(id);
    return folder != null && folder.open();
  }

  /** Opens the dialog for a new query, which goes where {@link #folderFor} the selection. */
  void newQuery() {
    var language = Workspace.Language.SQL;
    if (selected instanceof Node.Query(var id)) {
      var q = query(id);
      if (q != null) {
        language = q.language();
      }
    } else if (selected != null
        && !(selected instanceof Node.Folder)
        && !(selected instanceof Node.Diagram)) {
      var p = profile(selected.id());
      if (p != null) {
        language = Workspace.Language.of(p.provider());
      }
    }
    dialogs.queryDialog = QueryDialog.create(folderFor(selected), language);
  }

  /** A new query of the name and language, last in the folder of the id or at the top; selected. */
  void createQuery(UUID in, String name, Workspace.Language language) {
    dialogs.queryDialog = null;
    var query = new Workspace.Query(UUID.randomUUID(), name, "", language);
    var at = folder(in) == null ? null : in;
    change(revealing(workspace.into(at, query), query.id()));
    selected = new Node.Query(query.id());
    persist();
  }

  /** Opens Save to workspace for a console's text, placing it in its connection's folder. */
  void saveToWorkspace(ConsoleTab console, String text) {
    if (!canChange() || text.isBlank()) {
      return;
    }
    var path = console.id == null ? null : workspace.path(console.id);
    UUID in = path == null || path.isEmpty() ? null : path.getLast().id();
    var language = console.language(this).workspace();
    dialogs.queryDialog = QueryDialog.save(in, text, language);
    var window = app == null ? null : app.windows().of(app);
    if (window != null) {
      window.raise();
    }
  }

  /** Creates a workspace query from a console's text. */
  void createSavedQuery(UUID in, String name, String text, Workspace.Language language) {
    dialogs.queryDialog = null;
    var query = new Workspace.Query(UUID.randomUUID(), name, text, language);
    var at = folder(in) == null ? null : in;
    change(revealing(workspace.into(at, query), query.id()));
    selected = new Node.Query(query.id());
    persist();
    tell("Saved the query " + name + " to the workspace");
  }

  void askRenameQuery(UUID id) {
    var query = query(id);
    if (query != null) {
      dialogs.queryDialog = QueryDialog.rename(id, query.name());
    }
  }

  void renameQuery(UUID id, String name) {
    dialogs.queryDialog = null;
    if (query(id) != null) {
      change(workspace.rename(id, name));
      persist();
    }
  }

  /** A copy of the query under a new id, right after it. */
  void duplicateQuery(Workspace.Query query) {
    var copy =
        new Workspace.Query(UUID.randomUUID(), query.name() + COPY, query.text(), query.language());
    change(workspace.after(query.id(), copy));
    selected = new Node.Query(copy.id());
    persist();
  }

  /** The act of deleting the query, which its open tab's question asks for. */
  static Guard.Act deleteQueryAct(UUID id) {
    return new Guard.Act("delete query", id);
  }

  void askDeleteQuery(UUID id) {
    var query = query(id);
    if (query != null) {
      dialogs.queryDialog = QueryDialog.delete(id, query.name());
    }
  }

  /** Deletes the query, asking first if its open tab has something at stake, and closes its tab. */
  void deleteQuery(UUID id) {
    var query = query(id);
    if (query == null) {
      dialogs.queryDialog = null;
      return;
    }
    var tab = queryTab(id);
    if (tab != null
        && guard.asks(
            this,
            deleteQueryAct(id),
            query.name() + IS_DELETED,
            List.of(tab),
            () -> deleteQuery(id))) {
      return;
    }
    dialogs.queryDialog = null;
    if (tab != null) {
      close(List.of(tab));
    }
    change(workspace.remove(id));
    if (new Node.Query(id).equals(selected)) {
      selected = null;
    }
    persist();
  }

  /** Opens the workspace query in a console tab, or raises the one already open for it. */
  void openQuery(UUID id) {
    openQuery(id, tabs.main().active());
  }

  /**
   * As {@link #openQuery(UUID)}, opening a new tab in the window of these tabs; returns the tabs
   * that hold it, or null when no query has the id.
   */
  TabGroups.Group<Tab> openQuery(UUID id, TabGroups.Group<Tab> into) {
    var query = query(id);
    if (query == null) {
      return null;
    }
    var existing = queryTab(id);
    if (existing != null) {
      var group = tabs.groupOf(existing);
      tabs.select(group, group.tabs().indexOf(existing));
      var window = group.window() != null ? group.window() : app.windows().of(app);
      if (window != null) {
        window.raise();
      }
      return group;
    }
    var tab = ConsoleTab.ofQuery(this, query);
    tabs.add(into, into.tabs().size(), tab);
    keeping.persist(keeping.consolesKept);
    return into;
  }

  /** The open console tab bound to the workspace query, in whichever window; or null. */
  ConsoleTab queryTab(UUID queryId) {
    if (queryId == null) {
      return null;
    }
    for (var group : tabs.groups()) {
      for (var tab : group.tabs()) {
        if (tab instanceof ConsoleTab x && queryId.equals(x.queryId)) {
          return x;
        }
      }
    }
    return null;
  }

  /** A workspace query's text changed in its tab: kept in memory and saved after a moment. */
  void queryEdited(UUID id, String text) {
    var query = query(id);
    if (query == null || query.text().equals(text)) {
      return;
    }
    change(workspace.put(query.withText(text)));
    if (!guard.quitting()) {
      quitAnyway = false;
    }
    unsaved = true;
    if (saving != null) {
      saveAgain = true; // the save on its way wrote the text before this edit
    }
    int at = ++queryEdits;
    app.after(Keeping.EDIT_SECONDS, () -> {
      if (queryEdits == at && unsaved && !quitAnyway) {
        persist();
      }
    });
  }

  /** Opens Save to workspace for an ER diagram and raises the main window where the dialog lives. */
  void saveDiagram(UUID connectionId, String suggested, Consumer<String> onSave) {
    if (!canChange() || profile(connectionId) == null) {
      return;
    }
    dialogs.queryDialog = QueryDialog.saveDiagram(suggested, onSave);
    var window = app == null ? null : app.windows().of(app);
    if (window != null) {
      window.raise();
    }
  }

  /** Creates a workspace ER diagram in its connection's folder, selects it and persists. */
  Workspace.Diagram createSavedDiagram(Workspace.Diagram diagram) {
    var path = workspace.path(diagram.connection());
    UUID in = path == null || path.isEmpty() ? null : path.getLast().id();
    var at = folder(in) == null ? null : in;
    change(revealing(workspace.into(at, diagram), diagram.id()));
    selected = new Node.Diagram(diagram.id());
    persist();
    tell("Saved the ER diagram " + diagram.name() + " to the workspace");
    return diagram;
  }

  /** Updates a saved diagram's depth, pins and modes in the workspace and persists if changed. */
  void updateDiagram(
      UUID id,
      int depth,
      Map<String, Workspace.Diagram.Pin> pins,
      Workspace.Diagram.Mode mode,
      Map<String, Workspace.Diagram.Mode> modes) {
    var existing = diagram(id);
    if (existing == null) {
      return;
    }
    var updated = existing.withLayout(depth, pins, mode, modes);
    if (updated.equals(existing)) {
      return;
    }
    change(workspace.put(updated));
    persist();
  }

  void askRenameDiagram(UUID id) {
    var diagram = diagram(id);
    if (diagram != null) {
      dialogs.queryDialog = QueryDialog.renameDiagram(id, diagram.name());
    }
  }

  void renameDiagram(UUID id, String name) {
    dialogs.queryDialog = null;
    if (diagram(id) != null) {
      change(workspace.rename(id, name));
      persist();
    }
  }

  /** A copy of the ER diagram under a new id, right after it. */
  void duplicateDiagram(Workspace.Diagram diagram) {
    var copy = new Workspace.Diagram(
        UUID.randomUUID(),
        diagram.name() + COPY,
        diagram.connection(),
        diagram.database(),
        diagram.schema(),
        diagram.table(),
        diagram.depth(),
        diagram.pins(),
        diagram.mode(),
        diagram.modes());
    change(workspace.after(diagram.id(), copy));
    selected = new Node.Diagram(copy.id());
    persist();
  }

  void askDeleteDiagram(UUID id) {
    var diagram = diagram(id);
    if (diagram != null) {
      dialogs.queryDialog = QueryDialog.deleteDiagram(id, diagram.name());
    }
  }

  /** Deletes the ER diagram from the workspace and closes its open tab if any. */
  void deleteDiagram(UUID id) {
    dialogs.queryDialog = null;
    if (diagram(id) == null) {
      return;
    }
    var tab = diagramTab(id);
    if (tab != null) {
      close(List.of(tab));
    }
    change(workspace.remove(id));
    if (new Node.Diagram(id).equals(selected)) {
      selected = null;
    }
    persist();
  }

  /** The open tab bound to the workspace diagram, in whichever window; or null. */
  Tab diagramTab(UUID diagramId) {
    if (diagramId == null) {
      return null;
    }
    for (var group : tabs.groups()) {
      for (var tab : group.tabs()) {
        if (diagramId.equals(tab.diagramId())) {
          return tab;
        }
      }
    }
    return null;
  }

  private void forEachTab(Consumer<Tab> action) {
    for (var group : tabs.groups()) {
      for (var tab : List.copyOf(group.tabs())) {
        action.accept(tab);
      }
    }
  }

  /** Opens the dialog for a new folder, which goes where {@link #folderFor} the selection. */
  void newFolder() {
    dialogs.folderDialog = FolderDialog.create(folderFor(selected));
  }

  /** A new folder of the name, open and last in the folder of the id or at the top; selected. */
  void createFolder(UUID in, String name) {
    dialogs.folderDialog = null;
    var folder = new Workspace.Folder(UUID.randomUUID(), name, true, List.of());
    var at = folder(in) == null ? null : in; // gone meanwhile: at the top
    if (!workspace.fits(at, folder)) {
      tell("The folder was not made: folders nest at most " + Workspace.DEPTH + " deep.");
      return;
    }
    change(revealing(workspace.into(at, folder), folder.id()));
    selected = new Node.Folder(folder.id());
    persist();
  }

  void askRenameFolder(UUID id) {
    var folder = folder(id);
    if (folder != null) {
      dialogs.folderDialog = FolderDialog.rename(id, folder.name());
    }
  }

  void renameFolder(UUID id, String name) {
    dialogs.folderDialog = null;
    if (folder(id) != null) {
      change(workspace.rename(id, name));
      persist();
    }
  }

  /** The user opens or closes a folder in the tree, which is saved. */
  void openFolder(UUID id, boolean open) {
    var folder = folder(id);
    if (folder != null && folder.open() != open) {
      change(workspace.open(id, open));
      persist();
    }
  }

  /**
   * Whether the node can go to the place at the target, or last at the top where the target is
   * null: folders and connections alone, as {@link Workspace#canMove} allows.
   */
  boolean canMove(Node node, Node target, Workspace.Place place) {
    return entry(node)
        && (target == null || entry(target))
        && workspace.canMove(node.id(), target == null ? null : target.id(), place);
  }

  private static boolean entry(Node node) {
    return node instanceof Node.Folder
        || node instanceof Node.Connection
        || node instanceof Node.Query
        || node instanceof Node.Diagram;
  }

  /**
   * Moves the node, where it can go, and selects it with the folders on its way open. A connection
   * keeps what is open and read below it, its tabs and its consoles, which none of them names.
   */
  void move(Node node, Node target, Workspace.Place place) {
    if (!canMove(node, target, place)) {
      return;
    }
    var moved = workspace.move(node.id(), target == null ? null : target.id(), place);
    change(revealing(moved, node.id()));
    selected = node;
    persist();
  }

  // The workspace with the folders on the way to the entry of the id open, so that its row shows.
  private static Workspace revealing(Workspace workspace, UUID id) {
    for (var folder : workspace.path(id)) {
      if (!folder.open()) {
        workspace = workspace.open(folder.id(), true);
      }
    }
    return workspace;
  }

  /** Delete…: an empty folder goes at once, else the dialog asks what becomes of what it holds. */
  void askDeleteFolder(UUID id) {
    var folder = folder(id);
    if (folder == null) {
      return;
    }
    if (folder.entries().isEmpty()) {
      dissolveFolder(id);
    } else {
      removal.kept.clear();
      removal.error = null;
      dialogs.folderDialog = FolderDialog.delete(id, folder.name());
    }
  }

  /** Deletes the folder, and what it held takes its place, one level up. */
  void dissolveFolder(UUID id) {
    if (removal.running) {
      return;
    }
    dialogs.folderDialog = null;
    guard.drop(deleteFolderAct(id)); // and a console's question it asked
    if (folder(id) == null) {
      return;
    }
    change(workspace.dissolve(id));
    if (new Node.Folder(id).equals(selected)) {
      selected = null;
    }
    persist();
  }

  void edit(ConnectionProfile profile) {
    dialogs.dialog = ConnectionDialog.edit(this, profile);
  }

  /** A copy of the profile under a new id, after it; without its password. */
  void duplicate(ConnectionProfile profile) {
    var copy = new ConnectionProfile(
        UUID.randomUUID(),
        name(profile) + COPY,
        profile.provider(),
        profile.host(),
        profile.port(),
        profile.database(),
        profile.user(),
        profile.tls(),
        profile.color(),
        profile.driverVersion(),
        profile.readOnly(),
        profile.srv(),
        profile.authDatabase(),
        AgentAccess.OFF); // a copy is shown to agents only when the user says so
    change(workspace.after(profile.id(), copy));
    selected = new Node.Connection(copy.id());
    persist();
  }

  /**
   * Puts the profile in place of the one with its id, and selects it; a new one goes last into the
   * folder its dialog was opened for, which opens, else at the top. Where it reaches another
   * server or database now, the tabs of its tables, its views and its searches close, and the
   * comparisons of them, and those that compare a table with one of them forget it: their records
   * name objects of the old one, and a view's Save would change one of the same name there. Its
   * consoles stay, with their texts and databases.
   */
  void put(ConnectionProfile profile) {
    var old = profile(profile.id());
    if (old != null
        && (old.provider() != profile.provider()
            || !old.host().equals(profile.host())
            || old.port() != profile.port()
            || old.srv() != profile.srv()
            || !database(old).equals(database(profile)))) {
      var gone = new ArrayList<Tab>(tables(profile.id()));
      gone.addAll(comparisons(profile.id()));
      gone.addAll(finds(profile.id()));
      gone.addAll(types(profile.id()));
      gone.addAll(views(profile.id()));
      forEachTab(t -> {
        if (profile.id().equals(t.managedConnection()) && t.diagramId() == null) {
          gone.add(t);
        }
      });
      close(gone);
    }
    if (old == null
        && workspace.fits(dialogs.placing, profile)) { // a folder gone meanwhile: the top
      change(revealing(workspace.into(dialogs.placing, profile), profile.id()));
    } else {
      change(workspace.put(profile));
    }
    selected = new Node.Connection(profile.id());
    // A color or agent exposure change alone leaves a connection connected, and its consoles'
    // sessions; its tabs take it.
    boolean keepConnected = old != null
        && old.withColor(profile.color())
            .withAgentAccess(profile.agentAccess())
            .withAgentAutoApprove(profile.agentAutoApprove())
            .equals(profile);
    agents.profileChanged(this, old, profile, keepConnected);
    if (!keepConnected || !catalog.active(profile.id())) {
      catalog.drop(this, profile.id()); // what failed before the change is out of date
    }
    if (!keepConnected) {
      changed(profile);
    }
    persist();
  }

  /**
   * Its consoles' sessions were opened with what changed; the save asked them first, and locked
   * them. A query tab of another language than the connection's now lets go of it.
   */
  private void changed(ConnectionProfile profile) {
    for (var console : consoles(profile.id())) {
      if (console.queryId != null
          && Workspace.Language.of(profile.provider()) != console.queryLanguage) {
        console.detachTarget(this);
      } else {
        console.end();
      }
    }
  }

  /**
   * What finishing something on a console's session did: a give-up's commit that failed, Commit's
   * or Rollback's failure and warnings, a session's closing that failed. On the connection, of the
   * statement's first words; the text was checked against the password. A failure means that
   * what was asked may not have happened.
   */
  record Notice(int number, String connection, String statement, String what, boolean failure) {}

  /** Takes a notice, posted at once by what saw it; its console's Messages show it too. */
  void notice(String connection, String statement, String what, boolean failure, ConsoleTab of) {
    notices.add(new Notice(++noticed, connection, statement, what, failure));
    if (consoles(null).contains(of)) {
      of.noticed(statement, what, failure);
    }
    tell(connection + ": " + what);
  }

  void dismiss(Notice notice) {
    notices.remove(notice);
  }

  /** Dismiss all: those up to the newest the user was shown, by their numbers. */
  void dismissUpTo(int shown) {
    notices.removeIf(n -> n.number() <= shown);
  }

  /**
   * Closes the lane of a session of the connection's, as an export's or a monitor's, without
   * waiting for it, which Exit waits for as it waits for a console's: what its closing says, as a
   * call that did not end in time and was given up with its connection, goes to the notices,
   * checked against a copy of the password, which goes once it has.
   *
   * @param session the session, as the notice names it, such as "the export's session"
   */
  void close(Lane lane, UUID id, char[] password, String session) {
    var profile = profile(id);
    var tell = new Teller(
        app,
        this,
        id,
        profile == null ? "" : name(profile),
        password == null ? null : password.clone(),
        null);
    var reported = new CompletableFuture<Void>();
    closing();
    lane.close(ended -> {
      try {
        Session.told(ended, null, true, "Closing " + session + " failed: ", tell);
      } finally {
        tell.wipe();
        reported.complete(null);
      }
    });
    app.background("close " + session, reported::get, _ -> closed(), _ -> closed());
  }

  /** A console's session begins to close, off the app's thread; {@link #closed} when it has. */
  void closing() {
    closing++;
  }

  /** A console's session has closed, after what its closing had to say. */
  void closed() {
    closing--;
    waived = Math.min(waived, closing);
    settled();
  }

  /**
   * The user did something other than exit, such as run a statement or connect: what an Exit was
   * told to waive no longer holds.
   */
  void acted() {
    waived = 0;
    if (!guard.quitting()) {
      quitAnyway = false;
    }
  }

  // How long Exit waits for the sessions to say how they closed: longer than their closing takes.
  static final double EXIT_SECONDS = (double) Lane.CLOSES.toSeconds();

  /** The act of deleting the connection, which its disconnect and its delete share. */
  static Guard.Act deleteAct(ConnectionProfile profile) {
    return new Guard.Act("delete", profile.id());
  }

  /** Asks before the connection is deleted. */
  void askDelete(ConnectionProfile profile) {
    dialogs.deleting = profile;
    removal.error = null;
  }

  /**
   * Deletes the connection the dialog asks about, its password out of the keyring first, once the
   * keyring is known. Without a keyring it goes, and the status line says what may be left.
   */
  void delete() {
    var profile = dialogs.deleting;
    if (profile == null
        || removal.running
        || guard.asks(
            this,
            deleteAct(profile),
            name(profile) + IS_DELETED,
            guarded(profile.id()),
            this::delete)) {
      return;
    }
    remove(deleteAct(profile), name(profile) + " is being deleted", List.of(profile), null);
  }

  /** The act of deleting the folder with what it holds. */
  static Guard.Act deleteFolderAct(UUID folder) {
    return new Guard.Act("delete folder", folder);
  }

  /**
   * Delete contents: every connection in the folder and its folders, each as {@link #delete} does
   * it, after the questions of all their consoles; then the folder. A connection whose password
   * could not be deleted stays, and with it the folder; what went stays gone.
   */
  void deleteFolder(UUID id) {
    var folder = folder(id);
    if (folder == null) {
      guard.drop(deleteFolderAct(id)); // gone while a console's question waited
      return;
    }
    if (removal.running) {
      return;
    }
    var held = folder.connections();
    var asking = new ArrayList<Guard.Guarded>();
    for (var p : held) {
      for (var g : guarded(p.id())) {
        if (!asking.contains(g)) {
          asking.add(g);
        }
      }
    }
    for (var q : folder.queries()) {
      var tab = queryTab(q.id());
      if (tab != null && !asking.contains(tab)) {
        asking.add(tab);
      }
    }
    var act = deleteFolderAct(id);
    if (guard.asks(this, act, folder.name() + IS_DELETED, asking, () -> deleteFolder(id))) {
      return;
    }
    remove(act, folder.name() + " is being deleted", held, id);
  }

  /**
   * Takes the connections out one after another, their consoles locked meanwhile, and then the
   * folder where it is one's.
   */
  private void remove(Guard.Act act, String what, List<ConnectionProfile> profiles, UUID folder) {
    var ids = new HashSet<UUID>();
    profiles.forEach(p -> ids.add(p.id()));
    var held = folder(folder);
    if (held != null) { // its queries' tabs, on whatever connection they run
      held.queries().forEach(q -> ids.add(q.id()));
    }
    if (!guard.lock(this, act, what, ids)) {
      return;
    }
    removal.start(this, act, profiles, folder);
  }

  /** Its password is out of the keyring: the connection goes, with its tabs and its history. */
  void discard(ConnectionProfile profile) {
    agents.revoke(this, profile.id(), "The connection was deleted.");
    forgetPassword(profile.id());
    catalog.drop(this, profile.id());
    closeTabs(profile.id()); // its consoles, and with them their texts
    keeping.forget(profile.id());
    change(workspace.remove(profile.id()));
    if (selected != null && selected.id().equals(profile.id())) {
      selected = null;
    }
    persist();
  }

  /**
   * The deletion is over, and nothing stayed: its dialog closes. A folder goes only with nothing
   * left in it.
   *
   * @param id the folder deleted with what it held, or null for one connection
   */
  void deleted(UUID id) {
    if (id == null) {
      dialogs.deleting = null;
      return;
    }
    dialogs.folderDialog = null;
    var folder = folder(id);
    if (folder != null && folder.connections().isEmpty()) {
      var closingTabs = new ArrayList<Tab>();
      folder.queries().stream()
          .map(q -> queryTab(q.id()))
          .filter(Objects::nonNull)
          .forEach(closingTabs::add);
      folder.diagrams().stream()
          .map(d -> diagramTab(d.id()))
          .filter(Objects::nonNull)
          .forEach(closingTabs::add);
      close(closingTabs);
      change(workspace.remove(id));
      if (selected instanceof Node.Folder(var at) && folder(at) == null
          || selected instanceof Node.Query(var q) && query(q) == null
          || selected instanceof Node.Diagram(var d) && diagram(d) == null) {
        selected = null;
      }
      persist();
    }
  }

  /**
   * Closes the delete dialog, unless its deletion has begun: that one ends first, or is given up
   * once the keyring has kept it waiting.
   */
  void cancelDelete() {
    if (removal.running && removal.slow) {
      removal.giveUp(this);
      return;
    }
    if (dialogs.deleting != null && !removal.running) {
      guard.drop(deleteAct(dialogs.deleting)); // and the way out it asked for
      dialogs.deleting = null;
    }
  }

  /** Cancel or Escape in the question before a folder's delete, as {@link #cancelDelete}. */
  void cancelFolderDialog() {
    if (removal.running && removal.slow) {
      removal.giveUp(this);
      return;
    }
    if (dialogs.folderDialog != null && !removal.running) {
      guard.drop(deleteFolderAct(dialogs.folderDialog.folder));
      dialogs.folderDialog = null;
    }
  }

  /** Keeps a password for this session; the array is the state's now. */
  void rememberPassword(UUID id, char[] password) {
    forgetPassword(id);
    passwords.put(id, password);
  }

  void forgetPassword(UUID id) {
    char[] old = passwords.remove(id);
    if (old != null) {
      Arrays.fill(old, '\0');
    }
  }

  /** Whether a password for the connection is kept for this session. */
  boolean remembers(UUID id) {
    return passwords.containsKey(id);
  }

  /** A copy of the password kept for this session, for its caller to wipe; null for none. */
  char[] rememberedCopy(UUID id) {
    char[] password = passwords.get(id);
    return password == null ? null : password.clone();
  }

  /**
   * Writes the workspace as it is now, off the app's thread. One save runs at a time: a change
   * meanwhile saves again once it is done, with the workspace as it is then. It counts as unsaved
   * until a write of it has succeeded.
   */
  void persist() {
    if (!guard.quitting()) {
      quitAnyway = false; // a change since: the next Exit tries to save it
    }
    unsaved = true;
    if (saving != null) {
      saveAgain = true;
      return;
    }
    var saved = workspace;
    var to = store;
    boolean older = WorkspaceStore.CONNECTIONS.equals(setAside);
    saving = app.background(
        "save connections",
        () -> {
          boolean copied = to.save(saved);
          // Only where it is: in the older list, which no save writes, or in this save's copy.
          return older ? to.olderKept() : copied;
        },
        kept -> {
          saving = null;
          saveError = null;
          if (loadError != null) { // the file was replaced
            loadError = null;
            if (Boolean.TRUE.equals(kept)) {
              tell("The connections that could not be read were kept in " + setAside);
            }
            keeping.restore();
          }
          if (saveAgain) {
            saveAgain = false;
            persist();
            return;
          }
          unsaved = false;
          settled();
        },
        error -> {
          saving = null;
          saveError = messageOf(error);
          if (saveAgain) {
            saveAgain = false;
            persist();
          } else if (guard.quitting()) {
            guard.pending = null;
            quitAnyway = true;
            tell("HooriDB stayed open, as the connections could not be saved. Close it again to"
                + " quit without them.");
          }
        });
  }

  /** Whether a change of the keyring runs, which no one may leave halfway. */
  private boolean keyringBusy() {
    return removal.running || dialogs.dialog != null && dialogs.dialog.changing();
  }

  /**
   * A request to close the window: it closes once what was begun has ended and the list is
   * written, so that no password is in the keyring for a connection that is not saved.
   */
  void requestClose() {
    if (updates.restarting()) {
      return; // the helper is being started: HooriDB closes once it is
    }
    updates.restartWith = null; // a restart that was cancelled or stayed open is over
    close();
  }

  /** Closes HooriDB as {@link #requestClose()} does, and restarts it with the update downloaded. */
  void restartToUpdate() {
    if (updates.ready == null || updates.restarting()) {
      return;
    }
    updates.restartWith = updates.ready;
    close();
  }

  private void close() {
    if (dialogs.table != null && dialogs.table.askDiscard(this, this::close)) {
      return;
    }
    // The consoles and edited tables first: their answers come back here, and Cancel gives up
    // closing.
    if (guard.asks(this, Guard.EXIT, "HooriDB closes", guarded(null), this::close)) {
      return;
    }
    if (dialogs.dialog != null) {
      // A test or a download can always be done again: closing cancels them instead of waiting.
      dialogs.dialog.probe.stop();
    }
    if (dialogs.settings != null) {
      dialogs.settings.closeDrivers(); // a download can be done again
    }
    if (dialogs.export != null) {
      dialogs.export.close(this); // an export can be done again, and leaves no file
    }
    // A keyring that keeps a change waiting is given up, as its Cancel does: the window stays, and
    // says what that left; the next close closes. A slower one is given up once it is slow.
    if (dialogs.dialog != null && dialogs.dialog.slow()) {
      dialogs.dialog.giveUp(this);
      return;
    }
    if (removal.slow) {
      removal.giveUp(this);
      return;
    }
    if (!guard.lock(this, Guard.EXIT, "HooriDB is closing", null)) {
      return;
    }
    if (keyringBusy() || saving != null || unsaved && !quitAnyway) {
      tell("HooriDB closes once the connections are saved.");
    }
    settled();
  }

  /** What was on its way has ended: the window closes now if it was asked to. */
  void settled() {
    if (!guard.quitting()
        || keyringBusy()
        || saving != null
        || updates.busy()
        || agents.rotating()) {
      return;
    }
    // The one way out: the file saved, unless the user chose to go without it ("anyway" waives
    // that alone); then every console's session ends, and HooriDB waits for each to say how, as
    // long as their closing is bounded, waiving only those it said it could not confirm. The
    // consoles, the history and the statement log are saved last, as ending a session may add to
    // them.
    if (unsaved && !quitAnyway) {
      persist();
      return;
    }
    if (exitAt < 0) {
      endSessions();
    }
    if (closing > waived) {
      return;
    }
    if (noticed > exitAt) {
      stay("HooriDB stayed open: a session reported a problem as it closed. See the connections.");
      return;
    }
    if (!keeping.waits() && !statements.waits()) { // what the sessions' ends added
      if (updates.restartWith != null) {
        updates.restartNow(this);
      } else {
        closeAll();
      }
    }
  }

  /**
   * The first step of an Exit past the save: every console's, monitor's and view change's session
   * ends, and Exit stays where they do not all say in time how they closed.
   */
  private void endSessions() {
    exitAt = noticed;
    consoles(null).forEach(ConsoleTab::end);
    monitors(null).forEach(m -> m.end(this));
    views(null).forEach(ViewTab::end); // a change that runs, as a refresh, is cancelled
    catalog.endDefinitions(this);
    dialogs.end(this, null);
    transfers(null).forEach(x -> x.end(this));
    syncs(null).forEach(x -> x.end(this));
    if (dialogs.fileRun != null) {
      dialogs.fileRun.end(this, "HooriDB closed");
    }
    finds(null).forEach(f -> f.end(this));
    types(null).forEach(x -> x.end(this));
    forEachTab(t -> t.endManaged(this));
    agents.endSessions(this);
    int at = ++exits;
    app.after(EXIT_SECONDS, () -> {
      if (exits == at && guard.quitting() && closing > waived) {
        int silent = closing - waived;
        stay(silent + (silent == 1 ? " session" : " sessions")
            + " did not say in time that it closed, so what it finished is not confirmed."
            + " HooriDB stayed open; close it again to quit without waiting for "
            + them(silent == 1));
        waived = closing;
      }
    });
  }

  /** Exit stops, and says why; the next one asks again. */
  void stay(String why) {
    guard.pending = null;
    exitAt = -1;
    exits++;
    tell(why);
  }

  /** The keyring refused a change: the window stays open, so that the user sees why. */
  void keyringFailed() {
    if (guard.quitting()) {
      guard.pending = null;
      tell("HooriDB stayed open, as the system keyring reported a problem.");
    }
  }

  /**
   * Opens the table's rows in a tab, or goes to the tab of its connection and qualified name, in
   * whichever window; a table that became a view of its name, or the reverse, is read anew there.
   */
  void openTable(UUID id, Table table) {
    openTable(id, table, tabs.main().active());
  }

  /**
   * As {@link #openTable(UUID, Table)}, a new tab in the window of these tabs; returns the tabs
   * that hold it.
   */
  TabGroups.Group<Tab> openTable(UUID id, Table table, TabGroups.Group<Tab> into) {
    var open = tables(id).stream()
        .filter(x ->
            x.table.container().equals(table.container()) && x.table.name().equals(table.name()))
        .findFirst();
    if (open.isEmpty()) {
      var tab = TableTab.of(this, id, table);
      tabs.add(into, into.tabs().size(), tab);
      tab.open(this, false);
      return into;
    }
    var tab = open.get();
    var group = tabs.groupOf(tab);
    tabs.select(group, group.tabs().indexOf(tab));
    var window = group.window() != null ? group.window() : app.windows().of(app);
    if (window != null) {
      window.raise();
    }
    if (!tab.table.equals(table)) {
      tab.replace(this, table);
    }
    return group;
  }

  /** The table tabs of every window, of the connection or of all where it is null. */
  List<TableTab> tables(UUID id) {
    var all = new ArrayList<TableTab>();
    for (var group : tabs.groups()) {
      for (var tab : group.tabs()) {
        if (tab instanceof TableTab x && (id == null || x.id.equals(id))) {
          all.add(x);
        }
      }
    }
    return all;
  }

  /**
   * Opens a console on the connection: on the database of the node selected in the tree under it,
   * else on the one its profile names, else on the one it finds by itself.
   */
  void openConsole(UUID id) {
    openConsole(id, tabs.main().active());
  }

  /** As {@link #openConsole(UUID)}, in the window of these tabs. */
  void openConsole(UUID id, TabGroups.Group<Tab> group) {
    var profile = profile(id);
    if (profile == null) {
      return;
    }
    var at = inMain(group) && selected != null && selected.id().equals(id)
        ? CatalogTree.database(selected)
        : null;
    openConsole(id, group, at == null ? database(profile) : at, "");
  }

  /**
   * Opens a console on the connection and database in the window of these tabs, with the given
   * initial text and the caret at its end.
   */
  ConsoleTab openConsole(UUID id, TabGroups.Group<Tab> group, String database, String text) {
    var console = ConsoleTab.of(this, id, database);
    console.take(this);
    console.text = text;
    console.editor.select(text.length(), text.length());
    tabs.add(group, group.tabs().size(), console);
    keeping.persist(keeping.consolesKept);
    return console;
  }

  /**
   * A console of its own for a collection's find, on the connection and database, in the window of
   * these tabs, which explains the find at once.
   */
  void explainInConsole(UUID id, TabGroups.Group<Tab> group, String database, String find) {
    openConsole(id, group, database, find).explain(this);
  }

  /**
   * Sends a table's SQL to an open console on the same connection and database when {@link
   * Settings#openInConsole()} reuses one—preferring a console in {@code group}—or opens a new
   * console in {@code group}.
   */
  void openInConsole(UUID id, TabGroups.Group<Tab> group, String database, String sql) {
    if (settings.openInConsole() == Settings.OpenInConsole.REUSE) {
      var console = findConsole(id, database, group);
      if (console != null) {
        var found = tabs.groupOf(console);
        tabs.select(found, found.tabs().indexOf(console));
        var window = found.window() != null ? found.window() : app.windows().of(app);
        if (window != null) {
          window.raise();
        }
        // At the end after a blank line, closing the statement before it, as one step of Undo.
        int end = console.text.length();
        console.editor.select(end, end);
        var blank = console.text.isBlank() || console.text.endsWith("\n\n");
        console.insert(app, blank ? sql : "\n" + sql);
        return;
      }
    }
    openConsole(id, group, database, sql);
  }

  /**
   * An open console of the connection on the database, one in these tabs first, that is neither a
   * query's nor a definition's; or null.
   */
  private ConsoleTab findConsole(UUID id, String database, TabGroups.Group<Tab> preferred) {
    var groups = new ArrayList<>(tabs.groups());
    groups.remove(preferred);
    groups.addFirst(preferred);
    for (var group : groups) {
      for (var tab : group.tabs()) {
        if (tab instanceof ConsoleTab x
            && x.queryId == null
            && !x.definition // a definition to read, which does not run
            && id.equals(x.id)
            && Objects.equals(x.database, database)) {
          return x;
        }
      }
    }
    return null;
  }

  /**
   * The connection a new console in the window is for: in the main window the one selected in the
   * tree, or that of the node selected, else that of the window's active tab; null for none.
   */
  UUID consoleFor(TabGroups.Group<Tab> group) {
    if (inMain(group)
        && selected != null
        && !(selected instanceof Node.Folder)
        && !(selected instanceof Node.Query)
        && !(selected instanceof Node.Diagram)) {
      return selected.id();
    }
    return connectionOf(group.activeTab());
  }

  /** The connection a tab shows or runs on, null for none. */
  static UUID connectionOf(Tab tab) {
    return switch (tab) {
      case null -> null;
      case TableTab x -> x.id;
      case ConsoleTab x -> x.id;
      case MonitorTab x -> x.id;
      case ViewTab x -> x.id;
      case TransferTab x -> x.id();
      case SyncTab x -> x.id;
      case RoutineTab x -> x.id;
      case FindTab x -> x.id;
      case TypesTab x -> x.id;
      default -> tab.managedConnection();
    };
  }

  /** The "+" of a bar of tabs and Control+T: a console on the connection of its tab in front. */
  private void addConsole(TabGroups.Group<Tab> group) {
    var id = connectionOf(group.activeTab());
    openConsole(id != null ? id : consoleFor(group), group);
  }

  /** What Export to SQL is opened on: a connection's database or schema. */
  record Exported(UUID id, Container container) {}

  /**
   * What Export to SQL of the File menu exports: in the main window the database or schema of the
   * node selected in the tree, else that of the window's table tab; null for none, as for a
   * connection, a server of documents, or one not connected.
   */
  Exported exportFor(TabGroups.Group<Tab> group) {
    Exported found = null;
    // The schema or database that holds the node, however deep under it.
    for (var node = inMain(group) ? selected : null;
        node != null && found == null;
        node = node.parent()) {
      found = switch (node) {
        case Node.OfSchema(var id, var schema) -> new Exported(id, schema);
        case Node.OfDatabase(var id, var database) -> new Exported(id, database);
        default -> null;
      };
    }
    if (found == null && group.activeTab() instanceof TableTab x) {
      found = new Exported(x.id, x.table.container());
    }
    if (found == null || !catalog.connected(found.id())) {
      return null;
    }
    var profile = profile(found.id());
    return profile == null || !profile.provider().sqlServer() ? null : found;
  }

  /**
   * Opens Export to SQL of the connection's database or schema, on a session of its own; not
   * while another dialog is open, nor for a server of documents or one not connected.
   */
  void openExport(UUID id, Container container) {
    var profile = profile(id);
    if (profile == null || dialogs.anyOpen()) {
      return;
    }
    if (!profile.provider().sqlServer()) {
      tell(profile.provider().displayName() + " has no export to SQL");
      return;
    }
    var dialog = ExportDialog.open(this, id, container);
    if (dialog == null) {
      tell("Connect " + name(profile) + " first, to export from it");
      return;
    }
    dialogs.export = dialog;
  }

  /**
   * Export data… of the container's tables, with the table checked alone where one is given;
   * nothing while another dialog is open or the connection is not connected.
   */
  void openDataExport(UUID id, Container container, Table table) {
    if (!dialogs.anyOpen() && catalog.connected(id)) {
      dialogs.dataExport = DataExportDialog.open(this, id, container, table);
    }
  }

  /** Import data… into the table, as {@link #openDataExport} opens its dialog. */
  void openImport(UUID id, Table table) {
    if (!dialogs.anyOpen() && catalog.connected(id)) {
      dialogs.importing = ImportDialog.open(this, id, table);
    }
  }

  /** After an import or a definition change, reload open tabs that hold no pending edits. */
  void reloadTable(UUID id, Table table) {
    for (var tab : tables(id)) {
      if (tab.table.equals(table) && !tab.atStake()) {
        tab.open(this, true);
      }
    }
  }

  /**
   * The tables File, Export data… exports in the window: in the main one those of the node
   * selected in the tree, a table's alone, else the active tab's table; null for none.
   */
  Runnable dataExportFor(TabGroups.Group<Tab> group) {
    if (inMain(group)
        && selected != null
        && CatalogTree.files(this, selected.id())
        && catalog.connected(selected.id())) {
      var id = selected.id();
      switch (selected) {
        case Node.OfTable n -> {
          return () -> openDataExport(id, n.table().container(), n.table());
        }
        case Node.OfColumn n -> {
          return () ->
              openDataExport(id, n.column().table().container(), n.column().table());
        }
        case Node.OfSchema n -> {
          return () -> openDataExport(id, n.schema(), null);
        }
        case Node.OfDatabase n
        when !catalog.schemas(id) -> {
          return () -> openDataExport(id, n.database(), null);
        }
        default -> {
          // Another node exports the active tab's table, as below.
        }
      }
    }
    return group.activeTab() instanceof TableTab x
            && CatalogTree.files(this, x.id)
            && catalog.connected(x.id)
        ? () -> openDataExport(x.id, x.table.container(), x.table)
        : null;
  }

  /** The table File, Import data… imports into, found as {@link #dataExportFor} finds it; or null. */
  Runnable importFor(TabGroups.Group<Tab> group) {
    Table table = null;
    UUID id = null;
    if (inMain(group) && selected != null) {
      id = selected.id();
      table = switch (selected) {
        case Node.OfTable n -> n.table();
        case Node.OfColumn n -> n.column().table();
        default -> null;
      };
    }
    if (table == null && group.activeTab() instanceof TableTab x) {
      id = x.id;
      table = x.table;
    }
    if (table == null
        || table.kind() != Table.Kind.TABLE
        || !CatalogTree.files(this, id)
        || !catalog.connected(id)) {
      return null;
    }
    var into = table;
    var of = id;
    return () -> openImport(of, into);
  }

  boolean canMonitor(UUID id) {
    var profile = profile(id);
    return profile != null
        && (profile.provider().keepsDocuments() || profile.provider().sqlServer());
  }

  /**
   * Opens the server monitor of the connection in the window of these tabs, or goes to the one it
   * has, in whichever window.
   */
  void openMonitor(UUID id, TabGroups.Group<Tab> group) {
    if (!canMonitor(id)) {
      return;
    }
    for (var each : tabs.groups()) {
      for (int i = 0; i < each.tabs().size(); i++) {
        if (each.tabs().get(i) instanceof MonitorTab x && x.id.equals(id)) {
          tabs.select(each, i);
          return;
        }
      }
    }
    var monitor = new MonitorTab(this, id);
    tabs.add(group, group.tabs().size(), monitor);
    monitor.open(this);
  }

  /** What a view's definition is opened on: a connection's view. */
  record Viewed(UUID id, Table view) {}

  /**
   * The view whose definition the File menu opens: in the main window the view selected in the
   * tree, else that of the window's table tab; null for none, as for a table, a server of
   * documents, or one not connected.
   */
  Viewed viewFor(TabGroups.Group<Tab> group) {
    var node = inMain(group) ? selected : null;
    Viewed found = switch (node) {
      case Node.OfTable(var id, var table) -> new Viewed(id, table);
      case null, default ->
        group.activeTab() instanceof TableTab x ? new Viewed(x.id, x.table) : null;
    };
    if (found == null || !found.view().kind().view() || !catalog.connected(found.id())) {
      return null;
    }
    var profile = profile(found.id());
    return profile == null || !profile.provider().sqlServer() ? null : found;
  }

  /** Whether the connection is read-only, which changes no view nor rows. */
  boolean readOnly(UUID id) {
    var profile = profile(id);
    return profile != null && profile.readOnly();
  }

  /** Opens the tab of the view's definition in the main window, or goes to the one it has. */
  void openView(UUID id, Table view) {
    openView(id, view, tabs.main().active(), ViewTab.Then.NOTHING);
  }

  /**
   * As {@link #openView(UUID, Table)}, a new tab in the window of these tabs, which then asks
   * what the tree's menu asked for: a drop or a refresh, once the definition is read.
   */
  void openView(UUID id, Table view, TabGroups.Group<Tab> into, ViewTab.Then then) {
    var profile = profile(id);
    if (profile == null || !profile.provider().sqlServer()) {
      return;
    }
    var shown = showView(id, view);
    if (shown != null) {
      shown.then(this, then);
      return;
    }
    var tab = ViewTab.of(id, view);
    tabs.add(into, into.tabs().size(), tab);
    tab.then(this, then);
    tab.open(this);
  }

  // Selects the view's open tab, raising its window; the tab, or null where none is open.
  private ViewTab showView(UUID id, Table view) {
    for (var each : tabs.groups()) {
      for (int i = 0; i < each.tabs().size(); i++) {
        if (each.tabs().get(i) instanceof ViewTab x && x.id.equals(id) && x.of(view)) {
          tabs.select(each, i);
          raise(each);
          return x;
        }
      }
    }
    return null;
  }

  // Raises the window of the tabs, or the main window where they are in it.
  void raise(TabGroups.Group<Tab> group) {
    var window = group.window() != null ? group.window() : app.windows().of(app);
    if (window != null) {
      window.raise();
    }
  }

  /**
   * Opens the tab of a new view in the connection's schema or database, in the main window; where
   * the provider has schemas and a database is given, in its schema {@code public} or else the
   * first of its own that the tree read.
   */
  void newView(UUID id, Container container) {
    var profile = profile(id);
    if (profile == null || !profile.provider().sqlServer()) {
      return;
    }
    if (profile.readOnly()) {
      tell(name(profile) + " is read-only, and creates no view");
      return;
    }
    Container into = container;
    if (container instanceof Database database
        && profile.provider().supports(Capability.SCHEMAS, ServerVersion.UNKNOWN)) {
      var schemas =
          catalog.schemas(id, database).stream().filter(x -> !x.system()).toList();
      into = schemas.stream()
          .filter(x -> x.name().equals("public"))
          .findFirst()
          .or(() -> schemas.stream().findFirst())
          .map(Container.class::cast)
          .orElse(new Schema(database, "public", false));
    }
    var group = tabs.main().active();
    tabs.add(group, group.tabs().size(), ViewTab.forNew(id, into));
  }

  /** Closes the view's tab, as after its drop. */
  void closeView(ViewTab tab) {
    var group = tabs.groupOf(tab);
    if (group != null) {
      tabs.close(group, group.tabs().indexOf(tab));
    }
  }

  /** The tabs of views of every window, of the connection or of all where it is null. */
  List<ViewTab> views(UUID id) {
    var all = new ArrayList<ViewTab>();
    for (var group : tabs.groups()) {
      for (var tab : group.tabs()) {
        if (tab instanceof ViewTab x && (id == null || x.id.equals(id))) {
          all.add(x);
        }
      }
    }
    return all;
  }

  /** A view tab's title: the view's name, with its schema or database where another has it. */
  String title(ViewTab tab) {
    var title = tab.title();
    var same =
        views(null).stream().filter(x -> x != tab && x.title().equals(title)).toList();
    if (same.isEmpty() || tab.creating) {
      return title;
    }
    return tab.container.name() + "." + title;
  }

  /**
   * Opens Copy tables of the connection's database or schema, or of the connection where the
   * container is null, in the window of these tabs, on sessions of its own; not for a server of
   * documents.
   */
  void openTransfer(UUID id, Container container, TabGroups.Group<Tab> group) {
    var profile = profile(id);
    if (profile == null) {
      return;
    }
    if (!profile.provider().sqlServer()) {
      tell("Copy tables is unavailable for " + profile.provider().displayName());
      return;
    }
    var transfer = new TransferTab(this, id, container);
    tabs.add(group, group.tabs().size(), transfer);
    transfer.open(this);
  }

  /**
   * What Copy tables of the File menu copies from: in the main window the connection, database or
   * schema of the node selected in the tree, else the connection of the window's active tab; null
   * for none, as for a server of documents.
   */
  Copied transferFor(TabGroups.Group<Tab> group) {
    var node = inMain(group) ? selected : null;
    if (node instanceof Node.Problem(var of)) {
      node = of;
    }
    Copied found = switch (node) {
      case Node.Connection(var id) -> new Copied(id, null);
      case Node.OfDatabase(var id, var database) -> new Copied(id, database);
      case Node.OfSchema(var id, var schema) -> new Copied(id, schema);
      case Node.OfTable(var id, var table) -> new Copied(id, table.container());
      case Node.OfColumn(var id, var column) -> new Copied(id, column.table().container());
      case null, default -> {
        var id = consoleFor(group);
        yield id == null ? null : new Copied(id, null);
      }
    };
    var profile = found == null ? null : profile(found.id());
    return profile == null || !profile.provider().sqlServer() ? null : found;
  }

  /** What Copy tables is opened on: a connection, and its database or schema, or null. */
  record Copied(UUID id, Container container) {}

  /** The tabs that copy tables, in every window, from or into the connection, or all for null. */
  List<TransferTab> transfers(UUID id) {
    var all = new ArrayList<TransferTab>();
    for (var group : tabs.groups()) {
      for (var tab : group.tabs()) {
        if (tab instanceof TransferTab x && (id == null || x.on(id))) {
          all.add(x);
        }
      }
    }
    return all;
  }

  /** A copy of tables' title: its source connection's name. */
  String title(TransferTab tab) {
    var profile = profile(tab.id());
    return (profile == null ? "" : name(profile) + ": ") + "Copy tables";
  }

  /**
   * The table of SQL that Compare data compares in the window of these tabs: in the main window the
   * table selected in the tree, else that of the window's active tab; null for none.
   */
  Node.OfTable compareFor(TabGroups.Group<Tab> group) {
    Node.OfTable found = null;
    if (inMain(group) && selected instanceof Node.OfTable t) {
      found = t;
    } else if (group.activeTab() instanceof TableTab x) {
      found = new Node.OfTable(x.id, x.table);
    }
    return found != null && SyncTab.comparable(this, found.id(), found.table()) ? found : null;
  }

  /** Opens Compare data for the table of the connection, as the source, in a new tab there. */
  void openSync(UUID id, Table table, TabGroups.Group<Tab> group) {
    if (!SyncTab.comparable(this, id, table)) {
      return;
    }
    var sync = new SyncTab(this, id, table);
    tabs.add(group, group.tabs().size(), sync);
    tabs.select(group, group.tabs().indexOf(sync));
  }

  /** The comparisons of every window that use the connection, or all where it is null. */
  List<SyncTab> syncs(UUID id) {
    var all = new ArrayList<SyncTab>();
    for (var group : tabs.groups()) {
      for (var tab : group.tabs()) {
        if (tab instanceof SyncTab x && (id == null || x.uses(id))) {
          all.add(x);
        }
      }
    }
    return all;
  }

  /**
   * Run SQL file for the connection, on the database or, where it is empty, on the one it connects
   * to; a run under way shows instead. Not while another dialog is open.
   */
  void openFileRun(UUID id, String database) {
    if (dialogs.fileRun != null) {
      dialogs.fileRun.hidden = false;
      return;
    }
    if (!canRunFile(id)) {
      return;
    }
    dialogs.fileRun = FileRunDialog.open(this, id, database);
  }

  /** Whether Run SQL file can open for the connection: one of SQL that is connected. */
  boolean canRunFile(UUID id) {
    var profile = id == null ? null : profile(id);
    if (dialogs.fileRun != null) {
      return !dialogs.anyOpen() || dialogs.fileRun.shown();
    }
    return profile != null
        && !profile.provider().keepsDocuments()
        && catalog.connected(id)
        && !dialogs.anyOpen();
  }

  /**
   * Opens the routine's source in a tab, or goes to the tab that shows it, in whichever window;
   * returns the tab.
   */
  RoutineTab openRoutine(UUID id, Routine routine) {
    for (var tab : routines(id)) {
      if (tab.shows(id, routine)) {
        var group = tabs.groupOf(tab);
        tabs.select(group, group.tabs().indexOf(tab));
        var window = group.window() != null ? group.window() : app.windows().of(app);
        if (window != null) {
          window.raise();
        }
        return tab;
      }
    }
    var tab = RoutineTab.of(id, routine);
    var group = tabs.main().active();
    tabs.add(group, group.tabs().size(), tab);
    tab.read(this);
    return tab;
  }

  /** Opens a tab for a new routine of the kind in the container, from its server's template. */
  void newRoutine(UUID id, Container container, Routine.Kind kind) {
    var profile = profile(id);
    if (profile == null || !profile.provider().sqlServer()) {
      return;
    }
    var tab = RoutineTab.create(id, container, kind, profile.provider());
    var group = tabs.main().active();
    tabs.add(group, group.tabs().size(), tab);
  }

  /** Run…: the routine's tab, with the form of its values. */
  void runRoutine(UUID id, Routine routine) {
    openRoutine(id, routine).askRun(this);
  }

  /** Drop…: the routine's tab, with the question before its drop. */
  void dropRoutine(UUID id, Routine routine) {
    openRoutine(id, routine).askDrop(this);
  }

  /**
   * A console of its own for a routine's call, on the connection and database, in the window of
   * these tabs, which runs the call's statements with their values bound at once.
   */
  void openCall(UUID id, TabGroups.Group<Tab> group, String database, List<Call> calls) {
    var console = ConsoleTab.of(this, id, database);
    var text = new StringBuilder();
    for (var call : calls) {
      text.append(call.sql()).append(";\n");
      if (!call.values().isEmpty()) {
        console.bound.put(call.sql(), call.values());
      }
    }
    console.text = text.toString();
    console.editor.select(console.text.length(), console.text.length());
    var into = group != null ? group : tabs.main().active();
    tabs.add(into, into.tabs().size(), console);
    keeping.persist(keeping.consolesKept);
    console.runAll(this);
  }

  /** The routine tabs of every window, of the connection or of all where it is null. */
  List<RoutineTab> routines(UUID id) {
    var all = new ArrayList<RoutineTab>();
    for (var group : tabs.groups()) {
      for (var tab : group.tabs()) {
        if (tab instanceof RoutineTab x && (id == null || x.id.equals(id))) {
          all.add(x);
        }
      }
    }
    return all;
  }

  /**
   * Opens a search of the schema or database of the connection in the window of these tabs, or
   * goes to the one it has, in whichever window.
   */
  void openFind(UUID id, Container scope, TabGroups.Group<Tab> group) {
    openFind(id, scope, group, null);
  }

  /**
   * As {@link #openFind(UUID, Container, TabGroups.Group)}, and with a text a search of its objects
   * for it at once; null for none. The tab it has takes the text too, but not while it searches.
   */
  FindTab openFind(UUID id, Container scope, TabGroups.Group<Tab> group, String text) {
    if (profile(id) == null) {
      return null;
    }
    for (var each : tabs.groups()) {
      for (int i = 0; i < each.tabs().size(); i++) {
        if (each.tabs().get(i) instanceof FindTab x && x.id.equals(id) && x.scope.equals(scope)) {
          tabs.select(each, i);
          if (text != null) {
            x.findObjects(this, text);
          }
          return x;
        }
      }
    }
    var find = new FindTab(this, id, scope, text == null ? "" : text);
    tabs.add(group, group.tabs().size(), find);
    if (text != null) {
      find.findObjects(this, text);
    }
    return find;
  }

  /**
   * Opens the TypeScript types of the schema or database of the connection, or of its table or
   * view, in the window of these tabs, or goes to the tab it has, in whichever window; of a server
   * of documents, of a database's collections or of one of them.
   */
  void openTypes(UUID id, Container container, Optional<Table> table, TabGroups.Group<Tab> group) {
    if (profile(id) == null) {
      return;
    }
    for (var each : tabs.groups()) {
      for (int i = 0; i < each.tabs().size(); i++) {
        if (each.tabs().get(i) instanceof TypesTab x && x.of(id, container, table)) {
          tabs.select(each, i);
          raise(each);
          return;
        }
      }
    }
    var tab = new TypesTab(this, id, container, table);
    tabs.add(group, group.tabs().size(), tab);
    tab.read(this);
  }

  /** The generated types of every window, of the connection or of all where it is null. */
  List<TypesTab> types(UUID id) {
    var all = new ArrayList<TypesTab>();
    for (var group : tabs.groups()) {
      for (var tab : group.tabs()) {
        if (tab instanceof TypesTab x && (id == null || x.id.equals(id))) {
          all.add(x);
        }
      }
    }
    return all;
  }

  /** What TypeScript types are generated of: a schema, or a database without schemas, or a table. */
  record Typed(UUID id, Container container, Optional<Table> table) {}

  /**
   * What the types are generated of from the window of these tabs: in the main window the table or
   * view, or the schema, or the database where the server has no schemas, selected in the tree, or
   * that holds what is; else the table of the window's active tab; null for none or where the
   * connection is not connected.
   */
  Typed typesFor(TabGroups.Group<Tab> group) {
    Typed found = null;
    for (var node = inMain(group) ? selected : null;
        node != null && found == null;
        node = node.parent()) {
      found = switch (node) {
        case Node.OfTable(var id, var table) ->
          new Typed(id, table.container(), Optional.of(table));
        case Node.OfSchema(var id, var schema) -> new Typed(id, schema, Optional.empty());
        case Node.OfDatabase(var id, var database)
        when !catalog.schemas(id) -> new Typed(id, database, Optional.empty());
        default -> null;
      };
    }
    if (found == null && group.activeTab() instanceof TableTab x) {
      found = new Typed(x.id, x.table.container(), Optional.of(x.table));
    }
    if (found == null || !catalog.connected(found.id())) {
      return null;
    }
    return profile(found.id()) == null ? null : found;
  }

  /** The searches of every window, of the connection or of all where it is null. */
  List<FindTab> finds(UUID id) {
    var all = new ArrayList<FindTab>();
    for (var group : tabs.groups()) {
      for (var tab : group.tabs()) {
        if (tab instanceof FindTab x && (id == null || x.id.equals(id))) {
          all.add(x);
        }
      }
    }
    return all;
  }

  /** A schema or database of a connection to search. */
  record FindScope(UUID id, Container scope) {}

  /**
   * What Find searches from the window of these tabs: in the main window the schema or database of
   * the node selected in the tree, or the database of the connection selected, else that of the
   * window's active tab; empty for none. What is not a table's or Find's own is of a connected
   * connection alone.
   */
  Optional<FindScope> findScope(TabGroups.Group<Tab> group) {
    if (inMain(group) && selected != null) {
      var scope = switch (selected) {
        case Node.OfSchema n -> n.schema();
        case Node.OfDatabase n -> n.database();
        case Node.OfTable n -> n.table().container();
        case Node.OfColumn n -> n.column().table().container();
        case Node.ForeignKeys n -> n.table().container();
        case Node.KeyGroup n -> n.table().container();
        case Node.OfKey n -> n.table().container();
        case Node.Indexes n -> n.table().container();
        case Node.OfIndex n -> n.table().container();
        case Node.OfRoutines n -> n.container();
        case Node.OfRoutine n -> n.routine().container();
        case Node.Connection(var connection) -> {
          var found = findScope(connection, ownDatabase(connection), "");
          yield found == null ? null : found.scope();
        }
        default -> null;
      };
      if (scope != null) {
        return Optional.of(new FindScope(selected.id(), scope));
      }
    }
    return Optional.ofNullable(
        switch (group.activeTab()) {
          case TableTab x -> new FindScope(x.id, x.table.container());
          case FindTab x -> new FindScope(x.id, x.scope);
          case ConsoleTab x when x.id != null -> findScope(x.id, x.database, "");
          case ViewTab x -> findScope(x.id, x.container);
          case RoutineTab x -> findScope(x.id, x.container);
          case SyncTab x -> findScope(x.id, x.table.container());
          case TransferTab x -> findScope(x.source);
          case TypesTab x -> findScope(x.id, x.container);
          case MonitorTab x -> findScope(x.id, ownDatabase(x.id), "");
          case null, default -> null;
        });
  }

  /** The database, or else the connection's own, and the schema a copy's source took. */
  private FindScope findScope(TransferTab.End source) {
    if (source.id == null) {
      return null;
    }
    var database = source.database.isEmpty() ? ownDatabase(source.id) : source.database;
    return findScope(source.id, database, source.schema);
  }

  /** The scope of a connected connection; null where it is not connected. */
  private FindScope findScope(UUID id, Container scope) {
    return scope != null && catalog.connected(id) ? new FindScope(id, scope) : null;
  }

  /**
   * The database, or its schema where one is named, of a connected connection, as the tree read
   * it where it did; null where it is not connected or no database is named.
   */
  private FindScope findScope(UUID id, String database, String schema) {
    if (database == null || database.isBlank() || !catalog.connected(id)) {
      return null;
    }
    var of = catalog.databasesRead(id).stream()
        .filter(d -> d.name().equals(database))
        .findFirst()
        .orElse(new Database(database, false));
    if (schema.isEmpty()) {
      return new FindScope(id, of);
    }
    return new FindScope(
        id,
        catalog.schemas(id, of).stream()
            .filter(x -> x.name().equals(schema))
            .findFirst()
            .orElse(new Schema(of, schema, false)));
  }

  /**
   * The database a connection works in: the one its profile names, else the one it connected to
   * where it reads one alone; empty for none.
   */
  String ownDatabase(UUID id) {
    var profile = profile(id);
    if (profile == null) {
      return "";
    }
    if (!profile.database().isBlank()) {
      return profile.database();
    }
    var live = catalog.lives.get(id);
    return live != null && live.phase instanceof Live.Connected c && c.database() != null
        ? c.database()
        : "";
  }

  /**
   * Opens a console on the database with a definition to read, the part from {@code start} up to
   * {@code end} selected and the caret there, in a new tab of the window of these tabs; its text
   * cannot be edited or run, and it is not kept.
   */
  void openDefinition(
      UUID id, String database, String text, int start, int end, TabGroups.Group<Tab> into) {
    if (profile(id) == null) {
      return;
    }
    // Nothing of it runs: Auto, whatever mode new consoles start in.
    var console = new ConsoleTab(id, database, ConsoleTab.Mode.AUTO);
    console.text = text;
    console.definition = true;
    console.editor.readOnly(true).select(start, end);
    tabs.add(into, into.tabs().size(), console);
  }

  /**
   * Opens the table's rows filtered by the WHERE, or of a collection the Filter, in a new tab of
   * the window of these tabs, or in its tab where one is open, in whichever window; the clause goes
   * through the tab's own filter, which asks about pending edits first and keeps its ORDER BY or
   * Sort.
   */
  void openWhere(UUID id, Table table, String where, TabGroups.Group<Tab> into) {
    var open = tables(id).stream()
        .filter(x ->
            x.table.container().equals(table.container()) && x.table.name().equals(table.name()))
        .findFirst();
    var group = into;
    TableTab tab;
    if (open.isEmpty()) { // opened here filtered, never read without the filter first
      tab = TableTab.of(this, id, table);
      tabs.add(group, group.tabs().size(), tab);
    } else {
      tab = open.get();
      group = tabs.groupOf(tab);
      tabs.select(group, group.tabs().indexOf(tab));
      var window = group.window() != null ? group.window() : app.windows().of(app);
      if (window != null) {
        window.raise();
      }
    }
    Frame.focusContent(this, group);
    tab.applyWhere(this, where);
  }

  /** The server monitors of every window, of the connection or of all where it is null. */
  List<MonitorTab> monitors(UUID id) {
    var all = new ArrayList<MonitorTab>();
    for (var group : tabs.groups()) {
      for (var tab : group.tabs()) {
        if (tab instanceof MonitorTab x && (id == null || x.id.equals(id))) {
          all.add(x);
        }
      }
    }
    return all;
  }

  /** Whether the tabs are of the main window, whose tree's selection its menus act on. */
  boolean inMain(TabGroups.Group<Tab> group) {
    return group != null && group.frame() == tabs.main();
  }

  /** The command palette of the window of these tabs. */
  CommandPalette.State palette(TabGroups.Group<Tab> group) {
    return palettes.computeIfAbsent(group.frame(), f -> new Palette()).state;
  }

  /** Ends with the palette of the window: what it began reading, stopped by this. */
  void readForPalette(TabGroups.Group<Tab> group, Runnable stop) {
    palettes.computeIfAbsent(group.frame(), f -> new Palette()).reads.add(stop);
  }

  /** Forgets what the window of these tabs kept, which has closed, and stops what it read. */
  private void closed(TabGroups.Frame<Tab> frame) {
    var palette = palettes.remove(frame);
    if (palette != null) {
      palette.stop();
    }
    catalog.closed(frame);
  }

  /** Closes the active tab of the window, as its cross does: a console asks first. */
  void closeTab(TabGroups.Group<Tab> group) {
    if (group.activeTab() != null) {
      closeTab(group, group.active());
    }
  }

  /** Goes to the next tab of the window, or with -1 to the one before, around at the ends. */
  void nextTab(TabGroups.Group<Tab> group, int step) {
    int n = group.tabs().size();
    if (n > 1) {
      tabs.select(group, Math.floorMod(group.active() + step, n));
    }
  }

  /** The user closes a tab, by its cross or Control+W: a console or edited table asks first. */
  private void closeTab(TabGroups.Group<Tab> group, int index) {
    var tab = group.tabs().get(index);
    if (tab instanceof Guard.Guarded x
        && guard.asks(
            this,
            new Guard.Act("close", x),
            x instanceof ConsoleTab ? "the console closes" : "the tab closes",
            List.of(x),
            () -> closeTab(tab))) {
      return;
    }
    tabs.close(group, index);
  }

  private void closeTab(Tab tab) {
    var group = tabs.groupOf(tab);
    if (group != null) {
      closeTab(group, group.tabs().indexOf(tab));
    }
  }

  /**
   * What ending the connection's sessions would lose, of the connection or all: as {@link
   * #guarded}, without the routines' edits, which stay in their tabs.
   */
  List<Guard.Guarded> sessions(UUID id) {
    return guarded(id).stream().filter(g -> !(g instanceof RoutineTab)).toList();
  }

  /**
   * What may hold uncommitted work, of the connection or all: consoles, tables, routines and views
   * with edits not saved, copies of tables that run, and a file that runs in one transaction.
   */
  List<Guard.Guarded> guarded(UUID id) {
    var all = new ArrayList<Guard.Guarded>();
    for (var group : tabs.groups()) {
      for (var tab : group.tabs()) {
        if (tab instanceof Guard.Guarded g && (id == null || g.on(id))) {
          all.add(g);
        }
      }
    }
    var run = dialogs.fileRun;
    if (run != null && (id == null || id.equals(run.connectionId()))) {
      all.add(run);
    }
    if (id == null || agents.on(id)) {
      all.add(agents);
    }
    return all;
  }

  /** The consoles of every window, of the connection or of all where it is null. */
  List<ConsoleTab> consoles(UUID id) {
    var all = new ArrayList<ConsoleTab>();
    for (var group : tabs.groups()) {
      for (var tab : group.tabs()) {
        if (tab instanceof ConsoleTab x && (id == null || id.equals(x.id))) {
          all.add(x);
        }
      }
    }
    return all;
  }

  // The database the server opens where none is given.
  static String database(ConnectionProfile p) {
    var database = p.database();
    return switch (p.provider().traits()) {
      case Dialect d ->
        database.isBlank() && d.connecting().defaultDatabaseIsUser() ? p.user() : database;
      // A server of documents takes any name it is given, also one of spaces alone.
      case DocumentDialect d -> database.isEmpty() ? d.defaultDatabase() : database;
    };
  }

  /** Closes the tabs of the connection, in every window; query tabs detach their target. */
  private void closeTabs(UUID id) {
    var all = new ArrayList<Tab>(tables(id));
    for (var console : consoles(id)) {
      if (console.queryId == null) {
        all.add(console);
      } else {
        console.detachTarget(this);
      }
    }
    all.addAll(monitors(id));
    all.addAll(views(id));
    all.addAll(transfers(id));
    all.addAll(comparisons(id));
    all.addAll(routines(id));
    all.addAll(finds(id));
    all.addAll(types(id));
    forEachTab(t -> {
      if (id.equals(t.managedConnection()) && t.diagramId() == null) {
        all.add(t);
      }
    });
    close(all);
  }

  /**
   * The comparisons of the connection's tables, to close; those that compare a table with one of
   * them forget it now.
   */
  private List<SyncTab> comparisons(UUID id) {
    var sources = new ArrayList<SyncTab>();
    for (var sync : syncs(id)) {
      if (sync.id.equals(id)) {
        sources.add(sync);
      } else {
        sync.forget(this, id);
      }
    }
    return sources;
  }

  /** Closes these tabs, in whichever window each is. */
  private void close(List<? extends Tab> all) {
    for (var tab : all) {
      var group = tabs.groupOf(tab);
      tabs.close(group, group.tabs().indexOf(tab));
    }
  }

  /**
   * The connection ended: what its tabs asked of it ends too, and what they read stays; its export
   * closes with its session.
   */
  void ended(UUID id) {
    tables(id).forEach(TableTab::stop);
    monitors(id).forEach(m -> m.end(this));
    views(id).forEach(ViewTab::end);
    dialogs.end(this, id);
    transfers(id).forEach(x -> x.ended(this, id));
    syncs(id).forEach(x -> x.end(this));
    if (dialogs.fileRun != null && dialogs.fileRun.id.equals(id)) {
      dialogs.fileRun.end(this, "its connection ended");
    }
    finds(id).forEach(f -> f.end(this));
    types(id).forEach(x -> x.end(this));
    forEachTab(t -> {
      if (id.equals(t.managedConnection())) {
        t.endManaged(this);
      }
    });
    if (dialogs.export != null && dialogs.export.id.equals(id)) {
      dialogs.export.close(this);
    }
  }

  /** The connection could not be connected: its consoles that waited for it say so. */
  void unconnected(UUID id) {
    consoles(id).forEach(ConsoleTab::unconnected);
    agents.unconnected(this, id);
  }

  /** The connection connected anew: its tabs read again what they showed, its consoles run. */
  void connected(UUID id) {
    agents.connected(this, id);
    for (var tab : tables(id)) {
      if (tab.atStake()) {
        tab.reconnected(this);
      } else {
        tab.open(this, true);
      }
    }
    for (var console : consoles(id)) {
      console.connected(this);
    }
    for (var monitor : monitors(id)) {
      monitor.connected(this);
    }
    for (var view : views(id)) {
      view.connected(this);
    }
    for (var transfer : transfers(id)) {
      transfer.connected(this, id);
    }
    for (var routine : routines(id)) {
      routine.connected(this);
    }
    for (var typed : types(id)) {
      typed.read(this);
    }
    forEachTab(t -> t.connectedManaged(this, id));
  }

  /**
   * A tab's title: the table's name, with as much of where it lives as tells it apart from the
   * other open tables of the same name.
   */
  String title(TableTab tab) {
    var others = tables(null).stream()
        .filter(x -> x != tab && x.table.name().equals(tab.table.name()))
        .toList();
    if (others.isEmpty()) {
      return tab.table.name();
    }
    if (others.stream().noneMatch(x -> x.path().equals(tab.path()))) {
      return tab.path();
    }
    var profile = profile(tab.id);
    return (profile == null ? "" : name(profile) + ": ") + tab.path();
  }

  /** A comparison's title: its source table's name. */
  String title(SyncTab tab) {
    return "Compare " + tab.table.name();
  }

  /**
   * A routine tab's title: its routine's name and types, with its schema or database where another
   * routine tab has the same.
   */
  String title(RoutineTab tab) {
    var same = routines(null).stream()
        .filter(x -> x != tab && x.name().equals(tab.name()))
        .toList();
    return same.isEmpty() ? tab.name() : tab.path() + "." + tab.name();
  }

  /** A search's title: its connection's name and the schema or database it searches. */
  String title(FindTab tab) {
    var profile = profile(tab.id);
    return (profile == null ? "" : name(profile) + ": ") + "Find in " + tab.place();
  }

  /** The title of generated types: its connection's name and what it declares. */
  String title(TypesTab tab) {
    var profile = profile(tab.id);
    return (profile == null ? "" : name(profile) + ": ") + "Types of " + tab.place();
  }

  /** A server monitor's title: its connection's name. */
  String title(MonitorTab tab) {
    var profile = profile(tab.id);
    return (profile == null ? "" : name(profile) + ": ") + "Server monitor";
  }

  /**
   * A console's title: a workspace query's name, else its connection and its database, numbered
   * where another console has the same.
   */
  String title(ConsoleTab tab) {
    if (tab.queryId != null) {
      var query = query(tab.queryId);
      return query != null ? query.name() : "";
    }
    var profile = profile(tab.id);
    var title = (profile == null ? "" : name(profile))
        + (tab.database.isEmpty() ? "" : ": " + tab.database);
    var same = new ArrayList<>(consoles(null).stream()
        .filter(x ->
            x.queryId == null && Objects.equals(x.id, tab.id) && x.database.equals(tab.database))
        .toList());
    // A tab whose window opens is in no group until it has opened, and then in the last.
    if (!same.contains(tab)) {
      same.add(tab);
    }
    return same.size() < 2 ? title : title + " (" + (same.indexOf(tab) + 1) + ")";
  }

  /**
   * Opens the window of a tab torn off or moved to a new window: its title bar, its tabs and their
   * status lines, over the same state.
   */
  Windows.Handle openWindow(TabGroups.Frame<Tab> frame, Window.Options options) {
    App<State> window = HooriDb.provide(new App<>(this, s -> Frame.window(s, frame.active())));
    window.textRendering(app.textRendering());
    var handle = app.windows()
        .open(
            Frame.title(this, frame.active().activeTab()),
            900,
            600,
            options.frameless().minimumSize(480, 320).icon(HooriDb.ICON),
            window);
    // Not at exit, the last window's close, which ends everything anyway.
    handle.onClosed(() -> closed(frame));
    return handle;
  }

  /**
   * Who uses the version of the driver, by name: every connection from the moment its attempt to
   * connect decided on the version until it ended, and a load of it under way. Each kind of
   * connection that holds a driver answers here: the tree's, and each console's own from when it
   * is opened, which may outlive the tree's, until it is closed.
   */
  List<String> users(Driver driver, String version) {
    var named = new LinkedHashSet<>(catalog.users(this, driver, version));
    for (var console : consoles(null)) {
      var profile = profile(console.id);
      if (console.driver != null
          && profile != null
          && Driver.of(profile.provider()).equals(driver)
          && version.equals(drivers.version(console.driver))) {
        named.add(name(profile));
      }
    }
    var users = new ArrayList<>(named);
    if (users.isEmpty() && drivers.loading(driver, version)) {
      users.add("a connection being opened");
    }
    return users;
  }

  /**
   * Claims the version for a delete, which no one may use or begin to use until {@code
   * drivers.deleting(driver, version, false)}; false while someone uses it.
   */
  boolean claimForDelete(Driver driver, String version) {
    if (!users(driver, version).isEmpty()) {
      return false;
    }
    drivers.deleting(driver, version, true);
    return true;
  }

  /** The color of the connection, null for none or for a connection that is gone. */
  Color color(UUID id) {
    var profile = profile(id);
    return profile == null ? null : profile.color();
  }

  // The one place that sets the workspace, and with it the connections shown.
  private void change(Workspace changed) {
    workspace = changed;
    profiles = changed.connections();
    var foldersById = new HashMap<UUID, Workspace.Folder>();
    var queriesById = new HashMap<UUID, Workspace.Query>();
    var diagramsById = new HashMap<UUID, Workspace.Diagram>();
    index(changed.entries(), foldersById, queriesById, diagramsById);
    folders = foldersById;
    queries = queriesById;
    diagrams = diagramsById;
  }

  private static void index(
      List<Workspace.Entry> entries,
      Map<UUID, Workspace.Folder> foldersById,
      Map<UUID, Workspace.Query> queriesById,
      Map<UUID, Workspace.Diagram> diagramsById) {
    for (var entry : entries) {
      switch (entry) {
        case Workspace.Folder f -> {
          foldersById.put(f.id(), f);
          index(f.entries(), foldersById, queriesById, diagramsById);
        }
        case Workspace.Query q -> queriesById.put(q.id(), q);
        case Workspace.Diagram d -> diagramsById.put(d.id(), d);
        case ConnectionProfile _ -> {
          // a connection is found by its own list, profiles
        }
      }
    }
  }

  ConnectionProfile profile(UUID id) {
    int at = indexOf(id);
    return at < 0 ? null : profiles.get(at);
  }

  private int indexOf(UUID id) {
    for (int i = 0; i < profiles.size(); i++) {
      if (profiles.get(i).id().equals(id)) {
        return i;
      }
    }
    return -1;
  }

  /** What a connection is called in the list: its name, or its host while it has none. */
  static String name(ConnectionProfile profile) {
    return profile.name().isBlank() ? profile.host() : profile.name();
  }

  static String messageOf(Exception e) {
    return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
  }

  /**
   * Replaces the user's settings, re-resolving what derives from them and saving the file a moment
   * later; an equal value does nothing.
   */
  void choose(Settings next) {
    if (agents.guardSettings(this, settings, next)) {
      return;
    }
    if (applySettings(next)) {
      keeping.settingsChanged();
    }
  }

  /**
   * Applies loaded settings without saving; an equal value does nothing, so loading the defaults
   * leaves any {@link #theme} or {@link #zone} a test set directly.
   */
  boolean applySettings(Settings next) {
    if (Objects.requireNonNull(next, "settings").equals(settings)) {
      return false;
    }
    var was = settings;
    settings = next;
    if (next.look() != was.look()
        || next.preset() != was.preset()
        || next.accent() != was.accent()
        || next.density() != was.density()) {
      theme = Keeping.theme(next, appearance);
    }
    if (!Objects.equals(next.timeZone(), was.timeZone())) {
      zone = next.timeZone() != null ? next.timeZone() : ZoneId.systemDefault();
    }
    if (!was.checkForUpdates() && next.checkForUpdates()) {
      updates.turnedOn(this);
    }
    if (next.mcpServer() != was.mcpServer()
        || !Objects.equals(next.mcpPort(), was.mcpPort())
        || next.mcpAllInterfaces() != was.mcpAllInterfaces()) {
      agents.settingsChanged(this, was, next);
    }
    return true;
  }

  AppShell.Decoration decoration() {
    return Keeping.decoration(settings);
  }

  /** The operating system's appearance changed: re-resolves the theme where it follows it. */
  void systemChanged(SystemAppearance next) {
    var now = next == null ? new SystemAppearance(SystemAppearance.Scheme.UNKNOWN, 0, false) : next;
    if (now.equals(appearance)) {
      return;
    }
    var was = appearance;
    appearance = now;
    if (settings.look() == Settings.Look.SYSTEM && now.scheme() != was.scheme()) {
      theme = Keeping.theme(settings, appearance);
    }
  }

  /** Opens the sidebar's panel, or closes the sidebar for -1, as the rail does. */
  void showPanel(int shown) {
    if (shown < 0 && panel >= 0) {
      closedPanel = panel;
    }
    panel = shown;
  }

  /**
   * Moves the sidebar divider and keeps its width; collapsing it closes the sidebar, and bringing
   * it back opens the panel it last showed.
   */
  void moveSidebar(Split.Position position) {
    if (position.isCollapsed() != (panel < 0)) {
      showPanel(position.isCollapsed() ? -1 : closedPanel);
    }
    var width = position.restore();
    if (width.equals(sidebar)) {
      return;
    }
    sidebar = width;
    keeping.sidebar(width);
  }

  /** Shows a temporary neutral toast notification. */
  void tell(String text) {
    toasts.show(text);
  }

  /** Shows a temporary toast notification styled by {@code kind}. */
  void tell(Callout.Kind kind, String text) {
    toasts.show(kind, text);
  }

  /** Shows a structured toast notification with title, body, icon/mark, or actions. */
  void tell(Callout.Kind kind, String title, Toasts.Options options) {
    toasts.show(kind, title, options);
  }

  /** File, Exit: as the window's close button. */
  void quit() {
    requestClose();
  }

  void closeAll() {
    if (dialogs.dialog != null) {
      dialogs.dialog.close(this); // and what it reads, its driver's dialog's too
    }
    tables(null).forEach(TableTab::close);
    consoles(null).forEach(ConsoleTab::close);
    monitors(null).forEach(MonitorTab::close);
    views(null).forEach(ViewTab::close);
    dialogs.end(this, null);
    transfers(null).forEach(TransferTab::close);
    syncs(null).forEach(SyncTab::close);
    routines(null).forEach(RoutineTab::close);
    if (dialogs.fileRun != null) {
      dialogs.fileRun.closeAll(this);
    }
    finds(null).forEach(FindTab::close);
    types(null).forEach(TypesTab::close);
    forEachTab(t -> {
      if (t.managedConnection() != null) {
        t.close();
      }
    });
    if (dialogs.export != null) {
      dialogs.export.close(this);
    }
    agents.stop(this);
    catalog.closeAll(this); // nothing waits for a server
    for (Windows.Handle window : app.windows().all()) {
      window.close();
    }
  }
}
