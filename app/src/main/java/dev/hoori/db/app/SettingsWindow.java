package dev.hoori.db.app;

import static com.rethinkj.ui.El.col;
import static com.rethinkj.ui.El.row;
import static com.rethinkj.ui.kit.Button.Variant.GHOST;
import static com.rethinkj.ui.kit.Button.Variant.SECONDARY;
import static com.rethinkj.ui.kit.Button.button;
import static com.rethinkj.ui.kit.Group.group;
import static com.rethinkj.ui.kit.Label.label;
import static com.rethinkj.ui.kit.NavList.navList;
import static com.rethinkj.ui.kit.Section.section;
import static com.rethinkj.ui.kit.TitleBar.titleBar;

import com.rethinkj.ui.App;
import com.rethinkj.ui.El;
import com.rethinkj.ui.Key;
import com.rethinkj.ui.Style;
import com.rethinkj.ui.kit.AppIcon;
import com.rethinkj.ui.kit.Badge;
import com.rethinkj.ui.kit.Button;
import com.rethinkj.ui.kit.Callout;
import com.rethinkj.ui.kit.Card;
import com.rethinkj.ui.kit.Divider;
import com.rethinkj.ui.kit.EmptyState;
import com.rethinkj.ui.kit.Group;
import com.rethinkj.ui.kit.Icon;
import com.rethinkj.ui.kit.Label;
import com.rethinkj.ui.kit.NavList;
import com.rethinkj.ui.kit.Symbol;
import com.rethinkj.ui.kit.TextField;
import com.rethinkj.ui.kit.Theme;
import com.rethinkj.ui.kit.Tooltip;
import com.rethinkj.ui.window.Window;
import com.rethinkj.ui.window.Windows;
import dev.hoori.db.core.connection.Settings;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;

/**
 * The modeless settings window over the shared {@link State}: one at a time, opened or raised by
 * File → Settings…, Control+, or the command palette. Provides live cross-page search, a
 * modified-only filter, grouped navigation with change counts, breadcrumb and back/forward page
 * history, and immediate apply for every setting.
 */
final class SettingsWindow {

  static final String TITLE = "Settings";
  private static final String APPLICATION = "Application";
  private static final String EDITOR_GROUP = "Editor & Code";
  private static final String DATABASES_GROUP = "Databases";
  private static final String TOOLS_GROUP = "Tools";
  private static final String SEARCH_KEY = "settings-search";
  private static final String DRIVERS_SEARCH_TEXT =
      "databases drivers jdbc postgresql mariadb mysql mongodb maven central download delete versions";
  private static final String AGENTS_EXTRA_SEARCH_TEXT =
      "tools agents mcp authentication bearer token regenerate claude code global json snippet";

  /** The pages in the order of the grouped navigation sidebar. */
  enum Page {
    GENERAL(APPLICATION, Symbol.SETTINGS, "General", "Updates and release channel"),
    APPEARANCE(APPLICATION, Symbol.WINDOW, "Appearance", "Theme, accent color and row density"),
    EDITOR(EDITOR_GROUP, Symbol.CODE, "Editor", "SQL editing and completion preferences"),
    TYPESCRIPT(
        EDITOR_GROUP,
        Symbol.BRACES,
        "TypeScript types",
        "Code style and sampling defaults for generated TypeScript"),
    DATABASES(
        DATABASES_GROUP,
        Symbol.DATABASE,
        DATABASES_GROUP,
        "Connection defaults, consoles and data display"),
    IMPORT_EXPORT(
        DATABASES_GROUP,
        Symbol.ARROW_EXPORT_LTR,
        "Import & export",
        "CSV / TSV defaults, batch sizes and SQL dump options"),
    DRIVERS(DATABASES_GROUP, Symbol.CUBE, "Drivers", "Manage downloaded JDBC and MongoDB drivers"),
    HISTORY_AND_LOG(
        TOOLS_GROUP,
        Symbol.HISTORY,
        "History & log",
        "Console history, statement logging and server monitor"),
    AGENTS(
        TOOLS_GROUP,
        Symbol.PLUG_CONNECTED,
        "Agents",
        "Local MCP server, authentication and client snippets");

    final String group;
    final Symbol icon;
    final String title;
    final String subtitle;

    Page(String group, Symbol icon, String title, String subtitle) {
      this.group = group;
      this.icon = icon;
      this.title = title;
      this.subtitle = subtitle;
    }
  }

  /** Matches for the current filter across all setting rows and the two non-row pages. */
  private record Hits(List<SettingsRows.Row<?>> rows, boolean drivers, boolean agentsExtra) {

    int count(Page page) {
      int n = 0;
      for (var row : rows) {
        if (row.page() == page) {
          n++;
        }
      }
      if ((page == Page.DRIVERS && drivers) || (page == Page.AGENTS && agentsExtra)) {
        n++;
      }
      return n;
    }

    boolean has(Page page) {
      return count(page) > 0;
    }

    int total() {
      return rows.size() + (drivers ? 1 : 0) + (agentsExtra ? 1 : 0);
    }

    List<SettingsRows.Row<?>> rowsOf(Page page) {
      return rows.stream().filter(r -> r.page() == page).toList();
    }
  }

  /** A selectable entry in the sidebar navigation list: either All results or a specific page. */
  private sealed interface NavTarget {
    record AllResults() implements NavTarget {}

    record OfPage(Page page) implements NavTarget {}
  }

  final SettingsRows.Inputs inputs = new SettingsRows.Inputs();
  private Windows.Handle handle;
  private App<State> windowApp;
  private Page page = Page.GENERAL;
  private String query = "";
  private boolean modifiedOnly;
  private boolean allResults;
  private final List<Page> history = new ArrayList<>(List.of(Page.GENERAL));
  private int historyIndex;
  private DriversPanel drivers;

  private SettingsWindow() {}

  /** Opens the settings window, or raises the open one. */
  static void open(State s) {
    open(s, null);
  }

  /** Opens the settings window (switching to {@code initial} if given), or raises the open one. */
  static void open(State s, Page initial) {
    var open = s.dialogs.settings;
    if (open != null && open.handle != null && open.handle.isOpen()) {
      if (initial != null) {
        open.jumpTo(s, initial);
      }
      open.handle.raise();
      return;
    }
    var window = new SettingsWindow();
    if (initial != null) {
      window.page = initial;
      window.history.set(0, initial);
    }
    s.dialogs.settings = window;
    if (window.page == Page.DRIVERS) {
      window.openDrivers(s);
    }
    window.launch(s);
  }

  /**
   * Cancels active driver downloads and version reads when HooriDB exits or the window closes.
   * Keeps the panel while a driver deletion is still running so {@link #deletingDriver()} stays
   * accurate.
   */
  void closeDrivers() {
    if (drivers != null) {
      drivers.close();
      if (!drivers.deleting()) {
        drivers = null;
      }
    }
  }

  /** The Drivers page while it is open or deletes, or null; the taskbar shows its downloads. */
  DriversPanel drivers() {
    return drivers;
  }

  /** Whether a driver deletion is currently running inside the Drivers page. */
  boolean deletingDriver() {
    return drivers != null && drivers.deleting();
  }

  private void openDrivers(State s) {
    if (s.guard.exiting()) {
      return;
    }
    if (drivers == null) {
      drivers = DriversPanel.open(s);
    } else {
      drivers.refresh(s);
    }
  }

  private void launch(State s) {
    windowApp = new App<>(s, this::view).provide(Theme.CURRENT, st -> st.theme);
    windowApp.textRendering(s.app.textRendering());
    handle = s.app
        .windows()
        .open(
            TITLE,
            980,
            660,
            Window.options().frameless().minimumSize(820, 440).icon(HooriDb.ICON),
            windowApp);
    handle.onCloseRequest(() -> {
      if (deletingDriver()) {
        s.tell("Wait for the driver deletion to finish.");
        return;
      }
      handle.close();
    });
    handle.onClosed(() -> {
      closeDrivers();
      if (s.dialogs.settings == this) {
        s.dialogs.settings = null;
      }
    });
  }

  private boolean filtering() {
    return !query.isBlank() || modifiedOnly;
  }

  private List<String> searchTokens() {
    var trimmed = query.trim().toLowerCase(Locale.ROOT);
    if (trimmed.isEmpty()) {
      return List.of();
    }
    return List.of(trimmed.split("\\s+"));
  }

  private void searchChanged(String next) {
    if (next.equals(query)) {
      return;
    }
    inputs.closeMenus();
    query = next;
    allResults = filtering();
  }

  private void modifiedChanged(boolean on) {
    if (on == modifiedOnly) {
      return;
    }
    inputs.closeMenus();
    modifiedOnly = on;
    allResults = filtering();
  }

  private void clearFilters() {
    inputs.closeMenus();
    query = "";
    modifiedOnly = false;
    allResults = false;
  }

  private void jumpTo(State s, Page target) {
    clearFilters();
    select(s, target, true);
  }

  private void select(State s, Page next, boolean recordHistory) {
    allResults = false;
    if (next == page) {
      if (next == Page.DRIVERS) {
        openDrivers(s);
      }
      return;
    }
    inputs.closeMenus();
    if (drivers != null) {
      drivers.closeMenus();
    }
    inputs.clearDrafts();
    page = next;
    if (next == Page.DRIVERS) {
      openDrivers(s);
    }
    if (recordHistory) {
      while (history.size() > historyIndex + 1) {
        history.removeLast();
      }
      history.add(next);
      historyIndex = history.size() - 1;
    }
  }

  private boolean canBack() {
    return !allResults && historyIndex > 0;
  }

  private boolean canForward() {
    return !allResults && historyIndex < history.size() - 1;
  }

  private void goBack(State s) {
    if (canBack()) {
      historyIndex--;
      select(s, history.get(historyIndex), false);
    }
  }

  private void goForward(State s) {
    if (canForward()) {
      historyIndex++;
      select(s, history.get(historyIndex), false);
    }
  }

  void resetRow(State s, SettingsRows.Row<?> row) {
    inputs.clearDrafts();
    row.reset().accept(s);
  }

  private void restorePage(State s) {
    inputs.clearDrafts();
    s.choose(restore(s, page));
  }

  /**
   * Resets the page's rows that are not settings, and gives the settings with its other rows
   * restored, to apply as one change: the guard asks one question for all of them, as for the MCP
   * server turned off and its port reset, and the answer applies to all.
   */
  static Settings restore(State s, Page page) {
    var next = s.settings;
    for (var row : rowsOf(page)) {
      if (row.isDefault().test(s)) {
        continue;
      }
      if (row.restore() == null) {
        row.reset().accept(s);
      } else {
        next = row.restore().apply(next);
      }
    }
    return next;
  }

  private static List<SettingsRows.Row<?>> rowsOf(Page page) {
    return SettingsRows.ALL.stream().filter(r -> r.page() == page).toList();
  }

  private static int changedCount(State s, Page page) {
    int count = 0;
    for (var row : rowsOf(page)) {
      if (!row.isDefault().test(s)) {
        count++;
      }
    }
    return count;
  }

  private List<SettingsRows.Row<?>> matchedRows(State s, List<String> tokens) {
    var result = new ArrayList<SettingsRows.Row<?>>();
    for (var row : SettingsRows.ALL) {
      if (modifiedOnly && row.isDefault().test(s)) {
        continue;
      }
      if (row.matches(tokens)) {
        result.add(row);
      }
    }
    return result;
  }

  private static boolean matchesExtra(List<String> tokens, String text) {
    if (tokens.isEmpty()) {
      return false;
    }
    for (String token : tokens) {
      if (!text.contains(token)) {
        return false;
      }
    }
    return true;
  }

  private boolean onKey(State s, Key k) {
    if (k.modifiers() == Key.CONTROL && k.name().equals(",")) {
      if (handle != null && handle.isOpen()) {
        handle.raise();
      }
      return true;
    }
    if (k.modifiers() == Key.CONTROL && k.name().equals("F")) {
      focusSearch();
      return true;
    }
    if (k.modifiers() == Key.ALT && k.name().equals("ArrowLeft")) {
      goBack(s);
      return true;
    }
    if (k.modifiers() == Key.ALT && k.name().equals("ArrowRight")) {
      goForward(s);
      return true;
    }
    if (k.modifiers() == 0 && k.name().equals("Escape") && filtering()) {
      clearFilters();
      return true;
    }
    return false;
  }

  private void focusSearch() {
    if (windowApp == null) {
      return;
    }
    El field = Frame.find(windowApp.tree(), SEARCH_KEY);
    if (field != null) {
      windowApp.focus(field);
    }
  }

  private El view(State s) {
    Theme t = Theme.CURRENT.get();
    var tokens = searchTokens();
    var hits = new Hits(
        filtering() ? matchedRows(s, tokens) : SettingsRows.ALL,
        !modifiedOnly && matchesExtra(tokens, DRIVERS_SEARCH_TEXT),
        !modifiedOnly && matchesExtra(tokens, AGENTS_EXTRA_SEARCH_TEXT));
    return col()
        .wFull()
        .hFull()
        .fill(t.surface().window())
        .onKey(k -> onKey(s, k))
        .child(titleBar(AppIcon.appIcon(16, HooriDb.COLOR, Symbol.SETTINGS), TITLE))
        .child(row()
            .grow(1)
            .minSize(0, 0)
            .padding(0, t.space().m(), t.space().m(), t.space().m())
            .gap(t.space().m())
            .children(sidebarView(s, hits), contentPane(s, hits)));
  }

  private El sidebarView(State s, Hits hits) {
    Theme t = Theme.CURRENT.get();
    El searchRow = row()
        .padding(t.space().s())
        .gap(t.space().xs())
        .align(Style.Align.CENTER)
        .child(TextField.searchField(query, "Search settings…", this::searchChanged)
            .key(SEARCH_KEY)
            .label("Search settings")
            .grow(1))
        .child(Tooltip.tooltip(
            Button.toggleIcon(
                    Symbol.FILTER, "Show modified only", modifiedOnly, this::modifiedChanged)
                .key("settings-modified-only"),
            "Show modified settings only"));
    El nav = filtering() ? filteredNav(s, hits) : groupedNav(s);
    El sidebar = col()
        .wFull()
        .hFull()
        .child(searchRow)
        .child(Divider.divider())
        .child(nav.grow(1).minSize(0, 0));
    return Card.flush(Card.inset(sidebar)).w(t.size().field() + t.space().xl()).shrink(0);
  }

  private El groupedNav(State s) {
    var entries = new ArrayList<NavList.Entry>();
    var targets = new ArrayList<NavTarget>();
    int selected = -1;
    String lastGroup = null;
    for (var p : Page.values()) {
      if (!p.group.equals(lastGroup)) {
        entries.add(NavList.heading(p.group));
        targets.add(null);
        lastGroup = p.group;
      }
      int changed = changedCount(s, p);
      var item = NavList.item(p.icon, p.title);
      if (changed > 0) {
        item = item.count(Integer.toString(changed));
      }
      if (p == page) {
        selected = entries.size();
      }
      entries.add(item);
      targets.add(new NavTarget.OfPage(p));
    }
    return navOf(s, entries, selected, targets);
  }

  private static LinkedHashMap<Page, Integer> pageCounts(Hits hits) {
    var counts = new LinkedHashMap<Page, Integer>();
    for (var p : Page.values()) {
      int n = hits.count(p);
      if (n > 0) {
        counts.put(p, n);
      }
    }
    return counts;
  }

  private El filteredNav(State s, Hits hits) {
    Theme t = Theme.CURRENT.get();
    var counts = pageCounts(hits);
    if (counts.isEmpty()) {
      return col()
          .padding(t.space().l())
          .align(Style.Align.CENTER)
          .child(label(Label.Variant.MUTED, "No matching pages"));
    }
    var entries = new ArrayList<NavList.Entry>();
    var targets = new ArrayList<NavTarget>();
    Symbol allIcon = modifiedOnly && query.isBlank() ? Symbol.FILTER : Symbol.SEARCH;
    entries.add(NavList.item(allIcon, "All results").count(Integer.toString(hits.total())));
    targets.add(new NavTarget.AllResults());
    int selected = allResults || !counts.containsKey(page) ? 0 : -1;
    String lastGroup = null;
    for (var entry : counts.entrySet()) {
      var p = entry.getKey();
      if (!p.group.equals(lastGroup)) {
        entries.add(NavList.heading(p.group));
        targets.add(null);
        lastGroup = p.group;
      }
      if (!allResults && p == page) {
        selected = entries.size();
      }
      entries.add(NavList.item(p.icon, p.title).count(Integer.toString(entry.getValue())));
      targets.add(new NavTarget.OfPage(p));
    }
    return navOf(s, entries, selected, targets);
  }

  private El navOf(State s, List<NavList.Entry> entries, int selected, List<NavTarget> targets) {
    return navList(entries, selected, i -> selectTarget(s, targets, i))
        .key("pages")
        .label(TITLE);
  }

  private void selectTarget(State s, List<NavTarget> targets, int index) {
    if (index < 0 || index >= targets.size() || targets.get(index) == null) {
      return;
    }
    switch (targets.get(index)) {
      case NavTarget.AllResults _ -> {
        inputs.closeMenus();
        allResults = true;
      }
      case NavTarget.OfPage(var p) -> select(s, p, true);
    }
  }

  private El contentPane(State s, Hits hits) {
    boolean locked = s.keeping.settingsLoading || s.guard.exiting();
    boolean showAll = filtering() && (allResults || !hits.has(page));
    El header = headerView(s, showAll, hits);
    El body = (showAll ? allResultsBody(s, locked, hits) : pageBody(s, locked, hits))
        .key(showAll ? "page-search" : "page-" + page.name());
    El footer = footerView(s, locked, showAll, hits);
    return Card.flush(header, Divider.divider(), body, Divider.divider(), footer)
        .key("settings-content")
        .grow(1)
        .minSize(0, 0);
  }

  private El headerView(State s, boolean showAll, Hits hits) {
    Theme t = Theme.CURRENT.get();
    El trail = showAll ? allResultsTrail(t, hits) : pageTrail(t, hits);
    El navButtons = row()
        .gap(t.space().xs())
        .align(Style.Align.CENTER)
        .child(Tooltip.tooltip(
            Button.icon(GHOST, Symbol.ARROW_LEFT, "Back", canBack() ? () -> goBack(s) : null)
                .key("settings-back"),
            "Back (Alt+Left)"))
        .child(Tooltip.tooltip(
            Button.icon(
                    GHOST, Symbol.ARROW_RIGHT, "Forward", canForward() ? () -> goForward(s) : null)
                .key("settings-forward"),
            "Forward (Alt+Right)"));
    return row()
        .wFull()
        .padding(t.space().m(), t.space().xl())
        .gap(t.space().m())
        .align(Style.Align.CENTER)
        .fill(t.surface().band())
        .child(trail)
        .child(navButtons);
  }

  private El allResultsTrail(Theme t, Hits hits) {
    int total = hits.total();
    String heading = query.isBlank() ? "Modified settings" : "Search results";
    return row()
        .gap(t.space().s())
        .align(Style.Align.CENTER)
        .grow(1)
        .minSize(0, 0)
        .child(label(Label.Variant.STRONG, heading))
        .child(Badge.badge(matchLabel(total)));
  }

  private El pageTrail(Theme t, Hits hits) {
    El trail = row().gap(t.space().s()).align(Style.Align.CENTER).grow(1).minSize(0, 0);
    if (!page.group.equals(page.title)) {
      trail
          .child(label(Label.Variant.MUTED, page.group))
          .child(Icon.icon(Symbol.CHEVRON_RIGHT, Icon.Variant.MUTED));
    }
    trail.child(label(Label.Variant.STRONG, page.title));
    if (filtering()) {
      trail
          .child(Badge.badge(matchLabel(hits.count(page))))
          .child(button(GHOST, "Show all", this::clearFilters).key("settings-show-all"));
    }
    return trail;
  }

  private static String matchLabel(int count) {
    return count == 1 ? "1 match" : count + " matches";
  }

  private El pageBody(State s, boolean locked, Hits hits) {
    Theme t = Theme.CURRENT.get();
    var parts = new ArrayList<El>();
    parts.add(col()
        .gap(t.space().xs())
        .child(label(Label.Variant.TITLE, page.title).role("heading").level(1))
        .child(label(Label.Variant.MUTED, page.subtitle).wrapText()));
    if (page == Page.DRIVERS) {
      if (drivers != null) {
        parts.addAll(drivers.sections(s, locked));
      } else {
        parts.add(Group.box(Skeletons.rowPlaceholder("Drivers")));
      }
    } else {
      addPageContent(s, locked, hits, parts);
    }
    return scrollableBody(t, parts);
  }

  private void addPageContent(State s, boolean locked, Hits hits, List<El> parts) {
    if (page == Page.AGENTS && s.agents.error() != null) {
      parts.add(Callout.callout(
          Callout.Kind.DANGER,
          "MCP server could not start",
          s.agents.error(),
          button(
              SECONDARY,
              "Try again",
              !locked && !s.agents.busy() ? () -> s.agents.retry(s) : null)));
    }
    var pageRows = filtering() ? hits.rowsOf(page) : rowsOf(page);
    addGroupedRows(s, locked, pageRows, parts);
    if (page == Page.AGENTS && (!filtering() || hits.agentsExtra())) {
      addAgentsSections(s, locked, parts);
    }
  }

  private El allResultsBody(State s, boolean locked, Hits hits) {
    Theme t = Theme.CURRENT.get();
    if (hits.total() == 0) {
      return emptySearchView();
    }
    var parts = new ArrayList<El>();
    for (var p : Page.values()) {
      if (!hits.has(p)) {
        continue;
      }
      if (!parts.isEmpty()) {
        parts.add(Divider.divider());
      }
      parts.add(searchPageBlock(s, locked, p, hits));
    }
    return scrollableBody(t, parts);
  }

  private El emptySearchView() {
    String title =
        query.isBlank() ? "No modified settings" : "No settings match \"" + query.trim() + "\"";
    String desc = query.isBlank()
        ? "Every setting is currently at its default value."
        : "Try another keyword such as theme, timeout, csv, batch, or typescript.";
    return col()
        .grow(1)
        .minSize(0, 0)
        .center()
        .child(EmptyState.emptyState(
                Symbol.SEARCH,
                title,
                desc,
                button(SECONDARY, "Clear filters", this::clearFilters).key("settings-empty-clear"))
            .key("settings-empty"));
  }

  private El searchPageBlock(State s, boolean locked, Page p, Hits hits) {
    Theme t = Theme.CURRENT.get();
    var groupParts = new ArrayList<El>();
    groupParts.add(searchPageHeader(s, p));
    var pageRows = hits.rowsOf(p);
    if (!pageRows.isEmpty()) {
      addGroupedRows(s, locked, pageRows, groupParts);
    }
    if (p == Page.DRIVERS && hits.drivers()) {
      groupParts.add(group(Group.linkRow(
          Symbol.CUBE,
          "Manage database drivers",
          "View downloaded versions, download from Maven Central, or remove unused drivers",
          "Open",
          () -> jumpTo(s, Page.DRIVERS))));
    }
    if (p == Page.AGENTS && hits.agentsExtra()) {
      groupParts.add(group(Group.linkRow(
          Symbol.PLUG_CONNECTED,
          "Authentication & client snippets",
          "Copy or regenerate the bearer token and Claude Code / JSON snippets",
          "Open",
          () -> jumpTo(s, Page.AGENTS))));
    }
    return col().gap(t.space().m()).children(groupParts.toArray(El[]::new));
  }

  private El searchPageHeader(State s, Page p) {
    Theme t = Theme.CURRENT.get();
    El header = row()
        .wFull()
        .gap(t.space().s())
        .align(Style.Align.CENTER)
        .child(Icon.icon(p.icon, Icon.Variant.MUTED));
    if (!p.group.equals(p.title)) {
      header
          .child(label(Label.Variant.MUTED, p.group))
          .child(Icon.icon(Symbol.CHEVRON_RIGHT, Icon.Variant.MUTED));
    }
    return header
        .child(label(Label.Variant.HEADING, p.title).grow(1))
        .child(button(GHOST, "Open page", () -> jumpTo(s, p)).key("open-" + p.name()));
  }

  private void addGroupedRows(
      State s, boolean locked, List<SettingsRows.Row<?>> rows, List<El> parts) {
    var bySection = new LinkedHashMap<String, List<SettingsRows.Row<?>>>();
    for (var row : rows) {
      bySection.computeIfAbsent(row.section(), _ -> new ArrayList<>()).add(row);
    }
    for (var entry : bySection.entrySet()) {
      El[] built = entry.getValue().stream().map(r -> r.view(this, s, locked)).toArray(El[]::new);
      parts.add(section(entry.getKey(), null, group(built)));
    }
  }

  private static El scrollableBody(Theme t, List<El> parts) {
    return col()
        .scroll()
        .scrollbars(t.scrollbars())
        .grow(1)
        .minSize(0, 0)
        .padding(t.space().xl())
        .gap(t.space().xl())
        .children(parts.toArray(El[]::new));
  }

  private El footerView(State s, boolean locked, boolean showAll, Hits hits) {
    Theme t = Theme.CURRENT.get();
    El status =
        label(Label.Variant.MUTED, footerStatus(s, showAll, hits)).grow(1).ellipsis();
    El action;
    if (showAll) {
      action = button(SECONDARY, "Clear filters", this::clearFilters).key("clear-filters");
    } else if (page == Page.DRIVERS) {
      action = null;
    } else {
      boolean changed = changedCount(s, page) > 0;
      action = button(
              SECONDARY,
              Symbol.ARROW_UNDO,
              "Restore defaults",
              !locked && changed ? () -> restorePage(s) : null)
          .key("restore-defaults");
    }
    return row()
        .wFull()
        .padding(t.space().m(), t.space().xl())
        .gap(t.space().m())
        .align(Style.Align.CENTER)
        .fill(t.surface().band())
        .child(status)
        .child(action);
  }

  private String footerStatus(State s, boolean showAll, Hits hits) {
    if (deletingDriver()) {
      return "Deleting a driver… Wait for it to finish before closing Settings.";
    }
    if (showAll) {
      int total = hits.total();
      if (query.isBlank()) {
        return total + " modified of " + SettingsRows.ALL.size() + " settings";
      }
      return "Showing " + total + " matching " + (total == 1 ? "item" : "items");
    }
    if (page == Page.DRIVERS) {
      return "Drivers are downloaded from Maven Central when needed";
    }
    int changed = changedCount(s, page);
    if (changed > 0) {
      return changed + " modified on this page · Changes apply immediately";
    }
    return "Changes apply immediately";
  }

  private static void addAgentsSections(State s, boolean locked, List<El> parts) {
    Theme t = Theme.CURRENT.get();
    El tokenControls = row()
        .gap(t.space().s())
        .align(Style.Align.CENTER)
        .child(label(Label.Variant.MONO, s.agents.maskedToken()).key("token-masked"))
        .child(button(
                SECONDARY,
                Symbol.COPY,
                "Copy",
                !locked && s.agents.hasToken() ? () -> s.agents.copyToken(s) : null)
            .key("copy-token"))
        .child(button(
                SECONDARY,
                Symbol.ARROW_CLOCKWISE,
                "Regenerate",
                !locked && !s.agents.busy() ? () -> s.agents.regenerateToken(s) : null)
            .key("regenerate-token"));
    parts.add(section(
        "Authentication",
        null,
        group(Group.row(
            "Bearer token", "Kept in an owner-only file beside the workspace", tokenControls))));
    boolean canCopy = !locked && s.agents.canCopySnippets(s);
    parts.add(section(
        "Connect an agent",
        "Snippets show <token> on screen and copy with the real token.",
        group(
            snippetRow(
                "Claude Code",
                s.agents.claudeCommandDisplay(s),
                "Copy command",
                "copy-claude-command",
                canCopy ? () -> s.agents.copyClaudeCommand(s) : null),
            snippetRow(
                "JSON configuration",
                s.agents.jsonConfigDisplay(s),
                "Copy JSON",
                "copy-json-config",
                canCopy ? () -> s.agents.copyJsonConfig(s) : null))));
  }

  private static El snippetRow(
      String title, String displayed, String copyLabel, String copyKey, Runnable onCopy) {
    Theme t = Theme.CURRENT.get();
    return col()
        .wFull()
        .padding(t.space().m())
        .gap(t.space().s())
        .child(row()
            .wFull()
            .align(Style.Align.CENTER)
            .gap(t.space().m())
            .child(label(Label.Variant.STRONG, title).grow(1))
            .child(button(SECONDARY, Symbol.COPY, copyLabel, onCopy).key(copyKey)))
        .child(col()
            .wFull()
            .padding(t.space().s())
            .radius(t.radius().small())
            .fill(t.surface().band())
            .border(t.size().stroke(), t.border().subtle())
            .child(label(Label.Variant.MONO, displayed).wrapText()));
  }
}
