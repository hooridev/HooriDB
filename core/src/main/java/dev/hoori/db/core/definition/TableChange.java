package dev.hoori.db.core.definition;

import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.data.Rows;
import dev.hoori.db.core.definition.TableDefinition.Field;
import dev.hoori.db.core.execution.Status;
import dev.hoori.db.core.execution.Transaction;
import dev.hoori.db.core.log.Purpose;
import dev.hoori.db.core.query.QueryException;
import dev.hoori.db.core.sql.Clauses;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** A validated, immutable preview. Applying it never generates new SQL from the current form. */
public final class TableChange {
  private static final String ALTER_COLUMN = "ALTER COLUMN ";
  private final TableDefinition before;
  private final List<String> statements;
  private final List<Edit> changes;
  private final List<TableKey> keys;

  /** One column in the editor. Only an explicit drop removes a column, never an omitted edit. */
  public record Edit(
      Field original,
      String name,
      String type,
      boolean nullable,
      String defaultSql,
      boolean dropped) {
    public static Edit of(Field field) {
      var column = field.column();
      return new Edit(
          field, column.name(), column.type(), column.nullable(), field.defaultSql(), false);
    }

    public boolean changed() {
      return original == null || dropped || renamed() || redefined();
    }

    private boolean renamed() {
      return !original.column().name().equals(name);
    }

    private boolean redefined() {
      var column = original.column();
      return !column.type().equals(type)
          || column.nullable() != nullable
          || !original.defaultSql().equals(defaultSql);
    }

    public boolean changesType() {
      return original != null && !dropped && !original.column().type().equals(type);
    }

    private String declaration(Provider provider) {
      var kept = original == null ? "" : original.collation();
      var extra = original == null ? "" : original.extra();
      var required = nullable ? "" : " NOT NULL";
      if (original != null && nullable) required = " NULL";
      return provider.quote(name) + " " + type + kept + required
          + (defaultSql.isEmpty() ? "" : " DEFAULT " + defaultSql) + extra;
    }
  }

  public TableChange(TableDefinition before, List<Edit> edits) {
    this(before, edits, List.of());
  }

  public TableChange(TableDefinition before, List<Edit> edits, List<TableKey> keys) {
    this.before = before;
    changes = edits.stream().filter(Edit::changed).toList();
    this.keys = List.copyOf(keys);
    if (changes.isEmpty() && keys.isEmpty())
      throw new IllegalArgumentException("Nothing has changed.");
    check();
    statements = generate();
  }

  public Table table() {
    return before.table();
  }

  public List<Edit> changes() {
    return changes;
  }

  public List<TableKey> keys() {
    return keys;
  }

  public List<String> statements() {
    return statements;
  }

  public String sql() {
    return String.join(";\n", statements) + ";";
  }

  private TableDialect dialect() {
    return before.provider().dialect().tables();
  }

  public boolean transaction() {
    return dialect() != TableDialect.MYSQL_FAMILY;
  }

  private void check() {
    var names = new HashSet<String>();
    var remaining = new HashSet<>(before.fields());
    for (var field : remaining) names.add(dialect().key(field.column().name()));
    var columns = new HashSet<String>();
    var added = new HashMap<String, Edit>();
    for (var edit : changes) {
      checkOriginal(edit, remaining);
      if (!edit.dropped()) {
        checkName(edit, names);
        checkValues(edit);
        columns.add(edit.name());
        if (edit.original() == null) added.put(edit.name(), edit);
      }
    }
    remaining.forEach(f -> columns.add(f.column().name()));
    if (columns.isEmpty()) throw new IllegalArgumentException("Keep at least one column.");
    TableKey.check(before, keys, columns, added);
  }

  private static void checkOriginal(Edit edit, Set<Field> remaining) {
    var field = edit.original();
    if (field != null && !remaining.remove(field)) {
      throw new IllegalArgumentException(
          "Unknown or repeated column: " + field.column().name());
    }
    if (edit.dropped() && (field == null || field.column().keyPosition() > 0)) {
      throw new IllegalArgumentException("A primary key column cannot be dropped here.");
    }
  }

  // Reserve the original names too. Reusing one while dropping or renaming it is order-dependent.
  private void checkName(Edit edit, Set<String> names) {
    var name = edit.name();
    if (name.isBlank() || name.indexOf('\0') >= 0) {
      throw new IllegalArgumentException("Enter a column name.");
    }
    if (edit.original() != null
        && dialect().key(edit.original().column().name()).equals(dialect().key(name))) return;
    if (!names.add(dialect().key(name))) {
      throw new IllegalArgumentException("The column name “" + name + "” is already in use.");
    }
  }

  private void checkValues(Edit edit) {
    var field = edit.original();
    var provider = before.provider();
    var type = field == null || edit.changesType();
    var value = field == null || !edit.defaultSql().equals(field.defaultSql());
    checkSupported(edit, type, value);
    if (type && !Clauses.columnFragment(edit.type(), provider)) {
      throw new IllegalArgumentException("Enter one data type for “" + edit.name() + "”.");
    }
    if (value
        && !edit.defaultSql().isEmpty()
        && !Clauses.columnFragment(edit.defaultSql(), provider)) {
      throw new IllegalArgumentException("Enter one default expression for “" + edit.name() + "”.");
    }
    if (field == null
        && dialect() == TableDialect.FILE
        && !edit.nullable()
        && (edit.defaultSql().isEmpty() || edit.defaultSql().equalsIgnoreCase("NULL"))) {
      throw new IllegalArgumentException("A new NOT NULL column needs a non-NULL default.");
    }
  }

  private void checkSupported(Edit edit, boolean type, boolean value) {
    var field = edit.original();
    if (field != null
        && (field.fixed() && edit.redefined()
            || !dialect().changesTypeAndDefault() && (type || value)
            || field.column().keyPosition() > 0
                && edit.nullable() != field.column().nullable())) {
      throw new IllegalArgumentException("Cannot change this column's definition here.");
    }
  }

  private List<String> generate() {
    var provider = before.provider();
    var prefix = "ALTER TABLE " + Rows.qualified(provider, table()) + "\n  ";
    var actions = new ArrayList<String>();
    var renames = new ArrayList<String>();
    // SQLite runs one action at a time. Add a replacement before dropping the last column.
    var ordered = dialect() == TableDialect.FILE
        ? changes.stream().sorted(Comparator.comparing(Edit::dropped)).toList()
        : changes;
    for (var edit : ordered) {
      if (edit.original() == null) {
        actions.add(addColumn(edit));
      } else {
        existing(edit, actions, renames);
      }
    }
    return statements(prefix, actions, renames);
  }

  private String addColumn(Edit edit) {
    var sql = new StringBuilder("ADD COLUMN ").append(edit.declaration(before.provider()));
    if (dialect() == TableDialect.FILE) {
      for (var key : keys) {
        if (key.kind() == TableKey.Kind.FOREIGN && key.columns().contains(edit.name())) {
          sql.append(key.inline(before.provider()));
        }
      }
    }
    return sql.toString();
  }

  private List<String> statements(String prefix, List<String> actions, List<String> renames) {
    var provider = before.provider();
    var sql = new ArrayList<String>();
    // A reference can depend on a unique key or a renamed column in this same preview.
    var ordered = keys.stream()
        .sorted(Comparator.comparing(k -> k.kind() == TableKey.Kind.FOREIGN))
        .toList();
    if (dialect() == TableDialect.MYSQL_FAMILY) {
      actions.addAll(renames);
      for (var key : ordered) actions.add(key.action(provider));
      return List.of(prefix + String.join(",\n  ", actions));
    }
    if (dialect() == TableDialect.FILE) {
      for (var action : actions) sql.add(prefix + action);
    } else if (!actions.isEmpty()) sql.add(prefix + String.join(",\n  ", actions));
    for (var rename : renames) sql.add(prefix + rename);
    for (var key : ordered) {
      if (key.kind() == TableKey.Kind.INDEX
          || dialect() == TableDialect.FILE && key.kind() == TableKey.Kind.UNIQUE) {
        sql.add(key.createIndex(provider, table()));
      } else if (dialect() == TableDialect.POSTGRES) {
        sql.add(prefix + key.action(provider));
      }
    }
    return List.copyOf(sql);
  }

  private void existing(Edit edit, List<String> actions, List<String> renames) {
    var provider = before.provider();
    var was = provider.quote(edit.original().column().name());
    if (edit.dropped()) {
      actions.add("DROP COLUMN " + was);
    } else if (dialect() == TableDialect.MYSQL_FAMILY && edit.redefined()) {
      actions.add("CHANGE COLUMN " + was + " " + edit.declaration(provider));
    } else {
      if (edit.renamed())
        renames.add("RENAME COLUMN " + was + " TO " + provider.quote(edit.name()));
      alter(edit, actions, ALTER_COLUMN + was);
    }
  }

  private static void alter(Edit edit, List<String> actions, String alter) {
    var changedDefault = !edit.defaultSql().equals(edit.original().defaultSql());
    if (changedDefault && !edit.original().defaultSql().isEmpty())
      actions.add(alter + " DROP DEFAULT");
    if (edit.changesType()) actions.add(alter + " TYPE " + edit.type());
    if (changedDefault && !edit.defaultSql().isEmpty())
      actions.add(alter + " SET DEFAULT " + edit.defaultSql());
    if (edit.nullable() != edit.original().column().nullable()) {
      actions.add(alter + (edit.nullable() ? " DROP NOT NULL" : " SET NOT NULL"));
    }
  }

  /** Runs only the previewed statements on an idle, dedicated session after checking its columns. */
  public void apply(Connection connection, Provider provider, boolean readOnly)
      throws QueryException {
    if (readOnly || before.provider() != provider) {
      throw QueryException.of(
          QueryException.Failure.ACCESS_DENIED, "This connection cannot change the table.");
    }
    var status = Status.of(connection, provider);
    if (!Boolean.TRUE.equals(status.autoCommit()) || status.transaction() != Transaction.NONE) {
      throw QueryException.of(
          QueryException.Failure.OTHER, "Table changes need an idle session in auto-commit.");
    }
    var sql = new Sql(connection, provider, Purpose.DEFINITION);
    if (!transaction()) {
      checked(sql);
      return;
    }
    try {
      sql.send(dialect() == TableDialect.FILE ? "BEGIN IMMEDIATE" : "BEGIN");
      if (dialect() == TableDialect.POSTGRES) {
        sql.send("LOCK TABLE " + Rows.qualified(provider, table()) + " IN ACCESS EXCLUSIVE MODE");
      }
      checked(sql);
      sql.send("COMMIT");
    } catch (QueryException e) {
      throw Sql.undone(e, () -> sql.ending("ROLLBACK"));
    }
  }

  private void checked(Sql sql) throws QueryException {
    if (!before.equals(TableDefinition.read(sql.connection(), sql.provider(), table()))) {
      throw QueryException.of(
          QueryException.Failure.COLUMNS_CHANGED,
          "The table has changed. Reopen the editor to load its current columns.");
    }
    for (var statement : statements) sql.send(statement);
    if (dialect() == TableDialect.FILE) checkSqliteReferences(sql);
  }

  // SQLite accepts references to missing or non-unique parent columns at DDL time. Check
  // inside the write transaction, after any new unique index on the table itself exists.
  private void checkSqliteReferences(Sql sql) throws QueryException {
    for (var key : keys) {
      var target = key.reference();
      if (target == null) continue;
      var parent = TableDefinition.read(sql.connection(), sql.provider(), target.table());
      var primary = parent.fields().stream()
          .map(Field::column)
          .filter(c -> c.keyPosition() > 0)
          .map(c -> c.name())
          .toList();
      if (!primary.equals(target.columns())
          && parent.indexes().stream()
              .noneMatch(i -> i.unique() && !i.partial() && i.columns().equals(target.columns()))) {
        throw QueryException.of(
            QueryException.Failure.OTHER,
            "Choose a primary or unique key as the target of “" + key.name() + "”.");
      }
    }
  }
}
