package dev.hoori.db.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.hoori.db.core.data.Field;
import dev.hoori.db.core.data.Kind;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class AgentHistoryTest {
  @Test
  void rowsExpireAfterTwentyGridsAndActionsAfterTwoHundredCalls() {
    var history = new AgentHistory();
    var target = new AgentHistory.Target(new UUID(0, 1), "shop", "query", "SELECT 1");
    var summary = new AgentHistory.Summary("OK", 1, -1, false, Duration.ZERO, null);
    var fields = List.of(new Field("n", "integer", Kind.INTEGER));
    for (int i = 0; i < 20; i++) {
      history.add(
          target,
          summary,
          Instant.EPOCH,
          false,
          new AgentHistory.Rows(fields, List.of(List.of(1L))));
    }
    var first = history.actions().getFirst();
    history.toggle(first);
    history.add(
        target,
        new AgentHistory.Summary(AgentHistory.REJECTED, Duration.ZERO),
        Instant.EPOCH,
        false,
        null);
    assertTrue(history.opened(first));
    assertEquals(20, history.previous(target).number());

    history.add(
        target, summary, Instant.EPOCH, false, new AgentHistory.Rows(fields, List.of(List.of(1L))));
    assertFalse(history.opened(first));
    assertNull(history.rows(first));
    var second = history.actions().get(1);
    assertNotNull(history.rows(second));
    history.toggle(second);
    for (int i = 0; i < 180; i++) {
      history.add(
          target,
          new AgentHistory.Summary(AgentHistory.EXPIRED, Duration.ZERO),
          Instant.EPOCH,
          false,
          null);
    }
    assertEquals(200, history.actions().size());
    assertEquals(3, history.actions().getFirst().number());
    assertFalse(history.opened(second));
    assertNull(history.rows(second));
  }
}
