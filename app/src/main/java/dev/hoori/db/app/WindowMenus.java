package dev.hoori.db.app;

import com.rethinkj.ui.App;
import com.rethinkj.ui.Key;
import com.rethinkj.ui.kit.Menu;
import com.rethinkj.ui.kit.Symbol;
import com.rethinkj.ui.kit.TabGroups;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * A dialog in this window keeps the palette closed. Actions that open a main-window dialog
 * also check that window, even when invoked from a detached tab.
 */
record WindowMenus(State s, TabGroups.Group<Tab> group, boolean modal, boolean mainFree) {
  List<Menu.Item> items(App<State> app, Runnable focusTree, Runnable focusContent) {
    return List.of(
        file(),
        ConsoleView.editMenu(app, group.activeTab(), modal),
        view(),
        ConsoleView.queryMenu(s, group.activeTab(), modal),
        go(focusTree, focusContent),
        help());
  }

  private Menu.Item file() {
    var connection = s.consoleFor(group);
    var schema = s.exportFor(group);
    var compare = modal ? null : s.compareFor(group);
    return Menu.submenu(
        "File",
        List.of(
            Menu.item("New connection…", mainDialog(s.canChange() ? s::newConnection : null))
                .icon(Symbol.ADD),
            Menu.item("New query…", mainDialog(s.canChange() ? s::newQuery : null))
                .icon(Symbol.DOCUMENT),
            Menu.item("New folder…", mainDialog(s.canAddFolder() ? s::newFolder : null))
                .icon(Symbol.FOLDER),
            Menu.item("New console", on(connection, id -> s.openConsole(id, group)))
                .icon(Symbol.CODE)
                .shortcut(Key.CONTROL, "N"),
            Menu.item("Server monitor", monitor(connection)).icon(Symbol.SERVER),
            Menu.item(CatalogTree.EXPORT, mainDialog(s.dataExportFor(group)))
                .icon(Symbol.ARROW_EXPORT_LTR),
            Menu.item(CatalogTree.IMPORT, mainDialog(s.importFor(group))).icon(Symbol.ARROW_IMPORT),
            Menu.item(
                    "Copy tables…",
                    on(
                        s.transferFor(group),
                        target -> s.openTransfer(target.id(), target.container(), group)))
                .icon(Symbol.COPY),
            Menu.item(
                    SyncTab.COMPARE_DATA,
                    on(compare, target -> s.openSync(target.id(), target.table(), group)))
                .icon(Symbol.ARROW_SYNC),
            Menu.item("Run SQL file…", runFile(connection)).icon(Symbol.DOCUMENT),
            Menu.item("Find…", find()).icon(Symbol.SEARCH).shortcut(Key.CONTROL | Key.SHIFT, "F"),
            Menu.item(
                    "Export to SQL…",
                    mainDialog(on(schema, target -> s.openExport(target.id(), target.container()))))
                .icon(Symbol.ARROW_EXPORT_LTR),
            Menu.item("New view…", newView(schema)).icon(Symbol.EYE),
            Menu.item(
                    TypesTab.TITLE,
                    on(
                        s.typesFor(group),
                        target ->
                            s.openTypes(target.id(), target.container(), target.table(), group)))
                .icon(Symbol.BRACES),
            Menu.item(
                    DiagramTab.TITLE,
                    on(DiagramTab.targetFor(s, group), target -> DiagramTab.open(s, target, group)))
                .icon(Symbol.SHAPES),
            Menu.item(
                    NullabilityTab.TITLE,
                    on(
                        NullabilityTab.targetFor(s, group),
                        target -> NullabilityTab.open(s, target, group)))
                .icon(Symbol.CHECKMARK_CIRCLE),
            Menu.item(
                    "View definition",
                    on(
                        s.viewFor(group),
                        target ->
                            s.openView(target.id(), target.view(), group, ViewTab.Then.NOTHING)))
                .icon(Symbol.CODE),
            Menu.item("History…", history()).icon(Symbol.HISTORY),
            Menu.item("Settings…", s.guard.exiting() ? null : () -> SettingsWindow.open(s))
                .icon(Symbol.SETTINGS)
                .shortcut(Key.CONTROL, ","),
            Menu.separator(),
            Menu.item("Close tab", group.activeTab() == null ? null : () -> s.closeTab(group))
                .icon(Symbol.DISMISS)
                .shortcut(Key.CONTROL, "W"),
            Menu.separator(),
            Menu.item("Exit", s::quit)));
  }

  /** A missing target disables the same command in the palette and on the menu. */
  private static <T> Runnable on(T target, Consumer<T> action) {
    return target == null ? null : () -> action.accept(target);
  }

  private Runnable monitor(UUID connection) {
    return connection != null && s.canMonitor(connection)
        ? () -> s.openMonitor(connection, group)
        : null;
  }

  private Runnable runFile(UUID connection) {
    return mainFree && connection != null && s.canRunFile(connection)
        ? inMain(() -> s.openFileRun(connection, ""))
        : null;
  }

  private Runnable newView(State.Exported schema) {
    return schema != null && !s.readOnly(schema.id())
        ? inMain(() -> s.newView(schema.id(), schema.container()))
        : null;
  }

  private Runnable history() {
    return !modal && group.activeTab() instanceof ConsoleTab console && console.id != null
        ? console::openHistory
        : null;
  }

  private Runnable find() {
    var scope = s.findScope(group);
    if (scope.isPresent()) {
      var target = scope.get();
      return () -> s.openFind(target.id(), target.scope(), group);
    }
    return !modal && FindIn.any(s) ? () -> FindIn.ask(s, group) : null;
  }

  private Menu.Item view() {
    return Menu.submenu(
        "View",
        List.of(
            Menu.item("Command palette…", modal ? null : s.palette(group)::open)
                .icon(Symbol.SEARCH)
                .shortcut(Key.CONTROL | Key.SHIFT, "P"),
            Menu.item("Statement log", inMain(() -> s.statements.panel.toggle(s)))
                .icon(Symbol.TEXT_BULLET_LIST_LTR)
                .checked(s.statements.panel.open())));
  }

  private Menu.Item go(Runnable focusTree, Runnable focusContent) {
    boolean several = group.tabs().size() > 1;
    boolean tree = s.inMain(group) && s.loaded && !s.workspace().entries().isEmpty();
    var palette = s.palette(group);
    return Menu.submenu(
        "Go",
        List.of(
            Menu.item("Go to table…", modal ? null : () -> palette.open(GoTo.PREFIX))
                .icon(Symbol.TABLE)
                .shortcut(Key.CONTROL, "P"),
            Menu.separator(),
            Menu.item("Next tab", several ? () -> s.nextTab(group, 1) : null)
                .shortcut(Key.CONTROL, "PageDown")
                .alsoShortcut(Key.CONTROL, "Tab"),
            Menu.item("Previous tab", several ? () -> s.nextTab(group, -1) : null)
                .shortcut(Key.CONTROL, "PageUp")
                .alsoShortcut(Key.CONTROL | Key.SHIFT, "Tab"),
            Menu.separator(),
            Menu.item(Sidebar.WORKSPACE, tree ? focusTree : null).shortcut(Key.CONTROL, "0"),
            Menu.item("Tab content", group.activeTab() == null ? null : focusContent)
                .shortcut(Key.CONTROL, "1")));
  }

  private Menu.Item help() {
    boolean restart = mainFree && s.updates.ready != null && !s.guard.exiting();
    return Menu.submenu(
        "Help",
        List.of(
            Menu.item("Restart to update", restart ? s::restartToUpdate : null),
            Menu.separator(),
            Menu.item("About HooriDB", mainDialog(() -> s.dialogs.about = true))));
  }

  private Runnable mainDialog(Runnable action) {
    return mainFree && action != null ? inMain(action) : null;
  }

  private Runnable inMain(Runnable action) {
    return () -> {
      action.run();
      s.raise(s.tabs.main().active());
    };
  }
}
