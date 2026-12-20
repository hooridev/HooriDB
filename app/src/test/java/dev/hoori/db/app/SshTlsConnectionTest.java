package dev.hoori.db.app;

import static dev.hoori.db.app.CatalogRig.menu;
import static dev.hoori.db.app.TreeText.line;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rethinkj.ui.App;
import com.rethinkj.ui.Script;
import dev.hoori.db.core.connect.ConnectionException.Failure;
import dev.hoori.db.core.connection.ConnectionProfile;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.connection.SshConfig;
import dev.hoori.db.core.connection.Tls;
import dev.hoori.db.core.connection.TlsConfig;
import dev.hoori.db.core.connection.Workspace;
import dev.hoori.db.core.connection.WorkspaceStore;
import dev.hoori.db.core.driver.DriverStore;
import dev.hoori.db.core.secret.Keyring;
import dev.hoori.db.core.secret.SecretKeys;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** UI, keyring, probe, and catalog connect flows for custom TLS certificates and SSH tunnels. */
class SshTlsConnectionTest {

  private static final String DB_SECRET = "Db-Ui-Secret-1!";
  private static final String SSH_SECRET = "Ssh-Ui-Secret-2@";
  private static final String TLS_SECRET = "Tls-Ui-Secret-3#";

  private static final String START = """
      size 1200 760
      frame
      await
      frame
      await
      frame
      advance 1
      frame
      """;

  private static final String SETTLE = """
      await
      frame
      advance 1
      frame
      """;

  private static final String SSH_TAB = """
      press role=tab label="SSH"
      frame
      advance 1
      frame
      """;

  private static final String SECURITY_TAB = ConnectionsTest.SECURITY_TAB;

  @TempDir
  Path dir;

  final FakeSecrets secrets = new FakeSecrets();
  final FakeDrivers.FakeServer tester = new FakeDrivers.FakeServer();
  final FakeServers servers = new FakeServers();
  FakeDrivers repository;
  final List<App<State>> apps = new ArrayList<>();

  @BeforeEach
  void setUp() throws Exception {
    repository = new FakeDrivers(Files.createDirectories(dir.resolve("repository"))).publish(true);
    new DriverStore(drivers(), repository)
        .download(FakeDrivers.DRIVER, FakeDrivers.VERSION, DriverStore.Progress.NONE);
  }

  @AfterEach
  void tearDown() throws Exception {
    for (var app : apps) {
      app.await(Duration.ofSeconds(10));
      if (app.state().drivers != null) {
        app.state().drivers.close();
      }
    }
  }

  private Path drivers() {
    return dir.resolve("drivers");
  }

  private App<State> app() {
    var app = HooriDb.app(
        dir.resolve("config"),
        () -> new Keyring.Available(secrets),
        repository.drivers(drivers()),
        tester,
        servers);
    apps.add(app);
    return app;
  }

  private void run(App<State> app, String script) throws IOException {
    Script.run(script, app, dir.resolve("out"));
  }

  private String tree(String snap) throws IOException {
    return Files.readString(dir.resolve("out").resolve(snap + ".tree.txt"));
  }

  private List<ConnectionProfile> stored() throws IOException {
    return new WorkspaceStore(dir.resolve("config")).load().connections();
  }

  @Test
  void tlsCertificatesAndSshTunnelSaveDuplicateAndDeleteAllSecrets() throws IOException {
    var caFile = dir.resolve("ca.pem").toString().replace("\\", "/");
    var clientCert = dir.resolve("client.pem").toString().replace("\\", "/");
    var clientKey = dir.resolve("client.key").toString().replace("\\", "/");
    var sshKey = dir.resolve("id_ed25519").toString().replace("\\", "/");
    var knownHosts = dir.resolve("known_hosts").toString().replace("\\", "/");
    var app = app();

    run(
        app,
        START
            + """
        press role=button label="New connection"
        frame
        advance 1
        frame
        await
        frame
        press #name
        type "prod-bastion"
        press #host
        type "pg.internal"
        press #database
        type "shop"
        press #user
        type "shop_app"
        press #password
        type "%s"
        frame
        """.formatted(DB_SECRET)
            + SECURITY_TAB
            + """
        press #tls
        frame
        advance 1
        frame
        press role=menuitem label="Encrypted and verified"
        frame
        advance 1
        frame
        press #tls-ca-cert
        type "%s"
        frame
        press #tls-client-cert
        type "%s"
        frame
        advance 1
        frame
        press #tls-client-key
        type "%s"
        frame
        press #tls-passphrase
        type "%s"
        frame
        snap security
        """.formatted(caFile, clientCert, clientKey, TLS_SECRET)
            + SSH_TAB
            + """
        press #ssh-enabled
        frame
        advance 1
        frame
        press #ssh-host
        type "bastion.example.com"
        press #ssh-port
        key A control
        type "2222"
        press #ssh-user
        type "ops"
        press #ssh-key-file
        type "%s"
        press #ssh-secret
        type "%s"
        press #ssh-known-hosts
        type "%s"
        frame
        snap ssh-verified
        press #ssh-host-key
        frame
        advance 1
        frame
        press role=menuitem label="Accept any host key"
        frame
        advance 1
        frame
        snap ssh-unverified
        press #ssh-host-key
        frame
        advance 1
        frame
        press role=menuitem label="Verify (known_hosts)"
        frame
        advance 1
        frame
        press role=button label="Save"
        frame
        """.formatted(sshKey, SSH_SECRET, knownHosts)
            + SETTLE
            + SETTLE);

    var securitySnap = tree("security");
    assertTrue(securitySnap.contains("#tls-ca-cert"), securitySnap);
    assertTrue(securitySnap.contains("#tls-passphrase"), securitySnap);
    assertTrue(tree("ssh-verified").contains("\"SSH\""), tree("ssh-verified"));
    assertTrue(tree("ssh-unverified").contains("\"SSH unverified\""), tree("ssh-unverified"));

    var profiles = stored();
    assertEquals(1, profiles.size());
    var saved = profiles.getFirst();
    assertEquals(Tls.VERIFIED, saved.tls());
    assertEquals(new TlsConfig(caFile, clientCert, clientKey), saved.tlsConfig());
    assertEquals(
        new SshConfig(
            true,
            "bastion.example.com",
            2222,
            "ops",
            SshConfig.Auth.KEY,
            sshKey,
            SshConfig.HostKey.VERIFY,
            knownHosts),
        saved.ssh());

    assertOnlyInKeyring(saved);
    assertDuplicateAndDelete(app, saved);
  }

  private void assertOnlyInKeyring(ConnectionProfile saved) throws IOException {
    assertEquals(DB_SECRET, secrets.stored.get(SecretKeys.databasePassword(saved.id())));
    assertEquals(SSH_SECRET, secrets.stored.get(SecretKeys.sshSecret(saved)));
    assertEquals(TLS_SECRET, secrets.stored.get(SecretKeys.tlsPassphrase(saved.id())));
    var json = Files.readString(dir.resolve("config").resolve("workspace.json"));
    assertFalse(json.contains(DB_SECRET));
    assertFalse(json.contains(SSH_SECRET));
    assertFalse(json.contains(TLS_SECRET));
  }

  private void assertDuplicateAndDelete(App<State> app, ConnectionProfile saved)
      throws IOException {
    // Duplicating preserves TLS and SSH config without copying secrets.
    run(app, menu("prod-bastion", "Profile", "Duplicate") + SETTLE);
    var both = stored();
    assertEquals(2, both.size());
    var copy = both.get(1);
    assertEquals(saved.tlsConfig(), copy.tlsConfig());
    assertEquals(saved.ssh(), copy.ssh());
    assertFalse(secrets.stored.containsKey(SecretKeys.databasePassword(copy.id())));
    assertFalse(secrets.stored.containsKey(SecretKeys.sshSecret(copy)));
    assertFalse(secrets.stored.containsKey(SecretKeys.tlsPassphrase(copy.id())));

    // Deleting the original removes all three keyring secrets.
    run(app, menu("prod-bastion", "Delete…") + """
        press role=button label="Delete"
        frame
        """ + SETTLE + SETTLE);
    assertFalse(secrets.stored.containsKey(SecretKeys.databasePassword(saved.id())));
    assertFalse(secrets.stored.containsKey(SecretKeys.sshSecret(saved)));
    assertFalse(secrets.stored.containsKey(SecretKeys.tlsPassphrase(saved.id())));
  }

  @Test
  void testConnectionPassesAllSecretsRoutesSshAndTlsFailuresAndWithholdsSecrets()
      throws IOException {
    var clientCert = dir.resolve("client.pem").toString().replace("\\", "/");
    var app = app();

    run(
        app,
        START + """
        press role=button label="New connection"
        frame
        advance 1
        frame
        await
        frame
        press #host
        type "pg.internal"
        press #user
        type "hoori"
        press #password
        type "%s"
        frame
        """.formatted(DB_SECRET)
            + SECURITY_TAB
            + """
        press #tls-client-cert
        type "%s"
        frame
        advance 1
        frame
        press #tls-passphrase
        type "%s"
        frame
        """.formatted(clientCert, TLS_SECRET)
            + SSH_TAB
            + """
        press #ssh-enabled
        frame
        advance 1
        frame
        press #ssh-host
        type "bastion.example.com"
        press #ssh-user
        type "ops"
        press role=radio label="Password"
        frame
        advance 1
        frame
        press #ssh-secret
        type "%s"
        frame
        """.formatted(SSH_SECRET)
            + ConnectionsTest.GENERAL_TAB
            + """
        press role=button label="Test connection"
        frame
        """
            + SETTLE
            + SETTLE
            + "snap ok\n");

    assertEquals(List.of(DB_SECRET), tester.passwords);
    assertEquals(List.of(SSH_SECRET), tester.sshSecrets);
    assertEquals(List.of(TLS_SECRET), tester.tlsPassphrases);
    assertTrue(tree("ok").contains("Connected to PostgreSQL 16.4"), tree("ok"));

    // SSH_AUTH_REFUSED switches to SSH tab and redacts SSH_SECRET from error details.
    tester.refuse(Failure.SSH_AUTH_REFUSED, "SSH auth failed with " + SSH_SECRET);
    run(app, """
        press role=button label="Test connection"
        frame
        """ + SETTLE + SETTLE + "snap ssh-auth\n");
    var sshAuth = tree("ssh-auth");
    assertTrue(line(sshAuth, "role=tab label=\"SSH\"").contains("selected"), sshAuth);
    assertTrue(line(sshAuth, "#ssh-user").contains("invalid"), sshAuth);
    assertFalse(sshAuth.contains(SSH_SECRET), sshAuth);
    assertTrue(sshAuth.contains("SSH authentication refused"), sshAuth);

    // TLS_CONFIG_INVALID switches to Security & access tab and redacts TLS_SECRET.
    tester.refuse(Failure.TLS_CONFIG_INVALID, "Bad passphrase " + TLS_SECRET);
    run(app, """
        press role=button label="Test connection"
        frame
        """ + SETTLE + SETTLE + "snap tls-bad\n");
    var tlsBad = tree("tls-bad");
    assertTrue(line(tlsBad, "role=tab label=\"Security & access\"").contains("selected"), tlsBad);
    assertFalse(tlsBad.contains(TLS_SECRET), tlsBad);
    assertTrue(tlsBad.contains("TLS configuration could not be loaded"), tlsBad);
  }

  @Test
  void cancellingAKeyringReadWipesPendingAndLateSecrets() {
    var db = DB_SECRET.toCharArray();
    var ssh = SSH_SECRET.toCharArray();
    var tls = TLS_SECRET.toCharArray();
    var handover = new Live.Handover(db, null, null);
    handover.putSshSecret(ssh);
    handover.drop();
    handover.putTlsPassphrase(tls);

    assertNull(handover.takeAll());
    assertArrayEquals(new char[db.length], db);
    assertArrayEquals(new char[ssh.length], ssh);
    assertArrayEquals(new char[tls.length], tls);
  }

  @Test
  void changingAuthenticationDoesNotSendAKeyPassphraseAsTheSshPassword() throws IOException {
    var base = tunneled();
    var profile = base.withSsh(
        base.ssh().withAuth(SshConfig.Auth.KEY).withKeyFile(dir.resolve("id").toString()));
    new WorkspaceStore(dir.resolve("config")).save(new Workspace(List.of(profile)));
    secrets.stored.put(SecretKeys.sshSecret(profile), SSH_SECRET);
    var app = app();
    run(
        app,
        START + menu("tunneled", "Profile", "Edit…") + SETTLE + SSH_TAB + """
        press role=radio label="Password"
        frame
        advance 1
        frame
        press role=button label="Test connection"
        frame
        """ + SETTLE + SETTLE);
    assertEquals(List.of(""), tester.sshSecrets);
    run(app, """
        press role=button label="Save"
        frame
        """ + SETTLE + SETTLE);
    assertEquals(SshConfig.Auth.PASSWORD, stored().getFirst().ssh().auth());
    assertFalse(secrets.stored.containsValue(SSH_SECRET));
    assertFalse(app.state().remembersSshSecret(profile.id()));
  }

  @Test
  void retryWithoutAKeyringAsksForBothPasswordsAgain() throws IOException {
    var profile = tunneled();
    new WorkspaceStore(dir.resolve("config")).save(new Workspace(List.of(profile)));
    servers.serve("pg.internal", Provider.POSTGRESQL, "16.4", "shop\n  public\n", DB_SECRET);
    var app = HooriDb.app(
        dir.resolve("config"),
        () -> new Keyring.Unavailable(Keyring.Reason.NO_SERVICE, ""),
        repository.drivers(drivers()),
        tester,
        servers);
    apps.add(app);
    run(app, START + """
        press role=treeitem label="tunneled"
        key Enter
        frame
        """ + SETTLE + SETTLE + """
        press #password
        type "wrong"
        press #ssh-secret
        type "%s"
        press role=button label="Connect"
        frame
        """.formatted(SSH_SECRET) + SETTLE + SETTLE + """
        press role=button label="Enter password…"
        frame
        advance 1
        frame
        snap retry
        """);
    assertTrue(tree("retry").contains("#ssh-secret"), tree("retry"));
    run(app, """
        press #password
        type "%s"
        press #ssh-secret
        type "%s"
        press role=button label="Connect"
        frame
        """.formatted(DB_SECRET, SSH_SECRET) + SETTLE + SETTLE + "snap retried\n");
    assertEquals(List.of(SSH_SECRET, SSH_SECRET), servers.sshSecrets);
    assertTrue(tree("retried").contains("role=treeitem label=\"shop\""), tree("retried"));
  }

  @Test
  void catalogConnectPromptsOnlyForMissingSshPasswordWhenDbPasswordIsSaved() throws IOException {
    var profile = tunneled();
    new WorkspaceStore(dir.resolve("config")).save(new Workspace(List.of(profile)));
    secrets.stored.put(SecretKeys.databasePassword(profile.id()), DB_SECRET);
    servers.serve("pg.internal", Provider.POSTGRESQL, "16.4", "shop\n  public\n", DB_SECRET);

    var app = app();
    run(
        app,
        START + """
        press role=treeitem label="tunneled"
        key Enter
        frame
        """
            + SETTLE
            + SETTLE
            + SETTLE
            + """
        snap prompt
        press #ssh-secret
        type "%s"
        frame
        press role=button label="Connect"
        frame
        """.formatted(SSH_SECRET)
            + SETTLE
            + SETTLE
            + "snap connected\n");

    var prompt = tree("prompt");
    assertFalse(prompt.contains("#password"), "DB password already saved: " + prompt);
    assertTrue(prompt.contains("#ssh-secret"), "SSH password must be prompted: " + prompt);
    assertEquals(List.of(DB_SECRET), servers.passwords);
    assertEquals(List.of(SSH_SECRET), servers.sshSecrets);
    assertTrue(tree("connected").contains("role=treeitem label=\"shop\""), tree("connected"));
  }

  private static ConnectionProfile tunneled() {
    return ConnectionProfile.of(Provider.POSTGRESQL)
        .withName("tunneled")
        .withHost("pg.internal")
        .withDatabase("shop")
        .withUser("hoori")
        .withSsh(new SshConfig(
            true,
            "bastion.example.com",
            22,
            "ops",
            SshConfig.Auth.PASSWORD,
            "",
            SshConfig.HostKey.VERIFY,
            ""));
  }
}
