package dev.hoori.db.app;

import static com.rethinkj.ui.El.col;
import static com.rethinkj.ui.El.row;
import static com.rethinkj.ui.kit.Button.Variant.GHOST;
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
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Arrays;

/**
 * The full-width Agents tab in the main tab area: shows the MCP server's state, waiting approval
 * cards (use-connection and SQL query), active agent sessions with read grants, per-session action
 * history, and a read-only grid for the last 20 row-returning actions. Holds no session of its own
 * and is not kept across restarts; closing it leaves all waiting requests and sessions in {@link
 * Agents}.
 */
final class AgentsTab implements Tab {

  private static final String OPEN_SETTINGS = "Open settings";
  private static final String SERVER_OFF = "MCP server is off";
  private static final Format<LocalTime> TIME = Format.time(0);

  /** Opens the Agents tab in the main window, or brings it forward if already open anywhere. */
  static TabGroups.Group<Tab> open(State s) {
    for (var each : s.tabs.groups()) {
      for (int i = 0; i < each.tabs().size(); i++) {
        if (each.tabs().get(i) instanceof AgentsTab) {
          if (!Frame.waits(s, each)) { // a question of its window stays in front
            s.tabs.select(each, i);
          }
          s.raise(each);
          return each;
        }
      }
    }
    var main = s.tabs.main().active();
    if (Frame.waits(s, main)) { // its question first; the tab opens on the next press
      s.raise(main);
      return main;
    }
    s.tabs.add(main, main.tabs().size(), new AgentsTab());
    s.raise(main);
    return main;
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
      var port = s.agents.activePort(s);
      String address = port == null ? "127.0.0.1" : "127.0.0.1:" + port;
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
    String connName = profile == null ? "Connection" : Agents.safeConnectionName(profile);
    boolean isQuery = req.kind == Agents.RequestKind.QUERY;
    boolean connected = s.catalog.connected(req.connectionId);
    boolean disabled = modal || s.guard.exiting();
    boolean blocked = disabled || s.agents.isPaused(s, req.connectionId);

    El top = row()
        .wFull()
        .gap(t.space().s())
        .align(Style.Align.CENTER)
        .child(Badge.badge(Badge.Kind.WARNING, isQuery ? "Query" : "Use connection"))
        // The client names itself; nothing proves it, which the badge says beside the request.
        .child(Badge.badge(Badge.Kind.NEUTRAL, "Client unverified"))
        .child(Card.spacer())
        .child(label(Label.Variant.SMALL, "#" + req.number));

    String verb = isQuery ? " wants to query " : " wants to use ";
    El headline =
        label(Label.Variant.STRONG, req.session.client + verb + connName).wrapText();

    El meta = requestMeta(s, req, profile, connName, t);
    var body = col().wFull().gap(t.space().s()).child(top).child(headline).child(meta);
    if (isQuery) {
      addQueryDetails(body, s, req, profile, connected, blocked, t);
    } else {
      addCatalogDetails(body, req, connected);
    }
    body.child(requestActions(s, req, disabled, blocked, t));
    return Card.card(Card.Variant.OUTLINED, body).wFull().key("agent-request-" + req.number);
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
    if (req.database != null && !req.database.isEmpty()) {
      return req.database;
    }
    if (req.kind != Agents.RequestKind.QUERY) {
      return null;
    }
    var live = s.catalog.live(req.connectionId);
    if (live != null
        && live.phase instanceof Live.Connected c
        && c.database() != null
        && !c.database().isEmpty()) {
      return c.database();
    }
    return profile != null && !profile.database().isEmpty() ? profile.database() : null;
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

    var prior = req.session.lastMatchingQuery(req.connectionId, req.database, req.maskedStatement);
    if (prior != null) {
      String at = TIME.text(LocalTime.ofInstant(prior.at, s.zone));
      body.child(Callout.callout(
              Callout.Kind.INFO,
              "Repeated statement",
              "Same statement ran at " + at + " (" + outcomeSummary(prior) + ").")
          .key("repeat-notice-" + req.number));
    }

    String sqlText = req.maskedStatement == null ? "" : req.maskedStatement;
    long lines = Math.max(1L, sqlText.lines().count());
    El code = CodeEditor.embedded(CodeEditor.codeEditor(
                s.app,
                sqlText,
                req.editor,
                profile == null ? null : Syntax.of(profile.provider()),
                null)
            .key("query-statement-" + req.number)
            .label("Statement for request " + req.number))
        .h(Math.clamp(lines + 1L, 3, 10) * t.size().control())
        .wFull();
    body.child(code);

    if (profile != null) {
      var warnings = AgentQueries.warnings(req.statement, profile.provider());
      if (!warnings.isEmpty()) {
        body.child(Callout.callout(Callout.Kind.WARNING, "Caution", String.join(" ", warnings))
            .key("query-warnings-" + req.number));
      }
    }

    String note = (connected ? "" : "Connects the database. ")
        + "Runs in a read-only transaction that is rolled back. A function a SELECT calls may"
        + " still act.";
    body.child(label(Label.Variant.SMALL, note).wrapText());

    body.child(Checkbox.checkbox(
            req.grantReads,
            "Allow reads of this connection for this session",
            blocked ? null : () -> req.grantReads = !req.grantReads)
        .key("grant-reads-" + req.number));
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

    var body =
        col().wFull().gap(t.space().s()).child(header).child(sessionConnections(s, session, t));
    if (!session.actions.isEmpty()) {
      body.child(Divider.divider()).child(sessionActions(s, session, t, modal));
    }
    return Card.card(Card.Variant.OUTLINED, body).wFull().key("agent-session-" + session.number);
  }

  private static El sessionConnections(State s, Agents.AgentSession session, Theme t) {
    var profiles = new ArrayList<ConnectionProfile>();
    for (var id : session.approvedConnections) {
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
      if (session.readGrants.contains(profile.id())) {
        item.child(Badge.badge(Badge.Kind.ACCENT, "Reads allowed"));
      }
      line.child(item);
    }
    return line;
  }

  private static El sessionActions(State s, Agents.AgentSession session, Theme t, boolean modal) {
    var list = col().wFull().gap(t.space().xs());
    list.child(label(Label.Variant.SMALL, "Actions (" + session.actions.size() + ")"));
    // Show newest actions first so recent queries and results are visible immediately.
    for (int i = session.actions.size() - 1; i >= 0; i--) {
      var action = session.actions.get(i);
      boolean opened = session.openedAction != null && session.openedAction == action.number;
      list.child(actionRow(s, session, action, opened, t, modal));
      if (opened && action.rowsData != null) {
        list.child(actionGrid(s, session, action, t));
      }
    }
    return list;
  }

  private static El actionRow(
      State s,
      Agents.AgentSession session,
      Agents.Action action,
      boolean opened,
      Theme t,
      boolean modal) {
    String time = TIME.text(LocalTime.ofInstant(action.at, s.zone));
    String brief = ConsoleTab.brief(action.statement);
    String rowsText = null;
    if (action.rowCount >= 0) {
      String cut = action.truncated ? " (truncated)" : "";
      rowsText = ConsoleTab.rows(action.rowCount) + cut + " ·";
    }
    String took = Format.DURATION.text(action.duration);
    El toggle = null;
    if (action.rowsData != null) {
      Integer shown = opened ? null : action.number;
      Runnable flip = modal ? null : () -> session.openedAction = shown;
      toggle = button(SECONDARY, opened ? "Hide rows" : "View rows", flip)
          .key("action-rows-" + session.number + "-" + action.number);
    }

    return row()
        .wFull()
        .gap(t.space().s())
        .align(Style.Align.CENTER)
        .key("agent-action-" + session.number + "-" + action.number)
        .child(label(Label.Variant.SMALL, time).font(t.type().mono().font().get()))
        .child(Badge.badge(Badge.Kind.NEUTRAL, action.tool))
        .child(label(Label.Variant.SMALL, brief)
            .font(t.type().mono().font().get())
            .grow(1)
            .ellipsis())
        .child(rowsText == null ? null : label(Label.Variant.SMALL, rowsText))
        .child(label(Label.Variant.SMALL, took))
        .child(Badge.badge(outcomeBadgeKind(action.outcome), action.outcome))
        .child(toggle);
  }

  private static El actionGrid(
      State s, Agents.AgentSession session, Agents.Action action, Theme t) {
    var data = action.rowsData;
    String title = "Rows sent to agent · "
        + ConsoleTab.rows(data.rows.size())
        + (action.truncated ? " (truncated)" : "");
    El bar = row()
        .wFull()
        .align(Style.Align.CENTER)
        .child(label(Label.Variant.SMALL, title).ellipsis())
        .child(Card.spacer())
        .child(Button.icon(GHOST, Symbol.DISMISS, "Close rows", () -> session.openedAction = null)
            .key("close-action-rows-" + session.number + "-" + action.number));

    El body;
    if (data.fields.isEmpty()) {
      body = col()
          .wFull()
          .padding(t.space().m())
          .child(label(Label.Variant.MUTED, "No columns returned."));
    } else {
      var columns = new ArrayList<DataGrid.Column>(data.fields.size());
      for (int c = 0; c < data.fields.size(); c++) {
        int colIdx = c;
        columns.add(Cells.column(
            data.fields.get(c), data.widths, c, row -> data.rows.get(row).get(colIdx), s.zone));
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
          .key("agent-action-grid-" + session.number + "-" + action.number)
          .label("Rows of action " + action.number)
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
        .key("agent-action-rows-panel-" + session.number + "-" + action.number);
  }

  private static Badge.Kind outcomeBadgeKind(String outcome) {
    return switch (outcome) {
      case "OK" -> Badge.Kind.SUCCESS;
      case "Truncated", "Rejected", "Cancelled", "Expired", "Timed out" -> Badge.Kind.WARNING;
      default -> Badge.Kind.DANGER;
    };
  }

  private static String outcomeSummary(Agents.Action action) {
    if (action.rowCount >= 0) {
      return action.outcome + ", " + ConsoleTab.rows(action.rowCount);
    }
    return action.outcome;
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
    var parts = new ArrayList<String>(2);
    if (waiting > 0) {
      parts.add(waiting + " waiting approval");
    }
    if (sessions > 0) {
      parts.add(sessions == 1 ? "1 session" : sessions + " sessions");
    }
    return parts.isEmpty() ? "No sessions" : String.join(" · ", parts);
  }
}
