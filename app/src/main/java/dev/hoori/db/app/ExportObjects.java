package dev.hoori.db.app;

import static com.rethinkj.ui.El.col;
import static com.rethinkj.ui.El.row;
import static com.rethinkj.ui.kit.Button.Variant.GHOST;
import static com.rethinkj.ui.kit.Button.button;
import static com.rethinkj.ui.kit.Checkbox.checkbox;
import static com.rethinkj.ui.kit.Icon.icon;
import static com.rethinkj.ui.kit.Label.label;
import static dev.hoori.db.app.ExportDialog.line;
import static dev.hoori.db.app.ExportDialog.note;
import static dev.hoori.db.app.ExportDialog.number;
import static dev.hoori.db.app.ExportDialog.shortName;
import static dev.hoori.db.app.ExportDialog.tint;

import com.rethinkj.ui.Cursor;
import com.rethinkj.ui.El;
import com.rethinkj.ui.Style;
import com.rethinkj.ui.kit.Card;
import com.rethinkj.ui.kit.Divider;
import com.rethinkj.ui.kit.Format;
import com.rethinkj.ui.kit.Icon;
import com.rethinkj.ui.kit.Label;
import com.rethinkj.ui.kit.Menu;
import com.rethinkj.ui.kit.Select;
import com.rethinkj.ui.kit.Symbol;
import com.rethinkj.ui.kit.TextField;
import com.rethinkj.ui.kit.Theme;
import dev.hoori.db.core.catalog.Container;
import dev.hoori.db.core.definition.Item;
import dev.hoori.db.core.definition.Listed;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** The first step of Export to SQL. Filters narrow the list and its bulk actions, never the export. */
final class ExportObjects {
  private static final float ROW = 37;
  private static final String ALL = "All objects";
  private final Set<Item> unchecked = new HashSet<>();
  private final Menu.State menu = new Menu.State();
  private String filter = "";
  private boolean selectedOnly;
  private Item.Kind kind; // null for all types

  boolean checked(Listed listed) {
    return !unchecked.contains(listed.item());
  }

  private void toggle(Item item) {
    if (!unchecked.remove(item)) unchecked.add(item);
  }

  private void check(List<Listed> shown, boolean select) {
    for (var entry : shown) {
      if (select) unchecked.remove(entry.item());
      else unchecked.add(entry.item());
    }
  }

  private void filterObjects(String value) {
    filter = value;
  }

  private boolean matches(Listed entry, String part) {
    return (!selectedOnly || checked(entry))
        && (part.isEmpty() || entry.item().name().toLowerCase(Locale.ROOT).contains(part));
  }

  El view(List<Listed> objects, boolean schemas, float width, float height) {
    var counts = new EnumMap<Item.Kind, Integer>(Item.Kind.class);
    String part = filter.strip().toLowerCase(Locale.ROOT);
    var shown = new ArrayList<Listed>();
    int total = 0;
    for (var entry : objects) {
      var item = entry.item();
      if (!matches(entry, part)) continue;
      counts.merge(item.kind(), 1, Integer::sum);
      total++;
      if (kind == null || item.kind() == kind) shown.add(entry);
    }
    // Keep an active type visible even after its last match disappears.
    if (kind != null) counts.putIfAbsent(kind, 0);
    var search = TextField.searchField(filter, "Filter by name", this::filterObjects)
        .key("export-filter")
        .grow(1)
        .minSize(0, 0);
    var tools = line().gap(12);
    boolean compact = width < 700;
    var body = col().gap(16);
    // Reserve room for the title, steps, filters and buttons. Search wraps in a narrow window.
    var panel = row().h(Math.clamp(height - (compact ? 208 : 164), 120, 371));
    if (compact) {
      var types = new ArrayList<Item.Kind>();
      types.add(null);
      types.addAll(counts.keySet());
      body.child(search.wFull().grow(0));
      tools.child(Select.select(types, kind, ExportObjects::plural, menu, value -> kind = value)
          .label("Object type")
          .grow(1)
          .minSize(0, 0));
    } else {
      tools.child(search);
      var rail = col()
          .role("listbox")
          .label("Object type")
          .w(Math.min(211, width * .24f))
          .shrink(0)
          .scroll()
          .scrollbars(Theme.CURRENT.get().scrollbars())
          .padding(8, 0)
          .child(category(null, total));
      counts.forEach((type, count) -> rail.child(category(type, count)));
      panel.children(rail, Divider.vertical());
    }
    tools.children(
        actions(shown, null),
        Divider.vertical().h(19),
        checkbox(selectedOnly, "Selected only", () -> selectedOnly = !selectedOnly)
            .key("export-selected"));
    panel.child(table(shown, schemas, objects.isEmpty()));
    return body.children(tools, Card.flush(panel));
  }

  private El actions(List<Listed> shown, Container scope) {
    var all =
        button(GHOST, "All", shown.isEmpty() || selectedOnly ? null : () -> check(shown, true));
    var none = button(GHOST, "None", shown.isEmpty() ? null : () -> check(shown, false));
    if (scope == null) {
      all.key("export-all");
      none.key("export-none");
    } else {
      all.label("Check all of " + scope.name());
      none.label("Check none of " + scope.name());
    }
    return line().gap(1).children(all, none);
  }

  private static String typeName(Item.Kind type) {
    var name = type.name().toLowerCase(Locale.ROOT);
    return Character.toUpperCase(name.charAt(0)) + name.substring(1);
  }

  private static String plural(Item.Kind type) {
    return type == null ? ALL : typeName(type) + "s";
  }

  private static Symbol symbol(Item.Kind type) {
    return switch (type) {
      case null -> Symbol.DATABASE;
      case TABLE -> Symbol.TABLE;
      case SEQUENCE -> Symbol.NUMBER_SYMBOL;
      case VIEW -> Symbol.EYE;
      case FUNCTION -> Symbol.MATH_FORMULA;
      case PROCEDURE -> Symbol.BRACES;
      case TRIGGER -> Symbol.FLASH;
    };
  }

  private El category(Item.Kind type, int count) {
    var t = Theme.CURRENT.get();
    boolean on = kind == type;
    var name = plural(type);
    var option = line()
        .key(name)
        .role("option")
        .label(name)
        .selected(on)
        .h(ROW)
        .shrink(0)
        .gap(10)
        .padding(0, 14, 0, on ? 11 : 14)
        .fill(on ? tint(t) : t.surface().panel())
        .border(0, 0, 0, on ? 3 : 0, t.accent().edge())
        .focusable()
        .focusRing(t.accent().edge())
        .cursor(Cursor.POINTER)
        .onPress(() -> kind = type)
        .children(
            icon(symbol(type), on ? Icon.Variant.ACCENT : Icon.Variant.MUTED, 17),
            shortName(on ? label(Label.Variant.STRONG, name) : label(name), name)
                .grow(1),
            note(number(count)));
    if (!on) option.whenHovered(e -> e.fill(t.surface().hover()));
    return option;
  }

  private sealed interface Line {}

  private record Heading(Container schema, List<Listed> entries) implements Line {}

  private record Entry(Listed listed) implements Line {}

  private record Filter(String name, Item.Kind type, boolean selected) {}

  // A database export can contain identically named objects from several schemas.
  private static List<Line> lines(List<Listed> shown) {
    var lines = new ArrayList<Line>();
    Heading group = null;
    for (var listed : shown) {
      var scope = listed.item().container();
      if (group == null || !group.schema().equals(scope)) {
        group = new Heading(scope, new ArrayList<>());
        lines.add(group);
      }
      group.entries().add(listed);
      lines.add(new Entry(listed));
    }
    return lines;
  }

  private El table(List<Listed> shown, boolean schemas, boolean empty) {
    var t = Theme.CURRENT.get();
    var header = columns(
            label(Label.Variant.STRONG, "Object").fontSize(13), "Type", "Est. rows", "Size")
        .fill(t.surface().band())
        .shrink(0);
    var table = col().minSize(0, 0).grow(1).child(header);
    if (shown.isEmpty()) {
      return table.child(col()
          .grow(1)
          .center()
          .child(note(empty ? "Nothing to export." : "No matching objects.")));
    }
    var lines = schemas ? lines(shown) : List.<Line>of();
    var list = col()
        .key("export-objects")
        .role("list")
        .label("Objects")
        .minSize(0, 0)
        .grow(1)
        .scrollbars(t.scrollbars())
        .rows(
            schemas ? lines.size() : shown.size(),
            ROW,
            i -> schemas ? entry(lines.get(i), i) : objectRow(shown.get(i), i))
        .reveal(new Filter(filter, kind, selectedOnly), 0, 0, 0, ROW);
    return table.child(list);
  }

  private El entry(Line value, int index) {
    var t = Theme.CURRENT.get();
    if (value instanceof Heading(var schema, var entries)) {
      return line()
          .h(ROW)
          .padding(0, 10, 0, 16)
          .fill(t.surface().band())
          .children(
              shortName(label(Label.Variant.STRONG, schema.name()), schema.name())
                  .grow(1),
              actions(entries, schema));
    }
    return objectRow(((Entry) value).listed(), index);
  }

  private El objectRow(Listed listed, int index) {
    var t = Theme.CURRENT.get();
    var item = listed.item();
    String name = item.shown();
    var box = checkbox(checked(listed), () -> toggle(item))
        .label(name)
        .child(shortName(label(name), name))
        .minSize(0, 0);
    String rows = listed.rows().isPresent() ? number(listed.rows().getAsLong()) : "—";
    String size = listed.bytes().isPresent() ? Format.BYTES.text(listed.bytes().getAsLong()) : "—";
    return columns(box, typeName(item.kind()), rows, size)
        .key("line-" + index)
        .role("listitem")
        .whenHovered(e -> e.fill(t.surface().hover()));
  }

  private static El columns(El name, String type, String rows, String size) {
    return line()
        .h(ROW)
        .padding(0, 18, 0, 16)
        .gap(12)
        .border(0, 0, 1, 0, Theme.CURRENT.get().border().subtle())
        .children(
            name.grow(1),
            note(type).w(85).shrink(0),
            note(rows).w(86).shrink(0).textAlign(Style.Align.END),
            note(size).w(68).shrink(0).textAlign(Style.Align.END));
  }
}
