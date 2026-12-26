package dev.hoori.db.core.connect;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import dev.hoori.db.core.TestServer;
import dev.hoori.db.core.connect.ConnectionException.Failure;
import dev.hoori.db.core.connection.ConnectionProfile;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.connection.SshConfig;
import dev.hoori.db.core.connection.SshConfig.Auth;
import dev.hoori.db.core.connection.SshConfig.HostKey;
import dev.hoori.db.core.connection.Tls;
import dev.hoori.db.core.connection.TlsConfig;
import dev.hoori.db.core.document.Document;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.ImageFromDockerfile;
import org.testcontainers.lifecycle.Startables;
import org.testcontainers.utility.MountableFile;

/**
 * End-to-end Docker integration tests for custom CA TLS, mutual TLS (client certificates in PEM,
 * encrypted PEM, combined PEM, and PKCS#12), SSH tunneling (key, encrypted key, password,
 * known_hosts verification, remote DNS), and combined SSH + verified TLS across PostgreSQL,
 * MariaDB, MySQL, and MongoDB.
 */
class SshTlsServerTest {

  private static final Duration TIMEOUT = Duration.ofSeconds(15);
  // MongoDB retries a rejected certificate until server selection times out.
  private static final Duration MONGO_REJECTION_TIMEOUT = Duration.ofSeconds(4);
  private static final String DB_USER = "hoori";
  private static final String MTLS_USER = "mtls";
  private static final String DB_PASS = "Db-Pass-7qX!3z";
  private static final String DB_NAME = "hoori";
  private static final String SSH_USER = "bastion";
  private static final String SSH_PASS = UUID.randomUUID().toString();
  private static final String SSH_KEY_PASS = "Ssh-Key-Pass-5kM!";
  private static final String TLS_KEY_PASS = "Tls-Key-Pass-6nP!";

  private static Path tempDir;
  private static Network network;
  private static GenericContainer<?> sshContainer;
  private static GenericContainer<?> postgres;
  private static GenericContainer<?> mariadb;
  private static GenericContainer<?> mysql;
  private static GenericContainer<?> mongo;

  private static Path caCert;
  private static Path otherCaCert;
  private static Path clientCert;
  private static Path clientKey;
  private static Path clientKeyEnc;
  private static Path clientCombined;
  private static Path clientP12;
  private static Path otherClientCert;
  private static Path otherClientKey;

  private static Path sshKey;
  private static Path sshKeyEnc;
  private static Path knownHosts;
  private static Path emptyKnownHosts;
  private static Path changedKnownHosts;

  @BeforeAll
  static void startEnvironment() throws Exception {
    assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker is not available");
    assumeOpenSslAndSshKeygen();
    tempDir = Files.createTempDirectory("hooridb-ssh-tls-test");
    generatePkiAndSshKeys(tempDir);

    network = Network.newNetwork();
    sshContainer = buildSshContainer(network);
    postgres = buildPostgresContainer(network);
    mariadb = buildMariaDbContainer(network);
    mysql = buildMySqlContainer(network);
    mongo = buildMongoContainer(network);

    Startables.deepStart(Stream.of(sshContainer, postgres, mariadb, mysql, mongo))
        .join();
    writeKnownHostsFiles();
  }

  @AfterAll
  static void stopEnvironment() {
    for (var container :
        new GenericContainer<?>[] {mongo, mysql, mariadb, postgres, sshContainer}) {
      if (container != null) {
        container.stop();
      }
    }
    if (network != null) {
      network.close();
    }
    deleteTree(tempDir);
  }

  static List<Provider> sqlProviders() {
    return List.of(Provider.POSTGRESQL, Provider.MARIADB, Provider.MYSQL);
  }

  // --- Direct TLS & mTLS tests ---

  @ParameterizedTest
  @MethodSource("sqlProviders")
  void directVerifiedTlsWithCustomCaAndWrongCaRejection(Provider provider) throws Exception {
    var base = directProfile(provider, DB_USER).withTls(Tls.VERIFIED);

    // Without custom CA, JVM truststore rejects our self-signed CA.
    var noCa = assertThrows(
        ConnectionException.class,
        () -> Connector.test(
            base, Credentials.of(DB_PASS.toCharArray()), TestServer.driver(provider), TIMEOUT));
    assertEquals(Failure.CERTIFICATE_REJECTED, noCa.failure(), noCa.getMessage());

    // With wrong CA, verification rejects.
    var wrongCa = assertThrows(
        ConnectionException.class,
        () -> Connector.test(
            base.withTlsConfig(new TlsConfig(otherCaCert.toString(), "", "")),
            Credentials.of(DB_PASS.toCharArray()),
            TestServer.driver(provider),
            TIMEOUT));
    assertEquals(Failure.CERTIFICATE_REJECTED, wrongCa.failure(), wrongCa.getMessage());

    // With matching custom CA, verified TLS succeeds.
    var server = Connector.test(
        base.withTlsConfig(new TlsConfig(caCert.toString(), "", "")),
        Credentials.of(DB_PASS.toCharArray()),
        TestServer.driver(provider),
        TIMEOUT);
    assertFalse(server.version().isEmpty());
  }

  @ParameterizedTest
  @MethodSource("sqlProviders")
  void directMutualTlsRequiresValidClientCertAndSupportsAllFormats(Provider provider)
      throws Exception {
    var driver = TestServer.driver(provider);
    var base = directProfile(provider, MTLS_USER).withTls(Tls.VERIFIED);

    // Without client cert, mTLS user is refused by the server.
    var missing = assertThrows(
        ConnectionException.class,
        () -> Connector.test(
            base.withTlsConfig(new TlsConfig(caCert.toString(), "", "")),
            Credentials.of(DB_PASS.toCharArray()),
            driver,
            TIMEOUT));
    assertTrue(
        missing.failure() == Failure.LOGIN_REFUSED
            || missing.failure() == Failure.CERTIFICATE_REJECTED,
        missing.getMessage());

    // Client cert signed by untrusted CA is refused.
    var untrusted = assertThrows(
        ConnectionException.class,
        () -> Connector.test(
            base.withTlsConfig(new TlsConfig(
                caCert.toString(), otherClientCert.toString(), otherClientKey.toString())),
            Credentials.of(DB_PASS.toCharArray()),
            driver,
            TIMEOUT));
    assertTrue(
        untrusted.failure() == Failure.LOGIN_REFUSED
            || untrusted.failure() == Failure.CERTIFICATE_REJECTED,
        untrusted.getMessage());

    // Unencrypted PEM cert + key
    assertSqlQueryWorks(
        base.withTlsConfig(
            new TlsConfig(caCert.toString(), clientCert.toString(), clientKey.toString())),
        Credentials.of(DB_PASS.toCharArray()));

    // Encrypted PEM PKCS#8 key with passphrase
    assertSqlQueryWorks(
        base.withTlsConfig(
            new TlsConfig(caCert.toString(), clientCert.toString(), clientKeyEnc.toString())),
        new Credentials(DB_PASS.toCharArray(), new char[0], TLS_KEY_PASS.toCharArray()));

    // Wrong key passphrase fails cleanly without leaking passphrase
    var badPass = "Wrong-Tls-Pass-77!".toCharArray();
    var wrongPass = assertThrows(
        ConnectionException.class,
        () -> Connector.test(
            base.withTlsConfig(
                new TlsConfig(caCert.toString(), clientCert.toString(), clientKeyEnc.toString())),
            new Credentials(DB_PASS.toCharArray(), new char[0], badPass),
            driver,
            TIMEOUT));
    assertEquals(Failure.TLS_CONFIG_INVALID, wrongPass.failure());
    assertFalse(wrongPass.getMessage().contains("Wrong-Tls-Pass-77!"));

    // PKCS#12 bundle with passphrase (no separate key file)
    assertSqlQueryWorks(
        base.withTlsConfig(new TlsConfig(caCert.toString(), clientP12.toString(), "")),
        new Credentials(DB_PASS.toCharArray(), new char[0], TLS_KEY_PASS.toCharArray()));

    // Combined PEM cert + key (no separate key file)
    assertSqlQueryWorks(
        base.withTlsConfig(new TlsConfig(caCert.toString(), clientCombined.toString(), "")),
        Credentials.of(DB_PASS.toCharArray()));

    // ENCRYPTED mode (no custom CA) with client cert still presents mTLS cert
    assertSqlQueryWorks(
        directProfile(provider, MTLS_USER)
            .withTls(Tls.ENCRYPTED)
            .withTlsConfig(new TlsConfig("", clientCert.toString(), clientKey.toString())),
        Credentials.of(DB_PASS.toCharArray()));
  }

  @Test
  void mongoDirectCustomCaAndMutualTls() throws Exception {
    var driver = TestServer.driver(Provider.MONGODB);
    var base = directProfile(Provider.MONGODB, DB_USER).withTls(Tls.VERIFIED);

    // Without client cert, MongoDB requires a client cert and rejects.
    var noClient = assertThrows(
        ConnectionException.class,
        () -> DocumentConnector.test(
            base.withTlsConfig(new TlsConfig(caCert.toString(), "", "")),
            Credentials.of(DB_PASS.toCharArray()),
            driver,
            MONGO_REJECTION_TIMEOUT));
    assertEquals(Failure.CERTIFICATE_REJECTED, noClient.failure(), noClient.getMessage());

    // Wrong CA rejects.
    var wrongCa = assertThrows(
        ConnectionException.class,
        () -> DocumentConnector.test(
            base.withTlsConfig(
                new TlsConfig(otherCaCert.toString(), clientCert.toString(), clientKey.toString())),
            Credentials.of(DB_PASS.toCharArray()),
            driver,
            MONGO_REJECTION_TIMEOUT));
    assertEquals(Failure.CERTIFICATE_REJECTED, wrongCa.failure(), wrongCa.getMessage());

    // Valid custom CA + PEM cert/key, encrypted PEM, and PKCS#12 all work.
    assertMongoWorks(
        base.withTlsConfig(
            new TlsConfig(caCert.toString(), clientCert.toString(), clientKey.toString())),
        Credentials.of(DB_PASS.toCharArray()));
    assertMongoWorks(
        base.withTlsConfig(
            new TlsConfig(caCert.toString(), clientCert.toString(), clientKeyEnc.toString())),
        new Credentials(DB_PASS.toCharArray(), new char[0], TLS_KEY_PASS.toCharArray()));
    assertMongoWorks(
        base.withTlsConfig(new TlsConfig(caCert.toString(), clientP12.toString(), "")),
        new Credentials(DB_PASS.toCharArray(), new char[0], TLS_KEY_PASS.toCharArray()));
    // ENCRYPTED mode with client cert works too.
    assertMongoWorks(
        directProfile(Provider.MONGODB, DB_USER)
            .withTls(Tls.ENCRYPTED)
            .withTlsConfig(new TlsConfig("", clientCert.toString(), clientKey.toString())),
        Credentials.of(DB_PASS.toCharArray()));
  }

  // --- SSH Tunnel + Remote DNS + Combined SSH & Verified TLS tests ---

  @ParameterizedTest
  @MethodSource("sqlProviders")
  void sshTunnelWithRemoteDnsAndVerifiedTlsOnSqlServers(Provider provider) throws Exception {
    var internalHost = internalHost(provider);
    var wrongAlias = wrongAlias(provider);
    var tls = new TlsConfig(caCert.toString(), clientCert.toString(), clientKey.toString());

    // 1. SSH Ed25519 key + known_hosts verified + remote internal DNS + Verified custom CA + mTLS
    var keyProfile = tunneledProfile(provider, MTLS_USER, internalHost)
        .withTls(Tls.VERIFIED)
        .withTlsConfig(tls)
        .withSsh(sshKeyConfig(sshKey, HostKey.VERIFY, knownHosts));
    assertSqlQueryWorks(keyProfile, Credentials.of(DB_PASS.toCharArray()));

    // 2. SSH encrypted Ed25519 key with passphrase
    var encKeyProfile = keyProfile.withSsh(sshKeyConfig(sshKeyEnc, HostKey.VERIFY, knownHosts));
    assertSqlQueryWorks(
        encKeyProfile,
        new Credentials(DB_PASS.toCharArray(), SSH_KEY_PASS.toCharArray(), new char[0]));

    // 3. SSH password authentication
    var pwProfile = keyProfile.withSsh(sshPasswordConfig(HostKey.VERIFY, knownHosts));
    assertSqlQueryWorks(
        pwProfile, new Credentials(DB_PASS.toCharArray(), SSH_PASS.toCharArray(), new char[0]));

    // 4. Hostname mismatch over SSH MUST be rejected under Tls.VERIFIED!
    var mismatchProfile = tunneledProfile(provider, MTLS_USER, wrongAlias)
        .withTls(Tls.VERIFIED)
        .withTlsConfig(tls)
        .withSsh(sshKeyConfig(sshKey, HostKey.VERIFY, knownHosts));
    var mismatch = assertThrows(
        ConnectionException.class,
        () -> Connector.test(
            mismatchProfile,
            Credentials.of(DB_PASS.toCharArray()),
            TestServer.driver(provider),
            TIMEOUT));
    assertEquals(Failure.CERTIFICATE_REJECTED, mismatch.failure(), mismatch.getMessage());
  }

  @Test
  void sshTunnelWithRemoteDnsAndVerifiedTlsOnMongoDb() throws Exception {
    var tls = new TlsConfig(caCert.toString(), clientCert.toString(), clientKey.toString());

    // 1. SSH key + known_hosts + remote DNS + Verified TLS + mTLS
    var keyProfile = tunneledProfile(Provider.MONGODB, DB_USER, "mongo-internal")
        .withTls(Tls.VERIFIED)
        .withTlsConfig(tls)
        .withSsh(sshKeyConfig(sshKey, HostKey.VERIFY, knownHosts));
    assertMongoWorks(keyProfile, Credentials.of(DB_PASS.toCharArray()));

    // 2. SSH password auth
    var pwProfile = keyProfile.withSsh(sshPasswordConfig(HostKey.VERIFY, knownHosts));
    assertMongoWorks(
        pwProfile, new Credentials(DB_PASS.toCharArray(), SSH_PASS.toCharArray(), new char[0]));

    // 3. Hostname mismatch over SSH MUST be rejected under Tls.VERIFIED!
    var mismatchProfile = tunneledProfile(Provider.MONGODB, DB_USER, "wrong-mongo-alias")
        .withTls(Tls.VERIFIED)
        .withTlsConfig(tls)
        .withSsh(sshKeyConfig(sshKey, HostKey.VERIFY, knownHosts));
    var mismatch = assertThrows(
        ConnectionException.class,
        () -> DocumentConnector.test(
            mismatchProfile,
            Credentials.of(DB_PASS.toCharArray()),
            TestServer.driver(Provider.MONGODB),
            MONGO_REJECTION_TIMEOUT));
    assertEquals(Failure.CERTIFICATE_REJECTED, mismatch.failure(), mismatch.getMessage());
  }

  @Test
  void verifiesUnknownAndChangedSshHostKeysUnlessExplicitlyDisabled() {
    var driver = TestServer.driver(Provider.POSTGRESQL);
    var base = tunneledProfile(Provider.POSTGRESQL, DB_USER, "pg-internal").withTls(Tls.ENCRYPTED);

    // Unknown host key under VERIFY -> SSH_HOST_KEY_REJECTED with SHA256 fingerprint
    var unknown = assertThrows(
        ConnectionException.class,
        () -> Connector.test(
            base.withSsh(sshKeyConfig(sshKey, HostKey.VERIFY, emptyKnownHosts)),
            Credentials.of(DB_PASS.toCharArray()),
            driver,
            TIMEOUT));
    assertEquals(Failure.SSH_HOST_KEY_REJECTED, unknown.failure(), unknown.getMessage());
    assertTrue(unknown.detail().contains("SHA256:"), unknown.detail());

    // Changed host key under VERIFY -> SSH_HOST_KEY_REJECTED mentioning changed
    var changed = assertThrows(
        ConnectionException.class,
        () -> Connector.test(
            base.withSsh(sshKeyConfig(sshKey, HostKey.VERIFY, changedKnownHosts)),
            Credentials.of(DB_PASS.toCharArray()),
            driver,
            TIMEOUT));
    assertEquals(Failure.SSH_HOST_KEY_REJECTED, changed.failure(), changed.getMessage());
    assertTrue(changed.detail().contains("changed"), changed.detail());

    // HostKey.UNVERIFIED succeeds even with empty known_hosts
    var unverified = base.withSsh(sshKeyConfig(sshKey, HostKey.UNVERIFIED, emptyKnownHosts));
    assertEquals(
        "PostgreSQL",
        assertDoesNotThrow(() ->
                Connector.test(unverified, Credentials.of(DB_PASS.toCharArray()), driver, TIMEOUT))
            .product());
  }

  @Test
  void sshLoginAndNetworkFailuresAreClassifiedAndSecretsWithheld() {
    var driver = TestServer.driver(Provider.POSTGRESQL);
    var base = tunneledProfile(Provider.POSTGRESQL, DB_USER, "pg-internal").withTls(Tls.ENCRYPTED);

    // Wrong SSH password -> SSH_AUTH_REFUSED and password never leaked
    var wrongPw = "Wrong-Ssh-Pw-123!".toCharArray();
    var authFail = assertThrows(
        ConnectionException.class,
        () -> Connector.test(
            base.withSsh(sshPasswordConfig(HostKey.VERIFY, knownHosts)),
            new Credentials(DB_PASS.toCharArray(), wrongPw, new char[0]),
            driver,
            TIMEOUT));
    assertEquals(Failure.SSH_AUTH_REFUSED, authFail.failure(), authFail.getMessage());
    assertFalse(authFail.getMessage().contains("Wrong-Ssh-Pw-123!"));

    // Wrong SSH key passphrase -> SSH_AUTH_REFUSED
    var badKeyPass = assertThrows(
        ConnectionException.class,
        () -> Connector.test(
            base.withSsh(sshKeyConfig(sshKeyEnc, HostKey.VERIFY, knownHosts)),
            new Credentials(DB_PASS.toCharArray(), "wrong-pass".toCharArray(), new char[0]),
            driver,
            TIMEOUT));
    assertEquals(Failure.SSH_AUTH_REFUSED, badKeyPass.failure(), badKeyPass.getMessage());

    // Unreachable SSH host/port -> SSH_UNREACHABLE
    var unreachable = assertThrows(
        ConnectionException.class,
        () -> Connector.test(
            base.withSsh(
                sshKeyConfig(sshKey, HostKey.UNVERIFIED, emptyKnownHosts).withPort(1)),
            Credentials.of(DB_PASS.toCharArray()),
            driver,
            Duration.ofSeconds(3)));
    assertTrue(
        unreachable.failure() == Failure.SSH_UNREACHABLE
            || unreachable.failure() == Failure.TIMED_OUT,
        unreachable.getMessage());
  }

  @Test
  void sharedSshTunnelMultiplexesConcurrentConnectionsAndClosesCleanly() throws Exception {
    var driver = TestServer.driver(Provider.POSTGRESQL);
    var profile = tunneledProfile(Provider.POSTGRESQL, DB_USER, "pg-internal")
        .withTls(Tls.VERIFIED)
        .withTlsConfig(new TlsConfig(caCert.toString(), "", ""))
        .withSsh(sshKeyConfig(sshKey, HostKey.VERIFY, knownHosts));

    int before = SshTunnels.activeSharedCount();
    var c1 = Connector.open(profile, Credentials.of(DB_PASS.toCharArray()), driver, TIMEOUT);
    var c2 =
        Connector.openForAgent(profile, Credentials.of(DB_PASS.toCharArray()), driver, TIMEOUT);
    try {
      assertEquals(before + 1, SshTunnels.activeSharedCount(), "both connections share one tunnel");
      var failure = assertThrows(
          ConnectionException.class,
          () -> Connector.open(profile, "refused".toCharArray(), driver, TIMEOUT));
      assertEquals(Failure.LOGIN_REFUSED, failure.failure());
      try (var s1 = c1.connection().createStatement();
          var r1 = s1.executeQuery("SELECT 1");
          var s2 = c2.connection().createStatement();
          var r2 = s2.executeQuery("SELECT 2")) {
        assertTrue(r1.next() && r1.getInt(1) == 1);
        assertTrue(r2.next() && r2.getInt(1) == 2);
      }
    } finally {
      Connector.close(c1.connection());
      assertEquals(
          before + 1, SshTunnels.activeSharedCount(), "tunnel stays open for second lease");
      assertTrue(Connector.abort(c2.connection()));
    }
    assertEquals(before, SshTunnels.activeSharedCount(), "tunnel closes when last lease closes");
  }

  // --- Assertions & helpers ---

  private static void assertSqlQueryWorks(ConnectionProfile profile, Credentials creds)
      throws Exception {
    var opened = Connector.open(profile, creds, TestServer.driver(profile.provider()), TIMEOUT);
    try (var st = opened.connection().createStatement();
        var rs = st.executeQuery("SELECT 42")) {
      assertTrue(rs.next());
      assertEquals(42, rs.getInt(1));
    } finally {
      Connector.close(opened.connection());
    }
  }

  private static void assertMongoWorks(ConnectionProfile profile, Credentials creds)
      throws Exception {
    var opened =
        DocumentConnector.open(profile, creds, TestServer.driver(Provider.MONGODB), TIMEOUT);
    try {
      var reply = opened.client().command("admin", Document.of("ping", 1));
      assertEquals(1, ((Number) reply.get("ok")).intValue());
    } finally {
      opened.client().close();
    }
  }

  private static ConnectionProfile directProfile(Provider provider, String user) {
    var container = containerOf(provider);
    return ConnectionProfile.of(provider)
        .withName(provider.displayName())
        .withHost(container.getHost())
        .withPort(container.getMappedPort(provider.defaultPort()))
        .withDatabase(DB_NAME)
        .withUser(user);
  }

  private static ConnectionProfile tunneledProfile(Provider provider, String user, String host) {
    return ConnectionProfile.of(provider)
        .withName(provider.displayName() + " via SSH")
        .withHost(host)
        .withPort(provider.defaultPort())
        .withDatabase(DB_NAME)
        .withUser(user);
  }

  private static SshConfig sshKeyConfig(Path keyFile, HostKey hostKey, Path knownHostsPath) {
    return new SshConfig(
        true,
        sshContainer.getHost(),
        sshContainer.getMappedPort(22),
        SSH_USER,
        Auth.KEY,
        keyFile.toString(),
        hostKey,
        knownHostsPath.toString());
  }

  private static SshConfig sshPasswordConfig(HostKey hostKey, Path knownHostsPath) {
    return new SshConfig(
        true,
        sshContainer.getHost(),
        sshContainer.getMappedPort(22),
        SSH_USER,
        Auth.PASSWORD,
        "",
        hostKey,
        knownHostsPath.toString());
  }

  private static GenericContainer<?> containerOf(Provider provider) {
    return switch (provider) {
      case POSTGRESQL -> postgres;
      case MARIADB -> mariadb;
      case MYSQL -> mysql;
      case MONGODB -> mongo;
      case SQLITE, H2 -> throw new IllegalArgumentException();
    };
  }

  private static String internalHost(Provider provider) {
    return switch (provider) {
      case POSTGRESQL -> "pg-internal";
      case MARIADB -> "mariadb-internal";
      case MYSQL -> "mysql-internal";
      case MONGODB -> "mongo-internal";
      case SQLITE, H2 -> throw new IllegalArgumentException();
    };
  }

  private static String wrongAlias(Provider provider) {
    return switch (provider) {
      case POSTGRESQL -> "wrong-pg-alias";
      case MARIADB -> "wrong-mariadb-alias";
      case MYSQL -> "wrong-mysql-alias";
      case MONGODB -> "wrong-mongo-alias";
      case SQLITE, H2 -> throw new IllegalArgumentException();
    };
  }

  // --- Container builders ---

  private static GenericContainer<?> buildSshContainer(Network net) throws IOException {
    var sshHostKey = tempDir.resolve("ssh_host_ed25519_key");
    var authorizedKeys = tempDir.resolve("authorized_keys");
    Files.writeString(
        authorizedKeys,
        Files.readString(tempDir.resolve("user_ed25519.pub"))
            + Files.readString(tempDir.resolve("user_ed25519_enc.pub")));
    var image = new ImageFromDockerfile()
        .withDockerfileFromBuilder(builder -> builder
            .from("alpine:3.21")
            .run("apk add --no-cache openssh-server")
            .run("adduser -D -s /bin/sh " + SSH_USER)
            .run("mkdir -p /home/" + SSH_USER + "/.ssh /etc/ssh && chmod 700 /home/" + SSH_USER
                + "/.ssh")
            .build());
    var sshdConfig = tempDir.resolve("sshd_config");
    Files.writeString(sshdConfig, """
        Port 22
        HostKey /etc/ssh/ssh_host_ed25519_key
        PasswordAuthentication yes
        KbdInteractiveAuthentication yes
        PubkeyAuthentication yes
        AllowTcpForwarding yes
        GatewayPorts no
        PermitRootLogin no
        AuthorizedKeysFile .ssh/authorized_keys
        LogLevel INFO
        """);
    return new GenericContainer<>(image)
        .withNetwork(net)
        .withNetworkAliases("bastion")
        .withExposedPorts(22)
        .withCopyFileToContainer(
            MountableFile.forHostPath(sshHostKey, 0600), "/etc/ssh/ssh_host_ed25519_key")
        .withCopyFileToContainer(
            MountableFile.forHostPath(authorizedKeys, 0644), "/tmp/authorized_keys")
        .withCopyFileToContainer(
            MountableFile.forHostPath(sshdConfig, 0644), "/etc/ssh/sshd_config")
        .withCommand(
            "sh",
            "-c",
            "echo '" + SSH_USER + ":" + SSH_PASS + "' | chpasswd"
                + " && cp /tmp/authorized_keys /home/" + SSH_USER + "/.ssh/authorized_keys"
                + " && chown -R " + SSH_USER + ":" + SSH_USER + " /home/" + SSH_USER + "/.ssh"
                + " && chmod 600 /home/" + SSH_USER + "/.ssh/authorized_keys"
                + " && chmod 600 /etc/ssh/ssh_host_ed25519_key"
                + " && exec /usr/sbin/sshd -D -e")
        .waitingFor(Wait.forListeningPort().withStartupTimeout(Duration.ofMinutes(2)));
  }

  private static GenericContainer<?> buildPostgresContainer(Network net) throws IOException {
    var initScript = tempDir.resolve("01-pg-mtls.sh");
    Files.writeString(
        initScript, """
        #!/bin/sh
        set -e
        psql -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$POSTGRES_DB" <<-SQL
          CREATE ROLE %s LOGIN PASSWORD '%s';
          GRANT ALL PRIVILEGES ON DATABASE %s TO %s;
        SQL
        {
          echo "hostssl all %s 0.0.0.0/0 scram-sha-256 clientcert=verify-ca"
          echo "hostssl all %s ::0/0 scram-sha-256 clientcert=verify-ca"
          cat "$PGDATA/pg_hba.conf"
        } > "$PGDATA/pg_hba.conf.new"
        mv "$PGDATA/pg_hba.conf.new" "$PGDATA/pg_hba.conf"
        """.formatted(MTLS_USER, DB_PASS, DB_NAME, MTLS_USER, MTLS_USER, MTLS_USER));
    return new GenericContainer<>("postgres:18")
        .withNetwork(net)
        .withNetworkAliases("pg-internal", "wrong-pg-alias")
        .withExposedPorts(5432)
        .withEnv("POSTGRES_USER", DB_USER)
        .withEnv("POSTGRES_PASSWORD", DB_PASS)
        .withEnv("POSTGRES_DB", DB_NAME)
        .withTmpFs(Map.of("/var/lib/postgresql", "rw"))
        .withCopyFileToContainer(MountableFile.forHostPath(caCert, 0644), "/tmp/certs/ca.crt")
        .withCopyFileToContainer(
            MountableFile.forHostPath(tempDir.resolve("pg-server.crt"), 0644),
            "/tmp/certs/server.crt")
        .withCopyFileToContainer(
            MountableFile.forHostPath(tempDir.resolve("pg-server.key"), 0644),
            "/tmp/certs/server.key")
        .withCopyFileToContainer(
            MountableFile.forHostPath(initScript, 0755), "/docker-entrypoint-initdb.d/01-mtls.sh")
        .withCreateContainerCmdModifier(cmd -> cmd.withEntrypoint(
            "sh",
            "-c",
            "cp /tmp/certs/ca.crt /tmp/certs/server.crt /tmp/certs/server.key /var/lib/postgresql/"
                + " && chown postgres:postgres /var/lib/postgresql/server.key"
                + " && chmod 600 /var/lib/postgresql/server.key"
                + " && exec docker-entrypoint.sh postgres"
                + " -c ssl=on"
                + " -c ssl_ca_file=/var/lib/postgresql/ca.crt"
                + " -c ssl_cert_file=/var/lib/postgresql/server.crt"
                + " -c ssl_key_file=/var/lib/postgresql/server.key"))
        .waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*", 2)
            .withStartupTimeout(Duration.ofMinutes(2)));
  }

  private static GenericContainer<?> buildMariaDbContainer(Network net) throws IOException {
    var initSql = tempDir.resolve("01-mariadb-mtls.sql");
    Files.writeString(initSql, """
        CREATE USER '%s'@'%%' IDENTIFIED BY '%s' REQUIRE X509;
        GRANT ALL PRIVILEGES ON `%s`.* TO '%s'@'%%';
        FLUSH PRIVILEGES;
        """.formatted(MTLS_USER, DB_PASS, DB_NAME, MTLS_USER));
    return new GenericContainer<>("mariadb:12")
        .withNetwork(net)
        .withNetworkAliases("mariadb-internal", "wrong-mariadb-alias")
        .withExposedPorts(3306)
        .withEnv("MARIADB_USER", DB_USER)
        .withEnv("MARIADB_PASSWORD", DB_PASS)
        .withEnv("MARIADB_DATABASE", DB_NAME)
        .withEnv("MARIADB_ROOT_PASSWORD", "root-" + DB_PASS)
        .withTmpFs(Map.of("/var/lib/mysql", "rw"))
        .withCopyFileToContainer(MountableFile.forHostPath(caCert, 0644), "/etc/db-ssl/ca.crt")
        .withCopyFileToContainer(
            MountableFile.forHostPath(tempDir.resolve("mariadb-server.crt"), 0644),
            "/etc/db-ssl/server.crt")
        .withCopyFileToContainer(
            MountableFile.forHostPath(tempDir.resolve("mariadb-server.key"), 0644),
            "/etc/db-ssl/server.key")
        .withCopyFileToContainer(
            MountableFile.forHostPath(initSql, 0644), "/docker-entrypoint-initdb.d/01-mtls.sql")
        .withCommand(
            "--ssl-ca=/etc/db-ssl/ca.crt",
            "--ssl-cert=/etc/db-ssl/server.crt",
            "--ssl-key=/etc/db-ssl/server.key")
        .waitingFor(
            Wait.forLogMessage(".*port: 3306\\b.*", 1).withStartupTimeout(Duration.ofMinutes(2)));
  }

  private static GenericContainer<?> buildMySqlContainer(Network net) throws IOException {
    var initSql = tempDir.resolve("01-mysql-mtls.sql");
    Files.writeString(initSql, """
        CREATE USER '%s'@'%%' IDENTIFIED BY '%s' REQUIRE X509;
        GRANT ALL PRIVILEGES ON `%s`.* TO '%s'@'%%';
        FLUSH PRIVILEGES;
        """.formatted(MTLS_USER, DB_PASS, DB_NAME, MTLS_USER));
    return new GenericContainer<>("mysql:9")
        .withNetwork(net)
        .withNetworkAliases("mysql-internal", "wrong-mysql-alias")
        .withExposedPorts(3306)
        .withEnv("MYSQL_USER", DB_USER)
        .withEnv("MYSQL_PASSWORD", DB_PASS)
        .withEnv("MYSQL_DATABASE", DB_NAME)
        .withEnv("MYSQL_ROOT_PASSWORD", "root-" + DB_PASS)
        .withTmpFs(Map.of("/var/lib/mysql", "rw"))
        .withCopyFileToContainer(MountableFile.forHostPath(caCert, 0644), "/etc/db-ssl/ca.crt")
        .withCopyFileToContainer(
            MountableFile.forHostPath(tempDir.resolve("mysql-server.crt"), 0644),
            "/etc/db-ssl/server.crt")
        .withCopyFileToContainer(
            MountableFile.forHostPath(tempDir.resolve("mysql-server.key"), 0644),
            "/etc/db-ssl/server.key")
        .withCopyFileToContainer(
            MountableFile.forHostPath(initSql, 0644), "/docker-entrypoint-initdb.d/01-mtls.sql")
        .withCommand(
            "--ssl-ca=/etc/db-ssl/ca.crt",
            "--ssl-cert=/etc/db-ssl/server.crt",
            "--ssl-key=/etc/db-ssl/server.key")
        .waitingFor(
            Wait.forLogMessage(".*port: 3306\\b.*", 1).withStartupTimeout(Duration.ofMinutes(2)));
  }

  private static GenericContainer<?> buildMongoContainer(Network net) {
    var image = System.getProperty("hooridb.test.mongodb.image", "mongo:8");
    return new GenericContainer<>(image)
        .withNetwork(net)
        .withNetworkAliases("mongo-internal", "wrong-mongo-alias")
        .withExposedPorts(27017)
        .withEnv("MONGO_INITDB_ROOT_USERNAME", DB_USER)
        .withEnv("MONGO_INITDB_ROOT_PASSWORD", DB_PASS)
        .withCopyFileToContainer(MountableFile.forHostPath(caCert, 0644), "/etc/db-ssl/ca.crt")
        .withCopyFileToContainer(
            MountableFile.forHostPath(tempDir.resolve("mongo-server.pem"), 0644),
            "/etc/db-ssl/server.pem")
        .withCommand(
            "--tlsMode",
            "requireTLS",
            "--tlsCertificateKeyFile",
            "/etc/db-ssl/server.pem",
            "--tlsCAFile",
            "/etc/db-ssl/ca.crt")
        .waitingFor(Wait.forLogMessage(".*Waiting for connections.*", 2)
            .withStartupTimeout(Duration.ofMinutes(2)));
  }

  // --- Runtime PKI and SSH key generation (never committed to git) ---

  private static void generatePkiAndSshKeys(Path dir) throws Exception {
    caCert = dir.resolve("ca.crt");
    var caKey = dir.resolve("ca.key");
    otherCaCert = dir.resolve("other-ca.crt");
    var otherCaKey = dir.resolve("other-ca.key");

    exec(
        "openssl",
        "req",
        "-x509",
        "-newkey",
        "rsa:2048",
        "-nodes",
        "-keyout",
        caKey.toString(),
        "-out",
        caCert.toString(),
        "-days",
        "2",
        "-subj",
        "/CN=HooriTestCA");
    exec(
        "openssl",
        "req",
        "-x509",
        "-newkey",
        "rsa:2048",
        "-nodes",
        "-keyout",
        otherCaKey.toString(),
        "-out",
        otherCaCert.toString(),
        "-days",
        "2",
        "-subj",
        "/CN=HooriOtherCA");

    signServerCert(dir, "pg-server", "DNS:pg-internal,DNS:localhost,IP:127.0.0.1", caCert, caKey);
    signServerCert(
        dir, "mariadb-server", "DNS:mariadb-internal,DNS:localhost,IP:127.0.0.1", caCert, caKey);
    signServerCert(
        dir, "mysql-server", "DNS:mysql-internal,DNS:localhost,IP:127.0.0.1", caCert, caKey);
    signServerCert(
        dir, "mongo-server", "DNS:mongo-internal,DNS:localhost,IP:127.0.0.1", caCert, caKey);
    Files.writeString(
        dir.resolve("mongo-server.pem"),
        Files.readString(dir.resolve("mongo-server.crt"))
            + "\n"
            + Files.readString(dir.resolve("mongo-server.key")));

    // Client cert signed by trusted CA + encrypted PKCS#8 + combined PEM + PKCS#12
    clientCert = dir.resolve("client.crt");
    clientKey = dir.resolve("client.key");
    clientKeyEnc = dir.resolve("client-enc.key");
    clientCombined = dir.resolve("client-combined.pem");
    clientP12 = dir.resolve("client.p12");
    signClientCert(dir, "client", "/CN=" + MTLS_USER, caCert, caKey);
    exec(
        "openssl",
        "pkcs8",
        "-topk8",
        "-in",
        clientKey.toString(),
        "-out",
        clientKeyEnc.toString(),
        "-v2",
        "aes-256-cbc",
        "-v2prf",
        "hmacWithSHA256",
        "-passout",
        "pass:" + TLS_KEY_PASS);
    Files.writeString(
        clientCombined, Files.readString(clientCert) + "\n" + Files.readString(clientKey));
    exec(
        "openssl",
        "pkcs12",
        "-export",
        "-inkey",
        clientKey.toString(),
        "-in",
        clientCert.toString(),
        "-out",
        clientP12.toString(),
        "-passout",
        "pass:" + TLS_KEY_PASS);

    // Client cert signed by untrusted CA
    otherClientCert = dir.resolve("other-client.crt");
    otherClientKey = dir.resolve("other-client.key");
    signClientCert(dir, "other-client", "/CN=" + MTLS_USER, otherCaCert, otherCaKey);

    // SSH host key, alternate host key (for changed-key test), and user Ed25519 keys
    exec(
        "ssh-keygen",
        "-q",
        "-t",
        "ed25519",
        "-N",
        "",
        "-f",
        dir.resolve("ssh_host_ed25519_key").toString());
    exec(
        "ssh-keygen",
        "-q",
        "-t",
        "ed25519",
        "-N",
        "",
        "-f",
        dir.resolve("ssh_other_host_ed25519_key").toString());
    sshKey = dir.resolve("user_ed25519");
    sshKeyEnc = dir.resolve("user_ed25519_enc");
    exec("ssh-keygen", "-q", "-t", "ed25519", "-N", "", "-f", sshKey.toString());
    exec("ssh-keygen", "-q", "-t", "ed25519", "-N", SSH_KEY_PASS, "-f", sshKeyEnc.toString());
  }

  private static void signServerCert(Path dir, String name, String san, Path ca, Path caKey)
      throws Exception {
    var key = dir.resolve(name + ".key");
    var csr = dir.resolve(name + ".csr");
    var crt = dir.resolve(name + ".crt");
    var ext = dir.resolve(name + ".ext");
    Files.writeString(
        ext,
        "basicConstraints=CA:FALSE\nkeyUsage=digitalSignature,keyEncipherment\n"
            + "extendedKeyUsage=serverAuth\nsubjectAltName=" + san + "\n");
    exec(
        "openssl",
        "req",
        "-newkey",
        "rsa:2048",
        "-nodes",
        "-keyout",
        key.toString(),
        "-out",
        csr.toString(),
        "-subj",
        "/CN=" + name);
    exec(
        "openssl",
        "x509",
        "-req",
        "-in",
        csr.toString(),
        "-CA",
        ca.toString(),
        "-CAkey",
        caKey.toString(),
        "-CAcreateserial",
        "-out",
        crt.toString(),
        "-days",
        "2",
        "-extfile",
        ext.toString());
  }

  private static void signClientCert(Path dir, String name, String subj, Path ca, Path caKey)
      throws Exception {
    var key = dir.resolve(name + ".key");
    var csr = dir.resolve(name + ".csr");
    var crt = dir.resolve(name + ".crt");
    var ext = dir.resolve(name + ".ext");
    Files.writeString(
        ext, "basicConstraints=CA:FALSE\nkeyUsage=digitalSignature\nextendedKeyUsage=clientAuth\n");
    exec(
        "openssl",
        "req",
        "-newkey",
        "rsa:2048",
        "-nodes",
        "-keyout",
        key.toString(),
        "-out",
        csr.toString(),
        "-subj",
        subj);
    exec(
        "openssl",
        "x509",
        "-req",
        "-in",
        csr.toString(),
        "-CA",
        ca.toString(),
        "-CAkey",
        caKey.toString(),
        "-CAcreateserial",
        "-out",
        crt.toString(),
        "-days",
        "2",
        "-extfile",
        ext.toString());
  }

  private static void writeKnownHostsFiles() throws IOException {
    var hostEntry = "[" + sshContainer.getHost() + "]:" + sshContainer.getMappedPort(22);
    var hostPub = Files.readString(tempDir.resolve("ssh_host_ed25519_key.pub")).strip();
    var otherPub =
        Files.readString(tempDir.resolve("ssh_other_host_ed25519_key.pub")).strip();
    knownHosts = tempDir.resolve("known_hosts");
    emptyKnownHosts = tempDir.resolve("empty_known_hosts");
    changedKnownHosts = tempDir.resolve("changed_known_hosts");
    Files.writeString(knownHosts, hostEntry + " " + hostPub + "\n");
    Files.writeString(emptyKnownHosts, "");
    Files.writeString(changedKnownHosts, hostEntry + " " + otherPub + "\n");
  }

  private static void assumeOpenSslAndSshKeygen() {
    for (var tool : List.of("openssl", "ssh-keygen")) {
      try {
        var cmd =
            tool.equals("openssl") ? new String[] {tool, "version"} : new String[] {tool, "-?"};
        var p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        p.waitFor();
      } catch (IOException | InterruptedException _) {
        assumeTrue(false, tool + " is required");
      }
    }
  }

  private static void exec(String... cmd) throws Exception {
    var process = new ProcessBuilder(cmd).redirectErrorStream(true).start();
    var out = new String(process.getInputStream().readAllBytes());
    assertEquals(0, process.waitFor(), String.join(" ", cmd) + " failed: " + out);
  }

  private static void deleteTree(Path root) {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
        try {
          Files.deleteIfExists(p);
        } catch (IOException _) {
          // Best-effort temp cleanup.
        }
      });
    } catch (IOException _) {
      // Best-effort temp cleanup.
    }
  }
}
