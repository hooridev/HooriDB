package dev.hoori.db.core.sql;

import dev.hoori.db.core.connection.Provider;
import java.util.List;

/**
 * Common SQL data types offered by completion after {@code ::} or inside {@code CAST(… AS …)},
 * filtered by database provider.
 */
public final class DataTypes {

  /** One SQL data type with its name and a concise one-line summary. */
  public record DataType(String name, String summary) {}

  private static final List<DataType> STANDARD = List.of(
      dt("bigint", "64-bit signed integer."),
      dt("boolean", "Logical true or false."),
      dt("char", "Fixed-length character string."),
      dt("date", "Calendar date (year, month, day)."),
      dt("decimal", "Exact fixed-point numeric value."),
      dt("double precision", "Double-precision floating-point number."),
      dt("integer", "32-bit signed integer."),
      dt("numeric", "Exact numeric value of selectable precision."),
      dt("real", "Single-precision floating-point number."),
      dt("smallint", "16-bit signed integer."),
      dt("text", "Variable-length character string."),
      dt("time", "Time of day without time zone."),
      dt("timestamp", "Date and time without time zone."),
      dt("varchar", "Variable-length character string with limit."));

  private static final List<DataType> POSTGRESQL = concat(
      STANDARD,
      List.of(
          dt("bigserial", "Auto-incrementing 64-bit integer."),
          dt("bytea", "Binary string (byte array)."),
          dt("cidr", "IPv4 or IPv6 network address."),
          dt("inet", "IPv4 or IPv6 host address."),
          dt("int", "Alias for integer (32-bit signed)."),
          dt("interval", "Time span."),
          dt("json", "Textual JSON data."),
          dt("jsonb", "Decomposed binary JSON data, indexable."),
          dt("regclass", "Object identifier referencing a relation."),
          dt("serial", "Auto-incrementing 32-bit integer."),
          dt("timestamptz", "Date and time with time zone."),
          dt("timetz", "Time of day with time zone."),
          dt("tsquery", "Full-text search query."),
          dt("tsvector", "Full-text search document vector."),
          dt("uuid", "Universally unique identifier.")));

  private static final List<DataType> MYSQL_FAMILY = List.of(
      dt("bigint", "64-bit signed integer."),
      dt("binary", "Fixed-length binary byte string."),
      dt("boolean", "Alias for tinyint(1)."),
      dt("char", "Fixed-length character string."),
      dt("date", "Calendar date (YYYY-MM-DD)."),
      dt("datetime", "Date and time (YYYY-MM-DD hh:mm:ss)."),
      dt("decimal", "Exact fixed-point numeric value."),
      dt("double", "Double-precision floating-point number."),
      dt("float", "Single-precision floating-point number."),
      dt("int", "32-bit signed integer."),
      dt("json", "JSON document."),
      dt("mediumint", "24-bit signed integer."),
      dt("signed", "Signed 64-bit integer (used in CAST)."),
      dt("smallint", "16-bit signed integer."),
      dt("text", "Variable-length text up to 65,535 bytes."),
      dt("time", "Time of day or elapsed time."),
      dt("timestamp", "UTC timestamp."),
      dt("tinyint", "8-bit signed integer."),
      dt("unsigned", "Unsigned 64-bit integer (used in CAST)."),
      dt("varbinary", "Variable-length binary byte string."),
      dt("varchar", "Variable-length character string with limit."));

  private DataTypes() {}

  /** Data types available on {@code provider}, or the standard subset when null. */
  public static List<DataType> of(Provider provider) {
    if (provider == null) {
      return STANDARD;
    }
    return switch (provider) {
      case POSTGRESQL -> POSTGRESQL;
      case MYSQL, MARIADB -> MYSQL_FAMILY;
      default -> STANDARD;
    };
  }

  private static DataType dt(String name, String summary) {
    return new DataType(name, summary);
  }

  private static List<DataType> concat(List<DataType> a, List<DataType> b) {
    var all = new java.util.ArrayList<DataType>(a.size() + b.size());
    all.addAll(a);
    all.addAll(b);
    return List.copyOf(all);
  }
}
