package dev.hoori.db.core.nullability;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * A nullable, non-generated column of a SQL table as the catalog and metadata checks describe it,
 * before any rows are read.
 *
 * @param name the column's name
 * @param type the column's data type as the server names it
 * @param defaultValue the column's default expression, or empty where it has none
 * @param blockedByForeignKey whether a foreign key targets this column with {@code ON DELETE SET
 *     NULL} or {@code ON UPDATE SET NULL}
 * @param hasUsableIndex whether the column is the leading key column of a valid, visible,
 *     non-partial, non-expression B-tree index
 * @param statsNulls present when server statistics already report {@code NULL}s for this column
 */
public record ColumnInfo(
    String name,
    String type,
    Optional<String> defaultValue,
    boolean blockedByForeignKey,
    boolean hasUsableIndex,
    Optional<StatsEvidence> statsNulls) {

  public ColumnInfo {
    Objects.requireNonNull(name, "name");
    Objects.requireNonNull(type, "type");
    Objects.requireNonNull(defaultValue, "defaultValue");
    Objects.requireNonNull(statsNulls, "statsNulls");
  }

  /**
   * Statistics evidence that a column held {@code NULL}s when the server last gathered statistics.
   *
   * @param analyzedAt when statistics were last gathered, or empty where the server does not report
   *     it
   */
  public record StatsEvidence(Optional<Instant> analyzedAt) {

    public StatsEvidence {
      Objects.requireNonNull(analyzedAt, "analyzedAt");
    }
  }
}
