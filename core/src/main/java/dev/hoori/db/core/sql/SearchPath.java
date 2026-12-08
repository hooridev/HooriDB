package dev.hoori.db.core.sql;

import dev.hoori.db.core.catalog.Schema;
import dev.hoori.db.core.catalog.Table;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.function.UnaryOperator;

/** How a statement names the tables of a database, by the schemas of the search path. */
public final class SearchPath {

  /**
   * A table as a statement names it.
   *
   * @param qualified whether its schema goes before its name, as the search path does not find
   *     the table by its name alone: its schema is off the path, or an earlier schema on it has a
   *     table of that name
   */
  public record Named(Table table, boolean qualified) {}

  private SearchPath() {}

  /**
   * The tables as a statement names them, in the order of their schemas on the search path,
   * those off it last: first those it finds by their name alone, then the others, qualified. A
   * table without a schema needs none.
   *
   * @param path the schemas of the search path, in its order
   * @param key a name as the server compares it, by which a table that the path finds first
   *     shadows a later one of the same name
   */
  public static List<Named> tables(
      List<String> path, List<Table> tables, UnaryOperator<String> key) {
    var sorted = new ArrayList<>(tables);
    sorted.sort(Comparator.comparingInt(table -> place(path, table)));
    var named = new ArrayList<Named>();
    var qualified = new ArrayList<Named>();
    var found = new HashSet<String>();
    for (var table : sorted) {
      if (!(table.container() instanceof Schema(var _, var schema, var _))
          || path.contains(schema) && found.add(key.apply(table.name()))) {
        named.add(new Named(table, false));
      } else {
        qualified.add(new Named(table, true));
      }
    }
    named.addAll(qualified);
    return named;
  }

  // Where the table's schema stands on the search path: first without one, last off it.
  private static int place(List<String> path, Table table) {
    if (!(table.container() instanceof Schema(var _, var schema, var _))) {
      return 0;
    }
    return path.contains(schema) ? path.indexOf(schema) : path.size();
  }
}
