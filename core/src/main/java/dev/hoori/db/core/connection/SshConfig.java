package dev.hoori.db.core.connection;

import java.util.Objects;

/**
 * SSH tunnel settings for reaching a database server through an SSH bastion host. The SSH password
 * or private key passphrase is kept in the system keyring or session memory, never here.
 *
 * @param enabled whether traffic to the database goes through this SSH tunnel
 * @param host SSH server host name or IP address
 * @param port SSH server port (default {@value #DEFAULT_PORT})
 * @param user SSH user name
 * @param auth how HooriDB authenticates to the SSH server
 * @param keyFile absolute path to the SSH private key file when {@code auth} is {@link Auth#KEY}
 * @param hostKey how the SSH server's host key is checked
 * @param knownHostsFile optional absolute path to a {@code known_hosts} file, or empty for the
 *     user's default {@code ~/.ssh/known_hosts}
 */
public record SshConfig(
    boolean enabled,
    String host,
    int port,
    String user,
    Auth auth,
    String keyFile,
    HostKey hostKey,
    String knownHostsFile) {

  public static final int DEFAULT_PORT = 22;

  public static final SshConfig OFF =
      new SshConfig(false, "", DEFAULT_PORT, "", Auth.KEY, "", HostKey.VERIFY, "");

  /** How HooriDB authenticates to the SSH server. */
  public enum Auth {
    /** Private key file, with an optional passphrase. */
    KEY,
    /** Password authentication. */
    PASSWORD
  }

  /** Whether the SSH server's host key is checked against {@code known_hosts}. */
  public enum HostKey {
    /** Reject unknown or changed host keys. */
    VERIFY,
    /** Accept any host key without verification. */
    UNVERIFIED
  }

  public SshConfig {
    Objects.requireNonNull(host, "host");
    Objects.requireNonNull(user, "user");
    Objects.requireNonNull(auth, "auth");
    Objects.requireNonNull(keyFile, "keyFile");
    Objects.requireNonNull(hostKey, "hostKey");
    Objects.requireNonNull(knownHostsFile, "knownHostsFile");
  }

  public SshConfig withEnabled(boolean enabled) {
    return new SshConfig(enabled, host, port, user, auth, keyFile, hostKey, knownHostsFile);
  }

  public SshConfig withHost(String host) {
    return new SshConfig(enabled, host, port, user, auth, keyFile, hostKey, knownHostsFile);
  }

  public SshConfig withPort(int port) {
    return new SshConfig(enabled, host, port, user, auth, keyFile, hostKey, knownHostsFile);
  }

  public SshConfig withUser(String user) {
    return new SshConfig(enabled, host, port, user, auth, keyFile, hostKey, knownHostsFile);
  }

  public SshConfig withAuth(Auth auth) {
    return new SshConfig(enabled, host, port, user, auth, keyFile, hostKey, knownHostsFile);
  }

  public SshConfig withKeyFile(String keyFile) {
    return new SshConfig(enabled, host, port, user, auth, keyFile, hostKey, knownHostsFile);
  }

  public SshConfig withHostKey(HostKey hostKey) {
    return new SshConfig(enabled, host, port, user, auth, keyFile, hostKey, knownHostsFile);
  }

  public SshConfig withKnownHostsFile(String knownHostsFile) {
    return new SshConfig(enabled, host, port, user, auth, keyFile, hostKey, knownHostsFile);
  }
}
