package dev.hoori.db.app;

import dev.hoori.db.core.catalog.CatalogException;
import dev.hoori.db.core.catalog.Column;
import dev.hoori.db.core.catalog.Container;
import dev.hoori.db.core.catalog.Database;
import dev.hoori.db.core.catalog.ForeignKey;
import dev.hoori.db.core.catalog.Index;
import dev.hoori.db.core.catalog.Schema;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.connect.ConnectionException;
import dev.hoori.db.core.connection.Capability;
import dev.hoori.db.core.connection.ConnectionProfile;
import dev.hoori.db.core.connection.ServerVersion;
import dev.hoori.db.core.mcp.McpProtocol;
import dev.hoori.db.core.mcp.McpTools;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Consumer;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Runs catalog reads ({@code list_objects} and {@code describe}) for AI agents on {@link
 * CatalogTree}'s read-only lanes and formats their structured JSON results without host, port,
 * user, or password.
 */
final class AgentCatalog {

  private static final String FIELD_NAME = "name";
  private static final String FIELD_SYSTEM = "system";
  private static final String FIELD_LEVEL = "level";
  private static final String FIELD_DATABASE = "database";
  private static final String FIELD_SCHEMA = "schema";
  private static final String FIELD_TABLE = "table";
  private static final String FIELD_KIND = "kind";
  private static final String FIELD_COLUMNS = "columns";
  private static final String FIELD_INDEXES = "indexes";

  private AgentCatalog() {}

  /** A catalog read requested by an agent session. */
  sealed interface Operation {
    String database();

    default String tool() {
      return this instanceof Describe ? McpProtocol.TOOL_DESCRIBE : McpProtocol.TOOL_LIST_OBJECTS;
    }

    default String target() {
      return switch (this) {
        case ListObjects(var db, var schema) -> target(db, schema);
        case Describe(var db, var schema, var table) -> target(db, schema, table);
      };
    }

    // Each name quoted on its own, so that a dot in a name cannot pass for a level.
    private static String target(String... parts) {
      var named = Arrays.stream(parts)
          .filter(part -> part != null && !part.isEmpty())
          .map(part -> '"' + part.replace("\"", "\"\"") + '"')
          .toList();
      return named.isEmpty() ? "(databases)" : String.join(".", named);
    }

    record ListObjects(String database, String schema) implements Operation {}

    record Describe(String database, String schema, String table) implements Operation {}
  }

  /**
   * Validates an operation against the connection's provider before asking for user approval;
   * returns an error message or {@code null} when valid.
   */
  static String validate(ConnectionProfile profile, Operation op) {
    var provider = profile.provider();
    boolean hasSchemas = provider.supports(Capability.SCHEMAS, ServerVersion.UNKNOWN);
    return switch (op) {
      case Operation.ListObjects(var db, var schema) ->
        validateListObjects(provider.displayName(), hasSchemas, db, schema);
      case Operation.Describe(var db, var schema, var table) ->
        validateDescribe(provider.displayName(), hasSchemas, db, schema, table);
    };
  }

  private static String validateListObjects(
      String providerName, boolean hasSchemas, String db, String schema) {
    boolean hasDb = db != null && !db.isEmpty();
    boolean hasSchema = schema != null && !schema.isEmpty();
    if (!hasDb && hasSchema) {
      return "Provide 'database' when specifying 'schema'.";
    }
    if (hasSchema && !hasSchemas) {
      return providerName + " does not use schemas; omit 'schema'.";
    }
    return null;
  }

  private static String validateDescribe(
      String providerName, boolean hasSchemas, String db, String schema, String table) {
    if (db == null || db.isEmpty()) {
      return "Missing required argument 'database'.";
    }
    if (table == null || table.isEmpty()) {
      return "Missing required argument 'table'.";
    }
    boolean hasSchema = schema != null && !schema.isEmpty();
    if (hasSchemas && !hasSchema) {
      return "Schema is required for " + providerName + ".";
    }
    if (!hasSchemas && hasSchema) {
      return providerName + " does not use schemas; omit 'schema'.";
    }
    return null;
  }

  /**
   * Starts the catalog read on {@link CatalogTree}'s read-only lane for the target database and
   * invokes {@code onDone} on the app's thread with the tool result. Returns the cancellable {@link
   * Lane.Asked}, or {@code null} if the connection is not connected and {@code onDone} was called
   * immediately.
   */
  static Lane.Asked run(
      State s, UUID connectionId, Operation op, Consumer<McpTools.ToolResult> onDone) {
    var live = s.catalog.live(connectionId);
    if (live == null || !(live.phase instanceof Live.Connected connected)) {
      onDone.accept(McpTools.ToolResult.error("The connection is not connected."));
      return null;
    }
    String targetDb = optionalName(op.database());
    var lane = s.catalog.lane(s, connectionId, targetDb);
    if (lane == null) {
      onDone.accept(McpTools.ToolResult.error("The connection is not connected."));
      return null;
    }
    boolean hasSchemas = connected.schemas();
    boolean documents = live.profile.provider().keepsDocuments();
    var call = buildCall(op, hasSchemas, documents);
    String name =
        op instanceof Operation.Describe d ? "agent describe " + d.table() : "agent list_objects";
    return lane.ask(
        s.app,
        name,
        Lane.Priority.VIEW,
        call,
        onDone,
        error -> onDone.accept(McpTools.ToolResult.error(
            formatFailure(s, connectionId, live, targetDb, lane, error))));
  }

  private static Lane.Call<McpTools.ToolResult, ?> buildCall(
      Operation op, boolean hasSchemas, boolean documents) {
    return switch (op) {
      case Operation.ListObjects(var db, var schema) ->
        link -> listObjects(link, hasSchemas, documents, optionalName(db), optionalName(schema));
      case Operation.Describe(var db, var schema, var table) ->
        link -> describe(link, hasSchemas, documents, db, optionalName(schema), table);
    };
  }

  private static McpTools.ToolResult listObjects(
      Servers.Link link, boolean hasSchemas, boolean documents, String database, String schema)
      throws CatalogException {
    if (database == null) {
      return formatDatabases(link.databases());
    }
    var db = new Database(database, false);
    if (hasSchemas && schema == null) {
      return formatSchemas(database, link.schemas(db));
    }
    if (!hasSchemas && schema != null) {
      return McpTools.ToolResult.error("This server does not use schemas; omit 'schema'.");
    }
    Container container = hasSchemas ? new Schema(db, schema, false) : db;
    return formatTables(database, hasSchemas ? schema : null, link.tables(container), documents);
  }

  private static McpTools.ToolResult describe(
      Servers.Link link,
      boolean hasSchemas,
      boolean documents,
      String database,
      String schema,
      String tableName)
      throws CatalogException {
    if (hasSchemas && schema == null) {
      return McpTools.ToolResult.error("Schema is required for this server.");
    }
    if (!hasSchemas && schema != null) {
      return McpTools.ToolResult.error("This server does not use schemas; omit 'schema'.");
    }
    var db = new Database(database, false);
    Container container = hasSchemas ? new Schema(db, schema, false) : db;
    var table = findTable(link.tables(container), tableName);
    if (table == null) {
      throw CatalogException.of(CatalogException.Failure.NOT_FOUND, tableName);
    }
    var columns = link.columns(table);
    var indexes = link.indexes(table);
    if (documents) {
      return formatDocumentDescription(database, table, columns, indexes);
    }
    // A key or index the user may not read fails the call: an empty list would claim there is none.
    var foreignKeys = link.foreignKeys(table);
    return formatDescription(
        database, hasSchemas ? schema : null, table, columns, foreignKeys, indexes);
  }

  private static Table findTable(List<Table> tables, String tableName) {
    for (var table : tables) {
      if (table.name().equals(tableName)) {
        return table;
      }
    }
    return null;
  }

  private static McpTools.ToolResult formatDatabases(List<Database> databases) {
    var root = McpProtocol.newObject();
    root.put(FIELD_LEVEL, "databases");
    var arr = root.putArray("databases");
    for (var db : databases) {
      arr.addObject().put(FIELD_NAME, db.name()).put(FIELD_SYSTEM, db.system());
    }
    return McpTools.ToolResult.ok(root);
  }

  private static McpTools.ToolResult formatSchemas(String database, List<Schema> schemas) {
    var root = McpProtocol.newObject();
    root.put(FIELD_LEVEL, "schemas");
    root.put(FIELD_DATABASE, database);
    var arr = root.putArray("schemas");
    for (var schema : schemas) {
      arr.addObject().put(FIELD_NAME, schema.name()).put(FIELD_SYSTEM, schema.system());
    }
    return McpTools.ToolResult.ok(root);
  }

  private static McpTools.ToolResult formatTables(
      String database, String schema, List<Table> tables, boolean documents) {
    var root = McpProtocol.newObject();
    root.put(FIELD_LEVEL, "objects");
    root.put(FIELD_DATABASE, database);
    if (schema != null) {
      root.put(FIELD_SCHEMA, schema);
    }
    var arr = root.putArray("objects");
    for (var table : tables) {
      arr.addObject()
          .put(FIELD_NAME, table.name())
          .put(FIELD_KIND, kindName(table.kind(), documents));
    }
    return McpTools.ToolResult.ok(root);
  }

  private static McpTools.ToolResult formatDescription(
      String database,
      String schema,
      Table table,
      List<Column> columns,
      List<ForeignKey> foreignKeys,
      List<Index> indexes) {
    var root = McpProtocol.newObject();
    root.put(FIELD_DATABASE, database);
    if (schema != null) {
      root.put(FIELD_SCHEMA, schema);
    }
    root.put(FIELD_TABLE, table.name());
    root.put(FIELD_KIND, kindName(table.kind(), false));
    addColumns(root.putArray(FIELD_COLUMNS), columns);
    addForeignKeys(root.putArray("foreignKeys"), table, foreignKeys);
    addIndexes(root.putArray(FIELD_INDEXES), indexes);
    return McpTools.ToolResult.ok(root);
  }

  private static McpTools.ToolResult formatDocumentDescription(
      String database, Table table, List<Column> fields, List<Index> indexes) {
    var root = McpProtocol.newObject();
    root.put(FIELD_DATABASE, database);
    root.put("collection", table.name());
    root.put(FIELD_KIND, kindName(table.kind(), true));
    root.put("sampled", true);
    addColumns(root.putArray("fields"), fields);
    addIndexes(root.putArray(FIELD_INDEXES), indexes);
    return McpTools.ToolResult.ok(root);
  }

  private static void addColumns(ArrayNode out, List<Column> columns) {
    for (var col : columns) {
      var node = out.addObject()
          .put(FIELD_NAME, col.name())
          .put("type", col.type())
          .put("nullable", col.nullable())
          .put("primaryKey", col.keyPosition() > 0);
      if (col.keyPosition() > 0) {
        node.put("keyPosition", col.keyPosition());
      }
    }
  }

  private static void addForeignKeys(ArrayNode out, Table target, List<ForeignKey> keys) {
    for (var fk : keys) {
      var node = out.addObject();
      node.put(FIELD_NAME, fk.name());
      node.put("direction", foreignKeyDirection(target, fk));
      putTableRef(node, FIELD_TABLE, fk.table());
      addStrings(node.putArray(FIELD_COLUMNS), fk.columns());
      putTableRef(node, "referencedTable", fk.referenced());
      addStrings(node.putArray("referencedColumns"), fk.referencedColumns());
      if (fk.onUpdate() != null) {
        node.put("onUpdate", fk.onUpdate().name().toLowerCase(Locale.ROOT));
      }
      if (fk.onDelete() != null) {
        node.put("onDelete", fk.onDelete().name().toLowerCase(Locale.ROOT));
      }
    }
  }

  private static String foreignKeyDirection(Table target, ForeignKey fk) {
    boolean outgoing = sameTable(target, fk.table());
    boolean incoming = sameTable(target, fk.referenced());
    if (outgoing && incoming) {
      return "self";
    }
    return outgoing ? "outgoing" : "incoming";
  }

  private static boolean sameTable(Table a, Table b) {
    return a.name().equals(b.name())
        && a.container().name().equals(b.container().name())
        && a.container().database().name().equals(b.container().database().name());
  }

  private static void putTableRef(ObjectNode node, String field, Table table) {
    var container = table.container();
    String qualified = container instanceof Schema s
        ? s.name() + "." + table.name()
        : container.database().name() + "." + table.name();
    node.put(field, qualified);
  }

  private static void addIndexes(ArrayNode out, List<Index> indexes) {
    for (var idx : indexes) {
      var node = out.addObject();
      node.put(FIELD_NAME, idx.name());
      addStrings(node.putArray(FIELD_COLUMNS), idx.columns());
      node.put("unique", idx.unique());
      node.put("primary", idx.primary());
      node.put("partial", idx.partial());
      if (!idx.detail().isEmpty()) {
        node.put("detail", idx.detail());
      }
    }
  }

  private static void addStrings(ArrayNode out, List<String> values) {
    for (var value : values) {
      out.add(value);
    }
  }

  private static String kindName(Table.Kind kind, boolean documents) {
    if (documents && kind == Table.Kind.TABLE) {
      return "collection";
    }
    return switch (kind) {
      case TABLE, VIEW -> kind.name().toLowerCase(Locale.ROOT);
      case MATERIALIZED -> "materialized_view";
      case FOREIGN -> "foreign_table";
    };
  }

  private static String formatFailure(
      State s, UUID connectionId, Live live, String database, Lane lane, Exception error) {
    if (error instanceof ConnectionException ce) {
      s.catalog.closeFailedFurtherLane(connectionId, database, lane);
      return Words.title(ce.failure());
    }
    if (error instanceof CatalogException ce) {
      return catalogMessage(live, ce);
    }
    return "Catalog read failed.";
  }

  private static String catalogMessage(Live live, CatalogException ce) {
    String detail = safeDetail(live, ce.detail());
    return switch (ce.failure()) {
      case CONNECTION_LOST, ABORTED -> "The connection was lost.";
      case CANCELLED -> "The catalog read was cancelled.";
      case NOT_FOUND -> detail.isEmpty() ? "Object not found." : "Not found: " + detail;
      case ACCESS_DENIED -> detail.isEmpty() ? "Access denied." : "Access denied: " + detail;
      case WRONG_DATABASE -> "Wrong database.";
      case OTHER -> detail.isEmpty() ? "Catalog read failed." : detail;
    };
  }

  static String safeDetail(Live live, String raw) {
    if (raw == null || raw.isBlank()) {
      return "";
    }
    String masked = CatalogTree.words(live, raw);
    if (ConnectionException.WITHHELD.equals(masked)) {
      return "";
    }
    var p = live.profile;
    if ((!p.host().isBlank() && masked.contains(p.host()))
        || (!p.user().isBlank() && masked.contains(p.user()))) {
      return "";
    }
    return masked;
  }

  static String optionalName(String value) {
    return value == null || value.isEmpty() ? null : value; // " " is a name on PostgreSQL
  }
}
