package dev.hoori.db.core.mcp;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Dual-era MCP protocol dispatcher implementing both {@value #VERSION_2025_11_25} (with {@code
 * initialize}, {@code Mcp-Session-Id}, {@code ping} and {@code notifications/cancelled}) and
 * stateless {@value #VERSION_2026_07_28} (with {@code server/discover}, per-request {@code _meta},
 * mirrored HTTP headers, {@code resultType} envelopes and the {@code io.modelcontextprotocol/skills}
 * extension).
 */
public final class McpProtocol {

  public static final String VERSION_2026_07_28 = "2026-07-28";
  public static final String VERSION_2025_11_25 = "2025-11-25";
  public static final List<String> SUPPORTED_VERSIONS =
      List.of(VERSION_2026_07_28, VERSION_2025_11_25);

  public static final String TOOL_OPEN_SESSION = "open_session";
  public static final String TOOL_END_SESSION = "end_session";
  public static final String TOOL_LIST_CONNECTIONS = "list_connections";
  public static final String TOOL_LIST_OBJECTS = "list_objects";
  public static final String TOOL_DESCRIBE = "describe";
  public static final String TOOL_QUERY = "query";
  public static final String TOOL_EXECUTE = "execute";
  public static final String TOOL_COMMIT = "commit";
  public static final String TOOL_ROLLBACK = "rollback";
  public static final String TOOL_AWAIT_APPROVAL = "await_approval";

  public static final int PARSE_ERROR = -32700;
  public static final int INVALID_REQUEST = -32600;
  public static final int METHOD_NOT_FOUND = -32601;
  public static final int INVALID_PARAMS = -32602;
  public static final int INTERNAL_ERROR = -32603;
  public static final int HEADER_MISMATCH = -32020;
  public static final int UNSUPPORTED_PROTOCOL_VERSION = -32022;

  public static final String HEADER_PROTOCOL_VERSION = "MCP-Protocol-Version";
  public static final String HEADER_SESSION_ID = "Mcp-Session-Id";
  public static final String HEADER_METHOD = "Mcp-Method";
  public static final String HEADER_NAME = "Mcp-Name";

  public static final String META_PROTOCOL_VERSION = "io.modelcontextprotocol/protocolVersion";
  public static final String META_CLIENT_CAPABILITIES =
      "io.modelcontextprotocol/clientCapabilities";
  public static final String META_CLIENT_INFO = "io.modelcontextprotocol/clientInfo";
  public static final String META_SERVER_INFO = "io.modelcontextprotocol/serverInfo";

  public static final Duration DEFAULT_TRANSPORT_TIMEOUT = Duration.ofMinutes(10);

  private static final String JSONRPC = "jsonrpc";
  private static final String JSONRPC_VERSION = "2.0";
  private static final String FIELD_ID = "id";
  private static final String FIELD_METHOD = "method";
  private static final String FIELD_PARAMS = "params";
  private static final String FIELD_RESULT = "result";
  private static final String FIELD_ERROR = "error";
  private static final String FIELD_NAME = "name";
  private static final String FIELD_TYPE = "type";
  private static final String FIELD_DESCRIPTION = "description";
  private static final String FIELD_PROPERTIES = "properties";
  private static final String FIELD_INPUT_SCHEMA = "inputSchema";
  private static final String FIELD_ADDITIONAL_PROPERTIES = "additionalProperties";
  private static final String FIELD_TOOLS = "tools";
  private static final String FIELD_SESSION = "session";
  private static final String FIELD_CONNECTION = "connection";
  private static final String FIELD_DATABASE = "database";
  private static final String FIELD_SCHEMA = "schema";
  private static final String FIELD_TABLE = "table";
  private static final String FIELD_STATEMENT = "statement";
  private static final String FIELD_MAX_ROWS = "max_rows";
  private static final String FIELD_REQUEST = "request";
  private static final String FIELD_REQUIRED = "required";
  private static final String TYPE_OBJECT = "object";
  private static final String TYPE_STRING = "string";
  private static final String TYPE_INTEGER = "integer";
  private static final String FIELD_META = "_meta";
  private static final String FIELD_RESULT_TYPE = "resultType";
  private static final String RESULT_COMPLETE = "complete";
  private static final String METHOD_INITIALIZE = "initialize";
  private static final String METHOD_DISCOVER = "server/discover";
  private static final String METHOD_PING = "ping";
  private static final String METHOD_TOOLS_LIST = "tools/list";
  private static final String METHOD_TOOLS_CALL = "tools/call";
  private static final String METHOD_SKILLS_LIST = "skills/list";
  private static final String METHOD_SKILLS_GET = "skills/get";
  private static final String METHOD_RESOURCES_LIST = "resources/list";
  private static final String METHOD_RESOURCES_READ = "resources/read";
  private static final String FIELD_RESOURCES = "resources";
  private static final String FIELD_URI = "uri";
  private static final String FIELD_CURSOR = "cursor";
  private static final String INVALID_CURSOR = "Invalid cursor";
  private static final String BASE64_PREFIX = "=?base64?";
  private static final String BASE64_SUFFIX = "?=";
  private static final String ALLOW_HEADER = "Allow";
  private static final String SERVER_NAME = "HooriDB";
  private static final String INSTRUCTIONS =
      "Call open_session to obtain a session handle before calling session-scoped tools, and"
          + " end_session when finished (ending a session rolls back any open SQL transaction,"
          + " never commits). Sessions expire after 10 minutes with no call, no waiting request,"
          + " and no open or possibly open transaction, and up to 4 sessions may be open at once."
          + " Call list_connections to see exposed connections, list_objects and describe to browse"
          + " SQL catalogs and MongoDB databases/collections (sampled fields and indexes), query to"
          + " run a single plain-read SQL statement (on a read-only session in a rolled-back"
          + " transaction; does not see uncommitted writes from execute) or a single read-only"
          + " MongoDB shell statement without JavaScript (on a read-only session; use is refused;"
          + " results as Relaxed Extended JSON; 100 rows default, up to 1,000; 1,000 chars per"
          + " cell; 256 KiB per response; 60 s timeout), and execute on Read and write connections"
          + " to run one SQL statement inside an open transaction HooriDB holds (never auto-commit,"
          + " pinned to the database of its first statement; run SELECT through execute to see your"
          + " uncommitted writes; an implicit-commit statement such as DDL on MariaDB/MySQL, run"
          + " alone, and a write to a table without transactions such as MyISAM take effect once"
          + " execute is approved, without commit) or one MongoDB shell statement without"
          + " JavaScript (each approved execute takes effect immediately and cannot be rolled back;"
          + " MongoDB has no shell sessions or transactions). Every execute and commit asks for"
          + " approval in HooriDB (commit lists every statement in the SQL transaction); rollback"
          + " needs no approval (MongoDB has no transactions for commit or rollback). At most one"
          + " request per session waits or runs at a time (commit and rollback first withdraw any"
          + " waiting request of that connection). A call answers within ~50 seconds with its"
          + " outcome or 'pending (request n)'; call await_approval with that request number to"
          + " wait for or retrieve the outcome (waiting requests expire after 10 minutes).";

  private static final SecureRandom RANDOM = new SecureRandom();
  private static final HexFormat HEX = HexFormat.of();

  private static final JsonMapper MAPPER = JsonMapper.builder()
      .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
      .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
      // Numbers as written: 6.9999999999999999 is no request number, nor is 1e309.
      .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
      .build();

  private static final class TransportSession {
    final String id;
    final String clientName;
    volatile boolean initialized;
    volatile Instant lastActivity;
    volatile boolean deleted; // set before its DELETE ends its agent sessions

    TransportSession(String id, String clientName, Instant now) {
      this.id = id;
      this.clientName = clientName;
      this.lastActivity = now;
    }
  }

  private final String serverVersion;
  private final McpTools tools;
  private final Clock clock;
  private final Duration transportTimeout;
  private final Map<String, TransportSession> transportSessions = new ConcurrentHashMap<>();

  public McpProtocol(String serverVersion, McpTools tools) {
    this(serverVersion, tools, Clock.systemUTC(), DEFAULT_TRANSPORT_TIMEOUT);
  }

  public McpProtocol(String serverVersion, McpTools tools, Clock clock, Duration transportTimeout) {
    this.serverVersion = Objects.requireNonNull(serverVersion, "serverVersion");
    this.tools = Objects.requireNonNull(tools);
    this.clock = Objects.requireNonNull(clock, "clock");
    this.transportTimeout = Objects.requireNonNull(transportTimeout, "transportTimeout");
  }

  /** Creates a new empty JSON object node using the protocol's mapper. */
  public static ObjectNode newObject() {
    return MAPPER.createObjectNode();
  }

  /** Creates a new empty JSON array node using the protocol's mapper. */
  public static ArrayNode newArray() {
    return MAPPER.createArrayNode();
  }

  /** Parses a JSON payload using the protocol's strict mapper. */
  public static JsonNode readTree(byte[] bytes) {
    return MAPPER.readTree(bytes);
  }

  /** Drops every 2025-11-25 transport session, as when the server stops or regenerates its token. */
  public void clearTransportSessions() {
    transportSessions.clear();
  }

  /** HTTP GET is not supported: HooriDB offers no SSE stream. */
  public McpResponse handleGet() {
    return McpResponse.empty(405, Map.of(ALLOW_HEADER, "POST, DELETE"));
  }

  /**
   * HTTP DELETE ends a 2025-11-25 transport session (and its agent sessions); under 2026-07-28 it
   * answers 405 Method Not Allowed.
   */
  public McpResponse handleDelete(Map<String, List<String>> headers) {
    var version = singleHeader(headers, HEADER_PROTOCOL_VERSION);
    if (VERSION_2026_07_28.equals(version)) {
      return McpResponse.empty(405, Map.of(ALLOW_HEADER, "POST"));
    }
    if (version != null && !VERSION_2025_11_25.equals(version)) {
      return McpResponse.empty(400);
    }
    var sessionId = singleHeader(headers, HEADER_SESSION_ID);
    if (sessionId == null || sessionId.isEmpty()) {
      return McpResponse.empty(400);
    }
    pruneExpiredTransportSessions();
    var removed = transportSessions.remove(sessionId);
    if (removed == null) {
      return McpResponse.empty(404);
    }
    removed.deleted = true;
    tools.transportSessionEnded(sessionId);
    return McpResponse.empty(204);
  }

  /** Handles one HTTP POST carrying a single JSON-RPC 2.0 request or notification. */
  public McpResponse handlePost(Map<String, List<String>> headers, byte[] body) {
    JsonNode message;
    try {
      message = MAPPER.readTree(body);
    } catch (JacksonException _) {
      return errorResponse(400, null, PARSE_ERROR, "Parse error", null);
    }
    if (message == null || !message.isObject()) {
      return errorResponse(400, null, INVALID_REQUEST, "Invalid Request", null);
    }
    var validationError = validateEnvelope(message);
    if (validationError != null) {
      return validationError;
    }
    var method = message.get(FIELD_METHOD).stringValue();
    var id = message.get(FIELD_ID); // null for notifications
    var paramsNode = message.get(FIELD_PARAMS);
    ObjectNode params = paramsNode == null ? MAPPER.createObjectNode() : (ObjectNode) paramsNode;
    return dispatch(headers, id, method, params);
  }

  private McpResponse validateEnvelope(JsonNode message) {
    var rpc = message.get(JSONRPC);
    if (rpc == null || !rpc.isString() || !JSONRPC_VERSION.equals(rpc.stringValue())) {
      return errorResponse(
          400, null, INVALID_REQUEST, "Invalid Request: jsonrpc must be 2.0", null);
    }
    var method = message.get(FIELD_METHOD);
    if (method == null || !method.isString() || method.stringValue().isEmpty()) {
      return errorResponse(400, null, INVALID_REQUEST, "Invalid Request: missing method", null);
    }
    if (message.has(FIELD_ID)) {
      var id = message.get(FIELD_ID);
      if (id.isNull() || (!id.isString() && !id.isIntegralNumber())) {
        return errorResponse(
            400, null, INVALID_REQUEST, "Invalid Request: id must be a string or integer", null);
      }
    }
    if (message.has(FIELD_PARAMS) && !message.get(FIELD_PARAMS).isObject()) {
      return errorResponse(
          400, message.get(FIELD_ID), INVALID_PARAMS, "Invalid params: expected an object", null);
    }
    return null;
  }

  private McpResponse dispatch(
      Map<String, List<String>> headers, JsonNode id, String method, ObjectNode params) {
    var sessionId = singleHeader(headers, HEADER_SESSION_ID);
    var headerVersion = singleHeader(headers, HEADER_PROTOCOL_VERSION);
    if (METHOD_INITIALIZE.equals(method) && !isModernRequest(headers, method, params)) {
      return handleInitialize(sessionId, id, params);
    }
    if (isModernRequest(headers, method, params)) {
      return handleModern(headers, id, method, params);
    }
    if (sessionId != null) {
      return handleLegacy(headerVersion, sessionId, id, method, params);
    }
    if (headerVersion != null && !VERSION_2025_11_25.equals(headerVersion)) {
      return unsupportedVersion(id, headerVersion);
    }
    return errorResponse(
        400, id, INVALID_REQUEST, "Missing Mcp-Session-Id header or 2026-07-28 metadata", null);
  }

  private static boolean isModernRequest(
      Map<String, List<String>> headers, String method, ObjectNode params) {
    var meta = params.get(FIELD_META);
    if (meta != null && meta.isObject() && meta.has(META_PROTOCOL_VERSION)) {
      return true;
    }
    if (METHOD_DISCOVER.equals(method)) {
      return true;
    }
    if (singleHeader(headers, HEADER_METHOD) != null) {
      return true;
    }
    var headerVersion = singleHeader(headers, HEADER_PROTOCOL_VERSION);
    return VERSION_2026_07_28.equals(headerVersion);
  }

  private McpResponse handleInitialize(String sessionId, JsonNode id, ObjectNode params) {
    if (id == null) {
      return errorResponse(400, null, INVALID_REQUEST, "initialize must be a request", null);
    }
    if (sessionId != null) {
      return errorResponse(
          400, id, INVALID_REQUEST, "initialize must not carry Mcp-Session-Id", null);
    }
    var requested = params.get("protocolVersion");
    if (requested == null || !requested.isString() || requested.stringValue().isEmpty()) {
      return errorResponse(400, id, INVALID_PARAMS, "Missing protocolVersion", null);
    }
    var clientName = clientNameOf(params.get("clientInfo"));
    var newSessionId = newSessionId();
    pruneExpiredTransportSessions();
    transportSessions.put(
        newSessionId, new TransportSession(newSessionId, clientName, clock.instant()));

    var result = MAPPER.createObjectNode();
    result.put("protocolVersion", VERSION_2025_11_25);
    result.putObject("capabilities").putObject(FIELD_TOOLS);
    result.set("serverInfo", serverInfo());
    result.put("instructions", INSTRUCTIONS);
    return resultResponse(200, Map.of(HEADER_SESSION_ID, newSessionId), id, result);
  }

  private McpResponse handleLegacy(
      String headerVersion, String sessionId, JsonNode id, String method, ObjectNode params) {
    if (headerVersion != null && !VERSION_2025_11_25.equals(headerVersion)) {
      return errorResponse(
          400, id, INVALID_PARAMS, "Unsupported MCP-Protocol-Version header", null);
    }
    pruneExpiredTransportSessions();
    var session = transportSessions.get(sessionId);
    if (session == null) {
      return McpResponse.empty(404);
    }
    session.lastActivity = clock.instant();
    if (id == null) {
      return handleLegacyNotification(session, method, params);
    }
    return switch (method) {
      case METHOD_PING -> resultResponse(200, Map.of(), id, MAPPER.createObjectNode());
      case METHOD_TOOLS_LIST -> resultResponse(200, Map.of(), id, toolsListResult(false));
      case METHOD_TOOLS_CALL -> handleToolCall(id, params, session.clientName, session, false);
      default -> errorResponse(200, id, METHOD_NOT_FOUND, "Method not found: " + method, null);
    };
  }

  private McpResponse handleLegacyNotification(
      TransportSession session, String method, ObjectNode params) {
    if ("notifications/initialized".equals(method)) {
      session.initialized = true;
    } else if ("notifications/cancelled".equals(method)) {
      var reqId = params.get("requestId");
      if (reqId != null && (reqId.isString() || reqId.isIntegralNumber())) {
        tools.requestCancelled(session.id, reqId.toString()); // JSON text: "7" is not 7
      }
    }
    return McpResponse.empty(202);
  }

  private McpResponse handleModern(
      Map<String, List<String>> headers, JsonNode id, String method, ObjectNode params) {
    if (id == null) {
      return McpResponse.empty(202);
    }
    var metaError = validateModernMetaAndHeaders(headers, id, method, params);
    if (metaError != null) {
      return metaError;
    }
    var meta = params.get(FIELD_META);
    var clientName = clientNameOf(meta.get(META_CLIENT_INFO));
    return switch (method) {
      case METHOD_DISCOVER -> resultResponse(200, Map.of(), id, discoverResult());
      case METHOD_TOOLS_LIST -> resultResponse(200, Map.of(), id, toolsListResult(true));
      case METHOD_TOOLS_CALL -> handleToolCall(id, params, clientName, null, true);
      case METHOD_SKILLS_LIST -> handleSkillsList(id, params);
      case METHOD_SKILLS_GET -> handleSkillsGet(id, params);
      case METHOD_RESOURCES_LIST -> handleResourcesList(id, params);
      case METHOD_RESOURCES_READ -> handleResourcesRead(id, params);
      default -> errorResponse(404, id, METHOD_NOT_FOUND, "Method not found: " + method, null);
    };
  }

  private McpResponse validateModernMetaAndHeaders(
      Map<String, List<String>> headers, JsonNode id, String method, ObjectNode params) {
    var meta = params.get(FIELD_META);
    if (meta == null || !meta.isObject()) {
      return errorResponse(400, id, INVALID_PARAMS, "Missing params._meta", null);
    }
    var metaVersionNode = meta.get(META_PROTOCOL_VERSION);
    if (metaVersionNode == null || !metaVersionNode.isString()) {
      return errorResponse(
          400, id, INVALID_PARAMS, "Missing " + META_PROTOCOL_VERSION + " in params._meta", null);
    }
    var capsNode = meta.get(META_CLIENT_CAPABILITIES);
    if (capsNode == null || !capsNode.isObject()) {
      return errorResponse(
          400,
          id,
          INVALID_PARAMS,
          "Missing " + META_CLIENT_CAPABILITIES + " in params._meta",
          null);
    }
    var metaVersion = metaVersionNode.stringValue();
    var headerVersion = singleHeader(headers, HEADER_PROTOCOL_VERSION);
    if (headerVersion == null || !headerVersion.equals(metaVersion)) {
      return headerMismatch(
          id, HEADER_PROTOCOL_VERSION + " header is missing or does not match body");
    }
    if (!VERSION_2026_07_28.equals(metaVersion)) {
      return unsupportedVersion(id, metaVersion);
    }
    return validateMirroredHeaders(headers, id, method, params);
  }

  private McpResponse validateMirroredHeaders(
      Map<String, List<String>> headers, JsonNode id, String method, ObjectNode params) {
    var headerMethod = singleHeader(headers, HEADER_METHOD);
    if (headerMethod == null || !isPlainHeaderValue(headerMethod) || !headerMethod.equals(method)) {
      return headerMismatch(id, HEADER_METHOD + " header is missing or does not match method");
    }
    if (METHOD_TOOLS_CALL.equals(method)) {
      return validateMirroredName(headers, id, method, params, FIELD_NAME);
    }
    if (METHOD_RESOURCES_READ.equals(method)) {
      return validateMirroredName(headers, id, method, params, FIELD_URI);
    }
    return null;
  }

  private McpResponse validateMirroredName(
      Map<String, List<String>> headers,
      JsonNode id,
      String method,
      ObjectNode params,
      String field) {
    var valueNode = params.get(field);
    if (valueNode == null || !valueNode.isString()) {
      return null;
    }
    var headerName = singleHeader(headers, HEADER_NAME);
    if (headerName == null) {
      return headerMismatch(id, HEADER_NAME + " header is required for " + method);
    }
    var decoded = decodeHeaderValue(headerName);
    if (decoded == null || !decoded.equals(valueNode.stringValue())) {
      return headerMismatch(id, HEADER_NAME + " header does not match params." + field);
    }
    return null;
  }

  private McpResponse handleToolCall(
      JsonNode id,
      ObjectNode params,
      String fallbackClient,
      TransportSession transport,
      boolean modern) {
    var nameNode = params.get(FIELD_NAME);
    if (nameNode == null || !nameNode.isString() || nameNode.stringValue().isEmpty()) {
      return errorResponse(200, id, INVALID_PARAMS, "Missing tool name", null);
    }
    var argsNode = params.get("arguments");
    if (argsNode != null && !argsNode.isObject()) {
      return errorResponse(200, id, INVALID_PARAMS, "Tool arguments must be a JSON object", null);
    }
    ObjectNode args = argsNode == null ? MAPPER.createObjectNode() : (ObjectNode) argsNode;
    var toolName = nameNode.stringValue();
    var requestId = id.toString(); // as JSON text, so that the string "7" and the number 7 differ
    McpTools.ToolResult outcome;
    try {
      outcome = invokeTool(toolName, args, fallbackClient, transport, requestId);
    } catch (IllegalArgumentException invalid) {
      return errorResponse(200, id, INVALID_PARAMS, invalid.getMessage(), null);
    }
    if (outcome == null) {
      return errorResponse(200, id, INVALID_PARAMS, "Unknown tool: " + toolName, null);
    }
    return resultResponse(200, Map.of(), id, toolCallResult(outcome, modern));
  }

  private McpTools.ToolResult invokeTool(
      String toolName,
      ObjectNode args,
      String fallbackClient,
      TransportSession transport,
      String transportRequestId) {
    var transportSessionId = transport == null ? null : transport.id;
    return switch (toolName) {
      case TOOL_OPEN_SESSION -> openSession(args, fallbackClient, transport);
      case TOOL_END_SESSION -> tools.endSession(requiredString(args, FIELD_SESSION));
      case TOOL_LIST_CONNECTIONS -> tools.listConnections();
      case TOOL_LIST_OBJECTS ->
        tools.listObjects(
            requiredString(args, FIELD_SESSION),
            requiredString(args, FIELD_CONNECTION),
            optionalString(args, FIELD_DATABASE),
            optionalString(args, FIELD_SCHEMA),
            transportSessionId,
            transportRequestId);
      case TOOL_DESCRIBE ->
        tools.describe(
            requiredString(args, FIELD_SESSION),
            requiredString(args, FIELD_CONNECTION),
            requiredString(args, FIELD_DATABASE),
            optionalString(args, FIELD_SCHEMA),
            requiredString(args, FIELD_TABLE),
            transportSessionId,
            transportRequestId);
      case TOOL_QUERY ->
        tools.query(
            requiredString(args, FIELD_SESSION),
            requiredString(args, FIELD_CONNECTION),
            optionalString(args, FIELD_DATABASE),
            requiredString(args, FIELD_STATEMENT),
            optionalBoundedInt(
                args, FIELD_MAX_ROWS, AgentQuery.DEFAULT_MAX_ROWS, 1, AgentQuery.MAX_ROWS_LIMIT),
            transportSessionId,
            transportRequestId);
      case TOOL_EXECUTE ->
        tools.execute(
            requiredString(args, FIELD_SESSION),
            requiredString(args, FIELD_CONNECTION),
            optionalString(args, FIELD_DATABASE),
            requiredString(args, FIELD_STATEMENT),
            transportSessionId,
            transportRequestId);
      case TOOL_COMMIT ->
        tools.commit(
            requiredString(args, FIELD_SESSION),
            requiredString(args, FIELD_CONNECTION),
            transportSessionId,
            transportRequestId);
      case TOOL_ROLLBACK ->
        tools.rollback(
            requiredString(args, FIELD_SESSION),
            requiredString(args, FIELD_CONNECTION),
            transportSessionId,
            transportRequestId);
      case TOOL_AWAIT_APPROVAL ->
        tools.awaitApproval(
            requiredString(args, FIELD_SESSION),
            requiredPositiveInt(args, FIELD_REQUEST),
            transportSessionId,
            transportRequestId);
      default -> null;
    };
  }

  private McpTools.ToolResult openSession(
      ObjectNode args, String fallbackClient, TransportSession transport) {
    var client = optionalString(args, "client");
    var opened = tools.openSession(
        client != null && !client.isBlank() ? client : fallbackClient,
        transport == null ? null : transport.id);
    if (transport == null || !transport.deleted || opened.isError()) {
      return opened;
    }
    // Its DELETE may have ended the transport's agent sessions before this one was opened.
    tools.transportSessionEnded(transport.id);
    return McpTools.ToolResult.error(
        "The MCP session was deleted while open_session ran, so this call left no agent session"
            + " open.");
  }

  private static String optionalString(ObjectNode args, String field) {
    var node = args.get(field);
    if (node == null || node.isNull()) {
      return null;
    }
    if (!node.isString()) {
      throw new IllegalArgumentException("Argument '" + field + "' must be a string");
    }
    return node.stringValue();
  }

  private static String requiredString(ObjectNode args, String field) {
    var value = optionalString(args, field);
    if (value == null || value.isEmpty()) {
      throw new IllegalArgumentException("Missing required argument '" + field + "'");
    }
    return value;
  }

  private static int requiredPositiveInt(ObjectNode args, String field) {
    var node = args.get(field);
    if (node == null || node.isNull()) {
      throw new IllegalArgumentException("Missing required argument '" + field + "'");
    }
    return exactIntInRange(node, field, 1, Integer.MAX_VALUE);
  }

  private static int optionalBoundedInt(
      ObjectNode args, String field, int fallback, int min, int max) {
    var node = args.get(field);
    if (node == null || node.isNull()) {
      return fallback;
    }
    return exactIntInRange(node, field, min, max);
  }

  // 7.0 is the integer 7 to JSON Schema; 7.5 is not.
  private static int exactIntInRange(JsonNode node, String field, int min, int max) {
    if (!node.isNumber()
        || node.decimalValue().stripTrailingZeros().scale() > 0
        || !node.canConvertToInt()) {
      throw new IllegalArgumentException(
          "Argument '" + field + "' must be an integer between " + min + " and " + max);
    }
    int value = node.intValue();
    if (value < min || value > max) {
      throw new IllegalArgumentException(
          "Argument '" + field + "' must be between " + min + " and " + max);
    }
    return value;
  }

  // What server/discover, tools/list, skills/*, and resources/* give changes with HooriDB's
  // version alone; a client keeps it for a minute, for this token only.
  private static void cacheable(ObjectNode result) {
    result.put("ttlMs", 60_000);
    result.put("cacheScope", "private");
  }

  private ObjectNode discoverResult() {
    var result = MAPPER.createObjectNode();
    result.put(FIELD_RESULT_TYPE, RESULT_COMPLETE);
    cacheable(result);
    var versions = result.putArray("supportedVersions");
    SUPPORTED_VERSIONS.forEach(versions::add);
    var capabilities = result.putObject("capabilities");
    capabilities.putObject(FIELD_TOOLS);
    capabilities.putObject(FIELD_RESOURCES);
    capabilities.putObject("extensions").putObject(McpSkills.EXTENSION);
    result.putObject(FIELD_META).set(META_SERVER_INFO, serverInfo());
    result.put("instructions", INSTRUCTIONS);
    return result;
  }

  private McpResponse handleSkillsList(JsonNode id, ObjectNode params) {
    if (hasCursor(params)) {
      return errorResponse(200, id, INVALID_PARAMS, INVALID_CURSOR, null);
    }
    var result = cacheableModernResult();
    var list = result.putArray("skills");
    for (var skill : McpSkills.catalog().skills()) {
      list.add(McpSkills.skillNode(skill));
    }
    return resultResponse(200, Map.of(), id, result);
  }

  private McpResponse handleSkillsGet(JsonNode id, ObjectNode params) {
    var uri = nonEmptyString(params, FIELD_URI);
    if (uri == null) {
      return errorResponse(200, id, INVALID_PARAMS, "Missing skill uri", null);
    }
    var skill = McpSkills.catalog().skill(uri);
    if (skill == null) {
      return errorResponse(200, id, INVALID_PARAMS, "No skill is served at " + uri, null);
    }
    var result = cacheableModernResult();
    result.set("skill", McpSkills.skillNode(skill));
    return resultResponse(200, Map.of(), id, result);
  }

  private McpResponse handleResourcesList(JsonNode id, ObjectNode params) {
    if (hasCursor(params)) {
      return errorResponse(200, id, INVALID_PARAMS, INVALID_CURSOR, null);
    }
    var result = cacheableModernResult();
    var list = result.putArray(FIELD_RESOURCES);
    for (var file : McpSkills.catalog().resources()) {
      list.add(McpSkills.resourceNode(file));
    }
    return resultResponse(200, Map.of(), id, result);
  }

  private McpResponse handleResourcesRead(JsonNode id, ObjectNode params) {
    var uri = nonEmptyString(params, FIELD_URI);
    if (uri == null) {
      return errorResponse(200, id, INVALID_PARAMS, "Missing resource uri", null);
    }
    var file = McpSkills.catalog().resource(uri);
    if (file == null) {
      return errorResponse(
          200,
          id,
          INVALID_PARAMS,
          "Resource not found: " + uri,
          MAPPER.createObjectNode().put(FIELD_URI, uri));
    }
    var result = cacheableModernResult();
    result.putArray("contents").add(McpSkills.resourceContentNode(file));
    return resultResponse(200, Map.of(), id, result);
  }

  private ObjectNode cacheableModernResult() {
    var result = MAPPER.createObjectNode();
    result.put(FIELD_RESULT_TYPE, RESULT_COMPLETE);
    cacheable(result);
    result.putObject(FIELD_META).set(META_SERVER_INFO, serverInfo());
    return result;
  }

  private static boolean hasCursor(ObjectNode params) {
    var cursor = params.get(FIELD_CURSOR);
    return cursor != null && !cursor.isNull();
  }

  private static String nonEmptyString(ObjectNode params, String field) {
    var node = params.get(field);
    return node != null && node.isString() && !node.stringValue().isEmpty()
        ? node.stringValue()
        : null;
  }

  private ObjectNode toolsListResult(boolean modern) {
    var result = MAPPER.createObjectNode();
    if (modern) {
      result.put(FIELD_RESULT_TYPE, RESULT_COMPLETE);
      cacheable(result);
    }
    var list = result.putArray(FIELD_TOOLS);
    list.add(openSessionTool());
    list.add(endSessionTool());
    list.add(listConnectionsTool());
    list.add(listObjectsTool());
    list.add(describeTool());
    list.add(queryTool());
    list.add(executeTool());
    list.add(commitTool());
    list.add(rollbackTool());
    list.add(awaitApprovalTool());
    if (modern) {
      result.putObject(FIELD_META).set(META_SERVER_INFO, serverInfo());
    }
    return result;
  }

  private ObjectNode toolCallResult(McpTools.ToolResult outcome, boolean modern) {
    var result = MAPPER.createObjectNode();
    if (modern) {
      result.put(FIELD_RESULT_TYPE, RESULT_COMPLETE);
    }
    var content = result.putArray("content");
    content.addObject().put(FIELD_TYPE, "text").put("text", outcome.text());
    if (outcome.structured() != null) {
      result.set("structuredContent", outcome.structured());
    }
    if (outcome.isError()) {
      result.put("isError", true);
    }
    if (modern) {
      result.putObject(FIELD_META).set(META_SERVER_INFO, serverInfo());
    }
    return result;
  }

  private static ObjectNode openSessionTool() {
    var tool = MAPPER.createObjectNode();
    tool.put(FIELD_NAME, TOOL_OPEN_SESSION);
    tool.put(
        FIELD_DESCRIPTION,
        "Opens a HooriDB agent session and returns an opaque session handle to pass to other"
            + " tools. Sessions expire after 10 minutes with no call, and at most 4 sessions may"
            + " be open at once.");
    var schema = tool.putObject(FIELD_INPUT_SCHEMA);
    schema.put(FIELD_TYPE, TYPE_OBJECT);
    schema
        .putObject(FIELD_PROPERTIES)
        .putObject("client")
        .put(FIELD_TYPE, TYPE_STRING)
        .put(
            FIELD_DESCRIPTION,
            "Optional client name shown to the user in HooriDB (marked as unverified).");
    schema.put(FIELD_ADDITIONAL_PROPERTIES, false);
    return tool;
  }

  private static final String DESC_SESSION = "The session handle returned by open_session.";
  private static final String DESC_CONNECTION = "The connection id returned by list_connections.";

  private static ObjectNode endSessionTool() {
    var tool = MAPPER.createObjectNode();
    tool.put(FIELD_NAME, TOOL_END_SESSION);
    tool.put(
        FIELD_DESCRIPTION,
        "Ends an open HooriDB agent session, rolling back any open transactions (never"
            + " committing) and closing its database sessions. A commit already running finishes,"
            + " but its outcome is then reported only to the HooriDB user, as await_approval no"
            + " longer finds the session: await a pending commit before ending the session.");
    var schema = tool.putObject(FIELD_INPUT_SCHEMA);
    schema.put(FIELD_TYPE, TYPE_OBJECT);
    schema
        .putObject(FIELD_PROPERTIES)
        .putObject(FIELD_SESSION)
        .put(FIELD_TYPE, TYPE_STRING)
        .put(FIELD_DESCRIPTION, DESC_SESSION);
    schema.putArray(FIELD_REQUIRED).add(FIELD_SESSION);
    schema.put(FIELD_ADDITIONAL_PROPERTIES, false);
    return tool;
  }

  private static ObjectNode listConnectionsTool() {
    var tool = MAPPER.createObjectNode();
    tool.put(FIELD_NAME, TOOL_LIST_CONNECTIONS);
    tool.put(
        FIELD_DESCRIPTION,
        "Lists the database connections that the user has exposed to AI agents in HooriDB,"
            + " returning each connection's id, name, provider, access level, and whether it is"
            + " connected.");
    var schema = tool.putObject(FIELD_INPUT_SCHEMA);
    schema.put(FIELD_TYPE, TYPE_OBJECT);
    schema.putObject(FIELD_PROPERTIES);
    schema.put(FIELD_ADDITIONAL_PROPERTIES, false);
    return tool;
  }

  private static ObjectNode listObjectsTool() {
    var tool = MAPPER.createObjectNode();
    tool.put(FIELD_NAME, TOOL_LIST_OBJECTS);
    tool.put(
        FIELD_DESCRIPTION,
        "Lists database catalog objects one level at a time: omit database to list databases; pass"
            + " database to list schemas (PostgreSQL), tables and views (MariaDB/MySQL), or"
            + " collections and views (MongoDB); pass database and schema to list tables and views"
            + " with their kind on PostgreSQL. The first request for a connection in a session asks"
            + " the user in HooriDB to approve using it (connecting it if needed). At most one"
            + " request per session may wait or run at a time; if still waiting after ~50 s,"
            + " returns 'pending (request n)' so you can call await_approval.");
    var schema = tool.putObject(FIELD_INPUT_SCHEMA);
    schema.put(FIELD_TYPE, TYPE_OBJECT);
    var props = schema.putObject(FIELD_PROPERTIES);
    props
        .putObject(FIELD_SESSION)
        .put(FIELD_TYPE, TYPE_STRING)
        .put(FIELD_DESCRIPTION, DESC_SESSION);
    props
        .putObject(FIELD_CONNECTION)
        .put(FIELD_TYPE, TYPE_STRING)
        .put(FIELD_DESCRIPTION, DESC_CONNECTION);
    props
        .putObject(FIELD_DATABASE)
        .put(FIELD_TYPE, TYPE_STRING)
        .put(FIELD_DESCRIPTION, "Optional database name to inspect.");
    props
        .putObject(FIELD_SCHEMA)
        .put(FIELD_TYPE, TYPE_STRING)
        .put(
            FIELD_DESCRIPTION,
            "Optional schema name (for providers with schemas, e.g. PostgreSQL; omit on MariaDB,"
                + " MySQL, and MongoDB).");
    schema.putArray(FIELD_REQUIRED).add(FIELD_SESSION).add(FIELD_CONNECTION);
    schema.put(FIELD_ADDITIONAL_PROPERTIES, false);
    return tool;
  }

  private static ObjectNode describeTool() {
    var tool = MAPPER.createObjectNode();
    tool.put(FIELD_NAME, TOOL_DESCRIBE);
    tool.put(
        FIELD_DESCRIPTION,
        "Describes a SQL table or view (columns with type, nullable, primary key position; foreign"
            + " keys; indexes) or a MongoDB collection or view (sampled fields from up to 100"
            + " documents and indexes). The first request for a connection in a session asks the"
            + " user in HooriDB to approve using it (connecting it if needed). At most one request"
            + " per session may wait or run at a time; if still waiting after ~50 s, returns"
            + " 'pending (request n)' so you can call await_approval.");
    var schema = tool.putObject(FIELD_INPUT_SCHEMA);
    schema.put(FIELD_TYPE, TYPE_OBJECT);
    var props = schema.putObject(FIELD_PROPERTIES);
    props
        .putObject(FIELD_SESSION)
        .put(FIELD_TYPE, TYPE_STRING)
        .put(FIELD_DESCRIPTION, DESC_SESSION);
    props
        .putObject(FIELD_CONNECTION)
        .put(FIELD_TYPE, TYPE_STRING)
        .put(FIELD_DESCRIPTION, DESC_CONNECTION);
    props
        .putObject(FIELD_DATABASE)
        .put(FIELD_TYPE, TYPE_STRING)
        .put(FIELD_DESCRIPTION, "The database containing the table, view, or collection.");
    props
        .putObject(FIELD_SCHEMA)
        .put(FIELD_TYPE, TYPE_STRING)
        .put(
            FIELD_DESCRIPTION,
            "The schema containing the table or view (required on PostgreSQL; omit on MariaDB,"
                + " MySQL, and MongoDB).");
    props
        .putObject(FIELD_TABLE)
        .put(FIELD_TYPE, TYPE_STRING)
        .put(FIELD_DESCRIPTION, "The table, view, or MongoDB collection name to describe.");
    schema
        .putArray(FIELD_REQUIRED)
        .add(FIELD_SESSION)
        .add(FIELD_CONNECTION)
        .add(FIELD_DATABASE)
        .add(FIELD_TABLE);
    schema.put(FIELD_ADDITIONAL_PROPERTIES, false);
    return tool;
  }

  private static ObjectNode queryTool() {
    var tool = MAPPER.createObjectNode();
    tool.put(FIELD_NAME, TOOL_QUERY);
    tool.put(
        FIELD_DESCRIPTION,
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
            + " can call await_approval.");
    var schema = tool.putObject(FIELD_INPUT_SCHEMA);
    schema.put(FIELD_TYPE, TYPE_OBJECT);
    var props = schema.putObject(FIELD_PROPERTIES);
    props
        .putObject(FIELD_SESSION)
        .put(FIELD_TYPE, TYPE_STRING)
        .put(FIELD_DESCRIPTION, DESC_SESSION);
    props
        .putObject(FIELD_CONNECTION)
        .put(FIELD_TYPE, TYPE_STRING)
        .put(FIELD_DESCRIPTION, DESC_CONNECTION);
    props
        .putObject(FIELD_DATABASE)
        .put(FIELD_TYPE, TYPE_STRING)
        .put(
            FIELD_DESCRIPTION,
            "Optional database name to run the query against. Defaults to the connection's"
                + " database.");
    props
        .putObject(FIELD_STATEMENT)
        .put(FIELD_TYPE, TYPE_STRING)
        .put(
            FIELD_DESCRIPTION,
            "A single plain-read SQL statement or read-only MongoDB shell statement to run.");
    props
        .putObject(FIELD_MAX_ROWS)
        .put(FIELD_TYPE, TYPE_INTEGER)
        .put("minimum", 1)
        .put("maximum", AgentQuery.MAX_ROWS_LIMIT)
        .put(
            FIELD_DESCRIPTION,
            "Optional maximum number of rows to return (default "
                + AgentQuery.DEFAULT_MAX_ROWS
                + ", maximum "
                + AgentQuery.MAX_ROWS_LIMIT
                + ").");
    schema.putArray(FIELD_REQUIRED).add(FIELD_SESSION).add(FIELD_CONNECTION).add(FIELD_STATEMENT);
    schema.put(FIELD_ADDITIONAL_PROPERTIES, false);
    return tool;
  }

  private static ObjectNode executeTool() {
    var tool = MAPPER.createObjectNode();
    tool.put(FIELD_NAME, TOOL_EXECUTE);
    tool.put(
        FIELD_DESCRIPTION,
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
            + " still waiting after ~50 s, returns 'pending (request n)' for await_approval.");
    var schema = tool.putObject(FIELD_INPUT_SCHEMA);
    schema.put(FIELD_TYPE, TYPE_OBJECT);
    var props = schema.putObject(FIELD_PROPERTIES);
    props
        .putObject(FIELD_SESSION)
        .put(FIELD_TYPE, TYPE_STRING)
        .put(FIELD_DESCRIPTION, DESC_SESSION);
    props
        .putObject(FIELD_CONNECTION)
        .put(FIELD_TYPE, TYPE_STRING)
        .put(FIELD_DESCRIPTION, DESC_CONNECTION);
    props
        .putObject(FIELD_DATABASE)
        .put(FIELD_TYPE, TYPE_STRING)
        .put(
            FIELD_DESCRIPTION,
            "Optional database name. On SQL, pins the open transaction on its first statement;"
                + " subsequent execute calls in the same transaction must omit it or match the"
                + " pinned database.");
    props
        .putObject(FIELD_STATEMENT)
        .put(FIELD_TYPE, TYPE_STRING)
        .put(FIELD_DESCRIPTION, "A single SQL statement or MongoDB shell statement to run.");
    schema.putArray(FIELD_REQUIRED).add(FIELD_SESSION).add(FIELD_CONNECTION).add(FIELD_STATEMENT);
    schema.put(FIELD_ADDITIONAL_PROPERTIES, false);
    return tool;
  }

  private static ObjectNode commitTool() {
    var tool = MAPPER.createObjectNode();
    tool.put(FIELD_NAME, TOOL_COMMIT);
    tool.put(
        FIELD_DESCRIPTION,
        "Asks the user in HooriDB to approve committing the open SQL transaction for the"
            + " connection, listing every statement run in it (MongoDB has no transactions; each"
            + " approved execute takes effect immediately). Withdraws any waiting approval request"
            + " for that connection first. Before sending COMMIT, HooriDB checks the server's"
            + " transaction status; an uncertain commit outcome is reported and never repeated"
            + " automatically. If still waiting after ~50 s, returns 'pending (request n)' for"
            + " await_approval.");
    var schema = tool.putObject(FIELD_INPUT_SCHEMA);
    schema.put(FIELD_TYPE, TYPE_OBJECT);
    var props = schema.putObject(FIELD_PROPERTIES);
    props
        .putObject(FIELD_SESSION)
        .put(FIELD_TYPE, TYPE_STRING)
        .put(FIELD_DESCRIPTION, DESC_SESSION);
    props
        .putObject(FIELD_CONNECTION)
        .put(FIELD_TYPE, TYPE_STRING)
        .put(FIELD_DESCRIPTION, DESC_CONNECTION);
    schema.putArray(FIELD_REQUIRED).add(FIELD_SESSION).add(FIELD_CONNECTION);
    schema.put(FIELD_ADDITIONAL_PROPERTIES, false);
    return tool;
  }

  private static ObjectNode rollbackTool() {
    var tool = MAPPER.createObjectNode();
    tool.put(FIELD_NAME, TOOL_ROLLBACK);
    tool.put(
        FIELD_DESCRIPTION,
        "Rolls back the open SQL transaction for the connection without asking for approval"
            + " (MongoDB has no transactions; each approved execute takes effect immediately)."
            + " Withdraws any waiting approval request for that connection first, waits for any"
            + " running execute on that connection to settle, and is refused while a commit is"
            + " running.");
    var schema = tool.putObject(FIELD_INPUT_SCHEMA);
    schema.put(FIELD_TYPE, TYPE_OBJECT);
    var props = schema.putObject(FIELD_PROPERTIES);
    props
        .putObject(FIELD_SESSION)
        .put(FIELD_TYPE, TYPE_STRING)
        .put(FIELD_DESCRIPTION, DESC_SESSION);
    props
        .putObject(FIELD_CONNECTION)
        .put(FIELD_TYPE, TYPE_STRING)
        .put(FIELD_DESCRIPTION, DESC_CONNECTION);
    schema.putArray(FIELD_REQUIRED).add(FIELD_SESSION).add(FIELD_CONNECTION);
    schema.put(FIELD_ADDITIONAL_PROPERTIES, false);
    return tool;
  }

  private static ObjectNode awaitApprovalTool() {
    var tool = MAPPER.createObjectNode();
    tool.put(FIELD_NAME, TOOL_AWAIT_APPROVAL);
    tool.put(
        FIELD_DESCRIPTION,
        "Waits up to ~50 s for a pending request in the session to finish and returns its outcome,"
            + " or 'pending (request n)' if still waiting. Calling await_approval again for one"
            + " of the session's last 50 requests returns the same outcome without running it"
            + " again; an older one is unknown. Waiting requests expire after 10 minutes without"
            + " approval.");
    var schema = tool.putObject(FIELD_INPUT_SCHEMA);
    schema.put(FIELD_TYPE, TYPE_OBJECT);
    var props = schema.putObject(FIELD_PROPERTIES);
    props
        .putObject(FIELD_SESSION)
        .put(FIELD_TYPE, TYPE_STRING)
        .put(FIELD_DESCRIPTION, DESC_SESSION);
    props
        .putObject(FIELD_REQUEST)
        .put(FIELD_TYPE, TYPE_INTEGER)
        .put("minimum", 1)
        .put("maximum", Integer.MAX_VALUE)
        .put(FIELD_DESCRIPTION, "The positive request number from a 'pending (request n)' result.");
    schema.putArray(FIELD_REQUIRED).add(FIELD_SESSION).add(FIELD_REQUEST);
    schema.put(FIELD_ADDITIONAL_PROPERTIES, false);
    return tool;
  }

  private ObjectNode serverInfo() {
    return MAPPER.createObjectNode().put(FIELD_NAME, SERVER_NAME).put("version", serverVersion);
  }

  private McpResponse unsupportedVersion(JsonNode id, String requested) {
    var data = MAPPER.createObjectNode();
    var supported = data.putArray("supported");
    SUPPORTED_VERSIONS.forEach(supported::add);
    data.put("requested", requested);
    return errorResponse(
        400, id, UNSUPPORTED_PROTOCOL_VERSION, "Unsupported protocol version", data);
  }

  private McpResponse headerMismatch(JsonNode id, String message) {
    return errorResponse(400, id, HEADER_MISMATCH, message, null);
  }

  private static McpResponse resultResponse(
      int status, Map<String, String> extraHeaders, JsonNode id, ObjectNode result) {
    var envelope = MAPPER.createObjectNode();
    envelope.put(JSONRPC, JSONRPC_VERSION);
    envelope.set(FIELD_ID, id);
    envelope.set(FIELD_RESULT, result);
    return McpResponse.json(status, extraHeaders, MAPPER.writeValueAsBytes(envelope));
  }

  private static McpResponse errorResponse(
      int status, JsonNode id, int code, String message, ObjectNode data) {
    var envelope = MAPPER.createObjectNode();
    envelope.put(JSONRPC, JSONRPC_VERSION);
    if (id != null && !id.isNull()) {
      envelope.set(FIELD_ID, id);
    } else {
      envelope.putNull(FIELD_ID); // JSON-RPC: null where the request's id is not known
    }
    var error = envelope.putObject(FIELD_ERROR);
    error.put("code", code);
    error.put("message", message);
    if (data != null) {
      error.set("data", data);
    }
    return McpResponse.json(status, MAPPER.writeValueAsBytes(envelope));
  }

  // Forgets idle transport sessions alone: their agent sessions expire by the app's own idle check,
  // which keeps one whose transaction is open, where ending it would roll back its writes.
  private void pruneExpiredTransportSessions() {
    var cutoff = clock.instant().minus(transportTimeout);
    transportSessions.values().removeIf(t -> !t.lastActivity.isAfter(cutoff));
  }

  private static String clientNameOf(JsonNode clientInfo) {
    if (clientInfo != null && clientInfo.isObject()) {
      var name = clientInfo.get(FIELD_NAME);
      if (name != null && name.isString() && !name.stringValue().isBlank()) {
        return name.stringValue();
      }
    }
    return null;
  }

  private static String newSessionId() {
    var bytes = new byte[16];
    RANDOM.nextBytes(bytes);
    return HEX.formatHex(bytes);
  }

  /** Returns the single value of a header (case-insensitive name), or null if absent or repeated. */
  static String singleHeader(Map<String, List<String>> headers, String name) {
    if (headers == null) {
      return null;
    }
    String found = null;
    for (var entry : headers.entrySet()) {
      if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(name)) {
        var values = entry.getValue();
        if (values == null || values.isEmpty()) {
          continue;
        }
        if (values.size() > 1 || found != null) {
          return null;
        }
        found = values.getFirst();
      }
    }
    return found;
  }

  /**
   * Decodes a mirrored header value per MCP 2026-07-28 (plain ASCII or {@code =?base64?...?=});
   * returns {@code null} when the value contains invalid characters or invalid Base64/UTF-8.
   */
  static String decodeHeaderValue(String raw) {
    if (raw.startsWith(BASE64_PREFIX) && raw.endsWith(BASE64_SUFFIX)) {
      if (raw.length() < BASE64_PREFIX.length() + BASE64_SUFFIX.length()) {
        return null; // the markers overlap: neither Base64 nor a plain name
      }
      var encoded = raw.substring(BASE64_PREFIX.length(), raw.length() - BASE64_SUFFIX.length());
      byte[] decoded;
      try {
        decoded = Base64.getDecoder().decode(encoded);
      } catch (IllegalArgumentException _) {
        return null;
      }
      try {
        return StandardCharsets.UTF_8
            .newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(decoded))
            .toString();
      } catch (CharacterCodingException _) {
        return null;
      }
    }
    return isPlainHeaderValue(raw) ? raw : null;
  }

  private static boolean isPlainHeaderValue(String value) {
    if (value.isEmpty()) {
      return false;
    }
    char first = value.charAt(0);
    char last = value.charAt(value.length() - 1);
    if (first == ' ' || first == '\t' || last == ' ' || last == '\t') {
      return false;
    }
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      if (c != ' ' && c != '\t' && (c < 0x21 || c > 0x7E)) {
        return false;
      }
    }
    return true;
  }
}
