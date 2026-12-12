package dev.hoori.db.core.find;

import dev.hoori.db.core.catalog.Column;
import dev.hoori.db.core.catalog.Container;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.data.Field;
import dev.hoori.db.core.data.Kind;
import dev.hoori.db.core.data.Rows;
import dev.hoori.db.core.dialect.FindDialect.Holds;
import dev.hoori.db.core.log.Journal;
import dev.hoori.db.core.log.Outcome;
import dev.hoori.db.core.log.Purpose;
import dev.hoori.db.core.query.Query;
import dev.hoori.db.core.query.QueryException;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Searches a server of SQL, on a connection the caller does not use for anything else meanwhile:
 * the names and definitions of the objects of a database or schema, and the values of its tables'
 * columns, a table at a time, by the queries of the dialect's {@link
 * dev.hoori.db.core.dialect.FindDialect} and the conditions of a table's filters, {@link Rows}'s,
 * so that a column's hits open as its table filtered alike. Every query goes through {@link
 * Journal} as a {@link Purpose#SEARCH}.
 *
 * <p>A database, where the provider has schemas, stands for every schema of it that is not the
 * server's own, and is read on a connection to it, as the catalog's queries are. Each call blocks,
 * without a time limit; an interrupt of the calling thread cancels it, as {@link Query} says.
 */
public final class Finder {

  private Finder() {}

  /**
   * The tables, views and columns of the container whose names match, the views whose queries,
   * and the routines and triggers whose names or definitions match: by kind, then as the server
   * orders them. A view found in its query is found a second time where its name matches too; a
   * routine or trigger once, by its name where that matches.
   */
  public static List<Found> objects(
      Connection connection, Provider provider, Container scope, Search search)
      throws QueryException {
    return new SearchCatalog(connection, provider, scope).objects(search);
  }

  /**
   * The tables and views of the container with the server's estimates of their size and their
   * columns, in the order the server gives them, for a search of their data; without the
   * partitions whose tables they are part of are listed too, which read their rows.
   */
  public static List<Candidate> candidates(
      Connection connection, Provider provider, Container scope) throws QueryException {
    return new SearchCatalog(connection, provider, scope).candidates();
  }

  // A condition on a column, with its values written in as the server reads them.
  private record Condition(Column column, String sql) implements Hits.Searched {
    @Override
    public String name() {
      return column.name();
    }
  }

  /**
   * The columns of the table that a search for the value reads, as {@link #search} does: those of
   * text, those of numbers where the text is a number they can hold, and the others as their text
   * where {@code others} says so; a column of numbers is not searched as text for a number.
   */
  public static List<Column> searched(
      Provider provider, Candidate table, Search search, boolean others) {
    return conditions(provider, table.columns(), search, others).stream()
        .map(Condition::column)
        .toList();
  }

  private static List<Condition> conditions(
      Provider provider, List<Column> columns, Search search, boolean others) {
    var find = provider.dialect().find();
    var number = search.number();
    var conditions = new ArrayList<Condition>();
    for (var column : columns) {
      var name = provider.quote(column.name());
      var holds = find.holds(column.type());
      boolean numbers = holds == Holds.NUMBER || holds == Holds.DOUBLE || holds == Holds.FLOAT;
      if (numbers && number.isPresent()) {
        number(provider, column, name, holds, number.get()).ifPresent(conditions::add);
      } else if (holds == Holds.TEXT || others) {
        conditions.add(
            new Condition(column, text(provider, column, find.asText(name, holds), search)));
      }
    }
    return conditions;
  }

  // A double as one, as a server may read a long decimal as none, as MySQL does 1E300's, and a
  // float as one, which a server may read through a double that rounds to the next float, as
  // MariaDB and MySQL do 7.038531E-26; none where no value of the column can be the number.
  private static Optional<Condition> number(
      Provider provider, Column column, String name, Holds holds, BigDecimal number) {
    if (!canHold(holds, number)) {
      return Optional.empty();
    }
    Object value = switch (holds) {
      case DOUBLE -> number.doubleValue();
      case FLOAT -> number.floatValue();
      default -> number;
    };
    var literal = Rows.literal(provider, value);
    return Optional.of(
        new Condition(column, provider.dialect().find().equalNumber(name, column.type(), literal)));
  }

  // The conditions of a table's filters, on the column's text as the dialect gives it.
  private static String text(Provider provider, Column column, String text, Search search) {
    var field = new Field(column.name(), "text", Kind.TEXT);
    boolean sensitive = search.caseSensitive();
    return switch (search.match()) {
      case CONTAINS -> Rows.contains(provider, text, field, search.text(), sensitive);
      case EQUALS -> Rows.equalsText(provider, text, field, search.text(), sensitive);
      case PATTERN -> Rows.matches(provider, text, field, search.text(), sensitive);
    };
  }

  // Whether a value of the column can be the number: an exact one within the digits it can have,
  // a binary one only where it is the number, so that no other is compared, nor one that the
  // server cannot convert, which would fail the search of the whole table.
  private static boolean canHold(Holds holds, BigDecimal number) {
    return switch (holds) {
      case NUMBER -> Search.isExact(number);
      case DOUBLE -> Search.isDouble(number);
      case FLOAT -> Search.isFloat(number);
      case TEXT, OTHER -> true;
    };
  }

  /**
   * Searches the table's columns for the value, as {@link #searched} names them, in one query
   * that reads at most one row more than {@link Search#LIMIT}: how many of its rows matched, and in
   * each column. A table without such a column is not read.
   */
  public static Hits search(
      Connection connection, Provider provider, Candidate candidate, Search search, boolean others)
      throws QueryException {
    var table = candidate.table();
    var conditions = conditions(provider, candidate.columns(), search, others);
    if (conditions.isEmpty()) {
      return Hits.none(table);
    }
    SearchCatalog.requireConnectedTo(connection, provider, table.container().database());
    var each = conditions.stream().map(Condition::sql).toList();
    var sql = "SELECT " + String.join(", ", each) + " FROM " + Rows.qualified(provider, table)
        + " WHERE " + String.join(" OR ", each) + " LIMIT " + (Search.LIMIT + 1);
    var counts = new int[conditions.size()];
    var read = Journal.sql(
        provider,
        Purpose.SEARCH,
        sql,
        rows -> Outcome.rows(rows),
        () -> Query.run(connection, provider, sql, statement -> {
          try (var rows = statement.executeQuery()) {
            return count(rows, counts);
          }
        }));
    return Hits.of(table, conditions, counts, read);
  }

  // The rows read, up to one more than the limit, with how many of those within it matched in
  // each column.
  private static int count(ResultSet rows, int[] counts) throws SQLException {
    int matched = 0;
    while (matched <= Search.LIMIT && rows.next()) {
      matched++;
      if (matched <= Search.LIMIT) {
        for (int i = 0; i < counts.length; i++) {
          if (rows.getBoolean(i + 1)) {
            counts[i]++;
          }
        }
      }
    }
    return matched;
  }

  /**
   * The condition that a table's WHERE takes for its rows whose value in the column matches, as
   * {@link #search} counts them, with the value written in as the server reads it whatever its
   * escapes; empty where the search would not read the column, as one whose values cannot be the
   * number searched for.
   */
  public static Optional<String> where(
      Provider provider, Candidate candidate, String column, Search search, boolean others) {
    var columns =
        candidate.columns().stream().filter(c -> c.name().equals(column)).toList();
    return conditions(provider, columns, search, others).stream().findFirst().map(Condition::sql);
  }
}
