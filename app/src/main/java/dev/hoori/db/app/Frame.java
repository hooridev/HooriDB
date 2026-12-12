package dev.hoori.db.app;

import static com.rethinkj.ui.El.col;
import static com.rethinkj.ui.El.el;
import static com.rethinkj.ui.El.row;
import static com.rethinkj.ui.kit.Button.button;
import static com.rethinkj.ui.kit.EmptyState.emptyState;
import static com.rethinkj.ui.kit.Label.label;

import com.rethinkj.ui.App;
import com.rethinkj.ui.El;
import com.rethinkj.ui.Image;
import com.rethinkj.ui.Key;
import com.rethinkj.ui.Len;
import com.rethinkj.ui.Side;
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
import com.rethinkj.ui.kit.Format;
import com.rethinkj.ui.kit.Icon;
import com.rethinkj.ui.kit.Kbd;
import com.rethinkj.ui.kit.Label;
import com.rethinkj.ui.kit.Markdown;
import com.rethinkj.ui.kit.Menu;
import com.rethinkj.ui.kit.Progress;
import com.rethinkj.ui.kit.Properties;
import com.rethinkj.ui.kit.Rail;
import com.rethinkj.ui.kit.Split;
import com.rethinkj.ui.kit.StatusBar;
import com.rethinkj.ui.kit.Symbol;
import com.rethinkj.ui.kit.TabGroups;
import com.rethinkj.ui.kit.Tabs;
import com.rethinkj.ui.kit.Theme;
import com.rethinkj.ui.kit.Tooltip;
import com.rethinkj.ui.kit.Tree;
import com.rethinkj.ui.svg.Svg;
import com.rethinkj.ui.window.Windows;
import dev.hoori.db.core.catalog.Routine;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.connection.ConnectionProfile;
import dev.hoori.db.core.update.Channel;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** The main window: menus in the title bar, the catalog beside the tabs, the status line. */
final class Frame {

  /** The sidebar's title, the tree's label, and the item that focuses it. */
  private static final String WORKSPACE = "Workspace";

  private static final String TAB_LIST = "tablist";
  // A launchpad card is at least this wide, for its title beside its keys; two fit in its 540.
  private static final int WELCOME_CARD = 240;

  private Frame() {}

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
    El asked = ownDialog(s) ? null : s.catalog.dialog(s, main);
    El question = question(s, main);
    boolean before = ownDialog(s) || asked != null || s.dialogs.export != null || question != null;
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
    El workspace = row()
        .grow(1)
        .minSize(0, 0)
        // The rail has its own padding. Use the shell's left inset for it so the grid keeps
        // room for the table actions and the result footer.
        .child(rail(s, modal).margin(0, 0, 0, -t.space().m()))
        .child(s.statements.panel.around(s, sidebar(s, modal, tabs)).grow(1));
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
    El root = AppShell.appShell(
            icon(), HooriDb.NAME, start, end, s.decoration(), col().children(workspace, status))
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
    return s.dialogs.export != null && !ownDialog(s) && asked == null && question == null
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

  /**
   * Whether a dialog of the window's own is open: a connection's, a delete's, a folder's or About,
   * which what the catalog asks, the drivers and the confirmations wait for.
   */
  private static boolean ownDialog(State s) {
    return s.dialogs.dialog != null
        || s.dialogs.deleting != null
        || s.dialogs.folderDialog != null
        || s.dialogs.queryDialog != null
        || s.dialogs.about
        || s.dialogs.fileRun != null && s.dialogs.fileRun.shown()
        || s.dialogs.dataExport != null
        || s.dialogs.table != null
        || s.dialogs.importing != null;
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
        tab -> switch (tab) {
          case TableTab x ->
            new Tabs.Tab(
                    s.title(x),
                    true,
                    x.atStake(),
                    CatalogModel.tableIcon(s, x.id, x.table),
                    ConnectionColors.hue(s.color(x.id)),
                    x.opening != null || x.counting != null || x.writingChanges())
                .tooltip(tip(s, x.id, x.path()));
          // What may be open is changes not yet committed: the tab's dot.
          case ConsoleTab x ->
            new Tabs.Tab(
                    s.title(x),
                    true,
                    x.atStake(),
                    x.isQuery() ? Glyphs.query(x.queryLanguage) : Symbol.CODE,
                    ConnectionColors.hue(s.color(x.id)),
                    x.busy())
                .tooltip(tip(s, x.id, x.database));
          case MonitorTab x ->
            new Tabs.Tab(s.title(x))
                .icon(Symbol.SERVER)
                .hue(ConnectionColors.hue(s.color(x.id)))
                .busy(x.busy())
                .tooltip(tip(s, x.id));
          // What is at stake is the edited definition: the tab's dot.
          case ViewTab x ->
            new Tabs.Tab(
                    s.title(x),
                    true,
                    x.edited(),
                    x.view == null ? Glyphs.VIEW : Glyphs.table(x.view.kind()),
                    ConnectionColors.hue(s.color(x.id)),
                    x.busy())
                .tooltip(tip(
                    s,
                    x.id,
                    FindTab.place(x.container),
                    x.view == null ? x.name.strip() : x.view.name()));
          case TransferTab x ->
            new Tabs.Tab(s.title(x))
                .icon(Symbol.COPY)
                .hue(ConnectionColors.hue(s.color(x.id())))
                .busy(x.busy())
                .tooltip(tip(s, x.id(), x.source.database, x.source.schema));
          case SyncTab x ->
            new Tabs.Tab(s.title(x))
                .icon(Symbol.ARROW_SYNC)
                .hue(ConnectionColors.hue(s.color(x.id)))
                .busy(x.busy())
                .tooltip(tip(s, x.id, FindTab.place(x.table.container()), x.table.name()));
          // What is edited and not saved: the tab's dot.
          case RoutineTab x ->
            new Tabs.Tab(
                    s.title(x),
                    true,
                    x.atStake(Guard.Scope.BOTH),
                    x.routine != null && x.routine.kind() == Routine.Kind.PROCEDURE
                        ? Symbol.CODE
                        : Symbol.MATH_FORMULA,
                    ConnectionColors.hue(s.color(x.id)),
                    x.busy())
                .tooltip(tip(s, x.id, x.path(), x.routine == null ? "" : x.name()));
          case FindTab x ->
            new Tabs.Tab(s.title(x))
                .icon(Symbol.SEARCH)
                .hue(ConnectionColors.hue(s.color(x.id)))
                .busy(x.busy())
                .tooltip(tip(s, x.id, x.place()));
          case TypesTab x ->
            new Tabs.Tab(s.title(x))
                .icon(Symbol.BRACES)
                .hue(ConnectionColors.hue(s.color(x.id)))
                .busy(x.busy())
                .tooltip(tip(
                    s,
                    x.id,
                    FindTab.place(x.container),
                    x.table.map(Table::name).orElse("")));
          case DiagramTab x ->
            new Tabs.Tab(x.tabTitle(s))
                .icon(Symbol.SHAPES)
                .hue(ConnectionColors.hue(s.color(x.id)))
                .busy(x.busy())
                .tooltip(tip(s, x.id, x.database, x.schema, x.tableName));
          case NullabilityTab x ->
            new Tabs.Tab(x.tabTitle(s))
                .icon(Symbol.CHECKMARK_CIRCLE)
                .hue(ConnectionColors.hue(s.color(x.id)))
                .busy(x.busy())
                .tooltip(tip(
                    s,
                    x.id,
                    FindTab.place(x.container),
                    x.table.map(Table::name).orElse("")));
          case AgentsTab x -> new Tabs.Tab(x.tabTitle(s)).icon(Symbol.PLUG_CONNECTED);
        },
        tab -> switch (tab) {
          case null -> s.inMain(group) ? welcome(s, group) : null;
          case TableTab x -> x.view(s, app);
          case ConsoleTab x -> x.view(s, app);
          case MonitorTab x -> x.view(s, app);
          case ViewTab x -> x.content(s, app);
          case TransferTab x -> x.view(s);
          case SyncTab x -> x.view(s, app);
          case RoutineTab x -> x.view(s, app);
          case FindTab x -> x.view(s, app);
          case TypesTab x -> x.view(s, app);
          case DiagramTab x -> x.view(s);
          case NullabilityTab x -> x.view(s, app);
          case AgentsTab x -> x.view(s, modal);
        },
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

  /**
   * The welcome launchpad while no tabs are open, with the window decoration behind HooriDB's
   * mark, quick actions and launchers for saved connections.
   */
  private static El welcome(State s, TabGroups.Group<Tab> group) {
    Theme t = Theme.CURRENT.get();
    var palette = s.palette(group);
    boolean free = !mainDialog(s);
    El hero = col()
        .wFull()
        .align(Style.Align.CENTER)
        .gap(t.space().s())
        .child(Ribbons.behindLogo(t, s.decoration()))
        .child(el().size(48, 48)
            .radius(t.radius().large() + 4)
            .fill(t.surface().band())
            .border(t.size().stroke(), t.border().subtle())
            .center()
            .child(el().size(36, 36).child(HooriDb.appIcon(36, Symbol.DATABASE))))
        .child(label(Label.Variant.TITLE, HooriDb.NAME).margin(t.space().s(), 0, 0, 0))
        .child(label(
                Label.Variant.MUTED,
                s.profiles.isEmpty()
                    ? "Connect a database to browse schemas, inspect data and run queries."
                    : "Open a table from the workspace, or jump straight into a workflow.")
            .wrapText()
            .textAlign(Style.Align.CENTER));

    hero.style().maxWidth = Len.px(800);

    // Two cards a line where they fit, else one a line, so a narrow pane cuts no label.
    El grid = col()
        .wFull()
        .gap(t.space().m())
        .child(row()
            .wFull()
            .wrap()
            .gap(t.space().m())
            .child(welcomeAction(
                t,
                Symbol.ADD,
                "Create a connection",
                "PostgreSQL, MySQL, MariaDB, SQLite, H2 or MongoDB",
                null,
                free && s.canChange() ? s::newConnection : null))
            .child(welcomeAction(
                t,
                Symbol.SEARCH,
                "Quick commands",
                "Search commands and actions",
                new Key("P", Key.CONTROL | Key.SHIFT, false),
                free ? palette::open : null)))
        .child(row()
            .wFull()
            .wrap()
            .gap(t.space().m())
            .child(welcomeAction(
                t,
                Symbol.TABLE,
                "Go to table",
                "Jump to any table, view or saved query",
                new Key("P", Key.CONTROL, false),
                free ? () -> palette.open(GoTo.PREFIX) : null))
            .child(welcomeAction(
                t,
                Symbol.SETTINGS,
                "Preferences",
                "Theme, accent, row density and editor",
                new Key(",", Key.CONTROL, false),
                free && !s.guard.exiting() ? () -> SettingsWindow.open(s) : null)));

    El inner = col().wFull().align(Style.Align.CENTER).gap(t.space().xl()).child(grid);
    inner.style().maxWidth = Len.px(540);

    if (!s.profiles.isEmpty()) {
      inner.child(quickConsole(s, group, free));
    }

    // Centered in the pane, at least as high as it, and scrolled where the pane is lower.
    El page =
        col().wFull().center().padding(t.space().xxl()).gap(t.space().xl()).children(hero, inner);
    page.style().minHeight = Len.percent(1);
    return col()
        .role("status")
        .label("No tabs open")
        .grow(1)
        .minSize(0, 0)
        .scroll()
        .child(page);
  }

  /** The shell's ribbons, spread across the welcome pane and crossing under the 48 px mark. */
  private static final class Ribbons {
    private static final Svg WAVE = lines(false);
    private static final Svg ORBIT = lines(true);

    static El behindLogo(Theme theme, AppShell.Decoration decoration) {
      if (decoration == AppShell.Decoration.PLAIN) {
        return null;
      }
      return El.vector(decoration == AppShell.Decoration.ORBIT ? ORBIT : WAVE)
          .key("welcome-ribbons")
          .absolute(0, -24)
          .wFull()
          .h(96)
          .fit(Image.Fit.FILL)
          .color(theme.accent().edge())
          .opacity(theme.caption().glow() * 0.75f)
          .inert();
    }

    private static Svg lines(boolean orbit) {
      var curves = new StringBuilder();
      for (int i = -6; i <= 6; i++) {
        curves.append("M0 " + (20 + 2 * i) + " C210 " + (156 + 5 * i) + " 590 " + (-60 + 5 * i)
            + " 800 " + (76 + 2 * i));
      }
      return Svg.parse("""
          <svg viewBox="0 0 800 96">
            <defs>
              <linearGradient id="fade" gradientUnits="userSpaceOnUse" x1="0" x2="800">
                <stop offset="0" stop-opacity="0"/>
                <stop offset=".25"/>
                <stop offset=".75"/>
                <stop offset="1" stop-opacity="0"/>
              </linearGradient>
            </defs>
            <g fill="none" stroke="url(#fade)">
              <path id="lines" d="%s"/>
              %s
            </g>
          </svg>
          """.formatted(
                  curves,
                  orbit
                      ? "<use href=\"#lines\" transform=\"translate(0 96) scale(1 -1)\" opacity=\".8\"/>"
                      : ""))
          .monochrome();
    }
  }

  /** Launchers of a console on each of the first saved connections. */
  private static El quickConsole(State s, TabGroups.Group<Tab> group, boolean free) {
    Theme t = Theme.CURRENT.get();
    El chips = row().wFull().wrap().justify(Style.Content.CENTER).gap(t.space().s());
    int limit = Math.min(4, s.profiles.size());
    for (int i = 0; i < limit; i++) {
      ConnectionProfile p = s.profiles.get(i);
      El chip = row()
          .h(t.size().control() + t.space().s())
          .padding(0, t.space().l())
          .gap(t.space().s())
          .align(Style.Align.CENTER)
          .radius(t.radius().medium())
          .fill(t.surface().band())
          .border(t.size().stroke(), t.border().subtle())
          .child(
              p.color() == null
                  ? null
                  : el().size(6, 6).radius(3).fill(ConnectionColors.edge(p.color())))
          .child(Icon.icon(Logos.plain(p.provider()), Icon.Variant.MUTED))
          .child(Tooltip.whenShortened(
              label(Label.Variant.STRONG, State.name(p)).ellipsis().minSize(0, 0), State.name(p)));
      El launcher = Card.pressable(
          chip,
          "Open console on " + State.name(p),
          false,
          free ? () -> s.openConsole(p.id(), group) : null);
      // A long name shortens rather than running past a narrow launchpad.
      launcher.style().maxWidth = Len.percent(1);
      chips.child(launcher);
    }
    return col()
        .wFull()
        .align(Style.Align.CENTER)
        .gap(t.space().s())
        .child(label(Label.Variant.SMALL, "Quick console"))
        .child(chips);
  }

  private static El welcomeAction(
      Theme t, Symbol symbol, String title, String description, Key shortcut, Runnable action) {
    El top = row()
        .wFull()
        .align(Style.Align.CENTER)
        .gap(t.space().s())
        .child(Icon.icon(symbol, Icon.Variant.MUTED))
        .child(label(Label.Variant.STRONG, title).grow(1))
        .child(shortcut == null ? null : Kbd.kbd(shortcut));
    El card = col()
        .grow(1)
        .basis(WELCOME_CARD)
        .padding(t.space().l())
        .gap(t.space().s())
        .radius(t.radius().medium())
        .fill(t.surface().band())
        .border(t.size().stroke(), t.border().subtle())
        .motion(t.motion().feedback(), false)
        .child(top)
        .child(label(Label.Variant.SMALL, description).wrapText());
    return Card.pressable(card, title, false, action);
  }

  /** What a window of tabs is called: its active tab's title. */
  static String title(State s, Tab tab) {
    return switch (tab) {
      case null -> HooriDb.NAME;
      case TableTab x -> s.title(x);
      case ConsoleTab x -> s.title(x);
      case MonitorTab x -> s.title(x);
      case ViewTab x -> s.title(x);
      case TransferTab x -> s.title(x);
      case SyncTab x -> s.title(x);
      case RoutineTab x -> s.title(x);
      case FindTab x -> s.title(x);
      case TypesTab x -> s.title(x);
      case DiagramTab x -> x.tabTitle(s);
      case NullabilityTab x -> x.tabTitle(s);
      case AgentsTab x -> x.tabTitle(s);
    };
  }

  /**
   * A tab's tooltip: its connection's name, which alone of the connection it shows, and where in it
   * the tab is, the names joined by dots; either alone where the other is not known, as for a
   * connection that is gone; null for neither.
   */
  private static String tip(State s, UUID id, String... names) {
    var profile = s.profile(id);
    var where = Arrays.stream(names).filter(x -> !x.isEmpty()).collect(Collectors.joining("."));
    var tip = Stream.of(profile == null ? "" : State.name(profile), where)
        .filter(x -> !x.isEmpty())
        .collect(Collectors.joining(" · "));
    return tip.isEmpty() ? null : tip;
  }

  /** The window of tabs torn off: its title bar over its tabs, whose status lines they show. */
  static El window(State s, TabGroups.Group<Tab> group) {
    App<State> app = app(s, group);
    // What a console of this window asked for, such as a password.
    El asked = s.catalog.dialog(s, group);
    // What its console asks about what may be open in it.
    El question = question(s, group);
    El confirmation = asked == null && question == null ? confirmation(s, group) : null;
    // The menus' commands without the bar, acting on this window's tabs.
    boolean modal = asks(s, group);
    var start = new ArrayList<>(database(s, group));
    El tabs = tabs(s, group, app, modal, start).key("tabs");
    List<Menu.Item> menus = menus(s, group, modal);
    closePalette(s, group, modal);
    return AppShell.appShell(
            icon(), HooriDb.NAME, start, transaction(s, group), s.decoration(), tabs)
        .onKey(keys(Menu.shortcuts(menus), null, s.palette(group), modal, tabs))
        .overlay(asked)
        .overlay(question)
        .overlay(confirmation)
        .overlay(modal ? null : palette(s, group, menus));
  }

  /** The connection of a tab, null for none, as a workspace query's before its first run. */
  private static UUID connection(Tab tab) {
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
      case DiagramTab x -> x.id;
      case NullabilityTab x -> x.id;
      case AgentsTab _ -> null;
    };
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
    var id = connection(group.activeTab());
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

  /** The app's icon before a title bar's title, as the window's. */
  private static El icon() {
    return HooriDb.appIcon((int) Theme.CURRENT.get().space().xxl(), Symbol.DATABASE);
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
    return s.guard.pending instanceof Guard.Pending.Question question
            && sameWindow(group(s, question.tab()), group)
        ? question
        : null;
  }

  /** Whether the two groups of tabs are in one window; a group of a closed tab is null. */
  static boolean sameWindow(TabGroups.Group<Tab> a, TabGroups.Group<Tab> b) {
    return a != null && b != null && a.frame() == b.frame();
  }

  // The tabs of the window where what is guarded asks.
  private static TabGroups.Group<Tab> group(State s, Guard.Guarded guarded) {
    if (guarded instanceof Tab tab) {
      return s.tabs.groupOf(tab);
    }
    if (guarded instanceof Agents) {
      return AgentsTab.group(s);
    }
    return s.tabs.main().active();
  }

  /**
   * Whether the window of these tabs shows a dialog of its own, without making it: a tab's
   * question, a DML preview, what its console in front asks before a statement or its History, or
   * what the catalog asks there.
   */
  static boolean asks(State s, TabGroups.Group<Tab> group) {
    return questioned(s, group) != null
        || group.activeTab() instanceof TableTab table
            && (table.preview != null || table.documentDialog != null || table.conditions.open)
        || group.activeTab() instanceof ConsoleTab console
            && (console.confirming != null || console.preview != null || console.history != null)
        || group.activeTab() instanceof MonitorTab monitor && monitor.asked != null
        || group.activeTab() instanceof ViewTab view && view.asked != null
        || group.activeTab() instanceof SyncTab sync && sync.preview != null
        || group.activeTab() instanceof TransferTab transfer && transfer.dropping != null
        || group.activeTab() instanceof RoutineTab routine && routine.asked != null
        || s.catalog.asks(s, group);
  }

  /**
   * Whether the window of the group shows a question or dialog that its active tab must not leave:
   * its tab's and, for the main window, those the main window shows over all its tabs.
   */
  static boolean waits(State s, TabGroups.Group<Tab> group) {
    var front = group.frame().active(); // the group in front, whose questions the window shows
    if (asks(s, front)) {
      return true;
    }
    return s.inMain(front)
        && (ownDialog(s) || s.dialogs.export != null || s.catalog.dialog(s, front) != null);
  }

  /**
   * What the window's tab in front asks, or null; that of a tab behind another waits until its tab
   * is shown.
   */
  private static El confirmation(State s, TabGroups.Group<Tab> group) {
    if (group.activeTab() instanceof MonitorTab monitor) {
      return monitor.question(s);
    }
    if (group.activeTab() instanceof ViewTab view) {
      return view.preview(s, app(s, group));
    }
    if (group.activeTab() instanceof SyncTab sync) {
      return sync.previewDialog(s, app(s, group));
    }
    if (group.activeTab() instanceof TransferTab transfer) {
      return transfer.dropQuestion(s);
    }
    if (group.activeTab() instanceof RoutineTab routine) {
      return routine.dialog(s, app(s, group));
    }
    if (group.activeTab() instanceof TableTab table) {
      El document = table.documentView(s, app(s, group));
      if (document != null) {
        return document;
      }
      El preview = table.previewDialog(s, app(s, group));
      return preview != null ? preview : table.conditionsDialog(s);
    }
    if (!(group.activeTab() instanceof ConsoleTab console)) {
      return null;
    }
    El asked = console.confirmation(s);
    if (asked != null) {
      return asked;
    }
    El preview = console.preview(s, app(s, group));
    if (preview != null) {
      return preview;
    }
    return console.history == null ? null : console.history.view(s, console, app(s, group));
  }

  /** The app of the window of these tabs. */
  @SuppressWarnings("unchecked") // every window runs an app of the state
  private static App<State> app(State s, TabGroups.Group<Tab> group) {
    return group.window() == null ? s.app : (App<State>) group.window().app();
  }

  /**
   * The workspace: waiting while it loads, then a tree of its folders and connections, or the
   * empty state while it holds none.
   *
   * @param modal whether a dialog is open in the main window, which the notices' buttons wait for
   */
  private static El catalog(State s, boolean modal) {
    Theme t = Theme.CURRENT.get();
    Runnable create = s.canChange() ? s::newConnection : null;
    var c = s.catalog;
    El problem = problem(s);
    El body;
    if (!s.loaded) {
      body = col()
          .role("status")
          .label("Loading connections")
          .grow(1)
          .center()
          .gap(t.space().m())
          .child(Progress.spinner())
          .child(label(Label.Variant.MUTED, "Loading connections…"));
    } else if (!s.workspace().entries().isEmpty()) {
      body = workspace(s);
    } else if (s.loadError == null) {
      body = emptyState(
          Symbol.DATABASE,
          "No connections yet",
          "Connections to your databases will be listed here.",
          button(Button.Variant.PRIMARY, Symbol.ADD, "New connection", create));
    } else {
      body = null;
    }
    El add = Menu.dropdown(
        Button.icon(
            Button.Variant.GHOST, Symbol.ADD, "Add", s.canChange() ? c.adding::toggle : null),
        c.adding,
        List.of(
            Menu.item("New connection…", create).icon(Symbol.ADD),
            Menu.item("New query…", s.canChange() ? s::newQuery : null).icon(Symbol.DOCUMENT),
            Menu.item("New folder…", s.canAddFolder() ? s::newFolder : null).icon(Symbol.FOLDER)));
    return AppShell.sidebar(
        s.decoration(),
        Card.toolbar(WORKSPACE, null, add),
        problem == null ? null : col().padding(t.space().s()).child(problem),
        s.updates.notice == null ? null : update(s, modal),
        body);
  }

  /** The panels of the sidebar that the rail opens, by its items' order. */
  static final int WORKSPACE_PANEL = 0;

  static final int NOTICES_PANEL = 1;

  /** The notices' panel, its title and the rail's item that opens it. */
  private static final String NOTICES = "Notices";

  /**
   * The rail along the main window's left edge: Workspace and Notices, which open in the sidebar,
   * Agents, which opens or raises the Agents tab, and the settings at its bottom. The statement
   * log stays in the status line, which shows whether it is open.
   */
  private static El rail(State s, boolean modal) {
    var notices = Rail.item(Symbol.ALERT, NOTICES);
    if (!s.notices.isEmpty()) {
      boolean failed = s.notices.stream().anyMatch(State.Notice::failure);
      notices = notices.count(
          failed ? Badge.Kind.DANGER : Badge.Kind.WARNING, Integer.toString(s.notices.size()));
    }
    return Rail.rail(
            s.rail,
            "Tool windows",
            Side.LEFT,
            List.of(
                Rail.item(Symbol.DATABASE, WORKSPACE),
                notices,
                Rail.separator(),
                s.agents.railAction(s, modal)),
            List.of(Rail.action(
                Symbol.SETTINGS,
                "Settings",
                modal || s.guard.exiting() ? null : () -> SettingsWindow.open(s))),
            s.panel,
            s::showPanel,
            Rail.options()
                .size(Rail.Size.REGULAR)
                .surface(Rail.Surface.TRANSPARENT)
                .indicator(true))
        .key("rail");
  }

  /**
   * The tabs, beside the sidebar's open panel, or with the sidebar collapsed while none is, at its
   * width, which its divider brings back by a double press or a drag.
   */
  private static El sidebar(State s, boolean modal, El tabs) {
    // Only the panel shown is built.
    El panel = switch (s.panel) {
      case WORKSPACE_PANEL -> catalog(s, modal).key("catalog").label("Catalog");
      case NOTICES_PANEL -> noticesPanel(s);
      default -> null;
    };
    return Split.cards(
        Split.Direction.ROW,
        panel == null ? s.sidebar.collapse(Split.Part.FIRST) : s.sidebar,
        State.DEFAULT_SIDEBAR.collapse(Split.Part.FIRST),
        s::moveSidebar,
        // A collapsed pane leaves the tree: nothing of it is built.
        panel == null ? col().label("Sidebar") : panel,
        160,
        tabs,
        320);
  }

  /** The notices of what finishing something on a console's session did, or that there are none. */
  private static El noticesPanel(State s) {
    return AppShell.sidebar(
            s.decoration(),
            Card.toolbar(NOTICES, null),
            s.notices.isEmpty()
                ? emptyState(
                    Symbol.ALERT,
                    "No notices",
                    "What finishing a console's work reports, as a failed commit, shows here.",
                    null)
                : notices(s))
        .key("notices-panel")
        .label(NOTICES);
  }

  /** Why the workspace could not be read or saved, or null. */
  private static El problem(State s) {
    if (s.loadError != null) {
      // A file that could not be read for another reason is still there: nothing may replace it.
      return Callout.callout(
          Callout.Kind.DANGER,
          "Connections could not be read",
          s.loadError,
          s.canChange() ? new El[0] : new El[] {tryAgain(s::reload)});
    }
    if (s.saveError != null) {
      return Callout.callout(
          Callout.Kind.DANGER, "Connections could not be saved", s.saveError, tryAgain(s::persist));
    }
    return null;
  }

  /** The tree of folders and connections, with its menu, and what the catalog says below it. */
  private static El workspace(State s) {
    Theme t = Theme.CURRENT.get();
    var c = s.catalog;
    El tree = Tree.tree(
            new CatalogModel(t, s),
            new Tree.Options<Node>()
                .open(
                    node -> node instanceof Node.Folder f
                        ? s.folderOpen(f.id())
                        : c.open.contains(node),
                    (node, open) -> c.toggle(s, node, open))
                .select(s.selected, node -> {
                  c.clearSearch();
                  s.selected = node;
                })
                .onActivate(node -> c.activate(s, node))
                // A table opens its tab: reading its columns and keys would hold its first rows.
                .toggleOnDoublePress(node -> !(node instanceof Node.OfTable))
                .drag(
                    c.dragging,
                    CatalogTree::canDrag,
                    move -> CatalogTree.canDrop(s, move),
                    move -> CatalogTree.dropped(s, move)))
        .key("connections")
        .label(WORKSPACE);
    // Keep text input active while the tree has focus. On X11, turning it on at the first key
    // can lose that character.
    tree.onText(input -> c.type(s, input, tree.onTypeAhead())).onFocusIn(c::clearSearch);
    // Shift+Enter on a view opens its definition, as Enter opens its rows.
    tree.onKeyFirst(k -> {
      if (k.name().equals("Escape")) {
        c.clearSearch();
      }
      if (k.name().equals("Enter")
          && k.modifiers() == Key.SHIFT
          && s.selected instanceof Node.OfTable(var id, var table)
          && table.kind().view()) {
        s.openView(id, table);
        return true;
      }
      return false;
    });
    // Its items only while it is open: Move to walks the workspace for each folder.
    var items = c.menu.isOpen() ? c.items(s, s.selected) : List.<Menu.Item>of();
    El body = Card.inset(Menu.contextMenu(tree, c.menu, items));
    El callout = c.callout(s);
    if (callout == null) {
      return body;
    }
    return col()
        .grow(1)
        .child(body)
        .child(col().padding(0, t.space().s(), t.space().s(), t.space().s()).child(callout));
  }

  /**
   * The notices of what finishing something on a console's session did, the newest first, each
   * until dismissed: a failure as a danger, a warning as such. They scroll in a region of bounded
   * height above the tree, with Dismiss all where there are several.
   */
  private static El notices(State s) {
    Theme t = Theme.CURRENT.get();
    int shown = s.notices.getLast().number(); // the newest this view shows
    var list = col().gap(t.space().s()).key("notices").label(NOTICES);
    for (var notice : s.notices.reversed()) {
      list.child(Callout.callout(
              notice.failure() ? Callout.Kind.DANGER : Callout.Kind.WARNING,
              notice.connection() + " · " + notice.statement(),
              Callout.options().text(notice.what()).onClose(() -> s.dismiss(notice)))
          .key("notice-" + notice.number()));
    }
    return col()
        .grow(1)
        .minSize(0, 0)
        .gap(t.space().s())
        .padding(t.space().s())
        .child(
            s.notices.size() > 3
                ? row()
                    .child(button(
                            Button.Variant.SECONDARY,
                            "Dismiss all",
                            // Those shown: a notice that comes before the press stays.
                            () -> s.dismissUpTo(shown))
                        .key("dismiss-all"))
                : null)
        .child(list.scroll().grow(1).minSize(0, 0));
  }

  /**
   * The notice of updates, apart from those of the consoles' sessions: what is ready or available,
   * or what became of the last update. Its buttons wait while a dialog is open.
   */
  private static El update(State s, boolean modal) {
    Theme t = Theme.CURRENT.get();
    var notice = s.updates.notice;
    El act = null;
    if (notice.act() != null) {
      var variant = notice.primary() ? Button.Variant.PRIMARY : Button.Variant.SECONDARY;
      act = button(variant, notice.act(), modal ? null : notice.action()).key("update-act");
    }
    var options = Callout.options().text(notice.text());
    if (notice.kind() == Callout.Kind.INFO) {
      options.variant(Callout.Variant.NEUTRAL);
    }
    if ("Dismiss".equals(notice.dismiss())) {
      options.onClose(modal ? null : s.updates::dismiss);
      if (act != null) {
        options.actions(act);
      }
    } else {
      El dismiss = button(
              Button.Variant.SECONDARY, notice.dismiss(), modal ? null : s.updates::dismiss)
          .key("update-dismiss");
      options.actions(act, dismiss);
    }
    El callout = Callout.callout(notice.kind(), notice.title(), options).key("update");
    var details = notice.details();
    if (details != null) {
      El changes = updateChanges(notice.title(), details, s.zone);
      callout = Tooltip.tooltip(callout, () -> changes);
    }
    return col().padding(t.space().s()).child(callout);
  }

  /** What an offered update brings, for its notice's tooltip. */
  private static El updateChanges(String title, Updates.Details details, ZoneId zone) {
    Theme t = Theme.CURRENT.get();
    var changes = details.changes();
    var date = Format.DATE.text(LocalDate.ofInstant(details.published(), zone));
    var header = col()
        .gap(t.space().xs())
        .child(label(Label.Variant.HEADING, title).wrapText())
        .child(label(Label.Variant.SMALL, details.version() + " · " + date).wrapText());
    El body = col().w(t.size().tooltip()).gap(t.space().s()).child(header);
    if (details.highlights() != null) {
      body.child(Markdown.fragment(details.highlights(), Markdown.options()));
      int more = changes.count() - changes.highlights().size();
      if (more > 0) {
        body.child(label(
                Label.Variant.NORMAL,
                "Plus " + more + (more == 1 ? " more change." : " more changes."))
            .wrapText());
      }
    }
    String counts = changes.count()
        + (changes.count() == 1 ? " change" : " changes")
        + " from "
        + changes.contributors()
        + (changes.contributors() == 1 ? " contributor" : " contributors");
    return body.child(label(Label.Variant.MUTED, counts).wrapText());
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

  private static El tryAgain(Runnable action) {
    return button(Button.Variant.SECONDARY, "Try again", action);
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
    var tabs = s.guarded(null).stream().filter(t -> t.atStake(Guard.Scope.BOTH)).toList();
    if (tabs.isEmpty()) {
      return null;
    }
    int consoles = 0;
    int tables = 0;
    int routines = 0;
    int views = 0;
    int copies = 0;
    boolean run = false;
    int agentTx = 0;
    for (var tab : tabs) {
      switch (tab) {
        case ConsoleTab _ -> consoles++;
        case TableTab _ -> tables++;
        case RoutineTab _ -> routines++;
        case ViewTab _ -> views++;
        case TransferTab _ -> copies++;
        case FileRunDialog _ -> run = true;
        case Agents a -> agentTx = a.openTransactionCount();
      }
    }
    var first = tabs.getFirst();
    boolean asking = modal || asks(s, group(s, first));
    return StatusBar.item(
            Badge.Kind.WARNING,
            Symbol.LOCK_OPEN,
            uncommitted(consoles, tables, routines, views, copies, run, agentTx),
            asking ? null : () -> first.show(s))
        .key("uncommitted");
  }

  /**
   * What the consoles, tables, routines, views, copies of tables, a file's run and agent
   * transactions that may hold uncommitted work, or run, say.
   */
  private static String uncommitted(
      int consoles, int tables, int routines, int views, int copies, boolean run, int agentTx) {
    int n = consoles + tables + routines + views + copies;
    if (n == 0 && !run && agentTx > 0) {
      return agentTx == 1
          ? "1 agent transaction may hold uncommitted work"
          : agentTx + " agent transactions may hold uncommitted work";
    }
    if (n == 0 && agentTx == 0) {
      return "A file that runs in one transaction holds uncommitted work";
    }
    var alike = run || agentTx > 0 ? null : alike(n, consoles, tables, routines, views, copies);
    return alike != null ? alike : mixed(n, run, agentTx);
  }

  // What tabs of several kinds, a file's run and agent transactions at stake say together.
  private static String mixed(int n, boolean run, int agentTx) {
    var parts = new ArrayList<String>(3);
    if (n > 0) {
      parts.add(n + (n == 1 ? " tab" : " tabs"));
    }
    if (run) {
      parts.add("a file's run");
    }
    if (agentTx > 0) {
      parts.add(agentTx == 1 ? "1 agent transaction" : agentTx + " agent transactions");
    }
    return String.join(" and ", parts) + " may hold uncommitted work";
  }

  // What the n tabs at stake say where all of them are of one kind; null where they are not.
  private static String alike(
      int n, int consoles, int tables, int routines, int views, int copies) {
    if (n == consoles) {
      return consoles + (consoles == 1 ? " console may" : " consoles may")
          + " hold uncommitted work";
    }
    if (n == tables) {
      return tables + (tables == 1 ? " table has" : " tables have") + " uncommitted changes";
    }
    if (n == routines) {
      return routines + (routines == 1 ? " routine has" : " routines have") + " unsaved edits";
    }
    if (n == views) {
      return views + (views == 1 ? " view has" : " views have") + " edits not saved";
    }
    if (n == copies) {
      return copies == 1 ? "A copy of tables runs" : copies + " copies of tables run";
    }
    return null;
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

  /**
   * Find: opens the search of the scope these tabs know, else asks the palette for one where a
   * connection has its databases read; null where neither can be.
   */
  private static Runnable findIn(State s, TabGroups.Group<Tab> group, boolean modal) {
    var scope = s.findScope(group);
    if (scope.isPresent()) {
      return () -> s.openFind(scope.get().id(), scope.get().scope(), group);
    }
    return !modal && FindIn.any(s) ? () -> FindIn.ask(s, group) : null;
  }

  /**
   * Only what does something today: a new connection, a console, the drivers, the settings, the
   * tabs of the window, quitting, the palette, where the focus goes, and About. They are the
   * commands of the palette too, and their keys act in the window of these tabs, with or without
   * its bar.
   *
   * @param modal whether a dialog is open, which the palette waits for
   */
  static List<Menu.Item> menus(State s, TabGroups.Group<Tab> group, boolean modal) {
    var palette = s.palette(group);
    var console = s.consoleFor(group);
    var copied = s.transferFor(group);
    Runnable find = findIn(s, group, modal);
    var exported = s.exportFor(group);
    var viewed = s.viewFor(group);
    var typed = s.typesFor(group);
    var diagram = DiagramTab.targetFor(s, group);
    var nullability = NullabilityTab.targetFor(s, group);
    var compare = modal ? null : s.compareFor(group);
    // What opens a dialog of the main window waits for the one open there, from every window.
    boolean free = !mainDialog(s);
    var export = s.dataExportFor(group);
    var into = s.importFor(group);
    Runnable close = group.activeTab() == null ? null : () -> s.closeTab(group);
    boolean several = group.tabs().size() > 1;
    boolean tree = s.inMain(group) && s.loaded && !s.workspace().entries().isEmpty();
    return List.of(
        Menu.submenu(
            "File",
            List.of(
                Menu.item(
                        "New connection…",
                        free && s.canChange() ? inMain(s, s::newConnection) : null)
                    .icon(Symbol.ADD),
                Menu.item("New query…", free && s.canChange() ? inMain(s, s::newQuery) : null)
                    .icon(Symbol.DOCUMENT),
                Menu.item("New folder…", free && s.canAddFolder() ? inMain(s, s::newFolder) : null)
                    .icon(Symbol.FOLDER),
                Menu.item(
                        "New console", console == null ? null : () -> s.openConsole(console, group))
                    .icon(Symbol.CODE)
                    .shortcut(Key.CONTROL, "N"),
                Menu.item(
                        "Server monitor",
                        console == null || !s.canMonitor(console)
                            ? null
                            : () -> s.openMonitor(console, group))
                    .icon(Symbol.SERVER),
                Menu.item(CatalogTree.EXPORT, free && export != null ? inMain(s, export) : null)
                    .icon(Symbol.ARROW_EXPORT_LTR),
                Menu.item(CatalogTree.IMPORT, free && into != null ? inMain(s, into) : null)
                    .icon(Symbol.ARROW_IMPORT),
                Menu.item(
                        "Copy tables…",
                        copied == null
                            ? null
                            : () -> s.openTransfer(copied.id(), copied.container(), group))
                    .icon(Symbol.COPY),
                Menu.item(
                        SyncTab.COMPARE_DATA,
                        compare == null
                            ? null
                            : () -> s.openSync(compare.id(), compare.table(), group))
                    .icon(Symbol.ARROW_SYNC),
                Menu.item(
                        "Run SQL file…",
                        free && console != null && s.canRunFile(console)
                            ? inMain(s, () -> s.openFileRun(console, ""))
                            : null)
                    .icon(Symbol.DOCUMENT),
                Menu.item("Find…", find).icon(Symbol.SEARCH).shortcut(Key.CONTROL | Key.SHIFT, "F"),
                Menu.item(
                        "Export to SQL…",
                        free && exported != null
                            ? inMain(s, () -> s.openExport(exported.id(), exported.container()))
                            : null)
                    .icon(Symbol.ARROW_EXPORT_LTR),
                Menu.item(
                        "New view…",
                        exported != null && !s.readOnly(exported.id())
                            ? inMain(s, () -> s.newView(exported.id(), exported.container()))
                            : null)
                    .icon(Symbol.EYE),
                Menu.item(
                        TypesTab.TITLE,
                        typed == null
                            ? null
                            : () ->
                                s.openTypes(typed.id(), typed.container(), typed.table(), group))
                    .icon(Symbol.BRACES),
                Menu.item(
                        DiagramTab.TITLE,
                        diagram == null ? null : () -> DiagramTab.open(s, diagram, group))
                    .icon(Symbol.SHAPES),
                Menu.item(
                        NullabilityTab.TITLE,
                        nullability == null
                            ? null
                            : () -> NullabilityTab.open(s, nullability, group))
                    .icon(Symbol.CHECKMARK_CIRCLE),
                Menu.item(
                        "View definition",
                        viewed == null
                            ? null
                            : () ->
                                s.openView(viewed.id(), viewed.view(), group, ViewTab.Then.NOTHING))
                    .icon(Symbol.CODE),
                Menu.item(
                        "History…",
                        !modal && group.activeTab() instanceof ConsoleTab c && c.id != null
                            ? c::openHistory
                            : null)
                    .icon(Symbol.HISTORY),
                Menu.item("Settings…", s.guard.exiting() ? null : () -> SettingsWindow.open(s))
                    .icon(Symbol.SETTINGS)
                    .shortcut(Key.CONTROL, ","),
                Menu.separator(),
                Menu.item("Close tab", close).icon(Symbol.DISMISS).shortcut(Key.CONTROL, "W"),
                Menu.separator(),
                Menu.item("Exit", s::quit))),
        ConsoleView.editMenu(app(s, group), group.activeTab(), modal),
        Menu.submenu(
            "View",
            List.of(
                Menu.item("Command palette…", modal ? null : palette::open)
                    .icon(Symbol.SEARCH)
                    .shortcut(Key.CONTROL | Key.SHIFT, "P"),
                Menu.item("Statement log", inMain(s, () -> s.statements.panel.toggle(s)))
                    .icon(Symbol.TEXT_BULLET_LIST_LTR)
                    .checked(s.statements.panel.open()))),
        ConsoleView.queryMenu(s, group.activeTab(), modal),
        Menu.submenu(
            "Go",
            List.of(
                Menu.item("Go to table…", modal ? null : () -> palette.open(GoTo.PREFIX))
                    .icon(Symbol.TABLE)
                    .shortcut(Key.CONTROL, "P"),
                Menu.separator(),
                // The kit's tabs take these keys first; Page Down shows, as it says the direction.
                Menu.item("Next tab", several ? () -> s.nextTab(group, 1) : null)
                    .shortcut(Key.CONTROL, "PageDown")
                    .alsoShortcut(Key.CONTROL, "Tab"),
                Menu.item("Previous tab", several ? () -> s.nextTab(group, -1) : null)
                    .shortcut(Key.CONTROL, "PageUp")
                    .alsoShortcut(Key.CONTROL | Key.SHIFT, "Tab"),
                Menu.separator(),
                Menu.item(WORKSPACE, tree ? () -> focusTree(s) : null).shortcut(Key.CONTROL, "0"),
                Menu.item("Tab content", close == null ? null : () -> focusContent(s, group))
                    .shortcut(Key.CONTROL, "1"))),
        Menu.submenu(
            "Help",
            List.of(
                Menu.item(
                    "Restart to update",
                    free && s.updates.ready != null && !s.guard.exiting()
                        ? s::restartToUpdate
                        : null),
                Menu.separator(),
                Menu.item(
                    "About HooriDB", free ? inMain(s, () -> s.dialogs.about = true) : null))));
  }

  /** Opens a dialog of the main window and brings that window forward, as it may lie behind. */
  private static Runnable inMain(State s, Runnable open) {
    return () -> {
      open.run();
      var window = s.app.windows().of(s.app);
      if (window != null) {
        window.raise();
      }
    };
  }

  /**
   * Whether a dialog of the main window is open: its own, or one that its console or the catalog
   * asks there.
   */
  private static boolean mainDialog(State s) {
    return s.dialogs.dialog != null
        || s.dialogs.deleting != null
        || s.dialogs.folderDialog != null
        || s.dialogs.queryDialog != null
        || s.dialogs.about
        || s.dialogs.fileRun != null && s.dialogs.fileRun.shown()
        || s.dialogs.export != null
        || s.dialogs.dataExport != null
        || s.dialogs.table != null
        || s.dialogs.importing != null
        || asks(s, s.tabs.main().active());
  }

  /** Gives the focus to the tree of the workspace. */
  private static void focusTree(State s) {
    if (s.panel != WORKSPACE_PANEL) {
      // The tree is built only while Workspace is open: open it, and focus it once it is built.
      s.panel = WORKSPACE_PANEL;
      s.app.invalidate();
      s.app.after(0, () -> focusTree(s));
      return;
    }
    focus(s.app, find(s.app.tree(), "connections"));
  }

  /** What a tab's menu has besides the kit's: Reveal in Workspace, where the tree shows the tab. */
  static List<Menu.Item> tabMenu(State s, Tab tab) {
    var node = shown(tab);
    return node == null
        ? List.of()
        : List.of(
            Menu.item("Reveal in " + WORKSPACE, () -> reveal(s, node)).icon(Symbol.PANEL_LEFT));
  }

  // The tree's node of what the tab shows: its query, diagram, table or view, else its connection.
  private static Node shown(Tab tab) {
    if (tab instanceof ConsoleTab console && console.queryId != null) {
      return new Node.Query(console.queryId);
    }
    if (tab.diagramId() != null) {
      return new Node.Diagram(tab.diagramId());
    }
    if (tab instanceof TableTab table) {
      return new Node.OfTable(table.id, table.table);
    }
    if (tab instanceof ViewTab view && view.view != null) {
      return new Node.OfTable(view.id, view.view);
    }
    var id = State.connectionOf(tab);
    return id == null ? null : new Node.Connection(id);
  }

  // Selects the node in the main window's tree, opening what holds it, and focuses the tree; a
  // table of a connection not connected, its connection.
  private static void reveal(State s, Node node) {
    if (node instanceof Node.OfTable table && s.catalog.connected(table.id())) {
      s.catalog.reveal(s, table, null);
    } else {
      var at = node instanceof Node.OfTable ? new Node.Connection(node.id()) : node;
      for (var folder : s.workspace().path(at.id())) {
        s.openFolder(folder.id(), true);
      }
      s.selected = at;
    }
    var window = s.app.windows().of(s.app);
    if (window != null) {
      window.raise();
    }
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
