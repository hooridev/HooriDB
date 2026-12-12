package dev.hoori.db.core.dialect;

import dev.hoori.db.core.catalog.Database;
import java.sql.ResultSet;
import java.sql.SQLException;

/**
 * The queries of a provider's own catalog. Each takes its names as parameters, in the order its
 * method says; those of tables and columns give a name and a kind, as {@code r} for a table, {@code
 * v} or {@code m} for a view and {@code f} for a foreign table, and those of columns the name, the
 * type, whether it may be NULL, its place in the primary key and its default expression (or NULL
 * for none, generated or identity columns).
 */
public interface CatalogDialect {

  /** Default lookup order for unqualified names in a database with schemas. */
  default java.util.List<String> searchPath(String user) {
    return java.util.List.of();
  }

  /** The server's databases, by name. */
  String databases();

  /** The database of a row of {@link #databases}. */
  Database database(ResultSet rows) throws SQLException;

  /**
   * Whether the database of this name is the server's own, where the provider has no schemas.
   *
   * @throws UnsupportedOperationException where the provider reads that from its catalog rows
   */
  boolean systemDatabase(String name);

  /**
   * The schemas of the connection's database, by name, where the provider has schemas.
   *
   * @throws UnsupportedOperationException where it has none
   */
  String schemas();

  /** Whether the schema of this name is the server's own. */
  boolean systemSchema(String name);

  /** The tables and views of the schema or database named, by name. */
  String tables();

  /** One row where the schema or database named exists. */
  String containerExists();

  /**
   * The schema, name and kind of each table and view of the database's schemas that are not the
   * server's own, by schema and then by name, where the provider has schemas.
   *
   * @throws UnsupportedOperationException where it has none
   */
  String allTables();

  /**
   * The columns of the table in the schema or database named, in their order: name, type, whether
   * it may be NULL, its place in the primary key, its default expression (or NULL for none,
   * generated or identity columns) and whether its collation is nondeterministic ({@link
   * dev.hoori.db.core.catalog.Column#nondeterministic}).
   */
  String columns();

  /**
   * The columns of {@code tables} tables in one schema or database, taking the container name and
   * then {@code tables} table names. Each row starts with the table name followed by the columns of
   * {@link #columns}, ordered by table and then as {@link #columns} orders them.
   *
   * @throws IllegalArgumentException if {@code tables} is less than 1
   */
  String columnsOf(int tables);

  /**
   * The parameters that {@link #columns} and {@link #columnsOf} take, given the container name and
   * then the table names: here those once.
   */
  default String[] columnsParameters(String... names) {
    return names;
  }

  /** One row where the table in the schema or database named exists. */
  String tableExists();

  /**
   * The foreign keys referencing or referenced by the table in the schema or database named, taking
   * the container name and table name twice (once for each direction). Each row is one column pair:
   * constraint name, referencing container, referencing table, referenced container, referenced
   * table, referencing column, referenced column, update rule, delete rule and a boolean that is
   * {@code true} where the referencing column shares an index on its table with a column the user
   * cannot see (so that a key whose every row carries {@code true} may be missing columns and is
   * left out). The rules are written as {@code NO ACTION}, {@code RESTRICT}, {@code CASCADE},
   * {@code SET NULL} or {@code SET DEFAULT}, or NULL where the server does not tell them. Rows are
   * ordered by constraint name, referencing container, referencing table and key order so that each
   * key's pairs are consecutive and in key order.
   */
  String foreignKeys();

  /**
   * The outgoing foreign keys of {@code tables} tables in one schema or database, taking the
   * container name and then {@code tables} table names. Each row starts with the table name
   * followed by the columns of {@link #foreignKeys}, ordered by table and then as {@link
   * #foreignKeys} orders them.
   *
   * @throws IllegalArgumentException if {@code tables} is less than 1
   */
  String outgoingKeysOf(int tables);

  /**
   * The indexes of the table in the schema or database named, taking the container name and table
   * name. Each row is one key position: index name, column name or expression, whether the index is
   * unique, whether it is the primary key, and whether it holds for only some rows, by a predicate
   * or as it is not valid yet. Non-key included columns are omitted. Rows are
   * ordered with the primary key first, then by index name, and by key order within each index so
   * that each index's columns are consecutive and in key order.
   */
  String indexes();

  /**
   * The indexes of {@code tables} tables in one schema or database, taking the container name and
   * then {@code tables} table names. Each row starts with the table name followed by the columns of
   * {@link #indexes}, ordered by table and then as {@link #indexes} orders them.
   *
   * @throws IllegalArgumentException if {@code tables} is less than 1
   */
  String indexesOf(int tables);

  /**
   * Whether the server treats {@code RESTRICT} as {@code NO ACTION} and reports it for an
   * unspecified referential action, as MariaDB and MySQL do.
   */
  boolean restrictIsNoAction();

  /**
   * Whether {@link #columns} lists only the columns the user has a privilege on, so that a primary
   * key may come with some of its columns alone, while {@link #indexes} lists the key with all its
   * columns, as on MariaDB and MySQL.
   */
  boolean listsPrivilegedColumnsOnly();

  /**
   * A shorter alias of the provider's own for a column type that means the exact same type, such as
   * {@code varchar(255)} for PostgreSQL's {@code character varying(255)}; returns {@code type}
   * unchanged where the provider has no shorter alias.
   */
  default String shortType(String type) {
    return type;
  }
}
