package dev.hoori.db.core.dialect;

import dev.hoori.db.core.sql.Quoting;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** The lexical rules of a provider's SQL, and how its server reads names and key words. */
public interface SyntaxDialect {

  /** Dialect-neutral standard SQL lexical rules, used before a target connection is chosen. */
  SyntaxDialect STANDARD = new StandardSql();

  /** The character that quotes an identifier, doubled inside it. */
  char identifierQuote();

  /** Whether a backslash escapes in a plain string unless a setting of the server says not. */
  boolean backslashEscapes();

  /**
   * Whether a backslash escapes in a plain string after the statement, which sets that for its
   * session, as the server then reads it; empty where it sets nothing of it.
   */
  Optional<Boolean> escapesAfter(CharSequence statement);

  // Its default methods initialize it, and STANDARD with it, as each dialect is initialized; so
  // StandardSql reads the dialects only once it is asked.

  /** How a session reads strings and names unless a setting of the server says otherwise. */
  default Quoting quoting() {
    return new Quoting(backslashEscapes(), false);
  }

  /**
   * How a session reads strings and names after the statement, which sets that for it; empty where
   * it sets nothing of it.
   */
  default Optional<Quoting> quotingAfter(CharSequence statement) {
    return escapesAfter(statement).map(escapes -> new Quoting(escapes, false));
  }

  /**
   * The query whose one value is the setting of a session that says how it reads strings and names,
   * which {@link #quotingOf} reads; empty where none is read.
   */
  default Optional<String> quotingQuery() {
    return Optional.empty();
  }

  /** How a session reads strings and names whose setting {@link #quotingQuery} read as the value. */
  default Quoting quotingOf(String setting) {
    return quoting();
  }

  /** Whether a setting of a session may have brackets quote a name, as MariaDB's MSSQL mode. */
  default boolean bracketNames() {
    return false;
  }

  /** Whether the session cannot change its quoting rules. */
  default boolean fixedQuoting() {
    return false;
  }

  /** Whether backticks and square brackets also quote identifiers, with no escaping of ]. */
  default boolean extraIdentifierQuotes() {
    return false;
  }

  /** Whether a backtick quotes a name. */
  default boolean backtickNames() {
    return extraIdentifierQuotes();
  }

  /** Whether // starts a line comment. */
  default boolean slashComments() {
    return false;
  }

  /** Whether a dollar-quoted string can also have a nonempty tag. */
  default boolean taggedDollarQuotes() {
    return dollarQuotedStrings();
  }

  /** Whether a CREATE TRIGGER body ends at a semicolon followed by END. */
  default boolean triggerBodies() {
    return false;
  }

  /** Whether 0xFF and X'FF' are hex integer and blob literals. */
  default boolean hexLiterals() {
    return false;
  }

  /** Whether @name, $name and ?NNN are parameters too. */
  default boolean nativeParameters() {
    return false;
  }

  /** Whether ?, ?NNN and $NNN are positional parameters alongside standard named parameters. */
  default boolean numberedParameters() {
    return false;
  }

  /** Whether a double quote begins a string, as a single one does. */
  boolean doubleQuotedStrings();

  /** Whether {@code E'…'} is a string in which a backslash always escapes. */
  boolean escapeStrings();

  /** Whether {@code $tag$…$tag$} is a string. */
  boolean dollarQuotedStrings();

  /** Whether {@code --} begins a comment only before a space or a control character. */
  boolean dashCommentNeedsSpace();

  /** Whether {@code #} begins a comment to the end of the line. */
  boolean hashComments();

  /** Whether a {@code /*} comment nests in another. */
  boolean nestedComments();

  /**
   * What begins a comment whose text the server runs as code, as a server new enough for the
   * version that may follow does; empty where it has none.
   */
  List<String> executableComments();

  /** Whether its clients take a line {@code DELIMITER x} as the terminator from then on. */
  boolean clientDelimiter();

  /**
   * Whether the body of a {@code CREATE FUNCTION} or {@code PROCEDURE} may be {@code BEGIN ATOMIC
   * … END}, whose semicolons do not end the statement, as its client reads them.
   */
  boolean atomicBodies();

  /** Whether {@code @name} is one word, a variable of the session. */
  boolean userVariables();

  /** Whether a {@code LIMIT} bounds the rows an {@code UPDATE} or {@code DELETE} changes. */
  boolean limitBoundsChanges();

  /** Whether the server folds a name that is not quoted to lower case. */
  boolean foldsNamesToLowerCase();

  /** The catalog spelling of an unquoted identifier. */
  default String foldName(String name) {
    return foldsNamesToLowerCase() ? name.toLowerCase(java.util.Locale.ROOT) : name;
  }

  /** Whether the server tells names apart by case. */
  boolean caseSensitiveNames();

  /**
   * The names the server gives the columns of a {@code VALUES} list where nothing names them,
   * from the values of its first row as the statement writes them; empty where they are not known.
   */
  List<String> valuesColumns(List<String> firstRow);

  /** The words its server reserves, in upper case, which a name must be quoted to be. */
  Set<String> reservedWords();

  /**
   * The words completion offers, in upper case: the reserved ones and the non-reserved ones typed
   * often.
   */
  Set<String> offeredWords();

  /**
   * The keywords, in upper case, after which a statement carries a password in a string, as {@code
   * PASSWORD} does in {@code CREATE ROLE r PASSWORD '…'}: where a statement's text is kept, as in
   * the statement log, its strings after the first of them are masked, and so is a string that
   * names one of them with a value, as {@code 'password=…'}.
   */
  Set<String> passwordWords();

  /** Whether {@code SELECT} output aliases may be referenced in a {@code HAVING} clause. */
  boolean aliasesInHaving();

  /**
   * Whether a target of {@code UPDATE}'s {@code SET} may name its table, as in MySQL's {@code
   * UPDATE a JOIN b ON … SET a.x = …}; PostgreSQL's takes a column of the updated table alone.
   */
  boolean qualifiedSetTargets();

  /**
   * Whether {@code OFFSET} starts its clause wherever it stands, as PostgreSQL reserves it; where
   * not, as on MySQL, it may name a column and starts one only after {@code LIMIT n} or before
   * {@code n ROWS}.
   */
  boolean bareOffset();

  /** Whether {@code ::type} is a type-cast operator. */
  boolean doubleColonCast();

  /** Data type names valid in type casts ({@code CAST(… AS …)} or {@code ::}). */
  List<String> castTypes();
}
