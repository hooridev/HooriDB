package dev.hoori.db.app;

import com.rethinkj.ui.kit.ComboBox;
import com.rethinkj.ui.kit.Menu;
import dev.hoori.db.core.connection.ConnectionProfile;
import dev.hoori.db.core.connection.Workspace;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * The items of the menu at the caret that asks which connection a workspace query runs on: the
 * connections of its language, the last target first and checked, connected or not, so that Enter
 * never moves the query elsewhere; then the other connected ones, then those not connected, each
 * with its color mark, and its folder path, read-only and connected state at the right.
 */
final class TargetChooser {

  static final String LABEL = "Run on";

  private TargetChooser() {}

  static List<Menu.Item> items(
      State s, Workspace.Language language, UUID last, Consumer<UUID> choose) {
    var groups = groups(s, language, last);
    if (groups.ids().isEmpty()) {
      return List.of();
    }
    var targets = targets(s);
    var items = new ArrayList<Menu.Item>(groups.ids().size() + 1);
    for (var id : groups.ids()) {
      if (!items.isEmpty() && items.size() == groups.divider()) {
        items.add(Menu.separator());
      }
      var target = targets.get(id);
      var color = target.profile().color();
      items.add(Menu.item(State.name(target.profile()), () -> choose.accept(id))
          .leading(() -> ConnectionColors.mark(color))
          .checked(id.equals(last))
          .shortcut(target.detail(s)));
    }
    return items;
  }

  /** The name and color the closed Run SQL file combo box shows. */
  static ComboBox.Item item(ConnectionProfile profile) {
    if (profile == null) {
      return ComboBox.item("A deleted connection");
    }
    var color = profile.color();
    return ComboBox.item(State.name(profile)).leading(() -> ConnectionColors.mark(color));
  }

  /** While open, the combo box shows the same details as the menu. */
  static Function<UUID, ComboBox.Item> comboItems(State s) {
    var targets = targets(s);
    return id -> {
      var target = targets.get(id);
      return target == null ? item(null) : item(target.profile()).detail(target.detail(s));
    };
  }

  /** The connections of the language in the order of {@link #items}, the last target first. */
  static List<UUID> order(State s, Workspace.Language language, UUID last) {
    return groups(s, language, last).ids();
  }

  /** The divider goes before the first disconnected connection other than the last target. */
  private record Groups(List<UUID> ids, int divider) {}

  private static Groups groups(State s, Workspace.Language language, UUID last) {
    var ids = new ArrayList<UUID>();
    var others = new ArrayList<UUID>();
    for (var profile : s.profiles) {
      if (Workspace.Language.of(profile.provider()) != language) {
        continue;
      }
      var id = profile.id();
      if (id.equals(last)) {
        ids.addFirst(id);
      } else if (s.catalog.connected(id)) {
        ids.add(id);
      } else {
        others.add(id);
      }
    }
    int divider = ids.size();
    ids.addAll(others);
    return new Groups(ids, divider);
  }

  private record Target(ConnectionProfile profile, String path) {
    String detail(State s) {
      String text = path;
      if (profile.readOnly()) {
        text = append(text, "Read-only");
      }
      if (!s.catalog.connected(profile.id())) {
        text = append(text, "Not connected");
      }
      return "".equals(text) ? null : text;
    }

    private static String append(String text, String status) {
      return text == null ? status : text + " · " + status;
    }
  }

  // Walk the workspace once per open list, sharing each folder's path among its connections.
  private static Map<UUID, Target> targets(State s) {
    var targets = HashMap.<UUID, Target>newHashMap(s.profiles.size());
    collect(s.workspace().entries(), null, targets);
    return targets;
  }

  private static void collect(
      List<Workspace.Entry> entries, String path, Map<UUID, Target> targets) {
    for (var entry : entries) {
      if (entry instanceof Workspace.Folder folder) {
        var next = path == null ? folder.name() : path + " / " + folder.name();
        collect(folder.entries(), next, targets);
      } else if (entry instanceof ConnectionProfile profile) {
        targets.put(profile.id(), new Target(profile, path));
      }
    }
  }
}
