package dev.hoori.db.core.connection;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import dev.hoori.db.core.log.Logged;
import dev.hoori.db.core.log.Outcome;
import dev.hoori.db.core.log.Purpose;
import dev.hoori.db.core.log.Sent;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class StatementLogStoreTest {

  private static final UUID ONE = UUID.fromString("00000000-0000-0000-0000-000000000001");
  private static final Instant AT = Instant.parse("2026-11-20T10:15:30.123456Z");

  @TempDir
  Path folder;

  private static Logged entry(int n, Outcome outcome) {
    return new Logged(
        ONE,
        new Sent(
            AT.plusSeconds(n),
            Purpose.values()[n % Purpose.values().length],
            n % 2 == 0 ? "hoori" : null,
            "SELECT " + n + "\nFROM \"t\"",
            Duration.ofNanos(1_234_567L * n),
            outcome));
  }

  @Test
  void recentSelectsTheLastEntriesAndOrdersThemBySendTime() throws Exception {
    var store = new StatementLogStore(folder);
    assertEquals(List.of(), store.recent(10));
    var first = List.of(
        entry(0, new Outcome.Rows(100, true)),
        entry(1, new Outcome.Changed(3)),
        entry(4, Outcome.DONE));
    var second =
        List.of(entry(2, new Outcome.Failed("no such table")), entry(3, new Outcome.Cancelled()));
    store.append(first);
    store.append(second);
    assertEquals(
        List.of(
            first.getFirst(), first.get(1), second.getFirst(), second.getLast(), first.getLast()),
        store.recent(10));
    assertEquals(second, store.recent(2));
    assertEquals(
        5, Files.readAllLines(folder.resolve(StatementLogStore.FILE)).size(), "one line each");
  }

  @Test
  void pastTheLimitTheFileBecomesTheOlderOneAndOnlyOneOlderIsKept() throws Exception {
    var store = new StatementLogStore(folder);
    var big = "x".repeat(1 << 20);
    var entries = new ArrayList<Logged>();
    for (int i = 0; i < 20; i++) {
      var e = entry(i, Outcome.DONE);
      e = new Logged(
          e.connection(),
          new Sent(
              e.sent().at(),
              e.sent().purpose(),
              e.sent().database(),
              i + big,
              e.sent().took(),
              e.sent().outcome()));
      entries.add(e);
      store.append(List.of(e));
      assertTrue(Files.size(folder.resolve(StatementLogStore.FILE)) <= StatementLogStore.LIMIT);
    }
    assertTrue(Files.exists(folder.resolve(StatementLogStore.OLDER)));
    try (var files = Files.list(folder)) {
      assertEquals(2, files.count(), "the file and one older");
    }
    var recent = store.recent(100);
    assertEquals(entries.getLast(), recent.getLast());
    assertTrue(recent.size() < entries.size(), "the oldest went");
    assertTrue(recent.size() > 7, "both files are read: " + recent.size());
  }

  @Test
  void aLineThatCannotBeUnderstoodIsSkipped() throws Exception {
    var store = new StatementLogStore(folder);
    store.append(List.of(entry(0, Outcome.DONE)));
    Files.writeString(
        folder.resolve(StatementLogStore.FILE),
        "{\"connection\": \"nope\"}\n[1]\n{\"conn",
        StandardCharsets.UTF_8,
        StandardOpenOption.APPEND);
    store.append(List.of(entry(1, Outcome.DONE)));
    assertEquals(List.of(entry(0, Outcome.DONE), entry(1, Outcome.DONE)), store.recent(10));
    // Cut short inside a character, which is no UTF-8: that line alone is lost.
    var cut = "{\"text\": \"\u00e4".getBytes(StandardCharsets.UTF_8);
    Files.write(
        folder.resolve(StatementLogStore.FILE),
        Arrays.copyOf(cut, cut.length - 1),
        StandardOpenOption.APPEND);
    assertEquals(List.of(entry(0, Outcome.DONE), entry(1, Outcome.DONE)), store.recent(10));
    store.append(List.of(entry(2, Outcome.DONE)));
    assertEquals(3, store.recent(10).size());
  }

  @Test
  void aBatchIsSplitAtTheLimitAndAnEntryPastItAloneLosesItsText() throws Exception {
    var store = new StatementLogStore(folder);
    var big = "x".repeat(3 << 20);
    var entries = new ArrayList<Logged>();
    for (int i = 0; i < 5; i++) {
      var e = entry(i, Outcome.DONE).sent();
      entries.add(new Logged(
          ONE, new Sent(e.at(), e.purpose(), e.database(), i + big, e.took(), e.outcome())));
    }
    var e = entry(5, Outcome.DONE).sent();
    entries.add(new Logged(
        ONE,
        new Sent(
            e.at(),
            e.purpose(),
            e.database(),
            "x".repeat((int) StatementLogStore.LIMIT),
            e.took(),
            e.outcome())));
    store.append(entries);
    assertTrue(Files.size(folder.resolve(StatementLogStore.FILE)) <= StatementLogStore.LIMIT);
    assertTrue(Files.size(folder.resolve(StatementLogStore.OLDER)) <= StatementLogStore.LIMIT);
    var recent = store.recent(100);
    assertEquals(StatementLogStore.TOO_LONG, recent.getLast().sent().text());
    assertEquals(entries.get(4), recent.get(recent.size() - 2));
  }

  // The entry's line as the store writes it, with its line break.
  private byte[] lineOf(Logged entry) throws Exception {
    var other = Files.createTempDirectory(folder, "line");
    new StatementLogStore(other).append(List.of(entry));
    return Files.readAllBytes(other.resolve(StatementLogStore.FILE));
  }

  @Test
  void theLineBreakAfterALineCutShortCountsTowardsTheLimit() throws Exception {
    var entry = entry(0, Outcome.DONE);
    var line = lineOf(entry);
    var file = folder.resolve("log");
    var store = new StatementLogStore(file);
    Files.createDirectories(file);
    // Cut short, without its line break: the line would fit exactly, but not with the break.
    Files.write(
        file.resolve(StatementLogStore.FILE),
        "x".repeat((int) StatementLogStore.LIMIT - line.length).getBytes(StandardCharsets.UTF_8));
    store.append(List.of(entry));
    assertEquals(line.length, Files.size(file.resolve(StatementLogStore.FILE)));
    assertTrue(Files.exists(file.resolve(StatementLogStore.OLDER)));
  }

  @Test
  void aFileThatGrewPastTheLimitElsewhereIsReadFromItsEnd() throws Exception {
    var entry = entry(0, Outcome.DONE);
    var line = lineOf(entry);
    var file = folder.resolve("log");
    Files.createDirectories(file);
    var path = file.resolve(StatementLogStore.FILE);
    Files.writeString(path, "x".repeat((int) StatementLogStore.LIMIT + 100) + "\n");
    Files.write(path, line, StandardOpenOption.APPEND);
    assertEquals(List.of(entry), new StatementLogStore(file).recent(10));
  }

  @Test
  void aFailedRotationReportsOnlyTheFullyWrittenPrefix() throws Exception {
    var store = new StatementLogStore(folder);
    var sent = entry(0, Outcome.DONE).sent();
    var large = new Logged(
        ONE,
        new Sent(
            sent.at(),
            sent.purpose(),
            null,
            "x".repeat((int) (StatementLogStore.LIMIT / 2)),
            sent.took(),
            sent.outcome()));
    // A nonempty directory cannot be replaced by the rotated file.
    var obstacle = Files.createDirectory(folder.resolve(StatementLogStore.OLDER));
    Files.writeString(obstacle.resolve("keep"), "occupied");
    var batch = List.of(large, large, entry(1, Outcome.DONE));
    var failure = assertThrows(StatementLogStore.Unwritten.class, () -> store.append(batch));
    assertEquals(1, failure.written());
    Files.move(obstacle, folder.resolve("aside"));
    store.append(batch.subList(failure.written(), batch.size()));
    assertEquals(batch, store.recent(10));
  }

  @Test
  void clearingDeletesBothFiles() throws Exception {
    var store = new StatementLogStore(folder);
    store.append(List.of(entry(0, Outcome.DONE)));
    Files.writeString(folder.resolve(StatementLogStore.OLDER), "");
    store.clear();
    assertFalse(Files.exists(folder.resolve(StatementLogStore.FILE)));
    assertFalse(Files.exists(folder.resolve(StatementLogStore.OLDER)));
    assertEquals(List.of(), store.recent(10));
    store.clear(); // nothing to delete
  }

  @Test
  void loggingIsOnUntilTurnedOff() throws Exception {
    var store = new StatementLogStore(folder);
    assertTrue(store.enabled());
    store.enable(false);
    assertFalse(new StatementLogStore(folder).enabled());
    store.enable(true);
    assertTrue(store.enabled());
    Files.writeString(folder.resolve(StatementLogStore.SETTINGS), "not json");
    assertTrue(store.enabled(), "settings it cannot understand leave it on");
  }

  @Test
  void theFilesAreTheOwnersAlone() throws Exception {
    assumeTrue(folder.getFileSystem().supportedFileAttributeViews().contains("posix"));
    var store = new StatementLogStore(folder);
    store.append(List.of(entry(0, Outcome.DONE)));
    assertEquals(
        "rw-------",
        PosixFilePermissions.toString(
            Files.getPosixFilePermissions(folder.resolve(StatementLogStore.FILE))));
    // A file restored with wider permissions is the owner's again before it becomes the older one.
    Files.setPosixFilePermissions(
        folder.resolve(StatementLogStore.FILE), PosixFilePermissions.fromString("rw-r--r--"));
    // Two halves, each below the limit and together past it, so the second rotates the file.
    var half = entry(2, Outcome.DONE).sent();
    var large = new Logged(
        ONE,
        new Sent(
            half.at(),
            half.purpose(),
            half.database(),
            "x".repeat((int) (StatementLogStore.LIMIT / 2)),
            half.took(),
            half.outcome()));
    store.append(List.of(large, large));
    assertEquals(
        "rw-------",
        PosixFilePermissions.toString(
            Files.getPosixFilePermissions(folder.resolve(StatementLogStore.OLDER))));
    // A file restored with wider permissions is made the owner's again before it grows.
    Files.setPosixFilePermissions(
        folder.resolve(StatementLogStore.FILE), PosixFilePermissions.fromString("rw-r--r--"));
    store.append(List.of(entry(1, Outcome.DONE)));
    assertEquals(
        "rw-------",
        PosixFilePermissions.toString(
            Files.getPosixFilePermissions(folder.resolve(StatementLogStore.FILE))));
  }
}
