package dev.hoori.db.core.connect;

import dev.hoori.db.core.connection.SshConfig;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Reference-counted registry of active {@link SshTunnel} sessions shared across connections that
 * target the same SSH bastion and database endpoint (for example the tree, console, planner, and
 * writer lanes of one profile). Closing the last lease closes the underlying SSH session.
 */
final class SshTunnels {

  private static final byte[] SALT = randomSalt();
  private static final Map<Key, Entry> SHARED = new HashMap<>();

  private SshTunnels() {}

  private record Key(SshConfig ssh, String targetHost, int targetPort, String secretHash) {}

  private static final class Entry {
    final SshTunnel tunnel;
    int leases;

    Entry(SshTunnel tunnel) {
      this.tunnel = tunnel;
      this.leases = 1;
    }
  }

  /** An active hold on an {@link SshTunnel}; releasing the last hold disconnects the SSH session. */
  static final class Lease implements AutoCloseable {

    private final Key key; // null for dedicated (unshared) test tunnels
    private final Entry entry;
    private final AtomicBoolean closed = new AtomicBoolean();

    private Lease(Key key, Entry entry) {
      this.key = key;
      this.entry = entry;
    }

    int localPort() throws ConnectionException {
      return entry.tunnel.localPort();
    }

    int socksPort() throws ConnectionException {
      return entry.tunnel.socksPort();
    }

    String lastRelayError() {
      return entry.tunnel.lastRelayError();
    }

    @Override
    public void close() {
      if (!closed.compareAndSet(false, true)) {
        return;
      }
      if (key == null) {
        entry.tunnel.close();
        return;
      }
      SshTunnel toClose = null;
      synchronized (SHARED) {
        entry.leases--;
        if (entry.leases == 0) {
          SHARED.remove(key, entry);
          toClose = entry.tunnel;
        }
      }
      if (toClose != null) {
        toClose.close();
      }
    }
  }

  /**
   * Acquires a shared lease for the tunnel, reusing an alive SSH session when one already exists
   * for the same configuration and target.
   */
  static Lease acquire(
      SshConfig ssh, char[] sshSecret, String targetHost, int targetPort, Duration timeout)
      throws ConnectionException {
    var key = new Key(ssh, targetHost, targetPort, secretDigest(sshSecret));
    synchronized (SHARED) {
      var existing = SHARED.get(key);
      if (existing != null) {
        if (existing.tunnel.alive()) {
          existing.leases++;
          return new Lease(key, existing);
        }
        SHARED.remove(key);
      }
    }
    // Open outside the lock so a slow SSH server never stalls unrelated connections.
    var opened = SshTunnel.open(ssh, sshSecret, targetHost, targetPort, timeout);
    Entry chosen;
    boolean redundant = false;
    synchronized (SHARED) {
      var raced = SHARED.get(key);
      if (raced != null && raced.tunnel.alive()) {
        raced.leases++;
        chosen = raced;
        redundant = true;
      } else {
        chosen = new Entry(opened);
        SHARED.put(key, chosen);
      }
    }
    if (redundant) {
      opened.close();
    }
    return new Lease(key, chosen);
  }

  /** Opens a dedicated, unshared tunnel (used by Test connection). */
  static Lease openDedicated(
      SshConfig ssh, char[] sshSecret, String targetHost, int targetPort, Duration timeout)
      throws ConnectionException {
    return new Lease(
        null, new Entry(SshTunnel.open(ssh, sshSecret, targetHost, targetPort, timeout)));
  }

  /** Number of currently open shared SSH tunnels (for tests). */
  static int activeSharedCount() {
    synchronized (SHARED) {
      return SHARED.size();
    }
  }

  private static String secretDigest(char[] secret) {
    byte[] bytes = PrivateKeys.utf8Bytes(secret);
    try {
      var sha = MessageDigest.getInstance("SHA-256");
      sha.update(SALT);
      sha.update(bytes);
      return HexFormat.of().formatHex(sha.digest());
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    } finally {
      Arrays.fill(bytes, (byte) 0);
    }
  }

  private static byte[] randomSalt() {
    byte[] salt = new byte[32];
    new SecureRandom().nextBytes(salt);
    return salt;
  }
}
