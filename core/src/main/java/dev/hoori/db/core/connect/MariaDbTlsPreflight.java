package dev.hoori.db.core.connect;

import dev.hoori.db.core.connect.ConnectionException.Failure;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.security.cert.X509Certificate;
import java.time.Duration;
import javax.net.ssl.SSLContext;

/**
 * Verifies a MariaDB server's certificate chain and target host name over an SSH local forward
 * before MariaDB Connector/J connects, so no credentials are ever sent to an unverified host.
 * Returns the verified server leaf certificate so Connector/J pins it with {@code verify-ca}.
 */
final class MariaDbTlsPreflight {

  private static final int PROTOCOL_V10 = 10;
  private static final int CLIENT_SSL = 0x0000_0800;
  private static final int CLIENT_PROTOCOL_41 = 0x0000_0200;
  private static final int CLIENT_LONG_FLAG = 0x0000_0004;
  private static final int MAX_GREETING_LENGTH = 65_536;

  private MariaDbTlsPreflight() {}

  /**
   * Connects to the forwarded MariaDB port, sends {@code SSLRequest} (no credentials), performs a
   * verified TLS handshake targeting {@code targetHost}, and returns the verified peer leaf
   * certificate.
   */
  static X509Certificate verify(
      int localPort, String targetHost, int targetPort, SSLContext context, Duration timeout)
      throws ConnectionException, IOException {
    int timeoutMs = Math.clamp(timeout.toMillis(), 1_000, Integer.MAX_VALUE);
    try (var raw = new Socket()) {
      raw.connect(new InetSocketAddress("127.0.0.1", localPort), timeoutMs);
      raw.setSoTimeout(timeoutMs);
      byte[] greeting = readPacket(raw.getInputStream());
      if (!offersTls(greeting)) {
        throw new ConnectionException(
            Failure.TLS_UNAVAILABLE, "The server does not support TLS.", null);
      }
      raw.getOutputStream().write(sslRequestPacket());
      raw.getOutputStream().flush();
      try (var ssl = TlsSocketFactory.wrap(context, raw, targetHost, targetPort, true)) {
        ssl.setSoTimeout(timeoutMs);
        ssl.setUseClientMode(true);
        ssl.startHandshake();
        var peer = ssl.getSession().getPeerCertificates();
        if (peer.length == 0 || !(peer[0] instanceof X509Certificate leaf)) {
          throw new ConnectionException(
              Failure.CERTIFICATE_REJECTED, "The server presented no X.509 certificate.", null);
        }
        return leaf;
      }
    }
  }

  private static byte[] readPacket(InputStream in) throws IOException {
    byte[] header = in.readNBytes(4);
    if (header.length < 4) {
      throw new EOFException("Connection closed before MariaDB greeting.");
    }
    int length = (header[0] & 0xff) | ((header[1] & 0xff) << 8) | ((header[2] & 0xff) << 16);
    if (length <= 0 || length > MAX_GREETING_LENGTH) {
      throw new IOException("Unexpected MariaDB greeting length: " + length);
    }
    byte[] payload = in.readNBytes(length);
    if (payload.length < length) {
      throw new EOFException("Truncated MariaDB greeting.");
    }
    return payload;
  }

  // HandshakeV10: 1 byte protocol (10), NUL-terminated server version, 4 bytes connection id,
  // 8 bytes auth-plugin-data-part-1, 1 byte filler, 2 bytes capability flags (lower).
  private static boolean offersTls(byte[] greeting) throws IOException {
    if ((greeting[0] & 0xff) != PROTOCOL_V10) {
      throw new IOException("Unexpected MariaDB handshake protocol: " + (greeting[0] & 0xff));
    }
    int nul = 1;
    while (nul < greeting.length && greeting[nul] != 0) {
      nul++;
    }
    int capOffset = nul + 1 + 4 + 8 + 1;
    if (capOffset + 2 > greeting.length) {
      throw new IOException("Truncated MariaDB handshake capabilities.");
    }
    int capsLower = (greeting[capOffset] & 0xff) | ((greeting[capOffset + 1] & 0xff) << 8);
    return (capsLower & CLIENT_SSL) != 0;
  }

  // 4-byte packet header (payload length 32, sequence 1) + 32-byte SSLRequest body.
  private static byte[] sslRequestPacket() {
    byte[] packet = new byte[36];
    packet[0] = 32;
    packet[3] = 1;
    int caps = CLIENT_LONG_FLAG | CLIENT_PROTOCOL_41 | CLIENT_SSL;
    packet[4] = (byte) (caps & 0xff);
    packet[5] = (byte) ((caps >> 8) & 0xff);
    packet[6] = (byte) ((caps >> 16) & 0xff);
    packet[7] = (byte) ((caps >> 24) & 0xff);
    // Max packet size = 16 MiB
    packet[11] = 0x01;
    // Character set = utf8mb4 (45)
    packet[12] = 45;
    return packet;
  }
}
