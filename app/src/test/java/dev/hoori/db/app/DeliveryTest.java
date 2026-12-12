package dev.hoori.db.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.hoori.db.core.execution.Failure;
import dev.hoori.db.core.execution.Portion;
import dev.hoori.db.core.execution.Result;
import dev.hoori.db.core.execution.Transaction;
import dev.hoori.db.core.query.QueryException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class DeliveryTest {
  private static final QueryException FAILED =
      FakeServers.queryFailure(QueryException.Failure.OTHER);

  private final List<String> notices = new ArrayList<>();
  private final Delivery delivery =
      new Delivery((sql, what, failure) -> notices.add(sql + " " + what), "UPDATE t", false);

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void givingUpBeforeOrAfterCompletionReportsTheFailureOnce(boolean finishedFirst) {
    if (finishedFirst) {
      delivery.done(FAILED);
      assertTrue(delivery.waiting());
      assertSame(FAILED, delivery.untaken());
    }
    assertTrue(notices.isEmpty());
    delivery.giveUp();
    if (!finishedFirst) {
      delivery.done(FAILED);
    }
    delivery.giveUp();
    assertFalse(delivery.waiting());
    assertNull(delivery.untaken());
    assertFalse(delivery.deliver());
    assertEquals(List.of("UPDATE t It failed: " + FAILED.getMessage()), notices);
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void theConsoleCanTakeACallOrAnOpeningFailureOnce(boolean ran) {
    if (ran) {
      delivery.done(FAILED);
    }
    assertTrue(delivery.deliver());
    assertFalse(delivery.deliver());
    assertNull(delivery.untaken());
    delivery.giveUp();
    assertTrue(notices.isEmpty());
  }

  /** A connection lost as a cancelled read ended is told; the cancel alone is not. */
  @Test
  void aLostConnectionAfterTheCancelMatters() {
    var cancelled = FakeServers.serverError(Failure.Kind.CANCELLED, "canceling statement");
    var lost = FakeServers.serverError(Failure.Kind.CONNECTION_LOST, ""); // as core's own
    assertEquals(
        List.of(new Delivery.Matter("It failed: The connection was lost.", true)),
        Delivery.matters(portion(cancelled, lost), true));
    assertEquals(List.of(), Delivery.matters(portion(cancelled), true));
  }

  private static Portion portion(Result... results) {
    return new Portion(
        List.of(results), List.of(), false, Duration.ZERO, Transaction.UNKNOWN, null);
  }
}
