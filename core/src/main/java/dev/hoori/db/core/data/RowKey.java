package dev.hoori.db.core.data;

import dev.hoori.db.core.catalog.Column;
import java.time.OffsetDateTime;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.stream.IntStream;

/** Identifies rows by key columns in key order, or by every column when no key is available. */
public final class RowKey {
  private final int width;
  private final boolean keyed;
  private final List<Integer> positions;

  public RowKey(List<Column> columns) {
    width = columns.size();
    var key = IntStream.range(0, width)
        .filter(i -> columns.get(i).keyPosition() > 0)
        .boxed()
        .sorted(Comparator.comparingInt(i -> columns.get(i).keyPosition()))
        .toList();
    keyed = !key.isEmpty();
    positions = keyed ? key : IntStream.range(0, width).boxed().toList();
  }

  public boolean keyed() {
    return keyed;
  }

  /** Zero-based table column positions in key order. */
  public List<Integer> positions() {
    return positions;
  }

  /** All identifying values must be present and whole. Only a keyless table permits NULL here. */
  public boolean names(List<Object> row) {
    for (int position : positions) {
      if (position >= row.size()) {
        return false;
      }
      var value = row.get(position);
      if (value == null && keyed || !Field.whole(value)) {
        return false;
      }
    }
    return !positions.isEmpty();
  }

  void require(List<Object> row) {
    if (row.size() != width) {
      throw new IllegalArgumentException(
          "A row of " + row.size() + " values for " + width + " columns");
    }
    if (!names(row)) {
      throw new IllegalArgumentException("A key that cannot name its row");
    }
  }

  /** Key values suitable for comparison across sessions, including moments with different offsets. */
  public List<Object> values(List<Object> row) {
    return positions.stream().map(row::get).map(RowKey::instant).toList();
  }

  /** Compares the same identifying values as {@link #values} without allocating two lists. */
  public boolean matches(List<Object> first, List<Object> second) {
    for (int position : positions) {
      if (!Objects.equals(instant(first.get(position)), instant(second.get(position)))) {
        return false;
      }
    }
    return true;
  }

  static Object instant(Object value) {
    return value instanceof OffsetDateTime moment ? moment.toInstant() : value;
  }
}
