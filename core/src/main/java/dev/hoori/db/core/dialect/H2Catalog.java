package dev.hoori.db.core.dialect;

import dev.hoori.db.core.catalog.Database;
import dev.hoori.db.core.data.H2Rows;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Collections;
import java.util.List;

/** H2 2.x information schema. Catalog names come from the session, never the file name. */
final class H2Catalog implements CatalogDialect, FindDialect {
  private static final String SYSTEM = "INFORMATION_SCHEMA";
  private static final String KIND = "CASE table_type WHEN 'VIEW' THEN 'v' ELSE 'r' END";
  private static final String FROM_TABLES = " FROM information_schema.tables WHERE ";
  private static final String ORDER = " ORDER BY table_schema,table_name";
  private static final String PREFIX = "c.table_name, ";
  private static final String SCHEMA = "table_schema";

  @Override
  public List<String> searchPath(String user) {
    return List.of("PUBLIC");
  }

  @Override
  public String databases() {
    return "SELECT CURRENT_CATALOG";
  }

  @Override
  public Database database(ResultSet rows) throws SQLException {
    return new Database(rows.getString(1), false);
  }

  @Override
  public boolean systemDatabase(String name) {
    return false;
  }

  @Override
  public String schemas() {
    return "SELECT schema_name FROM information_schema.schemata ORDER BY schema_name";
  }

  @Override
  public boolean systemSchema(String name) {
    return SYSTEM.equals(name);
  }

  @Override
  public String tables() {
    return "SELECT table_name," + KIND + FROM_TABLES + "table_schema=?" + ORDER;
  }

  @Override
  public String allTables() {
    return "SELECT table_schema,table_name," + KIND + FROM_TABLES
        + filter(SCHEMA, Scope.USER_SCHEMAS) + ORDER;
  }

  @Override
  public String containerExists() {
    return "SELECT 1 FROM information_schema.schemata WHERE schema_name=?";
  }

  @Override
  public String tableExists() {
    return "SELECT 1" + FROM_TABLES + "table_schema=? AND table_name=?";
  }

  private static String named(int size) {
    if (size < 1) throw new IllegalArgumentException("Expected table names");
    return "c.table_schema=? AND c.table_name IN ("
        + String.join(",", Collections.nCopies(size, "?")) + ")";
  }

  @Override
  public String columns() {
    return columns("", 1);
  }

  @Override
  public String columnsOf(int tables) {
    return columns(PREFIX, tables);
  }

  private static String columns(String prefix, int size) {
    return """
        SELECT %sc.column_name, COALESCE(DATA_TYPE_SQL(c.table_schema,c.table_name,'TABLE',c.dtd_identifier),c.data_type),
          c.is_nullable='YES', k.ordinal_position, c.column_default, FALSE
        FROM information_schema.columns c
        LEFT JOIN information_schema.table_constraints p ON p.table_schema=c.table_schema
          AND p.table_name=c.table_name AND p.constraint_type='PRIMARY KEY'
        LEFT JOIN information_schema.key_column_usage k ON k.constraint_schema=p.constraint_schema
          AND k.constraint_name=p.constraint_name AND k.column_name=c.column_name
        WHERE %s ORDER BY c.table_name,c.ordinal_position""".formatted(prefix, named(size));
  }

  @Override
  public String foreignKeys() {
    return keys(
        "", "(c.table_schema=? AND c.table_name=?) OR (p.table_schema=? AND p.table_name=?)");
  }

  @Override
  public String outgoingKeysOf(int tables) {
    return keys(PREFIX, named(tables));
  }

  private static String keys(String prefix, String filter) {
    return """
        SELECT %sc.constraint_name,c.table_schema,c.table_name,p.table_schema,p.table_name,
          c.column_name,p.column_name,f.update_rule,f.delete_rule,FALSE
        FROM information_schema.referential_constraints f
        JOIN information_schema.key_column_usage c ON c.constraint_schema=f.constraint_schema
          AND c.constraint_name=f.constraint_name
        JOIN information_schema.key_column_usage p ON p.constraint_schema=f.unique_constraint_schema
          AND p.constraint_name=f.unique_constraint_name AND p.ordinal_position=c.position_in_unique_constraint
        WHERE %s ORDER BY c.table_name,c.constraint_name,c.table_schema,c.ordinal_position""".formatted(prefix, filter);
  }

  @Override
  public String indexes() {
    return indexes("", 1);
  }

  @Override
  public String indexesOf(int tables) {
    return indexes(PREFIX, tables);
  }

  private static String indexes(String prefix, int size) {
    return """
        SELECT %sCOALESCE(u.constraint_name,c.index_name),c.column_name,c.is_unique,i.index_type_name='PRIMARY KEY',FALSE
        FROM information_schema.index_columns c JOIN information_schema.indexes i
          ON i.index_schema=c.index_schema AND i.index_name=c.index_name
        LEFT JOIN information_schema.table_constraints u ON i.is_generated AND u.constraint_type='UNIQUE'
          AND u.index_schema=c.index_schema AND u.index_name=c.index_name
        WHERE %s ORDER BY c.table_name,i.index_type_name='PRIMARY KEY' DESC,c.index_name,c.ordinal_position""".formatted(prefix, named(size));
  }

  @Override
  public boolean restrictIsNoAction() {
    return true;
  }

  @Override
  public boolean listsPrivilegedColumnsOnly() {
    return false;
  }

  private static String filter(String schema, Scope scope) {
    return schema + (scope == Scope.CONTAINER ? "=?" : "<>'INFORMATION_SCHEMA'");
  }

  @Override
  public String tables(Scope scope) {
    return "SELECT table_schema,table_name," + KIND + ",row_count_estimate,NULL,FALSE" + FROM_TABLES
        + filter(SCHEMA, scope) + ORDER;
  }

  @Override
  public String columns(Scope scope) {
    return "SELECT table_schema,table_name,column_name,data_type FROM information_schema.columns WHERE "
        + filter(SCHEMA, scope) + ORDER + ",ordinal_position";
  }

  @Override
  public String views(Scope scope) {
    return "SELECT table_schema,table_name,view_definition FROM information_schema.views WHERE "
        + filter(SCHEMA, scope) + ORDER;
  }

  @Override
  public String routines(Scope scope) {
    return """
        SELECT routine_schema,routine_name,CASE routine_type WHEN 'PROCEDURE' THEN 'p' ELSE 'f' END,
          COALESCE(routine_definition,external_name)
        FROM information_schema.routines WHERE %s ORDER BY routine_schema,routine_name""".formatted(filter("routine_schema", scope));
  }

  @Override
  public String triggers(Scope scope) {
    return """
        SELECT DISTINCT trigger_schema,event_object_table,trigger_name,java_class
        FROM information_schema.triggers WHERE %s ORDER BY trigger_schema,trigger_name""".formatted(filter("trigger_schema", scope));
  }

  @Override
  public Holds holds(String type) {
    return switch (type) {
      case "DOUBLE PRECISION" -> Holds.DOUBLE;
      case "REAL" -> Holds.FLOAT;
      default ->
        switch (H2Rows.kind(type)) {
          case INTEGER, DECIMAL -> Holds.NUMBER;
          case TEXT -> Holds.TEXT;
          default -> Holds.OTHER;
        };
    };
  }

  @Override
  public String asText(String column, Holds holds) {
    return "CAST(" + column + " AS VARCHAR)";
  }

  @Override
  public String equalNumber(String column, String type, String number) {
    return column + " = " + (holds(type) == Holds.FLOAT ? "CAST(" + number + " AS REAL)" : number);
  }
}
