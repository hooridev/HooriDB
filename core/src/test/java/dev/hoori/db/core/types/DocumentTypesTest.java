package dev.hoori.db.core.types;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.hoori.db.core.catalog.Database;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.document.Bson;
import dev.hoori.db.core.document.Document;
import dev.hoori.db.core.types.TypeScript.BigIntegers;
import dev.hoori.db.core.types.TypeScript.Form;
import dev.hoori.db.core.types.TypeScript.Moments;
import dev.hoori.db.core.types.TypeScript.Nullable;
import dev.hoori.db.core.types.TypeScript.ObjectIds;
import dev.hoori.db.core.types.TypeScript.Options;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class DocumentTypesTest {

  private static final Table ORDERS =
      new Table(new Database("shop", false), "orders", Table.Kind.TABLE);

  private static final Bson.ObjectId ID = new Bson.ObjectId("65a1f0c2e4b0a1b2c3d4e5f6");

  private static String declare(Options options, Document... documents) {
    var types = new DocumentTypes(ORDERS);
    types.addAll(List.of(documents));
    return new TypeScript(options).declare(List.of(types.type("")));
  }

  @Test
  void aFieldThatSomeDocumentsLackIsOptionalAndOneThatHoldsNullIsNullable() {
    assertEquals(
        """
        export interface Orders {
          _id: string;
          total: number;
          note?: string | null;
          paid?: boolean;
        }
        """,
        declare(
            Options.DEFAULT,
            Document.of("_id", ID, "total", 12.5, "note", null),
            Document.of("_id", ID, "total", 3, "paid", true),
            Document.of("_id", ID, "total", 7, "note", "fragile")));
  }

  @Test
  void nullAsOptionalLeavesNoUnionWithNull() {
    var options = Options.DEFAULT.withNullable(Nullable.OPTIONAL);
    assertEquals(
        """
        export interface Orders {
          _id: string;
          note?: string;
        }
        """,
        declare(
            options, Document.of("_id", ID, "note", null), Document.of("_id", ID, "note", "x")));
  }

  @Test
  void severalTypesMakeAUnionInTheOrderTheyCameAndAnIntAndADoubleAreOneNumber() {
    assertEquals(
        """
        export interface Orders {
          total: number | string;
        }
        """,
        declare(
            Options.DEFAULT,
            Document.of("total", 3),
            Document.of("total", 2.5),
            Document.of("total", "12.00")));
  }

  @Test
  void subdocumentsAreNestedObjectsMergedOverAllDocuments() {
    assertEquals(
        """
        export interface Orders {
          customer: {
            name: string;
            address?: {
              city: string;
            };
            email?: string;
          };
        }
        """,
        declare(
            Options.DEFAULT,
            Document.of(
                "customer", Document.of("name", "Ada", "address", Document.of("city", "Graz"))),
            Document.of("customer", Document.of("name", "Bo", "email", "bo@example.com"))));
  }

  @Test
  void arraysAreOfTheirElementsTypesWithTheFieldsOfTheirDocumentsMerged() {
    assertEquals(
        """
        export interface Orders {
          items: {
            sku: string;
            quantity?: number;
          }[];
          tags: (string | null)[];
          scores: (number | string)[];
          empty: unknown[];
        }
        """,
        declare(
            Options.DEFAULT,
            Document.of(
                "items",
                List.of(Document.of("sku", "a", "quantity", 2), Document.of("sku", "b")),
                "tags",
                listOf("new", null),
                "scores",
                List.of(1, "high"),
                "empty",
                List.of())));
  }

  @Test
  void aSubdocumentOfManyNamesIsARecordOfTheTypesOfAllItsValues() {
    var counts = new ArrayList<Object>();
    for (int i = 0; i <= DocumentTypes.MAX_MEMBERS; i++) {
      counts.add("user" + i);
      counts.add(i % 2 == 0 ? (Object) i : "many");
    }
    assertEquals(
        """
        export interface Orders {
          views: Record<string, number | string>;
        }
        """, declare(Options.DEFAULT, Document.of("views", Document.of(counts.toArray()))));
  }

  @Test
  void theDocumentsOwnFieldsAfterTheBoundAreLeftOutAndSaidSo() {
    var names = new ArrayList<Object>();
    for (int i = 0; i <= DocumentTypes.MAX_FIELDS; i++) {
      names.add("f" + i);
      names.add(i);
    }
    var types = new DocumentTypes(ORDERS);
    types.add(Document.of(names.toArray()));
    assertTrue(types.cut());
    assertEquals(DocumentTypes.MAX_FIELDS, types.type("").columns().size());
  }

  @Test
  void nestingDeeperThanTheBoundIsUnknown() {
    Object deep = Document.of("leaf", 1);
    for (int i = 0; i < DocumentTypes.MAX_DEPTH + 2; i++) {
      deep = Document.of("d", deep);
    }
    var text = declare(Options.DEFAULT, Document.of("d", deep));
    assertTrue(text.contains("d: unknown;"), text);
    assertFalse(text.contains("leaf"), text);
  }

  @Test
  void theOptionsWriteLongsDatesAndIdsAndAnObjectIdIsImportedAsAType() {
    var options = Options.DEFAULT
        .withForm(Form.TYPE)
        .withBigIntegers(BigIntegers.BIGINT)
        .withMoments(Moments.DATE)
        .withObjectIds(ObjectIds.OBJECT_ID);
    assertEquals(
        """
        import type { ObjectId } from "mongodb";

        export type Orders = {
          _id: ObjectId;
          count: bigint;
          at: Date;
          refs: ObjectId[];
          data: Uint8Array;
          pattern: unknown;
          always: null;
          nothing: Record<string, never>;
        };
        """,
        declare(
            options,
            Document.of(
                "_id",
                ID,
                "count",
                5L,
                "at",
                Instant.parse("2026-01-02T03:04:05Z"),
                "refs",
                List.of(ID),
                "data",
                new Bson.Binary(0, new byte[] {1}),
                "pattern",
                new Bson.Regex("^a", "i"),
                "always",
                null,
                "nothing",
                Document.EMPTY)));
  }

  @Test
  void unexportedDeclarationsStayGlobalAndNameTheIdByItsModuleInPlace() {
    var options = Options.DEFAULT.withExport(false).withObjectIds(ObjectIds.OBJECT_ID);
    assertEquals("""
        interface Orders {
          _id: import("mongodb").ObjectId;
        }
        """, declare(options, Document.of("_id", ID)));
  }

  @Test
  void theNamesDeclaredInAllAreBoundedAtAnyDepthAndTheCutIsSaid() {
    var fields = new ArrayList<Object>();
    for (int f = 0; f < 200; f++) {
      var members = new ArrayList<Object>();
      for (int m = 0; m < DocumentTypes.MAX_MEMBERS - 1; m++) {
        members.add("m" + m);
        members.add(m);
      }
      fields.add("f" + f);
      fields.add(Document.of(members.toArray()));
    }
    var types = new DocumentTypes(ORDERS);
    types.add(Document.of(fields.toArray()));
    assertTrue(types.cut());
    long names = 0;
    for (var field : types.type("").columns()) {
      names += 1 + names(field.type());
    }
    assertEquals(DocumentTypes.MAX_NAMES, names);
  }

  private static long names(ValueType type) {
    return type instanceof ValueType.Shape(var members)
        ? members.stream().mapToLong(m -> 1 + names(m.type())).sum()
        : 0;
  }

  @Test
  void idsAsTextImportNothing() {
    assertEquals("""
        export interface Orders {
          _id: string;
        }
        """, declare(Options.DEFAULT, Document.of("_id", ID)));
  }

  @Test
  void theKeyIsTheIdAndTheColumnsNameTheTypesTheyHeld() {
    var types = new DocumentTypes(ORDERS);
    types.add(Document.of("_id", ID, "total", 3, "note", null));
    types.add(Document.of("_id", ID, "total", "x", "note", "y"));
    var fields = types.type("From 2 documents.").columns();
    assertEquals(1, fields.get(0).column().keyPosition());
    assertEquals("int | string", fields.get(1).column().type());
    assertEquals("string | null", fields.get(2).column().type());
    assertTrue(fields.get(2).column().nullable());
    assertEquals(2, types.documents());
  }

  @Test
  void aCollectionWithoutDocumentsIsAnEmptyDeclarationWithItsComment() {
    var types = new DocumentTypes(ORDERS);
    assertEquals(
        """
        /** From 0 documents. */
        export interface Orders {}
        """, new TypeScript(Options.DEFAULT).declare(List.of(types.type("From 0 documents."))));
  }

  // A list that may hold null, which List.of refuses.
  private static List<Object> listOf(Object... values) {
    var list = new ArrayList<Object>();
    for (var value : values) {
      list.add(value);
    }
    return list;
  }
}
