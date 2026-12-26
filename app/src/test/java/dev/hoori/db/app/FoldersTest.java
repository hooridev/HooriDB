package dev.hoori.db.app;

import static dev.hoori.db.app.CatalogRig.INVENTORY;
import static dev.hoori.db.app.CatalogRig.LEGACY;
import static dev.hoori.db.app.CatalogRig.SETTLE;
import static dev.hoori.db.app.CatalogRig.SHOP;
import static dev.hoori.db.app.CatalogRig.START;
import static dev.hoori.db.app.CatalogRig.menu;
import static dev.hoori.db.app.CatalogRig.open;
import static dev.hoori.db.app.ConsoleHistoryTest.SAVED;
import static dev.hoori.db.app.ConsoleRig.COUNT;
import static dev.hoori.db.app.ConsoleRig.PAY;
import static dev.hoori.db.app.ConsoleRig.RUN;
import static dev.hoori.db.app.ConsoleRig.type;
import static dev.hoori.db.app.ConsoleTransactions.MANUAL;
import static dev.hoori.db.app.ConsoleTransactions.OPENED;
import static dev.hoori.db.app.FakeSecrets.PASSWORD;
import static dev.hoori.db.app.TreeText.line;
import static dev.hoori.db.app.TreeText.rows;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rethinkj.ui.kit.Menu;
import dev.hoori.db.core.connection.Workspace;
import dev.hoori.db.core.connection.WorkspaceStore;
import dev.hoori.db.core.execution.Transaction;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The workspace's folders in the tree: made, renamed, moved, opened and deleted. */
class FoldersTest {

  @TempDir
  Path dir;

  @AutoClose
  private ConsoleRig k;

  CatalogRig c;

  @BeforeEach
  void setUp() throws Exception {
    k = new ConsoleRig(dir);
    c = k.c;
  }

  static Workspace.Folder folder(String name, boolean open, Workspace.Entry... entries) {
    return new Workspace.Folder(UUID.randomUUID(), name, open, List.of(entries));
  }

  Workspace saved() throws IOException {
    return new WorkspaceStore(dir.resolve("config")).load();
  }

  /** After a dialog or a menu opens or closes. */
  static final String SHOWN = "frame\nadvance 1\nframe\n";

  static final String FILE =
      "press #main-menu\nframe\nadvance 1\nframe\npress role=menuitem label=\"File\"\n" + SHOWN;

  /** The sidebar's "+" and the item of its menu. */
  static String add(String item) {
    return "press role=button label=\"Add\"\n" + SHOWN + "press role=menuitem label=\"" + item
        + "\"\n" + SHOWN;
  }

  /** Move to and the place in its submenu, from the row's context menu. */
  static String moveTo(String row, String place) {
    return "press role=treeitem label=\"" + row + "\" right\n" + SHOWN
        + "press role=menuitem label=\"Move to\"\n" + SHOWN + "press role=menuitem label=\""
        + place + "\"\n" + SHOWN;
  }

  /** The name typed into the folder's dialog in place of what it held, and Enter. */
  static String name(String name) {
    return "press role=textbox label=\"Name\"\nkey A control\ntype \"" + name + "\"\nframe\n"
        + "key Enter\n" + SHOWN;
  }

  /** The row of the label, where a drag's middle means into it. */
  static String into(String label) {
    return "role=treeitem label=\"" + label + "\"";
  }

  /** The top of the row of the label, where a drag means before it. */
  static String before(String label) {
    return into(label) + " at top+2";
  }

  /** The bottom of the row of the label, where a drag means after it. */
  static String after(String label) {
    return into(label) + " at bottom-2";
  }

  /** Drags the row onto the target, a step at a time, with the image of it held there. */
  static String drag(String row, String to, String snap) {
    return "down role=treeitem label=\"" + row + "\"\nframe\nmove " + to + "\nframe\nmove " + to
        + "\nframe\nsnap " + snap + "\nup " + to + "\nframe\nawait\nframe\n";
  }

  @Test
  void aFolderIsMadeRenamedAndDeletedWithWhatItHeldMovedUp() throws Exception {
    var app = c.app(new Workspace(List.of(SHOP, INVENTORY)));
    c.trees(
        app,
        START + add("New folder…") + "snap asked\n" + name("Prod") + "snap made\n"
            + moveTo("shop-prod", "Prod") + "snap moved\n"
            + menu("Prod", "Rename…") + "snap renaming\n" + name("Production")
            + menu("Production", "New folder…") + name("EU") + "snap nested\n"
            + menu("Production", "Delete…") + "snap deleting\n"
            + "press role=button label=\"Move contents up\"\n" + SHOWN + SETTLE + "snap end\n");
    var asked = c.tree("asked");
    assertTrue(line(asked, "role=dialog").contains("label=\"New folder\""), asked);
    assertTrue(line(asked, "label=\"Create\"").endsWith("disabled"), "a name first");
    assertEquals(List.of("shop-prod", "inventory", "Prod"), rows(c.tree("made")));
    assertTrue(line(c.tree("made"), "label=\"Prod\"").contains("selected"));
    assertEquals(List.of("inventory", "Prod", "  shop-prod"), rows(c.tree("moved")));
    assertTrue(line(c.tree("moved"), "label=\"shop-prod\"").contains("selected"));
    var renaming = c.tree("renaming");
    assertTrue(line(renaming, "role=dialog").contains("label=\"Rename folder\""), renaming);
    assertTrue(line(renaming, "role=textbox").contains("\"Prod\""), renaming);
    assertEquals(List.of("inventory", "Production", "  shop-prod", "  EU"), rows(c.tree("nested")));
    var deleting = c.tree("deleting");
    assertTrue(line(deleting, "role=dialog").contains("label=\"Delete folder\""), deleting);
    assertTrue(deleting.contains("Delete the folder Production?"), deleting);
    assertEquals(List.of("inventory", "shop-prod", "EU"), rows(c.tree("end")));
    var saved = saved();
    assertEquals(List.of(INVENTORY, SHOP), saved.connections());
    var eu = (Workspace.Folder) saved.entries().get(2);
    assertEquals("EU", eu.name());
    assertEquals(List.of(), eu.entries());
  }

  /** An empty folder goes without a question, and a workspace of one shows the tree. */
  @Test
  void anEmptyFolderIsDeletedAtOnce() throws Exception {
    var empty = folder("empty", false);
    var app = c.app(new Workspace(List.of(empty)));
    c.trees(app, START + "snap start\n" + menu("empty", "Delete…") + SETTLE + "snap end\n");
    var start = c.tree("start");
    assertFalse(start.contains("No connections yet"), start);
    assertEquals(List.of("empty"), rows(start));
    var end = c.tree("end");
    assertFalse(end.contains("role=dialog"), end);
    assertTrue(end.contains("No connections yet"), end);
    assertEquals(Workspace.EMPTY, saved());
  }

  /** New things go into the folder selected, or that of the connection selected. */
  @Test
  void aNewConnectionGoesIntoTheFolderOfTheSelection() throws Exception {
    var team = folder("team", false, INVENTORY);
    var app = c.app(new Workspace(List.of(SHOP, team)));
    var endTree = c.view(
        app,
        START + "press role=treeitem label=\"team\"\nframe\n" + add("New connection…")
            + """
            press role=textbox label="Name"
            type "crm"
            press role=textbox label="Host"
            type "crm.example.com"
            frame
            key Enter
            """
            + SETTLE);
    assertEquals(List.of("shop-prod", "team", "  inventory", "  crm"), rows(endTree));
    var saved = saved();
    var folder = (Workspace.Folder) saved.entries().get(1);
    assertEquals(
        "crm",
        ((dev.hoori.db.core.connection.ConnectionProfile) folder.entries().get(1)).name());
    assertTrue(folder.open(), "opened to show it");
  }

  /** Whether a folder is open is saved, and the next start opens it so again. */
  @Test
  void whatIsOpenOutlastsARestart() throws Exception {
    var team = folder("team", false, INVENTORY);
    var app = c.app(new Workspace(List.of(SHOP, team)));
    var openedTree = c.view(app, START + open("team") + SETTLE);
    assertEquals(List.of("shop-prod", "team", "  inventory"), rows(openedTree));
    var again = c.restarted();
    c.trees(
        again,
        START + "snap again\n" + "press role=treeitem label=\"team\"\nkey ArrowLeft\n" + "frame\n"
            + SETTLE);
    assertEquals(List.of("shop-prod", "team", "  inventory"), rows(c.tree("again")));
    c.trees(c.restarted(), START + "snap closed\n");
    assertEquals(List.of("shop-prod", "team"), rows(c.tree("closed")));
  }

  @Test
  void connectionsByIdFollowTheWorkspaceEvenInClosedFolders() throws Exception {
    var team = folder("team", false, INVENTORY);
    var app = c.app(new Workspace(List.of(SHOP, team, LEGACY)));
    var s = app.state();
    assertNull(s.profile(null));
    c.run(app, START);
    assertNull(s.profile(team.id()));
    assertEquals(List.of(SHOP, INVENTORY, LEGACY), s.profiles);
    assertSame(s.profiles.get(1), s.profile(INVENTORY.id()));

    var renamed = INVENTORY.withName(SHOP.name());
    s.put(renamed);
    assertSame(renamed, s.profile(INVENTORY.id()));
    assertEquals(List.of(SHOP, renamed, LEGACY), s.profiles);
    s.move(
        new Node.Connection(LEGACY.id()), new Node.Connection(SHOP.id()), Workspace.Place.BEFORE);
    assertEquals(List.of(LEGACY, SHOP, renamed), s.profiles);
    s.discard(renamed);
    assertNull(s.profile(INVENTORY.id()));
    assertEquals(SHOP, s.profile(SHOP.id()));
    assertEquals(List.of(LEGACY, SHOP), s.profiles);
    c.run(app, SETTLE);
  }

  /**
   * A row dragged into a folder, before and after another, a folder with what it holds; a
   * database below a connection stays where it is.
   */
  @Test
  void rowsAreDraggedIntoAndBesideFolders() throws Exception {
    var team = folder("team", true, INVENTORY);
    var empty = folder("empty", true);
    var app = c.app(new Workspace(List.of(SHOP, team, empty)));
    var intoEndTree = c.view(app, START + drag("shop-prod", into("empty"), "into"));
    var into = c.tree("into");
    assertTrue(line(into, "label=\"shop-prod\"").contains("grabbed"), into);
    assertTrue(into.contains("#marker"), into);
    assertEquals(List.of("team", "  inventory", "empty", "  shop-prod"), rows(intoEndTree));
    var beforeEndTree = c.view(app, drag("empty", before("team"), "before"));
    assertEquals(List.of("empty", "  shop-prod", "team", "  inventory"), rows(beforeEndTree));
    var afterEndTree = c.view(app, drag("inventory", after("shop-prod"), "after"));
    assertEquals(List.of("empty", "  shop-prod", "  inventory", "team"), rows(afterEndTree));
    assertTrue(line(afterEndTree, "label=\"inventory\"").contains("selected"));
    assertEquals(
        new Workspace(List.of(
            new Workspace.Folder(empty.id(), "empty", true, List.of(SHOP, INVENTORY)),
            new Workspace.Folder(team.id(), "team", true, List.of()))),
        saved());
  }

  /**
   * A connected connection moved by its menu and by a drag stays connected, with what is open and
   * read below it, its table's tab and its console; what is below it cannot be dragged.
   */
  @Test
  void aMoveKeepsAConnectionConnectedWithItsTabs() throws Exception {
    var team = folder("team", true);
    var app = c.app(new Workspace(List.of(SHOP, team)));
    c.ready(app, SHOP);
    var connected = c.view(
        app,
        START + open("shop-prod") + SETTLE + open("shop") + SETTLE + open("public") + SETTLE
            + "press role=treeitem label=\"customers\"\nkey Enter\nframe\n" + SETTLE
            + menu("shop-prod", "New console") + SETTLE);
    var before = rows(connected);
    var moved = c.view(app, moveTo("shop-prod", "team") + SETTLE);
    var expected = new java.util.ArrayList<String>(List.of("team"));
    before.stream().filter(r -> !r.equals("team")).map(r -> "  " + r).forEach(expected::add);
    assertEquals(expected, rows(moved));
    assertTrue(line(moved, "#connected").contains("1 connected"), moved);
    assertTrue(moved.contains("role=tab label=\"customers"), moved);
    assertEquals(2, app.state().tabs.main().active().tabs().size(), moved);
    c.trees(
        app,
        drag("shop", before("team"), "database") + "snap stays\n"
            + drag("shop-prod", before("team"), "dragged") + SETTLE + "snap back\n");
    assertFalse(line(c.tree("database"), "label=\"shop\"").contains("grabbed"));
    assertEquals(rows(moved), rows(c.tree("stays")));
    var back = c.tree("back");
    assertEquals(before, rows(back), "before the folder again");
    assertTrue(line(back, "#connected").contains("1 connected"), back);
    assertEquals(2, app.state().tabs.main().active().tabs().size(), back);
  }

  @Test
  void moveToListsFolderPathsInOrderAndRechecksTheChoice() throws Exception {
    var moving = folder("Reports", true, folder("Weekly", false));
    var team = folder("Team", true, moving);
    var destination = folder("Team", false);
    var archive = folder("Archive", false, destination);
    var app = c.app(new Workspace(List.of(team, SHOP, archive)));
    c.run(app, START);
    var s = app.state();
    var source = Node.of(moving);
    var items = s.catalog.items(s, source).stream()
        .filter(item -> "Move to".equals(item.label()))
        .findFirst()
        .orElseThrow()
        .submenu();
    assertEquals(
        List.of("Top level", "Team", "Archive", "Archive / Team"),
        items.stream().map(Menu.Item::label).toList());
    assertTrue(items.getFirst().isEnabled());
    assertTrue(items.get(1).checked());
    assertFalse(items.get(1).isEnabled());

    // The destination has become a descendant since the menu opened.
    s.move(Node.of(destination), source, Workspace.Place.INTO);
    var changed = s.workspace();
    assertEquals(moving.id(), changed.parentId(destination.id()));
    items.getLast().onChoose().run();
    assertEquals(changed, s.workspace());
  }

  /** New folder… waits where a folder would nest deeper than a save takes. */
  @Test
  void noFolderNestsDeeperThanTheLimit() throws Exception {
    Workspace.Entry chain = folder("deepest", false);
    var deepest = chain.id();
    for (int i = 1; i < Workspace.DEPTH; i++) {
      chain = folder("f" + i, false, chain);
    }
    var app = c.app(new Workspace(List.of(chain, SHOP)));
    c.run(app, START);
    app.state().selected = new Node.Folder(deepest);
    var deepTree = c.view(app, "frame\n" + FILE);
    assertTrue(line(deepTree, "label=\"New folder…\"").endsWith("disabled"));
    app.state().selected = new Node.Connection(SHOP.id());
    var topTree = c.view(app, "key Escape\nkey Escape\n" + SHOWN + FILE);
    assertFalse(line(topTree, "label=\"New folder…\"").endsWith("disabled"));
  }

  static final String DELETE_CONTENTS = "press role=button label=\"Delete contents\"\nframe\n";

  /**
   * Delete contents takes every connection in the folder and its folders, each with its password,
   * its consoles and its history, and then the folder; what is outside stays.
   */
  @Test
  void deleteContentsTakesEveryConnectionAndThenTheFolder() throws Exception {
    var sub = folder("sub", true, INVENTORY);
    var prod = folder("prod", true, SHOP, sub);
    var app = c.app(new Workspace(List.of(prod, LEGACY)));
    for (var p : List.of(SHOP, INVENTORY, LEGACY)) {
      c.secrets.stored.put(p.id(), PASSWORD);
    }
    c.ready(app, SHOP);
    c.run(app, START + menu("shop-prod", "New console") + SETTLE + type(COUNT) + RUN + SAVED);
    assertEquals(1, app.state().keeping.history.size());
    c.trees(
        app, menu("prod", "Delete…") + "snap asked\n" + DELETE_CONTENTS + SETTLE + "snap end\n");
    var asked = c.tree("asked");
    assertTrue(line(asked, "role=dialog").contains("label=\"Delete folder\""), asked);
    assertTrue(asked.contains("It holds 2 connections, its folders included."), asked);
    assertTrue(asked.contains("label=\"Delete contents\""), asked);
    var end = c.tree("end");
    assertFalse(end.contains("role=dialog"), end);
    assertEquals(List.of("legacy"), rows(end));
    assertEquals(Set.of(LEGACY.id()), c.secrets.stored.keySet());
    assertEquals(List.of(), app.state().consoles(null));
    assertEquals(List.of(), app.state().keeping.history);
    assertEquals(new Workspace(List.of(LEGACY)), saved());
  }

  /**
   * A connection whose password could not be deleted stays, and its folders with it; the next one
   * is still deleted.
   */
  @Test
  void aConnectionThatCouldNotBeDeletedStaysWithItsFolder() throws Exception {
    var sub = folder("sub", true, INVENTORY);
    var prod = folder("prod", true, SHOP, sub);
    var app = c.app(new Workspace(List.of(prod)));
    c.secrets.stored.put(SHOP.id(), PASSWORD);
    c.secrets.stored.put(INVENTORY.id(), PASSWORD);
    c.secrets.refused.add(SHOP.id()); // the first one
    var kept = c.view(app, START + menu("prod", "Delete…") + DELETE_CONTENTS + SETTLE);
    assertTrue(line(kept, "role=dialog").contains("label=\"Delete folder\""), kept);
    assertTrue(kept.contains("Not all connections were deleted"), kept);
    assertTrue(kept.contains("These stayed, and the folder with them: shop-prod."), kept);
    assertTrue(kept.contains("It holds 1 connection, its folders included."), kept);
    assertEquals(List.of("prod", "  shop-prod", "  sub"), rows(kept));
    assertEquals(Set.of(SHOP.id()), c.secrets.stored.keySet());
    assertEquals(
        new Workspace(List.of(new Workspace.Folder(
            prod.id(),
            "prod",
            true,
            List.of(SHOP, new Workspace.Folder(sub.id(), "sub", true, List.of()))))),
        saved());
  }

  /** A keyring that does not answer is given up with Cancel: what was not deleted yet stays. */
  @Test
  void aKeyringThatDoesNotAnswerIsGivenUp() throws Exception {
    var prod = folder("prod", true, SHOP, INVENTORY);
    var app = c.app(new Workspace(List.of(prod)));
    c.secrets.stored.put(SHOP.id(), PASSWORD);
    c.run(app, START);
    c.secrets.gate = new CountDownLatch(1);
    c.trees(
        app,
        menu("prod", "Delete…") + DELETE_CONTENTS + "snap waiting\nadvance 6\nframe\nframe\n"
            + "snap slow\npress role=button label=\"Cancel\"\nframe\nsnap given\n");
    var waiting = c.tree("waiting");
    assertTrue(line(waiting, "label=\"Delete contents\"").contains("busy"), waiting);
    assertTrue(line(waiting, "label=\"Cancel\"").endsWith("disabled"), waiting);
    assertTrue(line(waiting, "label=\"Move contents up\"").endsWith("disabled"), waiting);
    var slow = c.tree("slow");
    assertTrue(slow.contains("The system keyring does not answer"), slow);
    assertFalse(line(slow, "label=\"Cancel\"").endsWith("disabled"), slow);
    var given = c.tree("given");
    assertTrue(
        given.contains("These stayed, and the folder with them: shop-prod, inventory."), given);
    c.secrets.gate.countDown();
    var afterTree = c.view(app, SETTLE);
    assertEquals(List.of("prod", "  shop-prod", "  inventory"), rows(afterTree));
    assertEquals(new Workspace(List.of(prod)), saved());
  }

  /**
   * Consoles that may hold a transaction ask first, one after another, before anything is
   * deleted; Cancel in one of them keeps everything.
   */
  @Test
  void openTransactionsAskBeforeAnythingIsDeleted() throws Exception {
    var prod = folder("prod", true, SHOP, INVENTORY);
    var app = c.app(new Workspace(List.of(prod)));
    c.secrets.stored.put(SHOP.id(), PASSWORD);
    c.secrets.stored.put(INVENTORY.id(), PASSWORD);
    c.ready(app, SHOP, INVENTORY);
    c.run(
        app,
        START
            + menu("shop-prod", "New console")
            + SETTLE
            + MANUAL
            + type(PAY)
            + RUN
            + menu("inventory", "New console")
            + SETTLE
            + MANUAL
            + type(PAY)
            + RUN);
    var consoles = app.state().consoles(null);
    assertEquals(2, consoles.size());
    consoles.forEach(x -> assertEquals(Transaction.OPEN, x.transaction));
    c.trees(
        app,
        menu("prod", "Delete…") + DELETE_CONTENTS + OPENED + "snap first\n"
            + "press #answer-cancel\nframe\n" + OPENED + SETTLE + "snap cancelled\n");
    assertTrue(c.tree("first").contains("before prod is deleted."), c.tree("first"));
    var cancelled = c.tree("cancelled");
    assertTrue(line(cancelled, "role=dialog").contains("label=\"Delete folder\""), cancelled);
    assertEquals(2, app.state().profiles.size());
    var secondTree =
        c.view(app, DELETE_CONTENTS + OPENED + "press #answer-rollback\nframe\n" + OPENED + SETTLE);
    assertTrue(secondTree.contains("before prod is deleted."), secondTree);
    assertEquals(2, app.state().profiles.size(), "nothing before the last answer");
    assertEquals(2, c.secrets.stored.size());
    var endTree = c.view(app, "press #answer-rollback\nframe\n" + OPENED + SETTLE);
    assertFalse(endTree.contains("role=dialog"), endTree);
    assertEquals(List.of(), app.state().profiles);
    assertEquals(List.of(), app.state().consoles(null));
    assertEquals(Set.of(), c.secrets.stored.keySet());
    assertEquals(Workspace.EMPTY, saved());
  }
}
