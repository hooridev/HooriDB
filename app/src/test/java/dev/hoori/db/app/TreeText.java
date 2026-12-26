package dev.hoori.db.app;

import com.rethinkj.ui.App;
import com.rethinkj.ui.Script;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.regex.Pattern;

/** Locate elements and rows in a scripted desktop's output. */
final class TreeText {
  private TreeText() {}

  private static final Pattern LEVEL = Pattern.compile(" level=(\\d+)");

  private static final Pattern FRAME_SNAP = Pattern.compile("(?m)^frame\\R(snap ([\\w-]+))$");

  /**
   * Runs a script that only reads the main window's trees. Immediately after a frame its tree is
   * current, so save it without rendering a PNG. Other steps stay with the script runner.
   */
  static void run(String script, App<?> app, Path out) throws IOException {
    var snaps = FRAME_SNAP.matcher(script);
    var names = new HashSet<String>();
    int start = 0;
    while (snaps.find()) {
      Script.run(script.substring(start, snaps.start(1)), app, out);
      var name = snaps.group(2);
      if (!names.add(name)) {
        throw new IllegalArgumentException("Duplicate snapshot " + name);
      }
      Files.createDirectories(out);
      Files.writeString(out.resolve(name + ".tree.txt"), app.tree().dump());
      start = snaps.end();
    }
    Script.run(script.substring(start), app, out);
  }

  /** The first line of the tree that contains the text. */
  static String line(String tree, String text) {
    return tree.lines()
        .filter(l -> l.contains(text))
        .findFirst()
        .orElseThrow(() -> new AssertionError(text + " in\n" + tree));
  }

  /** The lines of the tree from the first that contains the text to the next row. */
  static String after(String tree, String text) {
    int at = tree.indexOf(text);
    int next = tree.indexOf("role=treeitem", at + text.length());
    return tree.substring(at, next < 0 ? tree.length() : next);
  }

  /** The lines of the tree from the first that contains the text to the next of its kind. */
  static String block(String tree, String text) {
    var first = line(tree, text);
    var rest = tree.substring(tree.indexOf(first) + first.length());
    var kind = text.substring(0, text.indexOf(' ') < 0 ? text.length() : text.indexOf(' '));
    int next = rest.indexOf(kind);
    return first + (next < 0 ? rest : rest.substring(0, next));
  }

  /** The labels of the tree's rows, in order, with their levels. */
  static List<String> rows(String tree) {
    return tree.lines()
        .filter(l -> l.contains("role=treeitem"))
        .map(l -> {
          var label = l.substring(l.indexOf("label=\"") + 7);
          label = label.substring(0, label.indexOf('"'));
          var level =
              LEVEL.matcher(l).results().map(r -> r.group(1)).findFirst().orElse(l);
          return "  ".repeat(Integer.parseInt(level) - 1) + label;
        })
        .toList();
  }

  /** The lines of the tree from the row with the label to the next row. */
  static String row(String tree, String label) {
    return after(tree, "role=treeitem label=\"" + label + "\"");
  }

  static String message(String tree) {
    return block(tree, "#toasts");
  }
}
