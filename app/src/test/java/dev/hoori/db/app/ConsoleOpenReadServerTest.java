package dev.hoori.db.app;

import static dev.hoori.db.app.CatalogTreeTest.SETTLE;
import static dev.hoori.db.app.CatalogTreeTest.START;
import static dev.hoori.db.app.CatalogTreeTest.menu;
import static dev.hoori.db.app.ConsoleTest.RUN;
import static dev.hoori.db.app.ConsoleTest.near;
import static dev.hoori.db.app.ConsoleTest.type;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rethinkj.ui.App;
import dev.hoori.db.core.Await;
import dev.hoori.db.core.TestServer;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.secret.Keyring;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.Duration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Open console reads against real PostgreSQL and MySQL servers: Stop reading ends PostgreSQL's
 * idle-in-transaction state, and the idle timer frees the MySQL stream on the same connection.
 * Skipped without Docker.
 */
class ConsoleOpenReadServerTest {

  @TempDir
  Path dir;

  final CatalogTreeTest c = new CatalogTreeTest();

  @BeforeEach
  void setUp() throws Exception {
    c.dir = dir;
    c.setUp();
  }

  @AfterEach
  void tearDown() throws Exception {
    c.tearDown();
  }

  private App<State> console(TestServer server) throws Exception {
    var profile = server.profile();
    Servers real = (p, password, driver, timeout) ->
        Servers.SERVER.open(p, password, server.driver(), timeout);
    var app = c.app(real, () -> new Keyring.Available(c.secrets), profile);
    c.ready(app, profile);
    app.state().rememberPassword(profile.id(), TestServer.password());
    c.run(app, START + menu(profile.name(), "New console") + SETTLE);
    return app;
  }

  private static ConsoleTab tab(App<State> app) {
    return app.state().consoles(null).getFirst();
  }

  private static Object single(Connection connection, String sql) throws Exception {
    try (var statement = connection.createStatement();
        var rs = statement.executeQuery(sql)) {
      assertTrue(rs.next());
      return rs.getObject(1);
    }
  }

  @Test
  void stopReadingEndsPostgreSqlIdleInTransaction() throws Exception {
    var server = TestServer.of(Provider.POSTGRESQL);
    var app = console(server);
    try (var watcher = server.open()) {
      c.run(app, type("SELECT pg_backend_pid()") + RUN);
      long pid = ((Number) tab(app).outputs.getFirst().rows.getFirst().getFirst()).longValue();

      c.run(
          app,
          "press #sql\nkey A control\nkey Delete\n"
              + type("SELECT n FROM generate_series(1, 500) n")
              + RUN
              + "snap open\n");
      var output = tab(app).outputs.getFirst();
      assertTrue(output.more);
      assertEquals(200, output.rows.size());
      assertTrue(
          near(c.tree("open"), "#result-status").contains(" so far · cursor open"), c.tree("open"));
      assertEquals(
          "idle in transaction",
          single(watcher, "SELECT state FROM pg_stat_activity WHERE pid = " + pid));

      c.run(app, "press role=button label=\"Stop reading\"\nframe\n" + SETTLE + "snap stopped\n");
      assertFalse(output.more);
      assertTrue(output.cut);
      assertEquals(200, output.rows.size());
      assertTrue(
          near(c.tree("stopped"), "#result-status").contains(" rows; reading stopped"),
          c.tree("stopped"));
      Await.until(
          Duration.ofSeconds(5),
          "the transaction to end",
          () -> single(watcher, "SELECT state FROM pg_stat_activity WHERE pid = " + pid),
          "idle"::equals);

      // The next statement runs on the same session.
      c.run(app, "press #sql\nkey A control\nkey Delete\n" + type("SELECT pg_backend_pid()") + RUN);
      assertEquals(
          pid, ((Number) tab(app).outputs.getFirst().rows.getFirst().getFirst()).longValue());
    }
  }

  @Test
  void idleGiveUpOnMySqlReleasesTheStreamAndKeepsTheSession() throws Exception {
    var server = TestServer.of(Provider.MYSQL);
    var app = console(server);
    try (var watcher = server.open()) {
      c.run(app, type("SELECT CONNECTION_ID()") + RUN);
      long id = ((Number) tab(app).outputs.getFirst().rows.getFirst().getFirst()).longValue();

      var command = "SELECT command FROM information_schema.processlist WHERE id = " + id;
      // Enough data to keep the server sending until the console gives up the stream.
      c.run(
          app,
          "press #sql\nkey A control\nkey Delete\n"
              + type("SELECT a.id, REPEAT('x', 100) AS t FROM reading a, reading b") + RUN);
      var output = tab(app).outputs.getFirst();
      assertTrue(output.more);
      assertEquals("Query", single(watcher, command));

      c.run(app, "advance " + ConsoleTab.IDLE_SECONDS + "\nframe\n" + SETTLE + "snap idle\n");
      assertFalse(output.more);
      assertTrue(output.cut);
      assertEquals(200, output.rows.size());
      assertTrue(
          near(c.tree("idle"), "#result-status")
              .contains(" rows; reading stopped after being idle"),
          c.tree("idle"));

      Await.until(
          Duration.ofSeconds(10),
          "the stream to close on the original connection",
          () -> single(watcher, command),
          "Sleep"::equals);
      c.run(
          app,
          "press #sql\nkey A control\nkey Delete\n" + type("SELECT CONNECTION_ID()") + RUN
              + "snap after\n");
      assertNull(tab(app).problem);
      assertEquals(
          id, ((Number) tab(app).outputs.getFirst().rows.getFirst().getFirst()).longValue());
    }
  }
}
