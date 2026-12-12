package dev.hoori.db.core.data;

/**
 * A column of a page or of a statement's result.
 *
 * @param type the type as the server names it, as the catalog read it; of a statement's result,
 *     as the driver names it
 * @param origin the table column the field was read from, where known for a statement's result;
 *     null for an expression, a system column, or a table page
 * @param nondeterministic whether the table column's collation is nondeterministic, as the catalog
 *     read it; false for a statement's result
 */
public record Field(String name, String type, Kind kind, Origin origin, boolean nondeterministic) {

  /** Whether a value was read in full, including a known SQL NULL. */
  public static boolean whole(Object value) {
    return value != Missing.FIELD
        && !(value instanceof Cut)
        && !(value instanceof Binary binary && binary.cut());
  }

  public Field(String name, String type, Kind kind) {
    this(name, type, kind, null);
  }

  public Field(String name, String type, Kind kind, Origin origin) {
    this(name, type, kind, origin, false);
  }
}
