package dev.hoori.db.app;

import static dev.hoori.db.app.ConnectionsTest.PASSWORD;
import static dev.hoori.db.app.ConnectionsTest.line;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.rethinkj.ui.App;
import com.rethinkj.ui.Script;
import com.rethinkj.ui.window.Window;
import dev.hoori.db.core.connect.ConnectionException.Failure;
import dev.hoori.db.core.connection.Settings;
import dev.hoori.db.core.connection.SettingsStore;
import dev.hoori.db.core.connection.Tls;
import dev.hoori.db.core.connection.Workspace;
import dev.hoori.db.core.connection.WorkspaceStore;
import dev.hoori.db.core.driver.DriverStore;
import dev.hoori.db.core.secret.Keyring;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Test connection in the connection dialog, with the driver it needs. */
class TestConnectionTest {

  @TempDir
  Path dir;

  final ConnectionsTest.Secrets secrets = new ConnectionsTest.Secrets();
  final FakeDrivers.FakeServer server = new FakeDrivers.FakeServer();
  FakeDrivers repository;
  final List<App<State>> apps = new ArrayList<>();

  @BeforeEach
  void setUp() throws Exception {
    repository = new FakeDrivers(Files.createDirectories(dir.resolve("repository"))).publish(true);
  }

  /** Closes the drivers the apps loaded once their work has ended: Windows deletes no open JAR. */
  @AfterEach
  void closeDrivers() throws Exception {
    for (var gate : new CountDownLatch[] {server.gate, repository.reading, secrets.gate}) {
      if (gate != null) {
        gate.countDown();
      }
    }
    for (var app : apps) {
      app.await(Duration.ofSeconds(10));
      if (app.state().drivers != null) {
        app.state().drivers.close();
      }
    }
  }

  Path drivers() {
    return dir.resolve("drivers");
  }

  App<State> app() {
    return app(() -> new Keyring.Available(secrets));
  }

  App<State> app(Callable<Keyring> keyring) {
    var app = HooriDb.app(dir.resolve("config"), keyring, repository.drivers(drivers()), server);
    apps.add(app);
    return app;
  }

  /** Puts the driver into the folder, as an earlier session would have. */
  void downloaded() throws Exception {
    new DriverStore(drivers(), repository)
        .download(FakeDrivers.DRIVER, FakeDrivers.VERSION, DriverStore.Progress.NONE);
  }

  static final String START = """
      size 1200 760
      frame
      await
      frame
      await
      frame
      advance 1
      frame
      """;

  // What fades out after a step hides what came in its place from a selector for a moment.
  static final String SETTLE = """
      await
      frame
      advance 1
      frame
      """;

  /** The dialog of a new connection to a server on the network, its driver looked up. */
  static final String NEW_SHOP = """
      press role=button label="New connection"
      frame
      advance 1
      frame
      await
      frame
      press role=textbox label="Host"
      type "db.example.com"
      press role=textbox label="Database"
      type "shop"
      press role=textbox label="User"
      type "shop_app"
      press role=textbox label="Password"
      type "hunter2"
      frame
      """;

  static final String TEST = """
      press role=button label="Test connection"
      frame
      """;

  void run(App<State> app, String script) throws IOException {
    Script.run(script, app, out());
  }

  Path out() {
    return dir.resolve("out");
  }

  String tree(String snap) throws IOException {
    return Files.readString(out().resolve(snap + ".tree.txt"));
  }

  /** The top of the first line that contains the text. */
  static float top(String tree, String text) {
    var parts = line(tree, text).split(" ");
    for (int i = 0; i + 1 < parts.length; i++) {
      if (parts[i].matches("-?[0-9.]+,-?[0-9.]+") && parts[i + 1].matches("[0-9.]+x[0-9.]+")) {
        return Float.parseFloat(parts[i].split(",")[1]);
      }
    }
    throw new AssertionError("No rectangle in " + line(tree, text));
  }

  /** That the text shows below the field and above the next one, and the field is invalid. */
  static void at(String tree, String field, String next, String text) {
    assertTrue(line(tree, field).contains("invalid"), field + " is invalid in\n" + tree);
    // The field's own line names its error too, so the note is looked for after it.
    String fieldLine = line(tree, field);
    float y = top(tree.substring(tree.indexOf(fieldLine) + fieldLine.length()), "\"" + text + "\"");
    assertTrue(top(tree, field) < y, text + " below " + field);
    if (next != null) {
      assertTrue(y < top(tree, next), text + " above " + next);
    }
  }

  void noPasswordIn(String... snaps) throws IOException {
    for (var snap : snaps) {
      assertFalse(tree(snap).contains(PASSWORD), snap);
    }
  }

  @Test
  void theDriverLineSaysWhatIsThere() throws Exception {
    repository.opening = new CountDownLatch(1);
    App<State> app = app();
    run(app, START + """
        press role=button label="New connection"
        frame
        advance 1
        frame
        snap form
        press role=tab label="Driver"
        frame
        advance 1
        frame
        snap looking
        """);
    assertFalse(tree("form").contains("PostgreSQL JDBC"), "the form says nothing while it looks");
    assertTrue(tree("looking").contains("\"PostgreSQL JDBC, looking up the version to use…\""));
    repository.opening.countDown();
    run(app, SETTLE + "snap missing\n" + DriversTest.CLOSE_DRIVER);
    assertTrue(
        tree("missing")
            .contains("\"PostgreSQL JDBC 42.7.14, not downloaded yet (" + FakeDrivers.SIZE
                + ", from Maven" + " Central)\""),
        tree("missing"));
    repository.offline = true;
    run(
        app,
        ConnectionsTest.provider("MySQL") + """
        await
        frame
        snap offline
        """ + DriversTest.DRIVER + "snap offline-driver\n"
            + DriversTest.CLOSE_DRIVER);
    // A lookup that failed is said under the type, without the dialog of the driver.
    assertTrue(
        line(tree("offline"), "#type")
            .contains("warning=\"MySQL Connector/J, not downloaded yet (Maven Central cannot be"
                + " reached)\""),
        tree("offline"));
    assertTrue(
        tree("offline-driver")
            .contains(
                "\"MySQL Connector/J, not downloaded yet (Maven Central cannot be reached)\\n"),
        tree("offline-driver"));
    repository.offline = false;
    downloaded();
    repository.offline = true;
    run(
        app,
        ConnectionsTest.provider("PostgreSQL") + """
        await
        frame
        snap downloaded-offline-form
        """ + DriversTest.DRIVER
            + "snap downloaded-offline\n" + DriversTest.CLOSE_DRIVER);
    assertFalse(line(tree("downloaded-offline-form"), "#type").contains("warning="));
    assertTrue(tree("downloaded-offline")
        .contains("\"PostgreSQL JDBC 42.7.14, downloaded (Maven Central cannot be reached to look"
            + " for a newer one)\\nIts versions could not be read."));
    repository.offline = false;
    run(
        app,
        ConnectionsTest.provider("MySQL") + ConnectionsTest.provider("PostgreSQL") + """
        await
        frame
        """
            + DriversTest.DRIVER + "snap downloaded\n");
    assertTrue(tree("downloaded").contains("\"PostgreSQL JDBC 42.7.14, downloaded\""));
  }

  /** A script run has no repository: it says so, and nothing can be tested. */
  @Test
  void withoutDriversNothingIsTested() throws IOException {
    App<State> app = HooriDbTest.app(dir);
    run(app, START + NEW_SHOP + "snap end\n" + DriversTest.DRIVER + "snap driver\n");
    String end = tree("end");
    assertTrue(tree("driver")
        .contains("\"A script run downloads no drivers, so connections cannot be tested.\""));
    assertTrue(line(end, "label=\"Test connection\"").endsWith("disabled"), end);
  }

  @Test
  void aTestWithTheDriverThereShowsTheServer() throws Exception {
    downloaded();
    server.gate = new CountDownLatch(1);
    App<State> app = app();
    run(app, START + NEW_SHOP + TEST + SETTLE + "snap busy\n");
    String busy = tree("busy");
    assertTrue(line(busy, "label=\"Test connection\"").contains("busy"), busy);
    assertTrue(busy.contains("role=status label=\"Connecting to db.example.com…\""), busy);
    server.gate.countDown();
    run(app, SETTLE + "snap end\n");
    String end = tree("end");
    assertTrue(end.contains("role=status label=\"Connected to PostgreSQL 16.4\""), end);
    assertFalse(line(end, "label=\"Test connection\"").contains("busy"), end);
    assertEquals(List.of(PASSWORD), server.passwords);
    noPasswordIn("busy", "end");
    // A second test reuses the driver loaded for the first.
    run(app, TEST + SETTLE + "snap again\n");
    assertEquals(2, server.drivers.size());
    assertSame(server.drivers.get(0), server.drivers.get(1));
  }

  /** A dialog higher than its window scrolls its fields and keeps Save in view. */
  @Test
  void theDialogHigherThanTheWindowKeepsItsButtons() throws Exception {
    downloaded();
    server.refuse(Failure.UNREACHABLE, "FATAL: the driver's words");
    App<State> app = app(() -> new Keyring.Unavailable(Keyring.Reason.NO_SERVICE, "no answer"));
    run(
        app,
        START.replace("size 1200 760", "size 900 480") + NEW_SHOP + TEST + SETTLE + SETTLE + """
        snap tall
        press role=button label="Save"
        frame
        """
            + SETTLE + "snap saved\n");
    String tall = tree("tall");
    assertTrue(line(tall, "#dialog-content").contains("thumb-y"), tall);
    assertTrue(line(tall, "role=note").contains("The server cannot be reached"), tall);
    assertFalse(tree("saved").contains("role=dialog"), tree("saved"));
  }

  /** A failure, the field its note is under, the next field, and the other field it marks. */
  record Case(
      Failure failure, String field, String next, String note, String title, String marked) {}

  @Test
  void eachFailureShowsAtItsField() throws Exception {
    downloaded();
    App<State> app = app();
    run(app, START + NEW_SHOP);
    var cases = List.of(
        new Case(
            Failure.LOGIN_REFUSED,
            "#password",
            "label=\"Test connection\"",
            "The server refused this user name and password.",
            "Login refused",
            "#user"),
        new Case(
            Failure.NO_SUCH_DATABASE,
            "#database",
            "#user",
            "The server has no database named shop, or this user may not open it.",
            "No such database",
            null),
        new Case(
            Failure.UNREACHABLE,
            "#port",
            "#database",
            "Nothing answered at db.example.com, port 5432. Check the host and the port, and that"
                + " the server is running.",
            "The server cannot be reached",
            "#host"),
        new Case(
            Failure.TIMED_OUT,
            "#port",
            "#database",
            "db.example.com did not answer on port 5432 within 10 seconds. Check the host and the"
                + " port; a firewall may be in the way.",
            "No answer in time",
            "#host"),
        new Case(
            Failure.TLS_UNAVAILABLE,
            "#tls",
            null,
            "The server offers no TLS. Off connects without it, and password and data go over the"
                + " network as they are.",
            "The server offers no TLS",
            null),
        new Case(
            Failure.CERTIFICATE_REJECTED,
            "#tls",
            null,
            "The server's certificate is not trusted, or not for db.example.com. “Encrypted, any"
                + " certificate” accepts it, without verifying the server.",
            "The certificate was not accepted",
            null),
        new Case(Failure.OTHER, null, null, null, "The connection failed", null));
    for (var c : cases) {
      String detail = "FATAL: the driver's words for " + c.failure();
      server.refuse(c.failure(), detail);
      String name = c.failure().name().toLowerCase();
      run(app, TEST + SETTLE + SETTLE + "snap " + name + "\n");
      String tree = tree(name);
      assertTrue(line(tree, "role=note").contains("label=\"" + c.title() + "\""), tree);
      assertTrue(tree.contains("\"" + detail + "\""), tree);
      if (c.marked() != null) {
        assertTrue(line(tree, c.marked()).contains("invalid"), c.marked() + " in\n" + tree);
      }
      if (c.field() != null) {
        if (c.field().equals("#tls")) {
          assertTrue(line(tree, "role=tab label=\"Security & access\"").contains("selected"), tree);
          assertTrue(line(tree, "#tls").contains("invalid"), tree);
          assertTrue(tree.contains("\"" + c.note() + "\""), tree);
        } else {
          at(tree, c.field(), c.next(), c.note());
        }
        assertEquals(c.marked() == null ? 1 : 2, tree.split(" invalid").length - 1, tree);
      } else {
        assertFalse(tree.contains("invalid"), tree);
      }
      noPasswordIn(name);
    }
  }

  /** The driver is downloaded only after asking, and the test goes on by itself. */
  @Test
  void theDriverIsDownloadedAfterAsking() throws Exception {
    App<State> app = app();
    run(app, START + NEW_SHOP + TEST + """
        snap asked
        press role=button label="Not now"
        frame
        snap cancelled
        """ + TEST + """
        press role=button label="Download"
        frame
        snap downloading
        """);
    String asked = tree("asked");
    assertTrue(
        line(asked, "role=note").contains("label=\"Download PostgreSQL JDBC 42.7.14?\""), asked);
    // The tree shows the start and the end of a long text.
    assertTrue(
        asked.contains("To connect, HooriDB needs this driver (" + FakeDrivers.SIZE
            + "), which it downloads" + " from Maven Central:\\nhttps://repo."),
        asked);
    assertEquals(
        "https://repo.maven.apache.org/maven2/org/postgresql/postgresql/42.7.14/"
            + "postgresql-42.7.14.jar",
        app.state().drivers.address(FakeDrivers.DRIVER, FakeDrivers.VERSION).toString());
    assertTrue(asked.contains("against its checksum and kept for later.\" length"), asked);
    assertFalse(tree("cancelled").contains("role=note"), tree("cancelled"));
    assertTrue(server.passwords.isEmpty(), "nothing was tested without the driver");
    String downloading = tree("downloading");
    assertTrue(
        line(downloading, "label=\"Downloading PostgreSQL JDBC\"").contains("0%"), downloading);
    assertTrue(downloading.contains("\"0 B of " + FakeDrivers.SIZE + "\""), downloading);
    run(app, SETTLE + SETTLE + SETTLE + "snap end\n" + DriversTest.DRIVER + "snap driver\n");
    String end = tree("end");
    assertTrue(end.contains("role=status label=\"Connected to PostgreSQL 16.4\""), end);
    assertTrue(tree("driver").contains("\"PostgreSQL JDBC 42.7.14, downloaded\""), end);
    assertEquals(
        List.of(FakeDrivers.VERSION),
        new DriverStore(drivers(), repository).downloaded(FakeDrivers.DRIVER));
    noPasswordIn("asked", "downloading", "end");
  }

  @Test
  void aFailedDownloadIsTriedAgain() throws Exception {
    repository.publish(false);
    App<State> app = app();
    run(app, START + NEW_SHOP + TEST + """
        press role=button label="Download"
        frame
        """ + SETTLE + "snap mismatch\n");
    String mismatch = tree("mismatch");
    assertTrue(
        line(mismatch, "role=note").contains("\"The driver could not be downloaded\""), mismatch);
    assertTrue(
        mismatch.contains("\"The file does not match its checksum, so it was not used. It may have"
            + " been damaged on the way.\""),
        mismatch);
    repository.offline = true;
    run(app, """
        press role=button label="Try again"
        frame
        """ + SETTLE + "snap offline\n");
    assertTrue(tree("offline")
        .contains("\"Maven Central cannot be reached. Check the network connection.\""));
    repository.offline = false;
    repository.publish(true);
    run(app, """
        press role=button label="Try again"
        frame
        """ + SETTLE + SETTLE + SETTLE + "snap end\n");
    assertTrue(tree("end").contains("role=status label=\"Connected to PostgreSQL 16.4\""));
  }

  @Test
  void aCancelledDownloadLeavesNothingBehind() throws Exception {
    repository.reading = new CountDownLatch(1);
    App<State> app = app();
    run(app, START + NEW_SHOP + TEST + """
        press role=button label="Download"
        frame
        """);
    assertTrue(repository.halfway.await(10, TimeUnit.SECONDS), "the transfer began");
    // The taskbar's button shows the download from its start; its progress posts arrive at await.
    assertEquals(new Taskbar.Shown(Window.Progress.NORMAL, 0), Taskbar.of(app.state()));
    run(app, """
        press role=button label="Cancel download"
        frame
        """ + SETTLE + "snap end\n");
    assertEquals(Taskbar.Shown.NONE, Taskbar.of(app.state()));
    assertFalse(tree("end").contains("Downloading"), tree("end"));
    assertFalse(line(tree("end"), "label=\"Test connection\"").contains("busy"));
    assertNothingIn(drivers());
    assertTrue(server.passwords.isEmpty());
  }

  /** The download's thread cleans up after it was cancelled, which takes a moment. */
  static void assertNothingIn(Path folder) throws Exception {
    for (int i = 0; ; i++) {
      if (!Files.exists(folder)) {
        return;
      }
      List<Path> files;
      try (Stream<Path> paths = Files.walk(folder)) {
        files = paths.filter(Files::isRegularFile).toList();
      }
      if (files.isEmpty()) {
        return;
      }
      if (i == 100) {
        throw new AssertionError("Left behind: " + files);
      }
      Thread.sleep(20);
    }
  }

  @Test
  void aRunningTestCanBeCancelled() throws Exception {
    downloaded();
    server.gate = new CountDownLatch(1);
    App<State> app = app();
    run(app, START + NEW_SHOP + TEST + SETTLE + """
        press role=button label="Cancel test"
        frame
        """ + SETTLE + "snap end\n");
    String end = tree("end");
    assertFalse(end.contains("role=status label=\"Connecting"), end);
    assertFalse(line(end, "label=\"Test connection\"").contains("busy"), end);
    CatalogTreeTest.eventually(() -> server.interrupted);
    assertTrue(line(end, "role=dialog").contains("\"New connection\""), "the dialog stays");
  }

  @Test
  void closingTheDialogCancelsATest() throws Exception {
    downloaded();
    var shop = ConnectionsTest.shop();
    new WorkspaceStore(dir.resolve("config")).save(new Workspace(List.of(shop)));
    server.gate = new CountDownLatch(1);
    App<State> app = app();
    run(
        app,
        START + ConnectionsTest.EDIT_SHOP + SETTLE + TEST + SETTLE + """
        key Escape
        frame
        advance 1
        frame
        """ + SETTLE + "snap end\n");
    assertFalse(tree("end").contains("role=dialog"), tree("end"));
    CatalogTreeTest.eventually(() -> server.interrupted);
  }

  @Test
  void closingTheDialogCancelsADownload() throws Exception {
    var shop = ConnectionsTest.shop();
    new WorkspaceStore(dir.resolve("config")).save(new Workspace(List.of(shop)));
    repository.reading = new CountDownLatch(1);
    App<State> app = app();
    run(app, START + ConnectionsTest.EDIT_SHOP + SETTLE + TEST + """
        press role=button label="Download"
        frame
        key Escape
        frame
        advance 1
        frame
        """ + SETTLE + "snap end\n");
    assertFalse(tree("end").contains("role=dialog"), tree("end"));
    assertNothingIn(drivers());
  }

  /** Closing the window does not wait for a test or a download: it cancels them. */
  @Test
  void closingTheWindowCancelsATest() throws Exception {
    downloaded();
    server.gate = new CountDownLatch(1);
    App<State> app = app();
    run(app, START + NEW_SHOP + TEST + SETTLE + "close\nframe\n" + SETTLE);
    assertTrue(app.windows().all().isEmpty());
    CatalogTreeTest.eventually(() -> server.interrupted);
  }

  @Test
  void anOutcomeGoesWhenTheFormChanges() throws Exception {
    downloaded();
    server.refuse(Failure.LOGIN_REFUSED, "FATAL: password authentication failed");
    App<State> app = app();
    run(app, START + NEW_SHOP + TEST + SETTLE + SETTLE + """
        snap refused
        press role=textbox label="Name"
        type "shop-prod"
        frame
        snap named
        press role=textbox label="Password"
        key Backspace
        frame
        snap typed
        """);
    assertTrue(tree("refused").contains("Login refused"));
    assertTrue(tree("named").contains("Login refused"), "the name does not change the test");
    String typed = tree("typed");
    assertFalse(typed.contains("Login refused"), typed);
    assertFalse(typed.contains("The server refused"), typed);
    assertFalse(line(typed, "#password").contains("invalid"), typed);
    server.answer = new Tester.Reached(new dev.hoori.db.core.connect.Server("PostgreSQL", "16.4"));
    run(app, TEST + SETTLE + SETTLE + """
        snap connected
        press role=textbox label="Host"
        type "x"
        frame
        snap end
        """);
    assertTrue(tree("connected").contains("Connected to PostgreSQL 16.4"));
    assertFalse(tree("end").contains("Connected to"), tree("end"));
  }

  /** The field left empty, the test uses the password saved for the connection. */
  @Test
  void anEmptyFieldTestsWithTheSavedPassword() throws Exception {
    downloaded();
    var shop = ConnectionsTest.shop();
    new WorkspaceStore(dir.resolve("config")).save(new Workspace(List.of(shop)));
    secrets.stored.put(shop.id(), PASSWORD);
    App<State> app = app();
    run(app, START + ConnectionsTest.EDIT_SHOP + SETTLE + TEST + SETTLE + SETTLE + "snap end\n");
    assertEquals(List.of(PASSWORD), server.passwords);
    assertTrue(tree("end").contains("Connected to PostgreSQL 16.4"), tree("end"));
    noPasswordIn("end");
  }

  /** A driver's message that would show the password is not shown. */
  @Test
  void aMessageWithThePasswordIsNotShown() throws Exception {
    downloaded();
    server.refuse(Failure.OTHER, "The server said: hunter2 is wrong");
    App<State> app = app();
    run(app, START + NEW_SHOP + TEST + SETTLE + SETTLE + "snap end\n");
    String end = tree("end");
    assertTrue(end.contains("\"" + Probe.HIDDEN + "\""), end);
    noPasswordIn("end");
  }

  /** Without a typed or kept password, a test waits for the keyring, which holds the saved one. */
  @Test
  void aTestWaitsForTheKeyring() throws Exception {
    downloaded();
    var shop = ConnectionsTest.shop();
    new WorkspaceStore(dir.resolve("config")).save(new Workspace(List.of(shop)));
    secrets.stored.put(shop.id(), PASSWORD);
    var found = new CountDownLatch(1);
    App<State> app = app(() -> {
      found.await();
      return new Keyring.Available(secrets);
    });
    // The driver is loaded and the dialog open before the keyring is looked up, as an await
    // would wait for the lookup.
    var s = app.state();
    s.drivers.load(app, FakeDrivers.DRIVER, FakeDrivers.VERSION, d -> {}, e -> {});
    s.edit(shop);
    run(app, """
        size 1200 760
        frame
        await
        frame
        advance 1
        frame
        """ + TEST + "advance 1\nframe\nsnap waiting\n");
    String waiting = tree("waiting");
    assertTrue(waiting.contains("role=status label=\"Looking for the system keyring…\""), waiting);
    assertTrue(line(waiting, "label=\"Test connection\"").contains("busy"), waiting);
    assertFalse(waiting.contains("role=note"), waiting);
    assertTrue(server.passwords.isEmpty(), "nothing was tested yet");
    found.countDown();
    run(app, SETTLE + SETTLE + "snap end\n");
    assertEquals(List.of(PASSWORD), server.passwords);
    assertTrue(tree("end").contains("Connected to PostgreSQL 16.4"), tree("end"));
  }

  /** A port that is no port stops a test, and hides an outcome. */
  @Test
  void aPortThatIsNoPortStopsATest() throws Exception {
    App<State> app = app();
    run(app, START + NEW_SHOP + TEST + """
        press role=textbox label="Port"
        key A control
        key Backspace
        frame
        press role=button label="Download"
        frame
        """ + SETTLE + SETTLE + SETTLE + "snap stopped\n");
    assertTrue(server.passwords.isEmpty(), "no test with the port before");
    assertFalse(tree("stopped").contains("role=status label=\"Connect"), tree("stopped"));
    run(app, """
        press role=textbox label="Port"
        type "5432"
        frame
        """ + TEST + SETTLE + SETTLE + """
        snap connected
        press role=textbox label="Port"
        key A control
        key Backspace
        frame
        snap emptied
        """);
    assertTrue(tree("connected").contains("Connected to PostgreSQL 16.4"), tree("connected"));
    String emptied = tree("emptied");
    assertFalse(emptied.contains("Connected to"), emptied);
    assertTrue(line(emptied, "label=\"Test connection\"").endsWith("disabled"), emptied);
  }

  /** A test that failed with an exception goes stale with the form, as every outcome does. */
  @Test
  void aFailureOfTheTestGoesWithTheForm() throws Exception {
    downloaded();
    var shop = ConnectionsTest.shop();
    new WorkspaceStore(dir.resolve("config")).save(new Workspace(List.of(shop)));
    secrets.stored.put(shop.id(), PASSWORD);
    App<State> app = app();
    run(app, START + ConnectionsTest.EDIT_SHOP + SETTLE);
    secrets.gate = new CountDownLatch(1); // holds the test's read of the saved password
    run(app, TEST + """
        await
        frame
        press role=textbox label="Password"
        type "other"
        frame
        """);
    secrets.fails = true;
    secrets.gate.countDown();
    run(app, SETTLE + "snap end\n");
    String end = tree("end");
    assertFalse(end.contains("The connection could not be tested"), end);
    assertFalse(end.contains("role=note"), end);
  }

  /** A driver whose file went since it was looked up is downloaded again, after asking. */
  @Test
  void aDriverGoneSinceItsLookupIsAskedFor() throws Exception {
    downloaded();
    App<State> app = app();
    run(app, START + NEW_SHOP);
    try (var paths = Files.walk(drivers())) {
      for (var path : paths.sorted(Comparator.reverseOrder()).toList()) {
        Files.delete(path);
      }
    }
    run(app, TEST + SETTLE + "snap end\n");
    String end = tree("end");
    assertFalse(end.contains("\"The driver could not be loaded\""), end);
    assertTrue(line(end, "role=note").contains("\"Download PostgreSQL JDBC 42.7.14?\""), end);
    assertFalse(Files.exists(drivers()), "nothing was downloaded");
  }

  /** Testing saves nothing: not the list, not its file, not the keyring. */
  @Test
  void testingChangesNothing() throws Exception {
    downloaded();
    var shop = ConnectionsTest.shop().withTls(Tls.OFF);
    var store = new WorkspaceStore(dir.resolve("config"));
    store.save(new Workspace(List.of(shop)));
    var file = dir.resolve("config").resolve(WorkspaceStore.FILE);
    String before = Files.readString(file);
    App<State> app = app();
    run(
        app,
        START + ConnectionsTest.EDIT_SHOP + SETTLE + """
        press role=textbox label="Password"
        type "hunter2"
        """ + ConnectionsTest.provider("MariaDB")
            + ConnectionsTest.provider("PostgreSQL") + SETTLE + TEST + SETTLE + SETTLE
            + "snap end\n");
    assertTrue(tree("end").contains("Connected to PostgreSQL 16.4"), tree("end"));
    assertEquals(List.of(PASSWORD), server.passwords);
    assertEquals(List.of(shop), app.state().profiles);
    assertEquals(before, Files.readString(file));
    assertTrue(secrets.stored.isEmpty());
    assertFalse(app.state().remembers(shop.id()));
    assertEquals(List.of(shop), store.load().connections());
  }

  /** Test connection uses the configured connect timeout and names it on timeout. */
  @Test
  void aHeldTestFailsAfterTheConfiguredConnectTimeout() throws Exception {
    downloaded();
    new SettingsStore(dir.resolve("config"))
        .save(Settings.DEFAULT.withConnectTimeout(Duration.ofSeconds(1)));
    server.gate = new CountDownLatch(1);
    App<State> app = app();
    run(app, START + NEW_SHOP + TEST + SETTLE + SETTLE + "snap timed\n");
    String timed = tree("timed");
    assertTrue(line(timed, "role=note").contains("label=\"No answer in time\""), timed);
    at(
        timed,
        "#port",
        "#database",
        "db.example.com did not answer on port 5432 within 1 second. Check the host and the port;"
            + " a firewall may be in the way.");
    assertEquals(List.of(Duration.ofSeconds(1)), server.timeouts);
  }

  /**
   * The pictures for a review, light and dark, into the folder that {@code -Dreview=<folder>}
   * names; skipped without it.
   */
  @ParameterizedTest
  @ValueSource(strings = {"dark", "light"})
  void pictures(String look) throws Exception {
    var review = System.getProperty("review");
    assumeTrue(review != null, "-Dreview=<folder> asks for the pictures");
    var out = Files.createDirectories(Path.of(review));
    downloaded();
    server.refuse(Failure.UNREACHABLE, "FATAL: the driver's words");
    var app = app();
    app.state().theme = look.equals("dark") ? Keeping.DARK : Keeping.LIGHT;
    Script.run(
        START + "press role=button label=\"New connection\"\nframe\nadvance 1\nframe\n" + SETTLE
            + SETTLE + "snap connection-new-" + look + "\nkey Escape\nframe\nadvance 1\nframe\n"
            + NEW_SHOP + TEST + SETTLE + SETTLE + "snap connection-port-" + look + "\n"
            + ConnectionsTest.provider("MySQL") + "snap types-closed-" + look + "\n"
            + "press role=combobox label=\"Type\"\nframe\nadvance 1\nframe\n"
            + "snap types-open-" + look + "\n",
        app,
        out);
  }
}
