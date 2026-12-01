package dev.hoori.db.core.types;

import dev.hoori.db.core.catalog.Container;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.definition.Sql;
import dev.hoori.db.core.query.QueryException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * MariaDB's and MySQL's types, as {@code COLUMN_TYPE} names them, with an {@code enum}'s values in
 * the name: {@code tinyint(1)}, which is what {@code BOOLEAN} makes, a boolean, and an unsigned
 * integer as wide as its type. MariaDB's {@code json} is a {@code longtext}, and text.
 */
public final class MySqlFamilyTypes extends TypesDialect {

  // As the catalog's columns: names compared exactly, a key column by the primary key alone. A
  // view's comment is not the user's: MySQL says VIEW.
  private static final String COLUMNS = """
      SELECT t.TABLE_NAME, t.TABLE_TYPE IN ('VIEW', 'SYSTEM VIEW'),
        CASE WHEN t.TABLE_TYPE IN ('VIEW', 'SYSTEM VIEW') THEN '' ELSE t.TABLE_COMMENT END,
        c.COLUMN_NAME, c.COLUMN_TYPE, c.IS_NULLABLE = 'YES', k.ORDINAL_POSITION, c.COLUMN_COMMENT
      FROM information_schema.TABLES t
      LEFT JOIN information_schema.COLUMNS c
        ON c.TABLE_SCHEMA = CAST(t.TABLE_SCHEMA AS BINARY)
        AND c.TABLE_NAME = CAST(t.TABLE_NAME AS BINARY)
      LEFT JOIN information_schema.KEY_COLUMN_USAGE k
        ON k.TABLE_SCHEMA = CAST(c.TABLE_SCHEMA AS BINARY)
        AND k.TABLE_NAME = CAST(c.TABLE_NAME AS BINARY)
        AND k.CONSTRAINT_NAME = CAST('PRIMARY' AS BINARY)
        AND k.REFERENCED_TABLE_NAME IS NULL
        AND k.COLUMN_NAME = CAST(c.COLUMN_NAME AS BINARY)
      WHERE t.TABLE_SCHEMA = CAST(? AS BINARY) AND t.TABLE_TYPE <> 'SEQUENCE'""";

  // Each table's columns together, also of names that the collation takes as equal.
  private static final String ORDER =
      " ORDER BY t.TABLE_NAME, CAST(t.TABLE_NAME AS BINARY), c.ORDINAL_POSITION";

  private static final Map<String, ValueType> BUILT_IN = builtIn();

  private static Map<String, ValueType> builtIn() {
    var map = new HashMap<String, ValueType>();
    for (var name : List.of("tinyint", "smallint", "mediumint", "int", "integer", "year")) {
      map.put(name, ValueType.Basic.INTEGER);
    }
    map.put("bigint", ValueType.Basic.BIG_INTEGER);
    for (var name : List.of("float", "double", "real", "double precision")) {
      map.put(name, ValueType.Basic.FLOAT);
    }
    for (var name : List.of("decimal", "numeric", "dec", "fixed")) {
      map.put(name, ValueType.Basic.DECIMAL);
    }
    for (var name : List.of(
        "char",
        "varchar",
        "tinytext",
        "text",
        "mediumtext",
        "longtext",
        "set",
        "uuid",
        "inet4",
        "inet6")) {
      map.put(name, ValueType.Basic.TEXT);
    }
    for (var name :
        List.of("binary", "varbinary", "tinyblob", "blob", "mediumblob", "longblob", "bit")) {
      map.put(name, ValueType.Basic.BINARY);
    }
    map.put("date", ValueType.Basic.DATE);
    map.put("datetime", ValueType.Basic.TIMESTAMP);
    map.put("timestamp", ValueType.Basic.TIMESTAMP);
    map.put("time", ValueType.Basic.TIME);
    map.put("json", ValueType.Basic.JSON);
    return Map.copyOf(map);
  }

  @Override
  public List<TableType> read(Sql sql, Container container, Optional<String> table)
      throws QueryException {
    var query =
        COLUMNS + (table.isPresent() ? " AND t.TABLE_NAME = CAST(? AS BINARY)" : "") + ORDER;
    var parameters = table.isPresent()
        ? new String[] {container.name(), table.get()}
        : new String[] {container.name()};
    var rows = sql.rows(
        query,
        r -> new Row(
            r.getString(1),
            r.getBoolean(2) ? Table.Kind.VIEW : Table.Kind.TABLE,
            r.getString(3),
            r.getString(4),
            r.getString(5),
            r.getBoolean(6),
            r.getInt(7),
            r.getString(8)),
        parameters);
    if (table.isPresent() && rows.isEmpty()) {
      throw QueryException.of(
          QueryException.Failure.NOT_FOUND, table.get() + " is not in " + container.name());
    }
    return tables(container, rows, this::type);
  }

  @Override
  public ValueType type(String type) {
    var lower = type.strip().toLowerCase(java.util.Locale.ROOT);
    if (lower.startsWith("enum(")) {
      return new ValueType.OneOf("", values(type.strip()));
    }
    var words = bare(type).split(" ");
    if (words[0].equals("tinyint") && lower.startsWith("tinyint(1)") && words.length == 1) {
      return ValueType.Basic.BOOLEAN;
    }
    var known = BUILT_IN.get(words[0]);
    return known != null ? known : new ValueType.Unknown(type);
  }

  // The values of enum('a','b'), written as literals: a quote in one doubled, a backslash before
  // what it escapes.
  private static List<String> values(String type) {
    var values = new ArrayList<String>();
    int i = type.indexOf('(') + 1;
    while (i < type.length()) {
      char c = type.charAt(i);
      if (c != '\'') {
        i++;
        continue;
      }
      var value = new StringBuilder();
      i++;
      while (i < type.length()) {
        char d = type.charAt(i);
        if (d == '\'' && i + 1 < type.length() && type.charAt(i + 1) == '\'') {
          value.append('\'');
          i += 2;
        } else if (d == '\\' && i + 1 < type.length()) {
          value.append(escaped(type.charAt(i + 1)));
          i += 2;
        } else if (d == '\'') {
          i++;
          break;
        } else {
          value.append(d);
          i++;
        }
      }
      values.add(value.toString());
    }
    return List.copyOf(values);
  }

  // The character that a backslash before it stands for, as in MySQL's literals.
  private static char escaped(char c) {
    return switch (c) {
      case '0' -> '\0';
      case 'b' -> '\b';
      case 'n' -> '\n';
      case 'r' -> '\r';
      case 't' -> '\t';
      case 'Z' -> '\u001a';
      default -> c;
    };
  }
}
