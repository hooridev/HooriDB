package dev.hoori.db.core.data;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.hoori.db.core.catalog.Column;
import dev.hoori.db.core.catalog.Database;
import dev.hoori.db.core.catalog.Schema;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.connection.Provider;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/** Collecting changes, and the statements they make, without a server. */
class ChangesTest {

  private static final Table TABLE = new Table(
      new Schema(new Database("hoori", false), "public", false), "item", Table.Kind.TABLE);
  // The key is (b, a), against the order of the columns.
  private static final List<Column> COLUMNS = List.of(
      new Column(TABLE, "a", "integer", false, 2),
      new Column(TABLE, "b", "text", false, 1),
      new Column(TABLE, "v", "text", true, 0),
      new Column(TABLE, "n", "numeric", true, 0));
  private static final List<Object> ROW = row(1L, "x", "old", new BigDecimal("1.50"));
  private static final List<Object> OTHER = row(2L, "y", "kept", null);

  @Test
  void editsOfARowGoIntoItsOneUpdateAndTheValueReadTakesThemBack() {
    var none = changes();
    var edited = none.edit(ROW, 2, "new").edit(ROW, 3, null).edit(OTHER, 2, "other");
    assertEquals(
        List.of(
            new Change.Update(ROW, values(2, "new", 3, null)),
            new Change.Update(OTHER, values(2, "other"))),
        edited.changes());

    var back = edited.edit(ROW, 3, new BigDecimal("1.50"));
    assertEquals(new Change.Update(ROW, values(2, "new")), back.changes().getFirst());
    assertEquals(List.of(edited.changes().get(1)), back.edit(ROW, 2, "old").changes());
    assertSame(none, none.edit(ROW, 2, "old"));
  }

  // A moment is the same whatever offset the server wrote it in, as a key and as a value.
  @Test
  void aMomentIsItsInstantAsAKeyAndAsAValue() {
    var columns = List.of(
        new Column(TABLE, "at", "timestamptz", false, 1),
        new Column(TABLE, "t", "timestamptz", true, 0));
    var at = OffsetDateTime.of(2024, 3, 31, 2, 30, 0, 0, ZoneOffset.UTC);
    var written = at.withOffsetSameInstant(ZoneOffset.ofHours(5));
    var read = row(at, written);
    var none = Changes.of(TABLE, columns).orElseThrow();
    assertSame(none, none.edit(read, 1, at));
    var edited = none.edit(read, 1, at.plusHours(1));
    // The same row as another session read it.
    var again = row(written, at);
    var key = new RowKey(columns);
    assertEquals(key.values(read), key.values(again));
    assertEquals(List.of(new Change.Delete(again)), edited.delete(again).changes());
  }

  @Test
  void aDeletionTakesThePlaceOfItsRowsUpdate() {
    var deleted = changes().edit(ROW, 2, "new").edit(OTHER, 2, "other").delete(ROW);
    assertEquals(
        List.of(new Change.Update(OTHER, values(2, "other")), new Change.Delete(ROW)),
        deleted.changes());
    assertSame(deleted, deleted.delete(ROW));
    assertThrows(IllegalStateException.class, () -> deleted.edit(ROW, 2, "again"));
    assertEquals(List.of(deleted.changes().getFirst()), deleted.revert(1).changes());
  }

  @Test
  void aNewRowTakesValuesUntilItIsGivenUp() {
    var inserted = changes().insert(Map.of()).edit(0, 0, 3L).edit(0, 2, null);
    assertEquals(List.of(new Change.Insert(values(0, 3L, 2, null))), inserted.changes());
    var deleted = changes().delete(ROW);
    assertThrows(
        IllegalArgumentException.class, () -> deleted.edit(0, 2, "a deleted row is no new one"));
    assertEquals(List.of(), inserted.revert(0).changes());
  }

  // Without a key a row is named by all its values, NULL as well, each read whole, compared as a
  // check compares a changed column, in what runs, and plainly in what is shown.
  @Test
  void aTableWithoutPrimaryKeyNamesARowByAllItsValues() {
    var keyless = COLUMNS.stream()
        .map(c -> new Column(c.table(), c.name(), c.type(), c.nullable(), 0))
        .toList();
    var row = row(1L, "x", null, new BigDecimal("1.50"));
    assertTrue(Changes.names(keyless, row));
    assertFalse(Changes.names(keyless, row(1L, new Cut("x", OptionalLong.of(9)), null, null)));
    assertFalse(Changes.names(keyless, row(1L, "x", Missing.FIELD, null)));
    assertFalse(Changes.names(keyless, row(1L, "x", new Binary(new byte[] {1}, 2), null)));
    assertFalse(Changes.names(COLUMNS, row(null, "x", null, null)));
    assertTrue(Changes.of(TABLE, List.of()).isEmpty());

    var changes = Changes.of(TABLE, keyless).orElseThrow().edit(row, 2, "new");
    // The same row again is the same change, a moment by its instant as well.
    assertEquals(1, changes.edit(row, 3, null).changes().size());
    var all = " WHERE \"a\" OPERATOR(pg_catalog.=) ? AND pg_catalog.num_nulls(\"b\")"
        + " OPERATOR(pg_catalog.=) 0 AND pg_catalog.concat(\"b\") COLLATE pg_catalog.\"C\""
        + " OPERATOR(pg_catalog.=) ? AND pg_catalog.num_nulls(\"v\") OPERATOR(pg_catalog.=) 1"
        + " AND \"n\" OPERATOR(pg_catalog.=) ?";
    var statements = changes.delete(OTHER).statements(Provider.POSTGRESQL);
    var update = statements.getFirst();
    assertEquals("UPDATE \"public\".\"item\" SET \"v\" = ?" + all, update.sql());
    assertEquals(Arrays.asList("new", 1L, "x", new BigDecimal("1.50")), update.values());
    assertEquals(
        "UPDATE \"public\".\"item\" SET \"v\" = 'new' WHERE \"a\" = 1 AND \"b\" = 'x'"
            + " AND \"v\" IS NULL AND \"n\" = 1.50",
        update.preview());
    assertEquals(
        "DELETE FROM \"public\".\"item\" WHERE \"a\" = 2 AND \"b\" = 'y' AND \"v\" = 'kept'"
            + " AND \"n\" IS NULL",
        changes.delete(OTHER).script(Provider.POSTGRESQL).getLast());
    // The check reads the row by the same condition, without repeating the column it changes.
    var checks = changes.checks(Provider.POSTGRESQL, statements);
    assertEquals(
        "SELECT 1 FROM \"public\".\"item\"" + all + " LIMIT 2 FOR UPDATE",
        checks.getFirst().sql());
    assertEquals(update.values().subList(1, 4), checks.getFirst().values());
    assertEquals(
        "DELETE FROM `hoori`.`item` WHERE `a` = ? AND CAST(CONVERT(`b` USING utf8mb4) AS BINARY)"
            + " = CAST(? AS BINARY) AND CAST(CONVERT(`v` USING utf8mb4) AS BINARY) ="
            + " CAST(? AS BINARY) AND `n` IS NULL",
        new Changes(
                new Table(new Database("hoori", false), "item", Table.Kind.TABLE),
                keyless.stream()
                    .map(c -> new Column(
                        new Table(new Database("hoori", false), "item", Table.Kind.TABLE),
                        c.name(),
                        c.type(),
                        c.nullable(),
                        0))
                    .toList(),
                List.of(new Change.Delete(OTHER)))
            .statements(Provider.MARIADB)
            .getFirst()
            .sql());
    assertThrows(IllegalArgumentException.class, () -> new Changes(TABLE, List.of(), List.of()));
  }

  @Test
  void whatWasReadOnlyInPartNeitherNamesARowNorIsWritten() {
    var none = changes();
    var cut = row(1L, new Cut("x", OptionalLong.of(2000)), "old", null);
    assertThrows(IllegalArgumentException.class, () -> none.delete(cut));
    var cutText = new Cut("x", OptionalLong.empty());
    assertThrows(IllegalArgumentException.class, () -> none.edit(ROW, 2, cutText));
    var cutBinary = Map.<Integer, Object>of(2, new Binary(new byte[] {1}, 2));
    assertThrows(IllegalArgumentException.class, () -> none.insert(cutBinary));
    var keyNull = row(1L, null, "", null);
    assertThrows(IllegalArgumentException.class, () -> none.delete(keyNull));
  }

  @Test
  void unreadAndPartialColumnsCannotBeUpdated() {
    var none = changes();
    var unread = row(1L, "x", Missing.FIELD, new BigDecimal("1.50"));
    assertThrows(IllegalArgumentException.class, () -> none.edit(unread, 2, "new"));
    assertThrows(IllegalArgumentException.class, () -> none.edit(unread, 2, Missing.FIELD));
    var changed = values(2, "new");
    assertThrows(IllegalArgumentException.class, () -> new Change.Update(unread, changed));
    // Other present, whole columns of the same row can still be edited, and the row deleted.
    assertEquals(
        List.of(new Change.Update(unread, values(3, new BigDecimal("2.00")))),
        none.edit(unread, 3, new BigDecimal("2.00")).changes());
    assertEquals(List.of(new Change.Delete(unread)), none.delete(unread).changes());

    var cutText = row(1L, "x", new Cut("old", OptionalLong.of(2000)), null);
    assertThrows(IllegalArgumentException.class, () -> none.edit(cutText, 2, "new"));
    assertThrows(IllegalArgumentException.class, () -> new Change.Update(cutText, changed));

    var cutBinary = row(1L, "x", new Binary(new byte[] {1}, 2), null);
    assertThrows(IllegalArgumentException.class, () -> none.edit(cutBinary, 2, "new"));
    assertThrows(IllegalArgumentException.class, () -> new Change.Update(cutBinary, changed));

    assertThrows(IllegalArgumentException.class, () -> none.edit(ROW, 2, Missing.FIELD));
    var unreadValue = values(2, Missing.FIELD);
    assertThrows(IllegalArgumentException.class, () -> none.insert(unreadValue));
  }

  @Test
  void statementsNameTheirRowsByTheKeyAndUpdatesComeFirst() {
    var changes = changes()
        .insert(Map.of(0, 3L, 1, "it's"))
        .edit(ROW, 2, "new")
        .edit(ROW, 3, null)
        .delete(OTHER)
        .insert(Map.of());
    var statements = changes.statements(Provider.POSTGRESQL);
    assertEquals(
        List.of(
            "UPDATE \"public\".\"item\" SET \"v\" = ?, \"n\" = ?"
                + " WHERE \"b\" OPERATOR(pg_catalog.=) ? AND \"a\" OPERATOR(pg_catalog.=) ?",
            "DELETE FROM \"public\".\"item\" WHERE \"b\" OPERATOR(pg_catalog.=) ?"
                + " AND \"a\" OPERATOR(pg_catalog.=) ?",
            "INSERT INTO \"public\".\"item\" (\"a\", \"b\") VALUES (?, ?)",
            "INSERT INTO \"public\".\"item\" (\"a\") VALUES (DEFAULT)"),
        statements.stream().map(Changes.Statement::sql).toList());
    assertEquals(
        List.of(
            Arrays.asList("new", null, "x", 1L), List.of("y", 2L), List.of(3L, "it's"), List.of()),
        statements.stream().map(Changes.Statement::values).toList());
    assertEquals(
        List.of(
            "UPDATE \"public\".\"item\" SET \"v\" = 'new', \"n\" = NULL"
                + " WHERE \"b\" = 'x' AND \"a\" = 1",
            "DELETE FROM \"public\".\"item\" WHERE \"b\" = 'y' AND \"a\" = 2",
            "INSERT INTO \"public\".\"item\" (\"a\", \"b\") VALUES (3, 'it''s')",
            "INSERT INTO \"public\".\"item\" (\"a\") VALUES (DEFAULT)"),
        statements.stream().map(Changes.Statement::preview).toList());
    assertEquals(changes.changes().get(1), statements.getFirst().change());

    var mysql = new Changes(
        new Table(new Database("hoori", false), "it`em", Table.Kind.TABLE),
        COLUMNS.stream()
            .map(c -> new Column(
                new Table(new Database("hoori", false), "it`em", Table.Kind.TABLE),
                c.name(),
                c.type(),
                c.nullable(),
                c.keyPosition()))
            .toList(),
        List.of(new Change.Update(ROW, values(2, "a\\b"))));
    assertEquals(
        "UPDATE `hoori`.`it``em` SET `v` = 'a\\\\b' WHERE `b` = 'x' AND `a` = 1",
        mysql.statements(Provider.MYSQL).getFirst().preview());
  }

  // A new row keeps the values given for identities the server always generates, where asked to,
  // in what is run, shown and written to a script alike; an update and a deletion stay as ever.
  @Test
  void newRowsOverrideIdentitiesWhereAsked() {
    var inserted = new java.util.TreeMap<Integer, Object>(Map.of(0, 3L, 1, "z"));
    var changes = new Changes(
        TABLE, COLUMNS, List.of(new Change.Insert(inserted), new Change.Delete(ROW)), true);
    var insert = "INSERT INTO \"public\".\"item\" (\"a\", \"b\") OVERRIDING SYSTEM VALUE"
        + " VALUES (3, 'z')";
    assertEquals(insert, changes.previews(Provider.POSTGRESQL).getLast());
    assertEquals(insert, changes.script(Provider.POSTGRESQL).getLast());
    assertEquals(
        "INSERT INTO \"public\".\"item\" (\"a\", \"b\") OVERRIDING SYSTEM VALUE VALUES (?, ?)",
        changes.statements(Provider.POSTGRESQL).getLast().sql());
    assertEquals(
        "DELETE FROM \"public\".\"item\" WHERE \"b\" = 'x' AND \"a\" = 1",
        changes.previews(Provider.POSTGRESQL).getFirst());
    // Kept by each step, and none where the server has no such identities.
    assertEquals(true, changes.insert(Map.of()).overriding());
    assertTrue(
        changes.previews(Provider.MYSQL).getLast().endsWith(" (`a`, `b`) VALUES (3, 'z')"),
        changes.previews(Provider.MYSQL).getLast());
  }

  @Test
  void literalsAreWhatTheServersRead() {
    var pg = Provider.POSTGRESQL.dialect().rows();
    var my = Provider.MARIADB.dialect().rows();
    var moment = OffsetDateTime.of(2024, 3, 31, 4, 30, 0, 123_000_000, ZoneOffset.ofHours(2));
    assertEquals("'2024-03-31 02:30:00.123+00:00'", pg.literal(moment));
    assertEquals("'2024-03-31 02:30:00.123+00:00'", my.literal(moment));
    assertEquals("'0044-03-15 BC'", pg.literal(LocalDate.of(-43, 3, 15)));
    assertEquals("'5874897-12-31'", pg.literal(LocalDate.of(5874897, 12, 31)));
    assertEquals(
        "'4713-01-01 00:00:00.5 BC'",
        pg.literal(LocalDateTime.of(-4712, 1, 1, 0, 0, 0, 500_000_000)));
    assertEquals("'0000-01-01'", my.literal(LocalDate.of(0, 1, 1)));
    assertEquals("'NaN'", pg.literal(Double.NaN));
    assertEquals("0.1", pg.literal(0.1f));
    assertEquals("0.1", my.literal(0.1f));
    // The float itself, as MariaDB and MySQL read 7.038531E-26 as the next float.
    assertEquals("7.038530691851209E-26", my.literal(7.038531E-26f));
    assertEquals("1234567890.000", pg.literal(new BigDecimal("1234567890.000")));
    assertEquals("'\\x00ff'", pg.literal(new Binary(new byte[] {0, -1}, 2)));
    assertEquals("X'00ff'", my.literal(new Binary(new byte[] {0, -1}, 2)));
    assertEquals("TRUE", my.literal(true));
    assertEquals("'it''s \\\\ a\\0b'", my.literal("it's \\ a\0b"));
    assertEquals("E'it''s \\\\ a'", pg.literal("it's \\ a"));
    assertThrows(IllegalArgumentException.class, () -> pg.literal(1));
  }

  private static Changes changes() {
    return Changes.of(TABLE, COLUMNS).orElseThrow();
  }

  private static List<Object> row(Object... values) {
    return Arrays.asList(values);
  }

  private static Map<Integer, Object> values(Object... pairs) {
    var values = new java.util.TreeMap<Integer, Object>();
    for (var i = 0; i < pairs.length; i += 2) {
      values.put((Integer) pairs[i], pairs[i + 1]);
    }
    return values;
  }
}
