package dev.hoori.db.core.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.hoori.db.core.catalog.Column;
import dev.hoori.db.core.catalog.Database;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.data.Field;
import dev.hoori.db.core.data.Kind;
import dev.hoori.db.core.execution.Result;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The merge of two tables' rows by their key, as their cursors give them in portions. */
class MergeTest {

  private static final Database SHOP = new Database("shop", false);
  private static final Table SOURCE = new Table(SHOP, "a", Table.Kind.TABLE);
  private static final Table TARGET = new Table(SHOP, "b", Table.Kind.TABLE);
  private static final List<Field> FIELDS =
      List.of(new Field("id", "int", Kind.INTEGER), new Field("v", "numeric", Kind.DECIMAL));

  @Test
  void tellsEachDifferenceInTheKeysOrderAndCountsTheRest() throws Exception {
    var merge = merge(
        cursor(2, List.of(row(1L, "1.0"), row(2L, "2"), row(4L, "4"), row(5L, "5"))),
        cursor(3, List.of(row(2L, "2.00"), row(3L, "3"), row(4L, "40"), row(6L, null))));
    var differences = new ArrayList<Difference>();
    for (var d = merge.next(); d != null; d = merge.next()) {
      differences.add(d);
    }
    assertEquals(
        List.of(
            new Difference.OnlyInSource(row(1L, "1.0")),
            new Difference.OnlyInTarget(row(3L, "3")),
            new Difference.Different(row(4L, "4"), row(4L, "40"), List.of(new Pairing.Pair(1, 1))),
            new Difference.OnlyInSource(row(5L, "5")),
            new Difference.OnlyInTarget(row(6L, null))),
        differences);
    assertEquals(new Tally(2, 2, 1, 1, 4, 4), merge.tally());
    assertEquals(3, merge.tally().taken(new Choice(true, true, false)));
    assertEquals(5, merge.tally().differences());
  }

  @Test
  void emptyTablesHaveNothingToTell() throws Exception {
    var merge = merge(cursor(5, List.of()), cursor(5, List.of(row(1L, "1"))));
    assertEquals(new Difference.OnlyInTarget(row(1L, "1")), merge.next());
    assertEquals(null, merge.next());
    assertEquals(new Tally(0, 1, 0, 0, 0, 1), merge.tally());
  }

  // A server that orders a key otherwise would have rows paired that are not each other's.
  @Test
  void aKeyOutOfOrderEndsTheMerge() throws Exception {
    var merge =
        merge(cursor(5, List.of(row(1L, "1"), row(3L, "3"), row(2L, "2"))), cursor(5, List.of()));
    merge.next();
    merge.next();
    var failure = assertThrows(CompareException.class, merge::next);
    assertEquals(
        "The rows of the source did not come in the order of the key at row 3, as its server"
            + " orders a value of the key in another way, so the rows cannot be paired.",
        failure.getMessage());
  }

  // A key that is not unique, as a partial index's, would pair a row twice.
  @Test
  void aKeyThatComesTwiceEndsTheMergeAsNotUnique() throws Exception {
    var twice =
        merge(cursor(5, List.of()), cursor(1, List.of(row(1L, "1"), row(2L, "2"), row(2L, "3"))));
    twice.next();
    twice.next();
    assertEquals(
        "The key (id) is not unique in the target: rows 2 and 3 have the same values of it, so"
            + " the rows cannot be paired.",
        assertThrows(CompareException.class, twice::next).getMessage());
    // Numbers of another type and scale are the same key.
    var equal = merge(
        cursor(5, List.of(row(1L, "1"), Arrays.asList(new BigDecimal("1.00"), null))),
        cursor(5, List.of()));
    equal.next();
    assertEquals(
        "The key (id) is not unique in the source: rows 1 and 2 have the same values of it, so"
            + " the rows cannot be paired.",
        assertThrows(CompareException.class, equal::next).getMessage());
  }

  @Test
  void aChangeOfTheFirstKeyColumnStillKeepsTheSecondForTheNextPortion() throws Exception {
    var columns = List.of(
        new Column(SOURCE, "id", "int", false, 1), new Column(SOURCE, "v", "numeric", false, 2));
    var found = Pairing.of(SOURCE, columns, List.of(), SOURCE, columns, List.of());
    var rows = List.of(row(1L, "9"), row(2L, "1"), row(2L, "2"), row(3L, "1"), row(3L, "1.00"));
    var merge = Merge.of(((Pairing.Paired) found).pairing(), cursor(2, rows), cursor(3, rows));
    assertEquals(
        "The key (id, v) is not unique in the source: rows 4 and 5 have the same values of it, so"
            + " the rows cannot be paired.",
        assertThrows(CompareException.class, merge::next).getMessage());
  }

  @Test
  void aRowPairedByItsKeyTellsAllChangedCellsInSourceOrder() throws Exception {
    var columns = List.of(
        new Column(SOURCE, "id", "int", false, 1),
        new Column(SOURCE, "v", "numeric", true, 0),
        new Column(SOURCE, "name", "text", true, 0));
    var found = Pairing.of(SOURCE, columns, List.of(), SOURCE, columns.reversed(), List.of());
    var fields = List.of(FIELDS.getFirst(), FIELDS.getLast(), new Field("name", "text", Kind.TEXT));
    var mine = Arrays.<Object>asList(1L, null, "one");
    var theirs = Arrays.<Object>asList(null, BigDecimal.ONE, 1L);
    var merge = Merge.of(
        ((Pairing.Paired) found).pairing(),
        cursor(fields, 1, List.of(mine)),
        cursor(fields.reversed(), 1, List.of(theirs)));
    assertEquals(
        new Difference.Different(
            mine, theirs, List.of(new Pairing.Pair(1, 1), new Pairing.Pair(2, 0))),
        merge.next());
    assertEquals(null, merge.next());
  }

  private static Merge merge(Cursor source, Cursor target) throws Exception {
    var pairing = Pairing.of(
        SOURCE,
        List.of(
            new Column(SOURCE, "id", "int", false, 1), new Column(SOURCE, "v", "numeric", true, 0)),
        List.of(),
        TARGET,
        List.of(
            new Column(TARGET, "id", "int", false, 1), new Column(TARGET, "v", "numeric", true, 0)),
        List.of());
    return Merge.of(((Pairing.Paired) pairing).pairing(), source, target);
  }

  // The rows, at most so many a portion.
  private static Cursor cursor(int portion, List<List<Object>> all) {
    return cursor(FIELDS, portion, all);
  }

  private static Cursor cursor(List<Field> fields, int portion, List<List<Object>> all) {
    return new Cursor() {
      private int at;

      @Override
      public Result.Rows next() {
        var next = all.subList(at, Math.min(all.size(), at + portion));
        at += next.size();
        return new Result.Rows(fields, at - next.size(), next);
      }
    };
  }

  // A row of an id and a decimal written as text, or NULL.
  private static List<Object> row(long id, String value) {
    return Arrays.asList(id, value == null ? null : new BigDecimal(value));
  }
}
