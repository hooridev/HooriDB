package dev.hoori.db.app;

import static com.rethinkj.ui.El.col;
import static com.rethinkj.ui.El.row;
import static com.rethinkj.ui.kit.Button.Variant.GHOST;
import static com.rethinkj.ui.kit.Button.Variant.PRIMARY;
import static com.rethinkj.ui.kit.Button.Variant.SECONDARY;
import static com.rethinkj.ui.kit.Button.button;
import static com.rethinkj.ui.kit.Label.label;

import com.rethinkj.ui.El;
import com.rethinkj.ui.Len;
import com.rethinkj.ui.Style;
import com.rethinkj.ui.editor.CodeEditor;
import com.rethinkj.ui.kit.Badge;
import com.rethinkj.ui.kit.Button;
import com.rethinkj.ui.kit.Callout;
import com.rethinkj.ui.kit.Card;
import com.rethinkj.ui.kit.Checkbox;
import com.rethinkj.ui.kit.Dialog;
import com.rethinkj.ui.kit.Form;
import com.rethinkj.ui.kit.Label;
import com.rethinkj.ui.kit.NavList;
import com.rethinkj.ui.kit.Progress;
import com.rethinkj.ui.kit.Segmented;
import com.rethinkj.ui.kit.Symbol;
import com.rethinkj.ui.kit.TextField;
import com.rethinkj.ui.kit.Theme;
import com.rethinkj.ui.kit.Tooltip;
import dev.hoori.db.core.catalog.Schema;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.connection.ConnectionProfile;
import dev.hoori.db.core.definition.TableChange;
import dev.hoori.db.core.definition.TableChange.Edit;
import dev.hoori.db.core.definition.TableDefinition;
import dev.hoori.db.core.definition.TableDefinition.Field;
import dev.hoori.db.core.query.QueryException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** A table's column drafts and the read-only preview of what will run on its own session. */
final class TableDialog {
  private static final String PREVIEW_TITLE = "Preview DDL";
  private static final String CANCEL = "Cancel";
  final UUID id;
  private final ConnectionProfile profile;
  private final Table table;
  private final Live.Session session;
  private final List<Draft> columns = new ArrayList<>();
  private TableDefinition definition;
  private int selected;
  private TableKeys keys;
  private TableKeys.Page page = TableKeys.Page.COLUMNS;
  private String problem;
  private TableChange preview;
  private CodeEditor.State editor;
  private boolean confirmed;
  private Lane.Stoppable running;
  private Runnable discard;

  private TableDialog(ConnectionProfile profile, Table table, Live.Session session) {
    this.profile = profile;
    id = profile.id();
    this.table = table;
    this.session = session;
  }

  static void open(State s, UUID id, Table table) {
    var profile = s.profile(id);
    if (profile == null
        || profile.readOnly()
        || profile.provider().keepsDocuments()
        || table.kind() != Table.Kind.TABLE) return;
    var session = s.catalog.session(s, id, table.container().database().name());
    if (session == null) return;
    var dialog = new TableDialog(profile, table, session);
    s.dialogs.table = dialog;
    session
        .lane()
        .ask(
            s.app,
            "read the table definition",
            Lane.Priority.VIEW,
            link -> link.definition(table),
            read -> dialog.loaded(s, read),
            e -> dialog.failed(s, e));
  }

  private void loaded(State s, TableDefinition read) {
    definition = read;
    keys = new TableKeys(
        read,
        columns,
        session.lane(),
        text -> problem = text == null ? null : CatalogTree.words(s.catalog.live(id), text));
    for (var field : read.fields()) columns.add(new Draft(field));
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
      return key() ? Badge.badge(Badge.Kind.WARNING, "PK") : null;
    }
  }

  private void add() {
    columns.add(new Draft(null));
    selected = columns.size() - 1;
    problem = null;
  }

  private void reset(Draft draft) {
    if (draft.original == null) {
      columns.remove(selected);
      selected = Math.max(0, selected - 1);
    } else {
      draft.restore();
    }
    problem = null;
  }

  private int changed() {
    return (int) columns.stream().filter(d -> d.edit().changed()).count()
        + (keys == null ? 0 : keys.count());
  }

  private void preview() {
    try {
      preview =
          new TableChange(definition, columns.stream().map(Draft::edit).toList(), keys.edits());
      editor = new CodeEditor.State().readOnly(true);
      confirmed = false;
      problem = null;
    } catch (IllegalArgumentException e) {
      problem = e.getMessage();
    }
  }

  private void back() {
    if (running == null) {
      preview = null;
      problem = null;
    }
  }

  private String blocked(State s) {
    if (!profile.equals(s.profile(id))
        || !s.catalog.connected(id)
        || session.lane().broken()) {
      return "The connection has changed or closed. Reopen the table editor.";
    }
    if (s.tables(id).stream().anyMatch(tab -> tab.table.equals(table) && tab.atStake())) {
      return "Apply or discard pending row edits before changing this table.";
    }
    return null;
  }

  private boolean drops() {
    return preview.changes().stream().anyMatch(Edit::dropped);
  }

  private void execute(State s) {
    if (running != null
        || preview == null
        || blocked(s) != null
        || drops() && !confirmed
        || !s.guard.lock(s, this, "Changing " + table.name(), Set.of(id))) return;
    var change = preview;
    problem = null;
    running = session
        .lane()
        .askStoppable(
            s.app,
            "change the table",
            Lane.Priority.VIEW,
            link -> {
              link.alter(change);
              return true;
            },
            _ -> applied(s),
            e -> failed(s, e));
  }

  private void applied(State s) {
    running = null;
    close(s);
    s.catalog.tableChanged(s, id, preview);
    s.reloadTable(id, table);
    s.tell(Callout.Kind.SUCCESS, "Updated " + table.name());
  }

  private void failed(State s, Exception e) {
    s.guard.drop(this);
    var detail =
        e instanceof QueryException q && !q.detail().isEmpty() ? q.detail() : e.getMessage();
    problem = CatalogTree.words(s.catalog.live(id), detail == null ? e.toString() : detail);
    if (running != null) {
      if (running.stopped())
        problem = "Execution stopped. Check the table before retrying. " + problem;
      running = null;
      confirmed = false;
      s.catalog.refresh(s, new Node.OfTable(id, table));
    }
  }

  /** The window's close request also gives the draft a chance to stay. */
  boolean askDiscard(State s, Runnable after) {
    if (running != null || changed() == 0) return false;
    discard = () -> {
      close(s);
      if (after != null) after.run();
    };
    return true;
  }

  void close(State s) {
    if (s.dialogs.table != this) return;
    if (running != null) running.stop();
    s.guard.drop(this);
    s.dialogs.table = null;
    session.close(s, "the table editor's session", false);
  }

  El view(State s) {
    if (discard != null) {
      return Dialog.danger(
              "Discard table edits?",
              "Discard the changes to " + table.name() + "?",
              "Discard",
              discard,
              () -> discard = null)
          .key("discard-table");
    }
    var t = Theme.CURRENT.get();
    var database = table.container().database().name();
    var schema = table.container() instanceof Schema owner ? owner.name() + "." : "";
    var target = State.name(profile) + "  ·  " + profile.provider().displayName() + "  ·  "
        + database + " / " + schema + table.name();
    var content = col()
        .w(t.size().control() * 25)
        .gap(t.space().l())
        .child(label(Label.Variant.MUTED, target).wrapText().key("table-target"));
    content.style().maxWidth = Len.percent(1);
    if (problem != null) {
      content.child(Callout.callout(Callout.Kind.DANGER, problem).key("table-problem"));
    }
    if (preview != null) return review(s, content, t);
    return edit(s, content, t);
  }

  private El edit(State s, El content, Theme t) {
    Runnable cancel = () -> {
      if (!askDiscard(s, null)) close(s);
    };
    var count = changed();
    if (keys != null) {
      content.child(sections(t));
      if (page == TableKeys.Page.COLUMNS) {
        var body = row().gap(t.space().xl()).child(columnList(t));
        if (!columns.isEmpty()) body.child(fields(t, columns.get(selected)));
        content.child(body);
      } else {
        content.child(keys.view(s, page, t));
      }
    } else if (problem == null) {
      content.child(
          row().gap(t.space().m()).child(Progress.spinner()).child(label("Reading columns…")));
    }
    var go = button(PRIMARY, PREVIEW_TITLE, count == 0 ? null : this::preview).key("table-preview");
    var options = Dialog.options().start(label(Label.Variant.MUTED, summary(count)));
    return Dialog.dialog(
            "Edit table",
            content,
            List.of(button(SECONDARY, CANCEL, cancel).key("table-cancel"), go),
            cancel,
            options)
        .key("edit-table");
  }

  private El sections(Theme t) {
    var pages = List.of(TableKeys.Page.values());
    var selector = Segmented.segmented(pages, page, p -> p.title, p -> page = p)
        .alignSelf(Style.Align.START)
        .key("table-sections");
    // Keep each badge inside its radio so the whole segment remains one click target.
    var sections = pages.iterator();
    for (var choice : selector.children()) {
      if (!"radio".equals(choice.role())) continue;
      var section = sections.next();
      var kind = section == page ? Badge.Kind.ACCENT : Badge.Kind.NEUTRAL;
      choice.gap(t.space().s()).child(Badge.badge(kind, Long.toString(keys.size(section))));
    }
    return selector;
  }

  private static String summary(int count) {
    return count == 1 ? "1 change" : count + " changes";
  }

  static El heading(String text, El action) {
    return row()
        .align(Style.Align.CENTER)
        .child(label(Label.Variant.STRONG, text).grow(1))
        .child(action);
  }

  private El columnList(Theme t) {
    var unit = t.size().control();
    var list = NavList.navList(
            columns.size(),
            i -> {
              var draft = columns.get(i);
              String name = draft.name.isBlank() ? "New column" : draft.name;
              if (draft.dropped) name = draft.original.column().name();
              var type = label(
                      Label.Variant.SMALL,
                      profile.provider().dialect().catalog().shortType(draft.type))
                  .maxSize(5 * unit, unit)
                  .ellipsis();
              return NavList.item(name)
                  .key("column-" + i)
                  .meta(draft.badge())
                  .trailing(Tooltip.whenShortened(type, draft.type));
            },
            columns.isEmpty() ? -1 : selected,
            i -> selected = i)
        .key("table-columns")
        .grow(1);
    var side = col()
        .w(12 * unit)
        .gap(t.space().m())
        .child(heading(
            "Columns", button(SECONDARY, Symbol.ADD, "Add column", this::add).key("add-column")))
        .child(Card.flush(list).h(unit * 10));
    side.style().maxWidth = Len.percent(0.48f);
    return side;
  }

  private El fields(Theme t, Draft draft) {
    boolean added = draft.original == null;
    boolean fixed = !added && draft.original.fixed();
    boolean types =
        added || !fixed && profile.provider().dialect().tables().changesTypeAndDefault();
    var panel = col().grow(1).minSize(0, 0).gap(t.space().m()).key("fields-" + selected);
    var reset = button(
            GHOST,
            Symbol.ARROW_UNDO,
            added ? "Remove" : "Reset",
            draft.edit().changed() ? () -> reset(draft) : null)
        .key("reset-column");
    panel.child(heading(added ? "New column" : "Edit column", reset));
    if (draft.dropped) {
      return panel
          .child(Callout.callout(
              Callout.Kind.WARNING,
              "Marked for removal",
              draft.original.column().name() + " and its values will be removed."))
          .child(button(SECONDARY, "Undo drop", () -> draft.dropped = false)
              .alignSelf(Style.Align.START));
    }
    panel.child(inputs(draft, types));
    panel.child(Checkbox.checkbox(
            draft.nullable,
            "Allow NULL",
            fixed || draft.key()
                ? null
                : () -> {
                  draft.nullable = !draft.nullable;
                  problem = null;
                })
        .key("column-null"));
    if (!types) {
      panel.child(label(
              Label.Variant.SMALL,
              fixed
                  ? "This column has a server-defined or special definition."
                  : "This database cannot change an existing type or default in place.")
          .wrapText());
    }
    if (!added && !draft.key()) {
      panel.child(button(
              SECONDARY,
              "Drop column",
              () -> {
                draft.dropped = true;
                problem = null;
              },
              Button.options().tone(Button.Tone.DANGER).icon(Symbol.DELETE))
          .alignSelf(Style.Align.START)
          .key("drop-column"));
    }
    return panel;
  }

  private El inputs(Draft draft, boolean types) {
    return Form.form(
        Form.Labels.ABOVE,
        Form.field(
            "Name",
            TextField.textField(draft.name, v -> {
                  draft.name = v;
                  problem = null;
                })
                .key("column-name")
                .autofocus(draft.original == null ? draft : null)
                .wFull()),
        Form.field(
            "Data type",
            TextField.textField(
                    draft.type,
                    types
                        ? v -> {
                          draft.type = v;
                          problem = null;
                        }
                        : null)
                .key("column-type")
                .wFull()),
        Form.field(
            "Default (SQL)",
            TextField.textField(
                    draft.value,
                    "No default",
                    types
                        ? v -> {
                          draft.value = v;
                          problem = null;
                        }
                        : null)
                .key("column-default")
                .wFull()));
  }

  private El review(State s, El content, Theme t) {
    var sql = preview.sql();
    var copy = button(
            SECONDARY, Symbol.COPY, "Copy SQL", () -> s.app.clipboard().write(sql))
        .key("copy-ddl");
    content.child(heading(summary(preview.changes().size() + preview.keys().size()), copy));
    content.child(CodeEditor.embedded(
            CodeEditor.codeEditor(s.app, sql, editor, Syntax.of(profile.provider()), null)
                .key("table-ddl")
                .label("DDL preview"))
        .h(t.size().control() * (preview.keys().isEmpty() ? 6 : 10))
        .wFull());
    boolean danger = drops();
    if (preview.changes().stream().anyMatch(Edit::changesType)) {
      content.child(Callout.callout(
          Callout.Kind.WARNING, "Changing a data type may convert or truncate existing values."));
    }
    if (danger) {
      content.child(Checkbox.checkbox(
              confirmed,
              "I understand that dropping columns permanently deletes their values.",
              running == null ? () -> confirmed = !confirmed : null)
          .key("confirm-drop"));
    }
    var reason = blocked(s);
    if (reason != null) content.child(Callout.callout(Callout.Kind.WARNING, reason));
    if (running != null) {
      return Dialog.dialog(
              "Executing DDL",
              content,
              List.of(button(SECONDARY, "Stop", running.stopped() ? null : running::stop)),
              () -> {
                // The dialog stays until the server answers.
              },
              Dialog.options().start(Progress.spinner()))
          .key("executing-ddl");
    }
    var execute = button(
            PRIMARY,
            "Execute DDL",
            reason == null && (!danger || confirmed) ? () -> execute(s) : null,
            Button.options()
                .tone(danger ? Button.Tone.DANGER : Button.Tone.NEUTRAL)
                .icon(Symbol.PLAY))
        .key("execute-ddl");
    return Dialog.dialog(
            PREVIEW_TITLE,
            content,
            List.of(button(SECONDARY, "Back", this::back).key("table-back"), execute),
            this::back,
            Dialog.options()
                .start(label(
                    Label.Variant.MUTED,
                    preview.transaction() ? "Runs in one transaction" : "Commits immediately")))
        .key("review-table");
  }
}
