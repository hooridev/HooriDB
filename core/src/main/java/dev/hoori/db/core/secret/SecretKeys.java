package dev.hoori.db.core.secret;

import dev.hoori.db.core.connection.ConnectionProfile;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * Deterministic keyring keys derived from a connection profile's id so each connection can keep
 * its database password, optional SSH password or key passphrase, and optional TLS key passphrase
 * in the same {@link SecretStore}.
 */
public final class SecretKeys {

  private SecretKeys() {}

  /** Keyring key for the database password (the profile's own id for compatibility). */
  public static UUID databasePassword(UUID profileId) {
    return profileId;
  }

  /** A key passphrase must never be reused as a password or sent to a different bastion. */
  public static UUID sshSecret(ConnectionProfile profile) {
    var ssh = profile.ssh();
    var identity = String.join(
        "\0",
        "hooridb:ssh",
        profile.id().toString(),
        ssh.auth().name(),
        ssh.host(),
        Integer.toString(ssh.port()),
        ssh.user());
    return UUID.nameUUIDFromBytes(identity.getBytes(StandardCharsets.UTF_8));
  }

  /** Keyring key for the TLS client private key or PKCS#12 passphrase. */
  public static UUID tlsPassphrase(UUID profileId) {
    return UUID.nameUUIDFromBytes(("hooridb:tls:" + profileId).getBytes(StandardCharsets.UTF_8));
  }
}
