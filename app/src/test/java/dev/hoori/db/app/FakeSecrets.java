package dev.hoori.db.app;

import dev.hoori.db.core.secret.SecretStore;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;

/** A keyring in memory, which can be told to fail, or to hold its calls until a gate opens. */
final class FakeSecrets implements SecretStore {
  static final String PASSWORD = "hunter2";

  final Map<UUID, String> stored = new ConcurrentHashMap<>();
  volatile boolean fails;
  final Set<UUID> refused = ConcurrentHashMap.newKeySet(); // their deletes fail
  volatile CountDownLatch gate;
  volatile CountDownLatch late; // holds the next call alone, which ignores its interrupt
  // The gates calls took, which the test's teardown opens, as a failed test may not have.
  private final List<CountDownLatch> taken = new java.util.concurrent.CopyOnWriteArrayList<>();
  final List<String> calls = new java.util.concurrent.CopyOnWriteArrayList<>(); // as asked
  final List<char[]> given =
      new java.util.concurrent.CopyOnWriteArrayList<>(); // the passwords read
  final List<char[]> received =
      new java.util.concurrent.CopyOnWriteArrayList<>(); // the arrays it was given to store

  @Override
  public void store(UUID key, char[] secret) throws IOException {
    received.add(secret);
    calls.add("store");
    check();
    stored.put(key, new String(secret));
  }

  @Override
  public Optional<char[]> read(UUID key) throws IOException {
    calls.add("read");
    check();
    var password = Optional.ofNullable(stored.get(key)).map(String::toCharArray);
    password.ifPresent(given::add);
    return password;
  }

  @Override
  public void delete(UUID key) throws IOException {
    calls.add("delete");
    check();
    if (refused.contains(key)) {
      throw new IOException("The keyring refused to delete it");
    }
    stored.remove(key);
  }

  private void check() throws IOException {
    var hold = late;
    if (hold != null) {
      // As a native call that takes no cancellation: it waits on, and then does what it was
      // asked, however long ago its caller gave up.
      late = null;
      taken.add(hold);
      boolean interrupted = false;
      while (true) {
        try {
          hold.await();
          break;
        } catch (InterruptedException _) {
          interrupted = true;
        }
      }
      if (interrupted) {
        Thread.currentThread().interrupt();
      }
    }
    if (gate != null) {
      try {
        gate.await();
      } catch (InterruptedException e) {
        throw new IOException(e);
      }
    }
    if (fails) {
      throw new IOException("The keyring is locked");
    }
  }

  /** Opens every gate a test gave it, taken or not, so that no call stays held after it. */
  void release() {
    var current = gate;
    if (current != null) {
      current.countDown();
    }
    var hold = late;
    if (hold != null) {
      hold.countDown();
    }
    taken.forEach(CountDownLatch::countDown);
  }
}
