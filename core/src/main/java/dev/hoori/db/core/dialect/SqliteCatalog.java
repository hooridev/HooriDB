package dev.hoori.db.core.dialect;

import dev.hoori.db.core.data.SqliteRows;
import java.util.Collections;

/** Only main is shared between the browser, console and other connections to this file.
 * The temp schema and ATTACHed databases belong to the session that created them. */
final class SqliteCatalog implements EmbeddedSql.Catalog {
  private static final String OBJECTS = """
      FROM pragma_table_list AS t
      WHERE t.schema = ? AND t.type IN ('table', 'view', 'virtual')
        AND t.name NOT GLOB 'sqlite_*'""";
  private static final String KIND = "CASE t.type WHEN 'view' THEN 'v' ELSE 'r' END";
  private static final String NAME_FILTER = "t.schema = ? AND t.name IN (";
  private static final String PREFIX = "t.name, ";
  private static final String FROM_TABLES = " FROM pragma_table_list AS t ";
  private static final String JOIN_COLUMNS =
      " CROSS JOIN pragma_table_xinfo(t.name,t.schema) AS c ";
  private static final String ORDER = " ORDER BY t.name, c.cid";

  @Override
  public String databases() {
    return "SELECT 'main'";
  }

  @Override
  public String schemas() {
    throw new UnsupportedOperationException();
  }

  @Override
  public boolean systemSchema(String name) {
    return false;
  }

  @Override
  public String tables() {
    return "SELECT t.name, " + KIND + " " + OBJECTS + " ORDER BY t.name";
  }

  @Override
  public String containerExists() {
    return "SELECT 1 WHERE ? = 'main'";
  }

  @Override
  public String allTables() {
    throw new UnsupportedOperationException();
  }

  @Override
  public String tableExists() {
    return "SELECT 1" + FROM_TABLES + "WHERE t.schema = ? AND t.name = ?";
  }

  private static String named(int size) {
    if (size < 1) throw new IllegalArgumentException("Expected table names");
    return NAME_FILTER + String.join(",", Collections.nCopies(size, "?")) + ")";
  }

  @Override
  public String columns() {
    return columns("", 1);
  }

  @Override
  public String columnsOf(int tables) {
    return columns(PREFIX, tables);
  }

  // INTEGER PRIMARY KEY without a separate primary index aliases the rowid. Other primary
  // keys in ordinary rowid tables can be nullable. hidden=1 hides a virtual table's control
  // columns, while 2 and 3 are visible generated columns.
  private static String columns(String prefix, int size) {
    return """
        SELECT %sc.name, c.type, NOT (c."notnull" OR (c.pk > 0 AND
          (t.wr OR t.strict OR (upper(c.type)='INTEGER' AND NOT EXISTS (
            SELECT 1 FROM pragma_index_list(t.name,t.schema) WHERE origin='pk'))))),
          c.pk, c.dflt_value, 0
        FROM pragma_table_list AS t CROSS JOIN pragma_table_xinfo(t.name,t.schema) AS c
        WHERE %s AND c.hidden <> 1
        ORDER BY t.name,c.cid""".formatted(prefix, named(size));
  }

  @Override
  public String foreignKeys() {
    // Any table can reference this one. Read the parent names once and use CROSS JOIN to
    // keep the foreign key before the lookup, so SQLite can index both schema and name.
    return "WITH parent_names AS MATERIALIZED (SELECT schema,name FROM pragma_table_list) "
        + keys(
            "",
            "CROSS JOIN parent_names",
            "(t.schema=? AND t.name=?) OR (t.schema=? AND p.name=?)");
  }

  @Override
  public String outgoingKeysOf(int tables) {
    return keys(PREFIX, "JOIN pragma_table_list", named(tables));
  }

  // SQLite numbers constraints instead of returning names. REFERENCES parent without a
  // column list refers to its primary key in key order.
  private static String keys(String prefix, String parentJoin, String filter) {
    return """
        SELECT %s'fk_' || t.name || '_' || f.id, t.schema, t.name, p.schema, p.name,
          f."from", c.name, f.on_update, f.on_delete, 0
        FROM pragma_table_list AS t
        CROSS JOIN pragma_foreign_key_list(t.name,t.schema) AS f
        %s AS p ON p.schema=t.schema AND p.name=f."table" COLLATE NOCASE
        CROSS JOIN pragma_table_xinfo(p.name,p.schema) AS c
        WHERE (%s) AND t.type='table'
          AND (c.name=f."to" COLLATE NOCASE OR (f."to" IS NULL AND c.pk=f.seq+1))
        ORDER BY t.name,f.id,f.seq""".formatted(prefix, parentJoin, filter);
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
        SELECT %si.name, coalesce(x.name,'(expression)'), i."unique", i.origin='pk',
          i.partial OR x.cid < 0
        FROM pragma_table_list AS t
        CROSS JOIN pragma_index_list(t.name,t.schema) AS i
        CROSS JOIN pragma_index_xinfo(i.name,t.schema) AS x
        WHERE %s AND x."key"
        ORDER BY t.name,i.origin='pk' DESC,i.name,x.seqno""".formatted(prefix, named(size));
  }

  @Override
  public boolean restrictIsNoAction() {
    return false;
  }

  @Override
  public boolean listsPrivilegedColumnsOnly() {
    return false;
  }

  @Override
  public String tables(Scope scope) {
    return "SELECT t.schema,t.name," + KIND + ",NULL,NULL,0 " + OBJECTS + " ORDER BY t.name";
  }

  @Override
  public String columns(Scope scope) {
    return "SELECT t.schema,t.name,c.name,c.type" + FROM_TABLES + JOIN_COLUMNS
        + "WHERE t.schema=? AND t.type IN ('table','view','virtual') AND t.name NOT GLOB 'sqlite_*' AND c.hidden<>1"
        + ORDER;
  }

  @Override
  public String views(Scope scope) {
    return "SELECT ?,name,sql FROM main.sqlite_schema WHERE type='view' ORDER BY name";
  }

  @Override
  public String routines(Scope scope) {
    return "SELECT ?,NULL,NULL,NULL WHERE FALSE";
  }

  @Override
  public String triggers(Scope scope) {
    return "SELECT ?,tbl_name,name,sql FROM main.sqlite_schema WHERE type='trigger' ORDER BY name";
  }

  @Override
  public Holds holds(String type) {
    return switch (SqliteRows.kind(type)) {
      case INTEGER -> Holds.NUMBER;
      case DECIMAL -> Holds.DOUBLE;
      case TEXT -> Holds.TEXT;
      default -> Holds.OTHER;
    };
  }

  @Override
  public String asText(String column, Holds holds) {
    return "CAST(" + column + " AS TEXT)";
  }

  @Override
  public String equalNumber(String column, String type, String number) {
    return column + " = " + number;
  }
}
