package dev.hoori.db.core.connect;

import com.jcraft.jsch.HostKey;
import com.jcraft.jsch.HostKeyRepository;
import com.jcraft.jsch.JSch;
import com.jcraft.jsch.JSchChangedHostKeyException;
import com.jcraft.jsch.JSchException;
import com.jcraft.jsch.JSchHostKeyException;
import com.jcraft.jsch.Session;
import com.jcraft.jsch.UIKeyboardInteractive;
import com.jcraft.jsch.UserInfo;
import dev.hoori.db.core.connect.ConnectionException.Failure;
import dev.hoori.db.core.connection.SshConfig;
import java.io.IOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.Locale;

/**
 * One open SSH session forwarding traffic to a single database host and port, either as a direct
 * loopback TCP port forward ({@link #localPort()}) or as a target-restricted loopback SOCKS5 relay
 * ({@link #socksPort()}).
 */
final class SshTunnel implements AutoCloseable {

  private static final int KEEPALIVE_INTERVAL_MS = 30_000;
  private static final int KEEPALIVE_MAX = 3;

  private final Session session;
  private final String targetHost;
  private final int targetPort;
  private int localPort = -1;
  private Socks5Relay socksRelay;

  private SshTunnel(Session session, String targetHost, int targetPort) {
    this.session = session;
    this.targetHost = stripBrackets(targetHost);
    this.targetPort = targetPort;
  }

  /** Opens an SSH session and validates host key and authentication within {@code timeout}. */
  static SshTunnel open(
      SshConfig ssh, char[] sshSecret, String targetHost, int targetPort, Duration timeout)
      throws ConnectionException {
    var jsch = new JSch();
    var hostCheck = configureHostKeyChecking(jsch, ssh);
    configureIdentity(jsch, ssh, sshSecret);
    var session = openSession(jsch, ssh, sshSecret, hostCheck, timeout);
    return new SshTunnel(session, targetHost, targetPort);
  }

  boolean alive() {
    return session.isConnected();
  }

  /** Lazily binds a loopback TCP port forward {@code 127.0.0.1:<port> -> targetHost:targetPort}. */
  synchronized int localPort() throws ConnectionException {
    if (localPort > 0) {
      return localPort;
    }
    try {
      localPort = session.setPortForwardingL("127.0.0.1", 0, targetHost, targetPort);
      return localPort;
    } catch (JSchException e) {
      throw new ConnectionException(
          Failure.SSH_TUNNEL_FAILED,
          "Could not start SSH port forwarding to " + targetHost + ":" + targetPort + ": "
              + e.getMessage(),
          e);
    }
  }

  /** Lazily starts a target-restricted loopback SOCKS5 relay over this SSH session. */
  synchronized int socksPort() throws ConnectionException {
    if (socksRelay != null) {
      return socksRelay.port();
    }
    try {
      socksRelay = new Socks5Relay(session, targetHost, targetPort);
      return socksRelay.port();
    } catch (IOException e) {
      throw new ConnectionException(
          Failure.SSH_TUNNEL_FAILED,
          "Could not start local SOCKS5 relay for SSH tunnel: " + e.getMessage(),
          e);
    }
  }

  /** Most recent SOCKS5 channel error observed, or null. */
  synchronized String lastRelayError() {
    return socksRelay == null ? null : socksRelay.lastError();
  }

  @Override
  public synchronized void close() {
    if (socksRelay != null) {
      socksRelay.close();
      socksRelay = null;
    }
    if (localPort > 0) {
      try {
        session.delPortForwardingL("127.0.0.1", localPort);
      } catch (JSchException _) {
        // Session may already be disconnected.
      }
      localPort = -1;
    }
    if (session.isConnected()) {
      session.disconnect();
    }
  }

  private static HostKeyCheck configureHostKeyChecking(JSch jsch, SshConfig ssh)
      throws ConnectionException {
    if (ssh.hostKey() != SshConfig.HostKey.VERIFY) {
      return null;
    }
    var knownHosts = ssh.knownHostsFile().isEmpty()
        ? Path.of(System.getProperty("user.home"), ".ssh", "known_hosts")
        : Path.of(ssh.knownHostsFile());
    if (Files.isRegularFile(knownHosts)) {
      try {
        jsch.setKnownHosts(knownHosts.toString());
      } catch (JSchException e) {
        throw new ConnectionException(
            Failure.SSH_HOST_KEY_REJECTED,
            "Could not read SSH known_hosts file: " + e.getMessage(),
            e);
      }
    } else if (!ssh.knownHostsFile().isEmpty()) {
      throw new ConnectionException(
          Failure.SSH_HOST_KEY_REJECTED,
          "SSH known_hosts file does not exist: " + knownHosts,
          null);
    }
    var check = new HostKeyCheck(jsch.getHostKeyRepository());
    jsch.setHostKeyRepository(check);
    return check;
  }

  private static void configureIdentity(JSch jsch, SshConfig ssh, char[] sshSecret)
      throws ConnectionException {
    if (ssh.auth() != SshConfig.Auth.KEY) {
      return;
    }
    byte[] keyBytes;
    try {
      keyBytes = Files.readAllBytes(Path.of(ssh.keyFile()));
    } catch (IOException e) {
      throw new ConnectionException(
          Failure.SSH_AUTH_REFUSED, "Could not read SSH private key file: " + e.getMessage(), e);
    }
    byte[] passphrase = sshSecret.length > 0 ? PrivateKeys.utf8Bytes(sshSecret) : null;
    try {
      jsch.addIdentity(ssh.keyFile(), keyBytes, null, passphrase);
    } catch (JSchException _) {
      var message = sshSecret.length == 0
          ? "Could not load SSH private key. If the key is encrypted, enter its passphrase."
          : "Could not load SSH private key. Check the key file and passphrase.";
      throw new ConnectionException(Failure.SSH_AUTH_REFUSED, message, null);
    } finally {
      Arrays.fill(keyBytes, (byte) 0);
      if (passphrase != null) {
        Arrays.fill(passphrase, (byte) 0);
      }
    }
  }

  private static Session openSession(
      JSch jsch, SshConfig ssh, char[] sshSecret, HostKeyCheck hostCheck, Duration timeout)
      throws ConnectionException {
    int timeoutMs = Math.clamp(timeout.toMillis(), 1_000, Integer.MAX_VALUE);
    Session session = null;
    byte[] passwordBytes = ssh.auth() == SshConfig.Auth.PASSWORD && sshSecret.length > 0
        ? PrivateKeys.utf8Bytes(sshSecret)
        : null;
    try {
      session = jsch.getSession(ssh.user(), stripBrackets(ssh.host()), ssh.port());
      session.setDaemonThread(true);
      session.setConfig(
          "StrictHostKeyChecking", ssh.hostKey() == SshConfig.HostKey.VERIFY ? "yes" : "no");
      session.setConfig(
          "PreferredAuthentications",
          ssh.auth() == SshConfig.Auth.KEY ? "publickey" : "password,keyboard-interactive");
      session.setConfig("MaxAuthTries", "2");
      if (ssh.auth() == SshConfig.Auth.PASSWORD) {
        if (passwordBytes != null) {
          session.setPassword(passwordBytes);
        }
        session.setUserInfo(new PasswordUserInfo(sshSecret));
      }
      session.setTimeout(timeoutMs);
      session.connect(timeoutMs);
      session.setUserInfo(null);
      session.setTimeout(0);
      session.setServerAliveInterval(KEEPALIVE_INTERVAL_MS);
      session.setServerAliveCountMax(KEEPALIVE_MAX);
      var opened = session;
      session = null;
      return opened;
    } catch (JSchException e) {
      throw classify(ssh, sshSecret, hostCheck, e);
    } finally {
      if (passwordBytes != null) {
        Arrays.fill(passwordBytes, (byte) 0);
      }
      if (session != null && session.isConnected()) {
        session.disconnect();
      }
    }
  }

  private static ConnectionException classify(
      SshConfig ssh, char[] sshSecret, HostKeyCheck hostCheck, JSchException e) {
    if (e instanceof JSchHostKeyException || hostCheck != null && hostCheck.rejected()) {
      return hostKeyFailure(ssh, hostCheck, e);
    }
    var cause = rootCause(e);
    if (cause instanceof SocketTimeoutException) {
      return new ConnectionException(Failure.TIMED_OUT, safeDetail(e, sshSecret), e);
    }
    if (cause instanceof UnknownHostException
        || cause instanceof ConnectException
        || cause instanceof NoRouteToHostException
        || cause instanceof SocketException) {
      return new ConnectionException(Failure.SSH_UNREACHABLE, safeDetail(e, sshSecret), e);
    }
    var msg = e.getMessage() == null ? "" : e.getMessage().toLowerCase(Locale.ROOT);
    if (msg.contains("auth fail")
        || msg.contains("auth cancel")
        || msg.contains("authentication failure")
        || msg.contains("userauth")
        || msg.contains("invalid privatekey")) {
      return new ConnectionException(Failure.SSH_AUTH_REFUSED, safeDetail(e, sshSecret), e);
    }
    if (msg.contains("timeout")) {
      return new ConnectionException(Failure.TIMED_OUT, safeDetail(e, sshSecret), e);
    }
    return new ConnectionException(Failure.SSH_UNREACHABLE, safeDetail(e, sshSecret), e);
  }

  private static ConnectionException hostKeyFailure(
      SshConfig ssh, HostKeyCheck hostCheck, JSchException e) {
    boolean changed = e instanceof JSchChangedHostKeyException
        || hostCheck != null && hostCheck.lastStatus == HostKeyRepository.CHANGED;
    var endpoint = ssh.host() + ":" + ssh.port();
    var fingerprint = hostCheck == null ? "" : hostCheck.summary();
    var detail = changed
        ? "SSH host key for " + endpoint + " has changed" + fingerprint
            + ". This may indicate a man-in-the-middle attack."
        : "Unknown SSH host key for " + endpoint + fingerprint
            + ". Add it to known_hosts or switch SSH host key verification.";
    return new ConnectionException(Failure.SSH_HOST_KEY_REJECTED, detail, e);
  }

  private static String safeDetail(Throwable e, char[] sshSecret) {
    var message = e.getMessage() == null ? e.getClass().getName() : e.getMessage();
    return Credentials.contains(message, sshSecret) ? ConnectionException.WITHHELD : message;
  }

  private static Throwable rootCause(Throwable e) {
    var current = e;
    int depth = 0;
    while (current.getCause() != null && depth++ < 32) {
      current = current.getCause();
    }
    return current;
  }

  private static String stripBrackets(String host) {
    return host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
  }

  /** Wraps JSch's KnownHosts repository to capture key type and SHA-256 fingerprint on rejection. */
  private static final class HostKeyCheck implements HostKeyRepository {

    private final HostKeyRepository delegate;
    private int lastStatus = HostKeyRepository.OK;
    private byte[] lastKey;

    HostKeyCheck(HostKeyRepository delegate) {
      this.delegate = delegate;
    }

    @Override
    public int check(String host, byte[] key) {
      int status = delegate.check(host, key);
      lastStatus = status;
      lastKey = key == null ? null : key.clone();
      return status;
    }

    boolean rejected() {
      return lastStatus == HostKeyRepository.NOT_INCLUDED
          || lastStatus == HostKeyRepository.CHANGED;
    }

    String summary() {
      if (lastKey == null) {
        return "";
      }
      var type = keyAlgorithm(lastKey);
      var digest = sha256Fingerprint(lastKey);
      return type.isEmpty() ? " (SHA256:" + digest + ")" : " (" + type + " SHA256:" + digest + ")";
    }

    private static String keyAlgorithm(byte[] blob) {
      if (blob.length < 4) {
        return "";
      }
      int len = ((blob[0] & 0xff) << 24)
          | ((blob[1] & 0xff) << 16)
          | ((blob[2] & 0xff) << 8)
          | (blob[3] & 0xff);
      if (len <= 0 || len > blob.length - 4) {
        return "";
      }
      return new String(blob, 4, len, java.nio.charset.StandardCharsets.US_ASCII);
    }

    private static String sha256Fingerprint(byte[] blob) {
      try {
        byte[] hash = MessageDigest.getInstance("SHA-256").digest(blob);
        return Base64.getEncoder().withoutPadding().encodeToString(hash);
      } catch (NoSuchAlgorithmException e) {
        throw new IllegalStateException(e);
      }
    }

    @Override
    public void add(HostKey hostkey, UserInfo ui) {
      delegate.add(hostkey, ui);
    }

    @Override
    public void remove(String host, String type) {
      delegate.remove(host, type);
    }

    @Override
    public void remove(String host, String type, byte[] key) {
      delegate.remove(host, type, key);
    }

    @Override
    public String getKnownHostsRepositoryID() {
      return delegate.getKnownHostsRepositoryID();
    }

    @Override
    public HostKey[] getHostKey() {
      return delegate.getHostKey();
    }

    @Override
    public HostKey[] getHostKey(String host, String type) {
      return delegate.getHostKey(host, type);
    }
  }

  /** Supplies the SSH password for keyboard-interactive PAM servers without blocking on prompts. */
  private static final class PasswordUserInfo implements UserInfo, UIKeyboardInteractive {

    private final char[] password;
    private boolean promptedPassword;
    private boolean promptedInteractive;

    PasswordUserInfo(char[] password) {
      this.password = password;
    }

    @Override
    public String getPassphrase() {
      return null;
    }

    @Override
    public String getPassword() {
      return new String(password);
    }

    @Override
    public boolean promptPassword(String message) {
      if (promptedPassword) {
        return false;
      }
      promptedPassword = true;
      return true;
    }

    @Override
    public boolean promptPassphrase(String message) {
      return false;
    }

    @Override
    public boolean promptYesNo(String message) {
      return false;
    }

    @Override
    public void showMessage(String message) {
      // Non-interactive desktop connection flow ignores SSH banner popups.
    }

    @Override
    public String[] promptKeyboardInteractive(
        String destination, String name, String instruction, String[] prompt, boolean[] echo) {
      if (!promptedInteractive && prompt.length == 1 && !echo[0]) {
        promptedInteractive = true;
        return new String[] {new String(password)};
      }
      return new String[0];
    }
  }
}
