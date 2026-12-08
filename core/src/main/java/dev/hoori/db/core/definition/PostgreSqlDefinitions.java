package dev.hoori.db.core.definition;

import dev.hoori.db.core.catalog.Container;
import dev.hoori.db.core.catalog.Database;
import dev.hoori.db.core.catalog.Schema;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.data.Rows;
import dev.hoori.db.core.log.Journal;
import dev.hoori.db.core.query.QueryException;
import java.sql.Array;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * How PostgreSQL's objects are defined: their definitions built from its catalog, by its own
 * functions where it has them ({@code pg_get_viewdef}, {@code pg_get_functiondef}, {@code
 * pg_get_triggerdef}, {@code pg_get_constraintdef}, {@code pg_get_indexdef}), and what each needs
 * from {@code pg_depend}. Objects of extensions are left to their extension, an identity column's
 * sequence to its column, a partition's inherited constraints and triggers to its table, whose
 * indexes its own are attached to. A child's columns that it inherits keep the defaults and NOT
 * NULL of their own. A materialized view is created without its rows and refreshed after, as
 * {@code pg_dump} does.
 *
 * <p>The snapshot's search path is empty, so that the server names every object with its schema,
 * and nothing a user created under the name of a function or operator of {@code pg_catalog} runs.
 * It reads without row security, so that a table whose policies would hide rows from the user
 * fails an export rather than leaving them out. The functions that write definitions read the
 * catalog as it is then, not as of the snapshot: an export locks its tables first ({@link
 * dev.hoori.db.core.dump.Dump}).
 */
public final class PostgreSqlDefinitions extends DefinitionDialect {

  private static final String CLASS = "'pg_catalog.pg_class'::pg_catalog.regclass";
  private static final String PROC = "'pg_catalog.pg_proc'::pg_catalog.regclass";
  private static final String TYPE = "'pg_catalog.pg_type'::pg_catalog.regclass";
  private static final String ALTER = "ALTER TABLE ";
  private static final String ALTER_ONLY = "ALTER TABLE ONLY ";
  private static final String LIKE_PARENT =
      "CREATE TABLE %s (LIKE %s INCLUDING GENERATED INCLUDING STORAGE INCLUDING COMPRESSION,"
          + " CONSTRAINT %s %s); ";
  private static final String ALTER_COLUMN = " ALTER COLUMN ";
  private static final String USING = " USING ";

  public PostgreSqlDefinitions() {
    // Nothing to set up.
  }

  @Override
  public void begin(Sql sql) throws QueryException {
    try {
      autoCommit(sql, false);
      sql.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY");
      // No SELECT, as the first fixes the snapshot, which an export's lock goes before.
      sql.execute("SET LOCAL search_path = ''");
      sql.execute("SET LOCAL row_security = off");
      sql.execute("SET LOCAL IntervalStyle = 'postgres'");
      sql.execute("SET LOCAL DateStyle = 'ISO, YMD'");
      sql.execute("SET LOCAL extra_float_digits = 3");
    } catch (QueryException e) {
      // Where auto-commit went off, also as an interrupt cut its call short after it did.
      throw Sql.undone(e, () -> {
        if (!autoCommits(sql.connection())) {
          end(sql);
        }
      });
    }
  }

  private static boolean autoCommits(Connection connection) {
    try {
      return connection.getAutoCommit();
    } catch (SQLException _) {
      return false; // a connection that does not tell is ended all the same
    }
  }

  // Rolled back, the transaction takes its settings with it.
  @Override
  public void end(Sql sql) throws QueryException {
    try {
      sql.ending(Journal.ROLLBACK, () -> {
        sql.connection().rollback();
        return null;
      });
    } finally {
      sql.ending(Journal.autoCommit(true), () -> {
        sql.connection().setAutoCommit(true);
        return null;
      });
    }
  }

  private static void autoCommit(Sql sql, boolean on) throws QueryException {
    sql.call(Journal.autoCommit(on), () -> {
      sql.connection().setAutoCommit(on);
      return null;
    });
  }

  // An object as found in the catalog, with its oid.
  private record Found(Listed listed, long oid) {}

  @Override
  public List<Listed> list(Sql sql, Container container) throws QueryException {
    return found(sql, container, true).stream().map(Found::listed).toList();
  }

  // With the sizes of the tables where asked, which waits for a lock another session holds on one.
  private static List<Found> found(Sql sql, Container container, boolean sized)
      throws QueryException {
    var schemas = new ArrayList<Schema>();
    switch (container) {
      case Schema schema -> schemas.add(schema);
      case Database database ->
        schemas.addAll(sql.rows(
            """
            SELECT n.nspname FROM pg_catalog.pg_namespace n
            WHERE n.nspname !~ '^pg_' AND n.nspname <> 'information_schema'
            %s
            ORDER BY n.nspname""".formatted(notOfExtension("pg_catalog.pg_namespace", "n.oid")),
            rows -> new Schema(database, rows.getString(1), false)));
    }
    var found = new ArrayList<Found>();
    for (var schema : schemas) {
      found.addAll(found(sql, schema, sized));
    }
    return found;
  }

  private static List<Found> found(Sql sql, Schema schema, boolean sized) throws QueryException {
    var size =
        sized ? "CASE WHEN c.relkind = 'r' THEN pg_catalog.pg_table_size(c.oid) END" : "NULL";
    var relations =
        sql.rows("""
        SELECT c.oid, c.relname, c.relkind, c.reltuples, %s, c.relispopulated
        FROM pg_catalog.pg_class c
        JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
        WHERE n.nspname = ? AND c.relkind IN ('r', 'p', 'v', 'm', 'S')
        AND NOT EXISTS (SELECT FROM pg_catalog.pg_depend d WHERE d.classid = %s
          AND d.objid = c.oid AND d.objsubid = 0 AND d.deptype IN ('e', 'i'))
        ORDER BY c.relname""".formatted(size, CLASS), rows -> relation(schema, rows), schema.name());
    var routines = sql.rows(
        """
        SELECT p.oid, p.proname, pg_catalog.pg_get_function_identity_arguments(p.oid), p.prokind
        FROM pg_catalog.pg_proc p
        JOIN pg_catalog.pg_namespace n ON n.oid = p.pronamespace
        WHERE n.nspname = ? AND p.prokind IN ('f', 'p')
        %s
        ORDER BY p.proname, 3""".formatted(notOfExtension("pg_catalog.pg_proc", "p.oid")),
        rows -> new Found(
            Listed.of(new Item(
                schema,
                rows.getString(4).equals("p") ? Item.Kind.PROCEDURE : Item.Kind.FUNCTION,
                rows.getString(2),
                rows.getString(3),
                "")),
            rows.getLong(1)),
        schema.name());
    // A partition's triggers come from its table's, which make them.
    var triggers = sql.rows(
        """
        SELECT t.oid, t.tgname, c.relname FROM pg_catalog.pg_trigger t
        JOIN pg_catalog.pg_class c ON c.oid = t.tgrelid
        JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
        WHERE n.nspname = ? AND NOT t.tgisinternal AND t.tgparentid = 0
        ORDER BY c.relname, t.tgname""",
        rows -> new Found(
            Listed.of(
                new Item(schema, Item.Kind.TRIGGER, rows.getString(2), "", rows.getString(3))),
            rows.getLong(1)),
        schema.name());
    var all = new ArrayList<Found>(relations);
    all.addAll(routines);
    all.addAll(triggers);
    var found = new ArrayList<Found>();
    for (var kind : Item.Kind.values()) {
      all.stream().filter(f -> f.listed().item().kind() == kind).forEach(found::add);
    }
    return found;
  }

  // A relation as listed: a table with the server's estimates, which a table never analyzed
  // has as -1 rows; a materialized view with the data of its refresh where it holds rows.
  private static Found relation(Schema schema, ResultSet rows) throws SQLException {
    var relkind = rows.getString(3);
    var kind = switch (relkind) {
      case "v", "m" -> Item.Kind.VIEW;
      case "S" -> Item.Kind.SEQUENCE;
      default -> Item.Kind.TABLE;
    };
    var item = Item.of(schema, kind, rows.getString(2));
    if (relkind.equals("m")) {
      var none = OptionalLong.empty();
      return new Found(new Listed(item, none, none, true, rows.getBoolean(6)), rows.getLong(1));
    }
    if (!relkind.equals("r")) {
      return new Found(Listed.of(item), rows.getLong(1));
    }
    var estimate = rows.getDouble(4);
    var bytes = rows.getLong(5);
    return new Found(
        new Listed(
            item,
            estimate < 0 ? OptionalLong.empty() : OptionalLong.of((long) estimate),
            rows.wasNull() ? OptionalLong.empty() : OptionalLong.of(bytes),
            true,
            true),
        rows.getLong(1));
  }

  private static String notOfExtension(String catalog, String oid) {
    return """
        AND NOT EXISTS (SELECT FROM pg_catalog.pg_depend d
          WHERE d.classid = '%s'::pg_catalog.regclass AND d.objid = %s AND d.deptype = 'e')""".formatted(catalog, oid);
  }

  // What the definitions are read from: the objects of the schemas asked about, by item, and the
  // relations and routines by oid, for what they need.
  private static final class Known {
    final Map<Item, Found> items = new LinkedHashMap<>();
    final Map<Long, Item> relations = new HashMap<>();
    final Map<Long, Item> routines = new HashMap<>();

    void add(Found found) {
      var item = found.listed().item();
      items.put(item, found);
      switch (item.kind()) {
        case TABLE, VIEW, SEQUENCE -> relations.put(found.oid(), item);
        case FUNCTION, PROCEDURE -> routines.put(found.oid(), item);
        case TRIGGER -> {
          // Nothing needs a trigger.
        }
      }
    }
  }

  // The object asked for alone, by its names, where it is there as one of its kind.
  private static Optional<Found> found(Sql sql, Item item) throws QueryException {
    var schema = item.container().name();
    var found = switch (item.kind()) {
      case TABLE, VIEW, SEQUENCE ->
        sql.rows(
            """
            SELECT c.oid FROM pg_catalog.pg_class c
            JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
            WHERE n.nspname = ? AND c.relname = ? AND c.relkind IN (%s)""".formatted(
                    switch (item.kind()) {
                      case TABLE -> "'r', 'p'";
                      case VIEW -> "'v', 'm'";
                      default -> "'S'";
                    }),
            rows -> rows.getLong(1),
            schema,
            item.name());
      case FUNCTION, PROCEDURE ->
        sql.rows(
            """
            SELECT p.oid FROM pg_catalog.pg_proc p
            JOIN pg_catalog.pg_namespace n ON n.oid = p.pronamespace
            WHERE n.nspname = ? AND p.proname = ?
            AND pg_catalog.pg_get_function_identity_arguments(p.oid) = ? AND p.prokind = ?""",
            rows -> rows.getLong(1),
            schema,
            item.name(),
            item.arguments(),
            item.kind() == Item.Kind.PROCEDURE ? "p" : "f");
      case TRIGGER -> sql.rows("""
            SELECT t.oid FROM pg_catalog.pg_trigger t
            JOIN pg_catalog.pg_class c ON c.oid = t.tgrelid
            JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
            WHERE n.nspname = ? AND c.relname = ? AND t.tgname = ? AND NOT t.tgisinternal""", rows -> rows.getLong(1), schema, item.table(), item.name());
    };
    return found.stream().findFirst().map(oid -> new Found(Listed.of(item), oid));
  }

  @Override
  public List<Definition> define(Sql sql, List<Item> items, Mode mode) throws QueryException {
    var known = new Known();
    if (mode == Mode.EXPORT) {
      for (var schema : items.stream().map(Item::container).distinct().toList()) {
        for (var found : found(sql, schema, false)) {
          known.add(found);
        }
      }
    } else {
      for (var item : items) {
        found(sql, item).ifPresent(known::add);
      }
    }
    var chosen = Set.copyOf(items);
    var definitions = new ArrayList<Definition>();
    for (var item : items) {
      var found = known.items.get(item);
      if (found == null) {
        throw QueryException.of(
            QueryException.Failure.NOT_FOUND, item.shown() + " no longer exists");
      }
      var object = new Defining(sql, mode, known, chosen, found, null);
      definitions.add(
          switch (item.kind()) {
            case TABLE -> object.table();
            case VIEW -> object.view();
            case SEQUENCE -> object.sequence();
            case FUNCTION, PROCEDURE -> object.routine();
            case TRIGGER -> object.trigger();
          });
    }
    return definitions;
  }

  @Override
  public Definition copy(Sql sql, Item table, Placement placement) throws QueryException {
    var found = found(sql, table)
        .orElseThrow(() -> QueryException.of(
            QueryException.Failure.NOT_FOUND, table.shown() + " no longer exists"));
    var known = new Known();
    known.add(found);
    return new Defining(sql, Mode.EDIT, known, Set.of(table), found, placement).table();
  }

  /** A statement on a table's copy of a constraint, that table, and the constraint's name. */
  public record OnCopy(long relation, String statement, String constraint) {}

  /**
   * A copy of a table's CHECK that is not enforced which a partition or child enforces: its table,
   * the name of the CHECK, whether the copy is valid, the statement that adds it to its table, and
   * the statements that add it as inherited, before the table's CHECK is added after the rows, and
   * after it.
   */
  public record EnforcedCopy(
      long relation,
      String constraint,
      boolean valid,
      String added,
      List<String> before,
      List<String> after) {}

  /**
   * What adds again, around a table's CHECKs that are not enforced as they are added after the
   * rows, the copies of them that its partitions or children, at any depth, enforce of their own,
   * where no table they inherit from enforces it: added before, the table's merge with them, which
   * keep being enforced, as they are valid or not. Added first, the table's would give them copies
   * that are not enforced. A partition's copy, added to it, comes out of the merge as the table's;
   * a child's comes from a parent of the moment, which it inherits from until the table's CHECK
   * is added, so that it is the child's own no more than in the source.
   *
   * @param table the table's qualified name
   */
  public static List<EnforcedCopy> enforcedCopies(Sql sql, String table) throws QueryException {
    var provider = sql.provider();
    return sql.rows(
        """
        WITH RECURSIVE below (relid) AS (
          SELECT h.inhrelid FROM pg_catalog.pg_inherits h
          WHERE h.inhparent = pg_catalog.to_regclass(?)
          UNION SELECT h.inhrelid FROM pg_catalog.pg_inherits h JOIN below b ON h.inhparent = b.relid)
        SELECT b.relid::pg_catalog.int8,
          pg_catalog.quote_ident(n.nspname) || '.' || pg_catalog.quote_ident(c.relname),
          d.conname, pg_catalog.pg_get_constraintdef(d.oid), c.relispartition OR c.reloftype <> 0,
          pg_catalog.quote_ident(n.nspname) || '.'
            || pg_catalog.quote_ident('hooridb_inherit_' || pg_catalog.left(pg_catalog.md5(
              pg_catalog.quote_ident(n.nspname) || '.' || pg_catalog.quote_ident(c.relname) || '.'
              || pg_catalog.quote_ident(d.conname)), 16)),
          (SELECT pg_catalog.string_agg(pg_catalog.quote_ident(a.attname) || ' '
              || pg_catalog.format_type(a.atttypid, a.atttypmod)
              || CASE WHEN a.attcollation <> ty.typcollation THEN ' COLLATE '
                || pg_catalog.quote_ident(cn.nspname) || '.' || pg_catalog.quote_ident(cl.collname)
                ELSE '' END
              -- generated as the child's, which may differ in its expression
              || CASE a.attgenerated WHEN '' THEN '' ELSE ' GENERATED ALWAYS AS (NULL::'
                || pg_catalog.format_type(a.atttypid, a.atttypmod) || ')'
                || CASE a.attgenerated WHEN 's' THEN ' STORED' ELSE ' VIRTUAL' END END,
              ', ' ORDER BY a.attnum)
            FROM pg_catalog.pg_attribute a
            JOIN pg_catalog.pg_type ty ON ty.oid = a.atttypid
            LEFT JOIN pg_catalog.pg_collation cl ON cl.oid = a.attcollation
            LEFT JOIN pg_catalog.pg_namespace cn ON cn.oid = cl.collnamespace
            WHERE a.attrelid = b.relid AND a.attnum > 0 AND a.attnum = ANY (d.conkey)),
          d.convalidated
        FROM pg_catalog.pg_constraint t
        CROSS JOIN below b
        JOIN pg_catalog.pg_class c ON c.oid = b.relid
        JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
        JOIN pg_catalog.pg_constraint d
          ON d.conrelid = b.relid AND d.contype = 'c' AND d.conname = t.conname
        WHERE t.conrelid = pg_catalog.to_regclass(?) AND t.contype = 'c' AND t.conislocal
        AND NOT t.connoinherit AND pg_catalog.pg_get_constraintdef(t.oid) LIKE '% NOT ENFORCED'
        AND NOT d.conislocal AND pg_catalog.pg_get_constraintdef(d.oid) NOT LIKE '% NOT ENFORCED'
        AND NOT EXISTS (SELECT FROM pg_catalog.pg_inherits h
          JOIN pg_catalog.pg_constraint p
            ON p.conrelid = h.inhparent AND p.contype = 'c' AND p.conname = d.conname
          WHERE h.inhrelid = b.relid AND NOT p.connoinherit
          AND pg_catalog.pg_get_constraintdef(p.oid) NOT LIKE '% NOT ENFORCED')
        ORDER BY 2, 3""",
        rows -> {
          var copy = rows.getString(2);
          var constraint = rows.getString(3);
          var add = " ADD CONSTRAINT " + provider.quote(constraint) + " " + rows.getString(4);
          var added = ALTER + copy + add;
          if (rows.getBoolean(5)) {
            return new EnforcedCopy(
                rows.getLong(1), constraint, rows.getBoolean(8), added, List.of(added), List.of());
          }
          var parent = rows.getString(6);
          var columns = rows.getString(7);
          var literals = provider.dialect().rows();
          // Each a block that runs whole or not at all, so that a table that has the parent's name
          // is neither changed nor dropped: the parent goes only where the copy inherits from it.
          var inherit =
              "BEGIN CREATE TABLE %s (%s); ALTER TABLE %s INHERIT %s; ALTER TABLE %s%s; END"
                  .formatted(parent, columns == null ? "" : columns, copy, parent, parent, add);
          var leave =
              """
              BEGIN IF EXISTS (SELECT FROM pg_catalog.pg_inherits
                WHERE inhrelid = %s::pg_catalog.regclass AND inhparent = pg_catalog.to_regclass(%s))
              THEN ALTER TABLE %s NO INHERIT %s; DROP TABLE %s; END IF; END""".formatted(literals.literal(copy), literals.literal(parent), copy, parent, parent);
          return new EnforcedCopy(
              rows.getLong(1),
              constraint,
              rows.getBoolean(8),
              added,
              List.of("DO " + literals.literal(inherit)),
              List.of("DO " + literals.literal(leave)));
        },
        table,
        table);
  }

  /**
   * What validates again, once a table's NOT NULLs and CHECKs that are not valid are added after
   * the rows, the copies of them that its partitions or children, at any depth, had validated on
   * their own: added, the table's give them copies that are not valid. A NOT NULL's copy is found
   * by its column, as it takes the name of the first constraint that reaches it as the file runs,
   * a CHECK's keeps its own, also below a CHECK that is not enforced, whose copies a partition or
   * child enforces, as they are valid or not, and a constraint that is not inherited has no copies.
   *
   * @param table the table's qualified name
   */
  public static List<OnCopy> revalidations(Sql sql, String table) throws QueryException {
    var provider = sql.provider();
    return sql.rows(
        """
        WITH RECURSIVE below (relid) AS (
          SELECT h.inhrelid FROM pg_catalog.pg_inherits h
          WHERE h.inhparent = pg_catalog.to_regclass(?)
          UNION SELECT h.inhrelid FROM pg_catalog.pg_inherits h JOIN below b ON h.inhparent = b.relid)
        SELECT b.relid::pg_catalog.int8,
          pg_catalog.quote_ident(n.nspname) || '.' || pg_catalog.quote_ident(c.relname),
          t.contype, t.conname, da.attname
        FROM pg_catalog.pg_constraint t
        CROSS JOIN below b
        JOIN pg_catalog.pg_class c ON c.oid = b.relid
        JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
        JOIN pg_catalog.pg_constraint d ON d.conrelid = b.relid AND d.contype = t.contype
        LEFT JOIN pg_catalog.pg_attribute ta
          ON t.contype = 'n' AND ta.attrelid = t.conrelid AND ta.attnum = t.conkey[1]
        LEFT JOIN pg_catalog.pg_attribute da
          ON t.contype = 'n' AND da.attrelid = b.relid AND da.attnum = d.conkey[1]
        WHERE t.conrelid = pg_catalog.to_regclass(?) AND t.conislocal AND NOT t.convalidated
        AND NOT t.connoinherit
        AND d.convalidated AND NOT d.conislocal
        AND (t.contype = 'n' AND da.attname = ta.attname
          OR t.contype = 'c' AND d.conname = t.conname)
        ORDER BY 2, 4""",
        rows -> {
          var of = rows.getString(2);
          var statement = rows.getString(3).equals("n")
              ? validatedNotNull(provider, of, rows.getString(5))
              : ALTER + of + " VALIDATE CONSTRAINT " + provider.quote(rows.getString(4));
          return new OnCopy(rows.getLong(1), statement, rows.getString(4));
        },
        table,
        table);
  }

  // What validates the table's NOT NULL of the column by the name it has as the file runs, that
  // of the constraint that reached it first.
  private static String validatedNotNull(Provider provider, String table, String column) {
    var literals = provider.dialect().rows();
    var relation = literals.literal(table);
    // A literal, not dollar quotes, which a name could end.
    var body = """
        BEGIN EXECUTE pg_catalog.format('ALTER TABLE %%s VALIDATE CONSTRAINT %%I', %s,
          (SELECT co.conname FROM pg_catalog.pg_constraint co
          JOIN pg_catalog.pg_attribute a ON a.attrelid = co.conrelid AND a.attnum = co.conkey[1]
          WHERE co.conrelid = %s::pg_catalog.regclass AND co.contype = 'n' AND a.attname = %s));
        END""".formatted(relation, relation, literals.literal(column));
    return "DO " + literals.literal(body);
  }

  // The definition of one object.
  private static final class Defining {

    private static final String SEQUENCE_OPTIONS = """
        pg_catalog.format_type(s.seqtypid, NULL), s.seqstart, s.seqincrement, s.seqmin, s.seqmax,
        s.seqcache, s.seqcycle""";

    private final Sql sql;
    private final Provider provider;
    private final Mode mode;
    private final Known known;
    private final Set<Item> chosen;
    private final Item item;
    private final String oid;
    private final String name;
    private final Placement placement; // where a copy of the table goes, or null
    private final boolean renamed; // whether it goes under another name than its own

    Defining(Sql sql, Mode mode, Known known, Set<Item> chosen, Found found, Placement placement) {
      this.sql = sql;
      this.provider = sql.provider();
      this.mode = mode;
      this.known = known;
      this.chosen = chosen;
      this.item = found.listed().item();
      this.oid = "'" + found.oid() + "'::pg_catalog.oid";
      this.placement = placement;
      var as = placement == null ? item : placement.into();
      this.name = Rows.qualified(provider, as.container(), as.name());
      this.renamed = placement != null && !placement.into().name().equals(item.name());
    }

    private String literal(String text) {
      return provider.dialect().rows().literal(text);
    }

    private String quote(String name) {
      return provider.quote(name);
    }

    private <T> T one(String query, Sql.Row<T> row) throws QueryException {
      return sql.one(item.shown(), query, row);
    }

    private <T> List<T> rows(String query, Sql.Row<T> row) throws QueryException {
      return sql.rows(query, row);
    }

    private record Relation(
        String persistence,
        String kind,
        String options,
        String partitionKey,
        String bound,
        String comment,
        boolean rowSecurity,
        boolean forceRowSecurity) {}

    private record Parent(long oid, String name) {}

    // Of a foreign key, also the schema and name of the table it refers to, that table as its
    // definition writes it, and its partitions, which hold its rows.
    private record Constraint(
        String name,
        String type,
        String definition,
        long refers,
        boolean valid,
        String referredSchema,
        String referredName,
        String referredAs,
        List<Long> partitions) {}

    // A table's constraints: those that go into its CREATE TABLE, its foreign keys apart, and
    // those that are not valid, which follow its rows.
    private record Constraints(
        List<String> inline,
        List<String> keys,
        List<String> dropKeys,
        List<String> notValid,
        Set<Item> refers) {}

    // A table as CREATE TABLE writes it: its own columns and its constraints but foreign keys; a
    // partition as one of its table, whose columns it has; a child with the tables it inherits.
    Definition table() throws QueryException {
      var relation = one(
          """
          SELECT c.relpersistence, c.relkind, pg_catalog.array_to_string(c.reloptions, ', '),
            CASE WHEN c.relkind = 'p' THEN pg_catalog.pg_get_partkeydef(c.oid) END,
            CASE WHEN c.relispartition THEN pg_catalog.pg_get_expr(c.relpartbound, c.oid) END,
            pg_catalog.obj_description(c.oid, 'pg_class'), c.relrowsecurity, c.relforcerowsecurity
          FROM pg_catalog.pg_class c WHERE c.oid = %s""".formatted(oid),
          rows -> new Relation(
              rows.getString(1),
              rows.getString(2),
              rows.getString(3),
              rows.getString(4),
              rows.getString(5),
              rows.getString(6),
              rows.getBoolean(7),
              rows.getBoolean(8)));
      var parents =
          rows("""
          SELECT i.inhparent, i.inhparent::pg_catalog.regclass::pg_catalog.text
          FROM pg_catalog.pg_inherits i WHERE i.inhrelid = %s ORDER BY i.inhseqno""".formatted(oid), rows -> new Parent(rows.getLong(1), rows.getString(2)));
      if (placement != null) {
        copyable(relation, parents);
      }
      var needs = needs(parents);
      var lines = new ArrayList<String>();
      var serials = new ArrayList<String>();
      var overrides = new ArrayList<String>();
      var comments = new ArrayList<String>();
      var restore = new ArrayList<String>();
      for (var column : columns()) {
        if (column.comment() != null) {
          comments.add("COMMENT ON COLUMN " + name + "." + quote(column.name()) + " IS "
              + literal(column.comment()));
        }
        if (column.local()) {
          lines.add(column(column, restore));
          serials.addAll(serialOptions(column));
        } else {
          overrides.addAll(overridden(column));
        }
      }
      var constraints = constraints(relation.kind().equals("p") ? "" : "ONLY ");
      var statements = new ArrayList<String>();
      statements.add(creating(relation, parents, lines, constraints.inline()));
      statements.addAll(serials);
      statements.addAll(overrides);
      if (relation.comment() != null) {
        statements.add("COMMENT ON TABLE " + name + " IS " + literal(relation.comment()));
      }
      statements.addAll(comments);
      statements.addAll(owned());
      var copied = placement != null;
      var afterRows = copied ? new ArrayList<>(constraints.notValid()) : afterRows(constraints);
      if (copied && relation.rowSecurity()) {
        // On before any row goes in, which without a policy yet lets no other role read the rows;
        // the policies follow them, and FORCE, which would hold the copy's own writes to them.
        statements.add(ALTER_ONLY + name + " ENABLE ROW LEVEL SECURITY");
      }
      afterRows.addAll(security(relation, !copied));
      return new Definition(
          item,
          statements,
          false,
          indexes(),
          constraints.keys(),
          constraints.dropKeys(),
          "DROP TABLE IF EXISTS " + name,
          restore,
          afterRows,
          copied ? Set.of() : needs,
          copied ? Set.of() : constraints.refers());
    }

    // Its constraints that are not valid, around them what adds again the copies that its
    // partitions or children enforce, and after them what validates again those they validated,
    // of the tables the export creates.
    private List<String> afterRows(Constraints constraints) throws QueryException {
      var copies = enforcedCopies(sql, name).stream()
          .filter(copy -> isChosen(copy.relation()))
          .toList();
      var statements = new ArrayList<String>();
      copies.forEach(copy -> statements.addAll(copy.before()));
      statements.addAll(constraints.notValid());
      copies.forEach(copy -> statements.addAll(copy.after()));
      for (var revalidation : revalidations(sql, name)) {
        if (isChosen(revalidation.relation())) {
          statements.add(revalidation.statement());
        }
      }
      return statements;
    }

    // A CHECK it enforces, valid, as inherited from tables that do not, of which a table that the
    // export does not create declares one: the parent that it is created under holds the CHECK,
    // not enforced, which it would take. So it is created under one of the moment too, which
    // enforces it, and leaves it at once; that one has that parent's columns, which it inherits.
    // shortcut: a copy that is not valid stays not enforced, as the rows may break it; one of a
    // partition takes its table's; upgrade when such a table is exported alone.
    private record Under(String constraint, String definition, String parent, String temporary) {}

    private List<Under> enforcedUnder() throws QueryException {
      record Found(Under under, long declaring) {}
      var found = rows(
          """
          WITH RECURSIVE above (relid) AS (
            SELECT h.inhparent FROM pg_catalog.pg_inherits h WHERE h.inhrelid = %1$s
            UNION SELECT h.inhparent FROM pg_catalog.pg_inherits h
            JOIN above a ON h.inhrelid = a.relid)
          SELECT d.conname, pg_catalog.pg_get_constraintdef(d.oid),
            (SELECT h.inhparent::pg_catalog.regclass::pg_catalog.text
              FROM pg_catalog.pg_inherits h
              JOIN pg_catalog.pg_constraint p
                ON p.conrelid = h.inhparent AND p.contype = 'c' AND p.conname = d.conname
              WHERE h.inhrelid = d.conrelid AND NOT p.connoinherit
              ORDER BY h.inhseqno LIMIT 1),
            pg_catalog.quote_ident(n.nspname) || '.'
              || pg_catalog.quote_ident('hooridb_inherit_' || pg_catalog.left(pg_catalog.md5(
                pg_catalog.quote_ident(n.nspname) || '.' || pg_catalog.quote_ident(c.relname)
                || '.' || pg_catalog.quote_ident(d.conname)), 16)),
            t.conrelid::pg_catalog.int8
          FROM pg_catalog.pg_constraint d
          JOIN pg_catalog.pg_class c ON c.oid = d.conrelid
          JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
          JOIN pg_catalog.pg_constraint t
            ON t.contype = 'c' AND t.conname = d.conname AND t.conislocal AND NOT t.connoinherit
            AND pg_catalog.pg_get_constraintdef(t.oid) LIKE '%% NOT ENFORCED'
          JOIN above a ON a.relid = t.conrelid
          WHERE d.conrelid = %1$s AND d.contype = 'c' AND NOT d.conislocal AND d.convalidated
          AND NOT c.relispartition AND c.reloftype = 0
          AND NOT EXISTS (SELECT FROM pg_catalog.pg_inherits h
            JOIN pg_catalog.pg_constraint p
              ON p.conrelid = h.inhparent AND p.contype = 'c' AND p.conname = d.conname
            WHERE h.inhrelid = d.conrelid AND NOT p.connoinherit
            AND pg_catalog.pg_get_constraintdef(p.oid) NOT LIKE '%% NOT ENFORCED')
          ORDER BY 1""".formatted(oid),
          rows -> new Found(
              new Under(rows.getString(1), rows.getString(2), rows.getString(3), rows.getString(4)),
              rows.getLong(5)));
      // Where one of them is there already: those the export creates add theirs after the rows.
      var under = new ArrayList<Under>();
      for (var each : found) {
        if (!isChosen(each.declaring()) && !under.contains(each.under())) {
          under.add(each.under());
        }
      }
      return under;
    }

    // The CREATE TABLE, under the parents of the moment that it needs, if any: in a block then,
    // which runs whole or not at all, so that a table that has the name of one of them is neither
    // inherited from nor dropped.
    private String creating(
        Relation relation, List<Parent> parents, List<String> lines, List<String> constraints)
        throws QueryException {
      var under = placement == null ? enforcedUnder() : List.<Under>of();
      if (under.isEmpty()) {
        return created(relation, parents, lines, constraints);
      }
      var inheriting = new ArrayList<>(parents);
      under.forEach(parent -> inheriting.add(new Parent(0, parent.temporary())));
      var create = created(relation, inheriting, lines, constraints);
      return "DO " + literal(createdUnder(create, under));
    }

    private String createdUnder(String create, List<Under> under) {
      var block = new StringBuilder("BEGIN ");
      for (var parent : under) {
        // As the parent's in all that the columns of two parents must agree in.
        block.append(LIKE_PARENT.formatted(
            parent.temporary(), parent.parent(), quote(parent.constraint()), parent.definition()));
      }
      block.append(create).append("; ");
      for (var parent : under) {
        block.append("%s%s NO INHERIT %s; DROP TABLE %s; "
            .formatted(ALTER, name, parent.temporary(), parent.temporary()));
      }
      return block.append("END").toString();
    }

    private boolean isChosen(long relation) {
      var of = known.relations.get(relation);
      return of != null && chosen.contains(of);
    }

    // What the table needs before it: what its definition names, and the tables it inherits from.
    private Set<Item> needs(List<Parent> parents) throws QueryException {
      var needs = new HashSet<>(needs(CLASS, true));
      for (var parent : parents) {
        var of = known.relations.get(parent.oid());
        if (of != null) {
          needs.add(of);
        }
      }
      return needs;
    }

    // A copy creates a table alone: not one of partitions or of tables it inherits from.
    private void copyable(Relation relation, List<Parent> parents) throws QueryException {
      String why = null;
      if (relation.kind().equals("p")) {
        why = " is partitioned";
      } else if (relation.bound() != null) {
        why = " is a partition";
      } else if (!parents.isEmpty()) {
        why = " inherits from another table";
      }
      if (why != null) {
        throw QueryException.of(
            QueryException.Failure.OTHER,
            item.name() + why + ", which a copy does not create: create it in the target first.");
      }
    }

    private record Policy(
        String name,
        boolean permissive,
        String command,
        String roles,
        String using,
        String check) {}

    // Row security as the table has it, and its policies; without turning it on where it is on
    // already.
    private List<String> security(Relation relation, boolean enable) throws QueryException {
      var statements = new ArrayList<String>();
      if (enable && relation.rowSecurity()) {
        statements.add(ALTER_ONLY + name + " ENABLE ROW LEVEL SECURITY");
      }
      if (relation.forceRowSecurity()) {
        statements.add(ALTER_ONLY + name + " FORCE ROW LEVEL SECURITY");
      }
      var policies = rows(
          """
          SELECT p.polname, p.polpermissive, p.polcmd,
            (SELECT pg_catalog.string_agg(CASE WHEN u.role = 0 THEN 'PUBLIC'
                ELSE pg_catalog.quote_ident(pg_catalog.pg_get_userbyid(u.role)) END, ', '
                ORDER BY u.n)
              FROM pg_catalog.unnest(p.polroles) WITH ORDINALITY u(role, n)),
            pg_catalog.pg_get_expr(p.polqual, p.polrelid),
            pg_catalog.pg_get_expr(p.polwithcheck, p.polrelid)
          FROM pg_catalog.pg_policy p WHERE p.polrelid = %s ORDER BY p.polname""".formatted(oid),
          rows -> new Policy(
              rows.getString(1),
              rows.getBoolean(2),
              rows.getString(3),
              rows.getString(4),
              rows.getString(5),
              rows.getString(6)));
      for (var policy : policies) {
        var create = new StringBuilder("CREATE POLICY ")
            .append(quote(policy.name()))
            .append(" ON ")
            .append(name)
            .append(policy.permissive() ? " AS PERMISSIVE" : " AS RESTRICTIVE")
            .append(" FOR ")
            .append(
                switch (policy.command()) {
                  case "r" -> "SELECT";
                  case "a" -> "INSERT";
                  case "w" -> "UPDATE";
                  case "d" -> "DELETE";
                  default -> "ALL";
                })
            .append(" TO ")
            .append(policy.roles());
        if (policy.using() != null) {
          create.append(" USING (").append(policy.using()).append(')');
        }
        if (policy.check() != null) {
          create.append(" WITH CHECK (").append(policy.check()).append(')');
        }
        statements.add(create.toString());
      }
      return statements;
    }

    // Those that a partition or a child has from its table come with it. A NOT NULL that is not
    // valid, of PostgreSQL 18, is one of them, which its column does not say.
    private Constraints constraints(String only) throws QueryException {
      var constraints = rows(
          """
          SELECT co.conname, co.contype, pg_catalog.pg_get_constraintdef(co.oid), co.confrelid,
            co.convalidated, rn.nspname, rc.relname,
            pg_catalog.quote_ident(rn.nspname) || '.' || pg_catalog.quote_ident(rc.relname),
            CASE WHEN co.contype = 'f' THEN ARRAY(
              SELECT pt.relid::pg_catalog.oid::pg_catalog.int8
              FROM pg_catalog.pg_partition_tree(co.confrelid) pt WHERE pt.relid <> co.confrelid)
            END
          FROM pg_catalog.pg_constraint co
          LEFT JOIN pg_catalog.pg_class rc ON rc.oid = co.confrelid
          LEFT JOIN pg_catalog.pg_namespace rn ON rn.oid = rc.relnamespace
          WHERE co.conrelid = %s
          AND (co.contype IN ('p', 'u', 'c', 'x', 'f') OR co.contype = 'n' AND NOT co.convalidated)
          AND co.conislocal
          ORDER BY co.contype = 'f', co.contype = 'c', co.conname""".formatted(oid),
          rows -> new Constraint(
              rows.getString(1),
              rows.getString(2),
              rows.getString(3),
              rows.getLong(4),
              rows.getBoolean(5),
              rows.getString(6),
              rows.getString(7),
              rows.getString(8),
              longs(rows.getArray(9))));
      var inline = new ArrayList<String>();
      var keys = new ArrayList<String>();
      var dropKeys = new ArrayList<String>();
      var notValid = new ArrayList<String>();
      var refers = new HashSet<Item>();
      for (var constraint : constraints) {
        var definition = placement == null ? constraint.definition() : copied(constraint);
        var named = unnamed(constraint)
            ? definition
            : "CONSTRAINT " + quote(constraint.name()) + " " + definition;
        // Added NOT VALID, as its definition says, to the table and what inherits it.
        if (!constraint.valid()) {
          notValid.add(ALTER + name + " ADD " + named);
        } else if (!constraint.type().equals("f")) {
          inline.add(named);
        } else {
          keys.add(ALTER + only + name + " ADD " + named);
        }
        if (!constraint.type().equals("f")) {
          continue;
        }
        dropKeys.add("ALTER TABLE IF EXISTS " + only + name + " DROP CONSTRAINT IF EXISTS "
            + quote(constraint.name()));
        refers.addAll(referred(constraint));
      }
      return new Constraints(inline, keys, dropKeys, notValid, refers);
    }

    // The tables of the export that a foreign key refers to: its table, and the partitions of a
    // partitioned one, whose rows go in with them, so that the table comes after them too.
    private List<Item> referred(Constraint constraint) {
      var referred = new ArrayList<>(constraint.partitions());
      referred.add(constraint.refers());
      return referred.stream()
          .map(known.relations::get)
          .filter(Objects::nonNull)
          .toList();
    }

    private static List<Long> longs(Array array) throws SQLException {
      return array == null ? List.of() : List.of((Long[]) array.getArray());
    }

    // Whether the copy's constraint goes without its name: where the table goes under another,
    // or where the constraint makes an index whose name another relation of the target's schema
    // has.
    private boolean unnamed(Constraint constraint) {
      return renamed
          || placement != null
              && "pux".contains(constraint.type())
              && placement.taken(constraint.name());
    }

    // A foreign key's definition for the copy, which refers to the table of the target that the
    // placement says, where the table it refers to is of the copied table's schema.
    private String copied(Constraint constraint) throws QueryException {
      var definition = constraint.definition();
      if (!constraint.type().equals("f")) {
        return definition;
      }
      var written = ") REFERENCES " + constraint.referredAs() + "(";
      var at = columnsEnd(definition);
      if (at < 0 || !definition.startsWith(written, at)) {
        throw QueryException.of(
            QueryException.Failure.OTHER,
            "The foreign key " + constraint.name() + " of " + item.name()
                + " is written in a way that a copy does not know.");
      }
      var to = constraint.referredAs();
      if (constraint.referredSchema().equals(item.container().name())) {
        var named = constraint.referredName().equals(item.name())
            ? placement.into().name()
            : placement.name(constraint.referredName());
        to = Rows.qualified(provider, placement.into().container(), named);
      }
      return definition.substring(0, at) + ") REFERENCES " + to + "("
          + definition.substring(at + written.length());
    }

    // Where the column list of a foreign key's definition ends, at its parenthesis, past quoted
    // names that may hold any text; -1 where it is not written so.
    static int columnsEnd(String definition) {
      var head = "FOREIGN KEY (";
      if (!definition.startsWith(head)) {
        return -1;
      }
      var quoted = false;
      for (var i = head.length(); i < definition.length(); i++) {
        var c = definition.charAt(i);
        if (c == '"') {
          quoted = !quoted; // a doubled quote within a name turns it off and on again
        } else if (c == ')' && !quoted) {
          return i;
        }
      }
      return -1;
    }

    // The CREATE TABLE itself.
    private String created(
        Relation relation, List<Parent> parents, List<String> lines, List<String> constraints) {
      var create = new StringBuilder("CREATE ");
      if (relation.persistence().equals("u")) {
        create.append("UNLOGGED ");
      }
      create.append("TABLE ").append(name);
      if (relation.bound() != null && !parents.isEmpty()) {
        // A partition's columns are its table's.
        create.append(" PARTITION OF ").append(parents.getFirst().name());
        if (!constraints.isEmpty()) {
          create.append(" (\n    ").append(String.join(",\n    ", constraints)).append("\n)");
        }
        create.append(' ').append(relation.bound());
      } else {
        var all = new ArrayList<>(lines);
        all.addAll(constraints);
        create.append(" (");
        if (!all.isEmpty()) {
          create.append("\n    ").append(String.join(",\n    ", all)).append('\n');
        }
        create.append(')');
        if (!parents.isEmpty()) {
          create
              .append(" INHERITS (")
              .append(parents.stream().map(Parent::name).collect(Collectors.joining(", ")))
              .append(')');
        }
      }
      if (relation.partitionKey() != null) {
        create.append(" PARTITION BY ").append(relation.partitionKey());
      }
      if (relation.options() != null && !relation.options().isEmpty()) {
        create.append(" WITH (").append(relation.options()).append(')');
      }
      return create.toString();
    }

    // A column as CREATE TABLE writes it; an identity column's value goes into what restores.
    private String column(Column column, List<String> restore) throws QueryException {
      var serial = placement == null ? null : serial(column);
      if (serial != null) {
        // NOT NULL, which serial adds, is dropped after where the column has none.
        return quote(column.name()) + " " + serial + (column.notNull() ? " NOT NULL" : "");
      }
      var line = new StringBuilder(quote(column.name())).append(' ').append(column.type());
      if (column.collation() != null) {
        line.append(" COLLATE ").append(column.collation());
      }
      if (!column.generated().isEmpty()) {
        line.append(" GENERATED ALWAYS AS (")
            .append(column.expression())
            .append(column.generated().equals("v") ? ") VIRTUAL" : ") STORED");
      } else if (!column.identity().isEmpty()) {
        line.append(identity(column, restore));
      } else if (column.expression() != null) {
        line.append(" DEFAULT ").append(column.expression());
      }
      if (column.notNull()) {
        line.append(" NOT NULL");
      }
      return line.toString();
    }

    // An identity column's GENERATED … AS IDENTITY, with its sequence's options; its sequence's
    // value goes into what restores, but of a copy, whose own sequence the server names.
    private String identity(Column column, List<String> restore) throws QueryException {
      var line = new StringBuilder(
              column.identity().equals("a") ? " GENERATED ALWAYS" : " GENERATED BY DEFAULT")
          .append(" AS IDENTITY");
      if (column.sequence() != null && placement != null) {
        line.append(" (").append(identityOptions(column.sequence()).strip()).append(')');
      } else if (column.sequence() != null) {
        line.append(" (SEQUENCE NAME ")
            .append(column.sequence())
            .append(identityOptions(column.sequence()))
            .append(')');
        restore.add(value(column.sequence()));
      }
      return line.toString();
    }

    // What a column that the table inherits has of its own, which its table's gives it otherwise:
    // another default, or none, NOT NULL, and another expression of a generated column, which a
    // partition or a child may have since PostgreSQL 17. Identity comes with the column.
    private List<String> overridden(Column column) {
      if (!column.identity().isEmpty()) {
        return List.of();
      }
      var alter = ALTER_ONLY + name + ALTER_COLUMN + quote(column.name());
      var statements = new ArrayList<String>();
      if (!Objects.equals(column.expression(), column.inheritedDefault())) {
        statements.add(expressionOverridden(alter, column));
      }
      if (column.notNull() && !column.inheritedNotNull()) {
        statements.add(alter + " SET NOT NULL");
      }
      return statements;
    }

    private static String expressionOverridden(String alter, Column column) {
      if (!column.generated().isEmpty()) {
        return alter + " SET EXPRESSION AS (" + column.expression() + ")";
      }
      return column.expression() == null
          ? alter + " DROP DEFAULT"
          : alter + " SET DEFAULT " + column.expression();
    }

    // Of a column that counts by a sequence of its own, as serial makes it, the type that makes
    // the copy's so, a sequence in its own schema; null for any other.
    private String serial(Column column) {
      if (column.serial() == null
          || !column.identity().isEmpty()
          || !column.generated().isEmpty()
          || column.collation() != null
          || !("nextval(" + literal(column.serial()) + "::regclass)").equals(column.expression())) {
        return null;
      }
      return switch (column.type()) {
        case "smallint" -> "smallserial";
        case "integer" -> "serial";
        case "bigint" -> "bigserial";
        default -> null;
      };
    }

    // What follows the CREATE TABLE of a column made serial for the copy: its NOT NULL dropped
    // where the source's column has none, and its sequence's options as the source's has them,
    // where they are not those serial gives it, set on the sequence the server named.
    private List<String> serialOptions(Column column) throws QueryException {
      var serial = placement == null ? null : serial(column);
      if (serial == null) {
        return List.of();
      }
      var statements = new ArrayList<String>();
      if (!column.notNull()) {
        statements.add(ALTER_ONLY + name + ALTER_COLUMN + quote(column.name()) + " DROP NOT NULL");
      }
      var options = identityOptions(column.serial());
      var most = switch (serial) {
        case "smallserial" -> Short.MAX_VALUE;
        case "serial" -> Integer.MAX_VALUE;
        default -> Long.MAX_VALUE;
      };
      var given = " START WITH 1 INCREMENT BY 1 MINVALUE 1 MAXVALUE " + most + " CACHE 1 NO CYCLE";
      if (options != null && !options.equals(given)) {
        statements.add(
            "DO $copy$ BEGIN EXECUTE 'ALTER SEQUENCE ' || pg_catalog.pg_get_serial_sequence("
                + literal(name) + ", " + literal(column.name()) + ") || "
                + literal(options + " RESTART") + "; END $copy$");
      }
      return statements;
    }

    private String identityOptions(String sequence) throws QueryException {
      return one("""
          SELECT %s FROM pg_catalog.pg_sequence s
          WHERE s.seqrelid = pg_catalog.to_regclass(%s)""".formatted(SEQUENCE_OPTIONS, literal(sequence)), rows -> options(rows, false));
    }

    // The sequences that its columns own, where they go too.
    private List<String> owned() throws QueryException {
      return sql.some("""
          SELECT d.objid, a.attname FROM pg_catalog.pg_depend d
          JOIN pg_catalog.pg_class s ON s.oid = d.objid AND s.relkind = 'S'
          JOIN pg_catalog.pg_attribute a ON a.attrelid = d.refobjid AND a.attnum = d.refobjsubid
          WHERE d.classid = %1$s AND d.refclassid = %1$s AND d.refobjid = %2$s
          AND d.deptype = 'a'
          ORDER BY a.attnum""".formatted(CLASS, oid), rows -> {
        var column = quote(rows.getString(2));
        return Optional.ofNullable(known.relations.get(rows.getLong(1)))
            .filter(chosen::contains)
            .map(sequence -> "ALTER SEQUENCE "
                + Rows.qualified(provider, sequence.container(), sequence.name())
                + " OWNED BY " + name + "." + column);
      });
    }

    private record Column(
        String name,
        String type,
        boolean notNull,
        String expression,
        String identity,
        String generated,
        String collation,
        String comment,
        boolean local,
        String sequence,
        boolean inheritedNotNull,
        String inheritedDefault,
        String serial) {}

    // Of a column the table inherits, also whether a table it inherits it from has it NOT NULL,
    // and the default it has there, one that has one first. A column is NOT NULL only by a valid
    // constraint: one that is not follows the rows, as the table's other constraints that are not.
    // A parent's that is not valid does not stand for the table's own, which the parent's merges
    // with as it follows the rows.
    private List<Column> columns() throws QueryException {
      return rows(
          """
          SELECT a.attname, pg_catalog.format_type(a.atttypid, a.atttypmod),
            a.attnotnull AND NOT EXISTS (SELECT FROM pg_catalog.pg_constraint nn
              WHERE nn.conrelid = a.attrelid AND nn.contype = 'n' AND nn.conkey[1] = a.attnum
              AND NOT nn.convalidated),
            pg_catalog.pg_get_expr(d.adbin, d.adrelid), a.attidentity, a.attgenerated,
            CASE WHEN a.attcollation <> t.typcollation AND a.attcollation <> 0 THEN
              (SELECT pg_catalog.quote_ident(cn.nspname) || '.'
                || pg_catalog.quote_ident(co.collname)
              FROM pg_catalog.pg_collation co
              JOIN pg_catalog.pg_namespace cn ON cn.oid = co.collnamespace
              WHERE co.oid = a.attcollation) END,
            pg_catalog.col_description(a.attrelid, a.attnum), a.attislocal,
            CASE WHEN a.attidentity <> '' THEN pg_catalog.pg_get_serial_sequence(
              a.attrelid::pg_catalog.regclass::pg_catalog.text, a.attname) END,
            CASE WHEN NOT a.attislocal THEN EXISTS (SELECT FROM pg_catalog.pg_inherits h
              JOIN pg_catalog.pg_attribute pa
                ON pa.attrelid = h.inhparent AND pa.attname = a.attname
              WHERE h.inhrelid = a.attrelid AND pa.attnotnull
              AND NOT (EXISTS (SELECT FROM pg_catalog.pg_constraint pn
                  WHERE pn.conrelid = pa.attrelid AND pn.contype = 'n'
                  AND pn.conkey[1] = pa.attnum AND NOT pn.convalidated)
                AND EXISTS (SELECT FROM pg_catalog.pg_constraint cn
                  WHERE cn.conrelid = a.attrelid AND cn.contype = 'n'
                  AND cn.conkey[1] = a.attnum AND cn.conislocal))) END,
            CASE WHEN NOT a.attislocal THEN (
              SELECT pg_catalog.pg_get_expr(pd.adbin, pd.adrelid) FROM pg_catalog.pg_inherits h
              JOIN pg_catalog.pg_attribute pa
                ON pa.attrelid = h.inhparent AND pa.attname = a.attname
              LEFT JOIN pg_catalog.pg_attrdef pd
                ON pd.adrelid = pa.attrelid AND pd.adnum = pa.attnum
              WHERE h.inhrelid = a.attrelid
              ORDER BY pd.adbin IS NULL, h.inhseqno LIMIT 1) END,
            CASE WHEN a.attidentity = '' AND d.adbin IS NOT NULL THEN
              pg_catalog.pg_get_serial_sequence(
                a.attrelid::pg_catalog.regclass::pg_catalog.text, a.attname) END
          FROM pg_catalog.pg_attribute a
          JOIN pg_catalog.pg_type t ON t.oid = a.atttypid
          LEFT JOIN pg_catalog.pg_attrdef d ON d.adrelid = a.attrelid AND d.adnum = a.attnum
          WHERE a.attrelid = %s AND a.attnum > 0 AND NOT a.attisdropped
          ORDER BY a.attnum""".formatted(oid),
          rows -> new Column(
              rows.getString(1),
              rows.getString(2),
              rows.getBoolean(3),
              rows.getString(4),
              rows.getString(5),
              rows.getString(6),
              rows.getString(7),
              rows.getString(8),
              rows.getBoolean(9),
              rows.getString(10),
              rows.getBoolean(11),
              rows.getString(12),
              rows.getString(13)));
    }

    // An index as its table has it; of a partition, the index of its table's it is a partition
    // of, and that table, or null and 0; its tablespace where it is not the database's default.
    private record Index(
        String definition,
        String name,
        String parent,
        long parentTable,
        String tablespace,
        String own,
        String tableAs) {}

    // The indexes that no constraint makes. A partitioned table's is created on it alone, and is
    // valid once each partition's is attached to it, as pg_dump does: a partition's that is one of
    // its table's is attached where that table goes too, and where it does not, the partition gets
    // it from the table it is created on.
    private List<String> indexes() throws QueryException {
      var indexes = rows(
          """
          SELECT pg_catalog.pg_get_indexdef(i.indexrelid),
            pg_catalog.quote_ident(n.nspname) || '.' || pg_catalog.quote_ident(ic.relname),
            (SELECT pg_catalog.quote_ident(pn.nspname) || '.' || pg_catalog.quote_ident(pc.relname)
              FROM pg_catalog.pg_inherits h
              JOIN pg_catalog.pg_class pc ON pc.oid = h.inhparent
              JOIN pg_catalog.pg_namespace pn ON pn.oid = pc.relnamespace
              WHERE h.inhrelid = i.indexrelid),
            (SELECT pi.indrelid FROM pg_catalog.pg_inherits h
              JOIN pg_catalog.pg_index pi ON pi.indexrelid = h.inhparent
              WHERE h.inhrelid = i.indexrelid),
            (SELECT t.spcname FROM pg_catalog.pg_tablespace t WHERE t.oid = ic.reltablespace),
            pg_catalog.quote_ident(ic.relname),
            (SELECT pg_catalog.quote_ident(tn.nspname) || '.' || pg_catalog.quote_ident(tc.relname)
              FROM pg_catalog.pg_class tc
              JOIN pg_catalog.pg_namespace tn ON tn.oid = tc.relnamespace
              WHERE tc.oid = i.indrelid)
          FROM pg_catalog.pg_index i
          JOIN pg_catalog.pg_class ic ON ic.oid = i.indexrelid
          JOIN pg_catalog.pg_namespace n ON n.oid = ic.relnamespace
          WHERE i.indrelid = %s
          AND NOT EXISTS (SELECT FROM pg_catalog.pg_constraint co
            WHERE co.conindid = i.indexrelid AND co.conrelid = i.indrelid
            AND co.contype IN ('p', 'u', 'x'))
          ORDER BY ic.relname""".formatted(oid),
          rows -> new Index(
              rows.getString(1),
              rows.getString(2),
              rows.getString(3),
              rows.getLong(4),
              rows.getString(5),
              rows.getString(6),
              rows.getString(7)));
      var statements = new ArrayList<String>();
      for (var index : indexes) {
        if (placement != null) {
          statements.add(copied(index));
        } else if (index.parent() == null) {
          statements.add(index.definition());
          // Its definition leaves out its tablespace, which a change on this server keeps, as it
          // does the view's own; an export leaves it to the server that reads it.
          if (mode == Mode.EDIT && index.tablespace() != null) {
            statements.add(
                "ALTER INDEX " + index.name() + " SET TABLESPACE " + quote(index.tablespace()));
          }
        } else if (known.relations.containsKey(index.parentTable())
            && chosen.contains(known.relations.get(index.parentTable()))) {
          statements.add(index.definition());
          statements.add("ALTER INDEX " + index.parent() + " ATTACH PARTITION " + index.name());
        }
      }
      return statements;
    }

    // An index's definition for the copy, on the copy's table: without its name where the table
    // goes under another, which the server then names.
    private String copied(Index index) throws QueryException {
      var definition = index.definition();
      for (var head : List.of("CREATE UNIQUE INDEX ", "CREATE INDEX ")) {
        var written = head + index.own() + " ON " + index.tableAs() + USING;
        if (definition.startsWith(written)) {
          var unnamed = renamed || placement.taken(unquoted(index.own()));
          return head + (unnamed ? "" : index.own() + " ") + "ON " + name + USING
              + definition.substring(written.length());
        }
      }
      throw QueryException.of(
          QueryException.Failure.OTHER,
          "The index " + index.own() + " of " + item.name()
              + " is written in a way that a copy does not know.");
    }

    // A name as quote_ident wrote it, without its quotes.
    private static String unquoted(String name) {
      return name.startsWith("\"") && name.endsWith("\"") && name.length() > 1
          ? name.substring(1, name.length() - 1).replace("\"\"", "\"")
          : name;
    }

    private record View(
        String kind,
        String options,
        String definition,
        String comment,
        boolean populated,
        String tablespace) {}

    private record ViewColumn(String name, String comment, String fallback) {}

    // A materialized view without its rows, which its refresh gives after the tables' rows where
    // it has any; one never refreshed stays so. Its columns' comments follow it, and a view's
    // columns' defaults once every object is there, as one may name an object created after it;
    // for a change on this server, a materialized view keeps its access method and tablespace,
    // and its indexes theirs, which an export leaves to the server that reads it.
    Definition view() throws QueryException {
      var view = one(
          """
          SELECT c.relkind, pg_catalog.array_to_string(c.reloptions, ', '),
            pg_catalog.pg_get_viewdef(c.oid), pg_catalog.obj_description(c.oid, 'pg_class'),
            c.relispopulated,
            (SELECT t.spcname FROM pg_catalog.pg_tablespace t WHERE t.oid = c.reltablespace)
          FROM pg_catalog.pg_class c WHERE c.oid = %s""".formatted(oid),
          rows -> new View(
              rows.getString(1),
              rows.getString(2),
              rows.getString(3),
              rows.getString(4),
              rows.getBoolean(5),
              rows.getString(6)));
      var materialized = view.kind().equals("m");
      var statements = new ArrayList<String>();
      statements.add(createView(view, materialized));
      var kind = materialized ? "MATERIALIZED VIEW " : "VIEW ";
      if (view.comment() != null) {
        statements.add("COMMENT ON " + kind + name + " IS " + literal(view.comment()));
      }
      var columns = viewColumns();
      statements.addAll(columnComments(columns));
      return new Definition(
          item,
          statements,
          false,
          materialized ? indexes() : List.of(),
          List.of(),
          defaultsDropped(columns),
          "DROP " + kind + "IF EXISTS " + name,
          materialized && view.populated()
              ? List.of("REFRESH MATERIALIZED VIEW " + name)
              : List.of(),
          columnDefaults(columns),
          needs(CLASS, false),
          Set.of());
    }

    // The CREATE of the view, a materialized one without its rows.
    private String createView(View view, boolean materialized) throws QueryException {
      var edit = mode == Mode.EDIT;
      var create = new StringBuilder(materialized ? "CREATE MATERIALIZED VIEW " : "CREATE VIEW ")
          .append(name);
      if (materialized && edit) {
        method().ifPresent(method -> create.append(USING).append(quote(method)));
      }
      if (view.options() != null && !view.options().isEmpty()) {
        create.append(" WITH (").append(view.options()).append(')');
      }
      if (materialized && edit && view.tablespace() != null) {
        create.append(" TABLESPACE ").append(quote(view.tablespace()));
      }
      create.append(" AS\n").append(withoutTerminator(view.definition()));
      if (materialized) {
        create.append("\n  WITH NO DATA");
      }
      return create.toString();
    }

    // The comments of the view's columns.
    private List<String> columnComments(List<ViewColumn> columns) {
      var statements = new ArrayList<String>();
      for (var column : columns) {
        if (column.comment() != null) {
          statements.add("COMMENT ON COLUMN " + name + "." + quote(column.name()) + " IS "
              + literal(column.comment()));
        }
      }
      return statements;
    }

    // The defaults of the view's columns.
    private List<String> columnDefaults(List<ViewColumn> columns) {
      var statements = new ArrayList<String>();
      for (var column : columns) {
        if (column.fallback() != null) {
          statements.add("ALTER VIEW " + name + ALTER_COLUMN + quote(column.name())
              + " SET DEFAULT " + column.fallback());
        }
      }
      return statements;
    }

    // What takes the defaults off the view where it exists, before the drops, as one may name a
    // view that is dropped before it: of a column it has, as one of another version may lack it.
    private List<String> defaultsDropped(List<ViewColumn> columns) {
      var statements = new ArrayList<String>();
      for (var column : columns) {
        if (column.fallback() != null) {
          statements.add("DO $hooridb$ BEGIN ALTER VIEW IF EXISTS " + name + ALTER_COLUMN
              + quote(column.name()) + " DROP DEFAULT; EXCEPTION WHEN undefined_column THEN"
              + " NULL; END $hooridb$");
        }
      }
      return statements;
    }

    // The view's columns that have a comment or a default.
    private List<ViewColumn> viewColumns() throws QueryException {
      return rows(
          """
          SELECT a.attname, pg_catalog.col_description(a.attrelid, a.attnum),
            pg_catalog.pg_get_expr(d.adbin, d.adrelid)
          FROM pg_catalog.pg_attribute a
          LEFT JOIN pg_catalog.pg_attrdef d ON d.adrelid = a.attrelid AND d.adnum = a.attnum
          WHERE a.attrelid = %s AND a.attnum > 0 AND NOT a.attisdropped
          AND (d.adbin IS NOT NULL
            OR pg_catalog.col_description(a.attrelid, a.attnum) IS NOT NULL)
          ORDER BY a.attnum""".formatted(oid),
          rows -> new ViewColumn(rows.getString(1), rows.getString(2), rows.getString(3)));
    }

    // The table access method of the materialized view, which servers before 12 do not have.
    private Optional<String> method() throws QueryException {
      try {
        if (sql.connection().getMetaData().getDatabaseMajorVersion() < 12) {
          return Optional.empty();
        }
      } catch (SQLException _) {
        return Optional.empty();
      }
      return Optional.ofNullable(one("""
          SELECT a.amname FROM pg_catalog.pg_class c
          LEFT JOIN pg_catalog.pg_am a ON a.oid = c.relam WHERE c.oid = %s""".formatted(oid), rows -> rows.getString(1)));
    }

    private record Sequence(String options, String comment) {}

    Definition sequence() throws QueryException {
      var sequence = one(
          """
          SELECT %s, pg_catalog.obj_description(s.seqrelid, 'pg_class')
          FROM pg_catalog.pg_sequence s WHERE s.seqrelid = %s""".formatted(SEQUENCE_OPTIONS, oid),
          rows -> new Sequence(options(rows, true), rows.getString(8)));
      var statements = new ArrayList<String>();
      statements.add("CREATE SEQUENCE " + name + sequence.options());
      if (sequence.comment() != null) {
        statements.add("COMMENT ON SEQUENCE " + name + " IS " + literal(sequence.comment()));
      }
      return new Definition(
          item,
          statements,
          false,
          List.of(),
          List.of(),
          List.of(),
          "DROP SEQUENCE IF EXISTS " + name,
          List.of(value(name)),
          List.of(),
          Set.of(),
          Set.of());
    }

    // The statement that gives the sequence the value it has now.
    private String value(String sequence) throws QueryException {
      return one(
          "SELECT last_value, is_called FROM " + sequence,
          rows -> "SELECT pg_catalog.setval(" + literal(sequence) + ", " + rows.getString(1) + ", "
              + rows.getBoolean(2) + ")");
    }

    private record Routine(String definition, String comment) {}

    Definition routine() throws QueryException {
      var routine =
          one("""
          SELECT pg_catalog.pg_get_functiondef(p.oid), pg_catalog.obj_description(p.oid, 'pg_proc')
          FROM pg_catalog.pg_proc p WHERE p.oid = %s""".formatted(oid), rows -> new Routine(rows.getString(1), rows.getString(2)));
      var kind = item.kind() == Item.Kind.PROCEDURE ? "PROCEDURE " : "FUNCTION ";
      var signature = name + "(" + item.arguments() + ")";
      var statements = new ArrayList<String>();
      statements.add(routine.definition().strip());
      if (routine.comment() != null) {
        statements.add("COMMENT ON " + kind + signature + " IS " + literal(routine.comment()));
      }
      return new Definition(
          item,
          statements,
          false,
          List.of(),
          List.of(),
          List.of(),
          "DROP " + kind + "IF EXISTS " + signature,
          List.of(),
          List.of(),
          needs(PROC, true),
          Set.of());
    }

    private record Trigger(String definition, String enabled, long function, long table) {}

    Definition trigger() throws QueryException {
      var trigger = one(
          """
          SELECT pg_catalog.pg_get_triggerdef(t.oid), t.tgenabled, t.tgfoid, t.tgrelid
          FROM pg_catalog.pg_trigger t WHERE t.oid = %s""".formatted(oid),
          rows ->
              new Trigger(rows.getString(1), rows.getString(2), rows.getLong(3), rows.getLong(4)));
      var table = Rows.qualified(provider, item.container(), item.table());
      var statements = new ArrayList<String>();
      statements.add(trigger.definition());
      // Created enabled in origin mode, as the catalog's O.
      var enabling = switch (trigger.enabled()) {
        case "D" -> " DISABLE TRIGGER ";
        case "R" -> " ENABLE REPLICA TRIGGER ";
        case "A" -> " ENABLE ALWAYS TRIGGER ";
        default -> "";
      };
      if (!enabling.isEmpty()) {
        statements.add(ALTER + table + enabling + quote(item.name()));
      }
      var needs = new HashSet<Item>();
      var function = known.routines.get(trigger.function());
      if (function != null) {
        needs.add(function);
      }
      var on = known.relations.get(trigger.table());
      if (on != null) {
        needs.add(on);
      }
      return new Definition(
          item,
          statements,
          false,
          List.of(),
          List.of(),
          List.of(),
          "DROP TRIGGER IF EXISTS " + quote(item.name()) + " ON " + table,
          List.of(),
          List.of(),
          needs,
          Set.of());
    }

    // What the object needs, as its own rows of pg_depend name it, and those of its view's rules,
    // its columns' defaults where its creation sets them and its constraints but foreign keys:
    // relations, routines, and a relation by its row type. A view's defaults follow once every
    // object is there, so what they name does not order its creation.
    private Set<Item> needs(String own, boolean defaults) throws QueryException {
      if (mode == Mode.EDIT) {
        return Set.of();
      }
      var attrdef = defaults ? """

            OR (d.classid = 'pg_catalog.pg_attrdef'::pg_catalog.regclass AND d.objid IN
              (SELECT a.oid FROM pg_catalog.pg_attrdef a WHERE a.adrelid = %5$s))""" : "";
      var refs = rows(
          """
          SELECT DISTINCT d.refclassid = %2$s,
            CASE WHEN d.refclassid = %3$s THEN t.typrelid ELSE d.refobjid END
          FROM pg_catalog.pg_depend d
          LEFT JOIN pg_catalog.pg_type t ON t.oid = d.refobjid AND d.refclassid = %3$s
          WHERE d.deptype = 'n' AND d.refclassid IN (%1$s, %2$s, %3$s)
          AND ((d.classid = %4$s AND d.objid = %5$s)
            OR (d.classid = 'pg_catalog.pg_rewrite'::pg_catalog.regclass AND d.objid IN
              (SELECT r.oid FROM pg_catalog.pg_rewrite r WHERE r.ev_class = %5$s))%6$s
            OR (d.classid = 'pg_catalog.pg_constraint'::pg_catalog.regclass AND d.objid IN
              (SELECT c.oid FROM pg_catalog.pg_constraint c WHERE c.conrelid = %5$s
                AND c.contype <> 'f')))""".formatted(
                  CLASS, PROC, TYPE, own, oid, attrdef.formatted(CLASS, PROC, TYPE, own, oid)),
          rows -> {
            var by = rows.getBoolean(1) ? known.routines : known.relations;
            var ref = by.get(rows.getLong(2));
            return ref == null ? item : ref;
          });
      var needs = new HashSet<>(refs);
      needs.remove(item);
      return needs;
    }

    // A sequence's options as CREATE SEQUENCE writes them, its type only where asked: an identity
    // column's sequence has its column's.
    private static String options(ResultSet rows, boolean type) throws SQLException {
      return (type ? " AS " + rows.getString(1) : "")
          + " START WITH " + rows.getString(2)
          + " INCREMENT BY " + rows.getString(3)
          + " MINVALUE " + rows.getString(4)
          + " MAXVALUE " + rows.getString(5)
          + " CACHE " + rows.getString(6)
          + (rows.getBoolean(7) ? " CYCLE" : " NO CYCLE");
    }

    private static String withoutTerminator(String sql) {
      var trimmed = sql.strip();
      return trimmed.endsWith(";") ? trimmed.substring(0, trimmed.length() - 1) : trimmed;
    }
  }
}
