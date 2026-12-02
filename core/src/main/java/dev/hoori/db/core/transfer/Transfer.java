package dev.hoori.db.core.transfer;

import dev.hoori.db.core.catalog.Table;
import java.util.List;
import java.util.Objects;

/**
 * What a run copies: the rows of tables of one connection into tables of another, or of another
 * database or schema, of the same provider, of the same names or of others, and how.
 *
 * @param copies each table and the table its rows go into, in the order chosen; the run orders them
 *     by their foreign keys
 * @param tables what the run does with the target's tables before it writes into them
 * @param commit when what was written is committed
 * @param onError what the run does once a table or a row fails
 * @param batch the most rows read and written at a time
 */
public record Transfer(
    List<Copy> copies, Tables tables, Commit commit, OnError onError, int batch) {

  /** How many rows a run reads and writes at a time unless told otherwise. */
  public static final int DEFAULT_BATCH = 1000;

  /**
   * @throws IllegalArgumentException if a batch is of fewer than one row, or a table is copied
   *     twice or into the same target twice
   */
  public Transfer {
    copies = List.copyOf(copies);
    Objects.requireNonNull(tables, "tables");
    Objects.requireNonNull(commit, "commit");
    Objects.requireNonNull(onError, "onError");
    if (batch < 1) {
      throw new IllegalArgumentException("A batch of " + batch + " rows");
    }
    if (copies.stream().map(Copy::from).distinct().count() != copies.size()
        || copies.stream().map(Copy::to).distinct().count() != copies.size()) {
      throw new IllegalArgumentException("A table is copied twice");
    }
  }

  /** A run that creates the tables the target lacks. */
  public Transfer(List<Copy> copies, Commit commit, OnError onError, int batch) {
    this(copies, Tables.CREATE_MISSING, commit, onError, batch);
  }

  /** A table, the table of the target its rows go into, and what happens where that has rows. */
  public record Copy(Table from, Table to, Existing existing) {

    public Copy {
      Objects.requireNonNull(from, "from");
      Objects.requireNonNull(to, "to");
      Objects.requireNonNull(existing, "existing");
    }
  }

  /**
   * What the run does with the target's tables. A table it creates is created from the source's
   * definition: its columns, their defaults and identity, its primary key and other constraints,
   * before its rows; its indexes and foreign keys after the rows of all tables.
   */
  public enum Tables {
    /** The tables the target lacks are created; the others take the rows as they are. */
    CREATE_MISSING,
    /** The target's tables are dropped where they exist, and all are created anew. */
    DROP_AND_CREATE
  }

  /** What happens where the target's table has rows before the run, which it did not create. */
  public enum Existing {
    /** The table is not copied, and fails. */
    STOP,
    /** Its rows are deleted first. */
    EMPTY,
    /** The rows are added to them. */
    APPEND
  }

  /** When the rows written are committed. */
  public enum Commit {
    /**
     * Once all of a table's rows are written: a table that fails keeps none of them, and one that
     * was emptied first keeps that.
     */
    TABLE,
    /** After each batch: a table that fails keeps the batches before. */
    BATCH
  }

  /** What a run does once a table or a row fails. */
  public enum OnError {
    /** It stops, and copies no table after it. */
    STOP,
    /** It skips the table and goes on with the next. */
    SKIP,
    /**
     * It skips a row that the target refuses, lists it, and goes on with the table's other rows;
     * a table that fails otherwise is skipped, as {@link #SKIP} skips it. Each batch is written
     * within a savepoint, and where it fails, row by row, each within one of its own.
     */
    SKIP_ROW
  }
}
