package dev.hoori.db.app;

import static com.rethinkj.ui.El.col;
import static com.rethinkj.ui.El.el;
import static com.rethinkj.ui.El.row;
import static com.rethinkj.ui.kit.Button.Variant.GHOST;
import static com.rethinkj.ui.kit.Icon.icon;
import static com.rethinkj.ui.kit.Label.label;

import com.rethinkj.ui.App;
import com.rethinkj.ui.Colors;
import com.rethinkj.ui.El;
import com.rethinkj.ui.Style;
import com.rethinkj.ui.kit.Button;
import com.rethinkj.ui.kit.Card;
import com.rethinkj.ui.kit.DataGrid;
import com.rethinkj.ui.kit.Divider;
import com.rethinkj.ui.kit.Format;
import com.rethinkj.ui.kit.GridTable;
import com.rethinkj.ui.kit.Icon;
import com.rethinkj.ui.kit.Label;
import com.rethinkj.ui.kit.Symbol;
import com.rethinkj.ui.kit.Theme;
import com.rethinkj.ui.kit.Tooltip;
import dev.hoori.db.core.monitor.ServerSession;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.function.UnaryOperator;

/** The monitor's session list and the details of the one session its actions would affect. */
final class MonitorSessions {
  private static final String STATEMENT = "Statement";
  private static final String DATABASE = "Database";
  private static final String CLIENT = "Client";
  private static final String USER = "User";
  private static final String TIME = "Time";
  private static final String STATE = "State";
  private static final String WAIT = "Waiting for";
  private static final List<String> HEADERS =
      List.of("ID", USER, STATE, TIME, STATEMENT, WAIT, DATABASE, CLIENT);

  // The server's state remains the value for sorting, filtering and copying.
  enum Group {
    ALL("All"),
    ACTIVE("Active"),
    WAITING("Waiting"),
    IDLE("Idle"),
    OTHER("Other");

    final String title;

    Group(String title) {
      this.title = title;
    }

    static Group of(ServerSession session) {
      if (!session.waiting().isBlank()) {
        return WAITING;
      }
      var state = session.state();
      if (state.startsWith("idle") || state.equals("Sleep")) {
        return IDLE;
      }
      if (state.equals("active")
          || state.startsWith("fastpath")
          || !session.operation().isEmpty()) {
        return ACTIVE;
      }
      return OTHER;
    }

    El dot(Theme t) {
      int color = switch (this) {
        case WAITING -> t.status().warning();
        case ACTIVE -> t.accent().edge();
        default -> t.text().muted();
      };
      return el().size(7, 7).shrink(0).radius(4).fill(color);
    }
  }

  final MonitorPage<ServerSession> page = new MonitorPage<>(
      MonitorPage.Kind.SESSIONS, DataGrid.Mode.ROWS, this::columns, MonitorGrids::key);
  private final MonitorTab tab;
  private final DataGrid.Layout layout = new DataGrid.Layout(HEADERS);
  private Group group = Group.ALL;
  private float room;

  MonitorSessions(MonitorTab tab) {
    this.tab = tab;
    for (int i = 4; i < HEADERS.size(); i++) {
      layout.hide(i);
    }
  }

  void clearFilters() {
    group = Group.ALL;
    page.group(null);
    page.filterBy(List.of());
  }

  private void show(Group choice) {
    group = choice;
    tab.filterSessions(choice);
  }

  static El line() {
    return row().align(Style.Align.CENTER).gap(8);
  }

  private static El grow(El e) {
    return e.grow(1).basis(0).minSize(0, 0);
  }

  private static El glyph(Symbol symbol) {
    return icon(symbol, Icon.Variant.MUTED, 16);
  }

  El filters(float width, El count, El[] status) {
    var theme = Theme.CURRENT.get();
    var rows = page.matching(theme);
    var counts = new EnumMap<Group, Integer>(Group.class);
    counts.put(Group.ALL, rows.size());
    for (var session : rows) {
      counts.merge(Group.of(session), 1, Integer::sum);
    }
    var choices = line().gap(4).wrap();
    for (var choice : Group.values()) {
      if (choice == Group.OTHER && group != choice && !counts.containsKey(choice)) {
        continue;
      }
      var text = choice.title + "  " + counts.getOrDefault(choice, 0);
      var mark = choice == Group.ALL ? null : choice.dot(theme);
      var button = Button.button(
              GHOST, text, () -> show(choice), Button.options().mark(mark))
          .key("group-" + choice.name().toLowerCase(Locale.ROOT))
          .checked(group == choice);
      if (group == choice) {
        button.fill(StatementList.tint(theme));
      }
      choices.child(button);
    }
    var end = line().minSize(0, 0).child(count).child(glyph(Symbol.CLOCK)).children(status);
    if (width < 770 || (width < 910 && counts.containsKey(Group.OTHER))) {
      return col().shrink(0).gap(4).padding(6, 12).children(choices, end);
    }
    return line().padding(0, 14).h(50).shrink(0).children(choices, Card.spacer(), end);
  }

  private List<DataGrid.Column> columns(GridTable<ServerSession> table, GridColumns w, Theme t) {
    w.size(HEADERS.size());
    float id = w.width(0, 3, t);
    float state = w.width(2, 5.5f, t);
    float time = w.width(3, 4, t);
    float left = room - id - state - time - t.scrollbars().strip() - 1;
    float user = Math.max(3, left / t.size().control());
    return List.of(
        table
            .column("ID", id, Format.LONG.optional(), x -> MonitorGrids.number(x.id()))
            .cell(row -> table.row(row).id())
            .cellIcon(row -> table.row(row).own()
                ? DataGrid.CellIcon.before(Symbol.PERSON, Icon.Variant.ACCENT)
                    .tooltip("The monitor's own session")
                : null),
        table
            .column(USER, w.width(1, user, t), Format.TEXT, ServerSession::user)
            .view(i -> userCell(table.row(i)))
            .cellTooltip(i -> table.row(i).client()),
        table
            .column(STATE, state, Format.TEXT, ServerSession::state)
            .view(i -> stateCell(table.row(i), t))
            .cellTooltip(i -> table.row(i).state()),
        table.column(TIME, time, Format.DURATION.optional(), ServerSession::elapsed),
        table.column(STATEMENT, w.width(4, 16, t), Format.TEXT, ServerSession::statement),
        table.column(WAIT, w.width(5, 6, t), Format.TEXT, ServerSession::waiting),
        table.column(DATABASE, w.width(6, 5, t), Format.TEXT, ServerSession::database),
        table.column(CLIENT, w.width(7, 8, t), Format.TEXT, ServerSession::client));
  }

  private static El userCell(ServerSession v) {
    String client = v.client();
    int address = client.lastIndexOf(" (");
    return col()
        .gap(3)
        .minSize(0, 0)
        .children(
            label(Label.Variant.STRONG, v.user()).fontSize(13.5f).ellipsis(),
            label(Label.Variant.MUTED, address > 0 ? client.substring(0, address) : client)
                .fontSize(12)
                .ellipsis());
  }

  private static El stateCell(ServerSession v, Theme t) {
    var kind = Group.of(v);
    var value = switch (v.state()) {
      case "active", "idle" -> kind.title;
      case "" -> "—";
      default -> v.state();
    };
    var text = label(kind == Group.WAITING ? kind.title : value)
        .fontSize(12.5f)
        .minSize(0, 0)
        .ellipsis();
    if (kind == Group.WAITING) {
      text.color(t.status().warning());
    } else if (kind == Group.IDLE) {
      text.color(t.text().muted());
    }
    return line().gap(7).minSize(0, 0).children(kind.dot(t), text);
  }

  El view(App<State> app, float width, UnaryOperator<DataGrid.Options> customize) {
    boolean split = width >= 792;
    float side = Math.clamp(width * .425f, 355, 490);
    room = split ? width - side - 1 : width;
    El grid = Theme.CURRENT.with(
        GridColumns.spaced(split ? 33f : 20f),
        () -> MonitorGrids.grid(
            page,
            app,
            options -> customize.apply(
                options.columns(layout).columnLines(false).missingRow(DataGrid.MissingRow.CLEAR))));
    var detail = inspector(app, split).key("inspector");
    if (split) {
      return grow(row())
          .key("sessions-view")
          .children(grow(grid), Divider.vertical(), detail.w(side).shrink(0));
    }
    return grow(col()).key("sessions-view").children(grow(grid), Divider.divider(), grow(detail));
  }

  private El inspector(App<State> app, boolean split) {
    var t = Theme.CURRENT.get();
    var session = tab.inspected();
    var body = grow(col())
        .scroll()
        .scrollbars(t.scrollbars())
        .padding(split ? 20 : 10, split ? 20 : 14)
        .gap(split ? 15 : 8);
    if (session == null) {
      body.center()
          .children(
              icon(Symbol.SERVER, Icon.Variant.MUTED, 26),
              label(
                      Label.Variant.MUTED,
                      page.shown(t).isEmpty()
                          ? "No matching sessions"
                          : "Select one session to see its details")
                  .wrapText());
    } else {
      body.reveal(MonitorGrids.key(session), 0, 0, 1, 1);
      var title = "Session " + session.id();
      var heading = line()
          .children(
              Tooltip.whenShortened(
                  label(Label.Variant.STRONG, title)
                      .fontSize(split ? 18 : 15)
                      .minSize(0, 0)
                      .ellipsis(),
                  title),
              Card.spacer(),
              stateCell(session, t));
      var facts = details(session);
      if (split) {
        body.children(heading.h(30), facts);
      } else {
        body.child(heading);
      }
      body.children(waitReason(session, t), statementBox(app, session, t));
      if (!split) {
        body.child(facts);
      }
    }
    return col()
        .minSize(0, 0)
        .fill(t.surface().raised())
        .children(body, Divider.divider(), tab.sessionActions());
  }

  private static El details(ServerSession session) {
    return col()
        .gap(13)
        .children(
            property(Symbol.PERSON, USER, session.user()),
            property(Symbol.DATABASE, DATABASE, session.database()),
            property(Symbol.DESKTOP, CLIENT, session.client()),
            property(Symbol.TIMER, TIME, Format.DURATION.text(session.elapsed())));
  }

  private static El waitReason(ServerSession session, Theme t) {
    String reason = session.waiting();
    if (reason.isBlank()) {
      return null;
    }
    var symbol =
        reason.toLowerCase(Locale.ROOT).contains("lock") ? Symbol.LOCK_CLOSED : Symbol.TIMER;
    int warning = t.status().warning();
    return line()
        .padding(10, 12)
        .radius(7)
        .fill(Colors.mix(t.surface().raised(), warning, .09))
        .children(
            icon(symbol, Icon.Variant.WARNING, 16),
            grow(label(reason)).fontSize(13).color(warning).wrapText());
  }

  private static El property(Symbol symbol, String title, String value) {
    return line()
        .children(
            glyph(symbol),
            label(Label.Variant.MUTED, title).fontSize(13).w(74),
            grow(label(value.isBlank() ? "—" : value)).fontSize(13).wrapText());
  }

  private El statementBox(App<State> app, ServerSession v, Theme t) {
    String sql = v.statement();
    var header = line()
        .h(32)
        .children(
            glyph(Symbol.CODE), label(Label.Variant.STRONG, STATEMENT).fontSize(13), Card.spacer());
    var box = col()
        .minSize(0, 112)
        .grow(1)
        .fill(t.surface().panel())
        .border(1, t.border().subtle())
        .radius(8)
        .padding(15);
    if (sql.isEmpty()) {
      box.center().child(label(Label.Variant.MUTED, "No statement reported").fontSize(13));
    } else {
      header.child(Button.icon(
              GHOST, Symbol.COPY, "Copy statement", () -> app.clipboard().write(sql))
          .key("copy-statement"));
      var text =
          label(Label.Variant.MONO, sql).fontSize(13.5f).lineHeight(1.48f).wrapText();
      var profile = app.state().profile(tab.id);
      if (profile != null) {
        var syntax = Syntax.of(profile.provider());
        text.highlight(syntax, syntax);
      }
      box.child(text);
    }
    return col().gap(5).grow(1).children(header, box);
  }
}
