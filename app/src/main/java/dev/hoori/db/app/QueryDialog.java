package dev.hoori.db.app;

import static com.rethinkj.ui.El.col;
import static com.rethinkj.ui.kit.Button.Variant.PRIMARY;
import static com.rethinkj.ui.kit.Button.Variant.SECONDARY;
import static com.rethinkj.ui.kit.Button.button;
import static com.rethinkj.ui.kit.Label.label;

import com.rethinkj.ui.El;
import com.rethinkj.ui.kit.Button;
import com.rethinkj.ui.kit.Dialog;
import com.rethinkj.ui.kit.Form;
import com.rethinkj.ui.kit.Label;
import com.rethinkj.ui.kit.Prop;
import com.rethinkj.ui.kit.Segmented;
import com.rethinkj.ui.kit.TextField;
import com.rethinkj.ui.kit.Theme;
import dev.hoori.db.core.connection.Workspace;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * The dialog of a workspace query or ER diagram: the name and language of a new query, saving a
 * console's text or an ER diagram to the workspace, renaming one, or the question before deleting
 * one.
 */
final class QueryDialog {

  enum Kind {
    CREATE,
    SAVE,
    RENAME,
    DELETE,
    SAVE_DIAGRAM,
    RENAME_DIAGRAM,
    DELETE_DIAGRAM
  }

  final Kind kind;
  // For CREATE/SAVE: the folder it goes into, or null for the top. For RENAME/DELETE: the entry id.
  final UUID target;
  final String text;
  final Consumer<String> onSave;
  String name;
  Workspace.Language language;

  private QueryDialog(
      Kind kind,
      UUID target,
      String name,
      String text,
      Workspace.Language language,
      Consumer<String> onSave) {
    this.kind = kind;
    this.target = target;
    this.name = name;
    this.text = text;
    this.language = language;
    this.onSave = onSave;
  }

  static QueryDialog create(UUID in, Workspace.Language language) {
    return new QueryDialog(Kind.CREATE, in, "", "", language, null);
  }

  static QueryDialog save(UUID in, String text, Workspace.Language language) {
    var first = first(text);
    var suggested = first.length() > 60 ? first.substring(0, 60) : first;
    return new QueryDialog(Kind.SAVE, in, suggested, text, language, null);
  }

  static QueryDialog rename(UUID query, String name) {
    return new QueryDialog(Kind.RENAME, query, name, "", Workspace.Language.SQL, null);
  }

  static QueryDialog delete(UUID query, String name) {
    return new QueryDialog(Kind.DELETE, query, name, "", Workspace.Language.SQL, null);
  }

  static QueryDialog saveDiagram(String suggested, Consumer<String> onSave) {
    return new QueryDialog(Kind.SAVE_DIAGRAM, null, suggested, "", Workspace.Language.SQL, onSave);
  }

  static QueryDialog renameDiagram(UUID diagram, String name) {
    return new QueryDialog(Kind.RENAME_DIAGRAM, diagram, name, "", Workspace.Language.SQL, null);
  }

  static QueryDialog deleteDiagram(UUID diagram, String name) {
    return new QueryDialog(Kind.DELETE_DIAGRAM, diagram, name, "", Workspace.Language.SQL, null);
  }

  static String languageLabel(Workspace.Language language) {
    return switch (language) {
      case SQL -> "SQL";
      case SHELL -> "MongoDB";
    };
  }

  static String first(String text) {
    return text.strip().lines().findFirst().orElse("");
  }

  El view(State s) {
    return kind == Kind.DELETE || kind == Kind.DELETE_DIAGRAM ? deleting(s) : naming(s);
  }

  private El naming(State s) {
    Theme t = Theme.CURRENT.get();
    Runnable close = () -> s.dialogs.queryDialog = null;
    Runnable done = null;
    if (!name.isBlank()) {
      done = switch (kind) {
        case CREATE -> () -> s.createQuery(target, name.strip(), language);
        case SAVE -> () -> s.createSavedQuery(target, name.strip(), text, language);
        case RENAME -> () -> s.renameQuery(target, name.strip());
        case SAVE_DIAGRAM ->
          () -> {
            s.dialogs.queryDialog = null;
            onSave.accept(name.strip());
          };
        case RENAME_DIAGRAM -> () -> s.renameDiagram(target, name.strip());
        case DELETE, DELETE_DIAGRAM -> null;
      };
    }
    String title = switch (kind) {
      case CREATE -> "New query";
      case SAVE, SAVE_DIAGRAM -> "Save to workspace";
      case RENAME -> "Rename query";
      case RENAME_DIAGRAM -> "Rename ER diagram";
      case DELETE, DELETE_DIAGRAM -> "";
    };
    String action = switch (kind) {
      case CREATE -> "Create";
      case SAVE, SAVE_DIAGRAM -> "Save";
      case RENAME, RENAME_DIAGRAM -> "Rename";
      case DELETE, DELETE_DIAGRAM -> "";
    };
    El ok = button(PRIMARY, action, done);
    El field = TextField.textField(Prop.of(() -> name, v -> name = v))
        .key("query-name")
        .label("Name")
        .wFull();
    El body = switch (kind) {
      case CREATE -> {
        El lang = Segmented.segmented(
                List.of(Workspace.Language.values()),
                language,
                QueryDialog::languageLabel,
                l -> language = l)
            .key("query-language")
            .label("Language");
        yield col()
            .w(t.size().field())
            .child(Form.form(
                Form.Labels.ABOVE,
                Form.field("Name", field).required(),
                Form.field("Language", lang)));
      }
      case SAVE ->
        col()
            .w(ConnectionDialog.width())
            .gap(t.space().m())
            .child(Form.form(Form.Labels.ABOVE, Form.field("Name", field).required()))
            .child(label(Label.Variant.MUTED, first(text)).ellipsis().key("query-preview"));
      case RENAME, SAVE_DIAGRAM, RENAME_DIAGRAM, DELETE, DELETE_DIAGRAM ->
        col()
            .w(t.size().field())
            .child(Form.form(Form.Labels.ABOVE, Form.field("Name", field).required()));
    };
    return Dialog.dialog(title, body, List.of(button(SECONDARY, "Cancel", close), ok), ok, close);
  }

  private El deleting(State s) {
    Theme t = Theme.CURRENT.get();
    boolean diagram = kind == Kind.DELETE_DIAGRAM;
    Runnable close = () -> {
      if (!diagram) {
        s.guard.drop(State.deleteQueryAct(target));
      }
      s.dialogs.queryDialog = null;
    };
    El delete = button(
        PRIMARY,
        "Delete",
        diagram ? () -> s.deleteDiagram(target) : () -> s.deleteQuery(target),
        Button.options().tone(Button.Tone.DANGER));
    boolean hasTab = diagram ? s.diagramTab(target) != null : s.queryTab(target) != null;
    El content = col()
        .gap(t.space().m())
        .child(label((diagram ? "Delete the ER diagram " : "Delete the query ") + name + "?"))
        .child(hasTab ? label(Label.Variant.MUTED, "Its open tab closes.") : null);
    return Dialog.dialog(
        diagram ? "Delete ER diagram" : "Delete query",
        content,
        List.of(button(SECONDARY, "Cancel", close), delete),
        close);
  }
}
