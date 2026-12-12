package dev.hoori.db.core.dialect;

import static dev.hoori.db.core.connection.Capability.CONNECTION_PER_DATABASE;
import static dev.hoori.db.core.connection.Capability.EXPLAIN;
import static dev.hoori.db.core.connection.Capability.TRANSACTIONAL_DDL;
import static dev.hoori.db.core.dialect.Since.always;

import dev.hoori.db.core.connect.ConnectionException;
import dev.hoori.db.core.connection.Capability;
import dev.hoori.db.core.connection.ConnectionParameters;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.connection.ServerVersion;
import dev.hoori.db.core.connection.Tls;
import dev.hoori.db.core.data.RowsDialect;
import dev.hoori.db.core.data.SqliteRows;
import dev.hoori.db.core.definition.DefinitionDialect;
import dev.hoori.db.core.definition.TableDialect;
import dev.hoori.db.core.definition.ViewDialect;
import dev.hoori.db.core.driver.Driver;
import dev.hoori.db.core.dump.DumpDialect;
import dev.hoori.db.core.execution.Failure;
import dev.hoori.db.core.execution.Transaction;
import dev.hoori.db.core.log.Journal;
import dev.hoori.db.core.log.Outcome;
import dev.hoori.db.core.log.Purpose;
import dev.hoori.db.core.nullability.NullabilityDialect;
import dev.hoori.db.core.sql.Statements;
import dev.hoori.db.core.types.SqliteTypes;
import dev.hoori.db.core.types.TypesDialect;
import java.io.Reader;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.function.Supplier;
import java.util.stream.IntStream;

/** SQLite embedded in Xerial's JDBC driver. Each lane opens the same file as main. */
public final class Sqlite implements Dialect {
  private static final String BEGIN = "BEGIN";
  private static final String ROLLBACK = "ROLLBACK";
  private static final String SCHEME = "sqlite";
  private static final String EXPLAIN_PREFIX = "EXPLAIN QUERY PLAN ";
  private static final ServerVersion OLDEST_ENGINE = new ServerVersion(3, 54, 1);
  public static final Sqlite INSTANCE = new Sqlite();

  // Xerial appends its driver revision to the version of the bundled SQLite engine.
  private final Driver driver =
      new Driver("org.xerial", "sqlite-jdbc", "org.sqlite.JDBC", List.of(), OLDEST_ENGINE + ".0");
  private final Map<Capability, Since> capabilities = Map.of(
      CONNECTION_PER_DATABASE,
      always(),
      TRANSACTIONAL_DDL,
      always(),
      EXPLAIN,
      always(EXPLAIN_PREFIX));
  private final ConnectDialect connecting = new Connect();
  private final SqliteCatalog catalog = new SqliteCatalog();
  private final SyntaxDialect syntax = new Syntax();
  private final ClientDialect client = new Client();
  private final SessionDialect session = new Session();
  private final ErrorDialect errors = new Errors();
  private final PlanDialect plan = new Plan();
  private final RowsDialect rows = new SqliteRows();
  private final TypesDialect types = new SqliteTypes();

  private Sqlite() {}

  @Override
  public String displayName() {
    return "SQLite";
  }

  @Override
  public String storedName() {
    return SCHEME;
  }

  @Override
  public boolean fileBased() {
    return true;
  }

  @Override
  public int defaultPort() {
    return 0;
  }

  @Override
  public Driver driver() {
    return driver;
  }

  @Override
  public String driverName() {
    return "Xerial SQLite JDBC";
  }

  @Override
  public Map<Capability, Since> capabilities() {
    return capabilities;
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
  public FindDialect find() {
    return catalog;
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
  public ErrorDialect errors() {
    return errors;
  }

  @Override
  public PlanDialect plan() {
    return plan;
  }

  @Override
  public RowsDialect rows() {
    return rows;
  }

  @Override
  public TypesDialect types() {
    return types;
  }

  @Override
  public RoutineDialect routines() {
    throw new UnsupportedOperationException("No stored routines");
  }

  @Override
  public MonitorDialect monitor() {
    throw new UnsupportedOperationException("No server sessions");
  }

  @Override
  public DefinitionDialect definitions() {
    throw new UnsupportedOperationException();
  }

  @Override
  public TableDialect tables() {
    return TableDialect.FILE;
  }

  @Override
  public ViewDialect views() {
    throw new UnsupportedOperationException();
  }

  @Override
  public TransferDialect transfer() {
    throw new UnsupportedOperationException();
  }

  @Override
  public DumpDialect dump() {
    throw new UnsupportedOperationException();
  }

  @Override
  public NullabilityDialect nullability() {
    throw new UnsupportedOperationException();
  }

  private static final class Connect implements ConnectDialect {
    @Override
    public String scheme() {
      return SCHEME;
    }

    @Override
    public String catalog(Connection connection) {
      return "main";
    }

    @Override
    public ConnectionParameters file(String path, boolean readOnly) {
      // Only a file chooser's New creates a file. OPEN_READONLY or OPEN_READWRITE, without
      // OPEN_CREATE. Escape '?' and '#' in filenames before the driver looks for URI options.
      return new ConnectionParameters(
          "jdbc:sqlite:" + Path.of(path).toUri().toASCIIString(),
          Map.of("open_mode", readOnly ? "1" : "2", "foreign_keys", "true"));
    }

    @Override
    public String ipv6(String address) {
      throw new UnsupportedOperationException();
    }

    @Override
    public Map<String, String> tls(Tls tls) {
      return Map.of();
    }

    @Override
    public Map<String, String> properties() {
      return Map.of();
    }

    @Override
    public Optional<String> databaseProperty() {
      return Optional.empty();
    }

    @Override
    public Map<String, String> timeouts(Duration timeout) {
      return Map.of();
    }

    @Override
    public ConnectionException.Failure refusal(
        SQLException e, String state, String message, boolean tls) {
      return e.getErrorCode() == 14
          ? ConnectionException.Failure.NO_SUCH_DATABASE
          : ConnectionException.Failure.OTHER;
    }

    @Override
    public boolean defaultDatabaseIsUser() {
      return false;
    }

    @Override
    public String readOnly() {
      return "PRAGMA query_only = ON";
    }

    @Override
    public Set<String> readWrite() {
      return Set.of("query_only", "attach", "vacuum", "restore", "backup");
    }
  }

  private static final class Errors implements ErrorDialect {
    @Override
    public Set<String> states(Condition condition) {
      return Set.of();
    }

    @Override
    public Set<Integer> codes(Condition condition) {
      return switch (condition) {
        case ACCESS_DENIED -> Set.of(3, 8, 23);
        case READ_ONLY -> Set.of(8);
        case TIMEOUT -> Set.of(5, 6);
        case CANCELLED -> Set.of(9);
        case CONSTRAINT -> Set.of(19);
        case VALUE -> Set.of(18, 20);
        default -> Set.of();
      };
    }

    @Override
    public Failure failure(
        Failure.Kind kind, SQLException e, String message, String state, int code) {
      var reason = code == 1 ? Failure.Kind.INVALID : kind;
      return new Failure(reason, message, state, code, 0, "", 0, 0, "", "", "", "");
    }
  }

  private static final class Plan implements PlanDialect {
    @Override
    public String beginReadOnly() {
      return BEGIN;
    }

    @Override
    public String beginReadWrite() {
      return BEGIN;
    }

    @Override
    public String rollback() {
      return ROLLBACK;
    }

    @Override
    public String commit() {
      return "COMMIT";
    }

    @Override
    public String callsOut() {
      return "SELECT 1 WHERE FALSE";
    }

    @Override
    public Optional<String> writesWhilePlanning() {
      return Optional.empty();
    }

    @Override
    public String explain(String sql) {
      return EXPLAIN_PREFIX + sql;
    }

    @Override
    public String explainJson(String sql) {
      return explain(sql);
    }

    @Override
    public String explainAnalyze(String sql) {
      throw new UnsupportedOperationException();
    }

    @Override
    public boolean rollsBackWrites() {
      return false;
    }

    @Override
    public boolean estimatesRows() {
      return false;
    }

    @Override
    public String line(ResultSet result) throws SQLException {
      // QUERY PLAN gives id, parent, auxiliary and detail. Plain EXPLAIN gives VM instructions.
      var line = new java.util.StringJoiner("  ");
      int n = result.getMetaData().getColumnCount();
      for (int i = 1; i <= n; i++) {
        if (n != 4 || i != 3) line.add(java.util.Objects.toString(result.getString(i), ""));
      }
      return line.toString();
    }

    @Override
    public OptionalLong rows(ResultSet result, String sql, Provider provider) {
      return OptionalLong.empty();
    }
  }

  private static final class Client implements ClientDialect {
    @Override
    public boolean backslashCommands() {
      return false;
    }

    @Override
    public Set<String> skippedCommands() {
      return Set.of();
    }

    @Override
    public boolean controlsTransaction(List<String> words) {
      return !words.isEmpty()
          && switch (words.getFirst()) {
            case "begin", "commit", "end", "rollback", "savepoint", "release" -> true;
            default -> false;
          };
    }

    @Override
    public boolean commitsImplicitly(List<String> words) {
      return false;
    }

    @Override
    public boolean mayEndUnseen(List<String> words) {
      return false;
    }

    @Override
    public TableLocks tableLocks(List<String> words) {
      return TableLocks.KEEPS;
    }

    @Override
    public boolean copiesFromClient(String first, Supplier<List<String>> words) {
      return false;
    }

    @Override
    public String endOfRows() {
      throw new UnsupportedOperationException();
    }

    @Override
    public long copyIn(Connection connection, String sql, Reader rows) {
      throw new UnsupportedOperationException();
    }
  }

  private static final class Session implements SessionDialect {
    @Override
    public int status(Connection connection) {
      return -1;
    }

    // Xerial reports the JDBC mode even after an explicit BEGIN or SAVEPOINT in Auto.
    private final Set<Connection> explicit =
        Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));

    @Override
    public Transaction transaction(Connection connection, int status) {
      return jdbcAutoCommit(connection)
          .map(auto -> auto && !explicit.contains(connection) ? Transaction.NONE : Transaction.OPEN)
          .orElse(Transaction.UNKNOWN);
    }

    @Override
    public void afterStatement(Connection connection, int status, String sql, boolean succeeded)
        throws SQLException {
      boolean auto = connection.getAutoCommit();
      if (!succeeded) {
        // An error may have rolled the whole transaction back (e.g. ON CONFLICT ROLLBACK).
        if (!auto || explicit.contains(connection)) checkTransaction(connection, auto);
        return;
      }
      switch (Statements.firstWord(sql, Provider.SQLITE).toUpperCase(Locale.ROOT)) {
        case String word
        when auto && (BEGIN.equals(word) || "SAVEPOINT".equals(word)) -> explicit.add(connection);
        case "COMMIT", "END" -> {
          explicit.remove(connection);
          if (!auto) control(connection, BEGIN);
        }
        case ROLLBACK, "RELEASE" -> checkTransaction(connection, auto);
        default -> {
          /* The transaction continues. */
        }
      }
    }

    // ROLLBACK TO and a nested RELEASE leave the transaction open. Like Xerial, use a
    // deferred BEGIN to tell. Only roll back our own empty transaction, and in Manual
    // leave it open as JDBC commit/rollback do. Never probe with RETURNING rows pending.
    private void checkTransaction(Connection connection, boolean auto) throws SQLException {
      try {
        control(connection, BEGIN);
      } catch (SQLException e) {
        if (e.getErrorCode() == 1 && e.getMessage().contains("within a transaction")) return;
        throw e;
      }
      if (auto) control(connection, ROLLBACK);
      explicit.remove(connection);
    }

    private static void control(Connection connection, String sql) throws SQLException {
      Journal.sql(Provider.SQLITE, Purpose.TRANSACTION, sql, _ -> Outcome.DONE, () -> {
        try (var statement = connection.createStatement()) {
          statement.execute(sql);
          return null;
        }
      });
    }

    @Override
    public Boolean autoCommit(Connection connection, int status) {
      return jdbcAutoCommit(connection).orElse(null);
    }

    private static Optional<Boolean> jdbcAutoCommit(Connection connection) {
      try {
        return Optional.of(connection.getAutoCommit());
      } catch (SQLException _) {
        return Optional.empty();
      }
    }

    @Override
    public Optional<String> statusQuery() {
      return Optional.empty();
    }

    @Override
    public void followAutoCommit(Connection connection, int status) {
      // JDBC keeps the mode.
    }

    @Override
    public void keepWriteTimeout(Connection connection) {
      // There is no network timeout.
    }

    @Override
    public void cancel(Connection connection, Statement statement) throws SQLException {
      statement.cancel();
    }

    @Override
    public boolean cancelAnswered() {
      return true;
    }

    @Override
    public int fetchSize(int count) {
      return 0;
    }

    @Override
    public Set<String> queriesInOwnTransaction() {
      return Set.of();
    }

    @Override
    public boolean warningsKeptByDriver() {
      return false;
    }

    @Override
    public boolean pendingRowsHoldConnection() {
      return false;
    }

    @Override
    public boolean streamedRowsClosedLast() {
      return false;
    }
  }

  private static final class Syntax extends StandardSql {
    // Words SQLite does not accept as bare column names. Its grammar lets many other
    // keywords fall back to identifiers, including COMMIT's neighbors BEGIN and END.
    private static final Set<String> RESERVED = Words.words("""
        ADD ALL ALTER AND AS AUTOINCREMENT BETWEEN CASE CHECK COLLATE COMMIT CONSTRAINT CREATE
        DEFAULT DEFERRABLE DELETE DISTINCT DROP ELSE ESCAPE EXCEPT EXISTS FOREIGN FROM GROUP HAVING
        IN INDEX INSERT INTERSECT INTO IS ISNULL JOIN LIMIT NOT NOTHING NOTNULL NULL ON OR ORDER PRIMARY
        REFERENCES RETURNING SELECT SET TABLE THEN TO TRANSACTION UNION UNIQUE UPDATE USING VALUES
        WHEN WHERE
        """);
    private static final Set<String> OFFERED = Words.union(RESERVED, Words.words("""
        ABORT ACTION AFTER ANALYZE ASC ATTACH BEFORE BEGIN BY CASCADE CAST COLUMN CONFLICT CROSS
        CURRENT CURRENT_DATE CURRENT_TIME CURRENT_TIMESTAMP DATABASE DEFERRED DESC DETACH DO EACH
        END EXCLUDE EXCLUSIVE EXPLAIN FAIL FILTER FIRST FOLLOWING FOR FULL GENERATED GLOB IF IGNORE
        IMMEDIATE INDEXED INITIALLY INNER INSTEAD KEY LAST LEFT LIKE MATCH MATERIALIZED NATURAL
        NO NULLS OF OFFSET OTHERS OUTER OVER PARTITION PLAN PRAGMA PRECEDING QUERY RAISE RANGE
        RECURSIVE REGEXP REINDEX RELEASE RENAME REPLACE RESTRICT RIGHT ROLLBACK ROW ROWS SAVEPOINT
        TEMP TEMPORARY TIES TRIGGER UNBOUNDED VACUUM VIEW VIRTUAL WINDOW WITH WITHOUT
        ALWAYS BLOB FALSE INT INTEGER NUMERIC REAL ROWID STORED STRICT TEXT TRUE ANY
        """));

    @Override
    public boolean fixedQuoting() {
      return true;
    }

    @Override
    public boolean extraIdentifierQuotes() {
      return true;
    }

    @Override
    public boolean triggerBodies() {
      return true;
    }

    @Override
    public boolean hexLiterals() {
      return true;
    }

    @Override
    public boolean nativeParameters() {
      return true;
    }

    @Override
    public Set<String> reservedWords() {
      return RESERVED;
    }

    @Override
    public Set<String> offeredWords() {
      return OFFERED;
    }

    @Override
    public boolean aliasesInHaving() {
      return true;
    }

    @Override
    public List<String> castTypes() {
      return List.of("integer", "real", "text", "blob", "numeric");
    }

    @Override
    public List<String> valuesColumns(List<String> firstRow) {
      return IntStream.rangeClosed(1, firstRow.size())
          .mapToObj(i -> "column" + i)
          .toList();
    }
  }
}
