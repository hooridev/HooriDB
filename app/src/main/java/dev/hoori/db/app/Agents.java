package dev.hoori.db.app;

import static com.rethinkj.ui.El.col;
import static com.rethinkj.ui.El.row;
import static com.rethinkj.ui.kit.Button.Variant.GHOST;
import static com.rethinkj.ui.kit.Button.Variant.SECONDARY;
import static com.rethinkj.ui.kit.Button.button;
import static com.rethinkj.ui.kit.EmptyState.emptyState;
import static com.rethinkj.ui.kit.Label.label;

import com.rethinkj.ui.El;
import com.rethinkj.ui.Style;
import com.rethinkj.ui.kit.Badge;
import com.rethinkj.ui.kit.Button;
import com.rethinkj.ui.kit.Callout;
import com.rethinkj.ui.kit.Card;
import com.rethinkj.ui.kit.Label;
import com.rethinkj.ui.kit.Rail;
import com.rethinkj.ui.kit.StatusBar;
import com.rethinkj.ui.kit.Symbol;
import com.rethinkj.ui.kit.Theme;
import dev.hoori.db.core.connection.AgentAccess;
import dev.hoori.db.core.connection.ConnectionProfile;
import dev.hoori.db.core.connection.Settings;
import dev.hoori.db.core.mcp.McpProtocol;
import dev.hoori.db.core.mcp.McpResponse;
import dev.hoori.db.core.mcp.McpServer;
import dev.hoori.db.core.mcp.McpTools;
import dev.hoori.db.core.mcp.TokenStore;
import java.net.BindException;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * The app's MCP agent server state and active agent sessions, held as one type by {@link State}.
 * Every state mutation runs on the app's thread; HTTP virtual threads marshal tool calls through
 * {@code App.post} and wait for the answer.
 */
final class Agents {

  static final int MAX_SESSIONS = 4;
  static final Duration IDLE_TIMEOUT = Duration.ofMinutes(10);
  static final String TOKEN_PLACEHOLDER = "<token>";
  static final String TITLE = "Agents";

  private static final int HANDLE_BYTES = 32;
  private static final int MAX_CLIENT_LENGTH = 80;
  private static final String MASKED_TOKEN = "••••••••••••••••";
  private static final String UNKNOWN_CLIENT = "Unknown client";
  private static final String OPEN_SETTINGS = "Open settings";
  private static final String SERVER_OFF = "MCP server is off";
  private static final SecureRandom RANDOM = new SecureRandom();
  private static final HexFormat HEX = HexFormat.of();

  /** One open agent session, independent of the MCP transport revision. */
  static final class AgentSession {
    final int number;
    final String handle;
    final String client;
    final String transportSessionId;
    final Instant openedAt;
    Instant lastActivity;
    int activity;
    final List<String> connections = new ArrayList<>();

    AgentSession(int number, String handle, String client, String transportSessionId, Instant now) {
      this.number = number;
      this.handle = handle;
      this.client = client;
      this.transportSessionId = transportSessionId;
      this.openedAt = now;
      this.lastActivity = now;
    }
  }

  private record Started(String token, McpServer.Handle handle, McpProtocol protocol) {}

  private final TokenStore tokenStore;
  private final McpServer.Starter starter; // null in --script runs and default tests
  private final String serverVersion;
  Clock clock = Clock.systemUTC(); // replaceable in tests without Thread.sleep
  private final AtomicReference<String> token = new AtomicReference<>();
  private final Set<CompletableFuture<?>> inFlight = ConcurrentHashMap.newKeySet();
  private McpServer.Handle server;
  // Done once the last start has settled and the listeners before it are closed, off the app's
  // thread; the next start waits for it before it binds, so that starts and closes never overlap.
  private CompletableFuture<Void> settled = CompletableFuture.completedFuture(null);
  private McpProtocol protocol;
  private McpProtocol directProtocol;
  private boolean running;
  private boolean busy;
  private int generation;
  private String error;
  private final List<AgentSession> sessions = new ArrayList<>();
  private int sessionSeq;
  private boolean rotationFailed; // the last Regenerate failed; Try again regenerates
  private boolean ready;

  Agents(Path folder, McpServer.Starter starter, String serverVersion) {
    this.tokenStore = new TokenStore(folder);
    this.starter = starter;
    this.serverVersion = serverVersion;
  }

  boolean running() {
    return running;
  }

  boolean busy() {
    return busy;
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
      stopServer();
    } else if (!was.mcpServer() && now.mcpServer()) {
      startServer(s);
    } else if (now.mcpServer() && !Objects.equals(was.mcpPort(), now.mcpPort())) {
      if (server != null && Objects.equals(server.port(), now.mcpPort())) {
        return; // we just stored the newly assigned free port
      }
      stopServer();
      startServer(s);
    }
  }

  /** Retries starting the MCP server after a start failure (for example once the port is free). */
  void retry(State s) {
    if (s.settings.mcpServer() && !running && !busy) {
      startServer(s);
    }
  }

  private void loadExistingToken(State s) {
    if (s.app == null) {
      return;
    }
    var store = tokenStore;
    s.app.background(
        "read MCP token",
        store::loadExisting,
        loaded -> {
          if (loaded != null && token.get() == null) {
            token.set(loaded);
          }
        },
        _ -> {
          // Checked and reported when the user turns the server on.
        });
  }

  private void startServer(State s) {
    if (rotationFailed) {
      regenerateToken(s); // a token asked to be replaced is not taken back into use; it starts
      return;
    }
    closeSocket();
    error = null;
    busy = true;
    int gen = ++generation;
    int requestedPort = s.settings.mcpPort() == null ? 0 : s.settings.mcpPort();
    var store = tokenStore;
    var serverStarter = starter;
    var previous = settled;
    var mine = new CompletableFuture<Void>();
    settled = mine;
    var posted = serverStarter == null
        ? null
        : new McpProtocol(serverVersion, postedTools(s), clock, IDLE_TIMEOUT);
    s.app.background(
        "start MCP server",
        () -> {
          previous.join();
          var loadedToken = store.loadOrCreate();
          if (serverStarter == null) {
            return new Started(loadedToken, null, null);
          }
          token.set(loadedToken);
          var handle = serverStarter.start(requestedPort, token::get, posted);
          return new Started(loadedToken, handle, posted);
        },
        started -> onStarted(s, gen, started, mine),
        failed -> {
          mine.complete(null);
          onStartFailed(gen, requestedPort, failed);
        });
  }

  private void onStarted(State s, int gen, Started started, CompletableFuture<Void> mine) {
    if (gen != generation || !s.settings.mcpServer() || s.guard.exiting()) {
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

  private void onStartFailed(int gen, int requestedPort, Exception failed) {
    if (gen != generation) {
      return;
    }
    busy = false;
    running = false;
    server = null;
    protocol = null;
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

  /** Stops the MCP server and ends every active agent session. */
  void stopServer() {
    ++generation;
    busy = false;
    running = false;
    error = null;
    sessions.clear();
    clearTransportSessions();
    closeSocket();
    cancelInFlight();
  }

  /** Called on Exit from {@link State#closeAll()}. */
  void stop() {
    stopServer();
  }

  /**
   * Ends every agent session and transport session, generates a fresh 256-bit owner-only token off
   * the app's thread, and updates the live server token.
   */
  void regenerateToken(State s) {
    token.set(null); // the old token opens nothing while the new one is written
    cancelInFlight();
    sessions.clear();
    clearTransportSessions();
    error = null;
    busy = true;
    int gen = ++generation;
    var store = tokenStore;
    s.app.background(
        "regenerate MCP token",
        store::regenerate,
        fresh -> {
          if (gen != generation) {
            return;
          }
          busy = false;
          rotationFailed = false;
          token.set(fresh);
          s.tell("Regenerated the MCP token");
          if (s.settings.mcpServer() && !running) {
            startServer(s);
          }
        },
        failed -> {
          if (gen != generation) {
            return;
          }
          stopServer(); // its token is gone; Try again regenerates before it starts again
          rotationFailed = true;
          error = State.messageOf(failed);
          s.tell("Could not regenerate the MCP token: " + error);
        });
  }

  /** Ends one agent session when the user presses End in the Agents panel. */
  void endSessionByUser(String handle) {
    sessions.removeIf(session -> TokenStore.matches(session.handle, handle));
  }

  /** Ends every agent session that has been idle for at least {@link #IDLE_TIMEOUT}. */
  void pruneIdle() {
    var cutoff = clock.instant().minus(IDLE_TIMEOUT);
    sessions.removeIf(session -> !session.lastActivity.isAfter(cutoff));
  }

  /** Hands an HTTP POST directly to the protocol dispatcher on the app's thread (for app tests). */
  McpResponse dispatchPost(State s, Map<String, List<String>> headers, byte[] body) {
    if (!running) {
      return McpResponse.empty(503);
    }
    ensureDirectProtocol(s);
    return directProtocol.handlePost(headers, body);
  }

  /** Hands an HTTP DELETE directly to the protocol dispatcher on the app's thread (for app tests). */
  McpResponse dispatchDelete(State s, Map<String, List<String>> headers) {
    if (!running) {
      return McpResponse.empty(503);
    }
    ensureDirectProtocol(s);
    return directProtocol.handleDelete(headers);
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
  }

  private void cancelInFlight() {
    for (var future : inFlight) {
      future.completeExceptionally(new IllegalStateException("MCP server stopped"));
    }
    inFlight.clear();
  }

  private McpTools directTools(State s) {
    return new McpTools() {
      @Override
      public ToolResult openSession(String client, String transportSessionId) {
        return handleOpenSession(s, client, transportSessionId);
      }

      @Override
      public ToolResult endSession(String session) {
        return handleEndSession(session);
      }

      @Override
      public ToolResult listConnections() {
        return handleListConnections(s);
      }

      @Override
      public void transportSessionEnded(String transportSessionId) {
        handleTransportSessionEnded(transportSessionId);
      }
    };
  }

  private McpTools postedTools(State s) {
    return new McpTools() {
      @Override
      public ToolResult openSession(String client, String transportSessionId) {
        return onAppThread(s, () -> handleOpenSession(s, client, transportSessionId));
      }

      @Override
      public ToolResult endSession(String session) {
        return onAppThread(s, () -> handleEndSession(session));
      }

      @Override
      public ToolResult listConnections() {
        return onAppThread(s, () -> handleListConnections(s));
      }

      @Override
      public void transportSessionEnded(String transportSessionId) {
        onAppThread(s, () -> {
          handleTransportSessionEnded(transportSessionId);
          return Boolean.TRUE;
        });
      }
    };
  }

  private <T> T onAppThread(State s, Supplier<T> action) {
    var future = new CompletableFuture<T>();
    var credential = McpServer.credential(); // the token the request was let in with
    inFlight.add(future);
    s.app.post(() -> {
      if (future.isDone()) {
        return; // failed meanwhile, as the server stopped or the token was regenerated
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
    pruneIdle();
    if (!running) {
      return McpTools.ToolResult.error("The MCP server is off.");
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

  private McpTools.ToolResult handleEndSession(String handle) {
    pruneIdle();
    boolean removed = sessions.removeIf(session -> TokenStore.matches(session.handle, handle));
    if (!removed) {
      return McpTools.ToolResult.error("Unknown or expired session.");
    }
    return McpTools.ToolResult.ok(McpProtocol.newObject().put("ended", true));
  }

  private McpTools.ToolResult handleListConnections(State s) {
    pruneIdle();
    if (!running) {
      return McpTools.ToolResult.error("The MCP server is off.");
    }
    if (!s.loaded) {
      return McpTools.ToolResult.error("HooriDB is still reading its workspace. Try again.");
    }
    if (s.loadError != null) {
      return McpTools.ToolResult.error("HooriDB could not read its workspace.");
    }
    var root = McpProtocol.newObject();
    var list = root.putArray("connections");
    for (ConnectionProfile p : s.profiles) {
      if (p.agentAccess() == AgentAccess.OFF) {
        continue;
      }
      // Never fall back to p.host(): metadata must never reveal host, port, user or password.
      var safeName = p.name().isBlank() ? p.provider().displayName() : p.name();
      var access = p.agentAccess() == AgentAccess.READ_WRITE ? "read_write" : "read_only";
      list.addObject()
          .put("id", p.id().toString())
          .put("name", safeName)
          .put("provider", p.provider().traits().storedName())
          .put("access", access)
          .put("connected", s.catalog.connected(p.id()));
    }
    return McpTools.ToolResult.ok(root);
  }

  private void handleTransportSessionEnded(String transportSessionId) {
    if (transportSessionId == null) {
      return;
    }
    sessions.removeIf(session -> transportSessionId.equals(session.transportSessionId));
  }

  private void scheduleIdleExpiry(State s, AgentSession session) {
    if (s.app == null) {
      return;
    }
    int expected = session.activity;
    s.app.after(IDLE_TIMEOUT.toSeconds(), () -> {
      if (session.activity == expected) {
        sessions.remove(session);
      }
    });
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
    return "claude mcp add --transport http hooridb http://127.0.0.1:"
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

  /** The rail button beside Workspace and Notices. */
  Rail.Item railItem() {
    var item = Rail.item(Symbol.PLUG_CONNECTED, TITLE);
    if (!sessions.isEmpty()) {
      return item.count(Badge.Kind.ACCENT, Integer.toString(sessions.size()));
    }
    if (error != null) {
      return item.dot(Badge.Kind.DANGER, "MCP server error");
    }
    if (running) {
      return item.dot(Badge.Kind.SUCCESS, "MCP server listening");
    }
    return item;
  }

  /** The status bar item while the MCP server is on, has an error, or has active sessions. */
  El statusItem(State s, boolean modal) {
    if (!running && error == null && sessions.isEmpty()) {
      return null;
    }
    Runnable toggle = modal ? null : () -> togglePanel(s);
    if (error != null) {
      return StatusBar.status(StatusBar.State.ERROR, "Agents: off", toggle).key("agents");
    }
    String text;
    if (sessions.isEmpty()) {
      text = "Agents: listening";
    } else {
      text = sessions.size() == 1 ? "1 agent session" : sessions.size() + " agent sessions";
    }
    return StatusBar.status(StatusBar.State.OK, text, toggle).key("agents");
  }

  private static void togglePanel(State s) {
    s.panel = s.panel == Frame.AGENTS_PANEL ? -1 : Frame.AGENTS_PANEL;
  }

  /** The Agents sidebar panel opened by the rail item or the status bar item. */
  El panel(State s, boolean modal) {
    Theme t = Theme.CURRENT.get();
    Runnable openSettings = modal || s.guard.exiting()
        ? null
        : () -> SettingsWindow.open(s, SettingsWindow.Page.AGENTS);
    El settingsButton = Button.icon(GHOST, Symbol.SETTINGS, "Agent settings", openSettings);
    El body;
    if (error != null) {
      body = col()
          .padding(t.space().s())
          .child(Callout.callout(
              Callout.Kind.DANGER,
              SERVER_OFF,
              error,
              button(SECONDARY, OPEN_SETTINGS, openSettings)));
    } else if (!running) {
      body = emptyState(
          Symbol.PLUG_DISCONNECTED,
          SERVER_OFF,
          "Turn it on in Settings to let AI agents connect to exposed databases.",
          button(SECONDARY, OPEN_SETTINGS, openSettings));
    } else {
      body = runningPanelBody(s, t);
    }
    return Card.flush(Card.toolbar(TITLE, null, settingsButton), body).key("agents-panel");
  }

  private El runningPanelBody(State s, Theme t) {
    var port = activePort(s);
    String address = port == null ? "127.0.0.1" : "127.0.0.1:" + port;
    El status = row()
        .padding(t.space().s())
        .gap(t.space().s())
        .align(Style.Align.CENTER)
        .child(Badge.badge(Badge.Kind.SUCCESS, "Listening"))
        .child(label(Label.Variant.SMALL, address).font(t.type().mono().font().get()));
    if (sessions.isEmpty()) {
      return col()
          .grow(1)
          .minSize(0, 0)
          .child(status)
          .child(emptyState(
              Symbol.PLUG_CONNECTED,
              "No agent sessions",
              "Connected AI agents will appear here once they open a session.",
              null));
    }
    var list = col()
        .gap(t.space().s())
        .padding(0, t.space().s(), t.space().s(), t.space().s());
    for (var session : sessions) {
      list.child(sessionCard(session, t));
    }
    return col().grow(1).minSize(0, 0).child(status).child(list.scroll().grow(1).minSize(0, 0));
  }

  private El sessionCard(AgentSession session, Theme t) {
    String connSummary =
        session.connections.isEmpty() ? "No connections" : String.join(", ", session.connections);
    El header = row()
        .wFull()
        .gap(t.space().s())
        .align(Style.Align.CENTER)
        .child(row()
            .grow(1)
            .minSize(0, 0)
            .gap(t.space().xs())
            .align(Style.Align.CENTER)
            .child(label(Label.Variant.STRONG, session.client).ellipsis())
            .child(Badge.badge(Badge.Kind.NEUTRAL, "Unverified")))
        .child(button(SECONDARY, "End", () -> endSessionByUser(session.handle))
            .key("end-session-" + session.number));
    return col()
        .wFull()
        .padding(t.space().s())
        .gap(t.space().xs())
        .radius(t.radius().medium())
        .fill(t.surface().band())
        .border(t.size().stroke(), t.border().subtle())
        .key("agent-session-" + session.number)
        .child(header)
        .child(label(Label.Variant.SMALL, connSummary).ellipsis());
  }
}
