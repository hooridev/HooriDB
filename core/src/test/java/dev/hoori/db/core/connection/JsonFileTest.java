package dev.hoori.db.core.connection;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.hoori.db.core.Await;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class JsonFileTest {
  @TempDir
  Path folder;

  @Test
  void settingsCanBeSavedWhileHistoryIsBeingChecked() throws Exception {
    var settings = Settings.DEFAULT.withLook(Settings.Look.DARK);
    assertFalse(waitsForHistory(() -> {
      new SettingsStore(folder).save(settings);
      return null;
    }));
    assertEquals(settings, new SettingsStore(folder).load().settings());
  }

  @ParameterizedTest
  @ValueSource(strings = {".", "another"})
  void anotherHistorySaveWaitsEvenThroughAnAliasOrInAnotherWorkspace(String path) throws Exception {
    var other = new HistoryStore(folder.resolve(path));
    assertTrue(waitsForHistory(() -> {
      other.save(HistoryStoreTest.ENTRIES);
      return null;
    }));
    assertEquals(HistoryStoreTest.ENTRIES, other.load());
  }

  private boolean waitsForHistory(Callable<?> save) throws Exception {
    var history = new JsonFile(folder, HistoryStore.FILE, "history", HistoryStore.MAX_SIZE);
    Files.writeString(history.file, "{");
    var empty = JsonFile.newRoot(1);
    empty.putArray("entries");
    var other = new FutureTask<>(save);
    var waited = new AtomicBoolean();
    assertTrue(history.save(JsonFile.bytes(empty), old -> {
      // Hold the first save in its check until the other finishes or blocks on this very thread.
      var threads = ManagementFactory.getThreadMXBean();
      var writer = Thread.ofPlatform().start(other);
      var info = assertDoesNotThrow(() -> Await.until(
          Duration.ofSeconds(30),
          "the second save to finish or wait for the first",
          () -> threads.getThreadInfo(writer.threadId()),
          t -> t == null || t.getLockOwnerId() == Thread.currentThread().threadId()));
      waited.set(info != null);
      return history.root(old, 1);
    }));
    other.get(30, TimeUnit.SECONDS);
    assertEquals("{", Files.readString(folder.resolve(HistoryStore.UNREADABLE)));
    return waited.get();
  }
}
