package dev.hoori.db.app;

import static dev.hoori.db.app.CatalogRig.LEGACY;
import static dev.hoori.db.app.CatalogRig.PG;
import static dev.hoori.db.app.CatalogRig.SETTLE;
import static dev.hoori.db.app.CatalogRig.SHOP;
import static dev.hoori.db.app.CatalogRig.START;
import static dev.hoori.db.app.CatalogRig.eventually;
import static dev.hoori.db.app.CatalogRig.menu;
import static dev.hoori.db.app.ConsoleRig.COUNT;
import static dev.hoori.db.app.ConsoleRig.MISSING;
import static dev.hoori.db.app.ConsoleRig.ORDERS;
import static dev.hoori.db.app.ConsoleRig.PAY;
import static dev.hoori.db.app.ConsoleRig.RUN;
import static dev.hoori.db.app.ConsoleRig.type;
import static dev.hoori.db.app.TableRig.tabs;
import static dev.hoori.db.app.TreeText.line;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rethinkj.ui.App;
import dev.hoori.db.core.connection.ConnectionProfile;
import dev.hoori.db.core.connection.ConsoleStore;
import dev.hoori.db.core.connection.HistoryEntry;
import dev.hoori.db.core.connection.HistoryEntry.Outcome;
import dev.hoori.db.core.connection.HistoryStore;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.connection.Settings;
import dev.hoori.db.core.connection.SettingsStore;
import dev.hoori.db.core.connection.StoredConsole;
import dev.hoori.db.core.connection.WorkspaceStore;
import dev.hoori.db.core.execution.Failure;
import dev.hoori.db.core.execution.Result;
import dev.hoori.db.core.secret.Keyring;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Consoles kept from one start to the next, and the history of what they ran. */
class ConsoleHistoryTest {

  static final String SAVED = "frame\nadvance 1.5\nframe\n" + SETTLE; // past the pause after typing
  static final String HISTORY = "press role=button label=\"History\"\nframe\nadvance 1\nframe\n";
  // Within the pause after typing, so that Exit, not the pause, saves the text.
  static final String EXIT = """
      press #main-menu
      frame
      advance 0.3
      frame
      press role=menuitem label="File"
      frame
      advance 0.3
      frame
      press role=menuitem label="Exit"
      frame
      """;

  static final String CLEAR = "press #sql\nkey A control\nkey Delete\n";

  @TempDir
  Path dir;

  @AutoClose
  private ConsoleRig k;

  CatalogRig c;
  FakeServers servers;

  @BeforeEach
  void setUp() throws Exception {
    k = new ConsoleRig(dir);
    c = k.c;
    servers = k.servers;
  }

  Path config() {
    return dir.resolve("config");
  }

  List<StoredConsole> consoles() throws Exception {
    return new ConsoleStore(config()).load();
  }

  @Test
  void aPasswordGivenAsAParameterIsTypedUnseenAndKeptAsTheTemplate() throws Exception {
    var template = "ALTER ROLE shop PASSWORD :p";
    var bound = "ALTER ROLE shop PASSWORD 's3cret'";
    servers.statement(bound, List.of(new Result.Count(0)));
    var app = k.console(SHOP);
    var typed = c.view(
        app,
        type(template) + "key Enter control\nframe\nadvance 1\nframe\n"
            + "press #param-p\nframe\ntype \"s3cret\"\nframe\n");
    assertTrue(typed.contains("#param-p"), typed);
    assertFalse(typed.contains("s3cret"), typed);
    var messagesTree = c.view(
        app,
        "press #parameters-run\nframe\nadvance 1\nframe\n" + SETTLE
            + "press role=tab label=\"Messages\"\nframe\n");
    assertTrue(servers.calls.contains("run " + PG + " " + bound), servers.calls.toString());
    var messages = messagesTree;
    assertTrue(messages.contains(template), messages);
    assertFalse(messages.contains("s3cret"), messages);
    assertEquals(
        List.of(template),
        app.state().keeping.history.stream().map(HistoryEntry::statement).toList());
    // Nor is it kept to fill in a later dialog, where it might stand in a field of plain text.
    assertFalse(k.tab(app).lastParameters.containsKey("p"));
  }

  @Test
  void aConsoleComesBackWithItsTextAndConnectionNotConnected() throws Exception {
    var app = k.console(SHOP);
    c.run(app, type("SELECT 'kept';") + SAVED);
    assertEquals(List.of(new StoredConsole(SHOP.id(), "shop", "SELECT 'kept';")), consoles());
    // One that the tree has not connected: what it has is the text and where it runs.
    var opened = servers.calls.size();
    var again = c.again(SHOP);
    String tree = c.view(again, START);
    assertTrue(tabs(tree).startsWith("shop-prod: shop"), tabs(tree));
    assertTrue(line(tree, "#sql").contains("\"SELECT 'kept';\""), tree);
    assertEquals(opened, servers.calls.size(), "nothing connects: " + servers.calls);
    assertFalse(again.state().catalog.connected(SHOP.id()));
  }

  @Test
  void consolesOfAConnectionNotKnownStayUnseenAndTheOthersKeepTheirOrder() throws Exception {
    var gone = java.util.UUID.randomUUID();
    new ConsoleStore(config())
        .save(List.of(
            new StoredConsole(gone, "", "-- gone"),
            new StoredConsole(SHOP.id(), "inventory", "SELECT 2;"),
            new StoredConsole(SHOP.id(), "shop", "SELECT 3;")));
    var app = c.again(SHOP);
    c.run(app, START + "snap restored\n");
    var restored = app.state().consoles(null).stream().map(ConsoleTab::stored).toList();
    assertEquals(
        List.of(
            new StoredConsole(SHOP.id(), "inventory", "SELECT 2;"),
            new StoredConsole(SHOP.id(), "shop", "SELECT 3;")),
        restored);
    c.run(app, "key W control\nframe\n" + SETTLE);
    assertEquals(
        List.of(restored.getFirst(), new StoredConsole(gone, "", "-- gone")),
        consoles(),
        "a console closed is no longer kept, and the unseen one is");
  }

  @Test
  void openInConsoleAddsToAKeptConsoleNeverShown() throws Exception {
    // The last one kept is the one shown; the console on shop was never built.
    new ConsoleStore(config())
        .save(List.of(
            new StoredConsole(SHOP.id(), "shop", "SELECT 3"),
            new StoredConsole(SHOP.id(), "inventory", "SELECT 2;")));
    var app = c.again(SHOP);
    c.ready(app, SHOP);
    c.run(
        app,
        START
            + CatalogRig.open("shop-prod")
            + SETTLE
            + CatalogRig.open("shop")
            + SETTLE
            + CatalogRig.open("public")
            + SETTLE
            + TableRig.table("orders")
            + SETTLE
            + "press role=button label=\"Open in console\"\nframe\nadvance 1\nframe\n"
            + SAVED);
    var shop = app.state().consoles(SHOP.id()).getFirst();
    assertEquals(shop, app.state().tabs.main().active().activeTab());
    var text = "SELECT 3;\n\nSELECT * FROM \"public\".\"orders\";";
    assertEquals(text, shop.text, "not lost at the first press");
    assertEquals(text.length(), shop.editor.caret());
    assertEquals(new StoredConsole(SHOP.id(), "shop", text), consoles().getFirst());
    c.run(app, "key Z control\nframe\n");
    assertEquals("SELECT 3", shop.text, "one step of Undo");
  }

  @Test
  void aDeletedConnectionTakesItsConsolesAndItsHistoryAlong() throws Exception {
    var app = k.console(SHOP);
    c.run(app, type(COUNT) + RUN + SAVED);
    assertEquals(1, consoles().size());
    assertEquals(1, new HistoryStore(config()).load().size());
    c.run(
        app,
        menu(SHOP.name(), "Delete…") + "press role=button label=\"Disconnect\"\nframe\n" + SETTLE
            + "press role=button label=\"Delete\"\nframe\n"
            + SETTLE + "snap deleted\n");
    assertEquals(List.of(), consoles());
    assertEquals(List.of(), new HistoryStore(config()).load());
    assertEquals(List.of(), app.state().keeping.history);
  }

  /** The History dialog's part of the tree, whose cells are not the console's. */
  static String dialog(String tree) {
    return tree.substring(tree.indexOf("#history-dialog"));
  }

  /** The console with four statements run, each ending another way. */
  App<State> ran() throws Exception {
    var app = k.console(SHOP);
    c.run(app, type(COUNT) + RUN + CLEAR + type(PAY) + RUN);
    c.run(app, CLEAR + type(MISSING) + RUN);
    var held = servers.hold("run " + PG + " " + ORDERS);
    c.run(app, CLEAR + type(ORDERS) + "key Enter control\nframe\n");
    c.run(
        app,
        "advance 0.5\nframe\nadvance 1\nframe\npress role=button label=\"Cancel\"\nframe\nframe\n");
    held.countDown();
    c.run(app, SETTLE + CLEAR + SAVED);
    return app;
  }

  @Test
  void eachStatementRunGoesIntoTheHistoryWithItsOutcome() throws Exception {
    var app = ran();
    var entries = new HistoryStore(config()).load();
    assertEquals(
        List.of(COUNT, PAY, MISSING, ORDERS),
        entries.stream().map(e -> e.statement()).toList());
    assertEquals(
        List.of(
            new Outcome.Rows(),
            new Outcome.Changed(3),
            new Outcome.Failed("relation \"missing\" does not exist"),
            new Outcome.Cancelled()),
        entries.stream().map(e -> e.outcome()).toList());
    assertTrue(entries.stream().allMatch(e -> e.connection().equals(SHOP.id())));
    assertEquals(4, entries.getFirst().took().toMillis(), "the server's time");
    assertEquals(entries, app.state().keeping.history);
  }

  @Test
  void historyListsTheNewestFirstFindsAndInsertsAtTheCaret() throws Exception {
    var app = ran();
    var historyTree = c.view(app, type("-- before\n\n-- after") + "key ArrowUp\n" + HISTORY);
    String history = dialog(historyTree);
    assertTrue(line(history, "role=dialog").contains("label=\"History of shop-prod\""), history);
    assertTrue(
        line(history, "role=textbox label=\"Search statements\"").contains("focused"), history);
    assertTrue(line(history, "#run-0 ").contains(ORDERS), history);
    assertTrue(line(history, "#run-0 ").contains("selected"), history);
    assertTrue(line(history, "#run-1 ").contains(MISSING), history);
    assertTrue(line(history, "#run-2 ").contains(PAY), history);
    assertTrue(line(history, "#run-3 ").contains(COUNT), history);
    assertTrue(history.contains("4.0 ms"), history);
    assertTrue(history.contains("Cancelled"), history);
    assertTrue(history.contains("Failed"), history);
    assertTrue(history.contains("3 rows changed"), history);
    assertTrue(history.contains("Rows returned"), history);
    assertTrue(line(history, "#history-preview").contains(ORDERS), history);
    // Any case, any part.
    var foundTree = c.view(app, "type \"FROM o\"\nframe\nframe\n");
    String found = dialog(foundTree);
    assertTrue(line(found, "#run-0 ").contains(ORDERS), found);
    assertTrue(line(found, "#run-1 ").contains(COUNT), found);
    assertFalse(found.contains("#run-2"), found);
    assertTrue(found.contains("2 of 4 statements"), found);
    // The second, by the keyboard: Enter puts it in at the caret, on the empty line, closed.
    var selectedEntry = c.view(app, "press #run-0\nframe\nkey ArrowDown\nframe\n");
    String selected = dialog(selectedEntry);
    assertTrue(line(selected, "#history-preview").contains(COUNT), selected);
    assertTrue(line(selected, "#history-preview").contains("readonly"), selected);
    assertEquals("-- before\n\n-- after", k.tab(app).text);
    String inserted = c.view(app, "key Enter\nframe\nadvance 1\nframe\n");
    assertFalse(inserted.contains("role=dialog"), inserted);
    assertEquals("-- before\n" + COUNT + ";\n-- after", k.tab(app).text);
    assertTrue(line(inserted, "#sql").contains("focused"), inserted);
    // As one step, which Undo takes back.
    c.run(app, "key Z control\nframe\n");
    assertEquals("-- before\n\n-- after", k.tab(app).text);
  }

  @ParameterizedTest
  @ValueSource(strings = {"key Enter", "press #run-0 clicks 2", "press #history-insert"})
  void enterFromTheSearchADoublePressAndInsertEachInsertTheChosenOne(String how) throws Exception {
    var app = ran();
    var insertedTree = c.view(
        app, HISTORY + "type \"count\"\nframe\nframe\n" + how + "\nframe\nadvance 1\nframe\n");
    assertFalse(insertedTree.contains("role=dialog"), insertedTree);
    assertEquals(COUNT + ";", k.tab(app).text);
  }

  @Test
  void anEntryGoesAfterTheStatementAtTheCaretOnALineOfItsOwnAndClosesIt() throws Exception {
    var app = ran();
    var choose = HISTORY + "type \"count\"\nframe\nframe\nkey Enter\nframe\nadvance 1\nframe\n";
    c.run(
        app, type("SELECT * FROM orders WHERE id = 1") + "key ArrowLeft\nkey ArrowLeft\n" + choose);
    var tab = k.tab(app);
    assertEquals("SELECT * FROM orders WHERE id = 1;\n" + COUNT + ";", tab.text);
    assertEquals(tab.text.length(), tab.editor.caret(), "where Run runs it");
    // Undo takes it back, with the caret where it was.
    c.run(app, "key Z control\nframe\n");
    assertEquals("SELECT * FROM orders WHERE id = 1", tab.text);
    assertEquals(tab.text.length() - 2, tab.editor.caret(), "where it was");
    c.run(app, CLEAR + type("SELECT 1;\nSELECT 2;") + "key ArrowUp\nkey ArrowLeft\n" + choose);
    assertEquals("SELECT 1;\n" + COUNT + ";\nSELECT 2;", tab.text);
    // Before a statement on the caret's line: the caret after the entry, not in the one below.
    c.run(app, CLEAR + type("SELECT 1;") + "key Home\n" + choose);
    assertEquals(COUNT + ";\nSELECT 1;", tab.text);
    assertEquals(COUNT.length() + 1, tab.editor.caret(), "where Run runs it");
    // Between a statement and its terminator: after the terminator.
    c.run(app, CLEAR + type("SELECT 1 ;") + "key ArrowLeft\n" + choose);
    assertEquals("SELECT 1 ;\n" + COUNT + ";", tab.text);
    // In a comment: after it, which stays whole.
    c.run(app, CLEAR + type("SELECT 1;\n-- a note") + "key ArrowLeft\nkey ArrowLeft\n" + choose);
    assertEquals("SELECT 1;\n-- a note\n" + COUNT + ";", tab.text);
    c.run(app, CLEAR + type("SELECT 1;\n/* a note */\nSELECT 2;") + "key ArrowUp\n" + choose);
    assertEquals("SELECT 1;\n/* a note */\n" + COUNT + ";\nSELECT 2;", tab.text);
    c.run(app, CLEAR + type("SELECT 1;\n/* a note") + "key ArrowLeft\nkey ArrowLeft\n" + choose);
    assertEquals("SELECT 1;\n" + COUNT + ";\n/* a note", tab.text, "a comment not closed");
    // Below a statement not ended yet: on the line at the caret, the statement closed.
    c.run(app, CLEAR + type("SELECT 1\n\n-- keep below") + "key ArrowUp\n" + choose);
    assertEquals("SELECT 1;\n" + COUNT + ";\n-- keep below", tab.text);
    // Before a combining mark: right after the terminator it follows, not before it.
    c.run(app, CLEAR + type("SELECT 1;\u0301") + "key ArrowLeft\nkey ArrowLeft\n" + choose);
    assertEquals("SELECT 1;\n" + COUNT + ";\n\u0301", tab.text);
  }

  @Test
  void anEntryGoesBeforeAnExecutableCommentNotClosed() throws Exception {
    var app = k.console(LEGACY);
    var tab = k.tab(app);
    var cases = List.of(
        List.of("SELECT 1;\n/*! SELECT 2", "SELECT 1;\nSELECT 9;\n/*! SELECT 2"),
        List.of("SELECT 1 /*! , 2", "SELECT 1; \nSELECT 9;\n/*! , 2"));
    for (var each : cases) {
      c.run(app, CLEAR + type(each.get(0)) + "key ArrowLeft\nkey ArrowLeft\nframe\n");
      app.post(() -> tab.insert(app, "SELECT 9"));
      c.run(app, "await\nframe\nframe\n");
      assertEquals(each.get(1), tab.text);
    }
  }

  @Test
  void anEntryThatEndsInACommentOrASemicolonStaysOneStatement() throws Exception {
    var app = k.console(SHOP);
    var tab = k.tab(app);
    var cases = List.of(
        // The semicolon after the comment, which would take it in.
        List.of("SELECT 1 -- note", "SELECT 1 -- note\n;\nSELECT 2;"),
        // Its own semicolon, and no second.
        List.of("SELECT 1;", "SELECT 1;\nSELECT 2;"),
        // Its own, before a comment.
        List.of("SELECT 1; -- note", "SELECT 1; -- note\nSELECT 2;"));
    for (var each : cases) {
      c.run(app, CLEAR + type("SELECT 2;") + "key Home control\nframe\n");
      app.post(() -> tab.insert(app, each.get(0)));
      c.run(app, "await\nframe\nframe\n");
      assertEquals(each.get(1), tab.text);
    }
  }

  @Test
  void theCaretEndsAtTheInsertedStatementSoThatRunRunsIt() {
    // Before its comments, where it has its own semicolon; after the one it is given.
    assertEquals(
        new ConsoleTab.Ending("", "SELECT 1".length()),
        ConsoleTab.ending("SELECT 1; -- note", Provider.POSTGRESQL));
    assertEquals(
        new ConsoleTab.Ending("\n;", "SELECT 1 -- note\n;".length()),
        ConsoleTab.ending("SELECT 1 -- note", Provider.POSTGRESQL));
    // An executable comment is code, which needs its own terminator.
    assertEquals(
        ";", ConsoleTab.ending("SELECT 0; /*! SELECT 1 */", Provider.MYSQL).terminator());
    assertEquals(
        "", ConsoleTab.ending("SELECT 0; /* a note */", Provider.POSTGRESQL).terminator());
  }

  @Test
  void thePreviewCopiesTheWholeStatementAndTheListCopiesSelectedRows() throws Exception {
    var app = k.console(SHOP);
    var first = "SELECT id\nFROM orders";
    var today = Instant.parse("2026-12-12T10:00:00Z");
    app.state().zone = ZoneId.of("UTC");
    app.state().keeping.history = List.of(
        new HistoryEntry(
            SHOP.id(), COUNT, today.minusSeconds(86400), Duration.ofMillis(4), new Outcome.Rows()),
        new HistoryEntry(SHOP.id(), first, today, Duration.ofMillis(6), new Outcome.Rows()));
    String copied = dialog(c.view(app, HISTORY + "press #history-copy\nframe\n"));
    assertTrue(copied.contains("Saturday, 12 December 2026"), copied);
    assertTrue(copied.contains("Friday, 11 December 2026"), copied);
    assertEquals(first, app.clipboard().read());
    assertEquals("", k.tab(app).text);
    c.run(app, "press #run-0\nframe\nkey ArrowDown shift\nframe\nkey C control\nframe\n");
    assertEquals(
        "SELECT id\t2026-12-12 10:00:00\t6.0 ms\tRows\n" + COUNT
            + "\t2026-12-11 10:00:00\t4.0 ms\tRows",
        app.clipboard().read());
  }

  @Test
  void searchingAfterScrollingRevealsTheMatchEvenAtTheSameIndex() throws Exception {
    var app = k.console(SHOP);
    app.state().keeping.history = IntStream.rangeClosed(1, 1000)
        .mapToObj(i -> new HistoryEntry(
            SHOP.id(),
            "SELECT " + i,
            Instant.ofEpochSecond(i * 5400L),
            Duration.ofMillis(i),
            new Outcome.Rows()))
        .toList();
    String scrolled = dialog(c.view(app, HISTORY + "scroll #history row 500\nframe\n" + SETTLE));
    assertFalse(scrolled.contains("#run-0 "), scrolled);
    String found =
        dialog(c.view(app, "press #history-search\ntype \"select 1\"\nframe\n" + SETTLE));
    assertTrue(line(found, "#run-0 ").contains("selected"), found);
    assertTrue(line(found, "#history-preview").contains("SELECT 1000"), found);
    String last = dialog(c.view(app, "press #run-0\nframe\nkey End\nframe\n" + SETTLE));
    assertTrue(line(last, "#run-111 ").contains("selected"), last);
    assertTrue(line(last, "#history-preview").contains("\"SELECT 1\""), last);
  }

  @Test
  void theChosenFailureAndSearchStayInPlaceAcrossAResize() throws Exception {
    var app = ran();
    var small =
        dialog(c.view(app, HISTORY + "type \"missing\"\nframe\nsize 640 640\nframe\n" + SETTLE));
    assertTrue(line(small, "#history-preview").contains(MISSING), small);
    assertTrue(small.contains("relation \\\"missing\\\" does not exist"), small);
    assertTrue(line(small, "role=textbox label=\"Search statements\"").contains("focused"), small);
    var wide = dialog(c.view(app, "size 1050 740\nframe\n" + SETTLE));
    assertTrue(line(wide, "#history-preview").contains(MISSING), wide);
    assertTrue(wide.contains("1 of 4 statements"), wide);
    assertTrue(line(wide, "role=textbox label=\"Search statements\"").contains("focused"), wide);
  }

  @Test
  void aSearchThatFindsNothingSaysSoAndInsertWaits() throws Exception {
    var app = ran();
    String none = c.view(app, HISTORY + "type \"nothing like it\"\nframe\nframe\n");
    assertTrue(none.contains("No matching statements"), none);
    assertTrue(line(none, "#history-insert").contains("disabled"), none);
  }

  @Test
  void clearHistoryAsksAndThenDeletesTheConnectionsStatements() throws Exception {
    var app = ran();
    c.run(
        app,
        HISTORY + "press #history-clear\nframe\nsnap ask\n"
            + "press #history-clear\nframe\n" + SETTLE
            + "snap cleared\n");
    String ask = c.tree("ask");
    assertTrue(line(ask, "#history-clear").contains("label=\"Confirm Clear history\""), ask);
    assertTrue(ask.contains("\"Clear history?\""), ask);
    String cleared = c.tree("cleared");
    assertTrue(cleared.contains("\"No statements yet\""), cleared);
    assertTrue(line(cleared, "label=\"Clear history\"").contains("disabled"), cleared);
    assertEquals(List.of(), new HistoryStore(config()).load());
  }

  @Test
  void exitSavesTheTextTypedJustBefore() throws Exception {
    var app = k.console(SHOP);
    // No time passes for the pause after typing: Exit itself saves.
    c.run(app, type("SELECT 'last words';") + EXIT + "await\nframe\n".repeat(4));
    assertEquals("SELECT 'last words';", consoles().getFirst().text());
    assertTrue(app.windows().all().isEmpty(), "and then closes");
  }

  @Test
  void exitStaysOpenOnceWhereTheConsolesWereNotReadAndCannotBeSaved() throws Exception {
    Files.createDirectories(config().resolve(ConsoleStore.FILE)); // fails to read, not unreadable
    var app = c.again(SHOP);
    c.ready(app, SHOP);
    c.run(
        app,
        START + menu(SHOP.name(), "New console") + SETTLE + type("SELECT 'unkept';") + EXIT
            + "await\nframe\n".repeat(4) + "snap stayed\n");
    assertFalse(app.windows().all().isEmpty(), "it stays open");
    assertTrue(
        c.tree("stayed").contains("the consoles were not read, so they cannot be saved"),
        c.tree("stayed"));
    c.run(app, EXIT + "await\nframe\n".repeat(4));
    assertTrue(app.windows().all().isEmpty(), "the second Exit quits without them");
  }

  @Test
  void consolesOfConnectionsSetAsideStayInTheirFile() throws Exception {
    Files.createDirectories(config());
    Files.writeString(config().resolve(WorkspaceStore.FILE), "{"); // read, and not understood
    var kept = List.of(new StoredConsole(SHOP.id(), "shop", "SELECT 'set aside';"));
    new ConsoleStore(config()).save(kept);
    var app = HooriDb.app(
        config(),
        () -> new Keyring.Available(c.secrets),
        c.repository.drivers(dir.resolve("drivers")),
        Tester.SERVER,
        servers);
    c.apps.add(app);
    var s = app.state();
    c.run(app, START + SETTLE);
    var made = ConnectionProfile.of(Provider.POSTGRESQL).withName("new").withHost(PG);
    app.post(() -> s.put(made));
    c.run(app, "await\nframe\n" + SETTLE);
    assertEquals(null, s.loadError, "the connections are saved anew");
    app.post(() -> s.openConsole(made.id()));
    c.run(app, "await\nframe\n" + SETTLE);
    assertEquals(1, s.consoles(null).size());
    var opened = s.consoles(null).getFirst().stored();
    assertEquals(List.of(opened, kept.getFirst()), consoles(), "the new one is kept beside");
  }

  @Test
  void aConsoleStaysWithItsTextWhereItsConnectionMovesToAnotherDatabase() throws Exception {
    var app = k.console(SHOP);
    c.run(app, type("SELECT 'kept';") + SAVED);
    var s = app.state();
    app.post(() -> s.put(s.profile(SHOP.id()).withDatabase("analytics")));
    c.run(app, "await\nframe\n" + SETTLE);
    assertEquals(
        List.of(new StoredConsole(SHOP.id(), "shop", "SELECT 'kept';")),
        s.consoles(null).stream().map(ConsoleTab::stored).toList(),
        "it stays open, on its database");
  }

  @Test
  void aCancelAfterTheStatementEndedKeepsHowItEnded() throws Exception {
    var app = k.console(SHOP);
    c.run(app, type(COUNT + ";") + RUN); // the session is open
    var tab = k.tab(app);
    c.run(app, type("\n" + PAY) + "key Enter control\nframe\nframe\n");
    eventually(tab::outcomeWaiting);
    c.run(
        app,
        "advance 0.5\nframe\nadvance 1\nframe\npress role=button label=\"Cancel\"\nframe\n"
            + SETTLE);
    assertEquals(new Outcome.Changed(3), app.state().keeping.history.getLast().outcome());
  }

  @Test
  void aReadThatFailsInItsLaterRowsIsKeptAsFailed() throws Exception {
    var sql = "SELECT * FROM late";
    servers.statement(
        sql,
        List.of(
            FakeServers.made(300, "id: bigint"),
            FakeServers.serverError(Failure.Kind.OTHER, "division by zero")));
    var app = k.console(SHOP);
    c.run(app, type(sql) + RUN);
    assertEquals(new Outcome.Rows(), app.state().keeping.history.getLast().outcome());
    c.run(app, "scroll #grid row 180\nframe\nframe\n" + SETTLE);
    assertEquals(
        new Outcome.Failed("division by zero"),
        app.state().keeping.history.getLast().outcome());
    assertEquals(1, app.state().keeping.history.size());
  }

  @Test
  void aStatementLongerThanTheHistoryKeepsIsNotKept() throws Exception {
    var app = k.console(SHOP);
    var tab = k.tab(app);
    tab.text = "SELECT '" + "x".repeat(HistoryStore.LONGEST) + "'";
    tab.editor.select(0, 0); // the editor has the focus, the caret before it
    var longTree = c.view(app, "frame\n" + RUN);
    // Sent, and the made-up server does not know it: short, it would be kept as failed.
    assertTrue(line(longTree, "#run-status").contains("Failed after"), longTree);
    assertEquals(List.of(), app.state().keeping.history);
  }

  @Test
  void historyShowsItsTimesInTheConfiguredZone() throws Exception {
    new HistoryStore(config())
        .save(List.of(new HistoryEntry(
            SHOP.id(),
            COUNT,
            Instant.parse("2026-01-15T10:30:00Z"),
            Duration.ofMillis(4),
            new Outcome.Rows())));
    var app = c.again(SHOP);
    c.ready(app, SHOP);
    app.state().zone = ZoneId.of("Asia/Tokyo");
    var tokyoTree = c.view(app, START + menu(SHOP.name(), "New console") + SETTLE + HISTORY);
    assertTrue(dialog(tokyoTree).contains("15 Jan 2026, 19:30:00"), dialog(tokyoTree));
    app.state().zone = ZoneId.of("America/New_York");
    app.invalidate();
    var nyTree = c.view(app, "frame\n");
    assertTrue(dialog(nyTree).contains("15 Jan 2026, 05:30:00"), dialog(nyTree));
  }

  /** With keepHistory off, running statements leaves history.json unchanged and keeps what was there. */
  @Test
  void keepHistoryOffRecordsNothingNewAndKeepsExistingHistory() throws Exception {
    var existing = new HistoryEntry(
        SHOP.id(),
        "SELECT 0",
        Instant.parse("2026-01-15T10:30:00Z"),
        Duration.ofMillis(4),
        new Outcome.Rows());
    new HistoryStore(config()).save(List.of(existing));
    new SettingsStore(config()).save(Settings.DEFAULT.withKeepHistory(false));
    var file = config().resolve(HistoryStore.FILE);
    String before = Files.readString(file);

    var app = c.again(SHOP);
    c.ready(app, SHOP);
    c.run(
        app,
        START
            + menu(SHOP.name(), "New console")
            + SETTLE
            + type(COUNT)
            + RUN
            + CLEAR
            + type(PAY)
            + RUN
            + SAVED);
    assertEquals(before, Files.readString(file));
    assertEquals(List.of(existing), app.state().keeping.history);
  }
}
