package dev.hoori.db.core.connection;

import dev.hoori.db.core.catalog.Neighborhood;
import dev.hoori.db.core.driver.Maven;
import java.io.IOException;
import java.io.Serial;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The workspace, kept in {@value #FILE} in a folder. Every call blocks on the disk, so none of them
 * belongs on the app's thread.
 *
 * <p>The file is a JSON object in UTF-8 with a {@code version} and the {@code entries} of the top
 * level as an array in their order. Each entry is an object whose {@code kind} says what it is: a
 * {@code "folder"} with its {@code id}, {@code name}, whether it is {@code open} and its own {@code
 * entries}, a {@code "connection"} with the fields of its profile, a {@code "query"} with its
 * {@code id}, {@code name}, {@code text} and {@code language}, or a {@code "diagram"} with its
 * {@code id}, {@code name}, {@code connection}, start table, {@code depth}, {@code pins}, {@code
 * mode} and {@code modes}. It holds no passwords: those are in the system keyring under the
 * profile's id. Version 1 files (before diagrams) stay readable; saves write version 2.
 *
 * <p>Where there is no such file, {@link #load} takes the connections of {@value #CONNECTIONS},
 * where HooriDB kept them before it had a workspace. No save writes that file.
 */
public final class WorkspaceStore {

  public static final String FILE = "workspace.json";

  /**
   * Where {@link #save} keeps a copy of a file that {@link #load} could not understand, or of any
   * file after such a load, before it replaces it, so that what was in it is not lost.
   */
  public static final String UNREADABLE = JsonFile.setAside(FILE);

  /** The list of connections of a HooriDB before the workspace, which it replaces. */
  public static final String CONNECTIONS = "connections.json";

  private static final int VERSION = 2;

  /** A larger file is refused unread; thousands of connections are far below it. */
  static final long MAX_SIZE = 16L << 20;

  // The names of the file's fields that more than one place reads or writes.
  private static final String KIND = "kind";
  private static final String READ_ONLY_FIELD = "readOnly";
  private static final String AGENTS_READ_ONLY = "readOnly"; // Agents: Read only
  private static final String ID = "id";
  private static final String NAME = "name";
  private static final String ENTRIES = "entries";
  private static final String FOLDER = "folder";
  private static final String CONNECTION = "connection";
  private static final String QUERY = "query";
  private static final String DIAGRAM = "diagram";
  private static final String COLOR = "color";
  private static final String DRIVER_VERSION = "driverVersion";
  private static final String AGENTS = "agents";
  private static final String AGENTS_AUTO_APPROVE = "agentsAutoApprove";
  private static final String DATABASE = "database";
  private static final String SCHEMA = "schema";
  private static final String TABLE = "table";
  private static final String DEPTH = "depth";
  private static final String PINS = "pins";
  private static final String MODE = "mode";
  private static final String MODES = "modes";
  private static final String EXPECTED_MODE = "\"all\", \"keys\" or \"collapsed\"";
  private static final String TLS_CONFIG = "tlsConfig";
  private static final String CA_CERT = "caCert";
  private static final String CLIENT_CERT = "clientCert";
  private static final String CLIENT_KEY = "clientKey";
  private static final String SSH = "ssh";
  private static final String ENABLED = "enabled";
  private static final String KEY_FILE = "keyFile";
  private static final String HOST_KEY = "hostKey";
  private static final String KNOWN_HOSTS = "knownHostsFile";
  private static final String PASSWORD = "password";
  private static final String VERIFY = "verify";
  private static final String UNVERIFIED = "unverified";

  private final JsonFile json;
  private final JsonFile connectionsJson;

  public WorkspaceStore(Path folder) {
    this.json = new JsonFile(folder, FILE, "connections", MAX_SIZE);
    this.connectionsJson = new JsonFile(folder, CONNECTIONS, "connections", MAX_SIZE);
  }

  /**
   * A file of HooriDB's that cannot be understood, of the workspace, consoles or history; its
   * message says why and names the file.
   */
  public static final class UnreadableException extends IOException {
    @Serial
    private static final long serialVersionUID = 1L;

    private final transient Path file; // a Path is not serializable

    UnreadableException(String what, Path file, String why) {
      super("Cannot read the " + what + " in " + file + ": " + why + ".");
      this.file = file;
    }

    /** The file that could not be understood. */
    public Path file() {
      return file;
    }
  }

  /**
   * Where what a file that {@link #load} could not understand held is once a save has replaced the
   * workspace: in a copy of {@value #FILE}, or still in {@value #CONNECTIONS}, which no save
   * writes.
   */
  public static String kept(UnreadableException unreadable) {
    return unreadable.file().getFileName().toString().equals(CONNECTIONS)
        ? CONNECTIONS
        : UNREADABLE;
  }

  /**
   * The workspace as it was saved; where there is no file, the connections of {@value
   * #CONNECTIONS} at its top in their order, or none where that file is missing too. A file that
   * cannot be understood is left as it is.
   *
   * @throws UnreadableException if a file was read but not understood
   * @throws IOException if one could not be read; its message names the file and says why in
   *     HooriDB's words, and its cause is what the file system threw
   */
  public Workspace load() throws IOException {
    var found = json.load(this::parse);
    if (found.isPresent()) {
      return found.get();
    }
    // Only where the workspace is missing: in place of one that is there but could not be read,
    // the older list would bring back connections deleted since, without their passwords, and lose
    // those added since.
    return connectionsJson.load(this::older).orElse(Workspace.EMPTY);
  }

  // shortcut: folders nest some 248 deep, within the JSON parser's limit of 500, and a save of a
  // deeper workspace fails and leaves the file; parse and write without recursion to go deeper.
  private Workspace parse(byte[] bytes) throws UnreadableException {
    var root = json.root(bytes, 1, VERSION);
    // Fields this version does not know are ignored: a later HooriDB may add one without raising
    // the version, as long as an older one can do without it. The older one drops it on a save.
    return new Workspace(
        readEntries(json.objects(root, ENTRIES, "entry"), "entry ", new HashSet<>()));
  }

  // The entries of a level, numbered in messages after the prefix, as "entry 2.1" for the first in
  // the second; a value of the file goes into a message only where it was understood.
  private List<Workspace.Entry> readEntries(JsonNode list, String prefix, Set<UUID> ids)
      throws UnreadableException {
    var entries = new ArrayList<Workspace.Entry>();
    for (int i = 0; i < list.size(); i++) {
      var where = prefix + (i + 1);
      var node = list.get(i);
      if (!node.isObject()) {
        throw json.unreadable(where + " is not a JSON object");
      }
      entries.add(
          switch (json.text(node, where, KIND)) {
            case FOLDER ->
              new Workspace.Folder(
                  readId(json, node, where, ids),
                  json.text(node, where, NAME),
                  json.bool(node, where, "open"),
                  readEntries(json.array(node, where, ENTRIES), where + ".", ids));
            case CONNECTION -> profile(json, node, where, readId(json, node, where, ids));
            case QUERY ->
              new Workspace.Query(
                  readId(json, node, where, ids),
                  json.text(node, where, NAME),
                  json.text(node, where, "text"),
                  language(json, node, where));
            case DIAGRAM -> readDiagram(json, node, where, readId(json, node, where, ids));
            default ->
              throw json.unreadable("in " + where
                  + ", \"kind\" is not \"folder\", \"connection\", \"query\" or \"diagram\"");
          });
    }
    return entries;
  }

  // The list of an older HooriDB: its version 1, with the profiles in their order.
  private Workspace older(byte[] bytes) throws UnreadableException {
    var root = connectionsJson.root(bytes, 1);
    var list = connectionsJson.objects(root, "profiles", "profile");
    var ids = new HashSet<UUID>();
    var profiles = new ArrayList<Workspace.Entry>();
    for (int i = 0; i < list.size(); i++) {
      var where = "profile " + (i + 1);
      var node = list.get(i);
      profiles.add(
          profile(connectionsJson, node, where, readId(connectionsJson, node, where, ids)));
    }
    return new Workspace(profiles);
  }

  private static UUID readId(JsonFile in, JsonNode node, String where, Set<UUID> ids)
      throws UnreadableException {
    var id = in.uuid(node, where, ID);
    if (!ids.add(id)) {
      throw in.unreadable(where + " has the id " + id + " of an earlier one");
    }
    return id;
  }

  private static ConnectionProfile profile(JsonFile in, JsonNode node, String where, UUID id)
      throws UnreadableException {
    return new ConnectionProfile(
        id,
        in.text(node, where, NAME),
        provider(in, node, where),
        in.text(node, where, "host"),
        in.integer(node, where, "port"),
        in.text(node, where, DATABASE),
        in.text(node, where, "user"),
        tls(in, node, where),
        readColor(in, node, where),
        driverVersion(in, node, where),
        optionalBool(in, node, where, READ_ONLY_FIELD),
        optionalBool(in, node, where, "srv"),
        optionalText(in, node, where, "authDatabase"),
        agentAccess(in, node, where),
        optionalBool(in, node, where, AGENTS_AUTO_APPROVE),
        readTlsConfig(in, node, where),
        readSsh(in, node, where));
  }

  private static TlsConfig readTlsConfig(JsonFile in, JsonNode node, String where)
      throws UnreadableException {
    if (node.get(TLS_CONFIG) == null) {
      return TlsConfig.NONE;
    }
    var object = in.object(node, where, TLS_CONFIG);
    var tlsWhere = where + "'s tlsConfig";
    return new TlsConfig(
        optionalText(in, object, tlsWhere, CA_CERT),
        optionalText(in, object, tlsWhere, CLIENT_CERT),
        optionalText(in, object, tlsWhere, CLIENT_KEY));
  }

  private static SshConfig readSsh(JsonFile in, JsonNode node, String where)
      throws UnreadableException {
    if (node.get(SSH) == null) {
      return SshConfig.OFF;
    }
    var object = in.object(node, where, SSH);
    var sshWhere = where + "'s ssh";
    int port =
        object.get("port") != null ? in.integer(object, sshWhere, "port") : SshConfig.DEFAULT_PORT;
    var auth = object.get("auth") == null
        ? SshConfig.Auth.KEY
        : choice(
            in,
            object,
            sshWhere,
            "auth",
            SshConfig.Auth.values(),
            WorkspaceStore::stored,
            "\"key\" or \"password\"");
    var hostKey = object.get(HOST_KEY) == null
        ? SshConfig.HostKey.VERIFY
        : choice(
            in,
            object,
            sshWhere,
            HOST_KEY,
            SshConfig.HostKey.values(),
            WorkspaceStore::stored,
            "\"verify\" or \"unverified\"");
    return new SshConfig(
        optionalBool(in, object, sshWhere, ENABLED),
        optionalText(in, object, sshWhere, "host"),
        port,
        optionalText(in, object, sshWhere, "user"),
        auth,
        optionalText(in, object, sshWhere, KEY_FILE),
        hostKey,
        optionalText(in, object, sshWhere, KNOWN_HOSTS));
  }

  private static Workspace.Diagram readDiagram(JsonFile in, JsonNode node, String where, UUID id)
      throws UnreadableException {
    return new Workspace.Diagram(
        id,
        in.text(node, where, NAME),
        in.uuid(node, where, CONNECTION),
        in.text(node, where, DATABASE),
        in.text(node, where, SCHEMA),
        in.text(node, where, TABLE),
        readDepth(in, node, where),
        readPins(in, node, where),
        diagramMode(in, node, where),
        diagramModes(in, node, where));
  }

  private static int readDepth(JsonFile in, JsonNode node, String where)
      throws UnreadableException {
    int depth = in.integer(node, where, DEPTH);
    if (depth < Neighborhood.MIN_DEPTH || depth > Neighborhood.MAX_DEPTH) {
      throw in.unreadable("in " + where + ", \"depth\" is not between " + Neighborhood.MIN_DEPTH
          + " and " + Neighborhood.MAX_DEPTH);
    }
    return depth;
  }

  private static Map<String, Workspace.Diagram.Pin> readPins(
      JsonFile in, JsonNode node, String where) throws UnreadableException {
    if (node.get(PINS) == null) {
      return Map.of();
    }
    var object = in.object(node, where, PINS);
    var pins = new LinkedHashMap<String, Workspace.Diagram.Pin>();
    for (var entry : object.properties()) {
      var value = entry.getValue();
      if (!value.isObject()) {
        throw in.unreadable("in " + where + ", a pin is not a JSON object");
      }
      var pinWhere = where + "'s pins";
      pins.put(
          entry.getKey(),
          new Workspace.Diagram.Pin(
              in.number(value, pinWhere, "x"), in.number(value, pinWhere, "y")));
    }
    return pins;
  }

  private static Workspace.Diagram.Mode diagramMode(JsonFile in, JsonNode node, String where)
      throws UnreadableException {
    if (node.get(MODE) == null) {
      return Workspace.Diagram.Mode.ALL;
    }
    return choice(
        in,
        node,
        where,
        MODE,
        Workspace.Diagram.Mode.values(),
        WorkspaceStore::stored,
        EXPECTED_MODE);
  }

  private static Map<String, Workspace.Diagram.Mode> diagramModes(
      JsonFile in, JsonNode node, String where) throws UnreadableException {
    if (node.get(MODES) == null) {
      return Map.of();
    }
    var object = in.object(node, where, MODES);
    var modes = new LinkedHashMap<String, Workspace.Diagram.Mode>();
    for (var entry : object.properties()) {
      var value = entry.getValue();
      if (!value.isString()) {
        throw in.unreadable("in " + where + ", a table mode is not text");
      }
      var parsed = parseMode(value.stringValue());
      if (parsed == null) {
        throw in.unreadable("in " + where + ", a table mode is not " + EXPECTED_MODE);
      }
      modes.put(entry.getKey(), parsed);
    }
    return modes;
  }

  private static Workspace.Diagram.Mode parseMode(String value) {
    for (var mode : Workspace.Diagram.Mode.values()) {
      if (stored(mode).equals(value)) {
        return mode;
      }
    }
    return null;
  }

  // False where it is missing, as in a file from before there was the field.
  private static boolean optionalBool(JsonFile in, JsonNode node, String where, String field)
      throws UnreadableException {
    return node.get(field) != null && in.bool(node, where, field);
  }

  // Empty where it is missing, as in a file from before there was the field.
  private static String optionalText(JsonFile in, JsonNode node, String where, String field)
      throws UnreadableException {
    return node.get(field) != null ? in.text(node, where, field) : "";
  }

  /**
   * Replaces the file with the workspace, creating the folder if it is missing. A crash leaves the
   * old file or the new one, never a part of it. A file that {@link #load} cannot understand, or
   * any file after a load that failed, as one mended by hand since, is kept as {@link #UNREADABLE}
   * first, in place of an older copy. One save runs at a time; which of two saves lands last is for
   * the caller to order.
   *
   * @return whether it kept a copy of the file it replaced as {@link #UNREADABLE}
   * @throws IOException if it could not be written, with a message as {@link #load} gives
   */
  public boolean save(Workspace workspace) throws IOException {
    var root = JsonFile.newRoot(VERSION);
    write(root.putArray(ENTRIES), workspace.entries());
    return json.save(JsonFile.bytes(root), this::parse);
  }

  /** Whether {@value #CONNECTIONS} is still there, which no save writes. */
  public boolean olderKept() {
    return Files.isRegularFile(connectionsJson.file);
  }

  private static void write(ArrayNode list, List<Workspace.Entry> entries) {
    for (var entry : entries) {
      var object = list.addObject();
      switch (entry) {
        case Workspace.Folder(var id, var name, var open, var inner) -> {
          object.put(KIND, FOLDER).put(ID, id.toString()).put(NAME, name).put("open", open);
          write(object.putArray(ENTRIES), inner);
        }
        case ConnectionProfile profile -> write(object, profile);
        case Workspace.Query(var id, var name, var text, var language) ->
          object
              .put(KIND, QUERY)
              .put(ID, id.toString())
              .put(NAME, name)
              .put("text", text)
              .put("language", stored(language));
        case Workspace.Diagram diagram -> write(object, diagram);
      }
    }
  }

  private static void write(ObjectNode object, Workspace.Diagram diagram) {
    object
        .put(KIND, DIAGRAM)
        .put(ID, diagram.id().toString())
        .put(NAME, diagram.name())
        .put(CONNECTION, diagram.connection().toString())
        .put(DATABASE, diagram.database())
        .put(SCHEMA, diagram.schema())
        .put(TABLE, diagram.table())
        .put(DEPTH, diagram.depth())
        .put(MODE, stored(diagram.mode()));
    var pinsNode = object.putObject(PINS);
    diagram.pins().entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry -> {
      var pin = entry.getValue();
      pinsNode.putObject(entry.getKey()).put("x", pin.x()).put("y", pin.y());
    });
    var modesNode = object.putObject(MODES);
    diagram.modes().entrySet().stream()
        .sorted(Map.Entry.comparingByKey())
        .forEach(entry -> modesNode.put(entry.getKey(), stored(entry.getValue())));
  }

  private static void write(ObjectNode object, ConnectionProfile profile) {
    object
        .put(KIND, CONNECTION)
        .put(ID, profile.id().toString())
        .put(NAME, profile.name())
        .put("provider", stored(profile.provider()))
        .put("host", profile.host())
        .put("port", profile.port())
        .put(DATABASE, profile.database())
        .put("user", profile.user())
        .put("tls", stored(profile.tls()));
    if (profile.color() != null) {
      object.put(COLOR, stored(profile.color()));
    }
    if (profile.driverVersion() != null) {
      object.put(DRIVER_VERSION, profile.driverVersion());
    }
    // Left out where it may write, as in a file from before there was the choice.
    if (profile.readOnly()) {
      object.put(READ_ONLY_FIELD, true);
    }
    if (profile.srv()) {
      object.put("srv", true);
    }
    if (!profile.authDatabase().isEmpty()) {
      object.put("authDatabase", profile.authDatabase());
    }
    if (profile.agentAccess() != AgentAccess.OFF) {
      object.put(AGENTS, stored(profile.agentAccess()));
    }
    if (profile.agentAutoApprove()) {
      object.put(AGENTS_AUTO_APPROVE, true);
    }
    if (!profile.tlsConfig().isEmpty()) {
      writeTlsConfig(object.putObject(TLS_CONFIG), profile.tlsConfig());
    }
    if (!profile.ssh().equals(SshConfig.OFF)) {
      writeSsh(object.putObject(SSH), profile.ssh());
    }
  }

  private static void writeTlsConfig(ObjectNode node, TlsConfig tls) {
    if (tls.hasCaCert()) {
      node.put(CA_CERT, tls.caCert());
    }
    if (tls.hasClientCert()) {
      node.put(CLIENT_CERT, tls.clientCert());
    }
    if (tls.hasClientKey()) {
      node.put(CLIENT_KEY, tls.clientKey());
    }
  }

  private static void writeSsh(ObjectNode node, SshConfig ssh) {
    node.put(ENABLED, ssh.enabled())
        .put("host", ssh.host())
        .put("port", ssh.port())
        .put("user", ssh.user())
        .put("auth", stored(ssh.auth()));
    if (!ssh.keyFile().isEmpty()) {
      node.put(KEY_FILE, ssh.keyFile());
    }
    if (ssh.hostKey() != SshConfig.HostKey.VERIFY) {
      node.put(HOST_KEY, stored(ssh.hostKey()));
    }
    if (!ssh.knownHostsFile().isEmpty()) {
      node.put(KNOWN_HOSTS, ssh.knownHostsFile());
    }
  }

  private static Workspace.Language language(JsonFile in, JsonNode query, String where)
      throws UnreadableException {
    return choice(
        in,
        query,
        where,
        "language",
        Workspace.Language.values(),
        WorkspaceStore::stored,
        "\"sql\" or \"shell\"");
  }

  private static Provider provider(JsonFile in, JsonNode profile, String where)
      throws UnreadableException {
    return choice(
        in,
        profile,
        where,
        "provider",
        Provider.values(),
        WorkspaceStore::stored,
        "a database HooriDB knows");
  }

  private static Tls tls(JsonFile in, JsonNode profile, String where) throws UnreadableException {
    return choice(
        in,
        profile,
        where,
        "tls",
        Tls.values(),
        WorkspaceStore::stored,
        "\"off\", \"encrypted\" or \"verified\"");
  }

  // Left out for none, as in a file written before there were colors.
  private static Color readColor(JsonFile in, JsonNode profile, String where)
      throws UnreadableException {
    if (profile.get(COLOR) == null) {
      return null;
    }
    return choice(
        in, profile, where, COLOR, Color.values(), WorkspaceStore::stored, "a color HooriDB knows");
  }

  // The constant whose stored name the field holds; the message says what else it could be.
  private static <E extends Enum<E>> E choice(
      JsonFile in,
      JsonNode profile,
      String where,
      String field,
      E[] values,
      Function<E, String> stored,
      String expected)
      throws UnreadableException {
    var value = in.text(profile, where, field);
    for (var constant : values) {
      if (stored.apply(constant).equals(value)) {
        return constant;
      }
    }
    throw in.unreadable("in " + where + ", \"" + field + "\" is not " + expected);
  }

  // Left out for the recommended one, as in a file written before a version could be chosen.
  private static String driverVersion(JsonFile in, JsonNode profile, String where)
      throws UnreadableException {
    if (profile.get(DRIVER_VERSION) == null) {
      return null;
    }
    var value = in.text(profile, where, DRIVER_VERSION);
    if (!Maven.isVersion(value)) {
      throw in.unreadable("in " + where + ", \"driverVersion\" is not a version HooriDB accepts");
    }
    return value;
  }

  // Left out for off, as in a file written before agents could use a connection.
  private static AgentAccess agentAccess(JsonFile in, JsonNode profile, String where)
      throws UnreadableException {
    if (profile.get(AGENTS) == null) {
      return AgentAccess.OFF;
    }
    return choice(
        in,
        profile,
        where,
        AGENTS,
        AgentAccess.values(),
        WorkspaceStore::stored,
        "\"off\", \"readOnly\" or \"readWrite\"");
  }

  private static String stored(AgentAccess access) {
    return switch (access) {
      case OFF -> "off";
      case READ_ONLY -> AGENTS_READ_ONLY;
      case READ_WRITE -> "readWrite";
    };
  }

  // The names in the file, spelled out so that renaming a constant cannot change it.
  private static String stored(Provider provider) {
    return provider.traits().storedName();
  }

  private static String stored(Workspace.Language language) {
    return switch (language) {
      case SQL -> "sql";
      case SHELL -> "shell";
    };
  }

  private static String stored(Workspace.Diagram.Mode mode) {
    return switch (mode) {
      case ALL -> "all";
      case KEYS -> "keys";
      case COLLAPSED -> "collapsed";
    };
  }

  private static String stored(Tls tls) {
    return switch (tls) {
      case OFF -> "off";
      case ENCRYPTED -> "encrypted";
      case VERIFIED -> "verified";
    };
  }

  private static String stored(SshConfig.Auth auth) {
    return switch (auth) {
      case KEY -> "key";
      case PASSWORD -> PASSWORD;
    };
  }

  private static String stored(SshConfig.HostKey hostKey) {
    return switch (hostKey) {
      case VERIFY -> VERIFY;
      case UNVERIFIED -> UNVERIFIED;
    };
  }

  static String stored(Color color) {
    return switch (color) {
      case BLUE -> "blue";
      case VIOLET -> "violet";
      case PURPLE -> "purple";
      case PINK -> "pink";
      case RED -> "red";
      case ORANGE -> "orange";
      case AMBER -> "amber";
      case GREEN -> "green";
      case TEAL -> "teal";
      case GRAY -> "gray";
    };
  }
}
