package dev.hoori.db.app;

import static com.rethinkj.ui.El.col;
import static com.rethinkj.ui.El.row;
import static com.rethinkj.ui.kit.Button.Variant.GHOST;
import static com.rethinkj.ui.kit.ComboBox.comboBox;
import static com.rethinkj.ui.kit.Label.label;
import static com.rethinkj.ui.kit.NumberField.numberField;
import static com.rethinkj.ui.kit.Segmented.Size.LARGE;
import static com.rethinkj.ui.kit.Segmented.segmented;
import static com.rethinkj.ui.kit.Toggle.toggle;

import com.rethinkj.ui.El;
import com.rethinkj.ui.Style;
import com.rethinkj.ui.kit.Button;
import com.rethinkj.ui.kit.ComboBox;
import com.rethinkj.ui.kit.Format;
import com.rethinkj.ui.kit.Group;
import com.rethinkj.ui.kit.HuePicker;
import com.rethinkj.ui.kit.Label;
import com.rethinkj.ui.kit.Menu;
import com.rethinkj.ui.kit.Select;
import com.rethinkj.ui.kit.Symbol;
import com.rethinkj.ui.kit.TextField;
import com.rethinkj.ui.kit.Theme;
import com.rethinkj.ui.kit.ValueField;
import dev.hoori.db.core.connection.Color;
import dev.hoori.db.core.connection.Settings;
import dev.hoori.db.core.file.Encoding;
import dev.hoori.db.core.file.LineEnd;
import dev.hoori.db.core.update.Channel;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

/**
 * Declarative catalog of every setting row shown in {@link SettingsWindow}, with its search text,
 * read/write/reset handlers and control builders.
 */
final class SettingsRows {

  private static final String CONNECTIONS = "Connections";
  private static final String DATA = "Data";
  private static final String CONSOLE = "console";
  private static final String SERVER = "Server";
  private static final String AGENTS_KEYWORD = "agents";
  private static final String TYPESCRIPT_KEYWORD = "typescript";
  private static final String TYPES_KEYWORD = "types";
  private static final String DECLARATIONS = "Declarations";
  private static final String MONGODB_SECTION = "MongoDB";
  private static final String DELIMITED_SECTION = "Delimited files (CSV / TSV)";
  private static final String BATCHING_SECTION = "Batching";
  private static final String SQL_EXPORT_SECTION = "SQL export";
  private static final String EXPORT_KEYWORD = "export";
  private static final String IMPORT_KEYWORD = "import";
  private static final String CSV_KEYWORD = "csv";
  private static final String SQL_KEYWORD = "sql";
  private static final String NULL_KEYWORD = "null";
  private static final String STRING_KEYWORD = "string";
  private static final String CONNECTION_KEYWORD = "connection";
  private static final String MONGODB_KEYWORD = "mongodb";

  // Sample moment for the time zone preview, formatted as the grid formats moments.
  private static final OffsetDateTime SAMPLE_MOMENT =
      OffsetDateTime.of(2026, 6, 15, 12, 0, 0, 0, ZoneOffset.UTC);
  private static final Format<OffsetDateTime> MOMENT_FORMAT =
      Format.offsetDateTime(0, Format.Offset.SHORT);

  private static final List<ZoneChoice> AVAILABLE_ZONES = buildAvailableZones();

  private SettingsRows() {}

  private static List<ZoneChoice> buildAvailableZones() {
    var ids = ZoneId.getAvailableZoneIds().stream()
        .filter(id -> !id.equals("UTC"))
        .sorted()
        .toList();
    var choices = new ArrayList<ZoneChoice>(ids.size() + 1);
    choices.add(new ZoneChoice(ZoneId.of("UTC"), "UTC"));
    for (String id : ids) {
      choices.add(new ZoneChoice(ZoneId.of(id), id));
    }
    return List.copyOf(choices);
  }

  /** A choice in the time zone combo box: null for the computer's own zone. */
  private record ZoneChoice(ZoneId zone, String label) {}

  /** Ephemeral UI input state owned by one open {@link SettingsWindow}. */
  static final class Inputs {
    final ComboBox.State zoneBox = new ComboBox.State();
    final Menu.State encodingMenu = new Menu.State();
    final ValueField.Draft timeoutDraft = new ValueField.Draft();
    final ValueField.Draft batchDraft = new ValueField.Draft();
    final ValueField.Draft insertRowsDraft = new ValueField.Draft();
    // Out-of-range numbers typed on the way to valid ones; null while the setting's value shows.
    Integer timeoutTyped;
    Integer batchTyped;
    Integer insertRowsTyped;
    // Invalid CSV NULL text typed on the way to a valid one; null while the setting's value shows.
    String csvNullTyped;

    void closeMenus() {
      zoneBox.close();
      encodingMenu.close();
    }

    void clearDrafts() {
      timeoutTyped = null;
      timeoutDraft.clear();
      batchTyped = null;
      batchDraft.clear();
      insertRowsTyped = null;
      insertRowsDraft.clear();
      csvNullTyped = null;
    }
  }

  /** How a row's control is built from its current value and change handler. */
  @FunctionalInterface
  interface Control<T> {
    El build(SettingsWindow window, State s, Row<T> row, T value, Consumer<T> write, El reset);
  }

  /**
   * One setting row as data: where it lives, its title and description, words to find it by, how to
   * read, write and reset it, and whether it is at its default.
   */
  record Row<T>(
      SettingsWindow.Page page,
      String section,
      String title,
      String description,
      List<String> keywords,
      Function<State, T> read,
      BiConsumer<State, T> write,
      Predicate<State> isDefault,
      Consumer<State> reset,
      UnaryOperator<Settings> restore, // the reset as a change of the settings; null for others
      Control<T> control) {

    El view(SettingsWindow window, State s, boolean locked) {
      T value = read.apply(s);
      boolean atDefault = isDefault.test(s);
      Runnable resetAction = locked ? null : () -> window.resetRow(s, this);
      El resetButton = atDefault
          ? null
          : Button.icon(GHOST, Symbol.ARROW_UNDO, "Reset " + title, resetAction).key("reset");
      Consumer<T> writer = locked ? null : next -> write.accept(s, next);
      return control.build(window, s, this, value, writer, resetButton);
    }

    boolean matches(List<String> tokens) {
      if (tokens.isEmpty()) {
        return true;
      }
      String haystack = (page.group + " "
              + page.title + " "
              + section + " "
              + title + " "
              + description + " "
              + String.join(" ", keywords))
          .toLowerCase(Locale.ROOT);
      for (String token : tokens) {
        if (!haystack.contains(token)) {
          return false;
        }
      }
      return true;
    }
  }

  static final List<Row<?>> ALL = buildRows();

  private static List<Row<?>> buildRows() {
    var rows = new ArrayList<Row<?>>(48);
    addGeneralAndAppearance(rows);
    addEditorAndTypeScript(rows);
    addDatabases(rows);
    addImportExport(rows);
    addHistoryAndAgents(rows);
    return List.copyOf(rows);
  }

  private static void addGeneralAndAppearance(List<Row<?>> rows) {
    rows.add(setting(
        SettingsWindow.Page.GENERAL,
        "Updates",
        "Check for updates at start",
        "Look for a newer release each time HooriDB starts",
        List.of("updates", "startup", "release", "check", "github"),
        Settings::checkForUpdates,
        Settings::withCheckForUpdates,
        SettingsRows::toggleRow));
    rows.add(new Row<>(
        SettingsWindow.Page.GENERAL,
        "Updates",
        "Update channel",
        "Stable releases, or nightly builds from main",
        List.of("updates", "channel", "stable", "nightly", "release"),
        s -> s.updates.channel(),
        (s, v) -> s.updates.channel(s, v),
        s -> s.updates.channel() == s.updates.defaultChannel(),
        s -> s.updates.channel(s, s.updates.defaultChannel()),
        null,
        segmentedRow(
            List.of(Channel.STABLE, Channel.NIGHTLY),
            c -> c == Channel.NIGHTLY ? "Nightly" : "Stable")));

    rows.add(setting(
        SettingsWindow.Page.APPEARANCE,
        "Colors",
        "Theme",
        "System follows the operating system's light or dark setting",
        List.of("theme", "look", "light", "dark", "system", "scheme", "appearance"),
        Settings::look,
        Settings::withLook,
        segmentedRow(
            List.of(Settings.Look.SYSTEM, Settings.Look.LIGHT, Settings.Look.DARK),
            SettingsRows::lookLabel)));
    rows.add(setting(
        SettingsWindow.Page.APPEARANCE,
        "Colors",
        "Accent",
        "Buttons, switches and selections",
        List.of("accent", "color", "hue", "theme"),
        Settings::accent,
        Settings::withAccent,
        SettingsRows::accentRow));
    rows.add(setting(
        SettingsWindow.Page.APPEARANCE,
        "Layout",
        "Row density",
        "Space between the rows of trees and grids",
        List.of("density", "spacing", "compact", "comfortable", "rows", "height"),
        Settings::density,
        Settings::withDensity,
        segmentedRow(
            List.of(
                Settings.Density.COMPACT, Settings.Density.DEFAULT, Settings.Density.COMFORTABLE),
            SettingsRows::densityLabel)));
  }

  private static void addEditorAndTypeScript(List<Row<?>> rows) {
    rows.add(setting(
        SettingsWindow.Page.EDITOR,
        "Editing",
        "Highlight matching words",
        "Mark other occurrences of the word at the caret",
        List.of("highlight", "matching", "words", "occurrences", "editor", "caret"),
        Settings::highlightOccurrences,
        Settings::withHighlightOccurrences,
        SettingsRows::toggleRow));
    rows.add(setting(
        SettingsWindow.Page.EDITOR,
        "Editing",
        "SQL keywords in completions",
        "Letter case used when inserting a completed SQL keyword",
        List.of(SQL_KEYWORD, "keywords", "completions", "case", "upper", "lower", "autocomplete"),
        Settings::keywordCase,
        Settings::withKeywordCase,
        segmentedRow(
            List.of(Settings.KeywordCase.UPPER, Settings.KeywordCase.LOWER),
            k -> k == Settings.KeywordCase.UPPER ? "UPPER" : "lower")));

    rows.add(setting(
        SettingsWindow.Page.TYPESCRIPT,
        DECLARATIONS,
        "Declare as",
        "Generate TypeScript interfaces or type aliases for tables and collections",
        List.of(TYPESCRIPT_KEYWORD, TYPES_KEYWORD, "interface", "type", "alias"),
        s -> s.typeScript().form(),
        (s, v) -> s.withTypeScript(s.typeScript().withForm(v)),
        segmentedRow(TypesTab.FORMS, TypesTab::shown)));
    rows.add(setting(
        SettingsWindow.Page.TYPESCRIPT,
        DECLARATIONS,
        "Export declarations",
        "Prefix generated declarations with export",
        List.of(TYPESCRIPT_KEYWORD, TYPES_KEYWORD, EXPORT_KEYWORD, "module"),
        s -> s.typeScript().export(),
        (s, v) -> s.withTypeScript(s.typeScript().withExport(v)),
        SettingsRows::toggleRow));
    rows.add(setting(
        SettingsWindow.Page.TYPESCRIPT,
        DECLARATIONS,
        "NULL as",
        "Represent nullable columns as | null or optional properties (?)",
        List.of(TYPESCRIPT_KEYWORD, TYPES_KEYWORD, NULL_KEYWORD, "nullable", "optional", "union"),
        s -> s.typeScript().nullable(),
        (s, v) -> s.withTypeScript(s.typeScript().withNullable(v)),
        segmentedRow(TypesTab.NULLABLES, TypesTab::shown)));
    rows.add(setting(
        SettingsWindow.Page.TYPESCRIPT,
        DECLARATIONS,
        "bigint as",
        "TypeScript type used for 64-bit integer columns",
        List.of(TYPESCRIPT_KEYWORD, TYPES_KEYWORD, "bigint", "int64", "number", STRING_KEYWORD),
        s -> s.typeScript().bigIntegers(),
        (s, v) -> s.withTypeScript(s.typeScript().withBigIntegers(v)),
        segmentedRow(TypesTab.BIG_INTEGERS, TypesTab::shown)));
    rows.add(setting(
        SettingsWindow.Page.TYPESCRIPT,
        DECLARATIONS,
        "Decimals as",
        "TypeScript type used for fixed-point numeric and decimal columns",
        List.of(TYPESCRIPT_KEYWORD, TYPES_KEYWORD, "decimal", "numeric", "number", STRING_KEYWORD),
        s -> s.typeScript().decimals(),
        (s, v) -> s.withTypeScript(s.typeScript().withDecimals(v)),
        segmentedRow(TypesTab.DECIMALS, TypesTab::shown)));
    rows.add(setting(
        SettingsWindow.Page.TYPESCRIPT,
        DECLARATIONS,
        "Dates as",
        "TypeScript type used for date and timestamp columns",
        List.of(TYPESCRIPT_KEYWORD, TYPES_KEYWORD, "date", "timestamp", "moment", STRING_KEYWORD),
        s -> s.typeScript().moments(),
        (s, v) -> s.withTypeScript(s.typeScript().withMoments(v)),
        segmentedRow(TypesTab.MOMENTS, TypesTab::shown)));
    rows.add(setting(
        SettingsWindow.Page.TYPESCRIPT,
        MONGODB_SECTION,
        "ObjectId as",
        "TypeScript type used for MongoDB ObjectId fields",
        List.of(TYPESCRIPT_KEYWORD, TYPES_KEYWORD, MONGODB_KEYWORD, "objectid", "bson", "id"),
        s -> s.typeScript().objectIds(),
        (s, v) -> s.withTypeScript(s.typeScript().withObjectIds(v)),
        segmentedRow(TypesTab.OBJECT_IDS, TypesTab::shown)));
    rows.add(setting(
        SettingsWindow.Page.TYPESCRIPT,
        MONGODB_SECTION,
        "Documents sample",
        "Default number of documents sampled per MongoDB collection when inferring types",
        List.of(TYPESCRIPT_KEYWORD, TYPES_KEYWORD, MONGODB_KEYWORD, "documents", "sample", "infer"),
        Settings::documentSample,
        Settings::withDocumentSample,
        segmentedRow(Settings.DOCUMENT_SAMPLES, SettingsRows::documentSampleLabel)));
  }

  private static void addDatabases(List<Row<?>> rows) {
    rows.add(setting(
        SettingsWindow.Page.DATABASES,
        CONNECTIONS,
        "Connect timeout",
        "Seconds to wait when opening a connection ("
            + Settings.MIN_CONNECT_TIMEOUT_SECONDS
            + "–"
            + Settings.MAX_CONNECT_TIMEOUT_SECONDS
            + ")",
        List.of("connect", "timeout", "seconds", "network", CONNECTION_KEYWORD),
        settings -> (int) settings.connectTimeout().getSeconds(),
        (settings, seconds) -> settings.withConnectTimeout(Duration.ofSeconds(seconds)),
        SettingsRows::timeoutRow));
    rows.add(setting(
        SettingsWindow.Page.DATABASES,
        CONNECTIONS,
        "New connections start read-only",
        "Pre-select read-only when creating a new connection",
        List.of("read-only", "readonly", "new", CONNECTION_KEYWORD, "safe"),
        Settings::newConnectionsReadOnly,
        Settings::withNewConnectionsReadOnly,
        SettingsRows::toggleRow));
    rows.add(setting(
        SettingsWindow.Page.DATABASES,
        CONNECTIONS,
        "Save new passwords in keyring",
        "Pre-select saving the password in the system keyring for new connections",
        List.of("password", "keyring", "secret", "credentials", CONNECTION_KEYWORD),
        Settings::savePasswordsInKeyring,
        Settings::withSavePasswordsInKeyring,
        SettingsRows::toggleRow));
    rows.add(setting(
        SettingsWindow.Page.DATABASES,
        CONNECTIONS,
        "Commit mode of new consoles",
        "Auto commits each statement by itself; Manual waits for Commit or Rollback",
        List.of("commit", "autocommit", "manual", "transaction", CONSOLE),
        Settings::commitMode,
        Settings::withCommitMode,
        segmentedRow(
            List.of(Settings.CommitMode.AUTO, Settings.CommitMode.MANUAL),
            m -> m == Settings.CommitMode.AUTO ? "Auto" : "Manual")));
    rows.add(setting(
        SettingsWindow.Page.DATABASES,
        CONNECTIONS,
        "Open in console",
        "Append a table's SELECT to an open console on its database, or open a new console",
        List.of("open", CONSOLE, "reuse", "new", "table", "select"),
        Settings::openInConsole,
        Settings::withOpenInConsole,
        segmentedRow(
            List.of(Settings.OpenInConsole.REUSE, Settings.OpenInConsole.NEW),
            m -> m == Settings.OpenInConsole.REUSE
                ? "Reuse an open console"
                : "Always a new console")));
    rows.add(setting(
        SettingsWindow.Page.DATABASES,
        DATA,
        "Time zone of moments",
        "How timestamps with a time zone show",
        List.of("time", "zone", "timezone", "moments", "timestamp", "utc", "date"),
        Settings::timeZone,
        Settings::withTimeZone,
        SettingsRows::timeZoneRow));
    rows.add(setting(
        SettingsWindow.Page.DATABASES,
        DATA,
        "Copy NULL as",
        "Text placed on the clipboard when copying a NULL cell",
        List.of("copy", NULL_KEYWORD, "clipboard", "empty", "backslash", "grid"),
        Settings::copyNull,
        Settings::withCopyNull,
        segmentedRow(
            List.of(Settings.CopyNull.EMPTY, Settings.CopyNull.NULL, Settings.CopyNull.BACKSLASH_N),
            SettingsRows::copyNullLabel)));
    rows.add(setting(
        SettingsWindow.Page.DATABASES,
        DATA,
        "First view of a MongoDB collection",
        "How a MongoDB collection or console result opens first",
        List.of(MONGODB_KEYWORD, "collection", "document", "view", "grid", "json", "tree"),
        Settings::documentView,
        Settings::withDocumentView,
        segmentedRow(
            List.of(
                Settings.DocumentView.GRID, Settings.DocumentView.JSON, Settings.DocumentView.TREE),
            SettingsRows::documentViewLabel)));
  }

  private static void addImportExport(List<Row<?>> rows) {
    rows.add(setting(
        SettingsWindow.Page.IMPORT_EXPORT,
        DELIMITED_SECTION,
        "CSV delimiter",
        "Default field separator for CSV exports and imports",
        List.of(
            CSV_KEYWORD,
            "tsv",
            "delimiter",
            "separator",
            "comma",
            "semicolon",
            EXPORT_KEYWORD,
            IMPORT_KEYWORD),
        s -> s.delimited().delimiter(),
        SettingsRows::withCsvDelimiter,
        csvCharRow(Settings.CSV_DELIMITERS, SettingsRows::delimiterLabel, true)));
    rows.add(setting(
        SettingsWindow.Page.IMPORT_EXPORT,
        DELIMITED_SECTION,
        "Include header row",
        "First row names the columns by default in CSV and TSV files",
        List.of(CSV_KEYWORD, "tsv", "header", "columns", EXPORT_KEYWORD, IMPORT_KEYWORD),
        s -> s.delimited().header(),
        (s, v) -> s.withDelimited(s.delimited().withHeader(v)),
        SettingsRows::toggleRow));
    rows.add(setting(
        SettingsWindow.Page.IMPORT_EXPORT,
        DELIMITED_SECTION,
        "Quote character",
        "Default quote character for CSV and TSV files",
        List.of(CSV_KEYWORD, "tsv", "quote", "double", "single", EXPORT_KEYWORD, IMPORT_KEYWORD),
        s -> s.delimited().quote(),
        SettingsRows::withCsvQuote,
        csvCharRow(Settings.CSV_QUOTES, c -> c == '"' ? "Double \"" : "Single '", false)));
    rows.add(setting(
        SettingsWindow.Page.IMPORT_EXPORT,
        DELIMITED_SECTION,
        "Quoting",
        "When exported CSV and TSV values are wrapped in quotes",
        List.of(CSV_KEYWORD, "tsv", "quoting", "quotes", EXPORT_KEYWORD),
        s -> s.delimited().quoting(),
        (s, v) -> s.withDelimited(s.delimited().withQuoting(v)),
        segmentedRow(
            List.of(dev.hoori.db.core.file.Format.Quoting.values()),
            q -> q == dev.hoori.db.core.file.Format.Quoting.ALL ? "Every value" : "Where needed")));
    rows.add(setting(
        SettingsWindow.Page.IMPORT_EXPORT,
        DELIMITED_SECTION,
        "NULL text",
        "Default text for NULL values in CSV and TSV files (empty if blank)",
        List.of(CSV_KEYWORD, "tsv", NULL_KEYWORD, "empty", EXPORT_KEYWORD, IMPORT_KEYWORD),
        s -> s.delimited().nullText(),
        (s, v) -> s.withDelimited(s.delimited().withNullText(v)),
        SettingsRows::csvNullRow));
    rows.add(setting(
        SettingsWindow.Page.IMPORT_EXPORT,
        DELIMITED_SECTION,
        "Encoding",
        "Default character encoding for CSV and TSV files",
        List.of(
            CSV_KEYWORD,
            "tsv",
            "encoding",
            "charset",
            "utf-8",
            "bom",
            EXPORT_KEYWORD,
            IMPORT_KEYWORD),
        s -> s.delimited().encoding(),
        (s, v) -> s.withDelimited(s.delimited().withEncoding(v)),
        SettingsRows::encodingRow));
    rows.add(setting(
        SettingsWindow.Page.IMPORT_EXPORT,
        DELIMITED_SECTION,
        "Line ends",
        "Default line endings for exported CSV and TSV files",
        List.of(CSV_KEYWORD, "tsv", "line", "crlf", "lf", "newline", EXPORT_KEYWORD),
        s -> s.delimited().lineEnd(),
        (s, v) -> s.withDelimited(s.delimited().withLineEnd(v)),
        segmentedRow(
            List.of(LineEnd.CRLF, LineEnd.LF),
            e -> e == LineEnd.CRLF ? "CRLF (Windows)" : "LF (Linux, macOS)")));
    rows.add(setting(
        SettingsWindow.Page.IMPORT_EXPORT,
        BATCHING_SECTION,
        "Rows per batch",
        "Default rows per batch for Copy tables and Import data (1–100,000)",
        List.of("batch", "rows", "copy", "transfer", IMPORT_KEYWORD, "insert"),
        Settings::batchSize,
        Settings::withBatchSize,
        SettingsRows::batchSizeRow));
    rows.add(setting(
        SettingsWindow.Page.IMPORT_EXPORT,
        SQL_EXPORT_SECTION,
        "Rows per INSERT",
        "Default rows per multi-row INSERT statement in SQL exports (1–100,000)",
        List.of(SQL_KEYWORD, "dump", "insert", "rows", "batch", EXPORT_KEYWORD),
        s -> s.sqlExport().rowsPerInsert(),
        (s, v) -> s.withSqlExport(s.sqlExport().withRowsPerInsert(v)),
        SettingsRows::insertRowsRow));
    rows.add(setting(
        SettingsWindow.Page.IMPORT_EXPORT,
        SQL_EXPORT_SECTION,
        "Indexes and foreign keys after rows",
        "Add indexes and foreign keys after INSERT statements by default for faster restores",
        List.of(SQL_KEYWORD, "dump", "indexes", "foreign", "keys", EXPORT_KEYWORD),
        s -> s.sqlExport().keysAfterData(),
        (s, v) -> s.withSqlExport(s.sqlExport().withKeysAfterData(v)),
        SettingsRows::toggleRow));
    rows.add(setting(
        SettingsWindow.Page.IMPORT_EXPORT,
        SQL_EXPORT_SECTION,
        "Drop each object first",
        "Pre-select DROP … IF EXISTS statements in Export to SQL",
        List.of(SQL_KEYWORD, "dump", "drop", EXPORT_KEYWORD),
        s -> s.sqlExport().drop(),
        (s, v) -> s.withSqlExport(s.sqlExport().withDrop(v)),
        SettingsRows::toggleRow));
    rows.add(setting(
        SettingsWindow.Page.IMPORT_EXPORT,
        SQL_EXPORT_SECTION,
        "Create schemas or database",
        "Pre-select CREATE SCHEMA / CREATE DATABASE in Export to SQL",
        List.of(SQL_KEYWORD, "dump", "create", "schema", "database", EXPORT_KEYWORD),
        s -> s.sqlExport().create(),
        (s, v) -> s.withSqlExport(s.sqlExport().withCreate(v)),
        SettingsRows::toggleRow));
    rows.add(setting(
        SettingsWindow.Page.IMPORT_EXPORT,
        SQL_EXPORT_SECTION,
        "One transaction around rows",
        "Pre-select wrapping exported rows in a single transaction",
        List.of(SQL_KEYWORD, "dump", "transaction", EXPORT_KEYWORD),
        s -> s.sqlExport().transaction(),
        (s, v) -> s.withSqlExport(s.sqlExport().withTransaction(v)),
        SettingsRows::toggleRow));
    rows.add(setting(
        SettingsWindow.Page.IMPORT_EXPORT,
        SQL_EXPORT_SECTION,
        "Disable foreign key checks",
        "Pre-select FOREIGN_KEY_CHECKS = 0 on MySQL and MariaDB",
        List.of(SQL_KEYWORD, "dump", "foreign", "checks", "mysql", "mariadb", EXPORT_KEYWORD),
        s -> s.sqlExport().noForeignKeyChecks(),
        (s, v) -> s.withSqlExport(s.sqlExport().withNoForeignKeyChecks(v)),
        SettingsRows::toggleRow));
  }

  private static void addHistoryAndAgents(List<Row<?>> rows) {
    rows.add(setting(
        SettingsWindow.Page.HISTORY_AND_LOG,
        "Statements",
        "Keep statement history",
        "Remember statements run from consoles, up to 1,000 per connection",
        List.of("history", "statements", CONSOLE, "remember", "keep"),
        Settings::keepHistory,
        Settings::withKeepHistory,
        SettingsRows::toggleRow));
    rows.add(new Row<>(
        SettingsWindow.Page.HISTORY_AND_LOG,
        "Statements",
        "Statement log",
        "Record statements sent to servers in the statement log",
        List.of("statement", "log", "logging", "record", SQL_KEYWORD),
        s -> s.statements.on(),
        (s, on) -> s.statements.turn(on),
        s -> s.statements.on(),
        s -> s.statements.turn(true),
        null,
        SettingsRows::toggleRow));
    rows.add(setting(
        SettingsWindow.Page.HISTORY_AND_LOG,
        "Server monitor",
        "Interval of a new server monitor",
        "How often a newly opened server monitor refreshes",
        List.of("monitor", "server", "interval", "refresh", "seconds"),
        Settings::monitorInterval,
        Settings::withMonitorInterval,
        segmentedRow(Settings.MONITOR_INTERVALS, seconds -> seconds + " s")));

    rows.add(setting(
        SettingsWindow.Page.AGENTS,
        SERVER,
        "MCP server",
        "Accept local MCP connections on 127.0.0.1 for exposed databases",
        List.of(AGENTS_KEYWORD, "mcp", "server", "claude", "ai", "http"),
        Settings::mcpServer,
        Settings::withMcpServer,
        SettingsRows::toggleRow));
    rows.add(setting(
        SettingsWindow.Page.AGENTS,
        SERVER,
        "Port",
        "Chosen free when the server first starts, then kept; Reset chooses another",
        List.of(AGENTS_KEYWORD, "mcp", "port", "localhost", "127.0.0.1"),
        Settings::mcpPort,
        Settings::withMcpPort,
        SettingsRows::portRow));
    rows.add(setting(
        SettingsWindow.Page.AGENTS,
        SERVER,
        "Listen on all interfaces",
        "Accept connections from other hosts, as from WSL, guarded by the token alone",
        List.of(AGENTS_KEYWORD, "mcp", "wsl", "0.0.0.0", "interfaces", "network", "remote"),
        Settings::mcpAllInterfaces,
        Settings::withMcpAllInterfaces,
        SettingsRows::toggleRow));
    rows.add(setting(
        SettingsWindow.Page.AGENTS,
        "Client snippets",
        "Add Claude Code globally",
        "Include --scope user in the copied Claude Code command",
        List.of(AGENTS_KEYWORD, "claude", "global", "scope", "user", "snippet", "command"),
        Settings::claudeGlobal,
        Settings::withClaudeGlobal,
        SettingsRows::toggleRow));
  }

  private static Settings withCsvDelimiter(Settings s, char delimiter) {
    var d = s.delimited();
    var nextNull = d.nullText().indexOf(delimiter) >= 0 ? "" : d.nullText();
    return s.withDelimited(d.withNullText(nextNull).withDelimiter(delimiter));
  }

  private static Settings withCsvQuote(Settings s, char quote) {
    var d = s.delimited();
    var nextNull = d.nullText().indexOf(quote) >= 0 ? "" : d.nullText();
    return s.withDelimited(d.withNullText(nextNull).withQuote(quote));
  }

  private static <T> Row<T> setting(
      SettingsWindow.Page page,
      String section,
      String title,
      String description,
      List<String> keywords,
      Function<Settings, T> getter,
      BiFunction<Settings, T, Settings> wither,
      Control<T> control) {
    T fallback = getter.apply(Settings.DEFAULT);
    return new Row<>(
        page,
        section,
        title,
        description,
        keywords,
        s -> getter.apply(s.settings),
        (s, v) -> s.choose(wither.apply(s.settings, v)),
        s -> Objects.equals(getter.apply(s.settings), fallback),
        s -> s.choose(wither.apply(s.settings, fallback)),
        settings -> wither.apply(settings, fallback),
        control);
  }

  private static El withReset(El reset, El control) {
    Theme t = Theme.CURRENT.get();
    return row()
        .gap(t.space().s())
        .align(Style.Align.CENTER)
        .children(reset, control.key("control"));
  }

  private static El toggleRow(
      SettingsWindow window,
      State s,
      Row<Boolean> row,
      Boolean value,
      Consumer<Boolean> write,
      El reset) {
    boolean on = Boolean.TRUE.equals(value);
    El control = toggle(on, write == null ? null : () -> write.accept(!on)).label(row.title());
    return Group.row(row.title(), row.description(), withReset(reset, control));
  }

  private static <T> Control<T> segmentedRow(List<T> values, Function<T, String> text) {
    return (window, s, row, value, write, reset) -> {
      El control = segmented(values, value, text, write, LARGE).label(row.title());
      return Group.row(row.title(), row.description(), withReset(reset, control));
    };
  }

  private static El accentRow(
      SettingsWindow window,
      State s,
      Row<Color> row,
      Color value,
      Consumer<Color> write,
      El reset) {
    El control = HuePicker.huePicker(
            ConnectionColors.hue(value),
            write == null ? null : hue -> write.accept(ConnectionColors.color(hue)))
        .label(row.title());
    return Group.row(row.title(), row.description(), withReset(reset, control));
  }

  private static El timeoutRow(
      SettingsWindow window,
      State s,
      Row<Integer> row,
      Integer value,
      Consumer<Integer> write,
      El reset) {
    var inputs = window.inputs;
    int shown = inputs.timeoutTyped != null ? inputs.timeoutTyped : value;
    El control = numberField(
        row.title(),
        shown,
        Settings.MIN_CONNECT_TIMEOUT_SECONDS,
        Settings.MAX_CONNECT_TIMEOUT_SECONDS,
        1,
        inputs.timeoutDraft,
        write == null
            ? null
            : next -> {
              if (next >= Settings.MIN_CONNECT_TIMEOUT_SECONDS
                  && next <= Settings.MAX_CONNECT_TIMEOUT_SECONDS) {
                inputs.timeoutTyped = null;
                write.accept(next);
              } else {
                inputs.timeoutTyped = next;
              }
            });
    return Group.row(row.title(), row.description(), withReset(reset, control));
  }

  private static El batchSizeRow(
      SettingsWindow window,
      State s,
      Row<Integer> row,
      Integer value,
      Consumer<Integer> write,
      El reset) {
    var inputs = window.inputs;
    int shown = inputs.batchTyped != null ? inputs.batchTyped : value;
    El control = numberField(
        row.title(),
        shown,
        Settings.MIN_BATCH_SIZE,
        Settings.MAX_BATCH_SIZE,
        100,
        inputs.batchDraft,
        write == null
            ? null
            : next -> {
              if (Settings.validBatchSize(next)) {
                inputs.batchTyped = null;
                write.accept(next);
              } else {
                inputs.batchTyped = next;
              }
            });
    return Group.row(row.title(), row.description(), withReset(reset, control));
  }

  private static El insertRowsRow(
      SettingsWindow window,
      State s,
      Row<Integer> row,
      Integer value,
      Consumer<Integer> write,
      El reset) {
    var inputs = window.inputs;
    int shown = inputs.insertRowsTyped != null ? inputs.insertRowsTyped : value;
    El control = numberField(
        row.title(),
        shown,
        Settings.MIN_BATCH_SIZE,
        Settings.MAX_BATCH_SIZE,
        10,
        inputs.insertRowsDraft,
        write == null
            ? null
            : next -> {
              if (Settings.validBatchSize(next)) {
                inputs.insertRowsTyped = null;
                write.accept(next);
              } else {
                inputs.insertRowsTyped = next;
              }
            });
    return Group.row(row.title(), row.description(), withReset(reset, control));
  }

  private static Control<Character> csvCharRow(
      List<Character> values, Function<Character, String> text, boolean isDelimiter) {
    return (window, s, row, value, write, reset) -> {
      Consumer<Character> onChoose =
          write == null ? null : next -> applyCsvChar(window, s, next, isDelimiter);
      El control = segmented(values, value, text, onChoose, LARGE).label(row.title());
      return Group.row(row.title(), row.description(), withReset(reset, control));
    };
  }

  private static void applyCsvChar(SettingsWindow window, State s, char next, boolean isDelimiter) {
    var d = s.settings.delimited();
    char delimiter = isDelimiter ? next : d.delimiter();
    char quote = isDelimiter ? d.quote() : next;
    String typed = window.inputs.csvNullTyped;
    window.inputs.csvNullTyped = null;
    String candidate = typed != null ? typed : d.nullText();
    boolean cleared = false;
    String nextNull;
    if (validCsvNull(candidate, delimiter, quote)) {
      nextNull = candidate;
    } else {
      cleared = !d.nullText().isEmpty();
      nextNull = "";
    }
    var updated = d.withNullText(nextNull);
    updated = isDelimiter ? updated.withDelimiter(next) : updated.withQuote(next);
    s.choose(s.settings.withDelimited(updated));
    if (cleared) {
      s.tell("CSV NULL text was cleared because it contained the new "
          + (isDelimiter ? "delimiter" : "quote character")
          + ".");
    }
  }

  private static El csvNullRow(
      SettingsWindow window,
      State s,
      Row<String> row,
      String value,
      Consumer<String> write,
      El reset) {
    Theme t = Theme.CURRENT.get();
    var inputs = window.inputs;
    var d = s.settings.delimited();
    String shown = inputs.csvNullTyped != null ? inputs.csvNullTyped : value;
    boolean valid = validCsvNull(shown, d.delimiter(), d.quote());
    El field = TextField.textField(
            shown,
            "Empty",
            write == null
                ? null
                : next -> {
                  if (validCsvNull(next, d.delimiter(), d.quote())) {
                    inputs.csvNullTyped = null;
                    write.accept(next);
                  } else {
                    inputs.csvNullTyped = next;
                  }
                })
        .label(row.title())
        .w(6 * t.size().control());
    if (!valid) {
      field.invalid(true).errorMessage("Cannot contain the delimiter, quote or a line break.");
    }
    return Group.row(row.title(), row.description(), withReset(reset, field));
  }

  private static boolean validCsvNull(String text, char delimiter, char quote) {
    return text.indexOf(delimiter) < 0
        && text.indexOf(quote) < 0
        && text.indexOf('\r') < 0
        && text.indexOf('\n') < 0;
  }

  private static El encodingRow(
      SettingsWindow window,
      State s,
      Row<Encoding> row,
      Encoding value,
      Consumer<Encoding> write,
      El reset) {
    Theme t = Theme.CURRENT.get();
    El select = Select.select(
            List.of(Encoding.values()), value, Encoding::label, window.inputs.encodingMenu, write)
        .label(row.title())
        .w(6 * t.size().control());
    return Group.row(row.title(), row.description(), withReset(reset, select));
  }

  // Shown, not typed: the server keeps the port it chose; Reset lets it choose a free one anew.
  private static El portRow(
      SettingsWindow window,
      State s,
      Row<Integer> row,
      Integer value,
      Consumer<Integer> write,
      El reset) {
    El shown = label(Label.Variant.MONO, value == null ? "Automatic" : String.valueOf(value));
    return Group.row(row.title(), row.description(), withReset(reset, shown));
  }

  private static El timeZoneRow(
      SettingsWindow window,
      State s,
      Row<ZoneId> row,
      ZoneId value,
      Consumer<ZoneId> write,
      El reset) {
    Theme t = Theme.CURRENT.get();
    var choices = zoneChoices(value);
    ZoneChoice selected = choices.stream()
        .filter(c -> Objects.equals(c.zone(), value))
        .findFirst()
        .orElse(choices.getFirst());
    El box = comboBox(
            choices,
            selected,
            ZoneChoice::label,
            window.inputs.zoneBox,
            write == null ? null : choice -> write.accept(choice.zone()))
        .label(row.title())
        .w(8 * t.size().control());
    String preview = MOMENT_FORMAT.text(SAMPLE_MOMENT.atZoneSameInstant(s.zone).toOffsetDateTime());
    El right = col()
        .gap(t.space().xs())
        .align(Style.Align.END)
        .child(withReset(reset, box))
        .child(label(Label.Variant.MUTED, preview).key("timezone-preview"));
    return Group.row(row.title(), row.description(), right);
  }

  private static List<ZoneChoice> zoneChoices(ZoneId current) {
    var list = new ArrayList<ZoneChoice>(AVAILABLE_ZONES.size() + 2);
    list.add(new ZoneChoice(null, "System (" + ZoneId.systemDefault().getId() + ")"));
    list.addAll(AVAILABLE_ZONES);
    if (current != null && AVAILABLE_ZONES.stream().noneMatch(c -> current.equals(c.zone()))) {
      list.add(2, new ZoneChoice(current, current.getId()));
    }
    return list;
  }

  private static String lookLabel(Settings.Look look) {
    return switch (look) {
      case SYSTEM -> "System";
      case LIGHT -> "Light";
      case DARK -> "Dark";
    };
  }

  private static String densityLabel(Settings.Density density) {
    return switch (density) {
      case COMPACT -> "Compact";
      case DEFAULT -> "Default";
      case COMFORTABLE -> "Comfortable";
    };
  }

  private static String copyNullLabel(Settings.CopyNull copyNull) {
    return switch (copyNull) {
      case EMPTY -> "Empty";
      case NULL -> "NULL";
      case BACKSLASH_N -> "\\N";
    };
  }

  private static String documentViewLabel(Settings.DocumentView view) {
    return switch (view) {
      case GRID -> "Grid";
      case JSON -> "JSON";
      case TREE -> "Tree";
    };
  }

  private static String documentSampleLabel(int sample) {
    return sample == 0 ? "All" : String.format(Locale.US, "%,d", sample);
  }

  private static String delimiterLabel(char delimiter) {
    return switch (delimiter) {
      case ',' -> "Comma ,";
      case ';' -> "Semicolon ;";
      case '|' -> "Pipe |";
      default -> String.valueOf(delimiter);
    };
  }
}
