package dev.hoori.db.core.nullability;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;

/** The outcome of checking a single nullable column. */
public sealed interface Verdict
    permits Verdict.CouldBeNotNull,
        Verdict.EmptyTable,
        Verdict.BlockedByForeignKey,
        Verdict.HasNulls,
        Verdict.NotChecked {

  /**
   * The column held no {@code NULL} values as of the check on a non-empty table.
   *
   * @param source whether this was proven by scanning every row or by an index lookup
   * @param rowsScanned total rows scanned when proven by {@link Source#SCAN}, or empty for {@link
   *     Source#INDEX}
   */
  record CouldBeNotNull(Source source, OptionalLong rowsScanned) implements Verdict {

    public enum Source {
      SCAN,
      INDEX
    }

    public CouldBeNotNull {
      Objects.requireNonNull(source, "source");
      Objects.requireNonNull(rowsScanned, "rowsScanned");
    }
  }

  /** The table held zero rows, so no {@code NULL} was observed but the table is empty. */
  record EmptyTable() implements Verdict {}

  /**
   * A foreign key targets the column with {@code ON DELETE SET NULL} or {@code ON UPDATE SET NULL},
   * so adding {@code NOT NULL} is unsafe or rejected by the server.
   */
  record BlockedByForeignKey() implements Verdict {}

  /**
   * The column holds (or per statistics held) {@code NULL} values.
   *
   * @param evidence how {@code NULL}s were found
   * @param nullCount exact count of {@code NULL} rows when determined by a full scan, else empty
   * @param analyzedAt timestamp of the last statistics gathering when {@link Evidence#STATISTICS},
   *     else empty
   */
  record HasNulls(Evidence evidence, OptionalLong nullCount, Optional<Instant> analyzedAt)
      implements Verdict {

    public enum Evidence {
      SCAN,
      PROBE,
      INDEX,
      STATISTICS
    }

    public HasNulls {
      Objects.requireNonNull(evidence, "evidence");
      Objects.requireNonNull(nullCount, "nullCount");
      Objects.requireNonNull(analyzedAt, "analyzedAt");
    }
  }

  /**
   * The column was not checked to completion.
   *
   * @param reason why it was not checked
   * @param detail optional explanation from the server
   */
  record NotChecked(Reason reason, String detail) implements Verdict {

    public enum Reason {
      UNCHECKED,
      TIMED_OUT,
      CANCELLED,
      FAILED
    }

    public NotChecked {
      Objects.requireNonNull(reason, "reason");
      detail = detail == null ? "" : detail;
    }
  }
}
