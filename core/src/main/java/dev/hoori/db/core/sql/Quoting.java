package dev.hoori.db.core.sql;

/**
 * How a session reads strings and names by settings of its own, which a text need not show, as
 * MariaDB's and MySQL's {@code sql_mode}.
 *
 * @param escapes whether a backslash escapes in a plain string
 * @param brackets whether {@code [name]} quotes a name, with {@code ]]} for a bracket in it, as
 *     MariaDB's {@code MSSQL} mode reads it
 * @param quotedNames whether double quotes quote a name rather than a string, as {@code
 *     ANSI_QUOTES} and the modes that set it, {@code MSSQL} among them, have them
 */
public record Quoting(boolean escapes, boolean brackets, boolean quotedNames) {

  /**
   * Finds the closing quote in {@code [from, end)}, or returns {@code end} for unfinished text.
   * Start just after the opening quote or at the start of a continuation line. A doubled quote
   * stands for itself.
   */
  public static int closingQuote(String text, int from, int end, char quote, boolean backslash) {
    int i = from;
    while (i < end) {
      char c = text.charAt(i++);
      if (backslash && c == '\\' && i < end) {
        i++;
      } else if (c == quote) {
        if (i == end || text.charAt(i) != quote) {
          return i - 1;
        }
        i++;
      }
    }
    return end;
  }

  /** As a session reads them with brackets around names or none, and double quotes so too. */
  public Quoting(boolean escapes, boolean brackets) {
    this(escapes, brackets, brackets);
  }
}
