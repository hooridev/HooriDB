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

  /** As a session reads them with brackets around names or none, and double quotes so too. */
  public Quoting(boolean escapes, boolean brackets) {
    this(escapes, brackets, brackets);
  }
}
