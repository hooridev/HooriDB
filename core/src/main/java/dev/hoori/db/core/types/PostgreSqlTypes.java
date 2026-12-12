package dev.hoori.db.core.types;

import dev.hoori.db.core.catalog.Container;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.definition.Sql;
import dev.hoori.db.core.query.QueryException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * PostgreSQL's types: those it names itself, and those of its catalog, enumerations and domains,
 * which its {@code format_type} names as a column's type is named, with their schema where the
 * search path does not hold it. An array, whatever its dimensions, is an array of its element.
 */
public final class PostgreSqlTypes extends TypesDialect {

  private static final String EQ = " OPERATOR(pg_catalog.=) ";

  // As the catalog's columns: whether a domain in the chain of the column's type, a domain over a
  // domain included, says NOT NULL, only of a table; and the column's place in the primary key.
  private static final String COLUMNS = """
      SELECT c.relname, c.relkind, pg_catalog.obj_description(c.oid, 'pg_class'),
        a.attname, pg_catalog.format_type(a.atttypid, a.atttypmod),
        NOT a.attnotnull AND NOT (c.relkind OPERATOR(pg_catalog.=) ANY ('{r,p}'::pg_catalog."char"[])
          AND EXISTS (WITH RECURSIVE d (base, required) AS (
            SELECT t.typbasetype, t.typnotnull FROM pg_catalog.pg_type t
              WHERE t.oid OPERATOR(pg_catalog.=) a.atttypid
            UNION ALL SELECT t.typbasetype, t.typnotnull FROM pg_catalog.pg_type t
              JOIN d ON t.oid OPERATOR(pg_catalog.=) d.base)
            SELECT FROM d WHERE d.required)),
        (SELECT k.n FROM pg_catalog.pg_index i,
            pg_catalog.unnest(i.indkey) WITH ORDINALITY k (attnum, n)
          WHERE i.indrelid OPERATOR(pg_catalog.=) c.oid AND i.indisprimary
            AND k.attnum OPERATOR(pg_catalog.=) a.attnum
            AND k.n OPERATOR(pg_catalog.<=) i.indnkeyatts),
        pg_catalog.col_description(c.oid, a.attnum),
        (SELECT t.typtype OPERATOR(pg_catalog.=) ANY ('{e,d}'::pg_catalog."char"[])
            OR EXISTS (SELECT FROM pg_catalog.pg_type e
              WHERE e.oid OPERATOR(pg_catalog.=) t.typelem
                AND e.typtype OPERATOR(pg_catalog.=) ANY ('{e,d}'::pg_catalog."char"[]))
          FROM pg_catalog.pg_type t WHERE t.oid OPERATOR(pg_catalog.=) a.atttypid)
      FROM pg_catalog.pg_class c
      JOIN pg_catalog.pg_namespace n ON n.oid OPERATOR(pg_catalog.=) c.relnamespace
      LEFT JOIN pg_catalog.pg_attribute a ON a.attrelid OPERATOR(pg_catalog.=) c.oid
        AND a.attnum OPERATOR(pg_catalog.>) 0 AND NOT a.attisdropped
      WHERE n.nspname OPERATOR(pg_catalog.=) ?
        AND c.relkind OPERATOR(pg_catalog.=) ANY ('{r,p,f,v,m}'::pg_catalog."char"[])
        AND NOT c.relispartition""";

  private static final String ORDER = " ORDER BY c.relname, a.attnum";

  // The enumerations with their values in their order, and the domains with the type they are
  // over, each named as format_type names a column of it.
  private static final String DEFINED_TYPES_QUERY = """
      SELECT pg_catalog.format_type(t.oid, NULL), t.typname, t.typtype,
        CASE WHEN t.typtype OPERATOR(pg_catalog.=) 'd'
          THEN pg_catalog.format_type(t.typbasetype, t.typtypmod) END,
        e.enumlabel
      FROM pg_catalog.pg_type t
      LEFT JOIN pg_catalog.pg_enum e ON e.enumtypid OPERATOR(pg_catalog.=) t.oid
      WHERE t.typtype OPERATOR(pg_catalog.=) ANY ('{e,d}'::pg_catalog."char"[])
      ORDER BY t.oid, e.enumsortorder""";

  private static final String INTERVAL = "interval";

  private static final Map<String, ValueType> BUILT_IN = builtIn();

  private static Map<String, ValueType> builtIn() {
    var map = new HashMap<String, ValueType>();
    for (var name : List.of("smallint", "integer", "oid")) {
      map.put(name, ValueType.Basic.INTEGER);
    }
    map.put("bigint", ValueType.Basic.BIG_INTEGER);
    map.put("real", ValueType.Basic.FLOAT);
    map.put("double precision", ValueType.Basic.FLOAT);
    map.put("numeric", ValueType.Basic.DECIMAL);
    for (var name : List.of(
        "text",
        "character varying",
        "character",
        "bpchar",
        "\"char\"",
        "name",
        "citext",
        "uuid",
        INTERVAL,
        "money",
        "inet",
        "cidr",
        "macaddr",
        "macaddr8",
        "xml",
        "bit",
        "bit varying",
        "tsvector",
        "tsquery",
        "regclass",
        "regtype",
        "regproc",
        "regprocedure",
        "pg_lsn")) {
      map.put(name, ValueType.Basic.TEXT);
    }
    map.put("boolean", ValueType.Basic.BOOLEAN);
    map.put("date", ValueType.Basic.DATE);
    map.put("timestamp without time zone", ValueType.Basic.TIMESTAMP);
    map.put("timestamp with time zone", ValueType.Basic.TIMESTAMP);
    map.put("time without time zone", ValueType.Basic.TIME);
    map.put("time with time zone", ValueType.Basic.TIME);
    map.put("json", ValueType.Basic.JSON);
    map.put("jsonb", ValueType.Basic.JSON);
    map.put("bytea", ValueType.Basic.BINARY);
    return Map.copyOf(map);
  }

  /** A type of the server's catalog that a column's type may name. */
  public sealed interface Defined {
    /** Its name without its schema. */
    String name();
  }

  /** An enumeration, with its values in their order. */
  public record Enumeration(String name, List<String> values) implements Defined {
    public Enumeration {
      values = List.copyOf(values);
    }
  }

  /** A domain, over the type named as a column's type is. */
  public record Domain(String name, String base) implements Defined {}

  @Override
  public List<TableType> read(Sql sql, Container container, Optional<String> table)
      throws QueryException {
    var query = COLUMNS + (table.isPresent() ? " AND c.relname" + EQ + "?" : "") + ORDER;
    var parameters = table.isPresent()
        ? new String[] {container.name(), table.get()}
        : new String[] {container.name()};
    // Each row, with whether its column's type, or the type of its elements, is an enumeration or
    // a domain, as the catalog says, whatever its name.
    record Read(Row row, boolean defined) {}
    var read = sql.rows(
        query,
        r -> new Read(
            new Row(
                r.getString(1),
                switch (r.getString(2)) {
                  case "v" -> Table.Kind.VIEW;
                  case "m" -> Table.Kind.MATERIALIZED;
                  case "f" -> Table.Kind.FOREIGN;
                  default -> Table.Kind.TABLE;
                },
                r.getString(3),
                r.getString(4),
                r.getString(5),
                r.getBoolean(6),
                r.getInt(7),
                r.getString(8)),
            r.getBoolean(9)),
        parameters);
    var rows = read.stream().map(Read::row).toList();
    if (table.isPresent() && rows.isEmpty()) {
      throw QueryException.of(
          QueryException.Failure.NOT_FOUND, table.get() + " is not in " + container.name());
    }
    // The catalog's types are read only where a column's is one of them.
    boolean defines = read.stream().anyMatch(Read::defined);
    var defined = defines ? defined(sql) : Map.<String, Defined>of();
    return tables(container, rows, type -> type(type, defined));
  }

  // The enumerations and domains of the database, by the names format_type gives them.
  private static Map<String, Defined> defined(Sql sql) throws QueryException {
    record Part(String key, String name, String kind, String base, String label) {}
    var parts = sql.rows(
        DEFINED_TYPES_QUERY,
        r -> new Part(
            r.getString(1), r.getString(2), r.getString(3), r.getString(4), r.getString(5)));
    var labels = new LinkedHashMap<String, List<String>>();
    var defined = new LinkedHashMap<String, Defined>();
    for (var part : parts) {
      if ("e".equals(part.kind())) {
        var values = labels.computeIfAbsent(part.key(), _ -> new ArrayList<>());
        if (part.label() != null) {
          values.add(part.label());
        }
        defined.putIfAbsent(part.key(), new Enumeration(part.name(), List.of()));
      } else {
        defined.put(part.key(), new Domain(part.name(), part.base()));
      }
    }
    labels.forEach(
        (key, values) -> defined.put(key, new Enumeration(defined.get(key).name(), values)));
    return Map.copyOf(defined);
  }

  @Override
  public ValueType type(String type) {
    return type(type, Map.of());
  }

  /**
   * The values of a column of the type, where it may name an enumeration or a domain of those
   * given, by the names {@code format_type} gives them.
   */
  public ValueType type(String type, Map<String, ? extends Defined> defined) {
    return type(type, defined, 0);
  }

  private ValueType type(String type, Map<String, ? extends Defined> defined, int depth) {
    if (type.endsWith("[]")) {
      return new ValueType.ArrayOf(type(type.substring(0, type.length() - 2), defined, depth));
    }
    // A domain over a domain, up to a depth that no real chain has.
    if (depth < 32) {
      switch (defined.get(type)) {
        case Enumeration(var name, var values) -> {
          return new ValueType.OneOf(name, values);
        }
        case Domain d -> {
          return type(d.base(), defined, depth + 1);
        }
        case null -> {
          // Not defined in the database: one of the server's own, or unknown.
        }
      }
    }
    var name = bare(type);
    // An interval of fields, as interval day to second, is an interval all the same.
    if (name.startsWith(INTERVAL + " ")) {
      name = INTERVAL;
    }
    var known = BUILT_IN.get(name);
    return known != null ? known : new ValueType.Unknown(type);
  }
}
