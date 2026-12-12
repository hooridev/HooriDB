package dev.hoori.db.core.query;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** A driver operation whose thread must remain reachable even after its caller stops waiting. */
record QueryTask<T>(Future<T> result, Thread worker) {
  T getUntil(long deadline) throws InterruptedException, ExecutionException, TimeoutException {
    return result.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
  }

  boolean ended(long deadline) throws InterruptedException {
    try {
      getUntil(deadline);
      return true;
    } catch (ExecutionException _) {
      return true;
    } catch (TimeoutException _) {
      return false;
    }
  }

  // Interrupting a virtual thread closes its socket. Release the worker's driver lock before
  // aborting the connection. Otherwise MariaDB Connector/J can issue a blocking KILL itself.
  void abandon(Connection connection, QueryTask<?>... cancellations) {
    worker.interrupt();
    for (var cancellation : cancellations) {
      cancellation.worker.interrupt();
    }
    long deadline = System.nanoTime() + Query.GRACE.toNanos();
    join(worker, deadline);
    // An interrupt skips the wait it reaches, including the first one if already set.
    // Carry it across cleanup without cutting short every remaining wait.
    boolean interrupted = Thread.interrupted();
    try {
      join(abort(connection), deadline);
      for (var cancellation : cancellations) {
        interrupted |= Thread.interrupted();
        join(cancellation.worker, deadline);
      }
    } finally {
      if (interrupted) {
        Thread.currentThread().interrupt();
      }
    }
  }

  private static Thread abort(Connection connection) {
    return Thread.ofVirtual().name("query abort").start(() -> {
      try {
        connection.abort(Runnable::run);
      } catch (SQLException | RuntimeException _) {
        // The socket may already be closed.
      }
    });
  }

  private static void join(Thread thread, long deadline) {
    try {
      thread.join(Duration.ofNanos(Math.max(0, deadline - System.nanoTime())));
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
    }
  }
}
