package dev.hoori.db.core.connection;

import dev.hoori.db.core.dump.Dump;
import dev.hoori.db.core.file.Format;
import dev.hoori.db.core.types.TypeScript;
import java.time.Duration;
import java.time.ZoneId;
import java.util.List;
import java.util.Objects;

/**
 * The user's settings, kept in {@link SettingsStore#FILE}. Every field has a default in {@link
 * #DEFAULT}. A null accent uses the preset's color. A null time zone uses the computer's own.
 */
public record Settings(
    Look look,
    Preset preset,
    Decoration decoration,
    boolean orbitBehindTabs,
    Color accent,
    Density density,
    boolean highlightOccurrences,
    KeywordCase keywordCase,
    boolean checkForUpdates,
    Duration connectTimeout,
    boolean newConnectionsReadOnly,
    boolean savePasswordsInKeyring,
    CommitMode commitMode,
    OpenInConsole openInConsole,
    ZoneId timeZone,
    MomentTime momentTime,
    CopyNull copyNull,
    DocumentView documentView,
    boolean keepHistory,
    int monitorInterval,
    boolean mcpServer,
    Integer mcpPort,
    boolean mcpAllInterfaces,
    boolean claudeGlobal,
    TypeScript.Options typeScript,
    int documentSample,
    Format.Delimited delimited,
    int batchSize,
    Dump.Options sqlExport) {

  public static final int MIN_CONNECT_TIMEOUT_SECONDS = 1;
  public static final int MAX_CONNECT_TIMEOUT_SECONDS = 300;
  public static final int MIN_MCP_PORT = 1;
  public static final int MAX_MCP_PORT = 65535;
  public static final int MIN_BATCH_SIZE = 1;
  public static final int DEFAULT_BATCH_SIZE = 1_000;
  public static final int MAX_BATCH_SIZE = 100_000;
  public static final List<Integer> MONITOR_INTERVALS = List.of(1, 2, 5, 10, 30);
  /** MongoDB sample sizes for TypeScript type inference; {@code 0} means all documents. */
  public static final List<Integer> DOCUMENT_SAMPLES = List.of(100, 1_000, 10_000, 100_000, 0);

  public static final List<Character> CSV_DELIMITERS = List.of(',', ';', '|');
  public static final List<Character> CSV_QUOTES = List.of('"', '\'');

  public static final Settings DEFAULT = new Settings(
      Look.SYSTEM,
      Preset.GRAPHITE,
      Decoration.ORBIT,
      false,
      null,
      Density.DEFAULT,
      true,
      KeywordCase.UPPER,
      true,
      Duration.ofSeconds(10),
      false,
      true,
      CommitMode.AUTO,
      OpenInConsole.REUSE,
      null,
      MomentTime.LOCAL,
      CopyNull.EMPTY,
      DocumentView.GRID,
      true,
      5,
      false,
      null,
      false,
      false,
      TypeScript.Options.DEFAULT,
      1_000,
      Format.Delimited.CSV,
      DEFAULT_BATCH_SIZE,
      Dump.Options.DEFAULT);

  /** Which theme the windows wear: the operating system's, light or dark. */
  public enum Look {
    SYSTEM,
    LIGHT,
    DARK
  }

  /** A pair of color schemes for light and dark mode. */
  public enum Preset {
    GRAPHITE,
    COBALT,
    MIDNIGHT_GOLD,
    IRIS,
    COPPER,
    CHERRY
  }

  /** The window frame and title bar decoration, independent of the color preset. */
  public enum Decoration {
    PLAIN,
    WAVE,
    ORBIT
  }

  /** How tightly rows sit in trees and grids. */
  public enum Density {
    COMPACT,
    DEFAULT,
    COMFORTABLE
  }

  /** How SQL keywords are written when a completion inserts one. */
  public enum KeywordCase {
    UPPER,
    LOWER
  }

  /** Whether a new SQL console commits each statement by itself or waits for Commit. */
  public enum CommitMode {
    AUTO,
    MANUAL
  }

  /** Whether Open in console reuses an open console on the table's database or opens a new one. */
  public enum OpenInConsole {
    REUSE,
    NEW
  }

  /**
   * Whether moments, timestamps with a time zone, show and copy in the time zone or as the server
   * gave them, with the offset it wrote.
   */
  public enum MomentTime {
    LOCAL,
    DATABASE
  }

  /** What copying a NULL cell puts on the clipboard. */
  public enum CopyNull {
    EMPTY,
    NULL,
    BACKSLASH_N
  }

  /** Which view a MongoDB collection or console result opens in first. */
  public enum DocumentView {
    GRID,
    JSON,
    TREE
  }

  public Settings {
    Objects.requireNonNull(look, "look");
    Objects.requireNonNull(preset, "preset");
    Objects.requireNonNull(decoration, "decoration");
    Objects.requireNonNull(density, "density");
    Objects.requireNonNull(keywordCase, "keywordCase");
    Objects.requireNonNull(connectTimeout, "connectTimeout");
    Objects.requireNonNull(commitMode, "commitMode");
    Objects.requireNonNull(openInConsole, "openInConsole");
    Objects.requireNonNull(momentTime, "momentTime");
    Objects.requireNonNull(copyNull, "copyNull");
    Objects.requireNonNull(documentView, "documentView");
    Objects.requireNonNull(typeScript, "typeScript");
    Objects.requireNonNull(delimited, "delimited");
    Objects.requireNonNull(sqlExport, "sqlExport");
    validateBounds(
        connectTimeout, monitorInterval, mcpPort, documentSample, delimited, batchSize, sqlExport);
  }

  private static void validateBounds(
      Duration connectTimeout,
      int monitorInterval,
      Integer mcpPort,
      int documentSample,
      Format.Delimited delimited,
      int batchSize,
      Dump.Options sqlExport) {
    if (!validConnectTimeout(connectTimeout)) {
      throw new IllegalArgumentException("connectTimeout must be whole seconds from "
          + MIN_CONNECT_TIMEOUT_SECONDS
          + " to "
          + MAX_CONNECT_TIMEOUT_SECONDS);
    }
    if (!validMonitorInterval(monitorInterval)) {
      throw new IllegalArgumentException("monitorInterval must be one of " + MONITOR_INTERVALS);
    }
    if (mcpPort != null && !validMcpPort(mcpPort)) {
      throw new IllegalArgumentException(
          "mcpPort must be from " + MIN_MCP_PORT + " to " + MAX_MCP_PORT);
    }
    if (!validDocumentSample(documentSample)) {
      throw new IllegalArgumentException("documentSample must be one of " + DOCUMENT_SAMPLES);
    }
    if (!CSV_DELIMITERS.contains(delimited.delimiter())
        || !CSV_QUOTES.contains(delimited.quote())) {
      throw new IllegalArgumentException("delimited delimiter or quote is not supported");
    }
    if (!validBatchSize(batchSize) || !validBatchSize(sqlExport.rowsPerInsert())) {
      throw new IllegalArgumentException(
          "batchSize and rowsPerInsert must be from " + MIN_BATCH_SIZE + " to " + MAX_BATCH_SIZE);
    }
  }

  static boolean validConnectTimeout(Duration timeout) {
    return timeout.getNano() == 0
        && timeout.getSeconds() >= MIN_CONNECT_TIMEOUT_SECONDS
        && timeout.getSeconds() <= MAX_CONNECT_TIMEOUT_SECONDS;
  }

  static boolean validMonitorInterval(int seconds) {
    return MONITOR_INTERVALS.contains(seconds);
  }

  public static boolean validMcpPort(int port) {
    return port >= MIN_MCP_PORT && port <= MAX_MCP_PORT;
  }

  public static boolean validDocumentSample(int sample) {
    return DOCUMENT_SAMPLES.contains(sample);
  }

  public static boolean validBatchSize(int rows) {
    return rows >= MIN_BATCH_SIZE && rows <= MAX_BATCH_SIZE;
  }

  public Settings withLook(Look look) {
    return withAppearance(look, preset, decoration, orbitBehindTabs, accent, density);
  }

  public Settings withPreset(Preset preset) {
    return withAppearance(look, preset, decoration, orbitBehindTabs, accent, density);
  }

  public Settings withDecoration(Decoration decoration) {
    return withAppearance(look, preset, decoration, orbitBehindTabs, accent, density);
  }

  public Settings withOrbitBehindTabs(boolean orbitBehindTabs) {
    return withAppearance(look, preset, decoration, orbitBehindTabs, accent, density);
  }

  public Settings withAccent(Color accent) {
    return withAppearance(look, preset, decoration, orbitBehindTabs, accent, density);
  }

  public Settings withDensity(Density density) {
    return withAppearance(look, preset, decoration, orbitBehindTabs, accent, density);
  }

  private Settings withAppearance(
      Look look,
      Preset preset,
      Decoration decoration,
      boolean orbitBehindTabs,
      Color accent,
      Density density) {
    return new Settings(
        look,
        preset,
        decoration,
        orbitBehindTabs,
        accent,
        density,
        highlightOccurrences,
        keywordCase,
        checkForUpdates,
        connectTimeout,
        newConnectionsReadOnly,
        savePasswordsInKeyring,
        commitMode,
        openInConsole,
        timeZone,
        momentTime,
        copyNull,
        documentView,
        keepHistory,
        monitorInterval,
        mcpServer,
        mcpPort,
        mcpAllInterfaces,
        claudeGlobal,
        typeScript,
        documentSample,
        delimited,
        batchSize,
        sqlExport);
  }

  public Settings withHighlightOccurrences(boolean highlightOccurrences) {
    return new Settings(
        look,
        preset,
        decoration,
        orbitBehindTabs,
        accent,
        density,
        highlightOccurrences,
        keywordCase,
        checkForUpdates,
        connectTimeout,
        newConnectionsReadOnly,
        savePasswordsInKeyring,
        commitMode,
        openInConsole,
        timeZone,
        momentTime,
        copyNull,
        documentView,
        keepHistory,
        monitorInterval,
        mcpServer,
        mcpPort,
        mcpAllInterfaces,
        claudeGlobal,
        typeScript,
        documentSample,
        delimited,
        batchSize,
        sqlExport);
  }

  public Settings withKeywordCase(KeywordCase keywordCase) {
    return new Settings(
        look,
        preset,
        decoration,
        orbitBehindTabs,
        accent,
        density,
        highlightOccurrences,
        keywordCase,
        checkForUpdates,
        connectTimeout,
        newConnectionsReadOnly,
        savePasswordsInKeyring,
        commitMode,
        openInConsole,
        timeZone,
        momentTime,
        copyNull,
        documentView,
        keepHistory,
        monitorInterval,
        mcpServer,
        mcpPort,
        mcpAllInterfaces,
        claudeGlobal,
        typeScript,
        documentSample,
        delimited,
        batchSize,
        sqlExport);
  }

  public Settings withCheckForUpdates(boolean checkForUpdates) {
    return new Settings(
        look,
        preset,
        decoration,
        orbitBehindTabs,
        accent,
        density,
        highlightOccurrences,
        keywordCase,
        checkForUpdates,
        connectTimeout,
        newConnectionsReadOnly,
        savePasswordsInKeyring,
        commitMode,
        openInConsole,
        timeZone,
        momentTime,
        copyNull,
        documentView,
        keepHistory,
        monitorInterval,
        mcpServer,
        mcpPort,
        mcpAllInterfaces,
        claudeGlobal,
        typeScript,
        documentSample,
        delimited,
        batchSize,
        sqlExport);
  }

  public Settings withConnectTimeout(Duration connectTimeout) {
    return new Settings(
        look,
        preset,
        decoration,
        orbitBehindTabs,
        accent,
        density,
        highlightOccurrences,
        keywordCase,
        checkForUpdates,
        connectTimeout,
        newConnectionsReadOnly,
        savePasswordsInKeyring,
        commitMode,
        openInConsole,
        timeZone,
        momentTime,
        copyNull,
        documentView,
        keepHistory,
        monitorInterval,
        mcpServer,
        mcpPort,
        mcpAllInterfaces,
        claudeGlobal,
        typeScript,
        documentSample,
        delimited,
        batchSize,
        sqlExport);
  }

  public Settings withNewConnectionsReadOnly(boolean newConnectionsReadOnly) {
    return new Settings(
        look,
        preset,
        decoration,
        orbitBehindTabs,
        accent,
        density,
        highlightOccurrences,
        keywordCase,
        checkForUpdates,
        connectTimeout,
        newConnectionsReadOnly,
        savePasswordsInKeyring,
        commitMode,
        openInConsole,
        timeZone,
        momentTime,
        copyNull,
        documentView,
        keepHistory,
        monitorInterval,
        mcpServer,
        mcpPort,
        mcpAllInterfaces,
        claudeGlobal,
        typeScript,
        documentSample,
        delimited,
        batchSize,
        sqlExport);
  }

  public Settings withSavePasswordsInKeyring(boolean savePasswordsInKeyring) {
    return new Settings(
        look,
        preset,
        decoration,
        orbitBehindTabs,
        accent,
        density,
        highlightOccurrences,
        keywordCase,
        checkForUpdates,
        connectTimeout,
        newConnectionsReadOnly,
        savePasswordsInKeyring,
        commitMode,
        openInConsole,
        timeZone,
        momentTime,
        copyNull,
        documentView,
        keepHistory,
        monitorInterval,
        mcpServer,
        mcpPort,
        mcpAllInterfaces,
        claudeGlobal,
        typeScript,
        documentSample,
        delimited,
        batchSize,
        sqlExport);
  }

  public Settings withCommitMode(CommitMode commitMode) {
    return new Settings(
        look,
        preset,
        decoration,
        orbitBehindTabs,
        accent,
        density,
        highlightOccurrences,
        keywordCase,
        checkForUpdates,
        connectTimeout,
        newConnectionsReadOnly,
        savePasswordsInKeyring,
        commitMode,
        openInConsole,
        timeZone,
        momentTime,
        copyNull,
        documentView,
        keepHistory,
        monitorInterval,
        mcpServer,
        mcpPort,
        mcpAllInterfaces,
        claudeGlobal,
        typeScript,
        documentSample,
        delimited,
        batchSize,
        sqlExport);
  }

  public Settings withOpenInConsole(OpenInConsole openInConsole) {
    return new Settings(
        look,
        preset,
        decoration,
        orbitBehindTabs,
        accent,
        density,
        highlightOccurrences,
        keywordCase,
        checkForUpdates,
        connectTimeout,
        newConnectionsReadOnly,
        savePasswordsInKeyring,
        commitMode,
        openInConsole,
        timeZone,
        momentTime,
        copyNull,
        documentView,
        keepHistory,
        monitorInterval,
        mcpServer,
        mcpPort,
        mcpAllInterfaces,
        claudeGlobal,
        typeScript,
        documentSample,
        delimited,
        batchSize,
        sqlExport);
  }

  public Settings withTimeZone(ZoneId timeZone) {
    return new Settings(
        look,
        preset,
        decoration,
        orbitBehindTabs,
        accent,
        density,
        highlightOccurrences,
        keywordCase,
        checkForUpdates,
        connectTimeout,
        newConnectionsReadOnly,
        savePasswordsInKeyring,
        commitMode,
        openInConsole,
        timeZone,
        momentTime,
        copyNull,
        documentView,
        keepHistory,
        monitorInterval,
        mcpServer,
        mcpPort,
        mcpAllInterfaces,
        claudeGlobal,
        typeScript,
        documentSample,
        delimited,
        batchSize,
        sqlExport);
  }

  public Settings withMomentTime(MomentTime momentTime) {
    return new Settings(
        look,
        preset,
        decoration,
        orbitBehindTabs,
        accent,
        density,
        highlightOccurrences,
        keywordCase,
        checkForUpdates,
        connectTimeout,
        newConnectionsReadOnly,
        savePasswordsInKeyring,
        commitMode,
        openInConsole,
        timeZone,
        momentTime,
        copyNull,
        documentView,
        keepHistory,
        monitorInterval,
        mcpServer,
        mcpPort,
        mcpAllInterfaces,
        claudeGlobal,
        typeScript,
        documentSample,
        delimited,
        batchSize,
        sqlExport);
  }

  public Settings withCopyNull(CopyNull copyNull) {
    return new Settings(
        look,
        preset,
        decoration,
        orbitBehindTabs,
        accent,
        density,
        highlightOccurrences,
        keywordCase,
        checkForUpdates,
        connectTimeout,
        newConnectionsReadOnly,
        savePasswordsInKeyring,
        commitMode,
        openInConsole,
        timeZone,
        momentTime,
        copyNull,
        documentView,
        keepHistory,
        monitorInterval,
        mcpServer,
        mcpPort,
        mcpAllInterfaces,
        claudeGlobal,
        typeScript,
        documentSample,
        delimited,
        batchSize,
        sqlExport);
  }

  public Settings withDocumentView(DocumentView documentView) {
    return new Settings(
        look,
        preset,
        decoration,
        orbitBehindTabs,
        accent,
        density,
        highlightOccurrences,
        keywordCase,
        checkForUpdates,
        connectTimeout,
        newConnectionsReadOnly,
        savePasswordsInKeyring,
        commitMode,
        openInConsole,
        timeZone,
        momentTime,
        copyNull,
        documentView,
        keepHistory,
        monitorInterval,
        mcpServer,
        mcpPort,
        mcpAllInterfaces,
        claudeGlobal,
        typeScript,
        documentSample,
        delimited,
        batchSize,
        sqlExport);
  }

  public Settings withKeepHistory(boolean keepHistory) {
    return new Settings(
        look,
        preset,
        decoration,
        orbitBehindTabs,
        accent,
        density,
        highlightOccurrences,
        keywordCase,
        checkForUpdates,
        connectTimeout,
        newConnectionsReadOnly,
        savePasswordsInKeyring,
        commitMode,
        openInConsole,
        timeZone,
        momentTime,
        copyNull,
        documentView,
        keepHistory,
        monitorInterval,
        mcpServer,
        mcpPort,
        mcpAllInterfaces,
        claudeGlobal,
        typeScript,
        documentSample,
        delimited,
        batchSize,
        sqlExport);
  }

  public Settings withMonitorInterval(int monitorInterval) {
    return new Settings(
        look,
        preset,
        decoration,
        orbitBehindTabs,
        accent,
        density,
        highlightOccurrences,
        keywordCase,
        checkForUpdates,
        connectTimeout,
        newConnectionsReadOnly,
        savePasswordsInKeyring,
        commitMode,
        openInConsole,
        timeZone,
        momentTime,
        copyNull,
        documentView,
        keepHistory,
        monitorInterval,
        mcpServer,
        mcpPort,
        mcpAllInterfaces,
        claudeGlobal,
        typeScript,
        documentSample,
        delimited,
        batchSize,
        sqlExport);
  }

  public Settings withMcpServer(boolean mcpServer) {
    return new Settings(
        look,
        preset,
        decoration,
        orbitBehindTabs,
        accent,
        density,
        highlightOccurrences,
        keywordCase,
        checkForUpdates,
        connectTimeout,
        newConnectionsReadOnly,
        savePasswordsInKeyring,
        commitMode,
        openInConsole,
        timeZone,
        momentTime,
        copyNull,
        documentView,
        keepHistory,
        monitorInterval,
        mcpServer,
        mcpPort,
        mcpAllInterfaces,
        claudeGlobal,
        typeScript,
        documentSample,
        delimited,
        batchSize,
        sqlExport);
  }

  public Settings withMcpPort(Integer mcpPort) {
    return new Settings(
        look,
        preset,
        decoration,
        orbitBehindTabs,
        accent,
        density,
        highlightOccurrences,
        keywordCase,
        checkForUpdates,
        connectTimeout,
        newConnectionsReadOnly,
        savePasswordsInKeyring,
        commitMode,
        openInConsole,
        timeZone,
        momentTime,
        copyNull,
        documentView,
        keepHistory,
        monitorInterval,
        mcpServer,
        mcpPort,
        mcpAllInterfaces,
        claudeGlobal,
        typeScript,
        documentSample,
        delimited,
        batchSize,
        sqlExport);
  }

  public Settings withMcpAllInterfaces(boolean mcpAllInterfaces) {
    return new Settings(
        look,
        preset,
        decoration,
        orbitBehindTabs,
        accent,
        density,
        highlightOccurrences,
        keywordCase,
        checkForUpdates,
        connectTimeout,
        newConnectionsReadOnly,
        savePasswordsInKeyring,
        commitMode,
        openInConsole,
        timeZone,
        momentTime,
        copyNull,
        documentView,
        keepHistory,
        monitorInterval,
        mcpServer,
        mcpPort,
        mcpAllInterfaces,
        claudeGlobal,
        typeScript,
        documentSample,
        delimited,
        batchSize,
        sqlExport);
  }

  public Settings withClaudeGlobal(boolean claudeGlobal) {
    return new Settings(
        look,
        preset,
        decoration,
        orbitBehindTabs,
        accent,
        density,
        highlightOccurrences,
        keywordCase,
        checkForUpdates,
        connectTimeout,
        newConnectionsReadOnly,
        savePasswordsInKeyring,
        commitMode,
        openInConsole,
        timeZone,
        momentTime,
        copyNull,
        documentView,
        keepHistory,
        monitorInterval,
        mcpServer,
        mcpPort,
        mcpAllInterfaces,
        claudeGlobal,
        typeScript,
        documentSample,
        delimited,
        batchSize,
        sqlExport);
  }

  public Settings withTypeScript(TypeScript.Options typeScript) {
    return new Settings(
        look,
        preset,
        decoration,
        orbitBehindTabs,
        accent,
        density,
        highlightOccurrences,
        keywordCase,
        checkForUpdates,
        connectTimeout,
        newConnectionsReadOnly,
        savePasswordsInKeyring,
        commitMode,
        openInConsole,
        timeZone,
        momentTime,
        copyNull,
        documentView,
        keepHistory,
        monitorInterval,
        mcpServer,
        mcpPort,
        mcpAllInterfaces,
        claudeGlobal,
        typeScript,
        documentSample,
        delimited,
        batchSize,
        sqlExport);
  }

  public Settings withDocumentSample(int documentSample) {
    return new Settings(
        look,
        preset,
        decoration,
        orbitBehindTabs,
        accent,
        density,
        highlightOccurrences,
        keywordCase,
        checkForUpdates,
        connectTimeout,
        newConnectionsReadOnly,
        savePasswordsInKeyring,
        commitMode,
        openInConsole,
        timeZone,
        momentTime,
        copyNull,
        documentView,
        keepHistory,
        monitorInterval,
        mcpServer,
        mcpPort,
        mcpAllInterfaces,
        claudeGlobal,
        typeScript,
        documentSample,
        delimited,
        batchSize,
        sqlExport);
  }

  public Settings withDelimited(Format.Delimited delimited) {
    return new Settings(
        look,
        preset,
        decoration,
        orbitBehindTabs,
        accent,
        density,
        highlightOccurrences,
        keywordCase,
        checkForUpdates,
        connectTimeout,
        newConnectionsReadOnly,
        savePasswordsInKeyring,
        commitMode,
        openInConsole,
        timeZone,
        momentTime,
        copyNull,
        documentView,
        keepHistory,
        monitorInterval,
        mcpServer,
        mcpPort,
        mcpAllInterfaces,
        claudeGlobal,
        typeScript,
        documentSample,
        delimited,
        batchSize,
        sqlExport);
  }

  public Settings withBatchSize(int batchSize) {
    return new Settings(
        look,
        preset,
        decoration,
        orbitBehindTabs,
        accent,
        density,
        highlightOccurrences,
        keywordCase,
        checkForUpdates,
        connectTimeout,
        newConnectionsReadOnly,
        savePasswordsInKeyring,
        commitMode,
        openInConsole,
        timeZone,
        momentTime,
        copyNull,
        documentView,
        keepHistory,
        monitorInterval,
        mcpServer,
        mcpPort,
        mcpAllInterfaces,
        claudeGlobal,
        typeScript,
        documentSample,
        delimited,
        batchSize,
        sqlExport);
  }

  public Settings withSqlExport(Dump.Options sqlExport) {
    return new Settings(
        look,
        preset,
        decoration,
        orbitBehindTabs,
        accent,
        density,
        highlightOccurrences,
        keywordCase,
        checkForUpdates,
        connectTimeout,
        newConnectionsReadOnly,
        savePasswordsInKeyring,
        commitMode,
        openInConsole,
        timeZone,
        momentTime,
        copyNull,
        documentView,
        keepHistory,
        monitorInterval,
        mcpServer,
        mcpPort,
        mcpAllInterfaces,
        claudeGlobal,
        typeScript,
        documentSample,
        delimited,
        batchSize,
        sqlExport);
  }
}
