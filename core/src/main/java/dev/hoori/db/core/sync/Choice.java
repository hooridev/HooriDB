package dev.hoori.db.core.sync;

import dev.hoori.db.core.data.KeyedRead;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.NavigableSet;
import java.util.TreeSet;

/**
 * What of the differences is made equal in the target: each sort of difference as a whole, and
 * single rows by their key taken out of their sort's choice or into it.
 *
 * <p>A row's choice holds for a difference of the sort it was made for alone: where the row
 * differs in another way when the tables are read again, as a row that is gone from the source
 * since, its sort's choice holds for it.
 *
 * @param insert whether a row only in the source is inserted into the target
 * @param update whether a row of the target that differs takes the source's values
 * @param delete whether a row only in the target is deleted
 * @param flipped the rows, by their sort and key, for which the opposite of their sort's choice
 *     holds
 */
public record Choice(boolean insert, boolean update, boolean delete, NavigableSet<Row> flipped) {

  // The order of rows, before the choices below that make sets of them.
  private static final Comparator<Row> ORDER = Comparator.comparing(Row::sort)
      .thenComparing(Row::key, (a, b) -> {
        for (int i = 0; i < Math.min(a.size(), b.size()); i++) {
          int by = KeyedRead.compare(a.get(i), b.get(i));
          if (by != 0) {
            return by;
          }
        }
        return Integer.compare(a.size(), b.size());
      });

  /** Every difference: the target's rows become the source's. */
  public static final Choice ALL = new Choice(true, true, true);

  /** No difference. */
  public static final Choice NONE = new Choice(false, false, false);

  /** The sorts of difference, as the change that makes each equal. */
  public enum Sort {
    INSERT,
    UPDATE,
    DELETE;

    /** The sort of the difference. */
    public static Sort of(Difference difference) {
      return switch (difference) {
        case Difference.OnlyInSource _ -> INSERT;
        case Difference.Different _ -> UPDATE;
        case Difference.OnlyInTarget _ -> DELETE;
      };
    }
  }

  /**
   * A row by the sort of its difference and the values of its key, as {@link Pairing#key} gives
   * them; two are the same row where their keys' values are equal as {@link KeyedRead#compare}
   * orders them.
   */
  public record Row(Sort sort, List<Object> key) {

    public Row {
      key = Collections.unmodifiableList(new ArrayList<>(key));
    }
  }

  public Choice {
    var copy = new TreeSet<>(ORDER);
    copy.addAll(flipped);
    flipped = Collections.unmodifiableNavigableSet(copy);
  }

  /** The choice of each sort as a whole, without single rows. */
  public Choice(boolean insert, boolean update, boolean delete) {
    this(insert, update, delete, new TreeSet<>(ORDER));
  }

  /** Whether the sort is chosen as a whole, but for the rows flipped. */
  public boolean of(Sort sort) {
    return switch (sort) {
      case INSERT -> insert;
      case UPDATE -> update;
      case DELETE -> delete;
    };
  }

  /**
   * With the sort chosen or not as a whole: the rows of that sort flipped before are no longer.
   */
  public Choice with(Sort sort, boolean chosen) {
    var rows = new TreeSet<>(ORDER);
    flipped.stream().filter(row -> row.sort() != sort).forEach(rows::add);
    return new Choice(
        sort == Sort.INSERT ? chosen : insert,
        sort == Sort.UPDATE ? chosen : update,
        sort == Sort.DELETE ? chosen : delete,
        rows);
  }

  /** With the row's choice the opposite of what it is. */
  public Choice flip(Row row) {
    var rows = new TreeSet<>(flipped);
    if (!rows.remove(row)) {
      rows.add(row);
    }
    return new Choice(insert, update, delete, rows);
  }

  /** Whether it takes the row, a difference of the sort with the key. */
  public boolean takes(Row row) {
    return of(row.sort()) != flipped.contains(row);
  }

  /** Whether it may take a difference of the sort: as a whole, or a row of it. */
  public boolean mayTake(Sort sort) {
    return of(sort) || flipped.stream().anyMatch(row -> row.sort() == sort);
  }

  /** Whether it may take any difference at all. */
  public boolean any() {
    return insert || update || delete || !flipped.isEmpty();
  }

  /**
   * How many rows of the sort it takes of the given number of that sort, where the rows flipped
   * are among them.
   */
  public long taken(Sort sort, long found) {
    long flips = flipped.stream().filter(row -> row.sort() == sort).count();
    return Math.clamp(of(sort) ? found - flips : flips, 0, found);
  }
}
