package dev.hoori.db.core.transfer;

import dev.hoori.db.core.data.Inserts;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.OptionalLong;

/**
 * How far a run is, or how it ended: its stage, and each table's state, in the order they are
 * written once the run ordered them.
 *
 * @param problem why the run was refused before it began, or what failed as it ended: the rollback
 *     of a table after a cancel, or closing the target's session; null where nothing did
 * @param skipped the first {@link Inserts#LISTED} rows that the target refused and the run skipped,
 *     as {@link Transfer.OnError#SKIP_ROW} skips them, in the order they were read; each table
 *     counts all of its own
 */
public record Report(Stage stage, String problem, List<Entry> tables, List<Skipped> skipped) {

  public Report {
    Objects.requireNonNull(stage, "stage");
    tables = List.copyOf(tables);
    skipped = List.copyOf(skipped);
  }

  /** A report without rows skipped. */
  public Report(Stage stage, String problem, List<Entry> tables) {
    this(stage, problem, tables, List.of());
  }

  /**
   * A row that the target refused, which the run skipped.
   *
   * @param row its place among the rows read of its table, from 1, in the order they are read
   * @param key its primary key's values, as {@code name = value} joined by commas; empty where the
   *     table has no key
   * @param message why, in the server's words, with what follows a word of passwords masked
   */
  public record Skipped(Transfer.Copy copy, long row, String key, String message) {

    public Skipped {
      Objects.requireNonNull(copy, "copy");
      Objects.requireNonNull(key, "key");
      Objects.requireNonNull(message, "message");
    }
  }

  /** Where a run is, or how it ended. */
  public enum Stage {
    /** It reads what it needs of each table, before it writes anything. */
    PREPARING,
    /** It creates the tables the target lacks or is to have anew, dropping those first. */
    CREATING,
    /** It copies the tables' rows, emptying those to be emptied first. */
    COPYING,
    /** It adds the indexes and foreign keys of the tables it created, after all their rows. */
    FINISHING,
    /** It ended, every table copied or skipped after a failure. */
    DONE,
    /** It stopped at a failure. */
    STOPPED,
    /** It was cancelled. */
    CANCELLED,
    /** It was refused before anything was read, as the problem says. */
    REFUSED;

    /** Whether the run has ended. */
    public boolean ended() {
      return this == DONE || this == STOPPED || this == CANCELLED || this == REFUSED;
    }
  }

  /** Where a table is. */
  public enum State {
    /** Its turn has not come yet. */
    WAITING,
    /** Its table is created in the target, dropped first where it is to be created anew. */
    CREATING,
    /** Its rows are deleted, with those of the tables to be emptied that refer to it. */
    EMPTYING,
    /** Its rows are copied. */
    COPYING,
    /** All its rows were copied, but those skipped. */
    COPIED,
    /** Its rows were copied, and the indexes and foreign keys of the table created are added. */
    FINISHING,
    /** It failed, as the problem says. */
    FAILED,
    /** It was not copied, as the run stopped before. */
    SKIPPED,
    /** It was cancelled, or not copied, as the run was cancelled before. */
    CANCELLED
  }

  /**
   * A table of the run.
   *
   * @param written the rows written so far
   * @param kept the rows written and committed, which stay where the table fails
   * @param total how many rows the source's table has, as counted before the run; empty before
   * @param problem why the table failed, or was not copied, or null
   * @param created whether the run created its table in the target
   * @param skipped how many of its rows the target refused, which the run skipped
   */
  public record Entry(
      Transfer.Copy copy,
      State state,
      long written,
      long kept,
      OptionalLong total,
      String problem,
      boolean created,
      long skipped) {

    public Entry {
      Objects.requireNonNull(copy, "copy");
      Objects.requireNonNull(state, "state");
      Objects.requireNonNull(total, "total");
    }

    /** The table waiting for its turn. */
    static Entry waiting(Transfer.Copy copy) {
      return new Entry(copy, State.WAITING, 0, 0, OptionalLong.empty(), null, false, 0);
    }

    Entry with(State state) {
      return new Entry(copy, state, written, kept, total, problem, created, skipped);
    }

    Entry with(State state, String problem) {
      return new Entry(copy, state, written, kept, total, problem, created, skipped);
    }

    /** The entry with the problem, its words in place of what it had. */
    public Entry with(String problem) {
      return new Entry(copy, state, written, kept, total, problem, created, skipped);
    }

    Entry rows(long written, long kept) {
      return new Entry(copy, state, written, kept, total, problem, created, skipped);
    }

    Entry total(long total) {
      return new Entry(
          copy, state, written, kept, OptionalLong.of(total), problem, created, skipped);
    }

    Entry asCreated() {
      return new Entry(copy, state, written, kept, total, problem, true, skipped);
    }

    Entry skipped(long skipped) {
      return new Entry(copy, state, written, kept, total, problem, created, skipped);
    }
  }

  /** The rows skipped of all tables so far. */
  public long skippedRows() {
    return tables.stream().mapToLong(Entry::skipped).sum();
  }

  /** The rows written of all tables so far. */
  public long written() {
    return tables.stream().mapToLong(Entry::written).sum();
  }

  /** The rows of all tables to copy, as counted before; empty while one is not counted. */
  public OptionalLong total() {
    long total = 0;
    for (var table : tables) {
      if (table.state() == State.FAILED || table.state() == State.SKIPPED) {
        continue;
      }
      if (table.total().isEmpty()) {
        return OptionalLong.empty();
      }
      total += table.total().getAsLong();
    }
    return OptionalLong.of(total);
  }

  /** The tables in the state. */
  public List<Entry> in(State state) {
    var in = new ArrayList<Entry>();
    for (var table : tables) {
      if (table.state() == state) {
        in.add(table);
      }
    }
    return List.copyOf(in);
  }
}
