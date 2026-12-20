package dev.hoori.db.core.connect;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import dev.hoori.db.core.connect.ConnectionException.Failure;
import dev.hoori.db.core.connection.Tls;
import dev.hoori.db.core.connection.TlsConfig;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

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
  void loadsCaBundleAndClientKeysInAllSupportedFormats() throws Exception {
    assumeOpenSsl();
    var ca1 = dir.resolve("ca1.pem");
    var ca2 = dir.resolve("ca2.pem");
    var caBundle = dir.resolve("ca-bundle.pem");
    var rsaPkcs8 = dir.resolve("rsa-pkcs8.key");
    var rsaPkcs8Enc = dir.resolve("rsa-pkcs8-enc.key");
    var rsaPkcs1 = dir.resolve("rsa-pkcs1.key");
    var rsaPkcs1Enc = dir.resolve("rsa-pkcs1-enc.key");
    var rsaDer = dir.resolve("rsa.pk8");
    var rsaCert = dir.resolve("rsa.crt");
    var rsaCombined = dir.resolve("rsa-combined.pem");
    var rsaP12 = dir.resolve("rsa.p12");
    var ecSec1 = dir.resolve("ec-sec1.key");
    var ecCert = dir.resolve("ec.crt");
    var edKey = dir.resolve("ed25519.key");
    var edCert = dir.resolve("ed25519.crt");

    openssl(
        "req",
        "-x509",
        "-newkey",
        "rsa:2048",
        "-nodes",
        "-keyout",
        dir.resolve("ca1.key").toString(),
        "-out",
        ca1.toString(),
        "-days",
        "1",
        "-subj",
        "/CN=TestCA1");
    openssl(
        "req",
        "-x509",
        "-newkey",
        "rsa:2048",
        "-nodes",
        "-keyout",
        dir.resolve("ca2.key").toString(),
        "-out",
        ca2.toString(),
        "-days",
        "1",
        "-subj",
        "/CN=TestCA2");
    Files.writeString(caBundle, Files.readString(ca1) + "\n" + Files.readString(ca2));

    // RSA PKCS#8 + cert + converted formats
    openssl(
        "req",
        "-x509",
        "-newkey",
        "rsa:2048",
        "-nodes",
        "-keyout",
        rsaPkcs8.toString(),
        "-out",
        rsaCert.toString(),
        "-days",
        "1",
        "-subj",
        "/CN=client-rsa");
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
    openssl("rsa", "-in", rsaPkcs8.toString(), "-traditional", "-out", rsaPkcs1.toString());
    openssl(
        "rsa",
        "-in",
        rsaPkcs8.toString(),
        "-traditional",
        "-aes256",
        "-passout",
        "pass:" + new String(PASS),
        "-out",
        rsaPkcs1Enc.toString());
    openssl(
        "pkcs8",
        "-topk8",
        "-nocrypt",
        "-outform",
        "DER",
        "-in",
        rsaPkcs8.toString(),
        "-out",
        rsaDer.toString());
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

    // EC SEC1 + cert
    openssl("ecparam", "-name", "prime256v1", "-genkey", "-noout", "-out", ecSec1.toString());
    openssl(
        "req",
        "-x509",
        "-new",
        "-key",
        ecSec1.toString(),
        "-out",
        ecCert.toString(),
        "-days",
        "1",
        "-subj",
        "/CN=client-ec");

    // Ed25519 PKCS#8 + cert
    openssl("genpkey", "-algorithm", "Ed25519", "-out", edKey.toString());
    openssl(
        "req",
        "-x509",
        "-new",
        "-key",
        edKey.toString(),
        "-out",
        edCert.toString(),
        "-days",
        "1",
        "-subj",
        "/CN=client-ed");

    // Unencrypted PKCS#8, PKCS#1, DER, SEC1 EC, Ed25519
    assertLoaded(
        new TlsConfig(caBundle.toString(), rsaCert.toString(), rsaPkcs8.toString()), new char[0]);
    assertLoaded(
        new TlsConfig(caBundle.toString(), rsaCert.toString(), rsaPkcs1.toString()), new char[0]);
    assertLoaded(
        new TlsConfig(caBundle.toString(), rsaCert.toString(), rsaDer.toString()), new char[0]);
    assertLoaded(
        new TlsConfig(caBundle.toString(), ecCert.toString(), ecSec1.toString()), new char[0]);
    assertLoaded(
        new TlsConfig(caBundle.toString(), edCert.toString(), edKey.toString()), new char[0]);

    // Encrypted PKCS#8, legacy encrypted PKCS#1, combined PEM, PKCS#12
    assertLoaded(
        new TlsConfig(caBundle.toString(), rsaCert.toString(), rsaPkcs8Enc.toString()), PASS);
    assertLoaded(
        new TlsConfig(caBundle.toString(), rsaCert.toString(), rsaPkcs1Enc.toString()), PASS);
    assertLoaded(new TlsConfig(caBundle.toString(), rsaCombined.toString(), ""), new char[0]);
    assertLoaded(new TlsConfig(caBundle.toString(), rsaP12.toString(), ""), PASS);

    // Wrong or missing passphrase fails cleanly as TLS_CONFIG_INVALID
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

    // Missing file fails cleanly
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
        "/CN=temp-test");
    var material = TlsMaterial.load(
        Tls.VERIFIED, new TlsConfig(cert.toString(), cert.toString(), key.toString()), new char[0]);
    Path trustFile;
    Path keyFile;
    try (var stores = material.tempStores(null)) {
      trustFile = stores.trustFile();
      keyFile = stores.keyFile();
      assertTrue(Files.isRegularFile(trustFile));
      assertTrue(Files.isRegularFile(keyFile));
      if (trustFile.getFileSystem().supportedFileAttributeViews().contains("posix")) {
        assertEquals(
            PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(trustFile));
        assertEquals(
            PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(keyFile));
      }
    }
    assertFalse(Files.exists(trustFile));
    assertFalse(Files.exists(keyFile));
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
