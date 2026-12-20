package dev.hoori.db.core.connect;

import dev.hoori.db.core.connect.ConnectionException.Failure;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.log.Journal;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Hands a connection from its worker to the caller. Only a successful handoff transfers ownership.
 * The worker closes a result it cannot publish. If cancellation races with a published result,
 * the caller discards it.
 */
record Opening<T>(Consumer<T> discard, Function<Throwable, ConnectionException> failure) {
  // Let the driver's own timeout report first, with its more specific diagnosis.
  private static final Duration GRACE = Duration.ofSeconds(1);

  static void checkInterrupted() throws ConnectionException {
    if (Thread.currentThread().isInterrupted()) {
      throw cancelled();
    }
  }

  // The worker can outlive a cancellation. Only it can wipe its copy safely.
  T run(
      Provider provider,
      Duration timeout,
      Credentials credentials,
      BiConsumer<Credentials, CompletableFuture<T>> connect)
      throws ConnectionException {
    var copy = credentials.copy();
    return run(provider, timeout, result -> {
      try {
        connect.accept(copy, result);
      } finally {
        copy.wipe();
      }
    });
  }

  T run(Provider provider, Duration timeout, Consumer<CompletableFuture<T>> connect)
      throws ConnectionException {
    var result = new CompletableFuture<T>();
    var worker = Thread.ofVirtual()
        .name("connect " + provider.displayName())
        // A driver linkage error must also wake the caller.
        .uncaughtExceptionHandler((_, error) -> result.completeExceptionally(error))
        .start(Journal.carried(() -> connect.accept(result)));
    return await(result, worker, timeout.plus(GRACE));
  }

  /**
   * The worker's result, or the failure it ended with. An interrupted caller gets {@link
   * Failure#CANCELLED} even where the result is there already, and a connection in it is closed.
   */
  T await(CompletableFuture<T> result, Thread worker, Duration limit) throws ConnectionException {
    T value;
    try {
      // get() does not look at the interrupt when the result is there, hence the checks after it.
      value = result.get(limit.toMillis(), TimeUnit.MILLISECONDS);
    } catch (InterruptedException _) {
      abandon(result, worker);
      Thread.currentThread().interrupt();
      throw cancelled();
    } catch (TimeoutException _) {
      abandon(result, worker);
      throw new ConnectionException(Failure.TIMED_OUT, "", null);
    } catch (ExecutionException e) {
      checkInterrupted();
      throw failure.apply(e.getCause());
    }
    if (Thread.currentThread().isInterrupted()) {
      discard.accept(value);
      throw cancelled();
    }
    return value;
  }

  private static ConnectionException cancelled() {
    return new ConnectionException(Failure.CANCELLED, "", null);
  }

  // The worker closes what arrives from now on, and what arrived just before is closed here. The
  // interrupt ends the worker in the driver's socket calls, as it is a virtual thread: the
  // drivers' timeouts bound each read, but not a server that answers slowly without end.
  private void abandon(CompletableFuture<T> result, Thread worker) {
    if (!result.cancel(false) && result.state() == Future.State.SUCCESS) {
      discard.accept(result.resultNow());
    }
    worker.interrupt();
  }
}
