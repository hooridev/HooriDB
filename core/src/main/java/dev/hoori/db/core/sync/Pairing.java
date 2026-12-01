package dev.hoori.db.core.sync;

import dev.hoori.db.core.catalog.Column;
import dev.hoori.db.core.catalog.Index;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.data.Change;
import dev.hoori.db.core.data.Changes;
import dev.hoori.db.core.data.Field;
import dev.hoori.db.core.data.KeyedRead;
import dev.hoori.db.core.data.Kind;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.stream.IntStream;

/**
 * How the rows of two tables are compared: their columns matched by name, and the key, of columns
 * both have, whose values pair a row of the source with the row of the target. The key is the
 * source's primary key, or else one of its unique keys, whose columns are all {@code NOT NULL} and
 * which holds for every row, not {@link Index#partial}, that the target has too, as its primary key
 * or such a unique key of the same columns, and none of whose columns the target computes
 * ({@link Generated#computed}), as a new row could not give it their values.
 *
 * <p>Once their reads say what kinds the columns' values are, {@link #read} leaves out the matched
 * columns whose kinds the two read differently, as a number and a text, or whose target cannot
 * hold the source's values, as integers the decimals of the source; these are then neither
 * compared nor written. Numbers compare by their value, and texts of {@link Kind#TEXT}, {@link
 * Kind#JSON} and {@link Kind#OTHER} by their text.
 *
 * @param sourceColumns all the source's columns, in their order
 * @param targetColumns all the target's columns, in their order
 * @param columns the columns compared: of the same name in both, the key's among them, in the
 *     source's order
 * @param key the key's columns, in its order
 * @param keyName what the key is, as the user is told: {@code primary key}, or a unique key's name
 * @param unlike the names of the columns left out of {@code columns} as their kinds differ, or the
 *     target's cannot hold the source's values
 * @param generated the names of the columns left out of {@code columns} as the target's server
 *     makes their values itself, {@link Generated}, which it would not take: a column it computes
 *     and an identity it always generates but for one of the key, which is compared and written
 * @param overriding whether a new row's {@code INSERT} overrides an identity of the key that the
 *     target's server always generates, so that the row keeps the source's key
 */
public record Pairing(
    Table source,
    List<Column> sourceColumns,
    Table target,
    List<Column> targetColumns,
    List<Pair> columns,
    List<Pair> key,
    String keyName,
    List<String> unlike,
    List<String> generated,
    boolean overriding) {

  /** What a primary key is called, as the user is told which key pairs the rows. */
  public static final String PRIMARY_KEY = "primary key";

  /** A column of the source and the column of the target it is compared with, by index. */
  public record Pair(int source, int target) {}

  public Pairing {
    sourceColumns = List.copyOf(sourceColumns);
    targetColumns = List.copyOf(targetColumns);
    columns = List.copyOf(columns);
    key = List.copyOf(key);
    unlike = List.copyOf(unlike);
    generated = List.copyOf(generated);
  }

  /** What pairing two tables found: how to compare them, or why they cannot be. */
  public sealed interface Found {}

  /** They can be compared so. */
  public record Paired(Pairing pairing) implements Found {}

  /** They cannot be compared, for the reason, in words for the user. */
  public record Unpaired(String why) implements Found {}

  /**
   * How the rows of the tables are compared, or why they cannot be: they share no key whose values
   * name each row once. Tables of the same name may be of two servers, which a table does not tell,
   * so whoever chooses them sees to it that they are not the same one.
   *
   * @param sourceIndexes the source's indexes, as the catalog reads them
   * @param targetIndexes the target's indexes
   */
  public static Found of(
      Table source,
      List<Column> sourceColumns,
      List<Index> sourceIndexes,
      Table target,
      List<Column> targetColumns,
      List<Index> targetIndexes) {
    return of(
        source, sourceColumns, sourceIndexes, target, targetColumns, targetIndexes, Generated.NONE);
  }

  /**
   * As {@link #of(Table, List, List, Table, List, List)}, where the target's server makes the
   * values of some of its columns itself, which are then not written, and not compared but for
   * those of the key.
   *
   * @param targetGenerated the target's columns that its server makes the values of
   */
  public static Found of(
      Table source,
      List<Column> sourceColumns,
      List<Index> sourceIndexes,
      Table target,
      List<Column> targetColumns,
      List<Index> targetIndexes,
      Generated targetGenerated) {
    var targets = new LinkedHashMap<String, Integer>();
    for (int i = 0; i < targetColumns.size(); i++) {
      targets.put(targetColumns.get(i).name(), i);
    }
    // A key of the target of the same columns, in any order, names each row as the source's does.
    var theirs = keys(targetColumns, targetIndexes);
    for (var mine : keys(sourceColumns, sourceIndexes).entrySet()) {
      var names = mine.getValue();
      var shared = theirs.values().stream()
          .anyMatch(other -> other.size() == names.size() && other.containsAll(names));
      // A new row could not give the target the key's value of a column it computes.
      if (shared && names.stream().noneMatch(targetGenerated.computed()::contains)) {
        var key = names.stream()
            .map(name -> new Pair(indexOf(sourceColumns, name), targets.get(name)))
            .toList();
        return paired(
            source, sourceColumns, target, targetColumns, targets, key, mine, targetGenerated);
      }
    }
    return new Unpaired(source.name() + " and " + target.name() + " share no primary key or"
        + " unique key of columns that are not null, by the columns' names, so their rows cannot"
        + " be paired.");
  }

  // The tables paired by the key, with the columns of the same names but those the target
  // makes the values of, which are only named.
  private static Paired paired(
      Table source,
      List<Column> sourceColumns,
      Table target,
      List<Column> targetColumns,
      Map<String, Integer> targets,
      List<Pair> key,
      Map.Entry<String, List<String>> mine,
      Generated targetGenerated) {
    var columns = new ArrayList<Pair>();
    var generated = new ArrayList<String>();
    for (int i = 0; i < sourceColumns.size(); i++) {
      var name = sourceColumns.get(i).name();
      var at = targets.get(name);
      if (at == null) {
        continue;
      }
      var pair = new Pair(i, at);
      if (targetGenerated.of(name) && !key.contains(pair)) {
        generated.add(name);
      } else {
        columns.add(pair);
      }
    }
    boolean overriding =
        mine.getValue().stream().anyMatch(name -> targetGenerated.identities().contains(name));
    return new Paired(new Pairing(
        source,
        sourceColumns,
        target,
        targetColumns,
        columns,
        key,
        mine.getKey(),
        List.of(),
        generated,
        overriding));
  }

  // The keys whose values name each row once: the primary key, then each unique key of columns
  // that are not null and of every row, not partial, by name; each as the names of its columns in
  // its order.
  private static Map<String, List<String>> keys(List<Column> columns, List<Index> indexes) {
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
                  .anyMatch(column -> column.name().equals(name) && !column.nullable()));
      if (index.unique() && !index.primary() && !index.partial() && whole) {
        sorted.put(index.name(), index.columns());
      }
    }
    keys.putAll(sorted);
    return keys;
  }

  private static int indexOf(List<Column> columns, String name) {
    return IntStream.range(0, columns.size())
        .filter(i -> columns.get(i).name().equals(name))
        .findFirst()
        .orElseThrow();
  }

  /** The indexes of the key's columns among the source's, in the key's order. */
  public List<Integer> sourceKey() {
    return key.stream().map(Pair::source).toList();
  }

  /** The indexes of the key's columns among the target's, in the key's order. */
  public List<Integer> targetKey() {
    return key.stream().map(Pair::target).toList();
  }

  /** The names of the source's columns that the target does not have, which are not compared. */
  public List<String> onlyInSource() {
    var matched = columns.stream().map(Pair::source).toList();
    return IntStream.range(0, sourceColumns.size())
        .filter(i -> !matched.contains(i)
            && !unlike.contains(sourceColumns.get(i).name())
            && !generated.contains(sourceColumns.get(i).name()))
        .mapToObj(i -> sourceColumns.get(i).name())
        .toList();
  }

  /**
   * The names of the target's columns that the source does not have: an update leaves them as they
   * are, and a new row takes their defaults.
   */
  public List<String> onlyInTarget() {
    var matched = columns.stream().map(Pair::target).toList();
    return IntStream.range(0, targetColumns.size())
        .filter(i -> !matched.contains(i)
            && !unlike.contains(targetColumns.get(i).name())
            && !generated.contains(targetColumns.get(i).name()))
        .mapToObj(i -> targetColumns.get(i).name())
        .toList();
  }

  /**
   * As the reads of both tables say their columns' kinds, in the columns' order: the columns of
   * kinds that compare differently, or whose target cannot hold the source's values, are left out.
   *
   * @throws CompareException if a column of the key is of such kinds, or the reads have other
   *     columns than the tables had
   */
  public Pairing read(List<Field> source, List<Field> target) throws CompareException {
    if (source.size() != sourceColumns.size() || target.size() != targetColumns.size()) {
      throw new CompareException(
          "The columns of the tables changed since they were read: compare them again.");
    }
    var compared = new ArrayList<Pair>();
    var left = new ArrayList<>(unlike);
    for (var pair : columns) {
      var mine = source.get(pair.source()).kind();
      var theirs = target.get(pair.target()).kind();
      if (holds(theirs, mine)) {
        compared.add(pair);
      } else if (key.contains(pair)) {
        var name = sourceColumns.get(pair.source()).name();
        throw new CompareException(
            numeric(mine) && numeric(theirs)
                ? "Column " + name + " of the key holds decimals in the source, which the integers"
                    + " of the target cannot hold, so the rows cannot be paired."
                : "Column " + name + " of the key holds " + what(mine) + " in the source and "
                    + what(theirs) + " in the target, which sort apart, so the rows cannot be"
                    + " paired.");
      } else {
        left.add(sourceColumns.get(pair.source()).name());
      }
    }
    return new Pairing(
        this.source,
        sourceColumns,
        this.target,
        targetColumns,
        compared,
        key,
        keyName,
        left,
        generated,
        overriding);
  }

  // Whether a column of the target's kind holds the values of the source's, which compare and sort
  // alike there: integers in decimals, but not decimals in integers, which would round them, so
  // that the rows differ again after each apply.
  private static boolean holds(Kind target, Kind source) {
    return target == source
        || source == Kind.INTEGER && target == Kind.DECIMAL
        || KeyedRead.textual(target) && KeyedRead.textual(source);
  }

  private static boolean numeric(Kind kind) {
    return kind == Kind.INTEGER || kind == Kind.DECIMAL;
  }

  private static String what(Kind kind) {
    return switch (kind) {
      case TEXT, JSON, OTHER -> "text";
      case INTEGER, DECIMAL -> "numbers";
      case BOOLEAN -> "booleans";
      case DATE -> "dates";
      case TIME -> "times";
      case DATE_TIME -> "dates and times";
      case DATE_TIME_ZONED -> "moments";
      case BINARY -> "binary data";
    };
  }

  /**
   * The target's columns with the key's as its primary key, as {@link Changes} names a row by it:
   * a unique key that pairs the rows names the target's row as well as its primary key does.
   */
  public List<Column> keyedTarget() {
    var keyed = new ArrayList<Column>(targetColumns.size());
    for (int i = 0; i < targetColumns.size(); i++) {
      var column = targetColumns.get(i);
      int position = targetKey().indexOf(i) + 1;
      keyed.add(
          new Column(column.table(), column.name(), column.type(), column.nullable(), position));
    }
    return keyed;
  }

  /**
   * The change of the target that the choice takes for the difference, which makes the row equal
   * to the source's in the compared columns: a new row with the source's values, an update of the
   * cells that differ, or the row's deletion; empty where the choice does not take it.
   */
  public Optional<Change> change(Difference difference, Choice choice) {
    if (!choice.takes(row(difference))) {
      return Optional.empty();
    }
    return Optional.of(
        switch (difference) {
          case Difference.OnlyInSource(var row) -> {
            var values = new TreeMap<Integer, Object>();
            columns.forEach(pair -> values.put(pair.target(), row.get(pair.source())));
            yield new Change.Insert(values);
          }
          case Difference.OnlyInTarget(var row) -> new Change.Delete(row);
          case Difference.Different(var mine, var theirs, var cells) -> {
            var values = new TreeMap<Integer, Object>();
            cells.forEach(pair -> values.put(pair.target(), mine.get(pair.source())));
            yield new Change.Update(theirs, values);
          }
        });
  }

  /**
   * The changes of the target, in their order, as {@link Changes} writes them: a new row's {@code
   * INSERT} overriding an identity of the key where the target's server always generates it.
   */
  public Changes changes(List<Change> changes) {
    return new Changes(target, keyedTarget(), changes, overriding);
  }

  /**
   * The values of the key of the difference's rows, in the key's order: of the source's row where
   * it has one, else of the target's; a key's values of both compare as equal.
   */
  public List<Object> key(Difference difference) {
    return switch (difference) {
      case Difference.OnlyInSource(var row) -> values(row, sourceKey());
      case Difference.OnlyInTarget(var row) -> values(row, targetKey());
      case Difference.Different different -> values(different.source(), sourceKey());
    };
  }

  /** The difference as a row that a {@link Choice} takes or not: its sort and its key. */
  public Choice.Row row(Difference difference) {
    return new Choice.Row(Choice.Sort.of(difference), key(difference));
  }

  private static List<Object> values(List<Object> row, List<Integer> at) {
    var values = new ArrayList<>(at.size());
    at.forEach(i -> values.add(row.get(i)));
    return values;
  }
}
