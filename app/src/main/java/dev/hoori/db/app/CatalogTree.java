package dev.hoori.db.app;

import static com.rethinkj.ui.kit.Button.Variant.SECONDARY;
import static com.rethinkj.ui.kit.Button.button;

import com.rethinkj.ui.App;
import com.rethinkj.ui.El;
import com.rethinkj.ui.kit.Callout;
import com.rethinkj.ui.kit.HuePicker;
import com.rethinkj.ui.kit.Menu;
import com.rethinkj.ui.kit.Symbol;
import com.rethinkj.ui.kit.TabGroups;
import com.rethinkj.ui.kit.Toasts;
import com.rethinkj.ui.kit.Tree;
import dev.hoori.db.core.catalog.CatalogException;
import dev.hoori.db.core.catalog.Column;
import dev.hoori.db.core.catalog.Container;
import dev.hoori.db.core.catalog.Database;
import dev.hoori.db.core.catalog.ForeignKey;
import dev.hoori.db.core.catalog.Index;
import dev.hoori.db.core.catalog.Routine;
import dev.hoori.db.core.catalog.Schema;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.connect.ConnectionException;
import dev.hoori.db.core.connection.Capability;
import dev.hoori.db.core.connection.ConnectionProfile;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.connection.ServerVersion;
import dev.hoori.db.core.connection.SshConfig;
import dev.hoori.db.core.connection.Tls;
import dev.hoori.db.core.connection.Workspace;
import dev.hoori.db.core.definition.TableChange;
import dev.hoori.db.core.document.DocumentSession.SampledPath;
import dev.hoori.db.core.driver.Driver;
import dev.hoori.db.core.driver.LoadedDriver;
import dev.hoori.db.core.query.QueryException;
import dev.hoori.db.core.secret.SecretKeys;
import dev.hoori.db.core.secret.SecretStore;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * The workspace as a tree: its folders, which the user opens, closes and moves, and its
 * connections with what their servers hold: opening a connection connects, and each level below
 * it is read when it is opened. Each connection to a server is a {@link Lane}, which
 * serves one call at a time; connections do not wait for one another. Only the app's thread uses
 * it.
 */
final class CatalogTree {

  static final String TRY_AGAIN = "Try again";
  private static final String DELETE = "Delete…";

  /** What is known of a node's children. */
  sealed interface Level {}

  /** They are being read; the call is set once it is asked for. */
  static final class Reading implements Level {
    Lane.Asked asked;
  }

  record Read(List<Node> children) implements Level {}

  record NotRead(CatalogException.Failure failure, String detail) implements Level {}

  /** A database that needs a connection of its own, which could not be opened. */
  record NotOpened(ConnectionException.Failure failure, String detail, Duration timeout)
      implements Level {}

  /** What the question before an edit or a delete of a connected connection leads to. */
  enum Then {
    EDIT,
    DELETE
  }

  record Disconnecting(ConnectionProfile profile, Then then) {}

  private final Servers servers;
  final Map<UUID, Live> lives = new LinkedHashMap<>(); // the connections opened, in that order
  final Set<Node> open = new HashSet<>();
  /** The driver a connection needs: of its kind, in the version chosen or the recommended one. */
  record Want(Provider provider, String version) {
    static Want of(ConnectionProfile profile) {
      return new Want(profile.provider(), profile.driverVersion());
    }
  }

  private final Map<Want, Fetch> fetches = new HashMap<>();
  final Menu.State menu = new Menu.State();
  final Menu.State adding = new Menu.State(); // the menu of the sidebar's "+"
  final Tree.Dragging dragging = new Tree.Dragging();
  private Search search;
  Disconnecting disconnecting; // the question before an edit or a delete, or null

  CatalogTree(Servers servers) {
    this.servers = servers;
  }

  /** The drivers the tree asks for, one per kind of connection, as the taskbar shows them. */
  Collection<Fetch> fetches() {
    return fetches.values();
  }

  /** Whether the connection is connected or connecting. */
  boolean active(UUID id) {
    var live = lives.get(id);
    return live != null && !ended(live.phase);
  }

  static boolean ended(Live.Phase phase) {
    return phase instanceof Live.Failed
        || phase instanceof Live.Lost
        || phase instanceof Live.WithoutDrivers;
  }

  // Handlers

  /** The user opens or closes a node: opening a connection connects, opening a level reads it. */
  void toggle(State s, Node node, boolean opens) {
    if (node instanceof Node.Folder(var id)) {
      s.openFolder(id, opens);
      return;
    }
    if (node instanceof Node.Query || node instanceof Node.Diagram) {
      return;
    }
    if (!opens) {
      open.remove(node);
      return;
    }
    open.add(node);
    var live = lives.get(node.id());
    if (node instanceof Node.Connection) {
      if (live == null || ended(live.phase)) {
        connect(s, node.id());
      }
      return;
    }
    if (live != null && live.phase instanceof Live.Connected && !(node instanceof Node.Problem)) {
      var level = live.levels.get(node);
      if (level == null || level instanceof NotRead || level instanceof NotOpened) {
        read(s, live, node); // opening it again tries again
      }
    }
  }

  private record Search(String text, double time, boolean tablesOnly) {}

  void clearSearch() {
    search = null;
  }

  /** The selection at the first character decides the scope for the whole search. */
  void type(State s, String input, Consumer<String> wholeTree) {
    double now = s.app.time();
    boolean fresh = search == null || now - search.time() >= App.TYPE_AHEAD;
    if (fresh && input.isBlank()) {
      return;
    }
    String text = fresh ? input : search.text() + input;
    boolean tablesOnly = fresh ? s.selected instanceof Node.OfTable : search.tablesOnly();
    if (tablesOnly && s.selected instanceof Node.OfTable table) {
      selectTable(s, table, text);
    } else {
      wholeTree.accept(text);
    }
    // The tree's selection handler clears the search when the user moves to another row.
    search = new Search(text, now, tablesOnly);
  }

  /** Search the selected table's loaded siblings, including views and rows outside the viewport. */
  private void selectTable(State s, Node.OfTable current, String text) {
    var live = lives.get(current.id());
    if (live == null || !(live.levels.get(current.parent()) instanceof Read(var tables))) {
      return;
    }
    int start = tables.indexOf(current);
    if (start >= 0) {
      s.selected = matchTable(tables, start, text);
    }
  }

  /** As in the kit's tree, a repeated letter cycles and a prefix beats a match inside a name. */
  private static Node matchTable(List<Node> tables, int current, String typed) {
    String text = typed.toLowerCase(Locale.ROOT);
    int start = current;
    int first = text.codePointAt(0);
    if (text.codePoints().allMatch(c -> c == first)) {
      text = Character.toString(first);
      start++;
    }
    Node partial = null;
    for (int i = 0; i < tables.size(); i++) {
      if (!(tables.get((start + i) % tables.size()) instanceof Node.OfTable table)) {
        continue;
      }
      int at = table.table().name().toLowerCase(Locale.ROOT).indexOf(text);
      if (at == 0) {
        return table;
      }
      if (at > 0 && partial == null) {
        partial = table;
      }
    }
    return partial == null ? tables.get(current) : partial;
  }

  /** A double press or Enter: a connection that is not open connects, a table opens its rows. */
  void activate(State s, Node node) {
    switch (node) {
      case Node.Connection(var id) -> {
        var live = lives.get(id);
        if (live == null || ended(live.phase)) {
          open.add(node);
          connect(s, id);
        }
      }
      case Node.Query(var id) -> s.openQuery(id);
      case Node.Diagram(var id) -> DiagramTab.openSaved(s, id, s.tabs.main().active());
      case Node.OfTable(var id, var table) -> s.openTable(id, table);
      case Node.OfRoutine(var id, var routine) -> s.openRoutine(id, routine);
      case Node.OfKey(var id, var _, var key, var incoming) ->
        s.openTable(id, incoming ? key.table() : key.referenced());
      default -> {
        // The rest only open and close, which the tree does.
      }
    }
  }

  /** Connects anew, as far as is needed: the driver, the password, the server. */
  void connect(State s, UUID id) {
    connect(s, id, false);
  }

  /** As {@link #connect(State, UUID)}; with {@code typing}, the password is the user's to type. */
  private void connect(State s, UUID id, boolean typing) {
    s.acted();
    var profile = s.profile(id);
    if (profile == null) {
      return;
    }
    end(s, lives.remove(id));
    s.ended(id);
    s.agents.closeLanes(s, id);
    forgetBelow(s, new Node.Connection(id));
    open.add(new Node.Connection(id));
    var live = new Live(profile);
    live.typing = typing;
    lives.put(id, live);
    if (s.drivers == null) {
      live.phase = new Live.WithoutDrivers();
      return;
    }
    var want = Want.of(profile);
    var loaded = s.drivers.loaded(Driver.of(want.provider()), want.version());
    if (loaded != null) {
      password(s, live, loaded);
      return;
    }
    live.phase = new Live.ForDriver();
    var fetch = fetches.computeIfAbsent(want, w -> new Fetch((st, d) -> fetched(st, w, d)));
    if (fetch.step == null) {
      fetch.lookUp(s, want.provider(), want.version());
      fetch.start(s);
    }
  }

  private void fetched(State s, Want want, LoadedDriver driver) {
    for (var live : List.copyOf(lives.values())) {
      if (live.phase instanceof Live.ForDriver && Want.of(live.profile).equals(want)) {
        password(s, live, driver);
      }
    }
  }

  /** Not now, Cancel download or Escape: the connections that wait for the driver stay closed. */
  void stopFetch(State s, Want want) {
    fetches.get(want).stop();
    var names = new ArrayList<String>();
    for (var live : List.copyOf(lives.values())) {
      if (live.phase instanceof Live.ForDriver && Want.of(live.profile).equals(want)) {
        names.add(State.name(live.profile));
        drop(s, live.id());
      }
    }
    if (!names.isEmpty()) {
      s.tell(
          Callout.Kind.WARNING,
          String.join(", ", names) + " not connected, as " + Fetch.name(want.provider())
              + " is not downloaded.");
    }
  }

  /** A download is shown only while a connection is still waiting for that driver. */
  private Supplier<El> driverDialog(State s) {
    for (var entry : fetches.entrySet()) {
      var fetch = entry.getValue();
      if (!fetch.shows()) {
        continue;
      }
      var want = entry.getKey();
      for (var live : lives.values()) {
        if (live.phase instanceof Live.ForDriver && Want.of(live.profile).equals(want)) {
          return () -> CatalogDialogs.driver(s, fetch, want);
        }
      }
    }
    return null;
  }

  /**
   * The secrets kept for this session, else those in the keyring, else the user's; only the
   * user's where the user asked to type them.
   */
  private void password(State s, Live live, LoadedDriver driver) {
    live.driver = driver;
    var p = live.profile;
    if (p.provider().fileBased()) {
      connect(s, live, new char[0], new char[0], new char[0]);
      return;
    }
    if (live.typing) {
      promptSecrets(live, true, p.ssh().enabled(), usesTlsPassphrase(p), false);
      return;
    }
    var id = live.id();
    char[] keptDb = live.askDbPassword ? new char[0] : s.rememberedCopy(id);
    char[] keptSsh =
        p.ssh().enabled() && !live.askSshSecret ? s.rememberedSshSecretCopy(id) : new char[0];
    char[] keptTls = usesTlsPassphrase(p) && !live.askTlsPassphrase
        ? s.rememberedTlsPassphraseCopy(id)
        : new char[0];
    if (keptDb != null && keptSsh != null && keptTls != null) {
      resolveSecrets(s, live, keptDb, keptSsh, keptTls);
      return;
    }
    if (s.keyring == null) {
      wipeArrays(keptDb, keptSsh, keptTls);
      live.phase = new Live.ForKeyring();
      patience(s, live);
      return;
    }
    var secrets = s.secrets();
    if (secrets == null) {
      resolveSecrets(s, live, keptDb, keptSsh, keptTls);
      return;
    }
    readMissingFromKeyring(s, live, secrets, keptDb, keptSsh, keptTls);
  }

  private void readMissingFromKeyring(
      State s, Live live, SecretStore secrets, char[] keptDb, char[] keptSsh, char[] keptTls) {
    var id = live.id();
    live.phase = new Live.ReadingPassword();
    patience(s, live);
    var handover = new Live.Handover(keptDb, keptSsh, keptTls);
    live.handover = handover;
    live.work = s.app.background(
        "read a password",
        () -> {
          if (keptDb == null) {
            secrets.read(SecretKeys.databasePassword(id)).ifPresent(handover::put);
          }
          if (keptSsh == null) {
            secrets.read(SecretKeys.sshSecret(live.profile)).ifPresent(handover::putSshSecret);
          }
          if (keptTls == null) {
            secrets.read(SecretKeys.tlsPassphrase(id)).ifPresent(handover::putTlsPassphrase);
          }
          return handover;
        },
        given -> {
          live.work = null;
          live.handover = null;
          var taken = given.takeAll();
          if (taken != null) {
            resolveSecrets(s, live, taken.password, taken.sshSecret, taken.tlsPassphrase);
          }
        },
        _ -> {
          live.work = null;
          live.handover = null;
          handover.drop();
          promptSecrets(
              live, true, live.profile.ssh().enabled(), usesTlsPassphrase(live.profile), false);
        });
  }

  private void resolveSecrets(State s, Live live, char[] db, char[] ssh, char[] tls) {
    var p = live.profile;
    boolean missingDb = live.askDbPassword || db == null;
    boolean missingSsh = live.askSshSecret
        || p.ssh().enabled() && p.ssh().auth() == SshConfig.Auth.PASSWORD && ssh == null;
    if (!missingDb && !missingSsh && !live.askTlsPassphrase) {
      connect(s, live, db, orEmpty(ssh), orEmpty(tls));
      return;
    }
    // Keep already-resolved secrets on live until the user submits the missing prompt(s).
    live.wipeSecrets();
    live.password = db;
    live.sshSecret = ssh;
    live.tlsPassphrase = tls;
    promptSecrets(live, missingDb, missingSsh, live.askTlsPassphrase, false);
  }

  private static void promptSecrets(
      Live live, boolean askDb, boolean askSsh, boolean askTls, boolean silent) {
    live.askDbPassword = askDb;
    live.askSshSecret = askSsh;
    live.askTlsPassphrase = askTls;
    live.typed = "";
    live.typedSsh = "";
    live.typedTls = "";
    live.revealed = false;
    live.sshRevealed = false;
    live.tlsRevealed = false;
    live.keep = false;
    live.phase = new Live.ForPassword(silent);
  }

  private static boolean usesTlsPassphrase(ConnectionProfile profile) {
    return profile.tls() != Tls.OFF && profile.tlsConfig().hasClientCert();
  }

  private static char[] orEmpty(char[] value) {
    return value == null ? new char[0] : value;
  }

  private static void wipeArrays(char[]... values) {
    for (var value : values) {
      if (value != null) {
        Arrays.fill(value, '\0');
      }
    }
  }

  /**
   * Waiting for the keyring, to be found or to give the password, lasts at most {@link
   * State#KEYRING_SECONDS}: then the connection asks the user, and what the keyring says later is
   * dropped. A call to it that never returns keeps no connection from its password.
   */
  private void patience(State s, Live live) {
    var waiting = live.phase;
    s.app.after(State.KEYRING_SECONDS, () -> {
      if (live.phase == waiting && lives.get(live.id()) == live) {
        if (live.work != null) {
          live.work.cancel();
          live.work = null;
        }
        if (live.handover != null) {
          live.handover.drop();
          live.handover = null;
        }
        promptSecrets(
            live, true, live.profile.ssh().enabled(), usesTlsPassphrase(live.profile), true);
      }
    });
  }

  /** The system keyring was found: connections that waited for it go on. */
  void keyringFound(State s) {
    for (var live : List.copyOf(lives.values())) {
      if (live.phase instanceof Live.ForKeyring) {
        password(s, live, live.driver);
      }
    }
  }

  /** The password dialog's Connect: with what was typed, kept for this session if asked to. */
  void connectWith(State s, Live live) {
    var db = live.askDbPassword ? live.typed.toCharArray() : orEmpty(live.password);
    var ssh = live.askSshSecret ? live.typedSsh.toCharArray() : orEmpty(live.sshSecret);
    var tls = live.askTlsPassphrase ? live.typedTls.toCharArray() : orEmpty(live.tlsPassphrase);
    if (live.keep) {
      if (live.askDbPassword) {
        s.rememberPassword(live.id(), db.clone());
      }
      if (live.askSshSecret && ssh.length > 0) {
        s.rememberSshSecret(live.id(), ssh.clone());
      }
      if (live.askTlsPassphrase && tls.length > 0) {
        s.rememberTlsPassphrase(live.id(), tls.clone());
      }
      live.askDbPassword = false;
      live.askSshSecret = false;
      live.askTlsPassphrase = false;
    }
    connect(s, live, db, ssh, tls);
  }

  /**
   * Back to the password, after the server refused it; where its driver was deleted meanwhile, it
   * connects anew, which finds the driver again and then asks for the password.
   */
  void askPassword(State s, Live live) {
    if (s.drivers.version(live.driver) == null) {
      connect(s, live.id(), true);
      return;
    }
    var failure = live.phase instanceof Live.Failed f ? f.failure() : null;
    // end() wiped the last attempt. Ask again for unsaved inputs as well as the refused one.
    if (failure == ConnectionException.Failure.SSH_AUTH_REFUSED) {
      live.askSshSecret = true;
    } else if (failure == ConnectionException.Failure.TLS_CONFIG_INVALID) {
      live.askTlsPassphrase = true;
    } else {
      live.askDbPassword = true;
    }
    password(s, live, live.driver);
  }

  /** Opens the first connection, with the secrets, which are the live's now. */
  private void connect(
      State s, Live live, char[] password, char[] sshSecret, char[] tlsPassphrase) {
    var timeout = s.settings.connectTimeout();
    live.typed = "";
    live.typedSsh = "";
    live.typedTls = "";
    live.password = password;
    live.sshSecret = sshSecret;
    live.tlsPassphrase = tlsPassphrase;
    live.phase = new Live.Connecting();
    live.lane = lane(s, live);
    live.lane.open(servers, browsing(live.profile), live.credentials(), live.driver, timeout);
    record Opened(ServerVersion version, String database) {}
    // Right behind the opening, which it fails as.
    live.connecting = live.lane.ask(
        s.app,
        "connect to " + State.name(live.profile),
        Lane.Priority.VIEW,
        link -> new Opened(link.version(), link.database()),
        opened -> {
          live.connecting = null;
          var provider = live.profile.provider();
          var version = opened.version();
          // Where a connection reads one database only, the others get connections of their own.
          var database = provider.supports(Capability.CONNECTION_PER_DATABASE, version)
              ? opened.database()
              : null;
          live.phase =
              new Live.Connected(version, database, provider.supports(Capability.SCHEMAS, version));
          s.tell(Callout.Kind.SUCCESS, "Connected to " + State.name(live.profile));
          s.connected(live.id());
        },
        error -> {
          live.connecting = null;
          var checked = checked(live, error);
          var failure = checked instanceof ConnectionException e
              ? e.failure()
              : ConnectionException.Failure.OTHER;
          live.phase = new Live.Failed(failure, detail(checked), live.password.length > 0, timeout);
          end(s, live);
          s.unconnected(live.id());
          s.tell(
              Callout.Kind.DANGER,
              State.name(live.profile),
              Toasts.options().text(Words.title(failure)));
        });
    // Its databases are asked for right behind it, on its lane: they need no answer before.
    read(s, live, new Node.Connection(live.id()));
  }

  /**
   * A table's columns and, unless either read failed alone, its foreign keys in both directions
   * and its indexes.
   */
  private record TableRead(List<Column> columns, List<ForeignKey> keys, List<Index> indexes) {}

  private static TableRead readTable(Servers.Link link, Table table) throws CatalogException {
    var columns = link.columns(table);
    List<ForeignKey> keys = null;
    try {
      keys = link.foreignKeys(table);
    } catch (CatalogException e) {
      if (e.connectionLost() || Thread.currentThread().isInterrupted()) {
        throw e;
      }
    }
    List<Index> indexes = null;
    try {
      indexes = link.indexes(table);
    } catch (CatalogException e) {
      if (e.connectionLost() || Thread.currentThread().isInterrupted()) {
        throw e;
      }
    }
    return new TableRead(columns, keys, indexes);
  }

  private static List<Node> columnNodes(UUID id, List<Column> columns) {
    return columns.stream().map(x -> (Node) new Node.OfColumn(id, x)).toList();
  }

  /** Reads the children of the node on the connection that reads its database. */
  private void read(State s, Live live, Node node) {
    // The databases are read on the first connection, also while it opens.
    var c = live.phase instanceof Live.Connected connected ? connected : null;
    if (live.lane == null || c == null && !(node instanceof Node.Connection)) {
      return;
    }
    if (node instanceof Node.OfTable t) {
      // The columns are read once at a time: a read of them in the background gives way.
      if (live.scans.remove(node) instanceof Scan x && x.asked != null) {
        x.asked.cancel();
      }
      var id = live.id();
      var table = t.table();
      var asked = live.forgetting;
      read(s, live, t, link -> readTable(link, table), found -> {
        live.levels.put(node, new Read(columnNodes(id, found.columns())));
        if (found.keys() != null && !forgottenSince(live, table, asked)) {
          live.keys.put(table, found.keys());
        }
        // Forgetting a table's keys leaves its indexes: they follow its columns.
        if (found.indexes() != null) {
          live.indexes.put(table, found.indexes());
        }
      });
      return;
    }
    var call = children(live.id(), node, c);
    if (call == null) {
      return;
    }
    read(s, live, node, call, children -> {
      live.levels.put(node, new Read(children));
      databasesRead(s, node);
    });
  }

  private <T> void read(State s, Live live, Node node, Lane.Call<T, ?> call, Consumer<T> onRead) {
    var timeout = s.settings.connectTimeout();
    var lane = lane(s, live, database(node));
    var reading = new Reading();
    live.levels.put(node, reading);
    reading.asked = lane.ask(
        s.app,
        "read " + label(s, node),
        Lane.Priority.VIEW,
        call,
        result -> {
          if (live.levels.get(node) == reading) {
            onRead.accept(result);
            revealed(s);
          }
        },
        error -> {
          if (live.levels.get(node) == reading) {
            readFailed(s, live, node, lane, error, timeout);
          }
        });
  }

  /**
   * The call that reads the node's children, or null for a node that has none to read; the
   * connection is connected for any node but a connection's own.
   */
  private static Lane.Call<List<Node>, ?> children(UUID id, Node node, Live.Connected c) {
    return switch (node) {
      case Node.Connection n ->
        link -> link.databases().stream()
            .map(d -> (Node) new Node.OfDatabase(id, d))
            .toList();
      case Node.OfDatabase n
      when c.schemas() ->
        link -> link.schemas(n.database()).stream()
            .map(x -> (Node) new Node.OfSchema(id, x))
            .toList();
      case Node.OfDatabase n -> tables(id, n.database());
      case Node.OfSchema n -> tables(id, n.schema());
      case Node.OfRoutines n ->
        link -> link.routines(n.container()).stream()
            .map(r -> (Node) new Node.OfRoutine(id, r))
            .toList();
      case Node.OfRoutine _,
          Node.OfTable _,
          Node.OfColumn _,
          Node.ForeignKeys _,
          Node.KeyGroup _,
          Node.OfKey _,
          Node.Indexes _,
          Node.OfIndex _,
          Node.Problem _,
          Node.Folder _,
          Node.Query _,
          Node.Diagram _ -> null;
    };
  }

  /** A read of the node's children failed: the node says why, unless the connection was lost. */
  private void readFailed(
      State s, Live live, Node node, Lane lane, Exception error, Duration timeout) {
    switch (checked(live, error)) {
      case ConnectionException e -> {
        // The next read opens it again.
        if (live.lanes.remove(database(node), lane)) {
          lane.close();
        }
        live.levels.put(node, new NotOpened(e.failure(), e.detail(), timeout));
      }
      case CatalogException e
      when !e.connectionLost() -> live.levels.put(node, new NotRead(e.failure(), e.detail()));
      case Exception e -> lose(s, live, detail(e), discarded(e));
    }
    databasesRead(s, node);
  }

  /** A read in the background: under way while it has work, else why it failed. */
  static final class Scan {
    Lane.Asked asked;
    String failed;
  }

  /**
   * Reads every table of the database that the tree has not read, without opening its node, in one
   * call that waits behind what the tree and the tabs ask for ({@link Lane.Priority#AHEAD}): the
   * database's schemas, and the tables of all of them that are not the system's. What the tree has
   * read, or reads meanwhile, stays as it is. Go to table asks for it, and {@link #stop}s it when
   * the palette closes; null where nothing is read, as the connection is not connected or the
   * database is being read so already.
   */
  Scan scan(State s, Node.OfDatabase node) {
    var live = lives.get(node.id());
    if (!(live != null && live.phase instanceof Live.Connected c)) {
      return null;
    }
    var database = node.database();
    boolean schemas = c.schemas();
    return scan(
        s,
        live,
        node,
        "read the tables of " + database.name(),
        link -> readDatabase(link, database, schemas),
        found -> fill(live, node, found));
  }

  /** A database's schemas, null where the server has none, and the tables of all of them. */
  private record Found(List<Schema> schemas, List<Table> tables) {}

  private static Found readDatabase(Servers.Link link, Database database, boolean schemas)
      throws CatalogException {
    return new Found(schemas ? link.schemas(database) : null, link.allTables(database));
  }

  /**
   * Reads the table's columns and foreign keys where the tree has not, as {@link
   * #scan(State, Node.OfDatabase)} reads tables, for the completions and quick documentation of a
   * console, which {@link #stop}s it as it closes.
   */
  Scan scan(State s, Node.OfTable node) {
    var live = lives.get(node.id());
    if (live == null
        || !(live.phase instanceof Live.Connected)
        || live.levels.get(node) instanceof Reading) {
      return null; // the tree reads them already
    }
    var table = node.table();
    var asked = live.forgetting;
    return scan(
        s,
        live,
        node,
        "read the columns of " + table.name(),
        link -> readTable(link, table),
        found -> fill(live, node, found, asked));
  }

  /** Puts what was read of the table where the tree has not read it; its keys unless forgotten. */
  private static void fill(Live live, Node.OfTable node, TableRead found, long asked) {
    var table = node.table();
    var columnsUnread = unread(live.levels.get(node));
    if (columnsUnread) {
      live.levels.put(node, new Read(columnNodes(live.id(), found.columns())));
    }
    if (found.keys() != null && !forgottenSince(live, table, asked)) {
      live.keys.put(table, found.keys());
    }
    if (found.indexes() != null && (columnsUnread || !live.indexes.containsKey(table))) {
      live.indexes.put(table, found.indexes());
    }
  }

  /**
   * Reads what a lookup off the app's thread lacks, a database's tables or a table's columns, keys
   * and indexes, on the lane of the copy ({@link Live#copy}) that reads it, waiting for it, and
   * puts it into the copy. Returns what puts it into the tree on the app's thread, through {@link
   * #lookedUp}; null where the copy has no lane for it, as a database not opened yet.
   */
  static Consumer<Live> readInto(Live copy, Node node) throws Exception {
    var lane = laneOf(copy, database(node));
    if (lane == null) {
      return null;
    }
    long asked = copy.forgetting;
    Consumer<Live> put = switch (node) {
      case Node.OfTable t -> {
        var found = lane.call(link -> readTable(link, t.table()));
        yield live -> fill(live, t, found, asked);
      }
      case Node.OfDatabase d -> {
        boolean schemas = ((Live.Connected) copy.phase).schemas();
        var found = lane.call(link -> readDatabase(link, d.database(), schemas));
        yield live -> fill(live, d, found);
      }
      default -> null; // a lookup lacks nothing else
    };
    if (put != null) {
      if (copy.levels.get(node) instanceof Reading) {
        copy.levels.remove(node); // the tree's own read, which the copy does not wait for
      }
      put.accept(copy);
    }
    return put;
  }

  /** Reads a collection's sampled field paths for a lookup off the app's thread, as above. */
  static Consumer<Live> readPathsInto(Live copy, Table table) throws Exception {
    var lane = laneOf(copy, table.container().database().name());
    if (lane == null) {
      return null;
    }
    var found = lane.call(link -> link.paths(table));
    List<SampledPath> paths = found == null ? List.of() : List.copyOf(found);
    Consumer<Live> put = live -> live.paths.putIfAbsent(table, paths);
    put.accept(copy);
    return put;
  }

  /**
   * Puts what a lookup off the app's thread read of the node into the tree, while it is still the
   * connection that was copied and nothing at or above the node was forgotten since the copy, as
   * by a refresh.
   */
  void lookedUp(Live copy, Node node, Consumer<Live> put) {
    var live = lives.get(copy.id());
    if (live != null
        && live.lane == copy.lane
        && live.phase instanceof Live.Connected
        && !forgottenSince(live, node, copy.forgetting)) {
      put.accept(live);
    }
  }

  /**
   * Lazily samples a MongoDB collection's nested field paths in the background, only when shell
   * completions ask for them, avoiding a second {@code $sample} during ordinary tree browsing.
   */
  Scan scanPaths(State s, UUID id, Table table) {
    var live = lives.get(id);
    if (live == null
        || !(live.phase instanceof Live.Connected)
        || !live.profile.provider().keepsDocuments()
        || live.paths.containsKey(table)) {
      return null;
    }
    if (live.pathScans.get(table) instanceof Scan x && x.asked != null) {
      return null;
    }
    var database = table.container().database().name();
    var lane = lane(s, live, database);
    var scan = new Scan();
    live.pathScans.put(table, scan);
    scan.asked = lane.ask(
        s.app,
        "read the field paths of " + table.name(),
        Lane.Priority.AHEAD,
        link -> link.paths(table),
        found -> {
          if (live.pathScans.get(table) == scan) {
            live.pathScans.remove(table);
            live.paths.put(table, found == null ? List.of() : List.copyOf(found));
          }
        },
        error -> {
          if (live.pathScans.get(table) != scan) {
            return;
          }
          scan.asked = null;
          if (checked(live, error) instanceof ConnectionException) {
            if (live.lanes.remove(database, lane)) {
              lane.close();
            }
          }
        });
    return scan;
  }

  /** Stops a lazy nested-path scan if it is still the active one for {@code table}. */
  void stopPathScan(UUID id, Table table, Scan scan) {
    var live = lives.get(id);
    if (live != null && live.pathScans.get(table) == scan) {
      live.pathScans.remove(table);
      if (scan.asked != null) {
        scan.asked.cancel();
        scan.asked = null;
      }
    }
  }

  /** Caches nested field paths sampled elsewhere (e.g. a table tab's condition builder). */
  void pathsRead(UUID id, Table table, List<SampledPath> paths) {
    var live = lives.get(id);
    if (live != null && paths != null) {
      live.paths.put(table, List.copyOf(paths));
    }
  }

  /**
   * Reads a schema's or database's routines where the tree has not, for completions and quick
   * documentation of a console, which {@link #stop}s it as it closes.
   */
  Scan scan(State s, Node.OfRoutines node) {
    var live = lives.get(node.id());
    if (live == null
        || !(live.phase instanceof Live.Connected)
        || live.levels.get(node) instanceof Reading
        || live.levels.get(node) instanceof Read) {
      return null;
    }
    var id = live.id();
    var container = node.container();
    return scan(
        s,
        live,
        node,
        "read the routines of " + container.name(),
        link -> link.routines(container),
        found -> {
          if (unread(live.levels.get(node))) {
            live.levels.put(
                node,
                new Read(
                    found.stream().map(r -> (Node) new Node.OfRoutine(id, r)).toList()));
          }
        });
  }

  private <T> Scan scan(
      State s, Live live, Node node, String name, Lane.Call<T, ?> call, Consumer<T> fill) {
    if (live.scans.get(node) instanceof Scan x && x.asked != null) {
      return null;
    }
    var database = database(node);
    var lane = lane(s, live, database);
    var scan = new Scan();
    live.scans.put(node, scan);
    scan.asked = lane.ask(
        s.app,
        name,
        Lane.Priority.AHEAD,
        call,
        found -> {
          if (live.scans.get(node) == scan) {
            live.scans.remove(node);
            fill.accept(found);
          }
        },
        error -> {
          if (live.scans.get(node) != scan) {
            return;
          }
          scan.asked = null;
          switch (checked(live, error)) {
            case ConnectionException _ -> {
              if (live.lanes.remove(database, lane)) {
                lane.close(); // the next read opens it again
              }
              scan.failed = "The database could not be opened";
            }
            case CatalogException e when !e.connectionLost() -> scan.failed = title(e.failure());
            case Exception e -> {
              live.scans.remove(node);
              lose(s, live, detail(e), discarded(e));
            }
          }
        });
    return scan;
  }

  /** Ends the scan if it has not delivered: what it asked of its lane never runs or is cancelled. */
  void stop(Node node, Scan scan) {
    var live = lives.get(node.id());
    if (live != null && live.scans.get(node) == scan) {
      live.scans.remove(node);
      if (scan.asked != null) {
        scan.asked.cancel();
      }
    }
  }

  /** Puts what a scan read where the tree has not read it. */
  private static void fill(Live live, Node.OfDatabase node, Found found) {
    var schemas = found.schemas();
    var tables = found.tables();
    var id = live.id();
    if (unread(live.levels.get(node))) {
      live.levels.put(
          node,
          new Read(
              schemas == null
                  ? tables.stream().map(t -> (Node) new Node.OfTable(id, t)).toList()
                  : schemas.stream().map(x -> (Node) new Node.OfSchema(id, x)).toList()));
    }
    if (schemas == null || !(live.levels.get(node) instanceof Read(var children))) {
      return;
    }
    var bySchema = new HashMap<Schema, List<Node>>();
    for (var table : tables) {
      bySchema
          .computeIfAbsent((Schema) table.container(), x -> new ArrayList<>())
          .add(new Node.OfTable(id, table));
    }
    for (var child : children) {
      if (child instanceof Node.OfSchema x
          && !x.schema().system()
          && unread(live.levels.get(child))) {
        live.levels.put(child, new Read(List.copyOf(bySchema.getOrDefault(x.schema(), List.of()))));
      }
    }
  }

  /**
   * Takes the scans of databases at or below the node, or of the database the node is in, and adds
   * what they asked for to what is given up.
   */
  private static void stopScans(Live live, Node node, List<Lane.Asked> gone) {
    for (var entry : List.copyOf(live.scans.entrySet())) {
      if (entry.getKey().within(node) || node.within(entry.getKey())) {
        live.scans.remove(entry.getKey());
        if (entry.getValue().asked != null) {
          gone.add(entry.getValue().asked);
        }
      }
    }
  }

  /** Whether a level is to be read: not asked for yet, or failed. */
  static boolean unread(Level level) {
    return level == null || level instanceof NotRead || level instanceof NotOpened;
  }

  /**
   * The lane that reads the database's content: the first connection's, or where a connection
   * reads one database only, the database's own; null as the database stands for the first's.
   */
  private Lane lane(State s, Live live, String database) {
    return first(live, database) ? live.lane : further(s, live, database);
  }

  /**
   * That lane where it is open or opening, else null, also where its opening failed: a lookup then
   * asks the tree, which opens it anew.
   */
  private static Lane laneOf(Live live, String database) {
    if (first(live, database)) {
      return live.lane;
    }
    var lane = live.lanes.get(database);
    return lane == null || lane.broken() ? null : lane;
  }

  // Whether the first connection reads the database's content.
  private static boolean first(Live live, String database) {
    if (database == null) {
      return true; // the databases themselves, read also while it opens
    }
    var c = (Live.Connected) live.phase;
    return c.database() == null || database.equals(c.database());
  }

  /**
   * The lane that reads the database's content (or the first connection's when {@code database} is
   * null), or null while its connection is not connected.
   */
  Lane lane(State s, UUID id, String database) {
    var live = lives.get(id);
    return live != null && live.phase instanceof Live.Connected ? lane(s, live, database) : null;
  }

  /** Drops a further database lane whose open failed so the next read opens it anew. */
  void closeFailedFurtherLane(UUID id, String database, Lane lane) {
    var live = lives.get(id);
    if (live != null && database != null && live.lanes.remove(database, lane)) {
      lane.close();
    }
  }

  /**
   * The lane that reads the content of the schema or database, as the tree reads it, or null while
   * its connection is not connected.
   */
  Lane lane(State s, UUID id, Container container) {
    var live = lives.get(id);
    return live != null && live.phase instanceof Live.Connected
        ? lane(s, live, container.database().name())
        : null;
  }

  /** The lane that reads the table's rows, or null while its connection is not connected. */
  Lane lane(State s, UUID id, Table table) {
    var live = lives.get(id);
    return live != null && live.phase instanceof Live.Connected
        ? lane(s, live, table.container().database().name())
        : null;
  }

  /**
   * What the connection is now, while it lasts: a connection opened again is another, so that what
   * was asked of the one before is told apart from what is asked of it. Null while closed.
   */
  Live live(UUID id) {
    return lives.get(id);
  }

  /**
   * The connection for a console's estimates on the database, opened the first time it is asked
   * for, and anew where it could not be or is gone; null while the tree's connection is not
   * connected. Nothing else runs on it, as a function the plan runs may change its session for
   * good: on PostgreSQL one per database, on MariaDB and MySQL one, which each estimate puts on
   * its database. It is opened as the tree's further connections are, with the password the tree
   * keeps while connected, and closes with them.
   */
  Lane planner(State s, UUID id, String database) {
    return auxiliary(s, id, database, live -> live.planners, false);
  }

  /**
   * The connection for counts that may take long on the database, opened the first time it is
   * asked for, and anew where it could not be or is gone; null while the tree's connection is not
   * connected. Nothing else runs on it, so that a slow count does not hold up the tree or other
   * tables' pages: on PostgreSQL one per database, else one, as {@link #planner} does. On a SQL
   * server it is opened read-only at the server even for a writable profile.
   */
  Lane counter(State s, UUID id, String database) {
    return auxiliary(s, id, database, live -> live.counters, true);
  }

  /**
   * The connection for deciding whether a result is editable and writing its changes, opened the
   * first time it is asked for, and anew where it could not be or is gone; null while the tree's
   * connection is not connected. Nothing else runs on it, so that a write waiting on a lock holds
   * up neither the tree nor a console's reads: on PostgreSQL one per database, else one, as {@link
   * #planner} does.
   */
  Lane writer(State s, UUID id, String database) {
    return auxiliary(s, id, database, live -> live.writers, false);
  }

  /**
   * The connection that changes views' definitions on the database, opened the first time it is
   * asked for, and anew where it could not be or is gone; null while the tree's connection is not
   * connected. Nothing else runs on it, so that a long refresh of a materialized view holds up
   * neither the tree nor a table's writes: on PostgreSQL one per database, else one, as {@link
   * #planner} does. It closes with the tree's connection, and at Exit, which waits for it, as
   * {@link State#close(Lane, UUID, char[], String)} closes a lane.
   */
  Lane definitions(State s, UUID id, String database) {
    return auxiliary(s, id, database, live -> live.definitions, false);
  }

  /** The session of {@link #definitions}, as a notice of its closing names it. */
  static final String DEFINITIONS_SESSION = "the session that changes views";

  /** Exit: the connections that change views close, which it waits for, as a console's. */
  void endDefinitions(State s) {
    lives.values().forEach(live -> closeDefinitions(s, live));
  }

  private static void closeDefinitions(State s, Live live) {
    for (var lane : live.definitions.values()) {
      s.close(lane, live.id(), live.password, DEFINITIONS_SESSION);
    }
    live.definitions.clear();
  }

  private Lane auxiliary(
      State s, UUID id, String database, Function<Live, Map<String, Lane>> map, boolean readOnly) {
    var live = lives.get(id);
    if (live == null || !(live.phase instanceof Live.Connected c) || live.password == null) {
      return null;
    }
    var key = c.database() == null ? "" : database;
    var lanes = map.apply(live);
    var lane = lanes.get(key);
    if (lane == null || lane.broken()) {
      if (lane != null) {
        lane.close();
      }
      // Its loss is the call's alone, which fails without losing the tree's connection.
      lane = new Lane(e -> {});
      var profile = key.isEmpty() ? live.profile : live.profile.withDatabase(key);
      if (readOnly) {
        profile = browsing(profile);
      }
      lane.open(servers, profile, live.credentials(), live.driver, s.settings.connectTimeout());
      lanes.put(key, lane);
    }
    return lane;
  }

  /** The tree and counts use read-only sessions where the access mode is per session. */
  private static ConnectionProfile browsing(ConnectionProfile profile) {
    return profile.provider().keepsDocuments() || profile.provider().usesDatabaseUrl()
        ? profile
        : profile.withReadOnly(true);
  }

  /** Whether the connection is connected, so that its lanes can be used. */
  boolean connected(UUID id) {
    var live = id == null ? null : lives.get(id);
    return live != null && live.phase instanceof Live.Connected;
  }

  /**
   * Opens a connection of the console's own to the database, with the password and driver the
   * tree's connection got; null while that is not connected. It is no lane of the tree's: what
   * runs on it never holds up the tree or a table tab.
   */
  Live.Session session(State s, UUID id, String database) {
    return session(s, id, database, false);
  }

  /**
   * A session as {@link #session} opens it, read-only at the server as the tree's are, for what
   * only reads, such as a search or an export: what it runs cannot change the server's data, as a
   * view whose functions write.
   */
  Live.Session browsingSession(State s, UUID id, String database) {
    return session(s, id, database, true);
  }

  /**
   * As {@link #session(State, UUID, String)}, read-only at the server where {@code readOnly}, as
   * the tree's own are on a server of SQL, for a session that only reads.
   */
  Live.Session session(State s, UUID id, String database, boolean readOnly) {
    return openSession(s, id, database, readOnly, false);
  }

  /**
   * Opens a session of an AI agent's own to the database, read-only at the server where {@code
   * readOnly} and with the driver's local-file loading disabled.
   */
  Live.Session agentSession(State s, UUID id, String database, boolean readOnly) {
    return openSession(s, id, database, readOnly, true);
  }

  private Live.Session openSession(
      State s, UUID id, String database, boolean readOnly, boolean forAgent) {
    var live = lives.get(id);
    if (live == null || !(live.phase instanceof Live.Connected)) {
      return null;
    }
    // A console finds a lost connection in what its statements give, not through the tree.
    var lane = new Lane(_ -> {});
    var profile = database.isEmpty() ? live.profile : live.profile.withDatabase(database);
    if (readOnly) {
      // Agent read lanes are read-only on document servers too, so Commands.reads gates them.
      profile = forAgent ? profile.withReadOnly(true) : browsing(profile);
    }
    if (forAgent) {
      lane.openForAgent(
          servers, profile, live.credentials(), live.driver, s.settings.connectTimeout());
    } else {
      lane.open(servers, profile, live.credentials(), live.driver, s.settings.connectTimeout());
    }
    return new Live.Session(live, lane);
  }

  /** The schemas of the connection's database as the tree read them, or none where it has not. */
  List<Schema> schemas(UUID id, Database database) {
    var live = id == null ? null : lives.get(id);
    if (live != null
        && live.levels.get(new Node.OfDatabase(id, database)) instanceof Read(var children)) {
      return children.stream()
          .filter(Node.OfSchema.class::isInstance)
          .map(n -> ((Node.OfSchema) n).schema())
          .toList();
    }
    return List.of();
  }

  /** Whether the connected server holds schemas in its databases, false while not connected. */
  boolean schemas(UUID id) {
    var live = lives.get(id);
    return live != null && live.phase instanceof Live.Connected c && c.schemas();
  }

  /** The names of the connection's databases as the tree read them, or none where it has not. */
  List<String> databases(UUID id) {
    return databasesRead(id).stream().map(Database::name).toList();
  }

  /** The connection's databases as the tree read them, or none where it has not. */
  List<Database> databasesRead(UUID id) {
    var live = id == null ? null : lives.get(id);
    if (live != null && live.levels.get(new Node.Connection(id)) instanceof Read(var children)) {
      return children.stream().map(n -> ((Node.OfDatabase) n).database()).toList();
    }
    return List.of();
  }

  /**
   * The connection's one database that is not a system database, as the tree read them; empty
   * where it read none or several.
   */
  String onlyDatabase(UUID id) {
    var live = lives.get(id);
    if (live != null && live.levels.get(new Node.Connection(id)) instanceof Read(var children)) {
      var names = children.stream()
          .map(n -> ((Node.OfDatabase) n).database())
          .filter(d -> !d.system())
          .map(Database::name)
          .toList();
      return names.size() == 1 ? names.getFirst() : "";
    }
    return "";
  }

  /** Whether the tree reads the connection's databases now. */
  boolean readsDatabases(UUID id) {
    var live = lives.get(id);
    return live != null && live.levels.get(new Node.Connection(id)) instanceof Reading;
  }

  // The consoles that waited for the databases, to take the one there is, go on, read or not.
  private static void databasesRead(State s, Node node) {
    if (node instanceof Node.Connection(var id)) {
      s.consoles(id).forEach(c -> c.databasesRead(s));
    }
  }

  /** The version of the connected server, or null while it is not connected. */
  ServerVersion version(UUID id) {
    var live = lives.get(id);
    return live != null && live.phase instanceof Live.Connected c ? c.version() : null;
  }

  /** The tables, not views, that the tree has read of the connection, in no order. */
  List<Table> tablesRead(UUID id) {
    var live = lives.get(id);
    var tables = new ArrayList<Table>();
    if (live != null) {
      for (var level : live.levels.values()) {
        if (level instanceof Read(var children)) {
          for (var child : children) {
            if (child instanceof Node.OfTable t && t.table().kind() == Table.Kind.TABLE) {
              tables.add(t.table());
            }
          }
        }
      }
    }
    return tables;
  }

  /** The table's columns as the tree read them, or null where it has not. */
  List<Column> columns(UUID id, Table table) {
    return columns(lives.get(id), table);
  }

  /** The table's columns as read of the connection, which may be null, or null where they are not. */
  static List<Column> columns(Live live, Table table) {
    if (live != null
        && live.levels.get(new Node.OfTable(live.id(), table)) instanceof Read(var children)) {
      return children.stream().map(n -> ((Node.OfColumn) n).column()).toList();
    }
    return null; // not read, which differs from a table without columns
  }

  /** The table's foreign keys as the tree read them, or null where it has not. */
  List<ForeignKey> foreignKeys(UUID id, Table table) {
    return foreignKeys(lives.get(id), table);
  }

  static List<ForeignKey> foreignKeys(Live live, Table table) {
    return live == null ? null : live.keys.get(table);
  }

  /** The table's indexes as the tree read them, or null where it has not. */
  List<Index> indexes(UUID id, Table table) {
    return indexes(lives.get(id), table);
  }

  static List<Index> indexes(Live live, Table table) {
    return live == null ? null : live.indexes.get(table);
  }

  /** The collection's sampled nested field paths as read, or null where none were cached. */
  List<SampledPath> paths(UUID id, Table table) {
    return paths(lives.get(id), table);
  }

  static List<SampledPath> paths(Live live, Table table) {
    return live == null ? null : live.paths.get(table);
  }

  /** The container's routines as the tree read them, or null where it has not. */
  List<Routine> routines(UUID id, Container container) {
    return routines(lives.get(id), container);
  }

  static List<Routine> routines(Live live, Container container) {
    if (live != null
        && live.levels.get(new Node.OfRoutines(live.id(), container))
            instanceof Read(var children)) {
      return children.stream().map(n -> ((Node.OfRoutine) n).routine()).toList();
    }
    return null; // not read, which differs from a container without routines
  }

  /**
   * The table's foreign keys as read elsewhere, cached for the tree, consoles and table tabs
   * unless they were forgotten after the read was asked, at {@code asked}, a {@link
   * Live#forgetting}.
   */
  void foreignKeysRead(UUID id, Table table, List<ForeignKey> keys, long asked) {
    var live = lives.get(id);
    if (live != null && !forgottenSince(live, table, asked)) {
      live.keys.put(table, keys);
    }
  }

  private static void forget(Live live, Node node) {
    live.forgotten.put(node, ++live.forgetting);
  }

  private static boolean forgottenSince(Live live, Table table, long asked) {
    return forgottenSince(live, new Node.OfTable(live.id(), table), asked);
  }

  private static boolean forgottenSince(Live live, Node node, long asked) {
    return live.forgotten.entrySet().stream()
        .anyMatch(e -> e.getValue() > asked && node.within(e.getKey()));
  }

  /** Drops the table's cached foreign keys so the next reader fetches them anew. */
  void forgetForeignKeys(UUID id, Table table) {
    var live = lives.get(id);
    if (live != null) {
      live.keys.remove(table);
      forget(live, new Node.OfTable(id, table));
    }
  }

  /** The table's columns as read anew elsewhere, which the tree shows where it showed them. */
  void columnsRead(UUID id, Table table, List<Column> columns) {
    var live = lives.get(id);
    var node = new Node.OfTable(id, table);
    if (live != null && live.levels.get(node) instanceof Read) {
      live.levels.put(
          node,
          new Read(columns.stream().map(c -> (Node) new Node.OfColumn(id, c)).toList()));
    }
  }

  /**
   * A failure's own words, withheld where they hold the password of the connection they came
   * from, or where that connection has ended and its password is gone.
   */
  static String words(Live live, String detail) {
    return live == null || live.password == null || live.containsSecret(detail)
        ? ConnectionException.WITHHELD
        : detail;
  }

  /** A call found the connection gone: it is closed, and its node says so; once, and only it. */
  void lost(State s, Live live, String detail, boolean discarded) {
    if (live != null && lives.get(live.id()) == live && live.phase instanceof Live.Connected) {
      lose(s, live, detail, discarded);
    }
  }

  private static boolean discarded(Exception e) {
    return e instanceof CatalogException c && c.failure() == CatalogException.Failure.ABORTED
        || e instanceof QueryException q && q.failure() == QueryException.Failure.ABORTED;
  }

  /** Why the connection broke, in the words the tree and the tabs say it. */
  static String why(Live.Lost lost) {
    return lost.discarded()
        ? "The connection was closed, as the server did not stop a cancelled read."
        : "The connection was lost: the server closed it, or the network to it failed.";
  }

  /** Why the connection broke while it was open, or null where it did not. */
  Live.Lost lost(UUID id) {
    var live = lives.get(id);
    return live != null && live.phase instanceof Live.Lost l ? l : null;
  }

  /**
   * A lane of the connection, which tells it when a call, anyone's, found the connection gone,
   * also where whoever asked no longer waits.
   */
  private Lane lane(State s, Live live) {
    return new Lane(e -> s.app.post(() -> lost(s, live, detail(checked(live, e)), discarded(e))));
  }

  /** The connection to a further database, opened anew where it could not be or is gone. */
  private Lane further(State s, Live live, String database) {
    var lane = live.lanes.get(database);
    if (lane == null || lane.broken()) {
      if (lane != null) {
        lane.close();
      }
      lane = lane(s, live);
      lane.open(
          servers,
          browsing(live.profile.withDatabase(database)),
          live.credentials(),
          live.driver,
          s.settings.connectTimeout());
      live.lanes.put(database, lane);
    }
    return lane;
  }

  /**
   * Every failure of a connection passes here before anything of it is kept: as core's typed
   * failure, with its detail withheld where it holds the password the connection was given.
   */
  private static Exception checked(Live live, Exception error) {
    var detail = detail(error);
    // Without the password at hand nothing can be told apart, so nothing is shown.
    boolean withheld = live.password == null || live.containsSecret(detail);
    var shown = withheld ? ConnectionException.WITHHELD : detail;
    return switch (error) {
      case ConnectionException e when e.failure() == ConnectionException.Failure.UNFIT -> e;
      case ConnectionException e -> withheld ? ConnectionException.of(e.failure(), shown) : e;
      case CatalogException e -> withheld ? CatalogException.of(e.failure(), shown) : e;
      // A call of rows on the lane before failed it so; its kind of failure stays.
      case QueryException e ->
        CatalogException.of(
            switch (e.failure()) {
              case CONNECTION_LOST -> CatalogException.Failure.CONNECTION_LOST;
              case ABORTED -> CatalogException.Failure.ABORTED;
              case NOT_FOUND -> CatalogException.Failure.NOT_FOUND;
              case ACCESS_DENIED -> CatalogException.Failure.ACCESS_DENIED;
              case CANCELLED -> CatalogException.Failure.CANCELLED;
              case COLUMNS_CHANGED, CLAUSE_REFUSED, OTHER -> CatalogException.Failure.OTHER;
            },
            shown);
      default -> CatalogException.of(CatalogException.Failure.OTHER, shown);
    };
  }

  private static String detail(Exception error) {
    return switch (error) {
      case ConnectionException e -> e.detail();
      case CatalogException e -> e.detail();
      case QueryException e -> e.detail();
      default -> State.messageOf(error);
    };
  }

  private static Lane.Call<List<Node>, ?> tables(UUID id, Container container) {
    return link ->
        link.tables(container).stream().map(x -> (Node) new Node.OfTable(id, x)).toList();
  }

  /** The database whose content the node is, or null for a connection or a folder. */
  static String database(Node node) {
    return switch (node) {
      case Node.Folder n -> null;
      case Node.Connection n -> null;
      case Node.Query n -> null;
      case Node.Diagram n -> null;
      case Node.OfDatabase n -> n.database().name();
      case Node.OfSchema n -> n.schema().database().name();
      case Node.OfTable n -> n.table().container().database().name();
      case Node.OfColumn n -> n.column().table().container().database().name();
      case Node.ForeignKeys n -> n.table().container().database().name();
      case Node.KeyGroup n -> n.table().container().database().name();
      case Node.OfKey n -> n.table().container().database().name();
      case Node.Indexes n -> n.table().container().database().name();
      case Node.OfIndex n -> n.table().container().database().name();
      case Node.OfRoutines n -> n.container().database().name();
      case Node.OfRoutine n -> n.routine().container().database().name();
      case Node.Problem(var of) -> database(of);
    };
  }

  /** The connection broke: it is closed, and its node says so. */
  private void lose(State s, Live live, String detail, boolean discarded) {
    end(s, live);
    s.ended(live.id());
    live.phase = new Live.Lost(detail, discarded);
    s.agents.revoke(s, live.id(), "The connection was lost.");
    s.unconnected(live.id()); // a console that waited for the databases, whose read ended too
    var root = new Node.Connection(live.id());
    forgetBelow(s, root);
    s.tell(
        Callout.Kind.DANGER,
        State.name(live.profile),
        Toasts.options().text("The connection was lost."));
  }

  /** A foreign key appears at both ends. Reread already loaded neighbors without expanding them. */
  void tableChanged(State s, UUID id, TableChange change) {
    if (!connected(id)) return;
    var live = lives.get(id);
    var table = change.table();
    var related = new HashSet<Table>();
    for (var key : change.keys()) {
      if (key.reference() != null) related.add(key.reference().table());
    }
    // A rename or drop can also change the mapping of an existing key.
    live.keys.forEach((other, keys) -> {
      if (keys.stream().anyMatch(k -> k.table().equals(table) || k.referenced().equals(table))) {
        related.add(other);
      }
    });
    related.remove(table);
    refresh(s, new Node.OfTable(id, table));
    for (var other : related) {
      var node = new Node.OfTable(id, other);
      forgetForeignKeys(id, other);
      if (live.levels.get(node) instanceof Read || live.levels.get(node) instanceof Reading) {
        read(s, live, node);
      }
    }
  }

  /** Refresh: reads the node's children again, and forgets what was below them. */
  void refresh(State s, Node node) {
    var live = lives.get(node.id());
    if (node instanceof Node.Problem(var of)) {
      retry(s, of);
      return;
    }
    if (live == null || ended(live.phase)) {
      if (node instanceof Node.Connection) {
        connect(s, node.id());
      }
      return;
    }
    if (!(live.phase instanceof Live.Connected)) {
      return;
    }
    forgetBelow(s, node);
    var gone = new ArrayList<Lane.Asked>();
    stopScans(live, node, gone);
    for (var entry : List.copyOf(live.levels.entrySet())) {
      if (entry.getKey().within(node)) {
        if (entry.getValue() instanceof Reading r) {
          gone.add(r.asked);
        }
        live.levels.remove(entry.getKey());
      }
    }
    live.keys.keySet().removeIf(t -> new Node.OfTable(node.id(), t).within(node));
    live.indexes.keySet().removeIf(t -> new Node.OfTable(node.id(), t).within(node));
    live.paths.keySet().removeIf(t -> new Node.OfTable(node.id(), t).within(node));
    live.pathScans.entrySet().removeIf(e -> {
      if (new Node.OfTable(node.id(), e.getKey()).within(node)) {
        if (e.getValue().asked != null) {
          gone.add(e.getValue().asked);
        }
        return true;
      }
      return false;
    });
    forget(live, node);
    Lane.cancel(gone);
    if (node instanceof Node.Connection) {
      // The databases are read anew: their connections go, those still opening too.
      live.lanes.values().forEach(Lane::close);
      live.lanes.clear();
    }
    open.add(node);
    read(s, live, node);
  }

  /** Try again at a node that failed: connects again, or reads again. */
  void retry(State s, Node node) {
    var live = lives.get(node.id());
    if (node instanceof Node.Connection || live == null || ended(live.phase)) {
      connect(s, node.id());
    } else {
      refresh(s, node);
    }
  }

  /** Closes what is open below the node, and selects the node if the selection was there. */
  private void forgetBelow(State s, Node node) {
    open.removeIf(n -> !n.equals(node) && n.within(node));
    if (s.selected != null && s.selected.within(node)) {
      s.selected = node;
    }
  }

  /**
   * Disconnect: cancels what runs, closes its connections in the background, folds its node, and
   * ends its consoles' sessions, after their questions where something may be open in them.
   */
  void disconnect(State s, UUID id) {
    disconnect(s, new Guard.Act("disconnect", id), id, () -> {});
  }

  private void disconnect(State s, Guard.Act act, UUID id, Runnable then) {
    var profile = s.profile(id);
    var name = profile == null ? "the connection" : State.name(profile);
    if (s.guard.asks(
        s, act, name + " disconnects", s.sessions(id), () -> disconnect(s, act, id, then))) {
      return;
    }
    var live = lives.get(id);
    boolean was = live != null && live.phase instanceof Live.Connected;
    s.agents.revoke(s, id, "The connection was disconnected.");
    drop(s, id);
    s.consoles(id).forEach(ConsoleTab::end);
    if (was) {
      s.tell("Disconnected from " + State.name(live.profile));
    }
    then.run();
  }

  /**
   * Forgets the tree's connection: what runs is cancelled and its connections closed; no word of
   * it. Its consoles' sessions are their own and stay; a console that waited for it says why.
   */
  void drop(State s, UUID id) {
    end(s, lives.remove(id));
    s.ended(id);
    s.unconnected(id);
    open.removeIf(n -> n.id().equals(id));
    if (s.selected != null && s.selected.id().equals(id)) {
      s.selected = new Node.Connection(id);
    }
    for (var entry : fetches.entrySet()) {
      if (entry.getValue().step != null && waiting(entry.getKey()) == 0) {
        entry.getValue().stop(); // no connection waits for it any more
      }
    }
  }

  private int waiting(Want want) {
    int n = 0;
    for (var live : lives.values()) {
      if (live.phase instanceof Live.ForDriver && Want.of(live.profile).equals(want)) {
        n++;
      }
    }
    return n;
  }

  /**
   * Ends what the connection began: its work is cancelled, its reads too, which interrupts them on
   * their lanes, and its connections close on threads of their own; nothing here waits for a
   * server.
   */
  private static void end(State s, Live live) {
    if (live == null) {
      return;
    }
    closeDefinitions(s, live); // what a change left running may not end in time, which it says
    if (live.work != null) {
      live.work.cancel();
      live.work = null;
    }
    if (live.handover != null) {
      live.handover.drop();
      live.handover = null;
    }
    var gone = new ArrayList<Lane.Asked>();
    if (live.connecting != null) {
      gone.add(live.connecting);
      live.connecting = null;
    }
    for (var level : live.levels.values()) {
      if (level instanceof Reading r) {
        gone.add(r.asked);
      }
    }
    stopScans(live, new Node.Connection(live.id()), gone);
    Lane.cancel(gone);
    live.levels.clear();
    live.keys.clear();
    live.indexes.clear();
    live.paths.clear();
    live.pathScans.values().forEach(scan -> {
      if (scan.asked != null) {
        gone.add(scan.asked);
      }
    });
    live.pathScans.clear();
    if (live.lane != null) {
      live.lane.close();
      live.lane = null;
    }
    live.lanes.values().forEach(Lane::close);
    live.lanes.clear();
    live.planners.values().forEach(Lane::close);
    live.planners.clear();
    live.counters.values().forEach(Lane::close);
    live.counters.clear();
    live.writers.values().forEach(Lane::close);
    live.writers.clear();
    live.wipeSecrets();
  }

  /** A window of tabs closed: what it was to ask goes to the main window. */
  void closed(TabGroups.Frame<Tab> window) {
    for (var live : lives.values()) {
      if (live.window == window) {
        live.window = null;
      }
    }
  }

  /** The window closes: everything ends, without waiting for a server. */
  void closeAll(State s) {
    lives.values().forEach(live -> end(s, live));
    lives.clear();
    fetches.values().forEach(Fetch::close);
  }

  /** The tree's connections that use the version of the driver or decided on it, by name. */
  List<String> users(State s, Driver driver, String version) {
    return lives.values().stream()
        .filter(live -> !ended(live.phase)
            && Driver.of(live.profile.provider()).equals(driver)
            && version.equals(version(s, live)))
        .map(live -> State.name(live.profile))
        .toList();
  }

  /** The version the connection decided on: its driver's, or the one its fetch found; or null. */
  private String version(State s, Live live) {
    if (live.driver != null) {
      return s.drivers.version(live.driver);
    }
    var fetch = fetches.get(Want.of(live.profile));
    return live.phase instanceof Live.ForDriver
            && fetch != null
            && fetch.known instanceof Fetch.Found f
        ? f.version()
        : null;
  }

  /** Edit or Delete on a connection: asks to disconnect first while it is connected. */
  void change(State s, ConnectionProfile profile, Then then) {
    if (active(profile.id())) {
      disconnecting = new Disconnecting(profile, then);
      return;
    }
    // Its consoles' sessions end too, as their connection changes or goes.
    disconnect(s, act(profile, then), profile.id(), () -> go(s, profile, then));
  }

  /** Edit's or Delete's act, which its disconnect asks for. */
  private static Guard.Act act(ConnectionProfile profile, Then then) {
    return then == Then.DELETE ? State.deleteAct(profile) : new Guard.Act("edit", profile.id());
  }

  /**
   * The edit or the delete, once disconnected: refused where a dialog was opened meanwhile, as
   * while a console's question waited, which it would replace.
   */
  private static void go(State s, ConnectionProfile profile, Then then) {
    if (s.dialogs.anyOpen()) {
      s.tell(
          Callout.Kind.WARNING,
          "Another dialog is open, so " + State.name(profile) + " was not "
              + (then == Then.EDIT ? "opened for editing." : "asked about deleting."));
      return;
    }
    switch (then) {
      case EDIT -> s.edit(profile);
      case DELETE -> s.askDelete(profile);
    }
  }

  /** The question's Disconnect: and then the edit or the delete. */
  void disconnectAndGo(State s) {
    var d = disconnecting;
    disconnecting = null;
    disconnect(s, act(d.profile(), d.then()), d.profile().id(), () -> go(s, d.profile(), d.then()));
  }

  /** Copy name: the node's own name, without its type. */
  void copyName(State s, Node node) {
    s.app.clipboard().write(name(s, node));
    s.tell("Copied " + name(s, node));
  }

  private static String name(State s, Node node) {
    return switch (node) {
      case Node.Folder(var id) -> s.folder(id).name();
      case Node.Connection(var id) -> State.name(s.profile(id));
      case Node.Query(var id) -> s.query(id).name();
      case Node.Diagram(var id) -> s.diagram(id).name();
      case Node.OfDatabase n -> n.database().name();
      case Node.OfSchema n -> n.schema().name();
      case Node.OfTable n -> n.table().name();
      case Node.OfColumn n -> n.column().name();
      case Node.ForeignKeys _ -> "Foreign keys";
      case Node.KeyGroup n -> n.incoming() ? "Referenced by" : "References";
      case Node.OfKey n -> n.key().name();
      case Node.Indexes _ -> "Indexes";
      case Node.OfIndex n -> n.index().name();
      case Node.OfRoutines _ -> "Routines";
      case Node.OfRoutine n -> n.routine().name();
      case Node.Problem(var of) -> name(s, of);
    };
  }

  // The view

  /** The text of a node's row. */
  String label(State s, Node node) {
    return switch (node) {
      case Node.Problem(var of) -> problem(s, of).title();
      // Overloads of one name apart.
      case Node.OfRoutine n -> n.routine().label();
      default -> name(s, node);
    };
  }

  /** The muted text after a node's name: a column's type, a key's mapping, a server's kind. */
  String detail(State s, Node node) {
    return switch (node) {
      case Node.OfColumn n ->
        ForeignKeys.columnDetail(n.column(), foreignKeys(n.id(), n.column().table()));
      case Node.OfKey n -> {
        var profile = s.profile(n.id());
        yield ForeignKeys.detail(
            n.table(), n.key(), n.incoming(), profile == null ? null : profile.provider());
      }
      case Node.OfIndex n -> indexDetail(n.index());
      case Node.OfRoutine n -> routineDetail(n.routine());
      case Node.Connection(var id) -> s.profile(id).provider().displayName();
      case Node.Query(var id) -> QueryDialog.languageLabel(s.query(id).language());
      case Node.Diagram(var id) -> diagramDetail(s, id);
      case Node.OfTable n when n.table().kind() == Table.Kind.MATERIALIZED -> "materialized";
      default -> null;
    };
  }

  // A workspace diagram's muted detail: its target table, schema or database, with its connection.
  private static String diagramDetail(State s, UUID id) {
    var d = s.diagram(id);
    if (d == null) {
      return null;
    }
    var target = diagramTarget(d);
    var profile = s.profile(d.connection());
    return profile == null ? target : State.name(profile) + " · " + target;
  }

  private static String diagramTarget(Workspace.Diagram d) {
    if (!d.table().isEmpty()) {
      return d.table();
    }
    return d.schema().isEmpty() ? d.database() : d.schema();
  }

  // What a function returns, or what the routine is where it returns nothing.
  private static String routineDetail(Routine routine) {
    return switch (routine.kind()) {
      case FUNCTION -> routine.returns();
      case PROCEDURE -> "procedure";
      case AGGREGATE -> routine.returns() + " · aggregate";
      case WINDOW -> routine.returns() + " · window";
    };
  }

  private static String indexDetail(Index index) {
    var detail =
        new StringBuilder("(").append(String.join(", ", index.columns())).append(')');
    if (index.primary()) {
      detail.append(" · primary key");
    } else if (index.unique()) {
      detail.append(" · unique");
    }
    if (!index.detail().isEmpty()) {
      detail.append(" · ").append(index.detail());
    }
    return detail.toString();
  }

  /**
   * Why a node could not be opened or read, and what the user can do.
   *
   * @param password whether the user can enter the password again
   */
  record Trouble(String title, String text, boolean password) {}

  /** What went wrong at the node, or null. */
  Trouble problem(State s, Node node) {
    var live = lives.get(node.id());
    if (live == null) {
      return null;
    }
    if (failedWhole(live, node)) {
      var p = live.profile;
      return switch (live.phase) {
        case Live.Failed(var failure, var detail, var withPassword, var timeout) -> {
          var note = failure == ConnectionException.Failure.UNFIT
              ? "Its settings cannot connect as they are. Edit the connection to complete them."
              : Words.note(failure, p, withPassword, timeout);
          yield new Trouble(
              Words.title(failure),
              join(note, detail),
              failure == ConnectionException.Failure.LOGIN_REFUSED
                  || failure == ConnectionException.Failure.SSH_AUTH_REFUSED
                  || failure == ConnectionException.Failure.TLS_CONFIG_INVALID
                      && usesTlsPassphrase(p));
        }
        case Live.Lost l -> new Trouble("Disconnected", join(why(l), l.detail()), false);
        case Live.WithoutDrivers _ ->
          new Trouble(
              "No driver",
              "A script run downloads no drivers, so connections cannot be opened.",
              false);
        default -> null;
      };
    }
    return switch (live.levels.get(node)) {
      case NotRead(var failure, var detail) ->
        new Trouble(title(failure), join(text(failure, s, node), detail), false);
      case NotOpened(var failure, var detail, var timeout) ->
        new Trouble(
            "The database could not be opened",
            join(
                Words.note(
                    failure,
                    database(node) == null
                        ? live.profile
                        : live.profile.withDatabase(database(node)),
                    true,
                    timeout),
                detail),
            false);
      case null, default -> null;
    };
  }

  /**
   * Whether the node is a connection that failed as a whole, shown by a row of its own and the
   * callout's actions. Any other node's failed read, a connected connection's databases too, shows
   * in the tree's row of its failure, with its action.
   */
  static boolean failedWhole(Live live, Node node) {
    return node instanceof Node.Connection && !(live.phase instanceof Live.Connected);
  }

  /** A note and the server's words below it, either of which may be missing. */
  static String join(String note, String detail) {
    if (note == null) {
      return detail;
    }
    return detail == null || detail.isEmpty() ? note : note + "\n" + detail;
  }

  private static String title(CatalogException.Failure failure) {
    return switch (failure) {
      case CONNECTION_LOST, ABORTED -> "Disconnected";
      case NOT_FOUND -> "Not found";
      case ACCESS_DENIED -> "Access denied";
      case WRONG_DATABASE -> "Wrong database";
      case CANCELLED -> "Cancelled";
      case OTHER -> "Could not be read";
    };
  }

  private String text(CatalogException.Failure failure, State s, Node node) {
    var name = name(s, node);
    return switch (failure) {
      case CONNECTION_LOST -> "The connection was lost.";
      case ABORTED -> "The connection was closed, as the server did not stop a cancelled read.";
      case NOT_FOUND ->
        name + " is no longer there, or this user may not see it. Refresh what holds it.";
      case ACCESS_DENIED -> "The server does not let this user read what " + name + " holds.";
      case WRONG_DATABASE -> "The connection is to another database than the one of " + name + ".";
      case CANCELLED -> "The server cancelled the read.";
      case OTHER -> "The server could not tell what " + name + " holds.";
    };
  }

  /** The callout under the tree for the selected node or its failure row, or null. */
  El callout(State s) {
    var node = s.selected instanceof Node.Problem(var of) ? of : s.selected;
    if (node == null) {
      return null;
    }
    var trouble = problem(s, node);
    if (trouble == null) {
      return null;
    }
    var live = lives.get(node.id());
    // A console in front that could not run says it already, where the run was asked for.
    for (var group : s.tabs.groups()) {
      if (failedWhole(live, node)
          && group.activeTab() instanceof ConsoleTab x
          && x.activity instanceof ConsoleTab.Stranded
          && node.id().equals(x.id)) {
        return null;
      }
    }
    var actions = new ArrayList<El>();
    if (trouble.password()) {
      actions.add(button(SECONDARY, "Enter password…", () -> askPassword(s, live)));
    }
    // The tree's row of a node's failed read has Try again itself.
    if (failedWhole(live, node)) {
      actions.add(button(SECONDARY, TRY_AGAIN, () -> retry(s, node)));
    }
    return Callout.callout(
        Callout.Kind.DANGER, trouble.title(), trouble.text(), actions.toArray(El[]::new));
  }

  /** The item of a connection's and a database's menu that opens Run SQL file. */
  static final String FILE_RUN = "Run SQL file…";

  /** The context menu of the selected node. */
  List<Menu.Item> items(State s, Node node) {
    if (node == null) {
      return List.of();
    }
    var live = lives.get(node.id());
    boolean connected = live != null && live.phase instanceof Live.Connected;
    Menu.Item refresh = Menu.item("Refresh", connected ? () -> refresh(s, node) : null)
        .icon(Symbol.ARROW_CLOCKWISE);
    Menu.Item copy = Menu.item("Copy name", () -> copyName(s, node)).icon(Symbol.COPY);
    return switch (node) {
      case Node.Folder n -> {
        if (s.folder(n.id()) == null) {
          yield List.of();
        }
        yield List.of(
            Menu.item("New connection…", s.canChange() ? s::newConnection : null)
                .icon(Symbol.ADD),
            Menu.item("New query…", s.canChange() ? s::newQuery : null).icon(Symbol.DOCUMENT),
            Menu.item("New folder…", s.canAddFolder() ? s::newFolder : null).icon(Symbol.FOLDER),
            Menu.separator(),
            Menu.item("Rename…", () -> s.askRenameFolder(n.id())).icon(Symbol.EDIT),
            moveTo(s, n),
            Menu.separator(),
            Menu.item(DELETE, () -> s.askDeleteFolder(n.id()))
                .icon(Symbol.DELETE)
                .danger());
      }
      case Node.Query n -> {
        var q = s.query(n.id());
        if (q == null) {
          yield List.of();
        }
        yield List.of(
            Menu.item("Open", () -> s.openQuery(q.id())).icon(Glyphs.query(q.language())),
            Menu.separator(),
            Menu.item("Rename…", () -> s.askRenameQuery(q.id())).icon(Symbol.EDIT),
            Menu.item("Duplicate", () -> s.duplicateQuery(q)).icon(Symbol.COPY),
            moveTo(s, n),
            Menu.separator(),
            Menu.item(DELETE, () -> s.askDeleteQuery(q.id()))
                .icon(Symbol.DELETE)
                .danger());
      }
      case Node.Diagram n -> {
        var d = s.diagram(n.id());
        if (d == null) {
          yield List.of();
        }
        yield List.of(
            Menu.item(
                    "Open", () -> DiagramTab.openSaved(s, d.id(), s.tabs.main().active()))
                .icon(Symbol.SHAPES),
            Menu.separator(),
            Menu.item("Rename…", () -> s.askRenameDiagram(d.id())).icon(Symbol.EDIT),
            Menu.item("Duplicate", () -> s.duplicateDiagram(d)).icon(Symbol.COPY),
            moveTo(s, n),
            Menu.separator(),
            Menu.item(DELETE, () -> s.askDeleteDiagram(d.id()))
                .icon(Symbol.DELETE)
                .danger());
      }
      case Node.Connection n -> connectionItems(s, n, refresh, copy);
      case Node.Problem n ->
        List.of(Menu.item(TRY_AGAIN, () -> retry(s, n.of())).icon(Symbol.ARROW_CLOCKWISE));
      case Node.OfTable n -> tableItems(s, n, connected, refresh, copy);
      case Node.OfDatabase(var id, var database) ->
        containerItems(s, id, database, connected, refresh, copy);
      case Node.OfSchema(var id, var schema) ->
        containerItems(s, id, schema, connected, refresh, copy);
      case Node.ForeignKeys(var id, var table) ->
        List.of(Menu.item(
                "Refresh", connected ? () -> refresh(s, new Node.OfTable(id, table)) : null)
            .icon(Symbol.ARROW_CLOCKWISE));
      case Node.KeyGroup(var id, var table, var _) ->
        List.of(Menu.item(
                "Refresh", connected ? () -> refresh(s, new Node.OfTable(id, table)) : null)
            .icon(Symbol.ARROW_CLOCKWISE));
      case Node.OfKey _ -> List.of(copy);
      case Node.Indexes(var id, var table) ->
        List.of(Menu.item(
                "Refresh", connected ? () -> refresh(s, new Node.OfTable(id, table)) : null)
            .icon(Symbol.ARROW_CLOCKWISE));
      case Node.OfIndex _ -> List.of(copy);
      case Node.OfRoutines n -> {
        var changes = changesRoutines(s, n.id());
        yield List.of(
            Menu.item(
                    "New function…",
                    changes
                        ? () -> s.newRoutine(n.id(), n.container(), Routine.Kind.FUNCTION)
                        : null)
                .icon(Symbol.MATH_FORMULA),
            Menu.item(
                    "New procedure…",
                    changes
                        ? () -> s.newRoutine(n.id(), n.container(), Routine.Kind.PROCEDURE)
                        : null)
                .icon(Symbol.CODE),
            Menu.separator(),
            refresh);
      }
      case Node.OfRoutine(var id, var routine) -> {
        var profile = s.profile(id);
        boolean called = profile != null
            && profile.provider().dialect().routines().uncalled(routine).isEmpty();
        Menu.Item again = Menu.item(
                "Refresh",
                connected ? () -> refresh(s, new Node.OfRoutines(id, routine.container())) : null)
            .icon(Symbol.ARROW_CLOCKWISE);
        var items = new ArrayList<Menu.Item>();
        items.add(Menu.item("Open", () -> s.openRoutine(id, routine)).icon(Symbol.CODE));
        if (called) {
          items.add(Menu.item("Run…", connected ? () -> s.runRoutine(id, routine) : null)
              .icon(Symbol.PLAY));
        }
        items.add(Menu.separator());
        items.add(again);
        items.add(copy);
        items.add(Menu.separator());
        items.add(
            Menu.item("Drop…", changesRoutines(s, id) ? () -> s.dropRoutine(id, routine) : null)
                .icon(Symbol.DELETE)
                .danger());
        yield items;
      }
      default -> List.of(refresh, copy);
    };
  }

  /** Shared by the tree and the active connection's menu in the title bar. */
  private List<Menu.Item> connectionItems(
      State s, Node.Connection node, Menu.Item refresh, Menu.Item copy) {
    var id = node.id();
    var profile = s.profile(id);
    if (profile == null) {
      return List.of();
    }
    var provider = profile.provider();
    var tools = new ArrayList<Menu.Item>();
    if (s.canMonitor(id)) {
      tools.add(
          Menu.item("Server monitor", () -> s.openMonitor(id, s.tabs.main().active()))
              .icon(Symbol.SERVER));
    }
    if (!provider.keepsDocuments()) {
      tools.add(runFile(s, id, ""));
    }
    if (provider.sqlServer()) {
      tools.add(copyTables(s, id, null));
    }
    var items = new ArrayList<Menu.Item>();
    items.add(Menu.item("New console", () -> s.openConsole(id)).icon(Symbol.CODE));
    items.add(group("Server tools", Symbol.SERVER, tools));
    items.add(Menu.separator());
    if (active(id)) {
      items.add(refresh);
      items.add(Menu.item("Disconnect", () -> disconnect(s, id)).icon(Symbol.PLUG_DISCONNECTED));
    } else {
      items.add(Menu.item("Connect", () -> activate(s, node)).icon(Symbol.PLUG_CONNECTED));
    }
    items.add(Menu.separator());
    items.add(Menu.submenu(
            "Profile",
            List.of(
                Menu.item("Edit…", () -> change(s, profile, Then.EDIT)).icon(Symbol.EDIT),
                Menu.item("Duplicate", () -> s.duplicate(profile)).icon(Symbol.COPY),
                copy))
        .icon(Symbol.SETTINGS));
    items.add(Menu.submenu("Color", colors(s, profile)));
    items.add(moveTo(s, node));
    items.add(Menu.separator());
    items.add(Menu.item(DELETE, () -> change(s, profile, Then.DELETE))
        .icon(Symbol.DELETE)
        .danger());
    return items;
  }

  /** A provider with just one action in a group offers it directly. */
  private static Menu.Item group(String label, Symbol icon, List<Menu.Item> actions) {
    return actions.size() == 1
        ? actions.getFirst()
        : Menu.submenu(label, actions).icon(icon);
  }

  private static Menu.Item runFile(State s, UUID id, String database) {
    return Menu.item(FILE_RUN, s.canRunFile(id) ? () -> s.openFileRun(id, database) : null)
        .icon(Symbol.DOCUMENT);
  }

  private static List<Menu.Item> tableItems(
      State s, Node.OfTable n, boolean connected, Menu.Item refresh, Menu.Item copy) {
    var id = n.id();
    var table = n.table();
    var open = Menu.item("Open", () -> s.openTable(id, table)).icon(Symbol.TABLE);
    var profile = s.profile(id);
    if (profile == null) {
      return List.of(open, refresh, copy);
    }
    var container = table.container();
    var scope = Optional.of(table);
    if (profile.provider().keepsDocuments()) {
      return List.of(
          open, typesItem(s, connected, id, container, scope), Menu.separator(), refresh, copy);
    }
    boolean changes = connected && !profile.readOnly();
    boolean view = table.kind().isView() && profile.provider().sqlServer();
    var items = new ArrayList<Menu.Item>();
    items.add(open);
    if (table.kind() == Table.Kind.TABLE) {
      items.add(Menu.item("Edit table…", changes ? () -> s.dialogs.editTable(s, id, table) : null)
          .icon(Symbol.EDIT));
      items.add(Menu.separator());
      items.add(tableData(s, id, table, connected, profile.provider().sqlServer()));
      items.add(structure(s, id, container, scope, connected));
    } else {
      if (view) {
        addViewActions(items, s, id, table, connected, changes);
      }
      items.add(Menu.separator());
      items.add(exportItem(s, connected, id, container, table));
      items.add(typesItem(s, connected, id, container, scope));
    }
    items.add(Menu.separator());
    items.add(refresh);
    items.add(copy);
    if (view) {
      items.add(Menu.separator());
      items.add(Menu.item(
              "Drop view…",
              changes
                  ? () -> s.openView(id, table, s.tabs.main().active(), ViewTab.Then.DROP)
                  : null)
          .icon(Symbol.DELETE)
          .danger());
    }
    return items;
  }

  private static void addViewActions(
      List<Menu.Item> items, State s, UUID id, Table table, boolean connected, boolean changes) {
    items.add(
        Menu.item("Definition", connected ? () -> s.openView(id, table) : null).icon(Symbol.CODE));
    if (table.kind() == Table.Kind.MATERIALIZED) {
      items.add(Menu.item(
              "Refresh rows…",
              changes
                  ? () -> s.openView(id, table, s.tabs.main().active(), ViewTab.Then.REFRESH)
                  : null)
          .icon(Symbol.ARROW_SYNC));
    }
  }

  private static Menu.Item tableData(
      State s, UUID id, Table table, boolean connected, boolean server) {
    var data = new ArrayList<Menu.Item>();
    data.add(exportItem(s, connected, id, table.container(), table));
    data.add(Menu.item(IMPORT, connected ? () -> s.openImport(id, table) : null)
        .icon(Symbol.ARROW_IMPORT));
    if (server) {
      data.add(Menu.item(
              SyncTab.COMPARE_DATA,
              SyncTab.comparable(s, id, table)
                  ? () -> s.openSync(id, table, s.tabs.main().active())
                  : null)
          .icon(Symbol.ARROW_SYNC));
    }
    return Menu.submenu("Data", data).icon(Symbol.DATABASE);
  }

  /** What exports the data of tables, and imports a file into a table. */
  static final String EXPORT = "Export data…";

  static final String IMPORT = "Import data…";

  /** Export data… of the container's tables, the table checked alone where one is given. */
  private static Menu.Item exportItem(
      State s, boolean connected, UUID id, Container container, Table table) {
    return Menu.item(EXPORT, connected ? () -> s.openDataExport(id, container, table) : null)
        .icon(Symbol.ARROW_EXPORT_LTR);
  }

  /** TypeScript types of the container's tables and views, or of the one given, in the main window. */
  private static Menu.Item typesItem(
      State s, boolean connected, UUID id, Container container, Optional<Table> table) {
    return Menu.item(
            TypesTab.TITLE,
            connected ? () -> s.openTypes(id, container, table, s.tabs.main().active()) : null)
        .icon(Symbol.BRACES);
  }

  /** Whether the connection's tables are written to files and read from them: those of SQL. */
  static boolean files(State s, UUID id) {
    var profile = s.profile(id);
    return profile != null && !Language.of(profile.provider()).documents();
  }

  /** Whether routines can be created, changed and dropped on the connection now. */
  boolean changesRoutines(State s, UUID id) {
    var profile = s.profile(id);
    return profile != null && !profile.readOnly() && connected(id);
  }

  /**
   * A routine of the container was created, changed or dropped: the tree reads its routines again
   * where it read them, leaving what is open and selected as it is.
   */
  void routinesChanged(State s, UUID id, Container container) {
    var live = lives.get(id);
    var node = new Node.OfRoutines(id, container);
    if (live == null || !(live.phase instanceof Live.Connected) || unread(live.levels.get(node))) {
      return;
    }
    if (live.levels.get(node) instanceof Reading r && r.asked != null) {
      r.asked.cancel();
    }
    read(s, live, node);
  }

  /**
   * The row of the routines of a schema, or of a database where the server has no schemas, after
   * the node's tables; null where the node holds none, as on a server of documents.
   */
  static Node.OfRoutines routines(Live live, Node node) {
    if (!live.profile.provider().sqlServer() || !(live.phase instanceof Live.Connected c)) {
      return null;
    }
    return switch (node) {
      case Node.OfSchema n -> new Node.OfRoutines(n.id(), n.schema());
      case Node.OfDatabase n when !c.schemas() -> new Node.OfRoutines(n.id(), n.database());
      default -> null;
    };
  }

  /** Find…: a search of the schema or database, in the main window. */
  private static Menu.Item find(State s, UUID id, Container scope) {
    return Menu.item("Find…", () -> s.openFind(id, scope, s.tabs.main().active()))
        .icon(Symbol.SEARCH);
  }

  /**
   * Selects the table or view in the tree, opening the folders and nodes above it and reading what
   * they hold where it is not read yet, or anew where what was read lacks it, as a table made
   * since; with a column, the column once the table's columns are read, and with the path of a
   * document's field the field it is in that the tree shows.
   */
  void reveal(State s, Node.OfTable node, String column) {
    var live = lives.get(node.id());
    if (live == null || !(live.phase instanceof Live.Connected)) {
      return;
    }
    s.revealParents(node.id());
    var above = new ArrayList<Node>();
    for (Node n = node.parent(); n != null; n = n.parent()) {
      above.addFirst(n);
    }
    for (var n : above) {
      if (!open.contains(n)) {
        toggle(s, n, true);
      }
    }
    var parent = node.parent();
    if (live.levels.get(parent) instanceof Read(var siblings) && shown(siblings, node) == null) {
      refresh(s, parent);
    }
    s.selected = node;
    revealing = new Revealing(node, column);
    revealed(s);
  }

  // The table or view to select, and the column in it or null, once what holds them is read.
  private Revealing revealing;

  private record Revealing(Node.OfTable table, String column) {}

  // The tree's node of the table among the nodes, by its container and name; null where none is.
  private static Node.OfTable shown(List<Node> nodes, Node.OfTable table) {
    for (var n : nodes) {
      if (n instanceof Node.OfTable t
          && t.table().container().equals(table.table().container())
          && t.table().name().equals(table.table().name())) {
        return t;
      }
    }
    return null;
  }

  // A level was read: the table waited for is selected once its own level is, and then its
  // column once its columns are, if the user did not go elsewhere meanwhile.
  private void revealed(State s) {
    var wanted = revealing;
    if (wanted == null) {
      return;
    }
    var live = lives.get(wanted.table().id());
    if (live == null || !wanted.table().equals(s.selected)) {
      revealing = null;
      return;
    }
    if (!(live.levels.get(wanted.table().parent()) instanceof Read(var siblings))) {
      return; // still read
    }
    var table = shown(siblings, wanted.table());
    if (table == null) {
      revealing = null; // gone
      return;
    }
    s.selected = table;
    if (wanted.column() == null) {
      revealing = null;
      return;
    }
    revealing = new Revealing(table, wanted.column());
    if (!open.contains(table)) {
      toggle(s, table, true);
    }
    if (!(live.levels.get(table) instanceof Read(var children))) {
      return; // its columns still read
    }
    revealing = null;
    var column = column(children, wanted.column());
    if (column != null) {
      s.selected = column;
    }
  }

  // The column of the name, or for the path of a document's field, as address.city, the deepest
  // field of it that the tree shows; null where none is.
  private static Node column(List<Node> children, String name) {
    for (var path = name; ; path = path.substring(0, path.lastIndexOf('.'))) {
      for (var child : children) {
        if (child instanceof Node.OfColumn c && c.column().name().equals(path)) {
          return c;
        }
      }
      if (path.lastIndexOf('.') < 0) {
        return null;
      }
    }
  }

  private List<Menu.Item> containerItems(
      State s, UUID id, Container container, boolean connected, Menu.Item refresh, Menu.Item copy) {
    var find = find(s, id, container);
    var profile = s.profile(id);
    if (profile == null) {
      return List.of(find, refresh, copy);
    }
    if (profile.provider().keepsDocuments()) {
      return List.of(
          find,
          typesItem(s, connected, id, container, Optional.empty()),
          Menu.separator(),
          refresh,
          copy);
    }
    var items = new ArrayList<Menu.Item>();
    items.add(find);
    if (container instanceof Database database) {
      items.add(runFile(s, id, database.name()));
    }
    boolean server = profile.provider().sqlServer();
    if (server) {
      items.add(Menu.item(
              "New view…", connected && !profile.readOnly() ? () -> s.newView(id, container) : null)
          .icon(Symbol.EYE));
    }
    var data = new ArrayList<Menu.Item>();
    boolean hasTables = container instanceof Schema || !schemas(id);
    if (hasTables) {
      data.add(exportItem(s, connected, id, container, null));
    }
    if (server) {
      data.add(Menu.item(
              "Export to SQL…",
              connected && !s.dialogs.anyOpen() ? () -> s.openExport(id, container) : null)
          .icon(Symbol.ARROW_EXPORT_LTR));
      data.add(copyTables(s, id, container));
    }
    if (!data.isEmpty()) {
      items.add(Menu.separator());
      items.add(group("Data", Symbol.DATABASE, data));
    }
    if (hasTables) {
      items.add(structure(s, id, container, Optional.empty(), connected));
    }
    items.add(Menu.separator());
    items.add(refresh);
    items.add(copy);
    return items;
  }

  /** Tools for one regular table, or for all tables in the container. */
  private static Menu.Item structure(
      State s, UUID id, Container container, Optional<Table> table, boolean connected) {
    var items = new ArrayList<Menu.Item>();
    var target = new DiagramTab.Target(id, container, table.orElse(null));
    items.add(Menu.item(
            DiagramTab.TITLE,
            connected ? () -> DiagramTab.open(s, target, s.tabs.main().active()) : null)
        .icon(Symbol.SHAPES));
    if (s.profile(id).provider().sqlServer()) {
      items.add(Menu.item(
              NullabilityTab.TITLE,
              connected
                  ? () ->
                      NullabilityTab.open(s, id, container, table, s.tabs.main().active())
                  : null)
          .icon(Symbol.CHECKMARK_CIRCLE));
    }
    items.add(typesItem(s, connected, id, container, table));
    return Menu.submenu("Structure", items).icon(Symbol.SHAPES);
  }

  private static Menu.Item copyTables(State s, UUID id, Container container) {
    return Menu.item(
            "Copy tables…", () -> s.openTransfer(id, container, s.tabs.main().active()))
        .icon(Symbol.COPY);
  }

  /**
   * Move to: the top and every folder by its path, but the node itself and the folders it holds;
   * where it is now checked, and where it does not fit disabled.
   */
  private static Menu.Item moveTo(State s, Node node) {
    var now = s.workspace().parentId(node.id());
    var items = new ArrayList<Menu.Item>();
    items.add(Menu.item(
            "Top level",
            now != null && s.canMove(node, null, Workspace.Place.INTO)
                ? () -> s.move(node, null, Workspace.Place.INTO)
                : null)
        .checked(now == null));
    folders(s, node, now, s.workspace().entries(), "", items);
    return Menu.submenu("Move to", items);
  }

  private static void folders(
      State s,
      Node node,
      UUID now,
      List<Workspace.Entry> entries,
      String above,
      List<Menu.Item> items) {
    for (var entry : entries) {
      if (!(entry instanceof Workspace.Folder f) || f.id().equals(node.id())) {
        continue;
      }
      var target = new Node.Folder(f.id());
      String name = above + f.name();
      items.add(Menu.item(
              name,
              !f.id().equals(now) && s.canMove(node, target, Workspace.Place.INTO)
                  ? () -> s.move(node, target, Workspace.Place.INTO)
                  : null)
          .checked(f.id().equals(now)));
      folders(s, node, now, f.entries(), name + " / ", items);
    }
  }

  /** Whether the user may drag the node: a folder, connection, query or diagram, not below. */
  static boolean canDrag(Node node) {
    return node instanceof Node.Folder
        || node instanceof Node.Connection
        || node instanceof Node.Query
        || node instanceof Node.Diagram;
  }

  /** Whether the node can go where the pointer is; asked at every step of a drag. */
  static boolean canDrop(State s, Tree.Move<Node> move) {
    return s.canMove(move.node(), move.target(), place(move.place()));
  }

  /** Moves the dropped node and selects it, so that the rows follow it. */
  static void dropped(State s, Tree.Move<Node> move) {
    s.move(move.node(), move.target(), place(move.place()));
  }

  private static Workspace.Place place(Tree.Place place) {
    return switch (place) {
      case BEFORE -> Workspace.Place.BEFORE;
      case AFTER -> Workspace.Place.AFTER;
      case INTO -> Workspace.Place.INTO;
    };
  }

  // Also while connected: a color changes neither the connection nor its tabs.
  private static List<Menu.Item> colors(State s, ConnectionProfile p) {
    return ConnectionColors.CHOICES.stream()
        .map(c -> {
          var item = Menu.item(ConnectionColors.label(c), () -> s.put(p.withColor(c)))
              .checked(c == p.color());
          return c == null ? item : item.leading(() -> HuePicker.swatch(ConnectionColors.hue(c)));
        })
        .toList();
  }

  /** Select the next question without building controls while another dialog takes priority. */
  Supplier<El> dialog(State s, TabGroups.Group<Tab> group) {
    if (s.inMain(group)) {
      var disconnect = disconnecting;
      if (disconnect != null) {
        return () -> CatalogDialogs.disconnect(s, disconnect);
      }
      var driver = driverDialog(s);
      if (driver != null) {
        return driver;
      }
    }
    var live = forPassword(s, group);
    return live == null ? null : () -> CatalogDialogs.password(s, live);
  }

  /** The connection whose password the window of these tabs asks for, or null. */
  private Live forPassword(State s, TabGroups.Group<Tab> group) {
    for (var live : lives.values()) {
      // In the window that asked, while it is open; else in the main one, where its tabs went.
      var asked = live.window != null ? live.window : s.tabs.main();
      if (live.phase instanceof Live.ForPassword && asked == group.frame()) {
        return live;
      }
    }
    return null;
  }
}
