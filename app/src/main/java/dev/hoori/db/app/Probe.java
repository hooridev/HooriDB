package dev.hoori.db.app;

import static com.rethinkj.ui.El.row;
import static com.rethinkj.ui.kit.Button.Variant.SECONDARY;
import static com.rethinkj.ui.kit.Button.button;
import static com.rethinkj.ui.kit.Label.label;

import com.rethinkj.ui.El;
import com.rethinkj.ui.Style;
import com.rethinkj.ui.Work;
import com.rethinkj.ui.kit.Callout;
import com.rethinkj.ui.kit.Progress;
import com.rethinkj.ui.kit.Theme;
import dev.hoori.db.core.connect.ConnectionException;
import dev.hoori.db.core.connect.Credentials;
import dev.hoori.db.core.connection.ConnectionProfile;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.connection.Tls;
import dev.hoori.db.core.driver.LoadedDriver;
import dev.hoori.db.core.secret.SecretKeys;
import dev.hoori.db.core.secret.SecretStore;
import java.io.IOException;
import java.time.Duration;
import java.util.Arrays;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Tries the connection of the dialog: gets the driver it needs, which the user agrees to download,
 * and tests the connection with it. It saves nothing.
 */
final class Probe {

  /** Where a test is, from the press on Test connection to its outcome. */
  sealed interface Step {}

  /** For the driver, which {@link #fetch} gets. */
  record Fetching() implements Step {}

  /** For the system keyring, which holds the password to test with. */
  record ForKeyring(LoadedDriver driver) implements Step {}

  record Testing(String host) implements Step {}

  /**
   * What a test was given: the profile and how often the password had been edited.
   *
   * @param profile what was tested
   * @param edits the password's edits when the test began
   */
  record Tried(ConnectionProfile profile, int edits) {}

  /** The test itself failed. */
  record Failed(Exception error, Tried tried) implements Step {}

  /** @param withPassword whether the test sent a password */
  record Done(Tried tried, Tester.Result result, boolean withPassword, Duration timeout)
      implements Step {
    ConnectionProfile profile() {
      return tried.profile();
    }
  }

  /** A field that a failure belongs to. */
  enum At {
    HOST,
    PORT,
    DATABASE,
    USER,
    PASSWORD,
    TLS,
    TLS_CONFIG,
    SSH_HOST,
    SSH_PORT,
    SSH_USER,
    SSH_AUTH,
    SSH_HOST_KEY
  }

  // The same words as core's, which withholds such a message from a real driver already.
  static final String HIDDEN = ConnectionException.WITHHELD;

  private final ConnectionDialog dialog;
  final Fetch fetch = new Fetch(this::fetched);
  Step step; // null while no test runs or is shown
  private Work work; // the test under way, or null
  private int stops; // counts the tests stopped, so that what a stopped one delivers is dropped

  Probe(ConnectionDialog dialog) {
    this.dialog = dialog;
  }

  /**
   * Looks up the version of the provider's driver to use, and whether it is downloaded.
   *
   * @param version the version chosen, or null for the recommended one
   */
  void lookUp(State s, Provider provider, String version) {
    fetch.lookUp(s, provider, version);
  }

  /** Whether Test connection can go: there are drivers, and the form holds a profile to test. */
  boolean canTest(State s) {
    return s.drivers != null && dialog.formValid() && !dialog.changing();
  }

  /** Whether a test runs: Test connection is busy. */
  boolean running() {
    return step instanceof Fetching && fetch.running()
        || step instanceof ForKeyring
        || step instanceof Testing;
  }

  /** Test connection: from the driver on, as far as is needed. */
  void test(State s) {
    if (!canTest(s) || running()) {
      return;
    }
    stop();
    step = new Fetching();
    fetch.start(s);
    if (step instanceof Fetching && fetch.step == null) {
      step = null; // there is no driver to get, as in a script run
    }
  }

  private void fetched(State s, LoadedDriver driver) {
    if (step instanceof Fetching) {
      connect(s, driver);
    }
  }

  /**
   * Tests the profile as the form holds it, with typed secrets, or else those kept for this
   * session or saved in the keyring.
   */
  private void connect(State s, LoadedDriver driver) {
    var d = dialog;
    if (!d.formValid()) {
      step = null; // the form changed into one that cannot be tested meanwhile
      return;
    }
    var profile = d.editing.value();
    var id = profile.id();
    if (waitsForKeyring(s, profile, id)) {
      step = new ForKeyring(driver);
      return;
    }
    var db = new Secret(
        !profile.provider().fileBased(),
        d.password,
        () -> s.rememberedCopy(id),
        !d.isNew && d.mayHold() ? s.secrets() : null,
        SecretKeys.databasePassword(id));
    var ssh = new Secret(
        profile.ssh().enabled(),
        d.sshSecret,
        () -> d.sameSshLogin() ? s.rememberedSshSecretCopy(id) : null,
        d.sameSshLogin() ? s.secrets() : null,
        SecretKeys.sshSecret(profile));
    var tls = new Secret(
        usesTlsPassphrase(profile),
        d.tlsPassphrase,
        () -> s.rememberedTlsPassphraseCopy(id),
        !d.isNew ? s.secrets() : null,
        SecretKeys.tlsPassphrase(id));
    var tester = s.tester;
    var timeout = s.settings.connectTimeout();
    var tried = new Tried(profile, d.secretEdits());
    step = new Testing(profile.host());
    work = s.app.background(
        "test a connection",
        () -> {
          try (db;
              ssh;
              tls) {
            var creds = new Credentials(db.read(), ssh.read(), tls.read());
            var result = tester.test(profile, creds, driver, timeout);
            if (result instanceof Tester.Refused r && creds.appearsIn(r.detail())) {
              result = new Tester.Refused(r.failure(), HIDDEN);
            }
            return new Done(tried, result, creds.password().length > 0, timeout);
          }
        },
        this::tested,
        error -> {
          work = null;
          step = new Failed(error, tried);
        });
  }

  private boolean waitsForKeyring(State s, ConnectionProfile profile, UUID id) {
    if (dialog.isNew || s.keyring != null) {
      return false;
    }
    boolean needDb =
        !profile.provider().fileBased() && dialog.password.isEmpty() && !s.remembers(id);
    boolean needSsh = profile.ssh().enabled()
        && dialog.sameSshLogin()
        && dialog.sshSecret.isEmpty()
        && !s.remembersSshSecret(id);
    boolean needTls = usesTlsPassphrase(profile)
        && dialog.tlsPassphrase.isEmpty()
        && !s.remembersTlsPassphrase(id);
    return needDb || needSsh || needTls;
  }

  private static boolean usesTlsPassphrase(ConnectionProfile profile) {
    return profile.tls() != Tls.OFF && profile.tlsConfig().hasClientCert();
  }

  // Capture UI state here, read the keyring on the worker. A partial lookup must also be wiped.
  private static final class Secret implements AutoCloseable {
    private final SecretStore store;
    private final UUID key;
    private char[] value;

    Secret(boolean active, String typed, Supplier<char[]> kept, SecretStore store, UUID key) {
      this.store = store;
      this.key = key;
      if (!active) {
        value = new char[0];
      } else {
        value = typed.isEmpty() ? kept.get() : typed.toCharArray();
      }
    }

    char[] read() throws IOException {
      if (value == null) {
        value = store == null ? new char[0] : store.read(key).orElseGet(() -> new char[0]);
      }
      return value;
    }

    @Override
    public void close() {
      if (value != null) {
        Arrays.fill(value, '\0');
      }
    }
  }

  /** The test's outcome, which shows; a cancel shows nothing, and an unfit form its fields. */
  private void tested(Done done) {
    work = null;
    step = done;
    if (done.result() instanceof Tester.Refused r) {
      switch (r.failure()) {
        case CANCELLED -> step = null;
        case UNFIT -> dialog.triedToSave = true; // the fields say why, as for Save
        default -> {
          if (holds(done.tried())) {
            revealFailurePage(at(r.failure(), done.profile()));
          }
        }
      }
    }
  }

  private void revealFailurePage(At target) {
    if (target == At.TLS || target == At.TLS_CONFIG) {
      dialog.showSecurity();
    } else if (target == At.SSH_HOST
        || target == At.SSH_PORT
        || target == At.SSH_USER
        || target == At.SSH_AUTH
        || target == At.SSH_HOST_KEY) {
      dialog.showSsh();
    }
  }

  /** The system keyring was found: a test that waited for it goes on. */
  void keyringFound(State s) {
    if (step instanceof ForKeyring(var driver)) {
      connect(s, driver);
    }
  }

  /** Stops the test under way, or forgets its outcome. */
  void stop() {
    stops++;
    fetch.stop();
    if (work != null) {
      work.cancel();
      work = null;
    }
    step = null;
  }

  /** The dialog closes: nothing it began goes on. */
  void close() {
    stop();
    fetch.close();
  }

  /** The outcome while the form holds what was tested, its name aside; null otherwise. */
  Done outcome() {
    return step instanceof Done done && holds(done.tried()) ? done : null;
  }

  /** Whether the form is valid and holds what was tested, its name aside. */
  private boolean holds(Tried tried) {
    return dialog.formValid()
        && tried.edits() == dialog.secretEdits()
        && tried
            .profile()
            .equals(dialog.editing.value().withName(tried.profile().name()));
  }

  /** What the outcome says at the field, or null. */
  String error(At at) {
    var done = outcome();
    if (done != null
        && done.result() instanceof Tester.Refused r
        && at(r.failure(), done.profile()) == at) {
      return Words.note(r.failure(), done.profile(), done.withPassword(), done.timeout());
    }
    return null;
  }

  /** Whether the outcome marks the field as the other one of two that its note is under. */
  boolean marks(At at) {
    var done = outcome();
    return done != null
        && done.result() instanceof Tester.Refused r
        && switch (r.failure()) {
          case LOGIN_REFUSED -> at == At.USER;
          case UNREACHABLE, TIMED_OUT, SSH_TUNNEL_FAILED ->
            at == At.HOST && !done.profile().srv();
          case SSH_UNREACHABLE -> at == At.SSH_HOST;
          case SSH_AUTH_REFUSED -> at == At.SSH_USER;
          default -> false;
        };
  }

  private static At at(ConnectionException.Failure failure, ConnectionProfile profile) {
    return switch (failure) {
      case LOGIN_REFUSED -> At.PASSWORD;
      case NO_SUCH_DATABASE ->
        profile.provider().fileBased() || profile.provider().usesDatabaseUrl()
            ? At.HOST
            : At.DATABASE;
      // With SRV there is no port to show it under.
      case UNREACHABLE, TIMED_OUT, SSH_TUNNEL_FAILED ->
        profile.srv() || profile.provider().usesDatabaseUrl() ? At.HOST : At.PORT;
      case TLS_UNAVAILABLE, CERTIFICATE_REJECTED -> At.TLS;
      case TLS_CONFIG_INVALID -> At.TLS_CONFIG;
      case SSH_UNREACHABLE -> At.SSH_PORT;
      case SSH_AUTH_REFUSED -> At.SSH_AUTH;
      case SSH_HOST_KEY_REJECTED -> At.SSH_HOST_KEY;
      case UNFIT, OTHER_SERVER, CANCELLED, OTHER -> null;
    };
  }

  /** The driver's line: which driver, and whether it is there. */
  String line(State s) {
    return fetch.line(s);
  }

  /** What the test shows below the form: the question, the progress or the outcome; or null. */
  El view(State s) {
    return switch (step) {
      case null -> null;
      case Fetching _ ->
        switch (fetch.step) {
          case Fetch.Waiting _ -> status("Looking up the driver…");
          case Fetch.Loading(var found) -> status("Loading " + Fetch.name(found.provider()) + "…");
          case null -> null;
          default -> fetch.view(s, this::stop);
        };
      case ForKeyring _ -> status("Looking for the system keyring…");
      case Testing(var host) -> status("Connecting to " + host + "…");
      case Failed f when !holds(f.tried()) -> null;
      case Failed f ->
        Callout.callout(
            Callout.Kind.DANGER,
            "The connection could not be tested",
            State.messageOf(f.error()),
            button(SECONDARY, "Try again", () -> test(s)));
      case Done _ -> outcomeView();
    };
  }

  private El status(String text) {
    Theme t = Theme.CURRENT.get();
    return row()
        .wFull()
        .gap(t.space().s())
        .align(Style.Align.CENTER)
        .role("status")
        .label(text)
        .child(Progress.spinner())
        .child(label(text).wrapText().grow(1))
        .child(button(SECONDARY, "Cancel", this::stop).label("Cancel test"));
  }

  private El outcomeView() {
    var done = outcome();
    if (done == null) {
      return null;
    }
    return switch (done.result()) {
      case Tester.Reached(var server) ->
        Callout.callout(
                Callout.Kind.SUCCESS,
                "Connected to " + server.product() + " " + server.version(),
                null)
            .role("status"); // announced as it comes, where a note is not
      case Tester.Refused(var failure, var detail) ->
        Callout.callout(
            Callout.Kind.DANGER, Words.title(failure), detail.isEmpty() ? null : detail);
    };
  }

  /** Whether the text contains the password, compared without making a string of it. */
  static boolean contains(String text, char[] password) {
    return Credentials.contains(text, password);
  }
}
