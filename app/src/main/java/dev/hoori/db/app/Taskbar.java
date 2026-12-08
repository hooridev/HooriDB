package dev.hoori.db.app;

import com.rethinkj.ui.window.Window;
import com.rethinkj.ui.window.Windows;
import java.time.Duration;

/**
 * The taskbar's button of HooriDB's windows: how far the drivers and the update download, in the
 * main window's button, and a window's attention where a long statement ended or a commit failed
 * while it was not active, as the Agents tab asks for it.
 */
final class Taskbar {

  /** What a taskbar button shows of the downloads: none, of an unknown size, or a fraction. */
  record Shown(Window.Progress progress, float fraction) {
    static final Shown NONE = new Shown(Window.Progress.NONE, 0);
    static final Shown UNKNOWN = new Shown(Window.Progress.INDETERMINATE, 0);
  }

  /**
   * A statement that ran this long asks for its window's attention as it ends. No setting: past
   * some seconds a user turns to another window, and below them its end is seen where it is.
   */
  static final Duration LONG = Duration.ofSeconds(10);

  private Taskbar() {}

  /**
   * How far the downloads are, all in one: the drivers' of the tree, a connection's dialog and
   * Settings by their bytes, and the update's of an unknown size.
   */
  static Shown of(State s) {
    var sum = new Sum();
    sum.unknown = s.updates.downloading != null;
    s.catalog.fetches().forEach(sum::add);
    if (s.dialogs.dialog != null) {
      sum.add(s.dialogs.dialog.probe.fetch);
    }
    var drivers = s.dialogs.settings == null ? null : s.dialogs.settings.drivers();
    if (drivers != null) {
      drivers.kinds.forEach(kind -> sum.add(kind.download));
    }
    return sum.shown();
  }

  /** The downloads' bytes so far and in all, while the size of each is known. */
  private static final class Sum {
    long done;
    long total;
    boolean unknown; // whether one downloads whose size is not known, which leaves all unknown

    void add(Fetch fetch) {
      if (fetch.step instanceof Fetch.Downloading(var _, var bytes, var size)) {
        add(bytes, size);
      }
    }

    void add(DriversPanel.Download download) {
      if (download != null) {
        add(download.done(), download.total());
      }
    }

    private void add(long bytes, long size) {
      if (size > 0) {
        done += bytes;
        total += size;
      } else {
        unknown = true;
      }
    }

    Shown shown() {
      if (unknown) {
        return Shown.UNKNOWN;
      }
      return total > 0
          ? new Shown(Window.Progress.NORMAL, Math.clamp((float) done / total, 0, 1))
          : Shown.NONE;
    }
  }

  /** Shows {@link #of} in the main window's taskbar button where it changed; once a frame. */
  static void show(State s) {
    var window = window(mainWindow(s));
    if (window == null) {
      return; // a script's: it has no taskbar
    }
    var shown = of(s);
    if (shown.progress() != s.taskbar || Float.compare(shown.fraction(), s.taskbarFraction) != 0) {
      s.taskbar = shown.progress();
      s.taskbarFraction = shown.fraction();
      window.progress(shown.progress(), shown.fraction());
    }
  }

  /** Asks for the attention of the tab's window until it is active, unless it is now. */
  static void attention(State s, Tab tab) {
    var group = s.tabs.groupOf(tab);
    var handle = group == null || group.window() == null ? mainWindow(s) : group.window();
    var window = window(handle);
    if (window != null && !window.isFocused()) {
      window.attention(Window.Attention.UNTIL_FOCUSED);
    }
  }

  /** Asks for the main window's attention until it is active. */
  static void attention(State s) {
    var window = window(mainWindow(s));
    if (window != null) {
      window.attention(Window.Attention.UNTIL_FOCUSED);
    }
  }

  /** Whether no window of HooriDB is active; never without native windows, as in a script. */
  static boolean inBackground(State s) {
    if (s.app == null) {
      return false;
    }
    boolean any = false;
    for (var handle : s.app.windows().all()) {
      var window = handle.window();
      if (window != null) {
        any = true;
        if (window.isFocused()) {
          return false;
        }
      }
    }
    return any;
  }

  private static Windows.Handle mainWindow(State s) {
    return s.app == null ? null : s.app.windows().of(s.app);
  }

  private static Window window(Windows.Handle handle) {
    return handle == null ? null : handle.window();
  }
}
