package dev.hoori.db.app;

import static com.rethinkj.ui.El.col;
import static com.rethinkj.ui.El.row;
import static com.rethinkj.ui.kit.Button.Variant.PRIMARY;
import static com.rethinkj.ui.kit.Button.Variant.SECONDARY;
import static com.rethinkj.ui.kit.Button.button;
import static com.rethinkj.ui.kit.Checkbox.checkbox;
import static com.rethinkj.ui.kit.Form.field;
import static com.rethinkj.ui.kit.Label.label;
import static com.rethinkj.ui.kit.TextField.passwordField;
import static com.rethinkj.ui.kit.TextField.revealable;
import static com.rethinkj.ui.kit.TextField.textField;
import static com.rethinkj.ui.kit.ValueField.valueField;

import com.rethinkj.ui.Colors;
import com.rethinkj.ui.El;
import com.rethinkj.ui.FileDialog;
import com.rethinkj.ui.Style;
import com.rethinkj.ui.Work;
import com.rethinkj.ui.kit.Badge;
import com.rethinkj.ui.kit.Button;
import com.rethinkj.ui.kit.Callout;
import com.rethinkj.ui.kit.Card;
import com.rethinkj.ui.kit.ComboBox;
import com.rethinkj.ui.kit.Dialog;
import com.rethinkj.ui.kit.Editing;
import com.rethinkj.ui.kit.Form;
import com.rethinkj.ui.kit.Format;
import com.rethinkj.ui.kit.Group;
import com.rethinkj.ui.kit.HuePicker;
import com.rethinkj.ui.kit.Icon;
import com.rethinkj.ui.kit.Label;
import com.rethinkj.ui.kit.Menu;
import com.rethinkj.ui.kit.Part;
import com.rethinkj.ui.kit.Popover;
import com.rethinkj.ui.kit.Progress;
import com.rethinkj.ui.kit.Prop;
import com.rethinkj.ui.kit.Segmented;
import com.rethinkj.ui.kit.Select;
import com.rethinkj.ui.kit.Symbol;
import com.rethinkj.ui.kit.Tabs;
import com.rethinkj.ui.kit.TextField;
import com.rethinkj.ui.kit.Theme;
import dev.hoori.db.core.connection.AgentAccess;
import dev.hoori.db.core.connection.Color;
import dev.hoori.db.core.connection.ConnectionProfile;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.connection.SshConfig;
import dev.hoori.db.core.connection.Tls;
import dev.hoori.db.core.connection.TlsConfig;
import dev.hoori.db.core.dialect.Dialect;
import dev.hoori.db.core.dialect.DocumentDialect;
import dev.hoori.db.core.driver.DriverStore;
import dev.hoori.db.core.secret.Keyring;
import dev.hoori.db.core.secret.SecretKeys;
import dev.hoori.db.core.secret.SecretStore;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;

/**
 * The dialog that creates a connection or edits one: a form over its profile, with its password
 * and whether the system keyring keeps it.
 */
final class ConnectionDialog {

  static final Part<ConnectionProfile, String> NAME =
      Part.of(ConnectionProfile::name, ConnectionProfile::withName);
  static final Part<ConnectionProfile, Provider> PROVIDER =
      Part.of(ConnectionProfile::provider, ConnectionProfile::withProvider);
  static final Part<ConnectionProfile, String> HOST =
      Part.of(ConnectionProfile::host, ConnectionProfile::withHost);
  static final Part<ConnectionProfile, Integer> PORT =
      Part.of(ConnectionProfile::port, ConnectionProfile::withPort);
  static final Part<ConnectionProfile, String> DATABASE =
      Part.of(ConnectionProfile::database, ConnectionProfile::withDatabase);
  static final Part<ConnectionProfile, String> USER =
      Part.of(ConnectionProfile::user, ConnectionProfile::withUser);
  static final Part<ConnectionProfile, Tls> TLS =
      Part.of(ConnectionProfile::tls, ConnectionProfile::withTls);
  static final Part<ConnectionProfile, Color> COLOR =
      Part.of(ConnectionProfile::color, ConnectionProfile::withColor);
  static final Part<ConnectionProfile, String> DRIVER_VERSION =
      Part.of(ConnectionProfile::driverVersion, ConnectionProfile::withDriverVersion);
  static final Part<ConnectionProfile, Boolean> READ_ONLY =
      Part.of(ConnectionProfile::readOnly, ConnectionProfile::withReadOnly);
  static final Part<ConnectionProfile, Boolean> SRV =
      Part.of(ConnectionProfile::srv, ConnectionProfile::withSrv);
  static final Part<ConnectionProfile, String> AUTH_DATABASE =
      Part.of(ConnectionProfile::authDatabase, ConnectionProfile::withAuthDatabase);
  static final Part<ConnectionProfile, AgentAccess> AGENT_ACCESS =
      Part.of(ConnectionProfile::agentAccess, ConnectionProfile::withAgentAccess);
  static final Part<ConnectionProfile, Boolean> AGENT_AUTO_APPROVE =
      Part.of(ConnectionProfile::agentAutoApprove, ConnectionProfile::withAgentAutoApprove);
  static final Part<ConnectionProfile, TlsConfig> TLS_CONFIG =
      Part.of(ConnectionProfile::tlsConfig, ConnectionProfile::withTlsConfig);
  static final Part<ConnectionProfile, SshConfig> SSH =
      Part.of(ConnectionProfile::ssh, ConnectionProfile::withSsh);
  static final Part<ConnectionProfile, Integer> SSH_PORT =
      Part.of(p -> p.ssh().port(), (p, port) -> p.withSsh(p.ssh().withPort(port)));

  private static final String READ_ONLY_LABEL = "Read-only";
  private static final String BROWSE_LABEL = "Browse…";
  private static final String ALL_FILES_LABEL = "All files";
  private static final String OPTIONAL_LABEL = "Optional";
  private static final String CHOOSE_FILE_ERROR = "Could not choose file: ";
  private static final String SAVED_KEYRING_PLACEHOLDER = "Unchanged, saved in the keyring";
  private static final String KEPT_SESSION_PLACEHOLDER = "Unchanged, kept until HooriDB closes";
  private static final float SIDEBAR_FORM_WIDTH = 638;
  private static final String PROVIDER_KEY = "provider-";
  private static final List<Provider> PROVIDERS = List.of(Provider.values());
  private static final List<Tabs.Tab> TABS =
      Arrays.stream(Page.values()).map(p -> new Tabs.Tab(p.title, false, false)).toList();

  /** The tabs of the dialog, in the order shown. */
  enum Page {
    GENERAL("General"),
    SECURITY("Security & access"),
    SSH("SSH"),
    DRIVER("Driver");

    final String title;

    Page(String title) {
      this.title = title;
    }
  }

  final boolean isNew;
  final Editing<ConnectionProfile> editing;
  private boolean portByHand; // the port no longer follows the provider
  private boolean tlsByHand; // the TLS no longer follows the host
  private boolean hostTyped;
  private String pastedNote; // unused options or further hosts of a pasted connection string
  private String pastedError; // why a pasted connection string could not be read
  boolean triedToSave; // Save or a test was tried: the fields say what keeps them
  // The kit's password fields hold Strings, which cannot be wiped; they go with the dialog.
  String password = "";
  int passwordEdits; // tells a test's outcome that the password changed since
  boolean revealed;
  String sshSecret = "";
  int sshSecretEdits;
  boolean sshSecretRevealed;
  String tlsPassphrase = "";
  int tlsPassphraseEdits;
  boolean tlsPassphraseRevealed;
  boolean savePassword;
  private boolean sshSecretStored;
  private boolean tlsPassphraseStored;
  private boolean sshHostTyped;
  private boolean sshUserTyped;
  private boolean sshKeyTyped;
  private Lookup passwordLookup = new Lookup.NotAsked();
  // What the keyring answered when it failed, or null: of a lookup or of a change, so it stays
  // apart from both, shown while the keyring is asked again after a change given up.
  String keyringError;
  private Change change = new Change.None();
  private final Guard.Act act = new Guard.Act("save", this);
  Over over = Over.NONE;
  Page page = Page.GENERAL;
  // Name takes the focus as the dialog opens, never again: back on General the tab bar keeps it.
  private boolean switched;
  final Menu.State tlsMenu = new Menu.State();
  final Menu.State sshHostKeyMenu = new Menu.State();
  final Popover.State colorPopover = new Popover.State();
  final ComboBox.State providerBox = new ComboBox.State();
  final ComboBox.State versionBox = new ComboBox.State();
  Versions versions; // of the driver of the kind of database chosen
  final Probe probe = new Probe(this);

  /** Whether the keyring holds a password for the profile edited. */
  sealed interface Lookup {

    /** Not asked yet, as while the keyring is looked for. */
    record NotAsked() implements Lookup {}

    /**
     * @param unknown whether it was asked before and did not answer, which keeps the choice one to
     *     carry out meanwhile
     */
    record Asking(Work work, boolean unknown) implements Lookup {}

    /** Asked, and it failed or did not answer in time, or a change of it was given up. */
    record Unknown() implements Lookup {}

    record Known(boolean stored) implements Lookup {}
  }

  /** A change of the keyring: while it runs, the dialog stays, unchanged, until it has answered. */
  sealed interface Change {

    record None() implements Change {}

    /**
     * @param slow the keyring has not answered for a while: Cancel gives up waiting for it
     * @param held typed secrets kept for this session, wiped if given up; or null
     */
    record Changing(Work work, boolean slow, SecretBatch held) implements Change {

      @Override
      public String toString() {
        return "Changing[slow=" + slow + "]"; // never any secret
      }
    }
  }

  /** Held or moved secrets across DB password, SSH secret, and TLS key passphrase. */
  private record SecretBatch(char[] db, char[] ssh, char[] tls) {

    void wipe() {
      wipeArray(db);
      wipeArray(ssh);
      wipeArray(tls);
    }

    private static void wipeArray(char[] value) {
      if (value != null) {
        Arrays.fill(value, '\0');
      }
    }

    @Override
    public boolean equals(Object o) {
      return o instanceof SecretBatch b
          && Arrays.equals(db, b.db)
          && Arrays.equals(ssh, b.ssh)
          && Arrays.equals(tls, b.tls);
    }

    @Override
    public int hashCode() {
      return Objects.hash(Arrays.hashCode(db), Arrays.hashCode(ssh), Arrays.hashCode(tls));
    }

    @Override
    public String toString() {
      return "SecretBatch";
    }
  }

  /** Keyring operations planned for one Save. */
  private record SecretPlan(
      SecretBatch put,
      boolean deleteDb,
      boolean deleteSsh,
      boolean deleteTls,
      boolean keepSsh,
      boolean keepTls,
      SecretBatch session) {

    boolean needsKeyring() {
      return put.db() != null
          || put.ssh() != null
          || put.tls() != null
          || deleteDb
          || deleteSsh
          || deleteTls;
    }
  }

  /** What is open over the dialog. */
  enum Over {
    NONE,
    DISCARDING // the question whether to throw the changes away
  }

  private ConnectionDialog(ConnectionProfile profile, boolean isNew) {
    this.isNew = isNew;
    this.editing = Editing.of(profile);
    portByHand = profile.port() != profile.provider().defaultPort();
    tlsByHand = profile.tls() != tlsByDefault(profile);
    if (isNew || profile.provider().fileBased()) {
      passwordLookup = new Lookup.Known(false);
      savePassword = !profile.provider().fileBased();
    }
  }

  static ConnectionDialog create(State s) {
    var profile =
        ConnectionProfile.of(Provider.POSTGRESQL).withReadOnly(s.settings.newConnectionsReadOnly());
    var dialog = new ConnectionDialog(profile, true);
    dialog.savePassword = s.settings.savePasswordsInKeyring();
    dialog.driver(s);
    return dialog;
  }

  static ConnectionDialog edit(State s, ConnectionProfile profile) {
    var dialog = new ConnectionDialog(profile, false);
    dialog.lookUp(s);
    dialog.driver(s);
    return dialog;
  }

  /**
   * Looks up the kind's driver to use, and when the version chosen was published. The lookup owns
   * the recommended version and the list it read, which the driver's dialog shows.
   */
  private void driver(State s) {
    var p = editing.value();
    if (versions != null) {
      versions.close();
    }
    var fetch = probe.fetch;
    versions = new Versions(p.provider());
    versions.lookedUp = () -> fetch.choices;
    // Only the lookup recommends: until it has found a version, Recommended names none.
    versions.recommendedBy = () ->
        editing.value().driverVersion() == null && fetch.known instanceof Fetch.Found f
            ? f.version()
            : null;
    versions.date(s, p.driverVersion());
    probe.lookUp(s, p.provider(), p.driverVersion());
  }

  /**
   * Switches to another tab: leaving Driver cancels its version read, and opening Driver reads what
   * is downloaded and the repository's list where the lookup has none.
   */
  private void selectPage(State s, Page next) {
    if (page == next) {
      return;
    }
    leave();
    page = next;
    if (page == Page.DRIVER
        && (versions.last == null || versions.choices() == null)
        && !versions.reading()) {
      versions.read(s);
    }
  }

  /** Shows Security &amp; access, as when a test fails at TLS. */
  void showSecurity() {
    if (page == Page.SECURITY) {
      return; // a list open there stays, as the user opened it
    }
    leave();
    page = Page.SECURITY;
  }

  /** Shows SSH, as when a test fails at the SSH tunnel. */
  void showSsh() {
    if (page == Page.SSH) {
      return;
    }
    leave();
    page = Page.SSH;
  }

  /** Leaving a tab closes its lists and pickers; leaving Driver also cancels its version read. */
  private void leave() {
    switched = true;
    colorPopover.close();
    providerBox.close();
    tlsMenu.close();
    sshHostKeyMenu.close();
    versionBox.close();
    if (page == Page.DRIVER) {
      versions.stop();
    }
  }

  private void version(State s, String version) {
    if (Objects.equals(version, editing.value().driverVersion())) {
      return;
    }
    editing.at(DRIVER_VERSION).set(version);
    versions.date(s, version);
    probe.stop(); // a test or a download is for the other version
    probe.lookUp(s, editing.value().provider(), version);
  }

  /** Asks the keyring whether it holds secrets for the profile edited, once there is one. */
  void lookUp(State s) {
    boolean unknown;
    switch (passwordLookup) {
      case Lookup.NotAsked _ -> unknown = false;
      case Lookup.Unknown _ -> unknown = true;
      case Lookup.Asking _, Lookup.Known _ -> {
        return;
      }
    }
    var secrets = s.secrets();
    if (secrets == null) {
      return;
    }
    var orig = editing.original();
    var id = orig.id();
    boolean checkSsh = orig.ssh().enabled();
    boolean checkTls = orig.tls() != Tls.OFF && orig.tlsConfig().hasClientCert();
    record Stored(boolean db, boolean ssh, boolean tls) {}
    var work = s.app.background(
        "look for a password",
        () -> new Stored(
            hasStored(secrets, SecretKeys.databasePassword(id)),
            checkSsh && hasStored(secrets, SecretKeys.sshSecret(orig)),
            checkTls && hasStored(secrets, SecretKeys.tlsPassphrase(id))),
        found -> {
          passwordLookup = new Lookup.Known(found.db());
          sshSecretStored = found.ssh();
          tlsPassphraseStored = found.tls();
          savePassword = found.db() || found.ssh() || found.tls();
        },
        error -> {
          passwordLookup = new Lookup.Unknown();
          keyringError = State.messageOf(error);
        });
    var asking = new Lookup.Asking(work, unknown);
    passwordLookup = asking;
    s.app.after(State.KEYRING_SECONDS, () -> {
      if (passwordLookup == asking) { // a late patience of an earlier lookup is dropped
        work.cancel(); // stops waiting: the keyring does not answer, and it stays unknown
        passwordLookup = new Lookup.Unknown();
      }
    });
  }

  private static boolean hasStored(SecretStore secrets, UUID key) throws IOException {
    var secret = secrets.read(key);
    secret.ifPresent(p -> Arrays.fill(p, '\0'));
    return secret.isPresent();
  }

  /** Whether the keyring is being asked whether it holds a password. */
  private boolean asking() {
    return switch (passwordLookup) {
      case Lookup.Asking _ -> true;
      case Lookup.NotAsked _, Lookup.Unknown _, Lookup.Known _ -> false;
    };
  }

  /** Whether the keyring holds a password for the profile, as far as is known. */
  private boolean holds() {
    return switch (passwordLookup) {
      case Lookup.Known(var stored) -> stored;
      case Lookup.NotAsked _, Lookup.Asking _, Lookup.Unknown _ -> false;
    };
  }

  /** Whether the keyring may hold a password for the profile: unknown is not absent. */
  boolean mayHold() {
    return switch (passwordLookup) {
      case Lookup.Known(var stored) -> stored;
      case Lookup.NotAsked _, Lookup.Asking _, Lookup.Unknown _ -> true;
    };
  }

  /** Whether a change of the keyring runs. */
  boolean changing() {
    return switch (change) {
      case Change.None _ -> false;
      case Change.Changing _ -> true;
    };
  }

  /** Whether a change of the keyring has not answered for a while. */
  boolean slow() {
    return switch (change) {
      case Change.None _ -> false;
      case Change.Changing c -> c.slow();
    };
  }

  /** Whether the keyring may hold any secret for the profile: unknown is not absent. */
  private boolean lookupUnknown() {
    return !(passwordLookup instanceof Lookup.Known);
  }

  /** Total edit counter across DB password, SSH secret, and TLS key passphrase. */
  int secretEdits() {
    return passwordEdits + sshSecretEdits + tlsPassphraseEdits;
  }

  /** Whether the user changed anything, any secret or whether secrets are saved included. */
  boolean changed() {
    return editing.changed()
        || portTyped()
        || sshPortTyped()
        || !password.isEmpty()
        || !sshSecret.isEmpty()
        || !tlsPassphrase.isEmpty()
        || !isNew
            && switch (passwordLookup) {
              case Lookup.Known(var stored) ->
                savePassword != (stored || sshSecretStored || tlsPassphraseStored);
              // Not known to match: the choice is one to carry out.
              case Lookup.Unknown _ -> true;
              case Lookup.Asking a -> a.unknown();
              case Lookup.NotAsked _ -> false;
            };
  }

  /** Whether Save can go: the profile can connect, and something changed. */
  boolean ready() {
    return pastedError == null
        && editing.valid()
        && editing.value().problems().isEmpty()
        && changed()
        && !asking()
        && !changing();
  }

  /** Whether the form, the port fields included, holds a profile that can connect. */
  boolean formValid() {
    return pastedError == null
        && editing.valid()
        && !portTyped()
        && !sshPortTyped()
        && editing.value().problems().isEmpty();
  }

  /** Whether the port field holds a text that is no port, which the user typed. */
  private boolean portTyped() {
    return editing.at(PORT).draft().error() != null;
  }

  private boolean sshPortTyped() {
    return editing.value().ssh().enabled() && editing.at(SSH_PORT).draft().error() != null;
  }

  /** The connection id this dialog creates or edits. */
  UUID connectionId() {
    return editing.value().id();
  }

  /**
   * Saves secrets where the user wants them, then the profile, and closes; a failure keeps it
   * open. Secrets already kept move when the user changes where: into the keyring from this
   * session, or out of the keyring into this session.
   */
  void save(State s) {
    if (!ready()) {
      triedToSave = true;
      return;
    }
    var profile = editing.value();
    var id = profile.id();
    // The consoles and agents ask first, before anything is written, so that Cancel leaves it all
    // as it was; then they start nothing until the save is done.
    if (guardBeforeSave(s, profile, id)) {
      return;
    }
    var secrets = s.secrets();
    var plan = planSecrets(s, profile, secrets);
    keyringError = null;
    if (!plan.needsKeyring()) {
      finishSave(s, profile, plan.session(), false, false, false);
      return;
    }
    move(s, profile, secrets, plan);
  }

  private SecretPlan planSecrets(State s, ConnectionProfile profile, SecretStore secrets) {
    var orig = editing.original();
    var id = profile.id();
    boolean keep = savePassword && secrets != null;
    boolean sameSsh = sameSshLogin();
    boolean useSsh = profile.ssh().enabled();
    boolean useTls = profile.tls() != Tls.OFF && profile.tlsConfig().hasClientCert();
    boolean origTls = orig.tls() != Tls.OFF && orig.tlsConfig().hasClientCert();
    var db = planSlot(
        keep,
        !profile.provider().fileBased(),
        secrets != null,
        holds(),
        mayHold(),
        password,
        () -> s.rememberedCopy(id));
    var ssh = planSlot(
        keep,
        useSsh,
        secrets != null,
        sameSsh && sshSecretStored,
        sameSsh && (sshSecretStored || lookupUnknown()),
        sshSecret,
        () -> sameSsh ? s.rememberedSshSecretCopy(id) : null);
    var tls = planSlot(
        keep,
        useTls,
        secrets != null,
        tlsPassphraseStored,
        tlsPassphraseStored || lookupUnknown() && origTls,
        tlsPassphrase,
        () -> s.rememberedTlsPassphraseCopy(id));
    return new SecretPlan(
        new SecretBatch(db.put(), ssh.put(), tls.put()),
        db.delete(),
        ssh.delete() || !sameSsh && secrets != null && orig.ssh().enabled(),
        tls.delete(),
        useSsh && sameSsh,
        useTls,
        new SecretBatch(db.session(), ssh.session(), tls.session()));
  }

  private record SlotPlan(char[] put, boolean delete, char[] session) {}

  private static SlotPlan planSlot(
      boolean keep,
      boolean active,
      boolean hasKeyring,
      boolean storedInKeyring,
      boolean mayExistInKeyring,
      String typedText,
      java.util.function.Supplier<char[]> remembered) {
    char[] typed = active && !typedText.isEmpty() ? typedText.toCharArray() : null;
    boolean storeInKeyring = keep && active;
    char[] put = storeInKeyring ? toKeyring(typed, storedInKeyring, remembered).orElse(null) : null;
    boolean delete = !storeInKeyring && hasKeyring && mayExistInKeyring;
    char[] session = storeInKeyring ? null : typed;
    return new SlotPlan(put, delete, session);
  }

  private static Optional<char[]> toKeyring(
      char[] typed, boolean stored, java.util.function.Supplier<char[]> remembered) {
    if (typed != null) {
      return Optional.of(typed);
    }
    return stored ? Optional.empty() : Optional.ofNullable(remembered.get());
  }

  /**
   * Applies the planned keyring stores/deletes and then saves the profile; a failure keeps the
   * dialog open.
   */
  private void move(State s, ConnectionProfile profile, SecretStore secrets, SecretPlan plan) {
    var original = editing.original();
    var work = s.app.background(
        "move a password",
        () -> applyKeyring(secrets, original, profile, plan),
        old -> moved(s, profile, plan, old),
        error -> notMoved(s, plan, error));
    var changing = new Change.Changing(work, false, plan.session());
    change = changing;
    s.app.after(State.KEYRING_SECONDS, () -> {
      if (change == changing) { // a late patience of an earlier change is dropped
        change = new Change.Changing(work, true, plan.session());
        if (s.guard.quitting()) {
          giveUp(s); // closing never waits for a keyring that does not answer
        }
      }
    });
  }

  private static SecretBatch applyKeyring(
      SecretStore secrets, ConnectionProfile original, ConnectionProfile profile, SecretPlan plan)
      throws IOException {
    var id = profile.id();
    char[] oldDb = null;
    char[] oldSsh = null;
    char[] oldTls = null;
    try {
      storeIfPresent(secrets, SecretKeys.databasePassword(id), plan.put().db());
      if (plan.deleteDb()) {
        oldDb = profile.provider().fileBased()
            ? deleteOnly(secrets, id)
            : takeOut(secrets, id, plan.session().db());
      }
      storeIfPresent(secrets, SecretKeys.sshSecret(profile), plan.put().ssh());
      if (plan.deleteSsh()) {
        oldSsh = plan.keepSsh()
            ? takeOut(secrets, SecretKeys.sshSecret(original), plan.session().ssh())
            : deleteOnly(secrets, SecretKeys.sshSecret(original));
      }
      storeIfPresent(secrets, SecretKeys.tlsPassphrase(id), plan.put().tls());
      if (plan.deleteTls()) {
        oldTls = plan.keepTls()
            ? takeOut(secrets, SecretKeys.tlsPassphrase(id), plan.session().tls())
            : deleteOnly(secrets, SecretKeys.tlsPassphrase(id));
      }
      return new SecretBatch(oldDb, oldSsh, oldTls);
    } catch (IOException | RuntimeException e) {
      new SecretBatch(oldDb, oldSsh, oldTls).wipe();
      throw e;
    } finally {
      plan.put().wipe();
    }
  }

  private static void storeIfPresent(SecretStore secrets, UUID key, char[] put) throws IOException {
    if (put != null) {
      secrets.store(key, put);
    }
  }

  private static char[] deleteOnly(SecretStore secrets, UUID key) throws IOException {
    secrets.delete(key);
    return new char[0];
  }

  /**
   * Deletes the keyring's secret, and gives back the one it held where none was typed, for this
   * session to keep; empty when none was kept.
   */
  private static char[] takeOut(SecretStore secrets, UUID key, char[] typed) throws IOException {
    char[] old = typed == null ? secrets.read(key).orElse(null) : null;
    try {
      secrets.delete(key);
    } catch (IOException e) {
      if (old != null) {
        Arrays.fill(old, '\0');
      }
      throw e;
    }
    return old == null ? new char[0] : old;
  }

  /** The keyring did as asked: the profile is saved, with the secrets this session keeps. */
  private void moved(State s, ConnectionProfile profile, SecretPlan plan, SecretBatch old) {
    boolean dbInKeyring = !plan.deleteDb() && (plan.put().db() != null || holds());
    boolean sshInKeyring =
        plan.put().ssh() != null || !plan.deleteSsh() && sameSshLogin() && sshSecretStored;
    boolean tlsInKeyring = !plan.deleteTls() && (plan.put().tls() != null || tlsPassphraseStored);
    passwordLookup = new Lookup.Known(dbInKeyring);
    sshSecretStored = sshInKeyring;
    tlsPassphraseStored = tlsInKeyring;
    var session = new SecretBatch(
        pickSession(plan.deleteDb(), plan.session().db(), old.db()).orElse(null),
        pickSession(plan.deleteSsh() && plan.keepSsh(), plan.session().ssh(), old.ssh())
            .orElse(null),
        pickSession(plan.deleteTls() && plan.keepTls(), plan.session().tls(), old.tls())
            .orElse(null));
    finishSave(s, profile, session, dbInKeyring, sshInKeyring, tlsInKeyring);
  }

  private static Optional<char[]> pickSession(boolean tookOut, char[] typed, char[] old) {
    if (typed != null) {
      if (old != null) {
        Arrays.fill(old, '\0');
      }
      return Optional.of(typed);
    }
    if (tookOut && old != null && old.length > 0) {
      return Optional.of(old);
    }
    if (old != null) {
      Arrays.fill(old, '\0');
    }
    return Optional.empty();
  }

  /** The keyring failed: nothing is saved, and the dialog says what it answered. */
  private void notMoved(State s, SecretPlan plan, Exception error) {
    change = new Change.None();
    s.guard.drop(act);
    keyringError = State.messageOf(error);
    plan.session().wipe();
    s.keyringFailed();
  }

  private void finishSave(
      State s,
      ConnectionProfile profile,
      SecretBatch session,
      boolean dbInKeyring,
      boolean sshInKeyring,
      boolean tlsInKeyring) {
    change = new Change.None();
    var id = profile.id();
    if (session.db() != null) {
      s.rememberPassword(id, session.db());
    } else if (dbInKeyring || profile.provider().fileBased()) {
      s.forgetPassword(id);
    }
    if (session.ssh() != null) {
      s.rememberSshSecret(id, session.ssh());
    } else if (sshInKeyring || !profile.ssh().enabled() || !sameSshLogin()) {
      s.forgetSshSecret(id);
    }
    if (session.tls() != null) {
      s.rememberTlsPassphrase(id, session.tls());
    } else if (tlsInKeyring || profile.tls() == Tls.OFF || !profile.tlsConfig().hasClientCert()) {
      s.forgetTlsPassphrase(id);
    }
    apply(s, profile);
  }

  static final String GAVE_UP =
      "The system keyring did not answer, and the save was given up: whether it holds the password"
          + " now, the old one or the new, is not known. The connection was not saved. What is"
          + " asked of the keyring next waits until it has answered this.";

  static final String BEHIND =
      " An earlier request to it that was given up has not ended yet: this one waits behind it.";

  /**
   * Cancel once the keyring has not answered for a while: the change of the keyring is given up,
   * whatever it did, and so is the save; the dialog stays and says what that leaves.
   */
  void giveUp(State s) {
    if (!(change instanceof Change.Changing(var work, var slow, var held)) || !slow) {
      return;
    }
    s.keyringWorker.cancel(work); // before the read below: its delete is queued before, or never
    change = new Change.None();
    passwordLookup = new Lookup.Unknown(); // not known now, and asked again before it counts
    if (held != null) {
      held.wipe();
    }
    keyringError = GAVE_UP;
    s.guard.drop(act);
    s.keyringFailed();
    lookUp(s); // queued behind the change given up: what the keyring holds once it has answered
  }

  static final String SAVED = "the changed connection is saved";

  /** Puts the profile in place and closes; its consoles were locked since their answers. */
  private void apply(State s, ConnectionProfile profile) {
    s.guard.drop(act);
    clearSecrets();
    probe.close();
    versions.close();
    s.dialogs.dialog = null;
    s.put(profile);
  }

  private boolean guardBeforeSave(State s, ConnectionProfile profile, UUID id) {
    if (ends(s, profile)) {
      return s.guard.asks(s, act, SAVED, s.sessions(id), () -> save(s))
          || !s.guard.lock(s, act, State.name(profile) + " is being saved", Set.of(id));
    }
    if (lowersAgents(s, profile) && s.agents.on(id)) {
      return s.guard.asks(
              s,
              act,
              State.name(profile) + "'s agent access is lowered",
              List.of(s.agents),
              () -> save(s))
          || !s.guard.lock(s, act, State.name(profile) + " is being saved", Set.of(id));
    }
    return false;
  }

  /** Whether saving the profile lowers its Agents exposure (e.g. Read and write to Read only). */
  private static boolean lowersAgents(State s, ConnectionProfile profile) {
    var before = s.profile(profile.id());
    return before != null
        && profile.agentAccess().ordinal() < before.agentAccess().ordinal();
  }

  /** Whether saving the profile ends its consoles' sessions: a change other than color or agents. */
  private static boolean ends(State s, ConnectionProfile profile) {
    var before = s.profile(profile.id());
    return before != null
        && !before
            .withColor(profile.color())
            .withAgentAccess(profile.agentAccess())
            .withAgentAutoApprove(profile.agentAutoApprove())
            .equals(profile);
  }

  /** Cancel and Escape: closes, after asking when there are changes. */
  void cancel(State s) {
    switch (change) {
      case Change.Changing _ -> giveUp(s); // only once the keyring has kept it waiting
      case Change.None _ -> {
        if (changed()) {
          over = Over.DISCARDING;
        } else {
          close(s);
        }
      }
    }
  }

  private void clearSecrets() {
    password = "";
    sshSecret = "";
    tlsPassphrase = "";
  }

  void close(State s) {
    s.guard.drop(act); // the way out a Save asked for goes with the dialog
    colorPopover.close();
    if (passwordLookup instanceof Lookup.Asking a) {
      a.work().cancel();
    }
    probe.close();
    versions.close();
    over = Over.NONE;
    clearSecrets();
    s.dialogs.dialog = null;
  }

  // Writes that let another field follow, as long as the user has not set that one by hand.

  private void changeProvider(State s, Provider provider) {
    if (provider == editing.value().provider()) {
      return;
    }
    pastedNote = null;
    pastedError = null;
    var old = editing.value().provider();
    boolean changeEndpoint = provider.fileBased()
        || old.fileBased()
        || provider.usesDatabaseUrl()
        || old.usesDatabaseUrl();
    editing.at(PROVIDER).set(provider);
    if (provider.usesDatabaseUrl() || old.usesDatabaseUrl()) {
      editing.at(USER).set(provider.traits().defaultUser());
    }
    if (changeEndpoint) {
      editing.at(HOST).set("");
      editing.at(DATABASE).set("");
      editing.at(PORT).draft().clear();
      editing.at(TLS).set(ConnectionProfile.tlsByDefault(""));
      editing.at(TLS_CONFIG).set(TlsConfig.NONE);
      editing.at(SSH).set(SshConfig.OFF);
      editing.at(SSH_PORT).draft().clear();
      portByHand = false;
      tlsByHand = false;
      hostTyped = false;
      sshHostTyped = false;
      sshUserTyped = false;
      sshKeyTyped = false;
      password("");
      sshSecret("");
      tlsPassphrase("");
    }
    editing.at(DRIVER_VERSION).set(null); // a version of the other kind's driver
    if (provider.traits() instanceof Dialect) {
      changeSrv(false);
      editing.at(AUTH_DATABASE).set("");
    }
    if (!portByHand && !portTyped()) {
      editing.at(PORT).set(provider.defaultPort());
    }
    probe.stop(); // a test or a download is for the driver of the other kind
    driver(s);
  }

  private void changePort(Integer port) {
    portByHand = true;
    editing.at(PORT).set(port);
  }

  private void changeHost(State s, String text) {
    pastedNote = null;
    pastedError = null;
    Optional<ConnectionPaste> paste;
    try {
      paste = ConnectionPaste.parse(
          editing.value().host(), text, () -> s.app.clipboard().read());
    } catch (IllegalArgumentException e) {
      pastedError = e.getMessage();
      return;
    }
    if (paste.isPresent()) {
      apply(s, paste.get());
      return;
    }
    hostTyped = true;
    editing.at(HOST).set(text);
    if (!tlsByHand) {
      editing.at(TLS).set(tlsByDefault(editing.value()));
    }
  }

  private void apply(State s, ConnectionPaste paste) {
    changeProvider(s, paste.provider());
    var cs = paste.value();
    hostTyped = true;
    editing.at(HOST).set(cs.host());
    editing.at(PORT).draft().clear();
    changePort(cs.port());
    changeSrv(cs.srv());
    changeTls(cs.tls());
    editing.at(USER).set(cs.user());
    editing.at(DATABASE).set(cs.database());
    editing.at(AUTH_DATABASE).set(cs.authDatabase());
    password(cs.password()); // an earlier string's password is not this server's
    pastedError = null;
    pastedNote = paste.note();
  }

  private void changeSrv(boolean srv) {
    editing.at(SRV).set(srv);
    if (srv) {
      editing.at(PORT).draft().clear(); // hidden now: a text that is no port keeps nothing back
    }
    if (!tlsByHand) {
      editing.at(TLS).set(tlsByDefault(editing.value()));
    }
  }

  // On with SRV, as the driver turns it on for mongodb+srv://, whatever the host.
  private static Tls tlsByDefault(ConnectionProfile p) {
    return p.srv() ? Tls.ENCRYPTED : ConnectionProfile.tlsByDefault(p.host());
  }

  private void password(String password) {
    this.password = password;
    passwordEdits++;
  }

  private void sshSecret(String secret) {
    this.sshSecret = secret;
    sshSecretEdits++;
  }

  private void tlsPassphrase(String passphrase) {
    this.tlsPassphrase = passphrase;
    tlsPassphraseEdits++;
  }

  /** The text field, with the look of an error where a test's failure concerns it too. */
  private El marked(Probe.At at, El field) {
    return probe.marks(at) ? TextField.invalid(field) : field;
  }

  private static String or(String first, String second) {
    return first != null ? first : second;
  }

  private void changeTls(Tls tls) {
    tlsByHand = true;
    editing.at(TLS).set(tls);
  }

  static String tlsLabel(Tls tls) {
    return switch (tls) {
      case OFF -> "Off";
      case ENCRYPTED -> "Encrypted, any certificate";
      case VERIFIED -> "Encrypted and verified";
    };
  }

  /** Off where the host is not one that is off by default: on a network others may listen to. */
  private static String tlsWarning(ConnectionProfile p) {
    if (p.provider().usesDatabaseUrl()) {
      return p.host().startsWith("tcp://") || p.host().startsWith("jdbc:h2:tcp://")
          ? "TCP sends data unencrypted. Use ssl:// for a TLS server."
          : null;
    }
    return !p.provider().fileBased()
            && p.tls() == Tls.OFF
            && !p.host().isBlank()
            && tlsByDefault(p) != Tls.OFF
        ? "Password and data go over the network unencrypted."
        : null;
  }

  /** What keeps the profile from connecting, in words for the field it concerns. */
  private static String text(ConnectionProfile.Problem problem) {
    return switch (problem) {
      case DATABASE_URL_INVALID ->
        "Enter a file path or named H2 URL without settings. Read-only requires a local file.";
      case FILE_PATH_INVALID -> "Choose a database file or enter its full path.";
      case HOST_MISSING -> "Enter the server's name or address.";
      case HOST_INVALID -> "Enter one host name or IP address, without port or protocol.";
      case PORT_OUT_OF_RANGE -> "Enter a port from 1 to 65535.";
      case DATABASE_HAS_NUL, USER_HAS_NUL, SSH_USER_HAS_NUL -> "Remove the NUL character.";
      case DATABASE_NAME_INVALID, AUTH_DATABASE_NAME_INVALID ->
        "Use a name of fewer than 64 bytes, without spaces or any of / \\ . \" $";
      case TLS_CA_CERT_INVALID -> "Choose a valid CA certificate file path.";
      case TLS_CLIENT_CERT_MISSING ->
        "Choose a client certificate file when a client private key is set.";
      case TLS_CLIENT_CERT_INVALID -> "Choose a valid client certificate file path.";
      case TLS_CLIENT_KEY_INVALID -> "Choose a valid client private key file path.";
      case SSH_HOST_MISSING -> "Enter the SSH host name or IP address.";
      case SSH_HOST_INVALID -> "Enter one SSH host name or IP address, without port or protocol.";
      case SSH_PORT_OUT_OF_RANGE -> "Enter an SSH port from 1 to 65535.";
      case SSH_USER_MISSING -> "Enter the SSH user name.";
      case SSH_KEY_FILE_MISSING -> "Choose an SSH private key file.";
      case SSH_KEY_FILE_INVALID -> "Choose a valid SSH private key file path.";
      case SSH_KNOWN_HOSTS_INVALID ->
        "Choose a valid known_hosts file path, or leave blank for ~/.ssh/known_hosts.";
      case SSH_WITH_SRV -> "SSH tunnels cannot be combined with MongoDB SRV discovery.";
    };
  }

  private String error(Set<ConnectionProfile.Problem> problems, ConnectionProfile.Field field) {
    for (var problem : problems) {
      if (problem.field() == field && showProblem(problem)) {
        return text(problem);
      }
    }
    return null;
  }

  private boolean showProblem(ConnectionProfile.Problem problem) {
    return switch (problem) {
      case HOST_MISSING -> hostTyped || triedToSave;
      case SSH_HOST_MISSING -> sshHostTyped || triedToSave;
      case SSH_USER_MISSING -> sshUserTyped || triedToSave;
      case SSH_KEY_FILE_MISSING -> sshKeyTyped || triedToSave;
      default -> true;
    };
  }

  /** Why the password cannot be saved, or what happens to it when it is not; null for nothing. */
  private String keyringNote(State s) {
    if (s.keyring == null) {
      return "Looking for the system keyring…";
    }
    if (s.keyring instanceof Keyring.Unavailable unavailable) {
      return switch (unavailable.reason()) {
            case UNSUPPORTED_PLATFORM -> "This system has no keyring that HooriDB can use.";
            case LIBRARY_NOT_FOUND -> "The keyring library, libsecret, is not installed.";
            case NO_SERVICE -> "No keyring service, such as GNOME Keyring or KWallet, is running.";
          }
          + " The password is kept until HooriDB closes.";
    }
    return switch (passwordLookup) {
      case Lookup.Asking _ -> "Looking for a saved password…";
      case Lookup.NotAsked _, Lookup.Unknown _ ->
        "Whether the system keyring holds a password for this connection is not known.";
      case Lookup.Known _ -> savePassword ? null : "The password is kept until HooriDB closes.";
    };
  }

  El view(State s) {
    Theme t = Theme.CURRENT.get();
    var p = editing.value();
    // Nothing changes while a Save waits for a console's answer or the keyring: it saves the form.
    boolean open = !changing() && !s.guard.pends(act);
    El save = button(
        PRIMARY, "Save", () -> save(s), Button.options().state(buttonState(changing(), ready())));
    El cancel = button(SECONDARY, "Cancel", cancelAction(s));
    var window = s.app.windows().of(s.app);
    // Leave room for the dialog's margin, border and padding on both sides.
    boolean sidebar = window == null
        || window.width()
            >= SIDEBAR_FORM_WIDTH + 4 * t.space().xl() + 2 * t.size().stroke();
    El tabContent = switch (page) {
      case GENERAL -> generalTab(s, open, sidebar);
      case SECURITY -> securityTab(s, open);
      case SSH -> sshTab(s, open);
      case DRIVER -> driverTab(s, open);
    };
    El tabs = Tabs.tabs(
            TABS,
            page.ordinal(),
            open ? i -> selectPage(s, Page.values()[i]) : null,
            null,
            tabContent,
            Tabs.options().variant(Tabs.Variant.LINE))
        .key("pages")
        .wFull()
        .minSize(0, (sidebar ? 11 : 12) * t.size().control());
    El content = col()
        .w(sidebar ? SIDEBAR_FORM_WIDTH : width())
        .gap(t.space().l())
        .child(tabs)
        // Enter while Save cannot go shows what keeps it, the empty host too.
        .onKey(k -> {
          if (k.name().equals("Enter") && k.modifiers() == 0 && !ready()) {
            triedToSave = true;
            return true;
          }
          return false;
        });
    notes(s, content);
    El test = button(
        SECONDARY,
        "Test connection",
        () -> probe.test(s),
        Button.options().state(buttonState(probe.running(), probe.canTest(s))));
    var options = Dialog.options().start(test).trailing(badges(p)).defaultButton(save);
    if (p.color() != null) {
      options = options.leading(ConnectionColors.mark(p.color()));
    }
    return Dialog.dialog(
        isNew ? "New connection" : "Edit connection",
        content,
        List.of(cancel, save),
        () -> cancel(s),
        options);
  }

  /** Title badges for TLS, SSH, Read-only and YOLO while each is on. */
  private static El[] badges(ConnectionProfile p) {
    El tlsBadge = switch (p.tls()) {
      case OFF -> null;
      case VERIFIED -> Badge.badge(Badge.Kind.SUCCESS, "TLS");
      case ENCRYPTED -> Badge.badge(Badge.Kind.WARNING, "TLS unverified");
    };
    El sshBadge = null;
    if (p.ssh().enabled()) {
      sshBadge = p.ssh().hostKey() == SshConfig.HostKey.VERIFY
          ? Badge.badge(Badge.Kind.NEUTRAL, "SSH")
          : Badge.badge(Badge.Kind.WARNING, "SSH unverified");
    }
    El readOnlyBadge = p.readOnly() ? Badge.badge(Badge.Kind.NEUTRAL, READ_ONLY_LABEL) : null;
    El yoloBadge = p.agentAccess() != AgentAccess.OFF && p.agentAutoApprove()
        ? Badge.badge(Badge.Kind.DANGER, "YOLO")
        : null;
    return new El[] {tlsBadge, sshBadge, readOnlyBadge, yoloBadge};
  }

  /** Keep the fields on the same focus path when the provider list moves above them. */
  private El generalTab(State s, boolean open, boolean sidebar) {
    Theme t = Theme.CURRENT.get();
    var location = Form.group(null, where(s, open));
    var login = editing.value().provider().fileBased()
        ? null
        : Form.group(null, login(s, open)).divided();
    El body = col().wFull().key("page-general").padding(14, 0, 0, 0).gap(14);
    El details = row().key("details").gap(t.space().xl()).wFull().align(Style.Align.START);
    if (sidebar) {
      String warning = driverWarning(s);
      details
          .child(providerList(s, open).warningMessage(warning))
          .child(El.el().w(t.size().stroke()).hFull().fill(t.border().subtle()));
      if (warning != null) {
        body.child(Callout.callout(Callout.Kind.WARNING, warning));
      }
    } else {
      body.child(
          Form.form(Form.Labels.BESIDE, Form.labelWidth(location, login), typeField(s, open)));
    }
    return body.child(details.child(Form.form(Form.Labels.BESIDE, location, login)
        .key("fields")
        .minSize(0, 0)
        .grow(1)));
  }

  /** While resizing, hand focus from the combo box (including its open filter) to the selection. */
  private El providerList(State s, boolean open) {
    El focused = s.app.focused();
    boolean focus = providerBox.isOpen() || focused != null && "type".equals(focused.key());
    providerBox.close();
    El list = col().key("type").role("group").label("Type").w(139).gap(5);
    for (var provider : PROVIDERS) {
      El button = providerButton(provider, open ? () -> changeProvider(s, provider) : null);
      if (focus && provider == editing.value().provider()) {
        button.autofocus();
      }
      list.child(button);
    }
    return list;
  }

  private El providerButton(Provider provider, Runnable select) {
    Theme t = Theme.CURRENT.get();
    boolean active = provider == editing.value().provider();
    int base = t.surface().panel();
    boolean light = Colors.lightness(base) > 50;
    int edge = t.accent().edge();
    int fill = active ? Colors.mix(base, edge, light ? .14 : .067) : base;
    int text = t.text().primary();
    if (active) {
      text = Colors.contrast(edge, fill) >= 4.5 ? edge : Colors.mix(edge, text, .38);
    }
    El button = row()
        .key(PROVIDER_KEY + provider.name())
        .align(Style.Align.CENTER)
        .wFull()
        .h(39)
        .padding(0, 10)
        .gap(10)
        .radius(9)
        .fill(fill)
        .child(Icon.icon(Logos.plain(provider), Icon.Variant.NORMAL, 21)
            .color(active ? logoColor(provider, light) : t.text().muted()))
        .child(label(active ? Label.Variant.STRONG : Label.Variant.NORMAL, provider.displayName())
            .fontSize(13.5f)
            .color(text));
    Card.pressable(button, provider.displayName(), active, select);
    if (active) {
      button.border(t.size().stroke(), Colors.mix(base, edge, light ? .84 : .58));
    }
    return button;
  }

  /** Only the selected logo keeps its own hue. The selection follows the window's accent. */
  private static int logoColor(Provider provider, boolean light) {
    return Colors.rgb(
        switch (provider) {
          case POSTGRESQL -> light ? 0x34659a : 0x8ebcf6;
          case MARIADB -> light ? 0x963b56 : 0xf2a4b9;
          case MYSQL -> light ? 0x6651a4 : 0xb9a7f8;
          case MONGODB -> light ? 0x207449 : 0x6fd8a3;
          case SQLITE -> light ? 0x007284 : 0x68d2ea;
          case H2 -> light ? 0x975909 : 0xe7bd78;
        });
  }

  /** TLS, custom certificates, Read-only, Agents and YOLO in one tab. */
  private El securityTab(State s, boolean open) {
    Theme t = Theme.CURRENT.get();
    var p = editing.value();
    if (p.provider().fileBased() || p.provider().usesDatabaseUrl()) {
      return col()
          .wFull()
          .key("page-security")
          .padding(t.space().l(), 0, 0, 0)
          .child(Group.group(Group.switchRow(
                  READ_ONLY_LABEL,
                  p.provider().usesDatabaseUrl()
                      ? "Available for existing local database files only."
                      : "Open the database file for reading only.",
                  Prop.of(() -> p.readOnly(), open ? v -> editing.at(READ_ONLY).set(v) : null))
              .key("read-only")));
    }
    String tlsError = probe.error(Probe.At.TLS);
    String tlsWarn = tlsError == null ? tlsWarning(p) : null;
    El tlsControl = Select.select(
            List.of(Tls.values()),
            p.tls(),
            ConnectionDialog::tlsLabel,
            tlsMenu,
            open ? this::changeTls : null)
        .key("tls");
    if (tlsError != null) {
      tlsControl.invalid(true).errorMessage(tlsError);
    } else if (tlsWarn != null) {
      tlsControl.warningMessage(tlsWarn);
    }
    String readOnlyHelp = switch (p.provider().traits()) {
      case Dialect _ ->
        "The server keeps the session read-only and refuses writes or schema changes.";
      case DocumentDialect _ ->
        "Only read commands are sent; inserts, updates and deletes are refused.";
    };
    El readOnly = Group.switchRow(
            READ_ONLY_LABEL,
            readOnlyHelp,
            Prop.of(() -> p.readOnly(), open ? v -> editing.at(READ_ONLY).set(v) : null))
        .key("read-only");
    var choices = p.readOnly()
        ? List.of(AgentAccess.OFF, AgentAccess.READ_ONLY)
        : List.of(AgentAccess.values());
    El agentsControl = Segmented.segmented(
            choices,
            p.agentAccess(),
            ConnectionDialog::agentAccessLabel,
            open ? v -> editing.at(AGENT_ACCESS).set(v) : null)
        .key("agents")
        .label("Agents");
    El body = col()
        .wFull()
        .key("page-security")
        .padding(t.space().l(), 0, 0, 0)
        .gap(t.space().m())
        .child(Group.group(
            Group.row("TLS", null, tlsControl),
            readOnly,
            Group.row("Agents", null, agentsControl),
            yoloRow(p, open)));
    if (p.tls() != Tls.OFF) {
      body.child(Form.form(Form.Labels.BESIDE, tlsCertEntries(s, open, p)));
    }
    return body;
  }

  private void updateTlsConfig(UnaryOperator<TlsConfig> update) {
    editing.at(TLS_CONFIG).set(update.apply(editing.value().tlsConfig()));
  }

  boolean sameSshLogin() {
    return !isNew
        && editing.original().ssh().enabled()
        && SecretKeys.sshSecret(editing.original()).equals(SecretKeys.sshSecret(editing.value()));
  }

  private void updateSsh(UnaryOperator<SshConfig> update) {
    var before = editing.value();
    editing.at(SSH).set(update.apply(before.ssh()));
    if (!SecretKeys.sshSecret(before).equals(SecretKeys.sshSecret(editing.value()))) {
      sshSecret("");
      sshSecretRevealed = false;
    }
  }

  private Form.Entry[] tlsCertEntries(State s, boolean open, ConnectionProfile p) {
    var cfg = p.tlsConfig();
    var problems = p.problems();
    var tlsConfigError = probe.error(Probe.At.TLS_CONFIG);
    var entries = new ArrayList<Form.Entry>();
    if (p.tls() == Tls.VERIFIED) {
      entries.add(field(
              "CA certificate",
              pathControl(
                  s,
                  open,
                  "tls-ca-cert",
                  cfg.caCert(),
                  "System trust store by default (PEM or DER)",
                  "Choose CA certificate",
                  "Certificates",
                  new String[] {"pem", "crt", "cer", "der"},
                  v -> updateTlsConfig(c -> c.withCaCert(v))))
          .error(or(
              error(problems, ConnectionProfile.Field.TLS_CA_CERT),
              cfg.hasClientCert() ? null : tlsConfigError)));
    }
    entries.add(field(
            "Client certificate",
            pathControl(
                s,
                open,
                "tls-client-cert",
                cfg.clientCert(),
                "Optional (PEM or PKCS#12 .p12/.pfx)",
                "Choose client certificate",
                "Certificates",
                new String[] {"pem", "crt", "cer", "p12", "pfx"},
                v -> updateTlsConfig(c -> c.withClientCert(v))))
        .error(or(error(problems, ConnectionProfile.Field.TLS_CLIENT_CERT), tlsConfigError)));
    entries.add(field(
            "Client private key",
            pathControl(
                s,
                open,
                "tls-client-key",
                cfg.clientKey(),
                "Optional for PKCS#12 or combined PEM",
                "Choose client private key",
                "Private keys",
                new String[] {"pem", "key", "der"},
                v -> updateTlsConfig(c -> c.withClientKey(v))))
        .error(error(problems, ConnectionProfile.Field.TLS_CLIENT_KEY)));
    if (cfg.hasClientCert() || cfg.hasClientKey()) {
      entries.add(field(
              "Key passphrase",
              revealable(
                      passwordField(
                              Prop.of(() -> tlsPassphrase, open ? this::tlsPassphrase : null),
                              secretPlaceholder(
                                  tlsPassphraseStored,
                                  !isNew
                                      && s.remembersTlsPassphrase(
                                          editing.original().id()),
                                  OPTIONAL_LABEL))
                          .key("tls-passphrase")
                          .wFull(),
                      tlsPassphraseRevealed,
                      () -> tlsPassphraseRevealed = !tlsPassphraseRevealed)
                  .wFull())
          .error(tlsConfigError));
    }
    return entries.toArray(Form.Entry[]::new);
  }

  /** SSH tunnel settings: bastion host, authentication, and known_hosts verification. */
  private El sshTab(State s, boolean open) {
    Theme t = Theme.CURRENT.get();
    var p = editing.value();
    if (p.provider().fileBased() || p.provider().usesDatabaseUrl()) {
      return col()
          .wFull()
          .key("page-ssh")
          .padding(t.space().l(), 0, 0, 0)
          .child(Callout.callout(
              Callout.Kind.INFO, "SSH tunnels are available for network servers only.", null));
    }
    var ssh = p.ssh();
    var srvError = p.problems().contains(ConnectionProfile.Problem.SSH_WITH_SRV)
        ? text(ConnectionProfile.Problem.SSH_WITH_SRV)
        : null;
    El toggle = Group.switchRow(
            "Use SSH tunnel",
            "Forward the database connection through an SSH bastion host.",
            Prop.of(() -> ssh.enabled(), open ? this::toggleSsh : null))
        .key("ssh-enabled");
    if (srvError != null) {
      toggle.invalid(true).errorMessage(srvError);
    }
    El body = col()
        .wFull()
        .key("page-ssh")
        .padding(t.space().l(), 0, 0, 0)
        .gap(t.space().m())
        .child(Group.group(toggle));
    if (p.srv()) {
      body.child(Callout.callout(
          Callout.Kind.WARNING,
          "SSH tunnels cannot be combined with MongoDB SRV discovery.",
          "Turn off Servers from DNS on General to connect through an SSH tunnel."));
    }
    if (ssh.enabled()) {
      body.child(Form.form(Form.Labels.BESIDE, sshEntries(s, open, p)));
    }
    return body;
  }

  private void toggleSsh(boolean enabled) {
    updateSsh(s -> s.withEnabled(enabled));
    if (!enabled) {
      editing.at(SSH_PORT).draft().clear();
    }
  }

  private Form.Entry[] sshEntries(State s, boolean open, ConnectionProfile p) {
    Theme t = Theme.CURRENT.get();
    var ssh = p.ssh();
    var problems = p.problems();
    var entries = new ArrayList<Form.Entry>();
    entries.add(Form.row(
        field(
                "SSH host",
                marked(
                    Probe.At.SSH_HOST,
                    textField(
                            ssh.host(),
                            "Bastion host name or IP",
                            open
                                ? v -> {
                                  sshHostTyped = true;
                                  updateSsh(cur -> cur.withHost(v));
                                }
                                : null)
                        .key("ssh-host")
                        .wFull()))
            .required()
            .grow()
            .error(or(
                error(problems, ConnectionProfile.Field.SSH_HOST), probe.error(Probe.At.SSH_HOST))),
        field(
                "Port",
                valueField(
                        Format.INTEGER,
                        ssh.port(),
                        String.valueOf(SshConfig.DEFAULT_PORT),
                        editing.at(SSH_PORT).draft(),
                        open ? v -> updateSsh(cur -> cur.withPort(v)) : null)
                    .key("ssh-port")
                    .maxLength(5)
                    .w(3 * t.size().control()))
            .required()
            .error(or(
                error(problems, ConnectionProfile.Field.SSH_PORT),
                probe.error(Probe.At.SSH_PORT)))));
    entries.add(field(
            "SSH user",
            marked(
                Probe.At.SSH_USER,
                textField(
                        ssh.user(),
                        "User name",
                        open
                            ? v -> {
                              sshUserTyped = true;
                              updateSsh(cur -> cur.withUser(v));
                            }
                            : null)
                    .key("ssh-user")
                    .wFull()))
        .required()
        .error(
            or(error(problems, ConnectionProfile.Field.SSH_USER), probe.error(Probe.At.SSH_USER))));
    entries.add(field(
        "Authentication",
        Segmented.segmented(
                List.of(SshConfig.Auth.values()),
                ssh.auth(),
                ConnectionDialog::sshAuthLabel,
                open ? v -> updateSsh(cur -> cur.withAuth(v)) : null)
            .key("ssh-auth")
            .label("SSH authentication")));
    addSshAuthEntries(s, open, ssh, problems, entries);
    addSshHostKeyEntries(s, open, ssh, problems, entries);
    return entries.toArray(Form.Entry[]::new);
  }

  private void addSshAuthEntries(
      State s,
      boolean open,
      SshConfig ssh,
      Set<ConnectionProfile.Problem> problems,
      List<Form.Entry> entries) {
    var placeholder = secretPlaceholder(
        sameSshLogin() && sshSecretStored,
        sameSshLogin() && s.remembersSshSecret(editing.original().id()),
        ssh.auth() == SshConfig.Auth.KEY ? OPTIONAL_LABEL : null);
    if (ssh.auth() == SshConfig.Auth.KEY) {
      entries.add(field(
              "Private key",
              pathControl(
                  s,
                  open,
                  "ssh-key-file",
                  ssh.keyFile(),
                  "Path to private key (OpenSSH, PEM, Ed25519, RSA)",
                  "Choose SSH private key",
                  "SSH private keys",
                  new String[] {"*"},
                  v -> {
                    sshKeyTyped = true;
                    updateSsh(cur -> cur.withKeyFile(v));
                  }))
          .required()
          .error(or(
              error(problems, ConnectionProfile.Field.SSH_KEY_FILE),
              probe.error(Probe.At.SSH_AUTH))));
    }
    entries.add(field(
            ssh.auth() == SshConfig.Auth.KEY ? "Passphrase" : "SSH password",
            revealable(
                    passwordField(
                            Prop.of(() -> sshSecret, open ? this::sshSecret : null), placeholder)
                        .key("ssh-secret")
                        .wFull(),
                    sshSecretRevealed,
                    () -> sshSecretRevealed = !sshSecretRevealed)
                .wFull())
        .error(probe.error(Probe.At.SSH_AUTH)));
  }

  private void addSshHostKeyEntries(
      State s,
      boolean open,
      SshConfig ssh,
      Set<ConnectionProfile.Problem> problems,
      List<Form.Entry> entries) {
    var hostKeyError = probe.error(Probe.At.SSH_HOST_KEY);
    El hostKeySelect = Select.select(
            List.of(SshConfig.HostKey.values()),
            ssh.hostKey(),
            ConnectionDialog::sshHostKeyLabel,
            sshHostKeyMenu,
            open ? v -> updateSsh(cur -> cur.withHostKey(v)) : null)
        .key("ssh-host-key");
    if (hostKeyError != null) {
      hostKeySelect.invalid(true).errorMessage(hostKeyError);
    }
    var hostKeyField = field("Host key", hostKeySelect).error(hostKeyError);
    if (ssh.hostKey() == SshConfig.HostKey.UNVERIFIED) {
      hostKeyField.warning("Accepts any SSH host key without verifying it against known_hosts.");
    }
    entries.add(hostKeyField);
    if (ssh.hostKey() == SshConfig.HostKey.VERIFY) {
      entries.add(field(
              "Known hosts",
              pathControl(
                  s,
                  open,
                  "ssh-known-hosts",
                  ssh.knownHostsFile(),
                  "~/.ssh/known_hosts by default",
                  "Choose known_hosts file",
                  "Known hosts",
                  new String[] {"*"},
                  v -> updateSsh(cur -> cur.withKnownHostsFile(v))))
          .error(or(error(problems, ConnectionProfile.Field.SSH_KNOWN_HOSTS), hostKeyError)));
    }
  }

  private static String sshAuthLabel(SshConfig.Auth auth) {
    return switch (auth) {
      case KEY -> "Private key";
      case PASSWORD -> "Password";
    };
  }

  private static String sshHostKeyLabel(SshConfig.HostKey hostKey) {
    return switch (hostKey) {
      case VERIFY -> "Verify (known_hosts)";
      case UNVERIFIED -> "Accept any host key";
    };
  }

  private El pathControl(
      State s,
      boolean open,
      String key,
      String value,
      String placeholder,
      String title,
      String filterName,
      String[] extensions,
      Consumer<String> onChange) {
    return row()
        .wFull()
        .gap(Theme.CURRENT.get().space().s())
        .align(Style.Align.CENTER)
        .child(textField(value, placeholder, open ? onChange : null).key(key).grow(1))
        .child(button(
                SECONDARY,
                BROWSE_LABEL,
                open ? () -> choosePath(s, title, filterName, extensions, onChange) : null)
            .key(key + "-browse"));
  }

  private void choosePath(
      State s, String title, String filterName, String[] extensions, Consumer<String> onChange) {
    var picker = FileDialog.open(title).filter(filterName, extensions);
    if (extensions.length != 1 || !"*".equals(extensions[0])) {
      picker = picker.filter(ALL_FILES_LABEL, "*");
    }
    s.app.fileDialog(
        picker,
        choice -> {
          if (!choice.cancelled()) {
            onChange.accept(choice.path().toAbsolutePath().toString());
          }
        },
        error -> pastedError = CHOOSE_FILE_ERROR + error);
  }

  private static String secretPlaceholder(boolean stored, boolean inSession, String fallback) {
    if (stored) {
      return SAVED_KEYRING_PLACEHOLDER;
    }
    return inSession ? KEPT_SESSION_PLACEHOLDER : fallback;
  }

  /**
   * YOLO: an agent's query that is a plain {@code SELECT} runs without asking. Marked in the
   * theme's danger colors while on, as it lets an agent read every row unasked.
   */
  private El yoloRow(ConnectionProfile p, boolean open) {
    if (p.agentAccess() == AgentAccess.OFF || p.provider().keepsDocuments()) {
      return null;
    }
    Theme t = Theme.CURRENT.get();
    boolean on = p.agentAutoApprove();
    // One structure on and off, so that the switch keeps its focus as it is pressed.
    El sw = Group.switchRow(
            "YOLO: approve agents' SELECTs",
            on
                ? "An agent's plain SELECT runs unasked; SELECT … INTO, locking reads and"
                    + " everything else still ask."
                : null,
            Prop.of(() -> on, open ? v -> editing.at(AGENT_AUTO_APPROVE).set(v) : null))
        .key("agents-auto-approve");
    if (on) {
      sw.fill(t.callout().danger().fill()).border(t.size().stroke(), t.danger().edge());
    }
    return col().key("agents-yolo").child(sw);
  }

  /** The driver's version, its help and its warnings inline. */
  private El driverTab(State s, boolean open) {
    Theme t = Theme.CURRENT.get();
    El form = Form.form(
        Form.Labels.BESIDE,
        field("Version", driverVersion(s, open)).help(driverHelp(s)).warning(youngWarning(s)));
    return col().wFull().key("page-driver").padding(t.space().l(), 0, 0, 0).child(form);
  }

  /** A button's state: busy while its work runs, and else ready where it can go. */
  private static Button.State buttonState(boolean busy, boolean ready) {
    if (busy) {
      return Button.State.BUSY;
    }
    return ready ? Button.State.READY : Button.State.DISABLED;
  }

  /** What Cancel does: closes, or gives up a keyring that keeps the save waiting; null for none. */
  private Runnable cancelAction(State s) {
    return switch (change) {
      case Change.None _ -> () -> cancel(s);
      case Change.Changing c -> c.slow() ? () -> giveUp(s) : null;
    };
  }

  /** The name and the color. */
  private Form.Row nameRow(boolean open) {
    var e = editing;
    var p = e.value();
    return Form.row(
        field(
                "Name",
                textField(locked(open, e.at(NAME)), p.host().isBlank() ? OPTIONAL_LABEL : p.host())
                    .key("name")
                    .autofocus(switched ? null : Boolean.TRUE)
                    .wFull())
            .grow(),
        field(
            "Color",
            HuePicker.button(
                    ConnectionColors.hue(p.color()),
                    ConnectionColors.label(null),
                    colorPopover,
                    open ? v -> e.at(COLOR).set(ConnectionColors.color(v)) : null)
                .key("hue")));
  }

  /** What it is and where it connects: SRV only for a server of documents. */
  private Form.Entry[] where(State s, boolean open) {
    var p = editing.value();
    var problems = p.problems();
    var name = nameRow(open);
    if (p.provider().fileBased()) {
      return new Form.Entry[] {name, fileField(s, open, p)};
    }
    if (p.provider().usesDatabaseUrl()) {
      var control = row()
          .wFull()
          .gap(Theme.CURRENT.get().space().s())
          .align(Style.Align.CENTER)
          .child(textField(p.host(), "File path or jdbc:h2:…", open ? this::databaseAddress : null)
              .key("host")
              .grow(1))
          .child(button(SECONDARY, BROWSE_LABEL, open ? () -> chooseH2(s, false) : null))
          .child(button(SECONDARY, "New…", open && !p.readOnly() ? () -> chooseH2(s, true) : null));
      var problem = hostTyped || triedToSave ? error(problems, ConnectionProfile.Field.HOST) : null;
      var database = field("Database", control)
          .required()
          .error(or(pastedError, or(problem, probe.error(Probe.At.HOST))))
          .help(
              "Open a .mv.db file, or enter mem:demo or tcp://localhost/~/demo. A new file is created on first connection or test.");
      return new Form.Entry[] {name, database};
    }
    var address = address(s, open, problems);
    var database = field(
            "Database",
            textField(locked(open, editing.at(DATABASE)), OPTIONAL_LABEL)
                .key("database")
                .wFull())
        .error(
            or(error(problems, ConnectionProfile.Field.DATABASE), probe.error(Probe.At.DATABASE)));
    return switch (p.provider().traits()) {
      case Dialect _ -> new Form.Entry[] {name, address, database};
      case DocumentDialect _ -> new Form.Entry[] {name, address, srvField(open), database};
    };
  }

  private Form.Field fileField(State s, boolean open, ConnectionProfile p) {
    var control = row()
        .wFull()
        .gap(Theme.CURRENT.get().space().s())
        .align(Style.Align.CENTER)
        .child(textField(p.host(), "Full path", open ? v -> file(v) : null)
            .key("file")
            .grow(1))
        .child(button(SECONDARY, BROWSE_LABEL, open ? () -> chooseFile(s, false) : null))
        .child(button(SECONDARY, "New…", open && !p.readOnly() ? () -> chooseFile(s, true) : null));
    var problem =
        hostTyped || triedToSave ? error(p.problems(), ConnectionProfile.Field.HOST) : null;
    return field("File", control)
        .required()
        .error(or(pastedError, or(problem, probe.error(Probe.At.HOST))))
        .help("Browse for an existing database or use New to create an empty file.");
  }

  private void file(String path) {
    hostTyped = true;
    pastedError = null;
    editing.at(HOST).set(path);
  }

  private void databaseAddress(String text) {
    if (text.indexOf(';') >= 0) {
      pastedError = "Omit URL settings and enter credentials in the login fields.";
      return;
    }
    file(text);
  }

  private void chooseH2(State s, boolean create) {
    var picker = create
        ? FileDialog.save("New H2 database").fileName("database.mv.db")
        : FileDialog.open("Open H2 database");
    s.app.fileDialog(
        picker.filter("H2 databases", "mv.db").filter(ALL_FILES_LABEL, "*"),
        choice -> {
          if (choice.cancelled()) return;
          var path = choice.path().toAbsolutePath().toString();
          if (create && path.endsWith(".mv.db"))
            path = path.substring(0, path.length() - ".mv.db".length());
          databaseAddress(path);
        },
        error -> pastedError = CHOOSE_FILE_ERROR + error);
  }

  private void chooseFile(State s, boolean create) {
    var picker = create
        ? FileDialog.save("New SQLite database").fileName("database.sqlite")
        : FileDialog.open("Open SQLite database");
    s.app.fileDialog(
        picker
            .filter("SQLite databases", "sqlite", "sqlite3", "db", "db3")
            .filter(ALL_FILES_LABEL, "*"),
        choice -> {
          if (choice.cancelled()) return;
          var path = choice.path().toAbsolutePath();
          if (!create) {
            file(path.toString());
            return;
          }
          // CREATE_NEW never truncates an existing database, even after an overwrite prompt.
          s.app.background(
              "create database file",
              () -> Files.createFile(path),
              created -> {
                if (editing.value().provider().fileBased()) file(created.toString());
              },
              error -> pastedError = "Could not create file: " + State.messageOf(error));
        },
        error -> pastedError = CHOOSE_FILE_ERROR + error);
  }

  /** Whether DNS lists the servers, which only a server of documents asks. */
  private Form.Field srvField(boolean open) {
    var p = editing.value();
    return field(
            "SRV",
            checkbox(Prop.of(() -> p.srv(), open ? this::changeSrv : null), "Servers from DNS")
                .key("srv"))
        .help("The host of a mongodb+srv:// address, such as cluster0.example.net, for which DNS"
            + " lists the servers and their ports.");
  }

  /** The kind of database; a driver problem warns here so it stays visible on General. */
  private Form.Field typeField(State s, boolean open) {
    var p = editing.value();
    El box = ComboBox.items(
            PROVIDERS,
            p.provider(),
            ConnectionDialog::type,
            providerBox,
            open ? v -> changeProvider(s, v) : null)
        .key("type")
        .label("Type")
        .wFull();
    El focused = s.app.focused();
    if (focused != null && focused.key() != null && focused.key().startsWith(PROVIDER_KEY)) {
      box.autofocus();
    }
    return field("Type", box).warning(driverWarning(s));
  }

  /** The host, and its port beside it but with SRV, where DNS gives the servers' ports. */
  private Form.Entry address(State s, boolean open, Set<ConnectionProfile.Problem> problems) {
    Theme t = Theme.CURRENT.get();
    var p = editing.value();
    var host = field(
            "Host",
            marked(
                Probe.At.HOST,
                textField(
                        p.host(),
                        p.srv() ? "As in mongodb+srv://" : "Name or address",
                        open ? v -> changeHost(s, v) : null)
                    .key("host")
                    .wFull()))
        .required()
        .warning(pastedNote)
        .error(or(
            pastedError,
            or(error(problems, ConnectionProfile.Field.HOST), probe.error(Probe.At.HOST))));
    if (p.srv()) {
      return host;
    }
    return Form.row(
        host.grow(),
        field(
                "Port",
                valueField(
                        Format.INTEGER,
                        p.port(),
                        String.valueOf(p.provider().defaultPort()),
                        editing.at(PORT).draft(),
                        open ? this::changePort : null)
                    .key("port")
                    .maxLength(5)
                    .w(3 * t.size().control()))
            .required()
            .error(or(error(problems, ConnectionProfile.Field.PORT), probe.error(Probe.At.PORT))));
  }

  private static String agentAccessLabel(AgentAccess access) {
    return switch (access) {
      case OFF -> "Off";
      case READ_ONLY -> "Read only";
      case READ_WRITE -> "Read and write";
    };
  }

  /** Who logs in: the auth database only for a server of documents. */
  private Form.Entry[] login(State s, boolean open) {
    var p = editing.value();
    var problems = p.problems();
    var user = field(
            "User",
            marked(
                Probe.At.USER,
                textField(locked(open, editing.at(USER))).key("user").wFull()))
        .error(error(problems, ConnectionProfile.Field.USER));
    var pass = passwordEntry(s, open);
    return switch (p.provider().traits()) {
      case Dialect _ -> new Form.Entry[] {user, pass};
      case DocumentDialect d -> {
        var authDatabase = field(
                "Auth database",
                textField(locked(open, editing.at(AUTH_DATABASE)), d.authDatabase())
                    .key("auth-database")
                    .wFull())
            .help("The database the user is defined in, MongoDB's authSource.")
            .error(error(problems, ConnectionProfile.Field.AUTH_DATABASE));
        yield new Form.Entry[] {user, authDatabase, pass};
      }
    };
  }

  /** The password, and whether the keyring keeps it. */
  private Form.Field passwordEntry(State s, boolean open) {
    Theme t = Theme.CURRENT.get();
    // Also where it is not known whether the keyring holds one: the choice is the user's.
    boolean canSave = s.secrets() != null && !asking();
    var keyring =
        Prop.of(() -> canSave && savePassword, canSave && open ? v -> savePassword = v : null);
    return field(
            "Password",
            col()
                .wFull()
                .gap(t.space().s())
                .child(revealable(
                        passwordField(
                                Prop.of(() -> password, open ? this::password : null),
                                passwordPlaceholder(s))
                            .key("password")
                            .wFull(),
                        revealed,
                        () -> revealed = !revealed)
                    .wFull())
                .child(checkbox(keyring, "Save in system keyring")))
        .help(keyringNote(s))
        .error(probe.error(Probe.At.PASSWORD));
  }

  /** Where the password is kept while none is typed; null where none is kept. */
  private String passwordPlaceholder(State s) {
    return secretPlaceholder(holds(), !isNew && s.remembers(editing.original().id()), null);
  }

  /** What the keyring and a test have to say, under the form. */
  private void notes(State s, El content) {
    if (slow()) {
      content.child(Callout.callout(
          Callout.Kind.WARNING,
          "The system keyring does not answer",
          "Cancel gives up waiting: the keyring may then hold the password, the old one or the"
              + " new, or none, and the connection is not saved."
              + (s.keyringWorker.behind() ? BEHIND : "")));
    }
    if (keyringError != null) {
      content.child(Callout.callout(
          Callout.Kind.DANGER, "The system keyring reported a problem", keyringError));
    }
    // Below the tabs, as Save sends the password unencrypted whichever tab is in front.
    String tlsWarn = probe.error(Probe.At.TLS) == null ? tlsWarning(editing.value()) : null;
    if (tlsWarn != null) {
      content.child(Callout.callout(Callout.Kind.WARNING, tlsWarn, null));
    }
    El tried = probe.view(s);
    if (tried != null) {
      content.child(tried);
    }
  }

  /**
   * A kind of server with its logo, which a dark theme sets on a tile of the light theme, as the
   * logos' colors are made for a light ground.
   */
  private static ComboBox.Item type(Provider provider) {
    Icon logo = Logos.of(provider);
    return ComboBox.item(provider.displayName()).leading(() -> {
      // Read where it is built: the kit keeps the items of an earlier build, theme and all.
      Theme t = Theme.CURRENT.get();
      float side = t.size().icon();
      El image = Icon.icon(logo, Icon.Variant.NORMAL, side);
      // The tile stands around the whole logo, beyond the icon's square: a smaller one is lost.
      return Colors.luminance(t.surface().window()) >= 0.5
          ? image
          : image
              .size(side + 2 * t.space().xs(), side + 2 * t.space().xs())
              .padding(t.space().xs())
              .fill(Theme.LIGHT.surface().raised())
              .radius(t.radius().small());
    });
  }

  /** The version of the driver: Recommended or one of the list, which is read in the background. */
  private El driverVersion(State s, boolean open) {
    Theme t = Theme.CURRENT.get();
    var chosen = editing.value().driverVersion();
    El box = ComboBox.items(
            versions.values(chosen),
            chosen,
            versions::item,
            versionBox,
            open && s.drivers != null ? v -> version(s, v) : null)
        .key("driver-version")
        .label("Driver version")
        .grow(1);
    El line = row().wFull().gap(t.space().s()).align(Style.Align.CENTER).child(box);
    boolean looking = chosen == null && probe.fetch.known instanceof Fetch.Looking;
    if (versions.reading() || versions.dating != null || looking) {
      line.child(col().role("status").label(waiting()).child(Progress.spinner()));
    } else if (versions.problem(s.drivers) != null) {
      line.child(Button.icon(
          Button.Variant.GHOST,
          Symbol.ARROW_CLOCKWISE,
          "Read the versions again",
          () -> versions.read(s)));
    }
    return line;
  }

  /** What the driver's version waits for. */
  private String waiting() {
    if (versions.dating != null) {
      return "Looking up when " + versions.dating + " was published";
    }
    return versions.reading() ? "Reading the versions" : "Looking up the version to use";
  }

  /**
   * The driver's line with what to think of a version chosen that is too new to be recommended, as
   * the warning replaces the help; null where it is not too new, or where a lookup or the list
   * failed, which the help says instead.
   */
  private String youngWarning(State s) {
    var young = young();
    if (young == null
        || probe.fetch.known instanceof Fetch.Missing
        || s.drivers != null && versions.problem(s.drivers) != null) {
      return null;
    }
    return probe.line(s) + ". " + young + ", once a bad release would be withdrawn.";
  }

  /** How young the version chosen is, from its date alone, where it is too new; null otherwise. */
  private String young() {
    var chosen = editing.value().driverVersion();
    if (!versions.young(chosen)) {
      return null;
    }
    var age = versions.age(chosen);
    return (age == null ? "Very new" : "Only " + age) + ": recommended after "
        + DriverStore.WAITING_PERIOD.toDays() + " days";
  }

  /**
   * What needs attention about the driver, under the kind of database, in short: a lookup that
   * failed, and a version too new; null where all is well, which the form does not say.
   */
  private String driverWarning(State s) {
    var young = young();
    var missing = probe.fetch.known instanceof Fetch.Missing ? probe.line(s) : null;
    if (young == null) {
      return missing;
    }
    return (missing == null ? "" : missing + " ") + young + ".";
  }

  /** Which driver, and whether it is there; and what keeps the list of versions from showing. */
  private String driverHelp(State s) {
    var line = probe.line(s);
    var problem = s.drivers == null ? null : versions.problem(s.drivers);
    return problem == null ? line : line + "\n" + problem;
  }

  /** The width of a dialog's content that the app's dialogs share, wide enough for long help. */
  static float width() {
    Theme t = Theme.CURRENT.get();
    return 2 * t.size().field() + 3 * t.size().control();
  }

  /** The prop, or one that cannot be written while the form is not open to changes. */
  private static <T> Prop<T> locked(boolean open, Prop<T> prop) {
    return open ? prop : Prop.of(prop::get, null);
  }

  /** The question whether to throw the changes away, or null while it is not asked. */
  El question(State s) {
    if (over != Over.DISCARDING) {
      return null;
    }
    return Dialog.dialog(
            "Discard changes?",
            label("The changes to this connection have not been saved."),
            List.of(
                button(SECONDARY, "Keep editing", () -> over = Over.NONE),
                button(
                    PRIMARY, "Discard", () -> close(s), Button.options().tone(Button.Tone.DANGER))),
            () -> over = Over.NONE)
        .key("discard");
  }
}
