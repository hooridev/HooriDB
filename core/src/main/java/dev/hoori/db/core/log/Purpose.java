package dev.hoori.db.core.log;

/** What a statement or a command was sent for. */
public enum Purpose {
  /** Reading the catalog: databases, schemas, tables and their columns. */
  CATALOG,
  /** Reading a table's rows: a page, a whole value, a count or an estimate of its rows. */
  ROWS,
  /**
   * Writing changes of a table's rows: checking whether the table can be changed, checking each row
   * and writing the changes. A failure's message is not recorded, as it may quote the row, also
   * columns that were not read.
   */
  CHANGES,
  /** The planner's estimate of the rows a statement gives, before it runs. */
  ESTIMATE,
  /** A statement the user ran, and its cancel. */
  STATEMENT,
  /** A statement of an SQL file that runs, its rows copied in, and its cancel. */
  FILE,
  /** A transaction's end, auto-commit, and asking for their status. */
  TRANSACTION,
  /** The database the session is on. */
  SESSION,
  /** The server monitor's cancel of a statement and end of a session. */
  MONITOR,
  /** The definitions of objects: reading, creating, altering and dropping them. */
  DEFINITION,
  /** A search of the objects or the data of a database or schema. */
  SEARCH,
  /**
   * An export: to a file of SQL, the snapshot it reads in, its objects' definitions and rows; or
   * the rows of tables read whole into files of their own.
   */
  EXPORT,
  /**
   * Copying tables' rows into another connection's or database's tables: counting and reading the
   * source's rows, and emptying and writing the target's. A write's failure's message is not
   * recorded, as it may quote a row.
   */
  TRANSFER,
  /**
   * Writing the rows of a file into a table: emptying it first, the inserts, and the savepoints
   * around them. A failure's message is not recorded, as it may quote a row of the file.
   */
  IMPORT,
  /** A statement or command run for an AI agent, and its cancel. */
  AGENT
}
