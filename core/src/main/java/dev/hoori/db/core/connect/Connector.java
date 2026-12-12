package dev.hoori.db.core.connect;

import dev.hoori.db.core.connect.ConnectionException.Failure;
import dev.hoori.db.core.connection.ConnectionProfile;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.driver.LoadedDriver;
import dev.hoori.db.core.log.Journal;
import dev.hoori.db.core.log.Outcome;
import dev.hoori.db.core.log.Purpose;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

/**
 * Opens, tests and closes connections to the server of a profile. Each call blocks. The driver
 * works on a thread of its own, so that the caller returns as soon as the time limit passes or its
 * thread is interrupted, with {@link Failure#CANCELLED} and the thread still interrupted, even
 * where a driver would go on waiting; a connection that arrives after that is closed.
 */
public final class Connector {

  // Beyond the time limit, the drivers' own timeouts have this long to report first, with their
  // own words, before the wait here gives up.
  private static final Duration GRACE = Duration.ofSeconds(1);

  private Connector() {}

  private interface Step<T> {
    T apply(Connection connection) throws SQLException;
  }

  /**
   * Opens a connection to the profile's server as its user, with the password, and reads which
   * server it is and which database it is on. The time limit applies to reaching the server,
   * logging in and those reads, which the driver may answer with a query; the connection has none
   * afterwards. A read-only profile's connection is read-only at the server: the dialect's {@link
   * dev.hoori.db.core.dialect.ConnectDialect#readOnly} makes every later transaction of the
   * session read-only, so that the server refuses what writes.
   */
  public static Opened open(
      ConnectionProfile profile, char[] password, LoadedDriver driver, Duration timeout)
      throws ConnectionException {
    return open(profile, password, driver, timeout, false);
  }

  /**
   * As {@link #open(ConnectionProfile, char[], LoadedDriver, Duration)}, with the driver's loading
   * of local files turned off ({@link dev.hoori.db.core.dialect.ConnectDialect#noLocalFiles}), for
   * AI agent sessions.
   */
  public static Opened openForAgent(
      ConnectionProfile profile, char[] password, LoadedDriver driver, Duration timeout)
      throws ConnectionException {
    return open(profile, password, driver, timeout, true);
  }

  private static Opened open(
      ConnectionProfile profile,
      char[] password,
      LoadedDriver driver,
      Duration timeout,
      boolean noLocalFiles)
      throws ConnectionException {
    return connect(profile, password, driver, timeout, noLocalFiles, connection -> {
      // Not JDBC's setReadOnly, with which MySQL Connector/J refuses by its own reading of the
      // text, in place of the server's error.
      var readOnly = profile.provider().dialect().connecting().readOnly();
      if (profile.readOnly() && !readOnly.isEmpty()) {
        try (var statement = connection.createStatement()) {
          Journal.sql(
              profile.provider(),
              Purpose.SESSION,
              readOnly,
              sent -> Outcome.DONE,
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
    return connect(profile, password, driver, timeout, false, connection -> {
      try (connection) {
        var metadata = connection.getMetaData();
        return new Server(metadata.getDatabaseProductName(), metadata.getDatabaseProductVersion());
      }
    });
  }

  /**
   * Closes the connection. A failure to close is not reported: the connection is gone either way.
   * An interrupt of the calling thread waits until it is closed, so that the driver can still say
   * goodbye to the server instead of dropping the socket.
   */
  public static void close(Connection connection) {
    var interrupted = Thread.interrupted();
    try {
      connection.close();
    } catch (SQLException | RuntimeException _) {
      // Nothing is left to do with a connection that cannot even be closed.
    } finally {
      if (interrupted) {
        Thread.currentThread().interrupt();
      }
    }
  }

  private static <T> T connect(
      ConnectionProfile profile,
      char[] password,
      LoadedDriver driver,
      Duration timeout,
      boolean noLocalFiles,
      Step<T> step)
      throws ConnectionException {
    var provider = profile.provider();
    String url;
    var properties = new Properties();
    try {
      var parameters = provider.parameters(profile);
      url = parameters.url();
      properties.putAll(parameters.properties());
    } catch (ConnectionProfile.UnfitException e) {
      throw new ConnectionException(e.problems());
    }
    if (noLocalFiles) {
      properties.putAll(provider.dialect().connecting().noLocalFiles());
    }
    if (Thread.currentThread().isInterrupted()) {
      throw cancelled();
    }
    properties.putAll(timeouts(provider, timeout));
    if (!provider.fileBased()) {
      properties.setProperty("user", profile.user());
    }
    // JDBC takes the password only as a String, which cannot be wiped; it is dropped from the
    // properties once the driver is done with them, and the driver may keep a copy of its own.
    var secret = !provider.fileBased() && password.length > 0 ? new String(password) : null;
    if (secret != null) {
      properties.setProperty("password", secret);
    }
    var result = new CompletableFuture<T>();
    // What the step sends is recorded where the caller records, as the read-only statement.
    var worker = Thread.ofVirtual()
        .name("connect " + provider.displayName())
        .start(Journal.carried(() -> {
          Connection connection = null;
          try {
            connection = driver.connect(url, properties);
            refuseOtherServer(provider, connection);
            checkAccess(profile, connection);
            if (result.complete(step.apply(connection))) {
              connection = null;
            }
          } catch (Throwable e) {
            // Throwable, not Exception: an Error of the driver, such as a LinkageError of its
            // classes, would end the worker silently and leave the caller waiting out the time
            // limit.
            result.completeExceptionally(e);
          } finally {
            properties.remove("password");
            // The caller has given up, or the step failed.
            if (connection != null) {
              close(connection);
            }
          }
        }));
    return await(
        result,
        worker,
        timeout.plus(GRACE),
        thrown ->
            thrown instanceof ConnectionException e ? e : Failures.of(profile, secret, thrown));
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

  /**
   * The worker's result, or the failure it ended with. An interrupted caller gets {@link
   * Failure#CANCELLED} even where the result is there already, and a connection in it is closed.
   */
  static <T> T await(
      CompletableFuture<T> result,
      Thread worker,
      Duration limit,
      Function<Throwable, ConnectionException> failure)
      throws ConnectionException {
    T value;
    try {
      // get() does not look at the interrupt when the result is there, hence the checks after it.
      value = result.get(limit.toMillis(), TimeUnit.MILLISECONDS);
    } catch (InterruptedException _) {
      abandon(result, worker);
      Thread.currentThread().interrupt();
      throw cancelled();
    } catch (TimeoutException _) {
      abandon(result, worker);
      throw new ConnectionException(Failure.TIMED_OUT, "", null);
    } catch (ExecutionException e) {
      if (Thread.currentThread().isInterrupted()) {
        throw cancelled();
      }
      throw failure.apply(e.getCause());
    }
    if (Thread.currentThread().isInterrupted()) {
      if (value instanceof Opened opened) {
        close(opened.connection());
      }
      throw cancelled();
    }
    return value;
  }

  private static ConnectionException cancelled() {
    return new ConnectionException(Failure.CANCELLED, "", null);
  }

  // The worker closes what arrives from now on, and what arrived just before is closed here. The
  // interrupt ends the worker in the driver's socket calls, as it is a virtual thread: the
  // drivers' timeouts bound each read, but not a server that answers slowly without end.
  private static void abandon(CompletableFuture<?> result, Thread worker) {
    if (!result.cancel(false)
        && result.state() == Future.State.SUCCESS
        && result.resultNow() instanceof Opened opened) {
      close(opened.connection());
    }
    worker.interrupt();
  }

  // Each driver's own time limits for reaching the server and for logging in. The socket timeouts
  // would apply for good, so open lifts them once logged in.
  private static Map<String, String> timeouts(Provider provider, Duration timeout) {
    return provider.dialect().connecting().timeouts(timeout);
  }
}
