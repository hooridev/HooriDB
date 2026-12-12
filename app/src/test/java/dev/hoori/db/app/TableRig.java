package dev.hoori.db.app;

import static dev.hoori.db.app.CatalogRig.PG;
import static dev.hoori.db.app.CatalogRig.SETTLE;
import static dev.hoori.db.app.CatalogRig.SHOP;
import static dev.hoori.db.app.CatalogRig.START;
import static dev.hoori.db.app.CatalogRig.open;
import static dev.hoori.db.app.TreeText.line;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rethinkj.ui.App;
import com.rethinkj.ui.kit.Split;
import dev.hoori.db.core.connection.Provider;
import java.io.IOException;
import java.nio.file.Path;
import java.util.regex.Pattern;

/** A populated table catalog and helpers for interacting with its grids. */
final class TableRig implements AutoCloseable {

  private static final Pattern LABEL = Pattern.compile("label=\"([^\"]*)\"");
  private static final Pattern BOX = Pattern.compile(" (-?[\\d.]+),-?[\\d.]+ ([\\d.]+)x");
  static final String OUTLINE = """
      shop
        public
          orders
            *id: bigint
            customer_id: integer
            placed_at: timestamp with time zone
            total: numeric(12,2)
          kinds
            *id: bigint
            amount: numeric
            ratio: double precision
            name: text
            note: text
            paid: boolean
            due: date
            at: time
            local: timestamp
            moment: timestamp with time zone
            photo: bytea
            doc: jsonb
          big
            *id: bigint
            name: text
          customers
            *id: integer
            name: text
          logs
            name: text
        sales
          orders
            *id: integer
            amount: numeric(12,2)
      analytics
        tracking
          events
            *id: bigint
      """;

  static final String ORDERS = PG + "/shop.public.orders";
  static final String KINDS = PG + "/shop.public.kinds";
  // Refresh where the window is too narrow for it beside the path.
  static final String BIG = PG + "/shop.public.big";

  final CatalogRig c;
  final FakeServers servers;

  TableRig(Path dir) throws Exception {
    c = new CatalogRig(dir);
    servers = c.servers.serve(PG, Provider.POSTGRESQL, "16.4", OUTLINE);
  }

  @Override
  public void close() throws IOException {
    c.close();
  }

  /** Selects the table's row in the tree and opens its rows with Enter. */
  static String table(String label) {
    return "press role=treeitem label=\"" + label + "\"\nkey Enter\nframe\n";
  }

  /** Scrolls the grid of the active tab so that the row is at its top. */
  static String scroll(long row) {
    // The grid tells the rows it built in the frame after it built them.
    return "scroll #rows row " + row + "\nframe\nframe\n";
  }

  /** The app with shop's public schema open in the tree. */
  App<State> shop() throws Exception {
    var app = c.app(SHOP);
    c.ready(app, SHOP);
    c.run(
        app, START + open("shop-prod") + SETTLE + open("shop") + SETTLE + open("public") + SETTLE);
    return app;
  }

  /** The lines of a cell, from its own to the next cell's, row number's or row's. */
  static String cell(String tree, long row, int column) {
    var lines = tree.lines().toList();
    var out = new StringBuilder();
    boolean in = false;
    for (var l : lines) {
      if (l.contains("#cell-" + row + "-" + column + " ")) {
        in = true;
      } else if (in && (l.contains("#cell-") || l.contains("#number-") || l.contains("role=row"))) {
        break;
      }
      if (in) {
        out.append(l).append('\n');
      }
    }
    assertFalse(out.isEmpty(), "no cell " + row + "-" + column + " in\n" + tree);
    return out.toString();
  }

  static String status(String tree) {
    return line(tree, "#rows-status");
  }

  static String tabs(String tree) {
    return String.join(
        ",",
        tree.lines()
            .filter(l -> l.contains("role=tab "))
            .map(
                l -> LABEL.matcher(l).results().map(r -> r.group(1)).findFirst().orElse(l))
            .toList());
  }

  TableTab tab(App<State> app) {
    return app.state().tables(null).getFirst();
  }

  /** Chooses an item of the context menu of the header cell of the grid's column shown at. */
  static String header(int shown, String... path) {
    return "press #column-" + shown + " right\nframe\nadvance 1\nframe\n"
        + CatalogRig.menuPath(path);
  }

  /** Inspect the footer with a 400 px sidebar and a narrow grid. */
  String narrow(App<State> app, String script) throws Exception {
    app.state().sidebar = Split.Position.first(400);
    c.run(app, "size 891 760\nframe\n" + table("big") + SETTLE + script + "advance 1\nframe\n");
    return app.tree().dump();
  }

  /** Where the first element that matches ends at the right. */
  static float end(String tree, String match) {
    var box = BOX.matcher(line(tree, match));
    assertTrue(box.find(), tree);
    return Float.parseFloat(box.group(1)) + Float.parseFloat(box.group(2));
  }
}
