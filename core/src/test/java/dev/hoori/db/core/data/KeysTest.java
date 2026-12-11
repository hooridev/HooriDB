package dev.hoori.db.core.data;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.hoori.db.core.catalog.Column;
import dev.hoori.db.core.catalog.Database;
import dev.hoori.db.core.catalog.Index;
import dev.hoori.db.core.catalog.Schema;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.connection.Provider;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** Which columns name a table's rows, without a server. */
class KeysTest {

  private static final Table TABLE = new Table(
      new Schema(new Database("hoori", false), "public", false), "item", Table.Kind.TABLE);
  private static final List<Column> COLUMNS = List.of(
      new Column(TABLE, "a", "integer", false, 0),
      new Column(TABLE, "b", "text", false, 0),
      new Column(TABLE, "c", "text", true, 0));

  private static Index unique(String name, boolean partial, String... columns) {
    return new Index(name, TABLE, List.of(columns), true, false, "", partial);
  }

  @Test
  void aPrimaryKeyComesFirstThenUniqueKeysOfNotNullColumnsByName() {
    var keyed = List.of(COLUMNS.get(0), COLUMNS.get(1), new Column(TABLE, "c", "text", false, 1));
    var indexes = List.of(
        unique("z_ab", false, "b", "a"),
        unique("a_c", false, "c"),
        new Index("plain", TABLE, List.of("a"), false, false));
    assertEquals(
        Map.of(Keys.PRIMARY_KEY, List.of("c"), "a_c", List.of("c"), "z_ab", List.of("b", "a")),
        Keys.of(keyed, indexes));
    assertEquals(
        List.of(Keys.PRIMARY_KEY, "a_c", "z_ab"),
        List.copyOf(Keys.of(keyed, indexes).keySet()));
    assertEquals(Optional.of(keyed), Keys.naming(keyed, indexes));
  }

  // Not a key of a nullable column, nor one that holds for some rows alone.
  @Test
  void aUniqueKeyOfNotNullColumnsNamesTheRowsInItsOrder() {
    var indexes = List.of(
        unique("a_nullable", false, "a", "c"),
        unique("b_partial", true, "a"),
        unique("z_ba", false, "b", "a"));
    assertEquals(
        List.of(
            new Column(TABLE, "a", "integer", false, 2),
            new Column(TABLE, "b", "text", false, 1),
            new Column(TABLE, "c", "text", true, 0)),
        Keys.naming(COLUMNS, indexes).orElseThrow());
  }

  // A case-insensitive column's equality may meet a row that its unique index of "C" tells apart.
  @Test
  void aUniqueKeyOfANondeterministicColumnNamesNoRow() {
    var columns = List.of(
        new Column(TABLE, "a", "integer", false, 0, "0", false),
        new Column(TABLE, "b", "text", false, 0, null, true));
    assertEquals(Map.of(), Keys.of(columns, List.of(unique("b_key", false, "b"))));
    // The columns keep their defaults and collations where a key names the rows.
    assertEquals(
        List.of(
            new Column(TABLE, "a", "integer", false, 1, "0", false),
            new Column(TABLE, "b", "text", false, 0, null, true)),
        Keys.naming(columns, List.of(unique("a_key", false, "a"))).orElseThrow());
  }

  @Test
  void oneNullablePartRulesOutTheWholePrimaryKey() {
    var columns = Keys.keyed(COLUMNS, List.of("a", "c"));
    var indexes = List.of(
        new Index("pkey", TABLE, List.of("a", "c"), true, true), unique("by_b", false, "b"));
    assertEquals(Map.of("by_b", List.of("b")), Keys.of(columns, indexes));
    assertEquals(Optional.of(Keys.keyed(COLUMNS, List.of("b"))), Keys.naming(columns, indexes));
  }

  @Test
  void withoutAKeyAllColumnsNameARowUnlessAPrimaryKeyIsHidden() {
    var nullable = List.of(unique("c_key", false, "c"), unique("p", true, "a"));
    assertEquals(Optional.of(COLUMNS), Keys.naming(COLUMNS, nullable));
    var hidden = List.of(new Index("item_pkey", TABLE, List.of("secret"), true, true));
    assertEquals(Optional.empty(), Keys.naming(COLUMNS, hidden));
    assertEquals(Optional.empty(), Keys.naming(List.of(), List.of()));
  }

  // A value read in part could not be read whole by the very values that name its row.
  @Test
  void aWholeValueNeedsAKey() {
    var row = List.<Object>of(1L, "b", "c");
    assertThrows(
        IllegalArgumentException.class,
        () -> Rows.whole(null, Provider.POSTGRESQL, TABLE, COLUMNS, row, 2));
  }
}
