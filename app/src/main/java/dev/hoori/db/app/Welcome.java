package dev.hoori.db.app;

import static com.rethinkj.ui.El.col;
import static com.rethinkj.ui.El.el;
import static com.rethinkj.ui.El.row;
import static com.rethinkj.ui.kit.Label.label;

import com.rethinkj.ui.Colors;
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
import dev.hoori.db.core.connection.Provider;

/** What the main window offers before a tab is open. */
final class Welcome {
  private static final String NEW_CONNECTION = "New connection";
  private final Theme theme = Theme.CURRENT.get();
  private final boolean light = Colors.lightness(theme.surface().panel()) > 50;
  private final State state;
  private final TabGroups.Group<Tab> group;
  private final boolean free;
  private final boolean narrow;
  private final boolean columns;

  private Welcome(State state, TabGroups.Group<Tab> group, boolean free) {
    this.state = state;
    this.group = group;
    this.free = free;
    narrow = state.narrowWelcome;
    columns = !narrow && !state.profiles.isEmpty();
  }

  static El view(State s, TabGroups.Group<Tab> group, boolean free) {
    Welcome welcome = new Welcome(s, group, free);
    El page = col().wFull().center().padding(welcome.narrow ? 15 : 24).child(welcome.content());
    page.style().minHeight = Len.percent(1);
    return col()
        .role("status")
        .label("No tabs open")
        .grow(1)
        .minSize(0, 0)
        .scroll()
        // The two columns need 273 and 303, their gap 40 and the sides 24 each.
        .onResize((width, _) -> s.narrowWelcome = width < 664)
        .child(page);
  }

  private El content() {
    El body = col().wFull();
    if (state.profiles.isEmpty()) {
      body.style().maxWidth = Len.px(394);
      return body.gap(26).children(header(false), firstConnection(), actions());
    }
    if (narrow) {
      body.style().maxWidth = Len.px(440);
      return body.gap(17).children(header(true), consoles(), actions());
    }
    body.style().maxWidth = Len.px(650);
    return body.gap(32)
        .children(
            header(false),
            row()
                .wFull()
                .gap(40)
                .children(actions().basis(273).grow(1), consoles().basis(303).grow(1)));
  }

  private El header(boolean withButton) {
    El title = row()
        .wFull()
        .align(Style.Align.CENTER)
        .gap(10)
        .child(el().size(39, 39).child(HooriDb.appIcon(39, Symbol.DATABASE)))
        .child(label(Label.Variant.TITLE, HooriDb.NAME)
            .fontSize(narrow ? 21 : 25)
            .grow(withButton ? 1 : 0));
    if (withButton) {
      return title.child(newConnection());
    }
    return title.child(el().grow(1)
        .minSize(0, 0)
        .h(36)
        .child(Ribbons.besideLogo(theme, state.decoration(), light)));
  }

  private El firstConnection() {
    El logos = row().gap(17).align(Style.Align.CENTER).wrap().justify(Style.Content.CENTER);
    for (Provider provider : Provider.values()) {
      logos.child(Icon.icon(Logos.plain(provider), Icon.Variant.MUTED, 23));
    }
    return col()
        .wFull()
        .gap(16)
        .align(Style.Align.CENTER)
        .padding(23, 16)
        .radius(12)
        .fill(theme.surface().band())
        .border(theme.size().stroke(), theme.border().subtle())
        .children(logos, newConnection());
  }

  private El section(String title, El content) {
    El heading = row()
        .wFull()
        .align(Style.Align.CENTER)
        .gap(12)
        .child(label(Label.Variant.STRONG, title).fontSize(15))
        .child(el().h(theme.size().stroke()).grow(1).fill(theme.border().subtle()));
    return col().wFull().minSize(0, 0).gap(narrow ? 7 : 12).children(heading, content);
  }

  private El actions() {
    var palette = state.palette(group);
    El list = col().wFull().gap(columns ? 4 : 0);
    if (columns) {
      list.child(newConnection());
    }
    list.child(shortcut(
        Symbol.TABLE,
        "Go to table",
        new Key("P", Key.CONTROL, false),
        () -> palette.open(GoTo.PREFIX)));
    list.child(shortcut(
        Symbol.WINDOW_CONSOLE,
        "Quick commands",
        new Key("P", Key.CONTROL | Key.SHIFT, false),
        palette::open));
    list.child(shortcut(
        Symbol.SETTINGS,
        "Preferences",
        new Key(",", Key.CONTROL, false),
        state.guard.exiting() ? null : () -> SettingsWindow.open(state)));
    return section(columns ? "Actions" : "Shortcuts", list);
  }

  private El newConnection() {
    El button = row().align(Style.Align.CENTER).radius(8);
    if (!columns) {
      button
          .h(36)
          .padding(0, narrow ? 10 : 14)
          .gap(6)
          .fill(HooriDb.COLOR)
          .child(Icon.icon(Symbol.ADD, Icon.Variant.NORMAL, 17).color(Colors.WHITE))
          .child(label(Label.Variant.STRONG, NEW_CONNECTION).color(Colors.WHITE));
    } else {
      int ink = light ? HooriDb.COLOR : Colors.rgb(0x5AD3BF);
      button
          .wFull()
          .h(44)
          .padding(0, 10)
          .gap(10)
          .child(Icon.icon(Symbol.ADD, Icon.Variant.NORMAL, 18).color(ink))
          .child(label(Label.Variant.STRONG, NEW_CONNECTION).fontSize(14).color(ink));
    }
    return pressable(
        button,
        Symbol.ADD.name(),
        "Create a connection",
        state.canChange() ? state::newConnection : null);
  }

  private El shortcut(Symbol icon, String title, Key key, Runnable action) {
    El button = row().wFull().align(Style.Align.CENTER);
    if (columns) {
      button.h(44).padding(0, 10).gap(10).radius(8);
    } else {
      button.h(narrow ? 38 : 43).padding(0, 8).gap(12).radius(6);
    }
    button
        .child(Icon.icon(icon, Icon.Variant.MUTED, 18))
        .child(label(title).fontSize(14).grow(1).minSize(0, 0).ellipsis())
        .child(Kbd.kbd(key));
    return pressable(button, icon.name(), title, action);
  }

  /** Keep the workspace order and let a last unpaired connection use the whole row. */
  private El consoles() {
    El grid = col().wFull().gap(10);
    int limit = Math.min(4, state.profiles.size());
    for (int i = 0; i < limit; i += 2) {
      El pair = row().wFull().gap(10).child(console(state.profiles.get(i)));
      if (i + 1 < limit) {
        pair.child(console(state.profiles.get(i + 1)));
      }
      grid.child(pair);
    }
    return section("Open a console", grid);
  }

  private El console(ConnectionProfile profile) {
    String name = State.name(profile);
    int mark =
        profile.color() == null ? theme.text().muted() : ConnectionColors.edge(profile.color());
    int secondary = Colors.mix(theme.text().muted(), mark, light ? .16 : .22);
    int surface = theme.surface().panel();
    El tile = col()
        .minSize(0, 0)
        .basis(0)
        .grow(1)
        .radius(11)
        .padding(12)
        .gap(3)
        .fill(Colors.mix(surface, mark, light ? .13 : .044))
        .border(theme.size().stroke(), Colors.mix(surface, mark, light ? .31 : .14))
        .child(row()
            .wFull()
            .align(Style.Align.CENTER)
            .margin(0, 0, 4, 0)
            .child(Icon.icon(Logos.plain(profile.provider()), Icon.Variant.NORMAL, 23)
                .color(mark))
            .child(el().grow(1))
            .child(Icon.icon(Symbol.ARROW_RIGHT, Icon.Variant.NORMAL, 15).color(secondary)))
        .child(Tooltip.whenShortened(
            label(Label.Variant.STRONG, name).fontSize(14).wFull().minSize(0, 0).ellipsis(), name))
        .child(label(Label.Variant.SMALL, profile.provider().displayName())
            .color(secondary)
            .fontSize(12));
    return pressable(
        tile,
        profile.id().toString(),
        "Open console on " + name,
        () -> state.openConsole(profile.id(), group));
  }

  /** Moving a button to another parent when the pane changes width loses its focus path. */
  private El pressable(El target, String id, String title, Runnable action) {
    String key = "welcome-" + id;
    El focused = state.app.focused();
    if (focused != null && key.equals(focused.key())) {
      target.autofocus();
    }
    return Card.pressable(target.key(key), title, false, free ? action : null);
  }

  /** The shell's ribbons in the space beside the title. */
  private static final class Ribbons {
    private static final Svg WAVE = lines(false);
    private static final Svg ORBIT = lines(true);

    static El besideLogo(Theme theme, AppShell.Decoration decoration, boolean light) {
      if (decoration == AppShell.Decoration.PLAIN) {
        return null;
      }
      return El.vector(decoration == AppShell.Decoration.ORBIT ? ORBIT : WAVE)
          .key("welcome-ribbons")
          .absolute(0, -8)
          .wFull()
          .h(52)
          .fit(Image.Fit.FILL)
          .color(theme.accent().edge())
          .opacity(light ? .28f : .07f)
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
}
