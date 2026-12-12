package dev.hoori.db.core.dialect;

import dev.hoori.db.core.catalog.Column;
import dev.hoori.db.core.catalog.Database;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.connect.ConnectionException;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.definition.TableDialect;
import dev.hoori.db.core.execution.Failure;
import dev.hoori.db.core.execution.Transaction;
import dev.hoori.db.core.monitor.ServerSession;
import dev.hoori.db.core.sql.Quoting;
import dev.hoori.db.core.types.MySqlFamilyTypes;
import dev.hoori.db.core.types.TypesDialect;
import java.io.Reader;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

/** What MariaDB and MySQL do alike; their drivers differ. */
abstract sealed class MySqlFamily implements Dialect permits MariaDb, MySql {

  // What MariaDB and MySQL write alike.
  private static final String NO_SCHEMAS = "No schemas";
  static final String FLOAT = "float";
  static final String PLAN = "EXPLAIN ";
  static final String PLAN_JSON = "EXPLAIN FORMAT=JSON ";

  private final CatalogDialect catalog;
  private final ErrorDialect errors = new Errors();
  private final TransferDialect transfer = new Transfer();
  private final TypesDialect types = new MySqlFamilyTypes();
  private final ClientDialect client = new Client();
  private final FindDialect find = new Find();

  MySqlFamily(
      boolean flagsHiddenIndexColumns,
      boolean functionalIndexExpressions,
      boolean nullDefaultAsText) {
    catalog = new Catalog(flagsHiddenIndexColumns, functionalIndexExpressions, nullDefaultAsText);
  }

  @Override
  public TableDialect tables() {
    return TableDialect.MYSQL_FAMILY;
  }

  @Override
  public int defaultPort() {
    return 3306;
  }

  @Override
  public ClientDialect client() {
    return client;
  }

  // Of the commands of their clients, only DELIMITER, which SyntaxDialect has, is in their dumps.
  static final class Client implements ClientDialect {

    // Words of statements that commit implicitly or begin compound blocks, in lower case.
    private static final String TABLE = "table";
    private static final String TEMPORARY = "temporary";
    private static final String COLON = ":";
    private static final String START = "start";
    private static final Set<String> REPLICATION_TARGETS =
        Set.of("replica", "slave", "group_replication", "all");
    private static final Set<String> COMPOUND_STARTERS =
        Set.of("if", "case", "loop", "repeat", "while", "for");
    private static final Set<String> STATEMENT_BOUNDARIES =
        Set.of(";", "atomic", "then", "else", "do", "repeat", "loop", COLON);

    @Override
    public boolean backslashCommands() {
      return false;
    }

    @Override
    public Set<String> skippedCommands() {
      return Set.of();
    }

    // BEGIN, START TRANSACTION, COMMIT, ROLLBACK, but to a savepoint, XA, and a SET that assigns
    // autocommit, which commits as it turns it on, not one that only reads it, as SET @saved =
    // @@autocommit does; and MariaDB's compound statements, BEGIN NOT ATOMIC, IF, CASE, the loops
    // and a labeled one, where their body holds one of them, as it runs them at once, unlike a
    // routine's body.
    @Override
    public boolean controlsTransaction(List<String> words) {
      if (words.isEmpty()) {
        return false;
      }
      if (controlsTransaction(statementBody(words))) {
        return true;
      }
      var first = words.getFirst();
      var second = wordAt(words, 1);
      if (COMPOUND_STARTERS.contains(first) || second.equals(COLON)) {
        return controlsWithin(words);
      }
      return switch (first) {
        case "begin" -> !second.equals("not") || controlsWithin(words);
        case START -> second.equals("transaction");
        case "commit", "xa" -> true;
        case "rollback" -> !words.contains("to");
        case "set" -> assignsAutocommit(words);
        default -> false;
      };
    }

    private static boolean controlsWithin(List<String> words) {
      for (int i = 0; i < words.size(); i++) {
        var next = wordAt(words, i + 1);
        var after = wordAt(words, i + 2);
        boolean controls = switch (words.get(i)) {
          case "commit", "xa" -> true;
          // ROLLBACK [WORK] TO a savepoint leaves the transaction open.
          case "rollback" -> !next.equals("to") && !(next.equals("work") && after.equals("to"));
          case START -> next.equals("transaction");
          default -> assigns(words, i);
        };
        if (controls) {
          return true;
        }
      }
      return false;
    }

    private static boolean assignsAutocommit(List<String> words) {
      for (int i = 0; i < words.size(); i++) {
        if (assigns(words, i)) {
          return true;
        }
      }
      return false;
    }

    // The statement that MariaDB's SET STATEMENT var = value[, …] FOR <statement> runs, which the
    // checks apply to as to one sent alone; empty for any other statement. Its FOR is the first
    // outside parentheses, as a value's own, as in a subquery's, is within them.
    private static List<String> statementBody(List<String> words) {
      if (!wordAt(words, 0).equals("set") || !wordAt(words, 1).equals("statement")) {
        return List.of();
      }
      int depth = 0;
      for (int i = 2; i < words.size(); i++) {
        var word = words.get(i);
        if (word.equals("for") && depth == 0) {
          return words.subList(i + 1, words.size());
        }
        if (word.equals("(")) {
          depth++;
        } else if (word.equals(")")) {
          depth = Math.max(0, depth - 1);
        }
      }
      return List.of();
    }

    // Whether the word at i is autocommit, unquoted or quoted by backticks or, as under
    // ANSI_QUOTES, double quotes, or as under MSSQL brackets, as the target of = or :=.
    private static boolean assigns(List<String> words, int i) {
      var word = words.get(i);
      var next = wordAt(words, i + 1);
      return (word.equals("autocommit")
              || word.equals("`autocommit`")
              || word.equals("\"autocommit\"")
              || word.equals("[autocommit]"))
          && (next.equals("=") || next.equals(COLON));
    }

    // Every statement that MariaDB's and MySQL's manuals list as causing an implicit commit: DDL
    // (except temporary tables), plugins/components, locking tables, account management, table
    // maintenance, administrative commands (FLUSH, RESET except RESET PERSIST, PURGE BINARY/MASTER
    // LOGS, SHUTDOWN, RESTART, CLONE, IMPORT TABLE), replication control, and MariaDB compound
    // blocks whose body contains one. UNLOCK TABLES commits only where LOCK TABLES locked any, as
    // tableLocks tells.
    @Override
    public boolean commitsImplicitly(List<String> words) {
      if (words.isEmpty()) {
        return false;
      }
      var body = statementBody(words);
      if (!body.isEmpty()) {
        return commitsImplicitly(body);
      }
      if (isCompound(words)) {
        return commitsWithin(words);
      }
      return commitsAt(words, 0);
    }

    private static boolean isCompound(List<String> words) {
      var first = words.getFirst();
      var second = wordAt(words, 1);
      return (first.equals("begin") && second.equals("not"))
          || COMPOUND_STARTERS.contains(first)
          || second.equals(COLON);
    }

    private static boolean commitsWithin(List<String> words) {
      for (int i = 1; i < words.size(); i++) {
        if (STATEMENT_BOUNDARIES.contains(words.get(i - 1)) && commitsAt(words, i)) {
          return true;
        }
      }
      return false;
    }

    private static boolean commitsAt(List<String> words, int from) {
      var second = wordAt(words, from + 1);
      return switch (words.get(from)) {
        case "lock" -> locksTables(second);
        case "grant",
            "revoke",
            "flush",
            "alter",
            "rename",
            "truncate",
            "install",
            "uninstall",
            "shutdown",
            "restart",
            "clone" -> true;
        // Not MariaDB's ANALYZE SELECT, which runs and explains a query.
        case "analyze", "optimize", "repair" ->
          second.equals(TABLE)
              || (second.equals("local") || second.equals("no_write_to_binlog"))
                  && wordAt(words, from + 2).equals(TABLE);
        case "check", "import" -> second.equals(TABLE);
        case "cache" -> second.equals("index");
        // LOAD DATA and LOAD XML commit into an NDB table; which engine a table has is not known
        // here, so they count as committing anywhere.
        case "load" -> second.equals("index") || second.equals("data") || second.equals("xml");
        // CREATE OR REPLACE TEMPORARY TABLE, as MariaDB has it, commits nothing either.
        case "create", "drop" ->
          !(second.equals(TEMPORARY)
              || second.equals("or") && wordAt(words, from + 3).equals(TEMPORARY));
        case "set" ->
          second.equals("password")
              || hasInStatement(words, from, "default") && hasInStatement(words, from, "role");
        // RESET PERSIST does not cause an implicit commit in MySQL.
        case "reset" -> !second.equals("persist");
        case "purge" -> second.equals("binary") || second.equals("master");
        case "change" -> second.equals("master") || second.equals("replication");
        case START, "stop" -> REPLICATION_TARGETS.contains(second);
        default -> false;
      };
    }

    private static boolean hasInStatement(List<String> words, int from, String target) {
      for (int i = from; i < words.size() && !words.get(i).equals(";"); i++) {
        if (words.get(i).equals(target)) {
          return true;
        }
      }
      return false;
    }

    private static String wordAt(List<String> words, int index) {
      return index < words.size() ? words.get(index) : "";
    }

    // CALL of a procedure, whose body may commit, and EXECUTE of a prepared statement, also
    // MariaDB's EXECUTE IMMEDIATE, which may be a COMMIT; and a compound statement, as for
    // controlsTransaction, whose body holds one of them.
    @Override
    public boolean mayEndUnseen(List<String> words) {
      if (words.isEmpty()) {
        return false;
      }
      var first = words.getFirst();
      if (first.equals("call") || first.equals("execute") || mayEndUnseen(statementBody(words))) {
        return true;
      }
      return isCompound(words) && runsWithin(words);
    }

    private static boolean runsWithin(List<String> words) {
      return words.contains("call") || words.contains("execute");
    }

    @Override
    public TableLocks tableLocks(List<String> words) {
      var body = statementBody(words);
      if (!body.isEmpty()) {
        return tableLocks(body);
      }
      var second = wordAt(words, 1);
      return switch (words.isEmpty() ? "" : words.getFirst()) {
        case "lock" -> locksTables(second) ? TableLocks.LOCKS : TableLocks.KEEPS;
        case "unlock" -> locksTables(second) ? TableLocks.UNLOCKS : TableLocks.KEEPS;
        default -> TableLocks.KEEPS;
      };
    }

    private static boolean locksTables(String second) {
      return second.equals(TABLE) || second.equals("tables");
    }

    @Override
    public boolean copiesFromClient(String first, Supplier<List<String>> words) {
      return false;
    }

    @Override
    public String endOfRows() {
      throw new UnsupportedOperationException("The server copies nothing from the client");
    }

    @Override
    public long copyIn(Connection connection, String sql, Reader rows) {
      throw new UnsupportedOperationException("The server copies nothing from the client");
    }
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
  public TransferDialect transfer() {
    return transfer;
  }

  @Override
  public FindDialect find() {
    return find;
  }

  @Override
  public TypesDialect types() {
    return types;
  }

  static final class Errors implements ErrorDialect {

    // MariaDB's and MySQL's syntax error, whose English message ends "... to use near '<text>' at
    // line <n>"; a line beyond an int is none they write.
    private static final int MYSQL_SYNTAX = 1064;
    private static final String USE_NEAR = " to use near '";
    private static final Pattern AT_LINE = Pattern.compile("' at line (\\d{1,9})\\z");
    private static final Pattern MARIADB_CONNECTION = Pattern.compile("^\\(conn=\\d+\\) ");

    @Override
    public Set<String> states(Condition condition) {
      return switch (condition) {
        // MariaDB's and MySQL's unknown table and column.
        case NOT_FOUND -> Set.of("42S02", "42S22");
        // MariaDB's and MySQL's unknown column.
        case COLUMN_GONE -> Set.of("42S22");
        // MariaDB's and MySQL's "Query execution was interrupted".
        case CANCELLED -> Set.of("70100");
        // MariaDB's and MySQL's "Cannot execute statement in a READ ONLY transaction".
        case READ_ONLY -> Set.of("25006");
        case ACCESS_DENIED,
            ROUTINE_DENIED,
            TIME_LIMIT,
            TIMEOUT,
            CONSTRAINT,
            VALUE,
            NO_SUCH_SESSION -> Set.of();
      };
    }

    @Override
    public Set<Integer> codes(Condition condition) {
      return switch (condition) {
        // MySQL error codes: no access to a database, a table, a column, or without a privilege.
        case ACCESS_DENIED -> Set.of(1044, 1142, 1143, 1227);
        // MySQL's no right to run a routine, beyond what Query knows.
        case ROUTINE_DENIED -> Set.of(1370);
        // MariaDB's and MySQL's unknown database and routine, whose state is the general 42000.
        case NOT_FOUND -> Set.of(1049, 1305);
        // MariaDB's max_statement_time, which shares the state of a cancelled statement.
        case TIME_LIMIT -> Set.of(1969);
        // MariaDB's max_statement_time, MySQL's max_execution_time and their lock wait timeout.
        case TIMEOUT -> Set.of(1969, 3024, 1205);
        // MySQL's check constraint, whose state is the general HY000.
        case CONSTRAINT -> Set.of(3819);
        // MariaDB's and MySQL's incorrect value of a column, a field without a default and an
        // incorrect value of a function, whose state is the general HY000.
        case VALUE -> Set.of(1366, 1364, 1411);
        // MariaDB's and MySQL's unknown thread id, of a KILL.
        case NO_SUCH_SESSION -> Set.of(1094);
        case COLUMN_GONE, CANCELLED, READ_ONLY -> Set.of();
      };
    }

    @Override
    public Failure failure(
        Failure.Kind kind, SQLException e, String message, String state, int code) {
      message = MARIADB_CONNECTION.matcher(message).replaceFirst("");
      var near = code == MYSQL_SYNTAX ? Near.in(message) : Near.NONE;
      return new Failure(
          kind, message, state, code, 0, "", 0, near.line(), near.text(), "", "", "");
    }

    // Where a syntax error is, as its message says: the text from there, cut short, and the line.
    private record Near(String text, int line) {

      static final Near NONE = new Near("", 0);

      static Near in(String message) {
        var from = message.indexOf(USE_NEAR);
        var at = AT_LINE.matcher(message);
        if (from < 0 || !at.find() || at.start() < from + USE_NEAR.length()) {
          return NONE;
        }
        return new Near(
            message.substring(from + USE_NEAR.length(), at.start()), Integer.parseInt(at.group(1)));
      }
    }
  }

  // How their planners are asked alike.
  abstract static sealed class Plan implements PlanDialect permits MariaDb.Plan, MySql.Plan {

    @Override
    public String explainJson(String sql) {
      return PLAN_JSON + sql;
    }

    @Override
    public boolean rollsBackWrites() {
      return false;
    }

    @Override
    public String beginReadOnly() {
      return "START TRANSACTION READ ONLY";
    }

    @Override
    public String beginReadWrite() {
      return "START TRANSACTION READ WRITE"; // whatever transaction_read_only says
    }

    // MariaDB's and MySQL's ROLLBACK would chain or disconnect as completion_type says.
    @Override
    public String rollback() {
      return "ROLLBACK AND NO CHAIN NO RELEASE";
    }

    // So would their COMMIT.
    @Override
    public String commit() {
      return "COMMIT AND NO CHAIN NO RELEASE";
    }

    // The system's schemas, to compare as bytes: MariaDB compares names without case and accents,
    // which takes SYS for sys.
    static final String SYSTEM = "('sys', 'mysql', 'information_schema', 'performance_schema')";

    // Any stored function outside the system's schemas, which may call a loadable function.
    @Override
    public String callsOut() {
      return "SELECT 1 FROM information_schema.ROUTINES WHERE ROUTINE_TYPE = 'FUNCTION'"
          + " AND CAST(ROUTINE_SCHEMA AS BINARY) NOT IN " + SYSTEM + " LIMIT 1";
    }

    /** The global privilege that shows a user every routine in information_schema.ROUTINES. */
    abstract String showsEveryRoutine();

    // Beside a stored function, a view that runs as another user, through which planning may
    // reach a function or a sequence that the user cannot see, unless showsEveryRoutine shows the
    // user every one; given to the user directly, as a role's is not listed. A trigger does not
    // fire.
    @Override
    public Optional<String> writesWhilePlanning() {
      return Optional.of(
          "(" + callsOut() + ") UNION ALL (" + """
          SELECT 1 FROM information_schema.VIEWS WHERE SECURITY_TYPE = 'DEFINER' \
          AND CAST(DEFINER AS BINARY) <> CAST(CURRENT_USER() AS BINARY) \
          AND CAST(TABLE_SCHEMA AS BINARY) NOT IN %s \
          AND NOT EXISTS (SELECT 1 FROM information_schema.USER_PRIVILEGES \
          WHERE PRIVILEGE_TYPE = '%s' \
          AND CAST(GRANTEE AS BINARY) = CAST(CONCAT('''', SUBSTRING_INDEX(CURRENT_USER(), '@', 1), \
          '''@''', SUBSTRING_INDEX(CURRENT_USER(), '@', -1), '''') AS BINARY)) LIMIT 1)\
          """.formatted(SYSTEM, showsEveryRoutine()));
    }
  }

  // How their drivers connect alike.
  abstract static sealed class Connect implements ConnectDialect
      permits MariaDb.Connect, MySql.Connect {

    /** The English message of the driver that says that the server has no TLS. */
    abstract String noTls();

    // MariaDB names itself in its version, as in 12.3.3-MariaDB-ubu2404; MySQL does not.
    static boolean mariaDb(String version) {
      return version != null && version.toLowerCase(Locale.ROOT).contains("mariadb");
    }

    @Override
    public String ipv6(String address) {
      return address;
    }

    @Override
    public Map<String, String> properties() {
      return Map.of();
    }

    @Override
    public String readOnly() {
      return "SET SESSION TRANSACTION READ ONLY";
    }

    // tx_read_only is the older name, which MariaDB keeps beside transaction_read_only.
    @Override
    public Set<String> readWrite() {
      return Set.of("transaction_read_only", "tx_read_only", "read write");
    }

    @Override
    public ConnectionException.Failure refusal(
        SQLException e, String state, String message, boolean tls) {
      return switch (e.getErrorCode()) {
        // Unknown database, and no access to it, which is what a user without global
        // privileges gets for a database that does not exist.
        case 1044, 1049 -> ConnectionException.Failure.NO_SUCH_DATABASE;
        default ->
          // Both drivers give a missing TLS no code of its own; their messages are English only.
          tls && state.startsWith("08") && message.contains(noTls())
              ? ConnectionException.Failure.TLS_UNAVAILABLE
              : ConnectionException.Failure.OTHER;
      };
    }

    @Override
    public boolean defaultDatabaseIsUser() {
      return false;
    }
  }

  static final class Catalog implements CatalogDialect {

    private static final Set<String> MYSQL_SYSTEM =
        Set.of("information_schema", "mysql", "performance_schema", "sys");

    // Whether any index of the referencing table that holds this key column also holds a column
    // the user cannot see (a functional index part has COLUMN_NAME NULL and does not count as
    // hidden). InnoDB backs every foreign key with an index holding all its columns, so every
    // visible row of a partial key has this flag set.
    private static final String HIDDEN_INDEX_COLUMN = "EXISTS ("
        + "SELECT 1 FROM information_schema.STATISTICS s"
        + " JOIN information_schema.STATISTICS h"
        + " ON h.TABLE_SCHEMA = CAST(s.TABLE_SCHEMA AS BINARY)"
        + " AND h.TABLE_NAME = CAST(s.TABLE_NAME AS BINARY)"
        + " AND h.INDEX_NAME = CAST(s.INDEX_NAME AS BINARY)"
        + " WHERE s.TABLE_SCHEMA = CAST(f.TABLE_SCHEMA AS BINARY)"
        + " AND s.TABLE_NAME = CAST(f.TABLE_NAME AS BINARY)"
        + " AND s.COLUMN_NAME = CAST(f.COLUMN_NAME AS BINARY)"
        + " AND h.COLUMN_NAME IS NOT NULL"
        + " AND NOT EXISTS ("
        + "SELECT 1 FROM information_schema.COLUMNS c"
        + " WHERE c.TABLE_SCHEMA = CAST(h.TABLE_SCHEMA AS BINARY)"
        + " AND c.TABLE_NAME = CAST(h.TABLE_NAME AS BINARY)"
        + " AND c.COLUMN_NAME = CAST(h.COLUMN_NAME AS BINARY)))";

    private final boolean flagHiddenIndexColumns;
    private final boolean functionalIndexExpressions;
    private final boolean nullDefaultAsText;

    Catalog(
        boolean flagHiddenIndexColumns,
        boolean functionalIndexExpressions,
        boolean nullDefaultAsText) {
      this.flagHiddenIndexColumns = flagHiddenIndexColumns;
      this.functionalIndexExpressions = functionalIndexExpressions;
      this.nullDefaultAsText = nullDefaultAsText;
    }

    @Override
    public String databases() {
      return "SELECT SCHEMA_NAME FROM information_schema.SCHEMATA ORDER BY SCHEMA_NAME";
    }

    @Override
    public Database database(ResultSet rows) throws SQLException {
      var name = rows.getString(1);
      return new Database(name, systemDatabase(name));
    }

    @Override
    public boolean systemDatabase(String name) {
      return MYSQL_SYSTEM.contains(name);
    }

    @Override
    public String schemas() {
      throw new UnsupportedOperationException(NO_SCHEMAS);
    }

    @Override
    public boolean systemSchema(String name) {
      throw new UnsupportedOperationException(NO_SCHEMAS);
    }

    // MariaDB's sequences are tables to the server; they come later, with PostgreSQL's.
    @Override
    public String tables() {
      return "SELECT TABLE_NAME, CASE WHEN TABLE_TYPE IN ('VIEW', 'SYSTEM VIEW') THEN 'v' ELSE 'r' END"
          + " FROM information_schema.TABLES"
          + " WHERE TABLE_SCHEMA = ? AND TABLE_TYPE <> 'SEQUENCE' ORDER BY TABLE_NAME";
    }

    @Override
    public String containerExists() {
      return "SELECT 1 FROM information_schema.SCHEMATA WHERE SCHEMA_NAME = ?";
    }

    @Override
    public String allTables() {
      throw new UnsupportedOperationException(NO_SCHEMAS);
    }

    // shortcut: a temporary table of the session hides a persistent one of the same name from
    // information_schema, so the columns are the temporary one's; tell them apart if the browsing
    // connection ever creates temporary tables.
    @Override
    public String columns() {
      return columnsQuery("", table -> table + " = CAST(? AS BINARY)", "c.ORDINAL_POSITION");
    }

    @Override
    public String columnsOf(int tables) {
      return columnsQuery(
          "c.TABLE_NAME, ",
          table -> "CAST(%s AS BINARY) IN (%s)".formatted(table, binaryNames(tables)),
          "CAST(c.TABLE_NAME AS BINARY), c.ORDINAL_POSITION");
    }

    // Twice: once for the key's columns, once for the columns.
    @Override
    public String[] columnsParameters(String... names) {
      var twice = Arrays.copyOf(names, names.length * 2);
      System.arraycopy(names, 0, twice, names.length, names.length);
      return twice;
    }

    private String columnsQuery(String prefix, UnaryOperator<String> tables, String order) {
      // Generated columns carry their expression elsewhere, not as a default; MySQL's
      // DEFAULT_GENERATED marks an expression default and stays. MariaDB reports no default on a
      // nullable column as the text 'NULL' (while a string default 'NULL' is quoted as "'NULL'").
      var emptyDefault =
          nullDefaultAsText ? " OR CAST(c.COLUMN_DEFAULT AS BINARY) = CAST('NULL' AS BINARY)" : "";
      // The key's columns filtered by the names themselves in a table of their own, which DISTINCT,
      // of names in binary so that it keeps tables differing in case apart, keeps from being
      // merged into the join: MariaDB reads information_schema narrowed only by constants in a
      // WHERE, and joined by the columns' names it opens every table of the server.
      return """
          SELECT %sc.COLUMN_NAME, c.COLUMN_TYPE, c.IS_NULLABLE = 'YES', k.ORDINAL_POSITION,
            CASE WHEN UPPER(c.EXTRA) LIKE '%%VIRTUAL GENERATED%%'
              OR UPPER(c.EXTRA) LIKE '%%STORED GENERATED%%'
              OR UPPER(c.EXTRA) LIKE '%%PERSISTENT GENERATED%%'%s
              THEN NULL ELSE c.COLUMN_DEFAULT END,
            FALSE
          FROM information_schema.COLUMNS c
          LEFT JOIN (
            SELECT DISTINCT CAST(u.TABLE_NAME AS BINARY) AS TABLE_NAME,
              CAST(u.COLUMN_NAME AS BINARY) AS COLUMN_NAME, u.ORDINAL_POSITION
            FROM information_schema.KEY_COLUMN_USAGE u
            WHERE u.TABLE_SCHEMA = CAST(? AS BINARY) AND %s
              AND u.CONSTRAINT_NAME = CAST('PRIMARY' AS BINARY)
              AND u.REFERENCED_TABLE_NAME IS NULL) k
            ON k.TABLE_NAME = CAST(c.TABLE_NAME AS BINARY)
            AND k.COLUMN_NAME = CAST(c.COLUMN_NAME AS BINARY)
          WHERE c.TABLE_SCHEMA = CAST(? AS BINARY) AND %s
          ORDER BY %s""".formatted(
          prefix, emptyDefault, tables.apply("u.TABLE_NAME"), tables.apply("c.TABLE_NAME"), order);
    }

    @Override
    public String tableExists() {
      return "SELECT 1 FROM information_schema.TABLES WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ?";
    }

    // Two branches so the outgoing branch keeps a filter MariaDB can optimize on TABLE_SCHEMA and
    // TABLE_NAME, while the incoming branch reads across every database and skips self-references
    // already returned by the first branch. Exact binary comparisons and sort prevent names that
    // differ only in case or accents from matching or interleaving.
    @Override
    public String foreignKeys() {
      var select = "SELECT k.CONSTRAINT_NAME, k.TABLE_SCHEMA, k.TABLE_NAME,"
          + " k.REFERENCED_TABLE_SCHEMA, k.REFERENCED_TABLE_NAME,"
          + " k.COLUMN_NAME, k.REFERENCED_COLUMN_NAME,"
          + " r.UPDATE_RULE, r.DELETE_RULE, k.ORDINAL_POSITION"
          + " FROM information_schema.KEY_COLUMN_USAGE k"
          // MariaDB shows a key's rules only to a user with more than SELECT on its table.
          + " LEFT JOIN information_schema.REFERENTIAL_CONSTRAINTS r"
          + " ON r.CONSTRAINT_SCHEMA = CAST(k.CONSTRAINT_SCHEMA AS BINARY)"
          + " AND r.CONSTRAINT_NAME = CAST(k.CONSTRAINT_NAME AS BINARY)"
          + " AND r.TABLE_NAME = CAST(k.TABLE_NAME AS BINARY)";
      return "SELECT CONSTRAINT_NAME, TABLE_SCHEMA, TABLE_NAME,"
          + " REFERENCED_TABLE_SCHEMA, REFERENCED_TABLE_NAME,"
          + " COLUMN_NAME, REFERENCED_COLUMN_NAME, UPDATE_RULE, DELETE_RULE, "
          + (flagHiddenIndexColumns ? HIDDEN_INDEX_COLUMN : "FALSE")
          + " FROM ("
          + select
          + " WHERE k.TABLE_SCHEMA = CAST(? AS BINARY)"
          + " AND k.TABLE_NAME = CAST(? AS BINARY)"
          + " AND k.REFERENCED_TABLE_NAME IS NOT NULL"
          + " UNION ALL "
          + select
          + " WHERE k.REFERENCED_TABLE_SCHEMA = CAST(? AS BINARY)"
          + " AND k.REFERENCED_TABLE_NAME = CAST(? AS BINARY)"
          + " AND NOT (k.TABLE_SCHEMA = CAST(k.REFERENCED_TABLE_SCHEMA AS BINARY)"
          + " AND k.TABLE_NAME = CAST(k.REFERENCED_TABLE_NAME AS BINARY))"
          + ") f"
          + " ORDER BY CAST(CONSTRAINT_NAME AS BINARY), CAST(TABLE_SCHEMA AS BINARY),"
          + " CAST(TABLE_NAME AS BINARY), ORDINAL_POSITION";
    }

    @Override
    public String outgoingKeysOf(int tables) {
      return """
          SELECT f.TABLE_NAME, f.CONSTRAINT_NAME, f.TABLE_SCHEMA, f.TABLE_NAME,
            f.REFERENCED_TABLE_SCHEMA, f.REFERENCED_TABLE_NAME,
            f.COLUMN_NAME, f.REFERENCED_COLUMN_NAME, r.UPDATE_RULE, r.DELETE_RULE, %s
          FROM information_schema.KEY_COLUMN_USAGE f
          LEFT JOIN information_schema.REFERENTIAL_CONSTRAINTS r
            ON r.CONSTRAINT_SCHEMA = CAST(f.CONSTRAINT_SCHEMA AS BINARY)
            AND r.CONSTRAINT_NAME = CAST(f.CONSTRAINT_NAME AS BINARY)
            AND r.TABLE_NAME = CAST(f.TABLE_NAME AS BINARY)
          WHERE f.TABLE_SCHEMA = CAST(? AS BINARY)
            AND CAST(f.TABLE_NAME AS BINARY) IN (%s)
            AND f.REFERENCED_TABLE_NAME IS NOT NULL
          ORDER BY CAST(f.TABLE_NAME AS BINARY), CAST(f.CONSTRAINT_NAME AS BINARY),
            CAST(f.TABLE_SCHEMA AS BINARY), f.ORDINAL_POSITION""".formatted(
              flagHiddenIndexColumns ? HIDDEN_INDEX_COLUMN : "FALSE", binaryNames(tables));
    }

    // MySQL 8+ stores functional key parts with COLUMN_NAME NULL and an EXPRESSION column, which
    // MariaDB lacks. Exact binary comparisons and sort prevent names that differ only in case or
    // accents from matching or interleaving.
    @Override
    public String indexes() {
      return indexesQuery(
          "",
          "TABLE_NAME = CAST(? AS BINARY)",
          "INDEX_NAME = CAST('PRIMARY' AS BINARY) DESC, CAST(INDEX_NAME AS BINARY), SEQ_IN_INDEX");
    }

    @Override
    public String indexesOf(int tables) {
      return indexesQuery(
          "TABLE_NAME, ",
          "CAST(TABLE_NAME AS BINARY) IN (" + binaryNames(tables) + ")",
          "CAST(TABLE_NAME AS BINARY), INDEX_NAME = CAST('PRIMARY' AS BINARY) DESC,"
              + " CAST(INDEX_NAME AS BINARY), SEQ_IN_INDEX");
    }

    private String indexesQuery(String prefix, String tableFilter, String order) {
      var column = functionalIndexExpressions ? "COALESCE(COLUMN_NAME, EXPRESSION)" : "COLUMN_NAME";
      return """
          SELECT %sINDEX_NAME, %s, NON_UNIQUE = 0,
            INDEX_NAME = CAST('PRIMARY' AS BINARY), FALSE
          FROM information_schema.STATISTICS
          WHERE TABLE_SCHEMA = CAST(? AS BINARY) AND %s
          ORDER BY %s""".formatted(prefix, column, tableFilter, order);
    }

    private static String binaryNames(int tables) {
      if (tables < 1) {
        throw new IllegalArgumentException("tables must be at least 1, was " + tables);
      }
      var placeholders = new StringBuilder("CAST(? AS BINARY)");
      for (int i = 1; i < tables; i++) {
        placeholders.append(", CAST(? AS BINARY)");
      }
      return placeholders.toString();
    }

    @Override
    public boolean restrictIsNoAction() {
      return true;
    }

    @Override
    public boolean listsPrivilegedColumnsOnly() {
      return true;
    }
  }

  // Their lexical rules alike, with each one's key words and kinds of executable comments.
  static final class Syntax implements SyntaxDialect {

    // Typed often on MariaDB and MySQL, each in MySQL's list; MariaDB has sequences as well.
    static final Set<String> TYPED = Words.words("""
        AUTO_INCREMENT CHARSET DATABASES DATE DESCRIBE DUPLICATE ENGINE IGNORE PROCESSLIST STATUS
        UNSIGNED USE VARIABLES VIRTUAL WAIT
        """);

    private static final Pattern EXECUTABLE = Pattern.compile("/\\*!(\\d*)");
    private static final Pattern SQL_MODE =
        Pattern.compile("(?is)\\s*SET\\s+(?:SESSION\\s+|LOCAL\\s+|@@SESSION\\.|@@LOCAL\\.|@@)?"
            + "sql_mode\\s*:?=\\s*");
    private static final Pattern MODE_TEXT = Pattern.compile("(['\"])([^'\"\\\\]*)\\1");
    // ANSI_QUOTES and the modes that set it.
    private static final Set<String> QUOTED_NAMES =
        Set.of("ANSI_QUOTES", "ANSI", "DB2", "MAXDB", "MSSQL", "ORACLE", "POSTGRESQL");
    // MariaDB takes executable comments of MySQL 5.7 and later for MySQL's alone.
    private static final int BOTH_RUN = 50700;

    private final Set<String> reserved;
    private final Set<String> offered;
    private final List<String> executableComments;
    private final List<String> castTypes;
    private final UnaryOperator<List<String>> valuesColumns;

    Syntax(
        Set<String> reserved,
        Set<String> offered,
        List<String> executableComments,
        List<String> castTypes,
        UnaryOperator<List<String>> valuesColumns) {
      this.reserved = reserved;
      this.offered = offered;
      this.executableComments = executableComments;
      this.castTypes = castTypes;
      this.valuesColumns = valuesColumns;
    }

    // MySQL's names of a VALUES list's columns: column_0, column_1 and so on.
    static List<String> numbered(List<String> firstRow) {
      return IntStream.range(0, firstRow.size()).mapToObj(n -> "column_" + n).toList();
    }

    // MariaDB's: each its first row's value as written, a string's without its quotes, as a
    // SELECT item without an alias is named; none where a string is of another form.
    static List<String> byValue(List<String> firstRow) {
      var names = new ArrayList<String>();
      for (var value : firstRow) {
        var name = valueName(value);
        if (name == null) {
          return List.of();
        }
        names.add(name);
      }
      return names;
    }

    // A value's name, or null for a string that the server names otherwise: one with a backslash,
    // joined to another or after a prefix, as 'a' 'b', N'a' and _utf8mb4'a'.
    private static String valueName(String value) {
      int at = firstQuote(value);
      if (at < 0) {
        return value;
      }
      if (at > 0) {
        char before = value.charAt(at - 1);
        return Character.isLetterOrDigit(before) || before == '_' ? null : value;
      }
      var quote = value.substring(0, 1);
      if (value.length() < 2 || !value.endsWith(quote)) {
        return null;
      }
      var inner = value.substring(1, value.length() - 1);
      boolean plain =
          inner.indexOf('\\') < 0 && inner.replace(quote + quote, "").indexOf(quote.charAt(0)) < 0;
      return plain ? inner.replace(quote + quote, quote) : null;
    }

    private static int firstQuote(String value) {
      int single = value.indexOf('\'');
      int dual = value.indexOf('"');
      return single < 0 || dual >= 0 && dual < single ? dual : single;
    }

    @Override
    public char identifierQuote() {
      return '`';
    }

    // As MariaDB and MySQL read a plain string by default, without NO_BACKSLASH_ESCAPES.
    @Override
    public boolean backslashEscapes() {
      return true;
    }

    @Override
    public Optional<Boolean> escapesAfter(CharSequence statement) {
      return quotingAfter(statement).map(Quoting::escapes);
    }

    // A SET of the session's sql_mode, also in an executable comment as mysqldump writes it: a
    // text of its words, or any other value, as a variable that puts the mode back as it was,
    // which is taken for the default.
    @Override
    public Optional<Quoting> quotingAfter(CharSequence statement) {
      var comment = EXECUTABLE.matcher(statement);
      var from = 0;
      if (comment.lookingAt()) {
        if (!bothRun(comment.group(1))) {
          return Optional.empty();
        }
        from = comment.end();
      }
      var set = SQL_MODE.matcher(statement).region(from, statement.length());
      if (!set.lookingAt()) {
        return Optional.empty();
      }
      var text = MODE_TEXT
          .matcher(statement)
          .region(afterComments(statement, set.end()), statement.length());
      return Optional.of(text.lookingAt() ? quotingOf(text.group(2)) : quoting());
    }

    @Override
    public Quoting quoting() {
      return new Quoting(backslashEscapes(), false);
    }

    @Override
    public Optional<String> quotingQuery() {
      return Optional.of("SELECT @@SESSION.sql_mode");
    }

    // The words of an sql_mode as @@sql_mode lists them or a SET names them. MSSQL, which MySQL
    // dropped in 8.0, quotes names in brackets on MariaDB.
    @Override
    public Quoting quotingOf(String setting) {
      boolean escapes = true;
      boolean brackets = false;
      boolean names = false;
      for (var word : setting.split(",")) {
        var mode = word.strip().toUpperCase(Locale.ROOT);
        escapes &= !mode.equals("NO_BACKSLASH_ESCAPES");
        brackets |= mode.equals("MSSQL");
        names |= QUOTED_NAMES.contains(mode);
      }
      return new Quoting(escapes, brackets, names);
    }

    // MariaDB's MSSQL mode; MySQL 5.7's, which had no brackets, is read so all the same.
    @Override
    public boolean bracketNames() {
      return true;
    }

    // The offset after the white space and comments, but for an executable one, from the offset on.
    private static int afterComments(CharSequence text, int from) {
      int at = from;
      int was = -1;
      while (at != was) {
        was = at;
        while (at < text.length() && Character.isWhitespace(text.charAt(at))) {
          at++;
        }
        at = afterComment(text, at);
      }
      return at;
    }

    // The offset after the comment at the offset, or the offset where none begins there.
    private static int afterComment(CharSequence text, int at) {
      var rest = text.subSequence(at, text.length()).toString();
      if (rest.startsWith("/*") && !rest.startsWith("/*!")) {
        int close = rest.indexOf("*/", 2);
        return close < 0 ? at : at + close + 2;
      }
      if (rest.startsWith("#") || rest.startsWith("-- ") || rest.startsWith("--\t")) {
        int end = rest.indexOf('\n');
        return end < 0 ? text.length() : at + end + 1;
      }
      return at;
    }

    // Of an executable comment, whether MariaDB and MySQL both run it, as mysqldump's of 4.1 and
    // 5.0; one of another version, which one of them skips, is not followed.
    private static boolean bothRun(String version) {
      return version.isEmpty() || version.length() == 5 && Integer.parseInt(version) < BOTH_RUN;
    }

    @Override
    public boolean doubleQuotedStrings() {
      return true;
    }

    @Override
    public boolean escapeStrings() {
      return false;
    }

    @Override
    public boolean dollarQuotedStrings() {
      return false;
    }

    @Override
    public boolean dashCommentNeedsSpace() {
      return true;
    }

    @Override
    public boolean hashComments() {
      return true;
    }

    @Override
    public boolean nestedComments() {
      return false;
    }

    @Override
    public List<String> executableComments() {
      return executableComments;
    }

    // As their command-line clients do.
    @Override
    public boolean clientDelimiter() {
      return true;
    }

    // A routine's body with semicolons needs DELIMITER, as their clients split at each.
    @Override
    public boolean atomicBodies() {
      return false;
    }

    @Override
    public boolean userVariables() {
      return true;
    }

    @Override
    public boolean limitBoundsChanges() {
      return true;
    }

    @Override
    public boolean foldsNamesToLowerCase() {
      return false;
    }

    @Override
    public boolean caseSensitiveNames() {
      return false;
    }

    @Override
    public List<String> valuesColumns(List<String> firstRow) {
      return valuesColumns.apply(firstRow);
    }

    @Override
    public Set<String> reservedWords() {
      return reserved;
    }

    @Override
    public Set<String> offeredWords() {
      return offered;
    }

    @Override
    public boolean aliasesInHaving() {
      return true;
    }

    @Override
    public boolean qualifiedSetTargets() {
      return true;
    }

    @Override
    public boolean bareOffset() {
      return false;
    }

    @Override
    public boolean doubleColonCast() {
      return false;
    }

    @Override
    public List<String> castTypes() {
      return castTypes;
    }

    /**
     * As in {@code CREATE USER u IDENTIFIED BY …, SET PASSWORD = …} and a replica's {@code CHANGE
     * REPLICATION SOURCE TO SOURCE_PASSWORD = …}, once {@code MASTER_PASSWORD}.
     */
    @Override
    public Set<String> passwordWords() {
      return Set.of("PASSWORD", "IDENTIFIED", "SOURCE_PASSWORD", "MASTER_PASSWORD");
    }
  }

  // Numbers travel as numbers, as a value written into a column of a number goes through floating
  // point where it comes as a text; binary data, bit values and geometries, which the servers send
  // as they store them, as their bytes; anything else as the server's text, which it reads as the
  // column's type. Both sessions write and read moments in UTC, which repeats no hour, and take a
  // zero written into an auto-increment as the zero it is, not as the next value.
  static final class Transfer implements TransferDialect {

    private static final Set<String> NUMBERS = Set.of(
        "tinyint",
        "smallint",
        "mediumint",
        "int",
        "integer",
        "bigint",
        "decimal",
        "numeric",
        "year");
    private static final Set<String> BYTES = Set.of(
        "bit",
        "binary",
        "varbinary",
        "tinyblob",
        "blob",
        "mediumblob",
        "longblob",
        "geometry",
        "point",
        "linestring",
        "polygon",
        "multipoint",
        "multilinestring",
        "multipolygon",
        "geometrycollection",
        "geomcollection");
    private static final Set<String> TIMES = Set.of("date", "time", "datetime", "timestamp");

    private static String base(Column column) {
      return column.type().toLowerCase(Locale.ROOT).split("[( ]", 2)[0];
    }

    @Override
    public Carry carry(Column column) {
      var base = base(column);
      if (NUMBERS.contains(base)) {
        return Carry.NUMBER;
      }
      return BYTES.contains(base) ? Carry.BYTES : Carry.TEXT;
    }

    // As the server writes them: the drivers' conversions of a date or a number, a tinyint(1)
    // among them, are not the server's text. A float the servers write with six digits, which
    // need not name it; as a double, which holds it exactly, they write as many as name it.
    @Override
    public String read(Column column, String name) {
      var base = base(column);
      if (base.equals(FLOAT)) {
        return "(" + name + " + 0e0)";
      }
      return NUMBERS.contains(base) || TIMES.contains(base) ? "CAST(" + name + " AS CHAR)" : name;
    }

    @Override
    public void bind(PreparedStatement statement, int index, Object value) throws SQLException {
      switch (value) {
        case null -> statement.setNull(index, Types.NULL);
        case String text -> statement.setString(index, text);
        case BigDecimal number -> statement.setBigDecimal(index, number);
        case byte[] bytes -> statement.setBytes(index, bytes);
        default -> throw new IllegalArgumentException("No value to copy: " + value.getClass());
      }
    }

    // As mysqldump's files do, for the session alone.
    @Override
    public List<String> keyChecks(boolean on) {
      return List.of("SET SESSION foreign_key_checks = " + (on ? "1" : "0"));
    }

    // The source's server waits this long for a batch to be written before it gives up the rows
    // it sends. The session's other modes stay.
    @Override
    public List<String> prepare() {
      return List.of(
          "SET time_zone = '+00:00'",
          "SET SESSION net_write_timeout = 600",
          "SET SESSION sql_mode = CONCAT_WS(',', NULLIF(@@SESSION.sql_mode, ''),"
              + " 'NO_AUTO_VALUE_ON_ZERO')");
    }

    // By what the column's EXTRA says, which every version has.
    @Override
    public String generated() {
      return "SELECT column_name FROM information_schema.columns"
          + " WHERE table_schema = ? AND table_name = ?"
          + " AND (extra LIKE '%VIRTUAL%' OR extra LIKE '%STORED%' OR extra LIKE '%PERSISTENT%')";
    }

    @Override
    public String taken() {
      return "SELECT constraint_name FROM information_schema.table_constraints"
          + " WHERE constraint_schema = ? AND table_name <> ?"
          + " AND constraint_type IN ('FOREIGN KEY', 'CHECK')";
    }

    // By the engine of the table, as the server says whether it has transactions.
    @Override
    public Optional<String> transactional() {
      return Optional.of("SELECT e.transactions = 'YES' FROM information_schema.tables t"
          + " JOIN information_schema.engines e ON e.engine = t.engine"
          + " WHERE t.table_schema = ? AND t.table_name = ?");
    }

    // The database is the table's own.
    @Override
    public String identity() {
      return "SELECT @@hostname, @@port, @@datadir";
    }

    @Override
    public Optional<String> statementLimit() {
      return Optional.of("SELECT @@max_allowed_packet");
    }

    @Override
    public String insertInto(String table, List<String> columns, boolean overriding) {
      return "INSERT INTO " + table + " (" + String.join(", ", columns) + ") VALUES";
    }

    @Override
    public void written(
        Connection connection, Provider provider, Table table, List<String> columns) {
      // Nothing to do: their auto-increments move past the values written by themselves.
    }
  }

  // What their drivers do alike.
  abstract static sealed class Session implements SessionDialect
      permits MariaDb.Session, MySql.Session {

    // Bits of the server status that MariaDB and MySQL send with every OK and EOF.
    static final int SERVER_STATUS_IN_TRANS = 1;
    static final int SERVER_STATUS_AUTOCOMMIT = 2;

    // MariaDB's and MySQL's statement that does nothing, whose answer carries the server's status.
    private static final Optional<String> NOTHING = Optional.of("DO 0");

    // The server status that their drivers read is current only right after a result ended well:
    // an error carries none, and MySQL Connector/J clears it while it streams rows and once it
    // closes them.

    @Override
    public Transaction transaction(Connection connection, int status) {
      if (status < 0) {
        return Transaction.UNKNOWN;
      }
      return (status & SERVER_STATUS_IN_TRANS) == 0 ? Transaction.NONE : Transaction.OPEN;
    }

    /** Whether auto-commit is on as the status says, or null where it is not known. */
    @Override
    public Boolean autoCommit(Connection connection, int status) {
      return status < 0 ? null : (status & SERVER_STATUS_AUTOCOMMIT) != 0;
    }

    @Override
    public Optional<String> statusQuery() {
      return NOTHING;
    }

    // Their drivers' cancel waits for the server's answer to its KILL QUERY.
    @Override
    public boolean cancelAnswered() {
      return true;
    }

    @Override
    public int fetchSize(int count) {
      return count == Integer.MAX_VALUE ? 0 : count + 1;
    }

    @Override
    public Set<String> queriesInOwnTransaction() {
      return Set.of();
    }

    // MariaDB and MySQL send their warnings only when asked, which they cannot be while rows are on
    // their way.
    @Override
    public boolean warningsKeptByDriver() {
      return false;
    }

    // MariaDB sends the rows while they are read, and waits for the client; MySQL likewise.
    @Override
    public boolean pendingRowsHoldConnection() {
      return true;
    }
  }

  /**
   * Their process lists, alike but for how long a thread has been in its state: MariaDB tells it
   * to the millisecond, MySQL in whole seconds.
   */
  static final class Monitor implements MonitorDialect {

    private final String elapsed; // the seconds in its state, as a column of the list
    private final String variables; // the query that tells their sources
    private final String locks;

    Monitor(String elapsed, String variables, String locks) {
      this.elapsed = elapsed;
      this.variables = variables;
      this.locks = locks;
    }

    @Override
    public List<String> variables() {
      return List.of(variables, "SHOW GLOBAL VARIABLES");
    }

    @Override
    public String status() {
      return "SHOW GLOBAL STATUS";
    }

    @Override
    public String locks() {
      return locks;
    }

    // Without the PROCESS privilege the server lists the user's own threads alone.
    @Override
    public String sessions() {
      return "SELECT ID, ID = CONNECTION_ID(), USER, HOST, DB, COMMAND, STATE, INFO, " + elapsed
          + " FROM information_schema.PROCESSLIST ORDER BY ID";
    }

    // An unknown thread fails as NO_SUCH_SESSION. A thread id is not used again while the server
    // runs, so End reaches the session asked about; KILL QUERY cannot check that the thread still
    // runs the statement asked about, as the server has no statement id to give it.
    @Override
    public Stop cancel(ServerSession session) {
      return new Stop("KILL QUERY " + Long.parseLong(session.operation()), List.of());
    }

    @Override
    public Stop end(ServerSession session) {
      return new Stop("KILL " + Long.parseLong(session.id()), List.of());
    }

    // A thread's state that waits says what for; any other says what the command does.
    @Override
    public ServerSession session(ResultSet row) throws SQLException {
      var id = row.getString(1);
      var command = MonitorRows.text(row, 6);
      var stage = MonitorRows.text(row, 7);
      boolean waits = stage.startsWith("Waiting") || stage.equals("Locked");
      boolean runs = command.equals("Query") || command.equals("Execute");
      return new ServerSession(
          id,
          runs ? id : "",
          "",
          "",
          row.getBoolean(2),
          true,
          MonitorRows.text(row, 3),
          MonitorRows.text(row, 4),
          MonitorRows.text(row, 5),
          waits || command.equals("Sleep") ? command : MonitorRows.joined(": ", command, stage),
          MonitorRows.text(row, 8),
          MonitorRows.seconds(row, 9),
          waits ? stage : "");
    }
  }

  // A database holds the tables itself: every query takes its name.
  static final class Find implements FindDialect {

    private static String of(Scope scope, String sql) {
      if (scope != Scope.CONTAINER) {
        throw new UnsupportedOperationException(NO_SCHEMAS);
      }
      return sql;
    }

    // MariaDB's sequences are tables to the server, as the catalog leaves them out.
    // shortcut: TABLE_ROWS is InnoDB's sampled estimate, which may be stale or far off and which
    // the rows of a table never show for that reason; it only guides the choice of tables here.
    @Override
    public String tables(Scope scope) {
      return of(scope, """
          SELECT TABLE_SCHEMA, TABLE_NAME,
            CASE WHEN TABLE_TYPE IN ('VIEW', 'SYSTEM VIEW') THEN 'v' ELSE 'r' END,
            TABLE_ROWS, DATA_LENGTH, FALSE
          FROM information_schema.TABLES
          WHERE TABLE_SCHEMA = ? AND TABLE_TYPE <> 'SEQUENCE'
          ORDER BY TABLE_NAME""");
    }

    @Override
    public String columns(Scope scope) {
      return of(scope, """
          SELECT TABLE_SCHEMA, TABLE_NAME, COLUMN_NAME, COLUMN_TYPE
          FROM information_schema.COLUMNS
          WHERE TABLE_SCHEMA = ?
          ORDER BY TABLE_NAME, ORDINAL_POSITION""");
    }

    @Override
    public String views(Scope scope) {
      return of(scope, """
          SELECT TABLE_SCHEMA, TABLE_NAME, VIEW_DEFINITION
          FROM information_schema.VIEWS
          WHERE TABLE_SCHEMA = ?
          ORDER BY TABLE_NAME""");
    }

    @Override
    public String routines(Scope scope) {
      return of(scope, """
          SELECT ROUTINE_SCHEMA, ROUTINE_NAME,
            CASE WHEN ROUTINE_TYPE = 'PROCEDURE' THEN 'p' ELSE 'f' END, ROUTINE_DEFINITION
          FROM information_schema.ROUTINES
          WHERE ROUTINE_SCHEMA = ? AND ROUTINE_TYPE IN ('FUNCTION', 'PROCEDURE')
          ORDER BY ROUTINE_NAME""");
    }

    @Override
    public String triggers(Scope scope) {
      return of(scope, """
          SELECT TRIGGER_SCHEMA, EVENT_OBJECT_TABLE, TRIGGER_NAME, ACTION_STATEMENT
          FROM information_schema.TRIGGERS
          WHERE TRIGGER_SCHEMA = ?
          ORDER BY EVENT_OBJECT_TABLE, TRIGGER_NAME""");
    }

    private static final Set<String> TEXTS =
        Set.of("char", "varchar", "tinytext", "text", "mediumtext", "longtext", "enum", "set");
    private static final Set<String> NUMBERS = Set.of(
        "tinyint", "smallint", "mediumint", "int", "integer", "bigint", "decimal", "numeric");

    // As COLUMN_TYPE writes it, with a length, the values of an enum or unsigned after the name.
    @Override
    public Holds holds(String type) {
      int end = 0;
      while (end < type.length() && Character.isLetter(type.charAt(end))) {
        end++;
      }
      var base = type.substring(0, end).toLowerCase(Locale.ROOT);
      if (TEXTS.contains(base)) {
        return Holds.TEXT;
      }
      if (NUMBERS.contains(base)) {
        return Holds.NUMBER;
      }
      return switch (base) {
        case "double", "real" -> Holds.DOUBLE;
        case FLOAT -> Holds.FLOAT;
        default -> Holds.OTHER;
      };
    }

    // A text column as it is, which the conditions convert to UTF-8 and compare by its bytes or
    // its letters' lower case, not by its collation.
    @Override
    public String asText(String column, Holds holds) {
      return holds == Holds.TEXT ? column : "CAST(" + column + " AS CHAR)";
    }

    // A float as one, which the number would be compared as a double with: MariaDB 10.4.5 and
    // MySQL 8.0.17 cast to it.
    @Override
    public String equalNumber(String column, String type, String number) {
      return holds(type) == Holds.FLOAT
          ? column + " = CAST(" + number + " AS FLOAT)"
          : column + " = " + number;
    }
  }
}
