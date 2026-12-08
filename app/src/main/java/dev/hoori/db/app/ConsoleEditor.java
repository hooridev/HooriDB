package dev.hoori.db.app;

import com.rethinkj.ui.App;
import com.rethinkj.ui.El;
import com.rethinkj.ui.editor.CodeEditor;
import com.rethinkj.ui.kit.Format;
import com.rethinkj.ui.kit.Icon;
import com.rethinkj.ui.kit.Symbol;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.execution.Failure;
import dev.hoori.db.core.sql.Parameters;
import dev.hoori.db.core.sql.Quoting;
import dev.hoori.db.core.sql.Statement;
import dev.hoori.db.core.sql.Statements;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * What a console's editor shows beyond the kit's: the place of the last run's error in its own
 * markup layer so it moves with edits, per-statement gutter run and outcome markers, statement
 * folding, and SQL/shell completions, quick documentation, go-to-table navigation and live checks
 * through {@link SqlAssist}. Only the app's thread uses it.
 */
final class ConsoleEditor {

  private static final String ERROR_LAYER = "error";
  private static final String STATEMENTS_LAYER = "statements";

  /** The last recorded outcome of one statement. */
  private record Ran(boolean failed, Duration took, String detail) {
    String tooltip() {
      var ms = took == null ? null : Format.DURATION.text(took);
      if (failed) {
        var said = ms == null ? "Failed" : "Failed after " + ms;
        return detail.isEmpty() ? said : said + " · " + detail;
      }
      if (ms == null) {
        return detail.isEmpty() ? "Ran" : detail;
      }
      return detail.isEmpty() ? "Ran in " + ms : "Ran in " + ms + " · " + detail;
    }

    Ran withDetail(String updated) {
      return new Ran(failed, took, updated);
    }
  }

  private final ConsoleTab tab;
  // The statements of the last run, each the very string that was sent, and its span in sentFrom:
  // two statements of equal text are told apart.
  private final Map<String, Statement> sent = new IdentityHashMap<>();
  private String sentFrom; // the text they were taken from
  // A text sent in place of one of those, as parameters or Explain rewrote it, to that one.
  private final Map<String, String> rewritten = new IdentityHashMap<>();
  // How parameters were bound into such a text, to find the server's place in the one rewritten.
  private final Map<String, Binding> bound = new IdentityHashMap<>();

  private record Binding(Map<String, String> values, Quoting quoting) {}

  private final Map<String, Ran> outcomes = new HashMap<>(); // last outcome by exact statement text
  private Statements marked; // the statements scan markers were last built for, or null
  int markersBuilt; // how often statement markers were rebuilt, which a test counts
  final Suggestions suggestions;
  private final SqlAssist assist;

  ConsoleEditor(ConsoleTab tab) {
    this.tab = tab;
    this.suggestions = new Suggestions(tab);
    this.assist = new SqlAssist(tab, () -> tab.id, tab.editor, suggestions, false);
  }

  /**
   * The statements to run, as the strings that go to the server, from the text where {@code from}
   * is where the statements' offsets count from; running drops the previous server error.
   */
  List<String> sent(String text, int from, List<Statement> statements) {
    clear();
    sent.clear();
    rewritten.clear();
    bound.clear();
    sentFrom = text;
    var sql = new ArrayList<String>(statements.size());
    for (var at : statements) {
      int start = from + at.start();
      int end = from + at.end();
      var one = text.substring(start, end);
      sent.put(one, new Statement(start, end));
      sql.add(one);
    }
    return sql;
  }

  /**
   * The statement failed: where the server says, the place is marked in its own markup layer for
   * the text it was sent from so it moves with edits, with the server's {@code words} (withheld
   * where they hold the password), and the caret goes there while the text has not changed.
   */
  void failed(String sql, Failure failure, Provider provider, String words) {
    // A text that parameters rewrote has its place found in the one they were bound into; one
    // rewritten otherwise has none in the editor's.
    var binding = bound.get(sql);
    var template = binding == null ? sql : rewritten.get(sql);
    Statement span = binding == null && rewritten.containsKey(sql) ? null : sent.get(template);
    var place =
        span == null || provider == null ? null : failure.place(sql, provider).orElse(null);
    if (place == null) {
      return;
    }
    if (binding != null) {
      var values = binding.values();
      var quoting = binding.quoting();
      place = new Failure.Place(
          Parameters.unbound(template, provider, values, quoting, place.start(), false),
          Parameters.unbound(template, provider, values, quoting, place.end(), true));
    }
    int from = span.start() + place.start();
    var error = new CodeEditor.Diagnostic(
        from, span.start() + place.end(), CodeEditor.Severity.ERROR, words);
    tab.editor.markup(ERROR_LAYER, sentFrom, List.of(error));
    if (sentFrom.equals(tab.text)) {
      tab.editor.select(from, from);
    }
  }

  /**
   * {@code from}, which {@link #sent} returned, goes to the server with the parameters' values
   * bound into it.
   */
  String bind(String from, Provider provider, Map<String, String> values, Quoting quoting) {
    var to = Parameters.bind(from, provider, values, quoting);
    if (!to.equals(from)) {
      rewritten.put(to, from);
      bound.put(to, new Binding(Map.copyOf(values), quoting));
    }
    return to;
  }

  /**
   * The statement as the editor has it, where parameters rewrote the one sent: what the console
   * shows and keeps of it, never the values bound, which may be a password.
   */
  String template(String sql) {
    return sql == null ? null : rewritten.getOrDefault(sql, sql);
  }

  /** Records a statement's outcome for its gutter marker, keyed by the exact sent SQL. */
  void recorded(String sql, boolean failed, Duration took, String detail) {
    if (sql == null) {
      return;
    }
    sql = rewritten.getOrDefault(sql, sql);
    outcomes.put(sql, new Ran(failed, took, detail == null ? "" : detail));
    marked = null;
  }

  /** Updates the row count shown in the gutter marker tooltip as further portions arrive. */
  void updateDetail(String sql, String detail) {
    if (sql == null) {
      return;
    }
    sql = rewritten.getOrDefault(sql, sql);
    var ran = outcomes.get(sql);
    if (ran != null && !ran.failed()) {
      outcomes.put(sql, ran.withDetail(detail == null ? "" : detail));
      marked = null;
    }
  }

  /**
   * Wires quick documentation, go-to-table navigation, live checks, and statement gutter markers
   * on the editor's state before {@link CodeEditor#codeEditor} builds it.
   */
  void prepare(State s, Language language, Provider provider) {
    boolean sql = provider != null && language instanceof Language.Sql;
    assist.prepare(s, provider, tab.database, tab.text, provider != null, sql);
    if (provider == null && !tab.isQuery()) {
      if (marked != null) {
        tab.editor.noMarkup(STATEMENTS_LAYER);
        tab.editor.foldRanges(List.of());
        marked = null;
      }
      return;
    }
    var scanned = tab.statements(language, provider);
    if (scanned == marked) {
      return;
    }
    marked = scanned;
    markersBuilt++;
    var statements = scanned.statements();
    if (statements.isEmpty()) {
      tab.editor.noMarkup(STATEMENTS_LAYER);
      tab.editor.foldRanges(List.of());
      return;
    }
    var markers = new ArrayList<CodeEditor.Marker>(statements.size());
    var spans = new ArrayList<Lines>();
    int counted = 0; // lines are counted on from the statement before, which comes earlier
    int line = 0;
    for (var stmt : statements) {
      var ran = outcomes.get(tab.text.substring(stmt.start(), stmt.end()));
      markers.add(marker(stmt.start(), ran, () -> tab.runStatement(s, stmt)));
      line += lines(tab.text, counted, stmt.start());
      counted = Math.max(counted, stmt.start());
      int firstLine = line;
      int lastLine = firstLine + lines(tab.text, stmt.start(), stmt.end() - 1);
      spans.add(new Lines(firstLine, lastLine));
    }
    tab.editor.markup(STATEMENTS_LAYER, tab.text, markers);
    tab.editor.foldRanges(folds(spans));
  }

  /**
   * The folds of the statements that span these lines, in order: each of more than one line, up to
   * the line before its last where the next statement begins on that line, so that folding it
   * does not hide that statement and its marker.
   */
  static List<El.Fold> folds(List<Lines> spans) {
    var folds = new ArrayList<El.Fold>();
    for (int k = 0; k < spans.size(); k++) {
      var span = spans.get(k);
      boolean shared = k + 1 < spans.size() && spans.get(k + 1).first() == span.last();
      int last = shared ? span.last() - 1 : span.last();
      if (last > span.first()) {
        folds.add(new El.Fold(span.first(), last));
      }
    }
    return folds;
  }

  /** The first and last line of a statement, from 0. */
  record Lines(int first, int last) {}

  /** A statement's gutter marker: to run it, or its last outcome, to run it again. */
  private static CodeEditor.Marker marker(int start, Ran ran, Runnable runIt) {
    if (ran == null) {
      return new CodeEditor.Marker(start, Symbol.PLAY, Icon.Variant.ACCENT, "Run statement", runIt);
    }
    if (ran.failed()) {
      return new CodeEditor.Marker(
          start, Symbol.ERROR_CIRCLE, Icon.Variant.DANGER, ran.tooltip(), runIt);
    }
    return new CodeEditor.Marker(
        start, Symbol.CHECKMARK_CIRCLE, Icon.Variant.SUCCESS, ran.tooltip(), runIt);
  }

  /** The line breaks in {@code text} from {@code from} to before {@code to}. */
  // As the editor breaks lines: at a line feed, and at a carriage return without one after it.
  static int lines(String text, int from, int to) {
    int line = 0;
    int limit = Math.min(to, text.length());
    for (int i = from; i < limit; i++) {
      char c = text.charAt(i);
      if (c == '\n' || (c == '\r' && (i + 1 == text.length() || text.charAt(i + 1) != '\n'))) {
        line++;
      }
    }
    return line;
  }

  /** The editor as built, with its completions. */
  El editor(State s, App<State> app, Language language, Provider provider, El editor) {
    return assist.complete(s, app, language, provider, tab.database, editor, false);
  }

  /** The console closes: the reads for its completions and quick documentation are given up. */
  void close() {
    assist.close();
  }

  /** The query tab switched target connection: forget old target's outcomes, errors and scans. */
  void clearForSwitch() {
    clear();
    assist.reset();
    tab.editor.foldRanges(List.of());
    sent.clear();
    rewritten.clear();
    bound.clear();
    sentFrom = null;
    outcomes.clear();
    marked = null;
  }

  private void clear() {
    tab.editor.noMarkup(ERROR_LAYER);
  }
}
