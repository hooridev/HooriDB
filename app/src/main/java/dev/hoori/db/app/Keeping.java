package dev.hoori.db.app;

import com.rethinkj.ui.Colors;
import com.rethinkj.ui.Side;
import com.rethinkj.ui.Work;
import com.rethinkj.ui.kit.Callout;
import com.rethinkj.ui.kit.Split;
import com.rethinkj.ui.kit.TabGroups;
import com.rethinkj.ui.kit.Theme;
import com.rethinkj.ui.kit.Toasts;
import com.rethinkj.ui.window.SystemAppearance;
import com.rethinkj.ui.window.Window;
import dev.hoori.db.core.connection.ConsoleStore;
import dev.hoori.db.core.connection.HistoryEntry;
import dev.hoori.db.core.connection.HistoryStore;
import dev.hoori.db.core.connection.Settings;
import dev.hoori.db.core.connection.SettingsStore;
import dev.hoori.db.core.connection.StoredConsole;
import dev.hoori.db.core.connection.UiState;
import dev.hoori.db.core.connection.UiStateStore;
import dev.hoori.db.core.connection.Workspace;
import dev.hoori.db.core.connection.WorkspaceStore;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;

/**
 * The files kept beside the workspace, a part of the state: the consoles, the history, the
 * settings and how each connection's types are generated, each a {@link Kept}, read at the start
 * and saved as they change; the remembered layout
 * ({@link UiStateStore}), read before the first frame and saved silently; and what Exit waits for
 * of them and of the update settings. Only the app's thread uses it.
 */
final class Keeping {

  // How long after the last edit of a console or a setting it is saved.
  static final double EDIT_SECONDS = 1;

  /** What a window's start reads before the first frame: settings (or its error) and UI state. */
  record Start(SettingsStore.Loaded settings, Exception settingsError) {}

  private final State s;
  private final ConsoleStore consoleStore;
  private final HistoryStore historyStore;
  private final SettingsStore settingsStore;
  private final UiStateStore uiStateStore;
  final Kept consolesKept;
  final Kept historyKept;
  final Kept settingsKept;
  private boolean preloaded; // the settings were already read before the first frame
  // Until the file is read no setting changes, so that none replaces the file's others.
  boolean settingsLoading = true;
  // The statements run from consoles, of every connection, the oldest first.
  List<HistoryEntry> history = List.of();
  // Connections deleted: what is loaded of their history and consoles after that goes too.
  private final Set<UUID> forgotten = new HashSet<>();
  // The consoles loaded and not yet restored, which waits for the profiles; null before and after.
  private List<StoredConsole> restoring;
  // While they are restored, the groups made for them by their index in the file, and the last.
  private Map<Integer, TabGroups.Group<Tab>> restoredGroups;
  private TabGroups.Group<Tab> lastRestored;
  // The tabs as last restored or saved, by which Exit finds tabs moved, as into another group.
  private List<StoredConsole> keptLast;
  // The consoles kept of connections not known, saved along with the others and not shown.
  private List<StoredConsole> unseen = List.of();
  // The queries whose tabs were closed before the kept ones were restored, which stay closed.
  private Set<UUID> closedEarly = new HashSet<>();
  private UiState uiState;
  private boolean uiStateUnsaved;
  private Work uiStateSaving;
  private boolean uiStateSaveAgain;
  private boolean uiStateExitFailed; // a failed save during Exit is not retried
  private int uiStateChanges;

  /**
   * @param folder where the workspace is kept
   * @param s the state, whose consoles and settings it saves
   */
  Keeping(Path folder, State s) {
    this.s = s;
    this.consoleStore = new ConsoleStore(folder);
    this.historyStore = new HistoryStore(folder);
    this.settingsStore = new SettingsStore(folder);
    this.uiStateStore = new UiStateStore(folder);
    this.uiState = uiStateStore.load();
    consolesKept = new Kept("consoles", () -> {
      keptLast = kept();
      return Kept.writing(keptLast, consoleStore::save);
    });
    historyKept = new Kept("history", () -> Kept.writing(history, historyStore::save));
    settingsKept = new Kept("settings", () -> Kept.writing(s.settings, settingsStore::save));
  }

  /**
   * The tabs kept: those of the main window's groups in their order, top left first, each with the
   * group it is in, then those of the other windows, which come back in the first group.
   */
  private List<StoredConsole> kept() {
    var main = s.tabs.main().groups();
    var groups = new ArrayList<>(main);
    s.tabs.groups().stream().filter(g -> !main.contains(g)).forEach(groups::add);
    var list = new ArrayList<StoredConsole>();
    for (int at = 0; at < groups.size(); at++) {
      int group = at < main.size() ? at : 0;
      for (var tab : groups.get(at).tabs()) {
        // A routine's call with values bound to its ? is not kept: it would run without them; nor
        // is a definition shown read-only; unsaved diagrams are not kept either.
        if (tab instanceof ConsoleTab x && x.bound.isEmpty() && !x.definition) {
          list.add(x.stored().inGroup(group));
        } else if (tab.diagramId() != null) {
          list.add(StoredConsole.ofDiagram(tab.diagramId()).inGroup(group));
        }
      }
    }
    list.addAll(unseen);
    return list;
  }

  /**
   * Starts reading {@code settings.json} on a thread of its own, so that a window's start overlaps
   * it with the GPU's.
   */
  static FutureTask<Start> startReading(Path folder) {
    var task = new FutureTask<>(() -> readStart(folder));
    Thread.ofPlatform().daemon(true).name("hooridb-settings").start(task);
    return task;
  }

  private static Start readStart(Path folder) {
    try {
      return new Start(new SettingsStore(folder).load(), null);
    } catch (Exception e) {
      return new Start(null, e);
    }
  }

  /** Takes what {@link #startReading} read before the window opens, skipping the background read. */
  void takeStart(FutureTask<Start> initial) {
    Start loaded;
    try {
      loaded = initial.get();
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
      return;
    } catch (ExecutionException e) {
      if (e.getCause() instanceof Error error) {
        throw error;
      }
      loaded = new Start(null, (Exception) e.getCause());
    }
    preloaded = true;
    if (loaded.settingsError() != null) {
      settingsFailed(loaded.settingsError());
    } else {
      settingsLoaded(loaded.settings());
    }
  }

  /**
   * HooriDB's curated dark and light themes: warm, calm surfaces paired with dense, precise data
   * grids, subtle zebra striping, a taller title bar and an atmospheric connection-color glow.
   */
  static final Theme DARK = warmDark();

  static final Theme LIGHT = warmLight();

  private static Theme warmDark() {
    Theme base = Theme.DARK;
    int window = 0xFF101113;
    int panel = 0xFF17181A;
    int raised = 0xFF202124;
    int band = 0xFF1B1C1F;
    int popup = 0xFF25262A;
    int hover = Colors.alpha(0xFF4A4B50, 0.26f);
    int pressed = Colors.alpha(0xFF4A4B50, 0.46f);
    int scrim = Colors.alpha(Colors.BLACK, 0.62f);
    int highlight = Theme.over(popup, Colors.alpha(0xFF4A4B50, 0.36f));
    var g = base.grid();
    var c = base.caption();
    var ty = base.type();
    return base.withSurface(new Theme.Surfaces(
            window, panel, raised, band, hover, pressed, scrim, popup, highlight))
        .withText(new Theme.TextColors(0xFFEAE8E4, 0xFFA2A09B, 0xFF666563, Colors.WHITE))
        .withBorder(new Theme.Borders(
            0xFF25262B, 0xFF77777C, 0xFF34353A, Colors.alpha(0xFF72737A, 0.35f), 0xFF2E3035))
        .withType(new Theme.Type(
            ty.body(),
            new Theme.TextStyle(ty.mono().font(), 12.5f),
            ty.heading(),
            ty.title(),
            ty.strong(),
            ty.dialog(),
            ty.small(),
            ty.section(),
            ty.stat(),
            ty.icons(),
            ty.count()))
        .withGrid(new Theme.Grid(
            g.rowHeight(),
            g.minColumn(),
            g.maxColumn(),
            g.handle(),
            g.mark(),
            band,
            panel,
            0xFF1A1B1E,
            g.selected(),
            g.selectedInactive(),
            g.cursor(),
            g.cursorWidth(),
            g.changed(),
            g.added(),
            g.deleted(),
            g.error()))
        .withCaption(new Theme.Caption(
            c.closeHover(),
            c.onClose(),
            c.closePressed(),
            c.tall(),
            c.tall(),
            c.button(),
            c.glyph(),
            c.glow(),
            c.glowRadius()));
  }

  private static Theme warmLight() {
    Theme base = Theme.LIGHT;
    int window = 0xFFECEAE5;
    int panel = 0xFFFAF9F6;
    int raised = Colors.WHITE;
    int band = 0xFFF3F1EC;
    int popup = Colors.WHITE;
    int hover = Colors.alpha(0xFFBEB9B0, 0.30f);
    int pressed = Colors.alpha(0xFFBEB9B0, 0.52f);
    int scrim = Colors.alpha(Colors.BLACK, 0.32f);
    int highlight = Theme.over(popup, Colors.alpha(0xFFC2BFB9, 0.45f));
    var g = base.grid();
    var c = base.caption();
    var ty = base.type();
    return base.withSurface(new Theme.Surfaces(
            window, panel, raised, band, hover, pressed, scrim, popup, highlight))
        .withText(new Theme.TextColors(0xFF1C1B19, 0xFF5D5A54, 0xFF938F88, Colors.WHITE))
        .withBorder(new Theme.Borders(
            0xFFE4E1DA, 0xFF84817A, 0xFFD4D0C8, Colors.alpha(0xFF84817A, 0.37f), 0xFFDCD8D0))
        .withType(new Theme.Type(
            ty.body(),
            new Theme.TextStyle(ty.mono().font(), 12.5f),
            ty.heading(),
            ty.title(),
            ty.strong(),
            ty.dialog(),
            ty.small(),
            ty.section(),
            ty.stat(),
            ty.icons(),
            ty.count()))
        .withGrid(new Theme.Grid(
            g.rowHeight(),
            g.minColumn(),
            g.maxColumn(),
            g.handle(),
            g.mark(),
            band,
            panel,
            0xFFF5F3EE,
            g.selected(),
            g.selectedInactive(),
            g.cursor(),
            g.cursorWidth(),
            g.changed(),
            g.added(),
            g.deleted(),
            g.error()))
        .withCaption(new Theme.Caption(
            c.closeHover(),
            c.onClose(),
            c.closePressed(),
            c.tall(),
            c.tall(),
            c.button(),
            c.glyph(),
            c.glow(),
            c.glowRadius()));
  }

  /** Resolves the theme from the settings and the operating system's appearance. */
  static Theme theme(Settings settings, SystemAppearance appearance) {
    boolean light = switch (settings.look()) {
      case LIGHT -> true;
      case DARK -> false;
      case SYSTEM -> appearance != null && appearance.scheme() == SystemAppearance.Scheme.LIGHT;
    };
    Theme resolved = light ? LIGHT : DARK;
    if (settings.accent() != Settings.DEFAULT.accent()) {
      resolved = resolved.withAccent(ConnectionColors.hue(settings.accent()));
    }
    var g = resolved.grid();
    float rowHeight = switch (settings.density()) {
      case COMPACT -> g.rowHeight() - resolved.space().s();
      case DEFAULT -> g.rowHeight();
      case COMFORTABLE -> g.rowHeight() + resolved.space().s();
    };
    if (rowHeight != g.rowHeight()) {
      resolved = resolved.withGrid(new Theme.Grid(
          rowHeight,
          g.minColumn(),
          g.maxColumn(),
          g.handle(),
          g.mark(),
          g.header(),
          g.row(),
          g.stripe(),
          g.selected(),
          g.selectedInactive(),
          g.cursor(),
          g.cursorWidth(),
          g.changed(),
          g.added(),
          g.deleted(),
          g.error()));
    }
    return resolved;
  }

  /** Applies the layout loaded from {@link UiStateStore#FILE} to the sidebar and statement log. */
  void restoreLayout() {
    if (uiState.sidebar() != null) {
      s.sidebar = Split.Position.first(uiState.sidebar());
    }
    s.statements.panel.restore(uiState);
  }

  /** The main window's remembered placement, or null where none is stored or it cannot be read. */
  Window.Placement windowPlacement() {
    var line = uiState.window();
    if (line == null) {
      return null;
    }
    try {
      return Window.Placement.parse(line);
    } catch (IllegalArgumentException _) {
      return null;
    }
  }

  UiState uiState() {
    return uiState;
  }

  /** Keeps the sidebar's width, a moment after the last move. */
  void sidebar(Split.Position position) {
    if (position.kind() == Split.Position.Kind.FIRST) {
      uiState(uiState.withSidebar(position.value()));
    }
  }

  /** Keeps the layout once it has not changed for a moment, and at Exit; failures are silent. */
  void uiState(UiState changed) {
    if (changed.equals(uiState)) {
      return;
    }
    uiState = changed;
    uiStateUnsaved = true;
    if (!s.guard.quitting()) {
      uiStateExitFailed = false;
    }
    int at = ++uiStateChanges;
    s.app.after(EDIT_SECONDS, () -> {
      if (uiStateChanges == at && uiStateUnsaved) {
        saveUiState();
      }
    });
  }

  private void saveUiState() {
    if (uiStateSaving != null) {
      uiStateSaveAgain = true;
      return;
    }
    if (!uiStateUnsaved) {
      return;
    }
    var snapshot = uiState;
    uiStateUnsaved = false;
    uiStateSaving = s.app.background(
        "save UI state",
        Kept.writing(snapshot, uiStateStore::save),
        done -> uiStateSaved(false),
        error -> uiStateSaved(true));
  }

  private void uiStateSaved(boolean failed) {
    uiStateSaving = null;
    if (failed) {
      uiStateUnsaved = true; // the next change or Exit tries again
      if (s.guard.quitting()) {
        uiStateExitFailed = true;
      }
    } else {
      uiStateExitFailed = false;
    }
    if (uiStateSaveAgain) {
      uiStateSaveAgain = false;
      if (!uiStateExitFailed) {
        saveUiState();
        return;
      }
    }
    s.settled();
  }

  /** Reads the main window's placement before Exit closes it; none in a script run. */
  private void captureWindow() {
    var handle = s.app == null ? null : s.app.windows().of(s.app);
    var window = handle == null ? null : handle.window();
    if (window != null && window.isOpen()) {
      var placement = window.placement().toString();
      if (!placement.equals(uiState.window())) {
        uiState = uiState.withWindow(placement);
        uiStateUnsaved = true;
      }
    }
  }

  /** Loads the consoles, the history, and where not preloaded, the settings. */
  void start() {
    if (!preloaded) {
      s.app.background(
          "load settings", settingsStore::load, this::settingsLoaded, this::settingsFailed);
    }
    var consoles = consoleStore;
    s.app.background(
        "load consoles",
        consoles::load,
        list -> {
          restoring = list;
          restore();
        },
        error -> {
          loadFailed(consolesKept, error);
          // Not restored; what the user opens is saved where the old file is set aside.
          consolesKept.canSave = error instanceof WorkspaceStore.UnreadableException;
        });
    s.app.background(
        "load history",
        historyStore::load,
        list -> {
          var all =
              list.stream().filter(e -> !forgotten.contains(e.connection())).toList();
          for (var entry : this.history) { // run before the load
            all = HistoryStore.add(all, entry);
          }
          this.history = all;
          historyLoaded(true);
        },
        error -> {
          loadFailed(historyKept, error);
          historyLoaded(error instanceof WorkspaceStore.UnreadableException);
        });
  }

  private void settingsLoaded(SettingsStore.Loaded loaded) {
    settingsLoading = false;
    s.applySettings(loaded.settings());
    var fellBack = loaded.fellBack();
    if (!fellBack.isEmpty()) {
      s.notice(
          settingsKept.title(),
          "defaults used",
          fellBack.size() == 1
              ? "The setting " + fellBack.getFirst() + " could not be read, so its default is used."
              : "The settings "
                  + String.join(", ", fellBack)
                  + " could not be read, so their defaults are used.",
          false,
          null);
    }
    settingsKept.canSave = true;
    s.updates.settingsReady(s);
    s.agents.settingsReady(s);
    restore();
  }

  private void settingsFailed(Exception error) {
    settingsLoading = false;
    loadFailed(settingsKept, error);
    // A file not understood is set aside by the next save; one not read at all stays as it is.
    settingsKept.canSave = error instanceof WorkspaceStore.UnreadableException;
    s.updates.settingsReady(s);
    s.agents.settingsReady(s);
    restore();
  }

  private void loadFailed(Kept kept, Exception error) {
    s.notice(kept.title(), "not read", State.messageOf(error), true, null);
  }

  private void historyLoaded(boolean canSave) {
    historyKept.canSave = canSave;
    if (historyKept.unsaved) {
      save(historyKept);
    }
  }

  /**
   * Opens the consoles loaded in the main window, in their order, once the profiles have loaded as
   * well; those of a connection not known stay in the file unseen, as its connection may come
   * back, as from a file of connections set aside and mended. Not after the profiles failed to load:
   * a save would drop them all.
   */
  void restore() {
    if (restoring == null || !s.loaded || s.loadError != null || settingsLoading) {
      return;
    }
    restoredGroups = new HashMap<>(Map.of(0, s.tabs.main().active()));
    lastRestored = s.tabs.main().active();
    var hidden = new ArrayList<StoredConsole>();
    // By group, each in its order: a tab of a later group never takes the place of an earlier one.
    var byGroup =
        restoring.stream().sorted(Comparator.comparingInt(StoredConsole::group)).toList();
    for (var stored : byGroup) {
      if (stored.diagram() != null) {
        restoreDiagram(stored);
      } else if (stored.query() != null) {
        restoreQuery(stored);
      } else if (s.profile(stored.connection()) != null) {
        var console = ConsoleTab.of(s, stored.connection(), stored.database());
        console.text = stored.text();
        var into = restoringInto(stored);
        s.tabs.add(into, into.tabs().size(), console);
        restored(console, stored);
      } else if (forgotten.contains(stored.connection())) {
        consolesKept.unsaved = true; // its connection was deleted before they were read
      } else {
        hidden.add(stored);
      }
    }
    unseen = List.copyOf(hidden);
    restoring = null;
    if (restoredGroups.size() > 1) {
      s.tabs.focusGroup(restoredGroups.get(0)); // where the tree opens tabs, as before the splits
    }
    restoredGroups = null;
    lastRestored = null;
    keptLast = kept(); // as the file has them, else saved below
    closedEarly = null;
    consolesKept.canSave = true;
    if (consolesKept.unsaved) {
      save(consolesKept);
    }
  }

  /** A query's tab closed: before the kept tabs are restored, it is not reopened by them. */
  void queryClosed(UUID query) {
    if (closedEarly != null) {
      closedEarly.add(query);
    }
  }

  /** A diagram's tab closed: before the kept tabs are restored, it is not reopened by them. */
  void diagramClosed(UUID diagram) {
    if (closedEarly != null) {
      closedEarly.add(diagram);
    }
  }

  // A saved diagram tab reopens unconnected where its diagram is still in the workspace and not
  // open; what it drops is saved.
  private void restoreDiagram(StoredConsole stored) {
    var diagram = s.diagram(stored.diagram());
    if (diagram == null
        || s.diagramTab(diagram.id()) != null
        || closedEarly.contains(diagram.id())) {
      consolesKept.unsaved = true;
      return;
    }
    DiagramTab.restoreSaved(s, diagram.id(), restoringInto(stored));
    restored(s.diagramTab(diagram.id()), stored);
  }

  // The group a kept tab goes into: its own once restored, else the last one made, beside which
  // restored() splits it off.
  private TabGroups.Group<Tab> restoringInto(StoredConsole stored) {
    return restoredGroups.getOrDefault(stored.group(), lastRestored);
  }

  // A kept tab of a group not restored yet makes it, to the right of the last one made, unless the
  // tab is alone in the group it went into, which then becomes that group.
  private void restored(Tab tab, StoredConsole stored) {
    var group = tab == null ? null : s.tabs.groupOf(tab);
    if (group == null || restoredGroups.containsKey(stored.group())) {
      return;
    }
    if (group.tabs().size() > 1) {
      group = s.tabs.split(group, group.tabs().indexOf(tab), group, Side.RIGHT);
    }
    restoredGroups.put(stored.group(), group);
    lastRestored = group;
  }

  // A query tab opens again where its query is still there and not open, on its last target where
  // that is still a connection of its language; what it drops is saved.
  private void restoreQuery(StoredConsole stored) {
    var query = s.query(stored.query());
    if (query == null || s.queryTab(query.id()) != null || closedEarly.contains(query.id())) {
      consolesKept.unsaved = true;
      return;
    }
    UUID target = stored.connection();
    var profile = target == null ? null : s.profile(target);
    if (target != null
        && (profile == null || Workspace.Language.of(profile.provider()) != query.language())) {
      consolesKept.unsaved = true;
      target = null;
    }
    var into = restoringInto(stored);
    var tab = ConsoleTab.ofQuery(s, query, target);
    s.tabs.add(into, into.tabs().size(), tab);
    restored(tab, stored);
  }

  /** A console's text or database changed: it is saved once it has not changed for a while. */
  void edited() {
    edited(consolesKept);
  }

  /** A setting changed: it is saved once nothing else changes for a while. */
  void settingsChanged() {
    edited(settingsKept);
  }

  private void edited(Kept kept) {
    if (!s.guard.quitting()) {
      kept.quitAnyway = false; // a change since: the next Exit tries to save it
    }
    kept.unsaved = true;
    int at = ++kept.edits;
    s.app.after(EDIT_SECONDS, () -> {
      if (kept.edits == at && kept.unsaved && !kept.quitAnyway) { // the last Exit went without it
        save(kept);
      }
    });
  }

  /** A statement of a console's ran: it goes into the history of its connection. */
  void ran(HistoryEntry entry) {
    var before = history;
    history = HistoryStore.add(history, entry);
    if (history != before) {
      persist(historyKept);
    }
  }

  /** A statement's outcome turned out otherwise, as a read that failed in its later rows. */
  void ranAgain(HistoryEntry was, HistoryEntry now) {
    int at = history.lastIndexOf(was);
    if (at >= 0) { // else gone, by the cap or a clear
      var list = new ArrayList<>(history);
      list.set(at, now);
      history = List.copyOf(list);
      persist(historyKept);
    }
  }

  /** Deletes the history of the connection. */
  void forget(UUID id) {
    forgotten.add(id);
    history = history.stream().filter(e -> !e.connection().equals(id)).toList();
    persist(historyKept);
  }

  /**
   * Writes the file as the state is now, off the app's thread, as {@link State#persist()} writes
   * the profiles; a failure goes to the notices once, until a save succeeds.
   */
  void persist(Kept kept) {
    if (!s.guard.quitting()) {
      kept.quitAnyway = false;
    }
    kept.unsaved = true;
    save(kept);
  }

  /** Writes what changed before, as {@link #persist(Kept)} does; a change since waits for it. */
  private void save(Kept kept) {
    if (!kept.canSave) {
      return; // its load saves it, if it may
    }
    if (kept.saving != null) {
      kept.again = true;
      return;
    }
    Callable<?> save;
    try {
      save = kept.next.call();
    } catch (Exception e) {
      throw new IllegalStateException(e); // it only reads the state
    }
    int at = kept.edits; // an edit after this is not in what it writes, and saves after its pause
    kept.saving = s.app.background(
        "save " + kept.what, save, done -> saved(kept, at), error -> saveFailed(kept, error));
  }

  /** The save of the file ended well: a change meanwhile saves again. */
  private void saved(Kept kept, int edit) {
    kept.saving = null;
    kept.saveError = null;
    if (kept.again) {
      kept.again = false;
      save(kept);
      return;
    }
    kept.unsaved = kept.edits != edit;
    s.settled();
  }

  /** The save of the file failed: an Exit stays, else the first failure is told. */
  private void saveFailed(Kept kept, Exception error) {
    kept.saving = null;
    boolean first = kept.saveError == null;
    kept.saveError = State.messageOf(error);
    if (kept.again) {
      kept.again = false;
      save(kept);
    } else if (s.guard.quitting()) {
      kept.quitAnyway = true;
      s.stay("HooriDB stayed open, as the " + kept.what + " could not be saved. Close it again"
          + " to quit without "
          + State.them(kept == historyKept));
    } else if (kept == s.updates.kept || kept == settingsKept) {
      s.tell(
          Callout.Kind.DANGER,
          "Could not save " + kept.what,
          Toasts.options().text(kept.saveError));
    } else if (first) {
      s.notice(kept.title(), "not saved", kept.saveError, true, null);
    }
  }

  /**
   * Whether Exit waits for the consoles, the history, the settings, the update settings or the
   * remembered layout to be saved; a save due begins. Changes to the others that cannot be saved,
   * as the file was not read, stop Exit once; a failure to save the layout never stops it.
   */
  boolean waits() {
    if (keptLast != null && !kept().equals(keptLast)) {
      // Moved since the last save, which nothing saves before: as an edit, the waiver ends.
      consolesKept.unsaved = true;
      consolesKept.quitAnyway = false;
    }
    for (var each : List.of(consolesKept, historyKept, settingsKept, s.updates.kept)) {
      if (each.waits()) {
        if (each.saving == null) {
          save(each);
        }
        return true;
      }
      if (each.unsaved && !each.canSave && !each.quitAnyway) {
        unreadStops(each);
        return true;
      }
    }
    if (!uiStateExitFailed) {
      captureWindow();
      if (uiStateUnsaved) {
        saveUiState();
      }
    }
    return uiStateSaving != null;
  }

  /** Changes to a file that was not read stop Exit once, as they cannot be saved. */
  private void unreadStops(Kept kept) {
    kept.quitAnyway = true;
    boolean one = kept == historyKept;
    s.stay("HooriDB stayed open: the " + kept.what + (one ? " was" : " were") + " not read, so "
        + (one ? "it" : "they") + " cannot be saved. Close it again to quit without "
        + State.them(one));
  }
}
