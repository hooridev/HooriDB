package dev.hoori.db.core;

import java.time.Duration;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Predicate;

/** Polls observable state when the server or worker has no completion signal. */
public final class Await {
  private static final Duration POLL = Duration.ofMillis(20);

  private Await() {}

  @FunctionalInterface
  public interface Probe<T, E extends Exception> {
    T read() throws E;
  }

  /** Returns the first matching sample. Failures of the probe propagate without retries. */
  public static <T, E extends Exception> T until(
      Duration timeout, String expected, Probe<T, E> probe, Predicate<? super T> matches)
      throws E, InterruptedException {
    return until(timeout, POLL, expected, probe, matches);
  }

  /** For servers that cache observations, leave time for a fresh sample between reads. */
  public static <T, E extends Exception> T until(
      Duration timeout,
      Duration interval,
      String expected,
      Probe<T, E> probe,
      Predicate<? super T> matches)
      throws E, InterruptedException {
    long deadline = System.nanoTime() + timeout.toNanos();
    while (true) {
      if (Thread.interrupted()) {
        throw new InterruptedException();
      }
      T sample = probe.read();
      if (matches.test(sample)) {
        return sample;
      }
      long remaining = deadline - System.nanoTime();
      if (remaining <= 0) {
        throw new AssertionError(
            "Timed out waiting for " + expected + ", last value was " + sample);
      }
      LockSupport.parkNanos(Math.min(interval.toNanos(), remaining));
    }
  }
}
