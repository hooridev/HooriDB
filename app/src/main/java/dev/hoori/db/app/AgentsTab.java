package dev.hoori.db.app;

import static com.rethinkj.ui.El.col;
import static com.rethinkj.ui.El.row;
import static com.rethinkj.ui.kit.Button.Variant.PRIMARY;
import static com.rethinkj.ui.kit.Button.Variant.SECONDARY;
import static com.rethinkj.ui.kit.Button.button;
import static com.rethinkj.ui.kit.EmptyState.emptyState;
import static com.rethinkj.ui.kit.Label.label;

import com.rethinkj.ui.El;
import com.rethinkj.ui.Style;
import com.rethinkj.ui.editor.CodeEditor;
import com.rethinkj.ui.kit.Badge;
import com.rethinkj.ui.kit.Button;
import com.rethinkj.ui.kit.Callout;
import com.rethinkj.ui.kit.Card;
import com.rethinkj.ui.kit.Checkbox;
import com.rethinkj.ui.kit.DataGrid;
import com.rethinkj.ui.kit.Dialog;
import com.rethinkj.ui.kit.Divider;
import com.rethinkj.ui.kit.Format;
import com.rethinkj.ui.kit.Label;
import com.rethinkj.ui.kit.Prop;
import com.rethinkj.ui.kit.Symbol;
import com.rethinkj.ui.kit.TabGroups;
import com.rethinkj.ui.kit.TextField;
import com.rethinkj.ui.kit.Theme;
import dev.hoori.db.core.connection.ConnectionProfile;
import dev.hoori.db.core.mcp.AgentQuery;
import dev.hoori.db.core.mcp.McpProtocol;
import dev.hoori.db.core.sql.TransactionControl;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * The full-width Agents tab in the main tab area: shows the MCP server's state, waiting approval
 * cards (use-connection, SQL query, SQL execute, and SQL commit), active agent sessions with read
 * grants, transaction state, Commit/Rollback controls, per-session action history, and a read-only
 * grid for the last 20 row-returning actions. Holds no session of its own and is not kept across
 * restarts; closing it leaves all waiting requests and sessions in {@link Agents}.
 */
final class AgentsTab implements Tab {

  private static final String OPEN_SETTINGS = "Open settings";
  private static final String SERVER_OFF = "MCP server is off";
  private static final String CONNECTION_FALLBACK = "Connection";
  // Marks what the connection's YOLO approves without asking: its agents' reads.
  private static final String YOLO = "YOLO";
  private static final Format<LocalTime> TIME = Format.time(0);

  /** The tab group currently holding the Agents tab, or the main window's active group. */
  static TabGroups.Group<Tab> group(State s) {
    for (var each : s.tabs.groups()) {
      for (var tab : each.tabs()) {
        if (tab instanceof AgentsTab) {
          return each;
        }
      }
    }
    return s.tabs.main().active();
  }

  /** Opens the Agents tab in the main window, or brings it forward if already open anywhere. */
  static TabGroups.Group<Tab> open(State s) {
    return open(s, false);
  }

  /** Opens or selects the Agents tab unconditionally, as when {@link Guard} asks its question. */
  static TabGroups.Group<Tab> show(State s) {
    var group = open(s, true);
    var app = group.window() != null ? group.window().app() : s.app;
    if (app != null) {
      app.invalidate();
    }
    return group;
  }

  private static TabGroups.Group<Tab> open(State s, boolean force) {
    for (var each : s.tabs.groups()) {
      for (int i = 0; i < each.tabs().size(); i++) {
        if (each.tabs().get(i) instanceof AgentsTab) {
          if (force || !Frame.waits(s, each)) { // a question of its window stays in front
            s.tabs.select(each, i);
          }
          s.raise(each);
          return each;
        }
      }
    }
    var main = s.tabs.main().active();
    if (!force && Frame.waits(s, main)) { // its question first; the tab opens on the next press
      s.raise(main);
      return main;
    }
    s.tabs.add(main, main.tabs().size(), new AgentsTab());
    s.raise(main);
    return main;
  }

  /** The {@link Guard} question dialog shown while an agent transaction is open or possibly open. */
  static El question(State s, Agents agents) {
    if (!(s.guard.pending instanceof Guard.Pending.Question asked) || asked.tab() != agents) {
      return null;
    }
    var scope = Agents.scopeOf(s, asked.owner()).orElse(null);
    int count = Math.max(1, agents.openTransactionCount(scope));
    boolean busy = agents.hasRunningWrite(scope);
    String title = count == 1 ? "Roll back agent transaction?" : "Roll back agent transactions?";
    String intro = count == 1
        ? "An AI agent session holds an open or possibly open transaction."
        : count + " AI agent transactions are open or possibly open.";
    String runningNote = busy ? " Any running write will settle before rolling back." : "";
    String prompt = intro + runningNote + " Roll back " + (count == 1 ? "it" : "them") + " before "
        + asked.what() + "?";
    Runnable cancel = () -> s.guard.pending = null;
    El keep = button(SECONDARY, "Cancel", cancel).key("answer-cancel");
    El rollback = button(
            SECONDARY,
            "Roll back",
            () -> agents.confirmGuard(s, asked),
            Button.options().tone(Button.Tone.DANGER))
        .key("answer-rollback");
    // Enter cancels (keeps the transaction), as a rollback cannot be taken back.
    return Dialog.dialog(
            title,
            col().w(ConnectionDialog.width()).child(label(prompt).wrapText()),
            List.of(keep, rollback),
            keep,
            cancel)
        .key("agents-guard-question");
  }

  // The call that asked, with its target, so that two requests of one connection tell apart.
  static String asked(AgentCatalog.Operation operation) {
    return switch (operation) {
      case AgentCatalog.Operation.ListObjects(var db, var schema) ->
        "list_objects " + target(db, schema, null);
      case AgentCatalog.Operation.Describe(var db, var schema, var table) ->
        "describe " + target(db, schema, table);
    };
  }

  /** Target label of a catalog operation without its tool prefix, for session action rows. */
  static String operationTarget(AgentCatalog.Operation operation) {
    return switch (operation) {
      case AgentCatalog.Operation.ListObjects(var db, var schema) -> target(db, schema, null);
      case AgentCatalog.Operation.Describe(var db, var schema, var table) ->
        target(db, schema, table);
    };
  }

  // Each name quoted on its own, so that a dot in a name cannot pass for a level.
  private static String target(String... parts) {
    var named = Arrays.stream(parts)
        .filter(part -> part != null && !part.isEmpty())
        .map(part -> '"' + part.replace("\"", "\"\"") + '"')
        .toList();
    return named.isEmpty() ? "(databases)" : String.join(".", named);
  }

  /** The tab's title: "Agents", or "Agents (n)" while n approval requests wait. */
  String tabTitle(State s) {
    int count = s.agents.waitingRequests().size();
    return count == 0 ? Agents.TITLE : Agents.TITLE + " (" + count + ")";
  }

  @Override
  public void close() {
    // Holds no session of its own: waiting requests and agent sessions stay in State.agents.
  }

  /** Renders the full-width Agents tab. */
  El view(State s, boolean modal) {
    Theme t = Theme.CURRENT.get();
    Runnable openSettings = modal || s.guard.exiting()
        ? null
        : () -> SettingsWindow.open(s, SettingsWindow.Page.AGENTS);
    El top = toolbar(s, t, openSettings);
    El body = body(s, t, modal, openSettings);
    El footer = Card.footer(label(Label.Variant.MUTED, summary(s)).key("count").ellipsis())
        .key("footer");
    return col()
        .grow(1)
        .minSize(0, 0)
        .key("agents-tab")
        .child(top)
        .child(Divider.divider())
        .child(body)
        .child(footer);
  }

  private static El toolbar(State s, Theme t, Runnable openSettings) {
    var actions = new ArrayList<El>();
    if (s.agents.error() != null) {
      actions.add(Badge.badge(Badge.Kind.DANGER, "Off"));
    } else if (!s.agents.running()) {
      actions.add(Badge.badge(Badge.Kind.NEUTRAL, "Off"));
    } else {
      String address = (s.settings.mcpAllInterfaces() ? "All interfaces · " : "127.0.0.1:")
          + s.agents.displayedPort(s);
      actions.add(Badge.badge(Badge.Kind.SUCCESS, "Listening"));
      actions.add(
          label(Label.Variant.SMALL, address).font(t.type().mono().font().get()));
    }
    actions.add(Card.spacer());
    actions.add(button(SECONDARY, Symbol.SETTINGS, "Settings", openSettings).key("agent-settings"));
    return Card.toolbar(Agents.TITLE, null, actions.toArray(El[]::new));
  }

  private static El body(State s, Theme t, boolean modal, Runnable openSettings) {
    if (s.agents.error() != null) {
      return col()
          .grow(1)
          .minSize(0, 0)
          .padding(t.space().xl())
          .child(Callout.callout(
              Callout.Kind.DANGER,
              SERVER_OFF,
              s.agents.error(),
              button(SECONDARY, OPEN_SETTINGS, openSettings)));
    }
    if (!s.agents.running()) {
      return emptyState(
          Symbol.PLUG_DISCONNECTED,
          SERVER_OFF,
          "Turn it on in Settings to let AI agents connect to exposed databases.",
          button(SECONDARY, OPEN_SETTINGS, openSettings));
    }
    var waiting = s.agents.waitingRequests();
    var sessions = s.agents.sessions();
    if (waiting.isEmpty() && sessions.isEmpty()) {
      return emptyState(
          Symbol.PLUG_CONNECTED,
          "No agent sessions",
          "Connected AI agents will appear here once they open a session.",
          null);
    }
    var content = col().wFull().padding(t.space().xl()).gap(t.space().xl());
    if (!waiting.isEmpty()) {
      var cards = col().wFull().gap(t.space().m());
      for (var req : waiting) {
        cards.child(requestCard(s, req, t, modal));
      }
      content.child(col()
          .wFull()
          .gap(t.space().s())
          .child(label(Label.Variant.SECTION, "Waiting approval"))
          .child(cards));
    }
    if (!sessions.isEmpty()) {
      var cards = col().wFull().gap(t.space().m());
      for (var session : sessions) {
        cards.child(sessionCard(s, session, t, modal));
      }
      content.child(col()
          .wFull()
          .gap(t.space().s())
          .child(label(Label.Variant.SECTION, "Sessions"))
          .child(cards));
    }
    return content.scroll().grow(1).minSize(0, 0);
  }

  private static El requestCard(State s, Agents.AgentRequest req, Theme t, boolean modal) {
    var profile = s.profile(req.connectionId);
    String connName = profile == null ? CONNECTION_FALLBACK : Agents.safeConnectionName(profile);
    boolean connected = s.catalog.connected(req.connectionId);
    boolean disabled = modal || s.guard.exiting();
    boolean blocked = disabled || s.agents.isPaused(s, req.connectionId);

    El top = row()
        .wFull()
        .gap(t.space().s())
        .align(Style.Align.CENTER)
        .child(Badge.badge(Badge.Kind.WARNING, requestBadge(req.kind)))
        // The client names itself; nothing proves it, which the badge says beside the request.
        .child(Badge.badge(Badge.Kind.NEUTRAL, "Client unverified"))
        .child(Card.spacer())
        .child(label(Label.Variant.SMALL, "#" + req.number));

    El headline = label(Label.Variant.STRONG, req.session.client + requestVerb(req.kind) + connName)
        .wrapText();

    El meta = requestMeta(s, req, profile, connName, t);
    var body = col().wFull().gap(t.space().s()).child(top).child(headline).child(meta);
    switch (req.kind) {
      case QUERY -> addQueryDetails(body, s, req, profile, connected, blocked, t);
      case EXECUTE -> addExecuteDetails(body, s, req, profile, connected, t);
      case COMMIT -> addCommitDetails(body, s, req, profile, t);
      case USE_CONNECTION, CATALOG -> addCatalogDetails(body, req, connected);
    }
    body.child(requestActions(s, req, disabled, blocked, t));
    return Card.card(Card.Variant.OUTLINED, body).wFull().key("agent-request-" + req.number);
  }

  private static String requestBadge(Agents.RequestKind kind) {
    return switch (kind) {
      case QUERY -> "Query";
      case EXECUTE -> "Execute";
      case COMMIT -> "Commit";
      case USE_CONNECTION, CATALOG -> "Use connection";
    };
  }

  private static String requestVerb(Agents.RequestKind kind) {
    return switch (kind) {
      case QUERY -> " wants to query ";
      case EXECUTE -> " wants to execute on ";
      case COMMIT -> " wants to commit on ";
      case USE_CONNECTION, CATALOG -> " wants to use ";
    };
  }

  private static El requestMeta(
      State s, Agents.AgentRequest req, ConnectionProfile profile, String connName, Theme t) {
    String db = displayDatabase(s, req, profile);
    return row()
        .wFull()
        .wrap()
        .gap(t.space().s())
        .align(Style.Align.CENTER)
        .child(
            profile == null || profile.color() == null
                ? null
                : ConnectionColors.mark(profile.color()))
        .child(label(Label.Variant.SMALL, connName).ellipsis())
        .child(
            profile == null
                ? null
                : label(Label.Variant.SMALL, "· " + profile.provider().displayName()))
        .child(db == null ? null : label(Label.Variant.SMALL, "· " + db).ellipsis());
  }

  private static String displayDatabase(
      State s, Agents.AgentRequest req, ConnectionProfile profile) {
    var target = req.targetDatabase();
    if (target != null && !target.isEmpty()) {
      return target;
    }
    if (req.kind != Agents.RequestKind.QUERY
        && req.kind != Agents.RequestKind.EXECUTE
        && req.kind != Agents.RequestKind.COMMIT) {
      return null;
    }
    if (req.kind == Agents.RequestKind.EXECUTE || req.kind == Agents.RequestKind.COMMIT) {
      var ws = req.session.writeSession(req.connectionId);
      if (ws != null && ws.pinnedDatabase != null && !ws.pinnedDatabase.isEmpty()) {
        return ws.pinnedDatabase;
      }
    }
    var live = s.catalog.live(req.connectionId);
    if (live != null
        && live.phase instanceof Live.Connected c
        && c.database() != null
        && !c.database().isEmpty()) {
      return c.database();
    }
    if (profile != null && !profile.database().isEmpty()) {
      return profile.database();
    }
    return profile != null && profile.provider().keepsDocuments()
        ? profile.provider().documents().defaultDatabase()
        : null;
  }

  private static void addCatalogDetails(El body, Agents.AgentRequest req, boolean connected) {
    body.child(label(Label.Variant.SMALL, "Asks for: " + asked(req.operation)).ellipsis());
    String note = connected
        ? "Lets this session read its catalog."
        : "Connects the database and lets this session read its catalog.";
    body.child(label(Label.Variant.SMALL, note).wrapText());
  }

  private static void addQueryDetails(
      El body,
      State s,
      Agents.AgentRequest req,
      ConnectionProfile profile,
      boolean connected,
      boolean blocked,
      Theme t) {
    String asks = req.maxRows == AgentQuery.DEFAULT_MAX_ROWS
        ? "Asks for: query"
        : "Asks for: query (max " + req.maxRows + " rows)";
    body.child(label(Label.Variant.SMALL, asks).ellipsis());

    addRepeatNotice(body, s, req, McpProtocol.TOOL_QUERY);
    body.child(statementEditor(s, req, profile, req.maskedStatement, "query-statement-", t));

    if (profile != null) {
      var warnings = AgentQueries.warnings(req.statement, profile.provider());
      if (!warnings.isEmpty()) {
        body.child(Callout.callout(Callout.Kind.WARNING, "Caution", String.join(" ", warnings))
            .key("query-warnings-" + req.number));
      }
    }

    boolean documents = profile != null && profile.provider().keepsDocuments();
    String note = (connected ? "" : "Connects the database. ")
        + (documents
            ? "Runs on a read-only session; only read commands are allowed."
            : "Runs in a read-only transaction that is rolled back. A function a SELECT calls may"
                + " still act.");
    body.child(label(Label.Variant.SMALL, note).wrapText());

    body.child(Checkbox.checkbox(
            req.grantReads,
            "Allow reads of this connection for this session",
            blocked ? null : () -> req.grantReads = !req.grantReads)
        .key("grant-reads-" + req.number));
  }

  private static void addExecuteDetails(
      El body,
      State s,
      Agents.AgentRequest req,
      ConnectionProfile profile,
      boolean connected,
      Theme t) {
    boolean documents = profile != null && profile.provider().keepsDocuments();
    var ws = req.session.writeSession(req.connectionId);
    boolean commitsImplicitly = !documents
        && profile != null
        && TransactionControl.commits(req.statement, profile.provider());
    body.child(label(
            Label.Variant.SMALL,
            documents
                ? "No transaction (takes effect immediately; cannot be rolled back)"
                : executeTransactionLine(ws, commitsImplicitly))
        .wrapText());

    addRepeatNotice(body, s, req, McpProtocol.TOOL_EXECUTE);
    body.child(statementEditor(s, req, profile, req.maskedStatement, "execute-statement-", t));

    if (profile != null) {
      var warnings = AgentWrites.warnings(req.statement, profile.provider());
      if (!warnings.isEmpty()) {
        body.child(Callout.callout(Callout.Kind.WARNING, "Caution", String.join(" ", warnings))
            .key("execute-warnings-" + req.number));
      }
    }

    body.child(
        label(Label.Variant.SMALL, executeNote(profile, connected, documents, commitsImplicitly))
            .wrapText());
  }

  private static String executeNote(
      ConnectionProfile profile, boolean connected, boolean documents, boolean commitsImplicitly) {
    var parts = new ArrayList<String>(3);
    if (!connected) {
      parts.add("Connects the database.");
    }
    if (documents) {
      parts.add("Takes effect immediately and cannot be rolled back.");
    } else if (commitsImplicitly) {
      parts.add("Runs immediately and commits implicitly.");
    } else {
      parts.add("Runs in an open transaction until committed or rolled back.");
    }
    String storageNote =
        profile == null ? null : AgentWrites.nonTransactionalNote(profile.provider());
    if (storageNote != null) {
      parts.add(storageNote);
    }
    return String.join(" ", parts);
  }

  private static String executeTransactionLine(
      AgentWrites.WriteSession ws, boolean commitsImplicitly) {
    if (ws == null || ws.txState() == AgentWrites.TxState.NONE) {
      return commitsImplicitly
          ? "Transaction: none (commits immediately)"
          : "Transaction: none (starts a new transaction)";
    }
    if (ws.failed()) {
      return "Transaction: open (failed — roll back required)";
    }
    if (ws.txState() == AgentWrites.TxState.POSSIBLY_OPEN) {
      return "Transaction: possibly open";
    }
    return "Transaction: open (" + statementCount(ws.statements.size()) + " so far)";
  }

  private static void addCommitDetails(
      El body, State s, Agents.AgentRequest req, ConnectionProfile profile, Theme t) {
    var ws = req.session.writeSession(req.connectionId);
    String stateText =
        ws != null && ws.txState() == AgentWrites.TxState.POSSIBLY_OPEN ? "possibly open" : "open";
    int count = req.commitStatements.size();
    body.child(
        label(Label.Variant.SMALL, "Transaction: " + stateText + " · " + statementCount(count))
            .ellipsis());
    if (req.commitChanged) {
      body.child(Callout.callout(
              Callout.Kind.WARNING,
              "Transaction changed",
              "A statement was added since this commit was shown. Review the updated list before"
                  + " approving.")
          .key("commit-changed-" + req.number));
    }
    body.child(label(Label.Variant.SMALL, "Statements in this transaction (" + count + ")"));
    body.child(statementEditor(
        s, req, profile, formatCommitStatements(req.commitStatements), "commit-statements-", t));
    body.child(label(
            Label.Variant.SMALL,
            "Approving sends COMMIT for these statements. HooriDB checks the transaction status"
                + " before committing.")
        .wrapText());
  }

  private static String formatCommitStatements(List<String> statements) {
    if (statements.isEmpty()) {
      return "-- (no statements recorded)";
    }
    var sb = new StringBuilder();
    for (int i = 0; i < statements.size(); i++) {
      if (i > 0) {
        sb.append("\n\n");
      }
      String stmt = statements.get(i).strip();
      sb.append("-- ").append(i + 1).append('\n').append(stmt);
      if (!stmt.endsWith(";")) {
        sb.append(';');
      }
    }
    return sb.toString();
  }

  private static void addRepeatNotice(El body, State s, Agents.AgentRequest req, String tool) {
    var prior = req.session.history.previous(
        new AgentHistory.Target(req.connectionId, req.targetDatabase(), tool, req.maskedStatement));
    if (prior != null) {
      String at = TIME.text(LocalTime.ofInstant(prior.at(), s.zone));
      body.child(Callout.callout(
              Callout.Kind.INFO,
              "Repeated statement",
              Callout.options()
                  .variant(Callout.Variant.NEUTRAL)
                  .text("Same statement ran at " + at + " (" + outcomeSummary(prior.summary())
                      + ")."))
          .key("repeat-notice-" + req.number));
    }
  }

  private static El statementEditor(
      State s,
      Agents.AgentRequest req,
      ConnectionProfile profile,
      String text,
      String keyPrefix,
      Theme t) {
    String sqlText = text == null ? "" : text;
    long lines = Math.max(1L, sqlText.lines().count());
    return CodeEditor.embedded(CodeEditor.codeEditor(
                s.app,
                sqlText,
                req.editor,
                profile == null ? null : Syntax.of(profile.provider()),
                null)
            .key(keyPrefix + req.number)
            .label("Statement for request " + req.number))
        .h(Math.clamp(lines + 1L, 3, 10) * t.size().control())
        .wFull();
  }

  private static String statementCount(int count) {
    return count == 1 ? "1 statement" : count + " statements";
  }

  private static El requestActions(
      State s, Agents.AgentRequest req, boolean disabled, boolean blocked, Theme t) {
    El reason = TextField.textField(
            Prop.of(() -> req.rejectReason, v -> req.rejectReason = v),
            "Reason for rejecting (optional)")
        .label("Reject reason for request " + req.number)
        .key("reject-reason-" + req.number)
        .grow(1);

    return row()
        .wFull()
        .gap(t.space().s())
        .align(Style.Align.CENTER)
        .child(reason)
        .child(button(
                SECONDARY,
                "Reject",
                disabled ? null : () -> s.agents.reject(s, req),
                Button.options().tone(Button.Tone.DANGER))
            .key("reject-request-" + req.number))
        .child(button(PRIMARY, "Approve", blocked ? null : () -> s.agents.approve(s, req))
            // Enter, meant for something else as a card appears, never approves; Space does.
            .onKeyFirst(k -> k.name().equals("Enter"))
            .key("approve-request-" + req.number));
  }

  private static El sessionCard(State s, Agents.AgentSession session, Theme t, boolean modal) {
    El header = row()
        .wFull()
        .gap(t.space().s())
        .align(Style.Align.CENTER)
        .child(label(Label.Variant.STRONG, session.client).ellipsis())
        .child(Badge.badge(Badge.Kind.NEUTRAL, "Unverified"))
        .child(Card.spacer())
        .child(button(
                SECONDARY,
                "End",
                modal || s.guard.exiting()
                    ? null
                    : () -> s.agents.endSessionByUser(s, session.handle))
            .key("end-session-" + session.number));

    var body = col()
        .wFull()
        .gap(t.space().s())
        .child(header)
        .child(sessionConnections(s, session, t))
        .child(sessionTransactions(s, session, t, modal));
    if (!session.history.actions().isEmpty()) {
      body.child(Divider.divider()).child(sessionActions(s, session, t, modal));
    }
    return Card.card(Card.Variant.OUTLINED, body).wFull().key("agent-session-" + session.number);
  }

  private static El sessionTransactions(
      State s, Agents.AgentSession session, Theme t, boolean modal) {
    var active = new ArrayList<AgentWrites.WriteSession>();
    for (var ws : session.writes.values()) {
      if (ws.atStake()) {
        active.add(ws);
      }
    }
    if (active.isEmpty()) {
      return row()
          .wFull()
          .gap(t.space().s())
          .align(Style.Align.CENTER)
          .child(label(Label.Variant.SMALL, "Transaction:"))
          .child(Badge.badge(Badge.Kind.NEUTRAL, "None"));
    }
    var list = col().wFull().gap(t.space().xs());
    for (var ws : active) {
      list.child(transactionRow(s, session, ws, t, modal));
    }
    return list;
  }

  private static El transactionRow(
      State s, Agents.AgentSession session, AgentWrites.WriteSession ws, Theme t, boolean modal) {
    var profile = s.profile(ws.connectionId);
    String connName = profile == null ? CONNECTION_FALLBACK : Agents.safeConnectionName(profile);
    String db =
        ws.pinnedDatabase != null && !ws.pinnedDatabase.isEmpty() ? ws.pinnedDatabase : null;
    boolean blocked = modal || s.guard.exiting() || s.agents.isPaused(s, ws.connectionId);
    Runnable doCommit = blocked || !ws.canCommit()
        ? null
        : () -> s.agents.commitByUser(s, session, ws.connectionId);
    Runnable doRollback = blocked || !ws.canRollback()
        ? null
        : () -> s.agents.rollbackByUser(s, session, ws.connectionId);

    return row()
        .wFull()
        .wrap()
        .gap(t.space().s())
        .align(Style.Align.CENTER)
        .key("agent-tx-" + session.number + "-" + ws.connectionId)
        .child(label(Label.Variant.SMALL, "Transaction:"))
        .child(
            profile == null || profile.color() == null
                ? null
                : ConnectionColors.mark(profile.color()))
        .child(label(Label.Variant.SMALL, connName).ellipsis())
        .child(db == null ? null : label(Label.Variant.SMALL, "· " + db).ellipsis())
        .child(transactionBadge(ws))
        .child(label(Label.Variant.SMALL, transactionDetail(ws)))
        .child(Card.spacer())
        .child(button(SECONDARY, "Commit", doCommit)
            .key("commit-tx-" + session.number + "-" + ws.connectionId))
        .child(button(SECONDARY, "Rollback", doRollback, Button.options().tone(Button.Tone.DANGER))
            .key("rollback-tx-" + session.number + "-" + ws.connectionId));
  }

  private static El transactionBadge(AgentWrites.WriteSession ws) {
    if (ws.txState() == AgentWrites.TxState.POSSIBLY_OPEN) {
      return Badge.badge(Badge.Kind.DANGER, "Possibly open");
    }
    if (ws.failed()) {
      return Badge.badge(Badge.Kind.DANGER, "Open (failed)");
    }
    return Badge.badge(Badge.Kind.WARNING, "Open");
  }

  private static String transactionDetail(AgentWrites.WriteSession ws) {
    if (ws.runningCommit) {
      return "Committing…";
    }
    if (ws.runningRollbacks > 0) {
      return "Rolling back…";
    }
    if (ws.runningExecute != null) {
      return "Running…";
    }
    return statementCount(ws.statements.size());
  }

  private static El sessionConnections(State s, Agents.AgentSession session, Theme t) {
    var profiles = new ArrayList<ConnectionProfile>();
    var ids = new LinkedHashSet<>(session.approvedConnections);
    ids.addAll(session.yoloConnections);
    for (var id : ids) {
      var profile = s.profile(id);
      if (profile != null) {
        profiles.add(profile);
      }
    }
    if (profiles.isEmpty()) {
      return label(Label.Variant.SMALL, "No connections");
    }
    var line = row()
        .wFull()
        .wrap()
        .gap(t.space().m())
        .align(Style.Align.CENTER)
        .child(label(Label.Variant.SMALL, "Connections:"));
    for (var profile : profiles) {
      var item = row()
          .gap(t.space().xs())
          .align(Style.Align.CENTER)
          .child(profile.color() == null ? null : ConnectionColors.mark(profile.color()))
          .child(label(Label.Variant.SMALL, Agents.safeConnectionName(profile)));
      if (profile.agentAutoApprove()) {
        item.child(Badge.badge(Badge.Kind.DANGER, YOLO));
      } else if (session.readGrants.contains(profile.id())) {
        item.child(Badge.badge(Badge.Kind.ACCENT, "Reads allowed"));
      }
      line.child(item);
    }
    return line;
  }

  private static El sessionActions(State s, Agents.AgentSession session, Theme t, boolean modal) {
    var list = col().wFull().gap(t.space().xs());
    var actions = session.history.actions();
    list.child(label(Label.Variant.SMALL, "Actions (" + actions.size() + ")"));
    for (var action : actions.reversed()) {
      boolean opened = session.history.opened(action);
      list.child(actionRow(s, session, action, opened, t, modal));
      if (action.summary().warnings() != null) {
        list.child(label(Label.Variant.SMALL, action.summary().warnings())
            .wrapText()
            .key("agent-action-warnings-" + session.number + "-" + action.number()));
      }
      if (opened) {
        list.child(actionGrid(s, session, action, t));
      }
    }
    return list;
  }

  private static El actionRow(
      State s,
      Agents.AgentSession session,
      AgentHistory.Action action,
      boolean opened,
      Theme t,
      boolean modal) {
    String time = TIME.text(LocalTime.ofInstant(action.at(), s.zone));
    String brief = ConsoleTab.brief(action.target().statement());
    var result = action.summary();
    String rowsText = null;
    if (result.rowCount() >= 0) {
      String cut = result.truncated() ? " (truncated)" : "";
      rowsText = ConsoleTab.rows(result.rowCount()) + cut + " ·";
    } else if (result.affectedRows() >= 0) {
      rowsText = ConsoleTab.rows(result.affectedRows()) + " changed ·";
    }
    String took = Format.DURATION.text(result.duration());
    El toggle = null;
    if (session.history.rows(action) != null) {
      Runnable flip = modal ? null : () -> session.history.toggle(action);
      toggle = button(SECONDARY, opened ? "Hide rows" : "View rows", flip)
          .key("action-rows-" + session.number + "-" + action.number());
    }

    return row()
        .wFull()
        .gap(t.space().s())
        .align(Style.Align.CENTER)
        .key("agent-action-" + session.number + "-" + action.number())
        .child(label(Label.Variant.SMALL, time).font(t.type().mono().font().get()))
        .child(Badge.badge(Badge.Kind.NEUTRAL, action.target().tool()))
        .child(action.autoApproved() ? Badge.badge(Badge.Kind.DANGER, YOLO) : null)
        .child(label(Label.Variant.SMALL, brief)
            .font(t.type().mono().font().get())
            .grow(1)
            .minSize(0, 0) // a long statement gives way to its outcome and View rows
            .ellipsis())
        .child(rowsText == null ? null : label(Label.Variant.SMALL, rowsText))
        .child(label(Label.Variant.SMALL, took))
        .child(Badge.badge(outcomeBadgeKind(result.outcome()), result.outcome()))
        .child(toggle);
  }

  private static El actionGrid(
      State s, Agents.AgentSession session, AgentHistory.Action action, Theme t) {
    var data = session.history.rows(action);
    String title = "Rows sent to agent · "
        + ConsoleTab.rows(data.rows.size())
        + (action.summary().truncated() ? " (truncated)" : "");
    El bar = row()
        .wFull()
        .align(Style.Align.CENTER)
        .child(label(Label.Variant.SMALL, title).ellipsis())
        .child(Card.spacer())
        .child(Button.close(session.history::closeRows)
            .label("Close rows")
            .key("close-action-rows-" + session.number + "-" + action.number()));

    El body;
    if (data.fields.isEmpty()) {
      body = col()
          .wFull()
          .padding(t.space().m())
          .child(label(Label.Variant.MUTED, "No columns returned."));
    } else {
      var moments = Cells.Moments.of(s);
      data.momentsShown = Cells.refreshed(data.find, data.momentsShown, moments);
      var columns = new ArrayList<DataGrid.Column>(data.fields.size());
      for (int c = 0; c < data.fields.size(); c++) {
        int colIdx = c;
        columns.add(Cells.column(
            data.fields.get(c), data.widths, c, row -> data.rows.get(row).get(colIdx), moments));
      }
      var options = DataGrid.options()
          .select(data.selection)
          .onResize((c, w) -> data.widths[c] = w)
          .fitColumns(data.fit)
          .rowNumbers()
          .columnLines(true)
          .nullBadge(true)
          .copy(s.app.clipboard())
          .find(s.app, data.find)
          .nullText(Cells.nullText(s.settings.copyNull()));
      float height = Math.clamp(data.rows.size() + 2L, 4, 10) * t.size().control();
      body = DataGrid.dataGrid(columns, data.rows.size(), options)
          .key("agent-action-grid-" + session.number + "-" + action.number())
          .label("Rows of action " + action.number())
          .wFull()
          .h(height);
    }
    return Card.card(
            Card.Variant.OUTLINED,
            col()
                .wFull()
                .gap(t.space().xs())
                .child(bar)
                .child(Divider.divider())
                .child(body))
        .wFull()
        .key("agent-action-rows-panel-" + session.number + "-" + action.number());
  }

  private static Badge.Kind outcomeBadgeKind(String outcome) {
    if (outcome.endsWith(" warning") || outcome.endsWith(" warnings")) {
      return Badge.Kind.WARNING;
    }
    return switch (outcome) {
      case "OK", "Committed", "Rolled back" -> Badge.Kind.SUCCESS;
      case "Truncated", "Rejected", "Cancelled", "Expired", "Timed out", "Withdrawn" ->
        Badge.Kind.WARNING;
      default -> Badge.Kind.DANGER;
    };
  }

  private static String outcomeSummary(AgentHistory.Summary result) {
    if (result.rowCount() >= 0) {
      return result.outcome() + ", " + ConsoleTab.rows(result.rowCount());
    }
    if (result.affectedRows() >= 0) {
      return result.outcome() + ", " + ConsoleTab.rows(result.affectedRows()) + " changed";
    }
    return result.outcome();
  }

  private static String summary(State s) {
    if (s.agents.error() != null) {
      return "MCP server error";
    }
    if (!s.agents.running()) {
      return "MCP server off";
    }
    int waiting = s.agents.waitingRequests().size();
    int sessions = s.agents.sessions().size();
    int openTx = s.agents.openTransactionCount();
    var parts = new ArrayList<String>(3);
    if (waiting > 0) {
      parts.add(waiting + " waiting approval");
    }
    if (openTx > 0) {
      parts.add(openTx == 1 ? "1 open transaction" : openTx + " open transactions");
    }
    if (sessions > 0) {
      parts.add(sessions == 1 ? "1 session" : sessions + " sessions");
    }
    return parts.isEmpty() ? "No sessions" : String.join(" · ", parts);
  }
}
