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
      "Opens a HooriDB agent session and returns an opaque session handle to pass to other"
          + " tools. Sessions expire after 10 minutes with no call, and at most 4 sessions may"
          + " be open at once.",
      CLIENT),
  END_SESSION(
      McpProtocol.TOOL_END_SESSION,
      "Ends an open HooriDB agent session, rolling back any open transactions (never"
          + " committing) and closing its database sessions. A commit already running finishes,"
          + " but its outcome is then reported only to the HooriDB user, as await_approval no"
          + " longer finds the session: await a pending commit before ending the session.",
      SESSION),
  LIST_CONNECTIONS(
      McpProtocol.TOOL_LIST_CONNECTIONS,
      "Lists the database connections that the user has exposed to AI agents in HooriDB,"
          + " returning each connection's id, name, provider, access level, and whether it is"
          + " connected."),
  LIST_OBJECTS(
      McpProtocol.TOOL_LIST_OBJECTS,
      "Lists database catalog objects one level at a time: omit database to list databases; pass"
          + " database to list schemas (PostgreSQL), tables and views (MariaDB/MySQL), or"
          + " collections and views (MongoDB); pass database and schema to list tables and views"
          + " with their kind on PostgreSQL. The first request for a connection in a session asks"
          + " the user in HooriDB to approve using it (connecting it if needed). At most one"
          + " request per session may wait or run at a time; if still waiting after ~50 s,"
          + " returns 'pending (request n)' so you can call await_approval.",
      SESSION,
      CONNECTION,
      LIST_OBJECTS_DATABASE,
      LIST_OBJECTS_SCHEMA),
  DESCRIBE(
      McpProtocol.TOOL_DESCRIBE,
      "Describes a SQL table or view (columns with type, nullable, primary key position; foreign"
          + " keys; indexes) or a MongoDB collection or view (sampled fields from up to 100"
          + " documents and indexes). The first request for a connection in a session asks the"
          + " user in HooriDB to approve using it (connecting it if needed). At most one request"
          + " per session may wait or run at a time; if still waiting after ~50 s, returns"
          + " 'pending (request n)' so you can call await_approval.",
      SESSION,
      CONNECTION,
      DESCRIBE_DATABASE,
      DESCRIBE_SCHEMA,
      TABLE),
  QUERY(
      McpProtocol.TOOL_QUERY,
      "Runs a single read-only statement on a read-only session of this agent session: on SQL,"
          + " one plain-read statement (SELECT, SHOW, VALUES, TABLE, or WITH of them without"
          + " INTO) inside a transaction rolled back when it ends (does not see uncommitted"
          + " writes from execute; run SELECT through execute to inspect uncommitted changes;"
          + " USE, SET, transaction control, writes, and multiple statements are refused"
          + " unsent); on MongoDB, one read-only shell statement without JavaScript (find,"
          + " findOne, aggregate without $out or $merge, counts, distinct, show, or read"
          + " runCommand; use, writes, and multiple statements are refused unsent). Every query"
          + " asks the user in HooriDB for approval unless the user grants reads of this"
          + " connection for the session or has it approve plain SELECTs. Returns columns, rows,"
          + " rowCount, and truncated on SQL,"
          + " or documents (as Relaxed Extended JSON), rowCount, and truncated on MongoDB"
          + " (default 100 rows, max 1,000; cells cut at 1,000 chars; 256 KiB response limit;"
          + " 60 s timeout; SQL exact numbers outside IEEE 754 double precision as strings,"
          + " moments as ISO 8601, binary as hex). At most one request per session may wait or"
          + " run at a time; if still waiting after ~50 s, returns 'pending (request n)' so you"
          + " can call await_approval.",
      SESSION,
      CONNECTION,
      QUERY_DATABASE,
      QUERY_STATEMENT,
      MAX_ROWS),
  EXECUTE(
      McpProtocol.TOOL_EXECUTE,
      "Runs a single statement on a Read and write connection. On SQL, runs inside a transaction"
          + " HooriDB holds open (never auto-commit), pinned to the database of its first"
          + " statement until commit or rollback, except that an implicit-commit statement run"
          + " alone and a write to a table without transactions take effect once execute is"
          + " approved (see below); a SELECT through execute sees this session's uncommitted"
          + " writes (unlike query). Refused unsent on SQL: multiple statements, SQL USE,"
          + " transaction control (BEGIN, COMMIT, ROLLBACK, SET autocommit, XA), statements that"
          + " may end a transaction unseen (CALL, EXECUTE on MariaDB/MySQL), LOCK/UNLOCK TABLES,"
          + " and implicit-commit statements (such as DDL on MariaDB/MySQL) while the transaction"
          + " holds uncommitted statements (alone, an implicit-commit statement commits"
          + " immediately). On MariaDB and MySQL, a table whose storage engine keeps no"
          + " transactions (such as MyISAM) takes a write immediately and cannot be rolled back."
          + " On MongoDB, runs one MongoDB shell statement without JavaScript (multiple"
          + " statements and the shell's use are refused unsent); each approved execute takes"
          + " effect immediately and cannot be rolled back (no shell sessions or transactions)."
          + " Every execute call asks the user in HooriDB for approval. Returns affectedRows or"
          + " bounded rows on SQL / Relaxed Extended JSON documents on MongoDB (100 rows, 1,000"
          + " chars per cell, 256 KiB response, 60 s timeout) and, on SQL, transaction state. If"
          + " still waiting after ~50 s, returns 'pending (request n)' for await_approval.",
      SESSION,
      CONNECTION,
      EXECUTE_DATABASE,
      EXECUTE_STATEMENT),
  COMMIT(
      McpProtocol.TOOL_COMMIT,
      "Asks the user in HooriDB to approve committing the open SQL transaction for the"
          + " connection, listing every statement run in it (MongoDB has no transactions; each"
          + " approved execute takes effect immediately). Withdraws any waiting approval request"
          + " for that connection first. Before sending COMMIT, HooriDB checks the server's"
          + " transaction status; an uncertain commit outcome is reported and never repeated"
          + " automatically. If still waiting after ~50 s, returns 'pending (request n)' for"
          + " await_approval.",
      SESSION,
      CONNECTION),
  ROLLBACK(
      McpProtocol.TOOL_ROLLBACK,
      "Rolls back the open SQL transaction for the connection without asking for approval"
          + " (MongoDB has no transactions; each approved execute takes effect immediately)."
          + " Withdraws any waiting approval request for that connection first, waits for any"
          + " running execute on that connection to settle, and is refused while a commit is"
          + " running.",
      SESSION,
      CONNECTION),
  AWAIT_APPROVAL(
      McpProtocol.TOOL_AWAIT_APPROVAL,
      "Waits up to ~50 s for a pending request in the session to finish and returns its outcome,"
          + " or 'pending (request n)' if still waiting. Calling await_approval again for one"
          + " of the session's last 50 requests returns the same outcome without running it"
          + " again; an older one is unknown. Waiting requests expire after 10 minutes without"
          + " approval.",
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
