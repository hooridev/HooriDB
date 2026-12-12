package dev.hoori.db.app;

import static com.rethinkj.ui.El.col;
import static com.rethinkj.ui.El.el;
import static com.rethinkj.ui.El.row;
import static com.rethinkj.ui.kit.Button.Variant.GHOST;
import static com.rethinkj.ui.kit.Button.Variant.PRIMARY;
import static com.rethinkj.ui.kit.Button.Variant.SECONDARY;
import static com.rethinkj.ui.kit.Button.button;
import static com.rethinkj.ui.kit.Icon.icon;
import static dev.hoori.db.app.TransferTab.grow;
import static dev.hoori.db.app.TransferTab.line;
import static dev.hoori.db.app.TransferTab.mutedIcon;
import static dev.hoori.db.app.TransferTab.note;
import static dev.hoori.db.app.TransferTab.shortText;
import static dev.hoori.db.app.TransferTab.strong;

import com.rethinkj.ui.App;
import com.rethinkj.ui.Cursor;
import com.rethinkj.ui.El;
import com.rethinkj.ui.kit.Badge;
import com.rethinkj.ui.kit.Checkbox;
import com.rethinkj.ui.kit.Divider;
import com.rethinkj.ui.kit.Icon;
import com.rethinkj.ui.kit.Menu;
import com.rethinkj.ui.kit.Popover;
import com.rethinkj.ui.kit.Select;
import com.rethinkj.ui.kit.Symbol;
import com.rethinkj.ui.kit.TextField;
import com.rethinkj.ui.kit.Theme;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.transfer.Transfer.Commit;
import dev.hoori.db.core.transfer.Transfer.Existing;
import dev.hoori.db.core.transfer.Transfer.Tables;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** The table mapping and copy options. Filtering never changes the plan that Copy submits. */
final class TransferPlan {
  private enum Group {
    ALL,
    SELECTED,
    NEW
  }

  private static final String OPTIONS = "Copy options";
  private static final String TARGET_TABLES = "Target tables";
  private static final String COMMIT = "Commit";
  private static final String ON_ERROR = "At an error";
  private static final int ACTION_WIDTH = 150;
  private final TransferTab tab;
  private final Menu.State allMenu = new Menu.State();
  private final Menu.State groupMenu = new Menu.State();
  private final Menu.State tablesMenu = new Menu.State();
  private final Menu.State commitMenu = new Menu.State();
  private final Menu.State errorMenu = new Menu.State();
  private final Popover.State optionsPopover = new Popover.State();
  private Group group = Group.ALL;
  private String filter = "";

  TransferPlan(TransferTab tab) {
    this.tab = tab;
  }

  void reset() {
    group = Group.ALL;
    filter = "";
  }

  private boolean selected(String name) {
    return !tab.unchecked.contains(name);
  }

  private boolean missing(String name, Set<String> there) {
    return tab.target.tables != null && !there.contains(tab.targetName(name));
  }

  private boolean matches(String name, Set<String> there, El focus) {
    return switch (group) {
      case ALL -> true;
      case SELECTED -> selected(name);
      // A partially typed target name may already exist. Keep the editor until focus moves.
      case NEW ->
        selected(name)
            && (missing(name, there) || focus != null && aliasKey(name).equals(focus.key()));
    };
  }

  El view(State s, App<State> app, float width) {
    var all = tab.source.tables == null ? List.<Table>of() : tab.source.tables;
    var there = TransferTab.names(tab.target.tables);
    var chosen = tab.checked();
    long create = chosen.stream().filter(t -> missing(t.name(), there)).count();
    var query = filter.strip().toLowerCase(Locale.ROOT);
    var focused = app.focused();
    var shown = all.stream()
        .map(Table::name)
        .filter(n -> n.toLowerCase(Locale.ROOT).contains(query))
        .filter(n -> matches(n, there, focused))
        .toList();
    boolean compact = !tab.sidebar();
    boolean narrow = width < 510;
    var pane = grow(col())
        .children(
            filters(all.size(), chosen.size(), create, narrow),
            Divider.divider(),
            narrow ? null : columns(),
            entries(shown, there, narrow),
            Divider.divider(),
            selection(shown, chosen.size(), all.size(), narrow));
    var actions = actions(s, chosen.size(), create, compact);
    if (compact) {
      return grow(col()).children(pane, Divider.divider(), actions);
    }
    var optionsPane = col()
        .padding(20)
        .gap(20)
        .shrink(0)
        .children(
            line().children(mutedIcon(Symbol.SETTINGS), strong(OPTIONS).fontSize(16)),
            settings(all));
    return TransferTab.withSidebar(pane, optionsPane, actions);
  }

  private El filters(int all, int selected, long create, boolean narrow) {
    var search = TextField.searchField(filter, "Filter tables", v -> filter = v)
        .key("transfer-filter")
        .minSize(0, 0);
    if (narrow && tab.low) {
      var groups = Select.select(
              List.of(Group.values()),
              group,
              v -> switch (v) {
                case ALL -> "All " + all;
                case SELECTED -> "Selected " + selected;
                case NEW -> "New " + create;
              },
              groupMenu,
              v -> group = v)
          .label("Show tables");
      return line().h(42).padding(0, 10).shrink(0).children(groups.w(125), grow(search));
    }
    var tabs = line()
        .gap(narrow ? 12 : 16)
        .padding(0, narrow ? 10 : 18)
        .shrink(0)
        .children(
            choice(Group.ALL, "All", all, narrow),
            choice(Group.SELECTED, "Selected", selected, narrow),
            choice(Group.NEW, "New", create, narrow));
    if (narrow) {
      return col().shrink(0).children(tabs, col().padding(0, 10, 9, 10).child(search.wFull()));
    }
    return tabs.children(grow(el()), search.w(183));
  }

  private El choice(Group value, String text, long count, boolean narrow) {
    var t = Theme.CURRENT.get();
    boolean active = group == value;
    return line()
        .gap(6)
        .h(narrow ? 40 : 54)
        .key(value.name().toLowerCase(Locale.ROOT))
        .role("button")
        .label(text)
        .selected(active)
        .focusable()
        .focusRing(t.accent().edge())
        .border(0, 0, active ? 2 : 0, 0, t.accent().edge())
        .padding(active ? 2 : 0, 1, 0, 1)
        .cursor(Cursor.POINTER)
        .whenHovered(e -> e.fill(t.surface().hover()))
        .onPress(() -> group = value)
        .children(active ? strong(text) : note(text), Badge.badge(Long.toString(count)));
  }

  private static El columns() {
    return line()
        .shrink(0)
        .h(36)
        .padding(0, 18)
        .gap(12)
        .fill(Theme.CURRENT.get().surface().band())
        .children(
            grow(small("Source table")),
            el().w(16),
            grow(small("Target name")),
            small("Target action").w(ACTION_WIDTH));
  }

  private El entries(List<String> shown, Set<String> there, boolean narrow) {
    if (shown.isEmpty()) {
      String message = "No matching tables.";
      if (tab.source.tables == null) {
        message = "Choose a source to list its tables.";
      } else if (tab.source.tables.isEmpty()) {
        message = "The source holds no tables.";
      }
      return grow(col()).center().child(note(message));
    }
    int height = narrow ? 76 : 52;
    return grow(col())
        .key("transfer-tables")
        .role("list")
        .label("Tables")
        .scrollbars(Theme.CURRENT.get().scrollbars())
        .rows(shown.size(), height, i -> entry(shown.get(i), there, narrow))
        .reveal(List.of(group, filter), 0, 0, 0, height);
  }

  private static String aliasKey(String name) {
    return "target-name-" + name;
  }

  private El entry(String name, Set<String> there, boolean narrow) {
    boolean on = selected(name);
    var source = line()
        .gap(9)
        .minSize(0, 0)
        .children(
            Checkbox.checkbox(on, () -> check(name, !on)).label(name),
            shortText(on ? strong(name) : note(name), name));
    String into = tab.targetNames.getOrDefault(name, name);
    var target = on
        ? TextField.textField(into, name, v -> tab.targetNames.put(name, v))
            .key(aliasKey(name))
            .label(name + " in the target")
        : shortText(note(tab.targetName(name)), tab.targetName(name)).padding(0, 9);
    var action = on ? action(name, there) : line().child(note("—"));
    var row = narrow
        ? col().gap(7).padding(8, 10).children(source, line().children(grow(target), action.w(140)))
        : line()
            .gap(12)
            .padding(0, 18)
            .children(
                grow(source), mutedIcon(Symbol.ARROW_RIGHT), grow(target), action.w(ACTION_WIDTH));
    return row.key("table-" + name)
        .role("listitem")
        .label(name)
        .border(0, 0, 1, 0, Theme.CURRENT.get().border().subtle());
  }

  private El action(String name, Set<String> there) {
    if (tab.target.tables == null) {
      return line().child(note("—"));
    }
    if (missing(name, there)) {
      return line()
          .gap(6)
          .children(
              icon(Symbol.ADD, Icon.Variant.ACCENT, 18),
              strong("Create table").color(Theme.CURRENT.get().accent().edge()));
    }
    if (tab.targetTables == Tables.DROP_AND_CREATE) {
      return line()
          .gap(6)
          .children(icon(Symbol.WARNING, Icon.Variant.WARNING, 16), strong("Drop and create"));
    }
    return Select.select(
            TransferTab.EXISTING_CHOICES,
            tab.existing(name),
            e -> e == Existing.STOP ? "Stop if not empty" : TransferTab.title(e),
            tab.existingMenus.computeIfAbsent(name, _ -> new Menu.State()),
            v -> tab.rowActions.put(name, v))
        .label("Where " + name + " has rows");
  }

  private void check(String name, boolean select) {
    if (select) {
      tab.unchecked.remove(name);
    } else {
      tab.unchecked.add(name);
    }
  }

  private El selection(List<String> shown, int selected, int all, boolean narrow) {
    String summary = selected + " of " + all + " selected";
    return line()
        .shrink(0)
        .h(narrow ? 40 : 49)
        .padding(0, narrow ? 8 : 16)
        .children(
            grow(shortText(note(summary), summary)),
            button(
                    GHOST,
                    narrow ? "All" : "Select all",
                    shown.isEmpty() ? null : () -> shown.forEach(n -> check(n, true)))
                .key("transfer-all")
                .label("Check all tables"),
            button(GHOST, "None", shown.isEmpty() ? null : () -> tab.unchecked.addAll(shown))
                .key("transfer-none")
                .label("Check no table"));
  }

  private El settings(List<Table> all) {
    var tables = Select.select(
        TransferTab.TABLE_CHOICES,
        tab.targetTables,
        TransferTab::title,
        tablesMenu,
        v -> tab.targetTables = v);
    var commits = Select.select(
        TransferTab.COMMITS, tab.commit, TransferTab::title, commitMenu, v -> tab.commit = v);
    var errors = Select.select(
        TransferTab.ON_ERRORS, tab.onError, TransferTab::title, errorMenu, v -> tab.onError = v);
    String onError = switch (tab.onError) {
      case STOP -> "Stop at the first failed table.";
      case SKIP -> "Continue with the next table after a failure.";
      case SKIP_ROW -> "Skip rejected rows and continue.";
    };
    boolean drop = tab.targetTables == Tables.DROP_AND_CREATE;
    return col()
        .gap(20)
        .children(
            option(
                TARGET_TABLES,
                tables.label(TARGET_TABLES),
                drop
                    ? "Drop existing target tables with all their rows, then recreate them."
                    : "Keep existing tables and create any that are missing."),
            drop ? null : defaults(all),
            Divider.divider(),
            option(
                COMMIT,
                commits.label(COMMIT),
                tab.commit == Commit.TABLE
                    ? "Commit once each table is complete."
                    : "Keep each completed batch, even after cancellation."),
            option(ON_ERROR, errors.label(ON_ERROR), onError));
  }

  private El defaults(List<Table> all) {
    var choices = all.stream().map(t -> tab.existing(t.name())).distinct().toList();
    var value = choices.isEmpty() ? Existing.STOP : choices.getFirst();
    var control = Select.select(
            TransferTab.EXISTING_CHOICES,
            choices.size() > 1 ? null : value,
            TransferTab::title,
            allMenu,
            all.isEmpty() ? null : v -> all.forEach(t -> tab.rowActions.put(t.name(), v)))
        .label("Where any target has rows");
    return option(
        "If target has rows",
        control,
        choices.size() > 1
            ? "Mixed actions. A choice here replaces them for all tables."
            : "Default for all existing tables.");
  }

  private static El option(String title, El control, String help) {
    return col()
        .gap(8)
        .children(strong(title), control.wFull(), small(help).wFull().wrapText());
  }

  private El blocked(String reason) {
    if (reason == null) {
      return null;
    }
    var hint = note(reason).wFull().key("transfer-blocked");
    return tab.low ? shortText(hint, reason) : hint.wrapText();
  }

  private El actions(State s, int count, long create, boolean compact) {
    String why = tab.blocked(s);
    var copy = button(
            PRIMARY,
            Symbol.COPY,
            "Copy " + TransferTab.tables(count),
            tab.busy() || why != null ? null : () -> tab.copy(s))
        .key("transfer-copy")
        .label(TransferTab.COPY_LABEL);
    El message = blocked(why);
    if (compact) {
      var edit = button(SECONDARY, Symbol.SETTINGS, "Options", optionsPopover::toggle)
          .key("transfer-settings");
      if (optionsPopover.isOpen()) {
        var all = tab.source.tables == null ? List.<Table>of() : tab.source.tables;
        Popover.form(
            edit,
            optionsPopover,
            OPTIONS,
            settings(all).w(285),
            List.of(button(PRIMARY, "Done", optionsPopover::close)));
      }
      return col()
          .gap(tab.low ? 4 : 8)
          .padding(tab.low ? 6 : 10)
          .shrink(0)
          .children(message, line().children(edit, grow(el()), copy));
    }
    String breakdown = (count - create)
        + (tab.targetTables == Tables.DROP_AND_CREATE ? " to replace" : " existing") + "   ·   "
        + create + " new";
    return col()
        .gap(20)
        .padding(0, 20, 20, 20)
        .shrink(0)
        .children(
            Divider.divider(),
            message,
            line()
                .children(
                    strong(TransferTab.tables(count)),
                    grow(el()),
                    tab.target.tables == null ? null : note(breakdown)),
            copy.wFull().h(34));
  }

  private static El small(String s) {
    return note(s).fontSize(12);
  }
}
