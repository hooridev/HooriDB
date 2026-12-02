package dev.hoori.db.core.connection;

/**
 * Whether AI agents may use a connection over HooriDB's MCP server, and at what level. A read-only
 * connection allows at most {@link #READ_ONLY}.
 */
public enum AgentAccess {
  OFF,
  READ_ONLY,
  READ_WRITE
}
