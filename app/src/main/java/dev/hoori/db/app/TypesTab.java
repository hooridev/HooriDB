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
import dev.hoori.db.core.types.CollectionSample;
import dev.hoori.db.core.types.TableType;
import dev.hoori.db.core.types.TypeScript.BigIntegers;
import dev.hoori.db.core.types.TypeScript.Decimals;
import dev.hoori.db.core.types.TypeScript.Form;
import dev.hoori.db.core.types.TypeScript.Moments;
import dev.hoori.db.core.types.TypeScript.Nullable;
import dev.hoori.db.core.types.TypeScript.ObjectIds;
import dev.hoori.db.core.types.TypeScript.Options;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The TypeScript declarations of a schema's tables and views, or of a database's where the server
 * has no schemas, or of one table or view: read on a session of the tab's own, read-only at the
 * server as the tree's, written as the connection's options say, which apply at once and are kept
 * for it, and shown in TypeScript's colors to copy or to save as a {@code .ts} file.
 *
 * <p>On a server of documents, of a database's collections and views or of one of them: their
 * types are inferred from a sample of each one's documents, of the size chosen, which is read a
 * batch at a time, one collection after another, and the declarations grow with each batch, until
 * all are read or Stop keeps what was read.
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
  static final List<ObjectIds> OBJECT_IDS = List.of(ObjectIds.values());

  /** How many documents of each collection its types are inferred from. */
  enum Sample {
    HUNDRED(100),
    THOUSAND(1_000),
    TEN_THOUSAND(10_000),
    HUNDRED_THOUSAND(100_000),
    ALL(0);

    private final long documents;

    Sample(long documents) {
      this.documents = documents;
    }

    /** The number of documents, or none for all of them. */
    OptionalLong size() {
      return documents == 0 ? OptionalLong.empty() : OptionalLong.of(documents);
    }
  }

  static final List<Sample> SAMPLES = List.of(Sample.values());

  private static final String READ_FAILED = "The types could not be read";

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
  private final Menu.State objectIdsMenu = new Menu.State();
  private final Menu.State sampleMenu = new Menu.State();

  // On a server of documents: how many documents of each collection are read, the collections
  // to read in turn and the one read now, the sample of it under way, the types read so far, and
  // how far its sample is.
  Sample sample = Sample.THOUSAND;
  private List<Table> queue; // null while none are read
  private int sampled;
  private Servers.Sampling sampling; // null while no sample is open
  // The sample of this read whose cursor may be open on the server, set on the lane as it opens,
  // so that Stop frees it also where the tab has not taken it yet; a new one for each read.
  private AtomicReference<Servers.Sampling> opened = new AtomicReference<>();
  private final List<TableType> declared = new ArrayList<>();
  CollectionSample.Step step; // of the collection read now, or last; null before one
  boolean stopped; // whether Stop ended the last read before its end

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

  /** Whether it declares collections of documents, whose types it infers from a sample. */
  boolean documents(State s) {
    var profile = s.profile(id);
    return profile != null && Language.of(profile.provider()).documents();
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
      if (documents(s)) {
        sampleAll(s, session);
        return;
      }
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
          error -> failed(s, error, READ_FAILED));
    });
  }

  // Reads the collection, or each of the database's in turn, from a sample of its documents.
  private void sampleAll(State s, Lane session) {
    stopped = false;
    step = null;
    sampling = null;
    opened = new AtomicReference<>();
    declared.clear();
    if (table.isPresent()) {
      begin(s, session, List.of(table.get()));
      return;
    }
    var of = container;
    asked = session.ask(
        s.app,
        "read the collections of " + place(),
        Lane.Priority.VIEW,
        link -> link.tables(of),
        got -> {
          asked = null;
          begin(s, session, got);
        },
        error -> failed(s, error, READ_FAILED));
  }

  private void begin(State s, Lane session, List<Table> collections) {
    sampled = 0;
    if (collections.isEmpty()) {
      queue = null;
      found = List.of();
      written = null;
      return;
    }
    queue = List.copyOf(collections);
    open(s, session);
  }

  // Opens the sample of the collection read now.
  private void open(State s, Lane session) {
    var collection = queue.get(sampled);
    var size = sample.size();
    var holder = opened;
    asked = session.ask(
        s.app,
        "sample the documents of " + collection.name(),
        Lane.Priority.VIEW,
        link -> {
          var got = link.sample(collection, size);
          holder.set(got);
          return got;
        },
        got -> {
          asked = null;
          sampling = got;
          more(s, session);
        },
        error -> failed(s, error, READ_FAILED));
  }

  // Reads the next batch of the sample.
  private void more(State s, Lane session) {
    var open = sampling;
    asked = session.ask(
        s.app,
        "sample the documents of " + queue.get(sampled).name(),
        Lane.Priority.VIEW,
        link -> open.next(CollectionSample.BATCH),
        got -> {
          asked = null;
          took(s, session, got);
        },
        error -> failed(s, error, READ_FAILED));
  }

  // The types grow by what a batch held; then the next batch, or the next collection.
  private void took(State s, Lane session, CollectionSample.Step got) {
    step = got;
    if (declared.size() > sampled) {
      declared.set(sampled, got.type());
    } else {
      declared.add(got.type());
    }
    found = List.copyOf(declared);
    written = null;
    if (!got.done()) {
      more(s, session);
      return;
    }
    sampling = null;
    opened.set(null); // read to its end, which freed its cursor
    if (++sampled < queue.size()) {
      open(s, session);
    } else {
      queue = null;
    }
  }

  /** Stop: ends the read under way, keeping the types read so far, and frees its cursor. */
  void stop(State s) {
    if (asked == null) {
      return;
    }
    asked.cancel();
    asked = null;
    sampling = null;
    queue = null;
    stopped = true;
    // Nothing read yet is not a database without collections: nothing to show, then.
    found = declared.isEmpty() ? null : List.copyOf(declared);
    written = null;
    // On the lane, after the call that was cancelled, whose sample it may have opened all the
    // same, and before what is asked next at the same priority, as a read anew.
    var holder = opened;
    opened = new AtomicReference<>();
    if (lane != null) {
      lane.ask(
          s.app,
          "free the sample's cursor",
          Lane.Priority.VIEW,
          link -> {
            var left = holder.getAndSet(null);
            if (left != null) {
              left.close();
            }
            return true;
          },
          done -> {
            // Freed; what was read stays.
          },
          error -> {
            // The server frees it as the session ends, or after its own timeout.
          });
    }
  }

  /** Samples anew, of the number of documents chosen. */
  void resample(State s, Sample chosen) {
    if (chosen == sample) {
      return;
    }
    sample = chosen;
    if (found != null || asked != null) {
      stop(s);
      read(s);
    }
  }

  private void failed(State s, Exception error, String title) {
    asked = null;
    queue = null;
    sampling = null;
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
      stopped = queue != null;
    }
    queue = null;
    sampling = null; // its cursor goes with the session
    opened = new AtomicReference<>();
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
    El refresh;
    if (asked != null && documents(s)) {
      refresh = button(SECONDARY, "Stop", () -> stop(s), Button.options().icon(Symbol.STOP))
          .key("types-stop");
    } else {
      Runnable reads = asked == null && s.catalog.connected(id) ? () -> read(s) : null;
      refresh = button(SECONDARY, "Refresh", reads, Button.options().icon(Symbol.ARROW_CLOCKWISE))
          .key("types-refresh");
    }
    El top = Card.toolbar(
        where,
        null,
        refresh,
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
    El count = Label.label(Label.Variant.MUTED, said != null ? said : summary(s))
        .key("count")
        .ellipsis();
    El progress = progress(t);
    return content.child(
        (progress == null ? Card.footer(count) : Card.footer(count, progress)).key("footer"));
  }

  // How the declarations are written: the connection's options; on a server of documents, also
  // how ids are written and how many documents are read.
  private El options(State s, Theme t) {
    var o = s.keeping.typeOptions(id);
    El options = writing(s, t, o);
    if (documents(s)) {
      options
          .child(choice(
              t,
              "ObjectId as",
              Select.select(
                  OBJECT_IDS,
                  o.objectIds(),
                  TypesTab::shown,
                  objectIdsMenu,
                  x -> options(s, o.withObjectIds(x))),
              "types-object-ids"))
          .child(choice(
              t,
              "Documents",
              Select.select(SAMPLES, sample, TypesTab::shown, sampleMenu, x -> resample(s, x)),
              "types-sample"));
    }
    return options;
  }

  private El writing(State s, Theme t, Options o) {
    return row()
        .key("types-options")
        .wrap()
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

  static String shown(ObjectIds ids) {
    return switch (ids) {
      case STRING -> STRING_TYPE;
      case OBJECT_ID -> "ObjectId";
    };
  }

  static String shown(Sample sample) {
    return sample == Sample.ALL ? "All" : String.format(Locale.US, "%,d", sample.documents);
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
      var reading =
          (documents(s) ? "Sampling the documents of " : "Reading the types of ") + place() + "…";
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
      var none = documents(s) ? " has no collections." : " has no tables or views.";
      return EmptyState.emptyState(Symbol.BRACES, "Nothing to declare", place() + none, null)
          .key("types-empty");
    }
    return CodeEditor.embedded(CodeEditor.codeEditor(app, text(s), editor, TypeScript.of(), null)
            .key("types-code")
            .label(TITLE))
        .grow(1)
        .minSize(0, 0);
  }

  // How far the sample is: of which collection, and how many of its documents are read.
  private El progress(Theme t) {
    if (asked == null || queue == null) {
      return null;
    }
    var collection = queue.get(sampled).name();
    var what = queue.size() == 1
        ? "Sampling " + collection
        : "Sampling " + collection + " (" + (sampled + 1) + " of " + queue.size() + ")";
    var now = step != null && declared.size() > sampled ? step : null;
    long read = now == null ? 0 : now.read();
    var of = now == null ? sample.size() : now.of();
    double fraction =
        of.isPresent() && of.getAsLong() > 0 ? Math.min(1, (double) read / of.getAsLong()) : 0;
    var detail = of.isPresent()
        ? number(read) + " of " + number(of.getAsLong()) + " documents"
        : number(read) + " documents";
    return Progress.labeled(what, fraction, detail)
        .key("types-progress")
        .w(14 * t.size().control());
  }

  private static String number(long n) {
    return String.format(Locale.US, "%,d", n);
  }

  // How many tables and views, or collections, are declared, in which language.
  private String summary(State s) {
    if (found == null) {
      if (asked != null) {
        return "Reading…";
      }
      return stopped ? "Stopped" : "";
    }
    long views = found.stream().filter(x -> x.table().kind().view()).count();
    long tables = found.size() - views;
    var parts = new ArrayList<String>(2);
    if (tables > 0 || views == 0) {
      parts.add(
          documents(s)
              ? counted(tables, " collection", " collections")
              : counted(tables, " table", " tables"));
    }
    if (views > 0) {
      parts.add(counted(views, " view", " views"));
    }
    return (stopped ? "Stopped · " : "") + String.join(" and ", parts) + " · TypeScript";
  }

  private static String counted(long n, String one, String many) {
    return n + (n == 1 ? one : many);
  }
}
