package dev.hoori.db.core.sql;

import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.dialect.SyntaxDialect;
import java.util.List;
import java.util.Map;

/**
 * SQL data types offered by completion after {@code ::} or inside {@code CAST(… AS …)}, driven by
 * {@link SyntaxDialect#castTypes()}.
 */
public final class DataTypes {

  /** One SQL data type with its name and a concise one-line summary. */
  public record DataType(String name, String summary) {}

  private static final Map<String, String> SUMMARIES = Map.ofEntries(
      Map.entry("bigint", "64-bit signed integer."),
      Map.entry("bigserial", "Auto-incrementing 64-bit integer."),
      Map.entry("binary", "Fixed-length binary byte string."),
      Map.entry("boolean", "Logical true or false."),
      Map.entry("bytea", "Binary string (byte array)."),
      Map.entry("char", "Fixed-length character string."),
      Map.entry("cidr", "IPv4 or IPv6 network address."),
      Map.entry("date", "Calendar date (year, month, day)."),
      Map.entry("datetime", "Date and time (YYYY-MM-DD hh:mm:ss)."),
      Map.entry("decimal", "Exact fixed-point numeric value."),
      Map.entry("double", "Double-precision floating-point number."),
      Map.entry("double precision", "Double-precision floating-point number."),
      Map.entry("float", "Single-precision floating-point number."),
      Map.entry("inet", "IPv4 or IPv6 host address."),
      Map.entry("int", "Alias for integer (32-bit signed)."),
      Map.entry("integer", "32-bit signed integer."),
      Map.entry("interval", "Time span."),
      Map.entry("json", "JSON document."),
      Map.entry("jsonb", "Decomposed binary JSON data, indexable."),
      Map.entry("numeric", "Exact numeric value of selectable precision."),
      Map.entry("real", "Single-precision floating-point number."),
      Map.entry("regclass", "Object identifier referencing a relation."),
      Map.entry("serial", "Auto-incrementing 32-bit integer."),
      Map.entry("signed", "Signed 64-bit integer."),
      Map.entry("smallint", "16-bit signed integer."),
      Map.entry("text", "Variable-length character string."),
      Map.entry("time", "Time of day without time zone."),
      Map.entry("timestamp", "Date and time without time zone."),
      Map.entry("timestamptz", "Date and time with time zone."),
      Map.entry("timetz", "Time of day with time zone."),
      Map.entry("tsquery", "Full-text search query."),
      Map.entry("tsvector", "Full-text search document vector."),
      Map.entry("unsigned", "Unsigned 64-bit integer."),
      Map.entry("uuid", "Universally unique identifier."),
      Map.entry("varchar", "Variable-length character string with limit."),
      Map.entry("year", "Four-digit year value."));

  private DataTypes() {}

  /** Data types valid in type casts for {@code provider}, or standard SQL when null. */
  public static List<DataType> of(Provider provider) {
    return of(provider == null ? SyntaxDialect.STANDARD : provider.dialect().syntax());
  }

  /** Data types valid in type casts for {@code syntax}. */
  public static List<DataType> of(SyntaxDialect syntax) {
    return syntax.castTypes().stream()
        .map(name -> new DataType(name, SUMMARIES.getOrDefault(name, "SQL data type.")))
        .toList();
  }
}
