package dev.hoori.db.core.mcp;

import java.util.OptionalInt;
import tools.jackson.databind.node.ObjectNode;

/** Each advertised input also reads its value, using the same requirement and bounds. */
final class McpArguments {
  private McpArguments() {}

  private static final String DATABASE = "database";
  private static final String SCHEMA = "schema";
  private static final String STATEMENT = "statement";
  private static final String TYPE = "type";
  private static final String DESCRIPTION = "description";

  static final Text CLIENT = new Text(
      "client", false, "Optional client name shown to the user in HooriDB (marked as unverified).");
  static final Text SESSION =
      new Text("session", true, "The session handle returned by open_session.");
  static final Text CONNECTION =
      new Text("connection", true, "The connection id returned by list_connections.");
  static final Text LIST_OBJECTS_DATABASE =
      new Text(DATABASE, false, "Optional database name to inspect.");
  static final Text LIST_OBJECTS_SCHEMA = new Text(
      SCHEMA,
      false,
      "Optional schema name (for providers with schemas, e.g. PostgreSQL; omit on MariaDB, MySQL, and MongoDB).");
  static final Text DESCRIBE_DATABASE =
      new Text(DATABASE, true, "The database containing the table, view, or collection.");
  static final Text DESCRIBE_SCHEMA = new Text(
      SCHEMA,
      false,
      "The schema containing the table or view (required on PostgreSQL; omit on MariaDB, MySQL, and MongoDB).");
  static final Text TABLE =
      new Text("table", true, "The table, view, or MongoDB collection name to describe.");
  static final Text QUERY_DATABASE = new Text(
      DATABASE,
      false,
      "Optional database name to run the query against. Defaults to the connection's database.");
  static final Text QUERY_STATEMENT = new Text(
      STATEMENT,
      true,
      "A single plain-read SQL statement or read-only MongoDB shell statement to run.");
  static final Count MAX_ROWS = new Count(
      "max_rows",
      AgentQuery.MAX_ROWS_LIMIT,
      OptionalInt.of(AgentQuery.DEFAULT_MAX_ROWS),
      "Optional maximum number of rows to return (default " + AgentQuery.DEFAULT_MAX_ROWS
          + ", maximum " + AgentQuery.MAX_ROWS_LIMIT + ").");
  static final Text EXECUTE_DATABASE = new Text(
      DATABASE,
      false,
      "Optional database name. On SQL, pins the open transaction on its first statement; subsequent execute calls in the same transaction must omit it or match the pinned database.");
  static final Text EXECUTE_STATEMENT =
      new Text(STATEMENT, true, "A single SQL statement or MongoDB shell statement to run.");
  static final Count REQUEST = new Count(
      "request",
      Integer.MAX_VALUE,
      OptionalInt.empty(),
      "The positive request number from a 'pending (request n)' result.");

  sealed interface Input {
    String key();

    boolean required();

    void describe(ObjectNode property);

    default IllegalArgumentException missing() {
      return new IllegalArgumentException("Missing required argument '" + key() + "'");
    }

    default IllegalArgumentException invalid(String reason) {
      return new IllegalArgumentException("Argument '" + key() + "' must be " + reason);
    }
  }

  record Text(String key, boolean required, String description) implements Input {
    @Override
    public void describe(ObjectNode property) {
      property.put(TYPE, "string").put(DESCRIPTION, description);
    }

    String read(ObjectNode args) {
      var node = args.get(key);
      if (node == null || node.isNull()) {
        if (required) {
          throw missing();
        }
        return null;
      }
      if (!node.isString()) {
        throw invalid("a string");
      }
      var value = node.stringValue();
      if (required && value.isEmpty()) {
        throw missing();
      }
      return value;
    }
  }

  record Count(String key, int maximum, OptionalInt fallback, String description) implements Input {
    @Override
    public boolean required() {
      return fallback.isEmpty();
    }

    @Override
    public void describe(ObjectNode property) {
      property
          .put(TYPE, "integer")
          .put("minimum", 1)
          .put("maximum", maximum)
          .put(DESCRIPTION, description);
    }

    int read(ObjectNode args) {
      var node = args.get(key);
      if (node == null || node.isNull()) {
        return fallback.orElseThrow(this::missing);
      }
      // JSON Schema counts 7.0 as 7, but never rounds 7.5 or an overflowing number.
      if (!node.isNumber()
          || node.decimalValue().stripTrailingZeros().scale() > 0
          || !node.canConvertToInt()) {
        throw invalid("an integer between 1 and " + maximum);
      }
      int value = node.intValue();
      if (value < 1 || value > maximum) {
        throw invalid("between 1 and " + maximum);
      }
      return value;
    }
  }
}
