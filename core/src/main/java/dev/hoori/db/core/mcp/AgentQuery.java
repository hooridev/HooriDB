package dev.hoori.db.core.mcp;

import dev.hoori.db.core.connect.Connector;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.data.Field;
import dev.hoori.db.core.data.Kind;
import dev.hoori.db.core.document.Commands;
import dev.hoori.db.core.document.Document;
import dev.hoori.db.core.document.DocumentRun;
import dev.hoori.db.core.document.DocumentSession;
import dev.hoori.db.core.document.ExtendedJson;
import dev.hoori.db.core.document.Request;
import dev.hoori.db.core.document.Script;
import dev.hoori.db.core.document.Values;
import dev.hoori.db.core.execution.Execution;
import dev.hoori.db.core.execution.Failure;
import dev.hoori.db.core.execution.Portion;
import dev.hoori.db.core.execution.Result;
import dev.hoori.db.core.log.Journal;
import dev.hoori.db.core.log.Purpose;
import dev.hoori.db.core.query.Query;
import dev.hoori.db.core.query.QueryException;
import dev.hoori.db.core.sql.Reads;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import tools.jackson.databind.node.ObjectNode;

/**
 * Validates and runs read-only SQL queries for AI agents ({@code query}): single plain-read
 * statements only ({@link Reads#single}, {@link Reads#plain}), through {@link Execution} with
 * {@code readOnly} and {@link Purpose#AGENT}, wrapped in a transaction that is always rolled back
 * at the end, with bounded rows, cell length, and response size.
 */
public final class AgentQuery {

  public static final int DEFAULT_MAX_ROWS = 100;
  public static final int MAX_ROWS_LIMIT = 1_000;
  public static final int MAX_CELL_CHARS = 1_000;
  public static final int MAX_RESPONSE_BYTES = 256 * 1024;
  public static final Duration STATEMENT_TIMEOUT = Duration.ofSeconds(60);
  public static final String TRUNCATED_MARKER = "… [truncated]";
  public static final String REASON_MAX_ROWS = "max_rows";
  public static final String REASON_RESPONSE_SIZE = "response_size";
  public static final String REASON_TOO_WIDE = "columns";

  private static final int PORTION_SIZE = 100;
  static final int MAX_GRID_FIELDS = 50;
  private static final String EMPTY_STATEMENT = "Statement must not be empty.";

  private AgentQuery() {}

  /** Outcome of running an agent SQL read query. */
  public sealed interface Outcome {
    boolean connectionLost();

    Duration took();

    /** Refused unsent before touching the server. */
    record Refused(String message) implements Outcome {
      @Override
      public boolean connectionLost() {
        return false;
      }

      @Override
      public Duration took() {
        return Duration.ZERO;
      }
    }

    /** Succeeded, possibly truncated by {@code max_rows} or response byte size. */
    record Rows(
        List<Field> fields,
        List<List<Object>> rows,
        ObjectNode json,
        boolean truncated,
        String truncatedReason,
        boolean cellsTruncated,
        Duration took,
        boolean connectionLost)
        implements Outcome {}

    /** Failed on the server, was cancelled, or lost its connection. */
    record Failed(Failure failure, Duration took, boolean connectionLost) implements Outcome {}
  }

  /**
   * Validates that {@code sql} is a single plain-read SQL statement or a single read-only MongoDB
   * shell statement for {@code provider}. Returns an error message when refused, or {@code null}
   * when valid.
   */
  public static String validate(String sql, Provider provider) {
    if (provider.keepsDocuments()) {
      return validateDocument(sql);
    }
    if (sql == null || sql.isBlank()) {
      return EMPTY_STATEMENT;
    }
    if (!Reads.single(sql, provider)) {
      return "Only a single SQL statement is allowed per query call.";
    }
    // A user variable set in a SELECT (MariaDB's and MySQL's :=) outlives its rollback; on
    // PostgreSQL := names a function's argument, which an agent then writes with =>.
    if (!Reads.plain(sql, provider) || Reads.assigns(sql, provider)) {
      return "query only accepts a single plain read statement (SELECT, SHOW, VALUES, TABLE, or"
          + " WITH of them without INTO); USE, SET, :=, transaction control, and writes are refused"
          + " unsent. Name a function's argument with => rather than :=.";
    }
    return null;
  }

  private static String validateDocument(String statement) {
    if (statement == null || statement.isBlank()) {
      return EMPTY_STATEMENT;
    }
    return validate(Script.Parsed.of(statement));
  }

  /**
   * As {@link #validate(String, Provider)} for a MongoDB shell statement already read, which is
   * what then runs.
   */
  public static String validate(Script.Parsed parsed) {
    var refused = documentRefusal(parsed, McpProtocol.TOOL_QUERY);
    if (refused != null) {
      return refused;
    }
    if (!parsed.request().reads()) {
      return "query only accepts read-only MongoDB shell statements (find, findOne, aggregate"
          + " without $out or $merge, count, distinct, show, and read commands); writes are"
          + " refused unsent. Use execute on a Read and write connection.";
    }
    return null;
  }

  // The commands that open a cursor, whose first batch a raw command would give whole in its reply
  // and whose cursor it would leave open.
  private static final Set<String> CURSOR_COMMANDS =
      Set.of("find", "aggregate", "getMore", "listCollections", "listIndexes", "listSearchIndexes");

  /**
   * Why a MongoDB statement is refused unsent for any agent tool, or null: not one statement, not
   * valid, {@code use}, a session's or transaction's control, or a raw command that opens a
   * cursor, or the raw bulkWrite command.
   */
  static String documentRefusal(Script.Parsed parsed, String tool) {
    var pieces = Script.split(parsed.statement());
    if (pieces.isEmpty()) {
      return EMPTY_STATEMENT;
    }
    if (pieces.size() != 1) {
      return "Only a single MongoDB shell statement is allowed per " + tool + " call.";
    }
    if (parsed.error() != null) {
      return parsed.error().getMessage();
    }
    var request = parsed.request();
    if (request.use() != null) {
      return "The shell's use is refused unsent. Pass the database argument instead.";
    }
    var command = request.command();
    if (command == null) {
      return null;
    }
    if (Commands.controlsSession(command)) {
      return "Sessions and transactions of the client (lsid, txnNumber, startTransaction,"
          + " autocommit, commitTransaction and the like) are refused unsent; every command runs"
          + " by itself.";
    }
    if (request.shape() == Request.Shape.REPLY && CURSOR_COMMANDS.contains(command.first())) {
      return "A command that opens a cursor is refused unsent as a raw command; use"
          + " db.collection.find(…) or db.collection.aggregate(…), whose rows are bounded.";
    }
    if (watches(command)) {
      return "A $changeStream stage is refused unsent; its cursor waits for changes and never"
          + " ends.";
    }
    // MongoDB 8's bulkWrite leaves a cursor of each write's result open and answers ok although
    // some of its writes failed.
    if (request.shape() == Request.Shape.REPLY && command.first().equals("bulkWrite")) {
      return "The raw bulkWrite command is refused unsent; it reports success although writes"
          + " fail and leaves a cursor open. Use one collection write per execute call.";
    }
    return null;
  }

  // An aggregation that watches for changes, whose cursor stays open on empty batches.
  private static boolean watches(Document command) {
    return command.first().equals("aggregate")
        && command.get("pipeline") instanceof List<?> stages
        && stages.stream()
            .anyMatch(stage -> stage instanceof Document d && d.first().equals("$changeStream"));
  }

  /**
   * Runs one read-only MongoDB shell statement on a read-only {@link DocumentSession}, logged under
   * {@link Purpose#AGENT}, returning bounded Relaxed Extended JSON documents and closing truncated
   * cursors.
   */
  public static Outcome run(
      DocumentSession session, String database, String statement, int maxRows) {
    return run(session, database, Script.Parsed.of(statement), maxRows);
  }

  /** As {@link #run(DocumentSession, String, String, int)}, of the statement read before. */
  public static Outcome run(
      DocumentSession session, String database, Script.Parsed statement, int maxRows) {
    var invalid = validate(statement);
    if (invalid != null) {
      return new Outcome.Refused(invalid);
    }
    if (!session.readOnly()) {
      return new Outcome.Refused("Agent queries require a read-only document session.");
    }
    int limit = Math.clamp(maxRows, 1, MAX_ROWS_LIMIT);
    long started = System.nanoTime();
    var builder = new DocumentBuilder(limit);
    Failure failure = null;
    boolean connectionLost = false;
    var run = new DocumentRun(session, database, statement, _ -> {}, Purpose.AGENT);
    try {
      var step = readAllDocuments(run, builder, limit);
      failure = step.failure();
      connectionLost = step.connectionLost();
    } finally {
      var abandoned = run.close();
      if (abandoned.connectionLost()) {
        connectionLost = true;
      }
    }
    var took = elapsed(started);
    if (failure != null) {
      return new Outcome.Failed(
          failure, took, connectionLost || failure.kind() == Failure.Kind.CONNECTION_LOST);
    }
    return builder.finish(took, connectionLost);
  }

  private static ReadStep readAllDocuments(DocumentRun run, DocumentBuilder builder, int limit) {
    boolean more = true;
    while (more) {
      int want = Math.min(limit - builder.rowCount(), PORTION_SIZE);
      if (want < 1) {
        builder.markMoreRows();
        return new ReadStep(null, false);
      }
      var portion = run.next(want);
      var failure = applyDocumentPortion(portion, builder);
      if (failure != null) {
        return new ReadStep(failure, AgentExecute.lost(portion));
      }
      more = portion.more();
      if (builder.truncated()) {
        return new ReadStep(null, false);
      }
      if (more && builder.rowCount() >= limit) {
        builder.markMoreRows();
        return new ReadStep(null, false);
      }
    }
    return new ReadStep(null, false);
  }

  /** Feeds one {@link Portion} of documents into {@code builder}; returns the first failure or null. */
  public static Failure applyDocumentPortion(Portion portion, DocumentBuilder builder) {
    for (var result : portion.results()) {
      switch (result) {
        case Failure f -> {
          return f;
        }
        case Result.Rows r -> addDocuments(builder, r.documents());
        case Result.Count _ -> {
          // Read queries return documents; ignore counts if any.
        }
      }
    }
    return null;
  }

  private static void addDocuments(DocumentBuilder builder, List<Document> documents) {
    for (var doc : documents) {
      if (!builder.addDocument(doc)) {
        return;
      }
    }
  }

  /**
   * Runs one plain-read SQL statement on a read-only agent connection, inside a transaction that is
   * rolled back when it ends. If the rollback fails or is uncertain, the connection is aborted and
   * {@link Outcome#connectionLost()} is {@code true} so the caller closes and replaces the session.
   */
  public static Outcome run(Connection connection, Provider provider, String sql, int maxRows) {
    var invalid = validate(sql, provider);
    if (invalid != null) {
      return new Outcome.Refused(invalid);
    }
    int limit = Math.clamp(maxRows, 1, MAX_ROWS_LIMIT);
    long started = System.nanoTime();
    try {
      begin(connection, provider);
    } catch (QueryException e) {
      var lost = e.connectionLost();
      return new Outcome.Failed(Failure.fromQuery(connection, provider, e), elapsed(started), lost);
    }
    return executeInTransaction(connection, provider, sql, limit, started);
  }

  private static Outcome executeInTransaction(
      Connection connection, Provider provider, String sql, int limit, long started) {
    var builder = new Builder(limit);
    Failure failure = null;
    boolean connectionLost = false;
    var execution = new Execution(connection, provider, sql, true, Purpose.AGENT);
    try {
      var step = readAll(execution, builder, limit);
      failure = step.failure();
      connectionLost = step.connectionLost();
    } finally {
      var abandoned = execution.abandon();
      if (abandoned.connectionLost()) {
        connectionLost = true;
      }
      if (!rollBack(connection, provider)) {
        connectionLost = true;
      }
    }
    var took = elapsed(started);
    if (failure != null) {
      return new Outcome.Failed(
          failure, took, connectionLost || failure.kind() == Failure.Kind.CONNECTION_LOST);
    }
    return builder.finish(took, connectionLost);
  }

  private record ReadStep(Failure failure, boolean connectionLost) {}

  private static ReadStep readAll(Execution execution, Builder builder, int limit) {
    boolean more = true;
    while (more) {
      int want = Math.min(limit - builder.rowCount(), PORTION_SIZE);
      if (want < 1) {
        builder.markMoreRows();
        return new ReadStep(null, false);
      }
      var portion = execution.next(want);
      var failure = applyPortion(portion, builder);
      if (failure != null) {
        return new ReadStep(failure, failure.kind() == Failure.Kind.CONNECTION_LOST);
      }
      more = portion.more();
      if (builder.truncated()) {
        return new ReadStep(null, false);
      }
      if (more && builder.rowCount() >= limit) {
        builder.markMoreRows();
        return new ReadStep(null, false);
      }
    }
    return new ReadStep(null, false);
  }

  /**
   * Feeds one {@link Portion} into {@code builder}. Returns the first {@link Failure} if the
   * portion ended with an error, or {@code null} otherwise.
   */
  // Rows past the budget are left out, but a failure after them in the portion still counts.
  private static void addRows(Builder builder, List<List<Object>> rows) {
    for (var row : rows) {
      if (!builder.addRow(row)) {
        return;
      }
    }
  }

  public static Failure applyPortion(Portion portion, Builder builder) {
    for (var result : portion.results()) {
      switch (result) {
        case Failure f -> {
          return f;
        }
        case Result.Rows r -> {
          if (!builder.hasFields()) {
            builder.fields(r.fields());
          }
          addRows(builder, r.rows());
        }
        case Result.Count _ -> {
          // Plain reads return rows; ignore trailing status counts if a server sends one.
        }
      }
    }
    return null;
  }

  private static void begin(Connection connection, Provider provider) throws QueryException {
    Query.within(
        connection,
        provider,
        Execution.ENDING,
        () -> Journal.call(Purpose.TRANSACTION, Journal.autoCommit(false), () -> {
          connection.setAutoCommit(false);
          return null;
        }));
  }

  private static boolean rollBack(Connection connection, Provider provider) {
    try {
      Query.within(connection, provider, Execution.ENDING, () -> {
        Journal.call(Purpose.TRANSACTION, Journal.ROLLBACK, () -> {
          connection.rollback();
          return null;
        });
        Journal.call(Purpose.TRANSACTION, Journal.autoCommit(true), () -> {
          connection.setAutoCommit(true);
          return null;
        });
        return null;
      });
      return true;
    } catch (QueryException _) {
      abort(connection);
      return false;
    }
  }

  private static void abort(Connection connection) {
    try {
      connection.abort(Runnable::run);
    } catch (SQLException | RuntimeException _) {
      Connector.close(connection);
    }
  }

  private static Duration elapsed(long startedNanos) {
    return Duration.ofNanos(Math.max(0L, System.nanoTime() - startedNanos));
  }

  /** Builds a bounded SQL result with the original field order and duplicate column names. */
  public static final class Builder extends AgentRows {
    private List<Field> fields = List.of();
    private boolean fieldsSet;
    private final List<List<Object>> rawRows = new ArrayList<>();

    public Builder(int maxRows) {
      this(maxRows, CONTENT_BYTES);
    }

    Builder(int maxRows, int maxResponseBytes) {
      super("rows", maxRows, maxResponseBytes);
    }

    public boolean hasFields() {
      return fieldsSet;
    }

    public void fields(List<Field> names) {
      if (!rawRows.isEmpty()) {
        throw new IllegalStateException("The columns come before the rows.");
      }
      fieldsSet = true;
      var columns = COMPACT.createArrayNode();
      for (var field : names) {
        columns.addObject().put("name", field.name()).put("type", field.type());
      }
      fields = keepColumns(columns) ? List.copyOf(names) : List.of();
    }

    /** Adds one row, returning false if the response or row limit has been reached. */
    public boolean addRow(List<Object> row) {
      if (!hasRoom()) {
        return false;
      }
      var node = COMPACT.createArrayNode();
      var values = new AgentValues();
      var cells = values.row(row);
      values.write(node, cells);
      if (!keep(node, values.truncated())) {
        return false;
      }
      rawRows.add(cells);
      return true;
    }

    public Outcome.Rows finish(Duration took, boolean connectionLost) {
      return result(fields, rawRows, took, connectionLost);
    }
  }

  /** Builds a bounded Relaxed Extended JSON result and the corresponding document grid. */
  public static final class DocumentBuilder extends AgentRows {
    private final List<Document> kept = new ArrayList<>();

    public DocumentBuilder(int maxRows) {
      this(maxRows, CONTENT_BYTES);
    }

    DocumentBuilder(int maxRows, int maxResponseBytes) {
      super("documents", maxRows, maxResponseBytes);
    }

    /** Adds one document, returning false if the response or row limit has been reached. */
    public boolean addDocument(Document document) {
      if (!hasRoom()) {
        return false;
      }
      var values = new AgentValues();
      var bounded = values.document(document);
      var node = COMPACT.readTree(ExtendedJson.of(bounded));
      if (!keep(node, values.truncated())) {
        return false;
      }
      kept.add(bounded);
      return true;
    }

    public Outcome.Rows finish(Duration took, boolean connectionLost) {
      var fields = gridFields(kept);
      var rows = new ArrayList<List<Object>>(kept.size());
      for (var doc : kept) {
        rows.add(new AgentValues().row(Values.row(fields, doc)));
      }
      return result(fields, rows, took, connectionLost);
    }
  }

  // The fields of the grid kept beside the response, of sparse documents too: the first ones,
  // with a last that says how many more there are, so that its cells stay few.
  static List<Field> gridFields(List<Document> documents) {
    var found = Values.found(documents);
    if (found.size() <= MAX_GRID_FIELDS) {
      return found;
    }
    var fields = new ArrayList<>(found.subList(0, MAX_GRID_FIELDS));
    int more = found.size() - MAX_GRID_FIELDS;
    fields.add(new Field(
        "(" + more + " more field" + (more == 1 ? "" : "s") + " not shown)", "", Kind.TEXT));
    return fields;
  }
}
