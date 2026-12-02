package dev.hoori.db.core.types;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.hoori.db.core.catalog.Column;
import dev.hoori.db.core.catalog.Database;
import dev.hoori.db.core.catalog.Schema;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.types.TypeScript.BigIntegers;
import dev.hoori.db.core.types.TypeScript.Decimals;
import dev.hoori.db.core.types.TypeScript.Form;
import dev.hoori.db.core.types.TypeScript.Moments;
import dev.hoori.db.core.types.TypeScript.Nullable;
import dev.hoori.db.core.types.TypeScript.Options;
import dev.hoori.db.core.types.ValueType.Basic;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class TypeScriptTest {

  private static final Schema PUBLIC = new Schema(new Database("shop", false), "public", false);

  // A table of the columns, each a name, its type and whether it may be NULL, in turn.
  private static TableType table(String name, Object... columns) {
    return table(name, Table.Kind.TABLE, "", columns);
  }

  private static TableType table(String name, Table.Kind kind, String comment, Object... columns) {
    var table = new Table(PUBLIC, name, kind);
    var fields = new ArrayList<TableType.Field>();
    for (int i = 0; i < columns.length; i += 3) {
      var column = new Column(table, (String) columns[i], "?", (Boolean) columns[i + 2], 0);
      fields.add(new TableType.Field(column, (ValueType) columns[i + 1], ""));
    }
    return new TableType(table, comment, fields);
  }

  private static String declare(Options options, TableType... tables) {
    return new TypeScript(options).declare(List.of(tables));
  }

  @Test
  void aTableIsAnExportedInterfaceWithNullAsAUnionByDefault() {
    var customers = table(
        "customer",
        "id",
        Basic.INTEGER,
        false,
        "email",
        Basic.TEXT,
        false,
        "name",
        Basic.TEXT,
        true,
        "created_at",
        Basic.TIMESTAMP,
        false);
    assertEquals("""
        export interface Customer {
          id: number;
          email: string;
          name: string | null;
          created_at: string;
        }
        """, declare(Options.DEFAULT, customers));
  }

  @Test
  void theOptionsChangeTheFormExportNullsAndHowNumbersAndMomentsAreWritten() {
    var orders = table(
        "orders",
        "id",
        Basic.BIG_INTEGER,
        false,
        "total",
        Basic.DECIMAL,
        true,
        "placed",
        Basic.DATE,
        false);
    var options = new Options(
        Form.TYPE, false, Nullable.OPTIONAL, BigIntegers.BIGINT, Decimals.NUMBER, Moments.DATE);
    assertEquals("""
        type Orders = {
          id: bigint;
          total?: number;
          placed: Date;
        };
        """, declare(options, orders));
    assertTrue(declare(Options.DEFAULT.withBigIntegers(BigIntegers.NUMBER), orders)
        .contains("id: number;"));
    assertTrue(declare(Options.DEFAULT, orders).contains("id: string;"));
    assertTrue(declare(Options.DEFAULT, orders).contains("total: string | null;"));
  }

  @Test
  void eachValueTypeHasItsWordAndAnUnknownTypeIsUnknownNeverAny() {
    var all = table(
        "all",
        "a",
        Basic.FLOAT,
        false,
        "b",
        Basic.BOOLEAN,
        false,
        "c",
        Basic.TIME,
        false,
        "d",
        Basic.JSON,
        true,
        "e",
        Basic.BINARY,
        false,
        "f",
        new ValueType.Unknown("point"),
        false,
        "g",
        new ValueType.ArrayOf(Basic.INTEGER),
        true,
        "h",
        new ValueType.ArrayOf(new ValueType.ArrayOf(Basic.TEXT)),
        false);
    var written = declare(Options.DEFAULT, all);
    assertEquals("""
        export interface All {
          a: number;
          b: boolean;
          c: string;
          d: unknown | null;
          e: Uint8Array;
          f: unknown;
          g: number[] | null;
          h: string[][];
        }
        """, written);
    assertFalse(written.contains("any"));
  }

  @Test
  void aNamedEnumerationIsATypeOfItsOwnAndAColumnsOwnIsAnInlineUnion() {
    var mood = new ValueType.OneOf("mood", List.of("happy", "it's \"fine\""));
    var people = table(
        "people",
        "mood",
        mood,
        true,
        "moods",
        new ValueType.ArrayOf(mood),
        false,
        "size",
        new ValueType.OneOf("", List.of("s", "m")),
        false,
        "sizes",
        new ValueType.ArrayOf(new ValueType.OneOf("", List.of("s", "m"))),
        false,
        "none",
        new ValueType.OneOf("", List.of()),
        false);
    assertEquals("""
        export type Mood = "happy" | "it's \\"fine\\"";

        export interface People {
          mood: Mood | null;
          moods: Mood[];
          size: "s" | "m";
          sizes: ("s" | "m")[];
          none: never;
        }
        """, declare(Options.DEFAULT, people));
  }

  @Test
  void namesArePascalCaseAndCollisionsAndGlobalsGetANumber() {
    var written = declare(
        Options.DEFAULT,
        table("customer_orders"),
        table("Customer-Orders"),
        table("date"),
        table("2024 sales"),
        table("___"),
        table("über_maß"),
        table("HTTPLog"));
    assertTrue(written.contains("interface CustomerOrders {}"), written);
    assertTrue(written.contains("interface CustomerOrders2 {}"), written);
    assertTrue(written.contains("interface Date2 {}"), written);
    assertTrue(written.contains("interface _2024Sales {}"), written);
    assertTrue(written.contains("interface Table {}"), written);
    assertTrue(written.contains("interface ÜberMaß {}"), written);
    assertTrue(written.contains("interface HTTPLog {}"), written);
    // A table that takes an enumeration's name pushes the table aside, not the type it uses.
    var mood = new ValueType.OneOf("mood", List.of("ok"));
    var both = declare(Options.DEFAULT, table("mood", "now", mood, false));
    assertTrue(both.contains("export type Mood = \"ok\";"), both);
    assertTrue(both.contains("export interface Mood2 {\n  now: Mood;"), both);
  }

  @Test
  void globalDeclarationsGiveWayToTheLibrarysTypesExportedOnesDoNot() {
    var global = declare(
        Options.DEFAULT.withForm(Form.TYPE).withExport(false), table("event"), table("node"));
    assertTrue(global.contains("type Event2 = {};"), global);
    assertTrue(global.contains("type Node2 = {};"), global);
    var exported = declare(Options.DEFAULT, table("event"));
    assertTrue(exported.contains("export interface Event {}"), exported);
  }

  @Test
  void aPropertyIsQuotedWhereItsNameIsNoIdentifier() {
    assertEquals("id", TypeScript.property("id"));
    assertEquals("$_x1", TypeScript.property("$_x1"));
    assertEquals("größe", TypeScript.property("größe"));
    assertEquals("class", TypeScript.property("class"));
    assertEquals("\"first name\"", TypeScript.property("first name"));
    assertEquals("\"1st\"", TypeScript.property("1st"));
    assertEquals("\"a-b\"", TypeScript.property("a-b"));
    assertEquals("\"\"", TypeScript.property(""));
    assertEquals("\"a\\\"b\\\\c\\nd\\u0001\"", TypeScript.property("a\"b\\c\nd\u0001"));
  }

  @Test
  void commentsBecomeJsDocThatTheirTextCannotEnd() {
    var table = new Table(PUBLIC, "notes", Table.Kind.VIEW);
    var column = new Column(table, "body", "text", true, 0);
    var notes = new TableType(
        table,
        "Notes of a user.\nKept a year */ then gone.",
        List.of(new TableType.Field(column, Basic.TEXT, "The text itself.")));
    assertEquals("""
        /**
         * Notes of a user.
         * Kept a year *\\/ then gone.
         */
        export interface Notes {
          /** The text itself. */
          body: string | null;
        }
        """, declare(Options.DEFAULT, notes));
  }

  @Test
  void aViewWithoutNameAndAnEmptyTypeAreStillDeclarations() {
    assertEquals(
        "type View = {};\n",
        declare(
            Options.DEFAULT.withForm(Form.TYPE).withExport(false),
            table("!!", Table.Kind.VIEW, "")));
    assertEquals("", declare(Options.DEFAULT));
  }

  @Test
  void itNamesItsLanguageAndExtension() {
    var generator = new TypeScript(Options.DEFAULT);
    assertEquals("TypeScript", generator.language());
    assertEquals("ts", generator.extension());
  }
}
