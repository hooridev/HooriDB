package dev.hoori.db.core.sql;

import dev.hoori.db.core.dialect.SyntaxDialect;
import dev.hoori.db.core.sql.Statements.Piece;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Groups statement pieces into the words, numbers and operators used for SQL layout. */
record LayoutTokens(String text, List<Piece> pieces, SyntaxDialect syntax) {
  enum Kind {
    WORD,
    NUMBER,
    PARAMETER,
    QUOTED,
    STRING,
    COMMENT,
    OPERATOR,
    PUNCTUATION
  }

  record Token(Kind kind, int start, int end, boolean afterDot, boolean executable) {
    boolean plainComment() {
      return kind == Kind.COMMENT && !executable;
    }
  }

  private static final Set<String> FOUR_CHAR_OPS = Set.of("!~~*");
  private static final Set<String> THREE_CHAR_OPS =
      Set.of("<=>", "->>", "#>>", "!~*", "!~~", "~~*", "||/");
  private static final Set<String> TWO_CHAR_OPS = Set.of(
      "<>", "!=", "<=", ">=", "||", "&&", "::", "->", "#>", "#-", "@>", "<@", "?&", "?|", "<<",
      ">>", ":=", "=>", "~*", "!~", "~~", "@@", "|/", "^@", "**");

  List<Token> read() {
    var tokens = new ArrayList<Token>();
    int k = 0;
    while (k < pieces.size()) {
      var piece = pieces.get(k);
      int next = k + 1;
      switch (piece.kind()) {
        case COMMENT ->
          tokens.add(new Token(
              Kind.COMMENT, piece.start(), piece.end(), false, isExecutable(piece.start())));
        case STRING -> tokens.add(new Token(Kind.STRING, piece.start(), piece.end(), false, false));
        case PARAMETER ->
          tokens.add(new Token(Kind.PARAMETER, piece.start(), piece.end(), false, false));
        case QUOTED -> tokens.add(new Token(Kind.QUOTED, piece.start(), piece.end(), false, false));
        case CODE -> next = codeToken(k, tokens);
      }
      k = next;
    }
    return tokens;
  }

  private boolean isExecutable(int at) {
    for (var opening : syntax.executableComments()) {
      if (text.startsWith(opening, at)) {
        return true;
      }
    }
    return false;
  }

  private int codeToken(int k, List<Token> tokens) {
    int start = pieces.get(k).start();
    char c = text.charAt(start);
    if (isDigit(c)) {
      return numberToken(k, tokens);
    }
    if (isWordStart(c)) {
      int last = k;
      while (adjacentCode(last) && isWordPart(character(last + 1))) {
        last++;
      }
      boolean afterDot = afterDot(tokens);
      tokens.add(new Token(Kind.WORD, start, pieces.get(last).end(), afterDot, false));
      return last + 1;
    }
    if ("()[]{},;.".indexOf(c) >= 0) {
      tokens.add(new Token(Kind.PUNCTUATION, start, start + 1, false, false));
      return k + 1;
    }
    int opLen = operatorLength(k);
    tokens.add(new Token(Kind.OPERATOR, start, start + opLen, false, false));
    return k + opLen;
  }

  private int numberToken(int k, List<Token> tokens) {
    int start = pieces.get(k).start();
    int last = numberEnd(k);
    if (!hexadecimal(k)) {
      // Two consecutive dots start a range, not a fractional part.
      if (follows(last, '.') && !follows(last + 1, '.')) {
        last = numberEnd(last + 1);
      }
      if (signedExponent(last)) {
        last = numberEnd(last + 2);
      }
    }
    tokens.add(new Token(Kind.NUMBER, start, pieces.get(last).end(), false, false));
    return last + 1;
  }

  private int numberEnd(int last) {
    while (adjacentCode(last) && isNumberPart(character(last + 1))) {
      last++;
    }
    return last;
  }

  private boolean hexadecimal(int k) {
    return character(k) == '0' && (follows(k, 'x') || follows(k, 'X'));
  }

  private boolean signedExponent(int last) {
    char end = character(last);
    return (end == 'e' || end == 'E')
        && (follows(last, '+') || follows(last, '-'))
        && adjacentCode(last + 1)
        && isDigit(character(last + 2));
  }

  private char character(int k) {
    return text.charAt(pieces.get(k).start());
  }

  private boolean follows(int k, char expected) {
    return adjacentCode(k) && character(k + 1) == expected;
  }

  private int operatorLength(int k) {
    int start = pieces.get(k).start();
    int max = 1;
    while (max < 4 && adjacentCode(k + max - 1)) {
      max++;
    }
    if (max >= 4 && FOUR_CHAR_OPS.contains(text.substring(start, start + 4))) {
      return 4;
    }
    if (max >= 3 && THREE_CHAR_OPS.contains(text.substring(start, start + 3))) {
      return 3;
    }
    if (max >= 2 && TWO_CHAR_OPS.contains(text.substring(start, start + 2))) {
      return 2;
    }
    return 1;
  }

  private boolean adjacentCode(int k) {
    return k + 1 < pieces.size()
        && pieces.get(k + 1).kind() == Piece.Kind.CODE
        && pieces.get(k + 1).start() == pieces.get(k).end();
  }

  private boolean afterDot(List<Token> tokens) {
    for (int i = tokens.size() - 1; i >= 0; i--) {
      var token = tokens.get(i);
      if (token.plainComment()) {
        continue;
      }
      return token.kind() == Kind.PUNCTUATION && text.charAt(token.start()) == '.';
    }
    return false;
  }

  private static boolean isDigit(char c) {
    return c >= '0' && c <= '9';
  }

  private static boolean isNumberPart(char c) {
    return isDigit(c) || (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c == '_';
  }

  private boolean isWordStart(char c) {
    return (c >= 'a' && c <= 'z')
        || (c >= 'A' && c <= 'Z')
        || c == '_'
        || c == '$'
        || c >= 0x80
        || c == '@' && syntax.userVariables();
  }

  private boolean isWordPart(char c) {
    return isWordStart(c) || isDigit(c);
  }
}
