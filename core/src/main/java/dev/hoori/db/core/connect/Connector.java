package dev.hoori.db.core.connect;

import dev.hoori.db.core.connect.ConnectionException.Failure;
import dev.hoori.db.core.connection.ConnectionProfile;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.connection.Tls;
import dev.hoori.db.core.dialect.ConnectDialect;
import dev.hoori.db.core.driver.LoadedDriver;
import dev.hoori.db.core.log.Journal;
import dev.hoori.db.core.log.Outcome;
import dev.hoori.db.core.log.Purpose;
import java.io.IOException;
import java.security.cert.X509Certificate;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Opens, tests and closes connections to the server of a profile. Each call blocks. The driver
 * works on a thread of its own, so that the caller returns as soon as the time limit passes or its
 * thread is interrupted, with {@link Failure#CANCELLED} and the thread still interrupted, even
 * where a driver would go on waiting; a connection that arrives after that is closed.
 */
public final class Connector {

  private static final String LOOPBACK = "127.0.0.1";
  private static final String PASSWORD_PROPERTY = "password";

  // Active SSH tunnel leases held by open JDBC connections, released on close or abort.
  private static final Map<Connection, SshTunnels.Lease> TUNNELS =
      Collections.synchronizedMap(new IdentityHashMap<>());

  private Connector() {}

  private interface Step<T> {
    T apply(Connection connection) throws SQLException;
  }

  /**
   * Opens a connection to the profile's server as its user, with the password, and reads which
   * server it is and which database it is on.
   */
  public static Opened open(
      ConnectionProfile profile, char[] password, LoadedDriver driver, Duration timeout)
      throws ConnectionException {
    return open(profile, Credentials.of(password), driver, timeout, false);
  }

  /**
   * Opens a connection to the profile's server using full credentials (database password, optional
   * SSH secret, and optional TLS key passphrase).
   */
  public static Opened open(
      ConnectionProfile profile, Credentials credentials, LoadedDriver driver, Duration timeout)
      throws ConnectionException {
    return open(profile, credentials, driver, timeout, false);
  }

  /**
   * As {@link #open(ConnectionProfile, char[], LoadedDriver, Duration)}, with the driver's loading
   * of local files turned off ({@link ConnectDialect#noLocalFiles}), for AI agent sessions.
   */
  public static Opened openForAgent(
      ConnectionProfile profile, char[] password, LoadedDriver driver, Duration timeout)
      throws ConnectionException {
    return open(profile, Credentials.of(password), driver, timeout, true);
  }

  /** As {@link #openForAgent(ConnectionProfile, char[], LoadedDriver, Duration)} with credentials. */
  public static Opened openForAgent(
      ConnectionProfile profile, Credentials credentials, LoadedDriver driver, Duration timeout)
      throws ConnectionException {
    return open(profile, credentials, driver, timeout, true);
  }

  private static Opened open(
      ConnectionProfile profile,
      Credentials credentials,
      LoadedDriver driver,
      Duration timeout,
      boolean noLocalFiles)
      throws ConnectionException {
    return connect(profile, credentials, driver, timeout, noLocalFiles, true, connection -> {
      // Not JDBC's setReadOnly, with which MySQL Connector/J refuses by its own reading of the
      // text, in place of the server's error.
      var readOnly = profile.provider().dialect().connecting().readOnly();
      if (profile.readOnly() && !readOnly.isEmpty()) {
        try (var statement = connection.createStatement()) {
          Journal.sql(
              profile.provider(),
              Purpose.SESSION,
              readOnly,
              _ -> Outcome.DONE,
              () -> statement.execute(readOnly));
        }
      }
      var metadata = connection.getMetaData();
      var opened = new Opened(
          connection,
          new Server(metadata.getDatabaseProductName(), metadata.getDatabaseProductVersion()),
          profile.provider().dialect().connecting().catalog(connection));
      connection.setNetworkTimeout(Runnable::run, 0);
      return opened;
    });
  }

  /** Connects to the profile's server, reads what it is, and disconnects. */
  public static Server test(
      ConnectionProfile profile, char[] password, LoadedDriver driver, Duration timeout)
      throws ConnectionException {
    return test(profile, Credentials.of(password), driver, timeout);
  }

  /** Connects to the profile's server with full credentials, reads what it is, and disconnects. */
  public static Server test(
      ConnectionProfile profile, Credentials credentials, LoadedDriver driver, Duration timeout)
      throws ConnectionException {
    return connect(profile, credentials, driver, timeout, false, false, connection -> {
      try (connection) {
        var metadata = connection.getMetaData();
        return new Server(metadata.getDatabaseProductName(), metadata.getDatabaseProductVersion());
      }
    });
  }

  /**
   * Closes the connection and releases any SSH tunnel lease attached to it. A failure to close is
   * not reported: the connection is gone either way.
   */
  public static void close(Connection connection) {
    var interrupted = Thread.interrupted();
    try {
      connection.close();
    } catch (SQLException | RuntimeException _) {
      // Nothing is left to do with a connection that cannot even be closed.
    } finally {
      release(connection);
      if (interrupted) {
        Thread.currentThread().interrupt();
      }
    }
  }

  /** Aborts the connection and releases its tunnel, returning false if the driver failed to abort. */
  public static boolean abort(Connection connection) {
    try {
      connection.abort(Runnable::run);
      return true;
    } catch (SQLException | RuntimeException _) {
      return false;
    } finally {
      release(connection);
    }
  }

  /** Releases any SSH tunnel lease attached to {@code connection} (used on abort as well as close). */
  public static void release(Connection connection) {
    var lease = TUNNELS.remove(connection);
    if (lease != null) {
      lease.close();
    }
  }

  private static <T> T connect(
      ConnectionProfile profile,
      Credentials credentials,
      LoadedDriver driver,
      Duration timeout,
      boolean noLocalFiles,
      boolean sharedTunnel,
      Step<T> step)
      throws ConnectionException {
    var problems = profile.problems();
    if (!problems.isEmpty()) {
      throw new ConnectionException(problems);
    }
    Opening.checkInterrupted();
    var relayError = new AtomicReference<String>();
    var opening = new Opening<T>(
        Connector::discard,
        thrown -> thrown instanceof ConnectionException e
            ? Failures.checked(e, credentials)
            : Failures.of(profile, credentials, thrown, relayError.get()));
    var attempt = new Attempt(profile, driver, timeout, noLocalFiles, sharedTunnel);
    return opening.run(
        profile.provider(),
        timeout,
        credentials,
        (creds, result) -> runConnect(attempt, creds, relayError, step, result));
  }

  private record Attempt(
      ConnectionProfile profile,
      LoadedDriver driver,
      Duration timeout,
      boolean noLocalFiles,
      boolean sharedTunnel) {}

  private static <T> void runConnect(
      Attempt attempt,
      Credentials creds,
      AtomicReference<String> relayError,
      Step<T> step,
      java.util.concurrent.CompletableFuture<T> result) {
    Connection connection = null;
    var profile = attempt.profile();
    try (var prepared = prepare(attempt, creds)) {
      try {
        Opening.checkInterrupted();
        connection = attempt.driver().connect(prepared.url, prepared.properties);
      } finally {
        relayError.set(prepared.lastRelayError());
        prepared.closeTransient();
      }
      refuseOtherServer(profile.provider(), connection);
      checkAccess(profile, connection);
      var value = step.apply(connection);
      if (value instanceof Opened opened) {
        var lease = prepared.takeLease();
        if (lease != null) {
          TUNNELS.put(opened.connection(), lease);
        }
      }
      if (result.complete(value)) {
        connection = null;
      }
    } catch (Exception e) {
      result.completeExceptionally(e);
    } finally {
      if (connection != null) {
        close(connection);
      }
    }
  }

  private static Prepared prepare(Attempt attempt, Credentials creds)
      throws ConnectionException, IOException {
    var profile = attempt.profile();
    var timeout = attempt.timeout();
    var material = TlsMaterial.load(profile.tls(), profile.tlsConfig(), creds.tlsPassphrase());
    Opening.checkInterrupted();
    var provider = profile.provider();
    var connecting = provider.dialect().connecting();
    SshTunnels.Lease lease = null;
    TlsSocketFactory.Token token = null;
    TlsMaterial.TempStores stores = TlsMaterial.TempStores.NONE;
    try {
      var target = profile;
      if (profile.ssh().enabled()) {
        lease = attempt.sharedTunnel()
            ? SshTunnels.acquire(
                profile.ssh(), creds.sshSecret(), profile.host(), profile.port(), timeout)
            : SshTunnels.openDedicated(
                profile.ssh(), creds.sshSecret(), profile.host(), profile.port(), timeout);
        if (connecting.tunnelMode() == ConnectDialect.TunnelMode.LOCAL_PORT) {
          target = profile.withHost(LOOPBACK).withPort(lease.localPort());
        }
      }
      var parameters = provider.parameters(target);
      var properties = new Properties();
      properties.putAll(parameters.properties());
      if (lease != null && connecting.tunnelMode() == ConnectDialect.TunnelMode.SOCKS5) {
        properties.putAll(connecting.socksProxy(LOOPBACK, lease.socksPort()));
      }
      if (profile.tls() != Tls.OFF) {
        var tlsResult = configureTls(profile, material, lease, connecting, timeout, properties);
        token = tlsResult.token();
        stores = tlsResult.stores();
      }
      if (attempt.noLocalFiles()) {
        properties.putAll(connecting.noLocalFiles());
      }
      properties.putAll(connecting.timeouts(timeout));
      applyLogin(provider, profile, creds.password(), properties);
      var prepared = new Prepared(parameters.url(), properties, lease, token, stores);
      lease = null;
      token = null;
      stores = TlsMaterial.TempStores.NONE;
      return prepared;
    } catch (ConnectionProfile.UnfitException e) {
      throw new ConnectionException(e.problems());
    } finally {
      if (token != null) {
        token.close();
      }
      stores.close();
      if (lease != null) {
        lease.close();
      }
    }
  }

  private record TlsWiring(TlsSocketFactory.Token token, TlsMaterial.TempStores stores) {}

  private static TlsWiring configureTls(
      ConnectionProfile profile,
      TlsMaterial material,
      SshTunnels.Lease lease,
      ConnectDialect connecting,
      Duration timeout,
      Properties properties)
      throws ConnectionException, IOException {
    if (connecting.usesSslSocketFactory()) {
      if (material.isEmpty() && lease == null) {
        return new TlsWiring(null, TlsMaterial.TempStores.NONE);
      }
      var token = TlsSocketFactory.register(
          material.sslContext(profile.tls()),
          profile.host(),
          profile.port(),
          profile.tls() == Tls.VERIFIED);
      properties.putAll(connecting.tlsWithFactory(profile.tls(), token.id()));
      return new TlsWiring(token, TlsMaterial.TempStores.NONE);
    }
    X509Certificate pinned = null;
    if (lease != null && profile.tls() == Tls.VERIFIED && connecting.preflightTlsOverTunnel()) {
      pinned = MariaDbTlsPreflight.verify(
          lease.localPort(),
          profile.host(),
          profile.port(),
          material.sslContext(Tls.VERIFIED),
          timeout);
    }
    if (pinned == null && material.isEmpty()) {
      return new TlsWiring(null, TlsMaterial.TempStores.NONE);
    }
    var stores = material.tempStores(pinned);
    properties.putAll(connecting.tlsStores(
        profile.tls(), stores.trustFile(), stores.keyFile(), stores.password(), pinned != null));
    return new TlsWiring(null, stores);
  }

  private static void applyLogin(
      Provider provider, ConnectionProfile profile, char[] password, Properties properties) {
    if (provider.fileBased()) {
      return;
    }
    properties.setProperty("user", profile.user());
    if (password.length > 0) {
      properties.setProperty(PASSWORD_PROPERTY, new String(password));
    }
  }

  private static final class Prepared implements AutoCloseable {
    final String url;
    final Properties properties;
    private SshTunnels.Lease lease;
    private TlsSocketFactory.Token token;
    private TlsMaterial.TempStores stores;

    Prepared(
        String url,
        Properties properties,
        SshTunnels.Lease lease,
        TlsSocketFactory.Token token,
        TlsMaterial.TempStores stores) {
      this.url = url;
      this.properties = properties;
      this.lease = lease;
      this.token = token;
      this.stores = stores;
    }

    String lastRelayError() {
      return lease == null ? null : lease.lastRelayError();
    }

    SshTunnels.Lease takeLease() {
      var taken = lease;
      lease = null;
      return taken;
    }

    void closeTransient() {
      properties.remove(PASSWORD_PROPERTY);
      if (token != null) {
        token.close();
        token = null;
      }
      if (stores != null) {
        stores.close();
        stores = null;
      }
    }

    @Override
    public void close() {
      closeTransient();
      if (lease != null) {
        lease.close();
        lease = null;
      }
    }
  }

  // A test returns only a Server and already closed its connection on the worker.
  static void discard(Object value) {
    if (value instanceof Opened opened) {
      close(opened.connection());
    }
  }

  private static void checkAccess(ConnectionProfile profile, Connection connection)
      throws SQLException {
    // An embedded database may already be open for writing in this JVM. In that case
    // the first connection's access mode wins, even with a read-only URL.
    if (profile.readOnly()
        && profile.provider().dialect().connecting().readOnly().isEmpty()
        && !connection.isReadOnly()) {
      throw new SQLException(
          "The database is already open for writing. Close it before opening it read-only.");
    }
  }

  // Before the session is set up: the provider's SQL is not the other server's, as MySQL 9 answers
  // MariaDB's EXPLAIN of a table's rows as a tree, without the estimate it reads.
  private static void refuseOtherServer(Provider provider, Connection connection)
      throws SQLException, ConnectionException {
    if (provider.fileBased()) {
      // Opening a file alone does not read its header.
      value(provider, connection, "PRAGMA schema_version");
      return;
    }
    var version = connection.getMetaData().getDatabaseProductVersion();
    var other = provider
        .dialect()
        .connecting()
        .otherServer(version, sql -> value(provider, connection, sql));
    if (other.isPresent()) {
      throw new ConnectionException(
          Failure.OTHER_SERVER, "The server is " + other.get().displayName() + ".", null);
    }
  }

  // The first column of the first row, or null.
  private static String value(Provider provider, Connection connection, String sql)
      throws SQLException {
    return Journal.sql(provider, Purpose.SESSION, sql, _ -> Outcome.rows(1), () -> {
      try (var statement = connection.createStatement();
          var rows = statement.executeQuery(sql)) {
        return rows.next() ? rows.getString(1) : null;
      }
    });
  }
}
