package dev.hoori.db.core.connect;

import dev.hoori.db.core.AppFolders;
import dev.hoori.db.core.PrivateFiles;
import dev.hoori.db.core.connect.ConnectionException.Failure;
import dev.hoori.db.core.connection.Tls;
import dev.hoori.db.core.connection.TlsConfig;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import javax.net.ssl.KeyManager;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

/**
 * Loads custom CA certificates and client TLS credentials (PEM or PKCS#12) into in-memory Java
 * trust/key stores, builds {@link SSLContext} instances, and materializes ephemeral owner-only
 * PKCS#12 files for JDBC drivers that accept keystore URLs.
 */
public final class TlsMaterial {

  private static final String PKCS12 = "PKCS12";
  private static final String X509 = "X.509";
  private static final String CLIENT_CERT = "client certificate";
  private static final SecureRandom RANDOM = new SecureRandom();

  private final List<X509Certificate> caCerts;
  private final PrivateKey clientKey;
  private final List<X509Certificate> clientChain;

  private TlsMaterial(
      List<X509Certificate> caCerts, PrivateKey clientKey, List<X509Certificate> clientChain) {
    this.caCerts = caCerts;
    this.clientKey = clientKey;
    this.clientChain = clientChain;
  }

  /** Loads whatever certificate material applies to the TLS level; empty when none is configured. */
  public static TlsMaterial load(Tls tls, TlsConfig config, char[] passphrase)
      throws ConnectionException {
    if (tls == Tls.OFF || config.isEmpty()) {
      return new TlsMaterial(List.of(), null, List.of());
    }
    List<X509Certificate> ca = tls == Tls.VERIFIED && config.hasCaCert()
        ? readCertificates(config.caCert(), "CA certificate")
        : List.of();
    if (!config.hasClientCert()) {
      return new TlsMaterial(ca, null, List.of());
    }
    try {
      var client = readClient(config, passphrase);
      return new TlsMaterial(ca, client.key(), client.chain());
    } catch (IllegalArgumentException e) {
      throw new ConnectionException(
          Failure.TLS_CONFIG_INVALID, "Invalid client private key encoding.", e);
    }
  }

  public boolean hasCustomCa() {
    return !caCerts.isEmpty();
  }

  public boolean hasClientCredentials() {
    return clientKey != null && !clientChain.isEmpty();
  }

  public boolean isEmpty() {
    return !hasCustomCa() && !hasClientCredentials();
  }

  /** Builds an {@link SSLContext} honoring {@code tls} and the loaded certificates. */
  public SSLContext sslContext(Tls tls) throws ConnectionException {
    try {
      var context = SSLContext.getInstance("TLS");
      context.init(keyManagers().orElse(null), trustManagers(tls).orElse(null), null);
      return context;
    } catch (GeneralSecurityException | IOException e) {
      throw new ConnectionException(
          Failure.TLS_CONFIG_INVALID, "Could not initialize TLS context: " + e.getMessage(), e);
    }
  }

  /**
   * Writes ephemeral owner-only PKCS#12 truststore and/or keystore files for JDBC drivers that read
   * stores from disk. Always close immediately after {@code Driver.connect()} returns.
   */
  public TempStores tempStores(X509Certificate pinnedServerCert) throws ConnectionException {
    var trustCerts = pinnedServerCert != null ? List.of(pinnedServerCert) : caCerts;
    boolean needTrust = !trustCerts.isEmpty();
    boolean needKey = hasClientCredentials();
    if (!needTrust && !needKey) {
      return TempStores.NONE;
    }
    char[] storePassword = randomPassword();
    Path directory = null;
    Path trustFile = null;
    Path keyFile = null;
    try {
      var data = Files.createDirectories(AppFolders.find().data());
      directory = Files.createTempDirectory(data, ".tls-");
      if (needTrust) {
        trustFile = directory.resolve("trust.p12");
        writeStore(trustStore(trustCerts), storePassword, trustFile);
      }
      if (needKey) {
        keyFile = directory.resolve("client.p12");
        writeStore(keyStore(clientKey, clientChain, storePassword), storePassword, keyFile);
      }
      return new TempStores(directory, trustFile, keyFile, storePassword);
    } catch (GeneralSecurityException | IOException e) {
      Arrays.fill(storePassword, '\0');
      deleteQuietly(trustFile);
      deleteQuietly(keyFile);
      deleteQuietly(directory);
      throw new ConnectionException(
          Failure.TLS_CONFIG_INVALID, "Could not prepare TLS keystores: " + e.getMessage(), e);
    }
  }

  /** Ephemeral PKCS#12 truststore/keystore files deleted on {@link #close()}. */
  public static final class TempStores implements AutoCloseable {

    static final TempStores NONE = new TempStores(null, null, null, new char[0]);

    private final Path directory;
    private final Path trustFile;
    private final Path keyFile;
    private final char[] password;

    private TempStores(Path directory, Path trustFile, Path keyFile, char[] password) {
      this.directory = directory;
      this.trustFile = trustFile;
      this.keyFile = keyFile;
      this.password = password;
    }

    public Path trustFile() {
      return trustFile;
    }

    public Path keyFile() {
      return keyFile;
    }

    /** Password protecting the temporary stores; valid until {@link #close()}. */
    public String password() {
      return new String(password);
    }

    @Override
    public void close() {
      Arrays.fill(password, '\0');
      deleteQuietly(trustFile);
      deleteQuietly(keyFile);
      deleteQuietly(directory);
    }
  }

  private Optional<TrustManager[]> trustManagers(Tls tls)
      throws GeneralSecurityException, IOException {
    if (tls == Tls.ENCRYPTED) {
      return Optional.of(trustingAll());
    }
    if (!hasCustomCa()) {
      return Optional.empty(); // JVM default trust store
    }
    var factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
    factory.init(trustStore(caCerts));
    return Optional.of(factory.getTrustManagers());
  }

  private Optional<KeyManager[]> keyManagers() throws GeneralSecurityException, IOException {
    if (!hasClientCredentials()) {
      return Optional.empty();
    }
    char[] ephemeral = randomPassword();
    try {
      var store = keyStore(clientKey, clientChain, ephemeral);
      var factory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
      factory.init(store, ephemeral);
      return Optional.of(factory.getKeyManagers());
    } finally {
      Arrays.fill(ephemeral, '\0');
    }
  }

  private static TrustManager[] trustingAll() {
    return new TrustManager[] {
      new X509TrustManager() {
        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) { // NOSONAR
          // HooriDB acts as a TLS client.
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) { // NOSONAR
          // Encrypted mode skips server certificate verification by user choice.
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
          return new X509Certificate[0];
        }
      }
    };
  }

  private record ClientPair(PrivateKey key, List<X509Certificate> chain) {}

  private static ClientPair readClient(TlsConfig config, char[] passphrase)
      throws ConnectionException {
    if (config.hasClientKey()) {
      var chain = readCertificates(config.clientCert(), CLIENT_CERT);
      var keyBytes = readBytes(config.clientKey(), "client private key");
      try {
        return new ClientPair(PrivateKeys.parse(keyBytes, passphrase), chain);
      } catch (GeneralSecurityException e) {
        throw new ConnectionException(Failure.TLS_CONFIG_INVALID, e.getMessage(), e);
      } finally {
        Arrays.fill(keyBytes, (byte) 0);
      }
    }
    byte[] bytes = readBytes(config.clientCert(), CLIENT_CERT);
    try {
      return readBundledClient(bytes, passphrase);
    } finally {
      Arrays.fill(bytes, (byte) 0);
    }
  }

  // Single file without a separate key: either a PKCS#12 (.p12/.pfx) bundle or a combined PEM file.
  private static ClientPair readBundledClient(byte[] bytes, char[] passphrase)
      throws ConnectionException {
    if (PrivateKeys.hasPemKey(bytes)) {
      var chain = parseCertificates(bytes, CLIENT_CERT);
      try {
        return new ClientPair(PrivateKeys.parse(bytes, passphrase), chain);
      } catch (GeneralSecurityException e) {
        throw new ConnectionException(Failure.TLS_CONFIG_INVALID, e.getMessage(), e);
      }
    }
    return readPkcs12(bytes, passphrase);
  }

  private static ClientPair readPkcs12(byte[] bytes, char[] passphrase) throws ConnectionException {
    try {
      var store = KeyStore.getInstance(PKCS12);
      store.load(new ByteArrayInputStream(bytes), passphrase);
      var aliases = store.aliases();
      while (aliases.hasMoreElements()) {
        var alias = aliases.nextElement();
        if (store.isKeyEntry(alias)) {
          var key = store.getKey(alias, passphrase);
          var rawChain = store.getCertificateChain(alias);
          if (key instanceof PrivateKey privateKey && rawChain != null && rawChain.length > 0) {
            return new ClientPair(privateKey, toX509(rawChain));
          }
        }
      }
      throw new ConnectionException(
          Failure.TLS_CONFIG_INVALID,
          "The client certificate file contains no private key. Select a client private key file or"
              + " a PKCS#12 bundle.",
          null);
    } catch (ConnectionException e) {
      throw e;
    } catch (GeneralSecurityException | IOException e) {
      var message = passphrase.length == 0
          ? "Could not open the client certificate bundle. Select a separate private key file or"
              + " enter the PKCS#12 passphrase."
          : "Could not open the client certificate bundle. Check the file format and passphrase.";
      throw new ConnectionException(Failure.TLS_CONFIG_INVALID, message, e);
    }
  }

  private static List<X509Certificate> toX509(Certificate[] certs) throws ConnectionException {
    var list = new ArrayList<X509Certificate>(certs.length);
    for (var cert : certs) {
      if (cert instanceof X509Certificate x509) {
        list.add(x509);
      }
    }
    if (list.isEmpty()) {
      throw new ConnectionException(
          Failure.TLS_CONFIG_INVALID, "The PKCS#12 bundle contains no X.509 certificate.", null);
    }
    return list;
  }

  private static List<X509Certificate> readCertificates(String path, String kind)
      throws ConnectionException {
    return parseCertificates(readBytes(path, kind), kind);
  }

  private static final String PEM_CERT_BEGIN = "-----" + "BEGIN CERTIFICATE-----";
  private static final String PEM_CERT_END = "-----" + "END CERTIFICATE-----";

  private static List<X509Certificate> parseCertificates(byte[] bytes, String kind)
      throws ConnectionException {
    try {
      var factory = CertificateFactory.getInstance(X509);
      var pemBlocks = extractPemCertificates(bytes);
      var result = new ArrayList<X509Certificate>();
      if (!pemBlocks.isEmpty()) {
        for (var block : pemBlocks) {
          if (factory.generateCertificate(new ByteArrayInputStream(block))
              instanceof X509Certificate x509) {
            result.add(x509);
          }
        }
      } else {
        for (var cert : factory.generateCertificates(new ByteArrayInputStream(bytes))) {
          if (cert instanceof X509Certificate x509) {
            result.add(x509);
          }
        }
      }
      if (result.isEmpty()) {
        throw new ConnectionException(
            Failure.TLS_CONFIG_INVALID,
            "No X.509 certificate found in the " + kind + " file.",
            null);
      }
      return result;
    } catch (ConnectionException e) {
      throw e;
    } catch (GeneralSecurityException e) {
      throw new ConnectionException(
          Failure.TLS_CONFIG_INVALID, "Could not read the " + kind + ": " + e.getMessage(), e);
    }
  }

  private static List<byte[]> extractPemCertificates(byte[] bytes) {
    var text = new String(bytes, StandardCharsets.ISO_8859_1);
    var blocks = new ArrayList<byte[]>();
    int start = text.indexOf(PEM_CERT_BEGIN);
    while (start >= 0) {
      int end = text.indexOf(PEM_CERT_END, start + PEM_CERT_BEGIN.length());
      if (end < 0) {
        break;
      }
      int blockEnd = end + PEM_CERT_END.length();
      blocks.add(text.substring(start, blockEnd).getBytes(StandardCharsets.ISO_8859_1));
      start = text.indexOf(PEM_CERT_BEGIN, blockEnd);
    }
    return blocks;
  }

  private static byte[] readBytes(String path, String kind) throws ConnectionException {
    try {
      return Files.readAllBytes(Path.of(path));
    } catch (IOException e) {
      throw new ConnectionException(
          Failure.TLS_CONFIG_INVALID, "Could not read the " + kind + " file: " + e.getMessage(), e);
    }
  }

  private static KeyStore trustStore(List<X509Certificate> certs)
      throws GeneralSecurityException, IOException {
    var store = KeyStore.getInstance(PKCS12);
    store.load(null, null);
    for (int i = 0; i < certs.size(); i++) {
      store.setCertificateEntry("ca-" + i, certs.get(i));
    }
    return store;
  }

  private static KeyStore keyStore(PrivateKey key, List<X509Certificate> chain, char[] password)
      throws GeneralSecurityException, IOException {
    var store = KeyStore.getInstance(PKCS12);
    store.load(null, null);
    store.setKeyEntry("client", key, password, chain.toArray(Certificate[]::new));
    return store;
  }

  private static void writeStore(KeyStore store, char[] password, Path file)
      throws GeneralSecurityException, IOException {
    var out = new ByteArrayOutputStream();
    store.store(out, password);
    PrivateFiles.write(file, ByteBuffer.wrap(out.toByteArray()));
  }

  private static char[] randomPassword() {
    byte[] bytes = new byte[24];
    RANDOM.nextBytes(bytes);
    return HexFormat.of().formatHex(bytes).toCharArray();
  }

  private static void deleteQuietly(Path file) {
    if (file != null) {
      try {
        Files.deleteIfExists(file);
      } catch (IOException _) {
        // Best-effort cleanup of ephemeral temp store.
      }
    }
  }
}
