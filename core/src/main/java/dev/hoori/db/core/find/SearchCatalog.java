package dev.hoori.db.core.find;

import dev.hoori.db.core.catalog.Column;
import dev.hoori.db.core.catalog.Container;
import dev.hoori.db.core.catalog.Database;
import dev.hoori.db.core.catalog.Schema;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.connection.Capability;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.connection.ServerVersion;
import dev.hoori.db.core.dialect.FindDialect;
import dev.hoori.db.core.dialect.FindDialect.Scope;
import dev.hoori.db.core.log.Journal;
import dev.hoori.db.core.log.Outcome;
import dev.hoori.db.core.log.Purpose;
import dev.hoori.db.core.query.Query;
import dev.hoori.db.core.query.QueryException;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.function.Consumer;

/** Reads names, definitions and estimates in one database or schema. */
final class SearchCatalog {
  private record Key(Container container, String name) {}

  // A partition is listed by name but its rows are already searched with its parent.
  private record Listed(Table table, OptionalLong rows, OptionalLong bytes, boolean part) {}

  private final Connection connection;
  private final Provider provider;
  private final Container container;
  private final FindDialect dialect;
  private final Scope scope;
  private final Map<Key, Listed> listed = new LinkedHashMap<>();

  SearchCatalog(Connection connection, Provider provider, Container container) {
    this.connection = connection;
    this.provider = provider;
    this.container = container;
    dialect = provider.dialect().find();
    scope = container instanceof Database
            && provider.supports(Capability.SCHEMAS, ServerVersion.UNKNOWN)
        ? Scope.USER_SCHEMAS
        : Scope.CONTAINER;
  }

  List<Found> objects(Search search) throws QueryException {
    var matching = search.compiled();
    var found = new ArrayList<Found>();
    readTables();
    for (var each : listed.values()) {
      var table = each.table();
      name(
          found,
          matching,
          table.kind().isView() ? Found.Kind.VIEW : Found.Kind.TABLE,
          table,
          table.name());
    }
    columns(column -> name(found, matching, Found.Kind.COLUMN, column.table(), column.name()));
    query(dialect.views(scope), rows -> {
      var view = table(rows, Table.Kind.VIEW);
      var definition = rows.getString(3);
      matching
          .in(definition)
          .ifPresent(at -> found.add(new Found(
              Found.Kind.VIEW,
              view.container(),
              view,
              view.name(),
              true,
              definition,
              at.start(),
              at.end())));
    });
    query(dialect.routines(scope), rows -> {
      var kind = "p".equals(rows.getString(3)) ? Found.Kind.PROCEDURE : Found.Kind.FUNCTION;
      definition(found, matching, kind, owner(rows), null, rows.getString(2), rows.getString(4));
    });
    query(dialect.triggers(scope), rows -> {
      var table = table(rows, Table.Kind.TABLE);
      definition(
          found,
          matching,
          Found.Kind.TRIGGER,
          table.container(),
          table,
          rows.getString(3),
          rows.getString(4));
    });
    return List.copyOf(found);
  }

  private static void name(
      List<Found> found, Search.Compiled search, Found.Kind kind, Table table, String name) {
    search
        .in(name)
        .ifPresent(at -> found.add(
            new Found(kind, table.container(), table, name, false, null, at.start(), at.end())));
  }

  // A routine or trigger: by its name where that matches, else by its definition.
  private static void definition(
      List<Found> found,
      Search.Compiled search,
      Found.Kind kind,
      Container container,
      Table table,
      String name,
      String definition) {
    var byName = search.in(name);
    if (byName.isPresent()) {
      var at = byName.get();
      found.add(new Found(kind, container, table, name, false, definition, at.start(), at.end()));
      return;
    }
    search
        .in(definition)
        .ifPresent(at -> found.add(
            new Found(kind, container, table, name, true, definition, at.start(), at.end())));
  }

  List<Candidate> candidates() throws QueryException {
    readTables();
    var byTable = new HashMap<Table, List<Column>>();
    columns(column ->
        byTable.computeIfAbsent(column.table(), _ -> new ArrayList<>()).add(column));
    var candidates = new ArrayList<Candidate>();
    for (var each : listed.values()) {
      if (!each.part()) {
        candidates.add(new Candidate(
            each.table(),
            each.rows(),
            each.bytes(),
            byTable.getOrDefault(each.table(), List.of())));
      }
    }
    return List.copyOf(candidates);
  }

  private void readTables() throws QueryException {
    query(dialect.tables(scope), rows -> {
      var key = key(rows);
      var table = new Table(key.container(), key.name(), kind(rows.getString(3)));
      listed.put(key, new Listed(table, optional(rows, 4), optional(rows, 5), rows.getBoolean(6)));
    });
  }

  // Ignore a column added to an object created since the table list was read.
  private void columns(Consumer<Column> read) throws QueryException {
    query(dialect.columns(scope), rows -> {
      var each = listed.get(key(rows));
      if (each != null) {
        read.accept(new Column(each.table(), rows.getString(3), rows.getString(4), true, 0));
      }
    });
  }

  // A view or trigger created meanwhile still has a definition to search.
  private Table table(ResultSet rows, Table.Kind fallback) throws SQLException {
    var key = key(rows);
    var each = listed.get(key);
    return each == null ? new Table(key.container(), key.name(), fallback) : each.table();
  }

  private Key key(ResultSet rows) throws SQLException {
    return new Key(owner(rows), rows.getString(2));
  }

  private Container owner(ResultSet rows) throws SQLException {
    return scope == Scope.USER_SCHEMAS
        ? new Schema(container.database(), rows.getString(1), false)
        : container;
  }

  private static OptionalLong optional(ResultSet rows, int column) throws SQLException {
    long value = rows.getLong(column);
    return rows.wasNull() || value < 0 ? OptionalLong.empty() : OptionalLong.of(value);
  }

  private static Table.Kind kind(String kind) {
    return switch (kind) {
      case "v", "m" -> Table.Kind.VIEW;
      case "f" -> Table.Kind.FOREIGN;
      default -> Table.Kind.TABLE;
    };
  }

  private interface Row {
    void read(ResultSet rows) throws SQLException;
  }

  private void query(String sql, Row row) throws QueryException {
    requireConnectedTo(connection, provider, container.database());
    Journal.sql(
        provider,
        Purpose.SEARCH,
        sql,
        rows -> Outcome.rows(rows),
        () -> Query.run(connection, provider, sql, statement -> {
          if (scope == Scope.CONTAINER) {
            statement.setString(1, container.name());
          }
          try (var rows = statement.executeQuery()) {
            long read = 0;
            while (rows.next()) {
              row.read(rows);
              read++;
            }
            return read;
          }
        }));
  }

  // A connection to one database would read its own database's objects in place of the ones
  // asked about.
  static void requireConnectedTo(Connection connection, Provider provider, Database database)
      throws QueryException {
    if (!provider.supports(Capability.CONNECTION_PER_DATABASE, ServerVersion.UNKNOWN)) {
      return;
    }
    String current;
    try {
      current = provider.dialect().connecting().catalog(connection);
    } catch (SQLException e) {
      throw Query.failure(connection, provider, e);
    }
    if (!database.name().equals(current)) {
      throw QueryException.of(
          QueryException.Failure.OTHER,
          "asked about " + database.name() + ", connected to " + current);
    }
  }
}
