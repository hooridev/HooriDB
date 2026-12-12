package dev.hoori.db.app;

import com.rethinkj.ui.editor.CodeEditor;
import dev.hoori.db.core.mcp.AgentExecute;
import dev.hoori.db.core.mcp.McpProtocol;
import dev.hoori.db.core.mcp.McpTools;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** One session request. Rollbacks can wait for a write, but never for approval. */
abstract sealed class AgentRequest {
  enum RequestState {
    WAITING,
    CONNECTING,
    RUNNING,
    DONE
  }

  record Transport(String sessionId, String requestId) {
    boolean identified() {
      return sessionId != null && requestId != null;
    }
  }

  record Origin(
      int number,
      AgentSession session,
      UUID connectionId,
      Transport transport,
      Instant expiresAt) {}

  final int number;
  final AgentSession session;
  final UUID connectionId;
  final CompletableFuture<McpTools.ToolResult> outcome = new CompletableFuture<>();
  RequestState state;

  private AgentRequest(Origin origin, RequestState state) {
    number = origin.number();
    session = origin.session();
    connectionId = origin.connectionId();
    this.state = state;
  }

  boolean reads() {
    return this instanceof Query || this instanceof Catalog;
  }

  static final class Rollback extends AgentRequest {
    Rollback(Origin origin) {
      super(origin, RequestState.RUNNING);
    }
  }

  abstract static sealed class Approval extends AgentRequest {
    final Transport transport;
    final Instant expiresAt;
    final CodeEditor.State editor = new CodeEditor.State().readOnly(true);
    Instant startedAt;
    String rejectReason = "";
    boolean autoApproved;
    Lane.Asked runningRead;

    private Approval(Origin origin) {
      super(origin, RequestState.WAITING);
      transport = origin.transport();
      expiresAt = origin.expiresAt();
    }

    abstract AgentHistory.Target target(State s);

    String targetDatabase() {
      return null;
    }
  }

  static final class Catalog extends Approval {
    final AgentCatalog.Operation operation;

    Catalog(Origin origin, AgentCatalog.Operation operation) {
      super(origin);
      this.operation = operation;
    }

    @Override
    AgentHistory.Target target(State s) {
      return new AgentHistory.Target(connectionId, null, operation.tool(), operation.target());
    }
  }

  abstract static sealed class StatementApproval extends Approval {
    final String database;
    final AgentStatement statement;
    private final String tool;

    private StatementApproval(
        Origin origin, String database, AgentStatement statement, String tool) {
      super(origin);
      this.database = AgentCatalog.optionalName(database);
      this.statement = statement;
      this.tool = tool;
    }

    @Override
    String targetDatabase() {
      return statement.targetDatabase(database);
    }

    @Override
    AgentHistory.Target target(State s) {
      return targetWith(statement.forHistory(s, connectionId));
    }

    AgentHistory.Target shownTarget() {
      return targetWith(statement.masked);
    }

    private AgentHistory.Target targetWith(String text) {
      return new AgentHistory.Target(connectionId, targetDatabase(), tool, text);
    }
  }

  static final class Query extends StatementApproval {
    final int maxRows;
    boolean grantReads;
    AgentQueries.LaneKey laneKey;

    Query(Origin origin, String database, AgentStatement statement, int maxRows) {
      super(origin, database, statement, McpProtocol.TOOL_QUERY);
      this.maxRows = maxRows;
    }
  }

  static final class Execute extends StatementApproval {
    Lane.Stoppable runningWrite;
    boolean timedOut;

    Execute(Origin origin, String database, AgentStatement statement) {
      super(origin, database, statement, McpProtocol.TOOL_EXECUTE);
    }
  }

  static final class Commit extends Approval {
    private final String database;
    private List<String> statements;
    private int version;
    private boolean changed;

    Commit(Origin origin, AgentWrites.WriteSession writes) {
      super(origin);
      database = writes.pinnedDatabase;
      snapshot(writes);
    }

    private void snapshot(AgentWrites.WriteSession writes) {
      statements = List.copyOf(writes.statements);
      version = writes.statementVersion;
    }

    List<String> statements() {
      return statements;
    }

    boolean changed() {
      return changed;
    }

    /** If the transaction changed, present a fresh snapshot for another approval. */
    boolean refresh(AgentWrites.WriteSession writes) {
      if (version == writes.statementVersion) {
        return false;
      }
      snapshot(writes);
      changed = true;
      return true;
    }

    @Override
    String targetDatabase() {
      return database;
    }

    @Override
    AgentHistory.Target target(State s) {
      return new AgentHistory.Target(
          connectionId, database, McpProtocol.TOOL_COMMIT, AgentExecute.COMMIT_SQL);
    }
  }
}
