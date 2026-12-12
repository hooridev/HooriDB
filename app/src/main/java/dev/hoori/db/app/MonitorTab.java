package dev.hoori.db.app;

import static com.rethinkj.ui.El.col;
import static com.rethinkj.ui.El.row;
import static com.rethinkj.ui.kit.Button.Variant.PRIMARY;
import static com.rethinkj.ui.kit.Button.Variant.SECONDARY;
import static com.rethinkj.ui.kit.Button.button;

import com.rethinkj.ui.App;
import com.rethinkj.ui.El;
import com.rethinkj.ui.Style;
import com.rethinkj.ui.kit.Badge;
import com.rethinkj.ui.kit.Button;
import com.rethinkj.ui.kit.Callout;
import com.rethinkj.ui.kit.Card;
import com.rethinkj.ui.kit.DataGrid;
import com.rethinkj.ui.kit.Dialog;
import com.rethinkj.ui.kit.Divider;
import com.rethinkj.ui.kit.EmptyState;
import com.rethinkj.ui.kit.Format;
import com.rethinkj.ui.kit.Icon;
import com.rethinkj.ui.kit.Label;
import com.rethinkj.ui.kit.Menu;
import com.rethinkj.ui.kit.Segmented;
import com.rethinkj.ui.kit.Select;
import com.rethinkj.ui.kit.Symbol;
import com.rethinkj.ui.kit.Theme;
import com.rethinkj.ui.kit.Tooltip;
import dev.hoori.db.app.MonitorPage.Kind;
import dev.hoori.db.app.MonitorPage.Problem;
import dev.hoori.db.core.connect.ConnectionException;
import dev.hoori.db.core.monitor.Block;
import dev.hoori.db.core.monitor.Counter;
import dev.hoori.db.core.monitor.Credentials;
import dev.hoori.db.core.monitor.ServerSession;
import dev.hoori.db.core.monitor.ServerVariable;
import dev.hoori.db.core.query.QueryException;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * What a server does now, in a tab of its connection: the sessions of its clients, its variables,
 * its status counters and who blocks whom. They are read on a session and lane of the monitor's
 * own, never the tree's or a console's, so that a read never waits behind theirs; it opens once the
 * tree's connection is connected, and closing the tab ends it. The view shown is read again at the
 * interval chosen while the tab is shown, not while it is hidden or paused or a question is open,
 * and a tab shown again reads at once; the variables, which seldom change, only when shown first
 * and by Refresh, the locks only where the server tells them, and a view the server refused only
 * by hand. A read at the interval is quiet: it shows that it is busy only once it takes long. Only
 * the app's thread uses it.
 */
final class MonitorTab implements Tab {

  private static final String REFRESH_LABEL = "Refresh";

  /** How long, in seconds, a read at the interval runs before it shows that it is busy. */
  private static final double SLOW = 0.5;

  private static final Format<LocalTime> TIME = Format.time(0);

  /** What can be done to a session, after a question. */
  enum Action {
    CANCEL("Cancel statement", "Cancel the statement?", "Cancel"),
    END("End session", "End the session?", "End");

    final String title;
    final String question;
    final String requested; // as the status line says it was asked for

    Action(String title, String question, String requested) {
      this.title = title;
      this.question = question;
      this.requested = requested;
    }
  }

  /** The question before an action on a session, as it was when asked. */
  record Asked(Action action, ServerSession session) {
    String response(boolean found) {
      if (found) {
        return action.requested + " requested for session " + session.id();
      }
      return SESSION
          + session.id()
          + (action == Action.CANCEL
              ? " had ended or runs something else now"
              : " had ended already");
    }

    Problem refusal(Exception error, String detail) {
      if (error instanceof QueryException q
          && q.failure() == QueryException.Failure.ACCESS_DENIED) {
        detail = "The server does not let this user do that to session " + session.id() + "."
            + (detail.isEmpty() ? "" : "\n" + detail);
      }
      return new Problem(action == Action.CANCEL ? "Not cancelled" : "Not ended", detail);
    }
  }

  final UUID id;
  final Refresh refresh;
  private final MonitorSessions inspector = new MonitorSessions(this);
  final MonitorPage<ServerSession> sessions = inspector.page;
  private float width;
  final MonitorPage<ServerVariable> variables = new MonitorPage<>(
      Kind.VARIABLES, DataGrid.Mode.CELLS, MonitorGrids::variableColumns, ServerVariable::name);
  final MonitorPage<Counter> status = new MonitorPage<>(
      Kind.STATUS, DataGrid.Mode.CELLS, MonitorGrids::counterColumns, Counter::name);
  final MonitorPage<Block> locks = new MonitorPage<>(
      Kind.LOCKS, DataGrid.Mode.ROWS, MonitorGrids::lockColumns, MonitorGrids::key);
  private final List<MonitorPage<?>> pages = List.of(sessions, variables, status, locks);
  private MonitorPage<?> page = sessions;
  Lane.Asked reading; // the read under way, or null
  private boolean loud; // whether the read under way shows that it is busy
  private int reads; // counts the reads, so that the timer of one before does nothing
  Problem disconnected; // why the monitor's own connection is gone, or null
  String said; // what the tab says for a while in its status line; or null
  final Menu.State intervals = new Menu.State();
  final Menu.State menu = new Menu.State(); // the sessions' context menu
  final Menu.State lockMenu = new Menu.State(); // the locks' context menu
  Asked asked; // the question before an action, or null
  Lane.Asked acting; // the action under way, or null
  Action doing; // the action under way or waiting for the read under way, or null
  private Asked answered; // an answer that waits for the read under way, checked against it
  Problem refused; // why the last action failed, until the next or a dismiss; or null
  private String selected; // the id of the session selected, which a read keeps selected
  private String selectedStart; // and its start, null where not known yet, as from the locks
  private boolean went; // the selection came from the locks, so a read that misses it says so
  private int says;
  private Lane lane; // the monitor's own session, or null while it has none
  private char[] password; // a copy, for masking it where a statement holds it; wiped as it ends
  private boolean due; // a tick or a connect came while the tab was hidden: it reads once shown
  private boolean closed;

  private final State state; // for close and decline, which are called without one

  MonitorTab(State state, UUID id) {
    this.state = state;
    this.id = id;
    this.refresh = new Refresh(Refresh.Interval.of(state.settings.monitorInterval()));
  }

  /**
   * Opens the monitor's session where it has none and reads the view; nothing while the tree's
   * connection is not connected, which {@link #connected} follows. What was read on a session
   * before, which may be another server's, goes.
   */
  void open(State s) {
    open(s, true);
  }

  /** As {@link #open(State)}, quiet where the user did not ask, as when the tab is shown again. */
  private void open(State s, boolean byHand) {
    if (closed) {
      return;
    }
    if (lane == null) {
      var session = s.catalog.session(s, id, "");
      if (session == null) {
        return; // the view says that it is not connected
      }
      lane = session.lane();
      password = session.password();
      pages.forEach(MonitorPage::reset);
      selected = null;
      selectedStart = null;
      disconnected = null;
      refused = null;
    }
    read(s, byHand);
  }

  /**
   * The tree's connection connected: the monitor opens its session and reads, where the tab is
   * shown, else once it is.
   */
  void connected(State s) {
    if (shown(s)) {
      open(s);
    } else if (!closed) {
      due = true;
    }
  }

  /** Reads the view shown now, as the user asked, unless a read is under way. */
  void read(State s) {
    read(s, true);
  }

  /**
   * Reads the view shown now, unless a read is under way; the next comes at the interval, where
   * the view repeats. One the user did not ask for, of a view read before or whose first read
   * failed, is quiet until it takes {@link #SLOW}; asked for by hand while one runs, that one shows.
   */
  private void read(State s, boolean byHand) {
    if (closed || lane == null) {
      return;
    }
    if (reading != null) {
      loud |= byHand;
      return;
    }
    due = false;
    refresh.stop();
    loud = byHand || !page.loaded() && page.problem() == null;
    int at = ++reads;
    if (!loud) {
      s.app.after(SLOW, () -> loud |= reads == at && reading != null);
    }
    reading = switch (page.kind) {
      case SESSIONS -> request(s, link -> link.monitor().sessions(), list -> show(s, list));
      case VARIABLES -> request(s, link -> link.monitor().variables(), variables::received);
      case STATUS -> request(s, link -> link.monitor().status(), status::received);
      case LOCKS -> request(s, link -> link.monitor().locks(), locks::receivedIfSupported);
    };
  }

  private <T> Lane.Asked request(State s, Lane.Call<T, ?> call, Consumer<T> receive) {
    var live = s.catalog.live(id);
    var of = page;
    return lane.ask(
        s.app,
        "read the " + of.kind.what,
        Lane.Priority.VIEW,
        call,
        result -> {
          reading = null;
          receive.accept(result);
          next(s);
        },
        error -> {
          reading = null;
          unanswered(s, "the sessions could not be read");
          if (error instanceof InterruptedException) {
            return; // its session ended under it
          }
          failed(s, error, live, of);
        });
  }

  // An answer that waited for the read is not sent where the read did not come, for the reason.
  private void unanswered(State s, String why) {
    if (answered != null) {
      say(s, answered.action().requested + " not sent: " + why);
      answered = null;
      doing = null;
    }
  }

  // Gives up the read under way, and an answer that waited for it, for the reason.
  private void abandon(State s, String why) {
    if (reading != null) {
      reading.cancel();
      reading = null;
    }
    unanswered(s, why);
  }

  /** Why the view cannot be read now: the monitor's connection gone, or its last read failed. */
  Problem problem() {
    return disconnected != null ? disconnected : page.problem();
  }

  /**
   * The sessions as read, the connection's password masked in them; the selection stays, and a
   * question about a session that is gone closes.
   */
  private void show(State s, List<ServerSession> read) {
    var shown = new ArrayList<ServerSession>(read.size());
    for (var session : read) {
      shown.add(session.withStatement(Credentials.without(session.statement(), password)));
    }
    var before = sessions.shown(s.theme);
    var several = sessions.selectedRows(before);
    sessions.received(shown);
    keepSelection(s, several);
    went = false;
    if (asked != null) {
      var why = changed(asked);
      if (why != null) {
        say(s, why);
        asked = null;
      }
    }
    if (answered != null) {
      var what = answered;
      answered = null;
      var why = changed(what);
      if (why == null) {
        send(s, what);
      } else {
        doing = null;
        say(s, why);
      }
    }
  }

  /**
   * What makes the action asked about no longer the one the question named, as the sessions read
   * last show it: the session gone, or for a cancel another statement or none; null where none.
   * Statements are told apart by their digest too, as two may read alike once masked.
   */
  private String changed(Asked asked) {
    var was = asked.session();
    var now = findSession(was.id());
    if (now == null || !now.started().equals(was.started())) {
      return SESSION + was.id() + " has ended";
    }
    if (asked.action() != Action.CANCEL) {
      return null;
    }
    if (!now.cancellable()) {
      return SESSION + was.id() + " runs nothing now";
    }
    if (!now.runsAsRead(was)
        || !now.statement().equals(was.statement())
        || !now.digest().equals(was.digest())) {
      return SESSION + was.id() + " runs something else now";
    }
    return null;
  }

  /**
   * Keeps the selection on the sessions it held, as the grid shows them now. Several, none of which
   * is acted on, are let go where any of them is gone; one is let go where it is gone or a filter
   * hides it now, as the grid would move the selection to another, on which Cancel and End would
   * act. One gone to from the locks is selected, the filters that would hide it let go.
   */
  private void keepSelection(State s, List<ServerSession> was) {
    var now = sessions.shown(s.theme).stream().map(MonitorGrids::key).collect(Collectors.toSet());
    if (was.size() > 1 && !was.stream().map(MonitorGrids::key).allMatch(now::contains)) {
      sessions.selection.clear();
    }
    // The same session, by its id and its start, as a server may give the id to another.
    var current = findSession(selected);
    if (current != null
        && (selectedStart == null || current.started().equals(selectedStart))
        && (went || now.contains(MonitorGrids.key(current)))) {
      selectedStart = current.started();
      if (went || sessions.selection.isEmpty()) {
        select(s, current);
      }
    } else if (selected != null) {
      if (went) {
        say(s, SESSION + selected + " has ended or is not among the sessions this user can see");
      }
      selected = null;
      selectedStart = null;
      sessions.selection.clear();
    }
  }

  void filterSessions(MonitorSessions.Group group) {
    var before = sessions.selectedRows(sessions.shown(state.theme));
    sessions.group(
        group == MonitorSessions.Group.ALL ? null : v -> MonitorSessions.Group.of(v) == group);
    keepSelection(state, before);
  }

  /** Selects the session, as read last, where the grid shows it; filters that hide it go. */
  private void select(State s, ServerSession session) {
    int row = sessions.shown(s.theme).indexOf(session);
    if (row < 0) {
      inspector.clearFilters();
      row = sessions.shown(s.theme).indexOf(session);
    }
    sessions.selection.select(row, Math.max(0, sessions.selection.column()));
  }

  private ServerSession findSession(String sessionId) {
    if (sessionId == null) {
      return null;
    }
    for (var session : sessions.rows()) {
      if (session.id().equals(sessionId)) {
        return session;
      }
    }
    return null;
  }

  private void failed(State s, Exception error, Live live, MonitorPage<?> of) {
    var detail = CatalogTree.words(live, detail(error));
    if (Lane.disconnected(error)) {
      closeSession(s);
      disconnected = new Problem(
          "Disconnected",
          "The monitor's connection was lost or could not be opened."
              + (detail.isEmpty() ? "" : "\n" + detail),
          true);
      return;
    }
    of.failed(error, detail);
    next(s);
  }

  /**
   * The next read at the interval, where the view repeats, the server did not refuse it, and no
   * question is open.
   */
  private void next(State s) {
    if (page.repeats() && asked == null) {
      refresh.next(s.app, () -> tick(s));
    }
  }

  /**
   * Shows the view, read at once where it repeats or was not read yet; what was read for another
   * is given up. Without a session, the tab keeps saying why, with what the user can do.
   */
  private void show(State s, MonitorPage<?> next) {
    if (next == page) {
      return;
    }
    page = next;
    refresh.stop();
    abandon(s, "the view changed");
    if (lane == null) {
      return;
    }
    // A view the server refused is read again only by hand.
    if (next.readOnShow()) {
      read(s, false);
    }
  }

  /** Goes to the session in the sessions view, selected, as from the locks. */
  void goTo(State s, String session) {
    selected = session;
    went = true;
    var current = findSession(session);
    selectedStart = current == null ? null : current.started();
    if (current != null) {
      select(s, current);
    } else {
      sessions.selection.clear();
    }
    show(s, sessions);
  }

  private static String detail(Exception error) {
    return switch (error) {
      case QueryException e -> e.detail();
      case ConnectionException e -> e.detail();
      default -> State.messageOf(error);
    };
  }

  /** The interval passed: it reads now where the tab is shown, else once it is. */
  private void tick(State s) {
    if (closed) {
      return;
    }
    if (shown(s)) {
      read(s, false);
    } else {
      due = true;
    }
  }

  /** Whether the tab is the one its window shows. */
  boolean shown(State s) {
    var group = s.tabs.groupOf(this);
    return group != null && group.activeTab() == this;
  }

  /** Whether a tick or a connect came while the tab was hidden, so that it reads once shown. */
  boolean due() {
    return due;
  }

  /** Reads again at this interval, counted from now. */
  void every(State s, Refresh.Interval interval) {
    refresh.interval = interval;
    if (!refresh.paused() && reading == null && lane != null) {
      next(s);
    }
  }

  /** Pauses the reading at the interval, or reads at once and goes on with it. */
  void pause(State s, boolean pause) {
    refresh.pause(pause);
    if (!pause) {
      read(s, false);
    }
  }

  /**
   * The session an action acts on: the one the selection holds, by its id and start, also before
   * the grid moved the selection to where a read put it, in a list read on the monitor's session
   * now; null for none.
   */
  ServerSession chosen() {
    return lane == null ? null : inspected();
  }

  // What was read can still be inspected after disconnecting, with both actions disabled.
  ServerSession inspected() {
    return sessions.loaded() && sessions.selection.rowCount() == 1 ? findSession(selected) : null;
  }

  /**
   * Asks before the action on the session, and reads nothing at the interval meanwhile; nothing
   * where it cannot be done to it.
   */
  void ask(Action action, ServerSession session) {
    if (session != null && can(action, session) && lane != null && doing == null) {
      asked = new Asked(action, session);
      refresh.stop();
    }
  }

  private static boolean can(Action action, ServerSession session) {
    return switch (action) {
      case CANCEL -> session.cancellable();
      case END -> session.ends();
    };
  }

  /** The question was declined: nothing is done, and the reading at the interval goes on. */
  void decline() {
    asked = null;
    if (reading == null && lane != null) {
      next(state);
    }
  }

  /**
   * The question was answered: the sessions are read, or the read under way is waited for, and
   * the action runs on the monitor's session only where they show the session as the question
   * named it; the status line says what came of it, and the list is read again.
   */
  void proceed(State s) {
    var what = asked;
    asked = null;
    if (what == null || lane == null || doing != null) {
      decline();
      return;
    }
    if (page != sessions) {
      decline();
      return;
    }
    refused = null;
    // Sent only once a read of the sessions after the answer shows the session as asked about:
    // the one under way, or one started for it.
    doing = what.action();
    answered = what;
    read(s, false);
  }

  private void send(State s, Asked what) {
    var live = s.catalog.live(id);
    var session = what.session();
    acting = lane.ask(
        s.app,
        what.action().title.toLowerCase(Locale.ROOT),
        Lane.Priority.VIEW,
        link -> switch (what.action()) {
          case CANCEL -> link.monitor().cancel(session);
          case END -> link.monitor().end(session);
        },
        found -> {
          acting = null;
          doing = null;
          // The servers answer once they have passed the request on, before the work stops.
          say(s, what.response(found));
          read(s, false);
        },
        error -> {
          acting = null;
          doing = null;
          if (error instanceof InterruptedException) {
            return;
          }
          if (Lane.disconnected(error)) {
            failed(s, error, live, page);
            return;
          }
          var detail = CatalogTree.words(live, detail(error));
          refused = what.refusal(error, detail);
          read(s, false);
        });
  }

  /** Whether anything of the tab is read or done now that shows: not a quiet read. */
  boolean busy() {
    return reading != null && loud || doing != null;
  }

  /** Says something in the tab's status line for a while. */
  void say(State s, String text) {
    said = text;
    int told = ++says;
    s.app.after(State.MESSAGE_SECONDS, () -> {
      if (says == told) {
        said = null;
      }
    });
  }

  /**
   * Its session ends, as its connection was disconnected or changed: what runs is given up and the
   * connection closed, which Exit waits for. What was read stays, and Connect opens it anew.
   */
  void end(State s) {
    closeSession(s);
  }

  private void closeSession(State s) {
    refresh.stop();
    due = false;
    abandon(s, "the monitor's connection closed");
    pages.forEach(MonitorPage::clearProblem);
    if (acting != null) {
      acting.cancel();
      acting = null;
    }
    doing = null;
    answered = null;
    asked = null;
    if (lane != null) {
      s.close(lane, id, password, "the monitor's session");
      lane = null;
    }
    if (password != null) {
      Arrays.fill(password, '\0');
      password = null;
    }
  }

  /** Whether it has a session of its own. */
  boolean connected() {
    return lane != null;
  }

  @Override
  public String tabTitle(State s) {
    return withConnection(s, "Server monitor");
  }

  @Override
  public UUID connectionId() {
    return id;
  }

  @Override
  public void close() {
    closed = true;
    closeSession(state);
    pages.forEach(MonitorPage::reset);
  }

  // The view

  /** The tab's content: its toolbar, why it cannot read, the view, and its status line. */
  El view(State s, App<State> app) {
    Theme t = Theme.CURRENT.get();
    if (due && shown(s)) {
      open(s, false); // shown again after a tick or a connect it missed
    }
    El line = ConnectionColors.line(s.color(id));
    // Keep the grid mounted when a notice appears or goes away.
    El content = col()
        .grow(1)
        .minSize(0, 0)
        .key("monitor")
        .fill(t.surface().panel())
        .onResize((w, _) -> width = w)
        .children(toolbar(s, t), line == null ? Divider.divider() : line);
    El count = Label.label(Label.Variant.MUTED, page.count(t)).key("count").ellipsis();
    El[] statusLine = footer(s, t);
    if (page == sessions && page.loaded()) {
      content.child(inspector.filters(width, count, statusLine));
    }
    notices(s, t, content);
    if (page.loaded()) {
      content.child(shown(s, app));
    } else {
      El placeholder = reading != null && problem() == null
          ? Skeletons.grid("Reading the " + page.kind.what).key("reading")
          : col().grow(1).key("nothing");
      content.child(placeholder);
      if (page == sessions) {
        content.child(sessionActions());
      }
    }
    if (page != sessions || !page.loaded()) {
      content.child(Card.footer(count, statusLine).key("footer"));
    }
    return content;
  }

  private void notices(State s, Theme t, El content) {
    El note = note(s);
    if (note != null) {
      content.child(col().padding(t.space().m()).shrink(0).child(note).key("note"));
    }
    if (refused != null) {
      content.child(col()
          .padding(t.space().m())
          .shrink(0)
          .key("refused-note")
          .child(Callout.callout(
                  Callout.Kind.DANGER,
                  refused.title(),
                  Callout.options().text(refused.text()).onClose(() -> refused = null))
              .key("refused")));
    }
  }

  private El toolbar(State s, Theme t) {
    var profile = s.profile(id);
    var top = MonitorSessions.line()
        .padding(0, 16)
        .h(58)
        .shrink(0)
        .gap(12)
        .fill(t.surface().raised());
    if (profile != null) {
      String name = State.name(profile);
      top.children(
          Icon.icon(Logos.plain(profile.provider()), Icon.Variant.MUTED, 24),
          Tooltip.whenShortened(
              Label.label(Label.Variant.STRONG, name).fontSize(16).minSize(0, 0).ellipsis(), name));
    }
    var views = Segmented.segmented(pages, page, v -> v.kind.title, v -> show(s, v))
        .key("view")
        .label("Show")
        .shrink(0);
    boolean narrow = width < 765;
    if (!narrow) {
      top.child(views);
    }
    var schedule = new ArrayList<El>();
    addSchedule(s, t, schedule);
    top.child(Card.spacer()).children(schedule.toArray(El[]::new));
    top.child(button(
            SECONDARY,
            REFRESH_LABEL,
            lane != null ? () -> read(s) : null,
            Button.options()
                .icon(Symbol.ARROW_CLOCKWISE)
                .state(reading != null && loud ? Button.State.BUSY : Button.State.READY))
        .key("refresh"));
    if (!narrow) {
      return top;
    }
    return col()
        .shrink(0)
        .fill(t.surface().raised())
        .children(top.h(44), MonitorSessions.line().padding(0, 12).h(38).child(views));
  }

  /** The end of the status line: what it says and when the view was read. */
  private El[] footer(State s, Theme t) {
    var end = new ArrayList<El>();
    if (said != null) {
      end.add(Tooltip.whenShortened(
              Label.label(Label.Variant.MUTED, said).minSize(0, 0).ellipsis(), said)
          .key("said"));
    }
    if (refresh.paused()) {
      end.add(Badge.badge("Paused", Badge.options().kind(Badge.Kind.WARNING).icon(Symbol.PAUSE))
          .key("paused"));
    }
    var at = page.updated();
    var problem = problem();
    if (problem != null && !problem.lasting() && at != null && lane != null) {
      // A read that failed where the view shows what it read before: the grid stays in place.
      El failed = row()
          .gap(t.space().s())
          .align(Style.Align.CENTER)
          .child(Icon.icon(Symbol.WARNING, Icon.Variant.WARNING))
          .child(Label.label(problem.title()));
      var last = "Last read " + TIME.text(LocalTime.ofInstant(at, s.zone));
      end.add(
          Tooltip.tooltip(failed, problem.text().isEmpty() ? last : problem.text() + "\n" + last)
              .key("read-problem"));
      // Off while a read shows that it runs; a quiet one it makes show.
      end.add(button(SECONDARY, "Try again", reading != null && loud ? null : () -> open(s))
          .key("try-again"));
    } else {
      // As wide as the time at its widest, so that what stands beside it stays as it changes.
      end.add(Label.label(
              Label.Variant.MUTED,
              at == null ? "" : "Updated " + TIME.text(LocalTime.ofInstant(at, s.zone)))
          .minSize(5 * t.size().control(), 0)
          .key("read-status"));
    }
    return end.toArray(El[]::new);
  }

  private void addSchedule(State s, Theme t, List<El> end) {
    var off = lane == null ? "The monitor is not connected" : page.scheduleOff();
    El interval = Select.select(
            Refresh.INTERVALS,
            refresh.interval,
            i -> "Every " + i.title(),
            intervals,
            off == null ? i -> every(s, i) : null)
        .key("interval")
        .label("Refresh interval")
        .w(4 * t.size().control());
    boolean paused = refresh.paused();
    El pause = Button.toggleIcon(
            paused ? Symbol.PLAY : Symbol.PAUSE,
            paused ? "Resume" : "Pause",
            paused,
            off == null ? p -> pause(s, p) : null)
        .key("pause");
    end.add(off == null ? interval : Tooltip.tooltip(interval, off));
    end.add(off == null ? pause : Tooltip.tooltip(pause, off));
  }

  private void selectedSession() {
    var at = sessions.onlySelected(sessions.shown(state.theme));
    selected = at == null ? null : at.id();
    selectedStart = at == null ? null : at.started();
    went = false;
  }

  El sessionActions() {
    return MonitorSessions.line()
        .shrink(0)
        .padding(10, 12)
        .children(
            Card.spacer(),
            action(Action.CANCEL, Symbol.DISMISS_CIRCLE).key("cancel-statement"),
            action(Action.END, Symbol.PROHIBITED).key("end-session"));
  }

  /** The view as read. */
  private El shown(State s, App<State> app) {
    Theme t = Theme.CURRENT.get();
    return switch (page.kind) {
      case SESSIONS ->
        inspector.view(
            app,
            width,
            options -> options.onSelect(this::selectedSession).contextMenu(menu, menuItems(s)));
      case VARIABLES, STATUS -> MonitorGrids.grid(page, app);
      case LOCKS -> {
        if (locks.unsupported()) {
          yield EmptyState.emptyState(
                  Symbol.INFO,
                  "No lock information",
                  "The server does not tell who holds a lock.",
                  null)
              .key("no-locks");
        }
        if (locks.rows().isEmpty()) {
          yield EmptyState.emptyState(
                  Symbol.LOCK_OPEN,
                  "No session waits for a lock",
                  "A session that waits for a lock another holds shows here, beside the one"
                      + " that blocks it.",
                  null)
              .key("no-locks");
        }
        var shown = locks.shown(t);
        yield MonitorGrids.grid(
            locks,
            app,
            options -> options
                .onActivate(row -> goTo(s, shown.get(row).blocking()))
                .contextMenu(lockMenu, lockItems(s, shown)));
      }
    };
  }

  /** Why the tab cannot read, with what the user can do; null while it can. */
  private El note(State s) {
    if (!s.catalog.connected(id)) {
      boolean connecting = s.catalog.active(id);
      var lost = s.catalog.lost(id);
      String text = lost != null ? CatalogTree.why(lost) : "Its connection is closed.";
      if (page.loaded()) {
        text += " What shows was read before, and may have changed since.";
      }
      return Callout.callout(
          Callout.Kind.WARNING,
          connecting ? "Connecting…" : "Disconnected",
          text,
          connecting
              ? new El[0]
              : new El[] {button(SECONDARY, "Connect", () -> s.catalog.connect(s, id))});
    }
    var problem = problem();
    if (problem == null || !problem.lasting() && page.loaded() && lane != null) {
      return null; // a passing failure shows in the status line, where the view has rows
    }
    return Callout.callout(
        Callout.Kind.DANGER,
        problem.title(),
        problem.text(),
        button(SECONDARY, "Try again", reading != null && loud ? null : () -> open(s)));
  }

  /**
   * The button of an action on the session chosen: off, and saying why, where it cannot be done
   * to it. It is neutral, as only the question's button warns.
   */
  private El action(Action action, Symbol icon) {
    var session = chosen();
    boolean can = session != null && can(action, session) && doing == null;
    El button = button(
        SECONDARY,
        action.title,
        can ? () -> ask(action, session) : null,
        Button.options()
            .icon(icon)
            .state(doing == action ? Button.State.BUSY : Button.State.READY));
    var why = sessions.selection.rowCount() > 1 ? "Select one session" : why(action, session);
    return why == null ? button : Tooltip.tooltip(button, why);
  }

  /** Why the action cannot be done to the session, or null where it can or none is selected. */
  static String why(Action action, ServerSession session) {
    if (session == null) {
      return null;
    }
    if (session.own()) {
      return "The monitor's own session";
    }
    return switch (action) {
      case CANCEL -> session.cancellable() ? null : "It runs nothing that can be cancelled";
      case END ->
        session.ends()
            ? null
            : "The server does not end another client's connection; cancel what it runs instead";
    };
  }

  /** The question before an action on a session, naming it; null while none is asked. */
  @Override
  public Overlay overlay() {
    var what = asked;
    return what == null ? null : (s, _) -> question(s, what);
  }

  private El question(State s, Asked what) {
    Theme t = Theme.CURRENT.get();
    var session = what.session();
    var who = SESSION
        + session.id()
        + (session.user().isEmpty() ? "" : " of " + session.user())
        + (session.client().isEmpty() ? "" : ", from " + session.client());
    var text = switch (what.action()) {
      case CANCEL ->
        who + ", runs:\n" + brief(session.statement())
            + "\n\nThe server stops the statement; the session stays connected.";
      case END ->
        who + (session.state().isEmpty() ? "" : ", " + session.state())
            + lastStatement(session)
            + "\n\nThe server closes its connection and rolls back what it did not commit.";
    };
    return Dialog.dialog(
            what.action().question,
            col()
                .w(ConnectionDialog.width())
                .gap(t.space().m())
                .child(Label.label(text).wrapText()),
            List.of(
                button(SECONDARY, "Keep it", this::decline).key("question-keep"),
                button(
                        PRIMARY,
                        what.action().title,
                        () -> proceed(s),
                        Button.options().tone(Button.Tone.DANGER))
                    .key("question-go")),
            this::decline)
        .key("monitor-question");
  }

  private static String lastStatement(ServerSession session) {
    if (session.statement().isEmpty()) {
      return ".";
    }
    return (session.operation().isEmpty() ? ", ran last:\n" : ", runs:\n")
        + brief(session.statement());
  }

  /** At most {@link #PREVIEW_LIMIT} characters of the statement, as a question names it. */
  private static String brief(String statement) {
    return statement.length() <= PREVIEW_LIMIT
        ? statement
        : statement.substring(0, PREVIEW_LIMIT) + "…";
  }

  private static final int PREVIEW_LIMIT = 400;

  private static final String SESSION = "Session ";

  private Menu.Item refreshItem(State s) {
    return Menu.item(REFRESH_LABEL, lane == null ? null : () -> read(s))
        .icon(Symbol.ARROW_CLOCKWISE);
  }

  /** The sessions' context menu, of the one session chosen. */
  private List<Menu.Item> menuItems(State s) {
    var session = doing != null ? null : chosen();
    var items = new ArrayList<Menu.Item>();
    items.add(refreshItem(s));
    items.add(Menu.separator());
    items.add(Menu.item(
            Action.CANCEL.title + "…",
            session != null && session.cancellable() ? () -> ask(Action.CANCEL, session) : null)
        .icon(Symbol.DISMISS_CIRCLE)
        .danger());
    var profile = s.profile(id);
    if (profile != null && !profile.provider().keepsDocuments()) {
      items.add(Menu.item(
              Action.END.title + "…",
              session != null && session.ends() ? () -> ask(Action.END, session) : null)
          .icon(Symbol.PROHIBITED)
          .danger());
    }
    return items;
  }

  /** The locks' context menu, of the one wait selected. */
  private List<Menu.Item> lockItems(State s, List<Block> shown) {
    var block = locks.onlySelected(shown);
    return List.of(
        Menu.item("Go to blocking session", block == null ? null : () -> goTo(s, block.blocking()))
            .icon(Symbol.ARROW_RIGHT),
        Menu.separator(),
        refreshItem(s));
  }
}
