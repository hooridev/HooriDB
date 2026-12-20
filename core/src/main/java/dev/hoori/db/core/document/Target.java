package dev.hoori.db.core.document;

import dev.hoori.db.core.connection.Tls;
import java.time.Duration;
import java.util.Objects;
import javax.net.ssl.SSLContext;

/**
 * Where a client of a server of documents connects, and as whom, without the password.
 *
 * @param host one host name or IP address, or with {@code srv} the name of a DNS SRV record that
 *     lists the servers, as {@code mongodb+srv://} has it
 * @param port the server's port, unused with {@code srv}
 * @param user the user, or empty to connect without logging in
 * @param authDatabase the database the user is defined in
 * @param timeout how long reaching the server and logging in may take
 * @param sslContext custom TLS context (CA and/or client certificate), or null for default
 * @param socksHost optional SOCKS5 proxy host (for SSH tunneling), or null for direct connection
 * @param socksPort SOCKS5 proxy port when {@code socksHost} is non-null
 */
public record Target(
    String host,
    int port,
    boolean srv,
    String user,
    String authDatabase,
    Tls tls,
    Duration timeout,
    SSLContext sslContext,
    String socksHost,
    int socksPort) {

  public Target {
    Objects.requireNonNull(host, "host");
    Objects.requireNonNull(user, "user");
    Objects.requireNonNull(authDatabase, "authDatabase");
    Objects.requireNonNull(tls, "tls");
    Objects.requireNonNull(timeout, "timeout");
  }

  /** Direct target without custom TLS context or SOCKS5 proxy. */
  public Target(
      String host,
      int port,
      boolean srv,
      String user,
      String authDatabase,
      Tls tls,
      Duration timeout) {
    this(host, port, srv, user, authDatabase, tls, timeout, null, null, 0);
  }
}
