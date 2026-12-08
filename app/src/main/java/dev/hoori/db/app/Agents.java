package dev.hoori.db.app;

import com.rethinkj.ui.El;
import com.rethinkj.ui.editor.CodeEditor;
import com.rethinkj.ui.kit.Badge;
import com.rethinkj.ui.kit.Callout;
import com.rethinkj.ui.kit.DataGrid;
import com.rethinkj.ui.kit.Rail;
import com.rethinkj.ui.kit.StatusBar;
import com.rethinkj.ui.kit.Symbol;
import com.rethinkj.ui.kit.Toasts;
import dev.hoori.db.core.connection.AgentAccess;
import dev.hoori.db.core.connection.ConnectionProfile;
import dev.hoori.db.core.connection.Settings;
import dev.hoori.db.core.data.Field;
import dev.hoori.db.core.document.Script;
import dev.hoori.db.core.mcp.AgentExecute;
import dev.hoori.db.core.mcp.AgentQuery;
import dev.hoori.db.core.mcp.McpProtocol;
import dev.hoori.db.core.mcp.McpResponse;
import dev.hoori.db.core.mcp.McpServer;
import dev.hoori.db.core.mcp.McpTools;
import dev.hoori.db.core.mcp.TokenStore;
import dev.hoori.db.core.sql.Reads;
import java.io.IOException;
import java.net.BindException;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * The app's MCP agent server state, active agent sessions, and approval queue, held as one type by
 * {@link State} and guarded by {@link Guard} while any agent transaction is open or possibly open.
 * Every state mutation runs on the app's thread; HTTP virtual threads marshal tool calls through
 * {@code App.post} and wait for the answer off the app's thread. A waiting approval holds no lane,
 * connection, or {@code App.background} task.
 */
final class Agents implements Guard.Guarded {

  static final int MAX_SESSIONS = 4;
  static final Duration IDLE_TIMEOUT = Duration.ofMinutes(10);
  static final Duration REQUEST_EXPIRY = Duration.ofMinutes(10);
  static final Duration DEFAULT_WAIT_BOUND = Duration.ofSeconds(50);
  static final String TOKEN_PLACEHOLDER = "<token>";
  static final String TITLE = "Agents";
  private static final String STATUS_KEY = "agents"; // the status line item's key
  static final Guard.Act SERVER_OFF_ACT = new Guard.Act("mcp-server-off", STATUS_KEY);
  static final Guard.Act REGENERATE_ACT = new Guard.Act("mcp-regenerate", STATUS_KEY);

  private static final int HANDLE_BYTES = 32;
  private static final int MAX_CLIENT_LENGTH = 80;
  private static final String MASKED_TOKEN = "••••••••••••••••";
  private static final String UNKNOWN_CLIENT = "Unknown client";
  private static final String SERVER_OFF_ERROR = "The MCP server is off.";
  private static final String PAUSED_ERROR =
      "HooriDB is pausing agent requests while a confirmation is pending. Try again.";
  private static final String UNKNOWN_SESSION = "Unknown or expired session.";
  static final int KEPT_REQUESTS = 50; // per agent session, for await_approval
  static final int MAX_KEPT_ROW_RESULTS = 20; // per agent session, for read-only grid inspection
  static final int MAX_ACTIONS = 200; // per agent session
  private static final String UNKNOWN_CONNECTION = "Unknown or unexposed connection.";
  private static final String READ_ONLY_CONNECTION =
      "This connection does not allow agent writes (set Agents to Read and write).";
  private static final String CONNECTION_BUSY =
      "The connection is being changed or ended in HooriDB. Try again.";
  private static final String REQUEST_CANCELLED = "Request cancelled by client.";
  private static final String REQUEST_EXPIRED =
      "Request expired after 10 minutes without approval.";
  private static final String OUTCOME_FAILED = "Failed";
  private static final String OUTCOME_CANCELLED = "Cancelled";
  private static final String OUTCOME_EXPIRED = "Expired";
  private static final String OUTCOME_REJECTED = "Rejected";
  private static final String OUTCOME_REVOKED = "Revoked";
  private static final String OUTCOME_WITHDRAWN = "Withdrawn";
  // Outcomes of requests whose statement never reached the server, which no repeat notice names.
  private static final Set<String> UNSENT =
      Set.of(OUTCOME_REJECTED, OUTCOME_EXPIRED, OUTCOME_WITHDRAWN, "Refused");
  private static final SecureRandom RANDOM = new SecureRandom();
  private static final HexFormat HEX = HexFormat.of();

  /** Lifecycle state of one agent request. */
  enum RequestState {
    WAITING,
    CONNECTING,
    RUNNING,
    DONE
  }

  /** Kind of request shown on an approval card. */
  enum RequestKind {
    USE_CONNECTION,
    CATALOG,
    QUERY,
    EXECUTE,
    COMMIT
  }

  /** Rows sent to an agent, kept in memory for read-only grid inspection until the session ends. */
  static final class ActionRows {
    final List<Field> fields;
    final List<List<Object>> rows;
    final float[] widths;
    final DataGrid.Selection selection = new DataGrid.Selection(DataGrid.Mode.CELLS);
    final DataGrid.Fit fit = new DataGrid.Fit();
    final DataGrid.Find find = new DataGrid.Find();
    Cells.Moments momentsShown; // as the grid last showed moments

    ActionRows(List<Field> fields, List<List<Object>> rows) {
      this.fields = List.copyOf(fields);
      this.rows = List.copyOf(rows);
      this.widths = new float[this.fields.size()];
      Arrays.fill(this.widths, -1);
    }
  }

  /** One completed action in an agent session's history (passwords already masked). */
  static final class Action {
    final int number;
    final UUID connectionId;
    final String database;
    final String tool;
    final String statement;
    final String outcome;
    final int rowCount; // -1 when not a row result
    final long affectedRows; // -1 when not an affected-row count
    final boolean truncated;
    final Duration duration;
    final Instant at;
    ActionRows rowsData; // kept for the last 20 row-returning actions; null when evicted or none
    String warnings; // the server's warnings of a statement that ran, one a line, or null
    boolean autoApproved; // approved by the connection's YOLO, without asking

    Action(
        int number,
        UUID connectionId,
        String database,
        String tool,
        String statement,
        String outcome,
        int rowCount,
        long affectedRows,
        boolean truncated,
        Duration duration,
        Instant at,
        ActionRows rowsData) {
      this.number = number;
      this.connectionId = connectionId;
      this.database = database;
      this.tool = tool;
      this.statement = statement;
      this.outcome = outcome;
      this.rowCount = rowCount;
      this.affectedRows = affectedRows;
      this.truncated = truncated;
      this.duration = duration;
      this.at = at;
      this.rowsData = rowsData;
    }
  }

  /** One open agent session, independent of the MCP transport revision. */
  static final class AgentSession {
    final int number;
    final String handle;
    final String client;
    // The 2025-11-25 transport that last used its handle, whose end ends it.
    String transportSessionId;
    final Instant openedAt;
    Instant lastActivity;
    int activity;
    final Set<UUID> approvedConnections = new LinkedHashSet<>();
    // Connections whose YOLO ran a query of the session unasked: shown with it, but no consent to
    // its catalog, whose first list_objects or describe still asks.
    final Set<UUID> yoloConnections = new LinkedHashSet<>();
    final Set<UUID> readGrants = new LinkedHashSet<>();
    final Map<AgentQueries.LaneKey, CatalogTree.Session> readLanes = new LinkedHashMap<>();
    final Map<UUID, AgentWrites.WriteSession> writes = new LinkedHashMap<>();
    final List<Action> actions = new ArrayList<>();
    int actionSeq;
    Integer openedAction; // action number whose read-only rows grid is currently open, or null
    AgentRequest activeRequest;
    // Its last requests, for await_approval; older outcomes are let go, so memory stays bounded.
    // Unfinished ones stay addressable, and one waiting at the head does not stop the trimming.
    final Map<Integer, AgentRequest> requests = new LinkedHashMap<>() {
      @Override
      protected boolean removeEldestEntry(Map.Entry<Integer, AgentRequest> eldest) {
        trimRequests();
        return false;
      }
    };

    void trimRequests() {
      var it = requests.values().iterator();
      while (requests.size() > KEPT_REQUESTS && it.hasNext()) {
        if (it.next().state == RequestState.DONE) {
          it.remove();
        }
      }
    }

    AgentSession(int number, String handle, String client, String transportSessionId, Instant now) {
      this.number = number;
      this.handle = handle;
      this.client = client;
      this.transportSessionId = transportSessionId;
      this.openedAt = now;
      this.lastActivity = now;
    }

    AgentWrites.WriteSession writeSession(UUID connectionId) {
      return writes.get(connectionId);
    }

    AgentWrites.WriteSession writeSessionOrCreate(UUID connectionId, boolean documents) {
      return writes.computeIfAbsent(
          connectionId, id -> new AgentWrites.WriteSession(id, documents));
    }

    boolean hasTransactionAtStake() {
      for (var ws : writes.values()) {
        if (ws.atStake()) {
          return true;
        }
      }
      return false;
    }

    boolean hasTransactionAtStake(UUID connectionId) {
      var ws = writes.get(connectionId);
      return ws != null && ws.atStake();
    }

    int openTransactionCount() {
      int n = 0;
      for (var ws : writes.values()) {
        if (ws.atStake()) {
          n++;
        }
      }
      return n;
    }

    void addAction(Action action) {
      actions.add(action);
      if (action.rowsData != null) {
        trimRowResults();
      }
      while (actions.size() > MAX_ACTIONS) {
        var dropped = actions.removeFirst();
        if (openedAction != null && openedAction == dropped.number) {
          openedAction = null;
        }
      }
    }

    private void trimRowResults() {
      int kept = 0;
      for (int i = actions.size() - 1; i >= 0; i--) {
        var each = actions.get(i);
        if (each.rowsData != null) {
          kept++;
          if (kept > MAX_KEPT_ROW_RESULTS) {
            each.rowsData = null;
            if (openedAction != null && openedAction == each.number) {
              openedAction = null;
            }
          }
        }
      }
    }

    /** The most recent matching query or execute action with the same connection, db, and SQL. */
    Action lastMatchingAction(
        String tool, UUID connectionId, String database, String maskedStatement) {
      if (maskedStatement == null) {
        return null;
      }
      for (int i = actions.size() - 1; i >= 0; i--) {
        var each = actions.get(i);
        if (tool.equals(each.tool)
            && connectionId.equals(each.connectionId)
            && Objects.equals(database, each.database)
            && maskedStatement.equals(each.statement)
            && !UNSENT.contains(each.outcome)) {
          return each;
        }
      }
      return null;
    }
  }

  /** One request made by an agent session: waiting for approval, connecting, running, or done. */
  static final class AgentRequest {
    final int number;
    final AgentSession session;
    final UUID connectionId;
    final RequestKind kind;
    final AgentCatalog.Operation operation; // non-null for USE_CONNECTION / CATALOG
    final String database; // requested database for QUERY / EXECUTE, or pinned db for COMMIT
    final String statement; // raw SQL for QUERY / EXECUTE (sent byte-for-byte, never shown in UI)
    final String maskedStatement; // password-masked SQL for card, repeat check, and history
    // A MongoDB QUERY / EXECUTE read once: what its card shows is what its lane sends.
    Script.Parsed parsed;
    final int maxRows; // for QUERY
    final String transportSessionId;
    final String transportRequestId;
    final Instant createdAt;
    final Instant expiresAt;
    final CompletableFuture<McpTools.ToolResult> outcome = new CompletableFuture<>();
    final CodeEditor.State editor = new CodeEditor.State().readOnly(true);
    RequestState state;
    String rejectReason = "";
    boolean grantReads;
    boolean autoApproved; // approved by the connection's YOLO, without asking
    Instant startedAt;
    Lane.Asked runningRead;
    Lane.Stoppable runningWrite;
    boolean timedOut;
    AgentQueries.LaneKey laneKey; // a query's lane, which a stop retires
    List<String> commitStatements = List.of(); // snapshot shown on a COMMIT card
    int commitVersion; // write session statementVersion when the COMMIT card was built
    boolean commitChanged; // true if a statement was added while waiting and the card asks again

    AgentRequest(
        int number,
        AgentSession session,
        UUID connectionId,
        RequestKind kind,
        AgentCatalog.Operation operation,
        String database,
        String statement,
        String maskedStatement,
        int maxRows,
        String transportSessionId,
        String transportRequestId,
        Instant now,
        Instant expiresAt,
        RequestState state) {
      this.number = number;
      this.session = session;
      this.connectionId = connectionId;
      this.kind = kind;
      this.operation = operation;
      this.database = database;
      this.statement = statement;
      this.maskedStatement = maskedStatement;
      this.maxRows = maxRows;
      this.transportSessionId = transportSessionId;
      this.transportRequestId = transportRequestId;
      this.createdAt = now;
      this.expiresAt = expiresAt;
      this.state = state;
    }

    // The database the statement runs on as far as it names it: getSiblingDB's, else the tool's.
    String targetDatabase() {
      var named = AgentQueries.namedDatabase(parsed);
      return named != null ? named : database;
    }
  }

  // What a start read and opened; failure where the listener did not open, its token read all the
  // same.
  private record Started(
      String token, McpServer.Handle handle, McpProtocol protocol, IOException failure) {}

  private record AwaitKey(String transportSessionId, String transportRequestId) {}

  private record Submitted(
      McpTools.ToolResult immediate,
      int requestNumber,
      CompletableFuture<McpTools.ToolResult> waitFuture,
      AwaitKey awaitKey) {
    static Submitted of(McpTools.ToolResult immediate) {
      return new Submitted(immediate, 0, null, null);
    }
  }

  private final TokenStore tokenStore;
  Callable<String> rotate; // writes a new token for Regenerate; tests hold it at a gate
  private final McpServer.Starter starter; // null in --script runs and default tests

  private final String serverVersion;
  Clock clock = Clock.systemUTC(); // replaceable in tests without Thread.sleep
  Duration waitBound = DEFAULT_WAIT_BOUND; // replaceable in tests for fast timeout coverage
  Duration queryTimeout = AgentQuery.STATEMENT_TIMEOUT; // replaceable in tests
  private final AtomicReference<String> token = new AtomicReference<>();
  private final Set<CompletableFuture<?>> inFlight = ConcurrentHashMap.newKeySet();
  private final Map<AwaitKey, CompletableFuture<McpTools.ToolResult>> awaitWaiters =
      new ConcurrentHashMap<>();
  private McpServer.Handle server;
  // Done once the last start has settled and the listeners before it are closed, off the app's
  // thread; the next start waits for it before it binds, so that starts and closes never overlap.
  private CompletableFuture<Void> settled = CompletableFuture.completedFuture(null);
  private McpProtocol protocol;
  // The tools of the server that runs: a call that came in through another server's has outlived
  // it and does nothing, also where the next server took the same token.
  private McpTools listener;
  private McpProtocol directProtocol;
  private boolean running;
  private boolean busy;
  private int generation;
  private String error;
  private final List<AgentSession> sessions = new ArrayList<>();
  private final List<AgentRequest> waiting = new ArrayList<>();
  private final List<AgentRequest> connecting = new ArrayList<>();
  private final Set<UUID> pausedConnections = new HashSet<>();
  private int sessionSeq;
  private int requestSeq;
  private boolean rotationFailed; // the last Regenerate failed; Try again regenerates
  private boolean rotating; // Regenerate writes a token
  private boolean ready;

  Agents(Path folder, McpServer.Starter starter, String serverVersion) {
    this.tokenStore = new TokenStore(folder);
    this.rotate = tokenStore::regenerate;
    this.starter = starter;
    this.serverVersion = serverVersion;
  }

  boolean running() {
    return running;
  }

  // Also while Regenerate writes: one write at a time, and no Try again meanwhile.
  boolean busy() {
    return busy || rotating;
  }

  /** Whether Regenerate is writing a token, which Exit waits for. */
  boolean rotating() {
    return rotating;
  }

  String error() {
    return error;
  }

  boolean hasToken() {
    return token.get() != null;
  }

  /** Never returns the real token; safe for UI text and element trees. */
  String maskedToken() {
    return token.get() == null ? "Not created yet" : MASKED_TOKEN;
  }

  List<AgentSession> sessions() {
    return List.copyOf(sessions);
  }

  List<AgentRequest> waitingRequests() {
    return List.copyOf(waiting);
  }

  /** Called once {@code settings.json} has been read (or defaulted). */
  void settingsReady(State s) {
    ready = true;
    if (s.settings.mcpServer()) {
      startServer(s);
    } else {
      loadExistingToken(s);
    }
  }

  /** Reacts to a change of {@code mcpServer} or {@code mcpPort} after settings are ready. */
  void settingsChanged(State s, Settings was, Settings now) {
    if (!ready) {
      return;
    }
    if (was.mcpServer() && !now.mcpServer()) {
      stopServer(s);
    } else if (!was.mcpServer() && now.mcpServer()) {
      startServer(s);
    } else if (now.mcpServer() && was.mcpAllInterfaces() != now.mcpAllInterfaces()) {
      stopServer(s);
      startServer(s);
    } else if (now.mcpServer() && !Objects.equals(was.mcpPort(), now.mcpPort())) {
      if (server != null && Objects.equals(server.port(), now.mcpPort())) {
        return; // we just stored the newly assigned free port
      }
      stopServer(s);
      startServer(s);
    }
  }

  /** Retries starting the MCP server after a start failure (for example once the port is free). */
  void retry(State s) {
    if (busy()) {
      return;
    }
    if (rotationFailed) {
      regenerateToken(s); // also with the server off, which then stays off
    } else if (s.settings.mcpServer() && !running) {
      startServer(s);
    }
  }

  private void loadExistingToken(State s) {
    if (s.app == null) {
      return;
    }
    var store = tokenStore;
    int gen = generation;
    s.app.background(
        "read MCP token",
        store::loadExisting,
        loaded -> {
          // Not after a start, which sets the token it read, or a Regenerate, which retires it.
          if (loaded != null && gen == generation && token.get() == null) {
            token.set(loaded);
          }
        },
        _ -> {
          // Checked and reported when the user turns the server on.
        });
  }

  private void startServer(State s) {
    if (rotating) {
      busy = true; // it would read the token Regenerate retires: it starts once that is written
      return;
    }
    if (rotationFailed) {
      regenerateToken(s); // a token asked to be replaced is not taken back into use; it starts
      return;
    }
    closeSocket();
    error = null;
    busy = true;
    int gen = ++generation;
    int requestedPort = s.settings.mcpPort() == null ? 0 : s.settings.mcpPort();
    boolean allInterfaces = s.settings.mcpAllInterfaces();
    var store = tokenStore;
    var serverStarter = starter;
    var previous = settled;
    var mine = new CompletableFuture<Void>();
    settled = mine;
    listener = serverStarter == null ? null : postedTools(s);
    var posted =
        listener == null ? null : new McpProtocol(serverVersion, listener, clock, IDLE_TIMEOUT);
    s.app.background(
        "start MCP server",
        () -> {
          previous.join();
          var loadedToken = store.loadOrCreate();
          if (serverStarter == null) {
            return new Started(loadedToken, null, null, null);
          }
          try {
            var handle = serverStarter.start(requestedPort, allInterfaces, token::get, posted);
            return new Started(loadedToken, handle, posted, null);
          } catch (IOException e) {
            return new Started(loadedToken, null, null, e);
          }
        },
        started -> {
          if (started.failure() == null) {
            onStarted(s, gen, started, mine);
          } else {
            mine.complete(null);
            onStartFailed(gen, requestedPort, started.failure(), started.token());
          }
        },
        failed -> {
          mine.complete(null);
          onStartFailed(gen, requestedPort, failed, null);
        });
  }

  private void onStarted(State s, int gen, Started started, CompletableFuture<Void> mine) {
    // Exit closes a server started while it asks, or before it stops the server.
    if (gen != generation || !s.settings.mcpServer()) {
      if (gen == generation) {
        listener = null; // its server closes unused; a newer start or stop has set its own
        busy = false;
      }
      if (started.handle() != null) {
        CompletableFuture.runAsync(started.handle()::close, Thread.ofVirtual()::start)
            .whenComplete((_, _) -> mine.complete(null));
      } else {
        mine.complete(null);
      }
      return;
    }
    mine.complete(null);
    busy = false;
    running = true;
    error = null;
    token.set(started.token());
    server = started.handle();
    protocol = started.protocol();
    ensureDirectProtocol(s);
    if (started.handle() != null && s.settings.mcpPort() == null) {
      s.choose(s.settings.withMcpPort(started.handle().port()));
    }
  }

  private void onStartFailed(int gen, int requestedPort, Exception failed, String loaded) {
    if (gen != generation) {
      return;
    }
    if (loaded != null) {
      token.set(loaded); // shown and copied while the port is taken
    }
    busy = false;
    running = false;
    server = null;
    protocol = null;
    listener = null;
    error = startErrorMessage(requestedPort, failed);
  }

  private static String startErrorMessage(int requestedPort, Exception failed) {
    if (requestedPort > 0 && isBindException(failed)) {
      return "Port " + requestedPort + " is already in use. The server is off.";
    }
    return State.messageOf(failed);
  }

  private static boolean isBindException(Throwable t) {
    for (var current = t; current != null; current = current.getCause()) {
      if (current instanceof BindException) {
        return true;
      }
    }
    return false;
  }

  /** Stops the MCP server and ends every active agent session, closing their read lanes. */
  void stopServer(State s) {
    ++generation;
    busy = false;
    running = false;
    error = null;
    endAllSessions(s, "The MCP server was turned off.");
    clearTransportSessions();
    closeSocket();
    cancelInFlight();
  }

  /** Called on Exit from {@link State#endSessions()} so Exit waits for agent read lanes to close. */
  void endSessions(State s) {
    endAllSessions(s, "HooriDB is closing.");
  }

  /** Called on Exit from {@link State#closeAll()}. */
  void stop(State s) {
    stopServer(s);
  }

  /**
   * Asks via {@link Guard} before a settings change turns the MCP server off or restarts it on
   * another port while any agent transaction is open or possibly open. Returns {@code true} when
   * the change waits on the question (the caller must not apply {@code now} yet).
   */
  boolean guardSettings(State s, Settings was, Settings now) {
    if (!ready || !was.mcpServer()) {
      return false;
    }
    boolean turnsOff = !now.mcpServer();
    boolean portChanged = !Objects.equals(was.mcpPort(), now.mcpPort())
        && !(server != null && Objects.equals(server.port(), now.mcpPort()));
    boolean bindChanged = was.mcpAllInterfaces() != now.mcpAllInterfaces();
    if (!turnsOff && !portChanged && !bindChanged) {
      return false;
    }
    String what = turnsOff ? "the MCP server turns off" : "the MCP server restarts";
    boolean portAsked = !Objects.equals(was.mcpPort(), now.mcpPort());
    // Only what was asked of the server, onto the settings as they are once answered.
    return s.guard.asks(s, SERVER_OFF_ACT, what, List.of(this), () -> {
      var next = s.settings;
      if (turnsOff) {
        next = next.withMcpServer(false);
      }
      if (portAsked) {
        next = next.withMcpPort(now.mcpPort());
      }
      if (bindChanged) {
        next = next.withMcpAllInterfaces(now.mcpAllInterfaces());
      }
      s.choose(next);
    });
  }

  /**
   * Ends every agent session and transport session, generates a fresh 256-bit owner-only token off
   * the app's thread, and updates the live server token; asks first while any agent transaction is
   * open or possibly open.
   */
  void regenerateToken(State s) {
    if (rotating) {
      return; // one write at a time, so that the file and the server keep the same token
    }
    if (s.guard.asks(
        s,
        REGENERATE_ACT,
        "the MCP token is regenerated",
        List.of(this),
        () -> regenerateToken(s))) {
      return;
    }
    token.set(null); // the old token opens nothing while the new one is written
    endAllSessions(s, "The MCP token was regenerated.");
    cancelInFlight();
    clearTransportSessions();
    error = null;
    busy = true;
    ++generation; // a start under way reads the token retired
    rotating = true;
    var write = rotate;
    s.app.background(
        "regenerate MCP token",
        write,
        fresh -> {
          rotating = false;
          busy = false;
          rotationFailed = false;
          token.set(fresh);
          s.tell(Callout.Kind.SUCCESS, "Regenerated the MCP token");
          // Also a start asked for meanwhile, which reads the new token from its file.
          if (s.settings.mcpServer() && !running) {
            startServer(s);
          }
          s.settled(); // an Exit waits for the write
        },
        failed -> {
          rotating = false;
          // The retired token may be left in its file where that could not be deleted: no start
          // reads it, also one asked for meanwhile; Try again regenerates first.
          stopServer(s);
          rotationFailed = true;
          error = State.messageOf(failed);
          s.tell(
              Callout.Kind.DANGER,
              "Could not regenerate the MCP token",
              Toasts.options().text(error));
          s.settled();
        });
  }

  // Guard.Guarded: open or possibly open agent transactions across all sessions.

  @Override
  public UUID connectionId() {
    return null;
  }

  @Override
  public boolean on(UUID id) {
    return id != null && hasTransactionAtStake(id);
  }

  @Override
  public boolean atStake(Guard.Scope scope) {
    return scope != Guard.Scope.CHANGES && hasTransactionAtStake();
  }

  @Override
  public void show(State s) {
    AgentsTab.show(s);
  }

  @Override
  public El question(State s) {
    return AgentsTab.question(s, this);
  }

  /** Whether any agent session holds an open or possibly open transaction (or running write). */
  boolean hasTransactionAtStake() {
    for (var session : sessions) {
      if (session.hasTransactionAtStake()) {
        return true;
      }
    }
    return false;
  }

  /** Whether any agent session holds an open or possibly open transaction on {@code id}. */
  boolean hasTransactionAtStake(UUID id) {
    for (var session : sessions) {
      if (session.hasTransactionAtStake(id)) {
        return true;
      }
    }
    return false;
  }

  /** Total number of open or possibly open agent transactions across all sessions. */
  int openTransactionCount() {
    int count = 0;
    for (var session : sessions) {
      count += session.openTransactionCount();
    }
    return count;
  }

  /** Count of open or possibly open transactions within {@code scope} (or all when null). */
  int openTransactionCount(Set<UUID> scope) {
    int count = 0;
    for (var session : sessions) {
      for (var ws : session.writes.values()) {
        if (ws.atStake() && (scope == null || scope.contains(ws.connectionId))) {
          count++;
        }
      }
    }
    return count;
  }

  /** Whether any SQL write, commit, or rollback is currently running within {@code scope}. */
  boolean hasRunningWrite(Set<UUID> scope) {
    for (var session : sessions) {
      for (var ws : session.writes.values()) {
        if (!ws.documents && ws.busy() && (scope == null || scope.contains(ws.connectionId))) {
          return true;
        }
      }
    }
    return false;
  }

  /**
   * The connection ids affected by a {@link Guard} owner, or empty when the act affects all
   * connections (Exit, turning the MCP server off, Regenerate).
   */
  static Optional<Set<UUID>> scopeOf(State s, Object owner) {
    if (owner == Guard.EXIT || SERVER_OFF_ACT.equals(owner) || REGENERATE_ACT.equals(owner)) {
      return Optional.empty();
    }
    if (owner instanceof Guard.Act(var _, var target)) {
      if (target instanceof UUID id) {
        var folder = s.folder(id);
        if (folder != null) {
          return Optional.of(
              folder.connections().stream().map(ConnectionProfile::id).collect(Collectors.toSet()));
        }
        return Optional.of(Set.of(id));
      }
      if (target instanceof ConnectionDialog dialog) {
        return Optional.of(Set.of(dialog.connectionId()));
      }
    }
    return Optional.empty();
  }

  /**
   * User confirmed the Guard question: reject undispatched waiting/connecting requests in scope,
   * lock out new requests, let running writes settle, roll back and close affected write sessions,
   * and continue the guarded act once all rollbacks succeed.
   */
  void confirmGuard(State s, Guard.Pending.Question asked) {
    var scope = scopeOf(s, asked.owner()).orElse(null);
    rejectPendingInScope(s, scope, "The operation was cancelled by HooriDB.");
    s.guard.pending =
        new Guard.Pending.Locked(asked.owner(), "Rolling back agent transactions", scope);
    var affected = takeAtStake(scope);
    if (affected.isEmpty()) {
      s.guard.drop(asked.owner());
      asked.then().run();
      return;
    }
    // Exit already waits for s.closing() within State.EXIT_SECONDS and stays open on failure
    // notices; start the rollbacks (each holding s.closing()) and let State.close() bound them.
    if (asked.owner() == Guard.EXIT) {
      for (var ws : affected) {
        AgentWrites.rollBackAndClose(s, ws, null);
      }
      s.guard.drop(asked.owner());
      asked.then().run();
      return;
    }
    var remaining = new AtomicInteger(affected.size());
    var failed = new AtomicBoolean();
    for (var ws : affected) {
      AgentWrites.rollBackAndClose(s, ws, ok -> {
        if (!Boolean.TRUE.equals(ok)) {
          failed.set(true);
        }
        if (remaining.decrementAndGet() == 0) {
          rolledBack(s, asked, failed.get());
        }
      });
    }
  }

  /** Takes out of their sessions the write sessions in scope (all where null) with work at stake. */
  private List<AgentWrites.WriteSession> takeAtStake(Set<UUID> scope) {
    var affected = new ArrayList<AgentWrites.WriteSession>();
    for (var session : sessions) {
      for (var ws : List.copyOf(session.writes.values())) {
        if (ws.atStake() && (scope == null || scope.contains(ws.connectionId))) {
          affected.add(ws);
          session.writes.remove(ws.connectionId);
        }
      }
    }
    return affected;
  }

  private static void rolledBack(State s, Guard.Pending.Question asked, boolean failed) {
    s.guard.drop(asked.owner());
    if (failed) {
      s.tell(
          Callout.Kind.DANGER,
          "Agent rollback failed",
          Toasts.options()
              .text("Rolling back an agent transaction failed. See Notices.")
              .action("Open Notices", () -> s.panel = Frame.NOTICES_PANEL));
    } else {
      asked.then().run();
    }
  }

  private void rejectPendingInScope(State s, Set<UUID> scope, String reason) {
    for (var req : List.copyOf(waiting)) {
      if (scope == null || scope.contains(req.connectionId)) {
        waiting.remove(req);
        recordAction(s, req, OUTCOME_WITHDRAWN, -1, -1, false, Duration.ZERO, null);
        finishRequest(s, req, McpTools.ToolResult.error(reason));
      }
    }
    for (var req : List.copyOf(connecting)) {
      if (scope == null || scope.contains(req.connectionId)) {
        connecting.remove(req);
        recordAction(s, req, OUTCOME_WITHDRAWN, -1, -1, false, Duration.ZERO, null);
        finishRequest(s, req, McpTools.ToolResult.error(reason));
      }
    }
  }

  /** Ends one agent session when the user presses End in the Agents tab. */
  void endSessionByUser(State s, String handle) {
    var session = findSession(handle);
    if (session != null) {
      removeSession(s, session, "Session ended by user.");
    }
  }

  /** Ends every waiting request whose 10-minute approval window has elapsed. */
  void expireRequests() {
    var now = clock.instant();
    for (var req : List.copyOf(waiting)) {
      if (!now.isBefore(req.expiresAt)) {
        waiting.remove(req);
        recordAction(req, OUTCOME_EXPIRED, -1, -1, false, Duration.ZERO, null);
        finishRequest(null, req, McpTools.ToolResult.error(REQUEST_EXPIRED));
      }
    }
  }

  /**
   * Ends every agent session that has been idle for at least {@link #IDLE_TIMEOUT} with no active
   * request and no open or possibly open transaction.
   */
  void pruneIdle(State s) {
    expireRequests();
    var cutoff = clock.instant().minus(IDLE_TIMEOUT);
    for (var session : List.copyOf(sessions)) {
      if (!hasActiveRequest(session)
          && !session.hasTransactionAtStake()
          && !session.lastActivity.isAfter(cutoff)) {
        removeSession(s, session, "Session expired after 10 minutes idle.");
      }
    }
  }

  private boolean hasActiveRequest(AgentSession session) {
    if (session.activeRequest != null) {
      return true;
    }
    for (var req : waiting) {
      if (req.session == session) {
        return true;
      }
    }
    for (var req : connecting) {
      if (req.session == session) {
        return true;
      }
    }
    return false;
  }

  private AgentRequest findActiveRequest(AgentSession session) {
    if (session.activeRequest != null) {
      return session.activeRequest;
    }
    for (var req : waiting) {
      if (req.session == session) {
        return req;
      }
    }
    for (var req : connecting) {
      if (req.session == session) {
        return req;
      }
    }
    return null;
  }

  /** Pauses taking and dispatching agent requests for a connection until {@link #resume}. */
  void pause(UUID connectionId) {
    pausedConnections.add(connectionId);
  }

  /** Resumes taking and dispatching agent requests for a connection after a cancelled pause. */
  void resume(UUID connectionId) {
    pausedConnections.remove(connectionId);
  }

  /** Whether all agent requests are currently paused (Exit, server off, Regenerate, global lock). */
  boolean allPaused(State s) {
    return switch (s.guard.pending) {
      case null -> false;
      case Guard.Pending.Locked locked -> locked.scope() == null;
      case Guard.Pending.Question q -> scopeOf(s, q.owner()).isEmpty();
    };
  }

  /** Whether agent requests for {@code id} are currently paused by a guard, disconnect, or pause. */
  boolean isPaused(State s, UUID id) {
    if (allPaused(s) || pausedConnections.contains(id)) {
      return true;
    }
    if (s.catalog.disconnecting != null
        && id.equals(s.catalog.disconnecting.profile().id())) {
      return true;
    }
    return guardPauses(s, id);
  }

  private static boolean guardPauses(State s, UUID id) {
    return switch (s.guard.pending) {
      case null -> false;
      case Guard.Pending.Locked locked ->
        locked.scope() == null || locked.scope().contains(id);
      case Guard.Pending.Question q -> questionPauses(s, q, id);
    };
  }

  private static boolean questionPauses(State s, Guard.Pending.Question q, UUID id) {
    var scope = scopeOf(s, q.owner()).orElse(null);
    if (scope == null || scope.contains(id)) {
      return true;
    }
    return !(q.tab() instanceof Agents) && q.tab().on(id);
  }

  /**
   * Revokes a connection across every agent session: rejects its waiting requests unsent, cancels
   * any running read, closes its read lanes, rolls back and closes any write session (letting a
   * running write settle first), and ends its approved use and read grant so the next call asks
   * again.
   */
  void revoke(State s, UUID connectionId, String reason) {
    pausedConnections.remove(connectionId);
    withdraw(s, waiting, connectionId, reason);
    withdraw(s, connecting, connectionId, reason);
    boolean lost = "The connection was lost.".equals(reason);
    for (var session : sessions) {
      revokeIn(s, session, connectionId, reason, lost);
    }
  }

  /** Finishes with {@code reason} and takes out of {@code requests} those of the connection. */
  private void withdraw(State s, List<AgentRequest> requests, UUID connectionId, String reason) {
    for (var req : List.copyOf(requests)) {
      if (connectionId.equals(req.connectionId)) {
        requests.remove(req);
        finishRequest(s, req, McpTools.ToolResult.error(reason));
      }
    }
  }

  private void revokeIn(
      State s, AgentSession session, UUID connectionId, String reason, boolean lost) {
    session.approvedConnections.remove(connectionId);
    session.yoloConnections.remove(connectionId);
    session.readGrants.remove(connectionId);
    AgentQueries.closeForConnection(s, session.readLanes, connectionId);
    var ws = session.writes.remove(connectionId);
    if (ws != null) {
      if (lost) {
        AgentWrites.closeWithoutRollback(s, ws);
      } else {
        AgentWrites.rollBackAndClose(s, ws, null);
      }
    }
    var active = session.activeRequest;
    if (active != null
        && connectionId.equals(active.connectionId)
        && active.kind != RequestKind.EXECUTE
        && active.kind != RequestKind.COMMIT) {
      if (active.state == RequestState.RUNNING) { // it was sent: the tab keeps its end
        recordAction(s, active, OUTCOME_REVOKED, -1, -1, false, elapsed(active), null);
      }
      cancelRunningRead(active);
      finishRequest(s, active, McpTools.ToolResult.error(reason));
    }
    // What it read and the agent has not fetched yet is no more to be had; why it failed still
    // is, and so is what a write, commit or rollback came to, which the agent must learn.
    session
        .requests
        .values()
        .removeIf(r -> connectionId.equals(r.connectionId)
            && r.kind != RequestKind.EXECUTE
            && r.kind != RequestKind.COMMIT
            && r.outcome.isDone()
            && !r.outcome.join().isError());
  }

  /** The connection's Live was replaced, as by Try again: its agents' sessions roll back and close. */
  void closeLanes(State s, UUID connectionId) {
    for (var session : sessions) {
      AgentQueries.closeForConnection(s, session.readLanes, connectionId);
      var ws = session.writes.remove(connectionId);
      if (ws != null) {
        AgentWrites.rollBackAndClose(s, ws, null);
      }
    }
  }

  /**
   * Called by {@link State#put} with a profile's old and new forms: a change that reaches another
   * server or database ends its use by agents, and so does lowering its Agents.
   */
  void profileChanged(
      State s, ConnectionProfile old, ConnectionProfile now, boolean keepConnected) {
    if (old == null) {
      return;
    }
    if (!keepConnected) {
      revoke(s, now.id(), "The connection was changed.");
    } else if (now.agentAccess().ordinal() < old.agentAccess().ordinal()) {
      revoke(s, now.id(), "The connection's agent access was lowered.");
    }
    if (now.agentAutoApprove() && !old.agentAutoApprove()) {
      for (var req : List.copyOf(waiting)) {
        if (now.id().equals(req.connectionId)) {
          autoApprove(s, req);
        }
      }
    }
  }

  /** Called by {@link State#connected(UUID)} when a connection finishes connecting. */
  void connected(State s, UUID connectionId) {
    for (var req : List.copyOf(connecting)) {
      if (!connectionId.equals(req.connectionId)) {
        continue;
      }
      connecting.remove(req);
      var profile = s.profile(connectionId);
      if (!sessions.contains(req.session)
          || profile == null
          || profile.agentAccess() == AgentAccess.OFF) {
        finishRequest(s, req, McpTools.ToolResult.error(UNKNOWN_CONNECTION));
      } else if ((req.kind == RequestKind.EXECUTE || req.kind == RequestKind.COMMIT)
          && !allowsWrites(profile)) {
        finishRequest(s, req, McpTools.ToolResult.error(READ_ONLY_CONNECTION));
      } else if (isPaused(s, connectionId)) {
        // The connection is being changed or ended: nothing is read; the agent asks again later.
        finishRequest(s, req, McpTools.ToolResult.error(CONNECTION_BUSY));
      } else {
        approveConnected(s, req);
      }
    }
  }

  /** Called by {@link State#unconnected(UUID)} when connecting fails or is cancelled. */
  void unconnected(State s, UUID connectionId) {
    for (var req : List.copyOf(connecting)) {
      if (connectionId.equals(req.connectionId)) {
        connecting.remove(req);
        recordAction(s, req, OUTCOME_FAILED, -1, -1, false, Duration.ZERO, null);
        finishRequest(s, req, McpTools.ToolResult.error(connectFailureMessage(s, connectionId)));
      }
    }
  }

  /** Hands an HTTP POST directly to the protocol dispatcher on the app's thread (for app tests). */
  McpResponse dispatchPost(State s, Map<String, List<String>> headers, byte[] body) {
    if (!running) {
      return McpResponse.empty(503);
    }
    ensureDirectProtocol(s);
    var res = directProtocol.handlePost(headers, body);
    if (s.app != null) {
      s.app.invalidate();
    }
    return res;
  }

  /** Hands an HTTP DELETE directly to the protocol dispatcher on the app's thread (for app tests). */
  McpResponse dispatchDelete(State s, Map<String, List<String>> headers) {
    if (!running) {
      return McpResponse.empty(503);
    }
    ensureDirectProtocol(s);
    var res = directProtocol.handleDelete(headers);
    if (s.app != null) {
      s.app.invalidate();
    }
    return res;
  }

  /** Hands an HTTP GET directly to the protocol dispatcher on the app's thread (for app tests). */
  McpResponse dispatchGet(State s) {
    if (!running) {
      return McpResponse.empty(503);
    }
    ensureDirectProtocol(s);
    return directProtocol.handleGet();
  }

  private void ensureDirectProtocol(State s) {
    if (directProtocol == null) {
      directProtocol = new McpProtocol(serverVersion, directTools(s), clock, IDLE_TIMEOUT);
    }
  }

  private void clearTransportSessions() {
    if (protocol != null) {
      protocol.clearTransportSessions();
    }
    if (directProtocol != null) {
      directProtocol.clearTransportSessions();
    }
  }

  private void closeSocket() {
    if (server != null) {
      settled = settled.thenRunAsync(server::close, Thread.ofVirtual()::start);
      server = null;
    }
    protocol = null;
    listener = null;
  }

  private void cancelInFlight() {
    for (var future : inFlight) {
      future.completeExceptionally(new IllegalStateException("MCP server stopped"));
    }
    inFlight.clear();
    for (var waiter : awaitWaiters.values()) {
      waiter.complete(McpTools.ToolResult.error(SERVER_OFF_ERROR));
    }
    awaitWaiters.clear();
  }

  private McpTools directTools(State s) {
    return new McpTools() {
      @Override
      public ToolResult openSession(String client, String transportSessionId) {
        return handleOpenSession(s, client, transportSessionId);
      }

      @Override
      public ToolResult endSession(String session) {
        return handleEndSession(s, session);
      }

      @Override
      public ToolResult listConnections() {
        return handleListConnections(s);
      }

      @Override
      public ToolResult listObjects(
          String session,
          String connection,
          String database,
          String schema,
          String transportSessionId,
          String transportRequestId) {
        return runDirect(() -> submitCatalogRequest(
            s,
            session,
            connection,
            new AgentCatalog.Operation.ListObjects(database, schema),
            transportSessionId,
            transportRequestId));
      }

      @Override
      public ToolResult describe(
          String session,
          String connection,
          String database,
          String schema,
          String table,
          String transportSessionId,
          String transportRequestId) {
        return runDirect(() -> submitCatalogRequest(
            s,
            session,
            connection,
            new AgentCatalog.Operation.Describe(database, schema, table),
            transportSessionId,
            transportRequestId));
      }

      @Override
      public ToolResult query(
          String session,
          String connection,
          String database,
          String statement,
          int maxRows,
          String transportSessionId,
          String transportRequestId) {
        return runDirect(() -> submitQueryRequest(
            s,
            session,
            connection,
            database,
            statement,
            maxRows,
            transportSessionId,
            transportRequestId));
      }

      @Override
      public ToolResult execute(
          String session,
          String connection,
          String database,
          String statement,
          String transportSessionId,
          String transportRequestId) {
        return runDirect(() -> submitExecuteRequest(
            s, session, connection, database, statement, transportSessionId, transportRequestId));
      }

      @Override
      public ToolResult commit(
          String session, String connection, String transportSessionId, String transportRequestId) {
        return runDirect(() ->
            submitCommitRequest(s, session, connection, transportSessionId, transportRequestId));
      }

      @Override
      public ToolResult rollback(
          String session, String connection, String transportSessionId, String transportRequestId) {
        return runDirect(() ->
            submitRollbackRequest(s, session, connection, transportSessionId, transportRequestId));
      }

      @Override
      public ToolResult awaitApproval(
          String session, int request, String transportSessionId, String transportRequestId) {
        return runDirect(
            () -> submitAwaitApproval(s, session, request, transportSessionId, transportRequestId));
      }

      @Override
      public void transportSessionEnded(String transportSessionId) {
        handleTransportSessionEnded(s, transportSessionId);
      }

      @Override
      public void requestCancelled(String transportSessionId, String requestId) {
        handleRequestCancelled(s, transportSessionId, requestId);
      }
    };
  }

  private McpTools postedTools(State s) {
    return new McpTools() {
      @Override
      public ToolResult openSession(String client, String transportSessionId) {
        return onAppThread(s, this, () -> handleOpenSession(s, client, transportSessionId));
      }

      @Override
      public ToolResult endSession(String session) {
        return onAppThread(s, this, () -> handleEndSession(s, session));
      }

      @Override
      public ToolResult listConnections() {
        return onAppThread(s, this, () -> handleListConnections(s));
      }

      @Override
      public ToolResult listObjects(
          String session,
          String connection,
          String database,
          String schema,
          String transportSessionId,
          String transportRequestId) {
        return runWaitable(
            s,
            this,
            () -> submitCatalogRequest(
                s,
                session,
                connection,
                new AgentCatalog.Operation.ListObjects(database, schema),
                transportSessionId,
                transportRequestId));
      }

      @Override
      public ToolResult describe(
          String session,
          String connection,
          String database,
          String schema,
          String table,
          String transportSessionId,
          String transportRequestId) {
        return runWaitable(
            s,
            this,
            () -> submitCatalogRequest(
                s,
                session,
                connection,
                new AgentCatalog.Operation.Describe(database, schema, table),
                transportSessionId,
                transportRequestId));
      }

      @Override
      public ToolResult query(
          String session,
          String connection,
          String database,
          String statement,
          int maxRows,
          String transportSessionId,
          String transportRequestId) {
        return runWaitable(
            s,
            this,
            () -> submitQueryRequest(
                s,
                session,
                connection,
                database,
                statement,
                maxRows,
                transportSessionId,
                transportRequestId));
      }

      @Override
      public ToolResult execute(
          String session,
          String connection,
          String database,
          String statement,
          String transportSessionId,
          String transportRequestId) {
        return runWaitable(
            s,
            this,
            () -> submitExecuteRequest(
                s,
                session,
                connection,
                database,
                statement,
                transportSessionId,
                transportRequestId));
      }

      @Override
      public ToolResult commit(
          String session, String connection, String transportSessionId, String transportRequestId) {
        return runWaitable(
            s,
            this,
            () -> submitCommitRequest(
                s, session, connection, transportSessionId, transportRequestId));
      }

      @Override
      public ToolResult rollback(
          String session, String connection, String transportSessionId, String transportRequestId) {
        return runWaitable(
            s,
            this,
            () -> submitRollbackRequest(
                s, session, connection, transportSessionId, transportRequestId));
      }

      @Override
      public ToolResult awaitApproval(
          String session, int request, String transportSessionId, String transportRequestId) {
        return runWaitable(
            s,
            this,
            () -> submitAwaitApproval(s, session, request, transportSessionId, transportRequestId));
      }

      @Override
      public void transportSessionEnded(String transportSessionId) {
        onAppThread(s, this, () -> {
          handleTransportSessionEnded(s, transportSessionId);
          return Boolean.TRUE;
        });
      }

      @Override
      public void requestCancelled(String transportSessionId, String requestId) {
        onAppThread(s, this, () -> {
          handleRequestCancelled(s, transportSessionId, requestId);
          return Boolean.TRUE;
        });
      }
    };
  }

  private static McpTools.ToolResult runDirect(Supplier<Submitted> submit) {
    var sub = submit.get();
    if (sub.immediate() != null) {
      return sub.immediate();
    }
    if (sub.waitFuture().isDone()) {
      return sub.waitFuture().join();
    }
    return pendingResult(sub.requestNumber());
  }

  private McpTools.ToolResult runWaitable(State s, McpTools from, Supplier<Submitted> submit) {
    var sub = onAppThread(s, from, submit);
    if (sub.immediate() != null) {
      return sub.immediate();
    }
    return awaitResult(sub);
  }

  private McpTools.ToolResult awaitResult(Submitted sub) {
    var waiter = new CompletableFuture<McpTools.ToolResult>();
    inFlight.add(waiter);
    sub.waitFuture().whenComplete((result, err) -> {
      if (err != null) {
        waiter.completeExceptionally(err);
      } else {
        waiter.complete(result);
      }
    });
    try {
      long timeoutMillis = Math.max(1L, waitBound.toMillis());
      return waiter.get(timeoutMillis, TimeUnit.MILLISECONDS);
    } catch (TimeoutException _) {
      return pendingResult(sub.requestNumber());
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
      return McpTools.ToolResult.error("Request interrupted.");
    } catch (ExecutionException e) {
      var cause = e.getCause();
      return McpTools.ToolResult.error(
          cause != null && cause.getMessage() != null ? cause.getMessage() : "Request failed.");
    } finally {
      inFlight.remove(waiter);
      if (sub.awaitKey() != null) {
        awaitWaiters.remove(sub.awaitKey(), sub.waitFuture());
      }
    }
  }

  private <T> T onAppThread(State s, McpTools from, Supplier<T> action) {
    var future = new CompletableFuture<T>();
    var credential = McpServer.credential(); // the token the request was let in with
    inFlight.add(future);
    s.app.post(() -> {
      if (future.isDone()) {
        return; // failed meanwhile, as the server stopped or the token was regenerated
      }
      if (from != listener) {
        future.completeExceptionally(
            new IllegalStateException("The MCP server that let this call in has stopped."));
        return;
      }
      if (credential == null || !credential.equals(token.get())) {
        future.completeExceptionally(new IllegalStateException("The MCP token was regenerated."));
        return;
      }
      try {
        future.complete(action.get());
      } catch (RuntimeException e) {
        future.completeExceptionally(e);
      }
    });
    try {
      return future.get();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted while waiting for the app thread", e);
    } catch (ExecutionException e) {
      if (e.getCause() instanceof RuntimeException runtime) {
        throw runtime;
      }
      throw new IllegalStateException("MCP request failed on the app thread", e.getCause());
    } finally {
      inFlight.remove(future);
    }
  }

  private McpTools.ToolResult handleOpenSession(State s, String client, String transportSessionId) {
    pruneIdle(s);
    if (!running) {
      return McpTools.ToolResult.error(SERVER_OFF_ERROR);
    }
    if (allPaused(s)) {
      return McpTools.ToolResult.error(PAUSED_ERROR);
    }
    if (sessions.size() >= MAX_SESSIONS) {
      return McpTools.ToolResult.error(
          "At most " + MAX_SESSIONS + " agent sessions may be open at once. End one first.");
    }
    var bytes = new byte[HANDLE_BYTES];
    RANDOM.nextBytes(bytes);
    var handle = HEX.formatHex(bytes);
    var now = clock.instant();
    var session =
        new AgentSession(++sessionSeq, handle, sanitizeClient(client), transportSessionId, now);
    sessions.add(session);
    scheduleIdleExpiry(s, session);
    return McpTools.ToolResult.ok(McpProtocol.newObject().put("session", handle));
  }

  private McpTools.ToolResult handleEndSession(State s, String handle) {
    pruneIdle(s);
    if (allPaused(s)) {
      return McpTools.ToolResult.error(PAUSED_ERROR);
    }
    var session = findSession(handle);
    if (session == null) {
      return McpTools.ToolResult.error(UNKNOWN_SESSION);
    }
    removeSession(s, session, "Session ended.");
    return McpTools.ToolResult.ok(McpProtocol.newObject().put("ended", true));
  }

  private McpTools.ToolResult handleListConnections(State s) {
    pruneIdle(s);
    var unavailable = workspaceError(s);
    if (unavailable != null) {
      return unavailable;
    }
    var root = McpProtocol.newObject();
    var list = root.putArray("connections");
    for (ConnectionProfile p : s.profiles) {
      if (p.agentAccess() == AgentAccess.OFF) {
        continue;
      }
      var access = p.agentAccess() == AgentAccess.READ_WRITE ? "read_write" : "read_only";
      list.addObject()
          .put("id", p.id().toString())
          .put("name", safeConnectionName(p))
          .put("provider", p.provider().traits().storedName())
          .put("access", access)
          .put("connected", s.catalog.connected(p.id()));
    }
    return McpTools.ToolResult.ok(root);
  }

  private record CheckedCall(
      AgentSession session, ConnectionProfile profile, McpTools.ToolResult error) {}

  private CheckedCall checkSessionAndConnection(
      State s, String sessionHandle, String connectionArg, String transportSessionId) {
    pruneIdle(s);
    var unavailable = workspaceError(s);
    if (unavailable != null) {
      return new CheckedCall(null, null, unavailable);
    }
    var session = findSession(sessionHandle);
    if (session == null) {
      return new CheckedCall(null, null, McpTools.ToolResult.error(UNKNOWN_SESSION));
    }
    attach(session, transportSessionId);
    touch(s, session);
    var profile = exposedProfile(s, connectionArg);
    if (profile == null) {
      return new CheckedCall(null, null, McpTools.ToolResult.error(UNKNOWN_CONNECTION));
    }
    return new CheckedCall(session, profile, null);
  }

  private McpTools.ToolResult checkAvailability(State s, AgentSession session, UUID connectionId) {
    if (isPaused(s, connectionId)) {
      return McpTools.ToolResult.error(
          "The connection is temporarily unavailable while a change, disconnect, or deletion is"
              + " pending. Try again.");
    }
    var active = findActiveRequest(session);
    if (active != null) {
      int existing = active.number;
      return McpTools.ToolResult.error("Another request is already waiting or running (request "
          + existing
          + "). Call await_approval with request "
          + existing
          + " first.");
    }
    return null;
  }

  private static boolean allowsWrites(ConnectionProfile profile) {
    return profile != null
        && !profile.readOnly()
        && profile.agentAccess() == AgentAccess.READ_WRITE;
  }

  private Submitted submitExecuteRequest(
      State s,
      String sessionHandle,
      String connectionArg,
      String database,
      String statement,
      String transportSessionId,
      String transportRequestId) {
    var checked = checkSessionAndConnection(s, sessionHandle, connectionArg, transportSessionId);
    if (checked.error() != null) {
      return Submitted.of(checked.error());
    }
    var profile = checked.profile();
    if (!allowsWrites(profile)) {
      return Submitted.of(McpTools.ToolResult.error(READ_ONLY_CONNECTION));
    }
    var session = checked.session();
    var ws = session.writeSession(profile.id());
    String pinError = AgentWrites.checkDatabasePin(ws, database);
    if (pinError != null) {
      return Submitted.of(McpTools.ToolResult.error(pinError));
    }
    String invalid =
        AgentExecute.validate(statement, profile.provider(), ws != null && ws.hasUncommitted());
    if (invalid != null) {
      return Submitted.of(McpTools.ToolResult.error(invalid));
    }
    var blocked = checkAvailability(s, session, profile.id());
    if (blocked != null) {
      return Submitted.of(blocked);
    }
    if (ws != null && ws.busy()) {
      return Submitted.of(McpTools.ToolResult.error(
          "A write, commit, or rollback is already running on this connection."));
    }
    String db = database == null || database.isEmpty() ? null : database;
    var parsed = AgentQueries.parsed(profile.provider(), statement);
    String masked =
        AgentQueries.maskStatement(s, profile.id(), profile.provider(), statement, parsed);
    var now = clock.instant();
    int num = ++requestSeq;
    var req = new AgentRequest(
        num,
        session,
        profile.id(),
        RequestKind.EXECUTE,
        null,
        db,
        statement,
        masked,
        0,
        transportSessionId,
        transportRequestId,
        now,
        now.plus(REQUEST_EXPIRY),
        RequestState.WAITING);
    req.parsed = parsed;
    return registerRequest(s, session, req, false);
  }

  private Submitted submitCommitRequest(
      State s,
      String sessionHandle,
      String connectionArg,
      String transportSessionId,
      String transportRequestId) {
    var checked = checkSessionAndConnection(s, sessionHandle, connectionArg, transportSessionId);
    if (checked.error() != null) {
      return Submitted.of(checked.error());
    }
    var profile = checked.profile();
    if (profile.provider().keepsDocuments()) {
      withdrawWaiting(s, checked.session(), profile.id(), "Request withdrawn by commit.");
      return Submitted.of(McpTools.ToolResult.error(profile.provider().displayName()
          + " has no transactions to commit; each approved execute takes effect immediately."));
    }
    if (!allowsWrites(profile)) {
      return Submitted.of(McpTools.ToolResult.error(READ_ONLY_CONNECTION));
    }
    if (isPaused(s, profile.id())) {
      return Submitted.of(McpTools.ToolResult.error(CONNECTION_BUSY));
    }
    var session = checked.session();
    withdrawWaiting(s, session, profile.id(), "Request withdrawn by commit.");
    var ws = session.writeSession(profile.id());
    var commitBlock = commitBlockReason(ws);
    if (commitBlock != null) {
      return Submitted.of(McpTools.ToolResult.error(commitBlock));
    }
    var now = clock.instant();
    int num = ++requestSeq;
    var req = new AgentRequest(
        num,
        session,
        profile.id(),
        RequestKind.COMMIT,
        null,
        ws.pinnedDatabase,
        AgentExecute.COMMIT_SQL,
        AgentExecute.COMMIT_SQL,
        0,
        transportSessionId,
        transportRequestId,
        now,
        now.plus(REQUEST_EXPIRY),
        RequestState.WAITING);
    req.commitStatements = List.copyOf(ws.statements);
    req.commitVersion = ws.statementVersion;
    if (session.activeRequest == null) {
      session.activeRequest = req;
    }
    session.requests.put(req.number, req);
    waiting.add(req);
    scheduleRequestExpiry(s, req);
    notifyIfBackground(s, req);
    return new Submitted(null, req.number, req.outcome, null);
  }

  private static String commitBlockReason(AgentWrites.WriteSession ws) {
    if (ws == null || !ws.atStake()) {
      return "No open transaction to commit on this connection.";
    }
    if (ws.runningExecute != null) {
      return "A statement is currently running on this connection. Wait for it to finish before"
          + " committing.";
    }
    if (ws.runningCommit) {
      return "A commit is already running on this connection.";
    }
    if (ws.runningRollbacks > 0) {
      return "A rollback is currently running on this connection.";
    }
    if (ws.failed()) {
      return "The transaction failed and cannot be committed; call rollback to end it.";
    }
    return null;
  }

  private Submitted submitRollbackRequest(
      State s,
      String sessionHandle,
      String connectionArg,
      String transportSessionId,
      String transportRequestId) {
    var checked = checkSessionAndConnection(s, sessionHandle, connectionArg, transportSessionId);
    if (checked.error() != null) {
      return Submitted.of(checked.error());
    }
    var profile = checked.profile();
    if (profile.provider().keepsDocuments()) {
      withdrawWaiting(s, checked.session(), profile.id(), "Request withdrawn by rollback.");
      return Submitted.of(McpTools.ToolResult.error(profile.provider().displayName()
          + " has no transactions to roll back; each approved execute takes effect"
          + " immediately."));
    }
    if (!allowsWrites(profile)) {
      return Submitted.of(McpTools.ToolResult.error(READ_ONLY_CONNECTION));
    }
    if (isPaused(s, profile.id())) {
      return Submitted.of(McpTools.ToolResult.error(CONNECTION_BUSY));
    }
    var session = checked.session();
    withdrawWaiting(s, session, profile.id(), "Request withdrawn by rollback.");
    var ws = session.writeSession(profile.id());
    if (ws != null && ws.runningCommit) {
      return Submitted.of(McpTools.ToolResult.error(
          "Cannot roll back while a commit is running on this connection."));
    }
    var now = clock.instant();
    int num = ++requestSeq;
    var req = new AgentRequest(
        num,
        session,
        profile.id(),
        RequestKind.COMMIT, // completed directly without approval card
        null,
        ws == null ? null : ws.pinnedDatabase,
        AgentExecute.ROLLBACK_SQL,
        AgentExecute.ROLLBACK_SQL,
        0,
        transportSessionId,
        transportRequestId,
        now,
        now.plus(REQUEST_EXPIRY),
        RequestState.RUNNING);
    session.requests.put(req.number, req);
    if (ws != null && ws.runningExecute != null) {
      ws.afterExecute.add(deferredRollback(s, session, ws, req));
    } else {
      runRollback(s, session, ws, req);
    }
    return new Submitted(null, req.number, req.outcome, null);
  }

  /**
   * A rollback that waits for a running execute: dispatched once it settles, held at the gate while
   * a question pauses the connection (checked again each second), or finished with what a teardown
   * of the write session came to, which rolled back in its place.
   */
  private Consumer<AgentWrites.EndRun> deferredRollback(
      State s, AgentSession session, AgentWrites.WriteSession ws, AgentRequest req) {
    return new Consumer<>() {
      @Override
      public void accept(AgentWrites.EndRun ended) {
        if (ended != null) {
          finishRequest(s, req, ended.result());
        } else if (isPaused(s, ws.connectionId)) {
          ws.afterExecute.add(this);
          if (s.app != null) {
            s.app.after(1, () -> {
              if (ws.afterExecute.remove(this)) {
                accept(null);
              }
            });
          }
        } else {
          runRollback(s, session, ws, req);
        }
      }
    };
  }

  private void runRollback(
      State s, AgentSession session, AgentWrites.WriteSession ws, AgentRequest req) {
    if (!sessions.contains(session)) {
      finishRequest(s, req, McpTools.ToolResult.error("Session ended."));
      return;
    }
    if (ws != null && ws.runningCommit) {
      finishRequest(
          s,
          req,
          McpTools.ToolResult.error(
              "Cannot roll back while a commit is running on this connection."));
      return;
    }
    String db = ws == null ? null : ws.pinnedDatabase;
    AgentWrites.rollback(s, ws, endRun -> {
      if (sessions.contains(session)) {
        addCustomAction(
            session,
            req.connectionId,
            db,
            McpProtocol.TOOL_ROLLBACK,
            AgentExecute.ROLLBACK_SQL,
            endRun.outcomeLabel(),
            endRun.duration());
      }
      finishRequest(s, req, endRun.result());
    });
  }

  /** Withdraws any waiting or connecting request of {@code connectionId} in {@code session}. */
  void withdrawWaiting(State s, AgentSession session, UUID connectionId, String reason) {
    for (var req : List.copyOf(waiting)) {
      if (req.session == session && connectionId.equals(req.connectionId)) {
        waiting.remove(req);
        recordAction(s, req, OUTCOME_WITHDRAWN, -1, -1, false, Duration.ZERO, null);
        finishRequest(s, req, McpTools.ToolResult.error(reason));
      }
    }
    for (var req : List.copyOf(connecting)) {
      if (req.session == session && connectionId.equals(req.connectionId)) {
        connecting.remove(req);
        recordAction(s, req, OUTCOME_WITHDRAWN, -1, -1, false, Duration.ZERO, null);
        finishRequest(s, req, McpTools.ToolResult.error(reason));
      }
    }
  }

  /** User pressed Commit in the Agents tab for a session's open transaction. */
  void commitByUser(State s, AgentSession session, UUID connectionId) {
    if (!sessions.contains(session) || isPaused(s, connectionId) || s.guard.exiting()) {
      return;
    }
    var ws = session.writeSession(connectionId);
    if (ws == null || !ws.canCommit()) {
      return;
    }
    withdrawWaiting(s, session, connectionId, "Request withdrawn by user commit.");
    String db = ws.pinnedDatabase;
    int count = ws.statements.size();
    AgentWrites.commit(s, ws, count, endRun -> {
      if (sessions.contains(session)) {
        addCustomAction(
            session,
            connectionId,
            db,
            McpProtocol.TOOL_COMMIT,
            AgentExecute.COMMIT_SQL,
            endRun.outcomeLabel(),
            endRun.duration());
      }
    });
  }

  /** User pressed Rollback in the Agents tab for a session's open or possibly open transaction. */
  void rollbackByUser(State s, AgentSession session, UUID connectionId) {
    if (!sessions.contains(session) || isPaused(s, connectionId) || s.guard.exiting()) {
      return;
    }
    var ws = session.writeSession(connectionId);
    if (ws == null || !ws.canRollback()) {
      return;
    }
    withdrawWaiting(s, session, connectionId, "Request withdrawn by user rollback.");
    String db = ws.pinnedDatabase;
    AgentWrites.rollback(s, ws, endRun -> {
      if (sessions.contains(session)) {
        addCustomAction(
            session,
            connectionId,
            db,
            McpProtocol.TOOL_ROLLBACK,
            AgentExecute.ROLLBACK_SQL,
            endRun.outcomeLabel(),
            endRun.duration());
      }
    });
  }

  private void addCustomAction(
      AgentSession session,
      UUID connectionId,
      String database,
      String tool,
      String statement,
      String outcome,
      Duration duration) {
    session.addAction(new Action(
        ++session.actionSeq,
        connectionId,
        database,
        tool,
        statement,
        outcome,
        -1,
        -1,
        false,
        duration == null ? Duration.ZERO : duration,
        clock.instant(),
        null));
  }

  private Submitted submitCatalogRequest(
      State s,
      String sessionHandle,
      String connectionArg,
      AgentCatalog.Operation operation,
      String transportSessionId,
      String transportRequestId) {
    var checked = checkSessionAndConnection(s, sessionHandle, connectionArg, transportSessionId);
    if (checked.error() != null) {
      return Submitted.of(checked.error());
    }
    String invalid = AgentCatalog.validate(checked.profile(), operation);
    if (invalid != null) {
      return Submitted.of(McpTools.ToolResult.error(invalid));
    }
    var blocked = checkAvailability(s, checked.session(), checked.profile().id());
    if (blocked != null) {
      return Submitted.of(blocked);
    }
    return startOrQueueCatalogRequest(
        s,
        checked.session(),
        checked.profile().id(),
        operation,
        transportSessionId,
        transportRequestId);
  }

  private Submitted submitQueryRequest(
      State s,
      String sessionHandle,
      String connectionArg,
      String database,
      String statement,
      int maxRows,
      String transportSessionId,
      String transportRequestId) {
    var checked = checkSessionAndConnection(s, sessionHandle, connectionArg, transportSessionId);
    if (checked.error() != null) {
      return Submitted.of(checked.error());
    }
    var profile = checked.profile();
    String invalid = AgentQuery.validate(statement, profile.provider());
    if (invalid != null) {
      return Submitted.of(McpTools.ToolResult.error(invalid));
    }
    var blocked = checkAvailability(s, checked.session(), profile.id());
    if (blocked != null) {
      return Submitted.of(blocked);
    }
    String db = database == null || database.isEmpty() ? null : database;
    var parsed = AgentQueries.parsed(profile.provider(), statement);
    String masked =
        AgentQueries.maskStatement(s, profile.id(), profile.provider(), statement, parsed);
    return startOrQueueQueryRequest(
        s,
        checked.session(),
        profile.id(),
        db,
        statement,
        parsed,
        masked,
        maxRows,
        transportSessionId,
        transportRequestId);
  }

  private Submitted startOrQueueCatalogRequest(
      State s,
      AgentSession session,
      UUID connectionId,
      AgentCatalog.Operation operation,
      String transportSessionId,
      String transportRequestId) {
    var now = clock.instant();
    int num = ++requestSeq;
    boolean alreadyApproved =
        session.approvedConnections.contains(connectionId) && s.catalog.connected(connectionId);
    var req = new AgentRequest(
        num,
        session,
        connectionId,
        alreadyApproved ? RequestKind.CATALOG : RequestKind.USE_CONNECTION,
        operation,
        null,
        null,
        null,
        0,
        transportSessionId,
        transportRequestId,
        now,
        now.plus(REQUEST_EXPIRY),
        alreadyApproved ? RequestState.RUNNING : RequestState.WAITING);
    return registerRequest(s, session, req, alreadyApproved);
  }

  private Submitted startOrQueueQueryRequest(
      State s,
      AgentSession session,
      UUID connectionId,
      String database,
      String statement,
      Script.Parsed parsed,
      String maskedStatement,
      int maxRows,
      String transportSessionId,
      String transportRequestId) {
    var now = clock.instant();
    int num = ++requestSeq;
    boolean granted = session.readGrants.contains(connectionId)
        && session.approvedConnections.contains(connectionId)
        && s.catalog.connected(connectionId);
    var req = new AgentRequest(
        num,
        session,
        connectionId,
        RequestKind.QUERY,
        null,
        database,
        statement,
        maskedStatement,
        maxRows,
        transportSessionId,
        transportRequestId,
        now,
        now.plus(REQUEST_EXPIRY),
        granted ? RequestState.RUNNING : RequestState.WAITING);
    req.parsed = parsed;
    return registerRequest(s, session, req, granted);
  }

  private Submitted registerRequest(
      State s, AgentSession session, AgentRequest req, boolean runNow) {
    session.activeRequest = req;
    session.requests.put(req.number, req);
    if (runNow) {
      startRequest(s, req);
    } else {
      waiting.add(req);
      scheduleRequestExpiry(s, req);
      autoApprove(s, req);
      if (waiting.contains(req)) {
        notifyIfBackground(s, req);
      }
    }
    return new Submitted(null, req.number, req.outcome, null);
  }

  /**
   * Approves a waiting query that is a plain {@code SELECT} ({@link Reads#select}) of a connection
   * whose YOLO is on, as the user's Approve would; everything else, MongoDB's queries, the catalog,
   * writes and commits, still waits for the user.
   */
  private void autoApprove(State s, AgentRequest req) {
    var profile = s.profile(req.connectionId);
    if (req.kind != RequestKind.QUERY
        || profile == null
        || !profile.agentAutoApprove()
        || profile.provider().keepsDocuments()
        || !Reads.select(req.statement, profile.provider())) {
      return;
    }
    req.autoApproved = true;
    approve(s, req);
    // Paused, as while the connection is changed, it waits for the user after all.
    req.autoApproved = !waiting.contains(req);
  }

  private Submitted submitAwaitApproval(
      State s,
      String sessionHandle,
      int requestNumber,
      String transportSessionId,
      String transportRequestId) {
    pruneIdle(s);
    if (!running) {
      return Submitted.of(McpTools.ToolResult.error(SERVER_OFF_ERROR));
    }
    var session = findSession(sessionHandle);
    if (session == null) {
      return Submitted.of(McpTools.ToolResult.error(UNKNOWN_SESSION));
    }
    attach(session, transportSessionId);
    touch(s, session);
    var req = session.requests.get(requestNumber);
    if (req == null) {
      return Submitted.of(McpTools.ToolResult.error("Unknown request: " + requestNumber));
    }
    if (req.outcome.isDone()) {
      return Submitted.of(req.outcome.join());
    }
    if (transportSessionId != null && transportRequestId != null) {
      var key = new AwaitKey(transportSessionId, transportRequestId);
      var waiter = new CompletableFuture<McpTools.ToolResult>();
      awaitWaiters.put(key, waiter);
      req.outcome.whenComplete((result, err) -> {
        if (err != null) {
          waiter.completeExceptionally(err);
        } else {
          waiter.complete(result);
        }
      });
      return new Submitted(null, requestNumber, waiter, key);
    }
    return new Submitted(null, requestNumber, req.outcome, null);
  }

  void approve(State s, AgentRequest req) {
    expireRequests();
    if (req.state != RequestState.WAITING || !waiting.contains(req)) {
      return;
    }
    if (isPaused(s, req.connectionId)) {
      return;
    }
    var profile = s.profile(req.connectionId);
    if (profile == null || profile.agentAccess() == AgentAccess.OFF) {
      waiting.remove(req);
      finishRequest(s, req, McpTools.ToolResult.error(UNKNOWN_CONNECTION));
      return;
    }
    if (req.kind == RequestKind.COMMIT) {
      approveCommit(s, req, profile);
      return;
    }
    if (req.kind == RequestKind.EXECUTE && !approveExecutePrecheck(s, req, profile)) {
      return;
    }
    waiting.remove(req);
    if (s.catalog.connected(req.connectionId)) {
      approveConnected(s, req);
      return;
    }
    req.state = RequestState.CONNECTING;
    if (!s.catalog.active(req.connectionId)) {
      s.catalog.connect(s, req.connectionId);
    }
    if (s.catalog.connected(req.connectionId)) {
      approveConnected(s, req);
      return;
    }
    var live = s.catalog.live(req.connectionId);
    if (live == null || CatalogTree.ended(live.phase)) {
      recordAction(s, req, OUTCOME_FAILED, -1, -1, false, Duration.ZERO, null);
      finishRequest(s, req, McpTools.ToolResult.error(connectFailureMessage(s, req.connectionId)));
      return;
    }
    connecting.add(req);
  }

  private boolean approveExecutePrecheck(State s, AgentRequest req, ConnectionProfile profile) {
    if (!allowsWrites(profile)) {
      waiting.remove(req);
      finishRequest(s, req, McpTools.ToolResult.error(READ_ONLY_CONNECTION));
      return false;
    }
    var ws = req.session.writeSession(req.connectionId);
    String pinError = AgentWrites.checkDatabasePin(ws, req.database);
    if (pinError != null) {
      waiting.remove(req);
      finishRequest(s, req, McpTools.ToolResult.error(pinError));
      return false;
    }
    String invalid =
        AgentExecute.validate(req.statement, profile.provider(), ws != null && ws.hasUncommitted());
    if (invalid != null) {
      waiting.remove(req);
      finishRequest(s, req, McpTools.ToolResult.error(invalid));
      return false;
    }
    return true;
  }

  private void approveCommit(State s, AgentRequest req, ConnectionProfile profile) {
    if (!allowsWrites(profile)) {
      waiting.remove(req);
      finishRequest(s, req, McpTools.ToolResult.error(READ_ONLY_CONNECTION));
      return;
    }
    var ws = req.session.writeSession(req.connectionId);
    var block = commitBlockReason(ws);
    if (block != null) {
      waiting.remove(req);
      finishRequest(s, req, McpTools.ToolResult.error(block));
      return;
    }
    // Approval holds only for the statement list shown on the card: a statement added meanwhile
    // updates the card and asks again.
    if (ws.statementVersion != req.commitVersion) {
      req.commitStatements = List.copyOf(ws.statements);
      req.commitVersion = ws.statementVersion;
      req.commitChanged = true;
      s.tell(
          Callout.Kind.WARNING,
          "The transaction changed; review the updated statements and approve again.");
      return;
    }
    waiting.remove(req);
    req.state = RequestState.RUNNING;
    req.startedAt = clock.instant();
    startCommitRun(s, req, ws);
  }

  private void approveConnected(State s, AgentRequest req) {
    if (req.autoApproved) {
      req.session.yoloConnections.add(req.connectionId);
    } else {
      req.session.approvedConnections.add(req.connectionId);
    }
    if (req.kind == RequestKind.QUERY && req.grantReads) {
      req.session.readGrants.add(req.connectionId);
    }
    req.state = RequestState.RUNNING;
    startRequest(s, req);
  }

  void reject(State s, AgentRequest req) {
    expireRequests();
    if (req.state != RequestState.WAITING || !waiting.contains(req)) {
      return;
    }
    waiting.remove(req);
    String reason = req.rejectReason == null ? "" : req.rejectReason.strip();
    String msg =
        reason.isEmpty() ? "Request rejected by user." : "Request rejected by user: " + reason;
    recordAction(s, req, OUTCOME_REJECTED, -1, -1, false, Duration.ZERO, null);
    finishRequest(s, req, McpTools.ToolResult.error(msg));
  }

  private void startRequest(State s, AgentRequest req) {
    req.startedAt = clock.instant();
    switch (req.kind) {
      case QUERY -> startQueryRun(s, req);
      case EXECUTE -> startExecuteRun(s, req);
      case COMMIT -> startCommitRun(s, req, req.session.writeSession(req.connectionId));
      case USE_CONNECTION, CATALOG -> startCatalogRead(s, req);
    }
  }

  private void startCatalogRead(State s, AgentRequest req) {
    req.runningRead = AgentCatalog.run(s, req.connectionId, req.operation, result -> {
      if (req.state == RequestState.RUNNING) {
        var duration = elapsed(req);
        recordAction(
            s, req, result.isError() ? OUTCOME_FAILED : "OK", -1, -1, false, duration, null);
        finishRequest(s, req, result);
      }
    });
  }

  private void startQueryRun(State s, AgentRequest req) {
    scheduleQueryTimeout(s, req);
    req.laneKey = AgentQueries.keyFor(s, req.connectionId, req.database);
    req.runningRead = AgentQueries.run(
        s,
        req.session.readLanes,
        req.connectionId,
        req.database,
        req.statement,
        req.parsed,
        req.maxRows,
        run -> {
          if (req.state == RequestState.RUNNING) {
            ActionRows rowsData = run.fields() == null || run.fields().isEmpty()
                ? null
                : new ActionRows(run.fields(), run.rows());
            recordAction(
                s,
                req,
                run.outcomeLabel(),
                run.rowCount(),
                -1,
                run.truncated(),
                run.duration(),
                rowsData);
            finishRequest(s, req, run.result());
          }
        });
  }

  private void startExecuteRun(State s, AgentRequest req) {
    var profile = s.profile(req.connectionId);
    String masked = profile == null
        ? req.maskedStatement
        : AgentQueries.maskStatement(
            s, req.connectionId, profile.provider(), req.statement, req.parsed);
    boolean documents = profile != null && profile.provider().keepsDocuments();
    var ws = req.session.writeSessionOrCreate(req.connectionId, documents);
    req.runningWrite =
        AgentWrites.execute(s, ws, req.database, req.statement, req.parsed, masked, run -> {
          req.runningWrite = null;
          if (req.state == RequestState.RUNNING) {
            executeDone(s, req, run);
          }
        });
    scheduleExecuteTimeout(s, req);
  }

  private void executeDone(State s, AgentRequest req, AgentWrites.ExecuteRun run) {
    // A MongoDB write the server answered as its deadline passed keeps that answer: a success, or a
    // failure that counts what it changed before.
    boolean acknowledged =
        req.parsed != null && (!run.result().isError() || run.affectedRows() >= 0);
    if (req.timedOut && !acknowledged) {
      long seconds = Math.max(1L, queryTimeout.toSeconds());
      recordAction(s, req, "Timed out", -1, -1, false, queryTimeout, null);
      // A loss that came with the timeout is not hidden behind it.
      String loss = run.loss() == null ? "" : " " + run.loss();
      // A MongoDB write takes effect by itself, so one stopped at its deadline may have; SQL's
      // transaction is rolled back.
      String effect = req.parsed == null
          ? ""
          : " Whether the write took effect is unknown. " + AgentWrites.UNCERTAIN_ADVICE;
      finishRequest(
          s,
          req,
          McpTools.ToolResult.error(
              "Statement timed out after " + seconds + " seconds." + effect + loss));
      return;
    }
    ActionRows rowsData = run.fields() == null || run.fields().isEmpty()
        ? null
        : new ActionRows(run.fields(), run.rows());
    var action = recordAction(
        s,
        req,
        run.outcomeLabel(),
        run.rowCount(),
        run.affectedRows(),
        run.truncated(),
        run.duration(),
        rowsData);
    if (action != null) {
      action.warnings = run.warnings();
    }
    finishRequest(s, req, run.result());
  }

  private void startCommitRun(State s, AgentRequest req, AgentWrites.WriteSession ws) {
    AgentWrites.commit(s, ws, req.commitStatements.size(), endRun -> {
      if (req.state == RequestState.RUNNING) {
        recordAction(s, req, endRun.outcomeLabel(), -1, -1, false, endRun.duration(), null);
        finishRequest(s, req, endRun.result());
      }
    });
  }

  private void scheduleQueryTimeout(State s, AgentRequest req) {
    if (s.app == null) {
      return;
    }
    long seconds = Math.max(1L, queryTimeout.toSeconds());
    var session = req.session; // by number, so that the timer keeps no result alive
    int number = req.number;
    s.app.after(seconds, () -> {
      var stillRunning = session.requests.get(number);
      if (stillRunning != null && stillRunning.state == RequestState.RUNNING) {
        stopRunning(s, stillRunning);
        recordAction(s, stillRunning, "Timed out", -1, -1, false, queryTimeout, null);
        finishRequest(
            s,
            stillRunning,
            McpTools.ToolResult.error("Query timed out after " + seconds + " seconds."));
      }
    });
  }

  private void scheduleExecuteTimeout(State s, AgentRequest req) {
    if (s.app == null) {
      return;
    }
    var write = req.runningWrite;
    if (write == null) {
      return; // it ended at once
    }
    long seconds = Math.max(1L, queryTimeout.toSeconds());
    // By the write itself, not the session's requests, which its end clears and finishes while the
    // write still runs ahead of the rollback that waits for it; stopping one that ended does
    // nothing, and one that ended before its answer arrived reports that answer, not a timeout.
    s.app.after(seconds, () -> {
      boolean stopped = write.stop();
      req.timedOut = stopped && req.runningWrite == write;
    });
  }

  private Duration elapsed(AgentRequest req) {
    if (req.startedAt == null) {
      return Duration.ZERO;
    }
    var delta = Duration.between(req.startedAt, clock.instant());
    return delta.isNegative() ? Duration.ZERO : delta;
  }

  private void recordAction(
      AgentRequest req,
      String outcome,
      int rowCount,
      long affectedRows,
      boolean truncated,
      Duration duration,
      ActionRows rowsData) {
    recordAction(null, req, outcome, rowCount, affectedRows, truncated, duration, rowsData);
  }

  private Action recordAction(
      State s,
      AgentRequest req,
      String outcome,
      int rowCount,
      long affectedRows,
      boolean truncated,
      Duration duration,
      ActionRows rowsData) {
    if (!sessions.contains(req.session)) {
      return null;
    }
    String tool = switch (req.kind) {
      case QUERY -> McpProtocol.TOOL_QUERY;
      case EXECUTE -> McpProtocol.TOOL_EXECUTE;
      case COMMIT -> McpProtocol.TOOL_COMMIT;
      case USE_CONNECTION, CATALOG ->
        req.operation instanceof AgentCatalog.Operation.Describe
            ? McpProtocol.TOOL_DESCRIBE
            : McpProtocol.TOOL_LIST_OBJECTS;
    };
    String stmt = switch (req.kind) {
      case QUERY, EXECUTE -> maskedSql(s, req);
      case COMMIT -> AgentExecute.COMMIT_SQL;
      case USE_CONNECTION, CATALOG -> AgentsTab.operationTarget(req.operation);
    };
    var action = new Action(
        ++req.session.actionSeq,
        req.connectionId,
        req.targetDatabase(),
        tool,
        stmt,
        outcome,
        rowCount,
        affectedRows,
        truncated,
        duration == null ? Duration.ZERO : duration,
        clock.instant(),
        rowsData);
    action.autoApproved = req.autoApproved;
    req.session.addAction(action);
    return action;
  }

  private static String maskedSql(State s, AgentRequest req) {
    var profile = s == null ? null : s.profile(req.connectionId);
    return profile == null
        ? req.maskedStatement
        : AgentQueries.maskStatement(
            s, req.connectionId, profile.provider(), req.statement, req.parsed);
  }

  private void finishRequest(State s, AgentRequest req, McpTools.ToolResult result) {
    if (req.state == RequestState.DONE) {
      return;
    }
    req.state = RequestState.DONE;
    req.runningRead = null;
    req.runningWrite = null;
    if (req.session.activeRequest == req) {
      req.session.activeRequest = null;
    }
    req.outcome.complete(result);
    req.session.trimRequests(); // many that waited may end at once
    if (sessions.contains(req.session)) {
      if (s != null) {
        touch(s, req.session);
      } else {
        req.session.lastActivity = clock.instant(); // the scheduled check sees it and waits on
      }
    }
  }

  // A query stopped midway may leave its lane in doubt, and a cancel drops the callback that would
  // retire it: its connection's lanes of the session close, and the next query opens a new one.
  private static void stopRunning(State s, AgentRequest req) {
    boolean query = req.runningRead != null && req.laneKey != null;
    cancelRunningRead(req);
    if (query) {
      AgentQueries.closeLane(s, req.session.readLanes, req.laneKey);
    }
  }

  private static void cancelRunningRead(AgentRequest req) {
    if (req.runningRead != null) {
      var read = req.runningRead;
      req.runningRead = null;
      read.cancel();
    }
  }

  private void handleTransportSessionEnded(State s, String transportSessionId) {
    if (transportSessionId == null) {
      return;
    }
    for (var session : List.copyOf(sessions)) {
      if (transportSessionId.equals(session.transportSessionId)) {
        removeSession(s, session, "Transport session ended.");
      }
    }
  }

  private void handleRequestCancelled(State s, String transportSessionId, String requestId) {
    if (transportSessionId == null || requestId == null) {
      return;
    }
    var awaitWaiter = awaitWaiters.remove(new AwaitKey(transportSessionId, requestId));
    if (awaitWaiter != null) {
      awaitWaiter.complete(McpTools.ToolResult.error(REQUEST_CANCELLED));
      return;
    }
    if (cancelFromList(s, waiting, transportSessionId, requestId)
        || cancelFromList(s, connecting, transportSessionId, requestId)) {
      return;
    }
    for (var session : sessions) {
      var active = session.activeRequest;
      if (active != null
          && transportSessionId.equals(active.transportSessionId)
          && requestId.equals(active.transportRequestId)) {
        // A write or commit that already runs keeps its outcome for await_approval.
        if (active.state == RequestState.RUNNING
            && (active.kind == RequestKind.EXECUTE || active.kind == RequestKind.COMMIT)) {
          return;
        }
        stopRunning(s, active);
        recordAction(s, active, OUTCOME_CANCELLED, -1, -1, false, elapsed(active), null);
        finishRequest(s, active, McpTools.ToolResult.error(REQUEST_CANCELLED));
        return;
      }
    }
  }

  private boolean cancelFromList(
      State s, List<AgentRequest> list, String transportSessionId, String requestId) {
    for (var req : List.copyOf(list)) {
      if (transportSessionId.equals(req.transportSessionId)
          && requestId.equals(req.transportRequestId)) {
        list.remove(req);
        recordAction(s, req, OUTCOME_CANCELLED, -1, -1, false, elapsed(req), null);
        finishRequest(s, req, McpTools.ToolResult.error(REQUEST_CANCELLED));
        return true;
      }
    }
    return false;
  }

  private void endAllSessions(State s, String reason) {
    for (var session : List.copyOf(sessions)) {
      removeSession(s, session, reason);
    }
    waiting.clear();
    connecting.clear();
  }

  private void removeSession(State s, AgentSession session, String reason) {
    sessions.remove(session);
    for (var req : List.copyOf(waiting)) {
      if (req.session == session) {
        waiting.remove(req);
        finishRequest(s, req, McpTools.ToolResult.error(reason));
      }
    }
    for (var req : List.copyOf(connecting)) {
      if (req.session == session) {
        connecting.remove(req);
        finishRequest(s, req, McpTools.ToolResult.error(reason));
      }
    }
    var active = session.activeRequest;
    // A commit that runs ends with its own outcome, which the teardown queued behind it awaits; so
    // does a MongoDB write, which takes effect by itself and settles before its lane closes.
    if (active != null && !endsByItself(active)) {
      cancelRunningRead(active);
      finishRequest(s, active, McpTools.ToolResult.error(reason));
    }
    AgentQueries.closeAll(s, session.readLanes);
    var writeSessions = List.copyOf(session.writes.values());
    session.writes.clear();
    for (var ws : writeSessions) {
      AgentWrites.rollBackAndClose(s, ws, null);
    }
    session.actions.clear();
    session.openedAction = null;
    session.requests.clear(); // its timers still hold the session for a while, not its outcomes
  }

  // By the request itself: a Disconnect takes the write session away while its write settles.
  private static boolean endsByItself(AgentRequest active) {
    if (active.state != RequestState.RUNNING) {
      return false;
    }
    return active.kind == RequestKind.COMMIT
        || (active.kind == RequestKind.EXECUTE && active.parsed != null);
  }

  // A session that outlived its transport, as one whose transaction is open, goes on with the
  // transport that uses its handle now, whose DELETE then ends it.
  private static void attach(AgentSession session, String transportSessionId) {
    if (transportSessionId != null) {
      session.transportSessionId = transportSessionId;
    }
  }

  private AgentSession findSession(String handle) {
    if (handle == null) {
      return null;
    }
    for (var session : sessions) {
      if (TokenStore.matches(session.handle, handle)) {
        return session;
      }
    }
    return null;
  }

  private void touch(State s, AgentSession session) {
    session.lastActivity = clock.instant();
    session.activity++;
    scheduleIdleExpiry(s, session);
  }

  private void scheduleIdleExpiry(State s, AgentSession session) {
    scheduleIdleExpiry(s, session, IDLE_TIMEOUT.toSeconds());
  }

  // A newer touch schedules its own check; this one, still the latest, ends the session once it has
  // been idle for the whole timeout with no active request and no open or possibly open
  // transaction, and looks again later otherwise.
  private void scheduleIdleExpiry(State s, AgentSession session, long seconds) {
    if (s.app == null) {
      return;
    }
    int expected = session.activity;
    s.app.after(seconds, () -> {
      if (session.activity != expected || !sessions.contains(session)) {
        return;
      }
      var idleUntil = session.lastActivity.plus(IDLE_TIMEOUT);
      var now = clock.instant();
      if (!hasActiveRequest(session)
          && !session.hasTransactionAtStake()
          && !now.isBefore(idleUntil)) {
        removeSession(s, session, "Session expired after 10 minutes idle.");
      } else {
        var left = Math.max(1, Duration.between(now, idleUntil).toSeconds());
        scheduleIdleExpiry(s, session, left);
      }
    });
  }

  private void scheduleRequestExpiry(State s, AgentRequest req) {
    if (s.app == null) {
      return;
    }
    // By number, so that the timer keeps no outcome alive once the request is done or let go.
    var session = req.session;
    int number = req.number;
    s.app.after(REQUEST_EXPIRY.toSeconds(), () -> {
      var live = session.requests.get(number);
      if (live != null && live.state == RequestState.WAITING && waiting.remove(live)) {
        recordAction(s, live, OUTCOME_EXPIRED, -1, -1, false, Duration.ZERO, null);
        finishRequest(s, live, McpTools.ToolResult.error(REQUEST_EXPIRED));
      }
    });
  }

  private void notifyIfBackground(State s, AgentRequest req) {
    if (!Taskbar.inBackground(s)) {
      return;
    }
    var connName = safeConnectionName(s, req.connectionId);
    String verb = switch (req.kind) {
      case QUERY -> " wants to query ";
      case EXECUTE -> " wants to execute on ";
      case COMMIT -> " wants to commit on ";
      case USE_CONNECTION, CATALOG -> " wants to use ";
    };
    s.app.notify(
        "Agent approval needed",
        req.session.client + verb + connName,
        () -> AgentsTab.open(s),
        _ -> {
          // The rail badge and status line show the waiting request all the same.
        });
    Taskbar.attention(s);
  }

  private McpTools.ToolResult workspaceError(State s) {
    if (!running) {
      return McpTools.ToolResult.error(SERVER_OFF_ERROR);
    }
    if (allPaused(s)) {
      return McpTools.ToolResult.error(PAUSED_ERROR);
    }
    if (!s.loaded) {
      return McpTools.ToolResult.error("HooriDB is still reading its workspace. Try again.");
    }
    if (s.loadError != null) {
      return McpTools.ToolResult.error("HooriDB could not read its workspace.");
    }
    return null;
  }

  private static ConnectionProfile exposedProfile(State s, String idText) {
    UUID id;
    try {
      id = UUID.fromString(idText);
    } catch (IllegalArgumentException _) {
      return null;
    }
    var profile = s.profile(id);
    return profile != null && profile.agentAccess() != AgentAccess.OFF ? profile : null;
  }

  // Never fall back to p.host(): metadata and errors must never reveal host, port, user or
  // password.
  static String safeConnectionName(ConnectionProfile p) {
    return p.name().isBlank() ? p.provider().displayName() : p.name();
  }

  private static String safeConnectionName(State s, UUID id) {
    var profile = s.profile(id);
    return profile == null ? "the connection" : safeConnectionName(profile);
  }

  private static String connectFailureMessage(State s, UUID id) {
    var name = safeConnectionName(s, id);
    var live = s.catalog.live(id);
    if (live == null) {
      return "Connection to " + name + " was cancelled.";
    }
    var prefix = "Could not connect to " + name;
    return switch (live.phase) {
      case Live.Failed(var failure, var _, var _, var _) ->
        prefix + ": " + Words.title(failure) + ".";
      case Live.WithoutDrivers _ -> prefix + ": no driver available.";
      case Live.Lost _ -> "Connection to " + name + " was lost.";
      default -> prefix + ".";
    };
  }

  private static McpTools.ToolResult pendingResult(int requestNumber) {
    String text = "pending (request " + requestNumber + ")";
    var structured = McpProtocol.newObject().put("status", "pending").put("request", requestNumber);
    return new McpTools.ToolResult(text, structured, false);
  }

  private static String sanitizeClient(String raw) {
    if (raw == null || raw.isBlank()) {
      return UNKNOWN_CLIENT;
    }
    var sb = new StringBuilder();
    for (int i = 0; i < raw.length() && sb.length() < MAX_CLIENT_LENGTH; i++) {
      char c = raw.charAt(i);
      if (!Character.isISOControl(c)) {
        sb.append(c);
      }
    }
    var clean = sb.toString().strip();
    return clean.isEmpty() ? UNKNOWN_CLIENT : clean;
  }

  /** The effective port shown in snippets and status, or {@code null} before one is assigned. */
  Integer activePort(State s) {
    if (server != null) {
      return server.port();
    }
    return s.settings.mcpPort();
  }

  String displayedPort(State s) {
    var port = activePort(s);
    return port == null ? "<port>" : Integer.toString(port);
  }

  /** Claude Code CLI snippet with literal {@value #TOKEN_PLACEHOLDER} (safe for UI trees). */
  String claudeCommandDisplay(State s) {
    // On every interface the client is taken to be in WSL, whose default gateway is Windows.
    String host =
        s.settings.mcpAllInterfaces() ? "$(ip route show default | awk '{print $3}')" : "127.0.0.1";
    return "claude mcp add --transport http "
        + (s.settings.claudeGlobal() ? "--scope user " : "")
        + "hooridb http://"
        + host
        + ":"
        + displayedPort(s)
        + "/mcp --header \"Authorization: Bearer "
        + TOKEN_PLACEHOLDER
        + "\"";
  }

  /** JSON configuration snippet with literal {@value #TOKEN_PLACEHOLDER} (safe for UI trees). */
  String jsonConfigDisplay(State s) {
    return """
        {
          "mcpServers": {
            "hooridb": {
              "type": "http",
              "url": "http://127.0.0.1:%s/mcp",
              "headers": {
                "Authorization": "Bearer %s"
              }
            }
          }
        }""".formatted(displayedPort(s), TOKEN_PLACEHOLDER);
  }

  // Only while it listens: a port it could not bind may be another program's.
  boolean canCopySnippets(State s) {
    return running && hasToken() && activePort(s) != null;
  }

  void copyToken(State s) {
    var current = token.get();
    if (current != null) {
      s.app.clipboard().write(current);
      s.tell("Copied the MCP token");
    }
  }

  void copyClaudeCommand(State s) {
    var current = token.get();
    if (current != null && canCopySnippets(s)) {
      s.app.clipboard().write(claudeCommandDisplay(s).replace(TOKEN_PLACEHOLDER, current));
      s.tell("Copied the Claude Code command");
    }
  }

  void copyJsonConfig(State s) {
    var current = token.get();
    if (current != null && canCopySnippets(s)) {
      s.app.clipboard().write(jsonConfigDisplay(s).replace(TOKEN_PLACEHOLDER, current));
      s.tell("Copied the MCP JSON configuration");
    }
  }

  /** The rail button beside Workspace and Notices that opens or raises the Agents tab. */
  Rail.Action railAction(State s, boolean modal) {
    var action = Rail.action(Symbol.PLUG_CONNECTED, TITLE, modal ? null : () -> AgentsTab.open(s));
    if (!waiting.isEmpty()) {
      return action.count(Badge.Kind.WARNING, Integer.toString(waiting.size()));
    }
    if (!sessions.isEmpty()) {
      return action.count(Badge.Kind.ACCENT, Integer.toString(sessions.size()));
    }
    if (error != null) {
      return action.dot(Badge.Kind.DANGER, "MCP server error");
    }
    if (running) {
      return action.dot(Badge.Kind.SUCCESS, "MCP server listening");
    }
    return action;
  }

  /** The status bar item while the MCP server is on, has an error, or has active sessions. */
  El statusItem(State s, boolean modal) {
    if (!running && error == null && sessions.isEmpty() && waiting.isEmpty()) {
      return null;
    }
    Runnable open = modal ? null : () -> AgentsTab.open(s);
    if (error != null) {
      return StatusBar.status(StatusBar.State.ERROR, "Agents: off", open).key(STATUS_KEY);
    }
    if (!waiting.isEmpty()) {
      String text = waiting.size() == 1
          ? "1 agent approval waiting"
          : waiting.size() + " agent approvals waiting";
      return StatusBar.status(StatusBar.State.WARNING, text, open).key(STATUS_KEY);
    }
    String text;
    if (sessions.isEmpty()) {
      text = "Agents: listening";
    } else {
      text = sessions.size() == 1 ? "1 agent session" : sessions.size() + " agent sessions";
    }
    return StatusBar.status(StatusBar.State.OK, text, open).key(STATUS_KEY);
  }
}
