package dev.hoori.db.core.nullability;

import java.time.Duration;
import java.util.Objects;

/**
 * Options controlling how {@link Nullability#check} examines a table.
 *
 * @param timeout per-statement server time limit, or {@link Duration#ZERO} for no limit
 * @param ignoreStatistics when {@code true}, columns ruled out by statistics are still checked
 *     against the table's rows or index (useful after a backfill before {@code ANALYZE})
 * @param probeLimit maximum number of rows read in the cheap pre-scan probe; {@code 0} disables
 *     the probe
 */
public record CheckOptions(Duration timeout, boolean ignoreStatistics, int probeLimit) {

  /** Default per-statement timeout: 30 seconds. */
  public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(30);

  /** Default sample probe size before a full scan. */
  public static final int DEFAULT_PROBE_LIMIT = 10_000;

  /** Default checking options. */
  public static final CheckOptions DEFAULT =
      new CheckOptions(DEFAULT_TIMEOUT, false, DEFAULT_PROBE_LIMIT);

  public CheckOptions {
    Objects.requireNonNull(timeout, "timeout");
    if (timeout.isNegative()) {
      throw new IllegalArgumentException("timeout must not be negative");
    }
    if (probeLimit < 0) {
      throw new IllegalArgumentException("probeLimit must not be negative");
    }
  }
}
