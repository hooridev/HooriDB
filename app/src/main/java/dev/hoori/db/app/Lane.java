package dev.hoori.db.app;

import com.rethinkj.ui.App;
import com.rethinkj.ui.Work;
import dev.hoori.db.core.catalog.CatalogException;
import dev.hoori.db.core.connect.ConnectionException;
import dev.hoori.db.core.connect.Credentials;
import dev.hoori.db.core.connection.ConnectionProfile;
import dev.hoori.db.core.driver.LoadedDriver;
import dev.hoori.db.core.execution.Abandoned;
import dev.hoori.db.core.execution.Execution;
import dev.hoori.db.core.execution.Failure;
import dev.hoori.db.core.query.Query;
import dev.hoori.db.core.query.QueryException;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * One connection to a server, and the one thread that uses it: the calls asked for run there one
 * after another, so that the connection serves one call at a time and no other connection waits
 * for it. Calls that wait go by their {@link Priority}, then in the order asked; a call that runs
 * is never put off. Its first call opens it. Asked for on the app's thread; only the lane's
 * thread touches the connection. A connection that could not be opened, or that a call reports as
 * gone, is not used again: every call after that fails as it did.
 */
final class Lane {

  /** A call on the open connection. */
  @FunctionalInterface
  interface Call<T, E extends Exception> {
    T call(Servers.Link link) throws E;
  }

  /** A database request made synchronously by a worker that owns a sequence of calls. */
  @FunctionalInterface
  interface Request<T> extends Call<T, Exception> {
    @Override
    T call(Servers.Link link) throws CatalogException, QueryException, InterruptedException;
  }

  /** What a call is for, in the order calls that wait are taken. */
  enum Priority {
    /** What the user looks at or asked for: a level of the tree, the rows in view. */
    VIEW,
    /** What the user will likely look at next, such as the rows beyond those in view. */
    AHEAD,
    /** What may take long and can wait, such as an exact count of rows. */
    COUNT
  }

  private final AtomicLong asked = new AtomicLong();
  private final ThreadPoolExecutor thread = new ThreadPoolExecutor(
      1,
      1,
      0,
      TimeUnit.SECONDS,
      new PriorityBlockingQueue<>(),
      Thread.ofVirtual().name("connection").factory());
  private volatile Servers.Link link; // written on the lane's thread only
  private Exception failed; // why it cannot be used; on the lane's thread only
  private volatile boolean broken; // whether it cannot be used, for the app's thread
  private Future<?> opening; // the first call, and the copy of the credentials it is given
  private Credentials copy;
  private Runnable release = () -> {}; // the hold on the driver, which the closing ends
  private Duration connectTimeout; // what the opening was given to connect in; on the app's thread
  private final Consumer<Exception> lost; // told on the lane's thread when the connection is gone

  /**
   * @param lost told, on the lane's thread, that a call found the connection gone, whoever asked
   *     for it and whether they still wait for it
   */
  Lane(Consumer<Exception> lost) {
    this.lost = lost;
  }

  /**
   * Opens the connection as the lane's first call, with a copy of the password, which is wiped
   * once the call ends, or by {@link #close} if it never starts. The driver is held from here
   * until the closing has ended, so that a delete of its version waits for it.
   */
  void open(
      Servers servers,
      ConnectionProfile profile,
      char[] password,
      LoadedDriver driver,
      Duration timeout) {
    open(servers, profile, Credentials.of(password), driver, timeout, false);
  }

  /** As {@link #open}, with full credentials (DB password, SSH secret, TLS key passphrase). */
  void open(
      Servers servers,
      ConnectionProfile profile,
      Credentials credentials,
      LoadedDriver driver,
      Duration timeout) {
    open(servers, profile, credentials, driver, timeout, false);
  }

  /** As {@link #open}, with driver local-file loading turned off for AI agent sessions. */
  void openForAgent(
      Servers servers,
      ConnectionProfile profile,
      char[] password,
      LoadedDriver driver,
      Duration timeout) {
    open(servers, profile, Credentials.of(password), driver, timeout, true);
  }

  /** As {@link #openForAgent}, with full credentials. */
  void openForAgent(
      Servers servers,
      ConnectionProfile profile,
      Credentials credentials,
      LoadedDriver driver,
      Duration timeout) {
    open(servers, profile, credentials, driver, timeout, true);
  }

  private void open(
      Servers servers,
      ConnectionProfile profile,
      Credentials credentials,
      LoadedDriver driver,
      Duration timeout,
      boolean forAgent) {
    connectTimeout = timeout;
    if (driver != null) {
      release = driver.hold();
    }
    var given = credentials.copy();
    copy = given;
    opening = run(Priority.VIEW, () -> {
      try {
        link = forAgent
            ? servers.openForAgent(profile, given, driver, timeout)
            : servers.open(profile, given, driver, timeout);
        return link;
      } catch (ConnectionException | RuntimeException e) {
        fail(e); // the calls behind it fail as it did
        throw e;
      } finally {
        given.wipe();
      }
    });
  }

  /**
   * The time the opening was given to connect in, which its failure names, whatever the setting is
   * now.
   */
  Duration connectTimeout() {
    return connectTimeout;
  }

  /** Runs the call for what the user looks at, once the calls asked for before it have ended. */
  <T> Future<T> submit(Call<T, ?> call) {
    return submit(Priority.VIEW, call);
  }

  /** Runs the call once no call of a higher priority, or of its own asked for before, waits. */
  private <T> Task<T> submit(Priority priority, Call<T, ?> call) {
    return run(priority, () -> {
      if (failed != null) {
        throw failed;
      }
      if (link == null) {
        throw new IllegalStateException("Not open");
      }
      try {
        return call.call(link);
      } catch (Exception e) {
        if (gone(e)) {
          fail(e);
          lost.accept(e);
        }
        throw e;
      }
    });
  }

  /**
   * Runs the call for what the user looks at, and waits for its answer, off the app's thread: an
   * interrupt of the waiting thread interrupts the call, which core turns into a cancel on the
   * server.
   */
  <T> T call(Request<T> request)
      throws ConnectionException, QueryException, CatalogException, InterruptedException {
    return runRequest(request, true);
  }

  /** Finish a transaction even if its owner is interrupted, then restore the interrupt. */
  <T> T finish(Request<T> request)
      throws ConnectionException, QueryException, CatalogException, InterruptedException {
    return runRequest(request, false);
  }

  private <T> T runRequest(Request<T> request, boolean cancellable)
      throws ConnectionException, QueryException, CatalogException, InterruptedException {
    try {
      return await(submit(request), cancellable);
    } catch (ExecutionException e) {
      switch (e.getCause()) {
        case QueryException q -> throw q;
        case CatalogException c -> throw c;
        case ConnectionException c -> throw c;
        case InterruptedException i -> throw i;
        case RuntimeException r -> throw r;
        case Error error -> throw error;
        default -> throw new IllegalStateException(e);
      }
    }
  }

  /** A query session could not be opened or stopped being usable during a call. */
  static boolean disconnected(Exception error) {
    return error instanceof ConnectionException
        || error instanceof QueryException e && e.connectionLost();
  }

  /** Whether the failure says that the connection is gone: lost, or given up by core. */
  private static boolean gone(Exception e) {
    return switch (e) {
      case CatalogException c -> c.connectionLost();
      case QueryException q -> q.connectionLost();
      default -> false;
    };
  }

  private <T> Task<T> run(Priority priority, Callable<T> call) {
    var task = new Task<>(call, priority, asked.getAndIncrement());
    thread.execute(task);
    return task;
  }

  /**
   * Asks for the call on the lane, and for work that waits for its answer and hands it to a
   * handler on the app's thread. It is given up only by {@link Asked#cancel} or {@link #cancel}:
   * cancelling the work alone cancels the call only once the work's thread gets to it, by when the
   * lane may have begun it, or the one behind it.
   */
  <T> Asked ask(
      App<?> app,
      String name,
      Priority priority,
      Call<T, ?> call,
      Consumer<? super T> onResult,
      Consumer<? super Exception> onFailure) {
    var task = submit(priority, call);
    return new Asked(
        this,
        task,
        app.background(
            name,
            () -> await(task, true),
            onResult,
            failure -> onFailure.accept(
                failure instanceof ExecutionException wrapper
                        && wrapper.getCause() instanceof Exception cause
                    ? cause
                    : failure)));
  }

  /**
   * Asks for the call as {@link #ask} does, as one that can be stopped and answers all the same,
   * as a write whose outcome must be told: {@link Stoppable#stop} interrupts the lane's thread in
   * the call, which core turns into a cancel on the server, and what the call came to arrives as
   * any answer. A call stopped before it began begins interrupted.
   */
  <T> Stoppable askStoppable(
      App<?> app,
      String name,
      Priority priority,
      Call<T, ?> call,
      Consumer<? super T> onResult,
      Consumer<? super Exception> onFailure) {
    var stoppable = new Stoppable();
    ask(app, name, priority, on -> stoppable.run(call, on), onResult, onFailure);
    return stoppable;
  }

  /** A call asked for by {@link #askStoppable}, which can be stopped as it runs. */
  static final class Stoppable {
    private Thread running; // the lane's thread, while it is in the call
    private boolean stopped;
    private boolean ended;

    /**
     * Stops the call where it runs, or as it begins. False where the call had already come to its
     * end, whose answer may not have arrived yet: it is not stopped, and its answer is its own.
     */
    synchronized boolean stop() {
      if (ended) {
        return false;
      }
      stopped = true;
      if (running != null) {
        running.interrupt();
      }
      return true;
    }

    synchronized boolean stopped() {
      return stopped;
    }

    private <T, E extends Exception> T run(Call<T, E> call, Servers.Link link) throws E {
      begin();
      try {
        return call.call(link);
      } finally {
        end();
      }
    }

    private synchronized void begin() {
      running = Thread.currentThread();
      if (stopped) {
        running.interrupt();
      }
    }

    // No interrupt of the stop reaches the lane's next call.
    private synchronized void end() {
      running = null;
      ended = true;
      if (stopped) {
        Thread.interrupted();
      }
    }
  }

  /** A call asked for on a lane, and the work that waits for its answer. */
  static final class Asked {
    private final Lane lane;
    private final Task<?> call;
    private final Work work;

    private Asked(Lane lane, Task<?> call, Work work) {
      this.lane = lane;
      this.call = call;
      this.work = work;
    }

    /** What it was asked for as, or was promoted to. */
    Priority priority() {
      return call.priority;
    }

    /**
     * Takes the call, while it waits, as one of the higher priority, in the place it was asked
     * in; a call that runs or has ended stays as it is.
     */
    void promote(Priority priority) {
      var queue = lane.thread.getQueue();
      if (call.priority.compareTo(priority) > 0 && queue.remove(call)) {
        call.priority = priority;
        queue.add(call);
      }
    }

    /** Gives it up, as {@link Lane#cancel} does. */
    void cancel() {
      Lane.cancel(List.of(this));
    }
  }

  /**
   * Gives up what was asked, on the app's thread: no answer arrives, a call that waits leaves its
   * lane and never begins, and one that runs is interrupted, which core turns into a cancel on the
   * server. All that wait leave before any is interrupted, as an interrupted call lets its lane go
   * on at once, to the next that waits.
   */
  static void cancel(Collection<Asked> asked) {
    for (var a : asked) {
      if (a.lane.thread.getQueue().remove(a.call)) {
        a.call.cancel(false);
      }
    }
    for (var a : asked) {
      a.call.cancel(true);
      a.work.cancel();
    }
  }

  /** A call as it waits on the lane, by its priority and then in the order asked. */
  private static final class Task<T> extends FutureTask<T> implements Comparable<Task<?>> {
    private Priority priority; // changed only while out of the queue
    private final long order;

    Task(Callable<T> call, Priority priority, long order) {
      super(call);
      this.priority = priority;
      this.order = order;
    }

    @Override
    public int compareTo(Task<?> other) {
      int by = priority.compareTo(other.priority);
      return by == 0 ? Long.compare(order, other.order) : by;
    }
  }

  private void fail(Exception e) {
    failed = e;
    broken = true;
  }

  /** Whether the connection could not be opened or is gone, so that a new lane takes its place. */
  boolean broken() {
    return broken;
  }

  // Ordinary calls pass the caller's interruption to the lane. A transaction ending
  // must return its actual outcome before the caller can act on the interrupt.
  private static <T> T await(Future<T> call, boolean cancellable)
      throws ExecutionException, InterruptedException {
    try {
      return cancellable ? call.get() : awaitOutcome(call);
    } catch (InterruptedException e) {
      call.cancel(true);
      Thread.currentThread().interrupt();
      throw e;
    } catch (CancellationException _) {
      throw new InterruptedException("The lane was closed");
    }
  }

  private static <T> T awaitOutcome(Future<T> call) throws ExecutionException {
    boolean interrupted = false;
    try {
      while (true) {
        try {
          return call.get();
        } catch (InterruptedException _) {
          interrupted = true;
        }
      }
    } finally {
      if (interrupted) {
        Thread.currentThread().interrupt();
      }
    }
  }

  /**
   * Closes the connection without waiting for it: the call that runs is interrupted, which core
   * turns into a cancel on the server, those asked for after it are dropped, and the connection is
   * closed on a thread of its own once the call has ended, which takes at most {@link
   * dev.hoori.db.core.catalog.Catalog#GRACE} after a server that no longer answers.
   */
  void close() {
    close(_ -> {});
  }

  /**
   * How long the closing waits for the call that runs to end: core ends one within {@link
   * Execution#ENDING} of giving up its statement, and a cancelled one within two of {@link
   * Query#GRACE}, after which it gives up the connection.
   */
  static final Duration ENDS = Execution.ENDING.plus(Query.GRACE.multipliedBy(3));

  /** How long a closing takes at most: {@link #ENDS}, then the close's own, with room to spare. */
  static final Duration CLOSES = ENDS.plus(Execution.ENDING).plus(Query.GRACE.multipliedBy(5));

  /**
   * Closes it as {@link #close()} does, and hands how it ended to {@code ended}, on the thread
   * that closes it: what giving up a statement still open on the connection said. Where the call
   * that runs has not ended within {@link #ENDS}, the connection is aborted, and that is what it
   * says. The thread is returned, which ends within {@link #CLOSES}, and lets go of the driver as
   * it ends.
   */
  Thread close(Consumer<Abandoned> ended) {
    for (var dropped : thread.shutdownNow()) {
      if (dropped == opening && copy != null) {
        copy.wipe(); // the opening never started
      }
      ((Future<?>) dropped).cancel(false);
    }
    var letGo = release;
    // Not a daemon: the process does not end while a connection closes and says how.
    return Thread.ofPlatform().daemon(false).name("close a connection").start(() -> {
      try {
        boolean done = callEnded();
        var last = link;
        if (last == null) {
          ended.accept(Abandoned.NOTHING);
        } else if (done) {
          ended.accept(last.close());
        } else {
          last.abort();
          ended.accept(new Abandoned(Optional.of(unanswered()), List.of()));
        }
      } finally {
        letGo.run();
      }
    });
  }

  /**
   * Whether the call that runs, after a shutdown, ended within {@link #ENDS}; an interrupt of the
   * closing, which nothing asks for, counts as not, and the closing aborts the connection.
   */
  private boolean callEnded() {
    try {
      return thread.awaitTermination(ENDS.toNanos(), TimeUnit.NANOSECONDS);
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  private static Failure unanswered() {
    return new Failure(
        Failure.Kind.CONNECTION_LOST,
        "Its last call did not end within " + ENDS.toSeconds() + " seconds as the session"
            + " closed: the connection was given up, and what that call did is not known.",
        "",
        0,
        0,
        "",
        0,
        0,
        "",
        "",
        "",
        "");
  }
}
