package dev.hoori.db.app;

import static com.rethinkj.ui.El.col;
import static com.rethinkj.ui.El.row;
import static com.rethinkj.ui.kit.Button.Variant.SECONDARY;
import static com.rethinkj.ui.kit.Button.button;
import static com.rethinkj.ui.kit.Icon.icon;
import static com.rethinkj.ui.kit.Label.label;

import com.rethinkj.ui.El;
import com.rethinkj.ui.Style;
import com.rethinkj.ui.Work;
import com.rethinkj.ui.kit.Badge;
import com.rethinkj.ui.kit.Button;
import com.rethinkj.ui.kit.Callout;
import com.rethinkj.ui.kit.Card;
import com.rethinkj.ui.kit.ComboBox;
import com.rethinkj.ui.kit.Divider;
import com.rethinkj.ui.kit.EmptyState;
import com.rethinkj.ui.kit.Icon;
import com.rethinkj.ui.kit.Label;
import com.rethinkj.ui.kit.NavList;
import com.rethinkj.ui.kit.Progress;
import com.rethinkj.ui.kit.Symbol;
import com.rethinkj.ui.kit.Theme;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.driver.Driver;
import dev.hoori.db.core.driver.DriverException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The Drivers page inside {@link SettingsWindow}: per kind of database the versions of its driver
 * that are downloaded, with their sizes; a download of the recommended version or a chosen one; and
 * deleting a version that no open connection uses.
 */
final class DriversPanel {

  /** How far a download is: bytes so far and in all, or -1 while that is not known. */
  record Download(String version, long done, long total) {}

  /** What failed, in words; a download can be tried again. */
  record Problem(String title, String text, String download) {}

  /** The driver of a kind of database. */
  static final class Kind {
    final Provider provider;
    final Versions versions;
    final ComboBox.State box = new ComboBox.State();
    String pick; // the version to download, null for the recommended one
    Download download; // the download under way, or null
    String deleting; // the version currently being deleted, or null
    private Work work; // the download or the delete under way, or null
    Problem problem; // what failed last, or null

    Kind(Provider provider) {
      this.provider = provider;
      this.versions = new Versions(provider);
    }

    Driver driver() {
      return Driver.of(provider);
    }

    String name() {
      return Fetch.name(provider);
    }

    /** The version Download would download, or null while it is not known. */
    String target() {
      return pick != null ? pick : versions.recommended();
    }

    Map<String, Long> installed() {
      return versions.last == null ? Map.of() : versions.last.sizes();
    }

    long bytes() {
      return installed().values().stream().mapToLong(Long::longValue).sum();
    }

    String status(State s) {
      if (download != null) {
        return "Downloading…";
      }
      if (deleting != null) {
        return "Deleting…";
      }
      if (problem != null) {
        return problem.download() != null ? "Download failed" : "Delete failed";
      }
      if (versions.failed != null) {
        return "Could not read versions";
      }
      if (versions.last == null) {
        return "Checking…";
      }
      var local = installed().keySet();
      if (local.isEmpty()) {
        return "Not installed";
      }
      if (local.stream().anyMatch(v -> !s.users(driver(), v).isEmpty())) {
        return "In use · " + count(local.size());
      }
      var version = local.size() == 1 ? local.iterator().next() : count(local.size());
      return version + " · " + Fetch.size(bytes());
    }

    void startDownload(State s) {
      var version = target();
      if (version == null || work != null || s.drivers == null) {
        return;
      }
      var store = s.drivers.store;
      var driver = driver();
      problem = null;
      download = new Download(version, 0, -1);
      work = s.app.background(
          "download a driver",
          (Work.Progress<Download> progress) -> {
            store.download(
                driver,
                version,
                (done, total) -> progress.report(new Download(version, done, total)));
            return version;
          },
          report -> download = report,
          _ -> {
            finishDownload();
            versions.read(s);
          },
          error -> {
            finishDownload();
            problem = new Problem(
                name() + " " + version + " could not be downloaded",
                Fetch.text(error, s.drivers),
                version);
          });
    }

    void cancelDownload() {
      if (download != null) {
        work.cancel();
        finishDownload();
      }
    }

    private void finishDownload() {
      work = null;
      download = null;
    }

    /**
     * Deletes the version, unless a connection began to use it meanwhile; from here until the delete
     * ends, no connection begins to. A loaded one is closed first, once the connections that still
     * close with it have ended.
     */
    void delete(State s, String version) {
      if (work != null || !s.claimForDelete(driver(), version)) {
        return;
      }
      var driver = driver();
      var store = s.drivers.store;
      var loaded = s.drivers.unload(driver, version);
      deleting = version;
      problem = null;
      work = s.app.background(
          "delete a driver",
          () -> {
            if (loaded != null) {
              loaded.released(Lane.CLOSES); // past it, what still closes is given up
              try {
                loaded.close(); // Windows deletes no file that is open
              } catch (IOException _) {
                // The delete says whether the file can go.
              }
            }
            store.delete(driver, version);
            return version;
          },
          _ -> {
            finishDelete(s);
            s.drivers.forget(driver, version);
            versions.read(s);
            s.tell(name() + " " + version + " deleted");
          },
          error -> {
            finishDelete(s);
            problem = new Problem(
                name() + " " + version + " could not be deleted", notDeleted(s, error), null);
            versions.read(s);
          });
    }

    private void finishDelete(State s) {
      s.drivers.deleting(driver(), deleting, false);
      deleting = null;
      work = null;
    }

    /** Why a delete failed, and what to do. */
    private static String notDeleted(State s, Exception error) {
      if (error instanceof DriverException e && e.failure() == DriverException.Failure.STORAGE) {
        return "The drivers folder could not be changed" + Fetch.why(e)
            + ". Check that HooriDB may write to it, then try again.";
      }
      return Fetch.text(error, s.drivers);
    }
  }

  final List<Kind> kinds = new ArrayList<>();
  private final Button.Confirm deleteConfirm = new Button.Confirm();
  private int selected;

  private DriversPanel() {}

  /** Opens it and reads what is downloaded and what the repository has, of every kind. */
  static DriversPanel open(State s) {
    var panel = new DriversPanel();
    if (s.drivers == null) {
      return panel;
    }
    for (var provider : Provider.values()) {
      var kind = new Kind(provider);
      kind.versions.read(s);
      panel.kinds.add(kind);
    }
    return panel;
  }

  /** Re-reads versions for every kind that has no active download or delete. */
  void refresh(State s) {
    if (s.drivers == null) {
      return;
    }
    for (var kind : kinds) {
      if (kind.work == null) {
        kind.versions.read(s);
      }
    }
  }

  /** Whether any driver version is currently being deleted. */
  boolean deleting() {
    return kinds.stream().anyMatch(k -> k.deleting != null);
  }

  /**
   * Closes any open combo boxes and cancels active downloads (which can be done again); a delete
   * runs to its end, which gives the version free again.
   */
  void close() {
    for (var kind : kinds) {
      kind.box.close();
      kind.versions.close();
      kind.cancelDownload();
    }
  }

  /** Closes any open version combo boxes when switching pages inside Settings. */
  void closeMenus() {
    for (var kind : kinds) {
      kind.box.close();
    }
  }

  /** The provider list scrolls independently of the selected driver's installed versions. */
  El view(State s, boolean locked, float height) {
    Theme t = Theme.CURRENT.get();
    // At minimum height the breadcrumb already names the page. Leave room for the versions.
    boolean compact = height < 19 * t.size().control();
    El body = col()
        .grow(1)
        .minSize(0, 0)
        .padding(compact ? t.space().m() : t.space().xl(), t.space().xl())
        .gap(compact ? t.space().m() : t.space().l());
    if (kinds.isEmpty()) {
      return body.center()
          .child(EmptyState.emptyState(
              Symbol.CUBE,
              "Drivers are unavailable",
              "Driver downloads are disabled in this run.",
              null));
    }
    El title = col()
        .grow(1)
        .minSize(0, 0)
        .gap(t.space().xs())
        .child(
            compact
                ? null
                : label(Label.Variant.TITLE, "Drivers").role("heading").level(1))
        .child(label(Label.Variant.MUTED, summary()).wrapText());
    El refresh = button(
        Button.Variant.GHOST, Symbol.ARROW_CLOCKWISE, "Refresh", locked ? null : () -> refresh(s));
    El list = NavList.navList(kinds.size(), i -> entry(s, i), selected, i -> {
          kinds.get(selected).box.close();
          selected = i;
        })
        .key("driver-providers")
        .label("Database drivers")
        .minSize(0, 0);
    // NavList follows a change of selection. Also keep it in sight when the window shrinks.
    list.reveal(height, 0, selected * list.rowHeight(), 0, list.rowHeight());
    El providers =
        col().w(205).shrink(0).fill(t.surface().band()).padding(t.space().s()).child(list.grow(1));
    El split = row()
        .grow(1)
        .minSize(0, 0)
        .children(providers, Divider.vertical(), details(s, kinds.get(selected), locked, compact));
    return body.child(row().align(Style.Align.CENTER).gap(t.space().m()).children(title, refresh))
        .child(Card.flush(split).grow(1));
  }

  private NavList.Item entry(State s, int index) {
    var kind = kinds.get(index);
    var item = NavList.item(Logos.plain(kind.provider), kind.provider.displayName())
        .detail(kind.status(s));
    return index == selected
        ? item.trailing(icon(Symbol.CHEVRON_RIGHT, Icon.Variant.ACCENT, 14))
        : item;
  }

  private static String count(int versions) {
    return versions == 1 ? "1 version" : versions + " versions";
  }

  private String summary() {
    int installed = 0;
    int versions = 0;
    long bytes = 0;
    for (var kind : kinds) {
      if (kind.versions.failed != null) {
        return "Some installed versions could not be read";
      }
      if (kind.versions.last == null) {
        return "Checking installed drivers…";
      }
      if (!kind.installed().isEmpty()) {
        installed++;
        versions += kind.installed().size();
        bytes += kind.bytes();
      }
    }
    return installed + " of " + kinds.size() + " drivers installed   ·   " + count(versions)
        + "   ·   " + Fetch.size(bytes) + " on disk";
  }

  private El details(State s, Kind kind, boolean locked, boolean compact) {
    Theme t = Theme.CURRENT.get();
    El heading = row()
        .gap(t.space().m())
        .align(Style.Align.CENTER)
        .child(icon(Logos.plain(kind.provider), Icon.Variant.ACCENT, 27))
        .child(col()
            .grow(1)
            .minSize(0, 0)
            .gap(t.space().xs())
            .child(label(Label.Variant.HEADING, kind.name())
                .role("heading")
                .level(2)
                .wrapText())
            .child(label(
                Label.Variant.MUTED,
                kind.installed().isEmpty()
                    ? kind.status(s)
                    : count(kind.installed().size()) + "   ·   " + Fetch.size(kind.bytes())
                        + " on disk")));
    El list = col()
        .scroll()
        .scrollbars(t.scrollbars())
        .grow(1)
        .minSize(0, 0)
        .key("installed-versions")
        .padding(compact ? t.space().m() : t.space().l(), t.space().l())
        .gap(compact ? t.space().s() : t.space().m());
    addProblems(s, kind, locked, list);
    if (kind.versions.failed == null) {
      addVersions(s, kind, locked, list, compact);
    }
    return col()
        .key(kind.provider.name())
        .grow(1)
        .minSize(0, 0)
        .child(
            heading.padding(compact ? t.space().m() : t.space().l(), t.space().l()))
        .child(Divider.divider())
        .child(list)
        .child(Divider.divider())
        .child((kind.download != null ? downloading(kind, locked) : downloadRow(s, kind, locked))
            .padding(t.space().l())
            .fill(t.surface().band()));
  }

  private void addVersions(State s, Kind kind, boolean locked, El list, boolean compact) {
    if (!compact) {
      list.child(label(Label.Variant.STRONG, "Installed versions"));
    }
    if (kind.versions.last == null) {
      list.child(Skeletons.rowPlaceholder("Reading the downloaded versions of " + kind.name()));
    } else if (kind.installed().isEmpty()) {
      String hint = kind.download == null
          ? "Download a version below or let HooriDB ask when you connect."
          : "The driver will appear here when the download finishes.";
      list.child(label(Label.Variant.MUTED, hint).wrapText());
    } else {
      boolean divide = !compact;
      for (var entry : kind.installed().entrySet()) {
        if (divide) {
          list.child(Divider.divider());
        }
        list.child(version(s, kind, entry.getKey(), entry.getValue(), locked));
        divide = true;
      }
    }
  }

  private static void addProblems(State s, Kind kind, boolean locked, El list) {
    var problem = kind.versions.problem(s.drivers);
    if (problem != null) {
      list.reveal(problem, 0, 0, 0, 1)
          .child(
              Callout.callout(Callout.Kind.DANGER, kind.name() + " could not be listed", problem));
    }
    var p = kind.problem;
    if (p != null) {
      Runnable retry = locked
          ? null
          : () -> {
            kind.pick = p.download();
            kind.startDownload(s);
          };
      list.reveal(p, 0, 0, 0, 1)
          .child(Callout.callout(
              Callout.Kind.DANGER,
              p.title(),
              p.text(),
              p.download() == null ? null : button(SECONDARY, "Try again", retry)));
    }
  }

  /** A downloaded version, with the names of the connections using or pinning it. */
  private El version(State s, Kind kind, String version, long size, boolean locked) {
    Theme t = Theme.CURRENT.get();
    var users = s.users(kind.driver(), version);
    boolean inUse = !users.isEmpty();
    El info = col()
        .grow(1)
        .minSize(0, 0)
        .gap(t.space().xs())
        .child(row()
            .align(Style.Align.CENTER)
            .gap(t.space().s())
            .child(label(Label.Variant.MONO, version).minSize(0, 0).wrapText())
            .child(
                version.equals(kind.versions.recommended()) ? Badge.badge("Recommended") : null));
    if (inUse) {
      info.child(row()
          .align(Style.Align.START)
          .gap(t.space().xs())
          .child(icon(Symbol.PLUG_CONNECTED, Icon.Variant.ACCENT, 16))
          .child(label(
                  Label.Variant.SMALL,
                  "In use by " + String.join(", ", users) + ". Disconnect to delete it.")
              .grow(1)
              .minSize(0, 0)
              .wrapText()));
    } else {
      var chosenBy = s.profiles.stream()
          .filter(p -> p.provider() == kind.provider && version.equals(p.driverVersion()))
          .map(State::name)
          .toList();
      if (!chosenBy.isEmpty()) {
        info.child(label(Label.Variant.SMALL, "Chosen by " + String.join(", ", chosenBy))
            .wrapText());
      }
    }
    boolean free = !locked && !inUse && kind.work == null;
    El delete = Button.icon(
        Button.Variant.GHOST,
        inUse ? Symbol.LOCK_CLOSED : Symbol.DELETE,
        "Delete " + kind.name() + " " + version,
        free ? () -> kind.delete(s, version) : null,
        Button.options()
            .state(version.equals(kind.deleting) ? Button.State.BUSY : Button.State.READY)
            .confirm(deleteConfirm, "Delete?"));
    return row()
        .key(version)
        .role("group")
        .label(version)
        .align(Style.Align.CENTER)
        .gap(t.space().s())
        .children(info, label(Label.Variant.SMALL, Fetch.size(size)).shrink(0), delete);
  }

  /** The version to download, Recommended or one of the list, and Download. */
  private El downloadRow(State s, Kind kind, boolean locked) {
    Theme t = Theme.CURRENT.get();
    var versions = kind.versions;
    var target = kind.target();
    boolean installed = target != null && kind.installed().containsKey(target);
    String age = target == null || installed ? null : versions.age(target);
    El box = ComboBox.items(
            versions.values(kind.pick),
            kind.pick,
            versions::item,
            kind.box,
            locked
                ? null
                : v -> {
                  kind.pick = v;
                  versions.date(s, v);
                })
        .key("version-" + kind.provider.name())
        .label(kind.name() + " version")
        .minSize(0, 0)
        .grow(1);
    boolean can = !locked && target != null && !installed && kind.work == null;
    El download = button(
            Button.Variant.PRIMARY,
            Symbol.ARROW_DOWNLOAD,
            "Download",
            can ? () -> kind.startDownload(s) : null)
        .label("Download " + kind.name());
    El title = row()
        .gap(t.space().s())
        .align(Style.Align.CENTER)
        .child(label(Label.Variant.STRONG, "Download version"));
    if (versions.readingChoices()) {
      title.child(col()
          .role("status")
          .label("Reading the versions of " + kind.name())
          .child(Progress.spinner()));
    }
    if (installed) {
      title
          .child(El.el().grow(1))
          .child(label(Label.Variant.SMALL, target + " is installed").wrapText());
    }
    return col()
        .gap(t.space().s())
        .child(title)
        .child(row().gap(t.space().s()).align(Style.Align.CENTER).children(box, download))
        .child(
            age == null
                ? null
                : label(Label.Variant.SMALL, target + " is " + age + ", too new to be recommended.")
                    .wrapText());
  }

  private El downloading(Kind kind, boolean locked) {
    Theme t = Theme.CURRENT.get();
    var d = kind.download;
    var progress =
        d.total() > 0 ? Progress.bar((double) d.done() / d.total()) : Progress.indeterminate();
    var size = Fetch.size(d.done()) + (d.total() > 0 ? " of " + Fetch.size(d.total()) : "");
    return row()
        .align(Style.Align.CENTER)
        .gap(t.space().m())
        .child(col()
            .grow(1)
            .minSize(0, 0)
            .gap(t.space().s())
            .child(row()
                .align(Style.Align.CENTER)
                .gap(t.space().s())
                .child(label(Label.Variant.STRONG, "Downloading " + d.version())
                    .grow(1)
                    .minSize(0, 0)
                    .wrapText())
                .child(label(Label.Variant.SMALL, size).shrink(0)))
            .child(progress.wFull().label("Downloading " + kind.name() + " " + d.version())))
        .child(button(SECONDARY, "Cancel", locked ? null : kind::cancelDownload)
            .label("Cancel download"));
  }
}
