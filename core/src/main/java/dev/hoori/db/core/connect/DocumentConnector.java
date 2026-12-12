package dev.hoori.db.core.connect;

import dev.hoori.db.core.connect.ConnectionException.Failure;
import dev.hoori.db.core.connection.ConnectionProfile;
import dev.hoori.db.core.document.Document;
import dev.hoori.db.core.document.DocumentClient;
import dev.hoori.db.core.document.DocumentException;
import dev.hoori.db.core.document.Target;
import dev.hoori.db.core.driver.LoadedDriver;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;

/**
 * Connects to a server of documents through its driver, as {@link Connector} does to a server of
 * SQL: within a time limit, cancelled by an interrupt, and with failures that never hold the
 * password.
 */
public final class DocumentConnector {

  /** The server's code of a login that failed. */
  static final int AUTHENTICATION_FAILED = 18;

  private DocumentConnector() {}

  /**
   * An open client, with what was read of it while it opened.
   *
   * @param database the database the profile names, or null where it names none
   */
  public record Opened(DocumentClient client, Server server, String database) {}

  /**
   * Opens a client of the profile's server as its user, with the password, reaches the server and
   * logs in, and reads which version it is, all within the time limit.
   */
  public static Opened open(
      ConnectionProfile profile, char[] password, LoadedDriver driver, Duration timeout)
      throws ConnectionException {
    return connect(profile, password, driver, timeout, false);
  }

  /** Connects to the profile's server, reads what it is, and disconnects. */
  public static Server test(
      ConnectionProfile profile, char[] password, LoadedDriver driver, Duration timeout)
      throws ConnectionException {
    return connect(profile, password, driver, timeout, true).server();
  }

  /** The target of the profile, which must have no problems. */
  public static Target target(ConnectionProfile profile, Duration timeout) {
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
        timeout);
  }

  private static Opened connect(
      ConnectionProfile profile,
      char[] password,
      LoadedDriver driver,
      Duration timeout,
      boolean close)
      throws ConnectionException {
    var problems = profile.problems();
    if (!problems.isEmpty()) {
      throw new ConnectionException(problems);
    }
    Opening.checkInterrupted();
    var target = target(profile, timeout);
    var secret = password.clone();
    var database = profile.database().isEmpty() ? null : profile.database();
    var opening = new Opening<Opened>(
        opened -> {
          if (!close) {
            closeAside(opened.client());
          }
        },
        thrown -> failure(thrown, password));
    return opening.run(
        profile.provider(),
        timeout,
        result -> open(driver, target, secret, database, close, result));
  }

  // On the worker: opens the client, reads the server's version and completes the result, closing
  // the client where it is a test or the caller has given up. The secret is wiped either way.
  private static void open(
      LoadedDriver driver,
      Target target,
      char[] secret,
      String database,
      boolean close,
      CompletableFuture<Opened> result) {
    DocumentClient client = null;
    try {
      client = driver.open(target, secret);
      client.command("admin", Document.of("ping", 1));
      var build = client.command("admin", Document.of("buildInfo", 1));
      var version = build.get("version") instanceof String v ? v : "";
      var opened = new Opened(client, new Server("MongoDB", version), database);
      if (close) {
        client.close();
        client = null;
        result.complete(opened);
      } else if (result.complete(opened)) {
        client = null;
      }
    } catch (Exception e) {
      result.completeExceptionally(e);
    } finally {
      Arrays.fill(secret, '\0');
      if (client != null) {
        client.close();
      }
    }
  }

  // Closing may wait for a server that no longer answers.
  private static void closeAside(DocumentClient client) {
    Thread.ofVirtual().name("close an abandoned connection").start(client::close);
  }

  // Without making a String of the password, which could not be wiped.
  private static boolean contains(String text, char[] password) {
    if (password.length == 0) {
      return false;
    }
    for (int i = 0; i + password.length <= text.length(); i++) {
      int j = 0;
      while (j < password.length && text.charAt(i + j) == password[j]) {
        j++;
      }
      if (j == password.length) {
        return true;
      }
    }
    return false;
  }

  /** Why the driver could not connect; its words are dropped where they hold the password. */
  static ConnectionException failure(Throwable thrown, char[] password) {
    if (!(thrown instanceof DocumentException e)) {
      // Neither its words nor those of its causes where any of them holds the password.
      int depth = 0;
      for (var t = thrown; t != null && depth < 32; t = t.getCause(), depth++) {
        if (t.getMessage() != null && contains(t.getMessage(), password)) {
          return new ConnectionException(Failure.OTHER, ConnectionException.WITHHELD, null);
        }
      }
      return new ConnectionException(Failure.OTHER, String.valueOf(thrown.getMessage()), thrown);
    }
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
    var detail = e.detail();
    if (contains(detail, password)) {
      return new ConnectionException(failure, ConnectionException.WITHHELD, null);
    }
    return new ConnectionException(failure, detail, null);
  }
}
