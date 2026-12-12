package dev.hoori.db.app;

import static dev.hoori.db.app.CatalogRig.MARIA;
import static dev.hoori.db.app.CatalogRig.MARIA_OUTLINE;
import static dev.hoori.db.app.CatalogRig.SETTLE;
import static dev.hoori.db.app.CatalogRig.SHOP;
import static dev.hoori.db.app.CatalogRig.START;
import static dev.hoori.db.app.CatalogRig.menu;
import static dev.hoori.db.app.TreeText.line;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rethinkj.ui.App;
import dev.hoori.db.core.connection.Color;
import dev.hoori.db.core.connection.ConnectionProfile;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.execution.Failure;
import dev.hoori.db.core.execution.Message;
import dev.hoori.db.core.execution.Result;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

/** A console and the statements its fake server recognizes. */
final class ConsoleRig implements AutoCloseable {

  static final String COUNT = "SELECT count(*) FROM orders";
  static final String ORDERS = "SELECT * FROM orders";
  static final String PAY = "UPDATE orders SET paid = true WHERE id < 4";
  static final String MISSING = "SELECT * FROM missing";
  static final String NAMES = "SELECT name FROM customers";
  static final ConnectionProfile RED = SHOP.withColor(Color.RED);

  final CatalogRig c;
  final FakeServers servers;

  ConsoleRig(Path dir) throws Exception {
    c = new CatalogRig(dir);
    servers = c.servers
        .statement(COUNT, List.of(FakeServers.made(1, "count: bigint")))
        .statement(ORDERS, List.of(FakeServers.made(1000, "id: bigint", "total: numeric(12,2)")))
        .statement(
            PAY, List.of(new Result.Count(3)), new Message("3 rows already paid", "01000", 0))
        .statement(
            MISSING,
            List.of(FakeServers.serverError(
                Failure.Kind.INVALID, "relation \"missing\" does not exist")));
  }

  @Override
  public void close() throws IOException {
    c.close();
  }

  /** The app with a console open on the connection, which is not connected yet. */
  App<State> console(ConnectionProfile profile) throws Exception {
    var app = c.app(profile);
    c.ready(app, profile);
    c.run(app, START + menu(profile.name(), "New console") + SETTLE);
    return app;
  }

  /**
   * Puts the text into the editor at its caret as it is, in one edit, as a paste does: typed, its
   * words would open completions that a later Enter takes. A backslash is the caller's to escape.
   */
  static String type(String text) {
    return "press #sql\nclipboard \"" + text.replace("\"", "\\\"").replace("\n", "\\n")
        + "\"\nkey V control\n";
  }

  static final String RUN = "key Enter control\n" + SETTLE;
  static final String RUN_ALL = "key Enter control shift\n" + SETTLE;

  ConsoleTab tab(App<State> app) {
    return app.state().consoles(null).getFirst();
  }

  /** The line with the text, and the seven after it, as of an element and its children. */
  static String near(String tree, String text) {
    var lines = tree.lines().toList();
    for (int i = 0; i < lines.size(); i++) {
      if (lines.get(i).contains(text)) {
        return String.join("\n", lines.subList(i, Math.min(lines.size(), i + 8)));
      }
    }
    throw new AssertionError("No " + text + " in\n" + tree);
  }

  /** Where the element with the key is, as its line in the tree says: "x,y wxh". */
  static String place(String tree, String key) {
    var m =
        java.util.regex.Pattern.compile(" (\\d+,\\d+ \\d+x\\d+)").matcher(line(tree, key + " "));
    assertTrue(m.find(), tree);
    return m.group(1);
  }

  static String status(String tree) {
    return near(tree, "#run-status");
  }

  /** MariaDB with a second database of the user's, so that a console takes none by itself. */
  static void twoDatabases(FakeServers servers) {
    servers.serve(MARIA, Provider.MARIADB, "11.4.2-MariaDB", MARIA_OUTLINE + "archive\n");
  }
}
