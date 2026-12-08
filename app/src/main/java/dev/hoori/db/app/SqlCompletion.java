package dev.hoori.db.app;

import com.rethinkj.ui.kit.Icon;
import com.rethinkj.ui.kit.Symbol;
import dev.hoori.db.core.catalog.ForeignKey;
import dev.hoori.db.core.catalog.Routine;
import dev.hoori.db.core.catalog.Schema;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.connection.Settings;
import dev.hoori.db.core.dialect.SyntaxDialect;
import dev.hoori.db.core.sql.Context;
import dev.hoori.db.core.sql.DataTypes;
import dev.hoori.db.core.sql.Functions;
import dev.hoori.db.core.sql.Keywords;
import dev.hoori.db.core.sql.Names;
import dev.hoori.db.core.sql.Ranking;
import dev.hoori.db.core.sql.SearchPath;
import dev.hoori.db.core.sql.Statements;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * What a console of SQL suggests, by what the statement asks for at the caret: after {@code
 * name.} the columns of the table, CTE, derived table or alias, or the tables of the schema; after
 * a conditional {@code JOIN} foreign-key joins ahead of CTEs, schemas and tables; after a join's
 * {@code ON} foreign-key conditions ahead of keywords, schemas, tables and columns; in {@code
 * INSERT INTO t (…)} the table's unused columns; where a table goes the CTEs, schemas and tables;
 * and else clause-aware keywords, functions, schemas, tables, and the columns of the statement's
 * tables and virtual sources.
 */
record SqlCompletion() implements Suggestions.Strategy {

  private static final int COLUMN_PRIORITY = 2;
  private static final int CLAUSE_KEYWORD_PRIORITY = 1;

  private static final Set<String> DDL_STARTERS = Set.of(
      "CREATE",
      "DROP",
      "ALTER",
      "TRUNCATE",
      "GRANT",
      "REVOKE",
      "VACUUM",
      "ANALYZE",
      "BEGIN",
      "COMMIT",
      "ROLLBACK");

  private static final Set<String> ORDER_BY_WORDS = Set.of("ASC", "DESC", "NULLS", "FIRST", "LAST");
  private static final Set<String> CONDITION_WORDS = Set.of(
      "AND", "OR", "NOT", "IS", "NULL", "IN", "BETWEEN", "LIKE", "ILIKE", "EXISTS", "CASE", "WHEN",
      "THEN", "ELSE", "END", "TRUE", "FALSE");
  private static final Set<String> SELECT_WORDS =
      Set.of("DISTINCT", "AS", "CASE", "WHEN", "THEN", "ELSE", "END", "CAST", "FROM");
  private static final Set<String> GROUP_BY_WORDS = Set.of("HAVING", "ORDER", "ROLLUP", "CUBE");
  private static final Set<String> SET_WORDS = Set.of("DEFAULT", "NULL", "WHERE", "RETURNING");
  private static final Pattern DISTINCT_ON =
      Pattern.compile("\\bDISTINCT\\s+ON\\s*$", Pattern.CASE_INSENSITIVE);
  private static final Pattern QUERY =
      Pattern.compile("[\\s(]*(SELECT|WITH)\\b", Pattern.CASE_INSENSITIVE);

  @Override
  public boolean exactNames(Provider provider) {
    return provider != null && provider.dialect().syntax().caseSensitiveNames();
  }

  @Override
  public List<Suggestions.Candidate> candidates(
      Suggestions.Known known, String statement, int caret, String word) {
    var provider = known.provider;
    var candidates = new ArrayList<Suggestions.Candidate>();
    if (provider == null) { // a workspace query before its target: the words all servers share
      var context = Context.at(statement, SyntaxDialect.STANDARD, caret);
      if (context.asked() == Context.Asked.TYPE) {
        dataTypes(null, candidates);
      } else if (context.asked() == Context.Asked.ANY || context.asked() == Context.Asked.ON) {
        keywords(known, SyntaxDialect.STANDARD.offeredWords(), context.clause(), candidates);
        functions(null, statement, caret, word, candidates);
      }
      return candidates;
    }
    var context = Context.at(statement, provider, caret);
    if (context.asked() == Context.Asked.NOTHING) {
      return List.of();
    }
    if (context.clause() == Context.Clause.INSERT_COLUMNS && context.asked() == Context.Asked.ANY) {
      insertColumns(known, context, candidates);
      return deduplicate(candidates);
    }
    switch (context.asked()) {
      case MEMBER -> member(known, context, statement, caret, word, candidates);
      case TYPE -> dataTypes(provider, candidates);
      case PROCEDURE -> {
        routines(known, true, true, statement, caret, word, candidates);
        schemas(known, candidates);
      }
      case TABLE -> {
        virtualTables(known, context, candidates);
        schemas(known, candidates);
        tables(known, candidates);
      }
      case JOIN -> {
        joins(known, context, candidates);
        virtualTables(known, context, candidates);
        schemas(known, candidates);
        tables(known, candidates);
      }
      case ON -> {
        conditions(known, context, candidates);
        any(known, provider, context, statement, caret, word, candidates);
      }
      default -> any(known, provider, context, statement, caret, word, candidates);
    }
    return deduplicate(candidates);
  }

  // A name of several tables or schemas is put in once for each kind of thing; a column's once
  // for each table and each name the statement gives it, which its entry names; a routine's once
  // per overload.
  private static List<Suggestions.Candidate> deduplicate(List<Suggestions.Candidate> candidates) {
    var once = new LinkedHashMap<String, Suggestions.Candidate>();
    for (var c : candidates) {
      String of = switch (c.target()) {
        case Suggestions.Target.OfColumn(var column) -> column.table() + "\0" + c.label();
        case Suggestions.Target.OfRoutine(var routine) ->
          routine.container() + "\0" + routine.label();
        case null, default -> c.label() != null ? c.label() : "";
      };
      once.putIfAbsent(c.text() + "\0" + c.symbol() + "\0" + of, c);
    }
    return List.copyOf(once.values());
  }

  private static void insertColumns(
      Suggestions.Known known, Context context, List<Suggestions.Candidate> candidates) {
    if (context.tables().isEmpty()) {
      return;
    }
    var target = context.tables().getFirst();
    var table = known.table(target.schema(), target.name());
    if (table == null) {
      return;
    }
    for (var column : known.columns(table)) {
      var name = column.name();
      boolean used = context.usedColumns().stream().anyMatch(u -> known.same(u, name));
      if (!used) {
        candidates.add(new Suggestions.Candidate(
            name,
            name,
            Names.quoted(name, known.provider),
            Symbol.COLUMN_SINGLE,
            column.type(),
            COLUMN_PRIORITY,
            new Suggestions.Target.OfColumn(column)));
      }
    }
  }

  private static void any(
      Suggestions.Known known,
      Provider provider,
      Context context,
      String statement,
      int caret,
      String word,
      List<Suggestions.Candidate> candidates) {
    if (context.clause() == Context.Clause.SELECT && word.isEmpty()) {
      wildcardExpansion(known, context, statement, caret, candidates);
    }
    keywords(known, Keywords.offered(provider), context.clause(), candidates);
    functions(provider, statement, caret, word, candidates);
    routines(known, false, false, statement, caret, word, candidates);
    selectAliases(known, context, candidates);
    virtualTables(known, context, candidates);
    schemas(known, candidates);
    tables(known, candidates);
    var namedTables = new LinkedHashMap<Context.Reference, Table>();
    var namedVirtuals = new LinkedHashMap<Context.Reference, Context.Virtual>();
    for (var reference : context.tables()) {
      var virtual = findVirtual(known, context, reference);
      if (virtual != null) {
        namedVirtuals.put(reference, virtual);
        continue;
      }
      var table = known.table(reference.schema(), reference.name());
      if (table != null) {
        namedTables.put(reference, table);
      }
    }
    // A name that two of them have goes in after its table, where SQL takes it so.
    boolean qualify = !context.bare() && namedTables.size() + namedVirtuals.size() > 1;
    namedTables.forEach((reference, table) -> {
      var lbl = label(reference, table, namedTables, known);
      var qual = qualify ? qualifier(reference, provider) : null;
      columns(known, table, lbl, qual, candidates);
    });
    namedVirtuals.forEach((reference, virtual) -> {
      var lbl = reference.alias() != null ? reference.alias() : virtual.name();
      var qual = qualify ? qualifier(reference, provider) : null;
      virtualColumns(known, virtual, lbl, qual, candidates);
    });
  }

  /**
   * Offers an "Expand columns" entry when the caret sits right after {@code *} or {@code alias.*}
   * in a {@code SELECT} list.
   */
  private static void wildcardExpansion(
      Suggestions.Known known,
      Context context,
      String statement,
      int caret,
      List<Suggestions.Candidate> into) {
    int pos = Math.min(caret, statement.length());
    if (pos <= 0 || statement.charAt(pos - 1) != '*') {
      return;
    }
    int replaceFrom = qualifierStart(statement, pos);
    String qualName = null;
    if (replaceFrom < pos - 1) {
      // The qualifier as the server reads it: folded where unquoted, else as quoted.
      var path = Context.at(statement, known.provider, pos - 1).path();
      if (path.size() != 1) {
        return;
      }
      qualName = path.getFirst();
    }
    var code = codeOnly(statement.substring(0, replaceFrom), known.provider);
    if (!startsProjectionItem(code)) {
      return;
    }
    // A bare star takes the tables of its own query alone, not those of the queries around it, and
    // a qualified one the innermost source of its name.
    var refs = qualName == null ? context.own() : innermost(known, context.tables(), qualName);
    boolean multi = refs.size() > 1;
    // Nor one that also takes the columns of a subquery without an alias, which it cannot name.
    if (qualName == null && (context.unnamed() || joinsShared(statement, multi))) {
      return;
    }
    var expanded = expandedColumns(known, context, refs, qualName, multi);
    if (expanded.isEmpty()) {
      return;
    }
    var joined = String.join(", ", expanded);
    var shown = statement.substring(replaceFrom, pos) + " → expand columns";
    into.add(new Suggestions.Candidate(
        "*",
        shown,
        joined,
        Symbol.TEXT_BULLET_LIST_LTR,
        expanded.size() + " columns",
        Ranking.FIRST,
        null,
        null,
        null,
        replaceFrom,
        pos));
  }

  /**
   * Where the name before a star at {@code pos - 1} starts, as in {@code alias.*} or {@code
   * "Alias".*}, or the star.
   */
  private static int qualifierStart(String statement, int pos) {
    if (pos < 2 || statement.charAt(pos - 2) != '.') {
      return pos - 1;
    }
    int qEnd = pos - 2;
    if (qEnd > 0 && (statement.charAt(qEnd - 1) == '"' || statement.charAt(qEnd - 1) == '`')) {
      int open = quoteStart(statement, qEnd - 1);
      return open >= 0 ? open : pos - 1;
    }
    int qStart = qEnd;
    while (qStart > 0
        && (Character.isLetterOrDigit(statement.charAt(qStart - 1))
            || statement.charAt(qStart - 1) == '_')) {
      qStart--;
    }
    return qStart < qEnd ? qStart : pos - 1;
  }

  /** Where the quoted name whose closing quote is at {@code close} opens, or -1. */
  private static int quoteStart(String statement, int close) {
    char quote = statement.charAt(close);
    int i = close - 1;
    while (i >= 0) {
      if (statement.charAt(i) != quote) {
        i--;
      } else if (i > 0 && statement.charAt(i - 1) == quote) {
        i -= 2; // a doubled quote within the name
      } else {
        return i;
      }
    }
    return -1;
  }

  /**
   * The text with its comments turned into white space, and its strings and quoted names into
   * a value that holds no parentheses.
   */
  private static String codeOnly(String text, Provider provider) {
    var code = new StringBuilder(text);
    for (var piece : Statements.pieces(text, provider)) {
      char fill = piece.kind() == Statements.Piece.Kind.COMMENT ? ' ' : 'x';
      if (piece.kind() != Statements.Piece.Kind.CODE) {
        for (int i = piece.start(); i < piece.end(); i++) {
          code.setCharAt(i, fill);
        }
      }
    }
    return code.toString();
  }

  // Only a projection's star: after SELECT, DISTINCT, DISTINCT ON (…), ALL or a comma of a
  // SELECT's own list, not count(*), a product or an argument of a call, as count(DISTINCT o.*),
  // which would turn one value into several; comments before it count as white space.
  private static boolean startsProjectionItem(String code) {
    int before = code.length();
    while (before > 0 && Character.isWhitespace(code.charAt(before - 1))) {
      before--;
    }
    if (before == 0) {
      return false;
    }
    // Where what the star follows starts: the comma, the parentheses of DISTINCT ON, the word.
    int start = switch (code.charAt(before - 1)) {
      case ',' -> before - 1;
      case ')' -> unclosed(code, before - 1);
      default -> {
        int word = before;
        while (word > 0 && Character.isLetter(code.charAt(word - 1))) {
          word--;
        }
        yield word;
      }
    };
    var previous = code.substring(Math.max(start, 0), before);
    boolean follows = switch (code.charAt(before - 1)) {
      case ',' -> true;
      case ')' -> start >= 0 && DISTINCT_ON.matcher(code.substring(0, start)).find();
      default ->
        previous.equalsIgnoreCase("SELECT")
            || previous.equalsIgnoreCase("DISTINCT")
            || previous.equalsIgnoreCase("ALL");
    };
    int open = follows ? unclosed(code, start) : -1;
    return follows && (open < 0 || QUERY.matcher(code).region(open + 1, before).lookingAt());
  }

  // The innermost parenthesis before end that is not closed before it, or -1.
  private static int unclosed(String code, int end) {
    int depth = 0;
    for (int k = end - 1; k >= 0; k--) {
      char c = code.charAt(k);
      if (c == ')') {
        depth++;
      } else if (c == '(') {
        if (depth == 0) {
          return k;
        }
        depth--;
      }
    }
    return -1;
  }

  // A bare star over USING or NATURAL joins gives their shared columns once, which a list cannot.
  private static boolean joinsShared(String statement, boolean multi) {
    var words = statement.toUpperCase(Locale.ROOT);
    return multi
        && (words.matches("(?s).*\\bUSING\\b.*") || words.matches("(?s).*\\bNATURAL\\b.*"));
  }

  /**
   * The columns a star stands for, qualified where it is or where there are several tables, or
   * none where a source's columns are not known in their order or not read yet.
   */
  private static List<String> expandedColumns(
      Suggestions.Known known,
      Context context,
      List<Context.Reference> refs,
      String qualName,
      boolean multi) {
    var expanded = new ArrayList<String>();
    for (var ref : refs) {
      if (qualName != null && !named(known, ref, qualName)) {
        continue;
      }
      String prefix = (qualName != null || multi) ? qualifier(ref, known.provider) + "." : "";
      if (!expandable(known, context, ref)) {
        return List.of();
      }
      var names = columnNamesOf(known, context, ref);
      if (names.isEmpty()) {
        return List.of(); // a table's columns not read yet: no expansion that leaves them out
      }
      for (var col : names) {
        expanded.add(prefix + Names.quoted(col, known.provider));
      }
    }
    return expanded;
  }

  /** The first of the references that goes by the name, the innermost, or none. */
  private static List<Context.Reference> innermost(
      Suggestions.Known known, List<Context.Reference> refs, String name) {
    return refs.stream().filter(ref -> named(known, ref, name)).limit(1).toList();
  }

  /** Whether a reference goes by the name: its alias where it has one, else its table's name. */
  private static boolean named(Suggestions.Known known, Context.Reference ref, String name) {
    return known.same(ref.alias() != null ? ref.alias() : ref.name(), name);
  }

  /**
   * Whether a source's columns are known in their order: a CTE or derived table whose stars come
   * with its own columns, or over a table whose columns are not read, keeps none, as its
   * projection's order is not kept.
   */
  private static boolean expandable(
      Suggestions.Known known, Context context, Context.Reference ref) {
    var virtual = findVirtual(known, context, ref);
    if (virtual == null) {
      return true;
    }
    if (!virtual.ordered()) {
      return false;
    }
    if (virtual.wildcards().isEmpty()) {
      return true;
    }
    if (virtual.renames() > 0) {
      return renamesFit(known, virtual);
    }
    // Its own columns before its wildcards' are known in order only where they rename the first.
    if (!virtual.columns().isEmpty()) {
      return false;
    }
    for (var wc : virtual.wildcards()) {
      var t = known.table(wc.schema(), wc.name());
      if (t == null || known.columns(t).isEmpty()) {
        return false;
      }
    }
    return true;
  }

  /**
   * Whether a column alias list over one table fits it: it names no more columns than the table
   * has, and the columns it gives are all of other names.
   */
  private static boolean renamesFit(Suggestions.Known known, Context.Virtual virtual) {
    if (virtual.wildcards().size() != 1) {
      return false;
    }
    var wc = virtual.wildcards().getFirst();
    var t = known.table(wc.schema(), wc.name());
    if (t == null) {
      return false;
    }
    var columns = known.columns(t);
    if (columns.isEmpty() || virtual.renames() > columns.size()) {
      return false;
    }
    var names = new ArrayList<>(virtual.columns());
    columns.stream().skip(virtual.renames()).forEach(c -> names.add(c.name()));
    var keys = new HashSet<String>();
    return names.stream().allMatch(name -> keys.add(known.key(name)));
  }

  private static List<String> columnNamesOf(
      Suggestions.Known known, Context context, Context.Reference ref) {
    var virtual = findVirtual(known, context, ref);
    if (virtual != null) {
      var names = new LinkedHashSet<>(virtual.columns());
      for (var wc : virtual.wildcards()) {
        var t = known.table(wc.schema(), wc.name());
        if (t != null) {
          known.columns(t).stream().skip(virtual.renames()).forEach(c -> names.add(c.name()));
        }
      }
      return List.copyOf(names);
    }
    var table = known.table(ref.schema(), ref.name());
    if (table == null) {
      return List.of();
    }
    return known.columns(table).stream().map(c -> c.name()).toList();
  }

  private static Context.Virtual findVirtual(
      Suggestions.Known known, Context context, Context.Reference ref) {
    return context.virtual(ref, known::same).orElse(null);
  }

  private static void virtualTables(
      Suggestions.Known known, Context context, List<Suggestions.Candidate> into) {
    // A derived source's alias names its own FROM item alone, no table to name.
    for (var v : context.virtuals().stream().filter(v -> !v.derived()).toList()) {
      var quoted = Names.quoted(v.name(), known.provider);
      into.add(new Suggestions.Candidate(
          v.name(), v.name(), quoted, Symbol.TABLE, "cte", COLUMN_PRIORITY));
    }
  }

  private static void virtualColumns(
      Suggestions.Known known,
      Context.Virtual virtual,
      String label,
      String qualifier,
      List<Suggestions.Candidate> into) {
    var seen = new HashSet<String>();
    for (var col : virtual.columns()) {
      if (seen.add(known.key(col))) {
        into.add(new Suggestions.Candidate(
            col,
            col,
            Names.quoted(col, known.provider),
            Symbol.COLUMN_SINGLE,
            "column",
            COLUMN_PRIORITY,
            null,
            label,
            qualifier,
            -1,
            -1));
      }
    }
    for (var wc : virtual.wildcards()) {
      var table = known.table(wc.schema(), wc.name());
      if (table == null) {
        continue;
      }
      // The first columns that a column alias list renames go by its names alone.
      for (var column : known.columns(table).stream().skip(virtual.renames()).toList()) {
        if (seen.add(known.key(column.name()))) {
          var name = column.name();
          into.add(new Suggestions.Candidate(
              name,
              name,
              Names.quoted(name, known.provider),
              Symbol.COLUMN_SINGLE,
              column.type(),
              COLUMN_PRIORITY,
              new Suggestions.Target.OfColumn(column),
              label,
              qualifier,
              -1,
              -1));
        }
      }
    }
  }

  /**
   * How the statement names the table, which tells apart a column name that two of its tables
   * have: its alias where no other table is named so, by alias or name, as in another arm of a
   * UNION; else its name,
   * with its schema or database where another table of the statement has that name.
   */
  private static String label(
      Context.Reference reference,
      Table table,
      Map<Context.Reference, Table> named,
      Suggestions.Known known) {
    var alias = reference.alias();
    if (alias != null
        && named.entrySet().stream()
            .noneMatch(other -> !other.getValue().equals(table)
                && known.same(
                    other.getKey().alias() != null
                        ? other.getKey().alias()
                        : other.getKey().name(),
                    alias))) {
      return alias;
    }
    for (var other : named.values()) {
      if (!other.equals(table) && known.same(other.name(), table.name())) {
        return table.container().name() + "." + table.name();
      }
    }
    return reference.name();
  }

  // A table of a join, or a CTE or derived table, with the names of its columns as the server
  // compares them, else null.
  private record Side(Context.Reference ref, Table table, String qualifier, Set<String> columns) {
    // Whether a key's table on this side is its own: its table, or one of its name where that is
    // not read yet or, for a CTE, where the CTE has the key's columns.
    boolean matches(Table candidate, List<String> keyColumns, Suggestions.Known known) {
      if (table != null) {
        return candidate.equals(table);
      }
      if (!known.same(candidate.name(), ref.name())) {
        return false;
      }
      if (columns != null) {
        return keyColumns.stream().allMatch(c -> columns.contains(known.key(c)));
      }
      if (ref.schema() != null) {
        return known.same(candidate.container().name(), ref.schema());
      }
      return !(candidate.container() instanceof Schema x) || known.unshadowed(x.name());
    }
  }

  private record Link(Table other, List<String> newCols, List<String> existingCols) {}

  /**
   * Foreign-key joins from each table named before the {@code JOIN} slot, in both directions, one
   * candidate per key inserting the table, optional alias and full {@code ON} condition.
   */
  private static void joins(
      Suggestions.Known known, Context context, List<Suggestions.Candidate> into) {
    var prior = context.left();
    if (prior.isEmpty()) {
      return;
    }
    var used = new ArrayList<>(context.tables());
    used.addAll(context.parenthesized());
    boolean aliased = used.stream().anyMatch(r -> r.alias() != null);
    for (var ref : prior) {
      if (findVirtual(known, context, ref) != null) {
        continue;
      }
      var table = known.table(ref.schema(), ref.name());
      if (table == null) {
        continue;
      }
      var keys = known.foreignKeys(table);
      var source = new Side(ref, table, qualifier(ref, known.provider), null);
      for (var key : ForeignKeys.outgoing(table, keys)) {
        addJoin(
            known,
            context,
            used,
            aliased,
            source,
            new Link(key.referenced(), key.referencedColumns(), key.columns()),
            into);
      }
      for (var key : ForeignKeys.incoming(table, keys)) {
        addJoin(
            known,
            context,
            used,
            aliased,
            source,
            new Link(key.table(), key.columns(), key.referencedColumns()),
            into);
      }
    }
  }

  private static void addJoin(
      Suggestions.Known known,
      Context context,
      List<Context.Reference> used,
      boolean aliased,
      Side source,
      Link link,
      List<Suggestions.Candidate> into) {
    if (Math.min(link.newCols().size(), link.existingCols().size()) == 0) {
      return;
    }
    var provider = known.provider;
    // A CTE of the table's name would take its place, so it goes in with its schema.
    boolean shadowed = context.virtuals().stream()
        .anyMatch(v -> !v.derived() && known.same(v.name(), link.other().name()));
    var tableRef = tableName(link.other(), known, shadowed);
    boolean needsAlias = aliased || alreadyUnaliased(used, known, link.other());
    String tableClause;
    String newQual;
    if (needsAlias) {
      var alias = Names.quoted(alias(link.other().name(), used, known), provider);
      tableClause = tableRef + " " + alias;
      newQual = alias;
    } else {
      tableClause = tableRef;
      newQual = tableRef;
    }
    var on = known.keywordCase == Settings.KeywordCase.LOWER ? " on " : " ON ";
    var full = tableClause
        + on
        + condition(newQual, link.newCols(), source.qualifier(), link.existingCols(), known);
    into.add(new Suggestions.Candidate(
        link.other().name(), full, full, Symbol.LINK, "join", Ranking.FIRST));
  }

  /**
   * Foreign-key {@code ON} conditions between the table just joined and every table named before
   * it in the statement, checking cached keys on both sides.
   */
  private static void conditions(
      Suggestions.Known known, Context context, List<Suggestions.Candidate> into) {
    var left = context.left();
    if (left.size() < 2) {
      return;
    }
    var joined = side(known, context, left.getLast());
    var joinedKeys =
        joined.table() == null ? List.<ForeignKey>of() : known.foreignKeys(joined.table());
    for (var prevRef : left.subList(0, left.size() - 1)) {
      var prev = side(known, context, prevRef);
      addConditions(joined, prev, joinedKeys, known, into);
      if (prev.table() != null) {
        addConditions(joined, prev, known.foreignKeys(prev.table()), known, into);
      }
    }
  }

  private static Side side(Suggestions.Known known, Context context, Context.Reference ref) {
    var qualifier = qualifier(ref, known.provider);
    if (findVirtual(known, context, ref) == null) {
      return new Side(ref, known.table(ref.schema(), ref.name()), qualifier, null);
    }
    var columns = new HashSet<String>();
    columnNamesOf(known, context, ref).forEach(c -> columns.add(known.key(c)));
    return new Side(ref, null, qualifier, columns);
  }

  private static void addConditions(
      Side joined,
      Side prev,
      List<ForeignKey> keys,
      Suggestions.Known known,
      List<Suggestions.Candidate> into) {
    for (var key : keys) {
      if (joined.matches(key.table(), key.columns(), known)
          && prev.matches(key.referenced(), key.referencedColumns(), known)) {
        addCondition(
            joined.qualifier(),
            key.columns(),
            prev.qualifier(),
            key.referencedColumns(),
            known,
            into);
      }
      if (joined.matches(key.referenced(), key.referencedColumns(), known)
          && prev.matches(key.table(), key.columns(), known)) {
        addCondition(
            joined.qualifier(),
            key.referencedColumns(),
            prev.qualifier(),
            key.columns(),
            known,
            into);
      }
    }
  }

  private static void addCondition(
      String leftQual,
      List<String> leftCols,
      String rightQual,
      List<String> rightCols,
      Suggestions.Known known,
      List<Suggestions.Candidate> into) {
    if (Math.min(leftCols.size(), rightCols.size()) == 0) {
      return;
    }
    var cond = condition(leftQual, leftCols, rightQual, rightCols, known);
    into.add(new Suggestions.Candidate(cond, cond, cond, Symbol.LINK, "condition", Ranking.FIRST));
  }

  private static String condition(
      String leftQual,
      List<String> leftCols,
      String rightQual,
      List<String> rightCols,
      Suggestions.Known known) {
    int count = Math.min(leftCols.size(), rightCols.size());
    var and = known.keywordCase == Settings.KeywordCase.LOWER ? " and " : " AND ";
    var sb = new StringBuilder();
    for (int i = 0; i < count; i++) {
      if (i > 0) {
        sb.append(and);
      }
      sb.append(leftQual)
          .append('.')
          .append(Names.quoted(leftCols.get(i), known.provider))
          .append(" = ")
          .append(rightQual)
          .append('.')
          .append(Names.quoted(rightCols.get(i), known.provider));
    }
    return sb.toString();
  }

  /** How an existing table reference is qualified in a join condition: alias, or as written. */
  private static String qualifier(Context.Reference ref, Provider provider) {
    if (ref.alias() != null) {
      return Names.quoted(ref.alias(), provider);
    }
    if (ref.schema() != null) {
      return Names.quoted(ref.schema(), provider) + "." + Names.quoted(ref.name(), provider);
    }
    return Names.quoted(ref.name(), provider);
  }

  /**
   * How a joined table is written: as it is where its name alone finds it and no CTE of the
   * statement takes its place, else with its schema, or on a server without schemas its database.
   */
  private static String tableName(Table other, Suggestions.Known known, boolean shadowed) {
    var name = Names.quoted(other.name(), known.provider);
    return !shadowed && other.equals(known.table(null, other.name()))
        ? name
        : Names.quoted(other.container().name(), known.provider) + "." + name;
  }

  // Whether the statement names a table of that name without an alias: the same table, or one of
  // another schema, which the server would not tell apart from the new one.
  private static boolean alreadyUnaliased(
      List<Context.Reference> used, Suggestions.Known known, Table other) {
    for (var ref : used) {
      if (ref.alias() == null && known.same(ref.name(), other.name())) {
        return true;
      }
    }
    return false;
  }

  /**
   * Short alias from the initials of {@code tableName}'s word parts ({@code order_items} -> {@code
   * oi}), appending a number on a clash with an existing alias, unaliased table name, or reserved
   * word.
   */
  private static String alias(
      String tableName, List<Context.Reference> prior, Suggestions.Known known) {
    var sb = new StringBuilder();
    for (var part : tableName.split("[^\\p{L}\\p{N}]+")) {
      if (!part.isEmpty()) {
        sb.appendCodePoint(Character.toLowerCase(part.codePointAt(0)));
      }
    }
    var base = sb.isEmpty() || !Character.isLetter(sb.codePointAt(0)) ? "t" : sb.toString();
    var candidate = base;
    for (int n = 2;
        taken(candidate, prior) || Keywords.isReserved(candidate, known.provider);
        n++) {
      candidate = base + n;
    }
    return candidate;
  }

  private static boolean taken(String name, List<Context.Reference> prior) {
    for (var ref : prior) {
      var used = ref.alias() != null ? ref.alias() : ref.name();
      if (used.equalsIgnoreCase(name)) {
        return true;
      }
    }
    return false;
  }

  private static void keywords(
      Suggestions.Known known,
      Set<String> words,
      Context.Clause clause,
      List<Suggestions.Candidate> candidates) {
    boolean lower = known.keywordCase == Settings.KeywordCase.LOWER;
    boolean insideQueryClause = clause != Context.Clause.NONE && clause != Context.Clause.FROM;
    Set<String> preferred = switch (clause) {
      case ORDER_BY -> ORDER_BY_WORDS;
      case WHERE, HAVING -> CONDITION_WORDS;
      case SELECT -> SELECT_WORDS;
      case GROUP_BY -> GROUP_BY_WORDS;
      case SET -> SET_WORDS;
      default -> Set.of();
    };
    for (var keyword : words) {
      if (insideQueryClause && DDL_STARTERS.contains(keyword)) {
        continue;
      }
      var written = lower ? keyword.toLowerCase(Locale.ROOT) : keyword;
      int priority = preferred.contains(keyword) ? CLAUSE_KEYWORD_PRIORITY : 0;
      candidates.add(
          new Suggestions.Candidate(written, written, written, null, "keyword", priority));
    }
  }

  private static void functions(
      Provider provider,
      String statement,
      int caret,
      String word,
      List<Suggestions.Candidate> candidates) {
    for (var fn : Functions.of(provider)) {
      boolean takesArgs = !fn.signature().startsWith(fn.name() + "()");
      candidates.add(Suggestions.callCandidate(
          fn.name(),
          fn.name(),
          fn.name(),
          Symbol.CODE,
          "function",
          0,
          new Suggestions.Target.OfFunction(fn),
          takesArgs,
          statement,
          caret,
          word));
    }
  }

  private static void dataTypes(Provider provider, List<Suggestions.Candidate> candidates) {
    for (var dt : DataTypes.of(provider)) {
      candidates.add(new Suggestions.Candidate(
          dt.name(),
          dt.name(),
          dt.name(),
          Symbol.CODE,
          "type",
          CLAUSE_KEYWORD_PRIORITY,
          new Suggestions.Target.OfDataType(dt)));
    }
  }

  private static void selectAliases(
      Suggestions.Known known, Context context, List<Suggestions.Candidate> candidates) {
    for (var alias : context.selectAliases()) {
      candidates.add(new Suggestions.Candidate(
          alias,
          alias,
          Names.quoted(alias, known.provider),
          Symbol.COLUMN_SINGLE,
          "alias",
          COLUMN_PRIORITY));
    }
  }

  private static void routines(
      Suggestions.Known known,
      boolean proceduresOnly,
      boolean load,
      String statement,
      int caret,
      String word,
      List<Suggestions.Candidate> candidates) {
    for (var r : known.routines(load)) {
      if (proceduresOnly != (r.kind() == Routine.Kind.PROCEDURE)) {
        continue;
      }
      boolean onPath = !(r.container() instanceof Schema)
          || known.path.contains(r.container().name());
      var insertName = onPath
          ? Names.quoted(r.name(), known.provider)
          : Names.quoted(r.container().name(), known.provider) + "."
              + Names.quoted(r.name(), known.provider);
      var shown = onPath ? r.name() : r.container().name() + "." + r.name();
      addRoutine(
          r,
          shown,
          insertName,
          proceduresOnly ? COLUMN_PRIORITY : 0,
          statement,
          caret,
          word,
          candidates);
    }
  }

  private static void addRoutine(
      Routine routine,
      String shown,
      String insertName,
      int priority,
      String statement,
      int caret,
      String word,
      List<Suggestions.Candidate> candidates) {
    var kind = routine.kind() == Routine.Kind.PROCEDURE ? "procedure" : "function";
    candidates.add(Suggestions.callCandidate(
        routine.name(),
        shown,
        insertName,
        Symbol.CODE,
        kind,
        priority,
        new Suggestions.Target.OfRoutine(routine),
        !routine.arguments().isEmpty(),
        statement,
        caret,
        word));
  }

  /** After {@code name.}: the columns of the table, CTE or alias, or else the tables and routines of the schema. */
  private static void member(
      Suggestions.Known known,
      Context context,
      String statement,
      int caret,
      String word,
      List<Suggestions.Candidate> into) {
    var path = context.path();
    var last = path.getLast();
    if (path.size() >= 2) {
      var table = known.table(path.get(path.size() - 2), last);
      if (table != null) {
        columns(known, table, into);
      }
      return;
    }
    if (referenceColumns(known, context, last, into)) {
      return;
    }
    for (var virtual : context.virtuals()) {
      if (known.same(virtual.name(), last)) {
        virtualColumns(known, virtual, null, null, into);
        return;
      }
    }
    var schema = known.tablesIn(last);
    if (schema.isPresent()) {
      schemaMembers(
          known,
          context.clause() == Context.Clause.CALL,
          last,
          schema.get(),
          statement,
          caret,
          word,
          into);
      return;
    }
    var table = known.table(null, last);
    if (table != null) {
      columns(known, table, into);
    }
  }

  /** The tables and functions of a schema, or after {@code CALL} its procedures alone. */
  private static void schemaMembers(
      Suggestions.Known known,
      boolean call,
      String schemaName,
      List<Table> tables,
      String statement,
      int caret,
      String word,
      List<Suggestions.Candidate> into) {
    if (!call) {
      tables(known, tables, into);
    }
    var routines = known.routinesIn(schemaName, call).orElse(List.of());
    for (var r : routines) {
      if (call == (r.kind() == Routine.Kind.PROCEDURE)) {
        addRoutine(
            r,
            r.name(),
            Names.quoted(r.name(), known.provider),
            call ? COLUMN_PRIORITY : 0,
            statement,
            caret,
            word,
            into);
      }
    }
  }

  /** The columns of the table or CTE the statement names so, if it names one so: whether it does. */
  private static boolean referenceColumns(
      Suggestions.Known known, Context context, String name, List<Suggestions.Candidate> into) {
    for (var reference : context.tables()) {
      if (!named(known, reference, name)) {
        continue;
      }
      var virtual = findVirtual(known, context, reference);
      if (virtual != null) {
        virtualColumns(known, virtual, null, null, into);
        return true;
      }
      var table = known.table(reference.schema(), reference.name());
      if (table != null) {
        columns(known, table, into);
      }
      return true;
    }
    return false;
  }

  /** The schemas of its database, or where there are none within databases, the databases. */
  private static void schemas(Suggestions.Known known, List<Suggestions.Candidate> into) {
    for (var node : known.schemasOrDatabases()) {
      switch (node) {
        case Node.OfSchema x ->
          into.add(candidate(known, x.schema().name(), Glyphs.SCHEMA, "schema"));
        case Node.OfDatabase d ->
          into.add(candidate(known, d.database().name(), Symbol.DATABASE, "database"));
        default -> {
          // Nothing else stands beside schemas and databases.
        }
      }
    }
  }

  /**
   * The tables and views of its database: as they are where the search path finds them, with
   * their schema where it does not or an earlier schema on it has the name, so that the name
   * inserted is one the server takes for that table; those it finds first.
   */
  private static void tables(Suggestions.Known known, List<Suggestions.Candidate> into) {
    var provider = known.provider;
    var found = new HashMap<String, Boolean>(); // by schema: whether no unread one comes before
    for (var named : SearchPath.tables(known.path, known.tables(), known::key)) {
      var table = named.table();
      if (!(table.container() instanceof Schema(var _, var schema, var _))) {
        tables(known, List.of(table), into);
      } else if (!named.qualified()) {
        // While an earlier schema on the path is not read, the server may take another table
        // for the name: the entry claims none.
        boolean sure = found.computeIfAbsent(schema, known::unshadowed);
        into.add(candidate(
            table,
            table.name(),
            Names.quoted(table.name(), provider),
            sure ? new Suggestions.Target.OfTable(table) : null));
      } else {
        into.add(candidate(
            table,
            schema + "." + table.name(),
            Names.quoted(schema, provider) + "." + Names.quoted(table.name(), provider),
            new Suggestions.Target.OfTable(table)));
      }
    }
  }

  private static void tables(
      Suggestions.Known known, List<Table> tables, List<Suggestions.Candidate> into) {
    for (var table : tables) {
      into.add(candidate(
          table,
          table.name(),
          Names.quoted(table.name(), known.provider),
          new Suggestions.Target.OfTable(table)));
    }
  }

  /** A table or view, as it is listed and put in, standing for the target, or null for none. */
  private static Suggestions.Candidate candidate(
      Table table, String shown, String text, Suggestions.Target target) {
    return new Suggestions.Candidate(
        table.name(),
        shown,
        text,
        Glyphs.table(table.kind()),
        Glyphs.kind(table.kind()),
        0,
        target);
  }

  /** The table's columns, of the statement, with their types; read if need be. */
  private static void columns(
      Suggestions.Known known, Table table, List<Suggestions.Candidate> into) {
    columns(known, table, null, null, into);
  }

  /** As above, of the table the statement names so ({@code label}), or null. */
  private static void columns(
      Suggestions.Known known,
      Table table,
      String label,
      String qualifier,
      List<Suggestions.Candidate> into) {
    for (var column : known.columns(table)) {
      var name = column.name();
      into.add(new Suggestions.Candidate(
          name,
          name,
          Names.quoted(name, known.provider),
          Symbol.COLUMN_SINGLE,
          column.type(),
          COLUMN_PRIORITY,
          new Suggestions.Target.OfColumn(column),
          label,
          qualifier,
          -1,
          -1));
    }
  }

  private static Suggestions.Candidate candidate(
      Suggestions.Known known, String name, Icon symbol, String kind) {
    return new Suggestions.Candidate(
        name, name, Names.quoted(name, known.provider), symbol, kind, false);
  }
}
