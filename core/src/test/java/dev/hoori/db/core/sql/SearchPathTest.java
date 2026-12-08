package dev.hoori.db.core.sql;

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.hoori.db.core.catalog.Database;
import dev.hoori.db.core.catalog.Schema;
import dev.hoori.db.core.catalog.Table;
import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.Test;

/** Naming tables by the search path: which need their schema, and in what order they come. */
class SearchPathTest {

  private static final Database DATABASE = new Database("shop", false);
  // PostgreSQL's default path, "$user", public, for the user hoori.
  private static final List<String> PATH = List.of("hoori", "public");

  @Test
  void theUsersSchemaComesBeforePublicAndShadowsItsName() {
    var inPublic = table("public", "orders");
    var inUsers = table("hoori", "orders");
    assertEquals(
        List.of(new SearchPath.Named(inUsers, false), new SearchPath.Named(inPublic, true)),
        SearchPath.tables(PATH, List.of(inPublic, inUsers), String::valueOf));
  }

  @Test
  void aTableOffThePathIsQualifiedAfterThoseItFinds() {
    var off = table("sales", "items");
    var on = table("public", "orders");
    assertEquals(
        List.of(new SearchPath.Named(on, false), new SearchPath.Named(off, true)),
        SearchPath.tables(PATH, List.of(off, on), String::valueOf));
  }

  @Test
  void namesShadowAsTheServerComparesThem() {
    var upper = table("hoori", "Orders");
    var lower = table("public", "orders");
    assertEquals(
        List.of(new SearchPath.Named(upper, false), new SearchPath.Named(lower, true)),
        SearchPath.tables(PATH, List.of(lower, upper), name -> name.toLowerCase(Locale.ROOT)));
    assertEquals(
        List.of(new SearchPath.Named(upper, false), new SearchPath.Named(lower, false)),
        SearchPath.tables(PATH, List.of(lower, upper), String::valueOf));
  }

  @Test
  void aTableWithoutSchemaNeedsNone() {
    var table = new Table(DATABASE, "orders", Table.Kind.TABLE);
    assertEquals(
        List.of(new SearchPath.Named(table, false)),
        SearchPath.tables(List.of("public"), List.of(table), String::valueOf));
  }

  private static Table table(String schema, String name) {
    return new Table(new Schema(DATABASE, schema, false), name, Table.Kind.TABLE);
  }
}
