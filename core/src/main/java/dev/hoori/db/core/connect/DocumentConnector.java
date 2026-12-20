package dev.hoori.db.core.connect;

import dev.hoori.db.core.connect.ConnectionException.Failure;
import dev.hoori.db.core.connection.ConnectionProfile;
import dev.hoori.db.core.connection.Tls;
import dev.hoori.db.core.document.Document;
import dev.hoori.db.core.document.DocumentClient;
import dev.hoori.db.core.document.DocumentException;
import dev.hoori.db.core.document.Target;
import dev.hoori.db.core.driver.LoadedDriver;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.SSLContext;

/**
 * Connects to a server of documents through its driver, as {@link Connector} does to a server of
 * SQL: within a time limit, cancelled by an interrupt, and with failures that never hold any
 * secret.
 */
public final class DocumentConnector {

  /** The server's code of a login that failed. */
  static final int AUTHENTICATION_FAILED = 18;

  private static final String LOOPBACK = "127.0.0.1";

  private DocumentConnector() {}

  /**
   * An open client, with what was read of it while it opened.
   *
   * @param database the database the profile names, or null where it names none
   */
  public record Opened(DocumentClient client, Server server, String database) {}

  /** Opens a client of the profile's server using its database password. */
  public static Opened open(
      ConnectionProfile profile, char[] password, LoadedDriver driver, Duration timeout)
      throws ConnectionException {
    return open(profile, Credentials.of(password), driver, timeout);
  }

  /** Opens a client of the profile's server using full credentials (DB, SSH, TLS key). */
  public static Opened open(
      ConnectionProfile profile, Credentials credentials, LoadedDriver driver, Duration timeout)
      throws ConnectionException {
    return connect(profile, credentials, driver, timeout, false);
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
    return connect(profile, credentials, driver, timeout, true).server();
  }

  /** The target of the profile, which must have no problems. */
  public static Target target(ConnectionProfile profile, Duration timeout) {
    return target(profile, timeout, null, null, 0);
  }

  private static Target target(
      ConnectionProfile profile,
      Duration timeout,
      SSLContext sslContext,
      String socksHost,
      int socksPort) {
    var host = profile.host();
    if (host.startsWith("[") && host.endsWith("]")) {
      host = host.substring(1, host.length() - 1);
    }
    return new Target(
        host,
        profile.port(),
        profile.srv(),
        profile.user(),
        profile.authDatabase().isEmpty()
            ? profile.provider().documents().authDatabase()
            : profile.authDatabase(),
        profile.tls(),
        timeout,
        sslContext,
        socksHost,
        socksPort);
  }

  private static Opened connect(
      ConnectionProfile profile,
      Credentials credentials,
      LoadedDriver driver,
      Duration timeout,
      boolean close)
      throws ConnectionException {
    var problems = profile.problems();
    if (!problems.isEmpty()) {
      throw new ConnectionException(problems);
    }
    Opening.checkInterrupted();
    var relayError = new AtomicReference<String>();
    var opening = new Opening<Opened>(
        opened -> {
          if (!close) {
            closeAside(opened.client());
          }
        },
        thrown -> thrown instanceof ConnectionException e
            ? Failures.checked(e, credentials)
            : failure(thrown, credentials, relayError.get()));
    return opening.run(
        profile.provider(),
        timeout,
        credentials,
        (creds, result) ->
            openOnWorker(profile, driver, creds, timeout, close, relayError, result));
  }

  // On the worker: opens optional SSH tunnel, opens the client, reads the server's version and
  // completes the result, closing client and tunnel where it is a test or the caller gave up.
  private static void openOnWorker(
      ConnectionProfile profile,
      LoadedDriver driver,
      Credentials creds,
      Duration timeout,
      boolean close,
      AtomicReference<String> relayError,
      CompletableFuture<Opened> result) {
    SshTunnels.Lease lease = null;
    DocumentClient client = null;
    try {
      var material = TlsMaterial.load(profile.tls(), profile.tlsConfig(), creds.tlsPassphrase());
      var sslContext = profile.tls() == Tls.ENCRYPTED || !material.isEmpty()
          ? material.sslContext(profile.tls())
          : null;
      Opening.checkInterrupted();
      String socksHost = null;
      int socksPort = 0;
      if (profile.ssh().enabled()) {
        lease = close
            ? SshTunnels.openDedicated(
                profile.ssh(), creds.sshSecret(), profile.host(), profile.port(), timeout)
            : SshTunnels.acquire(
                profile.ssh(), creds.sshSecret(), profile.host(), profile.port(), timeout);
        socksHost = LOOPBACK;
        socksPort = lease.socksPort();
      }
      Opening.checkInterrupted();
      var target = target(profile, timeout, sslContext, socksHost, socksPort);
      char[] dbPassword = creds.password().clone();
      try {
        client = driver.open(target, dbPassword);
      } finally {
        Arrays.fill(dbPassword, '\0');
      }
      client.command("admin", Document.of("ping", 1));
      var build = client.command("admin", Document.of("buildInfo", 1));
      var version = build.get("version") instanceof String v ? v : "";
      DocumentClient exposed = !close && lease != null ? new TunneledClient(client, lease) : client;
      var database = profile.database().isEmpty() ? null : profile.database();
      var opened = new Opened(exposed, new Server("MongoDB", version), database);
      if (close) {
        client.close();
        client = null;
        result.complete(opened);
      } else if (result.complete(opened)) {
        client = null;
        lease = null; // owned by TunneledClient now
      }
    } catch (Exception e) {
      if (lease != null) {
        relayError.set(lease.lastRelayError());
      }
      result.completeExceptionally(e);
    } finally {
      closeUnused(client, lease);
    }
  }

  private static void closeUnused(DocumentClient client, SshTunnels.Lease lease) {
    try {
      if (client != null) {
        client.close();
      }
    } finally {
      if (lease != null) {
        lease.close();
      }
    }
  }

  /** Closes the MongoDB client first, then releases its SSH tunnel lease. */
  private static final class TunneledClient implements DocumentClient {

    private final DocumentClient delegate;
    private final SshTunnels.Lease lease;

    TunneledClient(DocumentClient delegate, SshTunnels.Lease lease) {
      this.delegate = delegate;
      this.lease = lease;
    }

    @Override
    public Document command(String database, Document command) throws DocumentException {
      return delegate.command(database, command);
    }

    @Override
    public void close() {
      closeUnused(delegate, lease);
    }
  }

  // Closing may wait for a server that no longer answers.
  private static void closeAside(DocumentClient client) {
    Thread.ofVirtual().name("close an abandoned connection").start(client::close);
  }

  /** Why the driver could not connect; its words are dropped where they hold the password. */
  static ConnectionException failure(Throwable thrown, char[] password) {
    return failure(thrown, Credentials.of(password), null);
  }

  static ConnectionException failure(Throwable thrown, Credentials creds, String relayError) {
    if (!(thrown instanceof DocumentException e)) {
      return nonDocumentFailure(thrown, creds);
    }
    var failure = classify(e, relayError);
    var detail = e.detail();
    if (creds.appearsIn(detail)) {
      return new ConnectionException(failure, ConnectionException.WITHHELD, null);
    }
    if (relayError != null && !detail.contains(relayError) && !creds.appearsIn(relayError)) {
      detail = detail.isEmpty() ? relayError : detail + "\n" + relayError;
    }
    return new ConnectionException(failure, detail, null);
  }

  private static ConnectionException nonDocumentFailure(Throwable thrown, Credentials creds) {
    int depth = 0;
    for (var t = thrown; t != null && depth < 32; t = t.getCause(), depth++) {
      if (creds.appearsIn(t.getMessage())) {
        return new ConnectionException(Failure.OTHER, ConnectionException.WITHHELD, null);
      }
    }
    return new ConnectionException(Failure.OTHER, String.valueOf(thrown.getMessage()), thrown);
  }

  private static Failure classify(DocumentException e, String relayError) {
    var failure = switch (e.kind()) {
      case UNREACHABLE -> Failure.UNREACHABLE;
      case TIMED_OUT -> Failure.TIMED_OUT;
      case LOGIN_REFUSED -> Failure.LOGIN_REFUSED;
      case TLS_UNAVAILABLE -> Failure.TLS_UNAVAILABLE;
      case CERTIFICATE_REJECTED -> Failure.CERTIFICATE_REJECTED;
      case CANCELLED -> Failure.CANCELLED;
      case SERVER -> e.code() == AUTHENTICATION_FAILED ? Failure.LOGIN_REFUSED : Failure.OTHER;
      case CONNECTION_LOST, READ_ONLY, OTHER -> Failure.OTHER;
    };
    if (relayError != null
        && (failure == Failure.UNREACHABLE
            || failure == Failure.OTHER
            || failure == Failure.TIMED_OUT)) {
      return Failure.SSH_TUNNEL_FAILED;
    }
    return failure;
  }
}
