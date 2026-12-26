package dev.hoori.db.core.dialect;

import static dev.hoori.db.core.connection.Capability.CONNECTION_PER_DATABASE;
import static dev.hoori.db.core.connection.Capability.ERROR_POSITION;
import static dev.hoori.db.core.connection.Capability.EXPLAIN;
import static dev.hoori.db.core.connection.Capability.EXPLAIN_ANALYZE;
import static dev.hoori.db.core.connection.Capability.EXPLAIN_JSON;
import static dev.hoori.db.core.connection.Capability.IDENTITY_OVERRIDE;
import static dev.hoori.db.core.connection.Capability.SCHEMAS;
import static dev.hoori.db.core.connection.Capability.TRANSACTIONAL_DDL;
import static dev.hoori.db.core.dialect.Reflection.call;
import static dev.hoori.db.core.dialect.Since.always;
import static dev.hoori.db.core.dialect.Since.since;
import static dev.hoori.db.core.dialect.Words.union;
import static dev.hoori.db.core.dialect.Words.words;

import dev.hoori.db.core.catalog.Column;
import dev.hoori.db.core.catalog.Database;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.connect.ConnectionException;
import dev.hoori.db.core.connect.TlsSocketFactory;
import dev.hoori.db.core.connection.Capability;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.connection.Tls;
import dev.hoori.db.core.data.Field;
import dev.hoori.db.core.data.Kind;
import dev.hoori.db.core.data.PostgreSqlRows;
import dev.hoori.db.core.data.Rows;
import dev.hoori.db.core.data.RowsDialect;
import dev.hoori.db.core.definition.DefinitionDialect;
import dev.hoori.db.core.definition.PostgreSqlDefinitions;
import dev.hoori.db.core.definition.PostgreSqlViews;
import dev.hoori.db.core.definition.TableDialect;
import dev.hoori.db.core.definition.ViewDialect;
import dev.hoori.db.core.driver.Driver;
import dev.hoori.db.core.dump.DumpDialect;
import dev.hoori.db.core.dump.PostgreSqlDump;
import dev.hoori.db.core.execution.Failure;
import dev.hoori.db.core.execution.Status;
import dev.hoori.db.core.execution.Transaction;
import dev.hoori.db.core.log.Journal;
import dev.hoori.db.core.log.Outcome;
import dev.hoori.db.core.log.Purpose;
import dev.hoori.db.core.monitor.ServerSession;
import dev.hoori.db.core.nullability.NullabilityDialect;
import dev.hoori.db.core.nullability.PostgreSqlNullability;
import dev.hoori.db.core.query.Query;
import dev.hoori.db.core.query.QueryException;
import dev.hoori.db.core.sql.Reads;
import dev.hoori.db.core.types.PostgreSqlTypes;
import dev.hoori.db.core.types.TypesDialect;
import java.io.IOException;
import java.io.Reader;
import java.lang.reflect.InvocationTargetException;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.IntStream;

/** PostgreSQL, with pgjdbc. */
public final class PostgreSql implements Dialect {

  public static final PostgreSql INSTANCE = new PostgreSql();

  private static final String DRIVER_NAME = "postgresql";
  private static final String DOUBLE_PRECISION = "double precision";
  private static final String VARCHAR = "varchar";
  private static final String TIMESTAMP = "timestamp";

  private final Map<Capability, Since> capabilities = Map.of(
      SCHEMAS, always(),
      CONNECTION_PER_DATABASE, always(),
      TRANSACTIONAL_DDL, always(),
      ERROR_POSITION, always(),
      EXPLAIN, always("EXPLAIN "),
      EXPLAIN_JSON, since(9, 0, 0, "EXPLAIN (FORMAT JSON) "),
      EXPLAIN_ANALYZE, since(7, 2, 0, "EXPLAIN ANALYZE "),
      IDENTITY_OVERRIDE, since(10, 0, 0, null));
  private final Driver driver = new Driver("org.postgresql", DRIVER_NAME, "org.postgresql.Driver");
  private final ConnectDialect connecting = new Connect();
  private final CatalogDialect catalog = new Catalog();
  private final ErrorDialect errors = new Errors();
  private final PlanDialect plan = new Plan();
  private final RoutineDialect routines = new PostgreSqlRoutines();
  private final SyntaxDialect syntax = new Syntax();
  private final ClientDialect client = new Client();
  private final SessionDialect session = new Session();
  private final RowsDialect rows = new PostgreSqlRows();
  private final DefinitionDialect definitions = new PostgreSqlDefinitions();
  private final ViewDialect views = new PostgreSqlViews();
  private final DumpDialect dump = new PostgreSqlDump();
  private final MonitorDialect monitor = new Monitor();
  private final TransferDialect transfer = new Transfer();
  private final FindDialect find = new Find();
  private final TypesDialect types = new PostgreSqlTypes();
  private final NullabilityDialect nullability = new PostgreSqlNullability();

  private PostgreSql() {}

  @Override
  public String displayName() {
    return "PostgreSQL";
  }

  @Override
  public String storedName() {
    return DRIVER_NAME;
  }

  @Override
  public int defaultPort() {
    return 5432;
  }

  @Override
  public Map<Capability, Since> capabilities() {
    return capabilities;
  }

  @Override
  public Driver driver() {
    return driver;
  }

  @Override
  public String driverName() {
    return "PostgreSQL JDBC";
  }

  @Override
  public ConnectDialect connecting() {
    return connecting;
  }

  @Override
  public CatalogDialect catalog() {
    return catalog;
  }

  @Override
  public ErrorDialect errors() {
    return errors;
  }

  @Override
  public PlanDialect plan() {
    return plan;
  }

  @Override
  public RoutineDialect routines() {
    return routines;
  }

  @Override
  public SyntaxDialect syntax() {
    return syntax;
  }

  @Override
  public ClientDialect client() {
    return client;
  }

  @Override
  public SessionDialect session() {
    return session;
  }

  @Override
  public RowsDialect rows() {
    return rows;
  }

  @Override
  public MonitorDialect monitor() {
    return monitor;
  }

  @Override
  public DefinitionDialect definitions() {
    return definitions;
  }

  @Override
  public TableDialect tables() {
    return TableDialect.POSTGRES;
  }

  @Override
  public ViewDialect views() {
    return views;
  }

  @Override
  public TransferDialect transfer() {
    return transfer;
  }

  // psql, and pgjdbc's copy API.
  static final class Client implements ClientDialect {

    // pg_dump since 17.6 writes these around a dump: they have psql refuse the meta-commands
    // between them, which a run of a file never runs anyway.
    private static final Set<String> SKIPPED = Set.of("restrict", "unrestrict");

    @Override
    public boolean backslashCommands() {
      return true;
    }

    @Override
    public Set<String> skippedCommands() {
      return SKIPPED;
    }

    // BEGIN, START TRANSACTION, COMMIT and END, ABORT and ROLLBACK, but to a savepoint, and
    // PREPARE TRANSACTION, which ends it as well.
    @Override
    public boolean controlsTransaction(List<String> words) {
      if (words.isEmpty()) {
        return false;
      }
      return switch (words.getFirst()) {
        case "begin", "start", "commit", "end", "abort" -> true;
        case "rollback" -> !words.contains("to");
        case "prepare" -> words.size() > 1 && words.get(1).equals("transaction");
        default -> false;
      };
    }

    // COPY … FROM STDIN, as psql reads it: the first FROM names the source, and a later one is
    // of its WHERE.
    @Override
    public boolean copiesFromClient(String first, Supplier<List<String>> words) {
      if (!first.equals("copy")) {
        return false;
      }
      var all = words.get();
      int from = all.indexOf("from");
      return from >= 0 && from + 1 < all.size() && all.get(from + 1).equals("stdin");
    }

    @Override
    public String endOfRows() {
      return "\\.";
    }

    @Override
    public long copyIn(Connection connection, String sql, Reader rows)
        throws SQLException, IOException {
      try {
        var manager = call(connection, "getCopyAPI");
        return (Long) manager
            .getClass()
            .getMethod("copyIn", String.class, Reader.class)
            .invoke(manager, sql, rows);
      } catch (InvocationTargetException e) {
        switch (e.getCause()) {
          case SQLException failure -> throw failure;
          case IOException failure -> throw failure;
          case RuntimeException failure -> throw failure;
          case Error failure -> throw failure;
          default -> throw new SQLException(e.getCause());
        }
      } catch (ReflectiveOperationException e) {
        throw new SQLException("This version of pgjdbc has no copy API: " + e.getMessage(), e);
      }
    }
  }

  @Override
  public FindDialect find() {
    return find;
  }

  @Override
  public DumpDialect dump() {
    return dump;
  }

  @Override
  public TypesDialect types() {
    return types;
  }

  @Override
  public NullabilityDialect nullability() {
    return nullability;
  }

  // pgjdbc.
  static final class Connect implements ConnectDialect {

    private static final String PGJDBC_FACTORY = "org.postgresql.core.v3.ConnectionFactoryImpl";
    private static final String PGJDBC_PLUGINS =
        "org.postgresql.core.v3.AuthenticationPluginManager";

    // DefaultJavaSSLFactory checks the chain against the JVM's trust store, where the driver's
    // own factory reads a root.crt from the user's PostgreSQL folder; verify-full still has the
    // driver check the host name.
    private static final String SSL_MODE = "sslmode";
    private static final Map<Tls, Map<String, String>> TLS_PROPERTIES = Map.of(
        Tls.OFF, Map.of(SSL_MODE, "disable"),
        Tls.ENCRYPTED, Map.of(SSL_MODE, "require"),
        Tls.VERIFIED,
            Map.of(
                SSL_MODE, "verify-full", "sslfactory", "org.postgresql.ssl.DefaultJavaSSLFactory"));

    @Override
    public String scheme() {
      return DRIVER_NAME;
    }

    @Override
    public String ipv6(String address) {
      return address;
    }

    @Override
    public Map<String, String> tls(Tls tls) {
      return TLS_PROPERTIES.get(tls);
    }

    @Override
    public boolean usesSslSocketFactory() {
      return true;
    }

    @Override
    public Map<String, String> tlsWithFactory(Tls tls, String token) {
      if (tls == Tls.OFF) {
        return tls(Tls.OFF);
      }
      // Under VERIFIED, TlsSocketFactory enforces HTTPS hostname verification against the real
      // target host during startHandshake(); verify-ca avoids redundant check against 127.0.0.1.
      var mode = tls == Tls.VERIFIED ? "verify-ca" : "require";
      return Map.of(
          SSL_MODE,
          mode,
          "sslfactory",
          TlsSocketFactory.class.getName(),
          TlsSocketFactory.ARG_PROPERTY,
          token);
    }

    // A moment as text alone, in the session's zone as the server writes it: pgjdbc writes one it
    // took in binary in the JVM's zone.
    @Override
    public Map<String, String> properties() {
      return Map.of("binaryTransferDisable", "TIMESTAMPTZ");
    }

    @Override
    public Optional<String> databaseProperty() {
      return Optional.empty();
    }

    @Override
    public String readOnly() {
      return "SET SESSION CHARACTERISTICS AS TRANSACTION READ ONLY";
    }

    // RESET ALL and DISCARD ALL put the session's default back as the server's configuration has
    // it; a later transaction takes that default.
    @Override
    public Set<String> readWrite() {
      return Set.of(
          "default_transaction_read_only",
          "transaction_read_only",
          "read write",
          "reset all",
          "discard all");
    }

    // PostgreSQL's loginTimeout is not one of them: it leaves its own thread behind, waiting on a
    // server that never answers.
    @Override
    public Map<String, String> timeouts(Duration timeout) {
      // In whole seconds, and 0 would mean none.
      var seconds = String.valueOf(Math.max(1, (timeout.toMillis() + 999) / 1000));
      return Map.of("connectTimeout", seconds, "socketTimeout", seconds);
    }

    @Override
    public ConnectionException.Failure refusal(
        SQLException e, String state, String message, boolean tls) {
      return switch (state) {
        case "3D000" -> ConnectionException.Failure.NO_SUCH_DATABASE;
        case "08004" -> pgjdbcRefusal(e);
        default -> ConnectionException.Failure.OTHER;
      };
    }

    // pgjdbc's own refusal of many kinds, with translated messages; where it was raised tells them
    // apart: the answer to its request for TLS, or the lack of a password when the server asks for
    // one. An authentication method it does not know is neither.
    private static ConnectionException.Failure pgjdbcRefusal(SQLException e) {
      if (raisedIn(e, PGJDBC_FACTORY, "enableSSL")) {
        return ConnectionException.Failure.TLS_UNAVAILABLE;
      }
      if (raisedIn(e, PGJDBC_FACTORY, "lambda$doAuthentication$")
          || raisedIn(e, PGJDBC_PLUGINS, "lambda$withEncodedPassword$")) {
        return ConnectionException.Failure.LOGIN_REFUSED;
      }
      return ConnectionException.Failure.OTHER;
    }

    // Whether the exception was made in the class, by the method or one whose name starts so.
    private static boolean raisedIn(Throwable t, String type, String method) {
      var trace = t.getStackTrace();
      return trace.length > 0
          && trace[0].getClassName().equals(type)
          && trace[0].getMethodName().startsWith(method);
    }

    // PostgreSQL opens the database named after the user where none is given.
    @Override
    public boolean defaultDatabaseIsUser() {
      return true;
    }
  }

  static final class Catalog implements CatalogDialect {

    private static final String WITH_TZ = " with time zone";
    private static final String WITHOUT_TZ = " without time zone";

    // PostgreSQL's operators, functions and types are named with their schema, so that what a user
    // has created under the same names, with a better match or earlier in the search path, is
    // never what runs.
    private static final String EQ = " OPERATOR(pg_catalog.=) ";

    // The schema n by its name, and the relation c by its name or names.
    private static final String IN_SCHEMA = " WHERE n.nspname" + EQ + "?";
    private static final String AND_NAME = " AND c.relname" + EQ;
    private static final String BY_NAME = "c.relname, ";

    // Tables, partitioned and foreign tables, views and materialized views; not indexes,
    // sequences, composite types or TOAST tables.
    private static final String PG_KINDS = EQ + "ANY ('{r,p,f,v,m}'::pg_catalog.\"char\"[])";

    // The schema n of the relation c.
    private static final String JOIN_SCHEMA =
        " JOIN pg_catalog.pg_namespace n ON n.oid" + EQ + "c.relnamespace";

    // A table or view of the kinds above by the names of its schema and its own.
    private static final String NAMED = IN_SCHEMA + AND_NAME + "? AND c.relkind" + PG_KINDS;

    // Whether a domain in the chain of the column's type, a domain over a domain included, says
    // NOT NULL; only of a table, as a view's outer join can give a domain's column NULL all the
    // same.
    private static final String DOMAIN_NOT_NULL = "WITH RECURSIVE d (base, required) AS ("
        + "SELECT t.typbasetype, t.typnotnull FROM pg_catalog.pg_type t"
        + " WHERE t.oid" + EQ + "a.atttypid"
        + " UNION ALL SELECT t.typbasetype, t.typnotnull FROM pg_catalog.pg_type t"
        + " JOIN d ON t.oid" + EQ + "d.base)"
        + " SELECT FROM d WHERE d.required";

    @Override
    public List<String> searchPath(String user) {
      return user.isEmpty() ? List.of("public") : List.of(user, "public");
    }

    @Override
    public String databases() {
      return "SELECT datname, datistemplate FROM pg_catalog.pg_database ORDER BY datname";
    }

    @Override
    public Database database(ResultSet rows) throws SQLException {
      return new Database(rows.getString(1), rows.getBoolean(2));
    }

    @Override
    public boolean systemDatabase(String name) {
      throw new UnsupportedOperationException("System databases come from pg_database");
    }

    @Override
    public String schemas() {
      return "SELECT nspname FROM pg_catalog.pg_namespace ORDER BY nspname";
    }

    // Names that start with pg_ are kept for the server: pg_toast, pg_temp_3 and the like.
    @Override
    public boolean systemSchema(String name) {
      return name.startsWith("pg_") || name.equals("information_schema");
    }

    @Override
    public String tables() {
      return "SELECT c.relname, c.relkind FROM pg_catalog.pg_class c"
          + JOIN_SCHEMA
          + IN_SCHEMA + " AND c.relkind" + PG_KINDS + " ORDER BY c.relname";
    }

    @Override
    public String containerExists() {
      return "SELECT 1 FROM pg_catalog.pg_namespace WHERE nspname" + EQ + "?";
    }

    @Override
    public String allTables() {
      return "SELECT n.nspname, c.relname, c.relkind FROM pg_catalog.pg_class c"
          + JOIN_SCHEMA
          + " WHERE c.relkind" + PG_KINDS
          // The system's schemas, as schemas() tells them: pg_ before the name, or this one.
          + " AND pg_catalog.left(n.nspname, 3) OPERATOR(pg_catalog.<>) 'pg_'"
          + " AND n.nspname OPERATOR(pg_catalog.<>) 'information_schema'"
          + " ORDER BY n.nspname, c.relname";
    }

    @Override
    public String columns() {
      return columnsQuery("", NAMED, "a.attnum");
    }

    @Override
    public String columnsOf(int tables) {
      return columnsQuery(BY_NAME, namedMany(tables), "c.relname, a.attnum");
    }

    private static String columnsQuery(String prefix, String where, String order) {
      return """
          SELECT %sa.attname, pg_catalog.format_type(a.atttypid, a.atttypmod),
            NOT a.attnotnull AND NOT (c.relkind OPERATOR(pg_catalog.=) ANY ('{r,p}'::pg_catalog."char"[])
              AND EXISTS (%s)),
            (SELECT k.n FROM pg_catalog.pg_index i,
                pg_catalog.unnest(i.indkey) WITH ORDINALITY k (attnum, n)
              WHERE i.indrelid OPERATOR(pg_catalog.=) c.oid AND i.indisprimary
                AND k.attnum OPERATOR(pg_catalog.=) a.attnum
                AND k.n OPERATOR(pg_catalog.<=) i.indnkeyatts),
            CASE WHEN a.attgenerated OPERATOR(pg_catalog.=) '' AND a.attidentity OPERATOR(pg_catalog.=) ''
              THEN pg_catalog.pg_get_expr(d.adbin, d.adrelid) END,
            EXISTS (SELECT FROM pg_catalog.pg_collation co
              WHERE co.oid OPERATOR(pg_catalog.=) a.attcollation AND NOT co.collisdeterministic)
          FROM pg_catalog.pg_class c
          JOIN pg_catalog.pg_namespace n ON n.oid OPERATOR(pg_catalog.=) c.relnamespace
          JOIN pg_catalog.pg_attribute a ON a.attrelid OPERATOR(pg_catalog.=) c.oid
          LEFT JOIN pg_catalog.pg_attrdef d
            ON d.adrelid OPERATOR(pg_catalog.=) a.attrelid AND d.adnum OPERATOR(pg_catalog.=) a.attnum%s
            AND a.attnum OPERATOR(pg_catalog.>) 0 AND NOT a.attisdropped
          ORDER BY %s""".formatted(prefix, DOMAIN_NOT_NULL, where, order);
    }

    @Override
    public String tableExists() {
      return "SELECT 1 FROM pg_catalog.pg_class c" + JOIN_SCHEMA + NAMED;
    }

    // conparentid = 0 skips inherited and internal copies on partitions so a key on or to a
    // partitioned table is listed once.
    @Override
    public String foreignKeys() {
      return foreignKeysQuery(
          "",
          "((n.nspname" + EQ + "?" + AND_NAME + "?) OR (fn.nspname" + EQ + "? AND fc.relname" + EQ
              + "?))",
          "con.conname, n.nspname, c.relname, k.ord");
    }

    @Override
    public String outgoingKeysOf(int tables) {
      return foreignKeysQuery(
          BY_NAME,
          "n.nspname" + EQ + "?" + AND_NAME + anyNames(tables),
          "c.relname, con.conname, n.nspname, c.relname, k.ord");
    }

    private static String foreignKeysQuery(String prefix, String filter, String order) {
      return """
          SELECT %scon.conname, n.nspname, c.relname, fn.nspname, fc.relname,
            ra.attname, fa.attname, %s, %s, FALSE
          FROM pg_catalog.pg_constraint con
          JOIN pg_catalog.pg_class c ON c.oid OPERATOR(pg_catalog.=) con.conrelid
          JOIN pg_catalog.pg_namespace n ON n.oid OPERATOR(pg_catalog.=) c.relnamespace
          JOIN pg_catalog.pg_class fc ON fc.oid OPERATOR(pg_catalog.=) con.confrelid
          JOIN pg_catalog.pg_namespace fn ON fn.oid OPERATOR(pg_catalog.=) fc.relnamespace
          CROSS JOIN LATERAL ROWS FROM (
            pg_catalog.unnest(con.conkey), pg_catalog.unnest(con.confkey))
            WITH ORDINALITY AS k (rattnum, fattnum, ord)
          JOIN pg_catalog.pg_attribute ra ON ra.attrelid OPERATOR(pg_catalog.=) con.conrelid
            AND ra.attnum OPERATOR(pg_catalog.=) k.rattnum
          JOIN pg_catalog.pg_attribute fa ON fa.attrelid OPERATOR(pg_catalog.=) con.confrelid
            AND fa.attnum OPERATOR(pg_catalog.=) k.fattnum
          WHERE con.contype OPERATOR(pg_catalog.=) 'f'
            AND con.conparentid OPERATOR(pg_catalog.=) 0::pg_catalog.oid
            AND %s
          ORDER BY %s""".formatted(
              prefix, action("con.confupdtype"), action("con.confdeltype"), filter, order);
    }

    private static String action(String column) {
      return "CASE"
          + " WHEN " + column + EQ + "'a' THEN 'NO ACTION'"
          + " WHEN " + column + EQ + "'r' THEN 'RESTRICT'"
          + " WHEN " + column + EQ + "'c' THEN 'CASCADE'"
          + " WHEN " + column + EQ + "'n' THEN 'SET NULL'"
          + " WHEN " + column + EQ + "'d' THEN 'SET DEFAULT'"
          + " END";
    }

    // Key columns only (up to indnkeyatts, omitting INCLUDE columns); ordinary columns use their
    // unquoted attname while expression key parts (attnum = 0) come from pg_get_indexdef, as text,
    // which a name would cut at 63 bytes. Not yet valid indexes count, as psql's \d shows them,
    // but as partial ones do, a unique one of them names not every row once.
    @Override
    public String indexes() {
      return indexesQuery("", NAMED, "i.indisprimary DESC, ic.relname, k.pos");
    }

    @Override
    public String indexesOf(int tables) {
      return indexesQuery(
          BY_NAME, namedMany(tables), "c.relname, i.indisprimary DESC, ic.relname, k.pos");
    }

    private static String indexesQuery(String prefix, String where, String order) {
      return """
          SELECT %sic.relname,
            COALESCE(a.attname::pg_catalog.text,
              pg_catalog.pg_get_indexdef(i.indexrelid, k.pos::pg_catalog.int4, true)),
            i.indisunique, i.indisprimary, i.indpred IS NOT NULL OR NOT i.indisvalid
          FROM pg_catalog.pg_index i
          JOIN pg_catalog.pg_class c ON c.oid OPERATOR(pg_catalog.=) i.indrelid
          JOIN pg_catalog.pg_namespace n ON n.oid OPERATOR(pg_catalog.=) c.relnamespace
          JOIN pg_catalog.pg_class ic ON ic.oid OPERATOR(pg_catalog.=) i.indexrelid
          CROSS JOIN LATERAL pg_catalog.unnest(i.indkey) WITH ORDINALITY AS k (attnum, pos)
          LEFT JOIN pg_catalog.pg_attribute a ON a.attrelid OPERATOR(pg_catalog.=) i.indrelid
            AND a.attnum OPERATOR(pg_catalog.=) k.attnum
            AND k.attnum OPERATOR(pg_catalog.>) 0%s
            AND k.pos OPERATOR(pg_catalog.<=) i.indnkeyatts
            AND i.indislive
          ORDER BY %s""".formatted(prefix, where, order);
    }

    private static String namedMany(int tables) {
      return IN_SCHEMA + AND_NAME + anyNames(tables) + " AND c.relkind" + PG_KINDS;
    }

    private static String anyNames(int tables) {
      if (tables < 1) {
        throw new IllegalArgumentException("tables must be at least 1, was " + tables);
      }
      var placeholders = new StringBuilder("ANY (ARRAY[?");
      for (int i = 1; i < tables; i++) {
        placeholders.append(", ?");
      }
      return placeholders.append("]::pg_catalog.text[])").toString();
    }

    @Override
    public boolean restrictIsNoAction() {
      return false;
    }

    // pg_attribute lists every column, whatever the user's privileges.
    @Override
    public boolean listsPrivilegedColumnsOnly() {
      return false;
    }

    @Override
    public String shortType(String type) {
      if (type == null || type.isEmpty()) {
        return type;
      }
      int end = type.length();
      while (end >= 2 && type.charAt(end - 2) == '[' && type.charAt(end - 1) == ']') {
        end -= 2;
      }
      var base = type.substring(0, end);
      var shortened = shortenBase(base);
      return shortened == null ? type : shortened + type.substring(end);
    }

    private static String shortenBase(String base) {
      if (base.equals(DOUBLE_PRECISION)) {
        return "float8";
      }
      var prefixed = replaceType(base, "character varying", VARCHAR);
      if (prefixed == null) {
        prefixed = replaceType(base, "character", "char");
      }
      if (prefixed == null) {
        prefixed = replaceType(base, "bit varying", "varbit");
      }
      if (prefixed != null) {
        return prefixed;
      }
      if (base.endsWith(WITH_TZ)) {
        var head = base.substring(0, base.length() - WITH_TZ.length());
        var tz = replaceType(head, TIMESTAMP, "timestamptz");
        return tz != null ? tz : replaceType(head, "time", "timetz");
      }
      if (base.endsWith(WITHOUT_TZ)) {
        var head = base.substring(0, base.length() - WITHOUT_TZ.length());
        return matchesType(head, TIMESTAMP) || matchesType(head, "time") ? head : null;
      }
      return null;
    }

    private static String replaceType(String type, String from, String to) {
      return matchesType(type, from) ? to + type.substring(from.length()) : null;
    }

    private static boolean matchesType(String type, String name) {
      return type.equals(name) || (type.startsWith(name + "(") && type.endsWith(")"));
    }
  }

  static final class Errors implements ErrorDialect {

    @Override
    public Set<String> states(Condition condition) {
      return switch (condition) {
        case ACCESS_DENIED -> Set.of("42501");
        // PostgreSQL's undefined table, column and schema.
        case NOT_FOUND -> Set.of("42P01", "42703", "3F000");
        // PostgreSQL's undefined column.
        case COLUMN_GONE -> Set.of("42703");
        // PostgreSQL's query_canceled.
        case CANCELLED -> Set.of("57014");
        // PostgreSQL's statement timeout, which a cancel from another session shares, and
        // lock_not_available, of lock_timeout and NOWAIT.
        case TIMEOUT -> Set.of("57014", "55P03");
        // PostgreSQL's read_only_sql_transaction.
        case READ_ONLY -> Set.of("25006");
        case ROUTINE_DENIED, TIME_LIMIT, CONSTRAINT, VALUE, NO_SUCH_SESSION -> Set.of();
      };
    }

    // PostgreSQL's code is the SQLSTATE.
    @Override
    public Set<Integer> codes(Condition condition) {
      return Set.of();
    }

    @Override
    public Failure failure(
        Failure.Kind kind, SQLException e, String message, String state, int code) {
      var server = serverError(e);
      if (server == null) {
        return new Failure(kind, message, state, code, 0, "", 0, 0, "", "", "", "");
      }
      return new Failure(
          kind,
          server.message(),
          state,
          code,
          server.position(),
          server.internalQuery(),
          server.internalPosition(),
          0,
          "",
          server.detail(),
          server.hint(),
          server.context());
    }

    /** The parts of a PostgreSQL error, as pgjdbc's ServerErrorMessage has them. */
    private record ServerError(
        String message,
        int position,
        String internalQuery,
        int internalPosition,
        String detail,
        String hint,
        String context) {}

    /**
     * pgjdbc's parts of the error, of which its message holds only some, worded in the JVM's
     * locale.
     */
    private static ServerError serverError(SQLException e) {
      try {
        var server = call(e, "getServerErrorMessage");
        if (server == null) {
          return null;
        }
        return new ServerError(
            text(call(server, "getMessage")),
            (int) call(server, "getPosition"),
            text(call(server, "getInternalQuery")),
            (int) call(server, "getInternalPosition"),
            text(call(server, "getDetail")),
            text(call(server, "getHint")),
            text(call(server, "getWhere")));
      } catch (ReflectiveOperationException | RuntimeException _) {
        return null;
      }
    }

    private static String text(Object value) {
      return value == null ? "" : value.toString();
    }
  }

  static final class Plan implements PlanDialect {

    @Override
    public String beginReadOnly() {
      return "BEGIN READ ONLY";
    }

    @Override
    public String beginReadWrite() {
      return "BEGIN READ WRITE"; // whatever default_transaction_read_only says
    }

    @Override
    public String rollback() {
      return "ROLLBACK";
    }

    @Override
    public String commit() {
      return "COMMIT";
    }

    @Override
    public boolean rollsBackWrites() {
      return true;
    }

    // A function outside the system's schemas that the planner evaluates, immutable or stable, in
    // a language that can call other code, as one that calls dblink_exec, unless an extension
    // owns it.
    @Override
    public String callsOut() {
      return "SELECT 1 FROM pg_catalog.pg_proc p"
          + " JOIN pg_catalog.pg_namespace n ON n.oid OPERATOR(pg_catalog.=) p.pronamespace"
          + " JOIN pg_catalog.pg_language l ON l.oid OPERATOR(pg_catalog.=) p.prolang"
          + " WHERE p.provolatile OPERATOR(pg_catalog.<>) 'v'"
          + " AND n.nspname OPERATOR(pg_catalog.<>) 'pg_catalog'"
          + " AND n.nspname OPERATOR(pg_catalog.<>) 'information_schema'"
          + " AND l.lanname OPERATOR(pg_catalog.<>) 'c'"
          + " AND l.lanname OPERATOR(pg_catalog.<>) 'internal'"
          + " AND NOT EXISTS (SELECT 1 FROM pg_catalog.pg_depend d"
          + " WHERE d.classid OPERATOR(pg_catalog.=) 'pg_catalog.pg_proc'::pg_catalog.regclass"
          + " AND d.objid OPERATOR(pg_catalog.=) p.oid"
          + " AND d.deptype OPERATOR(pg_catalog.=) 'e') LIMIT 1";
    }

    // An EXPLAIN without ANALYZE plans a change in a read-only transaction.
    @Override
    public Optional<String> writesWhilePlanning() {
      return Optional.empty();
    }

    @Override
    public String explain(String sql) {
      return "EXPLAIN " + sql;
    }

    @Override
    public String explainJson(String sql) {
      return "EXPLAIN (FORMAT JSON) " + sql;
    }

    @Override
    public String explainAnalyze(String sql) {
      return "EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) " + sql;
    }

    @Override
    public OptionalLong rows(ResultSet plan, String sql, Provider provider) throws SQLException {
      return plan.next() ? Rows.planned(plan.getString(1)) : OptionalLong.empty();
    }
  }

  static final class Syntax implements SyntaxDialect {

    // The reserved words, also those that can be a function or a type, from the table of key words
    // in PostgreSQL's documentation; versions 17 and 18 reserve the same.
    private static final Set<String> RESERVED = words("""
        ALL ANALYSE ANALYZE AND ANY ARRAY AS ASC ASYMMETRIC AUTHORIZATION BINARY BOTH CASE CAST
        CHECK COLLATE COLLATION COLUMN CONCURRENTLY CONSTRAINT CREATE CROSS CURRENT_CATALOG
        CURRENT_DATE CURRENT_ROLE CURRENT_SCHEMA CURRENT_TIME CURRENT_TIMESTAMP CURRENT_USER
        DEFAULT DEFERRABLE DESC DISTINCT DO ELSE END EXCEPT FALSE FETCH FOR FOREIGN FREEZE FROM
        FULL GRANT GROUP HAVING ILIKE IN INITIALLY INNER INTERSECT INTO IS ISNULL JOIN LATERAL
        LEADING LEFT LIKE LIMIT LOCALTIME LOCALTIMESTAMP NATURAL NOT NOTNULL NULL OFFSET ON ONLY
        OR ORDER OUTER OVERLAPS PLACING PRIMARY REFERENCES RETURNING RIGHT SELECT SESSION_USER
        SIMILAR SOME SYMMETRIC SYSTEM_USER TABLE TABLESAMPLE THEN TO TRAILING TRUE UNION UNIQUE
        USER USING VARIADIC VERBOSE WHEN WHERE WINDOW WITH
        """);

    // Typed often on PostgreSQL only, each in its table of key words.
    private static final Set<String> TYPED = words("""
        CONFLICT COPY EXTENSION EXTRACT GREATEST IDENTITY INHERIT LEAST MATERIALIZED NOTHING
        NULLIF REFRESH REINDEX SEQUENCE SUBSTRING TEMP TRIM UNLOGGED VACUUM
        """);

    private static final Set<String> OFFERED = union(RESERVED, Words.TYPED, TYPED);

    @Override
    public char identifierQuote() {
      return '"';
    }

    // Only with standard_conforming_strings off.
    @Override
    public boolean backslashEscapes() {
      return false;
    }

    // Not followed: standard_conforming_strings is on by default, as pg_dump's files set it.
    @Override
    public Optional<Boolean> escapesAfter(CharSequence statement) {
      return Optional.empty();
    }

    @Override
    public boolean doubleQuotedStrings() {
      return false;
    }

    @Override
    public boolean escapeStrings() {
      return true;
    }

    @Override
    public boolean dollarQuotedStrings() {
      return true;
    }

    @Override
    public boolean dashCommentNeedsSpace() {
      return false;
    }

    @Override
    public boolean hashComments() {
      return false;
    }

    @Override
    public boolean nestedComments() {
      return true;
    }

    @Override
    public List<String> executableComments() {
      return List.of();
    }

    @Override
    public boolean clientDelimiter() {
      return false;
    }

    // As psql reads them since PostgreSQL 14, which has them.
    @Override
    public boolean atomicBodies() {
      return true;
    }

    @Override
    public boolean userVariables() {
      return false;
    }

    @Override
    public boolean limitBoundsChanges() {
      return false;
    }

    @Override
    public boolean foldsNamesToLowerCase() {
      return true;
    }

    @Override
    public boolean caseSensitiveNames() {
      return true;
    }

    @Override
    public List<String> valuesColumns(List<String> firstRow) {
      return IntStream.rangeClosed(1, firstRow.size())
          .mapToObj(n -> "column" + n)
          .toList();
    }

    @Override
    public boolean aliasesInHaving() {
      return false;
    }

    @Override
    public boolean qualifiedSetTargets() {
      return false;
    }

    @Override
    public boolean bareOffset() {
      return true;
    }

    @Override
    public boolean doubleColonCast() {
      return true;
    }

    @Override
    public List<String> castTypes() {
      return List.of(
          "bigint",
          "bigserial",
          "boolean",
          "bytea",
          "char",
          "cidr",
          "date",
          "decimal",
          DOUBLE_PRECISION,
          "inet",
          "int",
          "integer",
          "interval",
          "json",
          "jsonb",
          "numeric",
          "real",
          "regclass",
          "serial",
          "smallint",
          "text",
          "time",
          TIMESTAMP,
          "timestamptz",
          "timetz",
          "tsquery",
          "tsvector",
          "uuid",
          VARCHAR);
    }

    @Override
    public Set<String> reservedWords() {
      return RESERVED;
    }

    @Override
    public Set<String> offeredWords() {
      return OFFERED;
    }

    /** As in {@code CREATE ROLE r PASSWORD …}. */
    @Override
    public Set<String> passwordWords() {
      return Set.of("PASSWORD");
    }
  }

  // Every value travels as the server writes it, and pgjdbc binds it as of no type, which the
  // server reads as a value of the column it goes into or is compared with.
  static final class Transfer implements TransferDialect {

    @Override
    public Carry carry(Column column) {
      return Carry.TEXT;
    }

    @Override
    public String read(Column column, String name) {
      return "CAST(" + name + " AS pg_catalog.text)";
    }

    @Override
    public void bind(PreparedStatement statement, int index, Object value) throws SQLException {
      switch (value) {
        case null -> statement.setNull(index, Types.OTHER);
        case String text -> statement.setObject(index, text, Types.OTHER);
        case BigDecimal number -> statement.setBigDecimal(index, number);
        case byte[] bytes -> statement.setBytes(index, bytes);
        default -> throw new IllegalArgumentException("No value to copy: " + value.getClass());
      }
    }

    // A float written with as many digits as name it, also before PostgreSQL 12 wrote them so,
    // and money as the C locale writes it, which each server has, as the text of money depends on
    // the session's monetary locale, which may be another on the other server.
    // A key is put off by its own DEFERRABLE alone.
    @Override
    public List<String> keyChecks(boolean on) {
      return List.of();
    }

    @Override
    public List<String> prepare() {
      return List.of("SET extra_float_digits = 3", "SET lc_monetary = 'C'");
    }

    // Which every version has, saying NEVER before PostgreSQL 12.
    @Override
    public String generated() {
      return "SELECT column_name FROM information_schema.columns"
          + " WHERE table_schema = ? AND table_name = ? AND is_generated = 'ALWAYS'";
    }

    @Override
    public String taken() {
      return "SELECT c.relname FROM pg_catalog.pg_class c"
          + " JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace WHERE n.nspname = ?"
          + " AND NOT EXISTS (SELECT 1 FROM pg_catalog.pg_index i"
          + " JOIN pg_catalog.pg_class t ON t.oid = i.indrelid"
          + " WHERE i.indexrelid = c.oid AND t.relname = ?)";
    }

    @Override
    public Optional<String> transactional() {
      return Optional.empty();
    }

    // Which every version has, with none before PostgreSQL 10 had identities.
    @Override
    public Optional<String> identities() {
      return Optional.of("SELECT column_name FROM information_schema.columns"
          + " WHERE table_schema = ? AND table_name = ? AND identity_generation = 'ALWAYS'");
    }

    // The moment its server started, which no other shares, as a number that no session's zone
    // writes otherwise, and the database.
    @Override
    public String identity() {
      return "SELECT pg_catalog.date_part('epoch', pg_catalog.pg_postmaster_start_time()),"
          + " pg_catalog.current_database()";
    }

    @Override
    public Optional<String> statementLimit() {
      return Optional.empty();
    }

    @Override
    public String insertInto(String table, List<String> columns, boolean overriding) {
      return "INSERT INTO " + table + " (" + String.join(", ", columns) + ")"
          + (overriding ? " OVERRIDING SYSTEM VALUE" : "") + " VALUES";
    }

    // Each sequence of a column copied into, of an identity or a serial, moved to the column's
    // highest value, or its lowest where the sequence counts down, where that is within its bounds
    // and its next value is not past it already: its next value is the one after.
    @Override
    public void written(Connection connection, Provider provider, Table table, List<String> columns)
        throws QueryException {
      var qualified = Rows.qualified(provider, table);
      var sql = "SELECT a.attname, pg_catalog.pg_get_serial_sequence(?, a.attname)"
          + " FROM pg_catalog.pg_attribute a"
          + " WHERE a.attrelid OPERATOR(pg_catalog.=) CAST(? AS pg_catalog.regclass)"
          + " AND a.attnum OPERATOR(pg_catalog.>) 0 AND NOT a.attisdropped";
      record Sequence(String column, String name) {}
      var sequences = Journal.sql(
          provider,
          Purpose.TRANSFER,
          sql,
          found -> Outcome.rows(found.size()),
          () -> Query.run(connection, provider, sql, statement -> {
            statement.setString(1, qualified);
            statement.setString(2, qualified);
            var found = new ArrayList<Sequence>();
            try (var rows = statement.executeQuery()) {
              while (rows.next()) {
                if (rows.getString(2) != null && columns.contains(rows.getString(1))) {
                  found.add(new Sequence(rows.getString(1), rows.getString(2)));
                }
              }
            }
            return found;
          }));
      for (var sequence : sequences) {
        var column = provider.quote(sequence.column());
        var up = "p.seqincrement OPERATOR(pg_catalog.>) 0";
        var set = "SELECT pg_catalog.setval(s.id, x.m)"
            + " FROM (SELECT CAST(? AS pg_catalog.regclass) AS id) s"
            + " JOIN pg_catalog.pg_sequence p ON p.seqrelid OPERATOR(pg_catalog.=) s.id"
            + " CROSS JOIN LATERAL (SELECT pg_catalog.pg_sequence_last_value(s.id) AS v) l"
            + " CROSS JOIN (SELECT pg_catalog.max(" + column + ") AS hi, pg_catalog.min(" + column
            + ") AS lo FROM " + qualified + ") b"
            + " CROSS JOIN LATERAL (SELECT CASE WHEN " + up + " THEN b.hi ELSE b.lo END AS m) x"
            + " WHERE x.m OPERATOR(pg_catalog.>=) p.seqmin AND x.m OPERATOR(pg_catalog.<=) p.seqmax"
            + " AND CASE WHEN " + up
            + " THEN x.m OPERATOR(pg_catalog.>) l.v"
            + " OR l.v IS NULL AND x.m OPERATOR(pg_catalog.>=) p.seqstart"
            + " ELSE x.m OPERATOR(pg_catalog.<) l.v"
            + " OR l.v IS NULL AND x.m OPERATOR(pg_catalog.<=) p.seqstart END";
        Journal.sql(
            provider,
            Purpose.TRANSFER,
            set,
            Outcome::rows,
            () -> Query.run(connection, provider, set, statement -> {
              statement.setString(1, sequence.name());
              try (var rows = statement.executeQuery()) {
                return rows.next() ? 1L : 0L;
              }
            }));
      }
    }
  }

  // pgjdbc.
  static final class Session implements SessionDialect {

    // The first words of a PostgreSQL statement that may read its rows in a transaction of its
    // own.
    private static final Set<String> QUERIES = Set.of("SELECT", "WITH", "VALUES", "TABLE");

    @Override
    public int status(Connection connection) {
      return -1;
    }

    @Override
    public Status snapshot(Connection connection, int status) {
      if (Query.closed(connection)) return Status.UNKNOWN;
      var transaction = driverTransaction(connection);
      try {
        return new Status(transaction, connection.getAutoCommit());
      } catch (SQLException | RuntimeException _) {
        return new Status(transaction, null);
      }
    }

    // Before opening a streaming transaction the caller has already checked the JDBC mode.
    @Override
    public Transaction transaction(Connection connection, int status) {
      return Query.closed(connection) ? Transaction.UNKNOWN : driverTransaction(connection);
    }

    // pgjdbc keeps the transaction state from each server message, independently of JDBC mode.
    private static Transaction driverTransaction(Connection connection) {
      try {
        return switch (call(connection, "getTransactionState").toString()) {
          case "IDLE" -> Transaction.NONE;
          case "OPEN" -> Transaction.OPEN;
          case "FAILED" -> Transaction.FAILED;
          default -> Transaction.UNKNOWN;
        };
      } catch (ReflectiveOperationException | RuntimeException _) {
        return Transaction.UNKNOWN;
      }
    }

    // pgjdbc's Statement.cancel() does nothing once the statement has returned its first rows; its
    // cancelQuery() cancels whatever the connection runs.
    @Override
    public void cancel(Connection connection, Statement statement) throws SQLException {
      try {
        call(connection, "cancelQuery");
        return;
      } catch (ReflectiveOperationException | RuntimeException _) {
        // Statement.cancel() is all there is.
      }
      statement.cancel();
    }

    // pgjdbc does not say whether its cancel arrived.
    @Override
    public boolean cancelAnswered() {
      return false;
    }

    // One row more than asked for, so that the look at the next row needs no second round trip.
    @Override
    public int fetchSize(int count) {
      return count == Integer.MAX_VALUE ? 0 : count + 1;
    }

    // PostgreSqlRows identifies these kinds by built-in OID, even where a user's type has the
    // same name. Up to eight values of at most 20 bytes keep the row data below 1 MiB per fetch.
    @Override
    public void fetchForDrain(Connection connection, ResultSet rows, List<Field> fields, String sql)
        throws SQLException {
      if (fields.isEmpty()
          || fields.size() > 8
          || fields.stream().anyMatch(f -> f.kind() != Kind.INTEGER && f.kind() != Kind.BOOLEAN)
          || !Reads.select(sql, Provider.POSTGRESQL)
          || !withoutFetchTimeouts(connection)) {
        return;
      }
      try {
        rows.setFetchSize(4096);
      } catch (SQLException _) {
        // A driver that rejects the hint keeps its original fetch size.
      }
    }

    // A larger fetch can take longer both to execute and to consume while the transaction is
    // idle. pgjdbc reports neither setting, and both can be local to the transaction. Ask once
    // on servers known to have both settings (the idle timeout was added in 9.6).
    private static boolean withoutFetchTimeouts(Connection connection) throws SQLException {
      if (connection.getMetaData().getDatabaseMajorVersion() < 10) {
        return false;
      }
      var show = "SHOW statement_timeout; SHOW idle_in_transaction_session_timeout";
      return Journal.sql(Provider.POSTGRESQL, Purpose.SESSION, show, _ -> Outcome.rows(2), () -> {
        try (var statement = connection.createStatement()) {
          return statement.execute(show)
              && disabled(statement)
              && statement.getMoreResults()
              && disabled(statement);
        }
      });
    }

    private static boolean disabled(Statement statement) throws SQLException {
      try (var setting = statement.getResultSet()) {
        return setting.next() && "0".equals(setting.getString(1));
      }
    }

    // PostgreSQL sends rows in portions only within a transaction, and otherwise sends them all at
    // once.
    // shortcut: pgjdbc before 42.7.4 or so still reads all rows at once after a BEGIN the user
    // ran, as its auto-commit is on; the app recommends current drivers.
    @Override
    public Set<String> queriesInOwnTransaction() {
      return QUERIES;
    }

    // pgjdbc gives what comes while rows are fetched to the result set.
    @Override
    public boolean warningsKeptByDriver() {
      return true;
    }

    // PostgreSQL closes its cursor.
    @Override
    public boolean pendingRowsHoldConnection() {
      return false;
    }

    @Override
    public boolean streamedRowsClosedLast() {
      return false;
    }
  }

  static final class Monitor implements MonitorDialect {

    private static final String EQ = " OPERATOR(pg_catalog.=) ";

    // The backends of clients, not the server's own workers; the time in the state measured on
    // the server, whose clock the computer's may not match. A Parse or Bind shows as active just
    // before its transaction begins, which then takes the statement's start as its own.
    @Override
    public String sessions() {
      return "SELECT a.pid, a.pid" + EQ + "pg_catalog.pg_backend_pid(), a.usename,"
          + " a.application_name, pg_catalog.host(a.client_addr), a.client_port, a.datname,"
          + " a.state, a.query,"
          + " EXTRACT(EPOCH FROM pg_catalog.clock_timestamp() OPERATOR(pg_catalog.-)"
          + " a.state_change),"
          + " a.wait_event_type, a.wait_event,"
          + " a.backend_start::pg_catalog.text, a.query_start::pg_catalog.text,"
          + " COALESCE(a.xact_start, a.query_start)::pg_catalog.text"
          + " FROM pg_catalog.pg_stat_activity a"
          + " WHERE a.backend_type" + EQ + "'client backend' ORDER BY a.pid";
    }

    // A session of another user, without the privilege to see it, has no state and a query that
    // says so.
    @Override
    public ServerSession session(ResultSet row) throws SQLException {
      var pid = row.getString(1);
      boolean own = row.getBoolean(2);
      var state = MonitorRows.text(row, 8);
      boolean runs = state.equals("active") || state.startsWith("fastpath");
      // A fastpath call does not set query_start, so two of them cannot be told apart: only an
      // active statement can be cancelled. Without backend_start, hidden from a user who may
      // not see the session, an end cannot check that the id still names it, so it is not offered.
      var started = MonitorRows.text(row, 13);
      boolean active = state.equals("active");
      return new ServerSession(
          pid,
          active ? MonitorRows.text(row, 14) : "",
          started,
          active ? MonitorRows.text(row, 15) : "",
          own,
          !started.isEmpty(),
          MonitorRows.text(row, 3),
          ServerSession.client(MonitorRows.text(row, 4), address(row)),
          MonitorRows.text(row, 7),
          state,
          MonitorRows.text(row, 9),
          MonitorRows.seconds(row, 10),
          // An idle session waits for its client, which says nothing of what it does.
          runs
              ? MonitorRows.joined(": ", MonitorRows.text(row, 11), MonitorRows.text(row, 12))
              : "");
    }

    // The process id names the session only with its start, as the server uses ids again, and
    // what it runs only with the statement's start while it runs, as the start stays after the
    // statement ends: a session that is gone, idle or runs another gives no row. The server sets a
    // statement's start anew as it parses, binds and runs it, so a read between those saw an
    // earlier start: what runs in the transaction read with the text read, compared by the SHA-256
    // of its UTF-8 that ServerSession keeps as its digest, is the statement read too. A text the
    // server clipped at track_activity_query_size may be the start of another statement, so it
    // counts only by its start: a text is whole where it is shorter than that size less the 4 bytes
    // that clipping at a character's edge may leave free. The times are compared as the sessions'
    // query wrote them, on the same connection.
    @Override
    public Stop cancel(ServerSession session) {
      var values = new ArrayList<String>();
      if (!session.started().isEmpty()) {
        values.add(session.started());
      }
      values.addAll(List.of(session.operation(), session.transaction(), session.digest()));
      return new Stop(
          "SELECT pg_catalog.pg_cancel_backend(a.pid)" + same(session)
              + " AND a.state" + EQ + "'active'"
              + " AND (a.query_start::pg_catalog.text" + EQ + "?"
              + " OR a.xact_start::pg_catalog.text" + EQ + "?"
              + " AND pg_catalog.encode(pg_catalog.sha256("
              + "pg_catalog.convert_to(a.query, 'UTF8')), 'hex')" + EQ + "?"
              + " AND pg_catalog.octet_length(a.query) OPERATOR(pg_catalog.<)"
              + " (pg_catalog.pg_size_bytes(pg_catalog.current_setting('track_activity_query_size'))"
              + " OPERATOR(pg_catalog.-) 4))",
          List.copyOf(values));
    }

    @Override
    public Stop end(ServerSession session) {
      return new Stop(
          "SELECT pg_catalog.pg_terminate_backend(a.pid)" + same(session),
          session.started().isEmpty() ? List.of() : List.of(session.started()));
    }

    // The session of the id, and of its start where the read could see it.
    private static String same(ServerSession session) {
      return " FROM pg_catalog.pg_stat_activity a WHERE a.pid" + EQ + Integer.parseInt(session.id())
          + (session.started().isEmpty() ? "" : " AND a.backend_start::pg_catalog.text" + EQ + "?");
    }

    // The value as SHOW writes it, with its unit.
    @Override
    public List<String> variables() {
      return List.of("SELECT s.name, pg_catalog.current_setting(s.name), s.source"
          + " FROM pg_catalog.pg_settings s ORDER BY s.name");
    }

    // pg_stat_database's counters, by the names they show under, summed over the databases.
    private static final String[][] COUNTERS = {
      {"backends", "numbackends"},
      {"commits", "xact_commit"},
      {"rollbacks", "xact_rollback"},
      {"blocks read", "blks_read"},
      {"blocks hit", "blks_hit"},
      {"rows returned", "tup_returned"},
      {"rows fetched", "tup_fetched"},
      {"rows inserted", "tup_inserted"},
      {"rows updated", "tup_updated"},
      {"rows deleted", "tup_deleted"},
      {"conflicts", "conflicts"},
      {"deadlocks", "deadlocks"},
      {"temporary files", "temp_files"},
      {"temporary bytes", "temp_bytes"}
    };

    @Override
    public String status() {
      var sums = new StringBuilder();
      var rows = new StringBuilder();
      for (int i = 0; i < COUNTERS.length; i++) {
        var separator = i == 0 ? "" : ", ";
        sums.append(separator).append("pg_catalog.sum(d.").append(COUNTERS[i][1]);
        sums.append(") AS c").append(i);
        rows.append(separator).append("('").append(COUNTERS[i][0]).append("', ").append(i);
        rows.append(", s.c").append(i).append("::pg_catalog.text)");
      }
      return "SELECT v.name, v.value FROM (SELECT " + sums
          + " FROM pg_catalog.pg_stat_database d) s"
          + " CROSS JOIN LATERAL (VALUES " + rows + ") v (name, n, value) ORDER BY v.n";
    }

    // Each session that waits for a lock, beside each that blocks it, with the lock it waits for;
    // pg_blocking_pids() is costly, so only those that wait for a lock ask it, as pg_locks tells
    // any user, where pg_stat_activity hides other users' waits without pg_read_all_stats.
    // A relation has its name only in its own database, or where it is shared; in another, its
    // database and number. An advisory lock is told by its keys.
    @Override
    public String locks() {
      return "SELECT a.pid, b.pid,"
          + " CASE WHEN l.relation IS NOT NULL AND (l.database" + EQ + "0 OR o.datname" + EQ
          + "pg_catalog.current_database())"
          + " THEN l.relation::pg_catalog.regclass::pg_catalog.text"
          + " WHEN l.relation IS NOT NULL"
          + " THEN pg_catalog.concat(COALESCE(o.datname::pg_catalog.text,"
          + " l.database::pg_catalog.text), '.', l.relation::pg_catalog.text)"
          + " WHEN l.locktype" + EQ + "'advisory'"
          + " THEN pg_catalog.concat_ws(' ', l.locktype, l.classid::pg_catalog.text,"
          + " l.objid::pg_catalog.text, l.objsubid::pg_catalog.text)"
          + " ELSE pg_catalog.concat_ws(' ', l.locktype, l.transactionid::pg_catalog.text) END,"
          + " l.mode"
          + " FROM (SELECT DISTINCT w.pid FROM pg_catalog.pg_locks w"
          + " WHERE NOT w.granted AND w.pid IS NOT NULL) a"
          + " CROSS JOIN LATERAL pg_catalog.unnest(pg_catalog.pg_blocking_pids(a.pid)) b (pid)"
          + " LEFT JOIN pg_catalog.pg_locks l ON l.pid" + EQ + "a.pid AND NOT l.granted"
          + " LEFT JOIN pg_catalog.pg_database o ON o.oid" + EQ + "l.database"
          + " ORDER BY a.pid, b.pid";
    }

    // The client's address and port; a port of -1 is a Unix socket, which has no address.
    private static String address(ResultSet row) throws SQLException {
      var host = MonitorRows.text(row, 5);
      int port = row.getInt(6);
      boolean none = row.wasNull();
      if (host.isEmpty()) {
        return !none && port == -1 ? "local socket" : "";
      }
      var shown = host.indexOf(':') >= 0 ? "[" + host + "]" : host;
      return none ? shown : shown + ":" + port;
    }
  }

  static final class Find implements FindDialect {

    private static final String EQ = Catalog.EQ;
    private static final String NE = " OPERATOR(pg_catalog.<>) ";

    // The schema n, by the parameter or as one that is not the system's, as schemas() tells them.
    private static String in(Scope scope) {
      return switch (scope) {
        case CONTAINER -> "n.nspname" + EQ + "?";
        case USER_SCHEMAS ->
          "pg_catalog.left(n.nspname, 3)" + NE + "'pg_' AND n.nspname" + NE
              + "'information_schema'";
      };
    }

    // The relation c is one the catalog lists, in the schema n of the scope, with what the joins
    // add.
    private static String relations(Scope scope, String joins) {
      return "FROM pg_catalog.pg_class c" + Catalog.JOIN_SCHEMA + joins + " WHERE c.relkind"
          + Catalog.PG_KINDS + " AND " + in(scope);
    }

    // A size of what holds rows: a table, also a partition, and a materialized view; never
    // analyzed, as reltuples says with -1 or, before PostgreSQL 14, with 0 pages, none. A
    // partition's rows are read with its table's where that is in the scope too: in a database
    // always, as both are in schemas of the user's, in a schema where the table is in the same one.
    @Override
    public String tables(Scope scope) {
      var parent = switch (scope) {
        case CONTAINER ->
          " AND EXISTS (SELECT FROM pg_catalog.pg_inherits i"
              + " JOIN pg_catalog.pg_class t ON t.oid" + EQ + "i.inhparent"
              + " WHERE i.inhrelid" + EQ + "c.oid AND t.relnamespace" + EQ + "c.relnamespace)";
        case USER_SCHEMAS -> "";
      };
      return """
          SELECT n.nspname, c.relname, c.relkind,
            CASE WHEN c.relkind OPERATOR(pg_catalog.=) ANY ('{r,p,m}'::pg_catalog."char"[])
              AND c.reltuples OPERATOR(pg_catalog.>=) 0 AND c.relpages OPERATOR(pg_catalog.>) 0
              THEN CAST(c.reltuples AS pg_catalog.int8) END,
            CASE WHEN c.relkind OPERATOR(pg_catalog.=) ANY ('{r,m}'::pg_catalog."char"[])
              THEN pg_catalog.pg_table_size(c.oid) END,
            c.relispartition%s
          %s
          ORDER BY n.nspname, c.relname""".formatted(parent, relations(scope, ""));
    }

    // The type a domain is over, through a domain over a domain: the end of its chain, with the
    // modifier the last domain gave it; an enum's as text, which is how it is compared.
    private static final String DOMAIN_BASE = """
        WITH RECURSIVE d (base, typmod) AS (
          SELECT t.typbasetype, t.typtypmod
          UNION ALL SELECT b.typbasetype, b.typtypmod FROM pg_catalog.pg_type b
            JOIN d ON b.oid OPERATOR(pg_catalog.=) d.base
            WHERE b.typtype OPERATOR(pg_catalog.=) 'd')
        SELECT CASE WHEN b.typtype OPERATOR(pg_catalog.=) 'e' THEN 'text'
            ELSE pg_catalog.format_type(d.base, d.typmod) END
          FROM d JOIN pg_catalog.pg_type b ON b.oid OPERATOR(pg_catalog.=) d.base
          WHERE b.typtype OPERATOR(pg_catalog.<>) 'd'""";

    @Override
    public String columns(Scope scope) {
      return """
          SELECT n.nspname, c.relname, a.attname,
            CASE WHEN t.typtype OPERATOR(pg_catalog.=) 'e' THEN 'text'
              WHEN t.typtype OPERATOR(pg_catalog.=) 'd' THEN (%s)
              ELSE pg_catalog.format_type(a.atttypid, a.atttypmod) END
          %s
            AND a.attnum OPERATOR(pg_catalog.>) 0 AND NOT a.attisdropped
          ORDER BY n.nspname, c.relname, a.attnum""".formatted(
              DOMAIN_BASE,
              relations(
                  scope,
                  " JOIN pg_catalog.pg_attribute a ON a.attrelid OPERATOR(pg_catalog.=) c.oid"
                      + " JOIN pg_catalog.pg_type t ON t.oid OPERATOR(pg_catalog.=) a.atttypid"));
    }

    @Override
    public String views(Scope scope) {
      return """
          SELECT n.nspname, c.relname, pg_catalog.pg_get_viewdef(c.oid)
          FROM pg_catalog.pg_class c%s
          WHERE c.relkind OPERATOR(pg_catalog.=) ANY ('{v,m}'::pg_catalog."char"[]) AND %s
          ORDER BY n.nspname, c.relname""".formatted(Catalog.JOIN_SCHEMA, in(scope));
    }

    // Functions and procedures, not aggregates or window functions, which have no text of their
    // own; those an extension made are the extension's.
    @Override
    public String routines(Scope scope) {
      return """
          SELECT n.nspname, p.proname, p.prokind, pg_catalog.pg_get_functiondef(p.oid)
          FROM pg_catalog.pg_proc p
          JOIN pg_catalog.pg_namespace n ON n.oid OPERATOR(pg_catalog.=) p.pronamespace
          WHERE p.prokind OPERATOR(pg_catalog.=) ANY ('{f,p}'::pg_catalog."char"[]) AND %s
            AND NOT EXISTS (SELECT FROM pg_catalog.pg_depend d
              WHERE d.classid OPERATOR(pg_catalog.=) 'pg_catalog.pg_proc'::pg_catalog.regclass
              AND d.objid OPERATOR(pg_catalog.=) p.oid AND d.deptype OPERATOR(pg_catalog.=) 'e')
          ORDER BY n.nspname, p.proname, p.oid""".formatted(in(scope));
    }

    @Override
    public String triggers(Scope scope) {
      return """
          SELECT n.nspname, c.relname, t.tgname, pg_catalog.pg_get_triggerdef(t.oid, true)
          FROM pg_catalog.pg_trigger t
          JOIN pg_catalog.pg_class c ON c.oid OPERATOR(pg_catalog.=) t.tgrelid%s
          WHERE NOT t.tgisinternal AND %s
          ORDER BY n.nspname, c.relname, t.tgname""".formatted(Catalog.JOIN_SCHEMA, in(scope));
    }

    private static final Set<String> TEXTS = Set.of(
        "text", "character varying", "character", "name", "\"char\"", "citext", "bpchar", VARCHAR);
    private static final String OID = "oid";
    private static final String REAL = "real";
    private static final Set<String> NUMBERS =
        Set.of("smallint", "integer", "bigint", "numeric", OID);

    // As format_type writes it, with a length or precision in parentheses; an array is other.
    @Override
    public Holds holds(String type) {
      if (type.endsWith("]")) {
        return Holds.OTHER;
      }
      var base = base(type);
      if (TEXTS.contains(base)) {
        return Holds.TEXT;
      }
      if (NUMBERS.contains(base)) {
        return Holds.NUMBER;
      }
      return switch (base) {
        case DOUBLE_PRECISION -> Holds.DOUBLE;
        case REAL -> Holds.FLOAT;
        default -> Holds.OTHER;
      };
    }

    private static String base(String type) {
      int at = type.indexOf('(');
      return (at < 0 ? type : type.substring(0, at)).strip();
    }

    // In the database's collation, which is deterministic: a column's may not be, and then = goes
    // by it whatever the case asked, and ILIKE and regular expressions refuse it.
    @Override
    public String asText(String column, Holds holds) {
      return cast(column, "pg_catalog.text") + " COLLATE pg_catalog.\"default\"";
    }

    // An oid as a bigint, as no operator compares it with a numeric; a real as one, which the
    // numeric would be compared as a double with.
    @Override
    public String equalNumber(String column, String type, String number) {
      return switch (base(type)) {
        case OID -> cast(column, "pg_catalog.int8") + EQ + number;
        case REAL -> column + EQ + cast(number, "pg_catalog.float4");
        default -> column + EQ + number;
      };
    }

    private static String cast(String expression, String type) {
      return "CAST(" + expression + " AS " + type + ")";
    }
  }
}
