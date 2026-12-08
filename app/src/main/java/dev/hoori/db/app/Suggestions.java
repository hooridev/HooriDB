package dev.hoori.db.app;

import com.rethinkj.ui.TextEdit;
import com.rethinkj.ui.kit.Completion;
import com.rethinkj.ui.kit.Icon;
import dev.hoori.db.core.catalog.Column;
import dev.hoori.db.core.catalog.Container;
import dev.hoori.db.core.catalog.ForeignKey;
import dev.hoori.db.core.catalog.Index;
import dev.hoori.db.core.catalog.Routine;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.connection.Settings;
import dev.hoori.db.core.document.DocumentSession.SampledPath;
import dev.hoori.db.core.document.ShellHelp;
import dev.hoori.db.core.sql.DataTypes;
import dev.hoori.db.core.sql.Functions;
import dev.hoori.db.core.sql.Ranking;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * What an editor or clause field suggests at the caret, as its language's {@link Strategy} makes it
 * from what the tree has read of the connection and database. What it lacks it reads in the
 * background on the tree's connection, behind what the tree and the tabs ask for, and makes the
 * entries again as those reads, or the tree's, end; never on a console's own connection, which may
 * be busy or in a transaction. Closing the tab gives up those reads. Only the app's thread uses it.
 */
final class Suggestions {

  /** What a completed name stands for: a table, column, function, routine, type, or shell item. */
  sealed interface Target {
    record OfTable(Table table) implements Target {}

    record OfColumn(Column column) implements Target {}

    record OfFunction(Functions.Function function) implements Target {}

    record OfRoutine(Routine routine) implements Target {}

    record OfDataType(DataTypes.DataType dataType) implements Target {}

    record OfShell(ShellHelp.Entry entry) implements Target {}
  }

  /**
   * A name it may suggest, as it is listed, and as it is put in, quoted where it needs to be; its
   * ranking priority (higher ranks first within prefix or substring matches); the table, column or
   * function it stands for, or null; for a column, how the statement names its table, or null; and
   * optional statement-relative replacement offsets ({@code -1} to replace the word at the caret).
   */
  record Candidate(
      String name,
      String shown,
      String text,
      Icon symbol,
      String kind,
      int priority,
      Target target,
      String label,
      String qualifier,
      int from,
      int to,
      List<TextEdit> additionalEdits) {
    Candidate {
      additionalEdits = additionalEdits == null ? List.of() : List.copyOf(additionalEdits);
    }

    Candidate(
        String name,
        String shown,
        String text,
        Icon symbol,
        String kind,
        int priority,
        Target target,
        String label,
        String qualifier,
        int from,
        int to) {
      this(
          name, shown, text, symbol, kind, priority, target, label, qualifier, from, to, List.of());
    }

    Candidate(
        String name,
        String shown,
        String text,
        Icon symbol,
        String kind,
        int priority,
        Target target,
        String label) {
      this(name, shown, text, symbol, kind, priority, target, label, null, -1, -1, List.of());
    }

    Candidate(
        String name,
        String shown,
        String text,
        Icon symbol,
        String kind,
        int priority,
        Target target) {
      this(name, shown, text, symbol, kind, priority, target, null, null, -1, -1, List.of());
    }

    Candidate(String name, String shown, String text, Icon symbol, String kind, int priority) {
      this(name, shown, text, symbol, kind, priority, null, null, null, -1, -1, List.of());
    }

    Candidate(String name, String shown, String text, Icon symbol, String kind, boolean own) {
      this(name, shown, text, symbol, kind, own ? 1 : 0, null, null, null, -1, -1, List.of());
    }
  }

  /**
   * A callable completion candidate (SQL function, routine, or shell method): replaces the entire
   * word including any tail past the caret, omits parentheses if {@code (} already follows the
   * word, puts the caret inside {@code ()} via an additional edit when the call takes arguments
   * and a non-empty prefix is being replaced, and otherwise inserts {@code ()} with the caret
   * after it.
   */
  static Candidate callCandidate(
      String name,
      String shown,
      String insertName,
      Icon symbol,
      String kind,
      int priority,
      Target target,
      boolean takesArgs,
      String statement,
      int caret,
      String word) {
    int wordEnd = caret;
    while (wordEnd < statement.length() && isWordTail(statement.charAt(wordEnd))) {
      wordEnd++;
    }
    int wordStart = Math.max(0, caret - word.length());
    if (wordEnd < statement.length() && statement.charAt(wordEnd) == '(') {
      return new Candidate(
          name, shown, insertName, symbol, kind, priority, target, null, null, wordStart, wordEnd);
    }
    if (takesArgs && !word.isEmpty() && caret >= word.length()) {
      return new Candidate(
          name,
          shown,
          insertName + "(",
          symbol,
          kind,
          priority,
          target,
          null,
          null,
          wordStart,
          wordEnd,
          List.of(new TextEdit(wordEnd, wordEnd, ")")));
    }
    if (wordEnd > caret) {
      return new Candidate(
          name,
          shown,
          insertName + "()",
          symbol,
          kind,
          priority,
          target,
          null,
          null,
          wordStart,
          wordEnd);
    }
    return new Candidate(name, shown, insertName + "()", symbol, kind, priority, target);
  }

  private static boolean isWordTail(char c) {
    return Character.isLetterOrDigit(c) || c == '_';
  }

  private record Asked(CatalogTree.Scan scan, Live live, long forgetting) {}

  /** A read that the entries wait for: a scan under way, a path scan, or the tree's own read. */
  private record Wait(Live live, Node node, Object read, boolean pathScan) {
    Wait(Live live, Node node, Object read) {
      this(live, node, read, false);
    }

    boolean pending(State s) {
      boolean now;
      if (pathScan && node instanceof Node.OfTable(var _, var table)) {
        now =
            read instanceof CatalogTree.Scan x && live.pathScans.get(table) == x && x.asked != null;
      } else if (read instanceof CatalogTree.Scan x) {
        now = live.scans.get(node) == x && x.asked != null;
      } else {
        now = live.levels.get(node) == read;
      }
      return now && s.catalog.live(node.id()) == live;
    }
  }

  /** What a language suggests: its words, and the names of what the tree has read. */
  sealed interface Strategy permits SqlCompletion, ShellCompletion {

    /** Whether the server compares names as they are written, case and all. */
    boolean exactNames(Provider provider);

    /**
     * The candidates for the word before the caret in the statement, unranked.
     *
     * @param caret the caret's offset in the statement
     */
    List<Candidate> candidates(Known known, String statement, int caret, String word);

    /** The part of the word that candidates' names are matched against. */
    default String matched(String word) {
      return word;
    }
  }

  private final ConsoleTab tab; // the console it suggests in, or null
  private final TableTab grid; // or the table tab whose clauses it suggests in, or null
  private final UUID own; // or the connection of the editor it suggests in, or null
  // The reads it started, and the forgetting of their connection when it did: one that ended, even
  // with less than it wanted, is not asked again until the user types, the list opens anew or the
  // tree forgets what it read, so that no read repeats by itself.
  private final Map<Node, Asked> asked = new HashMap<>();
  private final Map<Table, Asked> askedPaths = new HashMap<>();
  private CatalogTree catalog; // where they were asked, once they are
  // The last entries, and what they were made for: the list keeps them while only its highlight
  // moves, and until it closes.
  private List<Completion.Entry> entries;
  private List<Target> targets; // what each of them stands for, or null
  private List<Wait> waits = List.of(); // the reads they wait for
  private String madeFor;
  private int madeAt;
  private String madeOf;
  private Settings.KeywordCase madeCase;
  int made; // how often they were made, which a test counts

  Suggestions(ConsoleTab tab) {
    this.tab = tab;
    this.grid = null;
    this.own = null;
  }

  /** For the clauses of a table tab, one statement at a time, with the columns the tab read. */
  Suggestions(TableTab grid) {
    this.tab = null;
    this.grid = grid;
    this.own = null;
  }

  /** For an editor of the connection's statements of its own, one statement at a time. */
  Suggestions(UUID connection) {
    this.tab = null;
    this.grid = null;
    this.own = connection;
  }

  /**
   * The entries for the word before the caret, best first: made again only where the text, the
   * caret, the word or the keyword case changed since the last, or the list was closed meanwhile.
   */
  List<Completion.Entry> at(State s, Language language, Provider provider, String word) {
    var text = tab.text;
    int caret = Math.min(tab.editor.caret(), text.length());
    var keywordCase = s.settings.keywordCase();
    boolean same = entries != null
        && text.equals(madeFor)
        && caret == madeAt
        && word.equals(madeOf)
        && keywordCase == madeCase;
    if (same && !arrived(s)) {
      return entries;
    }
    if (!same) {
      askAgain();
    }
    // The statement the caret writes in, with the comments around it, from the console's split.
    var around = tab.statements(language, provider).around(caret);
    var statement = text.substring(around.start(), around.end());
    entries = make(
        language,
        new Known(s, provider, tab.database, language.completion().exactNames(provider)),
        statement,
        caret - around.start(),
        word,
        around.start());
    made++;
    madeFor = text;
    madeAt = caret;
    madeOf = word;
    madeCase = keywordCase;
    return entries;
  }

  /** The list closed: the next one is made anew, with what was read meanwhile. */
  void forget() {
    entries = null;
    targets = null;
    waits = List.of();
  }

  /**
   * Whether reads the last entries wait for are still under way, so that more may come: until
   * they deliver, fail, or are given up.
   */
  boolean loading(State s) {
    return waits.stream().anyMatch(w -> w.pending(s));
  }

  // The user typed or opened the list anew: what ended may be asked again, but not what failed.
  private void askAgain() {
    asked
        .entrySet()
        .removeIf(e -> e.getValue().live().scans.get(e.getKey()) != e.getValue().scan());
    askedPaths
        .entrySet()
        .removeIf(
            e -> e.getValue().live().pathScans.get(e.getKey()) != e.getValue().scan());
  }

  // Whether a read the last entries waited for has ended since, which makes them again.
  private boolean arrived(State s) {
    return !waits.stream().allMatch(w -> w.pending(s));
  }

  /** The entry at the index of the last made, or null. */
  Completion.Entry entry(int index) {
    return entries == null || index >= entries.size() ? null : entries.get(index);
  }

  /** What the entry at the index of the last made stands for, or null. */
  Target target(int index) {
    return targets == null || index >= targets.size() ? null : targets.get(index);
  }

  /** What the tree has read of the connection and database, asking for what it lacks. */
  Known known(State s, Provider provider, String database) {
    var strategy = Language.of(provider).completion();
    return new Known(s, provider, database == null ? "" : database, strategy.exactNames(provider));
  }

  /**
   * The entries for the word before the caret in one statement at {@code offset} in the editor's
   * text, such as a view definition or routine body.
   */
  List<Completion.Entry> at(
      State s,
      Provider provider,
      String database,
      String statement,
      int caret,
      String word,
      int offset) {
    int at = Math.min(caret, statement.length());
    var keywordCase = s.settings.keywordCase();
    boolean same = entries != null
        && statement.equals(madeFor)
        && at == madeAt
        && word.equals(madeOf)
        && keywordCase == madeCase;
    if (same && !arrived(s)) {
      return entries;
    }
    if (!same) {
      askAgain();
    }
    var language = Language.of(provider);
    entries = make(
        language,
        new Known(s, provider, database, language.completion().exactNames(provider)),
        statement,
        at,
        word,
        offset);
    made++;
    madeFor = statement;
    madeAt = at;
    madeOf = word;
    madeCase = keywordCase;
    return entries;
  }

  private List<Completion.Entry> make(
      Language language, Known known, String statement, int caret, String word, int offset) {
    var strategy = language.completion();
    var ranked = Ranking.rank(
        strategy.candidates(known, statement, caret, word),
        Candidate::name,
        Candidate::priority,
        strategy.matched(word));
    waits = List.copyOf(known.waited);
    targets = ranked.stream().map(Candidate::target).toList();
    // Where a name is that of two columns or tables, each says whose it is.
    var named = new HashMap<String, Integer>();
    ranked.forEach(c -> named.merge(repeats(c, known), 1, Integer::sum));
    return ranked.stream()
        .map(c -> {
          boolean repeated = c.qualifier() != null && named.getOrDefault(repeats(c, known), 0) >= 2;
          String insert = repeated ? c.qualifier() + "." + c.text() : c.text();
          int from = c.from() >= 0 && offset + c.from() >= 0 ? offset + c.from() : -1;
          int to = from >= 0 && c.to() >= 0 ? offset + c.to() : -1;
          var extra = shiftEdits(c.additionalEdits(), offset);
          return new Completion.Entry(
              c.shown(), c.symbol(), c.kind(), insert, detail(c, named, known), from, to, extra);
        })
        .toList();
  }

  private static List<TextEdit> shiftEdits(List<TextEdit> edits, int offset) {
    if (edits.isEmpty() || offset == 0) {
      return edits;
    }
    var shifted = new ArrayList<TextEdit>(edits.size());
    for (var e : edits) {
      if (offset + e.from() >= 0 && offset + e.to() >= 0) {
        shifted.add(new TextEdit(offset + e.from(), offset + e.to(), e.text()));
      }
    }
    return List.copyOf(shifted);
  }

  // Where a repeated name comes from, unless its entry already says so, as audit.orders does;
  // for a single column, its key, foreign-key target, or nullability where known.
  private static String detail(Candidate c, Map<String, Integer> named, Known known) {
    return switch (c.target()) {
      case null -> c.label();
      case Target.OfFunction(var fn) -> fn.signature();
      case Target.OfRoutine(var r) ->
        r.returns().isEmpty() ? r.label() : r.label() + " → " + r.returns();
      case Target.OfDataType _ -> null;
      case Target.OfShell(var entry) -> entry.signature();
      case Target.OfTable _, Target.OfColumn _ -> tableOrColumnDetail(c, named, known);
    };
  }

  private static String tableOrColumnDetail(Candidate c, Map<String, Integer> named, Known known) {
    if (named.getOrDefault(repeats(c, known), 0) >= 2) {
      var whose = c.label() != null ? c.label() : whose(c.target());
      return c.shown().startsWith(whose + ".") ? null : whose;
    }
    if (c.target() instanceof Target.OfColumn(var column)) {
      return columnDetail(column, known);
    }
    return null;
  }

  private static String columnDetail(Column column, Known known) {
    var parts = new ArrayList<String>(2);
    if (column.keyPosition() > 0) {
      parts.add("PK");
    }
    var keys = known.cachedForeignKeys(column.table());
    if (!keys.isEmpty()) {
      var targets = ForeignKeys.columnTargets(column, keys, known.provider);
      if (targets.size() == 1) {
        parts.add("→ " + targets.getFirst().target());
      } else if (targets.size() > 1) {
        parts.add("FK");
      }
    }
    if (parts.isEmpty() && !column.nullable()) {
      parts.add("not null");
    }
    return parts.isEmpty() ? null : String.join(" · ", parts);
  }

  // The key that tells a name repeated: a column's name as the server compares it or a table's
  // name as it is shown, or none; a column of a CTE or derived table has no target, but its table
  // to go in after.
  private static String repeats(Candidate c, Known known) {
    return switch (c.target()) {
      case Target.OfColumn _ -> "column\0" + known.key(c.shown());
      case Target.OfTable _ -> "table\0" + c.name();
      case Target.OfFunction _, Target.OfRoutine _, Target.OfDataType _, Target.OfShell _ -> "\0";
      case null -> c.qualifier() != null ? "column\0" + known.key(c.shown()) : "\0";
    };
  }

  // Whose a repeated name is: a column's table, a table's schema or database.
  private static String whose(Target target) {
    return switch (target) {
      case Target.OfColumn(var column) -> column.table().name();
      case Target.OfTable(var table) -> table.container().name();
      case Target.OfFunction _, Target.OfRoutine _, Target.OfDataType _, Target.OfShell _ -> "";
    };
  }

  /** Gives up the reads it asked for that have not delivered. */
  void close() {
    if (catalog != null) {
      asked.forEach((node, read) -> catalog.stop(node, read.scan()));
      askedPaths.forEach(
          (table, read) -> catalog.stopPathScan(read.live().id(), table, read.scan()));
    }
    asked.clear();
    askedPaths.clear();
  }

  /**
   * What a lookup off the app's thread starts from: a copy of what the tree had read of the
   * connection ({@link Live#copy}), and how the editor names what it read.
   */
  record Snapshot(
      Live live,
      Provider provider,
      Settings.KeywordCase keywordCase,
      boolean exact,
      String named,
      List<String> path) {}

  /** What a copy of a snapshot's connection holds, which notes what it lacks instead of reading. */
  Known known(Snapshot snapshot, Live copy) {
    return new Known(snapshot, copy);
  }

  /** What the tree has read of the connection, and what it asks for of what it lacks. */
  final class Known {
    final Provider provider;
    final Settings.KeywordCase keywordCase;
    final boolean schemas; // whether the server has schemas within its databases
    // Where PostgreSQL looks for a name without a schema, in order.
    // shortcut: the search path is taken to be PostgreSQL's default, "$user", public; read the
    // session's search_path once a console can change it or users set another.
    final List<String> path;
    private final State s;
    private final boolean exact;
    private final Live live; // null while not connected
    private final Live data; // what was read of the connection, connected or not, or null
    private final String named; // the current database, or null
    private final UUID connection;
    private Node.OfDatabase console; // the node of that name, or null, once looked up
    private boolean looked;
    private final List<Wait> waited = new ArrayList<>(); // the reads what it gave waits for
    // Off the app's thread, what it lacks, which it notes instead of reading it; else null.
    private final List<Node> wanted;
    private final List<Table> wantedPaths;

    private Known(State s, Provider provider, String database, boolean exact) {
      this.s = s;
      this.provider = provider;
      this.keywordCase = s.settings.keywordCase();
      this.exact = exact;
      connection = connectionFor();
      var opened = connection == null ? null : s.catalog.live(connection);
      var connected = opened != null && opened.phase instanceof Live.Connected c ? c : null;
      this.live = connected == null ? null : opened;
      data = opened;
      schemas = connected != null && connected.schemas();
      named = !database.isEmpty() || connected == null ? database : connected.database();
      var profile = connection == null ? null : s.profile(connection);
      path = profile == null ? List.of("public") : List.of(profile.user(), "public");
      wanted = null;
      wantedPaths = null;
    }

    private Known(Snapshot snapshot, Live copy) {
      s = null;
      provider = snapshot.provider();
      keywordCase = snapshot.keywordCase();
      exact = snapshot.exact();
      connection = copy.id();
      live = copy;
      data = copy;
      schemas = ((Live.Connected) copy.phase).schemas();
      named = snapshot.named();
      path = snapshot.path();
      wanted = new ArrayList<>();
      wantedPaths = new ArrayList<>();
    }

    /** The connection it knows of, or null. */
    UUID connection() {
      return connection;
    }

    /**
     * What a snapshot is taken at, the same while the tree has read nothing anew and forgotten
     * nothing, without copying what it read; null while not connected.
     */
    Object stamp() {
      return live == null
          ? null
          : Arrays.asList(
              live,
              provider,
              named,
              keywordCase,
              live.forgetting,
              identities(live.levels),
              identities(live.keys),
              identities(live.indexes),
              identities(live.paths),
              identities(live.lanes));
    }

    // The values by their identity, which a read puts anew in place of the old.
    private static long identities(Map<?, ?> map) {
      long sum = map.size();
      for (var value : map.values()) {
        sum += System.identityHashCode(value);
      }
      return sum;
    }

    /** The database it looks up in, the connection's own where none is chosen, or null. */
    String named() {
      return named;
    }

    /** What a lookup off the app's thread starts from; null while not connected. */
    Snapshot snapshot() {
      return live == null
          ? null
          : new Snapshot(live.copy(), provider, keywordCase, exact, named, path);
    }

    /** The databases and tables it lacked, off the app's thread. */
    List<Node> lacking() {
      return wanted == null ? List.of() : wanted;
    }

    /** The collections whose field paths it lacked, off the app's thread. */
    List<Table> lackingPaths() {
      return wantedPaths == null ? List.of() : wantedPaths;
    }

    // The connection it suggests for: its console's, its table tab's, or its own.
    private UUID connectionFor() {
      if (tab != null) {
        return tab.id;
      }
      return grid != null ? grid.id : own;
    }

    /** A name as the server compares it, for a set of names. */
    String key(String name) {
      return exact ? name : name.toLowerCase(Locale.ROOT);
    }

    /** Whether two names are the same as the server compares them. */
    boolean same(String a, String b) {
      return exact ? a.equals(b) : a.equalsIgnoreCase(b);
    }

    /**
     * Reads the node's tables or columns, unless it did already and that is under way or failed.
     */
    private void want(Node node) {
      if (wanted != null) {
        if (!wanted.contains(node)) {
          wanted.add(node);
        }
        return;
      }
      var mine = asked.get(node);
      // A failed read is not tried again from here: the tree and the palette say why.
      if (mine != null
          && (live.scans.get(node) == mine.scan()
              || mine.live() == live && mine.forgetting() == live.forgetting)) {
        waitFor(node);
        return;
      }
      catalog = s.catalog;
      var scan = switch (node) {
        case Node.OfTable t -> catalog.scan(s, t);
        case Node.OfRoutines r -> catalog.scan(s, r);
        case Node.OfDatabase d -> catalog.scan(s, d);
        default -> null;
      };
      if (scan != null) {
        asked.put(node, new Asked(scan, live, live.forgetting));
      }
      waitFor(node);
    }

    // Notes the read of the node under way, a scan or the tree's own, which more may come from.
    private void waitFor(Node node) {
      Object read = live.scans.get(node) instanceof CatalogTree.Scan x && x.asked != null
          ? x
          : live.levels.get(node);
      if (read instanceof CatalogTree.Scan || read instanceof CatalogTree.Reading) {
        waited.add(new Wait(live, node, read));
      }
    }

    private List<Node> read(Node node) {
      if (live != null && live.levels.get(node) instanceof CatalogTree.Reading) {
        waitFor(node);
      }
      return live != null && live.levels.get(node) instanceof CatalogTree.Read(var children)
          ? children
          : List.of();
    }

    private Node.OfDatabase database(String name) {
      for (var node : read(new Node.Connection(connection))) {
        if (node instanceof Node.OfDatabase d && same(d.database().name(), name)) {
          return d;
        }
      }
      return null;
    }

    // The current database, looked up once and only where a candidate needs it.
    private Node.OfDatabase database() {
      if (!looked) {
        looked = true;
        console = named == null ? null : database(named);
      }
      return console;
    }

    /**
     * The schemas of its database, or where there are none within databases, the databases, as
     * the tree has read them.
     */
    List<Node> schemasOrDatabases() {
      if (!schemas) {
        return read(new Node.Connection(connection));
      }
      var database = database();
      return database == null ? List.of() : read(database);
    }

    /** The tables and views of its database, of all schemas but the system's; read if need be. */
    List<Table> tables() {
      var database = database();
      if (database == null) {
        return List.of();
      }
      var tables = new ArrayList<Table>();
      boolean unread = !(live.levels.get(database) instanceof CatalogTree.Read);
      for (var node : read(database)) {
        switch (node) {
          case Node.OfTable t -> tables.add(t.table());
          case Node.OfSchema x
          when !x.schema().system() -> {
            unread |= CatalogTree.unread(live.levels.get(x));
            read(x).forEach(n -> tables.add(((Node.OfTable) n).table()));
          }
          default -> {
            // A system schema's tables are not suggested.
          }
        }
      }
      if (unread) {
        want(database);
      }
      return tables;
    }

    /**
     * The tables of the schema of that name, or where there are no schemas, of the database; empty
     * where there is none such.
     */
    // shortcut: a system schema's tables are read only by the tree, as the database's read leaves
    // them out; read them here once completions in pg_catalog are asked for.
    Optional<List<Table>> tablesIn(String name) {
      var database = database();
      Node container = !schemas ? database(name) : schema(database, name);
      if (container == null) {
        return Optional.empty();
      }
      boolean system = container instanceof Node.OfSchema x && x.schema().system();
      if (!system && CatalogTree.unread(live.levels.get(container))) {
        want(container instanceof Node.OfDatabase d ? d : database);
      }
      return Optional.of(
          read(container).stream().map(n -> ((Node.OfTable) n).table()).toList());
    }

    // The schema of that name in the database, null for none; reads the database where it has not.
    private Node schema(Node.OfDatabase database, String name) {
      if (database == null) {
        return null;
      }
      if (CatalogTree.unread(live.levels.get(database))) {
        want(database); // its schemas, as tables() reads them
      }
      Node found = null;
      for (var node : read(database)) {
        if (node instanceof Node.OfSchema x && same(x.schema().name(), name)) {
          found = node;
        }
      }
      return found;
    }

    /**
     * Whether a bare table name could resolve to the schema: it is on the search path, and every
     * earlier existing schema on the path has been read (so it cannot shadow it).
     */
    boolean unshadowed(String schema) {
      if (!schemas || !path.contains(schema)) {
        return false;
      }
      var database = database();
      if (database == null || !(live.levels.get(database) instanceof CatalogTree.Read)) {
        return false;
      }
      for (var first : path) {
        if (same(first, schema)) {
          return true;
        }
        var container = schema(database, first);
        if (container != null && !(live.levels.get(container) instanceof CatalogTree.Read)) {
          return false;
        }
      }
      return false;
    }

    /**
     * The table of that name in the schema, or without one where the server finds it: on
     * PostgreSQL in the first schema of the search path that has it (null while an earlier
     * existing schema on the path is not read yet), on MariaDB and MySQL in the current database;
     * null for none.
     */
    Table table(String schema, String name) {
      if (schema == null && schemas) {
        return onPath(name);
      }
      var in = schema == null ? Optional.of(tables()) : tablesIn(schema);
      if (in.isEmpty()) {
        return null;
      }
      var tables = in.get();
      Table found = null;
      for (var table : tables) {
        // An exact match, else one of another case; the first schema that has it.
        if (table.name().equals(name)) {
          return table;
        }
        if (found == null && same(table.name(), name)) {
          found = table;
        }
      }
      return found;
    }

    // The table in the first schema of the search path that has it; null while one before it that
    // exists is not read yet, as its own table of that name would come first.
    private Table onPath(String name) {
      tables(); // reads the database's tables where it has not
      var database = database();
      for (var first : path) {
        var container = schema(database, first);
        if (container == null) {
          continue;
        }
        if (!(live.levels.get(container) instanceof CatalogTree.Read)) {
          return null;
        }
        var found = table(first, name);
        if (found != null) {
          return found;
        }
      }
      return null;
    }

    /** The table's columns, with their types; none yet where it reads them now. */
    List<Column> columns(Table table) {
      if (grid != null && table.equals(grid.table) && grid.columns != null) {
        return grid.columns;
      }
      var columns = CatalogTree.columns(data, table);
      if (columns == null) {
        if (live != null) {
          want(new Node.OfTable(connection, table));
        }
        return List.of();
      }
      return columns;
    }

    /** The table's already-cached foreign keys, without starting any background read. */
    List<ForeignKey> cachedForeignKeys(Table table) {
      var keys = CatalogTree.foreignKeys(data, table);
      return keys == null ? List.of() : keys;
    }

    /** The table's foreign keys in both directions; none yet where it reads them now. */
    List<ForeignKey> foreignKeys(Table table) {
      var keys = CatalogTree.foreignKeys(data, table);
      if (keys == null) {
        if (live != null) {
          want(new Node.OfTable(connection, table));
        }
        return List.of();
      }
      return keys;
    }

    /** The table's indexes, primary key first; none yet where it reads them now. */
    List<Index> indexes(Table table) {
      var indexes = CatalogTree.indexes(data, table);
      if (indexes == null) {
        if (live != null) {
          want(new Node.OfTable(connection, table));
        }
        return List.of();
      }
      return indexes;
    }

    /**
     * Sampled nested field paths of a MongoDB collection; starts a lazy background path scan if
     * not yet cached.
     */
    List<SampledPath> paths(Table table) {
      var paths = CatalogTree.paths(data, table);
      if (paths != null) {
        return paths;
      }
      if (live != null) {
        wantPaths(table);
      }
      return List.of();
    }

    private void wantPaths(Table table) {
      if (wantedPaths != null) {
        if (!wantedPaths.contains(table)) {
          wantedPaths.add(table);
        }
        return;
      }
      var node = new Node.OfTable(connection, table);
      var mine = askedPaths.get(table);
      if (mine != null
          && (live.pathScans.get(table) == mine.scan()
              || mine.live() == live && mine.forgetting() == live.forgetting)) {
        waitForPaths(node, table);
        return;
      }
      catalog = s.catalog;
      var scan = catalog.scanPaths(s, connection, table);
      if (scan != null) {
        askedPaths.put(table, new Asked(scan, live, live.forgetting));
      }
      waitForPaths(node, table);
    }

    private void waitForPaths(Node.OfTable node, Table table) {
      if (live.pathScans.get(table) instanceof CatalogTree.Scan x && x.asked != null) {
        waited.add(new Wait(live, node, x, true));
      }
    }

    /**
     * Routines of the current database's non-system schemas (or of the database where there are no
     * schemas). Starts background reads for unread containers only when {@code load} is true.
     */
    List<Routine> routines(boolean load) {
      var database = database();
      if (database == null || live == null) {
        return List.of();
      }
      var all = new ArrayList<Routine>();
      if (!schemas) {
        addRoutines(database.database(), load, all);
        return all;
      }
      if (load && CatalogTree.unread(live.levels.get(database))) {
        want(database);
      }
      for (var node : read(database)) {
        if (node instanceof Node.OfSchema(var _, var schema) && !schema.system()) {
          addRoutines(schema, load, all);
        }
      }
      return all;
    }

    /** Routines of the named schema (or database where there are no schemas). */
    Optional<List<Routine>> routinesIn(String name, boolean load) {
      var database = database();
      Node node = !schemas ? database(name) : schema(database, name);
      Container container = switch (node) {
        case Node.OfSchema(var _, var x) -> x;
        case Node.OfDatabase(var _, var d) -> d;
        case null, default -> null;
      };
      if (container == null) {
        return Optional.empty();
      }
      var list = new ArrayList<Routine>();
      addRoutines(container, load, list);
      return Optional.of(list);
    }

    /** Resolves a cached routine by optional schema and name, preferring the search path. */
    Routine routine(String schema, String name) {
      if (schema != null) {
        var in = routinesIn(schema, false);
        return in.map(rs -> matchRoutine(rs, name)).orElse(null);
      }
      var all = routines(false);
      if (schemas) {
        for (var first : path) {
          var found = matchRoutine(
              all.stream().filter(r -> same(r.container().name(), first)).toList(), name);
          if (found != null) {
            return found;
          }
        }
      }
      return matchRoutine(all, name);
    }

    private Routine matchRoutine(List<Routine> list, String name) {
      Routine fallback = null;
      for (var r : list) {
        if (r.name().equals(name)) {
          return r;
        }
        if (fallback == null && same(r.name(), name)) {
          fallback = r;
        }
      }
      return fallback;
    }

    private void addRoutines(Container container, boolean load, List<Routine> into) {
      var found = CatalogTree.routines(data, container);
      if (found != null) {
        into.addAll(found);
      } else if (load && live != null) {
        want(new Node.OfRoutines(connection, container));
      }
    }
  }
}
