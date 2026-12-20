package dev.hoori.db.core.connect;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import dev.hoori.db.core.AppFolders;
import dev.hoori.db.core.connect.ConnectionException.Failure;
import dev.hoori.db.core.connection.Tls;
import dev.hoori.db.core.connection.TlsConfig;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Unit tests for parsing PEM/DER/PKCS#12 certificates and private keys in {@link TlsMaterial}. */
class TlsMaterialTest {

  private static final char[] PASS = "key-secret-42!".toCharArray();

  @TempDir
  Path dir;

  @Test
  void emptyConfigProducesEmptyMaterial() throws Exception {
    var material = TlsMaterial.load(Tls.VERIFIED, TlsConfig.NONE, new char[0]);
    assertTrue(material.isEmpty());
    assertFalse(material.hasCustomCa());
    assertFalse(material.hasClientCredentials());
    assertNotNull(material.sslContext(Tls.VERIFIED));
  }

  @Test
  void loadsCaBundleAndUnencryptedRsaKeys() throws Exception {
    assumeOpenSsl();
    var ca = dir.resolve("ca.pem");
    var cert = dir.resolve("client.crt");
    var key = dir.resolve("client.key");
    var caBundle = dir.resolve("ca-bundle.pem");
    var pkcs1 = dir.resolve("rsa-pkcs1.key");
    var der = dir.resolve("rsa.pk8");
    generateRsa(ca, dir.resolve("ca.key"));
    generateRsa(cert, key);
    Files.writeString(caBundle, Files.readString(ca) + "\n" + Files.readString(cert));
    openssl("rsa", "-in", key.toString(), "-traditional", "-out", pkcs1.toString());
    openssl(
        "pkcs8",
        "-topk8",
        "-nocrypt",
        "-outform",
        "DER",
        "-in",
        key.toString(),
        "-out",
        der.toString());
    for (var file : new Path[] {key, pkcs1, der}) {
      assertLoaded(
          new TlsConfig(caBundle.toString(), cert.toString(), file.toString()), new char[0]);
    }
  }

  @Test
  void loadsEcAndEd25519Keys() throws Exception {
    assumeOpenSsl();
    var ecSec1 = dir.resolve("ec-sec1.key");
    var edKey = dir.resolve("ed25519.key");
    openssl("ecparam", "-name", "prime256v1", "-genkey", "-noout", "-out", ecSec1.toString());
    openssl("genpkey", "-algorithm", "Ed25519", "-out", edKey.toString());
    for (var key : new Path[] {ecSec1, edKey}) {
      var cert = certificateFor(key);
      assertLoaded(new TlsConfig(cert.toString(), cert.toString(), key.toString()), new char[0]);
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"rsa", "ec"})
  void importsTraditionalEncryptedPemKeys(String algorithm) throws Exception {
    assumeOpenSsl();
    var key = dir.resolve("plain.key");
    var encrypted = dir.resolve("encrypted.key");
    var combined = dir.resolve("combined.pem");
    if (algorithm.equals("rsa")) {
      openssl("genrsa", "-out", key.toString(), "2048");
    } else {
      openssl("ecparam", "-name", "prime256v1", "-genkey", "-noout", "-out", key.toString());
    }
    var cert = certificateFor(key);
    openssl(
        "pkey",
        "-in",
        key.toString(),
        "-traditional",
        "-aes256",
        "-passout",
        "pass:" + new String(PASS),
        "-out",
        encrypted.toString());
    var config = new TlsConfig(cert.toString(), cert.toString(), encrypted.toString());
    assertLoaded(config, PASS);
    Files.writeString(combined, Files.readString(cert) + "\n" + Files.readString(encrypted));
    assertLoaded(new TlsConfig(cert.toString(), combined.toString(), ""), PASS);
    var error = assertThrows(
        ConnectionException.class,
        () -> TlsMaterial.load(Tls.VERIFIED, config, "wrong".toCharArray()));
    assertEquals(Failure.TLS_CONFIG_INVALID, error.failure());
    assertTrue(error.detail().contains("passphrase"), error.detail());
  }

  @Test
  void loadsEncryptedPkcs8CombinedPemAndPkcs12AndRejectsBadPassphrases() throws Exception {
    assumeOpenSsl();
    var rsaCert = dir.resolve("rsa.crt");
    var rsaPkcs8 = dir.resolve("rsa-pkcs8.key");
    var rsaPkcs8Enc = dir.resolve("rsa-pkcs8-enc.key");
    var rsaCombined = dir.resolve("rsa-combined.pem");
    var rsaP12 = dir.resolve("rsa.p12");
    generateRsa(rsaCert, rsaPkcs8);
    openssl(
        "pkcs8",
        "-topk8",
        "-in",
        rsaPkcs8.toString(),
        "-out",
        rsaPkcs8Enc.toString(),
        "-v2",
        "aes-256-cbc",
        "-v2prf",
        "hmacWithSHA256",
        "-passout",
        "pass:" + new String(PASS));
    Files.writeString(rsaCombined, Files.readString(rsaCert) + "\n" + Files.readString(rsaPkcs8));
    openssl(
        "pkcs12",
        "-export",
        "-inkey",
        rsaPkcs8.toString(),
        "-in",
        rsaCert.toString(),
        "-out",
        rsaP12.toString(),
        "-passout",
        "pass:" + new String(PASS));
    assertLoaded(
        new TlsConfig(rsaCert.toString(), rsaCert.toString(), rsaPkcs8Enc.toString()), PASS);
    assertLoaded(new TlsConfig(rsaCert.toString(), rsaCombined.toString(), ""), new char[0]);
    assertLoaded(new TlsConfig(rsaCert.toString(), rsaP12.toString(), ""), PASS);

    var wrongPkcs8 = assertThrows(
        ConnectionException.class,
        () -> TlsMaterial.load(
            Tls.VERIFIED,
            new TlsConfig("", rsaCert.toString(), rsaPkcs8Enc.toString()),
            "wrong".toCharArray()));
    assertEquals(Failure.TLS_CONFIG_INVALID, wrongPkcs8.failure());
    var missingPass = assertThrows(
        ConnectionException.class,
        () -> TlsMaterial.load(
            Tls.VERIFIED,
            new TlsConfig("", rsaCert.toString(), rsaPkcs8Enc.toString()),
            new char[0]));
    assertEquals(Failure.TLS_CONFIG_INVALID, missingPass.failure());
    assertTrue(missingPass.detail().toLowerCase().contains("passphrase"), missingPass.detail());
    var wrongP12 = assertThrows(
        ConnectionException.class,
        () -> TlsMaterial.load(
            Tls.VERIFIED, new TlsConfig("", rsaP12.toString(), ""), "wrong".toCharArray()));
    assertEquals(Failure.TLS_CONFIG_INVALID, wrongP12.failure());
  }

  @Test
  void missingCertificateIsAConfigurationError() {
    var missingFile = assertThrows(
        ConnectionException.class,
        () -> TlsMaterial.load(
            Tls.VERIFIED, new TlsConfig(dir.resolve("nope.pem").toString(), "", ""), new char[0]));
    assertEquals(Failure.TLS_CONFIG_INVALID, missingFile.failure());
  }

  @Test
  void invalidPemKeyReportsAConfigurationError() throws IOException {
    var file = dir.resolve("broken.pem");
    var label = "PRIVATE KEY";
    Files.writeString(file, "-----BEGIN " + label + "-----\n!\n-----END " + label + "-----\n");
    var config = new TlsConfig("", file.toString(), "");
    var error = assertThrows(
        ConnectionException.class, () -> TlsMaterial.load(Tls.VERIFIED, config, new char[0]));
    assertEquals(Failure.TLS_CONFIG_INVALID, error.failure());
  }

  @Test
  void tempStoresAreOwnerOnlyAndDeletedOnClose() throws Exception {
    assumeOpenSsl();
    var cert = dir.resolve("c.pem");
    var key = dir.resolve("k.pem");
    generateRsa(cert, key);
    var material = TlsMaterial.load(
        Tls.VERIFIED, new TlsConfig(cert.toString(), cert.toString(), key.toString()), new char[0]);
    Path trustFile;
    Path keyFile;
    try (var stores = material.tempStores(null)) {
      trustFile = stores.trustFile();
      keyFile = stores.keyFile();
      assertEquals(AppFolders.find().data(), trustFile.getParent().getParent());
      assertEquals(trustFile.getParent(), keyFile.getParent());
      assertTrue(Files.isRegularFile(trustFile));
      assertTrue(Files.isRegularFile(keyFile));
      if (trustFile.getFileSystem().supportedFileAttributeViews().contains("posix")) {
        assertEquals(
            PosixFilePermissions.fromString("rwx------"),
            Files.getPosixFilePermissions(trustFile.getParent()));
        assertEquals(
            PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(trustFile));
        assertEquals(
            PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(keyFile));
      }
    }
    assertFalse(Files.exists(trustFile));
    assertFalse(Files.exists(keyFile));
    assertFalse(Files.exists(trustFile.getParent()));
  }

  private static void generateRsa(Path cert, Path key) throws Exception {
    openssl(
        "req",
        "-x509",
        "-newkey",
        "rsa:2048",
        "-nodes",
        "-keyout",
        key.toString(),
        "-out",
        cert.toString(),
        "-days",
        "1",
        "-subj",
        "/CN=" + cert.getFileName());
  }

  private Path certificateFor(Path key) throws Exception {
    var cert = dir.resolve(key.getFileName() + ".crt");
    openssl(
        "req",
        "-x509",
        "-new",
        "-key",
        key.toString(),
        "-out",
        cert.toString(),
        "-days",
        "1",
        "-subj",
        "/CN=client");
    return cert;
  }

  private static void assertLoaded(TlsConfig config, char[] pass) throws Exception {
    var material = TlsMaterial.load(Tls.VERIFIED, config, pass);
    assertTrue(material.hasCustomCa());
    assertTrue(material.hasClientCredentials());
    assertNotNull(material.sslContext(Tls.VERIFIED));
  }

  private static void assumeOpenSsl() {
    try {
      var process =
          new ProcessBuilder("openssl", "version").redirectErrorStream(true).start();
      assumeTrue(process.waitFor() == 0, "openssl is required");
    } catch (IOException | InterruptedException _) {
      assumeTrue(false, "openssl is required");
    }
  }

  private static void openssl(String... args) throws Exception {
    var cmd = new String[args.length + 1];
    cmd[0] = "openssl";
    System.arraycopy(args, 0, cmd, 1, args.length);
    var process = new ProcessBuilder(cmd).redirectErrorStream(true).start();
    var output = new String(process.getInputStream().readAllBytes());
    assertEquals(0, process.waitFor(), "openssl failed: " + output);
  }
}
