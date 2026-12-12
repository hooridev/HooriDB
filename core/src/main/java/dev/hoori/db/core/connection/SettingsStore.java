package dev.hoori.db.core.connection;

import dev.hoori.db.core.dump.Dump;
import dev.hoori.db.core.file.Encoding;
import dev.hoori.db.core.file.Format;
import dev.hoori.db.core.file.LineEnd;
import dev.hoori.db.core.types.TypeScript;
import java.io.IOException;
import java.nio.file.Path;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The user's settings, kept in {@value #FILE} in a folder, beside the workspace. Every call blocks
 * on the disk, so none of them belongs on the app's thread.
 *
 * <p>The file is a JSON object in UTF-8 with a {@code version} and only the keys whose values
 * differ from {@link Settings#DEFAULT}. Unknown keys are ignored; a key whose value is of the wrong
 * type, unknown or out of range falls back to its default and is reported by its name alone.
 */
public final class SettingsStore {

  public static final String FILE = "settings.json";

  /** Where {@link #save} keeps a copy of a file that {@link #load} could not understand. */
  public static final String UNREADABLE = JsonFile.setAside(FILE);

  private static final int VERSION = 1;

  /** A larger file is refused unread, and a save of more refused. */
  static final long MAX_SIZE = 1L << 20;

  // The names of the file's fields, spelled out so that renaming a component cannot change it.
  private static final String THEME = "theme";
  private static final String PRESET = "colorPreset";
  private static final String DECORATION = "windowDecoration";
  private static final String ORBIT_BEHIND_TABS = "orbitBehindTabs";
  private static final String ACCENT = "accent";
  private static final String DENSITY = "density";
  private static final String HIGHLIGHT_OCCURRENCES = "highlightOccurrences";
  private static final String KEYWORD_CASE = "keywordCase";
  private static final String CHECK_FOR_UPDATES = "checkForUpdates";
  private static final String CONNECT_TIMEOUT_SECONDS = "connectTimeoutSeconds";
  private static final String NEW_CONNECTIONS_READ_ONLY = "newConnectionsReadOnly";
  private static final String SAVE_PASSWORDS_IN_KEYRING = "savePasswordsInKeyring";
  private static final String COMMIT_MODE = "commitMode";
  private static final String OPEN_IN_CONSOLE = "openInConsole";
  private static final String TIME_ZONE = "timeZone";
  private static final String MOMENT_TIME = "momentTime";
  private static final String COPY_NULL = "copyNull";
  private static final String DOCUMENT_VIEW = "documentView";
  private static final String KEEP_HISTORY = "keepHistory";
  private static final String MONITOR_INTERVAL_SECONDS = "monitorIntervalSeconds";
  private static final String MCP_SERVER = "mcpServer";
  private static final String MCP_PORT = "mcpPort";
  private static final String MCP_ALL_INTERFACES = "mcpAllInterfaces";
  private static final String CLAUDE_GLOBAL = "claudeGlobal";
  private static final String TS_FORM = "typeScriptForm";
  private static final String TS_EXPORT = "typeScriptExport";
  private static final String TS_NULLABLE = "typeScriptNullable";
  private static final String TS_BIG_INTEGERS = "typeScriptBigIntegers";
  private static final String TS_DECIMALS = "typeScriptDecimals";
  private static final String TS_MOMENTS = "typeScriptMoments";
  private static final String TS_OBJECT_IDS = "typeScriptObjectIds";
  private static final String DOCUMENT_SAMPLE = "documentSample";
  private static final String CSV_DELIMITER = "csvDelimiter";
  private static final String CSV_QUOTE = "csvQuote";
  private static final String CSV_QUOTING = "csvQuoting";
  private static final String CSV_HEADER = "csvHeader";
  private static final String CSV_NULL_TEXT = "csvNullText";
  private static final String CSV_ENCODING = "csvEncoding";
  private static final String CSV_LINE_END = "csvLineEnd";
  private static final String BATCH_SIZE = "batchSize";
  private static final String SQL_EXPORT_DROP = "sqlExportDrop";
  private static final String SQL_EXPORT_CREATE = "sqlExportCreate";
  private static final String SQL_EXPORT_ROWS_PER_INSERT = "sqlExportRowsPerInsert";
  private static final String SQL_EXPORT_TRANSACTION = "sqlExportTransaction";
  private static final String SQL_EXPORT_NO_FK_CHECKS = "sqlExportNoForeignKeyChecks";
  private static final String SQL_EXPORT_KEYS_AFTER_DATA = "sqlExportKeysAfterData";

  private static final String STRING_LABEL = "string";
  private static final String NUMBER_LABEL = "number";

  private final JsonFile json;

  public SettingsStore(Path folder) {
    this.json = new JsonFile(folder, FILE, "settings", MAX_SIZE);
  }

  /**
   * What {@link #load} read: the settings, and the JSON names of any keys whose values could not be
   * understood and fell back to their defaults.
   */
  public record Loaded(Settings settings, List<String> fellBack) {
    public Loaded {
      Objects.requireNonNull(settings);
      fellBack = List.copyOf(fellBack);
    }
  }

  /**
   * The settings as they were saved, or {@link Settings#DEFAULT} when there is no file. A file that
   * cannot be understood as a whole is left as it is.
   *
   * @throws WorkspaceStore.UnreadableException if the file was read but not understood
   * @throws IOException if it could not be read, with a message as {@link WorkspaceStore#load}
   *     gives
   */
  public Loaded load() throws IOException {
    return json.load(this::parse).orElseGet(() -> new Loaded(Settings.DEFAULT, List.of()));
  }

  private Loaded parse(byte[] bytes) throws WorkspaceStore.UnreadableException {
    var root = json.root(bytes, VERSION);
    var fellBack = new ArrayList<String>();
    var d = Settings.DEFAULT;
    var settings = new Settings(
        choice(root, THEME, Settings.Look.values(), SettingsStore::stored, d.look(), fellBack),
        choice(root, PRESET, Settings.Preset.values(), SettingsStore::stored, d.preset(), fellBack),
        choice(
            root,
            DECORATION,
            Settings.Decoration.values(),
            SettingsStore::stored,
            d.decoration(),
            fellBack),
        bool(root, ORBIT_BEHIND_TABS, d.orbitBehindTabs(), fellBack),
        choice(root, ACCENT, Color.values(), WorkspaceStore::stored, d.accent(), fellBack),
        choice(
            root, DENSITY, Settings.Density.values(), SettingsStore::stored, d.density(), fellBack),
        bool(root, HIGHLIGHT_OCCURRENCES, d.highlightOccurrences(), fellBack),
        choice(
            root,
            KEYWORD_CASE,
            Settings.KeywordCase.values(),
            SettingsStore::stored,
            d.keywordCase(),
            fellBack),
        bool(root, CHECK_FOR_UPDATES, d.checkForUpdates(), fellBack),
        connectTimeout(root, fellBack),
        bool(root, NEW_CONNECTIONS_READ_ONLY, d.newConnectionsReadOnly(), fellBack),
        bool(root, SAVE_PASSWORDS_IN_KEYRING, d.savePasswordsInKeyring(), fellBack),
        choice(
            root,
            COMMIT_MODE,
            Settings.CommitMode.values(),
            SettingsStore::stored,
            d.commitMode(),
            fellBack),
        choice(
            root,
            OPEN_IN_CONSOLE,
            Settings.OpenInConsole.values(),
            SettingsStore::stored,
            d.openInConsole(),
            fellBack),
        timeZone(root, fellBack),
        choice(
            root,
            MOMENT_TIME,
            Settings.MomentTime.values(),
            SettingsStore::stored,
            d.momentTime(),
            fellBack),
        choice(
            root,
            COPY_NULL,
            Settings.CopyNull.values(),
            SettingsStore::stored,
            d.copyNull(),
            fellBack),
        choice(
            root,
            DOCUMENT_VIEW,
            Settings.DocumentView.values(),
            SettingsStore::stored,
            d.documentView(),
            fellBack),
        bool(root, KEEP_HISTORY, d.keepHistory(), fellBack),
        monitorInterval(root, fellBack),
        bool(root, MCP_SERVER, d.mcpServer(), fellBack),
        mcpPort(root, fellBack),
        bool(root, MCP_ALL_INTERFACES, d.mcpAllInterfaces(), fellBack),
        bool(root, CLAUDE_GLOBAL, d.claudeGlobal(), fellBack),
        readTypeScript(root, fellBack),
        documentSample(root, fellBack),
        readDelimited(root, fellBack),
        batchSize(root, BATCH_SIZE, d.batchSize(), fellBack),
        readSqlExport(root, fellBack));
    return new Loaded(settings, fellBack);
  }

  private static TypeScript.Options readTypeScript(JsonNode root, List<String> fellBack) {
    var d = TypeScript.Options.DEFAULT;
    return new TypeScript.Options(
        choice(root, TS_FORM, TypeScript.Form.values(), SettingsStore::stored, d.form(), fellBack),
        bool(root, TS_EXPORT, d.export(), fellBack),
        choice(
            root,
            TS_NULLABLE,
            TypeScript.Nullable.values(),
            SettingsStore::stored,
            d.nullable(),
            fellBack),
        choice(
            root,
            TS_BIG_INTEGERS,
            TypeScript.BigIntegers.values(),
            SettingsStore::stored,
            d.bigIntegers(),
            fellBack),
        choice(
            root,
            TS_DECIMALS,
            TypeScript.Decimals.values(),
            SettingsStore::stored,
            d.decimals(),
            fellBack),
        choice(
            root,
            TS_MOMENTS,
            TypeScript.Moments.values(),
            SettingsStore::stored,
            d.moments(),
            fellBack),
        choice(
            root,
            TS_OBJECT_IDS,
            TypeScript.ObjectIds.values(),
            SettingsStore::stored,
            d.objectIds(),
            fellBack));
  }

  private static Format.Delimited readDelimited(JsonNode root, List<String> fellBack) {
    var d = Format.Delimited.CSV;
    char delimiter =
        singleChar(root, CSV_DELIMITER, Settings.CSV_DELIMITERS, d.delimiter(), fellBack);
    char quote = singleChar(root, CSV_QUOTE, Settings.CSV_QUOTES, d.quote(), fellBack);
    var quoting = choice(
        root, CSV_QUOTING, Format.Quoting.values(), SettingsStore::stored, d.quoting(), fellBack);
    boolean header = bool(root, CSV_HEADER, d.header(), fellBack);
    String nullText = csvNullText(root, delimiter, quote, fellBack);
    var encoding = choice(
        root, CSV_ENCODING, Encoding.values(), SettingsStore::stored, d.encoding(), fellBack);
    var lineEnd =
        choice(root, CSV_LINE_END, LineEnd.values(), SettingsStore::stored, d.lineEnd(), fellBack);
    return new Format.Delimited(delimiter, quote, quoting, header, nullText, encoding, lineEnd);
  }

  private static Dump.Options readSqlExport(JsonNode root, List<String> fellBack) {
    var d = Dump.Options.DEFAULT;
    return new Dump.Options(
        bool(root, SQL_EXPORT_DROP, d.drop(), fellBack),
        bool(root, SQL_EXPORT_CREATE, d.create(), fellBack),
        batchSize(root, SQL_EXPORT_ROWS_PER_INSERT, d.rowsPerInsert(), fellBack),
        bool(root, SQL_EXPORT_TRANSACTION, d.transaction(), fellBack),
        bool(root, SQL_EXPORT_NO_FK_CHECKS, d.noForeignKeyChecks(), fellBack),
        bool(root, SQL_EXPORT_KEYS_AFTER_DATA, d.keysAfterData(), fellBack));
  }

  private static <E extends Enum<E>> E choice(
      JsonNode root,
      String field,
      E[] values,
      Function<E, String> stored,
      E fallback,
      List<String> fellBack) {
    var node = root.get(field);
    if (node == null) {
      return fallback;
    }
    if (node.isString()) {
      var text = node.stringValue();
      for (var constant : values) {
        if (stored.apply(constant).equals(text)) {
          return constant;
        }
      }
    }
    fellBack.add(field);
    return fallback;
  }

  private static boolean bool(
      JsonNode root, String field, boolean fallback, List<String> fellBack) {
    var node = root.get(field);
    if (node == null) {
      return fallback;
    }
    if (node.isBoolean()) {
      return node.booleanValue();
    }
    fellBack.add(field);
    return fallback;
  }

  private static char singleChar(
      JsonNode root, String field, List<Character> allowed, char fallback, List<String> fellBack) {
    var node = root.get(field);
    if (node == null) {
      return fallback;
    }
    if (node.isString() && node.stringValue().length() == 1) {
      char c = node.stringValue().charAt(0);
      if (allowed.contains(c)) {
        return c;
      }
    }
    fellBack.add(field);
    return fallback;
  }

  private static String csvNullText(
      JsonNode root, char delimiter, char quote, List<String> fellBack) {
    var node = root.get(CSV_NULL_TEXT);
    if (node == null) {
      return Format.Delimited.CSV.nullText();
    }
    if (node.isString()) {
      var text = node.stringValue();
      if (text.indexOf(delimiter) < 0
          && text.indexOf(quote) < 0
          && text.indexOf('\r') < 0
          && text.indexOf('\n') < 0) {
        return text;
      }
    }
    fellBack.add(CSV_NULL_TEXT);
    return Format.Delimited.CSV.nullText();
  }

  private static Duration connectTimeout(JsonNode root, List<String> fellBack) {
    var node = root.get(CONNECT_TIMEOUT_SECONDS);
    if (node == null) {
      return Settings.DEFAULT.connectTimeout();
    }
    if (node.isInt()) {
      var timeout = Duration.ofSeconds(node.intValue());
      if (Settings.validConnectTimeout(timeout)) {
        return timeout;
      }
    }
    fellBack.add(CONNECT_TIMEOUT_SECONDS);
    return Settings.DEFAULT.connectTimeout();
  }

  private static ZoneId timeZone(JsonNode root, List<String> fellBack) {
    var node = root.get(TIME_ZONE);
    if (node == null) {
      return Settings.DEFAULT.timeZone();
    }
    if (node.isString()) {
      try {
        return ZoneId.of(node.stringValue());
      } catch (DateTimeException _) {
        // Reported below by key name alone.
      }
    }
    fellBack.add(TIME_ZONE);
    return Settings.DEFAULT.timeZone();
  }

  private static int monitorInterval(JsonNode root, List<String> fellBack) {
    var node = root.get(MONITOR_INTERVAL_SECONDS);
    if (node == null) {
      return Settings.DEFAULT.monitorInterval();
    }
    if (node.isInt() && Settings.validMonitorInterval(node.intValue())) {
      return node.intValue();
    }
    fellBack.add(MONITOR_INTERVAL_SECONDS);
    return Settings.DEFAULT.monitorInterval();
  }

  private static Integer mcpPort(JsonNode root, List<String> fellBack) {
    var node = root.get(MCP_PORT);
    if (node == null) {
      return Settings.DEFAULT.mcpPort();
    }
    if (node.isInt() && Settings.validMcpPort(node.intValue())) {
      return node.intValue();
    }
    fellBack.add(MCP_PORT);
    return Settings.DEFAULT.mcpPort();
  }

  private static int documentSample(JsonNode root, List<String> fellBack) {
    var node = root.get(DOCUMENT_SAMPLE);
    if (node == null) {
      return Settings.DEFAULT.documentSample();
    }
    if (node.isInt() && Settings.validDocumentSample(node.intValue())) {
      return node.intValue();
    }
    fellBack.add(DOCUMENT_SAMPLE);
    return Settings.DEFAULT.documentSample();
  }

  private static int batchSize(JsonNode root, String field, int fallback, List<String> fellBack) {
    var node = root.get(field);
    if (node == null) {
      return fallback;
    }
    if (node.isInt() && Settings.validBatchSize(node.intValue())) {
      return node.intValue();
    }
    fellBack.add(field);
    return fallback;
  }

  /**
   * Replaces the file with the settings that differ from {@link Settings#DEFAULT}, as {@link
   * WorkspaceStore#save} replaces its own.
   *
   * @throws IOException if it could not be written
   */
  public void save(Settings settings) throws IOException {
    Objects.requireNonNull(settings);
    var root = JsonFile.newRoot(VERSION);
    putGeneralAndAppearance(root, settings);
    putDatabases(root, settings);
    putHistoryAndAgents(root, settings);
    putTypeScript(root, settings);
    putImportExport(root, settings);
    json.save(JsonFile.bytes(root), this::parse);
  }

  private static void putGeneralAndAppearance(ObjectNode root, Settings settings) {
    var d = Settings.DEFAULT;
    if (settings.look() != d.look()) {
      root.put(THEME, stored(settings.look()));
    }
    if (settings.preset() != d.preset()) {
      root.put(PRESET, stored(settings.preset()));
    }
    if (settings.decoration() != d.decoration()) {
      root.put(DECORATION, stored(settings.decoration()));
    }
    if (settings.orbitBehindTabs() != d.orbitBehindTabs()) {
      root.put(ORBIT_BEHIND_TABS, settings.orbitBehindTabs());
    }
    if (settings.accent() != null) {
      root.put(ACCENT, WorkspaceStore.stored(settings.accent()));
    }
    if (settings.density() != d.density()) {
      root.put(DENSITY, stored(settings.density()));
    }
    if (settings.highlightOccurrences() != d.highlightOccurrences()) {
      root.put(HIGHLIGHT_OCCURRENCES, settings.highlightOccurrences());
    }
    if (settings.keywordCase() != d.keywordCase()) {
      root.put(KEYWORD_CASE, stored(settings.keywordCase()));
    }
    if (settings.checkForUpdates() != d.checkForUpdates()) {
      root.put(CHECK_FOR_UPDATES, settings.checkForUpdates());
    }
  }

  private static void putDatabases(ObjectNode root, Settings settings) {
    var d = Settings.DEFAULT;
    if (!settings.connectTimeout().equals(d.connectTimeout())) {
      root.put(CONNECT_TIMEOUT_SECONDS, (int) settings.connectTimeout().getSeconds());
    }
    if (settings.newConnectionsReadOnly() != d.newConnectionsReadOnly()) {
      root.put(NEW_CONNECTIONS_READ_ONLY, settings.newConnectionsReadOnly());
    }
    if (settings.savePasswordsInKeyring() != d.savePasswordsInKeyring()) {
      root.put(SAVE_PASSWORDS_IN_KEYRING, settings.savePasswordsInKeyring());
    }
    if (settings.commitMode() != d.commitMode()) {
      root.put(COMMIT_MODE, stored(settings.commitMode()));
    }
    if (settings.openInConsole() != d.openInConsole()) {
      root.put(OPEN_IN_CONSOLE, stored(settings.openInConsole()));
    }
    if (settings.timeZone() != null) {
      root.put(TIME_ZONE, settings.timeZone().getId());
    }
    if (settings.momentTime() != d.momentTime()) {
      root.put(MOMENT_TIME, stored(settings.momentTime()));
    }
    if (settings.copyNull() != d.copyNull()) {
      root.put(COPY_NULL, stored(settings.copyNull()));
    }
    if (settings.documentView() != d.documentView()) {
      root.put(DOCUMENT_VIEW, stored(settings.documentView()));
    }
  }

  private static void putHistoryAndAgents(ObjectNode root, Settings settings) {
    var d = Settings.DEFAULT;
    if (settings.keepHistory() != d.keepHistory()) {
      root.put(KEEP_HISTORY, settings.keepHistory());
    }
    if (settings.monitorInterval() != d.monitorInterval()) {
      root.put(MONITOR_INTERVAL_SECONDS, settings.monitorInterval());
    }
    if (settings.mcpServer() != d.mcpServer()) {
      root.put(MCP_SERVER, settings.mcpServer());
    }
    if (settings.mcpPort() != null) {
      root.put(MCP_PORT, settings.mcpPort());
    }
    if (settings.mcpAllInterfaces() != d.mcpAllInterfaces()) {
      root.put(MCP_ALL_INTERFACES, settings.mcpAllInterfaces());
    }
    if (settings.claudeGlobal() != d.claudeGlobal()) {
      root.put(CLAUDE_GLOBAL, settings.claudeGlobal());
    }
  }

  private static void putTypeScript(ObjectNode root, Settings settings) {
    var ts = settings.typeScript();
    var d = TypeScript.Options.DEFAULT;
    if (ts.form() != d.form()) {
      root.put(TS_FORM, stored(ts.form()));
    }
    if (ts.export() != d.export()) {
      root.put(TS_EXPORT, ts.export());
    }
    if (ts.nullable() != d.nullable()) {
      root.put(TS_NULLABLE, stored(ts.nullable()));
    }
    if (ts.bigIntegers() != d.bigIntegers()) {
      root.put(TS_BIG_INTEGERS, stored(ts.bigIntegers()));
    }
    if (ts.decimals() != d.decimals()) {
      root.put(TS_DECIMALS, stored(ts.decimals()));
    }
    if (ts.moments() != d.moments()) {
      root.put(TS_MOMENTS, stored(ts.moments()));
    }
    if (ts.objectIds() != d.objectIds()) {
      root.put(TS_OBJECT_IDS, stored(ts.objectIds()));
    }
    if (settings.documentSample() != Settings.DEFAULT.documentSample()) {
      root.put(DOCUMENT_SAMPLE, settings.documentSample());
    }
  }

  private static void putImportExport(ObjectNode root, Settings settings) {
    var csv = settings.delimited();
    var dc = Format.Delimited.CSV;
    if (csv.delimiter() != dc.delimiter()) {
      root.put(CSV_DELIMITER, String.valueOf(csv.delimiter()));
    }
    if (csv.quote() != dc.quote()) {
      root.put(CSV_QUOTE, String.valueOf(csv.quote()));
    }
    if (csv.quoting() != dc.quoting()) {
      root.put(CSV_QUOTING, stored(csv.quoting()));
    }
    if (csv.header() != dc.header()) {
      root.put(CSV_HEADER, csv.header());
    }
    if (!csv.nullText().equals(dc.nullText())) {
      root.put(CSV_NULL_TEXT, csv.nullText());
    }
    if (csv.encoding() != dc.encoding()) {
      root.put(CSV_ENCODING, stored(csv.encoding()));
    }
    if (csv.lineEnd() != dc.lineEnd()) {
      root.put(CSV_LINE_END, stored(csv.lineEnd()));
    }
    if (settings.batchSize() != Settings.DEFAULT.batchSize()) {
      root.put(BATCH_SIZE, settings.batchSize());
    }
    putSqlExport(root, settings.sqlExport());
  }

  private static void putSqlExport(ObjectNode root, Dump.Options sql) {
    var ds = Dump.Options.DEFAULT;
    if (sql.drop() != ds.drop()) {
      root.put(SQL_EXPORT_DROP, sql.drop());
    }
    if (sql.create() != ds.create()) {
      root.put(SQL_EXPORT_CREATE, sql.create());
    }
    if (sql.rowsPerInsert() != ds.rowsPerInsert()) {
      root.put(SQL_EXPORT_ROWS_PER_INSERT, sql.rowsPerInsert());
    }
    if (sql.transaction() != ds.transaction()) {
      root.put(SQL_EXPORT_TRANSACTION, sql.transaction());
    }
    if (sql.noForeignKeyChecks() != ds.noForeignKeyChecks()) {
      root.put(SQL_EXPORT_NO_FK_CHECKS, sql.noForeignKeyChecks());
    }
    if (sql.keysAfterData() != ds.keysAfterData()) {
      root.put(SQL_EXPORT_KEYS_AFTER_DATA, sql.keysAfterData());
    }
  }

  // The names in the file, spelled out so that renaming a constant cannot change it.
  private static String stored(Settings.Look look) {
    return switch (look) {
      case SYSTEM -> "system";
      case LIGHT -> "light";
      case DARK -> "dark";
    };
  }

  private static String stored(Settings.Preset preset) {
    return switch (preset) {
      case GRAPHITE -> "graphite";
      case COBALT -> "cobalt";
      case MIDNIGHT_GOLD -> "midnightGold";
      case IRIS -> "iris";
      case COPPER -> "copper";
      case CHERRY -> "cherry";
    };
  }

  private static String stored(Settings.Decoration decoration) {
    return switch (decoration) {
      case PLAIN -> "plain";
      case WAVE -> "wave";
      case ORBIT -> "orbit";
    };
  }

  private static String stored(Settings.Density density) {
    return switch (density) {
      case COMPACT -> "compact";
      case DEFAULT -> "default";
      case COMFORTABLE -> "comfortable";
    };
  }

  private static String stored(Settings.KeywordCase keywordCase) {
    return switch (keywordCase) {
      case UPPER -> "upper";
      case LOWER -> "lower";
    };
  }

  private static String stored(Settings.CommitMode commitMode) {
    return switch (commitMode) {
      case AUTO -> "auto";
      case MANUAL -> "manual";
    };
  }

  private static String stored(Settings.OpenInConsole openInConsole) {
    return switch (openInConsole) {
      case REUSE -> "reuse";
      case NEW -> "new";
    };
  }

  private static String stored(Settings.MomentTime momentTime) {
    return switch (momentTime) {
      case LOCAL -> "local";
      case DATABASE -> "database";
    };
  }

  private static String stored(Settings.CopyNull copyNull) {
    return switch (copyNull) {
      case EMPTY -> "empty";
      case NULL -> "null";
      case BACKSLASH_N -> "backslashN";
    };
  }

  private static String stored(Settings.DocumentView documentView) {
    return switch (documentView) {
      case GRID -> "grid";
      case JSON -> "json";
      case TREE -> "tree";
    };
  }

  private static String stored(TypeScript.Form form) {
    return switch (form) {
      case INTERFACE -> "interface";
      case TYPE -> "type";
    };
  }

  private static String stored(TypeScript.Nullable nullable) {
    return switch (nullable) {
      case UNION -> "union";
      case OPTIONAL -> "optional";
    };
  }

  private static String stored(TypeScript.BigIntegers bigIntegers) {
    return switch (bigIntegers) {
      case NUMBER -> NUMBER_LABEL;
      case STRING -> STRING_LABEL;
      case BIGINT -> "bigint";
    };
  }

  private static String stored(TypeScript.Decimals decimals) {
    return switch (decimals) {
      case NUMBER -> NUMBER_LABEL;
      case STRING -> STRING_LABEL;
    };
  }

  private static String stored(TypeScript.Moments moments) {
    return switch (moments) {
      case STRING -> STRING_LABEL;
      case DATE -> "date";
    };
  }

  private static String stored(TypeScript.ObjectIds objectIds) {
    return switch (objectIds) {
      case STRING -> STRING_LABEL;
      case OBJECT_ID -> "objectId";
    };
  }

  private static String stored(Format.Quoting quoting) {
    return switch (quoting) {
      case AS_NEEDED -> "asNeeded";
      case ALL -> "all";
    };
  }

  private static String stored(Encoding encoding) {
    return switch (encoding) {
      case UTF_8 -> "utf8";
      case UTF_8_BOM -> "utf8Bom";
      case UTF_16LE -> "utf16Le";
      case UTF_16BE -> "utf16Be";
      case ISO_8859_1 -> "iso88591";
      case WINDOWS_1252 -> "windows1252";
    };
  }

  private static String stored(LineEnd lineEnd) {
    return switch (lineEnd) {
      case LF -> "lf";
      case CRLF -> "crlf";
    };
  }
}
