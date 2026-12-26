package dev.hoori.db.core.transfer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.hoori.db.core.catalog.CatalogException;
import dev.hoori.db.core.catalog.Column;
import dev.hoori.db.core.catalog.Database;
import dev.hoori.db.core.catalog.ForeignKey;
import dev.hoori.db.core.catalog.Schema;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.data.Inserts;
import dev.hoori.db.core.definition.Definition;
import dev.hoori.db.core.definition.Item;
import dev.hoori.db.core.definition.Placement;
import dev.hoori.db.core.query.QueryException;
import dev.hoori.db.core.transfer.Report.Stage;
import dev.hoori.db.core.transfer.Report.State;
import dev.hoori.db.core.transfer.Transfer.Commit;
import dev.hoori.db.core.transfer.Transfer.Copy;
import dev.hoori.db.core.transfer.Transfer.Existing;
import dev.hoori.db.core.transfer.Transfer.OnError;
import dev.hoori.db.core.transfer.Transfer.Tables;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

/** The run's course on a made-up source and target, which note what is asked of them. */
class CopierTest {

  private static final Database FROM = new Database("from", false);
  private static final Database INTO = new Database("into", false);

  private final List<String> calls = new CopyOnWriteArrayList<>();
  private final Map<String, List<List<Object>>> sourceRows = new HashMap<>();
  private final Map<String, List<List<Object>>> targetRows = new HashMap<>();
  private final List<Pending> pending = new ArrayList<>();
  private final Map<String, QueryException> failing = new HashMap<>();
  private final List<ForeignKey> keys = new ArrayList<>();
  // The names of a table's columns on each end, by its name, where they are not just v.
  private final Map<String, List<String>> sourceColumns = new HashMap<>();
  private final Map<String, List<String>> targetColumns = new HashMap<>();
  private CountDownLatch holding; // a read of the second batch waits for it, where set
  private CountDownLatch held = new CountDownLatch(1);
  private boolean readOnly;
  private String sourceIdentity = "from server";
  private String targetIdentity = "into server";
  private OptionalLong limit = OptionalLong.empty();
  private boolean switchesChecks; // whether the target turns its checks of keys off
  // Of each foreign key by name, how many rows the target says refer to no row by it.
  private final Map<String, Long> unmatched = new HashMap<>();
  private Set<String> taken = Set.of(); // the names the target says other objects hold
  private boolean transactional = true; // whether the target's tables have transactions
  // The target's tables that it lacks, by name, until the run creates them.
  private final Set<String> missing = new HashSet<>();
  // The values that the target refuses as a row's.
  private final Set<Object> refused = new HashSet<>();
  // The kind of the target's refusal of a row where it may not be the row's, or null.
  private String refusedKind;

  // A row written, or a table emptied where the row is null, not committed yet.
  private record Pending(String table, List<Object> row) {}

  @Test
  void skipGoesOnAfterAFailedTableAndSaysWhy() {
    rows("x", 3);
    rows("y", 2);
    failing.put("write x", QueryException.of(QueryException.Failure.OTHER, "duplicate key"));

    var report = run(transfer(OnError.SKIP, Commit.TABLE, 10, "x", "y"));

    assertEquals(Stage.DONE, report.stage());
    assertEquals(List.of(State.FAILED, State.COPIED), states(report));
    assertEquals("duplicate key", report.tables().getFirst().problem());
    assertEquals(2, targetRows.get("y").size());
    assertTrue(calls.contains("rollback"), calls.toString());
    assertEquals("end", calls.getLast());
  }

  @Test
  void stopSkipsTheTablesAfter() {
    rows("x", 3);
    rows("y", 2);
    failing.put("write x", QueryException.of(QueryException.Failure.OTHER, "too long"));

    var report = run(transfer(OnError.STOP, Commit.TABLE, 10, "x", "y"));

    assertEquals(Stage.STOPPED, report.stage());
    assertEquals(List.of(State.FAILED, State.SKIPPED), states(report));
    assertTrue(!targetRows.containsKey("y"));
  }

  @Test
  void aProblemFoundBeforeTheRunStopsItBeforeAnythingIsWritten() {
    rows("x", 3);
    rows("y", 2);
    targetRows.put("y", List.of(List.of("old")));

    var report = run(transfer(OnError.STOP, Commit.TABLE, 10, "x", "y"));

    assertEquals(Stage.STOPPED, report.stage());
    assertEquals(List.of(State.SKIPPED, State.FAILED), states(report));
    assertTrue(calls.stream().noneMatch(call -> call.startsWith("write")), calls.toString());
  }

  @Test
  void tablesAreEmptiedReferringFirstAndCopiedReferredFirst() {
    rows("parent", 1);
    rows("child", 1);
    targetRows.put("parent", new ArrayList<>(List.of(List.of("old"))));
    targetRows.put("child", new ArrayList<>(List.of(List.of("old"))));
    keys.add(new ForeignKey(
        "fk", into("child"), List.of("v"), into("parent"), List.of("v"), null, null));

    var report = run(new Transfer(
        List.of(
            new Copy(from("child"), into("child"), Existing.EMPTY),
            new Copy(from("parent"), into("parent"), Existing.EMPTY)),
        Commit.TABLE,
        OnError.STOP,
        10));

    assertEquals(Stage.DONE, report.stage());
    assertEquals(
        List.of("empty child", "empty parent", "write parent", "write child"),
        calls.stream()
            .filter(c -> c.startsWith("empty") || c.startsWith("write"))
            .toList());
    assertEquals(List.of(List.of("parent 0")), targetRows.get("parent"));
  }

  @Test
  void aCommitPerBatchKeepsTheBatchesBeforeAFailure() {
    rows("x", 25);
    failing.put("write x 2", QueryException.of(QueryException.Failure.OTHER, "check"));

    var report = run(transfer(OnError.STOP, Commit.BATCH, 10, "x"));

    var x = report.tables().getFirst();
    assertEquals(State.FAILED, x.state());
    assertEquals(10, x.written());
    assertEquals(10, x.kept());
    assertEquals(10, targetRows.get("x").size());
  }

  @Test
  void aCancelRollsBackAndCancelsTheRest() throws Exception {
    rows("x", 25);
    rows("y", 2);
    holding = new CountDownLatch(1);
    var told = new CopyOnWriteArrayList<Report>();
    var result = new AtomicReference<Report>();
    var interrupted = new AtomicReference<Boolean>();
    var runner = Thread.ofVirtual().start(() -> {
      result.set(Copier.run(
          transfer(OnError.STOP, Commit.TABLE, 10, "x", "y"), source(), target(), told::add));
      interrupted.set(Thread.currentThread().isInterrupted());
    });
    held.await();
    runner.interrupt();
    runner.join();

    var report = result.get();
    assertEquals(Stage.CANCELLED, report.stage());
    assertEquals(List.of(State.CANCELLED, State.CANCELLED), states(report));
    assertEquals(10, report.tables().getFirst().written());
    assertEquals(0, report.tables().getFirst().kept());
    assertTrue(!targetRows.containsKey("x"), targetRows.toString());
    assertEquals(
        List.of("rollback", "close x", "end"), calls.subList(calls.size() - 3, calls.size()));
    assertTrue(interrupted.get());
    assertEquals(report, told.getLast());
  }

  @Test
  void aReadOnlyTargetIsRefusedBeforeAnythingIsAsked() {
    rows("x", 1);
    readOnly = true;

    var report = run(transfer(OnError.STOP, Commit.TABLE, 10, "x"));

    assertEquals(Stage.REFUSED, report.stage());
    assertTrue(report.problem().contains("read-only"));
    assertEquals(List.of(), calls);
  }

  @Test
  void largeRowsAreReadFewerAtATimeFromTheFirstBatchOn() {
    var large = "x".repeat(1024 * 1024); // 2 MB a row, as it is counted
    sourceRows.put(
        "x",
        new ArrayList<>(
            IntStream.range(0, 12).mapToObj(i -> List.<Object>of(large)).toList()));

    var report = run(transfer(OnError.STOP, Commit.TABLE, 10, "x"));

    assertEquals(State.COPIED, report.tables().getFirst().state());
    assertEquals(
        List.of("batch x 4", "batch x 4", "batch x 4"),
        calls.stream().filter(c -> c.startsWith("batch")).toList());
    assertTrue(calls.contains("next x 10 " + Copier.BUDGET), calls.toString());
  }

  @Test
  void aBatchTakesHalfOfWhatAStatementOfTheTargetMayCarry() {
    var large = "x".repeat(1024 * 1024);
    sourceRows.put(
        "x",
        new ArrayList<>(
            IntStream.range(0, 3).mapToObj(i -> List.<Object>of(large)).toList()));
    limit = OptionalLong.of(4L * 1024 * 1024);

    var report = run(transfer(OnError.STOP, Commit.TABLE, 10, "x"));

    assertEquals(State.COPIED, report.tables().getFirst().state());
    assertTrue(calls.contains("next x 10 " + 2L * 1024 * 1024), calls.toString());
    assertEquals(
        List.of("batch x 1", "batch x 1", "batch x 1"),
        calls.stream().filter(c -> c.startsWith("batch")).toList());
  }

  @Test
  void aTableToEmptyKeepsItsRowsWhereItsCopyFails() {
    rows("x", 3);
    rows("y", 2);
    targetRows.put("x", new ArrayList<>(List.of(List.of("old x"))));
    targetRows.put("y", new ArrayList<>(List.of(List.of("old y"))));
    failing.put("write x", QueryException.of(QueryException.Failure.OTHER, "too long"));
    var copies = List.of(
        new Copy(from("x"), into("x"), Existing.EMPTY),
        new Copy(from("y"), into("y"), Existing.EMPTY));

    var stopped = run(new Transfer(copies, Commit.TABLE, OnError.STOP, 10));

    assertEquals(List.of(State.FAILED, State.SKIPPED), states(stopped));
    assertEquals(List.of(List.of("old x")), targetRows.get("x"));
    assertEquals(List.of(List.of("old y")), targetRows.get("y"));

    var skipped = run(new Transfer(copies, Commit.BATCH, OnError.SKIP, 10));

    assertEquals(List.of(State.FAILED, State.COPIED), states(skipped));
    assertEquals(List.of(List.of("old x")), targetRows.get("x"));
    assertEquals(2, targetRows.get("y").size());
  }

  @Test
  void aTableToEmptyFailsWhereAKeyOfATableNotEmptiedWouldChangeItsRows() {
    rows("parent", 1);
    rows("child", 1);
    targetRows.put("parent", new ArrayList<>(List.of(List.of("old"))));
    keys.add(new ForeignKey(
        "kept_fk",
        into("kept"),
        List.of("v"),
        into("parent"),
        List.of("v"),
        null,
        ForeignKey.Rule.CASCADE));
    // A key of a table emptied in the copy too changes nothing that stays.
    keys.add(new ForeignKey(
        "child_fk",
        into("child"),
        List.of("v"),
        into("parent"),
        List.of("v"),
        null,
        ForeignKey.Rule.SET_NULL));

    var report = run(new Transfer(
        List.of(
            new Copy(from("parent"), into("parent"), Existing.EMPTY),
            new Copy(from("child"), into("child"), Existing.EMPTY)),
        Commit.TABLE,
        OnError.STOP,
        10));

    assertEquals(Stage.STOPPED, report.stage());
    var parent = report.tables().getFirst();
    assertEquals(State.FAILED, parent.state());
    assertTrue(
        parent.problem().contains("delete rows of kept, by its foreign key kept_fk"),
        parent.problem());
    assertEquals(State.SKIPPED, report.tables().get(1).state(), report.toString());
    assertTrue(calls.stream().noneMatch(c -> c.startsWith("empty")), calls.toString());
    assertEquals(List.of(List.of("old")), targetRows.get("parent"));
  }

  @Test
  void aTableOfTheSameServerIsNotCopiedIntoItself() {
    rows("x", 2);
    targetIdentity = sourceIdentity;
    var itself = new Copy(from("x"), from("x"), Existing.EMPTY);
    var samePath = new Transfer(List.of(itself), Commit.TABLE, OnError.STOP, 10);

    var report = run(samePath);

    assertEquals(State.FAILED, report.tables().getFirst().state());
    assertTrue(report.tables().getFirst().problem().contains("the same table"));
    assertTrue(calls.stream().noneMatch(c -> c.startsWith("empty")), calls.toString());

    // Another database of the same server is another table.
    assertEquals(
        Stage.DONE, run(transfer(OnError.STOP, Commit.TABLE, 10, "x")).stage(), calls.toString());

    targetIdentity = "another server";
    assertEquals(Stage.DONE, run(samePath).stage());
  }

  @Test
  void aTableIsNotWrittenWhereTheRunReadsAnotherOnTheSameServer() {
    rows("x", 2);
    rows("y", 2);
    targetIdentity = sourceIdentity;

    // y would be dropped and created as x's copy before it is read.
    var report = run(new Transfer(
        List.of(
            new Copy(from("x"), from("y"), Existing.STOP),
            new Copy(from("y"), from("z"), Existing.STOP)),
        Tables.DROP_AND_CREATE,
        Commit.TABLE,
        OnError.STOP,
        10));

    assertEquals(Stage.STOPPED, report.stage());
    assertTrue(
        report.tables().getFirst().problem().contains("is y of the source, which the run reads"),
        report.toString());
    assertTrue(calls.stream().noneMatch(c -> c.startsWith("execute")), calls.toString());
  }

  @Test
  void aConflictNamesTheFirstMatchingSourceUnlessTheCopyWouldWriteItself() {
    targetIdentity = sourceIdentity;
    var live = new Schema(FROM, "live", false);
    var staging = new Schema(FROM, "staging", false);
    var first = new Table(live, "Orders", Table.Kind.TABLE);
    rows("Orders", 1);

    var report = run(new Transfer(
        List.of(
            new Copy(from("x"), new Table(live, "ORDERS", Table.Kind.TABLE), Existing.EMPTY),
            new Copy(first, new Table(staging, "Orders", Table.Kind.TABLE), Existing.STOP),
            new Copy(new Table(live, "orders", Table.Kind.TABLE), first, Existing.EMPTY)),
        Commit.TABLE,
        OnError.SKIP,
        10));

    assertEquals(Stage.DONE, report.stage());
    assertEquals(List.of(State.FAILED, State.COPIED, State.FAILED), states(report));
    assertEquals(
        "The target's ORDERS is Orders of the source, which the run reads, and would change"
            + " before it is read.",
        report.tables().getFirst().problem());
    assertEquals(
        "The source and the target are the same table, which would be read as it is written.",
        report.tables().getLast().problem());
    assertTrue(calls.stream().noneMatch(c -> c.startsWith("empty")), calls.toString());
  }

  @Test
  void aTableThatRefersToItselfSaysSoWhereAWriteFails() {
    rows("x", 3);
    keys.add(new ForeignKey("self", into("x"), List.of("v"), into("x"), List.of("v"), null, null));
    failing.put("write x", QueryException.of(QueryException.Failure.OTHER, "violates the key"));

    var report = run(transfer(OnError.STOP, Commit.TABLE, 10, "x"));

    assertEquals("violates the key " + Copier.SELF, report.tables().getFirst().problem());
  }

  @Test
  void tablesInACircleAreWrittenWithoutChecksOfKeysWhereTheServerCanTurnThemOff() {
    rows("a", 1);
    rows("b", 1);
    rows("c", 1);
    rows("d", 1);
    switchesChecks = true;
    keys.add(new ForeignKey("ab", into("a"), List.of("v"), into("b"), List.of("v"), null, null));
    keys.add(new ForeignKey("ba", into("b"), List.of("v"), into("a"), List.of("v"), null, null));
    keys.add(new ForeignKey("cc", into("c"), List.of("v"), into("c"), List.of("v"), null, null));
    keys.add(new ForeignKey("da", into("d"), List.of("v"), into("a"), List.of("v"), null, null));

    var report = run(transfer(OnError.STOP, Commit.TABLE, 10, "a", "b", "c", "d"));

    assertEquals(Stage.DONE, report.stage(), report.toString());
    assertEquals(
        // c refers to itself alone, which does not order it before the circle.
        List.of(
            "checks off",
            "write c",
            "checks on",
            "checks off",
            "write a",
            "checks on",
            "checks off",
            "write b",
            "checks on",
            "write d"),
        calls.stream()
            .filter(c -> c.startsWith("checks") || c.startsWith("write"))
            .toList());
  }

  @Test
  void rowsWrittenWithoutChecksThatReferToNoRowOfATableWrittenBeforeFailTheirTable() {
    rows("a", 1);
    rows("b", 1);
    switchesChecks = true;
    keys.add(new ForeignKey("ab", into("a"), List.of("v"), into("b"), List.of("v"), null, null));
    keys.add(new ForeignKey("ba", into("b"), List.of("v"), into("a"), List.of("v"), null, null));
    // A lookup table outside the run, which the checks being off would not see either.
    keys.add(new ForeignKey("al", into("a"), List.of("w"), into("l"), List.of("w"), null, null));
    unmatched.put("al", 2L);

    var report = run(transfer(OnError.SKIP, Commit.BATCH, 10, "a", "b"));

    var a = report.tables().getFirst();
    assertEquals(State.FAILED, a.state(), report.toString());
    assertTrue(
        a.problem().startsWith("2 of its rows refer by the foreign key al to rows that l"),
        a.problem());
    assertEquals(0, a.kept());
    assertTrue(targetRows.getOrDefault("a", List.of()).isEmpty(), targetRows.toString());
    // The key to b, which comes later, waits; b's key to a is checked before b is committed.
    assertTrue(calls.contains("unmatched ba"), calls.toString());
    assertTrue(calls.indexOf("unmatched ba") < calls.lastIndexOf("commit"), calls.toString());
  }

  @Test
  void rowsWrittenWithoutChecksThatReferToATableOfTheCircleWrittenLaterAreCheckedAtTheEnd() {
    rows("a", 1);
    rows("b", 1);
    switchesChecks = true;
    keys.add(new ForeignKey("ab", into("a"), List.of("v"), into("b"), List.of("v"), null, null));
    keys.add(new ForeignKey("ba", into("b"), List.of("v"), into("a"), List.of("v"), null, null));
    unmatched.put("ab", 3L);

    var report = run(transfer(OnError.STOP, Commit.TABLE, 10, "a", "b"));

    assertEquals(Stage.DONE, report.stage(), report.toString());
    assertEquals(List.of(State.COPIED, State.COPIED), states(report));
    assertTrue(
        report.problem().contains("3 rows of a refer by ab to rows that b does not have"),
        report.toString());
    assertTrue(calls.indexOf("unmatched ab") > calls.indexOf("write b"), calls.toString());
  }

  @Test
  void aCircleLeftUncheckedAsTheRunStopsSaysSo() {
    rows("a", 1);
    rows("b", 1);
    switchesChecks = true;
    keys.add(new ForeignKey("ab", into("a"), List.of("v"), into("b"), List.of("v"), null, null));
    keys.add(new ForeignKey("ba", into("b"), List.of("v"), into("a"), List.of("v"), null, null));
    failing.put("write b", QueryException.of(QueryException.Failure.OTHER, "too long"));
    failing.put("unmatched ab", QueryException.of(QueryException.Failure.CONNECTION_LOST, "gone"));

    var report = run(transfer(OnError.STOP, Commit.TABLE, 10, "a", "b"));

    assertTrue(report.problem().contains("ab could not be checked"), report.toString());
  }

  @Test
  void rowsOfATableWithoutTransactionsAreWrittenOneAtATimeWhereRowsAreSkipped() {
    rows("x", 3);
    transactional = false;

    var report = run(transfer(OnError.SKIP_ROW, Commit.TABLE, 10, "x"));

    assertEquals(Stage.DONE, report.stage(), report.toString());
    assertTrue(calls.contains("write each x alone"), calls.toString());
  }

  @Test
  void aCancelBeforeTheIndexesOfATableCreatedSaysTheyAreMissing() throws Exception {
    rows("x", 3);
    missing.add("x");
    failing.put(
        "execute x index x", QueryException.of(QueryException.Failure.CANCELLED, "cancelled"));

    // On a thread of its own, which the cancel leaves interrupted.
    var result = new AtomicReference<Report>();
    Thread.ofVirtual()
        .start(() -> result.set(run(transfer(OnError.STOP, Commit.TABLE, 10, "x"))))
        .join();

    var report = result.get();

    assertEquals(Stage.CANCELLED, report.stage(), report.toString());
    assertEquals(State.COPIED, report.tables().getFirst().state());
    assertTrue(
        report.problem().contains("The indexes and foreign keys of x were not all added"),
        report.toString());
  }

  @Test
  void aCircleOnAServerWithoutTheSwitchSaysWhyAWriteFails() {
    rows("a", 1);
    rows("b", 1);
    keys.add(new ForeignKey("ab", into("a"), List.of("v"), into("b"), List.of("v"), null, null));
    keys.add(new ForeignKey("ba", into("b"), List.of("v"), into("a"), List.of("v"), null, null));
    failing.put("write a", QueryException.of(QueryException.Failure.OTHER, "violates the key"));

    var report = run(transfer(OnError.STOP, Commit.TABLE, 10, "a", "b"));

    assertEquals("violates the key " + Copier.CIRCLE, report.tables().getFirst().problem());
    assertTrue(calls.stream().noneMatch(c -> c.startsWith("checks")), calls.toString());
  }

  @Test
  void checksThatCannotBeTurnedOnAgainStopTheRun() {
    rows("a", 1);
    rows("b", 1);
    switchesChecks = true;
    keys.add(new ForeignKey("aa", into("a"), List.of("v"), into("a"), List.of("v"), null, null));
    failing.put("write a", QueryException.of(QueryException.Failure.OTHER, "too long"));
    failing.put("checks on", QueryException.of(QueryException.Failure.CONNECTION_LOST, "gone"));

    var report = run(transfer(OnError.SKIP, Commit.TABLE, 10, "a", "b"));

    assertEquals(Stage.STOPPED, report.stage(), report.toString());
    assertTrue(
        report.problem().contains("checks of foreign keys on again failed"), report.toString());
    assertTrue(calls.stream().noneMatch(c -> c.equals("write b")), calls.toString());
  }

  @Test
  void twoColumnsThatWouldGoIntoOneFailTheTableBeforeAnythingIsWritten() {
    rows("x", 1);
    rows("y", 1);
    sourceColumns.put("x", List.of("v", "V"));
    // The one column whose name differs only in case takes the column's values.
    sourceColumns.put("y", List.of("V"));

    var report = run(transfer(OnError.SKIP, Commit.TABLE, 10, "x", "y"));

    assertEquals(List.of(State.FAILED, State.COPIED), states(report));
    assertEquals(
        "The target's x has one column v for the source's columns v, V.",
        report.tables().getFirst().problem());
    assertTrue(!calls.contains("write x"), calls.toString());
    assertEquals(1, targetRows.get("y").size());
  }

  @Test
  void aCancelWhoseRollbackFailsSaysSoOnTheTableAndTheReport() throws Exception {
    rows("x", 25);
    rows("y", 2);
    holding = new CountDownLatch(1);
    failing.put("rollback", QueryException.of(QueryException.Failure.OTHER, "no answer"));
    failing.put("end", QueryException.of(QueryException.Failure.OTHER, "socket closed"));
    var told = new CopyOnWriteArrayList<Report>();
    var result = new AtomicReference<Report>();
    var runner = Thread.ofVirtual()
        .start(() -> result.set(Copier.run(
            transfer(OnError.STOP, Commit.TABLE, 10, "x", "y"), source(), target(), told::add)));
    held.await();
    runner.interrupt();
    runner.join();

    var report = result.get();
    // Still a cancel, but not one that looks clean: the table and the report keep both failures.
    assertEquals(Stage.CANCELLED, report.stage());
    assertEquals(List.of(State.CANCELLED, State.CANCELLED), states(report));
    var x = report.tables().getFirst();
    assertEquals("Rolling it back failed: no answer", x.problem());
    assertEquals(0, x.kept());
    assertEquals(
        "Rolling back x after the cancel failed: no answer What it wrote since its last commit"
            + " may not have been undone. Closing the session of the target failed: socket"
            + " closed",
        report.problem());
    assertEquals("end", calls.getLast());
    assertEquals(report, told.getLast());
  }

  @Test
  void aSessionThatFailsToCloseIsOnTheReportOfACopyThatRanToItsEnd() {
    rows("x", 3);
    failing.put("end", QueryException.of(QueryException.Failure.OTHER, "socket closed"));

    var report = run(transfer(OnError.STOP, Commit.TABLE, 10, "x"));

    assertEquals(Stage.DONE, report.stage());
    assertEquals(List.of(State.COPIED), states(report));
    assertEquals("Closing the session of the target failed: socket closed", report.problem());
  }

  @Test
  void aRollbackThatFailsStopsTheRunAlsoWhereItGoesOnAtAnError() {
    rows("x", 25);
    rows("y", 2);
    failing.put("write x 2", QueryException.of(QueryException.Failure.OTHER, "check"));
    failing.put("rollback", QueryException.of(QueryException.Failure.OTHER, "no answer"));

    var report = run(transfer(OnError.SKIP, Commit.TABLE, 10, "x", "y"));

    assertEquals(Stage.STOPPED, report.stage());
    assertEquals(List.of(State.FAILED, State.FAILED), states(report));
    assertEquals(
        "check Rolling it back failed: no answer", report.tables().getFirst().problem());
    // The rows of x that were not rolled back are not committed with those of another table.
    assertTrue(!calls.contains("commit") && !calls.contains("write y"), calls.toString());
    assertTrue(!targetRows.containsKey("x"), targetRows.toString());
    assertEquals("end", calls.getLast());
  }

  @Test
  void theRowsKeptOfATableThatFailsMoveItsSequencesOn() {
    rows("x", 25);
    failing.put("write x 2", QueryException.of(QueryException.Failure.OTHER, "check"));

    run(transfer(OnError.STOP, Commit.BATCH, 10, "x"));

    var after = calls.subList(calls.indexOf("rollback"), calls.size());
    assertEquals(List.of("rollback", "written x", "commit", "close x", "end"), after);
  }

  @Test
  void aTableTheTargetLacksIsCreatedAndGetsItsKeysOnceAllRowsAreIn() {
    rows("x", 3);
    rows("y", 2);
    missing.add("x");

    var report = run(transfer(OnError.STOP, Commit.TABLE, 10, "x", "y"));

    assertEquals(Stage.DONE, report.stage(), report.toString());
    assertEquals(List.of(State.COPIED, State.COPIED), states(report));
    assertTrue(report.tables().getFirst().created());
    assertTrue(!report.tables().get(1).created());
    assertEquals(3, targetRows.get("x").size());
    var structure = calls.stream()
        .filter(c -> c.startsWith("execute") || c.startsWith("write") || c.equals("commit"))
        .toList();
    assertEquals(
        List.of(
            "execute x create x",
            "commit",
            "write x",
            "commit",
            "write y",
            "commit",
            "execute x index x",
            "commit",
            "execute x key x, after x",
            "commit"),
        structure);
    // Read before anything was written, for the target's own name of the table.
    assertTrue(calls.indexOf("define x as x") < calls.indexOf("begin"), calls.toString());
    assertTrue(calls.stream().noneMatch(c -> c.startsWith("define y")), calls.toString());
  }

  @Test
  void dropAndCreateDropsATableThatRefersToAnotherBeforeIt() {
    rows("parent", 1);
    rows("child", 1);
    targetRows.put("parent", new ArrayList<>(List.of(List.of("old"))));
    keys.add(new ForeignKey(
        "fk", into("child"), List.of("v"), into("parent"), List.of("v"), null, null));

    var report = run(new Transfer(
        List.of(
            new Copy(from("parent"), into("parent"), Existing.STOP),
            new Copy(from("child"), into("child"), Existing.STOP)),
        Tables.DROP_AND_CREATE,
        Commit.TABLE,
        OnError.STOP,
        10));

    assertEquals(Stage.DONE, report.stage(), report.toString());
    assertEquals(
        List.of(
            "execute child drop child, create child",
            "execute parent drop parent, create parent",
            "write parent",
            "write child",
            // Every index first, which a key of another table may refer to.
            "execute parent index parent",
            "execute child index child",
            "execute parent key parent, after parent",
            "execute child key child, after child"),
        calls.stream()
            .filter(c -> c.startsWith("execute") || c.startsWith("write"))
            .toList());
    // The rows it had before went with the table: Stop does not hold where it is created anew.
    assertEquals(List.of(List.of("parent 0")), targetRows.get("parent"));
  }

  @Test
  void aTableThatCannotBeCreatedFailsAndTheRunStopsBeforeAnyRow() {
    rows("x", 3);
    rows("y", 2);
    missing.add("x");
    missing.add("y");
    failing.put("execute y", QueryException.of(QueryException.Failure.OTHER, "type not found"));

    var report = run(transfer(OnError.STOP, Commit.TABLE, 10, "x", "y"));

    assertEquals(Stage.STOPPED, report.stage());
    assertEquals(List.of(State.SKIPPED, State.FAILED), states(report));
    assertEquals(
        "Its table could not be created: type not found", report.tables().get(1).problem());
    assertTrue(calls.stream().noneMatch(c -> c.startsWith("write")), calls.toString());
    assertTrue(calls.contains("rollback"), calls.toString());
  }

  @Test
  void aDefinitionThatCannotBeReadFailsTheTableBeforeAnythingIsWritten() {
    rows("x", 3);
    missing.add("x");
    failing.put("define x", QueryException.of(QueryException.Failure.OTHER, "x is partitioned"));

    var report = run(transfer(OnError.STOP, Commit.TABLE, 10, "x"));

    assertEquals(Stage.STOPPED, report.stage());
    assertEquals(
        "The target has no table x, and its definition could not be read to create it:"
            + " x is partitioned",
        report.tables().getFirst().problem());
    assertTrue(calls.stream().noneMatch(c -> c.startsWith("execute")), calls.toString());
  }

  @Test
  void keysThatFailMakeTheTableFailWithItsRowsKept() {
    rows("x", 3);
    missing.add("x");

    var report = Copier.run(
        transfer(OnError.STOP, Commit.TABLE, 10, "x"),
        source(),
        new FailingKeys(target()),
        told -> {});

    assertEquals(Stage.STOPPED, report.stage(), report.toString());
    var x = report.tables().getFirst();
    assertEquals(State.FAILED, x.state());
    assertEquals(3, x.kept());
    assertTrue(x.problem().startsWith("Its indexes and foreign keys could not all be added:"));
    assertEquals(3, targetRows.get("x").size());
  }

  @Test
  void skippingRowsLeavesOutThoseTheTargetRefusesAndListsThem() {
    rows("x", 25);
    refused.add("x 3");
    refused.add("x 17");
    sourceColumns.put("x", List.of("v"));

    var report = run(transfer(OnError.SKIP_ROW, Commit.TABLE, 10, "x"));

    assertEquals(Stage.DONE, report.stage(), report.toString());
    var x = report.tables().getFirst();
    assertEquals(State.COPIED, x.state());
    assertEquals(23, x.kept());
    assertEquals(2, x.skipped());
    assertEquals(23, targetRows.get("x").size());
    assertEquals(
        List.of(4L, 18L), report.skipped().stream().map(Report.Skipped::row).toList());
    // The server's words, with what follows a word of passwords masked as the log masks it.
    var message = report.skipped().getFirst().message();
    assertTrue(message.startsWith("refused password "), message);
    assertFalse(message.contains("secret"), message);
  }

  @Test
  void rowsRefusedOneAfterAnotherForAReasonNotTheirsFailTheTable() {
    rows("x", 30);
    // Across batches of four.
    IntStream.range(5, 5 + RowRefusals.LIMIT).forEach(i -> refused.add("x " + i));
    refusedKind = "HY000 1205";
    sourceColumns.put("x", List.of("v"));

    var report = run(transfer(OnError.SKIP_ROW, Commit.TABLE, 4, "x"));

    var x = report.tables().getFirst();
    assertEquals(State.FAILED, x.state(), report.toString());
    assertTrue(
        x.problem().startsWith("The target refused 10 rows one after another for the same reason"),
        x.problem());
    assertFalse(x.problem().contains("secret"), x.problem());
    assertTrue(targetRows.getOrDefault("x", List.of()).isEmpty(), targetRows.toString());
  }

  @Test
  void fewerRowsRefusedOneAfterAnotherOrForTheirOwnReasonAreSkipped() {
    rows("x", 30);
    rows("y", 30);
    IntStream.range(5, 4 + RowRefusals.LIMIT).forEach(i -> refused.add("x " + i));
    IntStream.range(5, 25).forEach(i -> refused.add("y " + i));
    refusedKind = "HY000 1205";
    sourceColumns.put("x", List.of("v"));
    sourceColumns.put("y", List.of("v"));

    var report = run(transfer(OnError.SKIP_ROW, Commit.TABLE, 4, "x"));

    assertEquals(State.COPIED, report.tables().getFirst().state(), report.toString());
    assertEquals(RowRefusals.LIMIT - 1L, report.tables().getFirst().skipped());

    // A row's own reason, as a duplicate key, skips any number of them.
    refusedKind = null;
    report = run(transfer(OnError.SKIP_ROW, Commit.TABLE, 4, "y"));

    assertEquals(State.COPIED, report.tables().getFirst().state(), report.toString());
    assertEquals(20, report.tables().getFirst().skipped());
  }

  @Test
  void tablesOfACircleAreEmptiedWithoutChecksOfKeysWhereTheServerCanTurnThemOff() {
    rows("a", 1);
    rows("b", 1);
    targetRows.put("a", new ArrayList<>(List.of(List.of("old"))));
    targetRows.put("b", new ArrayList<>(List.of(List.of("old"))));
    switchesChecks = true;
    keys.add(new ForeignKey("ab", into("a"), List.of("v"), into("b"), List.of("v"), null, null));
    keys.add(new ForeignKey("ba", into("b"), List.of("v"), into("a"), List.of("v"), null, null));
    // A table outside the run whose rows may refer to a's.
    keys.add(new ForeignKey("ca", into("c"), List.of("v"), into("a"), List.of("v"), null, null));
    var both = List.of(
        new Copy(from("a"), into("a"), Existing.EMPTY),
        new Copy(from("b"), into("b"), Existing.EMPTY));

    var report = run(new Transfer(both, Commit.TABLE, OnError.STOP, 10));

    assertEquals(Stage.DONE, report.stage(), report.toString());
    var emptied = calls.stream().filter(c -> c.startsWith("empty")).toList();
    assertEquals(2, emptied.size(), calls.toString());
    assertTrue(
        calls.indexOf("checks off") < calls.indexOf(emptied.getFirst())
            && calls.indexOf(emptied.getLast()) < calls.indexOf("unmatched ca"),
        calls.toString());
    assertEquals(List.of(List.of("a 0")), targetRows.get("a"));
    assertEquals(List.of(List.of("b 0")), targetRows.get("b"));

    // Rows of c that refer to the rows deleted fail the table, as the server would, all kept.
    targetRows.put("a", new ArrayList<>(List.of(List.of("old"))));
    targetRows.put("b", new ArrayList<>(List.of(List.of("old"))));
    unmatched.put("ca", 2L);

    report = run(new Transfer(both, Commit.TABLE, OnError.STOP, 10));

    assertEquals(Stage.STOPPED, report.stage(), report.toString());
    var failed = report.in(State.FAILED).getFirst();
    assertTrue(
        failed
            .problem()
            .startsWith("Its rows could not be deleted: 2 rows of c refer by its"
                + " foreign key ca to rows of a"),
        failed.problem());
    assertEquals(List.of(List.of("old")), targetRows.get("a"));
    assertEquals(List.of(List.of("old")), targetRows.get("b"));
    assertEquals(
        "checks on", calls.stream().filter(c -> c.startsWith("checks")).toList().getLast());
  }

  @Test
  void rowsSkippedAreListedAsAnImportListsThem() {
    rows("x", Inserts.LISTED + 5);
    sourceRows.get("x").forEach(row -> refused.add(row.getFirst()));

    var report = run(transfer(OnError.SKIP_ROW, Commit.BATCH, 500, "x"));

    assertEquals(Inserts.LISTED + 5, report.tables().getFirst().skipped());
    assertEquals(Inserts.LISTED, report.skipped().size());
    assertEquals(Inserts.LISTED + 5L, report.skippedRows());
  }

  // A target whose statements after the rows fail.
  private record FailingKeys(Target target) implements Target {
    @Override
    public void execute(Table table, List<String> statements)
        throws QueryException, CatalogException, InterruptedException {
      if (statements.getFirst().startsWith("index")) {
        throw QueryException.of(QueryException.Failure.OTHER, "duplicate key");
      }
      target.execute(table, statements);
    }

    @Override
    public Provider provider() {
      return target.provider();
    }

    @Override
    public boolean readOnly() {
      return target.readOnly();
    }

    @Override
    public void prepare() throws QueryException, CatalogException, InterruptedException {
      target.prepare();
    }

    @Override
    public String identity() throws QueryException, CatalogException, InterruptedException {
      return target.identity();
    }

    @Override
    public OptionalLong statementLimit()
        throws QueryException, CatalogException, InterruptedException {
      return target.statementLimit();
    }

    @Override
    public Shape shape(Table table) throws QueryException, CatalogException, InterruptedException {
      return target.shape(table);
    }

    @Override
    public List<ForeignKey> foreignKeys(Table table)
        throws QueryException, CatalogException, InterruptedException {
      return target.foreignKeys(table);
    }

    @Override
    public boolean hasRows(Table table)
        throws QueryException, CatalogException, InterruptedException {
      return target.hasRows(table);
    }

    @Override
    public boolean keyChecks(boolean on)
        throws QueryException, CatalogException, InterruptedException {
      return target.keyChecks(on);
    }

    @Override
    public long unmatched(ForeignKey key)
        throws QueryException, CatalogException, InterruptedException {
      return target.unmatched(key);
    }

    @Override
    public Set<String> taken(Table table)
        throws QueryException, CatalogException, InterruptedException {
      return target.taken(table);
    }

    @Override
    public boolean transactional(Table table)
        throws QueryException, CatalogException, InterruptedException {
      return target.transactional(table);
    }

    @Override
    public void begin() throws QueryException, CatalogException, InterruptedException {
      target.begin();
    }

    @Override
    public long empty(Table table) throws QueryException, CatalogException, InterruptedException {
      return target.empty(table);
    }

    @Override
    public long write(Table table, List<String> columns, List<List<Object>> rows)
        throws QueryException, CatalogException, InterruptedException {
      return target.write(table, columns, rows);
    }

    @Override
    public Written writeEach(
        Table table, List<String> columns, List<List<Object>> rows, boolean transactional)
        throws QueryException, CatalogException, InterruptedException {
      return target.writeEach(table, columns, rows, transactional);
    }

    @Override
    public void written(Table table, List<String> columns)
        throws QueryException, CatalogException, InterruptedException {
      target.written(table, columns);
    }

    @Override
    public void commit() throws QueryException, CatalogException, InterruptedException {
      target.commit();
    }

    @Override
    public void rollback() throws QueryException, CatalogException, InterruptedException {
      target.rollback();
    }

    @Override
    public void end() throws QueryException, CatalogException, InterruptedException {
      target.end();
    }
  }

  private Report run(Transfer transfer) {
    return Copier.run(transfer, source(), target(), told -> {});
  }

  private static List<State> states(Report report) {
    return report.tables().stream().map(Report.Entry::state).toList();
  }

  private void rows(String table, int count) {
    sourceRows.put(
        table,
        new ArrayList<>(IntStream.range(0, count)
            .mapToObj(i -> List.<Object>of(table + " " + i))
            .toList()));
  }

  private static Transfer transfer(OnError onError, Commit commit, int batch, String... tables) {
    return new Transfer(
        Arrays.stream(tables)
            .map(name -> new Copy(from(name), into(name), Existing.STOP))
            .toList(),
        commit,
        onError,
        batch);
  }

  private static Table from(String name) {
    return new Table(FROM, name, Table.Kind.TABLE);
  }

  private static Table into(String name) {
    return new Table(INTO, name, Table.Kind.TABLE);
  }

  private static List<Column> columns(Map<String, List<String>> named, Table table) {
    return named.getOrDefault(table.name(), List.of("v")).stream()
        .map(name -> new Column(table, name, "text", true, 0))
        .toList();
  }

  private void fail(String call) throws QueryException {
    var failure = failing.get(call);
    if (failure != null) {
      throw failure;
    }
  }

  private Source source() {
    return new Source() {
      @Override
      public Provider provider() {
        return Provider.POSTGRESQL;
      }

      @Override
      public void prepare() {
        calls.add("prepare source");
      }

      @Override
      public String identity() {
        return sourceIdentity;
      }

      @Override
      public List<Column> columns(Table table) {
        return CopierTest.columns(sourceColumns, table);
      }

      @Override
      public long count(Table table) {
        return sourceRows.get(table.name()).size();
      }

      @Override
      public Definition definition(Table table, Placement placement) throws QueryException {
        calls.add("define " + table.name() + " as " + placement.into().name());
        fail("define " + table.name());
        var into = placement.into().name();
        return new Definition(
            Item.of(table.container(), Item.Kind.TABLE, table.name()),
            List.of("create " + into),
            false,
            List.of("index " + into),
            List.of("key " + into),
            List.of(),
            "drop " + into,
            List.of(),
            List.of("after " + into),
            Set.of(),
            Set.of());
      }

      @Override
      public Reading read(Selection selection) {
        var name = selection.table().name();
        calls.add("read " + name);
        var all = sourceRows.get(name);
        return new Reading() {
          private int at;

          @Override
          public Batch next(int count, long budget) throws QueryException, InterruptedException {
            calls.add("next " + name + " " + count + " " + budget);
            if (holding != null && at > 0) {
              held.countDown();
              holding.await(); // until interrupted
            }
            var rows = new ArrayList<List<Object>>();
            long size = 0;
            while (at < all.size() && rows.size() < count) {
              var bytes = Batch.size(all.get(at));
              if (!rows.isEmpty() && size + bytes > budget) {
                break;
              }
              rows.add(all.get(at++));
              size += bytes;
            }
            calls.add("batch " + name + " " + rows.size());
            return new Batch(rows, at < all.size());
          }

          @Override
          public void close() {
            calls.add("close " + name);
          }
        };
      }
    };
  }

  private Target target() {
    return new Target() {
      private int writes;

      @Override
      public Provider provider() {
        return Provider.POSTGRESQL;
      }

      @Override
      public boolean readOnly() {
        return readOnly;
      }

      @Override
      public void prepare() {
        calls.add("prepare target");
      }

      @Override
      public String identity() {
        return targetIdentity;
      }

      @Override
      public OptionalLong statementLimit() {
        return limit;
      }

      @Override
      public Shape shape(Table table) throws CatalogException {
        if (missing.contains(table.name())) {
          throw CatalogException.of(CatalogException.Failure.NOT_FOUND, table.name());
        }
        return new Shape(CopierTest.columns(targetColumns, table), Set.of());
      }

      @Override
      public List<ForeignKey> foreignKeys(Table table) {
        return keys.stream()
            .filter(k -> k.table().equals(table) || k.referenced().equals(table))
            .toList();
      }

      @Override
      public boolean hasRows(Table table) {
        return !targetRows.getOrDefault(table.name(), List.of()).isEmpty();
      }

      @Override
      public boolean keyChecks(boolean on) throws QueryException {
        if (switchesChecks) {
          calls.add(on ? "checks on" : "checks off");
          fail(on ? "checks on" : "checks off");
        }
        return switchesChecks;
      }

      @Override
      public long unmatched(ForeignKey key) throws QueryException {
        calls.add("unmatched " + key.name());
        fail("unmatched " + key.name());
        return unmatched.getOrDefault(key.name(), 0L);
      }

      @Override
      public Set<String> taken(Table table) {
        return taken;
      }

      @Override
      public boolean transactional(Table table) {

        return transactional;
      }

      @Override
      public void begin() {
        calls.add("begin");
      }

      @Override
      public long empty(Table table) {
        calls.add("empty " + table.name());
        pending.add(new Pending(table.name(), null));
        return 1;
      }

      @Override
      public long write(Table table, List<String> columns, List<List<Object>> rows)
          throws QueryException {
        writes++;
        calls.add("write " + table.name());
        fail("write " + table.name());
        fail("write " + table.name() + " " + writes);
        rows.forEach(row -> pending.add(new Pending(table.name(), row)));
        return rows.size();
      }

      @Override
      public Written writeEach(
          Table table, List<String> columns, List<List<Object>> rows, boolean transactional)
          throws QueryException {
        writes++;
        calls.add("write each " + table.name() + (transactional ? "" : " alone"));
        fail("write " + table.name());
        var left = new ArrayList<Refused>();
        long written = 0;
        for (var i = 0; i < rows.size(); i++) {
          if (refused.contains(rows.get(i).getFirst())) {
            left.add(
                new Refused(i, "refused password 'secret' " + rows.get(i).getFirst(), refusedKind));
          } else {
            pending.add(new Pending(table.name(), rows.get(i)));
            written++;
          }
        }
        return new Written(written, left);
      }

      @Override
      public void execute(Table table, List<String> statements) throws QueryException {
        calls.add("execute " + table.name() + " " + String.join(", ", statements));
        fail("execute " + table.name());
        fail("execute " + table.name() + " " + statements.getFirst());
        for (var statement : statements) {
          if (statement.startsWith("drop ")) {
            targetRows.remove(table.name());
            missing.add(table.name());
          } else if (statement.startsWith("create ")) {
            missing.remove(table.name());
          }
        }
      }

      @Override
      public void written(Table table, List<String> columns) {
        calls.add("written " + table.name());
      }

      @Override
      public void commit() {
        calls.add("commit");
        for (var row : pending) {
          if (row.row() == null) {
            targetRows.put(row.table(), new ArrayList<>());
          } else {
            targetRows.computeIfAbsent(row.table(), t -> new ArrayList<>()).add(row.row());
          }
        }
        pending.clear();
      }

      @Override
      public void rollback() throws QueryException {
        calls.add("rollback");
        fail("rollback");
        pending.clear();
      }

      @Override
      public void end() throws QueryException {
        calls.add("end");
        pending.clear();
        fail("end");
      }
    };
  }
}
