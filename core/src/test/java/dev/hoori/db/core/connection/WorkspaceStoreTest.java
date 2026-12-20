package dev.hoori.db.core.connection;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class WorkspaceStoreTest {

  private static final String PROFILE = """
      {
        "id": "0f8fad5b-d9cb-469f-a165-70867728950e",
        "name": "Local",
        "provider": "postgresql",
        "host": "localhost",
        "port": 5432,
        "database": "app",
        "user": "app",
        "tls": "off"
      }""";

  private static final String CONNECTION = PROFILE.replace("{", "{\"kind\": \"connection\",");

  private static final String QUERY = """
      {
        "kind": "query",
        "id": "11111111-2222-3333-4444-555555555555",
        "name": "Orders",
        "text": "SELECT * FROM orders",
        "language": "sql"
      }""";

  private static final String DIAGRAM = """
      {
        "kind": "diagram",
        "id": "22222222-3333-4444-5555-666666666666",
        "name": "Shop ER",
        "connection": "0f8fad5b-d9cb-469f-a165-70867728950e",
        "database": "shop",
        "schema": "public",
        "table": "orders",
        "depth": 2,
        "mode": "all",
        "pins": {"public.orders": {"x": 12.5, "y": -4.0}},
        "modes": {"public.customers": "keys"}
      }""";

  private static final String FOLDER = """
      {
        "kind": "folder",
        "id": "7c9e6679-7425-40de-944b-e07fc1f90ae7",
        "name": "Work",
        "open": true,
        "entries": [%s]
      }""".formatted(CONNECTION);

  // The connection is entry 1.1, in the folder.
  private static final String VALID = "{\"version\": 1, \"entries\": [" + FOLDER + "]}";

  /** The file of connections of a HooriDB before the workspace. */
  private static final String OLDER = """
      {"version": 1, "profiles": [%s, {
        "id": "a3bb189e-8bf9-3888-9912-ace4e6543002",
        "name": "Second",
        "provider": "mariadb",
        "host": "db.example",
        "port": 3307,
        "database": "x",
        "user": "y",
        "tls": "verified",
        "color": "gray",
        "driverVersion": "3.5.1"
      }]}""".formatted(PROFILE);

  private static final List<ConnectionProfile> PROFILES = List.of(
      new ConnectionProfile(
          UUID.randomUUID(),
          "  Bäckerei 東京 = a:b #c \\ d \"q\"\nsecond line\t𝄞  ",
          Provider.POSTGRESQL,
          "::1",
          5432,
          "shop/€",
          "ünïcode user",
          Tls.OFF,
          Color.RED,
          null,
          false,
          false,
          "",
          AgentAccess.OFF),
      new ConnectionProfile(
          UUID.randomUUID(),
          "",
          Provider.MYSQL,
          "",
          0,
          "",
          "",
          Tls.ENCRYPTED,
          null,
          "8.4.0",
          false,
          false,
          "",
          AgentAccess.OFF),
      new ConnectionProfile(
          UUID.randomUUID(),
          "{\"x\": 1}",
          Provider.MARIADB,
          "db.example",
          3307,
          "x",
          "y",
          Tls.VERIFIED,
          Color.GRAY,
          "3.5.1",
          false,
          false,
          "",
          AgentAccess.OFF),
      new ConnectionProfile(
          UUID.randomUUID(),
          "docs",
          Provider.MONGODB,
          "mongo.example",
          27017,
          "shop",
          "reader",
          Tls.ENCRYPTED,
          null,
          null,
          true,
          false,
          "shop",
          AgentAccess.READ_ONLY),
      new ConnectionProfile(
          UUID.randomUUID(),
          "atlas",
          Provider.MONGODB,
          "cluster0.example.net",
          27017,
          "",
          "app",
          Tls.VERIFIED,
          null,
          null,
          false,
          true,
          "",
          AgentAccess.OFF));

  /** Folders in folders, open and closed, one empty, with connections at each level. */
  private static final Workspace WORKSPACE = new Workspace(List.of(
      PROFILES.get(2),
      new Workspace.Folder(
          UUID.randomUUID(),
          "Production 東京 \"q\"\n",
          true,
          List.of(
              new Workspace.Folder(UUID.randomUUID(), "", false, List.of(PROFILES.get(0))),
              new Workspace.Folder(UUID.randomUUID(), "empty", false, List.of()),
              PROFILES.get(1)))));

  private static Workspace flat(List<ConnectionProfile> profiles) {
    return new Workspace(List.copyOf(profiles));
  }

  @TempDir
  Path folder;

  @Test
  void aSavedWorkspaceComesBackWithItsFoldersInOrder() throws IOException {
    var store = new WorkspaceStore(folder);
    store.save(WORKSPACE);
    assertEquals(WORKSPACE, store.load());
    assertEquals(WORKSPACE, new WorkspaceStore(folder).load());
    assertEquals(
        List.of(PROFILES.get(2), PROFILES.get(0), PROFILES.get(1)), WORKSPACE.connections());
  }

  @Test
  void queriesRoundTripAtAnyLevelAndStoreTheirOwnFields() throws IOException {
    var sql = new Workspace.Query(
        UUID.randomUUID(),
        "Revenue 東京 \"q\"",
        "SELECT *\nFROM orders\nWHERE country = 'DE';",
        Workspace.Language.SQL);
    var shell = new Workspace.Query(
        UUID.randomUUID(),
        "Active users",
        "db.users.find({ active: true })",
        Workspace.Language.SHELL);
    var nested = new Workspace(List.of(
        sql,
        new Workspace.Folder(
            UUID.randomUUID(), "Reports", true, List.of(PROFILES.getFirst(), shell))));
    var store = new WorkspaceStore(folder);
    store.save(nested);
    assertEquals(nested, store.load());
    assertEquals(nested, new WorkspaceStore(folder).load());
    var items = entries();
    var first = items.get(0);
    assertEquals(
        Set.of("kind", "id", "name", "text", "language"), Set.copyOf(first.propertyNames()));
    assertEquals("query", first.get("kind").stringValue());
    assertEquals("sql", first.get("language").stringValue());
    var second = items.get(1).get("entries").get(1);
    assertEquals("query", second.get("kind").stringValue());
    assertEquals("shell", second.get("language").stringValue());
  }

  @Test
  void diagramsRoundTripWithPinsAndModesAndVersionOneLoadsAndSavesAsTwo() throws IOException {
    // Version 1 file loads cleanly.
    write(VALID.getBytes(UTF_8));
    var store = new WorkspaceStore(folder);
    var v1 = store.load();
    assertEquals(1, v1.connections().size());
    assertEquals("Local", v1.connections().getFirst().name());

    var pgDiagram = new Workspace.Diagram(
        UUID.randomUUID(),
        "Orders 東京 \"q\"",
        PROFILES.getFirst().id(),
        "shop",
        "public",
        "orders",
        3,
        Map.of(
            "public.orders", new Workspace.Diagram.Pin(120.5, -45.25),
            "billing.invoices", new Workspace.Diagram.Pin(0.0, 300.0)),
        Workspace.Diagram.Mode.KEYS,
        Map.of(
            "public.orders",
            Workspace.Diagram.Mode.ALL,
            "billing.invoices",
            Workspace.Diagram.Mode.COLLAPSED));
    var mysqlDiagram = new Workspace.Diagram(
        UUID.randomUUID(),
        "Accounts",
        PROFILES.get(1).id(),
        "legacy",
        "",
        "accounts",
        1,
        Map.of(),
        Workspace.Diagram.Mode.ALL,
        Map.of());
    var schemaDiagram = new Workspace.Diagram(
        UUID.randomUUID(),
        "Public schema",
        PROFILES.getFirst().id(),
        "shop",
        "public",
        "",
        2,
        Map.of("public.orders", new Workspace.Diagram.Pin(12.0, 24.0)),
        Workspace.Diagram.Mode.ALL,
        Map.of("public.orders", Workspace.Diagram.Mode.KEYS));
    var databaseDiagram = new Workspace.Diagram(
        UUID.randomUUID(),
        "Legacy database",
        PROFILES.get(1).id(),
        "legacy",
        "",
        "",
        2,
        Map.of(),
        Workspace.Diagram.Mode.ALL,
        Map.of());
    var ws = new Workspace(List.of(
        pgDiagram,
        schemaDiagram,
        new Workspace.Folder(
            UUID.randomUUID(),
            "Diagrams",
            true,
            List.of(PROFILES.getFirst(), mysqlDiagram, databaseDiagram))));

    store.save(ws);
    assertEquals(ws, store.load());
    assertEquals(ws, new WorkspaceStore(folder).load());

    var root = JsonMapper.builder()
        .build()
        .readTree(Files.readString(folder.resolve(WorkspaceStore.FILE)));
    assertEquals(2, root.get("version").intValue());
    var first = root.get("entries").get(0);
    assertEquals(
        Set.of(
            "kind",
            "id",
            "name",
            "connection",
            "database",
            "schema",
            "table",
            "depth",
            "mode",
            "pins",
            "modes"),
        Set.copyOf(first.propertyNames()));
    assertEquals("diagram", first.get("kind").stringValue());
    assertEquals("keys", first.get("mode").stringValue());
    assertEquals(120.5, first.get("pins").get("public.orders").get("x").doubleValue());
    assertEquals("collapsed", first.get("modes").get("billing.invoices").stringValue());
  }

  @Test
  void aMissingFileIsAnEmptyWorkspaceAndSaveCreatesTheFolder() throws IOException {
    var store = new WorkspaceStore(folder.resolve("a").resolve("b"));
    assertEquals(Workspace.EMPTY, store.load());
    store.save(WORKSPACE);
    assertTrue(Files.isRegularFile(folder.resolve("a").resolve("b").resolve(WorkspaceStore.FILE)));
  }

  @Test
  void saveReplacesTheFileAndLeavesNoTemporaryFile() throws IOException {
    var store = new WorkspaceStore(folder);
    store.save(WORKSPACE);
    store.save(flat(PROFILES.subList(1, 2)));
    assertEquals(flat(PROFILES.subList(1, 2)), store.load());
    try (var files = Files.list(folder)) {
      assertEquals(List.of(folder.resolve(WorkspaceStore.FILE)), files.toList());
    }
  }

  @Test
  void theFileHoldsOnlyTheFieldsOfTheRecords() throws IOException {
    new WorkspaceStore(folder).save(WORKSPACE);
    var text = Files.readString(folder.resolve(WorkspaceStore.FILE));
    assertFalse(text.toLowerCase(Locale.ROOT).contains("password"), text);
    assertTrue(text.contains("\n  \"entries\""), "indented: " + text);
    var root = JsonMapper.builder().build().readTree(text);
    assertEquals(Set.of("version", "entries"), Set.copyOf(root.propertyNames()));
    var entries = root.get("entries");
    var production = entries.get(1);
    assertEquals(
        Set.of("kind", "id", "name", "open", "entries"), Set.copyOf(production.propertyNames()));
    assertEquals("folder", production.get("kind").stringValue());
    assertTrue(production.get("open").booleanValue());
    assertFalse(production.get("entries").get(0).get("open").booleanValue());
    var fields =
        Set.of("kind", "id", "name", "provider", "host", "port", "database", "user", "tls");
    var withColor = new HashSet<>(fields);
    withColor.add("color");
    var first = production.get("entries").get(0).get("entries").get(0);
    assertEquals("connection", first.get("kind").stringValue());
    assertEquals(withColor, Set.copyOf(first.propertyNames()));
    var withDriver = new HashSet<>(fields);
    withDriver.add("driverVersion");
    var second = production.get("entries").get(2);
    assertEquals(withDriver, Set.copyOf(second.propertyNames()), "no color, no field");
  }

  @Test
  void providerAndTlsAreStoredByNamesOfTheirOwn() throws IOException {
    new WorkspaceStore(folder).save(flat(PROFILES));
    var stored = new ArrayList<String>();
    for (var profile : entries()) {
      stored.add(
          profile.get("provider").stringValue() + " " + profile.get("tls").stringValue());
    }
    assertEquals(
        List.of(
            "postgresql off",
            "mysql encrypted",
            "mariadb verified",
            "mongodb encrypted",
            "mongodb verified"),
        stored);
    var colors = new ArrayList<String>();
    for (var color : Color.values()) {
      new WorkspaceStore(folder).save(flat(List.of(PROFILES.get(1).withColor(color))));
      colors.add(entries().get(0).get("color").stringValue());
      assertEquals(
          color, new WorkspaceStore(folder).load().connections().getFirst().color());
    }
    assertEquals(
        List.of(
            "blue", "violet", "purple", "pink", "red", "orange", "amber", "green", "teal", "gray"),
        colors);
  }

  @Test
  void readOnlyIsStoredOnlyWhereItIs() throws IOException {
    new WorkspaceStore(folder).save(flat(PROFILES));
    var flags = new ArrayList<Boolean>();
    for (var profile : entries()) {
      flags.add(profile.has("readOnly") ? profile.get("readOnly").booleanValue() : null);
    }
    assertEquals(Arrays.asList(null, null, null, true, null), flags);
    assertEquals(flat(PROFILES), new WorkspaceStore(folder).load());
  }

  @Test
  void authDatabaseIsStoredOnlyWhereItIsSet() throws IOException {
    new WorkspaceStore(folder).save(flat(PROFILES));
    var stored = new ArrayList<String>();
    for (var profile : entries()) {
      stored.add(profile.has("authDatabase") ? profile.get("authDatabase").stringValue() : null);
    }
    assertEquals(Arrays.asList(null, null, null, "shop", null), stored);
    assertEquals(flat(PROFILES), new WorkspaceStore(folder).load());
  }

  @Test
  void srvIsStoredOnlyWhereItIs() throws IOException {
    new WorkspaceStore(folder).save(flat(PROFILES));
    var flags = new ArrayList<Boolean>();
    for (var profile : entries()) {
      flags.add(profile.has("srv") ? profile.get("srv").booleanValue() : null);
    }
    assertEquals(Arrays.asList(null, null, null, null, true), flags);
    assertEquals(flat(PROFILES), new WorkspaceStore(folder).load());
  }

  private JsonNode entries() throws IOException {
    var text = Files.readString(folder.resolve(WorkspaceStore.FILE));
    return JsonMapper.builder().build().readTree(text).get("entries");
  }

  @Test
  void aConnectionWithoutColorOrDriverVersionLoadsWithNeither() throws IOException {
    write(VALID.getBytes(UTF_8));
    var profile = new WorkspaceStore(folder).load().connections().getFirst();
    assertEquals(null, profile.color());
    assertEquals(null, profile.driverVersion());
    assertEquals(false, profile.srv());
    assertEquals("", profile.authDatabase());
  }

  @Test
  void unknownFieldsOfTheSameVersionAreIgnored() throws IOException {
    write(VALID
        .replace("\"version\": 1", "\"version\": 1, \"theme\": {\"dark\": true}")
        .replace("\"tls\": \"off\"", "\"tls\": \"off\", \"pinned\": \"yes\"")
        .replace("\"open\": true", "\"open\": true, \"icon\": 3")
        .getBytes(UTF_8));
    var workspace = new WorkspaceStore(folder).load();
    assertEquals(1, workspace.connections().size());
    assertEquals("Local", workspace.connections().getFirst().name());
    var work = (Workspace.Folder) workspace.entries().getFirst();
    assertEquals("Work", work.name());
    assertTrue(work.open());
  }

  /**
   * Nested as deep as the JSON parser takes, some 250 folders: deeper, a save fails and leaves the
   * file, and never writes one that a load would refuse.
   */
  @Test
  void foldersNestAsDeepAsTheFileCanHold() throws IOException {
    var store = new WorkspaceStore(folder);
    int saved = 0;
    for (int depth = 240; depth <= 260; depth++) {
      var before = Files.exists(folder.resolve(WorkspaceStore.FILE))
          ? Files.readAllBytes(folder.resolve(WorkspaceStore.FILE))
          : null;
      var workspace = nested(depth);
      try {
        store.save(workspace);
      } catch (RuntimeException _) {
        assertArrayEquals(before, Files.readAllBytes(folder.resolve(WorkspaceStore.FILE)));
        continue;
      }
      assertEquals(workspace, store.load(), depth + " folders deep");
      saved = depth;
    }
    assertTrue(saved >= Workspace.DEPTH && saved < 260, "saved up to " + saved);
  }

  private static Workspace nested(int depth) {
    Workspace.Entry entry = PROFILES.getFirst();
    for (int i = 0; i < depth; i++) {
      entry = new Workspace.Folder(UUID.randomUUID(), "f" + i, i % 2 == 0, List.of(entry));
    }
    return new Workspace(List.of(entry));
  }

  static Stream<Arguments> brokenFiles() {
    return Stream.of(
        broken("", "not a JSON object"),
        broken("[]", "not a JSON object"),
        broken(VALID.replace("]}", "]"), "not valid JSON at line"),
        broken(VALID + " {}", "not valid JSON"),
        broken(VALID.replace("\"port\"", "\"name\": \"again\", \"port\""), "not valid JSON"),
        broken(VALID.replace("\"version\": 1, ", ""), "has no version"),
        broken(VALID.replace("\"version\": 1", "\"version\": 3"), "newer HooriDB"),
        broken(VALID.replace("\"version\": 1", "\"version\": \"1\""), "version is not a whole"),
        broken(VALID.replace("\"version\": 1", "\"version\": 0"), "version 0 is unknown"),
        broken(VALID.replace("\"entries\": [{", "\"other\": [{"), "\"entries\" is missing"),
        broken(VALID.replace(FOLDER, "1"), "entry 1 is not a JSON object"),
        broken(VALID.replace(CONNECTION, "1"), "entry 1.1 is not a JSON object"),
        broken(VALID.replace("\"kind\": \"folder\",", ""), "entry 1 has no \"kind\""),
        broken(VALID.replace("\"folder\"", "\"group\""), "in entry 1, \"kind\" is not \"fo"),
        broken(VALID.replace("\"connection\"", "\"Connection\""), "in entry 1.1, \"kind\" is"),
        broken(VALID.replace("\"connection\"", "7"), "in entry 1.1, \"kind\" is not text"),
        broken(VALID.replace("\"name\": \"Work\",", ""), "entry 1 has no \"name\""),
        broken(VALID.replace("\"Work\"", "null"), "in entry 1, \"name\" is not text"),
        broken(VALID.replace("\"open\": true,", ""), "entry 1 has no \"open\""),
        broken(VALID.replace("true", "\"true\""), "in entry 1, \"open\" is not true or false"),
        broken(VALID.replace("true", "1"), "in entry 1, \"open\" is not true or false"),
        broken(VALID.replace("\"entries\": [{\"kind\"", "\"items\": [{\"kind\""), "has no \"entr"),
        broken(VALID.replace("[" + CONNECTION + "]", "{}"), "\"entries\" is not an array"),
        broken(VALID.replace("7c9e6679-7425-40de", "nope"), "in entry 1, \"id\" is not a UUID"),
        broken(VALID.replace("\"host\": \"localhost\",", ""), "entry 1.1 has no \"host\""),
        broken(VALID.replace("\"localhost\"", "null"), "\"host\" is not text"),
        broken(VALID.replace("\"app\",", "7,"), "\"database\" is not text"),
        broken(VALID.replace("0f8fad5b-d9cb-469f", "nope"), "\"id\" is not a UUID"),
        broken(VALID.replace("0f8fad5b-d9cb-469f-a165-70867728950e", "1-2-3-4-5"), "not a UUID"),
        broken(VALID.replace("postgresql", "oracle"), "\"provider\" is not a database"),
        broken(VALID.replace("postgresql", "POSTGRESQL"), "\"provider\" is not a database"),
        broken(VALID.replace("5432", "\"5432\""), "\"port\" is not a whole number"),
        broken(VALID.replace("5432", "5432.0"), "\"port\" is not a whole number"),
        broken(VALID.replace("5432", "99999999999"), "\"port\" is not a whole number"),
        broken(VALID.replace("\"off\"", "\"strict\""), "\"tls\" is not \"off\", \"encrypted\""),
        broken(VALID.replace("\"off\"", "\"OFF\""), "\"tls\" is not \"off\", \"encrypted\""),
        broken(VALID.replace("\"off\"", "false"), "\"tls\" is not text"),
        broken(VALID.replace("\"off\"", "\"off\", \"color\": \"crimson\""), "\"color\" is not a"),
        broken(VALID.replace("\"off\"", "\"off\", \"color\": \"RED\""), "\"color\" is not a"),
        broken(VALID.replace("\"off\"", "\"off\", \"color\": null"), "\"color\" is not text"),
        broken(
            VALID.replace("\"off\"", "\"off\", \"driverVersion\": \"../1\""),
            "\"driverVersion\" is not a version"),
        broken(
            VALID.replace("\"off\"", "\"off\", \"driverVersion\": 42"),
            "\"driverVersion\" is not text"),
        broken(
            VALID.replace("\"off\"", "\"off\", \"readOnly\": \"yes\""),
            "\"readOnly\" is not true or false"),
        broken(VALID.replace("\"off\"", "\"off\", \"srv\": 1"), "\"srv\" is not true or false"),
        broken(
            VALID.replace(CONNECTION, CONNECTION + "," + CONNECTION),
            "entry 1.2 has the id 0f8fad5b-d9cb-469f-a165-70867728950e of an earlier one"),
        broken(
            VALID.replace("[" + FOLDER, "[" + CONNECTION + "," + FOLDER), "entry 2.1 has the id"),
        // A folder and a connection share it, the folder's own entry too.
        broken(
            VALID.replace(
                "0f8fad5b-d9cb-469f-a165-70867728950e", "7c9e6679-7425-40de-944b-e07fc1f90ae7"),
            "entry 1.1 has the id"),
        broken(VALID.replace("]}", "," + FOLDER.replace(CONNECTION, "") + "]}"), "entry 2 has"),
        broken(
            "{\"version\": 1, \"entries\": [" + QUERY.replace("\"name\": \"Orders\",", "") + "]}",
            "entry 1 has no \"name\""),
        broken(
            "{\"version\": 1, \"entries\": ["
                + QUERY.replace("\"text\": \"SELECT * FROM orders\",", "") + "]}",
            "entry 1 has no \"text\""),
        broken(
            "{\"version\": 1, \"entries\": [" + QUERY.replace("\"sql\"", "\"javascript\"") + "]}",
            "\"language\" is not \"sql\" or \"shell\""),
        broken(
            "{\"version\": 1, \"entries\": [" + QUERY.replace("\"sql\"", "\"SQL\"") + "]}",
            "\"language\" is not \"sql\" or \"shell\""),
        broken(
            "{\"version\": 1, \"entries\": [" + QUERY.replace("\"sql\"", "7") + "]}",
            "\"language\" is not text"),
        broken(
            "{\"version\": 1, \"entries\": ["
                + CONNECTION
                + ","
                + QUERY.replace(
                    "11111111-2222-3333-4444-555555555555", "0f8fad5b-d9cb-469f-a165-70867728950e")
                + "]}",
            "entry 2 has the id"),
        broken(
            "{\"version\": 2, \"entries\": [" + DIAGRAM.replace("\"depth\": 2,", "\"depth\": 4,")
                + "]}",
            "\"depth\" is not between 1 and 3"),
        broken(
            "{\"version\": 2, \"entries\": [" + DIAGRAM.replace("\"all\"", "\"wide\"") + "]}",
            "\"mode\" is not \"all\", \"keys\" or \"collapsed\""),
        broken(
            "{\"version\": 2, \"entries\": [" + DIAGRAM.replace("\"keys\"", "\"wide\"") + "]}",
            "a table mode is not \"all\", \"keys\" or \"collapsed\""),
        broken(
            "{\"version\": 2, \"entries\": [" + DIAGRAM.replace("{\"x\": 12.5, \"y\": -4.0}", "7")
                + "]}",
            "a pin is not a JSON object"),
        broken(
            "{\"version\": 2, \"entries\": [" + DIAGRAM.replace("12.5", "\"bad\"") + "]}",
            "\"x\" is not a finite number"),
        // "ÿ" in Latin-1 is a byte that UTF-8 never has.
        Arguments.of(VALID.replace("Local", "Lÿcal").getBytes(ISO_8859_1), "not valid JSON"));
  }

  private static Arguments broken(String text, String why) {
    return Arguments.of(text.getBytes(UTF_8), why);
  }

  @ParameterizedTest
  @MethodSource("brokenFiles")
  void aBrokenFileFailsAndStaysAsItIs(byte[] content, String why) throws IOException {
    var file = write(content);
    var failure =
        assertThrows(WorkspaceStore.UnreadableException.class, new WorkspaceStore(folder)::load);
    assertTrue(failure.getMessage().contains(why), failure.getMessage());
    assertTrue(failure.getMessage().contains(file.toString()), failure.getMessage());
    assertEquals(file, failure.file());
    assertEquals(WorkspaceStore.UNREADABLE, WorkspaceStore.kept(failure));
    assertArrayEquals(content, Files.readAllBytes(file));
  }

  @Test
  void saveKeepsACopyOfABrokenFile() throws IOException {
    var content = VALID.replace("\"version\": 1", "\"version\": 3").getBytes(UTF_8);
    write(content);
    var store = new WorkspaceStore(folder);
    store.save(WORKSPACE);
    assertEquals(WORKSPACE, store.load());
    assertArrayEquals(content, Files.readAllBytes(folder.resolve(WorkspaceStore.UNREADABLE)));
  }

  /**
   * A file mended by hand after a load that failed holds what the workspace in memory does not, so
   * the first save keeps it too, also by another store of the folder, as the settings read before
   * the window opens; later saves replace the file they wrote.
   */
  @Test
  void theFirstSaveAfterAFailedLoadKeepsAFileMendedSince() throws IOException {
    write("{".getBytes(UTF_8));
    assertThrows(WorkspaceStore.UnreadableException.class, new WorkspaceStore(folder)::load);
    var mended = write(VALID.getBytes(UTF_8));
    var store = new WorkspaceStore(folder);
    assertTrue(store.save(WORKSPACE), "kept a copy");
    assertEquals(WORKSPACE, store.load());
    assertArrayEquals(
        VALID.getBytes(UTF_8), Files.readAllBytes(folder.resolve(WorkspaceStore.UNREADABLE)));
    assertFalse(store.save(Workspace.EMPTY), "no copy of its own file");
    assertArrayEquals(
        VALID.getBytes(UTF_8), Files.readAllBytes(folder.resolve(WorkspaceStore.UNREADABLE)));

    Files.writeString(mended, "{");
    assertThrows(WorkspaceStore.UnreadableException.class, store::load);
    Files.delete(mended);
    assertFalse(store.save(WORKSPACE), "no file to keep");
  }

  @Test
  void aMessageNeverRepeatsWhatTheFileHolds() throws IOException {
    var broken = List.of(
        VALID.replace("\"version\": 1", "\"version\": \"s3cret\""),
        VALID.replace("0f8fad5b-d9cb-469f", "s3cret"),
        VALID.replace("postgresql", "s3cret"),
        VALID.replace("\"folder\"", "\"s3cret\""),
        VALID.replace("\"Work\"", "\"s3cret\"").replace("true", "\"s3cret\""),
        VALID.replace("\"off\"", "\"off\", \"color\": \"s3cret\""),
        VALID.replace("\"off\"", "\"off\", \"driverVersion\": \"s3cret/\""));
    for (var content : broken) {
      write(content.getBytes(UTF_8));
      var failure =
          assertThrows(WorkspaceStore.UnreadableException.class, new WorkspaceStore(folder)::load);
      assertFalse(failure.getMessage().contains("s3cret"), failure.getMessage());
    }
  }

  @Test
  void aFileTooLargeIsRefusedUnreadAndKeptOnSave() throws IOException {
    var content = new byte[(int) WorkspaceStore.MAX_SIZE + 1];
    Arrays.fill(content, (byte) ' ');
    write(content);
    var store = new WorkspaceStore(folder);
    var failure = assertThrows(WorkspaceStore.UnreadableException.class, store::load);
    assertTrue(failure.getMessage().contains("larger than 16 MB"), failure.getMessage());
    store.save(WORKSPACE);
    assertEquals(WORKSPACE, store.load());
    assertEquals(content.length, Files.size(folder.resolve(WorkspaceStore.UNREADABLE)));
  }

  @Test
  void aWorkspaceTooLargeToReadIsNotSaved() throws IOException {
    var store = new WorkspaceStore(folder);
    store.save(WORKSPACE);
    var file = folder.resolve(WorkspaceStore.FILE);
    var before = Files.readAllBytes(file);
    var name = "x".repeat(1 << 20);
    var large = new ArrayList<Workspace.Entry>();
    for (int i = 0; i < 17; i++) {
      large.add(ConnectionProfile.of(Provider.MYSQL).withName(name));
    }
    var failure = assertThrows(IOException.class, () -> store.save(new Workspace(large)));
    assertEquals(
        "Cannot save the connections in " + file + ": it would be larger than 16 MB.",
        failure.getMessage());
    assertArrayEquals(before, Files.readAllBytes(file));
  }

  @Test
  void theConnectionsOfAnOlderHooriDbAreTakenAtTheTopInTheirOrder() throws IOException {
    var older = older(OLDER);
    var store = new WorkspaceStore(folder);
    var taken = store.load();
    assertEquals(2, taken.entries().size());
    assertEquals(taken.connections(), taken.entries());
    var first = taken.connections().get(0);
    assertEquals(UUID.fromString("0f8fad5b-d9cb-469f-a165-70867728950e"), first.id());
    assertEquals("Local", first.name());
    assertEquals(
        new ConnectionProfile(
            UUID.fromString("a3bb189e-8bf9-3888-9912-ace4e6543002"),
            "Second",
            Provider.MARIADB,
            "db.example",
            3307,
            "x",
            "y",
            Tls.VERIFIED,
            Color.GRAY,
            "3.5.1",
            false,
            false,
            "",
            AgentAccess.OFF),
        taken.connections().get(1));
    var changed = taken.remove(first.id());
    store.save(changed);
    assertEquals(changed, store.load(), "from the workspace now");
    assertEquals(changed, new WorkspaceStore(folder).load());
    assertArrayEquals(older, Files.readAllBytes(folder.resolve(WorkspaceStore.CONNECTIONS)));
    try (var files = Files.list(folder)) {
      assertEquals(
          Set.of(folder.resolve(WorkspaceStore.FILE), folder.resolve(WorkspaceStore.CONNECTIONS)),
          Set.copyOf(files.toList()));
    }
  }

  /** The older list could bring back connections deleted since, and lose those added since. */
  @Test
  void aWorkspaceThatCannotBeReadIsNeverReplacedByTheOlderList() throws IOException {
    var older = older(OLDER);
    var content = "{".getBytes(UTF_8);
    write(content);
    var store = new WorkspaceStore(folder);
    var failure = assertThrows(WorkspaceStore.UnreadableException.class, store::load);
    assertEquals(folder.resolve(WorkspaceStore.FILE), failure.file());
    store.save(WORKSPACE);
    assertEquals(WORKSPACE, store.load());
    assertArrayEquals(content, Files.readAllBytes(folder.resolve(WorkspaceStore.UNREADABLE)));
    assertArrayEquals(older, Files.readAllBytes(folder.resolve(WorkspaceStore.CONNECTIONS)));
  }

  @Test
  void aWorkspaceThatIsThereIsReadAndTheOlderListNot() throws IOException {
    older(OLDER);
    new WorkspaceStore(folder).save(Workspace.EMPTY);
    assertEquals(Workspace.EMPTY, new WorkspaceStore(folder).load());
  }

  @Test
  void aWorkspaceThatFailsToReadIsNeverReplacedByTheOlderList() throws IOException {
    older(OLDER);
    Files.createDirectories(folder.resolve(WorkspaceStore.FILE));
    failure(new WorkspaceStore(folder)::load, "it is a folder, not a file");
  }

  /** It is not set aside: no save writes it, so it stays as it is. */
  @Test
  void anOlderListThatCannotBeReadStaysAsItIs() throws IOException {
    var older = older(OLDER.replace("\"verified\"", "\"strict\""));
    var store = new WorkspaceStore(folder);
    var failure = assertThrows(WorkspaceStore.UnreadableException.class, store::load);
    var file = folder.resolve(WorkspaceStore.CONNECTIONS);
    assertEquals(
        "Cannot read the connections in " + file + ": in profile 2, \"tls\" is not \"off\","
            + " \"encrypted\" or \"verified\".",
        failure.getMessage());
    assertEquals(file, failure.file());
    assertEquals(WorkspaceStore.CONNECTIONS, WorkspaceStore.kept(failure));
    assertFalse(store.save(WORKSPACE), "no copy");
    assertEquals(WORKSPACE, store.load());
    assertArrayEquals(older, Files.readAllBytes(file));
    assertFalse(Files.exists(folder.resolve(WorkspaceStore.UNREADABLE)));
    assertTrue(store.olderKept());
    Files.move(file, folder.resolve("moved.json"));
    assertFalse(store.olderKept(), "no longer there to name");
  }

  @Test
  void anOlderListWithTwoProfilesOfOneIdCannotBeRead() throws IOException {
    older("{\"version\": 1, \"profiles\": [" + PROFILE + "," + PROFILE + "]}");
    var failure =
        assertThrows(WorkspaceStore.UnreadableException.class, new WorkspaceStore(folder)::load);
    assertTrue(failure.getMessage().contains("profile 2 has the id"), failure.getMessage());
  }

  private byte[] older(String text) throws IOException {
    var bytes = text.getBytes(UTF_8);
    Files.write(folder.resolve(WorkspaceStore.CONNECTIONS), bytes);
    return bytes;
  }

  private Path write(byte[] content) throws IOException {
    return Files.write(folder.resolve(WorkspaceStore.FILE), content);
  }

  /** A failure of the file system: not unreadable, its cause kept, in HooriDB's words. */
  private static IOException failure(Executable call, String says) {
    var failure = assertThrows(IOException.class, call);
    assertFalse(failure instanceof WorkspaceStore.UnreadableException, failure.getMessage());
    assertTrue(failure.getMessage().contains(says), failure.getMessage());
    assertTrue(failure.getCause() instanceof IOException, failure.getMessage());
    return failure;
  }

  @Test
  void agentAccessRoundTripsAndReadOnlyClampsReadWriteOnLoad() throws IOException {
    var writable = PROFILES.get(0).withAgentAccess(AgentAccess.READ_WRITE);
    var readOnly = PROFILES.get(2).withAgentAccess(AgentAccess.READ_ONLY);
    var off = PROFILES.get(1).withAgentAccess(AgentAccess.OFF);
    var store = new WorkspaceStore(folder);
    store.save(flat(List.of(writable, readOnly, off)));
    var reloaded = store.load().connections();
    assertEquals(AgentAccess.READ_WRITE, reloaded.get(0).agentAccess());
    assertEquals(AgentAccess.READ_ONLY, reloaded.get(1).agentAccess());
    assertEquals(AgentAccess.OFF, reloaded.get(2).agentAccess());
    assertFalse(entries().get(2).has("agents"), "off is omitted");

    write("""
        {
          "version": 2,
          "entries": [{
            "kind": "connection",
            "id": "%s",
            "name": "ro",
            "provider": "postgresql",
            "host": "localhost",
            "port": 5432,
            "database": "shop",
            "user": "reader",
            "tls": "off",
            "readOnly": true,
            "agents": "readWrite"
          }]
        }""".formatted(UUID.randomUUID()).getBytes(UTF_8));
    var clamped = store.load().connections();
    assertEquals(1, clamped.size());
    assertEquals(AgentAccess.READ_ONLY, clamped.getFirst().agentAccess());
  }

  @Test
  void agentAutoApproveRoundTripsAndIsLeftOutWhileOff() throws IOException {
    var yolo = PROFILES.get(0).withAgentAccess(AgentAccess.READ_ONLY).withAgentAutoApprove(true);
    var asks = PROFILES.get(1).withAgentAccess(AgentAccess.READ_ONLY);
    var hidden = PROFILES.get(2).withAgentAutoApprove(true).withAgentAccess(AgentAccess.OFF);
    assertFalse(hidden.agentAutoApprove(), "agents off take YOLO with them");
    var store = new WorkspaceStore(folder);
    store.save(flat(List.of(yolo, asks, hidden)));
    var reloaded = store.load().connections();
    assertTrue(reloaded.get(0).agentAutoApprove());
    assertFalse(reloaded.get(1).agentAutoApprove());
    assertTrue(entries().get(0).get("agentsAutoApprove").asBoolean());
    assertFalse(entries().get(1).has("agentsAutoApprove"), "asking is omitted");
    assertFalse(entries().get(2).has("agentsAutoApprove"), "agents off are omitted");
  }

  @Test
  void tlsConfigAndSshRoundTripAndAreOmittedByDefault() throws IOException {
    var ca = Path.of("ca.pem").toAbsolutePath().toString();
    var cert = Path.of("client.pem").toAbsolutePath().toString();
    var key = Path.of("client.key").toAbsolutePath().toString();
    var sshKey = Path.of("id_ed25519").toAbsolutePath().toString();
    var knownHosts = Path.of("known_hosts").toAbsolutePath().toString();
    var secured = PROFILES
        .get(0)
        .withTls(Tls.VERIFIED)
        .withTlsConfig(new TlsConfig(ca, cert, key))
        .withSsh(new SshConfig(
            true,
            "bastion.example.net",
            2222,
            "ops",
            SshConfig.Auth.KEY,
            sshKey,
            SshConfig.HostKey.VERIFY,
            knownHosts));
    var passwordSsh = PROFILES
        .get(1)
        .withSsh(SshConfig.OFF
            .withEnabled(true)
            .withHost("10.0.0.1")
            .withUser("admin")
            .withAuth(SshConfig.Auth.PASSWORD)
            .withHostKey(SshConfig.HostKey.UNVERIFIED));
    var plain = PROFILES.get(2);
    var store = new WorkspaceStore(folder);
    store.save(flat(List.of(secured, passwordSsh, plain)));
    var reloaded = store.load().connections();
    assertEquals(secured, reloaded.get(0));
    assertEquals(passwordSsh, reloaded.get(1));
    assertEquals(plain, reloaded.get(2));
    var json = entries();
    assertTrue(json.get(0).has("tlsConfig"));
    assertTrue(json.get(0).has("ssh"));
    assertFalse(json.get(2).has("tlsConfig"), "empty tlsConfig is omitted");
    assertFalse(json.get(2).has("ssh"), "default ssh is omitted");
  }

  @Test
  void aFolderInPlaceOfTheFileIsSaidSo(@TempDir Path folder) throws IOException {
    Files.createDirectories(folder.resolve(WorkspaceStore.FILE));
    var store = new WorkspaceStore(folder);
    var file = folder.resolve(WorkspaceStore.FILE);
    var read = failure(store::load, "it is a folder, not a file");
    assertEquals(
        "Cannot read the connections in " + file + ": it is a folder, not a file.",
        read.getMessage());
    failure(() -> store.save(WORKSPACE), "Cannot save the connections in " + file);
  }

  @Test
  void aFileInPlaceOfTheFolderIsSaidSo(@TempDir Path folder) throws IOException {
    var blocking = Files.writeString(folder.resolve("blocking"), "");
    var store = new WorkspaceStore(blocking.resolve("hooridb"));
    assertEquals(Workspace.EMPTY, store.load(), "there is no file below a file");
    failure(() -> store.save(WORKSPACE), blocking + " is a file, not a folder");
  }

  @Test
  void deniedAccessIsSaidSo(@TempDir Path folder) throws IOException {
    assumeTrue(
        folder.getFileSystem().supportedFileAttributeViews().contains("posix"),
        "permissions are set the POSIX way");
    var store = new WorkspaceStore(folder);
    store.save(WORKSPACE);
    var file = folder.resolve(WorkspaceStore.FILE);
    Files.setPosixFilePermissions(file, Set.of());
    Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("r-xr-xr-x"));
    try {
      assumeFalse(Files.isReadable(file), "an administrator may read any file");
      failure(store::load, "access was denied");
      failure(() -> store.save(WORKSPACE), "access was denied");
    } finally {
      Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("rwx------"));
      Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
    }
  }
}
