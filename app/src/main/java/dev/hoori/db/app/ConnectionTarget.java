package dev.hoori.db.app;

import java.util.UUID;

/** The connections affected by a tab, a file run, or an agent session. */
interface ConnectionTarget {
  /** The primary connection for commands and labels, or null if there is no single target. */
  UUID connectionId();

  /** Copies and comparisons involve both endpoints. Agents can have sessions on many connections. */
  default boolean on(UUID id) {
    return id.equals(connectionId());
  }
}
