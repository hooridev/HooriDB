package dev.hoori.db.core.connection;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import dev.hoori.db.core.dump.Dump;
import dev.hoori.db.core.file.Encoding;
import dev.hoori.db.core.file.Format;
import dev.hoori.db.core.file.LineEnd;
import dev.hoori.db.core.types.TypeScript;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.ZoneId;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class SettingsStoreTest {

  @TempDir
  Path folder;

  @Test
  void roundTripLeavesDefaultsOutOfTheFile() throws IOException {
    var store = new SettingsStore(folder);
    assertEquals(
        new SettingsStore.Loaded(Settings.DEFAULT, List.of()),
        store.load(),
        "no file is the defaults");

    var changed = Settings.DEFAULT
        .withLook(Settings.Look.DARK)
        .withPreset(Settings.Preset.MIDNIGHT_GOLD)
        .withDecoration(Settings.Decoration.WAVE)
        .withOrbitBehindTabs(true)
        .withAccent(Color.TEAL)
        .withDensity(Settings.Density.COMPACT)
        .withHighlightOccurrences(false)
        .withKeywordCase(Settings.KeywordCase.LOWER)
        .withCheckForUpdates(false)
        .withConnectTimeout(Duration.ofSeconds(45))
        .withNewConnectionsReadOnly(true)
        .withCommitMode(Settings.CommitMode.MANUAL)
        .withOpenInConsole(Settings.OpenInConsole.NEW)
        .withTimeZone(ZoneId.of("Europe/Berlin"))
        .withMomentTime(Settings.MomentTime.DATABASE)
        .withCopyNull(Settings.CopyNull.BACKSLASH_N)
        .withDocumentView(Settings.DocumentView.JSON)
        .withKeepHistory(false)
        .withMonitorInterval(30)
        .withMcpServer(true)
        .withMcpPort(41234)
        .withSavePasswordsInKeyring(false)
        .withClaudeGlobal(true)
        .withTypeScript(new TypeScript.Options(
            TypeScript.Form.TYPE,
            false,
            TypeScript.Nullable.OPTIONAL,
            TypeScript.BigIntegers.BIGINT,
            TypeScript.Decimals.NUMBER,
            TypeScript.Moments.DATE,
            TypeScript.ObjectIds.OBJECT_ID))
        .withDocumentSample(10_000)
        .withDelimited(new Format.Delimited(
            ';', '\'', Format.Quoting.ALL, false, "\\N", Encoding.UTF_8_BOM, LineEnd.LF))
        .withBatchSize(500)
        .withSqlExport(new Dump.Options(true, true, 250, true, true, false));
    store.save(changed);
    assertEquals(new SettingsStore.Loaded(changed, List.of()), new SettingsStore(folder).load());
    assertEquals("""
        {
          "version" : 1,
          "theme" : "dark",
          "colorPreset" : "midnightGold",
          "windowDecoration" : "wave",
          "orbitBehindTabs" : true,
          "accent" : "teal",
          "density" : "compact",
          "highlightOccurrences" : false,
          "keywordCase" : "lower",
          "checkForUpdates" : false,
          "connectTimeoutSeconds" : 45,
          "newConnectionsReadOnly" : true,
          "savePasswordsInKeyring" : false,
          "commitMode" : "manual",
          "openInConsole" : "new",
          "timeZone" : "Europe/Berlin",
          "momentTime" : "database",
          "copyNull" : "backslashN",
          "documentView" : "json",
          "keepHistory" : false,
          "monitorIntervalSeconds" : 30,
          "mcpServer" : true,
          "mcpPort" : 41234,
          "claudeGlobal" : true,
          "typeScriptForm" : "type",
          "typeScriptExport" : false,
          "typeScriptNullable" : "optional",
          "typeScriptBigIntegers" : "bigint",
          "typeScriptDecimals" : "number",
          "typeScriptMoments" : "date",
          "typeScriptObjectIds" : "objectId",
          "documentSample" : 10000,
          "csvDelimiter" : ";",
          "csvQuote" : "'",
          "csvQuoting" : "all",
          "csvHeader" : false,
          "csvNullText" : "\\\\N",
          "csvEncoding" : "utf8Bom",
          "csvLineEnd" : "lf",
          "batchSize" : 500,
          "sqlExportDrop" : true,
          "sqlExportCreate" : true,
          "sqlExportRowsPerInsert" : 250,
          "sqlExportTransaction" : true,
          "sqlExportNoForeignKeyChecks" : true,
          "sqlExportKeysAfterData" : false
        }""", readNormalized());

    var partial = Settings.DEFAULT
        .withLook(Settings.Look.LIGHT)
        .withDensity(Settings.Density.COMFORTABLE)
        .withCopyNull(Settings.CopyNull.NULL)
        .withDocumentView(Settings.DocumentView.TREE);
    store.save(partial);
    assertEquals(new SettingsStore.Loaded(partial, List.of()), store.load());
    assertEquals("""
        {
          "version" : 1,
          "theme" : "light",
          "density" : "comfortable",
          "copyNull" : "null",
          "documentView" : "tree"
        }""", readNormalized());

    store.save(Settings.DEFAULT);
    assertEquals(new SettingsStore.Loaded(Settings.DEFAULT, List.of()), store.load());
    assertEquals("{\n  \"version\" : 1\n}", readNormalized());
  }

  @Test
  void unknownKeysAreIgnored() throws IOException {
    Files.writeString(folder.resolve(SettingsStore.FILE), """
        {
          "version": 1,
          "theme": "dark",
          "futureFlag": true,
          "futureNested": {"a": [1, 2, 3]},
          "futureNull": null
        }
        """);
    var loaded = new SettingsStore(folder).load();
    assertEquals(Settings.DEFAULT.withLook(Settings.Look.DARK), loaded.settings());
    assertEquals(List.of(), loaded.fellBack());
  }

  @Test
  void badValuesFallBackToDefaultAndAreNamedByKey() throws IOException {
    Files.writeString(folder.resolve(SettingsStore.FILE), """
        {
          "version": 1,
          "theme": "sepia",
          "colorPreset": "sepia",
          "windowDecoration": false,
          "orbitBehindTabs": "yes",
          "accent": 42,
          "density": null,
          "highlightOccurrences": "yes",
          "keywordCase": "UPPER",
          "checkForUpdates": 0,
          "connectTimeoutSeconds": 301,
          "newConnectionsReadOnly": "false",
          "commitMode": "deferred",
          "openInConsole": "always",
          "timeZone": "Mars/Olympus",
          "momentTime": "server",
          "copyNull": "backslashn",
          "documentView": ["grid"],
          "keepHistory": false,
          "monitorIntervalSeconds": 15,
          "mcpServer": "on",
          "mcpPort": 70000
        }
        """);
    var loaded = new SettingsStore(folder).load();
    assertEquals(Settings.DEFAULT.withKeepHistory(false), loaded.settings());
    assertEquals(
        List.of(
            "theme",
            "colorPreset",
            "windowDecoration",
            "orbitBehindTabs",
            "accent",
            "density",
            "highlightOccurrences",
            "keywordCase",
            "checkForUpdates",
            "connectTimeoutSeconds",
            "newConnectionsReadOnly",
            "commitMode",
            "openInConsole",
            "timeZone",
            "momentTime",
            "copyNull",
            "documentView",
            "monitorIntervalSeconds",
            "mcpServer",
            "mcpPort"),
        loaded.fellBack());
    for (var key : loaded.fellBack()) {
      assertFalse(key.contains("sepia") || key.contains("Mars") || key.contains("301"), key);
    }

    Files.writeString(folder.resolve(SettingsStore.FILE), """
        {
          "version": 1,
          "connectTimeoutSeconds": 10.0,
          "timeZone": null,
          "monitorIntervalSeconds": 0,
          "savePasswordsInKeyring": "yes",
          "claudeGlobal": 1,
          "typeScriptForm": "class",
          "typeScriptExport": "no",
          "typeScriptNullable": "undefined",
          "typeScriptBigIntegers": "int",
          "typeScriptDecimals": "float",
          "typeScriptMoments": "instant",
          "typeScriptObjectIds": "hex",
          "documentSample": 500,
          "csvDelimiter": "\\t",
          "csvHeader": "true",
          "csvQuote": "`",
          "csvQuoting": "never",
          "csvNullText": "a,b",
          "csvEncoding": "latin1",
          "csvLineEnd": "cr",
          "batchSize": 0,
          "sqlExportRowsPerInsert": 100001,
          "sqlExportDrop": "yes",
          "sqlExportCreate": 0,
          "sqlExportTransaction": null,
          "sqlExportNoForeignKeyChecks": [],
          "sqlExportKeysAfterData": {}
        }
        """);
    var more = new SettingsStore(folder).load();
    assertEquals(Settings.DEFAULT, more.settings());
    assertEquals(
        List.of(
            "connectTimeoutSeconds",
            "savePasswordsInKeyring",
            "timeZone",
            "monitorIntervalSeconds",
            "claudeGlobal",
            "typeScriptForm",
            "typeScriptExport",
            "typeScriptNullable",
            "typeScriptBigIntegers",
            "typeScriptDecimals",
            "typeScriptMoments",
            "typeScriptObjectIds",
            "documentSample",
            "csvDelimiter",
            "csvQuote",
            "csvQuoting",
            "csvHeader",
            "csvNullText",
            "csvEncoding",
            "csvLineEnd",
            "batchSize",
            "sqlExportDrop",
            "sqlExportCreate",
            "sqlExportRowsPerInsert",
            "sqlExportTransaction",
            "sqlExportNoForeignKeyChecks",
            "sqlExportKeysAfterData"),
        more.fellBack());

    // A csvNullText valid under the default delimiter falls back when it conflicts with the stored
    // delimiter or quote.
    Files.writeString(folder.resolve(SettingsStore.FILE), """
        {
          "version": 1,
          "csvDelimiter": ";",
          "csvNullText": "a;b"
        }
        """);
    var conflict = new SettingsStore(folder).load();
    assertEquals(';', conflict.settings().delimited().delimiter());
    assertEquals("", conflict.settings().delimited().nullText());
    assertEquals(List.of("csvNullText"), conflict.fellBack());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "{",
        "[]",
        "{}",
        "{\"version\": \"1\"}",
        "{\"version\": 0}",
        "{\"version\": 2}",
        "{\"version\": 1, \"theme\": \"dark\", \"theme\": \"light\"}"
      })
  void aBrokenOrNewerFileIsUnreadableAndSetAsideOnNextSave(String content) throws IOException {
    var file = Files.writeString(folder.resolve(SettingsStore.FILE), content);
    var store = new SettingsStore(folder);
    var failure = assertThrows(WorkspaceStore.UnreadableException.class, store::load);
    assertTrue(
        failure.getMessage().startsWith("Cannot read the settings in " + file),
        failure.getMessage());
    assertArrayEquals(content.getBytes(UTF_8), Files.readAllBytes(file));

    var saved = Settings.DEFAULT.withLook(Settings.Look.DARK);
    store.save(saved);
    assertEquals(new SettingsStore.Loaded(saved, List.of()), store.load());
    assertEquals(content, Files.readString(folder.resolve(SettingsStore.UNREADABLE)));
  }

  @Test
  void theFileAndSetAsideCopyAreOwnerOnly() throws IOException {
    assumeTrue(folder.getFileSystem().supportedFileAttributeViews().contains("posix"));
    Files.writeString(folder.resolve(SettingsStore.FILE), "{\"version\": 2}");
    new SettingsStore(folder).save(Settings.DEFAULT.withLook(Settings.Look.DARK));
    for (var name : List.of(SettingsStore.FILE, SettingsStore.UNREADABLE)) {
      assertEquals(
          "rw-------",
          PosixFilePermissions.toString(Files.getPosixFilePermissions(folder.resolve(name))),
          name);
    }
  }

  @Test
  void aFileTooLargeIsRefusedUnread() throws IOException {
    try (var file = new RandomAccessFile(folder.resolve(SettingsStore.FILE).toFile(), "rw")) {
      file.setLength(SettingsStore.MAX_SIZE + 1);
    }
    var failure =
        assertThrows(WorkspaceStore.UnreadableException.class, new SettingsStore(folder)::load);
    assertTrue(failure.getMessage().contains("larger than 1 MB"), failure.getMessage());
  }

  @Test
  void recordRejectsInvalidValues() {
    for (var timeout : List.of(Duration.ZERO, Duration.ofSeconds(301), Duration.ofMillis(1500))) {
      assertThrows(
          IllegalArgumentException.class, () -> Settings.DEFAULT.withConnectTimeout(timeout));
    }
    assertThrows(IllegalArgumentException.class, () -> Settings.DEFAULT.withMonitorInterval(3));
    assertThrows(IllegalArgumentException.class, () -> Settings.DEFAULT.withMcpPort(0));
    assertThrows(IllegalArgumentException.class, () -> Settings.DEFAULT.withMcpPort(65536));
    assertThrows(IllegalArgumentException.class, () -> Settings.DEFAULT.withDocumentSample(500));
    assertThrows(IllegalArgumentException.class, () -> Settings.DEFAULT.withBatchSize(0));
    assertThrows(IllegalArgumentException.class, () -> Settings.DEFAULT.withBatchSize(100_001));
    assertThrows(
        IllegalArgumentException.class, () -> Settings.DEFAULT.withDelimited(Format.Delimited.TSV));
    var invalidSqlExport = Dump.Options.DEFAULT.withRowsPerInsert(100_001);
    assertThrows(
        IllegalArgumentException.class, () -> Settings.DEFAULT.withSqlExport(invalidSqlExport));
    assertThrows(NullPointerException.class, () -> Settings.DEFAULT.withLook(null));
    assertThrows(NullPointerException.class, () -> Settings.DEFAULT.withPreset(null));
    assertThrows(NullPointerException.class, () -> Settings.DEFAULT.withDecoration(null));
    assertThrows(NullPointerException.class, () -> Settings.DEFAULT.withOpenInConsole(null));
  }

  private String readNormalized() throws IOException {
    return Files.readString(folder.resolve(SettingsStore.FILE))
        .replace(System.lineSeparator(), "\n");
  }
}
