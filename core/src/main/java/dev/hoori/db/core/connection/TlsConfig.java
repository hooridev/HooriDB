package dev.hoori.db.core.connection;

import java.util.Objects;

/**
 * Optional TLS certificate files for a connection: a custom CA certificate bundle to verify the
 * server against, and a client certificate (with optional separate private key) for mutual TLS.
 * Any key passphrase is kept in the system keyring or session memory, never here.
 *
 * @param caCert absolute path to a PEM/DER CA certificate file, or empty to use the JVM trust store
 * @param clientCert absolute path to a PEM client certificate chain or PKCS#12 file, or empty
 * @param clientKey absolute path to a PEM/DER client private key file, or empty when unused or
 *     bundled in {@code clientCert}
 */
public record TlsConfig(String caCert, String clientCert, String clientKey) {

  public static final TlsConfig NONE = new TlsConfig("", "", "");

  public TlsConfig {
    Objects.requireNonNull(caCert, "caCert");
    Objects.requireNonNull(clientCert, "clientCert");
    Objects.requireNonNull(clientKey, "clientKey");
  }

  public boolean isEmpty() {
    return caCert.isEmpty() && clientCert.isEmpty() && clientKey.isEmpty();
  }

  public boolean hasCaCert() {
    return !caCert.isEmpty();
  }

  public boolean hasClientCert() {
    return !clientCert.isEmpty();
  }

  public boolean hasClientKey() {
    return !clientKey.isEmpty();
  }

  public TlsConfig withCaCert(String caCert) {
    return new TlsConfig(caCert, clientCert, clientKey);
  }

  public TlsConfig withClientCert(String clientCert) {
    return new TlsConfig(caCert, clientCert, clientKey);
  }

  public TlsConfig withClientKey(String clientKey) {
    return new TlsConfig(caCert, clientCert, clientKey);
  }
}
