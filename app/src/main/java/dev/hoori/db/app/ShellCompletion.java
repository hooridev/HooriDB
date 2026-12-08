package dev.hoori.db.app;

import com.rethinkj.ui.kit.Symbol;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.document.Lexer;
import dev.hoori.db.core.document.Script;
import dev.hoori.db.core.document.Shell;
import dev.hoori.db.core.document.ShellHelp;
import dev.hoori.db.core.document.SyntaxException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * What a console of the shell suggests, by the tokens before the word: after {@code db.} the
 * collections of the console's database and the methods of db, after a collection its methods,
 * after a call the methods of a cursor, after a dollar context-scoped operators, inside quoted
 * document keys or aggregation {@code "$field"} references the collection's fields and nested
 * paths, and else the fields of the statement's collection and the values the shell makes. Nothing
 * in a plain string value, a regular expression or a comment.
 */
record ShellCompletion() implements Suggestions.Strategy {

  private static final int FIELD_PRIORITY = 1;

  // A server of documents compares names as they are written.
  @Override
  public boolean exactNames(Provider provider) {
    return true;
  }

  private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z_$][\\w$]*");

  /** The methods of a cursor that find gives. */
  static final List<String> CURSOR_METHODS = List.of(
      "sort",
      "limit",
      "skip",
      "projection",
      "count",
      "explain",
      "pretty",
      "toArray",
      "hint",
      "maxTimeMS",
      "collation",
      "comment");

  /** An operator's dollar is not matched, so that {@code $set} also finds {@code $addToSet}. */
  @Override
  public String matched(String word) {
    return word.startsWith("$") ? word.substring(1) : word;
  }

  @Override
  public List<Suggestions.Candidate> candidates(
      Suggestions.Known known, String statement, int caret, String word) {
    var enclosing = enclosingNonCode(statement, caret);
    if (enclosing != null) {
      if (enclosing.kind() == Lexer.Kind.STRING) {
        return stringFieldCandidates(known, statement, enclosing, caret);
      }
      return List.of();
    }
    var before = statement.substring(0, Math.max(0, caret - word.length()));
    var code = codeTokens(before);
    int n = code.size();
    var last = n > 0 && code.getLast().end() == before.length() ? code.getLast() : null;
    if (word.startsWith("$")) {
      return operators(before);
    }
    if (last != null && last.kind() != Lexer.Kind.PUNCTUATION) {
      return List.of(); // the word goes on a name or a number, as 1.
    }
    boolean dot = n > 0 && code.getLast().is(before, '.');
    if (dot && is(before, code, n - 2, "db")) {
      return collections(known, statement, caret, word);
    }
    if (dot && collectionBefore(before, code)) {
      var into = methods(Script.READING_METHODS, Symbol.CODE, statement, caret, word);
      into.addAll(methods(Script.WRITING_METHODS, Symbol.EDIT, statement, caret, word));
      return into;
    }
    if (dot && is(before, code, n - 2, ")")) {
      return methods(CURSOR_METHODS, Symbol.CODE, statement, caret, word);
    }
    return fields(known, firstCollection(before, code));
  }

  private static List<Lexer.Token> codeTokens(String text) {
    return Lexer.tokens(text).stream()
        .filter(t -> t.kind() != Lexer.Kind.COMMENT)
        .toList();
  }

  /**
   * The string, comment, or regular expression token enclosing {@code caret}, or null when the
   * caret is in code.
   */
  private static Lexer.Token enclosingNonCode(String statement, int caret) {
    for (var token : Lexer.tokens(statement)) {
      boolean code = token.kind() == Lexer.Kind.NAME
          || token.kind() == Lexer.Kind.NUMBER
          || token.kind() == Lexer.Kind.PUNCTUATION;
      boolean end = caret == token.end() && (token.open() || token.kind() == Lexer.Kind.REGEX);
      if (!code && token.start() < caret && (caret < token.end() || end)) {
        return token;
      }
    }
    return null;
  }

  /**
   * Field and nested-path completions inside quoted document keys or aggregation {@code "$field"}
   * references. Plain string values return none.
   */
  private static List<Suggestions.Candidate> stringFieldCandidates(
      Suggestions.Known known, String statement, Lexer.Token stringToken, int caret) {
    var beforeString = statement.substring(0, stringToken.start());
    var code = codeTokens(beforeString);
    var collection = firstCollection(beforeString, code);
    if (collection == null) {
      return List.of();
    }
    var inner = statement.substring(stringToken.start() + 1, caret);
    boolean keyPosition = isObjectKeyPosition(beforeString, code);
    boolean fieldRef =
        !keyPosition && inner.startsWith("$") && isFieldRefPosition(beforeString, code);
    if (!keyPosition && !fieldRef) {
      return List.of();
    }
    var table = known.table(null, collection);
    if (table == null) {
      return List.of();
    }
    var typedPath = fieldRef ? inner.substring(1) : inner;
    var prefix = fieldRef ? "$" : "";
    int replaceFrom = stringToken.start() + 1;
    // Through the string's contents, keeping its closing quote: the whole field name is replaced.
    int replaceTo = stringToken.open() ? stringToken.end() : stringToken.end() - 1;
    char quote = statement.charAt(stringToken.start());
    var allFields = allFields(known, table);
    var into = new ArrayList<Suggestions.Candidate>();
    var lowerTyped = typedPath.toLowerCase(Locale.ROOT);
    for (var entry : allFields.entrySet()) {
      var field = entry.getKey();
      if (!lowerTyped.isEmpty() && !field.toLowerCase(Locale.ROOT).contains(lowerTyped)) {
        continue;
      }
      var shown = prefix + field;
      into.add(new Suggestions.Candidate(
          field,
          shown,
          escaped(shown, quote),
          Symbol.COLUMN_SINGLE,
          entry.getValue(),
          FIELD_PRIORITY,
          null,
          null,
          null,
          replaceFrom,
          replaceTo));
    }
    return into;
  }

  /** {@code text} as the contents of a string between {@code quote}s. */
  static String escaped(String text, char quote) {
    return text.replace("\\", "\\\\").replace(String.valueOf(quote), "\\" + quote);
  }

  private static boolean isObjectKeyPosition(String text, List<Lexer.Token> code) {
    if (code.isEmpty()) {
      return false;
    }
    var last = code.getLast();
    if (!last.is(text, '{') && !last.is(text, ',')) {
      return false;
    }
    var open = new ArrayDeque<Character>();
    for (var tok : code) {
      if (tok.kind() != Lexer.Kind.PUNCTUATION) {
        continue;
      }
      char c = text.charAt(tok.start());
      if (c == '{' || c == '[' || c == '(') {
        open.push(c);
      } else if ((c == '}' || c == ']' || c == ')') && !open.isEmpty()) {
        open.pop();
      }
    }
    return !open.isEmpty() && open.peek() == '{';
  }

  private static boolean isFieldRefPosition(String text, List<Lexer.Token> code) {
    if (code.isEmpty()) {
      return false;
    }
    var last = code.getLast();
    if (!last.is(text, ':') && !last.is(text, '[') && !last.is(text, ',')) {
      return false;
    }
    var scope = ShellHelp.operatorScope(text);
    return scope == ShellHelp.OperatorScope.EXPRESSION || scope == ShellHelp.OperatorScope.STAGE;
  }

  private static List<Suggestions.Candidate> operators(String before) {
    var scope = ShellHelp.operatorScope(before);
    return ShellHelp.operators(scope).stream()
        .map(o -> new Suggestions.Candidate(
            o.name().substring(1),
            o.name(),
            o.name(),
            Symbol.CODE,
            "operator",
            0,
            new Suggestions.Target.OfShell(o)))
        .toList();
  }

  /** The collections of the console's database, and the methods of db. */
  private static List<Suggestions.Candidate> collections(
      Suggestions.Known known, String statement, int caret, String word) {
    var into = new ArrayList<Suggestions.Candidate>();
    for (var table : known.tables()) {
      var name = table.name();
      var text = IDENTIFIER.matcher(name).matches() && !Script.DATABASE_METHODS.contains(name)
          ? name
          : "getCollection(" + Shell.quote(name) + ")";
      boolean view = table.kind() == Table.Kind.VIEW;
      into.add(new Suggestions.Candidate(
          name, name, text, view ? Symbol.EYE : Symbol.TABLE, view ? "view" : "collection", true));
    }
    into.addAll(methods(Script.DATABASE_METHODS, Symbol.CODE, statement, caret, word));
    return into;
  }

  private static List<Suggestions.Candidate> methods(
      Collection<String> methods, Symbol symbol, String statement, int caret, String word) {
    var into = new ArrayList<Suggestions.Candidate>();
    for (var method : methods) {
      var help = ShellHelp.method(method);
      var target = help == null ? null : new Suggestions.Target.OfShell(help);
      boolean takesArgs = help == null || !help.signature().endsWith("()");
      into.add(Suggestions.callCandidate(
          method, method, method, symbol, "method", 0, target, takesArgs, statement, caret, word));
    }
    return into;
  }

  /** The fields and nested paths of the collection, or null for none, and shell constructors. */
  private static List<Suggestions.Candidate> fields(Suggestions.Known known, String collection) {
    var into = new ArrayList<Suggestions.Candidate>();
    var table = collection == null ? null : known.table(null, collection);
    if (table != null) {
      allFields(known, table).forEach((field, type) -> {
        var text = IDENTIFIER.matcher(field).matches() ? field : Shell.quote(field);
        into.add(new Suggestions.Candidate(
            field, field, text, Symbol.COLUMN_SINGLE, type, FIELD_PRIORITY));
      });
    }
    for (var constructor : Shell.OFFERED) {
      into.add(new Suggestions.Candidate(
          constructor, constructor, constructor, Symbol.CODE, "value", false));
    }
    return into;
  }

  private static LinkedHashMap<String, String> allFields(Suggestions.Known known, Table table) {
    var fields = new LinkedHashMap<String, String>();
    for (var column : known.columns(table)) {
      fields.putIfAbsent(column.name(), column.type());
    }
    for (var path : known.paths(table)) {
      fields.putIfAbsent(path.field().name(), path.field().type());
    }
    return fields;
  }

  /** Whether the code ends in a collection's name and a dot, as {@code db.orders.}. */
  private static boolean collectionBefore(String text, List<Lexer.Token> code) {
    for (int k = 0; k < code.size(); k++) {
      var named = collection(text, code, k);
      if (named != null && named.next() == code.size() - 1) {
        return true;
      }
    }
    return false;
  }

  /** The first collection that the code names, or null. */
  private static String firstCollection(String text, List<Lexer.Token> code) {
    for (int k = 0; k < code.size(); k++) {
      var named = collection(text, code, k);
      if (named != null) {
        return named.name();
      }
    }
    return null;
  }

  /**
   * The collection that the text names at the offset, as the {@code orders} of {@code db.orders}
   * or the {@code getCollection('orders')} of {@code db.getCollection('orders')}; null for none,
   * as for the method of db that {@code db.stats()} calls.
   */
  static String collectionAt(String text, int offset) {
    var code = codeTokens(text);
    for (int k = 0; k < code.size() && code.get(k).start() <= offset; k++) {
      var named = collection(text, code, k);
      if (named != null
          && !is(text, code, named.next(), "(")
          && code.get(k + 2).start() <= offset
          && offset < code.get(named.next() - 1).end()) {
        return named.name();
      }
    }
    return null;
  }

  /** A collection that tokens name, and the index of the token after the name. */
  private record Named(String name, int next) {}

  /**
   * The collection that the code from the token at k names, as {@code db.orders}, {@code
   * db.system.users} up to its method, or {@code db.getCollection('orders')}; null for none.
   */
  private static Named collection(String text, List<Lexer.Token> code, int k) {
    if (!is(text, code, k, "db") || !is(text, code, k + 1, ".") || k + 2 >= code.size()) {
      return null;
    }
    var name = code.get(k + 2);
    if (name.kind() != Lexer.Kind.NAME) {
      return null;
    }
    if (is(text, code, k + 2, "getCollection")
        && is(text, code, k + 3, "(")
        && k + 5 < code.size()
        && code.get(k + 4).kind() == Lexer.Kind.STRING
        && !code.get(k + 4).open()) {
      var quoted = code.get(k + 4);
      int close = is(text, code, k + 5, ",") ? k + 6 : k + 5; // a comma may end its arguments
      if (is(text, code, close, ")")
          && name(text.substring(quoted.start(), quoted.end())) instanceof String named) {
        return new Named(named, close + 1);
      }
    }
    // shortcut: a name with dots is the collection's up to a name called after it.
    var dotted = new StringBuilder(text.substring(name.start(), name.end()));
    int j = k + 3;
    while (is(text, code, j, ".")
        && j + 1 < code.size()
        && code.get(j + 1).kind() == Lexer.Kind.NAME
        && !is(text, code, j + 2, "(")) {
      var part = code.get(j + 1);
      dotted.append('.').append(text, part.start(), part.end());
      j += 2;
    }
    return new Named(dotted.toString(), j);
  }

  // The string a closed string token holds, its escapes read, or null where it reads as none.
  private static Object name(String quoted) {
    try {
      return Shell.parse(quoted);
    } catch (SyntaxException _) {
      return null;
    }
  }

  // Whether the token at k is there and is the text.
  private static boolean is(String text, List<Lexer.Token> code, int k, String what) {
    if (k < 0 || k >= code.size()) {
      return false;
    }
    var token = code.get(k);
    return token.end() - token.start() == what.length() && text.startsWith(what, token.start());
  }
}
