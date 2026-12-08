package dev.hoori.db.app;

import com.rethinkj.ui.App;
import com.rethinkj.ui.El;
import com.rethinkj.ui.Key;
import com.rethinkj.ui.editor.CodeEditor;
import com.rethinkj.ui.kit.Completion;
import com.rethinkj.ui.kit.Markdown;
import com.rethinkj.ui.kit.MarkdownDocument;
import dev.hoori.db.app.Suggestions.Target;
import dev.hoori.db.core.catalog.Column;
import dev.hoori.db.core.catalog.ForeignKey;
import dev.hoori.db.core.catalog.Index;
import dev.hoori.db.core.catalog.Routine;
import dev.hoori.db.core.catalog.Schema;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.document.DocumentSession.SampledPath;
import dev.hoori.db.core.document.ShellHelp;
import dev.hoori.db.core.sql.Checks;
import dev.hoori.db.core.sql.Context;
import dev.hoori.db.core.sql.DataTypes;
import dev.hoori.db.core.sql.Functions;
import dev.hoori.db.core.sql.Hints;
import dev.hoori.db.core.sql.Keywords;
import dev.hoori.db.core.sql.Statements;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Shared SQL editor assistance across consoles, views, and routines: completions with live-updated
 * documentation, hover / Ctrl+Q quick documentation, Ctrl+B / Ctrl+click go-to-table navigation,
 * and client-side live checks. Only the app's thread uses it.
 */
final class SqlAssist {

  private static final String PRIMARY_KEY = " · primary key";
  private static final String DOCUMENTATION = "document a completion";
  private static final String LIVE_LAYER = "live";
  private static final String HINTS_LAYER = "hints";
  private static final String LOOK_UP = "look up the documentation";
  private static final String GO_TO = "look up a declaration";
  // A database's tables, then a table's columns, then what is shown of them.
  private static final int ROUNDS = 3;

  /** One statement slice in an editor's text, with its start offset in the full text. */
  record Slice(int start, int end, String text) {}

  /**
   * The documentation of a completion: of the entry, with what the tree had read of its table on
   * the app's thread, for the kit to render on another thread.
   */
  record Described(
      Completion.Entry entry,
      Target target,
      List<Column> columns,
      List<ForeignKey> keys,
      List<Index> indexes,
      Provider provider) {
    MarkdownDocument of(Completion.Entry asked) {
      if (!asked.equals(entry)) {
        return null;
      }
      return switch (target) {
        case Target.OfTable(var table) -> tableDoc(table, columns, keys, indexes, provider);
        case Target.OfColumn(var column) -> columnDoc(column, keys, provider);
        case Target.OfFunction(var fn) -> functionDoc(fn);
        case Target.OfRoutine(var routine) -> routineDoc(routine);
        case Target.OfDataType(var dataType) -> dataTypeDoc(dataType);
        case Target.OfShell(var entry) -> shellDoc(entry);
      };
    }
  }

  // Of the connection it was looked up on, which may no longer be the editor's when it is opened.
  private sealed interface NavTarget {
    UUID id();

    record OfTable(UUID id, Table table) implements NavTarget {}

    record OfRoutine(UUID id, Routine routine) implements NavTarget {}
  }

  private final Tab owner;
  private final Supplier<UUID> connection;
  private final CodeEditor.State editor;
  final Suggestions suggestions;
  final Completion.State completion = new Completion.State().openAfter(".");
  private final boolean routineBody;
  // Put in off the app's thread, as declarations are looked up there.
  private final Map<String, NavTarget> navigable = new ConcurrentHashMap<>();
  private final Map<String, List<Checks.Finding>> columnFindings = new HashMap<>();
  private Described described;
  // What lookups off the app's thread start from, taken anew where the tree read more or forgot.
  private Object snapshotStamp;
  private Suggestions.Snapshot snapshot;
  // The connection and database whose catalog connection it opened ahead, or null.
  private List<Object> openedAhead;
  // The connection and database its lookups look up in, or null.
  private List<Object> lookingIn;
  private String checkedText;
  private Provider checkedProvider;
  private long checkedCatalog = -1;
  private String checkedDatabase;

  SqlAssist(
      Tab owner,
      Supplier<UUID> connection,
      CodeEditor.State editor,
      Suggestions suggestions,
      boolean routineBody) {
    this.owner = owner;
    this.connection = connection;
    this.editor = editor;
    this.suggestions = suggestions;
    this.routineBody = routineBody;
  }

  /** Wires quick documentation, go-to-table navigation, and live checks on the editor state. */
  void prepare(
      State s,
      Provider provider,
      String database,
      String text,
      boolean navigate,
      boolean checkLive) {
    if (navigate && provider != null) {
      var known = suggestions.known(s, provider, database);
      openAhead(s, known.connection(), database);
      List<Object> in = Arrays.asList(known.connection(), known.named());
      if (!in.equals(lookingIn)) {
        // Lookups in flight are of another connection or database: the kit cancels them with
        // their providers, so that none opens a tab or a popover of it.
        editor.documentation(null).declaration(null);
        lookingIn = in;
      }
      var stamp = known.stamp();
      if (stamp == null || !stamp.equals(snapshotStamp)) {
        snapshotStamp = stamp;
        snapshot = known.snapshot();
      }
      var taken = snapshot;
      var app = s.app;
      editor
          .documentationInBackground(
              LOOK_UP, offset -> waiting(app, taken, at -> documentation(at, text, offset)))
          .declarationInBackground(
              GO_TO, offset -> waiting(app, taken, at -> declaration(at, text, offset)))
          .onOpen(location -> open(s, location));
    } else {
      navigable.clear();
      editor.documentation(null).declaration(null).onOpen(null);
    }
    if (checkLive && provider != null) {
      updateLiveChecks(s, provider, database, text);
    } else {
      clearLiveChecks();
    }
  }

  /**
   * Opens the connection that reads the database's catalog where the tree has not, as on
   * PostgreSQL for a database other than the first connection's, once the editor is on it and the
   * tree lists it, so that its first lookup reads there; once for the database, so that one that
   * fails is not opened anew on each build.
   */
  private void openAhead(State s, UUID id, String database) {
    var live = id == null ? null : s.catalog.live(id);
    if (live == null || database.isEmpty()) {
      return; // the first connection's database, or not connected
    }
    var ahead = List.of(live, database);
    if (!ahead.equals(openedAhead)
        && s.catalog.databases(id).contains(database)
        && s.catalog.lane(s, id, database) != null) {
      openedAhead = ahead;
    }
  }

  /** Wires completions and live-refreshing completion documentation around {@code code}. */
  El complete(
      State s,
      App<State> app,
      Language language,
      Provider provider,
      String database,
      El code,
      boolean standalone) {
    if (!completion.isOpen()) {
      suggestions.forget();
      completion.loading(false);
    }
    completion.openAfter(language.opensCompletion());
    boolean documented = provider != null;
    if (documented) {
      completion.documentation(DOCUMENTATION, described == null ? _ -> null : described::of);
    } else {
      described = null;
      completion.documentation(null, null);
    }
    El completing =
        Completion.completeWithContext(app, code, editor.caret(), completion, context -> {
          if (suppressTrigger(context)) {
            return List.of();
          }
          List<Completion.Entry> entries;
          if (standalone) {
            var slice = slice(context.text(), provider, context.caret(), routineBody);
            entries = suggestions.at(
                s,
                provider,
                database,
                slice.text(),
                context.caret() - slice.start(),
                context.word(),
                slice.start());
          } else {
            entries = suggestions.at(s, language, provider, context.word());
          }
          completion.loading(suggestions.loading(s));
          if (documented) {
            describeHighlighted(s, provider, database);
          }
          return entries;
        });
    if (documented) {
      describeHighlighted(s, provider, database);
    }
    // Control+Space asks anew, with what was read since the list was made.
    return completing.onKeyFirst(k -> {
      if (k.name().equals("Space") && k.modifiers() == Key.CONTROL) {
        suggestions.forget();
      }
      return false;
    });
  }

  /**
   * Suppresses automatic completion on a single {@code :} so only PostgreSQL's {@code ::} cast
   * triggers type completions automatically.
   */
  static boolean suppressTrigger(Completion.Context ctx) {
    if (ctx.trigger() != Completion.Trigger.OPEN_AFTER || !":".equals(ctx.character())) {
      return false;
    }
    int at = ctx.caret();
    return at < 2 || ctx.text().charAt(at - 1) != ':' || ctx.text().charAt(at - 2) != ':';
  }

  /**
   * Closes any open completion list and gives up pending background catalog reads, a lookup's
   * too: the kit cancels its work with its provider, which interrupts the read it waits for.
   */
  void close() {
    completion.close();
    suggestions.close();
    editor.documentation(null).declaration(null);
  }

  /** Resets navigation targets, live checks, documentation and scans (e.g. on target switch). */
  void reset() {
    clearLiveChecks();
    navigable.clear();
    described = null;
    snapshotStamp = null;
    snapshot = null;
    completion.close();
    suggestions.close();
    suggestions.forget();
  }

  private void describeHighlighted(State s, Provider provider, String database) {
    int at = completion.highlight();
    var target = completion.isOpen() ? suggestions.target(at) : null;
    var next =
        target == null ? null : described(s, provider, database, suggestions.entry(at), target);
    boolean changed = !Objects.equals(described, next);
    described = next;
    completion.documentation(DOCUMENTATION, described == null ? _ -> null : described::of);
    if (changed && described != null) {
      completion.refreshDocumentation();
    }
  }

  private Described described(
      State s, Provider provider, String database, Completion.Entry entry, Target target) {
    var known = suggestions.known(s, provider, database);
    return switch (target) {
      case Target.OfTable(var table) ->
        new Described(
            entry,
            target,
            List.copyOf(known.columns(table)),
            List.copyOf(known.foreignKeys(table)),
            List.copyOf(known.indexes(table)),
            provider);
      case Target.OfColumn(var column) ->
        new Described(
            entry,
            target,
            List.of(),
            List.copyOf(known.foreignKeys(column.table())),
            List.of(),
            provider);
      case Target.OfFunction _, Target.OfRoutine _, Target.OfDataType _, Target.OfShell _ ->
        new Described(entry, target, List.of(), List.of(), List.of(), provider);
    };
  }

  private void updateLiveChecks(State s, Provider provider, String database, String text) {
    var id = connection.get();
    var live = id == null ? null : s.catalog.live(id);
    // The levels read, each by its identity: columns arriving turn a Reading into a Read, and
    // columns read anew put a new Read in place of the old one.
    long catalogVersion = live == null
        ? -1
        : (live.forgetting << 32)
            + live.levels.values().stream()
                .filter(CatalogTree.Read.class::isInstance)
                .mapToLong(level -> System.identityHashCode(level) + 1L)
                .sum();
    if (text.equals(checkedText)
        && provider == checkedProvider
        && catalogVersion == checkedCatalog
        && Objects.equals(database, checkedDatabase)) {
      return;
    }
    if (provider != checkedProvider
        || catalogVersion != checkedCatalog
        || !Objects.equals(database, checkedDatabase)
        || columnFindings.size() > 256) {
      columnFindings.clear();
    }
    checkedDatabase = database;
    checkedText = text;
    checkedProvider = provider;
    checkedCatalog = catalogVersion;
    var findings = Checks.check(
        text, provider, ref -> cachedColumns(s, id, live, provider, database, ref), columnFindings);
    if (findings.isEmpty()) {
      editor.noMarkup(LIVE_LAYER);
    } else {
      var diagnostics = findings.stream()
          .map(f -> new CodeEditor.Diagnostic(
              f.start(),
              f.end(),
              f.level() == Checks.Level.ERROR
                  ? CodeEditor.Severity.ERROR
                  : CodeEditor.Severity.WARNING,
              f.message(),
              f.fixes().stream()
                  .map(fix -> new CodeEditor.Fix(fix.label(), fix.from(), fix.to(), fix.text()))
                  .toList()))
          .toList();
      editor.markup(LIVE_LAYER, text, diagnostics);
    }
    var hints = Hints.of(
        text,
        provider,
        (name, argCount) -> cachedRoutineParams(live, provider, database, name, argCount));
    if (hints.isEmpty()) {
      editor.noMarkup(HINTS_LAYER);
    } else {
      var inlay = hints.stream()
          .map(h -> new CodeEditor.InlayHint(h.at(), El.Hint.Affinity.BEFORE, h.label()))
          .toList();
      editor.markup(HINTS_LAYER, text, inlay);
    }
  }

  void clearLiveChecks() {
    if (checkedText != null) {
      editor.noMarkup(LIVE_LAYER);
      editor.noMarkup(HINTS_LAYER);
      checkedText = null;
      checkedProvider = null;
      checkedCatalog = -1;
      checkedDatabase = null;
      columnFindings.clear();
    }
  }

  private static final Routine AMBIGUOUS_ROUTINE =
      new Routine(null, "", "", Routine.Kind.FUNCTION, "", List.of());

  // Looks up parameter names of an already-cached routine matching name and argument count,
  // without starting any background read.
  private static List<String> cachedRoutineParams(
      Live live, Provider provider, String database, String name, int argCount) {
    if (live == null) {
      return List.of();
    }
    boolean exact = provider.dialect().syntax().caseSensitiveNames();
    Routine matched = null;
    for (var entry : live.levels.entrySet()) {
      var found = matchingRoutine(entry, database, name, argCount, exact);
      if (found == AMBIGUOUS_ROUTINE) {
        return List.of();
      }
      if (found != null) {
        if (matched != null) {
          return List.of(); // ambiguous across schemas
        }
        matched = found;
      }
    }
    return matched == null
        ? List.of()
        : matched.arguments().stream().map(Routine.Parameter::name).toList();
  }

  private static Routine matchingRoutine(
      Map.Entry<Node, CatalogTree.Level> entry,
      String database,
      String name,
      int argCount,
      boolean exact) {
    if (!(entry.getKey() instanceof Node.OfRoutines(var _, var container))
        || !(entry.getValue() instanceof CatalogTree.Read(var children))) {
      return null;
    }
    if (database != null
        && !database.isEmpty()
        && !container.database().name().equalsIgnoreCase(database)) {
      return null;
    }
    Routine matched = null;
    for (var child : children) {
      if (child instanceof Node.OfRoutine(var _, var routine)
          && routineMatches(routine, name, argCount, exact)) {
        if (matched != null) {
          return AMBIGUOUS_ROUTINE;
        }
        matched = routine;
      }
    }
    return matched;
  }

  private static boolean routineMatches(Routine routine, String name, int argCount, boolean exact) {
    boolean sameName = exact ? routine.name().equals(name) : routine.name().equalsIgnoreCase(name);
    return sameName && routine.arguments().size() == argCount;
  }

  // Looks up already-cached columns for a table reference without starting any background read.
  private static List<String> cachedColumns(
      State s, UUID id, Live live, Provider provider, String database, Context.Reference ref) {
    if (live == null || id == null) {
      return List.of();
    }
    boolean exact = provider.dialect().syntax().caseSensitiveNames();
    Table matched = null;
    for (var node : live.levels.keySet()) {
      if (node instanceof Node.OfTable(var _, var table) && refersTo(ref, table, exact, database)) {
        if (matched != null) {
          return List.of(); // ambiguous across multiple cached schemas; do not guess
        }
        matched = table;
      }
    }
    if (matched == null) {
      return List.of();
    }
    var cols = s.catalog.columns(id, matched);
    return cols == null ? List.of() : cols.stream().map(Column::name).toList();
  }

  /** Whether a reference names the table, in the database where one is chosen. */
  private static boolean refersTo(
      Context.Reference ref, Table table, boolean exact, String database) {
    boolean nameMatch =
        exact ? table.name().equals(ref.name()) : table.name().equalsIgnoreCase(ref.name());
    if (!nameMatch) {
      return false;
    }
    if (ref.schema() != null) {
      var container = table.container().name();
      boolean schemaMatch =
          exact ? container.equals(ref.schema()) : container.equalsIgnoreCase(ref.schema());
      if (!schemaMatch) {
        return false;
      }
    }
    // Also a qualified name: another database may have a schema and table of the same names.
    return database == null
        || database.isEmpty()
        || table.container().database().name().equalsIgnoreCase(database);
  }

  /**
   * What a lookup off the app's thread finds in what the tree had read when it began, as {@code
   * lookup} asks it of a copy, and where that lacked a database's tables, a table's columns or a
   * collection's fields, what it finds once it has read them on the connection's lane, which the
   * tree takes too; null while not connected, or where it was given up.
   */
  private <T> T waiting(
      App<State> app, Suggestions.Snapshot from, Function<Suggestions.Known, T> lookup) {
    if (from == null) {
      return null;
    }
    var copy = from.live().copy();
    var failed = new HashSet<Node>(); // not read again within the lookup
    for (int round = 1; ; round++) {
      var known = suggestions.known(from, copy);
      var found = lookup.apply(known);
      try {
        if (round == ROUNDS || !read(app, copy, known, failed)) {
          return found;
        }
      } catch (InterruptedException _) {
        Thread.currentThread().interrupt();
        return null; // asked anew, or the editor or its lane went
      }
    }
  }

  /**
   * Reads what the lookup lacked into the copy, and for the tree; whether it read anything. What
   * fails is left out, and the others read; what it has no lane for, as a database whose
   * connection failed to open ahead ({@link #openAhead}) or a refresh closed, the tree reads for
   * the next lookup, as for completions, opening it anew.
   */
  private static boolean read(App<State> app, Live copy, Suggestions.Known known, Set<Node> failed)
      throws InterruptedException {
    boolean read = false;
    for (var node : known.lacking()) {
      if (!failed.contains(node)) {
        read |= lookUp(app, copy, node, failed, () -> CatalogTree.readInto(copy, node), s -> {
          switch (node) {
            case Node.OfTable t -> s.catalog.scan(s, t);
            case Node.OfDatabase d -> s.catalog.scan(s, d);
            default -> {
              // A lookup lacks nothing else.
            }
          }
        });
      }
    }
    for (var table : known.lackingPaths()) {
      var node = new Node.OfTable(copy.id(), table);
      if (!failed.contains(node)) {
        read |= lookUp(
            app,
            copy,
            node,
            failed,
            () -> CatalogTree.readPathsInto(copy, table),
            s -> s.catalog.scanPaths(s, copy.id(), table));
      }
    }
    return read;
  }

  // Reads one thing that a lookup lacked and posts it to the tree, or what the tree is to read
  // where there was no lane for it; whether it read it.
  private static boolean lookUp(
      App<State> app,
      Live copy,
      Node node,
      Set<Node> failed,
      Callable<Consumer<Live>> read,
      Consumer<State> otherwise)
      throws InterruptedException {
    Consumer<Live> put;
    try {
      put = read.call();
    } catch (InterruptedException e) {
      throw e;
    } catch (Exception _) {
      failed.add(node);
      return false; // the tree says what fails when it reads it
    }
    app.post(() -> {
      var s = app.state();
      if (put != null) {
        s.catalog.lookedUp(copy, node, put);
      } else {
        otherwise.accept(s);
      }
    });
    return put != null;
  }

  /** Quick documentation for a SQL table, column, or function at the character offset, or null. */
  private MarkdownDocument documentation(Suggestions.Known known, String text, int offset) {
    var provider = known.provider;
    var target = resolve(known, provider, text, offset);
    if (target == null) {
      return null;
    }
    return switch (target) {
      case Target.OfTable(var table)
      when Language.of(provider).documents() ->
        collectionDoc(table, known.paths(table), known.indexes(table));
      case Target.OfTable(var table) ->
        tableDoc(
            table, known.columns(table), known.foreignKeys(table), known.indexes(table), provider);
      case Target.OfColumn(var column) ->
        columnDoc(column, known.foreignKeys(column.table()), provider);
      case Target.OfFunction(var fn) -> functionDoc(fn);
      case Target.OfRoutine(var routine) -> routineDoc(routine);
      case Target.OfDataType(var dataType) -> dataTypeDoc(dataType);
      case Target.OfShell(var entry) -> shellDoc(entry);
    };
  }

  /** Go-to-table or go-to-routine location for a SQL symbol at the character offset, or null. */
  private CodeEditor.Location declaration(Suggestions.Known known, String text, int offset) {
    var target = resolve(known, known.provider, text, offset);
    if (target == null) {
      return null;
    }
    if (target instanceof Target.OfRoutine(var routine)) {
      String key = known.connection() + routineKey(routine);
      navigable.put(key, new NavTarget.OfRoutine(known.connection(), routine));
      return new CodeEditor.Location(key, 0, 0, routine.label());
    }
    Table table = switch (target) {
      case Target.OfTable(var t) -> t;
      case Target.OfColumn(var c) -> {
        var outgoing = ForeignKeys.outgoing(c.table(), c.name(), known.foreignKeys(c.table()));
        yield outgoing.size() == 1 ? outgoing.getFirst().referenced() : c.table();
      }
      case Target.OfFunction _, Target.OfRoutine _, Target.OfDataType _, Target.OfShell _ -> null;
    };
    if (table == null) {
      return null;
    }
    String key = known.connection() + tableKey(table);
    navigable.put(key, new NavTarget.OfTable(known.connection(), table));
    return new CodeEditor.Location(key, 0, 0, table.name());
  }

  /** Opens the table or routine a navigation {@code Location} points to. */
  private void open(State s, CodeEditor.Location location) {
    var id = connection.get();
    var target = navigable.get(location.document());
    if (target == null || !target.id().equals(id) || s.profile(id) == null) {
      return;
    }
    switch (target) {
      case NavTarget.OfTable(var _, var table) -> {
        var group = s.tabs.groupOf(owner);
        Frame.focusContent(
            s, s.openTable(id, table, group == null ? s.tabs.main().active() : group));
      }
      case NavTarget.OfRoutine(var _, var routine) -> {
        var opened = s.openRoutine(id, routine);
        var group = s.tabs.groupOf(opened);
        if (group != null) {
          Frame.focusContent(s, group);
        }
      }
    }
  }

  /**
   * The statement slice around {@code offset}. When {@code routineBody} is true and {@code offset}
   * lies inside a PostgreSQL dollar-quoted body ({@code $tag$…$tag$}), the inner SQL body is
   * unwrapped so completion, quick documentation, and go-to-table work inside routine bodies.
   */
  static Slice slice(String text, Provider provider, int offset, boolean routineBody) {
    int clamped = Math.clamp(offset, 0, text.length());
    if (routineBody && provider != null && provider.dialect().syntax().dollarQuotedStrings()) {
      var unwrapped = dollarQuotedBody(text, provider, clamped);
      if (unwrapped != null) {
        var around = Statements.of(unwrapped.text(), provider).around(clamped - unwrapped.start());
        int start = unwrapped.start() + around.start();
        int end = unwrapped.start() + around.end();
        return new Slice(start, end, text.substring(start, end));
      }
    }
    var around = Statements.of(text, provider).around(clamped);
    return new Slice(around.start(), around.end(), text.substring(around.start(), around.end()));
  }

  private static Slice dollarQuotedBody(String text, Provider provider, int offset) {
    for (var piece : Statements.pieces(text, provider)) {
      if (piece.kind() != Statements.Piece.Kind.STRING
          || text.charAt(piece.start()) != '$'
          || !piece.holds(offset)) {
        continue;
      }
      int second = text.indexOf('$', piece.start() + 1);
      if (second < 0 || second >= piece.end()) {
        return null;
      }
      int tagLen = second - piece.start() + 1;
      int bodyStart = second + 1;
      int bodyEnd = piece.open() ? piece.end() : Math.max(bodyStart, piece.end() - tagLen);
      if (offset >= bodyStart && offset <= bodyEnd) {
        return new Slice(bodyStart, bodyEnd, text.substring(bodyStart, bodyEnd));
      }
      return null;
    }
    return null;
  }

  /**
   * Resolves the SQL identifier at {@code offset} in {@code text} to a table or column, or the
   * shell's collection name there to its collection.
   */
  private Target resolve(Suggestions.Known known, Provider provider, String text, int offset) {
    if (offset < 0 || offset >= text.length()) {
      return null;
    }
    if (Language.of(provider).documents()) {
      var collection = ShellCompletion.collectionAt(text, offset);
      return collection == null ? null : ofTable(known.table(null, collection));
    }
    var slice = slice(text, provider, offset, routineBody);
    var found = Context.symbol(slice.text(), provider, offset - slice.start());
    if (found.isEmpty()) {
      return null;
    }
    var sym = found.get();
    if (!sym.quoted() && Keywords.isReserved(sym.name(), provider)) {
      return null;
    }
    return switch (sym.path().size()) {
      case 0 -> bare(known, sym);
      case 1 -> afterOne(known, sym, sym.path().getFirst());
      default -> sym.qualifier() ? null : afterTwo(known, sym);
    };
  }

  // schema.table.column, or database.schema.table.column: the column of the table before it.
  private static Target afterTwo(Suggestions.Known known, Context.Symbol sym) {
    var path = sym.path();
    var table = known.table(path.get(path.size() - 2), path.getLast());
    return table == null ? null : findColumn(known, table, sym.name());
  }

  // prefix.name: a table of a schema, or a column of a table or alias the prefix names.
  private static Target afterOne(Suggestions.Known known, Context.Symbol sym, String prefix) {
    if (sym.qualifier()) {
      return ofTable(known.table(prefix, sym.name()));
    }
    if (!sym.table()) {
      var ref = named(known, sym, prefix);
      if (ref != null && !catalog(known, sym, ref)) {
        return null; // its columns are a derived source's or a CTE's
      }
      var refTable = ref == null ? null : known.table(ref.schema(), ref.name());
      if (refTable != null) {
        return findColumn(known, refTable, sym.name());
      }
    }
    var table = known.table(prefix, sym.name());
    if (table != null || sym.table()) {
      return ofTable(table);
    }
    var routine = known.routine(prefix, sym.name());
    if (routine != null) {
      return new Target.OfRoutine(routine);
    }
    var direct = known.table(null, prefix);
    return direct == null ? null : findColumn(known, direct, sym.name());
  }

  // A name without a prefix: an alias or table before a dot, a table where one is named, a
  // cached routine that it calls, else a column of the statement's tables, an alias, a table, or
  // a cached routine of that name.
  private static Target bare(Suggestions.Known known, Context.Symbol sym) {
    if (sym.qualifier()) {
      return qualifier(known, sym);
    }
    if (sym.table()) {
      return ofTable(known.table(null, sym.name()));
    }
    var called = called(known, sym);
    if (called != null) {
      return new Target.OfRoutine(called);
    }
    var column = columnOfTables(known, sym);
    if (column != null) {
      return column;
    }
    if (ofVirtual(known, sym)) {
      return null; // a column of a derived table or a CTE, not of a table of the catalog
    }
    var ref = named(known, sym, sym.name());
    var table = ref == null ? known.table(null, sym.name()) : tableOf(known, sym, ref);
    if (table != null) {
      return new Target.OfTable(table);
    }
    var routine = known.routine(null, sym.name());
    return routine == null ? null : new Target.OfRoutine(routine);
  }

  // The cached routine that a name followed by "(" calls, ahead of a column of its name, or null
  // where the statement or the catalog has a table, alias or CTE of the name, which a column alias
  // list or an index's columns may follow, as in orders(id).
  private static Routine called(Suggestions.Known known, Context.Symbol sym) {
    var name = sym.name();
    if (!sym.call()
        || named(known, sym, name) != null
        || known.table(null, name) != null
        || sym.virtuals().stream().anyMatch(virtual -> known.same(virtual.name(), name))) {
      return null;
    }
    return known.routine(null, name);
  }

  // A name before a dot: an alias or table of the statement, a schema or database, else a table.
  private static Target qualifier(Suggestions.Known known, Context.Symbol sym) {
    var ref = named(known, sym, sym.name());
    if (ref != null && !catalog(known, sym, ref)) {
      return null; // a derived table or a CTE
    }
    var table = ref == null ? null : known.table(ref.schema(), ref.name());
    if (table != null) {
      return new Target.OfTable(table);
    }
    if (known.tablesIn(sym.name()).isPresent()) {
      return null; // a schema or database qualifier, not a table
    }
    return ofTable(known.table(null, sym.name()));
  }

  private static Target.OfColumn columnOfTables(Suggestions.Known known, Context.Symbol sym) {
    for (var ref : sym.tables()) {
      var table = tableOf(known, sym, ref);
      var column = table == null ? null : findColumn(known, table, sym.name());
      if (column != null) {
        return column;
      }
    }
    return null;
  }

  // Whether the name is a column of a derived table or a CTE of the statement's.
  private static boolean ofVirtual(Suggestions.Known known, Context.Symbol sym) {
    return sym.tables().stream()
        .map(ref -> sym.virtual(ref, known::same))
        .flatMap(Optional::stream)
        .anyMatch(v -> v.columns().stream().anyMatch(c -> known.same(c, sym.name())));
  }

  private static Target ofTable(Table table) {
    return table == null ? null : new Target.OfTable(table);
  }

  // The statement's table that the qualifier names by its alias, or by its name where it has none:
  // one of the qualifier's own query scope first, as a set operation's arms and the outer scopes
  // may name another the same, and of those one of the catalog, as a parenthesized join hides the
  // aliases within it; else the nearest scope's.
  private static Context.Reference named(
      Suggestions.Known known, Context.Symbol sym, String qualifier) {
    Context.Reference found = null;
    for (var ref : sym.own()) {
      if (names(known, ref, qualifier) && (found == null || found.derived() && !ref.derived())) {
        found = ref;
      }
    }
    if (found != null) {
      return found;
    }
    return sym.tables().stream()
        .filter(ref -> names(known, ref, qualifier))
        .findFirst()
        .orElse(null);
  }

  private static boolean names(Suggestions.Known known, Context.Reference ref, String qualifier) {
    return ref.alias() != null
        ? known.same(ref.alias(), qualifier)
        : known.same(ref.name(), qualifier);
  }

  // Whether a reference names a table of the catalog: not a derived source, as a subquery, a call
  // or a table whose column alias list renames its columns, nor a CTE.
  private static boolean catalog(
      Suggestions.Known known, Context.Symbol sym, Context.Reference ref) {
    return !ref.derived() && sym.virtual(ref, known::same).isEmpty();
  }

  // The catalog's table that a reference names, or null for a derived table or a CTE.
  private static Table tableOf(Suggestions.Known known, Context.Symbol sym, Context.Reference ref) {
    return catalog(known, sym, ref) ? known.table(ref.schema(), ref.name()) : null;
  }

  private static Target.OfColumn findColumn(Suggestions.Known known, Table table, String name) {
    Column fallback = null;
    for (var column : known.columns(table)) {
      if (column.name().equals(name)) {
        return new Target.OfColumn(column);
      }
      if (fallback == null && known.same(column.name(), name)) {
        fallback = column;
      }
    }
    return fallback == null ? null : new Target.OfColumn(fallback);
  }

  private static MarkdownDocument functionDoc(Functions.Function fn) {
    return Markdown.parse("**Function** `" + fn.signature() + "`\n\n" + fn.summary());
  }

  private static MarkdownDocument routineDoc(Routine routine) {
    var kind = switch (routine.kind()) {
      case FUNCTION -> "Function";
      case PROCEDURE -> "Procedure";
      case AGGREGATE -> "Aggregate";
      case WINDOW -> "Window function";
    };
    var md = new StringBuilder();
    md.append("**")
        .append(kind)
        .append("** ")
        .append(code(routine.container().name() + "." + routine.label()));
    if (!routine.returns().isEmpty()) {
      md.append("\n\nReturns ").append(code(routine.returns()));
    }
    if (!routine.parameters().isEmpty()) {
      md.append("\n\n**Parameters**\n\n");
      for (int i = 0; i < routine.parameters().size(); i++) {
        if (i > 0) {
          md.append('\n');
        }
        var p = routine.parameters().get(i);
        md.append("- ");
        if (p.mode() != Routine.Mode.IN) {
          md.append(p.mode().name()).append(' ');
        }
        if (!p.name().isEmpty()) {
          md.append(code(p.name())).append(' ');
        }
        md.append(code(p.type()));
      }
    }
    return Markdown.parse(md.toString());
  }

  private static MarkdownDocument dataTypeDoc(DataTypes.DataType dataType) {
    return Markdown.parse("**Type** " + code(dataType.name()) + "\n\n" + dataType.summary());
  }

  private static MarkdownDocument shellDoc(ShellHelp.Entry entry) {
    var heading = entry.name().startsWith("$") ? "Operator" : "Method";
    return Markdown.parse(
        "**" + heading + "** " + code(entry.signature()) + "\n\n" + entry.summary());
  }

  private static MarkdownDocument tableDoc(
      Table table,
      List<Column> columns,
      List<ForeignKey> keys,
      List<Index> indexes,
      Provider provider) {
    var md = new StringBuilder();
    md.append("**").append(kind(table.kind())).append("** ").append(code(qualified(table)));
    if (!columns.isEmpty()) {
      md.append("\n\n");
      for (int i = 0; i < columns.size(); i++) {
        if (i > 0) {
          md.append('\n');
        }
        var c = columns.get(i);
        md.append("- ").append(code(c.name())).append(' ').append(code(c.type()));
        if (c.keyPosition() > 0) {
          md.append(PRIMARY_KEY);
        }
      }
    }
    appendKeys(md, "References", table, ForeignKeys.outgoing(table, keys), false, provider);
    appendKeys(md, "Referenced by", table, ForeignKeys.incoming(table, keys), true, provider);
    appendIndexes(md, indexes);
    return Markdown.parse(md.toString());
  }

  private static MarkdownDocument collectionDoc(
      Table collection, List<SampledPath> paths, List<Index> indexes) {
    var md = new StringBuilder();
    md.append(collection.kind() == Table.Kind.VIEW ? "**View** " : "**Collection** ")
        .append(code(qualified(collection)));
    if (!paths.isEmpty() && paths.getFirst().sampled() > 0) {
      md.append("\n\n**Sampled fields**\n\n");
      for (int i = 0; i < paths.size(); i++) {
        if (i > 0) {
          md.append('\n');
        }
        var path = paths.get(i);
        md.append("- ")
            .append(code(path.field().name()))
            .append(' ')
            .append(code(path.field().type()))
            .append(" · in ")
            .append(path.present())
            .append(" of ")
            .append(path.sampled());
      }
    }
    appendIndexes(md, indexes);
    return Markdown.parse(md.toString());
  }

  private static MarkdownDocument columnDoc(
      Column column, List<ForeignKey> keys, Provider provider) {
    var md = new StringBuilder();
    md.append("**Column** ").append(code(column.name())).append(' ').append(code(column.type()));
    if (column.keyPosition() > 0) {
      md.append(PRIMARY_KEY);
    } else if (!column.nullable()) {
      md.append(" · not null");
    }
    md.append("\n\nIn ")
        .append(kind(column.table().kind()).toLowerCase(Locale.ROOT))
        .append(' ')
        .append(code(qualified(column.table())));
    var targets = ForeignKeys.columnTargets(column, keys, provider);
    if (!targets.isEmpty()) {
      md.append("\n\n**References**\n\n");
      for (int i = 0; i < targets.size(); i++) {
        if (i > 0) {
          md.append('\n');
        }
        var t = targets.get(i);
        md.append("- → ").append(code(t.target())).append(t.rules());
      }
    }
    appendKeys(
        md,
        "Referenced by",
        column.table(),
        ForeignKeys.referencingColumn(column, keys),
        true,
        provider);
    return Markdown.parse(md.toString());
  }

  private static void appendKeys(
      StringBuilder md,
      String heading,
      Table table,
      List<ForeignKey> keys,
      boolean incoming,
      Provider provider) {
    if (keys.isEmpty()) {
      return;
    }
    md.append("\n\n**").append(heading).append("**\n\n");
    for (int i = 0; i < keys.size(); i++) {
      if (i > 0) {
        md.append('\n');
      }
      var key = keys.get(i);
      md.append("- ")
          .append(code(key.name()))
          .append(" · ")
          .append(code(ForeignKeys.mapping(table, key, incoming)))
          .append(ForeignKeys.rules(key, provider));
    }
  }

  private static void appendIndexes(StringBuilder md, List<Index> indexes) {
    if (indexes.isEmpty()) {
      return;
    }
    md.append("\n\n**Indexes**\n\n");
    for (int i = 0; i < indexes.size(); i++) {
      if (i > 0) {
        md.append('\n');
      }
      var index = indexes.get(i);
      md.append("- ").append(code(index.name())).append(" (");
      for (int c = 0; c < index.columns().size(); c++) {
        if (c > 0) {
          md.append(", ");
        }
        md.append(code(index.columns().get(c)));
      }
      md.append(')');
      if (index.primary()) {
        md.append(PRIMARY_KEY);
      } else if (index.unique()) {
        md.append(" · unique");
      }
      if (!index.detail().isEmpty()) {
        md.append(" · ").append(index.detail());
      }
    }
  }

  private static String kind(Table.Kind kind) {
    return switch (kind) {
      case TABLE -> "Table";
      case FOREIGN -> "Foreign table";
      case VIEW -> "View";
      case MATERIALIZED -> "Materialized view";
    };
  }

  private static String qualified(Table table) {
    return table.container().name() + "." + table.name();
  }

  private static String tableKey(Table table) {
    var container = table.container();
    return "t\0"
        + container.database().name()
        + "\0"
        + (container instanceof Schema(var _, var name, var _) ? name : "")
        + "\0"
        + table.name();
  }

  private static String routineKey(Routine routine) {
    var container = routine.container();
    return "r\0"
        + container.database().name()
        + "\0"
        + (container instanceof Schema(var _, var name, var _) ? name : "")
        + "\0"
        + routine.kind()
        + "\0"
        + routine.label();
  }

  /** Wraps text in a Markdown inline code span, choosing enough backticks to escape any inside. */
  private static String code(String text) {
    int max = 0;
    int run = 0;
    for (int i = 0; i < text.length(); i++) {
      if (text.charAt(i) == '`') {
        max = Math.max(max, ++run);
      } else {
        run = 0;
      }
    }
    var ticks = "`".repeat(max + 1);
    boolean pad =
        !text.isEmpty() && (text.charAt(0) == '`' || text.charAt(text.length() - 1) == '`');
    return pad ? ticks + " " + text + " " + ticks : ticks + text + ticks;
  }
}
