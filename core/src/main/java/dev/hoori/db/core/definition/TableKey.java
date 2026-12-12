package dev.hoori.db.core.definition;

import dev.hoori.db.core.catalog.ForeignKey.Rule;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.data.Rows;
import dev.hoori.db.core.definition.TableChange.Edit;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/** An index or constraint to create, using the column names after the proposed changes. */
public record TableKey(Kind kind, String name, List<String> columns, Reference reference) {
  public enum Kind {
    INDEX,
    UNIQUE,
    FOREIGN
  }

  /** Referenced columns pair with the local columns in order. */
  public record Reference(Table table, List<String> columns, Rule update, Rule delete) {
    public Reference {
      columns = List.copyOf(columns);
    }
  }

  public TableKey {
    columns = List.copyOf(columns);
    if (name.isBlank() || name.indexOf('\0') >= 0) {
      throw new IllegalArgumentException("Enter a name for each index and key.");
    }
    checkColumns(columns);
    if (kind == Kind.FOREIGN && reference == null) {
      throw new IllegalArgumentException("Choose the referenced table for “" + name + "”.");
    }
    if (reference != null) {
      checkColumns(reference.columns());
      if (kind != Kind.FOREIGN
          || columns.size() != reference.columns().size()
          || reference.table().kind() != Table.Kind.TABLE
          || reference.update() == null
          || reference.delete() == null) {
        throw new IllegalArgumentException("Check the foreign key mapping for “" + name + "”.");
      }
    }
  }

  private static void checkColumns(List<String> columns) {
    if (columns.isEmpty()
        || columns.stream().anyMatch(c -> c.isBlank() || c.indexOf('\0') >= 0)
        || columns.size() != new HashSet<>(columns).size()) {
      throw new IllegalArgumentException("Choose a different column for each position in the key.");
    }
  }

  static void check(
      TableDefinition before, List<TableKey> keys, Set<String> columns, Map<String, Edit> added) {
    var dialect = before.provider().dialect().tables();
    var names = new HashSet<String>();
    before.indexes().forEach(i -> names.add(dialect.key(i.name())));
    before.foreignKeys().forEach(k -> names.add(dialect.key(k.name())));
    for (var key : keys) {
      if (!names.add(dialect.key(key.name()))) {
        throw new IllegalArgumentException(
            "The index or key name “" + key.name() + "” is already in use.");
      }
      if (!columns.containsAll(key.columns())) {
        throw new IllegalArgumentException("Choose existing columns for “" + key.name() + "”.");
      }
      if (key.reference() != null) key.checkReference(before, columns, added);
    }
  }

  private void checkReference(
      TableDefinition before, Set<String> available, Map<String, Edit> added) {
    var target = reference.table();
    var dialect = before.provider().dialect().tables();
    if (!target.container().database().equals(before.table().container().database())
        || target.equals(before.table()) && !available.containsAll(reference.columns())) {
      throw new IllegalArgumentException("Check the referenced columns for “" + name + "”.");
    }
    if (dialect == TableDialect.MYSQL_FAMILY
        && (reference.delete() == Rule.SET_DEFAULT || reference.update() == Rule.SET_DEFAULT)) {
      throw new IllegalArgumentException("SET DEFAULT is unavailable here.");
    }
    if (dialect == TableDialect.FILE) {
      var column = added.get(columns.getFirst());
      if (columns.size() != 1
          || column == null
          || !column.nullable()
          || !(column.defaultSql().isEmpty() || column.defaultSql().equalsIgnoreCase("NULL"))) {
        throw new IllegalArgumentException(
            "SQLite needs one new nullable column with no non-NULL default for a foreign key.");
      }
    }
  }

  private static String list(Provider provider, List<String> names) {
    return names.stream().map(provider::quote).collect(Collectors.joining(", ", "(", ")"));
  }

  private String constraint(Provider provider) {
    return "CONSTRAINT " + provider.quote(name) + " ";
  }

  private String references(Provider provider) {
    var target = provider.dialect().tables() == TableDialect.FILE
        ? provider.quote(reference.table().name())
        : Rows.qualified(provider, reference.table());
    return "REFERENCES " + target + " " + list(provider, reference.columns()) + " ON UPDATE "
        + rule(reference.update()) + " ON DELETE " + rule(reference.delete());
  }

  private static String rule(Rule rule) {
    return rule.name().replace('_', ' ');
  }

  /** SQLite can put a foreign key only on the new column itself. */
  String inline(Provider provider) {
    return " " + constraint(provider) + references(provider);
  }

  String action(Provider provider) {
    var local = list(provider, columns);
    return switch (kind) {
      case INDEX -> "ADD INDEX " + provider.quote(name) + " " + local;
      case UNIQUE -> "ADD " + constraint(provider) + "UNIQUE " + local;
      case FOREIGN ->
        "ADD " + constraint(provider) + "FOREIGN KEY " + local + "\n    " + references(provider);
    };
  }

  String createIndex(Provider provider, Table table) {
    var file = provider.dialect().tables() == TableDialect.FILE;
    var index = file ? Rows.qualified(provider, table.container(), name) : provider.quote(name);
    var target = file ? provider.quote(table.name()) : Rows.qualified(provider, table);
    return (kind == Kind.UNIQUE ? "CREATE UNIQUE INDEX " : "CREATE INDEX ") + index + "\n  ON "
        + target + " " + list(provider, columns);
  }
}
