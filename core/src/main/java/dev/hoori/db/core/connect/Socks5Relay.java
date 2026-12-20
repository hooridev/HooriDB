package dev.hoori.db.core.connect;

import com.jcraft.jsch.ChannelDirectTCPIP;
import com.jcraft.jsch.JSchException;
import com.jcraft.jsch.Session;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Minimal loopback-only RFC 1928 SOCKS5 relay backed by one JSch {@link Session}. It forwards
 * {@code CONNECT} requests exclusively to the single configured database host and port so drivers
 * with native SOCKS5 remote-DNS support (MySQL, MongoDB) preserve the real target host name for
 * TLS SNI and certificate verification without resolving it locally.
 */
final class Socks5Relay implements AutoCloseable {

  private static final byte VERSION = 0x05;
  private static final byte CMD_CONNECT = 0x01;
  private static final byte ATYP_IPV4 = 0x01;
  private static final byte ATYP_DOMAIN = 0x03;
  private static final byte ATYP_IPV6 = 0x04;
  private static final byte REPLY_OK = 0x00;
  private static final byte REPLY_NOT_ALLOWED = 0x02;
  private static final byte REPLY_REFUSED = 0x05;
  private static final byte REPLY_UNSUPPORTED_CMD = 0x07;
  private static final byte REPLY_UNSUPPORTED_ATYP = 0x08;
  private static final int CHANNEL_TIMEOUT_MS = 15_000;

  private final Session session;
  private final String allowedHost;
  private final String normalizedAllowed;
  private final int allowedPort;
  private final ServerSocket server;
  private final Set<Socket> active = ConcurrentHashMap.newKeySet();
  private final AtomicReference<String> lastError = new AtomicReference<>();
  private volatile boolean closed;

  Socks5Relay(Session session, String allowedHost, int allowedPort) throws IOException {
    this.session = session;
    this.allowedHost = stripBrackets(allowedHost);
    this.normalizedAllowed = normalizeHost(this.allowedHost);
    this.allowedPort = allowedPort;
    this.server = new ServerSocket(0, 50, InetAddress.getByAddress(new byte[] {127, 0, 0, 1}));
    Thread.ofVirtual().name("ssh-socks5-accept").start(this::acceptLoop);
  }

  int port() {
    return server.getLocalPort();
  }

  /** Most recent SSH {@code direct-tcpip} error seen by the relay, or null. */
  String lastError() {
    return lastError.get();
  }

  @Override
  public void close() {
    closed = true;
    closeQuietly(server);
    for (var socket : active) {
      closeQuietly(socket);
    }
    active.clear();
  }

  private void acceptLoop() {
    while (!closed) {
      try {
        var client = server.accept();
        active.add(client);
        if (closed) {
          active.remove(client);
          closeQuietly(client);
        } else {
          Thread.ofVirtual().name("ssh-socks5-client").start(() -> handle(client));
        }
      } catch (IOException _) {
        close(); // a failed listener must not spin on accept()
      }
    }
  }

  private void handle(Socket client) {
    OpenChannel open = null;
    try {
      client.setSoTimeout(CHANNEL_TIMEOUT_MS);
      client.setTcpNoDelay(true);
      var in = client.getInputStream();
      var out = client.getOutputStream();
      if (!negotiateAuth(in, out)) {
        return;
      }
      var target = readRequest(in, out);
      if (target == null) {
        return;
      }
      if (!matchesTarget(target)) {
        sendReply(out, REPLY_NOT_ALLOWED);
        return;
      }
      client.setSoTimeout(0);
      open = openChannel(client, out);
      if (open == null) {
        return;
      }
      sendReply(out, REPLY_OK);
      relay(client, open);
    } catch (IOException _) {
      // Client or tunnel closed cleanly or abruptly.
    } finally {
      if (open != null) {
        open.channel().disconnect();
      }
      active.remove(client);
      closeQuietly(client);
    }
  }

  private static boolean negotiateAuth(InputStream in, OutputStream out) throws IOException {
    byte[] head = readFully(in, 2);
    if (head[0] != VERSION) {
      return false;
    }
    int count = head[1] & 0xff;
    byte[] methods = readFully(in, count);
    boolean noAuth = false;
    for (byte method : methods) {
      if (method == 0x00) {
        noAuth = true;
      }
    }
    out.write(new byte[] {VERSION, noAuth ? 0x00 : (byte) 0xff});
    out.flush();
    return noAuth;
  }

  private record Requested(String host, int port) {}

  private static Requested readRequest(InputStream in, OutputStream out) throws IOException {
    byte[] head = readFully(in, 4);
    if (head[0] != VERSION) {
      return null;
    }
    if (head[1] != CMD_CONNECT) {
      sendReply(out, REPLY_UNSUPPORTED_CMD);
      return null;
    }
    String host = readAddress(in, head[3]);
    if (host == null) {
      sendReply(out, REPLY_UNSUPPORTED_ATYP);
      return null;
    }
    byte[] portBytes = readFully(in, 2);
    int port = ((portBytes[0] & 0xff) << 8) | (portBytes[1] & 0xff);
    return new Requested(host, port);
  }

  private static String readAddress(InputStream in, byte atyp) throws IOException {
    return switch (atyp) {
      case ATYP_IPV4 -> InetAddress.getByAddress(readFully(in, 4)).getHostAddress();
      case ATYP_IPV6 -> InetAddress.getByAddress(readFully(in, 16)).getHostAddress();
      case ATYP_DOMAIN -> {
        int len = readFully(in, 1)[0] & 0xff;
        yield new String(readFully(in, len), StandardCharsets.UTF_8);
      }
      default -> null;
    };
  }

  private boolean matchesTarget(Requested target) {
    return target.port() == allowedPort && normalizeHost(target.host()).equals(normalizedAllowed);
  }

  private record OpenChannel(ChannelDirectTCPIP channel, InputStream in, OutputStream out) {}

  private OpenChannel openChannel(Socket client, OutputStream out) throws IOException {
    try {
      var channel = (ChannelDirectTCPIP) session.openChannel("direct-tcpip");
      channel.setHost(allowedHost);
      channel.setPort(allowedPort);
      channel.setOrgIPAddress("127.0.0.1");
      channel.setOrgPort(client.getPort());
      // Attach streams before connect() so server-speaks-first protocols (MySQL) never drop
      // bytes arriving immediately after SSH_MSG_CHANNEL_OPEN_CONFIRMATION.
      var channelIn = channel.getInputStream();
      var channelOut = channel.getOutputStream();
      channel.connect(CHANNEL_TIMEOUT_MS);
      return new OpenChannel(channel, channelIn, channelOut);
    } catch (JSchException e) {
      lastError.set(e.getMessage());
      sendReply(out, REPLY_REFUSED);
      return null;
    }
  }

  private static void relay(Socket client, OpenChannel open) throws IOException {
    var clientIn = client.getInputStream();
    var clientOut = client.getOutputStream();
    var channelIn = open.in();
    var channelOut = open.out();
    var outbound = Thread.ofVirtual()
        .name("ssh-socks5-up")
        .start(() -> copy(clientIn, channelOut, () -> closeQuietly(channelOut)));
    copy(channelIn, clientOut, () -> shutdownOutput(client));
    try {
      outbound.join(1_000);
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
    }
  }

  private static void copy(InputStream from, OutputStream to, Runnable onEnd) {
    byte[] buffer = new byte[16_384];
    try {
      int n;
      while ((n = from.read(buffer)) >= 0) {
        if (n > 0) {
          to.write(buffer, 0, n);
          to.flush();
        }
      }
    } catch (IOException _) {
      // Peer closed or tunnel shut down.
    } finally {
      onEnd.run();
    }
  }

  private static void sendReply(OutputStream out, byte status) throws IOException {
    out.write(new byte[] {VERSION, status, 0x00, ATYP_IPV4, 127, 0, 0, 1, 0, 0});
    out.flush();
  }

  private static byte[] readFully(InputStream in, int length) throws IOException {
    byte[] buf = in.readNBytes(length);
    if (buf.length < length) {
      throw new EOFException("Unexpected end of SOCKS5 stream.");
    }
    return buf;
  }

  private static String normalizeHost(String host) {
    var bare = stripBrackets(host).toLowerCase(Locale.ROOT);
    if (bare.endsWith(".")) {
      bare = bare.substring(0, bare.length() - 1);
    }
    try {
      return InetAddress.ofLiteral(bare).getHostAddress();
    } catch (IllegalArgumentException _) {
      return bare;
    }
  }

  private static String stripBrackets(String host) {
    return host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
  }

  private static void shutdownOutput(Socket socket) {
    try {
      if (!socket.isClosed() && !socket.isOutputShutdown()) {
        socket.shutdownOutput();
      }
    } catch (IOException _) {
      // Ignore shutdown races on closing sockets.
    }
  }

  private static void closeQuietly(AutoCloseable closeable) {
    try {
      closeable.close();
    } catch (Exception _) {
      // Best-effort cleanup.
    }
  }
}
