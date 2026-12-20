package dev.hoori.db.app;

import com.rethinkj.ui.Work;
import com.rethinkj.ui.kit.TabGroups;
import dev.hoori.db.core.catalog.ForeignKey;
import dev.hoori.db.core.catalog.Index;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.connect.ConnectionException;
import dev.hoori.db.core.connect.Credentials;
import dev.hoori.db.core.connection.ConnectionProfile;
import dev.hoori.db.core.connection.ServerVersion;
import dev.hoori.db.core.document.DocumentSession.SampledPath;
import dev.hoori.db.core.driver.LoadedDriver;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * A connection the user opened in the tree: where it is on its way to being connected, its server
 * connections and what was read of them. The tree ({@link CatalogTree}) moves it on; only the app's
 * thread uses it, but for the password's {@link Handover}.
 */
final class Live {
  final ConnectionProfile profile; // as it was when opened
  Phase phase;
  Work work; // reading the password, or null
  Lane.Asked connecting; // the wait for the first connection, or null
  Handover handover; // the password on its way from the keyring, or null
  LoadedDriver driver;
  boolean typing; // the user asked to type the password, which nothing kept is tried before
  // The window of tabs that asks for the password: a console's there; null for the main window.
  TabGroups.Frame<Tab> window;
  // While connected, for the connections to further databases; wiped when it ends.
  char[] password;
  char[] sshSecret;
  char[] tlsPassphrase;
  Lane lane; // the first connection
  final Map<String, Lane> lanes = new HashMap<>(); // further connections, by database
  // The connections of the consoles' estimates, by database on PostgreSQL, else one under "".
  final Map<String, Lane> planners = new HashMap<>();
  // The connections for counts that may take long, by database on PostgreSQL, else one under "".
  final Map<String, Lane> counters = new HashMap<>();
  // The connections for resolving editable results and writing changes, by database on PostgreSQL,
  // else one under "".
  final Map<String, Lane> writers = new HashMap<>();
  // The connections that change views' definitions, by database on PostgreSQL, else one under "".
  final Map<String, Lane> definitions = new HashMap<>();
  final Map<Node, CatalogTree.Level> levels = new HashMap<>();
  // All foreign keys touching each table (both directions), read lazily with its columns.
  final Map<Table, List<ForeignKey>> keys = new HashMap<>();
  // Indexes of each table, read lazily with its columns.
  final Map<Table, List<Index>> indexes = new HashMap<>();
  // Sampled nested field paths of each MongoDB collection, read lazily with its columns.
  final Map<Table, List<SampledPath>> paths = new HashMap<>();
  // When the keys of a table, or of the tables below a node, were last forgotten, by a count that
  // rises with each forgetting; a read asked before then must not put the old keys back.
  final Map<Node, Long> forgotten = new HashMap<>();
  long forgetting;
  // The background reads of go to table and of completions: a database's tables, a table's
  // columns.
  final Map<Node, CatalogTree.Scan> scans = new HashMap<>();
  // Lazy background reads of MongoDB nested field paths, triggered only by shell completions.
  final Map<Table, CatalogTree.Scan> pathScans = new HashMap<>();
  // The password dialog; the kit's field holds a String, which goes with the dialog.
  boolean askDbPassword;
  boolean askSshSecret;
  boolean askTlsPassphrase;
  String typed = "";
  boolean revealed;
  String typedSsh = "";
  boolean sshRevealed;
  String typedTls = "";
  boolean tlsRevealed;
  boolean keep;

  Live(ConnectionProfile profile) {
    this.profile = profile;
  }

  UUID id() {
    return profile.id();
  }

  /** Live credentials for opening additional lanes on this connection. */
  Credentials credentials() {
    return new Credentials(
        password == null ? new char[0] : password,
        sshSecret == null ? new char[0] : sshSecret,
        tlsPassphrase == null ? new char[0] : tlsPassphrase);
  }

  /** Whether any secret held for this live connection appears in {@code text}. */
  boolean containsSecret(String text) {
    return credentials().appearsIn(text);
  }

  /** Wipes all live secret arrays and clears dialog inputs. */
  void wipeSecrets() {
    if (password != null) {
      Arrays.fill(password, '\0');
      password = null;
    }
    if (sshSecret != null) {
      Arrays.fill(sshSecret, '\0');
      sshSecret = null;
    }
    if (tlsPassphrase != null) {
      Arrays.fill(tlsPassphrase, '\0');
      tlsPassphrase = null;
    }
    typed = "";
    typedSsh = "";
    typedTls = "";
  }

  /**
   * What was read of it and its lanes open, without its password, for a lookup off the app's
   * thread, which alone reads and adds to the copy.
   */
  Live copy() {
    var copy = new Live(profile);
    copy.phase = phase;
    copy.lane = lane;
    copy.lanes.putAll(lanes);
    copy.levels.putAll(levels);
    copy.keys.putAll(keys);
    copy.indexes.putAll(indexes);
    copy.paths.putAll(paths);
    copy.forgotten.putAll(forgotten);
    copy.forgetting = forgetting;
    return copy;
  }

  /** An independent connection opened from a live profile, with its own password copy. */
  static final class Session {
    private final UUID connectionId;
    private final Lane lane;
    private final LoadedDriver driver;
    private final char[] password;

    Session(Live live, Lane lane) {
      connectionId = live.id();
      this.lane = lane;
      driver = live.driver;
      password = live.password.clone();
    }

    Lane lane() {
      return lane;
    }

    LoadedDriver driver() {
      return driver;
    }

    char[] password() {
      return password;
    }

    /** The closing notice has its own copy. A detached agent may have no app to notify. */
    void close(State state, String description, boolean plain) {
      try {
        if (state == null) {
          lane.close();
        } else {
          Teller.close(state, lane, connectionId, password, description, plain);
        }
      } finally {
        Arrays.fill(password, '\0');
      }
    }
  }

  /** Where a connection the user opened is. */
  sealed interface Phase {}

  /** For its driver, which the {@link Fetch} of its kind gets. */
  record ForDriver() implements Phase {}

  /** For the system keyring to be found. */
  record ForKeyring() implements Phase {}

  /** For the keyring to give the password. */
  record ReadingPassword() implements Phase {}

  /** For the user to give the password; silent, as the keyring did not answer in time. */
  record ForPassword(boolean silent) implements Phase {}

  record Connecting() implements Phase {}

  /**
   * @param database the one database the first connection reads, or null where it reads them all
   * @param schemas whether the server has a level of schemas
   */
  record Connected(ServerVersion version, String database, boolean schemas) implements Phase {}

  /** @param withPassword whether a password was sent */
  record Failed(
      ConnectionException.Failure failure, String detail, boolean withPassword, Duration timeout)
      implements Phase {}

  /**
   * The connection broke while it was open.
   *
   * @param discarded whether core closed it, as the server did not stop a cancelled call
   */
  record Lost(String detail, boolean discarded) implements Phase {}

  /** A script run has no drivers. */
  record WithoutDrivers() implements Phase {}

  /**
   * Secrets on their way from the keyring's thread to the app's. Whoever comes last of the two
   * wipes them, should the app's side be cancelled before it takes them.
   */
  static final class Handover {
    record Taken(char[] password, char[] sshSecret, char[] tlsPassphrase) {}

    private char[] password;
    private char[] sshSecret;
    private char[] tlsPassphrase;
    private boolean closed;

    Handover(char[] password, char[] sshSecret, char[] tlsPassphrase) {
      this.password = password;
      this.sshSecret = sshSecret;
      this.tlsPassphrase = tlsPassphrase;
    }

    synchronized void put(char[] given) {
      if (closed) {
        Arrays.fill(given, '\0');
      } else {
        password = given;
      }
    }

    synchronized void putSshSecret(char[] given) {
      if (closed) {
        Arrays.fill(given, '\0');
      } else {
        sshSecret = given;
      }
    }

    synchronized void putTlsPassphrase(char[] given) {
      if (closed) {
        Arrays.fill(given, '\0');
      } else {
        tlsPassphrase = given;
      }
    }

    /** The secrets, which the caller owns now; each field is null if none was stored. */
    synchronized Taken takeAll() {
      closed = true;
      var taken = new Taken(password, sshSecret, tlsPassphrase);
      password = null;
      sshSecret = null;
      tlsPassphrase = null;
      return taken;
    }

    synchronized void drop() {
      var taken = takeAll();
      wipe(taken.password());
      wipe(taken.sshSecret());
      wipe(taken.tlsPassphrase());
    }

    private static void wipe(char[] value) {
      if (value != null) {
        Arrays.fill(value, '\0');
      }
    }
  }
}
