package dev.hoori.db.app;

import static com.rethinkj.ui.El.col;
import static com.rethinkj.ui.El.el;
import static com.rethinkj.ui.El.row;
import static com.rethinkj.ui.kit.Label.label;

import com.rethinkj.ui.El;
import com.rethinkj.ui.Image;
import com.rethinkj.ui.Key;
import com.rethinkj.ui.Len;
import com.rethinkj.ui.Style;
import com.rethinkj.ui.kit.AppShell;
import com.rethinkj.ui.kit.Card;
import com.rethinkj.ui.kit.Icon;
import com.rethinkj.ui.kit.Kbd;
import com.rethinkj.ui.kit.Label;
import com.rethinkj.ui.kit.Symbol;
import com.rethinkj.ui.kit.TabGroups;
import com.rethinkj.ui.kit.Theme;
import com.rethinkj.ui.kit.Tooltip;
import com.rethinkj.ui.svg.Svg;
import dev.hoori.db.core.connection.ConnectionProfile;

/** What the main window offers before a tab is open. */
final class Welcome {
  private Welcome() {}

  // A launchpad card is at least this wide, for its title beside its keys; two fit in its 540.
  private static final int WELCOME_CARD = 240;

  /**
   * The welcome launchpad while no tabs are open, with the window decoration behind HooriDB's
   * mark, quick actions and launchers for saved connections.
   */
  static El view(State s, TabGroups.Group<Tab> group, boolean free) {
    Theme t = Theme.CURRENT.get();
    var palette = s.palette(group);
    El hero = col()
        .wFull()
        .align(Style.Align.CENTER)
        .gap(t.space().s())
        .child(Ribbons.behindLogo(t, s.decoration()))
        .child(el().size(48, 48)
            .radius(t.radius().large() + 4)
            .fill(t.surface().band())
            .border(t.size().stroke(), t.border().subtle())
            .center()
            .child(el().size(36, 36).child(HooriDb.appIcon(36, Symbol.DATABASE))))
        .child(label(Label.Variant.TITLE, HooriDb.NAME).margin(t.space().s(), 0, 0, 0))
        .child(label(
                Label.Variant.MUTED,
                s.profiles.isEmpty()
                    ? "Connect a database to browse schemas, inspect data and run queries."
                    : "Open a table from the workspace, or jump straight into a workflow.")
            .wrapText()
            .textAlign(Style.Align.CENTER));

    hero.style().maxWidth = Len.px(800);

    // Two cards a line where they fit, else one a line, so a narrow pane cuts no label.
    El grid = col()
        .wFull()
        .gap(t.space().m())
        .child(row()
            .wFull()
            .wrap()
            .gap(t.space().m())
            .child(welcomeAction(
                t,
                Symbol.ADD,
                "Create a connection",
                "PostgreSQL, MySQL, MariaDB, SQLite, H2 or MongoDB",
                null,
                free && s.canChange() ? s::newConnection : null))
            .child(welcomeAction(
                t,
                Symbol.SEARCH,
                "Quick commands",
                "Search commands and actions",
                new Key("P", Key.CONTROL | Key.SHIFT, false),
                free ? palette::open : null)))
        .child(row()
            .wFull()
            .wrap()
            .gap(t.space().m())
            .child(welcomeAction(
                t,
                Symbol.TABLE,
                "Go to table",
                "Jump to any table, view or saved query",
                new Key("P", Key.CONTROL, false),
                free ? () -> palette.open(GoTo.PREFIX) : null))
            .child(welcomeAction(
                t,
                Symbol.SETTINGS,
                "Preferences",
                "Theme, accent, row density and editor",
                new Key(",", Key.CONTROL, false),
                free && !s.guard.exiting() ? () -> SettingsWindow.open(s) : null)));

    El inner = col().wFull().align(Style.Align.CENTER).gap(t.space().xl()).child(grid);
    inner.style().maxWidth = Len.px(540);

    if (!s.profiles.isEmpty()) {
      inner.child(quickConsole(s, group, free));
    }

    // Centered in the pane, at least as high as it, and scrolled where the pane is lower.
    El page =
        col().wFull().center().padding(t.space().xxl()).gap(t.space().xl()).children(hero, inner);
    page.style().minHeight = Len.percent(1);
    return col()
        .role("status")
        .label("No tabs open")
        .grow(1)
        .minSize(0, 0)
        .scroll()
        .child(page);
  }

  /** The shell's ribbons, spread across the welcome pane and crossing under the 48 px mark. */
  private static final class Ribbons {
    private static final Svg WAVE = lines(false);
    private static final Svg ORBIT = lines(true);

    static El behindLogo(Theme theme, AppShell.Decoration decoration) {
      if (decoration == AppShell.Decoration.PLAIN) {
        return null;
      }
      return El.vector(decoration == AppShell.Decoration.ORBIT ? ORBIT : WAVE)
          .key("welcome-ribbons")
          .absolute(0, -24)
          .wFull()
          .h(96)
          .fit(Image.Fit.FILL)
          .color(theme.accent().edge())
          .opacity(theme.caption().glow() * 0.75f)
          .inert();
    }

    private static Svg lines(boolean orbit) {
      var curves = new StringBuilder();
      for (int i = -6; i <= 6; i++) {
        curves
            .append("M0 ")
            .append(20 + 2 * i)
            .append(" C210 ")
            .append(156 + 5 * i)
            .append(" 590 ")
            .append(-60 + 5 * i)
            .append(" 800 ")
            .append(76 + 2 * i);
      }
      return Svg.parse("""
          <svg viewBox="0 0 800 96">
            <defs>
              <linearGradient id="fade" gradientUnits="userSpaceOnUse" x1="0" x2="800">
                <stop offset="0" stop-opacity="0"/>
                <stop offset=".25"/>
                <stop offset=".75"/>
                <stop offset="1" stop-opacity="0"/>
              </linearGradient>
            </defs>
            <g fill="none" stroke="url(#fade)">
              <path id="lines" d="%s"/>
              %s
            </g>
          </svg>
          """.formatted(
                  curves,
                  orbit
                      ? "<use href=\"#lines\" transform=\"translate(0 96) scale(1 -1)\" opacity=\".8\"/>"
                      : ""))
          .monochrome();
    }
  }

  /** Launchers of a console on each of the first saved connections. */
  private static El quickConsole(State s, TabGroups.Group<Tab> group, boolean free) {
    Theme t = Theme.CURRENT.get();
    El chips = row().wFull().wrap().justify(Style.Content.CENTER).gap(t.space().s());
    int limit = Math.min(4, s.profiles.size());
    for (int i = 0; i < limit; i++) {
      ConnectionProfile p = s.profiles.get(i);
      El chip = row()
          .h(t.size().control() + t.space().s())
          .padding(0, t.space().l())
          .gap(t.space().s())
          .align(Style.Align.CENTER)
          .radius(t.radius().medium())
          .fill(t.surface().band())
          .border(t.size().stroke(), t.border().subtle())
          .child(
              p.color() == null
                  ? null
                  : el().size(6, 6).radius(3).fill(ConnectionColors.edge(p.color())))
          .child(Icon.icon(Logos.plain(p.provider()), Icon.Variant.MUTED))
          .child(Tooltip.whenShortened(
              label(Label.Variant.STRONG, State.name(p)).ellipsis().minSize(0, 0), State.name(p)));
      El launcher = Card.pressable(
          chip,
          "Open console on " + State.name(p),
          false,
          free ? () -> s.openConsole(p.id(), group) : null);
      // A long name shortens rather than running past a narrow launchpad.
      launcher.style().maxWidth = Len.percent(1);
      chips.child(launcher);
    }
    return col()
        .wFull()
        .align(Style.Align.CENTER)
        .gap(t.space().s())
        .child(label(Label.Variant.SMALL, "Quick console"))
        .child(chips);
  }

  private static El welcomeAction(
      Theme t, Symbol symbol, String title, String description, Key shortcut, Runnable action) {
    El top = row()
        .wFull()
        .align(Style.Align.CENTER)
        .gap(t.space().s())
        .child(Icon.icon(symbol, Icon.Variant.MUTED))
        .child(label(Label.Variant.STRONG, title).grow(1))
        .child(shortcut == null ? null : Kbd.kbd(shortcut));
    El card = col()
        .grow(1)
        .basis(WELCOME_CARD)
        .padding(t.space().l())
        .gap(t.space().s())
        .radius(t.radius().medium())
        .fill(t.surface().band())
        .border(t.size().stroke(), t.border().subtle())
        .motion(t.motion().feedback(), false)
        .child(top)
        .child(label(Label.Variant.SMALL, description).wrapText());
    return Card.pressable(card, title, false, action);
  }
}
