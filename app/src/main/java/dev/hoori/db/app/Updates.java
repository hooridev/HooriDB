package dev.hoori.db.app;

import com.rethinkj.ui.Work;
import com.rethinkj.ui.kit.Callout;
import com.rethinkj.ui.kit.Markdown;
import com.rethinkj.ui.kit.MarkdownDocument;
import com.rethinkj.ui.kit.Toasts;
import com.rethinkj.updater.Asset;
import com.rethinkj.updater.Download;
import com.rethinkj.updater.Installation;
import com.rethinkj.updater.Release;
import com.rethinkj.updater.Version;
import dev.hoori.db.core.connection.StoredUpdates;
import dev.hoori.db.core.connection.UpdateStore;
import dev.hoori.db.core.update.Changes;
import dev.hoori.db.core.update.Channel;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.Callable;

/**
 * HooriDB's updates, a part of the state: what they keep, the check at the start and after a
 * change of channel, the download, the notice above the tree, and the restart into an update. None
 * without an updater, as in a script run or a build of its own, and none checked for where the
 * version that runs is not a SemVer version. Only the app's thread uses it.
 */
final class Updates {

  final Updater updater; // null for none
  private final Version installed; // the version that runs, parsed; or null
  private final UpdateStore store;
  final Kept kept;
  StoredUpdates stored = StoredUpdates.NONE; // as loaded, and changed since
  private Channel chosen; // a channel chosen before the settings were loaded, or null
  Notice notice; // the one notice of updates, or null
  Ready ready; // the update downloaded, to restart with, or null
  Release downloading; // the release whose download runs, or null
  private Work work; // the check or the download, or null
  Ready restartWith; // what the exit that Restart now began restarts with, or null
  private Work restarting; // the save of the attempt and the start of the helper, or null
  private boolean confirmed; // whether shown() ran
  private Work beginning; // the start of updates, which may hold the helper's report, or null
  private boolean startLooks; // the start looks once the settings are read, where they say so
  private boolean switched; // the channel was switched before updates had started: the start looks

  /**
   * What an offered update brings, shown in the notice's tooltip: its version, when it was
   * published, its changes, and the highlights parsed once for Markdown.
   */
  record Details(Version version, Instant published, Changes changes, MarkdownDocument highlights) {
    /** What the update brings, or null for nothing to show, where the changes are none or unknown. */
    static Details of(Version version, Instant published, Changes changes) {
      if (published == null || changes == null || changes.isEmpty()) {
        return null;
      }
      MarkdownDocument doc = null;
      if (!changes.highlights().isEmpty()) {
        var md = new StringBuilder();
        for (var h : changes.highlights()) {
          md.append("- ").append(h).append('\n');
        }
        doc = Markdown.parse(md.toString());
      }
      return new Details(version, published, changes, doc);
    }
  }

  /** An update downloaded and verified: its version, its file, and what it brings (or null). */
  record Ready(Version version, Download download, Details details) {
    /** The update of the attempt, with what it brings as the attempt kept it. */
    static Ready of(StoredUpdates.Attempt attempt) {
      return new Ready(
          attempt.version(),
          new Download(attempt.file(), attempt.sha256()),
          Details.of(attempt.version(), attempt.published(), attempt.changes()));
    }

    /** The attempt of restarting with it, which keeps what it brings for a Try again. */
    StoredUpdates.Attempt attempt() {
      return details == null
          ? new StoredUpdates.Attempt(version, download.file(), download.sha256())
          : new StoredUpdates.Attempt(
              version, download.file(), download.sha256(), details.published(), details.changes());
    }
  }

  /**
   * The notice of updates, above the tree, apart from those of the consoles' sessions: of a kind,
   * with a title and a text, an act where it has one, and the label of what dismisses it.
   *
   * @param act the label of its act, or null for none
   * @param primary whether the act is the notice's main one
   * @param offer whether it offers an update, which a switch of the channel drops
   * @param details what the update brings, shown in a tooltip on hover; null for none
   */
  record Notice(
      Callout.Kind kind,
      String title,
      String text,
      String act,
      Runnable action,
      boolean primary,
      String dismiss,
      boolean offer,
      Details details) {}

  /** What the start found of updates: what they keep, and what the helper reported, or null. */
  private record Begun(StoredUpdates stored, Installation.Result result) {}

  /** An update found: its release, its archive, whether HooriDB can replace itself, and changes. */
  private record Offer(Release release, Asset asset, boolean writable, Details details) {}

  private static final String DISMISS = "Dismiss";

  /**
   * @param folder where what updates keep is kept
   * @param updater updates HooriDB, off the app's thread; null for none
   * @param version the version that runs
   */
  Updates(Path folder, Updater updater, String version) {
    this.store = new UpdateStore(folder);
    this.kept = new Kept("update settings", () -> Kept.writing(stored, store::save));
    this.updater = updater;
    Version parsed;
    try {
      parsed = Version.parse(version);
    } catch (IllegalArgumentException _) { // not a SemVer version: no updates
      parsed = null;
    }
    this.installed = parsed;
  }

  /** Whether an Exit waits for updates: the helper's report to be taken, or the helper to start. */
  boolean busy() {
    return restarting != null || beginning != null;
  }

  /**
   * Loads what updates keep and reads what the helper reported, which says whether the downloads
   * are done with. A file that cannot be read counts as none, as updates can do without it.
   */
  void start(State s) {
    var started = s.app.background(
        "load update settings",
        begin(store, updater),
        begun -> begun(s, begun),
        error -> begun(s, new Begun(StoredUpdates.NONE, null)));
    beginning = updater == null ? null : started; // only a helper's report, read once, is worth it
  }

  /**
   * The start of updates, off the app's thread: what they keep, and what the helper reported, which
   * is cleared once read.
   */
  private static Callable<Begun> begin(UpdateStore store, Updater updater) {
    return () -> {
      var stored = stored(store);
      if (updater == null) {
        return new Begun(stored, null);
      }
      var result = reported(updater);
      var attempt = stored.attempt();
      if (result != null
          && result.status() == Installation.Result.Status.ROLLED_BACK
          && attempt != null) {
        // Now, as the report is gone: an Exit before it is shown must not lose the skip.
        stored = stored.withSkipped(attempt.version());
        try {
          store.save(stored);
        } catch (IOException _) {
          // Saved again once the start has taken it.
        }
      }
      boolean locked = result != null && locked(result) && attempt != null;
      if (result != null) {
        updater.clear(locked ? attempt.file() : null); // the helper is done with them
      }
      return new Begun(stored, result);
    };
  }

  /** What updates keep; none where the file cannot be read, as updates can do without it. */
  private static StoredUpdates stored(UpdateStore store) {
    try {
      return store.load();
    } catch (IOException _) {
      return StoredUpdates.NONE;
    }
  }

  /** What the helper reported of the last update, or null for nothing or a report not read. */
  private static Installation.Result reported(Updater updater) {
    try {
      return updater.result().orElse(null);
    } catch (IOException _) {
      return null;
    }
  }

  private static boolean locked(Installation.Result result) {
    return result.status() == Installation.Result.Status.REJECTED
        && result.reason().equals("locked");
  }

  private void begun(State s, Begun begun) {
    beginning = null;
    var loaded = begun.stored();
    var was = loaded.channel() != null ? loaded.channel() : defaultChannel();
    switched = chosen != null && chosen != was;
    stored = chosen == null ? loaded : loaded.withChannel(chosen);
    if (installed != null && updater != null) {
      // Only the app image chooses by itself: a JAR run elsewhere would choose for it.
      stored = stored.withChannelFor(installed);
    }
    var result = begun.result();
    if (result != null) {
      report(s, result);
    }
    kept.canSave = true;
    if (!stored.equals(loaded) || kept.unsaved) {
      s.keeping.persist(kept);
    }
    // Not again at once after an update that failed: the same update would fail the same way.
    startLooks = result == null || result.status() == Installation.Result.Status.APPLIED;
    settingsReady(s);
    s.settled(); // an Exit waited for the report to be taken
  }

  /**
   * The settings were read, or kept their defaults, or updates have started: once both are done,
   * runs the start's check where the settings or a request meanwhile ask for it.
   */
  void settingsReady(State s) {
    if (!kept.canSave || s.keeping.settingsLoading) {
      return;
    }
    // Not after an update that failed, where its notice may still offer the download, unless the
    // channel was switched meanwhile, which drops such an offer as it does after the start.
    boolean look = switched || (startLooks && s.settings.checkForUpdates());
    switched = false;
    startLooks = false;
    if (look) {
      check(s);
    }
  }

  /**
   * Checking for updates was turned on: looks once, or leaves it to the start's check, which reads
   * the setting then, where updates have not started.
   */
  void turnedOn(State s) {
    // Not while a notice offers an update: its Try again restarts with a download that a check's
    // download would delete.
    if (kept.canSave && (notice == null || !notice.offer())) {
      check(s);
    }
  }

  /** Tells what the helper reported of the last update, and keeps what it means for the next. */
  private void report(State s, Installation.Result result) {
    var attempt = stored.attempt();
    switch (result.status()) {
      case APPLIED -> {
        stored = stored.withAttempt(null);
        s.tell(Callout.Kind.SUCCESS, "HooriDB was updated to " + s.version + ".");
      }
      case ROLLED_BACK -> rolledBack(s, result, attempt);
      case REJECTED -> rejected(s, result, attempt);
    }
  }

  private void rolledBack(State s, Installation.Result result, StoredUpdates.Attempt attempt) {
    String to = attempt == null ? "" : " to HooriDB " + attempt.version();
    if (attempt != null) {
      stored = stored.withSkipped(attempt.version()); // until a higher one comes out
    }
    stored = stored.withAttempt(null);
    notice = warning(
        "The update" + to + " was undone",
        result.reason().equals("not-confirmed")
            ? "It did not start in time, so HooriDB " + s.version + " runs again."
            : result.message());
  }

  /**
   * The helper did not apply the update: where files were in use, the notice offers it again, in
   * the channel it belongs to, unless the channel was switched meanwhile, which drops such an offer.
   */
  private void rejected(State s, Installation.Result result, StoredUpdates.Attempt attempt) {
    if (locked(result)
        && attempt != null
        && !switched
        && (Channel.of(attempt.version()) == Channel.STABLE || channel() == Channel.NIGHTLY)) {
      notice = new Notice(
          Callout.Kind.WARNING,
          "The update was not applied",
          "Files of HooriDB were in use, as by a virus scanner.",
          "Try again",
          () -> tryAgain(s, attempt),
          false,
          DISMISS,
          true,
          null);
    } else {
      stored = stored.withAttempt(null);
      notice = warning("The update was not applied", result.message());
    }
  }

  private static Notice warning(String title, String text) {
    return new Notice(Callout.Kind.WARNING, title, text, null, null, false, DISMISS, false, null);
  }

  /** "HooriDB" and the version, as notices of updates name a version. */
  private static String named(Version version) {
    return "HooriDB " + version;
  }

  /**
   * Restarts with the download the helper could not apply, or checks anew where it is gone now. A
   * switch of the channel meanwhile cancels the look, as it does a check.
   */
  private void tryAgain(State s, StoredUpdates.Attempt attempt) {
    notice = null;
    work = s.app.background(
        "look for the download of " + named(attempt.version()),
        () -> Files.isRegularFile(attempt.file()),
        there -> {
          work = null;
          if (!there) {
            check(s);
          } else if (!s.guard.exiting()) {
            ready = Ready.of(attempt);
            notice = readyNotice(s, ready);
            s.restartToUpdate();
          }
        },
        error -> {
          work = null;
          check(s);
        });
  }

  private static Notice readyNotice(State s, Ready ready) {
    return new Notice(
        Callout.Kind.INFO,
        named(ready.version()) + " is ready",
        "Restart HooriDB to update from " + s.version + ".",
        "Restart now",
        s::restartToUpdate,
        true,
        "Later",
        true,
        ready.details());
  }

  /**
   * Looks for an update in the channel, and downloads it where HooriDB can replace itself; a
   * check that fails, as without a network, shows nothing. Not while one is ready or HooriDB
   * closes, nor before updates have started.
   */
  void check(State s) {
    if (updater == null
        || installed == null
        || work != null
        || ready != null
        || restarting != null
        || !kept.canSave
        || s.guard.exiting()) {
      return;
    }
    work = s.app.background(
        "check for updates",
        look(updater, installed, channel(), stored.skipped()),
        offer -> {
          work = null;
          offer.ifPresent(o -> offered(s, o));
        },
        error -> work = null);
  }

  /** The check for an update, off the app's thread: the latest release offered, with its archive. */
  private static Callable<Optional<Offer>> look(
      Updater updater, Version installed, Channel channel, Version skipped) {
    return () -> {
      var releases = updater.releases();
      var found = channel.offer(installed, releases, skipped);
      if (found.isEmpty()) {
        return Optional.<Offer>empty();
      }
      var release = found.get().latest();
      // The same latest, with the versions skipped, which the update brings too.
      var update = channel.offer(installed, releases, null).orElseThrow();
      var asset = release.asset(Updater.ASSET);
      return asset.map(a -> new Offer(
          release,
          a,
          updater.writable(),
          Details.of(release.version(), release.published(), Changes.of(update))));
    };
  }

  private void offered(State s, Offer offer) {
    var release = offer.release();
    if (!offer.writable()) {
      notice = new Notice(
          Callout.Kind.INFO,
          named(release.version()) + " is available",
          "HooriDB cannot replace itself in " + updater.app()
              + ". Download it from its release page.",
          "Open release page",
          () -> s.app.openUri(release.page(), s::tell),
          false,
          DISMISS,
          true,
          offer.details());
      return;
    }
    var asset = offer.asset();
    downloading = release;
    work = s.app.background(
        "download HooriDB " + release.version(),
        download(updater, release, asset),
        download -> {
          work = null;
          downloading = null;
          ready = new Ready(release.version(), download, offer.details());
          notice = readyNotice(s, ready);
        },
        error -> {
          work = null;
          downloading = null;
          notice = warning(
              named(release.version()) + " could not be downloaded", State.messageOf(error));
        });
  }

  /** The download of the release's archive, off the app's thread. */
  private static Callable<Download> download(Updater updater, Release release, Asset asset) {
    return () -> updater.download(release, asset);
  }

  /** The channel updates come from: the one stored, else the one of the version that runs. */
  Channel channel() {
    return stored.channel() != null ? stored.channel() : defaultChannel();
  }

  /**
   * The channel Settings shows: before updates have started, only one chosen meanwhile, as the one
   * kept is not read yet; null for none.
   */
  Channel settingsChannel() {
    return kept.canSave ? channel() : chosen;
  }

  /** The channel the running version belongs to, or Stable where it is not a SemVer version. */
  Channel defaultChannel() {
    return installed == null ? Channel.STABLE : Channel.of(installed);
  }

  /**
   * Update channel chosen in the settings window: saved, and an offer not acted on goes, for one
   * of the new channel. Not while HooriDB closes.
   */
  void channel(State s, Channel channel) {
    if (s.guard.exiting()) {
      return;
    }
    var was = channel();
    chosen = channel;
    stored = stored.withChannel(channel);
    s.keeping.persist(kept);
    if (was == Channel.NIGHTLY
        && channel == Channel.STABLE
        && installed != null
        && Channel.of(installed) == Channel.NIGHTLY) {
      s.tell("HooriDB stays on " + s.version + " until a higher release comes out.");
    } else {
      s.tell((channel == Channel.NIGHTLY ? "Nightly" : "Stable") + " updates on");
    }
    if (channel == was || !kept.canSave) {
      return; // before updates have started, the start compares it with the channel kept
    }
    if (work != null) {
      work.cancel();
      work = null;
      downloading = null;
    }
    ready = null;
    if (notice != null && notice.offer()) {
      notice = null;
    }
    check(s);
  }

  /** Whether the helper is being started, before which Exit and Restart now do nothing. */
  boolean restarting() {
    return restarting != null;
  }

  /**
   * Where Exit would close the windows after Restart now: saves the attempt, then starts the
   * helper, which takes over once HooriDB has closed; if it cannot, HooriDB stays open.
   */
  void restartNow(State s) {
    var with = restartWith;
    var before = stored.attempt(); // one a helper may still be at work on
    stored = stored.withAttempt(with.attempt());
    restarting = s.app.background(
        "restart to update",
        restart(updater, with.download(), store, stored, before),
        started -> {
          restarting = null;
          // Started: what came meanwhile is saved, then the windows close; no second restart.
          restartWith = null;
          ready = null;
          if (notice != null && notice.offer()) {
            notice = null;
          }
          s.settled();
        },
        error -> {
          restarting = null;
          restartWith = null;
          s.stay("HooriDB stayed open, as it could not restart to update.");
          stored = stored.withAttempt(before); // as the restart saved it again
          notice = warning("HooriDB could not restart", State.messageOf(error));
        });
  }

  /**
   * The restart, off the app's thread: saves the attempt, then starts the helper, so that its
   * report is taken for the update it applies; where the attempt cannot be saved, no helper starts.
   * A helper that does not start, as one is at work on the attempt before, saves that one again.
   */
  private static Callable<Download> restart(
      Updater updater,
      Download download,
      UpdateStore store,
      StoredUpdates now,
      StoredUpdates.Attempt before) {
    return () -> {
      store.save(now);
      try {
        updater.restart(download);
      } catch (IOException | RuntimeException e) {
        saveAgain(store, now.withAttempt(before), e);
        throw e;
      }
      return download;
    };
  }

  /** Saves what updates keep after a failure, which then also carries a failure of that save. */
  private static void saveAgain(UpdateStore store, StoredUpdates updates, Exception failure) {
    try {
      store.save(updates);
    } catch (IOException e) {
      failure.addSuppressed(e);
    }
  }

  /**
   * HooriDB has shown its first frame: a version the helper started tells it that it runs, once.
   * A failure says so in the status line.
   */
  void shown(State s) {
    if (updater == null || confirmed) {
      return;
    }
    confirmed = true;
    s.app.background(
        "confirm the update",
        confirm(updater),
        done -> {},
        error -> s.tell(
            Callout.Kind.DANGER,
            "Could not confirm the update",
            Toasts.options().text(State.messageOf(error))));
  }

  /** The confirmation that the version the helper started runs, off the app's thread. */
  private static Callable<Boolean> confirm(Updater updater) {
    return () -> {
      updater.confirm();
      return true;
    };
  }

  void dismiss() {
    notice = null;
  }
}
