package dev.hoori.db.core.document;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Values and source positions of one shell call. Missing arguments point at the closing parenthesis. */
record ShellArguments(List<Object> values, List<Integer> starts, int end) {
  static ShellArguments read(Shell.Reader r) throws SyntaxException {
    r.expect('(', "( is missing");
    var values = new ArrayList<>();
    var starts = new ArrayList<Integer>();
    r.space();
    while (r.peek() != ')') {
      starts.add(r.at);
      values.add(r.value());
      r.space();
      if (r.peek() == ')') {
        break;
      }
      r.expect(',', "A comma or ) is missing");
      r.space();
    }
    int end = r.at;
    r.expect(')', ") is missing");
    // A shell value can be null.
    return new ShellArguments(Collections.unmodifiableList(values), List.copyOf(starts), end);
  }

  int at(int index) {
    return index < starts.size() ? starts.get(index) : end;
  }

  Object first() {
    return values.isEmpty() ? null : values.getFirst();
  }

  Document document(int index, String method) throws SyntaxException {
    if (index < values.size() && values.get(index) instanceof Document d) {
      return d;
    }
    throw new SyntaxException(
        method + " needs a document in braces as its " + ordinal(index) + " argument", at(index));
  }

  String string(int index, String method) throws SyntaxException {
    if (index < values.size() && values.get(index) instanceof String s) {
      return s;
    }
    throw new SyntaxException(
        method + " needs a string in quotes as its " + ordinal(index) + " argument", at(index));
  }

  Object whole(String method) throws SyntaxException {
    var value = first();
    if (value instanceof Integer || value instanceof Long) {
      return value;
    }
    throw new SyntaxException(method + " needs a whole number", at(0));
  }

  private static String ordinal(int index) {
    return switch (index) {
      case 0 -> "first";
      case 1 -> "second";
      case 2 -> "third";
      default -> (index + 1) + "th";
    };
  }
}
