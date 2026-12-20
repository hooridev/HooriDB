package dev.hoori.db.core.connect;

import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * {@link SSLSocketFactory} exposed to JDBC drivers (such as pgjdbc via {@code sslfactory}) so
 * custom CA certificates, client certificates, SNI, and hostname verification against the true target
 * host work uniformly, including over an SSH tunnel.
 */
public final class TlsSocketFactory extends SSLSocketFactory {

  /** Property key passed to pgjdbc's {@code sslfactoryarg}. */
  public static final String ARG_PROPERTY = "sslfactoryarg";

  private static final Map<String, Config> SESSIONS = new ConcurrentHashMap<>();

  record Config(SSLContext context, String targetHost, int targetPort, boolean verifyHost) {}

  /** Active registration removed as soon as the connection attempt ends. */
  public static final class Token implements AutoCloseable {

    private final String id;

    private Token(String id) {
      this.id = id;
    }

    public String id() {
      return id;
    }

    @Override
    public void close() {
      SESSIONS.remove(id);
    }
  }

  private final Config config;
  private final SSLSocketFactory delegate;

  /** Invoked reflectively by pgjdbc with its connection properties. */
  public TlsSocketFactory(Properties properties) {
    this(lookup(properties.getProperty(ARG_PROPERTY)));
  }

  private TlsSocketFactory(Config config) {
    this.config = config;
    this.delegate = config.context().getSocketFactory();
  }

  /** Registers an {@link SSLContext} and target host for one connection attempt. */
  public static Token register(
      SSLContext context, String targetHost, int targetPort, boolean verifyHost) {
    var id = UUID.randomUUID().toString();
    SESSIONS.put(id, new Config(context, stripBrackets(targetHost), targetPort, verifyHost));
    return new Token(id);
  }

  /** Wraps an already-connected TCP socket with TLS targeting {@code targetHost}. */
  public static SSLSocket wrap(
      SSLContext context, Socket socket, String targetHost, int targetPort, boolean verifyHost)
      throws IOException {
    var host = stripBrackets(targetHost);
    var ssl = (SSLSocket) context.getSocketFactory().createSocket(socket, host, targetPort, true);
    configure(ssl, host, verifyHost);
    return ssl;
  }

  private static Config lookup(String id) {
    var found = id == null ? null : SESSIONS.get(id);
    if (found == null) {
      throw new IllegalStateException("TLS session token is missing or expired.");
    }
    return found;
  }

  @Override
  public String[] getDefaultCipherSuites() {
    return delegate.getDefaultCipherSuites();
  }

  @Override
  public String[] getSupportedCipherSuites() {
    return delegate.getSupportedCipherSuites();
  }

  @Override
  public Socket createSocket(Socket s, String host, int port, boolean autoClose)
      throws IOException {
    var ssl =
        (SSLSocket) delegate.createSocket(s, config.targetHost(), config.targetPort(), autoClose);
    configure(ssl, config.targetHost(), config.verifyHost());
    return ssl;
  }

  @Override
  public Socket createSocket(String host, int port) throws IOException {
    var ssl = (SSLSocket) delegate.createSocket(host, port);
    configure(ssl, config.targetHost(), config.verifyHost());
    return ssl;
  }

  @Override
  public Socket createSocket(String host, int port, InetAddress localHost, int localPort)
      throws IOException {
    var ssl = (SSLSocket) delegate.createSocket(host, port, localHost, localPort);
    configure(ssl, config.targetHost(), config.verifyHost());
    return ssl;
  }

  @Override
  public Socket createSocket(InetAddress host, int port) throws IOException {
    var ssl = (SSLSocket) delegate.createSocket(host, port);
    configure(ssl, config.targetHost(), config.verifyHost());
    return ssl;
  }

  @Override
  public Socket createSocket(InetAddress address, int port, InetAddress localAddress, int localPort)
      throws IOException {
    var ssl = (SSLSocket) delegate.createSocket(address, port, localAddress, localPort);
    configure(ssl, config.targetHost(), config.verifyHost());
    return ssl;
  }

  static void configure(SSLSocket ssl, String targetHost, boolean verifyHost) {
    var params = ssl.getSSLParameters();
    if (isDnsHostName(targetHost)) {
      try {
        params.setServerNames(List.of(new SNIHostName(targetHost)));
      } catch (IllegalArgumentException _) {
        // Non-SNI host name; omit SNI rather than failing before handshake.
      }
    }
    if (verifyHost) {
      params.setEndpointIdentificationAlgorithm("HTTPS");
    }
    ssl.setSSLParameters(params);
  }

  private static boolean isDnsHostName(String host) {
    if (host == null || host.isEmpty()) {
      return false;
    }
    try {
      InetAddress.ofLiteral(host);
      return false; // RFC 6066 forbids IP literals in SNI.
    } catch (IllegalArgumentException _) {
      return true;
    }
  }

  private static String stripBrackets(String host) {
    return host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
  }
}
