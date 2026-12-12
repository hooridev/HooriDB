package dev.hoori.db.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

import dev.hoori.db.core.mcp.McpTools.ToolResult;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class AgentSessionTest {
  @Test
  void doneRequestsAreLetGoPastAnUnfinishedOneThatStaysAddressable() {
    var session = new AgentSession(1, "handle", "client", null, Instant.EPOCH);
    var waiting = new AgentRequest.Catalog(
        request(session, 1), new AgentCatalog.Operation.ListObjects(null, null));
    session.remember(waiting);
    int end = AgentSession.KEPT_REQUESTS * 2;
    var result = ToolResult.error("ended");
    for (int n = 2; n <= end; n++) {
      var req = new AgentRequest.Rollback(request(session, n));
      session.remember(req);
      session.finish(req, result);
    }
    assertEquals(waiting, session.pending(1));
    assertNull(session.pending(end), "completed calls release their request objects");
    int firstKept = end - AgentSession.KEPT_REQUESTS + 2;
    assertNull(session.outcome(firstKept - 1));
    assertEquals(result, session.outcome(firstKept).join());
    assertEquals(result, session.outcome(end).join());
  }

  @Test
  void aBurstOfPendingRollbacksStaysAddressableUntilItFinishes() {
    var session = new AgentSession(1, "handle", "client", null, Instant.EPOCH);
    int end = AgentSession.KEPT_REQUESTS * 2;
    for (int n = 1; n <= end; n++) {
      session.remember(new AgentRequest.Rollback(request(session, n)));
    }
    var result = ToolResult.error("ended");
    for (int n = 1; n <= end; n++) {
      var pending = session.pending(n);
      assertFalse(pending.outcome.isDone());
      session.finish(pending, result);
    }
    int firstKept = end - AgentSession.KEPT_REQUESTS + 1;
    assertNull(session.outcome(firstKept - 1));
    assertEquals(result, session.outcome(firstKept).join());
    assertEquals(result, session.outcome(end).join());
  }

  private static AgentRequest.Origin request(AgentSession session, int number) {
    return new AgentRequest.Origin(
        number, session, null, new AgentRequest.Transport(null, null), Instant.EPOCH);
  }
}
