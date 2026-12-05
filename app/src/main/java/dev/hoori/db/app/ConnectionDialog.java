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
import com.rethinkj.ui.Style;
import com.rethinkj.ui.Work;
import com.rethinkj.ui.kit.Badge;
import com.rethinkj.ui.kit.Button;
import com.rethinkj.ui.kit.Callout;
import com.rethinkj.ui.kit.ComboBox;
import com.rethinkj.ui.kit.Dialog;
import com.rethinkj.ui.kit.Editing;
import com.rethinkj.ui.kit.Form;
import com.rethinkj.ui.kit.Format;
import com.rethinkj.ui.kit.HuePicker;
import com.rethinkj.ui.kit.Icon;
import com.rethinkj.ui.kit.Label;
import com.rethinkj.ui.kit.Menu;
import com.rethinkj.ui.kit.Part;
import com.rethinkj.ui.kit.Popover;
import com.rethinkj.ui.kit.Progress;
import com.rethinkj.ui.kit.Prop;
import com.rethinkj.ui.kit.Select;
import com.rethinkj.ui.kit.Symbol;
import com.rethinkj.ui.kit.TextField;
import com.rethinkj.ui.kit.Theme;
import dev.hoori.db.core.connection.AgentAccess;
import dev.hoori.db.core.connection.Color;
import dev.hoori.db.core.connection.ConnectionProfile;
import dev.hoori.db.core.connection.ConnectionString;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.connection.Tls;
import dev.hoori.db.core.dialect.Dialect;
import dev.hoori.db.core.dialect.DocumentDialect;
import dev.hoori.db.core.driver.DriverStore;
import dev.hoori.db.core.secret.Keyring;
import dev.hoori.db.core.secret.SecretStore;
import java.io.IOException;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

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

  private static final List<Provider> PROVIDERS = List.of(Provider.values());

  final boolean isNew;
  final Editing<ConnectionProfile> editing;
  private boolean portByHand; // the port no longer follows the provider
  private boolean tlsByHand; // the TLS no longer follows the host
  private boolean hostTyped;
  private String pastedNote; // unused options or further hosts of a pasted connection string
  private String pastedError; // why a pasted connection string could not be read
  boolean triedToSave; // Save or a test was tried: the fields say what keeps them
  // The kit's password field holds a String, which cannot be wiped; it goes with the dialog.
  String password = "";
  int passwordEdits; // tells a test's outcome that the password changed since
  boolean revealed;
  boolean savePassword;
  private Lookup lookup = new Lookup.NotAsked();
  // What the keyring answered when it failed, or null: of a lookup or of a change, so it stays
  // apart from both, shown while the keyring is asked again after a change given up.
  String keyringError;
  private Change change = new Change.None();
  private final Guard.Act act = new Guard.Act("save", this);
  Over over = Over.NONE;
  final Menu.State tlsMenu = new Menu.State();
  final Menu.State agentsMenu = new Menu.State();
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
     * @param held the typed password the change keeps for this session, wiped if given up; or null
     */
    record Changing(Work work, boolean slow, char[] held) implements Change {

      @Override
      public boolean equals(Object o) {
        return o instanceof Changing c
            && work.equals(c.work)
            && slow == c.slow
            && Arrays.equals(held, c.held);
      }

      @Override
      public int hashCode() {
        return Objects.hash(work, slow, Arrays.hashCode(held));
      }

      @Override
      public String toString() {
        return "Changing[slow=" + slow + "]"; // never the password
      }
    }
  }

  /** What is open over the dialog. */
  enum Over {
    NONE,
    DISCARDING, // the question whether to throw the changes away
    CHOOSING_DRIVER // the dialog of the driver's version
  }

  private ConnectionDialog(ConnectionProfile profile, boolean isNew) {
    this.isNew = isNew;
    this.editing = Editing.of(profile);
    portByHand = profile.port() != profile.provider().defaultPort();
    tlsByHand = profile.tls() != tlsByDefault(profile);
    if (isNew) {
      lookup = new Lookup.Known(false);
      savePassword = true;
    }
  }

  static ConnectionDialog create(State s) {
    var profile =
        ConnectionProfile.of(Provider.POSTGRESQL).withReadOnly(s.settings.newConnectionsReadOnly());
    var dialog = new ConnectionDialog(profile, true);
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
   * Driver…: opens the driver's dialog. It reads what is downloaded, and the repository's list only
   * where the lookup has none: that read changes nothing of the lookup's.
   */
  private void chooseDriver(State s) {
    over = Over.CHOOSING_DRIVER;
    if ((versions.last == null || versions.choices() == null) && !versions.reading()) {
      versions.read(s);
    }
  }

  /** Close and Escape of the driver's dialog: what it reads is cancelled. */
  private void closeDriver() {
    over = Over.NONE;
    versions.stop();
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

  /** Asks the keyring whether it holds a password for the profile edited, once there is one. */
  void lookUp(State s) {
    boolean unknown;
    switch (lookup) {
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
    var id = editing.original().id();
    var work = s.app.background(
        "look for a password",
        () -> {
          var secret = secrets.read(id);
          secret.ifPresent(p -> Arrays.fill(p, '\0'));
          return secret.isPresent();
        },
        found -> {
          lookup = new Lookup.Known(found);
          savePassword = found;
        },
        error -> {
          lookup = new Lookup.Unknown();
          keyringError = State.messageOf(error);
        });
    var asking = new Lookup.Asking(work, unknown);
    lookup = asking;
    s.app.after(State.KEYRING_SECONDS, () -> {
      if (lookup == asking) { // a late patience of an earlier lookup is dropped
        work.cancel(); // stops waiting: the keyring does not answer, and it stays unknown
        lookup = new Lookup.Unknown();
      }
    });
  }

  /** Whether the keyring is being asked whether it holds a password. */
  private boolean asking() {
    return switch (lookup) {
      case Lookup.Asking _ -> true;
      case Lookup.NotAsked _, Lookup.Unknown _, Lookup.Known _ -> false;
    };
  }

  /** Whether the keyring holds a password for the profile, as far as is known. */
  private boolean holds() {
    return switch (lookup) {
      case Lookup.Known(var stored) -> stored;
      case Lookup.NotAsked _, Lookup.Asking _, Lookup.Unknown _ -> false;
    };
  }

  /** Whether the keyring may hold a password for the profile: unknown is not absent. */
  boolean mayHold() {
    return switch (lookup) {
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

  /** Whether the user changed anything, the password or whether it is saved included. */
  boolean changed() {
    return editing.changed()
        || portTyped()
        || !password.isEmpty()
        || !isNew
            && switch (lookup) {
              case Lookup.Known(var stored) -> savePassword != stored;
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

  /** Whether the form, the port's text included, holds a profile that can connect. */
  boolean formValid() {
    return pastedError == null
        && editing.valid()
        && !portTyped()
        && editing.value().problems().isEmpty();
  }

  /** Whether the port field holds a text that is no port, which the user typed. */
  private boolean portTyped() {
    return editing.at(PORT).draft().error() != null;
  }

  /** The connection id this dialog creates or edits. */
  UUID connectionId() {
    return editing.value().id();
  }

  /**
   * Saves the password where the user wants it, then the profile, and closes; a failure keeps it
   * open. A password already kept moves when the user changes where: into the keyring from this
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
    boolean keep = savePassword && secrets != null;
    char[] typed = password.isEmpty() ? null : password.toCharArray();
    char[] put = keep ? toKeyring(s, id, typed) : null;
    // Unknown is not absent: where the keyring may hold one, it is asked to delete it.
    boolean takeOut = !keep && secrets != null && mayHold();
    keyringError = null;
    if (put == null && !takeOut) {
      saved(s, profile, keep ? null : typed, false);
      return;
    }
    move(s, profile, secrets, put, typed);
  }

  /**
   * The password to put into the keyring: the one typed, or else the one this session keeps,
   * unless the keyring holds it already; null for none.
   */
  private char[] toKeyring(State s, UUID id, char[] typed) {
    if (typed != null) {
      return typed;
    }
    return holds() ? null : s.rememberedCopy(id);
  }

  /**
   * Puts the password into the keyring, or takes it out where {@code put} is null, and then saves
   * the profile; a failure keeps the dialog open.
   */
  private void move(
      State s, ConnectionProfile profile, SecretStore secrets, char[] put, char[] typed) {
    var id = profile.id();
    char[] held = put == null ? typed : null;
    var work = s.app.background(
        "move a password",
        () -> {
          if (put != null) {
            try {
              secrets.store(id, put);
            } finally {
              Arrays.fill(put, '\0');
            }
            return null;
          }
          return takeOut(secrets, id, typed);
        },
        old -> moved(s, profile, put, typed, old),
        error -> notMoved(s, put, typed, error));
    var changing = new Change.Changing(work, false, held);
    change = changing;
    s.app.after(State.KEYRING_SECONDS, () -> {
      if (change == changing) { // a late patience of an earlier change is dropped
        change = new Change.Changing(work, true, held);
        if (s.guard.quitting()) {
          giveUp(s); // closing never waits for a keyring that does not answer
        }
      }
    });
  }

  /**
   * Deletes the keyring's password, and gives back the one it held where none was typed, for this
   * session to keep; null for none.
   */
  private static char[] takeOut(SecretStore secrets, UUID id, char[] typed) throws IOException {
    char[] old = typed == null ? secrets.read(id).orElse(null) : null;
    try {
      secrets.delete(id);
    } catch (IOException e) {
      if (old != null) {
        Arrays.fill(old, '\0');
      }
      throw e;
    }
    return old;
  }

  /** The keyring did as asked: the profile is saved, with the password this session keeps. */
  private void moved(State s, ConnectionProfile profile, char[] put, char[] typed, char[] old) {
    lookup = new Lookup.Known(put != null); // where the password is now, as was done
    char[] session = null;
    if (put == null) {
      session = typed != null ? typed : old;
    }
    saved(s, profile, session, put != null);
  }

  /** The keyring failed: nothing is saved, and the dialog says what it answered. */
  private void notMoved(State s, char[] put, char[] typed, Exception error) {
    change = new Change.None();
    s.guard.drop(act);
    keyringError = State.messageOf(error);
    if (put == null && typed != null) {
      Arrays.fill(typed, '\0');
    }
    s.keyringFailed();
  }

  /**
   * @param session the password to keep for this session, or null
   * @param inKeyring whether the keyring has the password now
   */
  private void saved(State s, ConnectionProfile profile, char[] session, boolean inKeyring) {
    change = new Change.None();
    if (session != null) {
      s.rememberPassword(profile.id(), session);
    } else if (inKeyring) {
      s.forgetPassword(profile.id());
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
    work.cancel();
    change = new Change.None();
    lookup = new Lookup.Unknown(); // not known now, and asked again before it counts
    if (held != null) {
      Arrays.fill(held, '\0');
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
    password = "";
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

  void close(State s) {
    s.guard.drop(act); // the way out a Save asked for goes with the dialog
    colorPopover.close();
    if (lookup instanceof Lookup.Asking a) {
      a.work().cancel();
    }
    probe.close();
    versions.close();
    over = Over.NONE;
    password = "";
    s.dialogs.dialog = null;
  }

  // Writes that let another field follow, as long as the user has not set that one by hand.

  private void provider(State s, Provider provider) {
    if (provider == editing.value().provider()) {
      return;
    }
    pastedNote = null;
    pastedError = null;
    editing.at(PROVIDER).set(provider);
    editing.at(DRIVER_VERSION).set(null); // a version of the other kind's driver
    switch (provider.traits()) {
      case Dialect _ -> {
        // SRV and the auth database are a server of documents' alone.
        srv(false);
        editing.at(AUTH_DATABASE).set("");
      }
      case DocumentDialect _ -> {
        // It keeps both.
      }
    }
    if (!portByHand && !portTyped()) {
      editing.at(PORT).set(provider.defaultPort());
    }
    probe.stop(); // a test or a download is for the driver of the other kind
    driver(s);
  }

  private void port(Integer port) {
    portByHand = true;
    editing.at(PORT).set(port);
  }

  private void host(State s, String text) {
    var inserted = pasted(editing.value().host(), text);
    if (inserted != null) {
      // What was pasted, not only the field's whole text: pasted after a host, that would not
      // parse, and the field would show the pasted string with its password. The clipboard's text
      // where the field took it as it is, else the part the edit put in, else the whole text.
      var read = s.app.clipboard().read();
      var clip = read == null ? "" : read.strip();
      var candidates = new LinkedHashSet<String>();
      // Compared without spaces and control characters, which the field may turn into others.
      if (!clip.isEmpty() && squeezed(text).contains(squeezed(clip))) {
        candidates.add(clip);
      }
      candidates.add(inserted.strip());
      candidates.add(text.strip());
      for (var candidate : candidates) {
        for (var provider : PROVIDERS) {
          Optional<ConnectionString> parsed;
          try {
            parsed = provider.traits().connectionString(candidate);
          } catch (IllegalArgumentException e) {
            // Host stays as it was: a broken string's credentials never enter the element tree.
            pastedNote = null;
            pastedError = e.getMessage();
            return;
          }
          if (parsed.isPresent()) {
            apply(s, provider, parsed.get());
            return;
          }
        }
      }
    }
    pastedNote = null;
    pastedError = null;
    hostTyped = true;
    editing.at(HOST).set(text);
    if (!tlsByHand) {
      editing.at(TLS).set(tlsByDefault(editing.value()));
    }
  }

  private static String squeezed(String text) {
    return text.replaceAll("[\\s\\p{Z}\\p{Cntrl}]", "");
  }

  /** What one edit put in where it was more than one character, as a paste does; else null. */
  private static String pasted(String before, String after) {
    int prefix = 0;
    int limit = Math.min(before.length(), after.length());
    while (prefix < limit && before.charAt(prefix) == after.charAt(prefix)) {
      prefix++;
    }
    int suffix = 0;
    while (suffix < limit - prefix
        && before.charAt(before.length() - 1 - suffix)
            == after.charAt(after.length() - 1 - suffix)) {
      suffix++;
    }
    return after.length() - prefix - suffix > 1
        ? after.substring(prefix, after.length() - suffix)
        : null;
  }

  private void apply(State s, Provider provider, ConnectionString cs) {
    provider(s, provider);
    hostTyped = true;
    editing.at(HOST).set(cs.host());
    editing.at(PORT).draft().clear();
    port(cs.port());
    srv(cs.srv());
    tls(cs.tls());
    editing.at(USER).set(cs.user());
    editing.at(DATABASE).set(cs.database());
    editing.at(AUTH_DATABASE).set(cs.authDatabase());
    password(cs.password()); // an earlier string's password is not this server's
    pastedError = null;
    pastedNote = pastedNote(cs);
  }

  private static String pastedNote(ConnectionString cs) {
    if (cs.unused().isEmpty() && cs.otherHosts().isEmpty()) {
      return null;
    }
    if (cs.otherHosts().isEmpty()) {
      return "Not used: " + String.join(", ", cs.unused());
    }
    if (cs.unused().isEmpty()) {
      return "Other hosts not used: " + String.join(", ", cs.otherHosts());
    }
    return "Other hosts not used: "
        + String.join(", ", cs.otherHosts())
        + ". Not used: "
        + String.join(", ", cs.unused());
  }

  private void srv(boolean srv) {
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

  /** The text field, with the look of an error where a test's failure concerns it too. */
  private El marked(Probe.At at, El field) {
    return probe.marks(at) ? TextField.invalid(field) : field;
  }

  private static String or(String first, String second) {
    return first != null ? first : second;
  }

  private void tls(Tls tls) {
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
    return p.tls() == Tls.OFF && !p.host().isBlank() && tlsByDefault(p) != Tls.OFF
        ? "Password and data go over the network unencrypted."
        : null;
  }

  /** What keeps the profile from connecting, in words for the field it concerns. */
  private static String text(ConnectionProfile.Problem problem) {
    return switch (problem) {
      case HOST_MISSING -> "Enter the server's name or address.";
      case HOST_INVALID -> "Enter one host name or IP address, without port or protocol.";
      case PORT_OUT_OF_RANGE -> "Enter a port from 1 to 65535.";
      case DATABASE_HAS_NUL, USER_HAS_NUL -> "Remove the NUL character.";
      case DATABASE_NAME_INVALID, AUTH_DATABASE_NAME_INVALID ->
        "Use a name of fewer than 64 bytes, without spaces or any of / \\ . \" $";
    };
  }

  private String error(Set<ConnectionProfile.Problem> problems, ConnectionProfile.Field field) {
    for (var problem : problems) {
      if (problem.field() == field
          && (problem != ConnectionProfile.Problem.HOST_MISSING || hostTyped || triedToSave)) {
        return text(problem);
      }
    }
    return null;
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
    return switch (lookup) {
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
    // What it is, where it connects, and who logs in: groups without headings.
    El form = Form.form(
        Form.Labels.BESIDE,
        Form.group(null, nameRow(open)),
        Form.group(null, where(s, open)),
        Form.group(null, login(s, open)).divided());
    El content = col()
        .w(formWidth())
        .gap(t.space().l())
        .child(preview(p))
        .child(form)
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
    var options = Dialog.options().start(test).defaultButton(save);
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

  /** A live summary banner of the connection being edited: provider logo, endpoint and badges. */
  private static El preview(ConnectionProfile p) {
    Theme t = Theme.CURRENT.get();
    String title = !p.name().isBlank()
        ? p.name().strip()
        : !p.host().isBlank() ? p.host().strip() : p.provider().displayName();
    String host = p.host().isBlank() ? "localhost" : p.host().strip();
    String endpoint;
    if (p.srv()) {
      endpoint = "mongodb+srv://" + host
          + (p.database().isBlank() ? "" : "/" + p.database().strip());
    } else {
      StringBuilder sb = new StringBuilder();
      if (!p.user().isBlank()) {
        sb.append(p.user().strip()).append('@');
      }
      sb.append(host);
      if (p.port() > 0) {
        sb.append(':').append(p.port());
      }
      if (!p.database().isBlank()) {
        sb.append('/').append(p.database().strip());
      }
      endpoint = sb.toString();
    }
    El badges = row().gap(t.space().xs()).align(Style.Align.CENTER).shrink(0);
    if (p.tls() != Tls.OFF) {
      badges.child(Badge.badge(
          p.tls() == Tls.VERIFIED ? Badge.Kind.SUCCESS : Badge.Kind.WARNING,
          p.tls() == Tls.VERIFIED ? "TLS" : "TLS unverified"));
    }
    if (p.readOnly()) {
      badges.child(Badge.badge(Badge.Kind.NEUTRAL, "Read-only"));
    }
    return row()
        .wFull()
        .padding(t.space().m(), t.space().l())
        .gap(t.space().m())
        .align(Style.Align.CENTER)
        .radius(t.radius().medium())
        .fill(t.surface().band())
        .border(t.size().stroke(), t.border().subtle())
        .child(Icon.icon(Logos.of(p.provider()), Icon.Variant.NORMAL, 24).shrink(0))
        .child(col()
            .grow(1)
            .minSize(0, 0)
            .gap(t.space().xs())
            .child(label(Label.Variant.STRONG, title).ellipsis())
            .child(label(Label.Variant.SMALL, endpoint)
                .font(t.type().mono().font().get())
                .fontSize(t.type().small().size())
                .ellipsis()))
        .child(badges);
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
                textField(locked(open, e.at(NAME)), p.host().isBlank() ? "Optional" : p.host())
                    .key("name")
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
    var type = typeField(s, open);
    var address = address(s, open, problems);
    var database = field(
            "Database",
            textField(locked(open, editing.at(DATABASE)), "Optional")
                .key("database")
                .wFull())
        .error(
            or(error(problems, ConnectionProfile.Field.DATABASE), probe.error(Probe.At.DATABASE)));
    var tls = field(
            "TLS",
            Select.select(
                    List.of(Tls.values()),
                    p.tls(),
                    ConnectionDialog::tlsLabel,
                    tlsMenu,
                    open ? this::tls : null)
                .key("tls")
                .wFull())
        .warning(tlsWarning(p))
        .error(probe.error(Probe.At.TLS));
    var readOnly = readOnlyField(open);
    return switch (p.provider().traits()) {
      case Dialect _ -> new Form.Entry[] {type, address, database, tls, readOnly};
      case DocumentDialect _ ->
        new Form.Entry[] {type, address, srvField(open), database, tls, readOnly};
    };
  }

  /** Whether DNS lists the servers, which only a server of documents asks. */
  private Form.Field srvField(boolean open) {
    var p = editing.value();
    return field(
            "SRV",
            checkbox(Prop.of(() -> p.srv(), open ? this::srv : null), "Servers from DNS")
                .key("srv"))
        .help("The host of a mongodb+srv:// address, such as cluster0.example.net, for which DNS"
            + " lists the servers and their ports.");
  }

  /** The kind of database, with the driver's button beside it. */
  private Form.Field typeField(State s, boolean open) {
    Theme t = Theme.CURRENT.get();
    var p = editing.value();
    var chosen = p.driverVersion();
    return field(
            "Type",
            row()
                .wFull()
                .gap(t.space().s())
                .child(ComboBox.items(
                        PROVIDERS,
                        p.provider(),
                        ConnectionDialog::type,
                        providerBox,
                        open ? v -> provider(s, v) : null)
                    .key("type")
                    .label("Type")
                    .grow(1))
                .child(button(
                        SECONDARY,
                        chosen == null ? "Driver…" : "Driver " + chosen + "…",
                        open ? () -> chooseDriver(s) : null)
                    .key("driver")
                    .label("Driver")
                    // A long version is cut short by the kit, which shows it whole in a tooltip.
                    .maxSize(6 * t.size().control(), Float.POSITIVE_INFINITY)))
        .warning(driverWarning(s));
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
                        open ? v -> host(s, v) : null)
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
                        open ? this::port : null)
                    .key("port")
                    .maxLength(5)
                    .w(3 * t.size().control()))
            .required()
            .error(or(error(problems, ConnectionProfile.Field.PORT), probe.error(Probe.At.PORT))));
  }

  /** Read-only and Agents access on one row so the help text keeps its full width. */
  private Form.Field readOnlyField(boolean open) {
    Theme t = Theme.CURRENT.get();
    var p = editing.value();
    var choices = p.readOnly()
        ? List.of(AgentAccess.OFF, AgentAccess.READ_ONLY)
        : List.of(AgentAccess.values());
    El agents = Select.select(
            choices,
            p.agentAccess(),
            ConnectionDialog::agentAccessLabel,
            agentsMenu,
            open ? v -> editing.at(AGENT_ACCESS).set(v) : null)
        .key("agents")
        .label("Agents")
        .grow(1);
    El controls = row()
        .wFull()
        .gap(t.space().m())
        .align(Style.Align.CENTER)
        .child(checkbox(
                Prop.of(() -> p.readOnly(), open ? v -> editing.at(READ_ONLY).set(v) : null),
                "Read-only")
            .key("read-only")
            .shrink(0))
        .child(row()
            .grow(1)
            .minSize(0, 0)
            .gap(t.space().s())
            .align(Style.Align.CENTER)
            .child(label(Label.Variant.MUTED, "Agents").shrink(0))
            .child(agents));
    El access = p.agentAccess() == AgentAccess.OFF
        ? controls
        : col().wFull().gap(t.space().s()).child(controls).child(yolo(p, open));
    return field("Access", access)
        .help(
            switch (p.provider().traits()) {
              case Dialect _ ->
                "The server keeps the session read-only and refuses writes or schema changes.";
              case DocumentDialect _ ->
                "Only read commands are sent; inserts, updates and deletes are refused.";
            });
  }

  /**
   * YOLO: an agent's query that is a plain {@code SELECT} runs without asking. Marked in the theme's
   * danger colors while on, as it lets an agent read every row unasked.
   */
  private El yolo(ConnectionProfile p, boolean open) {
    Theme t = Theme.CURRENT.get();
    // One structure on and off, so that the check box keeps its focus as it is pressed.
    El box = col()
        .wFull()
        .gap(t.space().xs())
        .key("agents-yolo")
        .child(checkbox(
                Prop.of(
                    () -> p.agentAutoApprove(),
                    open ? v -> editing.at(AGENT_AUTO_APPROVE).set(v) : null),
                "YOLO: approve agents' SELECTs")
            .key("agents-auto-approve"));
    if (!p.agentAutoApprove()) {
      return box;
    }
    return box.padding(t.space().s())
        .radius(t.radius().small())
        .fill(t.callout().danger().fill())
        .border(1, t.danger().edge())
        .child(label(
                Label.Variant.SMALL,
                "An agent's plain SELECT runs unasked; SELECT … INTO, locking reads and everything"
                    + " else still ask.")
            .color(t.danger().text())
            .wrapText());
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
    if (holds()) {
      return "Unchanged, saved in the keyring";
    }
    boolean inSession = !isNew && s.remembers(editing.original().id());
    return inSession ? "Unchanged, kept until HooriDB closes" : null;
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

  /**
   * The width of this dialog's content and its driver's: as narrow as keeps the Type row with a
   * version on Driver…, the host with its port, TLS's longest choice and the buttons on one line.
   */
  private static float formWidth() {
    Theme t = Theme.CURRENT.get();
    return t.size().field() + 7 * t.size().control();
  }

  /** The prop, or one that cannot be written while the form is not open to changes. */
  private static <T> Prop<T> locked(boolean open, Prop<T> prop) {
    return open ? prop : Prop.of(prop::get, null);
  }

  /** The dialog of the driver's version, over this one, or null while it is closed. */
  El driverDialog(State s) {
    if (over != Over.CHOOSING_DRIVER) {
      return null;
    }
    El form = Form.form(
        Form.Labels.BESIDE,
        field("Version", driverVersion(s, !changing()))
            .help(driverHelp(s))
            .warning(youngWarning(s)));
    return Dialog.dialog(
            editing.value().provider().displayName() + " driver",
            col().w(formWidth()).child(form),
            List.of(button(PRIMARY, "Close", this::closeDriver)),
            this::closeDriver)
        .key("driver");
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
