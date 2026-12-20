package dev.hoori.db.core.dialect;

import dev.hoori.db.core.connect.ConnectionException;
import dev.hoori.db.core.connection.ConnectionParameters;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.connection.Tls;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** How a provider's driver is told where and how to connect, and why it could not. */
public interface ConnectDialect {

  /** A complete database address, or empty when the address or access mode is invalid. */
  default Optional<ConnectionParameters> address(String address, boolean readOnly) {
    return Optional.empty();
  }

  /** A local database file, where the provider opens one. */
  default ConnectionParameters file(String path, boolean readOnly) {
    throw new UnsupportedOperationException();
  }

  /** The database opened, also where the JDBC driver has no notion of catalogs. */
  default String catalog(Connection connection) throws SQLException {
    return connection.getCatalog();
  }

  /** The scheme of the driver's URL, after {@code jdbc:}. */
  String scheme();

  /** An IPv6 address, without its brackets, as the driver reads it between them. */
  String ipv6(String address);

  /** How this driver routes traffic through an SSH tunnel. */
  enum TunnelMode {
    /** Connect to a loopback TCP port forward bound by the SSH session. */
    LOCAL_PORT,
    /** Connect through a target-restricted loopback SOCKS5 relay with remote DNS. */
    SOCKS5
  }

  /** How traffic is routed when an SSH tunnel is enabled. */
  default TunnelMode tunnelMode() {
    return TunnelMode.LOCAL_PORT;
  }

  /** Driver properties enabling SOCKS5 proxying with remote DNS resolution. */
  default Map<String, String> socksProxy(String host, int port) {
    return Map.of();
  }

  /** The driver's properties for the level of TLS. */
  Map<String, String> tls(Tls tls);

  /** Whether this driver accepts {@link dev.hoori.db.core.connect.TlsSocketFactory} directly. */
  default boolean usesSslSocketFactory() {
    return false;
  }

  /** Driver properties configuring {@code TlsSocketFactory} with a one-time session token. */
  default Map<String, String> tlsWithFactory(Tls tls, String token) {
    return tls(tls);
  }

  /**
   * Whether verified TLS over a local TCP port forward requires a pre-flight handshake against the
   * true target host name and leaf-certificate pinning.
   */
  default boolean preflightTlsOverTunnel() {
    return false;
  }

  /**
   * Driver properties configuring custom PKCS#12 truststore and/or client keystore files.
   *
   * @param pinnedLeaf whether {@code trustStore} pins a pre-flight verified server leaf certificate
   */
  default Map<String, String> tlsStores(
      Tls tls, Path trustStore, Path keyStore, String storePassword, boolean pinnedLeaf) {
    return tls(tls);
  }

  /** The properties the driver always gets. */
  Map<String, String> properties();

  /**
   * Extra driver properties that disable loading local files from the client (such as MariaDB
   * Connector/J's {@code allowLocalInfile=false}), applied to AI agent sessions.
   */
  default Map<String, String> noLocalFiles() {
    return Map.of();
  }

  /** The property that names the database; empty where the name goes in the URL's path. */
  Optional<String> databaseProperty();

  /** The driver's own time limits for reaching the server and for logging in. */
  Map<String, String> timeouts(Duration timeout);

  /**
   * Why the server refused, from what the driver threw that is none of Java's network or TLS
   * failures nor a refused login; {@link ConnectionException.Failure#OTHER} where it does not say.
   *
   * @param tls whether the profile asks for TLS
   */
  ConnectionException.Failure refusal(SQLException e, String state, String message, boolean tls);

  /** Reads one value of the server, by a statement that the caller sends and records. */
  @FunctionalInterface
  interface Ask {
    String value(String sql) throws SQLException;
  }

  /**
   * The provider of the server, where it is surely not this one: MariaDB's and MySQL's drivers each
   * reach the other's server, whose SQL differs. Empty where it is this one's or is not known, as
   * behind a proxy that reports a version of its own.
   *
   * @param version the server's version, as the driver gives it
   * @param ask reads what the version leaves open
   */
  default Optional<Provider> otherServer(String version, Ask ask) {
    return Optional.empty();
  }

  /** Whether the server opens the database named after the user where none is given. */
  boolean defaultDatabaseIsUser();

  /**
   * The statement that makes every later transaction of the session read-only at the server, run
   * as a read-only connection opens. Empty when the driver opens it read-only itself.
   */
  String readOnly();

  /**
   * What turns a read-only session back to read-write, in lower case with one space between words:
   * the names of its settings, and the words of a statement that does so, such as {@code read
   * write}. A read-only connection does not send a statement that holds one, as {@link
   * dev.hoori.db.core.sql.ReadWrite} reads it.
   */
  Set<String> readWrite();
}
