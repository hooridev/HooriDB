package dev.hoori.db.core.execution;

import java.time.Duration;
import java.util.List;

/**
 * What one call of {@link Execution#next} read: the results in the order the server gave them,
 * ending with a {@link Failure} if the statement failed, and the messages the server sent along.
 *
 * @param more whether the last result has more rows, which the next call reads; if not, the
 *     execution is over
 * @param autoCommit whether auto-commit is on after it, as {@link Status} has it, where that is known
 *     as the transaction is; null where it is not
 * @param elapsed how long the call took, from sending the statement or asking for rows to the
 *     last one read, as the client measures it, with the network in it
 */
public record Portion(
    List<Result> results,
    List<Message> messages,
    boolean more,
    Duration elapsed,
    Transaction transaction,
    Boolean autoCommit) {

  Portion(
      List<Result> results, List<Message> messages, boolean more, Duration elapsed, Status status) {
    this(results, messages, more, elapsed, status.transaction(), status.autoCommit());
  }

  public Portion {
    results = List.copyOf(results);
    messages = List.copyOf(messages);
  }

  /**
   * The portion's failure, or null where it has none: its first that is not a cancel, as a
   * connection lost while a cancelled read ended, else the cancel.
   */
  public Failure failure() {
    Failure cancel = null;
    for (var result : results) {
      if (result instanceof Failure f) {
        if (f.kind() != Failure.Kind.CANCELLED) {
          return f;
        }
        if (cancel == null) {
          cancel = f;
        }
      }
    }
    return cancel;
  }

  /**
   * The portion's lost connection, or null where it has none: also where it follows the
   * statement's own failure, as ending its transaction then lost the connection.
   */
  public Failure connectionLoss() {
    for (var result : results) {
      if (result instanceof Failure f && f.kind() == Failure.Kind.CONNECTION_LOST) {
        return f;
      }
    }
    return null;
  }
}
