package dev.hoori.db.core.mcp;

import static dev.hoori.db.core.mcp.McpArguments.CLIENT;
import static dev.hoori.db.core.mcp.McpArguments.CONNECTION;
import static dev.hoori.db.core.mcp.McpArguments.DESCRIBE_DATABASE;
import static dev.hoori.db.core.mcp.McpArguments.DESCRIBE_SCHEMA;
import static dev.hoori.db.core.mcp.McpArguments.EXECUTE_DATABASE;
import static dev.hoori.db.core.mcp.McpArguments.EXECUTE_STATEMENT;
import static dev.hoori.db.core.mcp.McpArguments.LIST_OBJECTS_DATABASE;
import static dev.hoori.db.core.mcp.McpArguments.LIST_OBJECTS_SCHEMA;
import static dev.hoori.db.core.mcp.McpArguments.MAX_ROWS;
import static dev.hoori.db.core.mcp.McpArguments.QUERY_DATABASE;
import static dev.hoori.db.core.mcp.McpArguments.QUERY_STATEMENT;
import static dev.hoori.db.core.mcp.McpArguments.REQUEST;
import static dev.hoori.db.core.mcp.McpArguments.SESSION;
import static dev.hoori.db.core.mcp.McpArguments.TABLE;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import tools.jackson.databind.node.ObjectNode;

/** The tools in discovery order, their inputs and the call made for each one. */
enum McpTool {
  OPEN_SESSION(
      McpProtocol.TOOL_OPEN_SESSION,
      "Open a HooriDB agent session and pass the returned handle to subsequent tools. Up to four"
          + " sessions can be open. After 10 idle minutes a session expires if no request is active and no"
          + " SQL transaction is open or possibly open.",
      CLIENT),
  END_SESSION(
      McpProtocol.TOOL_END_SESSION,
      "End the session, withdraw waiting requests, roll back open SQL transactions and close"
          + " database sessions. Await any running commit first. Otherwise it finishes in the background"
          + " and only the user receives its outcome.",
      SESSION),
  LIST_CONNECTIONS(
      McpProtocol.TOOL_LIST_CONNECTIONS,
      "List the connections exposed to agents, including their IDs, names, providers, access levels"
          + " and connection status. This call needs no session."),
  LIST_OBJECTS(
      McpProtocol.TOOL_LIST_OBJECTS,
      "Browse the catalog one level at a time. Omit database to list databases. Set database to"
          + " list PostgreSQL schemas, MariaDB or MySQL tables and views, or MongoDB collections and"
          + " views. Set both database and schema for PostgreSQL tables and views. Catalog access needs"
          + " approval once per connection and session. Use await_approval if the call returns pending.",
      SESSION,
      CONNECTION,
      LIST_OBJECTS_DATABASE,
      LIST_OBJECTS_SCHEMA),
  DESCRIBE(
      McpProtocol.TOOL_DESCRIBE,
      "Read columns, types, nullability, primary key positions, foreign keys and indexes for a SQL"
          + " table or view. For MongoDB, read indexes and infer fields from up to 100 sample documents."
          + " Catalog access needs approval once per connection and session. Use await_approval if the"
          + " call returns pending.",
      SESSION,
      CONNECTION,
      DESCRIBE_DATABASE,
      DESCRIBE_SCHEMA,
      TABLE),
  QUERY(
      McpProtocol.TOOL_QUERY,
      "Run one read on a dedicated read-only session. SQL accepts plain SELECT, SHOW, VALUES, TABLE"
          + " or a read-only WITH without INTO. The transaction is rolled back. Use execute to inspect"
          + " uncommitted changes. MongoDB accepts one JavaScript-free read such as find, findOne,"
          + " aggregate without $out or $merge, count, distinct, show or a supported read command. The"
          + " user approves each query unless a session read grant applies or the connection automatically"
          + " approves a plain SELECT. Results include rowCount and truncated, plus SQL columns and rows"
          + " or MongoDB documents in Relaxed Extended JSON. The default is 100 rows, up to 1,000. Cells"
          + " are limited to 1,000 characters, results to 256 KiB and statements to 60 seconds. SQL exact"
          + " numbers outside double precision are strings, dates and times use ISO 8601 and binary is"
          + " hex. Use await_approval if pending.",
      SESSION,
      CONNECTION,
      QUERY_DATABASE,
      QUERY_STATEMENT,
      MAX_ROWS),
  EXECUTE(
      McpProtocol.TOOL_EXECUTE,
      "Ask the user to approve one statement on a Read and write connection. SQL runs in a"
          + " transaction pinned to its first database. Use SELECT here to see uncommitted changes."
          + " HooriDB handles transaction control. Multiple statements, USE, transaction control, LOCK or"
          + " UNLOCK TABLES and statements that may hide a transaction end are refused. MySQL and MariaDB"
          + " statements that commit implicitly can only run alone. They and writes to nontransactional"
          + " tables take effect immediately. MongoDB executes one JavaScript-free shell statement without"
          + " use, sessions or transactions. Its changes take effect immediately. Returns affectedRows or"
          + " bounded SQL rows or MongoDB documents in Relaxed Extended JSON, plus transaction state for"
          + " SQL. Results are limited to 100 rows, 1,000 characters per cell and 256 KiB, with a"
          + " 60-second timeout. Use await_approval if pending.",
      SESSION,
      CONNECTION,
      EXECUTE_DATABASE,
      EXECUTE_STATEMENT),
  COMMIT(
      McpProtocol.TOOL_COMMIT,
      "Request approval of the full statement list for the open SQL transaction. Withdraws any"
          + " waiting request for that connection first. HooriDB checks transaction status before"
          + " committing and reports an uncertain outcome without retrying. Use await_approval if pending."
          + " MongoDB has no open transaction here.",
      SESSION,
      CONNECTION),
  ROLLBACK(
      McpProtocol.TOOL_ROLLBACK,
      "Roll back the open SQL transaction without asking for approval. Withdraws any waiting"
          + " request for that connection and waits for a running execute. Refused during commit. MongoDB"
          + " writes have already taken effect.",
      SESSION,
      CONNECTION),
  AWAIT_APPROVAL(
      McpProtocol.TOOL_AWAIT_APPROVAL,
      "Wait up to about 50 seconds for a pending request and return its outcome. If still pending,"
          + " call again with the same number. Outcomes for the last 50 requests can be retrieved without"
          + " rerunning the statements. Requests awaiting user approval expire after 10 minutes.",
      SESSION,
      REQUEST);

  private final String wireName;
  private final String description;
  private final List<McpArguments.Input> inputs;

  McpTool(String wireName, String description, McpArguments.Input... inputs) {
    this.wireName = wireName;
    this.description = description;
    this.inputs = List.of(inputs);
  }

  static Optional<McpTool> named(String name) {
    return Arrays.stream(values()).filter(tool -> tool.wireName.equals(name)).findFirst();
  }

  ObjectNode definition() {
    var tool = McpProtocol.newObject().put("name", wireName).put("description", description);
    var schema = tool.putObject("inputSchema").put("type", "object");
    var properties = schema.putObject("properties");
    var required = McpProtocol.newArray();
    for (var input : inputs) {
      input.describe(properties.putObject(input.key()));
      if (input.required()) {
        required.add(input.key());
      }
    }
    if (!required.isEmpty()) {
      schema.set("required", required);
    }
    schema.put("additionalProperties", false);
    return tool;
  }

  McpTools.ToolResult invoke(
      McpTools tools,
      ObjectNode args,
      String fallbackClient,
      String transportSessionId,
      String requestId) {
    return switch (this) {
      case OPEN_SESSION -> {
        var client = CLIENT.read(args);
        yield tools.openSession(
            client != null && !client.isBlank() ? client : fallbackClient, transportSessionId);
      }
      case END_SESSION -> tools.endSession(SESSION.read(args));
      case LIST_CONNECTIONS -> tools.listConnections();
      case LIST_OBJECTS ->
        tools.listObjects(
            SESSION.read(args),
            CONNECTION.read(args),
            LIST_OBJECTS_DATABASE.read(args),
            LIST_OBJECTS_SCHEMA.read(args),
            transportSessionId,
            requestId);
      case DESCRIBE ->
        tools.describe(
            SESSION.read(args),
            CONNECTION.read(args),
            DESCRIBE_DATABASE.read(args),
            DESCRIBE_SCHEMA.read(args),
            TABLE.read(args),
            transportSessionId,
            requestId);
      case QUERY ->
        tools.query(
            SESSION.read(args),
            CONNECTION.read(args),
            QUERY_DATABASE.read(args),
            QUERY_STATEMENT.read(args),
            MAX_ROWS.read(args),
            transportSessionId,
            requestId);
      case EXECUTE ->
        tools.execute(
            SESSION.read(args),
            CONNECTION.read(args),
            EXECUTE_DATABASE.read(args),
            EXECUTE_STATEMENT.read(args),
            transportSessionId,
            requestId);
      case COMMIT ->
        tools.commit(SESSION.read(args), CONNECTION.read(args), transportSessionId, requestId);
      case ROLLBACK ->
        tools.rollback(SESSION.read(args), CONNECTION.read(args), transportSessionId, requestId);
      case AWAIT_APPROVAL ->
        tools.awaitApproval(SESSION.read(args), REQUEST.read(args), transportSessionId, requestId);
    };
  }
}
