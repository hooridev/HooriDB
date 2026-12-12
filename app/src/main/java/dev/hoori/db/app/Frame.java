package dev.hoori.db.app;

import static com.rethinkj.ui.El.col;
import static com.rethinkj.ui.El.el;
import static com.rethinkj.ui.kit.Button.button;
import static com.rethinkj.ui.kit.Label.label;

import com.rethinkj.ui.App;
import com.rethinkj.ui.Colors;
import com.rethinkj.ui.El;
import com.rethinkj.ui.Key;
import com.rethinkj.ui.Style;
import com.rethinkj.ui.kit.AppShell;
import com.rethinkj.ui.kit.Badge;
import com.rethinkj.ui.kit.Button;
import com.rethinkj.ui.kit.Callout;
import com.rethinkj.ui.kit.Card;
import com.rethinkj.ui.kit.CommandPalette;
import com.rethinkj.ui.kit.Dialog;
import com.rethinkj.ui.kit.Divider;
import com.rethinkj.ui.kit.FilterList;
import com.rethinkj.ui.kit.Label;
import com.rethinkj.ui.kit.Menu;
import com.rethinkj.ui.kit.Properties;
import com.rethinkj.ui.kit.StatusBar;
import com.rethinkj.ui.kit.Symbol;
import com.rethinkj.ui.kit.TabGroups;
import com.rethinkj.ui.kit.Theme;
import com.rethinkj.ui.window.Windows;
import dev.hoori.db.core.update.Channel;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Predicate;

/** The shared window frame and the views for the main window and torn-off tabs. */
final class Frame {

  private static final String TAB_LIST = "tablist";

  private Frame() {}

  /** Draw the border over the shell so the title bar keeps its full drag and button areas. */
  static El shell(State s, Symbol symbol, String title, List<El> start, List<El> end, El content) {
    Theme t = Theme.CURRENT.get();
    El icon = HooriDb.appIcon((int) t.space().xxl(), symbol);
    float stroke = t.size().stroke();
    boolean dark = Colors.luminance(t.surface().window()) < 0.5;
    int gray = Colors.rgb(dark ? 0x494C56 : 0xBFC3CD);
    El border = el().absolute(0, 0)
        .wFull()
        .hFull()
        .inert()
        .border(t.size().indicator(), stroke, stroke, stroke, gray)
        .borderColors(t.accent().edge(), gray, gray, gray);
    return AppShell.appShell(icon, title, start, end, s.decoration(), content).child(border);
  }

  // The dialogs of the main window over it, those open.
  private static void overlayDialogs(State s, El root) {
    root.overlay(s.dialogs.deleting == null ? null : deleteDialog(s));
    root.overlay(s.dialogs.folderDialog == null ? null : s.dialogs.folderDialog.view(s));
    root.overlay(s.dialogs.queryDialog == null ? null : s.dialogs.queryDialog.view(s));
    root.overlay(s.dialogs.about ? aboutDialog(s) : null);
    root.overlay(s.dialogs.dataExport == null ? null : s.dialogs.dataExport.view(s));
    root.overlay(FileRunDialog.overlay(s));
    root.overlay(s.dialogs.table == null ? null : s.dialogs.table.view(s));
    root.overlay(s.dialogs.importing == null ? null : s.dialogs.importing.view(s));
  }

  static El view(State s) {
    Theme t = Theme.CURRENT.get();
    var main = s.tabs.main().active();
    // One dialog at a time: what the catalog asks waits for the others to close.
    El asked = s.dialogs.blocksCatalog() ? null : catalogDialog(s, main);
    El question = question(s, main);
    boolean before = s.dialogs.anyOpen() || asked != null || question != null;
    El confirmation = before ? null : confirmation(s, main);
    boolean modal = before || confirmation != null;
    closePalette(s, main, modal);
    List<Menu.Item> menus = menus(s, main, modal);
    var start = new ArrayList<El>();
    start.add(mainMenu(s, menus));
    addSwitcher(s, main, modal, start);
    El tabs = tabs(s, main, s.app, modal, start).key("tabs");
    var end = new ArrayList<>(transaction(s, main));
    end.add(Button.icon(
        Button.Variant.GHOST,
        Symbol.SEARCH,
        "Search tables and commands",
        modal ? null : s.palette(main)::open,
        Button.options().shortcut(Key.CONTROL | Key.SHIFT, "P")));
    end.add(Button.icon(
        Button.Variant.GHOST,
        Symbol.SETTINGS,
        "Appearance",
        modal || s.guard.exiting()
            ? null
            : () -> SettingsWindow.open(s, SettingsWindow.Page.APPEARANCE)));
    El workspace = Sidebar.around(s, modal, tabs);
    El status = StatusBar.statusBar(
            Arrays.asList(
                connections(s),
                s.agents.statusItem(s, modal),
                uncommitted(s, modal),
                downloading(s),
                FileRunDialog.statusItem(s, modal)),
            List.of(
                s.statements.panel.toggle(s, modal),
                StatusBar.item(null, s.version, modal ? null : () -> s.dialogs.about = true)
                    .key("version")))
        .fill(0)
        .border(0, 0)
        .margin(t.space().s(), 0, 0, 0);
    El root = shell(s, Symbol.DATABASE, HooriDb.NAME, start, end, col().children(workspace, status))
        .onKey(keys(mainMenuKeys(s.mainMenu, menus), s.mainMenu, s.palette(main), modal, tabs));
    closeOnRequest(s);
    Taskbar.show(s);
    if (s.dialogs.dialog != null) {
      root.overlay(s.dialogs.dialog.view(s)).overlay(s.dialogs.dialog.question(s));
    }
    overlayDialogs(s, root);
    root.overlay(asked);
    root.overlay(question);
    root.overlay(confirmation);
    root.overlay(exportDialog(s, asked, question));
    root.overlay(s.toasts.view(StatusBar.height() + t.space().m() + 2 * Card.footerHeight()));
    return root.overlay(modal ? null : palette(s, main, menus));
  }

  // Export to SQL, while neither the window's own dialog, what the catalog asks nor what a console
  // asks, as before HooriDB closes, is open.
  private static El exportDialog(State s, El asked, El question) {
    return s.dialogs.export != null
            && !s.dialogs.blocksCatalog()
            && asked == null
            && question == null
        ? s.dialogs.export.view(s)
        : null;
  }

  /** The window closes once what was begun has ended and the connections are written. */
  private static void closeOnRequest(State s) {
    Windows.Handle window = s.app == null ? null : s.app.windows().of(s.app);
    if (window != null) {
      window.onCloseRequest(s::requestClose);
    }
  }

  private static El catalogDialog(State s, TabGroups.Group<Tab> group) {
    var dialog = s.catalog.dialog(s, group);
    return dialog == null ? null : dialog.get();
  }

  /**
   * A window's keys: the tabs' first, also while the focus is outside them, as in the tree, so that
   * they go through the tabs as inside them, closing the main menu; then its menus'
   * combinations, and the palette's own while no dialog is open. None of the tabs' while empty.
   *
   * @param mainMenu the window's main menu, null for a window without one
   */
  private static Predicate<Key> keys(
      Predicate<Key> menus,
      Menu.State mainMenu,
      CommandPalette.State palette,
      boolean modal,
      El tabs) {
    Predicate<Key> keys = modal ? menus : menus.or(CommandPalette.keys(palette));
    Predicate<Key> ofTabs = tabs.onKey();
    if (ofTabs == null) {
      return keys;
    }
    return ((Predicate<Key>) k -> {
          if (!ofTabs.test(k)) {
            return false;
          }
          if (mainMenu != null) {
            mainMenu.close();
          }
          return true;
        })
        .or(keys);
  }

  /** Closes the window's palette, and so stops what it reads, once a dialog hides it. */
  private static void closePalette(State s, TabGroups.Group<Tab> group, boolean modal) {
    var palette = s.palette(group);
    if (modal && palette.isOpen()) {
      palette.close();
    }
  }

  /** The window's command palette, over the commands of its menus and its tables after @. */
  private static El palette(State s, TabGroups.Group<Tab> group, List<Menu.Item> menus) {
    var commands = new ArrayList<>(CommandPalette.commands(menus));
    commands.add(FilterList.entry(
            "Settings: Drivers",
            s.drivers == null || s.guard.exiting()
                ? null
                : () -> SettingsWindow.open(s, SettingsWindow.Page.DRIVERS))
        .symbol(Symbol.CUBE));
    var palette = s.palette(group);
    return CommandPalette.palette(
        palette,
        commands,
        List.of(GoTo.source(s, group)),
        palette.text().isBlank() ? null : entry -> GoTo.preview(s, entry));
  }

  /** The tabs of a window, each with its content; the main window's empty one says what goes in. */
  private static El tabs(
      State s, TabGroups.Group<Tab> group, App<State> app, boolean modal, List<El> start) {
    // A console needs room for its database and transaction controls. Below this width the
    // title bar would squeeze the tab list to zero, so keep it above the content instead.
    var window = app == null ? null : app.windows().of(app);
    boolean single = group.frame().groups().size() == 1;
    boolean inTitle = single && window != null && window.width() >= (s.inMain(group) ? 960 : 720);
    // The title bar has no active indicator, so keep the connection's tick on the active tab.
    s.tabs.hueIndicator(!inTitle);
    El tabs = s.tabs.tabs(
        group.frame(),
        tab -> WindowTabs.header(s, tab),
        tab -> tab == null && s.inMain(group)
            ? Welcome.view(s, group, !mainDialog(s))
            : WindowTabs.content(s, app, tab, modal),
        inTitle ? start::add : null);
    if (single && group.active() >= 0) {
      followTabFocus(app, inTitle, inTitle ? start.getLast() : tabs);
    }
    return tabs;
  }

  /** Moving the strip between parents loses its focus path. Leave nested result tabs alone. */
  private static void followTabFocus(App<State> app, boolean inTitle, El target) {
    El focused = app == null ? null : app.focused();
    if (focused == null
        || !TAB_LIST.equals(focused.key())
        || focused != find(app.tree(), TAB_LIST)) {
      return;
    }
    boolean wasInline = find(find(app.tree(), "tabs"), TAB_LIST) == focused;
    if (wasInline == inTitle) {
      find(target, TAB_LIST).autofocus();
    }
  }

  /** What a window of tabs is called: its active tab's title. */
  static String title(State s, Tab tab) {
    return tab == null ? HooriDb.NAME : tab.tabTitle(s);
  }

  /** The window of tabs torn off: its title bar over its tabs, whose status lines they show. */
  static El window(State s, TabGroups.Group<Tab> group) {
    App<State> app = app(s, group);
    // What a console of this window asked for, such as a password.
    El asked = catalogDialog(s, group);
    // What its console asks about what may be open in it.
    El question = question(s, group);
    El confirmation = asked == null && question == null ? confirmation(s, group) : null;
    // The menus' commands without the bar, acting on this window's tabs.
    boolean modal = asked != null || question != null || confirmation != null;
    var start = new ArrayList<>(database(s, group));
    El tabs = tabs(s, group, app, modal, start).key("tabs");
    List<Menu.Item> menus = menus(s, group, modal);
    closePalette(s, group, modal);
    return shell(s, Symbol.DATABASE, HooriDb.NAME, start, transaction(s, group), tabs)
        .onKey(keys(Menu.shortcuts(menus), null, s.palette(group), modal, tabs))
        .overlay(asked)
        .overlay(question)
        .overlay(confirmation)
        .overlay(modal ? null : palette(s, group, menus));
  }

  /** The database of the window's console in front, to switch to; none for another tab. */
  private static List<El> database(State s, TabGroups.Group<Tab> group) {
    return group.activeTab() instanceof ConsoleTab console
        ? List.of(console.databaseSwitch(s))
        : List.of();
  }

  /** Auto or Manual, Commit and Rollback of the window's console in front; none otherwise. */
  private static List<El> transaction(State s, TabGroups.Group<Tab> group) {
    return group.activeTab() instanceof ConsoleTab console
        ? console.transactionParts(s)
        : List.of();
  }

  /** The main window's menus behind a button at the start of its title bar. */
  private static El mainMenu(State s, List<Menu.Item> menus) {
    return Menu.dropdown(
        Button.icon(Button.Variant.GHOST, Symbol.NAVIGATION, "Main menu", s.mainMenu::toggle)
            .key("main-menu"),
        s.mainMenu,
        menus);
  }

  /** The menus' combinations, and F10, which opens or closes the main menu. */
  private static Predicate<Key> mainMenuKeys(Menu.State mainMenu, List<Menu.Item> menus) {
    return Menu.shortcuts(menus).or(k -> {
      if (!k.name().equals("F10") || k.modifiers() != 0) {
        return false;
      }
      if (mainMenu.isOpen()) {
        mainMenu.close();
      } else {
        mainMenu.openByKey();
      }
      return true;
    });
  }

  /** The active connection and database between the main menu and the tabs. */
  private static void addSwitcher(
      State s, TabGroups.Group<Tab> group, boolean modal, List<El> start) {
    var id = Tab.connectionOf(group.activeTab());
    var profile = id == null ? null : s.profile(id);
    if (profile == null) {
      s.connectionMenu.close();
      return;
    }
    var node = new Node.Connection(id);
    El switcher = Button.menu(
            Button.Variant.GHOST,
            profile.name(),
            s.connectionMenu,
            modal ? List.of() : s.catalog.items(s, node),
            Button.options().mark(new CatalogModel(Theme.CURRENT.get(), s).connection(node)))
        .key("connection-switcher");
    start.add(switcher);
    start.addAll(database(s, group));
  }

  /** What a tab of the window asks about what may be open in it, or null. */
  private static El question(State s, TabGroups.Group<Tab> group) {
    var questioned = questioned(s, group);
    return questioned != null ? questioned.tab().question(s) : null;
  }

  /**
   * The question a tab of the window asks about what may be open in it, or null; a file's run
   * asks in the main window.
   */
  private static Guard.Pending.Question questioned(State s, TabGroups.Group<Tab> group) {
    return s.guard.pending() instanceof Guard.Pending.Question question
            && sameWindow(question.tab().group(s), group)
        ? question
        : null;
  }

  /** Whether the two groups of tabs are in one window; a group of a closed tab is null. */
  static boolean sameWindow(TabGroups.Group<Tab> a, TabGroups.Group<Tab> b) {
    return a != null && b != null && a.frame() == b.frame();
  }

  /** Whether this window is waiting for a dialog, without building any of its controls. */
  private static boolean asks(State s, TabGroups.Group<Tab> group) {
    return questioned(s, group) != null
        || tabDialog(group) != null
        || s.catalog.dialog(s, group) != null;
  }

  private static Tab.Overlay tabDialog(TabGroups.Group<Tab> group) {
    var tab = group.activeTab();
    return tab == null ? null : tab.overlay();
  }

  /**
   * Whether the window of the group shows a question or dialog that its active tab must not leave:
   * its tab's and, for the main window, those the main window shows over all its tabs.
   */
  static boolean waits(State s, TabGroups.Group<Tab> group) {
    var front = group.frame().active(); // the group in front, whose questions the window shows
    return asks(s, front) || s.inMain(front) && s.dialogs.anyOpen();
  }

  /**
   * What the window's tab in front asks, or null; that of a tab behind another waits until its tab
   * is shown.
   */
  private static El confirmation(State s, TabGroups.Group<Tab> group) {
    var dialog = tabDialog(group);
    return dialog == null ? null : dialog.view(s, app(s, group));
  }

  /** The app of the window of these tabs. */
  @SuppressWarnings("unchecked") // every window runs an app of the state
  private static App<State> app(State s, TabGroups.Group<Tab> group) {
    return group.window() == null ? s.app : (App<State>) group.window().app();
  }

  /** The download of an update, busy while it runs; null while none does. */
  private static El downloading(State s) {
    return s.updates.downloading == null
        ? null
        : StatusBar.status(
                StatusBar.State.BUSY,
                "Downloading HooriDB " + s.updates.downloading.version() + "…",
                null)
            .key("downloading");
  }

  private static El deleteDialog(State s) {
    Theme t = Theme.CURRENT.get();
    El delete = button(
        Button.Variant.PRIMARY,
        "Delete",
        s::delete,
        Button.options()
            .tone(Button.Tone.DANGER)
            .state(s.removal.running ? Button.State.BUSY : Button.State.READY));
    El content = col()
        .gap(t.space().m())
        .child(label("Delete the connection " + State.name(s.dialogs.deleting) + "?"))
        .child(
            s.tables(s.dialogs.deleting.id()).isEmpty()
                    && s.consoles(s.dialogs.deleting.id()).isEmpty()
                ? null
                : label(Label.Variant.MUTED, "Its open tabs close."))
        .child(label(
            Label.Variant.MUTED,
            "If its password is saved in the system keyring, it is deleted there too."));
    if (s.removal.slow) {
      content.child(Callout.callout(
          Callout.Kind.WARNING,
          "The system keyring does not answer",
          "Cancel gives up waiting: the password may then still be in the keyring or not, and the"
              + " connection is not deleted."
              + (s.keyringWorker.behind() ? ConnectionDialog.BEHIND : "")));
    }
    if (s.removal.error != null) {
      content.child(Callout.callout(
          Callout.Kind.DANGER, "The password could not be deleted", s.removal.error));
    }
    return Dialog.dialog(
        "Delete connection",
        content,
        List.of(
            button(
                Button.Variant.SECONDARY,
                "Cancel",
                s.removal.running && !s.removal.slow ? null : s::cancelDelete),
            delete),
        s::cancelDelete);
  }

  /** The connections the tree opened, each once; busy while one is on its way. */
  private static El connections(State s) {
    int connected = 0;
    boolean connecting = false;
    for (var id : s.catalog.lives.keySet()) {
      if (s.catalog.connected(id)) {
        connected++;
      } else {
        connecting |= s.catalog.active(id);
      }
    }
    String text = connected > 0 ? connected + " connected" : "No connections";
    if (connecting) {
      return StatusBar.status(StatusBar.State.BUSY, connected > 0 ? text : "Connecting…", null)
          .key("connected");
    }
    return StatusBar.status(connected > 0 ? StatusBar.State.OK : StatusBar.State.IDLE, text, null)
        .key("connected");
  }

  /**
   * The tabs where something may be at stake, as Exit asks about; pressing it shows the first,
   * but not while a dialog is open in the main window or its own, whose tab it would switch. Null
   * while there are none.
   *
   * @param modal whether a dialog is open in the main window
   */
  private static El uncommitted(State s, boolean modal) {
    var pending = Uncommitted.of(s);
    if (pending == null) {
      return null;
    }
    var first = pending.first();
    boolean asking = modal || asks(s, first.group(s));
    return StatusBar.item(
            Badge.Kind.WARNING,
            Symbol.LOCK_OPEN,
            pending.text(),
            asking ? null : () -> first.show(s))
        .key("uncommitted");
  }

  /** The version that runs, its authors, license and website. */
  private static El aboutDialog(State s) {
    Theme t = Theme.CURRENT.get();
    String channel = s.updates.channel() == Channel.NIGHTLY ? "Nightly" : "Stable";
    Runnable close = () -> s.dialogs.about = false;
    El ok = button(Button.Variant.PRIMARY, "Close", close);
    El header = col()
        .align(Style.Align.CENTER)
        .gap(t.space().s())
        .padding(t.space().s(), 0, t.space().s(), 0)
        .child(el().size(52, 52)
            .radius(t.radius().large() + 4)
            .fill(t.surface().band())
            .border(t.size().stroke(), t.border().subtle())
            .center()
            .child(el().size(40, 40).child(HooriDb.appIcon(40, Symbol.DATABASE))))
        .child(label(Label.Variant.TITLE, HooriDb.NAME))
        .child(Badge.badge(s.version + " · " + channel));
    El details = Properties.properties(
            List.of(
                Properties.property("Version", s.version),
                Properties.property("Updates", channel),
                Properties.property("Authors", "HooriDB contributors"),
                Properties.property("License", "MIT"),
                Properties.property("Website", "https://db.hoori.dev")),
            null)
        // Room beside the longest line, which would otherwise touch the dialog's edge.
        .minSize(11 * t.size().control(), 0);
    El content = col().gap(t.space().l()).child(header).child(Divider.divider()).child(details);
    return Dialog.dialog(
        "About " + HooriDb.NAME, content, List.of(ok), close, Dialog.options().defaultButton(ok));
  }

  /** The menu bar, palette and keyboard shortcuts draw from the same commands in each window. */
  static List<Menu.Item> menus(State s, TabGroups.Group<Tab> group, boolean modal) {
    var menus = new WindowMenus(s, group, modal, !mainDialog(s));
    return menus.items(app(s, group), () -> focusTree(s), () -> focusContent(s, group));
  }

  /**
   * Whether a dialog of the main window is open: its own, or one that its console or the catalog
   * asks there.
   */
  private static boolean mainDialog(State s) {
    return s.dialogs.anyOpen() || asks(s, s.tabs.main().active());
  }

  /** Gives the focus to the tree of the workspace. */
  private static void focusTree(State s) {
    if (s.panel != State.WORKSPACE_PANEL) {
      // The tree is built only while Workspace is open: open it, and focus it once it is built.
      s.panel = State.WORKSPACE_PANEL;
      s.app.invalidate();
      s.app.after(0, () -> focusTree(s));
      return;
    }
    focus(s.app, find(s.app.tree(), "connections"));
  }

  /** What a tab's menu has besides the kit's: Reveal in Workspace, where the tree shows the tab. */
  static List<Menu.Item> tabMenu(State s, Tab tab) {
    var node = WindowTabs.shown(tab);
    return node == null
        ? List.of()
        : List.of(Menu.item("Reveal in " + Sidebar.WORKSPACE, () -> reveal(s, node))
            .icon(Symbol.PANEL_LEFT));
  }

  // Selects the node in the main window's tree, opening what holds it, and focuses the tree; a
  // table of a connection not connected, its connection.
  private static void reveal(State s, Node node) {
    if (node instanceof Node.OfTable table && s.catalog.connected(table.id())) {
      s.catalog.reveal(s, table, null);
    } else {
      var at = node instanceof Node.OfTable ? new Node.Connection(node.id()) : node;
      s.revealParents(at.id());
      s.selected = at;
    }
    s.raise(s.tabs.main().active());
    focusTree(s);
  }

  /**
   * Gives the focus to the content of the window's active tab: where it was there last, else its
   * default, a table's grid as soon as it is built or the console's editor. Also from a handler, in
   * that window or another, that has just made the tab active.
   */
  static void focusContent(State s, TabGroups.Group<Tab> group) {
    var app = app(s, group);
    if (app.tree() == null) {
      // A window opened in this frame has nothing built yet: focus once it is.
      app.after(0, () -> focusContent(s, group));
      return;
    }
    var panels = new ArrayList<El>();
    panels(find(app.tree(), "tabs"), panels);
    int at = group.frame().groups().indexOf(group); // its groups are built top left first
    focus(app, at >= 0 && at < panels.size() ? panels.get(at) : null);
  }

  // The panels of the groups of tabs below the element, in tree order, not those within a panel.
  private static void panels(El el, List<El> into) {
    if (el == null) {
      return;
    }
    if ("panel".equals(el.key())) {
      into.add(el);
      return;
    }
    for (El child : el.children()) {
      panels(child, into);
    }
  }

  private static void focus(App<State> app, El el) {
    if (el != null) {
      app.focus(el);
    }
  }

  /** The element at or below this one with the key, in tree order; or null. */
  static El find(El el, String key) {
    if (el == null || key.equals(el.key())) {
      return el;
    }
    for (El child : el.children()) {
      El found = find(child, key);
      if (found != null) {
        return found;
      }
    }
    return null;
  }
}
