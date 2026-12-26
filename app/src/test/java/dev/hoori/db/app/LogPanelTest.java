package dev.hoori.db.app;

import static dev.hoori.db.app.CatalogRig.INVENTORY;
import static dev.hoori.db.app.CatalogRig.PG;
import static dev.hoori.db.app.CatalogRig.SETTLE;
import static dev.hoori.db.app.CatalogRig.SHOP;
import static dev.hoori.db.app.CatalogRig.START;
import static dev.hoori.db.app.StatementLogTest.TOGGLE;
import static dev.hoori.db.app.StatementLogTest.filter;
import static dev.hoori.db.app.TreeText.line;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.hoori.db.core.connection.ConnectionProfile;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.log.Logged;
import dev.hoori.db.core.log.Outcome;
import dev.hoori.db.core.log.Purpose;
import dev.hoori.db.core.log.Sent;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LogPanelTest {
  private static final Sent SELECT = new Sent(
      Instant.EPOCH, Purpose.STATEMENT, "shop", "SELECT 1", Duration.ZERO, Outcome.rows(1));

  @Test
  void labelsMatchThePaletteForUnnamedFileUrlAndSrvProfiles() {
    var profiles = List.of(
        SHOP,
        ConnectionProfile.of(Provider.SQLITE).withHost("orders"),
        ConnectionProfile.of(Provider.H2).withName("orders").withHost("jdbc:h2:mem:orders"),
        ConnectionProfile.of(Provider.MONGODB).withName("orders").withHost(PG).withSrv(true));
    var labels = GoTo.labels(profiles);
    for (var profile : profiles) {
      assertEquals(GoTo.label(profile, profiles), labels.get(profile.id()));
    }
  }

  @Test
  void findAndTheFilterFollowAServerChangeOutsideTheLog(@TempDir Path dir) throws Exception {
    try (var c = new CatalogRig(dir)) {
      var first = ConnectionProfile.of(SHOP.provider())
          .withName(SHOP.name())
          .withHost(PG)
          .withUser(SHOP.user());
      // Only the third sent a statement. The second, on another server, counts towards its place.
      var app = c.app(first, INVENTORY.withName(SHOP.name()), SHOP);
      c.run(app, START);
      var s = app.state();
      s.statements.add(new Logged(SHOP.id(), SELECT));
      var found =
          c.view(app, SETTLE + TOGGLE + filter("Connection", "shop-prod (3)") + """
          press #cell-0-0
          key F control
          frame
          advance 1
          frame
          type "shop-prod (3)"
          frame
          """ + SETTLE);
      assertTrue(line(found, "#count").contains("\"1 of 1\""), found);
      app.post(() -> s.put(first.withHost("moved.example.com")));
      var changed = c.view(app, SETTLE);
      assertTrue(line(changed, "#count").contains("\"No results\""), changed);
      assertTrue(
          line(changed, "#statement-log-connection")
              .contains("shop-prod (shop_app@" + PG + ":5432)"),
          changed);
      assertEquals(SHOP.id(), s.statements.panel.filter.connection());
    }
  }

  @Test
  void theFilterUsesLogOrderAndKeepsADeletedConnectionAfterClear(@TempDir Path dir)
      throws Exception {
    try (var c = new CatalogRig(dir)) {
      var app = c.app(INVENTORY, SHOP);
      c.run(app, START);
      var log = app.state().statements;
      log.add(new Logged(SHOP.id(), SELECT));
      log.add(new Logged(INVENTORY.id(), SELECT));
      var menu = "press role=combobox label=\"Connection\"\nframe\nadvance 1\nframe\n";
      var choices = c.view(app, SETTLE + TOGGLE + menu);
      assertTrue(line(choices, "#item-1 role=menuitem").contains(SHOP.name()), choices);
      assertTrue(line(choices, "#item-2 role=menuitem").contains(INVENTORY.name()), choices);
      c.run(app, "press role=menuitem label=\"shop-prod\"\n" + SETTLE);
      app.post(() -> app.state().discard(SHOP));
      var deleted = "Deleted connection (" + SHOP.id().toString().substring(0, 8) + ")";
      var chosen = c.view(app, SETTLE);
      assertTrue(line(chosen, "#statement-log-connection").contains(deleted), chosen);
      app.post(log::clear);
      var kept = c.view(app, SETTLE + menu);
      assertTrue(line(kept, "role=menuitem label=\"" + deleted + "\"").contains("checked"), kept);
    }
  }
}
