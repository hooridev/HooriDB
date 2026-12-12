package dev.hoori.db.app;

import static dev.hoori.db.app.CatalogRig.SETTLE;
import static dev.hoori.db.app.CatalogRig.SHOP;
import static dev.hoori.db.app.CatalogRig.START;
import static dev.hoori.db.app.CatalogRig.open;
import static dev.hoori.db.app.ConsoleHistoryTest.EXIT;
import static dev.hoori.db.app.ConsoleHistoryTest.SAVED;
import static dev.hoori.db.app.StatementLogTest.TOGGLE;
import static dev.hoori.db.app.TreeText.line;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rethinkj.ui.window.Window;
import dev.hoori.db.core.connection.UiState;
import dev.hoori.db.core.connection.UiStateStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The layout remembered in {@code ui-state.json}: sidebar width, statement log and window. */
class LayoutTest {

  private static final Pattern BOX = Pattern.compile(
      " -?\\d+(?:\\.\\d+)?,-?\\d+(?:\\.\\d+)? " + "(\\d+(?:\\.\\d+)?)x(\\d+(?:\\.\\d+)?)");
  private static final Pattern VALUE = Pattern.compile("value=\"([^\"]+)\"");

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

  private Path config() {
    return dir.resolve("config");
  }

  private UiState stored() {
    return new UiStateStore(config()).load();
  }

  /** Moves the focused divider {@code steps} times with {@code key}. */
  private static String resize(String label, String key, int steps) {
    var script =
        new StringBuilder("focus role=separator label=\"").append(label).append("\"\n");
    for (int i = 0; i < steps; i++) {
      script.append("key ").append(key).append("\nframe\n");
    }
    return script.toString();
  }

  /** Presses Enter on the focused divider, which collapses its pane or brings it back. */
  private static String enter(String label) {
    return """
        focus role=separator label="%s"
        key Enter
        frame
        advance 1
        frame
        """.formatted(label);
  }

  static float widthOf(String tree, String match) {
    var line = line(tree, match);
    var matcher = BOX.matcher(line);
    assertTrue(matcher.find(), "no box in: " + line);
    return Float.parseFloat(matcher.group(1));
  }

  private static String valueOf(String tree, String match) {
    var line = line(tree, match);
    var matcher = VALUE.matcher(line);
    assertTrue(matcher.find(), "no value in: " + line);
    return matcher.group(1);
  }

  @Test
  void theWelcomePageKeepsTheChosenConsoleWhenTheActionsMoveBelowIt() throws Exception {
    var app = c.app(CatalogRig.INVENTORY, SHOP);
    c.ready(app, SHOP);
    String console = "role=button label=\"Open console on shop-prod\"";
    var wide = c.view(app, START + "focus " + console + "\nframe\n");
    assertTrue(wide.contains("\"Open a console\""), wide);
    assertTrue(wide.indexOf("label=\"Go to table\"") < wide.indexOf(console), wide);

    var narrow = c.view(app, "size 700 610\nframe\n");
    assertTrue(narrow.indexOf(console) < narrow.indexOf("label=\"Go to table\""), narrow);
    assertTrue(line(narrow, console).contains("focused"), narrow);

    var back = c.view(app, "size 1200 760\nframe\n");
    assertTrue(line(back, console).contains("focused"), back);
    var opened = c.view(app, "key Enter\nframe\n" + SETTLE);
    assertTrue(opened.contains("role=tab label=\"shop-prod: shop\""), opened);
  }

  @Test
  void theRailAndCollapsedLogLeaveTheRoundedCatalogCornerClear() throws Exception {
    var app = c.app(SHOP);
    c.run(app, START);
    float[] origin = new float[2];
    var rail = ConsoleEditorTest.find(app.tree(), "rail", origin);
    int x = Math.round(origin[0] + rail.width()) - 1;
    int y = Math.round(origin[1] + rail.height()) - 1;
    var pixels = app.render().pixels();
    int window = app.state().theme.surface().window();
    assertEquals(window, pixels.argb(x, y), "rail edge");
    assertEquals(window, pixels.argb(x + 1, y), "collapsed log divider");
  }

  @Test
  void sidebarAndStatementLogOutlastARestart() throws Exception {
    var app = c.app(SHOP);
    c.ready(app, SHOP);
    var before = c.view(
        app,
        START
            + open("shop-prod")
            + SETTLE
            + resize("Resize Catalog", "ArrowRight", 5)
            + TOGGLE
            + resize("Resize", "ArrowUp", 3)
            + resize("Resize Statements sent", "ArrowLeft", 3)
            + SAVED);
    var sidebarValue = valueOf(before, "label=\"Resize Catalog\"");
    var logHeightValue = valueOf(before, "label=\"Resize\"");
    var logDetailValue = valueOf(before, "label=\"Resize Statements sent\"");
    float catalogWidth = widthOf(before, "#catalog ");

    var saved = stored();
    assertEquals(app.state().sidebar.value(), saved.sidebar());
    assertNotEquals(State.DEFAULT_SIDEBAR.value(), saved.sidebar());
    assertEquals(Boolean.TRUE, saved.logOpen());
    assertEquals(app.state().statements.panel.pane.value(), saved.logHeight());
    assertNotEquals(LogPanel.SPLIT.value(), saved.logHeight());
    assertEquals(app.state().statements.panel.detail.value(), saved.logDetail());
    assertNotEquals(LogPanel.DETAIL_SHARE.value(), saved.logDetail());

    // A new app on the same folder opens with the same sidebar width and statement log layout.
    var again = c.restarted();
    var restored = c.view(again, START);
    assertTrue(line(restored, "#statement-log-toggle").contains("expanded"), restored);
    assertEquals(sidebarValue, valueOf(restored, "label=\"Resize Catalog\""));
    assertEquals(logHeightValue, valueOf(restored, "label=\"Resize\""));
    assertEquals(logDetailValue, valueOf(restored, "label=\"Resize Statements sent\""));
    assertEquals(catalogWidth, widthOf(restored, "#catalog "));

    // Closing the statement log is remembered too, without losing the sidebar width.
    c.run(again, "press #statement-log-close\nframe\nadvance 1\nframe\n" + SAVED);
    assertEquals(Boolean.FALSE, stored().logOpen());
    var closed = c.restarted();
    var closedTree = c.view(closed, START);
    assertFalse(closedTree.contains("#statement-log "), closedTree);
    assertEquals(sidebarValue, valueOf(closedTree, "label=\"Resize Catalog\""));
  }

  @Test
  void aCollapsedStatementLogKeepsItsHeightAcrossARestart() throws Exception {
    var app = c.app(SHOP);
    var openTree = c.view(app, START + TOGGLE + resize("Resize", "ArrowUp", 3) + SAVED);
    var heightValue = valueOf(openTree, "label=\"Resize\"");
    var height = stored().logHeight();
    assertNotEquals(LogPanel.SPLIT.value(), height);

    // Collapsed, it keeps its height, also across a restart, and its divider brings it back.
    c.run(app, "press #statement-log-close\nframe\nadvance 1\nframe\n" + SAVED);
    assertEquals(Boolean.FALSE, stored().logOpen());
    assertEquals(height, stored().logHeight());
    var closed = c.restarted();
    var closedTree = c.view(closed, START);
    assertFalse(closedTree.contains("#statement-log "), closedTree);
    assertEquals(heightValue + " collapsed second", valueOf(closedTree, "label=\"Resize\""));

    var reopened = c.view(closed, enter("Resize") + SAVED);
    assertTrue(reopened.contains("#statement-log "), reopened);
    assertEquals(heightValue, valueOf(reopened, "label=\"Resize\""));
    assertEquals(Boolean.TRUE, stored().logOpen());
    assertEquals(height, stored().logHeight());
  }

  @Test
  void theSidebarsDividerCollapsesItAndBringsBackItsPanelAtItsWidth() throws Exception {
    var app = c.app(SHOP);
    var open = c.view(
        app,
        START
            + resize("Resize Catalog", "ArrowRight", 3)
            + "press role=button label=\"Notices\"\nframe\nadvance 1\nframe\n"
            + SAVED);
    var sidebarValue = valueOf(open, "label=\"Resize Notices\"");
    var width = stored().sidebar();

    var collapsed = c.view(app, enter("Resize Notices") + SAVED);
    assertEquals(-1, app.state().panel);
    assertFalse(collapsed.contains("#notices-panel "), collapsed);
    assertEquals(sidebarValue + " collapsed first", valueOf(collapsed, "label=\"Resize Sidebar\""));
    assertEquals(width, stored().sidebar());

    var back = c.view(app, enter("Resize Sidebar"));
    assertEquals(State.NOTICES_PANEL, app.state().panel);
    assertTrue(back.contains("#notices-panel "), back);
    assertEquals(sidebarValue, valueOf(back, "label=\"Resize Notices\""));
  }

  @Test
  void shrinkingAndGrowingTheWindowKeepsTheSidebarsWidth() throws Exception {
    var app = c.app(SHOP);
    var wide = c.view(app, START + resize("Resize Catalog", "ArrowRight", 9) + SAVED);
    var sidebarValue = valueOf(wide, "label=\"Resize Catalog\"");
    float wideCatalog = widthOf(wide, "#catalog ");
    var savedWidth = stored().sidebar();
    assertTrue(wideCatalog > 380, "moved wider than fits in a 640px window: " + wideCatalog);

    var small = c.view(app, "size 640 400\n" + SAVED);
    float smallCatalog = widthOf(small, "#catalog ");
    assertTrue(smallCatalog < wideCatalog, "shrunk to keep tabs' minimum: " + smallCatalog);
    assertEquals(sidebarValue, valueOf(small, "label=\"Resize Catalog\""));
    assertEquals(savedWidth, stored().sidebar());

    var back = c.view(app, "size 1200 760\nframe\nadvance 1\nframe\n");
    assertEquals(wideCatalog, widthOf(back, "#catalog "));
    assertEquals(sidebarValue, valueOf(back, "label=\"Resize Catalog\""));
    assertEquals(savedWidth, stored().sidebar());
  }

  @Test
  void exitSavesPendingLayoutAndAFailedSaveNeverStopsExit() throws Exception {
    // A layout change right before Exit is flushed without waiting for the debounce pause.
    var app = c.app(SHOP);
    c.run(app, START + resize("Resize Catalog", "ArrowRight", 4) + EXIT + SETTLE);
    assertTrue(app.windows().all().isEmpty(), "Exit closed the window");
    assertEquals(app.state().sidebar.value(), stored().sidebar());
    assertNotEquals(State.DEFAULT_SIDEBAR.value(), stored().sidebar());

    // Where ui-state.json cannot be read or written, defaults apply and Exit never stays open.
    var file = config().resolve(UiStateStore.FILE);
    Files.deleteIfExists(file);
    Files.createDirectories(file);
    var broken = c.restarted();
    assertEquals(State.DEFAULT_SIDEBAR, broken.state().sidebar);
    assertFalse(broken.state().statements.panel.open());

    c.run(broken, START + resize("Resize Catalog", "ArrowRight", 3) + TOGGLE + SAVED);
    assertTrue(broken.state().notices.isEmpty(), broken.state().notices.toString());
    assertTrue(broken.state().toasts.isEmpty());

    c.run(broken, resize("Resize Catalog", "ArrowRight", 2) + EXIT + SETTLE);
    assertTrue(broken.windows().all().isEmpty(), "a failed UI state save never stops Exit");
    assertTrue(broken.state().notices.isEmpty(), broken.state().notices.toString());
    assertTrue(broken.state().toasts.isEmpty());
  }

  @Test
  void aLayoutThatFailedToSaveIsSavedAtExit() throws Exception {
    var file = config().resolve(UiStateStore.FILE);
    Files.createDirectories(file); // a folder in its place: the save fails
    var app = c.app(SHOP);
    c.run(app, START + TOGGLE + SAVED);
    Files.delete(file);
    c.run(app, EXIT + SETTLE);
    assertTrue(app.windows().all().isEmpty(), "Exit closed the window");
    assertEquals(Boolean.TRUE, stored().logOpen());
  }

  @Test
  void windowPlacementParsesValidLinesFallsBackOnBadOnesAndSurvivesLayoutSaves() throws Exception {
    var placement = new Window.Placement(120, 80, 1280, 800, true, "DP-1");
    new UiStateStore(config()).save(UiState.EMPTY.withWindow(placement.toString()));

    var app = c.app(SHOP);
    assertEquals(placement, app.state().keeping.windowPlacement());
    // Saving another layout change in a script run keeps the stored window placement.
    c.run(app, START + resize("Resize Catalog", "ArrowRight", 2) + SAVED);
    var after = stored();
    assertEquals(placement.toString(), after.window());
    assertEquals(app.state().sidebar.value(), after.sidebar());

    // An unparseable window placement falls back silently to null (open as the first time).
    new UiStateStore(config()).save(UiState.EMPTY.withWindow("not a placement"));
    var bad = c.restarted();
    assertNull(bad.state().keeping.windowPlacement());
  }
}
