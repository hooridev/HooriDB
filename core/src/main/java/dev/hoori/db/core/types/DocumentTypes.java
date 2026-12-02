package dev.hoori.db.core.types;

import dev.hoori.db.core.catalog.Column;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.document.Bson;
import dev.hoori.db.core.document.Document;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The types of a collection's documents, inferred from those it is given, one at a time, so that a
 * sample of any size is read in batches and each batch dropped once it is added: what it keeps is
 * bounded by the types, never by the documents, and the types by {@link #MAX_NAMES}.
 *
 * <ul>
 *   <li>A field that some documents lack is optional, one that holds null nullable.
 *   <li>A field that holds values of several BSON types is {@link ValueType.AnyOf} them.
 *   <li>A subdocument is a {@link ValueType.Shape}, its fields merged over all subdocuments of
 *       the field, also those in arrays; an array is {@link ValueType.ArrayOf} the types of its
 *       elements, and of null where it holds null; an array that was always empty is of {@link
 *       ValueType.Unknown}.
 *   <li>A subdocument of more than {@link #MAX_MEMBERS} names, as a map keyed by ids, becomes
 *       {@link ValueType.MapOf} the types of all its values; one deeper than {@link #MAX_DEPTH}
 *       is {@link ValueType.Unknown}.
 *   <li>The documents' own fields after the first {@link #MAX_FIELDS} names, and any name after
 *       the first {@link #MAX_NAMES} in all, at any depth, are left out, which {@link #cut} says.
 * </ul>
 *
 * <p>One thread at a time.
 */
public final class DocumentTypes {

  /** The names a subdocument has before it is taken for a map. */
  public static final int MAX_MEMBERS = 100;

  /** The names of the documents' own fields that are declared; more are left out. */
  public static final int MAX_FIELDS = 1_000;

  /** The names declared in all, at any depth, which bounds the types and their text. */
  public static final int MAX_NAMES = 10_000;

  /** How deep subdocuments and arrays are followed; deeper ones are of unknown type. */
  public static final int MAX_DEPTH = 12;

  private static final String OBJECT = "object";
  private static final String ARRAY = "array";
  private static final String KEY = "_id";

  private final Table collection;
  private final Budget budget = new Budget();
  private final Members root = new Members(1, MAX_FIELDS, false, budget);

  public DocumentTypes(Table collection) {
    this.collection = Objects.requireNonNull(collection, "collection");
  }

  /** Adds what the document holds. */
  public void add(Document document) {
    root.add(document);
  }

  /** Adds what each document holds, in their order. */
  public void addAll(List<Document> documents) {
    documents.forEach(this::add);
  }

  /** The documents added so far. */
  public long documents() {
    return root.objects;
  }

  /** Whether names were left out, past {@link #MAX_FIELDS} or {@link #MAX_NAMES}. */
  public boolean cut() {
    return budget.cut;
  }

  /**
   * The collection with the fields its documents had so far, in the order they first came, and the
   * comment given; {@code _id} is its key.
   */
  public TableType type(String comment) {
    var fields = new ArrayList<TableType.Field>(root.byName.size());
    for (var member : root.members()) {
      var name = member.name();
      var column = new Column(
          collection, name, described(member), member.nullable(), name.equals(KEY) ? 1 : 0);
      fields.add(new TableType.Field(column, member.type(), "", member.optional()));
    }
    return new TableType(collection, comment, fields);
  }

  // The BSON types a field held, as the tree names them, such as "string | null".
  private String described(ValueType.Member member) {
    var slot = root.byName.get(member.name());
    var names = new ArrayList<>(slot.values.kinds.keySet());
    if (slot.values.nulls) {
      names.add("null");
    }
    return String.join(" | ", names);
  }

  // The names still to be declared, and whether any was left out.
  private static final class Budget {

    int left = MAX_NAMES;
    boolean cut;

    // Takes a name, where one is left.
    boolean take() {
      if (left == 0) {
        cut = true;
        return false;
      }
      left--;
      return true;
    }
  }

  // The values seen at one place: a field of objects, or the elements of arrays. Each kind of
  // value is kept by its BSON type's name, an object's with its members, an array's with its
  // elements.
  private static final class Values {

    final int depth;
    final Budget budget;
    final Map<String, Object> kinds = new LinkedHashMap<>();
    boolean nulls;

    Values(int depth, Budget budget) {
      this.depth = depth;
      this.budget = budget;
    }

    void add(Object value) {
      switch (value) {
        case null -> nulls = true;
        case Document d
        when depth <= MAX_DEPTH ->
          ((Members) kinds.computeIfAbsent(
                  OBJECT, x -> new Members(depth + 1, MAX_MEMBERS, true, budget)))
              .add(d);
        case List<?> list
        when depth <= MAX_DEPTH -> {
          var elements = (Values) kinds.computeIfAbsent(ARRAY, x -> new Values(depth + 1, budget));
          list.forEach(elements::add);
        }
        default -> kinds.putIfAbsent(Bson.type(value), null);
      }
    }

    /** Whether anything but null came. */
    boolean any() {
      return !kinds.isEmpty();
    }

    /** The type of what came, without null; null alone where only null came. */
    ValueType type() {
      var types = new ArrayList<ValueType>(kinds.size());
      for (var kind : kinds.entrySet()) {
        types.add(
            switch (kind.getValue()) {
              case Members members -> members.type();
              case Values elements -> new ValueType.ArrayOf(elements.element());
              case null, default -> basic(kind.getKey());
            });
      }
      if (types.isEmpty()) {
        return ValueType.Basic.NULL;
      }
      return types.size() == 1 ? types.getFirst() : new ValueType.AnyOf(types);
    }

    /** The type of an array's elements, null among them where one was null. */
    ValueType element() {
      if (!any()) {
        return nulls ? ValueType.Basic.NULL : new ValueType.Unknown("");
      }
      return nulls ? orNull(type()) : type();
    }

    private static ValueType orNull(ValueType type) {
      var types = new LinkedHashSet<ValueType>();
      types.add(type);
      types.add(ValueType.Basic.NULL);
      return flat(types);
    }
  }

  // The members of objects seen at one place, by name, or once they had more names than their
  // bound, the values of all of them as those of a map.
  private static final class Members {

    final int depth;
    final int bound;
    final boolean mapped; // whether more names than the bound make it a map, or are left out
    final Budget budget;
    final Map<String, Slot> byName = new LinkedHashMap<>();
    long objects;
    Values map; // all values, once it is a map

    Members(int depth, int bound, boolean mapped, Budget budget) {
      this.depth = depth;
      this.bound = bound;
      this.mapped = mapped;
      this.budget = budget;
    }

    void add(Document document) {
      objects++;
      var seen = new HashSet<String>(); // a name a document repeats counts once, as its first
      for (var entry : document.entries()) {
        if (seen.add(entry.name())) {
          add(entry.name(), entry.value());
        }
      }
    }

    private void add(String name, Object value) {
      if (map != null) {
        map.add(value);
        return;
      }
      var slot = byName.get(name);
      if (slot == null) {
        slot = slot(value);
        if (slot == null) {
          return;
        }
        byName.put(name, slot);
      }
      slot.present++;
      slot.values.add(value);
    }

    // A slot for a name not seen before; none where it is left out, or the members became a map,
    // which took the value.
    private Slot slot(Object value) {
      if (byName.size() >= bound) {
        if (!mapped) {
          budget.cut = true;
          return null;
        }
        map = new Values(depth, budget);
        map.add(value);
        return null;
      }
      return budget.take() ? new Slot(new Values(depth, budget)) : null;
    }

    /** The members as they came, each optional where objects lacked it. */
    List<ValueType.Member> members() {
      var list = new ArrayList<ValueType.Member>(byName.size());
      for (var entry : byName.entrySet()) {
        var values = entry.getValue().values;
        list.add(new ValueType.Member(
            entry.getKey(),
            values.type(),
            values.nulls && values.any(),
            entry.getValue().present < objects));
      }
      return list;
    }

    ValueType type() {
      if (map == null) {
        return new ValueType.Shape(members());
      }
      // The values of the names that came before it was taken for a map, and those after.
      var types = new LinkedHashSet<ValueType>();
      boolean nulls = map.nulls;
      for (var slot : byName.values()) {
        if (slot.values.any()) {
          types.add(slot.values.type());
        }
        nulls |= slot.values.nulls;
      }
      if (map.any()) {
        types.add(map.type());
      }
      if (nulls) {
        types.add(ValueType.Basic.NULL);
      }
      return new ValueType.MapOf(flat(types));
    }
  }

  private static final class Slot {

    final Values values;
    long present;

    Slot(Values values) {
      this.values = values;
    }
  }

  // The types as one: a union of their members, each once.
  private static ValueType flat(LinkedHashSet<ValueType> types) {
    var flat = new LinkedHashSet<ValueType>();
    for (var type : types) {
      if (type instanceof ValueType.AnyOf(var each)) {
        flat.addAll(each);
      } else {
        flat.add(type);
      }
    }
    if (flat.isEmpty()) {
      return new ValueType.Unknown("");
    }
    return flat.size() == 1 ? flat.getFirst() : new ValueType.AnyOf(List.copyOf(flat));
  }

  /** What a value of the BSON type, as {@link Bson#type} names it, is, whatever the language. */
  static ValueType basic(String type) {
    return switch (type) {
      case "int" -> ValueType.Basic.INTEGER;
      case "long" -> ValueType.Basic.BIG_INTEGER;
      case "double" -> ValueType.Basic.FLOAT;
      case "decimal" -> ValueType.Basic.DECIMAL;
      case "string" -> ValueType.Basic.TEXT;
      case "bool" -> ValueType.Basic.BOOLEAN;
      case "date" -> ValueType.Basic.TIMESTAMP;
      case "objectId" -> ValueType.Basic.OBJECT_ID;
      case "binData" -> ValueType.Basic.BINARY;
      // As objects and arrays deeper than followed.
      default -> new ValueType.Unknown(type);
    };
  }
}
