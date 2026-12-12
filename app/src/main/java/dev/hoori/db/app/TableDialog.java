package dev.hoori.db.app;

import static com.rethinkj.ui.El.col;
import static com.rethinkj.ui.El.row;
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
import com.rethinkj.ui.kit.Checkbox;
import com.rethinkj.ui.kit.Dialog;
import com.rethinkj.ui.kit.Group;
import com.rethinkj.ui.kit.Icon;
import com.rethinkj.ui.kit.Label;
import com.rethinkj.ui.kit.NavList;
import com.rethinkj.ui.kit.Progress;
import com.rethinkj.ui.kit.Segmented;
import com.rethinkj.ui.kit.Symbol;
import com.rethinkj.ui.kit.Theme;
import com.rethinkj.ui.kit.Toggle;
import com.rethinkj.ui.kit.Tooltip;
import dev.hoori.db.app.TableColumns.Draft;
import dev.hoori.db.core.catalog.Schema;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.connection.ConnectionProfile;
import dev.hoori.db.core.definition.TableChange;
import dev.hoori.db.core.definition.TableChange.Edit;
import dev.hoori.db.core.definition.TableDefinition;
import dev.hoori.db.core.query.QueryException;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** A table's column drafts and the read-only preview of what will run on its own session. */
final class TableDialog {
  private static final String PREVIEW_TITLE = "Review DDL";
  private static final String SHOW_SQL = "Show SQL";
  private static final String CANCEL = "Cancel";
  final UUID id;
  private final ConnectionProfile profile;
  private final Table table;
  private final Live.Session session;
  private TableDefinition definition;
  private TableColumns columnPage;
  private CodeEditor.State inlineSql;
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
    columnPage = new TableColumns(read, () -> problem = null);
    keys = new TableKeys(
        read,
        columnPage.drafts,
        session.lane(),
        text -> problem = text == null ? null : CatalogTree.words(s.catalog.live(id), text));
  }

  private int changed() {
    if (columnPage == null) return 0;
    return (int) columnPage.drafts.stream().filter(d -> d.edit().changed()).count() + keys.count();
  }

  private TableChange change() {
    return new TableChange(
        definition, columnPage.drafts.stream().map(Draft::edit).toList(), keys.edits());
  }

  private void preview() {
    try {
      preview = change();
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
    var target =
        State.name(profile) + "  ·  " + profile.provider().displayName() + "  ·  " + database;
    var name = schema + table.name();
    var content = col().w(t.size().control() * 28).gap(t.space().l());
    content.style().maxWidth = Len.percent(1);
    if (preview != null) {
      content.child(
          label(Label.Variant.MUTED, target + " / " + name).wrapText().key("table-target"));
    }
    if (problem != null) {
      content.child(Callout.callout(Callout.Kind.DANGER, problem).key("table-problem"));
    }
    if (preview != null) return review(s, content, t);
    return edit(s, content, t, name, target);
  }

  private El edit(State s, El content, Theme t, String name, String target) {
    Runnable cancel = () -> {
      if (!askDiscard(s, null)) close(s);
    };
    var window = s.app.windows().of(s.app);
    boolean narrow = window != null && window.width() < 28 * t.size().control();
    int count = changed();
    editContent(s, content, t, narrow, count);
    var go = button(PRIMARY, Symbol.ARROW_RIGHT, PREVIEW_TITLE, count == 0 ? null : this::preview)
        .key("table-preview");
    var info = Tooltip.whenShortened(
        label(Label.Variant.SMALL, target)
            .key("table-target")
            .ellipsis()
            .maxSize(t.size().control() * (narrow ? 6 : 12), t.size().control()),
        target);
    var mark =
        Icon.icon(Symbol.TABLE, Icon.Variant.ACCENT, t.size().icon() + t.space().s());
    var options = Dialog.options()
        .leading(row()
            .center()
            .size(t.size().control(), t.size().control())
            .radius(t.radius().medium())
            .fill(t.surface().navigation())
            .child(mark))
        .trailing(info, Button.close(cancel))
        .start(
            label(Label.Variant.MUTED, summary(count)),
            narrow && keys != null
                ? Toggle.toggle(inlineSql != null, SHOW_SQL, this::toggleSql).key("show-sql")
                : null);
    return Dialog.dialog(
            "Edit table  /  " + name,
            content,
            List.of(button(SECONDARY, CANCEL, cancel).key("table-cancel"), go),
            cancel,
            options)
        .key("edit-table");
  }

  private void editContent(State s, El content, Theme t, boolean narrow, int count) {
    if (keys != null) {
      float sqlHeight = t.size().control() * (narrow ? 2 : 3);
      var body = page == TableKeys.Page.COLUMNS
          ? columnPage.view(t, listHeight(s, t, narrow, sqlHeight))
          : keys.view(s, page, t);
      if (narrow) {
        content.children(sections(t), body);
      } else {
        content.child(row()
            .gap(t.space().xl())
            .children(sidebar(t), body.grow(1).minSize(0, 0).basis(0)));
      }
      if (inlineSql != null) content.child(draftSql(s, t, count).h(sqlHeight));
    } else if (problem == null) {
      content.child(
          row().gap(t.space().m()).child(Progress.spinner()).child(label("Reading columns…")));
    }
  }

  // Reserve the fixed head, buttons and toolbars so that the columns scroll inside the dialog.
  private float listHeight(State s, Theme t, boolean narrow, float sqlHeight) {
    var unit = t.size().control();
    var normal = 11 * unit + t.space().l();
    var window = s.app.windows().of(s.app);
    if (window == null) return normal;
    var toolbar = unit + t.space().l();
    var reserved = 4 * t.space().xl() + 2 * t.size().stroke() + (narrow ? 4 : 3) * toolbar;
    if (inlineSql != null) reserved += sqlHeight + t.space().l();
    return Math.clamp(window.height() - reserved, unit * 3, normal);
  }

  private void toggleSql() {
    inlineSql = inlineSql == null ? new CodeEditor.State().readOnly(true) : null;
  }

  private El sidebar(Theme t) {
    var pages = List.of(TableKeys.Page.values());
    var items = pages.stream()
        .map(p -> NavList.item(p.icon, p.title).trailing(countBadge(p)))
        .toList();
    var list = NavList.navList(items, page.ordinal(), i -> page = pages.get(i))
        .key("table-sections")
        .grow(1);
    var toggle = Group.switchRow(Symbol.CODE, SHOW_SQL, null, inlineSql != null, this::toggleSql)
        .key("show-sql");
    return col()
        .w(t.size().control() * 6.5f)
        .padding(t.space().s())
        .fill(t.surface().panel())
        .radius(t.radius().medium())
        .children(list, toggle);
  }

  private El countBadge(TableKeys.Page section) {
    var kind = section == page ? Badge.Kind.ACCENT : Badge.Kind.NEUTRAL;
    return Badge.badge(kind, Long.toString(keys.size(section)));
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
      choice.gap(t.space().s()).child(countBadge(sections.next()));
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

  private El copySql(State s, String sql) {
    return button(SECONDARY, Symbol.COPY, "Copy SQL", () -> s.app.clipboard().write(sql))
        .key("copy-ddl");
  }

  private El sqlView(State s, String sql, CodeEditor.State state, String key) {
    return CodeEditor.embedded(
        CodeEditor.codeEditor(s.app, sql, state, Syntax.of(profile.provider()), null)
            .key(key)
            .label("DDL preview"));
  }

  private El draftSql(State s, Theme t, int count) {
    if (count == 0) return sqlHint("Make a change to see its SQL.");
    try {
      var sql = change().sql();
      return row()
          .align(Style.Align.CENTER)
          .gap(t.space().m())
          .children(sqlView(s, sql, inlineSql, "draft-ddl").hFull().w(0).grow(1), copySql(s, sql));
    } catch (IllegalArgumentException e) {
      return sqlHint(e.getMessage());
    }
  }

  private static El sqlHint(String message) {
    return col().scroll().child(label(Label.Variant.MUTED, message).wrapText());
  }

  private El review(State s, El content, Theme t) {
    var sql = preview.sql();
    content.child(
        heading(summary(preview.changes().size() + preview.keys().size()), copySql(s, sql)));
    content.child(sqlView(s, sql, editor, "table-ddl")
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
