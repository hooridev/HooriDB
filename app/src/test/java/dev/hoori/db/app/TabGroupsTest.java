package dev.hoori.db.app;

import static dev.hoori.db.app.CatalogTreeTest.SETTLE;
import static dev.hoori.db.app.CatalogTreeTest.SHOP;
import static dev.hoori.db.app.CatalogTreeTest.START;
import static dev.hoori.db.app.CatalogTreeTest.menu;
import static dev.hoori.db.app.ConsoleHistoryTest.EXIT;
import static dev.hoori.db.app.ConsoleHistoryTest.SAVED;
import static dev.hoori.db.app.ConsoleTest.type;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.rethinkj.ui.Script;
import dev.hoori.db.core.connection.ConsoleStore;
import dev.hoori.db.core.connection.StoredConsole;
import dev.hoori.db.core.connection.Workspace;
import dev.hoori.db.core.connection.WorkspaceStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Groups of tabs side by side: kept from one start to the next, a console added, revealed. */
class TabGroupsTest {

  @TempDir
  Path dir;

  final ConsoleTest k = new ConsoleTest();
  CatalogTreeTest c;

  @BeforeEach
  void setUp() throws Exception {
    k.dir = dir;
    k.setUp();
    c = k.c;
  }

  @AfterEach
  void tearDown() throws Exception {
    k.tearDown();
  }

  Path config() {
    return dir.resolve("config");
  }

  List<StoredConsole> consoles() throws Exception {
    return new ConsoleStore(config()).load();
  }

  @Test
  void twoGroupsSideBySideComeBackAsTheyWere() throws Exception {
    var app = k.console(SHOP);
    c.run(
        app,
        type("SELECT 'left';")
            + menu(SHOP.name(), "New console")
            + SETTLE
            + type("SELECT 'right';")
            + SAVED);
    // Moved into a group of its own after the last save: Exit saves the move.
    c.run(app, "key \\ control\nframe\nadvance 1\nframe\n" + EXIT + "await\nframe\n".repeat(4));
    assertTrue(app.windows().all().isEmpty(), "Exit ended");
    assertEquals(
        List.of(
            new StoredConsole(SHOP.id(), "shop", "SELECT 'left';"),
            new StoredConsole(SHOP.id(), "shop", "SELECT 'right';").inGroup(1)),
        consoles());
    var again = c.again(SHOP);
    c.run(again, START);
    var groups = again.state().tabs.main().groups();
    assertEquals(2, groups.size(), "side by side again");
    assertEquals("SELECT 'left';", ((ConsoleTab) groups.getFirst().activeTab()).text);
    assertEquals("SELECT 'right';", ((ConsoleTab) groups.getLast().activeTab()).text);
    assertEquals(1, groups.getLast().tabs().size());
    assertEquals(groups.getFirst(), again.state().tabs.main().active(), "the first in front");
  }

  @Test
  void aGroupWhoseTabsAreGoneLeavesNoEmptyGroup() throws Exception {
    var gone = java.util.UUID.randomUUID();
    new ConsoleStore(config())
        .save(List.of(
            new StoredConsole(gone, "", "-- gone"),
            new StoredConsole(SHOP.id(), "shop", "SELECT 1;").inGroup(1),
            new StoredConsole(SHOP.id(), "shop", "SELECT 2;").inGroup(2)));
    var app = c.again(SHOP);
    c.run(app, START);
    var groups = app.state().tabs.main().groups();
    assertEquals(
        2, groups.size(), "the first group's tab is unseen, so the second takes its place");
    assertEquals("SELECT 1;", ((ConsoleTab) groups.getFirst().activeTab()).text);
    assertEquals("SELECT 2;", ((ConsoleTab) groups.getLast().activeTab()).text);
  }

  @Test
  void aTabOfAnotherWindowKeptAfterTheSecondGroupKeepsItApart() throws Exception {
    // The first group's table is not kept; a console torn off into a window comes back in it.
    new ConsoleStore(config())
        .save(List.of(
            new StoredConsole(SHOP.id(), "shop", "SELECT 'right';").inGroup(1),
            new StoredConsole(SHOP.id(), "shop", "SELECT 'torn off';")));
    var app = c.again(SHOP);
    c.run(app, START);
    var groups = app.state().tabs.main().groups();
    assertEquals(2, groups.size());
    assertEquals("SELECT 'torn off';", ((ConsoleTab) groups.getFirst().activeTab()).text);
    assertEquals("SELECT 'right';", ((ConsoleTab) groups.getLast().activeTab()).text);
  }

  @Test
  void controlTAddsAConsoleOnTheConnectionOfTheTabInFront() throws Exception {
    var app = k.console(SHOP);
    var group = app.state().tabs.main().active();
    c.run(app, "key T control\nframe\nadvance 1\nframe\n");
    assertEquals(2, app.state().consoles(SHOP.id()).size());
    assertEquals(2, group.tabs().size(), "in the group of the tab in front");
    assertEquals(app.state().consoles(SHOP.id()).getLast(), group.activeTab());
  }

  @Test
  void revealInWorkspaceSelectsTheConnectionOfATab() throws Exception {
    var inner = FoldersTest.folder("Databases", true, SHOP);
    var outer = FoldersTest.folder("Work", true, inner);
    var app = c.app(new Workspace(List.of(outer)));
    c.ready(app, SHOP);
    c.run(app, START + menu(SHOP.name(), "New console") + SETTLE);
    app.state().openFolder(inner.id(), false);
    app.state().openFolder(outer.id(), false);
    app.state().selected = null;
    c.run(app, SETTLE);
    c.run(app, """
        press role=tab label="shop-prod: shop" right
        frame
        advance 1
        frame
        press role=menuitem label="Reveal in Workspace"
        frame
        advance 1
        frame
        """);
    assertEquals(new Node.Connection(SHOP.id()), app.state().selected);
    c.run(app, SAVED);
    var saved = new WorkspaceStore(config()).load();
    assertTrue(saved.folder(outer.id()).open());
    assertTrue(saved.folder(inner.id()).open());
  }

  /**
   * The pictures of two groups of tabs side by side as they come back at a start, light and dark,
   * written where {@code -Dreview=<folder>} names; skipped without it.
   */
  @ParameterizedTest
  @ValueSource(strings = {"dark", "light"})
  void groupPictures(String look) throws Exception {
    var review = System.getProperty("review");
    assumeTrue(review != null, "-Dreview=<folder> asks for the pictures");
    new ConsoleStore(config())
        .save(List.of(
            new StoredConsole(SHOP.id(), "shop", "SELECT * FROM orders\nWHERE total > 100;"),
            new StoredConsole(SHOP.id(), "inventory", "SELECT count(*)\nFROM stock;").inGroup(1)));
    var app = c.again(SHOP);
    app.state().theme = look.equals("dark") ? Keeping.DARK : Keeping.LIGHT;
    Script.run(START + "snap groups-" + look + "\n", app, Files.createDirectories(Path.of(review)));
  }
}
