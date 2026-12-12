package dev.hoori.db.core.types;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.hoori.db.core.TestServer;
import dev.hoori.db.core.catalog.Container;
import dev.hoori.db.core.catalog.Database;
import dev.hoori.db.core.catalog.Schema;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.connect.Connector;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.query.QueryException;
import dev.hoori.db.core.types.ValueType.ArrayOf;
import dev.hoori.db.core.types.ValueType.Basic;
import dev.hoori.db.core.types.ValueType.OneOf;
import dev.hoori.db.core.types.ValueType.Unknown;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * The types of real servers' columns, with their comments and enumerations, in a container of the
 * test's own: on PostgreSQL a schema of the database, on MariaDB and MySQL a database made by root
 * and dropped afterwards.
 */
class TypesServerTest {

  private static final Duration TIMEOUT = Duration.ofSeconds(10);

  private static String suffix() {
    return UUID.randomUUID().toString().substring(0, 8);
  }

  private static void execute(Connection connection, String... statements) throws SQLException {
    try (var statement = connection.createStatement()) {
      for (var sql : statements) {
        statement.execute(sql);
      }
    }
  }

  private static TableType.Field field(TableType table, String name) {
    return table.columns().stream()
        .filter(f -> f.column().name().equals(name))
        .findFirst()
        .orElseThrow(() -> new AssertionError(name + " not in " + table));
  }

  @Test
  void postgreSqlReadsEnumerationsDomainsArraysAndComments() throws Exception {
    var server = TestServer.of(Provider.POSTGRESQL);
    var provider = Provider.POSTGRESQL;
    var schema = new Schema(new Database(TestServer.DATABASE, false), "types " + suffix(), false);
    var q = provider.quote(schema.name());
    try (var connection = Connector.open(
            server.profile(), TestServer.password(), server.driver(), TIMEOUT)
        .connection()) {
      execute(
          connection,
          "CREATE SCHEMA " + q,
          "CREATE TYPE " + q + ".mood AS ENUM ('sad', 'it''s ok', 'happy')",
          "CREATE DOMAIN " + q + ".email AS text NOT NULL",
          "CREATE DOMAIN " + q + ".work_email AS " + q + ".email",
          "CREATE TABLE " + q + ".people (id bigint PRIMARY KEY, name text,"
              + " mood " + q + ".mood, moods " + q + ".mood[] NOT NULL,"
              + " contact " + q + ".work_email, made timestamptz NOT NULL,"
              + " price numeric(10,2), tags varchar(20)[], data jsonb, place point,"
              + " \"first name\" text)",
          "COMMENT ON TABLE " + q + ".people IS 'People who order.'",
          "COMMENT ON COLUMN " + q + ".people.id IS 'The key.'",
          "CREATE VIEW " + q + ".people_moods AS SELECT id, mood FROM " + q + ".people",
          "CREATE TABLE " + q + ".nothing ()");
      try {
        var tables = Types.read(connection, provider, schema, Optional.empty());
        assertEquals(
            List.of("nothing", "people", "people_moods"),
            tables.stream().map(t -> t.table().name()).toList());
        assertEquals(List.of(), tables.get(0).columns());
        var people = tables.get(1);
        var mood = new OneOf("mood", List.of("sad", "it's ok", "happy"));
        people(people, mood);
        var view = tables.get(2);
        assertEquals(Table.Kind.VIEW, view.table().kind());
        assertEquals(mood, field(view, "mood").type());
        assertTrue(field(view, "id").column().nullable());

        var one = Types.read(connection, provider, schema, Optional.of("people"));
        assertEquals(List.of(people), one);
        var missing = assertThrows(
            QueryException.class,
            () -> Types.read(connection, provider, schema, Optional.of("missing")));
        assertEquals(QueryException.Failure.NOT_FOUND, missing.failure());

        written(tables);
      } finally {
        execute(connection, "DROP SCHEMA " + q + " CASCADE");
      }
    }
  }

  @Test
  void postgreSqlDeclaresAPartitionedTableOnceWithoutItsPartitions() throws Exception {
    var server = TestServer.of(Provider.POSTGRESQL);
    var provider = Provider.POSTGRESQL;
    var schema =
        new Schema(new Database(TestServer.DATABASE, false), "partitions " + suffix(), false);
    var q = provider.quote(schema.name());
    try (var connection = Connector.open(
            server.profile(), TestServer.password(), server.driver(), TIMEOUT)
        .connection()) {
      execute(
          connection,
          "CREATE SCHEMA " + q,
          "CREATE TABLE " + q + ".measures (taken date NOT NULL,"
              + " span interval day to second) PARTITION BY RANGE (taken)",
          "CREATE TABLE " + q + ".measures_2025 PARTITION OF " + q + ".measures"
              + " FOR VALUES FROM ('2025-01-01') TO ('2026-01-01')",
          "CREATE TABLE " + q + ".measures_2026 PARTITION OF " + q + ".measures"
              + " FOR VALUES FROM ('2026-01-01') TO ('2027-01-01')");
      try {
        var tables = Types.read(connection, provider, schema, Optional.empty());
        assertEquals(
            List.of("measures"), tables.stream().map(t -> t.table().name()).toList());
        assertEquals(Basic.TEXT, field(tables.getFirst(), "span").type());
      } finally {
        execute(connection, "DROP SCHEMA " + q + " CASCADE");
      }
    }
  }

  // The PostgreSQL table's fields, of each kind of type, with their comments.
  private static void people(TableType people, OneOf mood) {
    assertEquals("People who order.", people.comment());
    var id = field(people, "id");
    assertEquals("The key.", id.comment());
    assertEquals(Basic.BIG_INTEGER, id.type());
    assertEquals(1, id.column().keyPosition());
    assertEquals("bigint", id.column().type());
    assertEquals(mood, field(people, "mood").type());
    assertEquals(new ArrayOf(mood), field(people, "moods").type());
    assertEquals(false, field(people, "moods").column().nullable());
    // A domain over a domain that says NOT NULL is text, and not NULL in a table.
    assertEquals(Basic.TEXT, field(people, "contact").type());
    assertEquals(false, field(people, "contact").column().nullable());
    assertEquals(Basic.TIMESTAMP, field(people, "made").type());
    assertEquals(Basic.DECIMAL, field(people, "price").type());
    assertEquals(new ArrayOf(Basic.TEXT), field(people, "tags").type());
    assertEquals(Basic.JSON, field(people, "data").type());
    assertEquals(new Unknown("point"), field(people, "place").type());
  }

  // The PostgreSQL tables as TypeScript declares them.
  private static void written(List<TableType> tables) {
    var written = new TypeScript(TypeScript.Options.DEFAULT).declare(tables);
    assertTrue(
        written.startsWith("export type Mood = \"sad\" | \"it's ok\" | \"happy\";\n"), written);
    assertTrue(written.contains("  moods: Mood[];\n"), written);
    assertTrue(written.contains("  \"first name\": string | null;\n"), written);
    assertTrue(written.contains("/** People who order. */\nexport interface People {"), written);
  }

  @ParameterizedTest
  @EnumSource(
      value = Provider.class,
      names = {"MARIADB", "MYSQL"})
  void mysqlFamilyReadsEnumsAndComments(Provider provider) throws Exception {
    var server = TestServer.of(provider);
    var name = "types " + suffix();
    Container database = new Database(name, false);
    var q = provider.quote(name);
    var root = server.profile().withUser("root");
    try (var connection = Connector.open(
            root, ("root-" + TestServer.PASSWORD).toCharArray(), server.driver(), TIMEOUT)
        .connection()) {
      execute(
          connection,
          "CREATE DATABASE " + q,
          "CREATE TABLE " + q + ".people (id bigint unsigned PRIMARY KEY COMMENT 'The key.',"
              + " size enum('s','it''s','a,b','back\\\\slash') NOT NULL, flag boolean,"
              + " price decimal(10,2), made datetime(3), data json, raw varbinary(16),"
              + " place point, label varchar(40) NOT NULL) COMMENT 'People who order.'",
          "CREATE VIEW " + q + ".people_sizes AS SELECT id, size FROM " + q + ".people");
      try {
        var tables = Types.read(connection, provider, database, Optional.empty());
        assertEquals(
            List.of("people", "people_sizes"),
            tables.stream().map(t -> t.table().name()).toList());
        var people = tables.get(0);
        assertEquals("People who order.", people.comment());
        var id = field(people, "id");
        assertEquals("The key.", id.comment());
        assertEquals(Basic.BIG_INTEGER, id.type());
        assertEquals(1, id.column().keyPosition());
        var size = new OneOf("", List.of("s", "it's", "a,b", "back\\slash"));
        assertEquals(size, field(people, "size").type());
        assertEquals(false, field(people, "size").column().nullable());
        assertEquals(Basic.BOOLEAN, field(people, "flag").type());
        assertEquals(Basic.DECIMAL, field(people, "price").type());
        assertEquals(Basic.TIMESTAMP, field(people, "made").type());
        // MariaDB's json is a longtext, which its driver gives as text.
        assertEquals(
            provider == Provider.MARIADB ? Basic.TEXT : Basic.JSON,
            field(people, "data").type());
        assertEquals(Basic.BINARY, field(people, "raw").type());
        assertTrue(field(people, "place").type() instanceof Unknown);
        var view = tables.get(1);
        assertEquals(Table.Kind.VIEW, view.table().kind());
        // MySQL calls a view's comment VIEW, which is not the user's.
        assertEquals("", view.comment());
        assertEquals(size, field(view, "size").type());

        assertEquals(
            List.of(view), Types.read(connection, provider, database, Optional.of("people_sizes")));
        var written = new TypeScript(TypeScript.Options.DEFAULT).declare(tables);
        assertTrue(
            written.contains("  size: \"s\" | \"it's\" | \"a,b\" | \"back\\\\slash\";\n"), written);
      } finally {
        execute(connection, "DROP DATABASE " + q);
      }
    }
  }

  @Test
  void aContainerOfTheWrongKindOrAServerOfDocumentsIsRefused() {
    var schema = new Schema(new Database("shop", false), "public", false);
    var database = new Database("shop", false);
    assertThrows(
        IllegalArgumentException.class,
        () -> Types.read(null, Provider.MYSQL, schema, Optional.empty()));
    assertThrows(
        IllegalArgumentException.class,
        () -> Types.read(null, Provider.POSTGRESQL, database, Optional.empty()));
    assertThrows(
        IllegalArgumentException.class,
        () -> Types.read(null, Provider.MONGODB, database, Optional.empty()));
  }
}
