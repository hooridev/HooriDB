package dev.hoori.db.app;

import static com.rethinkj.ui.El.col;
import static com.rethinkj.ui.El.row;
import static com.rethinkj.ui.kit.Button.button;
import static com.rethinkj.ui.kit.EmptyState.emptyState;
import static com.rethinkj.ui.kit.Label.label;

import com.rethinkj.ui.El;
import com.rethinkj.ui.Key;
import com.rethinkj.ui.Side;
import com.rethinkj.ui.kit.AppShell;
import com.rethinkj.ui.kit.Badge;
import com.rethinkj.ui.kit.Button;
import com.rethinkj.ui.kit.Callout;
import com.rethinkj.ui.kit.Card;
import com.rethinkj.ui.kit.Format;
import com.rethinkj.ui.kit.Label;
import com.rethinkj.ui.kit.Markdown;
import com.rethinkj.ui.kit.Menu;
import com.rethinkj.ui.kit.Progress;
import com.rethinkj.ui.kit.Rail;
import com.rethinkj.ui.kit.Split;
import com.rethinkj.ui.kit.Symbol;
import com.rethinkj.ui.kit.Theme;
import com.rethinkj.ui.kit.Tooltip;
import com.rethinkj.ui.kit.Tree;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;

/** Workspace and notices, their navigation rail and the divider beside the tabs. */
final class Sidebar {
  private Sidebar() {}

  /** The sidebar's title, the tree's label, and the item that focuses it. */
  static final String WORKSPACE = "Workspace";

  static El around(State s, boolean modal, El tabs) {
    Theme t = Theme.CURRENT.get();
    return row()
        .grow(1)
        .minSize(0, 0)
        // The rail has its own padding. Use the shell's left inset for it so the grid keeps
        // room for the table actions and the result footer.
        .child(rail(s, modal).margin(0, 0, 0, -t.space().m()))
        .child(s.statements.panel.around(s, sidebar(s, modal, tabs)).grow(1));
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
      body = workspaceTree(s);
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

  /** The notices' panel, its title and the rail's item that opens it. */
  private static final String NOTICES_LABEL = "Notices";

  /**
   * The rail along the main window's left edge: Workspace and Notices, which open in the sidebar,
   * Agents, which opens or raises the Agents tab, and the settings at its bottom. The statement
   * log stays in the status line, which shows whether it is open.
   */
  private static El rail(State s, boolean modal) {
    var notices = Rail.item(Symbol.ALERT, NOTICES_LABEL);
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
        // Keep the icon inset, but let the adjacent cards draw their own edges.
        .borderColors(0, 0, 0, 0)
        .key("rail");
  }

  /**
   * The tabs, beside the sidebar's open panel, or with the sidebar collapsed while none is, at its
   * width, which its divider brings back by a double press or a drag.
   */
  private static El sidebar(State s, boolean modal, El tabs) {
    // Only the panel shown is built.
    El panel = switch (s.panel) {
      case State.WORKSPACE_PANEL -> catalog(s, modal).key("catalog").label("Catalog");
      case State.NOTICES_PANEL -> noticesPanel(s);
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
            Card.toolbar(NOTICES_LABEL, null),
            s.notices.isEmpty()
                ? emptyState(
                    Symbol.ALERT,
                    "No notices",
                    "What finishing a console's work reports, as a failed commit, shows here.",
                    null)
                : notices(s))
        .key("notices-panel")
        .label(NOTICES_LABEL);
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
  private static El workspaceTree(State s) {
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
          && table.kind().isView()) {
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
    var list = col().gap(t.space().s()).key("notices").label(NOTICES_LABEL);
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

  private static El tryAgain(Runnable action) {
    return button(Button.Variant.SECONDARY, "Try again", action);
  }
}
