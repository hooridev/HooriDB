package dev.hoori.db.app;

import static com.rethinkj.ui.El.col;
import static com.rethinkj.ui.El.row;
import static com.rethinkj.ui.kit.Button.Variant.GHOST;
import static com.rethinkj.ui.kit.Button.Variant.SECONDARY;
import static com.rethinkj.ui.kit.Button.button;
import static com.rethinkj.ui.kit.Icon.icon;
import static com.rethinkj.ui.kit.Label.label;

import com.rethinkj.ui.El;
import com.rethinkj.ui.RowHeights;
import com.rethinkj.ui.Style;
import com.rethinkj.ui.kit.Badge;
import com.rethinkj.ui.kit.Button;
import com.rethinkj.ui.kit.Callout;
import com.rethinkj.ui.kit.Card;
import com.rethinkj.ui.kit.Checkbox;
import com.rethinkj.ui.kit.ComboBox;
import com.rethinkj.ui.kit.Divider;
import com.rethinkj.ui.kit.Form;
import com.rethinkj.ui.kit.Icon;
import com.rethinkj.ui.kit.Label;
import com.rethinkj.ui.kit.NumberField;
import com.rethinkj.ui.kit.Symbol;
import com.rethinkj.ui.kit.TextField;
import com.rethinkj.ui.kit.Theme;
import com.rethinkj.ui.kit.Tooltip;
import dev.hoori.db.core.definition.TableChange.Edit;
import dev.hoori.db.core.definition.TableDefinition;
import dev.hoori.db.core.definition.TableDefinition.Field;
import dev.hoori.db.core.dialect.Dialect;
import dev.hoori.db.core.types.ValueType;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** The columns of the table editor. Filtering and expanding rows leave the drafts in table order. */
final class TableColumns {
  private static final Pattern SIZED = Pattern.compile(
      "(?i)(varchar|character varying|char|character|nvarchar|nchar|binary|varbinary)\\(([1-9][0-9]{0,8})\\)");
  private final Dialect dialect;
  final List<Draft> drafts = new ArrayList<>();
  private final Runnable changed;
  private final Set<String> unique = new LinkedHashSet<>();
  private final List<String> suggestions;
  private final ComboBox.State types = new ComboBox.State();
  private Draft selected;
  private String filter = "";
  private final RowHeights heights = new RowHeights(_ -> 36);

  TableColumns(TableDefinition read, Runnable changed) {
    this.changed = changed;
    dialect = read.provider().dialect();
    var choices = new LinkedHashSet<String>();
    for (var field : read.fields()) {
      drafts.add(new Draft(field));
      choices.add(field.column().type());
    }
    choices.addAll(List.of(
        "text",
        "varchar(255)",
        "integer",
        "bigint",
        "decimal(10,2)",
        "boolean",
        "date",
        "timestamp"));
    suggestions = List.copyOf(choices);
    if (!drafts.isEmpty()) selected = drafts.getFirst();
    for (var index : read.indexes()) {
      if (index.unique()
          && !index.partial()
          && !index.primary()
          && index.columns().size() == 1) {
        unique.add(index.columns().getFirst());
      }
    }
  }

  /** Edits stay with their original column regardless of its new name or the selection. */
  static final class Draft {
    final Field original;
    String name;
    String type;
    String value;
    boolean nullable;
    boolean dropped;

    Draft(Field original) {
      this.original = original;
      restore();
    }

    void restore() {
      dropped = false;
      var edit = original == null ? new Edit(null, "", "text", true, "", false) : Edit.of(original);
      name = edit.name();
      type = edit.type();
      value = edit.defaultSql();
      nullable = edit.nullable();
    }

    Edit edit() {
      var editedType =
          original == null || !type.equals(original.column().type()) ? type.strip() : type;
      var editedValue =
          original == null || !value.equals(original.defaultSql()) ? value.strip() : value;
      return new Edit(original, name, editedType, nullable, editedValue, dropped);
    }

    boolean key() {
      return original != null && original.column().keyPosition() > 0;
    }

    El badge() {
      if (dropped) return Badge.badge(Badge.Kind.DANGER, "Drop");
      if (original == null) return Badge.badge(Badge.Kind.SUCCESS, "New");
      if (edit().changed()) return Badge.badge(Badge.Kind.ACCENT, "Edited");
      return null;
    }
  }

  private void select(Draft draft) {
    types.close();
    selected = draft;
  }

  private void add() {
    filter = "";
    var draft = new Draft(null);
    drafts.add(draft);
    select(draft);
    changed.run();
  }

  private void reset(Draft draft) {
    if (draft.original == null) {
      int index = drafts.indexOf(draft);
      drafts.remove(index);
      select(index > 0 && matches(drafts.get(index - 1)) ? drafts.get(index - 1) : null);
    } else {
      draft.restore();
    }
    changed.run();
  }

  private boolean matches(Draft draft) {
    return draft.name.toLowerCase(Locale.ROOT).contains(filter.strip().toLowerCase(Locale.ROOT));
  }

  El view(Theme t, float height) {
    var search = TextField.searchField(filter, "Filter columns", v -> {
          filter = v;
          if (selected != null && !matches(selected)) select(null);
        })
        .key("column-filter")
        .w(8 * t.size().control());
    var bar = row()
        .align(Style.Align.CENTER)
        .gap(t.space().m())
        .children(
            search,
            El.el().grow(1),
            button(SECONDARY, Symbol.ADD, "Add column", this::add).key("add-column"));
    // Keep an expanded match in view while its name is being edited.
    var visible = filter.isBlank()
        ? drafts
        : drafts.stream().filter(d -> d == selected || matches(d)).toList();
    var list = col().key("table-columns").grow(1).scrollbars(t.scrollbars());
    if (visible.isEmpty()) {
      list.center()
          .child(
              label(Label.Variant.MUTED, drafts.isEmpty() ? "No columns" : "No matching columns"));
    } else {
      list.rows(visible.size(), heights, i -> column(t, visible.get(i), i))
          .revealRow(visible.indexOf(selected));
    }
    return col().gap(t.space().l()).children(bar, Card.flush(list).h(height));
  }

  private El column(Theme t, Draft draft, int index) {
    boolean open = selected == draft;
    String name = draft.name.isBlank() ? "New column" : draft.name;
    if (draft.dropped) name = draft.original.column().name();
    var text =
        Tooltip.whenShortened(label(Label.Variant.STRONG, name).minSize(0, 0).ellipsis(), name);
    var head = row()
        .h(t.size().control() + t.space().m())
        .padding(0, t.space().l())
        .gap(t.space().m())
        .align(Style.Align.CENTER)
        .fill(open ? t.surface().navigation() : t.surface().panel())
        .children(
            icon(
                open ? Symbol.CHEVRON_DOWN : Symbol.CHEVRON_RIGHT,
                open ? Icon.Variant.ACCENT : Icon.Variant.MUTED),
            typeIcon(t, draft.type),
            text,
            keyBadge(draft),
            draft.badge(),
            El.el().grow(1));
    if (open && draft.edit().changesType()) {
      head.children(
          typeName(t, draft.original.column().type(), false),
          icon(Symbol.ARROW_RIGHT, Icon.Variant.MUTED));
    }
    head.children(
        typeName(t, draft.type, open),
        Divider.vertical().margin(t.space().m(), 0, t.space().m(), 0),
        label(Label.Variant.SMALL, draft.nullable ? "NULL" : "NOT NULL")
            .w(t.size().control() * 2.4f)
            .textAlign(Style.Align.END));
    var toggle = Card.pressable(head, name, false, () -> select(open ? null : draft))
        .key("column-" + index)
        .expanded(open)
        .selected(open);
    return col()
        .children(index == 0 ? null : Divider.divider(), toggle, open ? fields(t, draft) : null);
  }

  private El keyBadge(Draft draft) {
    if (draft.key()) return Badge.badge(Badge.Kind.WARNING, "PK");
    if (draft.original != null && unique.contains(draft.original.column().name())) {
      return Badge.badge(Badge.Kind.ACCENT, "Unique");
    }
    return null;
  }

  private El typeName(Theme t, String type, boolean open) {
    return Tooltip.whenShortened(
        label(Label.Variant.MONO, dialect.catalog().shortType(type))
            .fontSize(t.type().small().size())
            .color(open ? t.accent().edge() : t.text().muted())
            .maxSize(t.size().control() * 5, t.size().control())
            .minSize(0, 0)
            .ellipsis(),
        type);
  }

  private El typeIcon(Theme t, String type) {
    return switch (dialect.types().type(type)) {
      case ValueType.Basic.INTEGER,
          ValueType.Basic.BIG_INTEGER,
          ValueType.Basic.DECIMAL,
          ValueType.Basic.FLOAT -> icon(Symbol.NUMBER_SYMBOL).color(t.code().number());
      case ValueType.Basic.DATE, ValueType.Basic.TIME, ValueType.Basic.TIMESTAMP ->
        icon(Symbol.CALENDAR_CLOCK).color(t.code().keyword());
      case ValueType.Basic.TEXT -> icon(Symbol.TEXT_T).color(t.code().string());
      case ValueType.Basic.BOOLEAN -> icon(Symbol.CHECKBOX_CHECKED, Icon.Variant.MUTED);
      default -> icon(Symbol.COLUMN_SINGLE, Icon.Variant.MUTED);
    };
  }

  private void drop(Draft draft, boolean dropped) {
    draft.dropped = dropped;
    changed.run();
  }

  private El fields(Theme t, Draft draft) {
    boolean added = draft.original == null;
    boolean fixed = !added && draft.original.fixed();
    boolean editable = added || !fixed && dialect.tables().changesTypeAndDefault();
    var panel = col()
        .gap(t.space().m())
        .padding(t.space().l())
        .fill(t.surface().band())
        .border(0, 0, 0, t.space().xs(), t.accent().edge());
    var reset = button(
            GHOST,
            Symbol.ARROW_UNDO,
            added ? "Remove" : "Reset",
            draft.edit().changed() ? () -> reset(draft) : null)
        .key("reset-column");
    if (draft.dropped) {
      return panel.children(
          Callout.callout(
              Callout.Kind.WARNING,
              "Marked for removal",
              draft.original.column().name() + " and its values will be removed."),
          row()
              .gap(t.space().m())
              .children(reset, button(SECONDARY, "Undo drop", () -> drop(draft, false))));
    }
    var allowNull = Checkbox.checkbox(
            draft.nullable,
            "Allow NULL",
            fixed || draft.key()
                ? null
                : () -> {
                  draft.nullable = !draft.nullable;
                  changed.run();
                })
        .key("column-null");
    var actions = row()
        .align(Style.Align.CENTER)
        .wrap()
        .gap(t.space().s())
        .children(allowNull, El.el().grow(1), reset);
    if (!added && !draft.key()) {
      actions.child(button(
              GHOST,
              "Drop column",
              () -> drop(draft, true),
              Button.options().tone(Button.Tone.DANGER).icon(Symbol.DELETE))
          .key("drop-column"));
    }
    panel.children(inputs(draft, editable), actions);
    if (!editable) {
      var reason = fixed
          ? "This column has a server-defined or special definition."
          : "This database cannot change an existing type or default in place.";
      panel.child(row()
          .align(Style.Align.CENTER)
          .gap(t.space().m())
          .children(
              icon(Symbol.LOCK_CLOSED, Icon.Variant.MUTED),
              label(Label.Variant.SMALL, reason).wrapText().grow(1)));
    }
    return panel;
  }

  private El inputs(Draft draft, boolean editable) {
    var name = TextField.textField(draft.name, v -> {
          draft.name = v;
          changed.run();
        })
        .key("column-name")
        .autofocus(draft.original == null ? draft : null);
    var sized = SIZED.matcher(draft.type);
    // A typed declaration may continue past the closing parenthesis, e.g. varchar(20)[].
    boolean split = editable && types.text().isEmpty() && sized.matches();
    String base = split ? sized.group(1) : draft.type;
    var type = ComboBox.free(
            base,
            suggestions,
            types,
            editable
                ? v -> {
                  draft.type = v;
                  changed.run();
                }
                : null)
        .key("column-type");
    Form.Field length = null;
    if (split) {
      int size = Integer.parseInt(sized.group(2));
      length = Form.field(
          "Length",
          NumberField.numberField(size, 1, 999_999_999, 1, v -> {
                draft.type = base + "(" + v + ")";
                changed.run();
              })
              .key("column-length")
              .w(102));
    }
    var value = TextField.textField(
            draft.value,
            "No default",
            editable
                ? v -> {
                  draft.value = v;
                  changed.run();
                }
                : null)
        .key("column-default");
    return Form.form(
        Form.Labels.ABOVE,
        Form.row(
            Form.field("Name", name.w(118)).grow(),
            Form.field("Data type", type.w(124)).grow(),
            length,
            Form.field("Default (SQL)", value.w(126)).grow()));
  }
}
