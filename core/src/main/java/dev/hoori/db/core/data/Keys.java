package dev.hoori.db.core.data;

import dev.hoori.db.core.catalog.Column;
import dev.hoori.db.core.catalog.Index;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/** The keys whose values name each row of a table once, as {@link Changes} names a row. */
public final class Keys {

  /** What a primary key is called, as the user is told which key names the rows. */
  public static final String PRIMARY_KEY = "primary key";

  private Keys() {}

  /**
   * The keys whose values name each row once: the primary key, then each unique key of columns that
   * are not null and of every row, not {@link Index#partial}, none of a {@link
   * Column#nondeterministic} collation, whose equality may meet a row the index tells apart, by
   * name; each as the names of its
   * columns in its order, under {@link #PRIMARY_KEY} or the index's name.
   *
   * @param columns the table's columns, as the catalog reads them, which give the primary key
   * @param indexes the table's indexes, as the catalog reads them
   */
  public static Map<String, List<String>> of(List<Column> columns, List<Index> indexes) {
    var keys = new LinkedHashMap<String, List<String>>();
    var primary = columns.stream()
        .filter(column -> column.keyPosition() > 0)
        .sorted(Comparator.comparingInt(Column::keyPosition))
        .map(Column::name)
        .toList();
    if (!primary.isEmpty()) {
      keys.put(PRIMARY_KEY, primary);
    }
    var sorted = new TreeMap<String, List<String>>();
    for (var index : indexes) {
      boolean whole = !index.columns().isEmpty()
          && index.columns().stream()
              .allMatch(name -> columns.stream()
                  .anyMatch(column -> column.name().equals(name)
                      && !column.nullable()
                      && !column.nondeterministic()));
      if (index.unique() && !index.primary() && !index.partial() && whole) {
        sorted.put(index.name(), index.columns());
      }
    }
    keys.putAll(sorted);
    return keys;
  }

  /** The columns with the key's, by name, as their primary key in its order, and no other. */
  public static List<Column> keyed(List<Column> columns, List<String> key) {
    var keyed = new ArrayList<Column>(columns.size());
    for (var column : columns) {
      int position = key.indexOf(column.name()) + 1;
      keyed.add(new Column(
          column.table(),
          column.name(),
          column.type(),
          column.nullable(),
          position,
          column.defaultValue(),
          column.nondeterministic()));
    }
    return keyed;
  }

  /**
   * The columns as {@link Changes} names the table's rows by them: as they are where they have a
   * primary key; else with the first other key {@link #of} finds as their primary key; else, where
   * the table has no primary key at all, as they are, none of them in a key, so that a row is named
   * by all its values. Empty where its rows cannot be named so: it has no columns, or a primary key
   * of none of them, as where privileges hide its columns.
   */
  public static Optional<List<Column>> naming(List<Column> columns, List<Index> indexes) {
    if (Changes.keyed(columns)) {
      return Optional.of(List.copyOf(columns));
    }
    var keys = of(columns, indexes);
    if (!keys.isEmpty()) {
      return Optional.of(keyed(columns, keys.values().iterator().next()));
    }
    if (columns.isEmpty() || indexes.stream().anyMatch(Index::primary)) {
      return Optional.empty();
    }
    return Optional.of(List.copyOf(columns));
  }
}
