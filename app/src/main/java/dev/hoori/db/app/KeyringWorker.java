package dev.hoori.db.app;

import com.rethinkj.ui.Work;
import dev.hoori.db.core.secret.SecretStore;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.Arrays;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The system keyring's one worker: finding it, and every read and change of it, run one after
 * another on one thread, in the order they were asked for, each until the native call returns. A
 * caller that gives up stops waiting, by its interrupt; the call it made still runs, and what is
 * asked after it runs after it, so that the last change asked for is the last made.
 */
final class KeyringWorker {

  private static final String GAVE_UP = "gave up waiting for the system keyring";

  // shortcut: a daemon thread, so that a native call that never returns does not keep HooriDB
  // from closing; a change under way as it closes may be cut short, which the dialog that gave
  // it up has said. Make it wait at exit if a keyring is found that ends its calls in time.
  private final ExecutorService thread = Executors.newSingleThreadExecutor(
      Thread.ofPlatform().daemon().name("system keyring").factory());
  // A cancel and a call's check and queueing, one at a time.
  private final Object turns = new Object();
  // Calls whose callers gave up and that have not returned yet.
  private final AtomicInteger abandoned = new AtomicInteger();

  /**
   * Runs the call in its turn and waits for it; an interrupt stops the waiting, not the call. It
   * throws what the call threw, as {@link Callable#call} does. A caller that is interrupted already
   * makes no call: it gave up, even where its call before answered just as it did, and a call made
   * now would run behind what was asked since, such as a read of what the keyring holds.
   */
  <T> T call(Callable<T> call) throws Exception {
    CompletableFuture<T> done;
    synchronized (turns) {
      if (Thread.currentThread().isInterrupted()) {
        throw new InterruptedIOException(GAVE_UP);
      }
      done = CompletableFuture.supplyAsync(
          () -> {
            try {
              return call.call();
            } catch (Exception e) {
              throw new CompletionException(e);
            }
          },
          thread);
    }
    try {
      return done.get();
    } catch (InterruptedException _) {
      throw gaveUp(done);
    } catch (ExecutionException e) {
      throw thrown(e);
    }
  }

  /**
   * Cancels work that asks the keyring: a call it queued before runs ahead of what is asked after
   * this, and it queues none after this.
   */
  void cancel(Work work) {
    synchronized (turns) {
      work.cancel();
    }
  }

  /** The caller stops waiting, still interrupted; the call runs on, and wipes what it read. */
  private InterruptedIOException gaveUp(CompletableFuture<?> done) {
    abandoned.incrementAndGet();
    done.whenComplete((value, error) -> {
      if (value instanceof Optional<?> o && o.orElse(null) instanceof char[] secret) {
        Arrays.fill(secret, '\0'); // read for nobody
      }
      abandoned.decrementAndGet();
    });
    Thread.currentThread().interrupt();
    return new InterruptedIOException(GAVE_UP);
  }

  /** What the call threw, out of the wrappers it came back in. */
  private static Exception thrown(ExecutionException e) {
    if (e.getCause() instanceof CompletionException c && c.getCause() instanceof Exception x) {
      return x;
    }
    return e.getCause() instanceof Exception x ? x : e;
  }

  /** Whether a call that its caller gave up still runs, which what is asked now waits behind. */
  boolean behind() {
    return abandoned.get() > 0;
  }

  /** The store, with each of its calls made in its turn on this worker. */
  SecretStore serial(SecretStore store) {
    return new SecretStore() {
      @Override
      public void store(UUID key, char[] secret) throws IOException {
        // The call's own copy: the caller wipes its array as it stops waiting.
        var copy = secret.clone();
        run(() -> {
          try {
            store.store(key, copy);
          } finally {
            Arrays.fill(copy, '\0');
          }
          return null;
        });
      }

      @Override
      public Optional<char[]> read(UUID key) throws IOException {
        return run(() -> store.read(key));
      }

      @Override
      public void delete(UUID key) throws IOException {
        run(() -> {
          store.delete(key);
          return null;
        });
      }
    };
  }

  private <T> T run(Callable<T> call) throws IOException {
    try {
      return call(call);
    } catch (IOException | RuntimeException e) {
      throw e;
    } catch (Exception e) {
      throw new IOException(e);
    }
  }
}
