package dev.hoori.db.app;

import com.rethinkj.ui.kit.Icon;
import com.rethinkj.ui.kit.Symbol;
import com.rethinkj.ui.kit.Theme;
import com.rethinkj.ui.svg.Svg;
import com.rethinkj.ui.text.Font;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.connection.Workspace;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/**
 * Icons of a database tool that the kit's symbols do not carry: Fluent's regular glyphs, and SVGs
 * made of Fluent's paths, which take the icon's color where they say {@code currentColor}.
 */
final class Glyphs {
  private static final Font FONT = Font.resource(Glyphs.class, "regular-icons.ttf");

  /** A schema's tables, apart from the workspace's folders. */
  static final Icon SCHEMA = Icon.glyph(FONT, 0xE6C3, "schema");

  private static final Icon SHELL = Icon.glyph(FONT, 0xF0A26, "MongoDB query");

  /** A view: a table with an eye in its corner. */
  static final Icon VIEW = Icon.vector(Svg.parse(read("view.svg")), "view");

  /** A collection of documents. */
  static final Icon COLLECTION = Icon.vector(Svg.parse(read("collection.svg")), "collection");

  /** A field of documents that holds arrays. */
  static final Icon ARRAY = Icon.vector(Svg.parse(read("array.svg")), "array");

  // The key of a foreign key, its arrow in this color, which the theme gives.
  private static final String FOREIGN_KEY = read("foreign-key.svg");
  private static final String ARROW = "#2563EB";
  private static final Map<Integer, Icon> FOREIGN_KEYS = new HashMap<>();

  private Glyphs() {}

  /** A table's or a view's: a view's table with an eye, a cube for a materialized view. */
  static Icon table(Table.Kind kind) {
    return switch (kind) {
      case TABLE, FOREIGN -> Symbol.TABLE;
      case VIEW -> VIEW;
      case MATERIALIZED -> Symbol.CUBE;
    };
  }

  /** What a table or view is, in a word or two, as a completion's or a tooltip's kind. */
  static String kind(Table.Kind kind) {
    return switch (kind) {
      case TABLE -> "table";
      case FOREIGN -> "foreign table";
      case VIEW -> "view";
      case MATERIALIZED -> "materialized view";
    };
  }

  /** A workspace query of the language: SQL's a document of a table, the shell's of code. */
  static Icon query(Workspace.Language language) {
    return switch (language) {
      case SQL -> Symbol.DOCUMENT_TABLE;
      case SHELL -> SHELL;
    };
  }

  /**
   * A column of a foreign key: a key in the icon's color, which says whether it is of the primary
   * key, with an arrow in blue at its corner.
   */
  static Icon foreignKey() {
    int blue = Theme.CURRENT.get().withAccent(Theme.Hue.BLUE).accent().edge();
    // Parsed once a theme, so that the atlas keeps the rasters of the same vector.
    return FOREIGN_KEYS.computeIfAbsent(
        blue,
        b -> Icon.vector(
            Svg.parse(FOREIGN_KEY.replace(ARROW, String.format("#%06X", b & 0xFFFFFF))),
            "foreign key"));
  }

  private static String read(String name) {
    try (var in = Glyphs.class.getResourceAsStream(name)) {
      if (in == null) {
        throw new IllegalStateException("No icon " + name);
      }
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
