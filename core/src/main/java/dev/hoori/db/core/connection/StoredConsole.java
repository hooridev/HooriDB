package dev.hoori.db.core.connection;

import java.util.Objects;
import java.util.UUID;

/**
 * A tab kept between sessions: a connection's console with its database (empty for none chosen)
 * and text, an open workspace query tab with its query id and last target connection (null before
 * its first run; its text stays in the workspace), or an open workspace ER diagram tab with its
 * diagram id; each with the group of tabs it was in, counted from the main window's top left.
 */
public record StoredConsole(
    UUID connection, String database, String text, UUID query, UUID diagram, int group) {

  public StoredConsole {
    if (group < 0) {
      throw new IllegalArgumentException("A stored tab's group is not negative");
    }
    Objects.requireNonNull(database, "database");
    Objects.requireNonNull(text, "text");
    if (query != null && diagram != null) {
      throw new IllegalArgumentException(
          "A stored tab cannot be both a workspace query and a diagram");
    }
    if (diagram != null) {
      if (connection != null || !database.isEmpty() || !text.isEmpty()) {
        throw new IllegalArgumentException(
            "A stored diagram tab keeps neither connection, database nor text");
      }
    } else if (query == null) {
      Objects.requireNonNull(connection, "connection");
    } else if (!database.isEmpty() || !text.isEmpty()) {
      throw new IllegalArgumentException(
          "A stored workspace query tab keeps neither database nor text");
    }
  }

  /** A connection's console, not bound to a workspace query. */
  public StoredConsole(UUID connection, String database, String text) {
    this(connection, database, text, null, null, 0);
  }

  /** An open workspace query tab, with its last target connection or null when untargeted. */
  public static StoredConsole ofQuery(UUID query, UUID connection) {
    Objects.requireNonNull(query, "query");
    return new StoredConsole(connection, "", "", query, null, 0);
  }

  /** An open workspace ER diagram tab. */
  public static StoredConsole ofDiagram(UUID diagram) {
    Objects.requireNonNull(diagram, "diagram");
    return new StoredConsole(null, "", "", null, diagram, 0);
  }

  /** The same tab in the group of tabs at {@code group}, counted from the main window's top left. */
  public StoredConsole inGroup(int group) {
    return new StoredConsole(connection, database, text, query, diagram, group);
  }
}
