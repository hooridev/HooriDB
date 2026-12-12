package dev.hoori.db.app;

import static dev.hoori.db.app.CatalogRig.PG;
import static dev.hoori.db.app.CatalogRig.SETTLE;
import static dev.hoori.db.app.CatalogRig.SHOP;
import static dev.hoori.db.app.CatalogRig.menu;
import static dev.hoori.db.app.TreeText.line;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rethinkj.ui.App;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.connect.ConnectionException;
import dev.hoori.db.core.data.Rows;
import dev.hoori.db.core.query.QueryException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Export data… and Import data…: tables written into files and files read into a table. */
class TableFilesTest {

  private static final String CUSTOMERS = PG + "/shop.public.customers";
  private static final String ORDERS = PG + "/shop.public.orders";

  private static final String READ_CUSTOMERS = "read " + CUSTOMERS + " 0-9";
  private static final String PREVIEW_CUSTOMERS = """
      press role=button label="Preview customers"
      frame
      """;

  /** Lets a dialog that opened or closed, or a part of it that changed, show. */
  private static final String SHOWN = "frame\nadvance 1\nframe\n";

  private static final String OPTIONS = "press #import-options\n" + SHOWN;
  private static final String BACK = "press #import-back\n" + SHOWN;
  private static final String USE_DEFAULT = "Use default";
  private static final String SAMPLE_NEXT = "sample-next";
  private static final String EMPTY_FIRST =
      "press role=radio label=\"Empty the table first\"\nframe\n";
  private static final String SKIP_INVALID =
      "press role=radio label=\"Skip the row and go on\"\nframe\n";
  private static final String ONE_ROW_BATCH = OPTIONS + """
        press role=radio label="Commit each batch"
        frame
        press role=button label="Advanced options"
        frame
        advance 1
        frame
        press #batch
        key A control
        type "1"
        key Enter
        frame
        """;

  @TempDir
  Path dir;

  @AutoClose
  private TableRig t;

  private CatalogRig c;
  private FakeServers servers;
  private Path out;

  @BeforeEach
  void setUp() throws Exception {
    t = new TableRig(dir);
    c = t.c;
    servers = t.servers;
    servers.values(CUSTOMERS, List.of(List.of(1L, "Alice"), List.of(2L, "Bob, \"B\"")));
    out = Files.createDirectories(dir.resolve("files"));
  }

  // A path as a script takes it in quotes.
  private static String quoted(Path path) {
    return "\"" + path.toString().replace('\\', '/') + "\"";
  }

  private static String press(String key) {
    return "press #" + key + "\nframe\n";
  }

  private static String check(String label) {
    return "press role=checkbox label=\"" + label + "\"\nframe\n";
  }

  private static String choose(String select, String option) {
    return "press #" + select + "\n" + SHOWN + "press role=menuitem label=\"" + option + "\"\n"
        + SHOWN;
  }

  // Whether the checkbox of the label is checked.
  private static boolean checked(String tree, String label) {
    var line = line(tree, "role=checkbox label=\"" + label + "\"");
    return line.contains(" checked") && !line.contains("checked=false");
  }

  // The text a select shows, on the line after its own.
  private static String shown(String tree, String key) {
    var lines = tree.lines().toList();
    for (int i = 0; i < lines.size() - 1; i++) {
      if (lines.get(i).contains("#" + key + " ")) {
        return lines.get(i + 1);
      }
    }
    throw new AssertionError(key + " in\n" + tree);
  }

  private List<Path> files() throws Exception {
    try (Stream<Path> files = Files.list(out)) {
      return files.sorted().toList();
    }
  }

  private App<State> exporting(String row) throws Exception {
    var app = t.shop();
    c.run(app, menu(row, "Data", CatalogTree.EXPORT) + SETTLE + "snap opened\n");
    return app;
  }

  @Test
  void previewsOnlyTheActiveTableAndReusesItsRowsForFormatChanges() throws Exception {
    var app = exporting("public");
    var opened = c.tree("opened");
    assertTrue(line(opened, "#preview-file").contains("orders.csv"), opened);
    assertTrue(opened.contains("#preview-grid"), opened);
    assertFalse(servers.calls.contains(READ_CUSTOMERS));
    var text = c.view(app, PREVIEW_CUSTOMERS + SETTLE + """
        press role=radio label="Text"
        frame
        """);
    assertTrue(line(text, "#preview-file").contains("customers.csv"), text);
    assertTrue(checked(text, "orders") && checked(text, "customers"), text);
    assertTrue(line(text, "#preview-text").contains("1,Alice"), text);
    c.run(app, "dialog " + quoted(out) + "\n" + press("choose-folder") + SETTLE);
    var filtered = c.view(app, """
        press #export-search
        type "ORD"
        frame
        key Enter
        frame
        press role=radio label="JSON array"
        frame
        """);
    assertTrue(line(filtered, "#preview-file").contains("customers.json"), filtered);
    assertFalse(filtered.contains("role=checkbox label=\"customers\""), filtered);
    assertEquals(1, servers.calls.stream().filter(READ_CUSTOMERS::equals).count());
    assertFalse(servers.calls.stream().anyMatch(call -> call.startsWith("export ")));
    assertTrue(files().isEmpty());
  }

  @Test
  void changingThePreviewReleasesASlowReadWithoutChangingTheExport() throws Exception {
    var app = exporting("public");
    var gate = servers.hold(READ_CUSTOMERS);
    try {
      c.run(app, PREVIEW_CUSTOMERS);
      app.await("read the columns to export", Duration.ofSeconds(5));
      c.run(app, "frame\n");
      assertTrue(servers.awaitCall(READ_CUSTOMERS, Duration.ofSeconds(5)));
      var back = c.view(app, """
          press role=button label="Preview orders"
          frame
          """ + SETTLE);
      assertTrue(servers.interrupted.contains(READ_CUSTOMERS));
      assertTrue(line(back, "#preview-file").contains("orders.csv"), back);
      assertTrue(back.contains("#preview-grid"), back);
      assertTrue(checked(back, "customers"), back);
    } finally {
      gate.countDown();
    }
  }

  @Test
  void theTextPreviewNeverPresentsAShortenedValueAsTheFileContents() throws Exception {
    servers.values(CUSTOMERS, List.of(List.of(1L, Rows.shown("x".repeat(Rows.LIMIT + 1)))));
    var app = exporting("customers");
    var partial = c.view(app, """
        press role=radio label="Text"
        frame
        """);
    assertTrue(partial.contains("Some values are shortened"), partial);
    var complete = c.view(app, check("name") + SHOWN);
    assertTrue(line(complete, "#preview-text").contains("id"), complete);
    assertFalse(complete.contains("Some values are shortened"), complete);
  }

  @Test
  void aFailedSampleDoesNotPreventTheActualExport() throws Exception {
    servers.fail(READ_CUSTOMERS, FakeServers.queryFailure(QueryException.Failure.OTHER));
    var app = exporting("customers");
    assertTrue(c.tree("opened").contains("Preview unavailable"));
    var done = c.view(
        app,
        "dialog " + quoted(out) + "\n" + press("choose-folder") + "await\nframe\n" + press("export")
            + SETTLE);
    assertTrue(line(done, "#export-outcome").contains("Exported"), done);
    assertEquals(3, Files.readAllLines(out.resolve("customers.csv")).size());
  }

  @Test
  void writesTheCheckedTablesOfASchemaEachIntoAFileOfTheFolder() throws Exception {
    var app = exporting("public");
    var opened = c.tree("opened");
    assertTrue(opened.contains("role=dialog label=\"Export data\""), opened);
    for (var table : List.of("orders", "kinds", "big", "customers", "logs")) {
      assertTrue(checked(opened, table), opened);
    }
    assertTrue(line(opened, "#export ").contains("disabled"), opened);

    c.run(
        app,
        press("tables-none") + check("customers") + check("orders") + "dialog " + quoted(out) + "\n"
            + press("choose-folder") + "await\nframe\nsnap ready\n");
    var ready = c.tree("ready");
    assertTrue(line(ready, "#folder").contains(out.getFileName().toString()), ready);
    assertTrue(ready.contains("Writes orders.csv, customers.csv."), ready);
    assertFalse(line(ready, "#export ").contains("disabled"), ready);

    c.run(app, press("export") + SETTLE + "snap done\n");
    var done = c.tree("done");
    assertTrue(line(done, "#export-outcome").contains("Exported"), done);
    assertTrue(done.contains("2 tables, 5 rows, written in"), done);
    assertEquals(List.of(out.resolve("customers.csv"), out.resolve("orders.csv")), files());
    assertEquals(
        "id,name\r\n1,Alice\r\n2,\"Bob, \"\"B\"\"\"\r\n",
        Files.readString(out.resolve("customers.csv")));
    var orders = Files.readAllLines(out.resolve("orders.csv"));
    assertEquals("id,customer_id,placed_at,total", orders.getFirst());
    assertEquals("1,1,2026-01-01T09:00:00+00:00,0.99", orders.get(1));

    // On a session of its own, read-only at the server.
    var export = servers.linked.stream()
        .filter(l -> l.endsWith("export " + CUSTOMERS))
        .findFirst()
        .orElseThrow();
    var link = Integer.parseInt(export.substring(0, export.indexOf(' ')));
    assertTrue(servers.readOnly(link), servers.linked.toString());
    assertTrue(
        servers.linked.stream().anyMatch(l -> l.equals(link + " tables " + PG + "/shop.public")),
        servers.linked.toString());

    c.run(app, press("export-close") + SHOWN + SETTLE + "snap closed\n");
    assertFalse(c.tree("closed").contains("label=\"Export data\""), c.tree("closed"));
  }

  @Test
  void writesTheChosenColumnsOfOneTableAsJsonLines() throws Exception {
    var app = exporting("customers");
    var opened = c.tree("opened");
    assertTrue(checked(opened, "customers"), opened);
    assertFalse(checked(opened, "orders"), opened);
    assertTrue(checked(opened, "id"), opened);

    var text = c.view(app, check("id") + """
        press role=radio label="JSON Lines"
        frame
        press role=radio label="Text"
        frame
        """);
    String sample = line(text, "#preview-text");
    assertTrue(sample.contains("Alice") && !sample.contains("id\\\""), text);
    assertEquals(1, servers.calls.stream().filter(READ_CUSTOMERS::equals).count());
    c.run(
        app,
        "dialog " + quoted(out) + "\n"
            + press("choose-folder") + "await\nframe\n" + press("export") + SETTLE
            + "snap done\n");
    assertTrue(line(c.tree("done"), "#export-outcome").contains("Exported"), c.tree("done"));
    assertEquals(
        "{\"name\":\"Alice\"}\n{\"name\":\"Bob, \\\"B\\\"\"}\n",
        Files.readString(out.resolve("customers.jsonl")));
  }

  @Test
  void writesTheColumnsInTheTablesOrderWhateverTheOrderTheyWereCheckedIn() throws Exception {
    var app = exporting("customers");
    c.run(
        app,
        check("id") + check("id") + "dialog " + quoted(out) + "\n" + press("choose-folder")
            + "await\nframe\n" + press("export") + SETTLE + "snap done\n");
    assertTrue(line(c.tree("done"), "#export-outcome").contains("Exported"), c.tree("done"));
    assertEquals(
        "id,name\r\n1,Alice\r\n2,\"Bob, \"\"B\"\"\"\r\n",
        Files.readString(out.resolve("customers.csv")));
  }

  @Test
  void aCancelledExportLeavesNoFile() throws Exception {
    var gate = servers.hold("export " + CUSTOMERS);
    var app = exporting("customers");
    var running = c.view(
        app,
        "dialog " + quoted(out) + "\n" + press("choose-folder") + "await\nframe\n" + press("export")
            + SHOWN);
    assertTrue(running.contains("Exporting customers (1 of 1)"), running);
    assertTrue(line(running, "#export-cancel").contains("Cancel"), running);

    var cancelledTree = c.view(app, press("export-cancel") + SETTLE);
    gate.countDown();
    var cancelled = cancelledTree;
    assertTrue(line(cancelled, "#export-outcome").contains("Export cancelled"), cancelled);
    assertTrue(servers.interrupted.contains("export " + CUSTOMERS), servers.interrupted.toString());
    CatalogRig.eventually(() -> {
      try {
        return files().isEmpty();
      } catch (Exception _) {
        return false;
      }
    });
  }

  private App<State> importing(Path file, String steps) throws Exception {
    return importing(t.shop(), file, steps);
  }

  private App<State> importing(App<State> app, Path file, String steps) throws Exception {
    c.run(
        app,
        menu("customers", "Data", CatalogTree.IMPORT) + SETTLE + "dialog " + quoted(file) + "\n"
            + press("choose-file") + SETTLE + steps + "snap ready\n");
    return app;
  }

  @Test
  void readsAFileIntoTheTableAsItsPreviewAndMappingShowIt() throws Exception {
    var file = Files.writeString(out.resolve("people.csv"), "Name;ID\nCarol;7\nDan;8\n");
    var app = importing(file, OPTIONS + choose("delimiter", "Semicolon") + SETTLE + BACK);
    var ready = c.tree("ready");
    assertTrue(ready.contains("role=dialog label=\"Import into customers\""), ready);
    // The preview reads the file as the options say, and maps its columns by their names.
    assertTrue(ready.contains("Sample row 1"), ready);
    assertTrue(ready.contains("\"Carol\""), ready);
    assertTrue(shown(ready, "map-0").contains("\"ID\""), ready);
    assertTrue(shown(ready, "map-1").contains("\"Name\""), ready);

    var next = c.view(app, press(SAMPLE_NEXT));
    assertTrue(next.contains("\"Dan\""), next);
    assertTrue(line(next, "#" + SAMPLE_NEXT).contains("disabled"), next);
    var raw = c.view(app, "press role=radio label=\"File preview\"\nframe\n");
    assertTrue(raw.contains("label=\"Preview of the file\""), raw);
    assertTrue(raw.contains("\"Carol\"") && raw.contains("\"Dan\""), raw);
    var done = c.view(app, OPTIONS + EMPTY_FIRST + BACK + press("import") + SETTLE);
    assertTrue(line(done, "#import-outcome").contains("Imported"), done);
    assertTrue(done.contains("2 rows written into customers."), done);
    assertEquals(List.of(List.of(7L, "Carol"), List.of(8L, "Dan")), servers.rowsOf(CUSTOMERS));
    assertTrue(servers.calls.contains("import " + CUSTOMERS), servers.calls.toString());
  }

  @Test
  void mapsAColumnToTheHeaderOfItsVeryNameBeforeOneInAnotherCase() throws Exception {
    var file = Files.writeString(out.resolve("people.csv"), "ID,id,NAME,Name\n9,3,X,Carol\n");
    var app = importing(file, "");
    var ready = c.tree("ready");
    assertTrue(shown(ready, "map-0").contains("\"id\""), ready);
    // Two headers name it in other cases, so neither is taken for it.
    assertTrue(shown(ready, "map-1").contains(USE_DEFAULT), ready);

    var doneTree =
        c.view(app, choose("map-1", "Name") + OPTIONS + EMPTY_FIRST + press("import") + SETTLE);
    assertTrue(line(doneTree, "#import-outcome").contains("Imported"), doneTree);
    assertEquals(List.of(List.of(3L, "Carol")), servers.rowsOf(CUSTOMERS));
  }

  @Test
  void aSampleFollowsTheMappingAndHandlesShortRowsAndNulls() throws Exception {
    var file = Files.writeString(out.resolve("short.csv"), "id,name\n3,Carol\n4,\n5\n");
    var app = importing(file, choose("map-1", USE_DEFAULT));
    assertFalse(c.tree("ready").contains("\"Carol\""));
    var reset = c.view(app, press("rematch"));
    assertTrue(reset.contains("\"Carol\""), reset);
    var second = c.view(app, press(SAMPLE_NEXT));
    assertTrue(second.contains("\"NULL\""), second);
    var third = c.view(app, press(SAMPLE_NEXT));
    assertTrue(third.contains("\"Missing\""), third);
    var back = c.view(app, press("sample-previous"));
    assertTrue(back.contains("Sample row 2"), back);
    assertFalse(servers.calls.contains("import " + CUSTOMERS));
  }

  @Test
  void aNewShorterFileStartsAtItsFirstSampleAndKeepsMatchingChoices() throws Exception {
    var file = Files.writeString(out.resolve("first.csv"), "id,name\n1,A\n2,B\n");
    var app = importing(file, choose("map-0", USE_DEFAULT) + press(SAMPLE_NEXT));
    var other = Files.writeString(out.resolve("other.csv"), "id,name\n3,Carol\n");
    var first = c.view(app, "dialog " + quoted(other) + "\n" + press("choose-file") + SETTLE);
    assertTrue(first.contains("Sample row 1"), first);
    assertTrue(shown(first, "map-0").contains(USE_DEFAULT), first);
    assertTrue(first.contains("\"Carol\""), first);
    var empty = Files.writeString(out.resolve("header.csv"), "id,name\n");
    var header = c.view(app, "dialog " + quoted(empty) + "\n" + press("choose-file") + SETTLE);
    assertTrue(header.contains("No sample rows"), header);
    assertTrue(header.contains("#map-1"), header);
  }

  @Test
  void filteringAWideTableKeepsTheOriginalTargetIndexes() throws Exception {
    var file = Files.writeString(out.resolve("wide.csv"), "doc,id\n{},1\n");
    var app = t.shop();
    var shown = c.view(
        app,
        menu("kinds", "Data", CatalogTree.IMPORT) + SETTLE + "dialog " + quoted(file) + "\n"
            + press("choose-file") + SETTLE + press("mapped-only") + SHOWN);
    assertTrue(shown.contains("#map-11 "), shown);
    assertFalse(shown.contains("#map-1 "), shown);
    var changed = c.view(app, choose("map-11", USE_DEFAULT) + press("mapped-only") + SHOWN);
    assertTrue(changed.contains("1 of 12 mapped"), changed);
    assertTrue(shown(changed, "map-0").contains("\"id\""), changed);
  }

  @Test
  void skipsTheRowsThatFailAndListsThem() throws Exception {
    servers.refusesImported(CUSTOMERS, "Bob");
    var file = Files.writeString(out.resolve("people.csv"), "id,name\n3,Carol\n4,Bob\nx,Eve\n5\n");
    var app = importing(file, OPTIONS + SKIP_INVALID + BACK);
    var done = c.view(app, press("import") + SETTLE);
    assertTrue(done.contains("1 row written into customers, 3 rows skipped."), done);
    assertTrue(done.contains("label=\"Rows that failed\""), done);
    assertTrue(done.contains("duplicate key value"), done);
    assertTrue(done.contains("It has 1 value where 2 values come before"), done);
    assertEquals(3, servers.rowsOf(CUSTOMERS).size());
    assertEquals(List.of(3L, "Carol"), servers.rowsOf(CUSTOMERS).get(2));
  }

  @Test
  void stopsAtTheRowThatFailsAndKeepsNothingOfItsTransaction() throws Exception {
    servers.refusesImported(CUSTOMERS, "Bob");
    var file = Files.writeString(out.resolve("people.csv"), "id,name\n3,Carol\n4,Bob\n");
    var app = importing(file, "");
    var done = c.view(app, press("import") + SETTLE);
    assertTrue(line(done, "#import-outcome").contains("Stopped at line 3"), done);
    assertTrue(done.contains("Nothing was imported."), done);
    assertEquals(2, servers.rowsOf(CUSTOMERS).size());
  }

  @Test
  void aStopTakesBackTheEmptyingOfTheTableToo() throws Exception {
    servers.refusesImported(CUSTOMERS, "Bob");
    var before = servers.rowsOf(CUSTOMERS);
    var file = Files.writeString(out.resolve("people.csv"), "id,name\n3,Carol\n4,Bob\n");
    var app = importing(file, OPTIONS + EMPTY_FIRST + BACK);
    var done = c.view(app, press("import") + SETTLE);
    assertTrue(line(done, "#import-outcome").contains("Stopped at line 3"), done);
    assertTrue(done.contains("Nothing was imported."), done);
    assertEquals(before, servers.rowsOf(CUSTOMERS));
  }

  @Test
  void importWaitsForThePreviewOfOptionsChanged() throws Exception {
    // With a real header these names do not match. Without one they become positional labels.
    var file = Files.writeString(out.resolve("people.csv"), "Column 1,Column 2\n3,Carol\n");
    var app = importing(file, choose("map-1", "Column 2"));
    assertTrue(shown(c.tree("ready"), "map-0").contains(USE_DEFAULT));
    assertFalse(line(c.tree("ready"), "#import ").contains("disabled"), c.tree("ready"));
    // Import, pressed before the file is read again without a header, waits for it.
    var againTree = c.view(
        app,
        OPTIONS
            + "press role=checkbox label=\"First row names the columns\"\npress #import\n" + SETTLE
            + BACK);
    assertFalse(servers.calls.contains("import " + CUSTOMERS), servers.calls.toString());
    var again = againTree;
    assertTrue(again.contains("Match by position"), again);
    assertTrue(shown(again, "map-0").contains("\"Column 1\""), again);
    assertFalse(line(again, "#import ").contains("disabled"), again);
  }

  @Test
  void withholdsWhatFailedWhereItHoldsThePassword() throws Exception {
    servers.refusesImported(CUSTOMERS, FakeSecrets.PASSWORD);
    var file = Files.writeString(
        out.resolve("people.csv"),
        "id,name\n3," + FakeSecrets.PASSWORD + "\nx,Eve\n4," + FakeSecrets.PASSWORD + "\n");
    var app = importing(file, OPTIONS + SKIP_INVALID + BACK);
    var skipped = c.view(app, press("import") + SETTLE);
    assertTrue(skipped.contains("label=\"Rows that failed\""), skipped);
    assertTrue(skipped.contains(ConnectionException.WITHHELD), skipped);
    // The file's own values show in its preview, but no failure says them.
    assertFalse(skipped.contains("already exists"), skipped);
  }

  @Test
  void withholdsTheRowItStoppedAtWhereItHoldsThePassword() throws Exception {
    servers.refusesImported(CUSTOMERS, FakeSecrets.PASSWORD);
    var file = Files.writeString(
        out.resolve("people.csv"), "id,name\n3,Carol\n4," + FakeSecrets.PASSWORD + "\n");
    var app = importing(file, "");
    var stopped = c.view(app, press("import") + SETTLE);
    assertTrue(line(stopped, "#import-outcome").contains("Stopped at line 3"), stopped);
    assertTrue(stopped.contains(ConnectionException.WITHHELD), stopped);
    assertFalse(stopped.contains("already exists"), stopped);
  }

  @Test
  void aCancelledImportSaysWhatItsBatchesCommittedOnceItHasEnded() throws Exception {
    var gate = servers.hold("import " + CUSTOMERS + " 2");
    var file = Files.writeString(out.resolve("people.csv"), "id,name\n3,Carol\n4,Dan\n5,Eve\n");
    var app = importing(file, ONE_ROW_BATCH);
    c.run(app, press("import") + SHOWN);
    CatalogRig.eventually(() -> servers.calls.contains("import " + CUSTOMERS + " 2"));
    var cancelling = c.view(app, press("import-cancel"));
    assertTrue(cancelling.contains("label=\"Cancelling the import\""), cancelling);
    assertTrue(line(cancelling, "#import-cancel").contains("disabled"), cancelling);

    var cancelledTree = c.view(app, SETTLE + SHOWN);
    gate.countDown();
    var cancelled = cancelledTree;
    assertTrue(line(cancelled, "#import-outcome").contains("Import cancelled"), cancelled);
    assertTrue(cancelled.contains("Earlier batches committed 1 row."), cancelled);
    assertTrue(servers.interrupted.contains("import " + CUSTOMERS + " 2"));
    assertEquals(3, servers.rowsOf(CUSTOMERS).size());
  }

  @Test
  void escapeWhileTheImportRunsCancelsItAndTheDialogSaysWhatItCameTo() throws Exception {
    var gate = servers.hold("import " + CUSTOMERS + " 2");
    var file = Files.writeString(out.resolve("people.csv"), "id,name\n3,Carol\n4,Dan\n5,Eve\n");
    var app = importing(file, ONE_ROW_BATCH);
    c.run(app, press("import") + SHOWN);
    CatalogRig.eventually(() -> servers.calls.contains("import " + CUSTOMERS + " 2"));
    var cancelledTree = c.view(app, "key Escape\nframe\n" + SETTLE + SHOWN);
    gate.countDown();
    var cancelled = cancelledTree;
    assertTrue(line(cancelled, "#import-outcome").contains("Import cancelled"), cancelled);
    assertTrue(cancelled.contains("Earlier batches committed 1 row."), cancelled);
    assertTrue(servers.interrupted.contains("import " + CUSTOMERS + " 2"));
  }

  @Test
  void aCancelAsTheImportCommitsSaysAllWentInAndTheTableIsReadAgain() throws Exception {
    var gate = servers.hold("import " + CUSTOMERS + " commit");
    var app = t.shop();
    c.run(app, TableRig.table("customers") + SETTLE);
    var file = Files.writeString(out.resolve("people.csv"), "id,name\n3,Carol\n4,Dan\n");
    importing(app, file, "");
    c.run(app, press("import") + SHOWN);
    CatalogRig.eventually(() -> servers.calls.contains("import " + CUSTOMERS + " commit"));
    var reads = reads();
    var cancellingTree = c.view(app, press("import-cancel"));
    assertTrue(cancellingTree.contains("label=\"Cancelling the import\""));

    gate.countDown();
    var done = c.view(app, SETTLE + SHOWN + SETTLE);
    assertTrue(line(done, "#import-outcome").contains("Imported"), done);
    assertTrue(done.contains("2 rows written into customers."), done);
    assertEquals(4, servers.rowsOf(CUSTOMERS).size());
    assertTrue(reads() > reads, servers.calls.toString());
  }

  // The reads of the customers' rows so far, as their tab makes them.
  private long reads() {
    return servers.calls.stream()
        .filter(k -> k.startsWith("read " + CUSTOMERS + " "))
        .count();
  }

  @Test
  void aReadOnlyConnectionRefusesTheImportBeforeItStarts() throws Exception {
    var readOnly = SHOP.withReadOnly(true);
    var app = c.app(readOnly);
    c.ready(app, readOnly);
    var refused = c.view(
        app,
        CatalogRig.START
            + CatalogRig.open("shop-prod")
            + SETTLE
            + CatalogRig.open("shop")
            + SETTLE
            + CatalogRig.open("public")
            + SETTLE
            + menu("customers", "Data", CatalogTree.IMPORT)
            + SETTLE);
    assertTrue(line(refused, "#read-only").contains("The connection is read-only"), refused);
    assertFalse(refused.contains("#import "), refused);
    assertFalse(servers.calls.stream().anyMatch(call -> call.startsWith("import ")));
  }

  @Test
  void theKeyboardOpensDataForTheSelectedTableEvenWithAnotherTabActive() throws Exception {
    var app = t.shop();
    c.run(app, TableRig.table("orders") + SETTLE + """
        press role=treeitem label="customers"
        frame
        key F10 shift
        frame
        key Home
        key ArrowDown
        key ArrowDown
        frame
        key ArrowRight
        frame
        key Enter
        frame
        """ + SETTLE);
    var export = app.state().dialogs.dataExport;
    assertEquals(List.of("customers"), export.checked.stream().map(Table::name).toList());
    c.run(app, press("export-close") + SHOWN);
  }

  @Test
  void theFileMenuExportsAndImportsTheTableSelected() throws Exception {
    var app = t.shop();
    var menu = c.view(
        app,
        "press role=treeitem label=\"customers\"\nframe\n"
            + "press #main-menu\nframe\nadvance 1\nframe\npress role=menuitem label=\"File\"\n"
            + SHOWN);
    assertFalse(line(menu, "label=\"" + CatalogTree.EXPORT + "\"").contains("disabled"), menu);
    assertFalse(line(menu, "label=\"" + CatalogTree.IMPORT + "\"").contains("disabled"), menu);
    var importTree =
        c.view(app, "press role=menuitem label=\"" + CatalogTree.IMPORT + "\"\n" + SHOWN + SETTLE);
    assertTrue(importTree.contains("role=dialog label=\"Import into customers\""));
  }
}
