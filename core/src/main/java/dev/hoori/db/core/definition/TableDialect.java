package dev.hoori.db.core.definition;

import dev.hoori.db.core.catalog.Column;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.data.Rows;
import dev.hoori.db.core.definition.TableDefinition.Field;
import dev.hoori.db.core.query.QueryException;
import dev.hoori.db.core.sql.Statements;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/** The table metadata and forms of ALTER TABLE used by the column editor. */
public enum TableDialect {
  POSTGRES,
  MYSQL_FAMILY,
  STANDARD,
  FILE;

  /** SQLite changes nullability in place, but not a type or default. */
  public boolean changesTypeAndDefault() {
    return this != FILE;
  }

  boolean separateActions() {
    return this == FILE || this == STANDARD;
  }

  String key(String name) {
    return this == POSTGRES || this == STANDARD ? name : name.toLowerCase(Locale.ROOT);
  }

  record Structure(List<Field> fields, String stamp) {}

  Structure read(Sql sql, Table table, List<Column> columns) throws QueryException {
    return switch (this) {
      case MYSQL_FAMILY -> mysql(sql, table, columns);
      case POSTGRES -> regular(sql, table, columns, """
        SELECT c.oid, a.attname FROM pg_catalog.pg_class c
        JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
        LEFT JOIN pg_catalog.pg_attribute a ON a.attrelid = c.oid
          AND NOT a.attisdropped AND (a.attgenerated <> '' OR a.attidentity <> '')
        WHERE n.nspname = ? AND c.relname = ? AND c.relkind IN ('r','p')
        """);
      case STANDARD -> regular(sql, table, columns, """
        SELECT t.table_name, c.column_name FROM information_schema.tables t
        LEFT JOIN information_schema.columns c ON c.table_schema=t.table_schema
          AND c.table_name=t.table_name AND (c.is_generated <> 'NEVER' OR c.is_identity='YES')
        WHERE t.table_schema=? AND t.table_name=? AND t.table_type='BASE TABLE'
        """);
      case FILE -> regular(sql, table, columns, """
        SELECT s.sql, c.name FROM pragma_table_list t
        JOIN main.sqlite_schema s ON s.name = t.name AND s.type = 'table'
        LEFT JOIN pragma_table_xinfo(t.name,t.schema) c ON c.hidden <> 0
        WHERE t.schema = ? AND t.name = ? AND t.type = 'table'
        """);
    };
  }

  private static Structure regular(Sql sql, Table table, List<Column> columns, String query)
      throws QueryException {
    // A row even for a table with no computed or identity columns. Excludes views, foreign
    // tables and SQLite virtual tables even where the browser calls the latter tables.
    record Stored(String stamp, String generated) {}
    var rows = sql.rows(
        query,
        r -> new Stored(r.getString(1), r.getString(2)),
        table.container().name(),
        table.name());
    if (rows.isEmpty()) {
      throw QueryException.of(
          QueryException.Failure.NOT_FOUND,
          "Only regular tables can be edited. Check that the table still exists.");
    }
    var fixed = new HashSet<String>();
    rows.forEach(row -> fixed.add(row.generated()));
    return new Structure(
        columns.stream().map(c -> new Field(c, fixed.contains(c.name()))).toList(),
        rows.getFirst().stamp());
  }

  // CHANGE COLUMN replaces the entire declaration. Information_schema alone loses comments,
  // explicit collations and the distinction between string defaults and SQL expressions.
  private static Structure mysql(Sql sql, Table table, List<Column> columns) throws QueryException {
    var provider = sql.provider();
    var syntax = provider.dialect().syntax();
    var mode = sql.one("SQL mode", syntax.quotingQuery().orElseThrow(), r -> r.getString(1));
    var quoting = syntax.quotingOf(mode);
    // MariaDB can omit column attributes from SHOW CREATE even with ordinary quoting.
    boolean complete =
        quoting.escapes() && !quoting.quotedNames() && !mode.contains("NO_FIELD_OPTIONS");
    var created = sql.one(
        table.name(), "SHOW CREATE TABLE " + Rows.qualified(provider, table), r -> r.getString(2));
    var parts = MySqlFamilyDefinitions.Created.parts(
        created, Statements.pieces(created, provider, quoting));
    if (!created.startsWith("CREATE TABLE ")
        || parts.size() < columns.size()
        || columns.isEmpty()) {
      throw QueryException.of(
          QueryException.Failure.OTHER,
          "The table definition could not be matched to its columns.");
    }
    var fields = new ArrayList<Field>();
    for (int i = 0; i < columns.size(); i++) {
      var column = columns.get(i);
      var part = parts.get(i);
      var name = sql.quote(column.name()) + " ";
      if (complete && part.startsWith(name)) {
        fields.add(mysqlField(sql, column, part.substring(name.length())));
      } else {
        fields.add(new Field(column, true));
      }
    }
    return new Structure(fields, String.join("\n", parts));
  }

  // Only rebuild declarations we understand in full. Strings are masked to keep quotes,
  // commas, keywords and newlines in defaults or comments out of the match.
  private static final Pattern ATTRIBUTES = Pattern.compile(
      "((?: CHARACTER SET \\w+)?(?: COLLATE \\w+)?)(?: NOT NULL| NULL)?", Pattern.CASE_INSENSITIVE);
  private static final Pattern DEFAULT = Pattern.compile(
      " DEFAULT (#+|NULL|[+-]?[0-9.]+|CURRENT_TIMESTAMP(?:\\(\\d*\\))?)", Pattern.CASE_INSENSITIVE);
  private static final Pattern EXTRA = Pattern.compile(
      "(?: ON UPDATE CURRENT_TIMESTAMP(?:\\(\\d*\\))?)?(?: COMMENT #+)?", Pattern.CASE_INSENSITIVE);

  private static Field mysqlField(Sql sql, Column column, String declaration) {
    var type = column.type();
    if (!declaration.startsWith(type)) return new Field(column, true);
    var rest = declaration.substring(type.length());
    var masked = new StringBuilder(rest);
    for (var piece : Statements.pieces(rest, sql.provider())) {
      if (piece.kind() == Statements.Piece.Kind.STRING) {
        masked.replace(piece.start(), piece.end(), "#".repeat(piece.end() - piece.start()));
      }
    }
    var attributes = ATTRIBUTES.matcher(masked);
    if (!attributes.lookingAt()) return new Field(column, true);
    int from = attributes.end();
    var defaultValue = DEFAULT.matcher(masked).region(from, masked.length());
    String value = "";
    if (defaultValue.lookingAt()) {
      value = rest.substring(defaultValue.start(1), defaultValue.end(1));
      from = defaultValue.end();
    }
    if (!EXTRA.matcher(masked).region(from, masked.length()).matches()) {
      return new Field(column, true);
    }
    if (value.equalsIgnoreCase("NULL")) value = "";
    return new Field(column, value, false, attributes.group(1), rest.substring(from));
  }
}
