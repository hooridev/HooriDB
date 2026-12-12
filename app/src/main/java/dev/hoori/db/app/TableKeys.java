package dev.hoori.db.app;

import static com.rethinkj.ui.El.col;
import static com.rethinkj.ui.El.row;
import static com.rethinkj.ui.kit.Button.Variant.GHOST;
import static com.rethinkj.ui.kit.Button.Variant.SECONDARY;
import static com.rethinkj.ui.kit.Button.button;
import static com.rethinkj.ui.kit.Label.label;
import static dev.hoori.db.app.TableDialog.heading;

import com.rethinkj.ui.El;
import com.rethinkj.ui.Len;
import com.rethinkj.ui.Style;
import com.rethinkj.ui.kit.Badge;
import com.rethinkj.ui.kit.Button;
import com.rethinkj.ui.kit.Card;
import com.rethinkj.ui.kit.ComboBox;
import com.rethinkj.ui.kit.Form;
import com.rethinkj.ui.kit.Label;
import com.rethinkj.ui.kit.Menu;
import com.rethinkj.ui.kit.NavList;
import com.rethinkj.ui.kit.Select;
import com.rethinkj.ui.kit.Symbol;
import com.rethinkj.ui.kit.TextField;
import com.rethinkj.ui.kit.Theme;
import dev.hoori.db.app.TableColumns.Draft;
import dev.hoori.db.core.catalog.ForeignKey.Rule;
import dev.hoori.db.core.catalog.Schema;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.definition.TableDefinition;
import dev.hoori.db.core.definition.TableDialect;
import dev.hoori.db.core.definition.TableKey;
import dev.hoori.db.core.definition.TableKey.Kind;
import dev.hoori.db.core.definition.TableKey.Reference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/** The index and constraint pages share an ordered list of column choices. */
final class TableKeys {
  enum Page {
    COLUMNS(Symbol.COLUMN_SINGLE, "Columns", "column", null, ""),
    INDEXES(Symbol.TEXT_BULLET_LIST_LTR, "Indexes", "index", Kind.INDEX, "ix"),
    UNIQUE(Symbol.KEY, "Unique keys", "unique key", Kind.UNIQUE, "uq"),
    FOREIGN(Symbol.LINK, "Foreign keys", "foreign key", Kind.FOREIGN, "fk");

    final Symbol icon;
    final String title;
    final String singular;
    final Kind kind;
    final String prefix;

    Page(Symbol icon, String title, String singular, Kind kind, String prefix) {
      this.icon = icon;
      this.title = title;
      this.singular = singular;
      this.kind = kind;
      this.prefix = prefix;
    }
  }

  private record Existing(Page page, String name, String detail) {}

  private final List<Existing> existing = new ArrayList<>();
  private final List<Key> added = new ArrayList<>();
  private final EnumMap<Page, Integer> selected = new EnumMap<>(Page.class);
  private final List<Draft> columns;
  private final Table table;
  private final TableDialect dialect;
  private final Lane lane;
  private final Consumer<String> problem;
  private List<Table> targets;
  private boolean reading;

  TableKeys(TableDefinition definition, List<Draft> columns, Lane lane, Consumer<String> problem) {
    this.columns = columns;
    this.lane = lane;
    this.problem = problem;
    table = definition.table();
    dialect = definition.provider().dialect().tables();
    for (var index : definition.indexes()) {
      var page = index.unique() && !index.primary() ? Page.UNIQUE : Page.INDEXES;
      var detail = (index.primary() ? "Primary key · " : "") + String.join(", ", index.columns());
      existing.add(new Existing(page, index.name(), detail));
    }
    for (var fk : definition.foreignKeys()) {
      existing.add(new Existing(
          Page.FOREIGN, fk.name(), ForeignKeys.detail(table, fk, false, definition.provider())));
    }
  }

  int count() {
    return added.size();
  }

  long size(Page page) {
    if (page == Page.COLUMNS) return columns.stream().filter(d -> !d.dropped).count();
    return existing.stream().filter(k -> k.page() == page).count()
        + added.stream().filter(k -> k.page == page).count();
  }

  List<TableKey> edits() {
    return added.stream().map(Key::edit).toList();
  }

  // Local choices keep the draft, so a later rename or reset also updates its keys.
  private static final class Pair {
    final ComboBox.State localBox = new ComboBox.State();
    final ComboBox.State targetBox = new ComboBox.State();
    Draft local;
    Draft self;
    String other;
  }

  private final class Key {
    final Page page;
    final List<Pair> pairs = new ArrayList<>();
    final ComboBox.State tables = new ComboBox.State();
    final Menu.State updates = new Menu.State();
    final Menu.State deletes = new Menu.State();
    String custom;
    Table target;
    List<String> remote = List.of();
    Rule update = Rule.NO_ACTION;
    Rule delete = Rule.NO_ACTION;

    Key(Page page) {
      this.page = page;
      pairs.add(new Pair());
    }

    String name() {
      if (custom != null) return custom;
      return page.prefix + "_" + table.name()
          + pairs.stream()
              .filter(p -> p.local != null)
              .map(p -> "_" + p.local.name)
              .collect(Collectors.joining());
    }

    TableKey edit() {
      Reference reference = null;
      if (target != null) {
        reference =
            new Reference(target, pairs.stream().map(this::referenced).toList(), update, delete);
      }
      var names = pairs.stream().map(p -> chosen(p.local)).toList();
      return new TableKey(page.kind, name(), names, reference);
    }

    private String referenced(Pair pair) {
      if (table.equals(target)) return chosen(pair.self);
      return pair.other == null ? "" : pair.other;
    }

    private String chosen(Draft draft) {
      if (draft == null || !columns.contains(draft) || draft.dropped || draft.name.isBlank()) {
        throw new IllegalArgumentException(
            "Select a column for each position in the index or key.");
      }
      return draft.name;
    }

    El targetColumn(Pair pair, List<Draft> available) {
      if (table.equals(target)) {
        return ComboBox.comboBox(available, pair.self, d -> d.name, pair.targetBox, d -> {
          pair.self = d;
          problem.accept(null);
        });
      }
      return ComboBox.comboBox(
          remote,
          pair.other,
          name -> name,
          pair.targetBox,
          remote.isEmpty()
              ? null
              : name -> {
                pair.other = name;
                problem.accept(null);
              });
    }

    void choose(State s, Table choice) {
      target = choice;
      remote = List.of();
      for (var pair : pairs) {
        pair.self = null;
        pair.other = null;
      }
      problem.accept(null);
      if (table.equals(choice)) return;
      lane.ask(
          s.app,
          "read the referenced columns",
          Lane.Priority.VIEW,
          link -> link.columns(choice).stream().map(c -> c.name()).toList(),
          names -> {
            if (choice.equals(target)) remote = names;
          },
          e -> {
            if (choice.equals(target) && added.contains(this)) {
              target = null;
              problem.accept(e.getMessage());
            }
          });
    }
  }

  private void loadTargets(State s) {
    if (targets != null || reading) return;
    reading = true;
    lane.ask(
        s.app,
        "read the referenced tables",
        Lane.Priority.VIEW,
        link -> link.allTables(table.container().database()).stream()
            .filter(t -> t.kind() == Table.Kind.TABLE)
            .toList(),
        tables -> {
          targets = tables;
          reading = false;
        },
        e -> {
          reading = false;
          problem.accept(e.getMessage());
        });
  }

  private boolean inline(Page page) {
    return page == Page.FOREIGN && dialect == TableDialect.FILE;
  }

  private void add(State s, Page page, int index) {
    added.add(new Key(page));
    selected.put(page, index);
    problem.accept(null);
    if (page == Page.FOREIGN) loadTargets(s);
  }

  private void remove(Key key) {
    added.remove(key);
    selected.computeIfPresent(key.page, (_, i) -> Math.max(0, i - 1));
    problem.accept(null);
  }

  El view(State s, Page page, Theme t) {
    var stored = existing.stream().filter(k -> k.page() == page).toList();
    var drafts = added.stream().filter(k -> k.page == page).toList();
    int count = stored.size() + drafts.size();
    int index = selected.getOrDefault(page, 0);
    var unit = t.size().control();
    var add = button(SECONDARY, Symbol.ADD, "Add " + page.singular, () -> add(s, page, count))
        .key("add-key");
    var side = col().w(unit * 10).gap(t.space().m()).child(heading(page.title, add));
    side.style().maxWidth = Len.percent(0.42f);
    var list = NavList.navList(
            count,
            i -> {
              if (i < stored.size()) return NavList.item(stored.get(i).name());
              var name = drafts.get(i - stored.size()).name();
              return NavList.item(name.isBlank() ? "New " + page.singular : name)
                  .meta(Badge.badge(Badge.Kind.SUCCESS, "New"));
            },
            count == 0 ? -1 : index,
            i -> selected.put(page, i))
        .grow(1);
    var body = row().gap(t.space().xl()).key(page.title);
    if (count == 0) {
      return col()
          .gap(t.space().m())
          .h(unit * 11 + t.space().m())
          .align(Style.Align.CENTER)
          .justify(Style.Content.CENTER)
          .child(label(Label.Variant.STRONG, "No " + page.title.toLowerCase(java.util.Locale.ROOT)))
          .child(label(Label.Variant.MUTED, hint(page)).wrapText())
          .child(add);
    }
    body.child(side.child(Card.flush(list).h(unit * 10)));
    if (index < stored.size()) {
      var item = stored.get(index);
      return body.child(col()
          .grow(1)
          .minSize(0, 0)
          .gap(t.space().m())
          .child(label(Label.Variant.STRONG, item.name()).wrapText())
          .child(label(item.detail()).wrapText())
          .child(label(Label.Variant.MUTED, "Existing definition · Read only")));
    }
    return body.child(fields(s, t, drafts.get(index - stored.size())));
  }

  private String hint(Page page) {
    if (inline(page)) return "SQLite can reference another table from a new nullable column.";
    return switch (page) {
      case INDEXES -> "Choose columns in the order the index should use.";
      case UNIQUE -> "Require each combination of selected values to be unique.";
      case FOREIGN -> "Link columns to a key in the referenced table.";
      case COLUMNS -> throw new IllegalArgumentException();
    };
  }

  private El fields(State s, Theme t, Key key) {
    var foreign = key.page == Page.FOREIGN;
    var panel = col()
        .grow(1)
        .minSize(0, 0)
        .gap(t.space().m())
        .key("key-fields-" + added.indexOf(key))
        .child(heading(
            "New " + key.page.singular,
            button(GHOST, Symbol.DELETE, "Remove", () -> remove(key)).key("remove-key")));
    var name = TextField.textField(key.name(), v -> {
          key.custom = v;
          problem.accept(null);
        })
        .key("key-name")
        .wFull();
    panel.child(Form.form(Form.Labels.ABOVE, Form.field("Name", name)));
    if (foreign) panel.child(target(s, key));
    if (inline(key.page)) panel.child(label(Label.Variant.SMALL, hint(key.page)).wrapText());
    var available =
        columns.stream().filter(d -> !d.dropped && !d.name.isBlank()).toList();
    var local =
        inline(key.page) ? available.stream().filter(d -> d.original == null).toList() : available;
    var add = Button.icon(
            SECONDARY,
            Symbol.ADD,
            "Add column to key",
            inline(key.page) || key.pairs.size() >= local.size()
                ? null
                : () -> key.pairs.add(new Pair()))
        .key("add-pair");
    panel.child(heading(foreign ? "Column mapping" : "Columns in order", add));
    for (int i = 0; i < key.pairs.size(); i++) panel.child(pair(t, key, i, local, available));
    if (foreign) panel.child(rules(key));
    return panel;
  }

  private El target(State s, Key key) {
    if (targets == null && !reading) {
      return button(SECONDARY, "Reload tables", () -> loadTargets(s));
    }
    var box = ComboBox.comboBox(
            targets == null ? List.of() : targets,
            key.target,
            TableKeys::path,
            key.tables,
            reading ? null : choice -> key.choose(s, choice))
        .key("key-table")
        .wFull();
    return Form.form(
        Form.Labels.ABOVE, Form.field(reading ? "Reading tables…" : "Referenced table", box));
  }

  private static String path(Table table) {
    return table.container() instanceof Schema schema
        ? schema.name() + "." + table.name()
        : table.name();
  }

  private El pair(Theme t, Key key, int index, List<Draft> local, List<Draft> available) {
    var pair = key.pairs.get(index);
    var line = row()
        .gap(t.space().s())
        .align(Style.Align.CENTER)
        .key("key-position-" + index)
        .child(label(Label.Variant.MUTED, Integer.toString(index + 1)))
        .child(ComboBox.comboBox(
                local,
                pair.local,
                d -> d.name,
                pair.localBox,
                local.isEmpty()
                    ? null
                    : d -> {
                      pair.local = d;
                      problem.accept(null);
                    })
            .key("key-local-" + index)
            .label("Local column")
            .w(0)
            .grow(1));
    if (key.page == Page.FOREIGN) {
      var to = key.targetColumn(pair, available);
      line.child(label(Label.Variant.MUTED, "→"))
          .child(to.key("key-target-" + index).label("Referenced column").w(0).grow(1));
    }
    if (key.pairs.size() > 1) {
      line.child(Button.icon(
              GHOST,
              Symbol.ARROW_UP,
              "Move up",
              index == 0 ? null : () -> Collections.swap(key.pairs, index, index - 1))
          .key("move-up-" + index));
      line.child(Button.icon(GHOST, Symbol.DISMISS, "Remove column from key", () -> {
            key.pairs.remove(pair);
            problem.accept(null);
          })
          .key("remove-pair-" + index));
    }
    return line;
  }

  private El rules(Key key) {
    var choices = dialect == TableDialect.MYSQL_FAMILY
        ? List.of(Rule.NO_ACTION, Rule.RESTRICT, Rule.CASCADE, Rule.SET_NULL)
        : List.of(Rule.values());
    var update = Select.select(
            choices, key.update, TableKeys::rule, key.updates, r -> key.update = r)
        .key("key-update")
        .wFull();
    var delete = Select.select(
            choices, key.delete, TableKeys::rule, key.deletes, r -> key.delete = r)
        .key("key-delete")
        .wFull();
    return Form.form(
        Form.Labels.ABOVE,
        Form.row(
            Form.field("On update", update).grow(),
            Form.field("On delete", delete).grow()));
  }

  private static String rule(Rule rule) {
    return rule.name().replace('_', ' ');
  }
}
