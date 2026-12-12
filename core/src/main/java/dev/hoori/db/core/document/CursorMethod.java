package dev.hoori.db.core.document;

import dev.hoori.db.core.document.ShellHelp.Entry;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/** Cursor methods in completion order. Compatibility options are parsed but never sent. */
enum CursorMethod {
  SORT("sort", Scope.FIND, "({ field: 1 | -1 })", "Orders cursor results by the specified fields."),
  LIMIT("limit", Scope.FIND, "(n)", "Caps the number of documents returned by the cursor."),
  SKIP("skip", Scope.FIND, "(n)", "Skips the first n documents in the cursor."),
  PROJECTION("projection", Scope.FIND, "({ field: 1 | 0 })", "Specifies fields to return."),
  COUNT("count", Scope.FIND, "()", "Counts matching documents before skip and limit."),
  EXPLAIN("explain", Scope.BOTH, "([verbosity])", "Returns the query execution plan."),
  PRETTY(
      "pretty",
      Scope.BOTH,
      "()",
      "Accepted for shell compatibility. Choose a result view in the footer."),
  TO_ARRAY(
      "toArray",
      Scope.BOTH,
      "()",
      "Accepted for shell compatibility. HooriDB keeps reading results in batches."),
  ALLOW_DISK_USE(
      "allowDiskUse",
      Scope.BOTH,
      "([boolean])",
      "Allows the server to use temporary disk space. Defaults to true when called without arguments."),
  HINT(
      "hint",
      Scope.BOTH,
      "(indexName | keys)",
      "Forces the query planner to use a specific index."),
  MAX_TIME("maxTimeMS", Scope.BOTH, "(ms)", "Sets a server-side time limit in milliseconds."),
  COLLATION(
      "collation", Scope.BOTH, "({ locale, … })", "Specifies language-specific string rules."),
  COMMENT(
      "comment", Scope.BOTH, "(text)", "Attaches a comment to the query for logs and profiling."),
  PROJECT("project", Scope.FIND, "({ field: 1 | 0 })", "Alias for projection on a find cursor."),
  SIZE("size", Scope.FIND, "()", "Counts matching documents after skip and limit."),
  IT_COUNT("itcount", Scope.FIND, "()", "Counts matching documents after skip and limit."),
  READ_PREF("readPref"),
  NO_TIMEOUT("noCursorTimeout"),
  BATCH_SIZE("batchSize");

  private enum Scope {
    FIND,
    BOTH,
    COMPATIBILITY
  }

  private static final Map<String, CursorMethod> BY_NAME = Arrays.stream(values())
      .collect(Collectors.toUnmodifiableMap(m -> m.spelling, Function.identity()));
  static final List<Entry> FIND_METHODS = entries(true);
  static final List<Entry> AGGREGATE_METHODS = entries(false);

  private final String spelling;
  private final Scope scope;
  private final Entry help;

  CursorMethod(String spelling, Scope scope, String parameters, String summary) {
    this.spelling = spelling;
    this.scope = scope;
    this.help =
        new Entry(spelling, spelling + parameters, summary, Set.of(ShellHelp.OperatorScope.ALL));
  }

  CursorMethod(String spelling) {
    this.spelling = spelling;
    this.scope = Scope.COMPATIBILITY;
    this.help = null;
  }

  static CursorMethod named(String name) {
    return BY_NAME.get(name);
  }

  boolean findOnly() {
    return scope == Scope.FIND;
  }

  Entry help() {
    return help;
  }

  boolean terminal() {
    return this == COUNT || this == SIZE || this == IT_COUNT || this == EXPLAIN;
  }

  private static List<Entry> entries(boolean find) {
    return Arrays.stream(values())
        .filter(m -> m.scope == Scope.BOTH || find && m.findOnly())
        .map(m -> m.help)
        .toList();
  }
}
