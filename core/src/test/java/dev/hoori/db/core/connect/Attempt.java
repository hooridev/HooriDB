package dev.hoori.db.core.connect;

import static org.junit.jupiter.api.Assertions.assertFalse;

import com.sun.management.HotSpotDiagnosticMXBean;
import dev.hoori.db.core.Await;
import dev.hoori.db.core.TestServer;
import dev.hoori.db.core.connection.ConnectionProfile;
import dev.hoori.db.core.connection.Provider;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.function.Predicate;

/** An open on a thread of its own, as the app calls it, which a test may give up on. */
final class Attempt {

  private final Thread caller;
  private volatile ConnectionException failure;
  private volatile boolean interrupted;

  private Attempt(ConnectionProfile profile, char[] password, Duration timeout) {
    var driver = TestServer.driver(profile.provider());
    caller = Thread.ofPlatform().start(() -> {
      try {
        Connector.close(Connector.open(profile, password, driver, timeout).connection());
      } catch (ConnectionException e) {
        failure = e;
      }
      interrupted = Thread.currentThread().isInterrupted();
    });
  }

  static Attempt start(ConnectionProfile profile, Duration timeout) {
    return new Attempt(profile, TestServer.password(), timeout);
  }

  static Attempt start(ConnectionProfile profile, char[] password, Duration timeout) {
    return new Attempt(profile, password, timeout);
  }

  /** Interrupts the caller, and gives the time until it was released. */
  Duration cancel() throws InterruptedException {
    var start = System.nanoTime();
    caller.interrupt();
    return end(start);
  }

  /** Waits for the caller, and gives the time until it was released. */
  Duration end() throws InterruptedException {
    return end(System.nanoTime());
  }

  private Duration end(long start) throws InterruptedException {
    caller.join(Duration.ofSeconds(30));
    assertFalse(caller.isAlive());
    return Duration.ofNanos(System.nanoTime() - start);
  }

  ConnectionException failure() {
    return failure;
  }

  /** Whether the caller was still interrupted when it returned. */
  boolean interrupted() {
    return interrupted;
  }

  /** The listener is saturated. Wait for the worker to enter the driver's socket open. */
  static void awaitSocket(Provider provider) throws Exception {
    awaitWorker(
        provider,
        Duration.ofSeconds(5),
        "to open its socket",
        stack -> stack.contains("java.net.Socket.connect("));
  }

  static void awaitEnd(Provider provider) throws Exception {
    awaitWorker(provider, Duration.ofSeconds(2), "to end", String::isEmpty);
  }

  private static void awaitWorker(
      Provider provider, Duration timeout, String state, Predicate<String> matches)
      throws Exception {
    var name = "\"connect " + provider.displayName() + "\"";
    var dir = Files.createTempDirectory("threads");
    try {
      Await.until(
          timeout,
          name + " " + state,
          () -> workerStack(dir.resolve("workers.txt"), name),
          matches);
    } finally {
      Files.delete(dir);
    }
  }

  // This dump includes virtual threads, which Thread.getAllStackTraces omits.
  private static String workerStack(Path file, String name) throws Exception {
    var bean = ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class);
    try {
      bean.dumpThreads(file.toString(), HotSpotDiagnosticMXBean.ThreadDumpFormat.TEXT_PLAIN);
      var dump = Files.readString(file);
      int start = dump.indexOf(name);
      if (start < 0) {
        return "";
      }
      int end = dump.indexOf(System.lineSeparator().repeat(2), start);
      return dump.substring(start, end < 0 ? dump.length() : end);
    } finally {
      Files.deleteIfExists(file);
    }
  }
}
