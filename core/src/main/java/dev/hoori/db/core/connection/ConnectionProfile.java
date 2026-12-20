package dev.hoori.db.core.connection;

import dev.hoori.db.core.driver.Maven;
import java.io.Serial;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * How to reach one database. The strings may be empty, as while a form edits a new profile, and
 * {@link #problems} says what keeps it from connecting. The password is not part of it: it is kept
 * in the system keyring under the id. The color that marks it is null for none, and the version
 * of its driver is null for the recommended one. A read-only connection to a server of documents
 * sends only commands that read, as {@link dev.hoori.db.core.document.Commands#reads} says; one to
 * a server of SQL has the server keep its sessions read-only, as {@link
 * dev.hoori.db.core.connect.Connector#open} does. A server of SQL does not take SRV: the host of
 * such a profile names a DNS SRV record that lists the servers, as {@code mongodb+srv://} does, and
 * its port is not used. The database its user is defined in, MongoDB's {@code authSource}, is
 * empty for the provider's default, also for a server of SQL, which has none. In the workspace it
 * is an entry of its own. Where agents may use it, {@code agentAutoApprove}, its YOLO, has HooriDB
 * approve their queries that are plain {@code SELECT}s without asking; all else still asks.
 */
public record ConnectionProfile(
    UUID id,
    String name,
    Provider provider,
    String host,
    int port,
    String database,
    String user,
    Tls tls,
    Color color,
    String driverVersion,
    boolean readOnly,
    boolean srv,
    String authDatabase,
    AgentAccess agentAccess,
    boolean agentAutoApprove,
    TlsConfig tlsConfig,
    SshConfig ssh)
    implements Workspace.Entry {

  private static final Pattern LABEL = Pattern.compile("\\w([\\w-]{0,61}\\w)?");
  private static final Pattern IPV6 = Pattern.compile("[0-9A-Fa-f:.]+");
  private static final Pattern ZONE = Pattern.compile("[A-Za-z0-9._-]+");

  public ConnectionProfile {
    Objects.requireNonNull(id, "id");
    Objects.requireNonNull(name, "name");
    Objects.requireNonNull(provider, "provider");
    Objects.requireNonNull(host, "host");
    Objects.requireNonNull(database, "database");
    Objects.requireNonNull(user, "user");
    Objects.requireNonNull(tls, "tls");
    Objects.requireNonNull(authDatabase, "authDatabase");
    Objects.requireNonNull(agentAccess, "agentAccess");
    Objects.requireNonNull(tlsConfig, "tlsConfig");
    Objects.requireNonNull(ssh, "ssh");
    if (provider.fileBased() || provider.usesDatabaseUrl()) {
      // The address stays the same when a console selects the catalog reported by JDBC.
      if (provider.fileBased()) {
        database = "main";
        user = "";
      }
      port = provider.defaultPort();
      tls = Tls.OFF;
      srv = false;
      authDatabase = "";
      agentAccess = AgentAccess.OFF;
      tlsConfig = TlsConfig.NONE;
      ssh = SshConfig.OFF;
    }
    if (readOnly && agentAccess == AgentAccess.READ_WRITE) {
      agentAccess = AgentAccess.READ_ONLY;
    }
    if (agentAccess == AgentAccess.OFF || provider.keepsDocuments()) {
      agentAutoApprove = false;
    }
    if (driverVersion != null && !Maven.isVersion(driverVersion)) {
      throw new IllegalArgumentException("Not a driver version");
    }
  }

  /** A profile without custom TLS certificates or an SSH tunnel. */
  public ConnectionProfile(
      UUID id,
      String name,
      Provider provider,
      String host,
      int port,
      String database,
      String user,
      Tls tls,
      Color color,
      String driverVersion,
      boolean readOnly,
      boolean srv,
      String authDatabase,
      AgentAccess agentAccess,
      boolean agentAutoApprove) {
    this(
        id,
        name,
        provider,
        host,
        port,
        database,
        user,
        tls,
        color,
        driverVersion,
        readOnly,
        srv,
        authDatabase,
        agentAccess,
        agentAutoApprove,
        TlsConfig.NONE,
        SshConfig.OFF);
  }

  /** A profile whose agents' queries are asked for, as one from before they could be approved. */
  public ConnectionProfile(
      UUID id,
      String name,
      Provider provider,
      String host,
      int port,
      String database,
      String user,
      Tls tls,
      Color color,
      String driverVersion,
      boolean readOnly,
      boolean srv,
      String authDatabase,
      AgentAccess agentAccess) {
    this(
        id,
        name,
        provider,
        host,
        port,
        database,
        user,
        tls,
        color,
        driverVersion,
        readOnly,
        srv,
        authDatabase,
        agentAccess,
        false,
        TlsConfig.NONE,
        SshConfig.OFF);
  }

  /** A field of a profile that can keep it from connecting. */
  public enum Field {
    HOST,
    PORT,
    DATABASE,
    USER,
    AUTH_DATABASE,
    TLS_CA_CERT,
    TLS_CLIENT_CERT,
    TLS_CLIENT_KEY,
    SSH_HOST,
    SSH_PORT,
    SSH_USER,
    SSH_KEY_FILE,
    SSH_KNOWN_HOSTS
  }

  /** What keeps a profile from connecting. */
  public enum Problem {
    FILE_PATH_INVALID(Field.HOST),
    DATABASE_URL_INVALID(Field.HOST),
    HOST_MISSING(Field.HOST),
    /**
     * Not one DNS host name or IP address: for example a URL, a list of hosts, a host with its
     * port, or spaces.
     */
    HOST_INVALID(Field.HOST),
    /** Not from 1 to 65535. */
    PORT_OUT_OF_RANGE(Field.PORT),
    /** A NUL character, which would end the name early in what the driver sends to the server. */
    DATABASE_HAS_NUL(Field.DATABASE),
    /** Not a name of a database that the provider's servers take, as MongoDB's with a dot. */
    DATABASE_NAME_INVALID(Field.DATABASE),
    USER_HAS_NUL(Field.USER),
    /** Not a name of a database that the provider's servers take, as for the database. */
    AUTH_DATABASE_NAME_INVALID(Field.AUTH_DATABASE),
    TLS_CA_CERT_INVALID(Field.TLS_CA_CERT),
    TLS_CLIENT_CERT_INVALID(Field.TLS_CLIENT_CERT),
    TLS_CLIENT_CERT_MISSING(Field.TLS_CLIENT_CERT),
    TLS_CLIENT_KEY_INVALID(Field.TLS_CLIENT_KEY),
    SSH_WITH_SRV(Field.SSH_HOST),
    SSH_HOST_MISSING(Field.SSH_HOST),
    SSH_HOST_INVALID(Field.SSH_HOST),
    SSH_PORT_OUT_OF_RANGE(Field.SSH_PORT),
    SSH_USER_MISSING(Field.SSH_USER),
    SSH_USER_HAS_NUL(Field.SSH_USER),
    SSH_KEY_FILE_MISSING(Field.SSH_KEY_FILE),
    SSH_KEY_FILE_INVALID(Field.SSH_KEY_FILE),
    SSH_KNOWN_HOSTS_INVALID(Field.SSH_KNOWN_HOSTS);

    private final Field field;

    Problem(Field field) {
      this.field = field;
    }

    public Field field() {
      return field;
    }
  }

  /** A profile that cannot connect as it is. Its message names the problems, not the values. */
  public static final class UnfitException extends Exception {
    @Serial
    private static final long serialVersionUID = 1L;

    private final transient Set<Problem> problems;

    UnfitException(Set<Problem> problems) {
      super("The connection profile cannot connect: " + problems);
      this.problems = Set.copyOf(problems);
    }

    public Set<Problem> problems() {
      return problems;
    }
  }

  /** A new, empty profile of the provider, on its default port and encrypted. */
  public static ConnectionProfile of(Provider provider) {
    return new ConnectionProfile(
        UUID.randomUUID(),
        "",
        provider,
        "",
        provider.defaultPort(),
        "",
        provider.traits().defaultUser(),
        tlsByDefault(""),
        null,
        null,
        false,
        false,
        "",
        AgentAccess.OFF,
        false);
  }

  /**
   * The TLS a profile has by default for the host: off for a local one, which seldom has TLS set
   * up, and encrypted for everything else. Never verified, as that fails on the self-signed
   * certificate a server often has; only the user can say that it has a trusted one. Judged from
   * the text alone; no name is resolved.
   */
  public static Tls tlsByDefault(String host) {
    // Locale.ROOT, and not equalsIgnoreCase, which takes "localhoſt" for "localhost".
    var name = host.toLowerCase(Locale.ROOT);
    // "localhost." is the same name, written up to the root.
    if (name.endsWith(".")) {
      name = name.substring(0, name.length() - 1);
    }
    if (name.equals("localhost") || name.endsWith(".localhost")) {
      return Tls.OFF;
    }
    InetAddress address;
    try {
      address = InetAddress.ofLiteral(withoutZone(host));
    } catch (IllegalArgumentException _) {
      return Tls.ENCRYPTED;
    }
    var local = address.isLoopbackAddress()
        || address.isLinkLocalAddress()
        // For IPv6 this would also take the deprecated site-local fec0::/10.
        || address instanceof Inet4Address && address.isSiteLocalAddress()
        // Unique local fc00::/7, which no is...Address method covers.
        || address instanceof Inet6Address && (address.getAddress()[0] & 0xfe) == 0xfc;
    return local ? Tls.OFF : Tls.ENCRYPTED;
  }

  // ofLiteral looks a named zone up among this machine's interfaces, and the zone does not change
  // whether the address is local.
  private static String withoutZone(String host) {
    int zone = host.indexOf('%');
    if (zone < 0 || host.indexOf(':') < 0) {
      return host;
    }
    var bracketed = host.startsWith("[") && host.endsWith("]");
    return host.substring(0, zone) + (bracketed ? "]" : "");
  }

  private static boolean validPath(String path) {
    try {
      return Path.of(path).isAbsolute();
    } catch (InvalidPathException _) {
      return false;
    }
  }

  /** What keeps this profile from connecting, in the order of the fields; empty if nothing. */
  public Set<Problem> problems() {
    var problems = EnumSet.noneOf(Problem.class);
    if (provider.fileBased()) {
      return validPath(host) ? Set.of() : Set.of(Problem.FILE_PATH_INVALID);
    }
    checkAddress(problems);
    if (database.indexOf('\0') >= 0) {
      problems.add(Problem.DATABASE_HAS_NUL);
    } else if (provider.keepsDocuments() && !provider.documents().isDatabaseName(database)) {
      problems.add(Problem.DATABASE_NAME_INVALID);
    }
    if (user.indexOf('\0') >= 0) {
      problems.add(Problem.USER_HAS_NUL);
    }
    if (provider.keepsDocuments() && !provider.documents().isDatabaseName(authDatabase)) {
      problems.add(Problem.AUTH_DATABASE_NAME_INVALID);
    }
    if (!provider.usesDatabaseUrl()) {
      checkTls(problems);
      checkSsh(problems);
    }
    return problems;
  }

  private void checkTls(Set<Problem> problems) {
    if (tls == Tls.OFF) {
      return;
    }
    if (tls == Tls.VERIFIED && tlsConfig.hasCaCert() && !validPath(tlsConfig.caCert())) {
      problems.add(Problem.TLS_CA_CERT_INVALID);
    }
    if (tlsConfig.hasClientCert() && !validPath(tlsConfig.clientCert())) {
      problems.add(Problem.TLS_CLIENT_CERT_INVALID);
    }
    if (tlsConfig.hasClientKey()) {
      if (!validPath(tlsConfig.clientKey())) {
        problems.add(Problem.TLS_CLIENT_KEY_INVALID);
      }
      if (!tlsConfig.hasClientCert()) {
        problems.add(Problem.TLS_CLIENT_CERT_MISSING);
      }
    }
  }

  private void checkSsh(Set<Problem> problems) {
    if (!ssh.enabled()) {
      return;
    }
    if (srv) {
      problems.add(Problem.SSH_WITH_SRV);
    }
    if (ssh.host().isEmpty()) {
      problems.add(Problem.SSH_HOST_MISSING);
    } else if (!isHost(ssh.host())) {
      problems.add(Problem.SSH_HOST_INVALID);
    }
    if (ssh.port() < 1 || ssh.port() > 65535) {
      problems.add(Problem.SSH_PORT_OUT_OF_RANGE);
    }
    if (ssh.user().isEmpty()) {
      problems.add(Problem.SSH_USER_MISSING);
    } else if (ssh.user().indexOf('\0') >= 0) {
      problems.add(Problem.SSH_USER_HAS_NUL);
    }
    checkSshFiles(problems);
  }

  private void checkSshFiles(Set<Problem> problems) {
    if (ssh.auth() == SshConfig.Auth.KEY) {
      if (ssh.keyFile().isEmpty()) {
        problems.add(Problem.SSH_KEY_FILE_MISSING);
      } else if (!validPath(ssh.keyFile())) {
        problems.add(Problem.SSH_KEY_FILE_INVALID);
      }
    }
    if (ssh.hostKey() == SshConfig.HostKey.VERIFY
        && !ssh.knownHostsFile().isEmpty()
        && !validPath(ssh.knownHostsFile())) {
      problems.add(Problem.SSH_KNOWN_HOSTS_INVALID);
    }
  }

  private void checkAddress(Set<Problem> problems) {
    if (provider.usesDatabaseUrl()) {
      if (provider.dialect().connecting().address(host, readOnly).isEmpty()) {
        problems.add(Problem.DATABASE_URL_INVALID);
      }
    } else if (host.isEmpty()) {
      problems.add(Problem.HOST_MISSING);
    } else if (!isHost(host)) {
      problems.add(Problem.HOST_INVALID);
    }
    if (!srv && (port < 1 || port > 65535)) {
      problems.add(Problem.PORT_OUT_OF_RANGE);
    }
  }

  /**
   * Whether the text is one DNS name (with or without the final dot and with "_" as Docker Compose
   * names have it), an IPv4 address in four decimal parts, or an IPv6 address with or without
   * brackets and zone. Drivers read anything else in the host's place of their URL as more of the
   * URL: a path, parameters, more hosts.
   */
  public static boolean isHost(String host) {
    if (host.indexOf(':') >= 0) {
      return isIpv6(host);
    }
    var name = host.endsWith(".") ? host.substring(0, host.length() - 1) : host;
    if (name.length() > 253) {
      return false;
    }
    var labels = name.split("\\.", -1);
    if (!Arrays.stream(labels).allMatch(label -> LABEL.matcher(label).matches())) {
      return false;
    }
    if (!isDigits(labels[labels.length - 1])) {
      return true;
    }
    // A number as the last label makes it an address, which resolvers read in many ways: "127.1",
    // "0x7f.1", and "0177.0.0.1" that Java takes for 177.0.0.1 and the C library for 127.0.0.1.
    return labels.length == 4
        && name.equals(host)
        && Arrays.stream(labels).allMatch(ConnectionProfile::isIpv4Part);
  }

  private static boolean isIpv6(String host) {
    var literal =
        host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
    int percent = literal.indexOf('%');
    var address = percent < 0 ? literal : literal.substring(0, percent);
    if (percent >= 0 && !ZONE.matcher(literal.substring(percent + 1)).matches()
        || !IPV6.matcher(address).matches()) {
      return false;
    }
    try {
      InetAddress.ofLiteral(address);
      return true;
    } catch (IllegalArgumentException _) {
      return false;
    }
  }

  // A decimal number from 0 to 255 without leading zeros.
  private static boolean isIpv4Part(String part) {
    return part.length() <= 3
        && !(part.length() > 1 && part.charAt(0) == '0')
        && isDigits(part)
        && Integer.parseInt(part) <= 255;
  }

  private static boolean isDigits(String text) {
    return text.chars().allMatch(c -> c >= '0' && c <= '9');
  }

  public ConnectionProfile withName(String name) {
    return new ConnectionProfile(
        id,
        name,
        provider,
        host,
        port,
        database,
        user,
        tls,
        color,
        driverVersion,
        readOnly,
        srv,
        authDatabase,
        agentAccess,
        agentAutoApprove,
        tlsConfig,
        ssh);
  }

  public ConnectionProfile withProvider(Provider provider) {
    return new ConnectionProfile(
        id,
        name,
        provider,
        host,
        port,
        database,
        user,
        tls,
        color,
        driverVersion,
        readOnly,
        srv,
        authDatabase,
        agentAccess,
        agentAutoApprove,
        tlsConfig,
        ssh);
  }

  public ConnectionProfile withHost(String host) {
    return new ConnectionProfile(
        id,
        name,
        provider,
        host,
        port,
        database,
        user,
        tls,
        color,
        driverVersion,
        readOnly,
        srv,
        authDatabase,
        agentAccess,
        agentAutoApprove,
        tlsConfig,
        ssh);
  }

  public ConnectionProfile withPort(int port) {
    return new ConnectionProfile(
        id,
        name,
        provider,
        host,
        port,
        database,
        user,
        tls,
        color,
        driverVersion,
        readOnly,
        srv,
        authDatabase,
        agentAccess,
        agentAutoApprove,
        tlsConfig,
        ssh);
  }

  public ConnectionProfile withDatabase(String database) {
    return new ConnectionProfile(
        id,
        name,
        provider,
        host,
        port,
        database,
        user,
        tls,
        color,
        driverVersion,
        readOnly,
        srv,
        authDatabase,
        agentAccess,
        agentAutoApprove,
        tlsConfig,
        ssh);
  }

  public ConnectionProfile withUser(String user) {
    return new ConnectionProfile(
        id,
        name,
        provider,
        host,
        port,
        database,
        user,
        tls,
        color,
        driverVersion,
        readOnly,
        srv,
        authDatabase,
        agentAccess,
        agentAutoApprove,
        tlsConfig,
        ssh);
  }

  public ConnectionProfile withTls(Tls tls) {
    return new ConnectionProfile(
        id,
        name,
        provider,
        host,
        port,
        database,
        user,
        tls,
        color,
        driverVersion,
        readOnly,
        srv,
        authDatabase,
        agentAccess,
        agentAutoApprove,
        tlsConfig,
        ssh);
  }

  public ConnectionProfile withColor(Color color) {
    return new ConnectionProfile(
        id,
        name,
        provider,
        host,
        port,
        database,
        user,
        tls,
        color,
        driverVersion,
        readOnly,
        srv,
        authDatabase,
        agentAccess,
        agentAutoApprove,
        tlsConfig,
        ssh);
  }

  public ConnectionProfile withDriverVersion(String driverVersion) {
    return new ConnectionProfile(
        id,
        name,
        provider,
        host,
        port,
        database,
        user,
        tls,
        color,
        driverVersion,
        readOnly,
        srv,
        authDatabase,
        agentAccess,
        agentAutoApprove,
        tlsConfig,
        ssh);
  }

  public ConnectionProfile withReadOnly(boolean readOnly) {
    return new ConnectionProfile(
        id,
        name,
        provider,
        host,
        port,
        database,
        user,
        tls,
        color,
        driverVersion,
        readOnly,
        srv,
        authDatabase,
        agentAccess,
        agentAutoApprove,
        tlsConfig,
        ssh);
  }

  public ConnectionProfile withSrv(boolean srv) {
    return new ConnectionProfile(
        id,
        name,
        provider,
        host,
        port,
        database,
        user,
        tls,
        color,
        driverVersion,
        readOnly,
        srv,
        authDatabase,
        agentAccess,
        agentAutoApprove,
        tlsConfig,
        ssh);
  }

  public ConnectionProfile withAuthDatabase(String authDatabase) {
    return new ConnectionProfile(
        id,
        name,
        provider,
        host,
        port,
        database,
        user,
        tls,
        color,
        driverVersion,
        readOnly,
        srv,
        authDatabase,
        agentAccess,
        agentAutoApprove,
        tlsConfig,
        ssh);
  }

  public ConnectionProfile withAgentAccess(AgentAccess agentAccess) {
    return new ConnectionProfile(
        id,
        name,
        provider,
        host,
        port,
        database,
        user,
        tls,
        color,
        driverVersion,
        readOnly,
        srv,
        authDatabase,
        agentAccess,
        agentAutoApprove,
        tlsConfig,
        ssh);
  }

  public ConnectionProfile withAgentAutoApprove(boolean agentAutoApprove) {
    return new ConnectionProfile(
        id,
        name,
        provider,
        host,
        port,
        database,
        user,
        tls,
        color,
        driverVersion,
        readOnly,
        srv,
        authDatabase,
        agentAccess,
        agentAutoApprove,
        tlsConfig,
        ssh);
  }

  public ConnectionProfile withTlsConfig(TlsConfig tlsConfig) {
    return new ConnectionProfile(
        id,
        name,
        provider,
        host,
        port,
        database,
        user,
        tls,
        color,
        driverVersion,
        readOnly,
        srv,
        authDatabase,
        agentAccess,
        agentAutoApprove,
        tlsConfig,
        ssh);
  }

  public ConnectionProfile withSsh(SshConfig ssh) {
    return new ConnectionProfile(
        id,
        name,
        provider,
        host,
        port,
        database,
        user,
        tls,
        color,
        driverVersion,
        readOnly,
        srv,
        authDatabase,
        agentAccess,
        agentAutoApprove,
        tlsConfig,
        ssh);
  }
}
