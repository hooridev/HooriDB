package dev.hoori.db.app;

import dev.hoori.db.core.connect.ConnectionException;
import dev.hoori.db.core.execution.Failure;
import dev.hoori.db.core.execution.Message;
import dev.hoori.db.core.execution.Portion;
import dev.hoori.db.core.query.QueryException;
import java.util.ArrayList;
import java.util.List;

/**
 * Hands one lane call to the console. If the console gives up, the second of completion
 * and cancellation reports the outcome to the app. A call may fail before the lane runs
 * it, in which case the console takes that failure directly.
 */
final class Delivery {
  private enum Phase {
    PENDING,
    READY,
    ABANDONED,
    FINISHED
  }

  private final Tell tell;
  private final String sql;
  private final boolean plain;
  private Phase phase = Phase.PENDING;
  private Object outcome; // Held only while the console can still take it.

  Delivery(Tell tell, String sql, boolean plain) {
    this.tell = tell;
    this.sql = sql;
    this.plain = plain;
  }

  /** Capture the answer on the lane, even if its waiting task has been cancelled. */
  <T, E extends Exception> Lane.Call<T, E> tracking(Lane.Call<T, E> call) {
    return link -> {
      T result;
      try {
        result = call.call(link);
      } catch (Exception e) {
        done(e);
        throw e;
      }
      done(result);
      return result;
    };
  }

  void done(Object result) {
    synchronized (this) {
      if (phase == Phase.PENDING) {
        outcome = result;
        phase = Phase.READY;
        return;
      }
      if (phase != Phase.ABANDONED) {
        return;
      }
      phase = Phase.FINISHED;
    }
    post(result);
  }

  /** Claim the result or a failure that preceded the call, once. */
  synchronized boolean deliver() {
    if (phase != Phase.PENDING && phase != Phase.READY) {
      return false;
    }
    finish();
    return true;
  }

  /** Report a result already waiting, or let the lane report it when it arrives. */
  void giveUp() {
    Object result;
    synchronized (this) {
      if (phase == Phase.PENDING) {
        phase = Phase.ABANDONED;
        return;
      }
      if (phase != Phase.READY) {
        return;
      }
      result = outcome;
      finish();
    }
    post(result);
  }

  private void finish() {
    phase = Phase.FINISHED;
    outcome = null;
  }

  synchronized boolean waiting() {
    return phase == Phase.READY;
  }

  synchronized Object untaken() {
    return outcome;
  }

  // Never run the notice handler while holding the delivery lock.
  private void post(Object result) {
    if (sql != null && tell != null) {
      matters(result, plain).forEach(m -> tell.tell(sql, m.what(), m.failure()));
    }
  }

  /** What a notice says of an outcome: its words, and whether it is a failure. */
  record Matter(String what, boolean failure) {}

  /**
   * What matters of an outcome the console did not take: any failure, and any warning the server
   * sent with a statement that is not a plain read. Not what the giving up itself made, a cancel,
   * nor what is said already: a statement not sent, a give-up's failure, Commit's and Rollback's
   * own outcome ({@link Session#finish} tells it).
   */
  static List<Matter> matters(Object outcome, boolean plain) {
    return switch (outcome) {
      case Session.Ran r -> matters(r.portion(), plain);
      case Portion p -> matters(p, plain);
      case InterruptedException _ -> List.of();
      case Session.NotRun _ -> List.of();
      case Session.TooMany _ -> List.of();
      case Session.GaveUp _ -> List.of();
      case QueryException e when e.failure() == QueryException.Failure.CANCELLED -> List.of();
      case ConnectionException e
      when e.failure() == ConnectionException.Failure.CANCELLED -> List.of();
      case Exception e -> List.of(new Matter("It failed: " + State.messageOf(e), true));
      case null, default -> List.of();
    };
  }

  private static List<Matter> matters(Portion portion, boolean plain) {
    var all = new ArrayList<Matter>();
    var failure = portion.failure();
    if (failure != null && failure.kind() != Failure.Kind.CANCELLED) {
      all.add(new Matter("It failed: " + said(failure), true));
    }
    if (!plain) {
      for (var m : portion.messages()) {
        all.add(matter(m));
      }
    }
    return all;
  }

  /** A failure's words; core's own for a lost connection has none. */
  static String said(Failure f) {
    return f.message().isEmpty() && f.kind() == Failure.Kind.CONNECTION_LOST
        ? "The connection was lost."
        : f.message();
  }

  /** What a notice says of a message of the server's: a rollback in part, or a warning. */
  static Matter matter(Message m) {
    return m.code() == ConsoleTab.NOT_ROLLED_BACK
        ? new Matter(ConsoleTab.PARTLY + ": " + m.text() + ". Those changes stand.", true)
        : new Matter(warned(m), false);
  }

  /** A warning of the server's, with its code. */
  static String warned(Message m) {
    return "The server warned: " + m.text() + coded(m);
  }

  /** A message's code in parentheses after a space, its SQLSTATE before the vendor's; or none. */
  static String coded(Message m) {
    String code;
    if (m.state().isEmpty()) {
      code = m.code() == 0 ? "" : String.valueOf(m.code());
    } else {
      code = m.state();
    }
    return code.isEmpty() ? "" : " (" + code + ")";
  }

  /**
   * Says what finishing something on a session did, from whichever thread sees it, at once: to the
   * app's notices ({@link State#notice}), which nothing that can be cancelled, closed or replaced
   * stands between.
   */
  interface Tell {
    void tell(String sql, String what, boolean failure);
  }
}
