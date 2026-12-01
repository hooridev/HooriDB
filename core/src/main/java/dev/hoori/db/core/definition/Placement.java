package dev.hoori.db.core.definition;

import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Where a copy of a table goes, on a server of the same provider: the table it becomes, and the
 * names that the tables of the source's schema or database copied with it take in the target, by
 * their names in the source, which its foreign keys refer to there. A table it refers to in its
 * own schema or database that is not among them is referred to by its own name in the target's; a
 * table of another schema or database stays as it is.
 *
 * @param into the table of the copy: its schema, or database where the provider has none, and name
 * @param names of the other tables copied, the name each takes in the target, by its name in the
 *     source
 * @param taken the names that other objects of the target hold where the copy's constraints and
 *     indexes would take theirs, as {@link dev.hoori.db.core.dialect.TransferDialect#taken} reads
 *     them: a constraint or index of the copy that has one of them goes without its name, which the
 *     server then gives it
 */
public record Placement(Item into, Map<String, String> names, Set<String> taken) {

  public Placement {
    Objects.requireNonNull(into, "into");
    names = Map.copyOf(names);
    taken = Set.copyOf(taken);
  }

  /** A placement where no name is taken. */
  public Placement(Item into, Map<String, String> names) {
    this(into, names, Set.of());
  }

  /** The name in the target of the table of the source's schema or database of the name. */
  public String name(String table) {
    return names.getOrDefault(table, table);
  }

  /** Whether another object of the target holds the name, as a constraint or index has it. */
  public boolean taken(String name) {
    return taken.contains(name);
  }
}
