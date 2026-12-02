package dev.hoori.db.app;

import static com.rethinkj.ui.El.col;
import static com.rethinkj.ui.El.row;
import static com.rethinkj.ui.kit.Button.Variant.SECONDARY;
import static com.rethinkj.ui.kit.Button.button;

import com.rethinkj.ui.App;
import com.rethinkj.ui.El;
import com.rethinkj.ui.FileDialog;
import com.rethinkj.ui.Style;
import com.rethinkj.ui.Work;
import com.rethinkj.ui.editor.CodeEditor;
import com.rethinkj.ui.javascript.TypeScript;
import com.rethinkj.ui.kit.Button;
import com.rethinkj.ui.kit.Callout;
import com.rethinkj.ui.kit.Card;
import com.rethinkj.ui.kit.Checkbox;
import com.rethinkj.ui.kit.Divider;
import com.rethinkj.ui.kit.EmptyState;
import com.rethinkj.ui.kit.Label;
import com.rethinkj.ui.kit.Menu;
import com.rethinkj.ui.kit.Progress;
import com.rethinkj.ui.kit.Segmented;
import com.rethinkj.ui.kit.Select;
import com.rethinkj.ui.kit.Symbol;
import com.rethinkj.ui.kit.Theme;
import dev.hoori.db.core.catalog.Container;
import dev.hoori.db.core.catalog.Schema;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.connect.ConnectionException;
import dev.hoori.db.core.query.QueryException;
import dev.hoori.db.core.types.TableType;
import dev.hoori.db.core.types.TypeScript.BigIntegers;
import dev.hoori.db.core.types.TypeScript.Decimals;
import dev.hoori.db.core.types.TypeScript.Form;
import dev.hoori.db.core.types.TypeScript.Moments;
import dev.hoori.db.core.types.TypeScript.Nullable;
import dev.hoori.db.core.types.TypeScript.Options;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * The TypeScript declarations of a schema's tables and views, or of a database's where the server
 * has no schemas, or of one table or view: read on a session of the tab's own, read-only at the
 * server as the tree's, written as the connection's options say, which apply at once and are kept
 * for it, and shown in TypeScript's colors to copy or to save as a {@code .ts} file.
 */
final class TypesTab implements Tab {

  static final String TITLE = "TypeScript types";

  // The names of TypeScript's types that the options offer.
  private static final String NUMBER_TYPE = "number";
  private static final String STRING_TYPE = "string";

  static final List<Form> FORMS = List.of(Form.values());
  static final List<Nullable> NULLABLES = List.of(Nullable.values());
  static final List<BigIntegers> BIG_INTEGERS = List.of(BigIntegers.values());
  static final List<Decimals> DECIMALS = List.of(Decimals.values());
  static final List<Moments> MOMENTS = List.of(Moments.values());

  /** Why a call failed: a title and what the server said. */
  record Problem(String title, String text) {}

  final UUID id;
  final Container container;
  final Optional<Table> table; // the one table or view, or empty for all of the container's

  List<TableType> found; // what was read, or null before it was
  Lane.Asked asked; // the read under way, or null
  Problem problem; // why the last read or save failed, or null
  private String text = ""; // the declarations of what was read, as the options say
  private Options written; // the options the text was written with, or null before it was
  final CodeEditor.State editor = new CodeEditor.State().readOnly(true);
  private final Menu.State nullableMenu = new Menu.State();
  private final Menu.State bigIntegersMenu = new Menu.State();
  private final Menu.State decimalsMenu = new Menu.State();
  private final Menu.State momentsMenu = new Menu.State();

  Path file; // where it was last saved, or null
  Path replacing; // the file .ts was added to, which exists and waits to be let replace, or null
  private Work saving; // the save, or the look for the file, under way
  String said; // what the tab says for a while in its status line, or null
  private int says;

  private Lane lane; // the tab's own session, or null while it has none
  private char[] password; // a copy, for masking it in what the server says; wiped as it ends
  private boolean closed;
  private final State state; // for close, which is called without one

  TypesTab(State state, UUID id, Container container, Optional<Table> table) {
    this.state = state;
    this.id = id;
    this.container = container;
    this.table = table;
  }

  /** Whether it shows the declarations of this container, or of this table or view of it. */
  boolean of(UUID id, Container container, Optional<Table> table) {
    return this.id.equals(id) && this.container.equals(container) && this.table.equals(table);
  }

  /** What it declares as its name tells it: the schema with its database, or the table. */
  String place() {
    return table.map(Table::name).orElseGet(() -> switch (container) {
      case Schema x -> x.database().name() + "." + x.name();
      default -> container.name();
    });
  }

  /** Whether a read is under way. */
  boolean busy() {
    return asked != null;
  }

  // The session

  /** The tab's session, opened where it has none; empty while the tree's connection is closed. */
  private Optional<Lane> lane(State s) {
    if (lane != null && lane.broken()) {
      closeSession(s);
    }
    if (lane == null && !closed) {
      var session = s.catalog.browsingSession(s, id, container.database().name());
      if (session == null) {
        return Optional.empty();
      }
      password = session.password();
      lane = session.lane();
    }
    return Optional.ofNullable(lane);
  }

  // Handlers

  /** Reads the tables and views anew, with their columns' types. */
  void read(State s) {
    if (asked != null) {
      return;
    }
    // Where it has no session, the note says that it is not connected.
    lane(s).ifPresent(session -> {
      problem = null;
      var of = container;
      var named = table.map(Table::name);
      asked = session.ask(
          s.app,
          "read the types of " + place(),
          Lane.Priority.VIEW,
          link -> link.types(of, named),
          got -> {
            asked = null;
            found = got;
            written = null;
          },
          error -> failed(s, error, "The types could not be read"));
    });
  }

  private void failed(State s, Exception error, String title) {
    asked = null;
    if (error instanceof InterruptedException) {
      return; // cancelled, or its session ended under it
    }
    problem = new Problem(title, detail(error));
    if (lane != null && lane.broken()) {
      closeSession(s); // the next read opens a session anew
    }
  }

  // The server's words, withheld where they hold the password.
  private String detail(Exception error) {
    return ConsoleTab.words(
        password,
        switch (error) {
          case QueryException q -> q.detail().isEmpty() ? q.failure().toString() : q.detail();
          case ConnectionException c -> c.detail().isEmpty() ? c.failure().toString() : c.detail();
          default -> error.getMessage() == null ? error.toString() : error.getMessage();
        });
  }

  /** The declarations as the connection's options write them now; empty before the read. */
  String text(State s) {
    var options = s.keeping.typeOptions(id);
    if (found != null && !options.equals(written)) {
      text = new dev.hoori.db.core.types.TypeScript(options).declare(found);
      written = options;
    }
    return found == null ? "" : text;
  }

  /** Changes how the connection's types are written, in every tab of it, and keeps that. */
  void options(State s, Options options) {
    s.keeping.typeOptions(id, options);
  }

  /** Copy: the declarations go to the clipboard. */
  void copy(State s) {
    if (found == null || found.isEmpty()) {
      return;
    }
    s.app.clipboard().write(text(s));
    say(s, "Copied to the clipboard");
  }

  /** Save as…: opens the system's dialog to choose the file. */
  void save(State s) {
    if (found == null || found.isEmpty() || saving != null) {
      return;
    }
    var suggested = (table.isPresent() ? place() : place().replace('.', '-')) + ".ts";
    var dialog =
        FileDialog.save("Save TypeScript types").fileName(suggested).filter("TypeScript", "ts");
    if (file != null && file.getParent() != null) {
      dialog = dialog.in(file.getParent());
    }
    s.app.fileDialog(
        dialog,
        choice -> {
          if (!choice.cancelled()) {
            chosen(s, choice.path());
          }
        },
        error -> s.tell("The system's file dialog did not open: " + error));
  }

  // The file chosen, with .ts where its name has none: where that file exists, which the system's
  // dialog did not ask about, the save waits until it is let replace it.
  private void chosen(State s, Path path) {
    replacing = null;
    var name = path.getFileName().toString();
    if (name.contains(".")) {
      write(s, path);
      return;
    }
    var named = path.resolveSibling(name + ".ts");
    saving = s.app.background(
        "look for the file to save the types to",
        () -> Files.exists(named),
        exists -> {
          saving = null;
          if (exists) {
            replacing = named;
          } else {
            write(s, named);
          }
        },
        e -> {
          saving = null;
          replacing = named; // asked, as it may exist
        });
  }

  /** Lets the save replace the file .ts was added to. */
  void replace(State s) {
    var named = replacing;
    if (named != null) {
      replacing = null;
      write(s, named);
    }
  }

  // Writes the declarations as they are now into the file, replacing what it held.
  private void write(State s, Path path) {
    var content = text(s);
    problem = null;
    saving = s.app.background(
        "save the types",
        () -> {
          Files.writeString(path, content, StandardCharsets.UTF_8);
          return path;
        },
        done -> {
          saving = null;
          file = done;
          say(s, "Saved as " + done.getFileName());
        },
        error -> {
          saving = null;
          problem = new Problem("The types could not be saved", State.messageOf(error));
        });
  }

  /** Says something in the tab's status line for a while. */
  void say(State s, String text) {
    said = text;
    int at = ++says;
    s.app.after(4, () -> {
      if (says == at) {
        said = null;
      }
    });
  }

  /** Its session ends, as its connection was disconnected or changed; what was read stays. */
  void end(State s) {
    if (asked != null) {
      asked.cancel();
      asked = null;
    }
    closeSession(s);
  }

  private void closeSession(State s) {
    if (lane != null) {
      s.close(lane, id, password, "the types' session");
      lane = null;
      Arrays.fill(password, '\0');
      password = null;
    }
  }

  @Override
  public void close() {
    closed = true;
    if (saving != null) {
      saving.cancel();
      saving = null;
    }
    end(state);
  }

  // The view

  /** The tab's content: its toolbar, its options, the declarations and its status line. */
  El view(State s, App<State> app) {
    Theme t = Theme.CURRENT.get();
    var profile = s.profile(id);
    String where = profile == null ? place() : State.name(profile) + ": " + place();
    boolean ready = found != null && !found.isEmpty();
    El top = Card.toolbar(
        where,
        null,
        button(
                SECONDARY,
                "Refresh",
                asked == null && s.catalog.connected(id) ? () -> read(s) : null,
                Button.options().icon(Symbol.ARROW_CLOCKWISE))
            .key("types-refresh"),
        button(SECONDARY, "Copy", ready ? () -> copy(s) : null, Button.options().icon(Symbol.COPY))
            .key("types-copy"),
        button(
                SECONDARY,
                "Save as…",
                ready && saving == null ? () -> save(s) : null,
                Button.options().icon(Symbol.SAVE))
            .key("types-save"));
    El line = ConnectionColors.line(s.color(id));
    El content = col().grow(1).minSize(0, 0).child(top);
    content.child(Card.filters(options(s, t)).shrink(0));
    content.child(line == null ? Divider.divider() : line);
    El note = note(s);
    if (note != null) {
      content.child(col().padding(t.space().m()).shrink(0).child(note).key("note"));
    }
    content.child(body(s, app, t));
    El count = Label.label(Label.Variant.MUTED, said != null ? said : summary())
        .key("count")
        .ellipsis();
    return content.child(Card.footer(count).key("footer"));
  }

  // How the declarations are written: the connection's options.
  private El options(State s, Theme t) {
    var o = s.keeping.typeOptions(id);
    return row()
        .key("types-options")
        .grow(1)
        .minSize(0, 0)
        .gap(t.space().m())
        .align(Style.Align.CENTER)
        .child(Segmented.segmented(FORMS, o.form(), TypesTab::shown, f -> options(s, o.withForm(f)))
            .key("types-form")
            .label("Declare as"))
        .child(Checkbox.checkbox(o.export(), "export", () -> options(s, o.withExport(!o.export())))
            .key("types-export"))
        .child(choice(
            t,
            "NULL as",
            Select.select(
                NULLABLES,
                o.nullable(),
                TypesTab::shown,
                nullableMenu,
                n -> options(s, o.withNullable(n))),
            "types-nullable"))
        .child(choice(
            t,
            "bigint as",
            Select.select(
                BIG_INTEGERS,
                o.bigIntegers(),
                TypesTab::shown,
                bigIntegersMenu,
                b -> options(s, o.withBigIntegers(b))),
            "types-big-integers"))
        .child(choice(
            t,
            "Decimals as",
            Select.select(
                DECIMALS,
                o.decimals(),
                TypesTab::shown,
                decimalsMenu,
                d -> options(s, o.withDecimals(d))),
            "types-decimals"))
        .child(choice(
            t,
            "Dates as",
            Select.select(
                MOMENTS,
                o.moments(),
                TypesTab::shown,
                momentsMenu,
                m -> options(s, o.withMoments(m))),
            "types-moments"));
  }

  // A choice with its words before it, which also label it.
  private static El choice(Theme t, String words, El select, String key) {
    return row()
        .gap(t.space().s())
        .align(Style.Align.CENTER)
        .child(Label.label(Label.Variant.MUTED, words))
        .child(select.key(key).label(words).w(4 * t.size().control()));
  }

  static String shown(Form form) {
    return switch (form) {
      case INTERFACE -> "interface";
      case TYPE -> "type";
    };
  }

  static String shown(Nullable nullable) {
    return switch (nullable) {
      case UNION -> "| null";
      case OPTIONAL -> "?";
    };
  }

  static String shown(BigIntegers big) {
    return switch (big) {
      case NUMBER -> NUMBER_TYPE;
      case STRING -> STRING_TYPE;
      case BIGINT -> "bigint";
    };
  }

  static String shown(Decimals decimals) {
    return switch (decimals) {
      case NUMBER -> NUMBER_TYPE;
      case STRING -> STRING_TYPE;
    };
  }

  static String shown(Moments moments) {
    return switch (moments) {
      case STRING -> STRING_TYPE;
      case DATE -> "Date";
    };
  }

  /** Why it cannot read, or what failed, with what the user can do; null where nothing did. */
  private El note(State s) {
    if (!s.catalog.connected(id) && found == null) {
      boolean connecting = s.catalog.active(id);
      var lost = s.catalog.lost(id);
      return Callout.callout(
          Callout.Kind.WARNING,
          connecting ? "Connecting…" : "Disconnected",
          lost != null ? CatalogTree.why(lost) : "Its connection is closed.",
          connecting
              ? new El[0]
              : new El[] {button(SECONDARY, "Connect", () -> s.catalog.connect(s, id))});
    }
    if (replacing != null) {
      var name = String.valueOf(replacing.getFileName());
      return Callout.callout(
              Callout.Kind.WARNING,
              name + " exists already",
              "The name chosen had no extension, so .ts was added to it. Saving replaces " + name
                  + ".",
              button(SECONDARY, "Replace it", () -> replace(s)).key("types-replace"),
              button(SECONDARY, "Choose another…", () -> {
                    replacing = null;
                    save(s);
                  })
                  .key("types-choose-another"))
          .key("types-replacing");
    }
    if (problem != null) {
      return Callout.callout(
              Callout.Kind.DANGER,
              problem.title(),
              problem.text(),
              button(SECONDARY, "Dismiss", () -> problem = null))
          .key("problem");
    }
    return null;
  }

  // The declarations, or what is read meanwhile, or that there is nothing to declare.
  private El body(State s, App<State> app, Theme t) {
    if (found == null) {
      if (asked == null) {
        return col().grow(1).key("types-none");
      }
      var reading = "Reading the types of " + place() + "…";
      return col()
          .grow(1)
          .center()
          .gap(t.space().m())
          .role("status")
          .label(reading)
          .key("types-reading")
          .child(Progress.spinner())
          .child(Label.label(Label.Variant.MUTED, reading));
    }
    if (found.isEmpty()) {
      return EmptyState.emptyState(
              Symbol.BRACES, "Nothing to declare", place() + " has no tables or views.", null)
          .key("types-empty");
    }
    return CodeEditor.embedded(CodeEditor.codeEditor(app, text(s), editor, TypeScript.of(), null)
            .key("types-code")
            .label(TITLE))
        .grow(1)
        .minSize(0, 0);
  }

  // How many tables and views are declared, in which language.
  private String summary() {
    if (found == null) {
      return asked != null ? "Reading…" : "";
    }
    long views = found.stream().filter(x -> x.table().kind().view()).count();
    long tables = found.size() - views;
    var parts = new StringBuilder();
    if (tables > 0 || views == 0) {
      parts.append(tables).append(tables == 1 ? " table" : " tables");
    }
    if (views > 0) {
      parts
          .append(parts.isEmpty() ? "" : " and ")
          .append(views)
          .append(views == 1 ? " view" : " views");
    }
    return parts + " · TypeScript";
  }
}
