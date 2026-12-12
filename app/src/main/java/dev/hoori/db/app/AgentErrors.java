package dev.hoori.db.app;

import dev.hoori.db.core.connect.ConnectionException;
import dev.hoori.db.core.execution.Failure;
import dev.hoori.db.core.query.QueryException;
import java.time.Duration;

/** Safe tool replies for server errors and failures before a result arrives. */
enum AgentErrors {
  QUERY("query", "Query failed."),
  EXECUTE("statement", "Execution failed.");

  private static final String LOST = "The connection was lost.";
  private static final String DENIED = "Access denied.";
  private final String noun;
  private final String fallback;

  AgentErrors(String noun, String fallback) {
    this.noun = noun;
    this.fallback = fallback;
  }

  AgentRun failed(Live live, Exception error) {
    boolean cancelled = error instanceof QueryException query
        && query.failure() == QueryException.Failure.CANCELLED;
    return AgentRun.failed(
        message(live, error, fallback),
        cancelled ? AgentHistory.CANCELLED : AgentHistory.FAILED,
        Duration.ZERO);
  }

  String message(Live live, Exception error, String other) {
    if (error instanceof ConnectionException connection) {
      return Words.title(connection.failure()) + ".";
    }
    if (!(error instanceof QueryException query)) {
      return other;
    }
    String detail = AgentCatalog.safeDetail(live, query.detail());
    return switch (query.failure()) {
      case CONNECTION_LOST, ABORTED -> LOST;
      case CANCELLED -> cancelled();
      case ACCESS_DENIED -> detail.isEmpty() ? DENIED : detail;
      case NOT_FOUND -> detail.isEmpty() ? "Object not found." : detail;
      case CLAUSE_REFUSED, COLUMNS_CHANGED, OTHER -> detail.isEmpty() ? fallback : detail;
    };
  }

  String message(Live live, Failure failure) {
    String detail = AgentCatalog.safeDetail(live, failure.message());
    return switch (failure.kind()) {
      case CONNECTION_LOST -> LOST;
      case CANCELLED -> cancelled();
      case TIMEOUT -> detail.isEmpty() ? "The " + noun + " timed out." : detail;
      case ACCESS_DENIED -> detail.isEmpty() ? DENIED : detail;
      case INVALID -> detail.isEmpty() ? "Invalid " + noun + "." : detail;
      case CONSTRAINT, OTHER -> detail.isEmpty() ? fallback : detail;
    };
  }

  private String cancelled() {
    return "The " + noun + " was cancelled.";
  }
}
