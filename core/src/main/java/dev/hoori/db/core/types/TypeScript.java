package dev.hoori.db.core.types;

import dev.hoori.db.core.catalog.Table;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * TypeScript: an interface, or a type, per table and view, named from it in PascalCase, and a
 * property per column under the column's own name, quoted where it is not an identifier. A named
 * enumeration, as PostgreSQL's, is a type of its own, a union of its values, before the tables; one
 * of a column alone is the union in its place. Comments become JSDoc. Two names that come to the
 * same declaration, or to a type of TypeScript's own that a declaration would hide, as {@code
 * Date}, are told apart by a number, from 2.
 *
 * <p>A collection of documents is declared as a table, a field that some documents lack optional,
 * a subdocument as an object of its members in its place, a field of several types as their union
 * and a map as a {@code Record}; where the ids of documents are written as the driver's {@code
 * ObjectId}, the file imports it as a type, or names it by its module in place where the
 * declarations are not exported and so global.
 */
public record TypeScript(TypeScript.Options options) implements Generator {

  /** How the declarations are written. */
  public record Options(
      Form form,
      boolean export,
      Nullable nullable,
      BigIntegers bigIntegers,
      Decimals decimals,
      Moments moments,
      ObjectIds objectIds) {

    /**
     * Exported interfaces, {@code | null}, and big integers, decimals, moments and the ids of
     * documents as text.
     */
    public static final Options DEFAULT = new Options(
        Form.INTERFACE,
        true,
        Nullable.UNION,
        BigIntegers.STRING,
        Decimals.STRING,
        Moments.STRING,
        ObjectIds.STRING);

    public Options {
      Objects.requireNonNull(form, "form");
      Objects.requireNonNull(nullable, "nullable");
      Objects.requireNonNull(bigIntegers, "bigIntegers");
      Objects.requireNonNull(decimals, "decimals");
      Objects.requireNonNull(moments, "moments");
      Objects.requireNonNull(objectIds, "objectIds");
    }

    /** The options with the ids of documents as text. */
    public Options(
        Form form,
        boolean export,
        Nullable nullable,
        BigIntegers bigIntegers,
        Decimals decimals,
        Moments moments) {
      this(form, export, nullable, bigIntegers, decimals, moments, ObjectIds.STRING);
    }

    public Options withForm(Form form) {
      return new Options(form, export, nullable, bigIntegers, decimals, moments, objectIds);
    }

    public Options withExport(boolean export) {
      return new Options(form, export, nullable, bigIntegers, decimals, moments, objectIds);
    }

    public Options withNullable(Nullable nullable) {
      return new Options(form, export, nullable, bigIntegers, decimals, moments, objectIds);
    }

    public Options withBigIntegers(BigIntegers bigIntegers) {
      return new Options(form, export, nullable, bigIntegers, decimals, moments, objectIds);
    }

    public Options withDecimals(Decimals decimals) {
      return new Options(form, export, nullable, bigIntegers, decimals, moments, objectIds);
    }

    public Options withMoments(Moments moments) {
      return new Options(form, export, nullable, bigIntegers, decimals, moments, objectIds);
    }

    public Options withObjectIds(ObjectIds objectIds) {
      return new Options(form, export, nullable, bigIntegers, decimals, moments, objectIds);
    }
  }

  /** What a table becomes. */
  public enum Form {
    /** {@code interface Customer { … }} */
    INTERFACE,
    /** {@code type Customer = { … };} */
    TYPE;

    /** The TypeScript syntax for this choice. */
    public String syntax() {
      return this == TYPE ? "type" : "interface";
    }
  }

  /** How a column that may be NULL is written. */
  public enum Nullable {
    /** {@code name: string | null} */
    UNION,
    /** {@code name?: string} */
    OPTIONAL;

    /** The TypeScript syntax for this choice. */
    public String syntax() {
      return this == OPTIONAL ? "?" : "| null";
    }
  }

  /** How an integer of 64 bits is written. */
  public enum BigIntegers {
    /** {@code number}, which holds it exactly only up to 2^53. */
    NUMBER,
    STRING,
    /** {@code bigint} */
    BIGINT;

    /** The TypeScript syntax for this choice. */
    public String syntax() {
      return switch (this) {
        case NUMBER -> NUMBER_TYPE;
        case STRING -> STRING_TYPE;
        case BIGINT -> "bigint";
      };
    }
  }

  /** How an exact decimal is written. */
  public enum Decimals {
    /** {@code number}, which holds it only as close as a double comes. */
    NUMBER,
    STRING;

    /** The TypeScript syntax for this choice. */
    public String syntax() {
      return this == NUMBER ? NUMBER_TYPE : STRING_TYPE;
    }
  }

  /** How a date or a moment is written. */
  public enum Moments {
    STRING,
    DATE;

    /** The TypeScript syntax for this choice. */
    public String syntax() {
      return this == DATE ? "Date" : STRING_TYPE;
    }
  }

  /** How the id of a document, as MongoDB makes it, is written. */
  public enum ObjectIds {
    /** {@code string}, its 24 hex digits, as JSON gives it. */
    STRING,
    /** {@code ObjectId}, the class of MongoDB's driver, which the file imports as a type. */
    OBJECT_ID;

    /** The TypeScript syntax for this choice. */
    public String syntax() {
      return this == STRING ? STRING_TYPE : TypeScript.OBJECT_ID;
    }
  }

  // Types of TypeScript's own and its library's that a declaration of the same name would hide.
  private static final Set<String> GLOBAL = Set.of(
      "Array",
      "ArrayBuffer",
      "Awaited",
      "BigInt",
      "Boolean",
      "Capitalize",
      "Date",
      "Error",
      "Exclude",
      "Extract",
      "Function",
      "InstanceType",
      "Intl",
      "JSON",
      "Lowercase",
      "Map",
      "Math",
      "NonNullable",
      "Number",
      "Object",
      "Omit",
      "Parameters",
      "Partial",
      "Pick",
      "Promise",
      "Readonly",
      "Record",
      "RegExp",
      "Required",
      "ReturnType",
      "Set",
      "String",
      "Symbol",
      "Uint8Array",
      "Uncapitalize",
      "Uppercase");

  // Other types of the standard library and of the browser's, which a declaration of the same
  // name clashes with where it is global, as in a file that exports nothing.
  private static final Set<String> LIBRARY = Set.of(
      "AggregateError",
      "ArrayLike",
      "Attr",
      "Audio",
      "Blob",
      "Cache",
      "Clipboard",
      "Comment",
      "DataView",
      "Document",
      "Element",
      "Event",
      "EventTarget",
      "File",
      "FormData",
      "Generator",
      "Headers",
      "History",
      "Image",
      "Iterable",
      "Iterator",
      "Location",
      "Lock",
      "Navigator",
      "Node",
      "Notification",
      "Option",
      "Performance",
      "PromiseLike",
      "PropertyKey",
      "Range",
      "RangeError",
      "ReadonlyArray",
      "ReadonlyMap",
      "ReadonlySet",
      "Reflect",
      "Report",
      "Request",
      "Response",
      "Screen",
      "Selection",
      "Storage",
      "Text",
      "Touch",
      "TypeError",
      "URL",
      "WeakMap",
      "WeakSet",
      "Window",
      "Worker");

  private static final String INDENT = "  ";
  private static final String OBJECT_ID = "ObjectId";
  private static final String NUMBER_TYPE = "number";
  private static final String STRING_TYPE = "string";
  // Line ends of JavaScript's strings before ES2019, which a string of TypeScript writes escaped.
  private static final char LINE_SEPARATOR = (char) 0x2028;
  private static final char PARAGRAPH_SEPARATOR = (char) 0x2029;

  public TypeScript {
    Objects.requireNonNull(options, "options");
  }

  @Override
  public String language() {
    return "TypeScript";
  }

  @Override
  public String extension() {
    return "ts";
  }

  @Override
  public String declare(List<TableType> tables) {
    var taken = new HashSet<>(GLOBAL);
    if (!options.export()) {
      taken.addAll(LIBRARY);
    }
    // The named enumerations first, in the order the columns use them.
    var enumerations = new LinkedHashMap<ValueType.OneOf, String>();
    for (var table : tables) {
      for (var field : table.columns()) {
        named(field.type(), enumerations, taken);
      }
    }
    // Imported where the declarations are exported: an import would make a file of global
    // declarations a module, which they write in place instead.
    boolean imports =
        options.export() && options.objectIds() == ObjectIds.OBJECT_ID && usesObjectIds(tables);
    if (imports) {
      taken.add(OBJECT_ID);
    }
    var names = new ArrayList<String>();
    for (var table : tables) {
      names.add(unique(pascal(table.table().name(), fallback(table.table())), taken));
    }
    var out = new StringBuilder();
    if (imports) {
      out.append("import type { ").append(OBJECT_ID).append(" } from \"mongodb\";\n");
    }
    var export = options.export() ? "export " : "";
    for (var entry : enumerations.entrySet()) {
      separate(out);
      out.append(export)
          .append("type ")
          .append(entry.getValue())
          .append(" = ")
          .append(union(entry.getKey().values()))
          .append(";\n");
    }
    for (int i = 0; i < tables.size(); i++) {
      separate(out);
      declare(out, tables.get(i), names.get(i), enumerations);
    }
    return out.toString();
  }

  // A blank line between declarations.
  private static void separate(StringBuilder out) {
    if (!out.isEmpty()) {
      out.append('\n');
    }
  }

  private void declare(
      StringBuilder out, TableType table, String name, Map<ValueType.OneOf, String> enumerations) {
    doc(out, "", table.comment());
    var export = options.export() ? "export " : "";
    boolean type = options.form() == Form.TYPE;
    out.append(export).append(options.form().syntax()).append(' ').append(name);
    if (table.columns().isEmpty()) {
      out.append(type ? " = {};\n" : " {}\n");
      return;
    }
    out.append(type ? " = {\n" : " {\n");
    for (var field : table.columns()) {
      doc(out, INDENT, field.comment());
      member(
          out,
          INDENT,
          new ValueType.Member(
              field.column().name(), field.type(), field.column().nullable(), field.optional()),
          enumerations);
    }
    out.append(type ? "};\n" : "}\n");
  }

  // A property on a line of its own: optional where some lack it or, as the options say, where it
  // may be null.
  private void member(
      StringBuilder out,
      String indent,
      ValueType.Member member,
      Map<ValueType.OneOf, String> enumerations) {
    boolean nullable = member.nullable();
    boolean optional = member.optional() || nullable && options.nullable() == Nullable.OPTIONAL;
    out.append(indent)
        .append(property(member.name()))
        .append(optional ? Nullable.OPTIONAL.syntax() : "")
        .append(": ")
        .append(written(member.type(), enumerations, indent));
    if (nullable && options.nullable() == Nullable.UNION) {
      out.append(' ').append(Nullable.UNION.syntax());
    }
    out.append(";\n");
  }

  // Whether a type of the tables is or holds the id of a document.
  private static boolean usesObjectIds(List<TableType> tables) {
    for (var table : tables) {
      for (var field : table.columns()) {
        if (holdsObjectId(field.type())) {
          return true;
        }
      }
    }
    return false;
  }

  private static boolean holdsObjectId(ValueType type) {
    return switch (type) {
      case ValueType.Basic basic -> basic == ValueType.Basic.OBJECT_ID;
      case ValueType.ArrayOf(var element) -> holdsObjectId(element);
      case ValueType.MapOf(var value) -> holdsObjectId(value);
      case ValueType.AnyOf(var types) -> types.stream().anyMatch(TypeScript::holdsObjectId);
      case ValueType.Shape(var members) -> members.stream().anyMatch(m -> holdsObjectId(m.type()));
      case ValueType.OneOf _, ValueType.Unknown _ -> false;
    };
  }

  // What a declaration is named where the table's name holds no letter or digit.
  private static String fallback(Table table) {
    return table.kind().isView() ? "View" : "Table";
  }

  // Gives each named enumeration that the type is or holds a name of its own.
  private static void named(
      ValueType type, Map<ValueType.OneOf, String> enumerations, Set<String> taken) {
    switch (type) {
      case ValueType.OneOf e
      when !e.name().isEmpty() && !enumerations.containsKey(e) ->
        enumerations.put(e, unique(pascal(e.name(), "Enumeration"), taken));
      case ValueType.ArrayOf(var element) -> named(element, enumerations, taken);
      case ValueType.MapOf(var value) -> named(value, enumerations, taken);
      case ValueType.AnyOf(var types) -> types.forEach(t -> named(t, enumerations, taken));
      case ValueType.Shape(var members) ->
        members.forEach(m -> named(m.type(), enumerations, taken));
      default -> {
        // Any other type names no enumeration.
      }
    }
  }

  /** The type as TypeScript writes it, without what a NULL adds. */
  String written(ValueType type, Map<ValueType.OneOf, String> enumerations) {
    return written(type, enumerations, "");
  }

  // As written, an object's members on lines of their own, indented one further than the line
  // the object is on.
  private String written(ValueType type, Map<ValueType.OneOf, String> enumerations, String indent) {
    return switch (type) {
      case ValueType.Basic basic -> basic(basic);
      case ValueType.ArrayOf(var element) -> array(element, enumerations, indent);
      case ValueType.OneOf e -> {
        var name = enumerations.get(e);
        yield name != null ? name : union(e.values());
      }
      case ValueType.AnyOf(var types) -> {
        // Each once: an int and a double are both a number.
        var written = new LinkedHashSet<String>();
        types.forEach(t -> written.add(written(t, enumerations, indent)));
        yield String.join(" | ", written);
      }
      case ValueType.Shape(var members) -> shape(members, enumerations, indent);
      case ValueType.MapOf(var value) ->
        "Record<string, " + written(value, enumerations, indent) + ">";
      case ValueType.Unknown _ -> "unknown";
    };
  }

  // An array of the element's type, in parentheses where that is a union.
  private String array(
      ValueType element, Map<ValueType.OneOf, String> enumerations, String indent) {
    var inner = written(element, enumerations, indent);
    boolean apart = switch (element) {
      case ValueType.Shape _, ValueType.MapOf _ -> false;
      case ValueType.AnyOf _ -> inner.contains(" | ");
      default -> inner.contains(" ");
    };
    return (apart ? "(" + inner + ")" : inner) + "[]";
  }

  // An object of its members, or of none.
  private String shape(
      List<ValueType.Member> members, Map<ValueType.OneOf, String> enumerations, String indent) {
    if (members.isEmpty()) {
      return "Record<string, never>";
    }
    var out = new StringBuilder("{\n");
    for (var member : members) {
      member(out, indent + INDENT, member, enumerations);
    }
    return out.append(indent).append('}').toString();
  }

  private String basic(ValueType.Basic basic) {
    return switch (basic) {
      case INTEGER, FLOAT -> NUMBER_TYPE;
      case BIG_INTEGER -> options.bigIntegers().syntax();
      case DECIMAL -> options.decimals().syntax();
      case TEXT, TIME -> STRING_TYPE;
      case BOOLEAN -> "boolean";
      case DATE, TIMESTAMP -> options.moments().syntax();
      case JSON -> "unknown";
      case BINARY -> "Uint8Array";
      case OBJECT_ID -> objectId();
      case NULL -> "null";
    };
  }

  // The id of a document: text, or the driver's class, imported or named by its module in place.
  private String objectId() {
    var type = options.objectIds().syntax();
    return options.export() || options.objectIds() == ObjectIds.STRING
        ? type
        : "import(\"mongodb\")." + type;
  }

  // The values as a union of their literals, never where there are none.
  private static String union(List<String> values) {
    if (values.isEmpty()) {
      return "never";
    }
    var joined = new StringBuilder();
    for (var value : values) {
      if (!joined.isEmpty()) {
        joined.append(" | ");
      }
      joined.append(literal(value));
    }
    return joined.toString();
  }

  /** The name as a property: as it is where it is an identifier, else quoted. */
  static String property(String name) {
    return identifier(name) ? name : literal(name);
  }

  /** Whether the name is an identifier of TypeScript, which a property need not quote. */
  static boolean identifier(String name) {
    if (name.isEmpty()) {
      return false;
    }
    int first = name.codePointAt(0);
    if (!Character.isLetter(first) && first != '$' && first != '_') {
      return false;
    }
    return name.codePoints()
        .skip(1)
        .allMatch(c -> Character.isLetterOrDigit(c) || c == '$' || c == '_');
  }

  /** The text as a literal of a string, in double quotes. */
  static String literal(String text) {
    var out = new StringBuilder(text.length() + 2).append('"');
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      switch (c) {
        case '"' -> out.append("\\\"");
        case '\\' -> out.append("\\\\");
        case '\n' -> out.append("\\n");
        case '\r' -> out.append("\\r");
        case '\t' -> out.append("\\t");
        default -> {
          if (c < 0x20 || c == 0x7f || c == LINE_SEPARATOR || c == PARAGRAPH_SEPARATOR) {
            out.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
          } else {
            out.append(c);
          }
        }
      }
    }
    return out.append('"').toString();
  }

  /**
   * The name in PascalCase: its words, apart where it has neither a letter nor a digit, each
   * begun in upper case and kept otherwise; the fallback where it has no word, and after an
   * underscore where it begins with a digit.
   */
  static String pascal(String name, String fallback) {
    var out = new StringBuilder();
    boolean start = true;
    for (var c : name.codePoints().toArray()) {
      if (!Character.isLetterOrDigit(c)) {
        start = true;
        continue;
      }
      out.appendCodePoint(start ? Character.toUpperCase(c) : c);
      start = false;
    }
    if (out.isEmpty()) {
      return fallback;
    }
    return Character.isDigit(out.codePointAt(0)) ? "_" + out : out.toString();
  }

  // The name, or with the lowest number from 2 that is not taken; taken from now on.
  private static String unique(String name, Set<String> taken) {
    var chosen = name;
    for (int n = 2; taken.contains(chosen); n++) {
      chosen = name + n;
    }
    taken.add(chosen);
    return chosen;
  }

  // The comment as JSDoc before what it is of, on one line where it fits on one.
  private static void doc(StringBuilder out, String indent, String comment) {
    var text = comment.strip().replace("*/", "*\\/");
    if (text.isEmpty()) {
      return;
    }
    var lines = text.split("\r\n|\r|\n", -1);
    if (lines.length == 1) {
      out.append(indent).append("/** ").append(text).append(" */\n");
      return;
    }
    out.append(indent).append("/**\n");
    for (var line : lines) {
      out.append(indent).append(" *");
      if (!line.isBlank()) {
        out.append(' ').append(line.stripTrailing());
      }
      out.append('\n');
    }
    out.append(indent).append(" */\n");
  }
}
