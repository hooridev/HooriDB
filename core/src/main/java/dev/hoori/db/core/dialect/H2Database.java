package dev.hoori.db.core.dialect;

import static dev.hoori.db.core.connection.Capability.*;
import static dev.hoori.db.core.dialect.Since.always;

import dev.hoori.db.core.connect.ConnectionException;
import dev.hoori.db.core.connection.Capability;
import dev.hoori.db.core.connection.ConnectionParameters;
import dev.hoori.db.core.connection.ConnectionProfile;
import dev.hoori.db.core.connection.ConnectionString;
import dev.hoori.db.core.connection.Tls;
import dev.hoori.db.core.data.H2Rows;
import dev.hoori.db.core.data.RowsDialect;
import dev.hoori.db.core.definition.TableDialect;
import dev.hoori.db.core.driver.Driver;
import dev.hoori.db.core.execution.Failure;
import dev.hoori.db.core.types.H2Types;
import dev.hoori.db.core.types.TypesDialect;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** H2 in regular mode. One address names the catalog shared by all the profile's sessions. */
public final class H2Database extends EmbeddedSql {
  private static final String PREFIX = "jdbc:h2:";
  private static final String SUFFIX = ".mv.db";
  private static final String EXPLAIN_PREFIX = "EXPLAIN ";
  private static final String ANALYZE_PREFIX = "EXPLAIN ANALYZE ";
  public static final H2Database INSTANCE = new H2Database();

  private final Driver driver =
      new Driver("com.h2database", "h2", "org.h2.Driver", List.of(), "2.2.224");
  private final Map<Capability, Since> capabilities = Map.of(
      SCHEMAS,
      always(),
      CONNECTION_PER_DATABASE,
      always(),
      ERROR_POSITION,
      always(),
      IDENTITY_OVERRIDE,
      always(),
      EXPLAIN,
      always(EXPLAIN_PREFIX),
      EXPLAIN_ANALYZE,
      always(ANALYZE_PREFIX));
  private final Connect connecting = new Connect();
  private final H2Catalog catalog = new H2Catalog();
  private final SyntaxDialect syntax = new H2Syntax();
  private final ClientDialect client = new Client();
  private final SessionDialect session = new Session();
  private final ErrorDialect errors = new Errors();
  private final PlanDialect plan = new Plan();
  private final RowsDialect rows = new H2Rows();
  private final TypesDialect types = new H2Types();

  private H2Database() {}

  @Override
  public String displayName() {
    return "H2";
  }

  @Override
  public String storedName() {
    return "h2";
  }

  @Override
  public boolean usesDatabaseUrl() {
    return true;
  }

  @Override
  public String defaultUser() {
    return "sa";
  }

  @Override
  public Optional<ConnectionString> connectionString(String text) {
    if (!text.startsWith(PREFIX)) return Optional.empty();
    if (connecting.address(text, false).isEmpty()) {
      throw new IllegalArgumentException("Enter a named H2 database without URL settings.");
    }
    return Optional.of(new ConnectionString(
        text, defaultPort(), false, defaultUser(), "", "", "", Tls.OFF, List.of(), List.of()));
  }

  @Override
  public int defaultPort() {
    return 9092;
  }

  @Override
  public Driver driver() {
    return driver;
  }

  @Override
  public String driverName() {
    return "H2 JDBC";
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
  public SessionDialect session() {
    return session;
  }

  @Override
  public ClientDialect client() {
    return client;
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
  public TableDialect tables() {
    return TableDialect.STANDARD;
  }

  private static final class Connect extends EmbeddedSql.Connect {
    private static final String IF_EXISTS = "IFEXISTS";
    private static final Pattern SERVER =
        Pattern.compile("(?:tcp|ssl)://(\\[[^]]+]|[^/:]+)(?::([0-9]{1,5}))?/(.+)");

    @Override
    public String scheme() {
      return "h2";
    }

    @Override
    public Optional<ConnectionParameters> address(String address, boolean readOnly) {
      // Settings (including credentials and commands) must never be taken from this field.
      if (address.isBlank()
          || address.indexOf(';') >= 0
          || address.chars().anyMatch(Character::isISOControl)) return Optional.empty();
      var target = address.startsWith(PREFIX) ? address.substring(PREFIX.length()) : address;
      if (target.startsWith("mem:")) {
        // An unnamed database would give each lane its own private database.
        if (readOnly || target.substring(4).isBlank()) return Optional.empty();
        return Optional.of(new ConnectionParameters(PREFIX + target, Map.of()));
      }
      var server = SERVER.matcher(target);
      if (server.matches()) return remote(target, server, readOnly);
      return local(target.startsWith("file:") ? target.substring(5) : target, readOnly);
    }

    private static Optional<ConnectionParameters> remote(
        String target, Matcher server, boolean readOnly) {
      if (readOnly
          || !ConnectionProfile.isHost(server.group(1))
          || server.group(3).isBlank()) return Optional.empty();
      if (server.group(2) != null) {
        int port = Integer.parseInt(server.group(2));
        if (port < 1 || port > 65535) return Optional.empty();
      }
      return Optional.of(new ConnectionParameters(PREFIX + target, Map.of(IF_EXISTS, "TRUE")));
    }

    private static Optional<ConnectionParameters> local(String path, boolean readOnly) {
      boolean existing = path.endsWith(SUFFIX);
      if (existing) path = path.substring(0, path.length() - SUFFIX.length());
      try {
        if ((!Path.of(path).isAbsolute() && !path.startsWith("~/") && !path.startsWith("./"))
            || path.endsWith("/")
            || path.endsWith("\\")) return Optional.empty();
      } catch (InvalidPathException _) {
        return Optional.empty();
      }
      // A chosen .mv.db must still exist. A base name may create a new database.
      Map<String, String> properties = readOnly
          ? Map.of(IF_EXISTS, "TRUE", "ACCESS_MODE_DATA", "r")
          : Map.of(IF_EXISTS, Boolean.toString(existing));
      return Optional.of(new ConnectionParameters(PREFIX + "file:" + path, properties));
    }

    @Override
    public ConnectionException.Failure refusal(
        SQLException e, String state, String message, boolean tls) {
      return switch (e.getErrorCode()) {
        case 90013, 90146, 90149 -> ConnectionException.Failure.NO_SUCH_DATABASE;
        case 90067 -> ConnectionException.Failure.UNREACHABLE;
        default -> ConnectionException.Failure.OTHER;
      };
    }

    @Override
    public String readOnly() {
      return "";
    }

    @Override
    public Set<String> readWrite() {
      return Set.of();
    }
  }

  private static final class Client extends EmbeddedSql.Client {
    @Override
    public boolean controlsTransaction(List<String> words) {
      return super.controlsTransaction(words)
          || words.size() > 1
              && (words.getFirst().equals("set") && words.get(1).equals("autocommit")
                  || words.getFirst().equals("prepare") && words.get(1).equals("commit"));
    }

    @Override
    public boolean commitsImplicitly(List<String> words) {
      return !words.isEmpty()
          && switch (words.getFirst()) {
            case "create",
                "alter",
                "drop",
                "truncate",
                "comment",
                "grant",
                "revoke",
                "analyze",
                "shutdown",
                "set" -> true;
            default -> false;
          };
    }

    @Override
    public boolean mayEndUnseen(List<String> words) {
      return !words.isEmpty() && Set.of("call", "execute", "runscript").contains(words.getFirst());
    }
  }

  private static final class Errors implements ErrorDialect {
    private static final String MARKER = "[*]";
    private static final Pattern ESCAPE = Pattern.compile("\"\"|\\\\\\\\|\\\\([0-9a-fA-F]{4})");

    @Override
    public Set<String> states(Condition condition) {
      return Set.of();
    }

    @Override
    public Set<Integer> codes(Condition condition) {
      return switch (condition) {
        case ACCESS_DENIED -> Set.of(90040, 90096, 90097);
        case READ_ONLY -> Set.of(90097);
        case CANCELLED -> Set.of(57014);
        case TIMEOUT -> Set.of(50200);
        case NOT_FOUND -> Set.of(42102, 42103, 42104, 42122, 90079);
        case COLUMN_GONE -> Set.of(42122);
        default -> Set.of();
      };
    }

    @Override
    public Failure failure(
        Failure.Kind kind, SQLException e, String message, String state, int code) {
      int position = code == 42000 || code == 42001 ? position(e, message) : 0;
      return new Failure(kind, message, state, code, position, "", 0, 0, "", "", "", "");
    }

    // H2 inserts [*] into a quoted copy of the SQL. Verify the decoded prefix against the
    // original so an unfamiliar message format or a literal marker cannot misplace the caret.
    private static int position(SQLException e, String message) {
      int start = message.indexOf('"') + 1;
      int marker = message.indexOf(MARKER, start);
      if (start == 0 || marker < 0) return 0;
      try {
        if (!(Reflection.call(e, "getSQL") instanceof String sql) || sql.contains(MARKER)) return 0;
        var prefix = ESCAPE
            .matcher(message.substring(start, marker))
            .replaceAll(match -> Matcher.quoteReplacement(
                match.group(1) == null
                    ? match.group().substring(0, 1)
                    : Character.toString(Integer.parseInt(match.group(1), 16))));
        return sql.startsWith(prefix) ? prefix.codePointCount(0, prefix.length()) + 1 : 0;
      } catch (ReflectiveOperationException _) {
        return 0;
      }
    }
  }

  private static final class Plan extends EmbeddedSql.Plan {
    @Override
    public String explain(String sql) {
      return EXPLAIN_PREFIX + sql;
    }

    @Override
    public String explainAnalyze(String sql) {
      return ANALYZE_PREFIX + sql;
    }

    @Override
    public boolean rollsBackWrites() {
      return true;
    }
  }
}
