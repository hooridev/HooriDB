package dev.hoori.db.core.sql;

import dev.hoori.db.core.connection.Provider;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Common SQL functions offered by completion, with signatures and short summaries, filtered by
 * database provider.
 */
public final class Functions {

  private static final String IF_NULL = "ifnull";
  private static final String LENGTH = "length";
  private static final Pattern PARAM_NAME = Pattern.compile("[A-Za-z_]\\w*");

  /** One SQL function with its display name, parameter signature, and one-line summary. */
  public record Function(String name, String signature, String summary) {}

  private static final List<Function> COMMON = List.of(
      // Aggregates
      fn("count", "count(* | expr)", "Counts rows or non-null values."),
      fn("sum", "sum(expr)", "Sum of non-null numeric values."),
      fn("avg", "avg(expr)", "Average of non-null numeric values."),
      fn("min", "min(expr)", "Smallest non-null value."),
      fn("max", "max(expr)", "Largest non-null value."),
      // Window functions
      fn("row_number", "row_number() OVER (…)", "Sequential row number within each partition."),
      fn("rank", "rank() OVER (…)", "Rank within partition, leaving gaps on ties."),
      fn("dense_rank", "dense_rank() OVER (…)", "Rank within partition without gaps on ties."),
      fn("lag", "lag(expr [, offset [, default]]) OVER (…)", "Value from a preceding row."),
      fn("lead", "lead(expr [, offset [, default]]) OVER (…)", "Value from a following row."),
      fn("first_value", "first_value(expr) OVER (…)", "First value in the window frame."),
      fn("last_value", "last_value(expr) OVER (…)", "Last value in the window frame."),
      fn("ntile", "ntile(n) OVER (…)", "Divides ordered rows into n roughly equal buckets."),
      // Null / conditional
      fn("coalesce", "coalesce(a, b, …)", "Returns the first non-null argument."),
      fn("nullif", "nullif(a, b)", "Returns NULL if a equals b, otherwise a."),
      fn("greatest", "greatest(a, b, …)", "Largest value among the arguments."),
      fn("least", "least(a, b, …)", "Smallest value among the arguments."),
      // Date / time
      fn("now", "now()", "Current date and time of the transaction or statement."),
      fn("extract", "extract(field FROM source)", "Extracts a subfield (year, month, day, …)."),
      // String
      fn("concat", "concat(a, b, …)", "Concatenates text representations of all arguments."),
      fn("concat_ws", "concat_ws(sep, a, b, …)", "Concatenates non-null arguments with separator."),
      fn("lower", "lower(text)", "Converts text to lower case."),
      fn("upper", "upper(text)", "Converts text to upper case."),
      fn("trim", "trim(text)", "Removes leading and trailing whitespace."),
      fn(
          LENGTH,
          "length(text)",
          "Length of text: characters on PostgreSQL and H2, bytes on MariaDB and MySQL (char_length counts"
              + " characters)."),
      fn("substring", "substring(text, start [, len])", "Extracts a substring."),
      fn("replace", "replace(text, from, to)", "Replaces all occurrences of a substring."),
      fn("left", "left(text, n)", "First n characters of text."),
      fn("right", "right(text, n)", "Last n characters of text."),
      // Math / conversion
      fn("round", "round(value [, scale])", "Rounds a number to the nearest integer or scale."),
      fn("floor", "floor(value)", "Largest integer less than or equal to value."),
      fn("ceil", "ceil(value)", "Smallest integer greater than or equal to value."),
      fn("abs", "abs(value)", "Absolute value."),
      fn("cast", "cast(expr AS type)", "Converts an expression to another data type."));

  private static final List<Function> POSTGRESQL = concat(
      COMMON,
      List.of(
          fn("string_agg", "string_agg(expr, delimiter)", "Concatenates values with a delimiter."),
          fn("array_agg", "array_agg(expr)", "Collects input values into an array."),
          fn("json_agg", "json_agg(expr)", "Aggregates values as a JSON array."),
          fn("jsonb_agg", "jsonb_agg(expr)", "Aggregates values as a JSONB array."),
          fn("jsonb_build_object", "jsonb_build_object(k, v, …)", "Builds a JSONB object."),
          fn(
              "jsonb_extract_path_text",
              "jsonb_extract_path_text(target, path…)",
              "Extracts a JSONB field at the path as text."),
          fn(
              "jsonb_array_elements",
              "jsonb_array_elements(jsonb)",
              "Expands a JSONB array into a set of rows."),
          fn("date_trunc", "date_trunc(field, source)", "Truncates a timestamp to precision."),
          fn("age", "age(ts1 [, ts2])", "Interval between two timestamps or current date."),
          fn("to_char", "to_char(value, format)", "Formats a timestamp or number as text."),
          fn("split_part", "split_part(text, delimiter, n)", "Returns the n-th split part."),
          fn(
              "regexp_replace",
              "regexp_replace(text, pattern, replacement)",
              "Replaces matches of a regular expression."),
          fn("generate_series", "generate_series(start, stop [, step])", "Generates a series.")));

  private static final List<Function> MYSQL_FAMILY = concat(
      COMMON,
      List.of(
          fn("group_concat", "group_concat(expr)", "Concatenates group values into one string."),
          fn(IF_NULL, "ifnull(a, b)", "Returns a if not null, otherwise b."),
          fn(
              "if",
              "if(cond, then_val, else_val)",
              "Returns then_val if cond is true, else else_val."),
          fn("json_arrayagg", "json_arrayagg(expr)", "Aggregates values as a JSON array."),
          fn("json_object", "json_object(k, v, …)", "Builds a JSON object from key-value pairs."),
          fn("json_extract", "json_extract(doc, path)", "Extracts data from a JSON document."),
          fn("date_format", "date_format(date, format)", "Formats a date/time value as text."),
          fn("datediff", "datediff(date1, date2)", "Number of days between two dates."),
          fn("date_add", "date_add(date, INTERVAL expr unit)", "Adds a time interval to a date."),
          fn(
              "timestampdiff",
              "timestampdiff(unit, datetime1, datetime2)",
              "Difference between two timestamps in the given unit."),
          fn(
              "regexp_replace",
              "regexp_replace(text, pattern, replacement)",
              "Replaces matches of a regular expression.")));

  private static final List<Function> H2 = concat(
      COMMON,
      List.of(
          fn("h2version", "h2version()", "Returns the H2 version."),
          fn("random_uuid", "random_uuid()", "Generates a random UUID."),
          fn("system_range", "system_range(start, end [, step])", "Generates a table of integers."),
          fn("dateadd", "dateadd(unit, amount, date)", "Adds an interval to a date or time."),
          fn("datediff", "datediff(unit, start, end)", "Counts unit boundaries between two times."),
          fn("formatdatetime", "formatdatetime(date, pattern)", "Formats a date or time."),
          fn("parsedatetime", "parsedatetime(text, pattern)", "Parses a date or time."),
          fn(IF_NULL, "ifnull(value, fallback)", "Returns the fallback for NULL."),
          fn("array_agg", "array_agg(expr)", "Collects input values into an array."),
          fn("listagg", "listagg(expr [, separator])", "Joins non-null values."),
          fn("regexp_like", "regexp_like(text, pattern [, flags])", "Tests a regular expression."),
          fn("csvread", "csvread(file [, columns [, options]])", "Reads a CSV file as a table.")));

  private static final List<Function> SQLITE = concat(
      COMMON.stream()
          .filter(
              f -> !java.util.Set.of("now", "extract", "least", "greatest", "left", "right", LENGTH)
                  .contains(f.name()))
          .toList(),
      List.of(
          fn(LENGTH, "length(value)", "Counts characters in text or bytes in a blob."),
          fn("group_concat", "group_concat(expr [, separator])", "Joins non-null values."),
          fn(IF_NULL, "ifnull(value, fallback)", "Returns the fallback for NULL."),
          fn("iif", "iif(test, yes, no)", "Chooses a value by a condition."),
          fn("date", "date(value, …)", "Formats a date."),
          fn("datetime", "datetime(value, …)", "Formats a date and time."),
          fn("strftime", "strftime(format, value, …)", "Formats a time value."),
          fn("julianday", "julianday(value, …)", "Returns the Julian day number."),
          fn("unixepoch", "unixepoch(value, …)", "Returns seconds since the Unix epoch."),
          fn("substr", "substr(value, start [, length])", "Extracts part of a string or blob."),
          fn("instr", "instr(value, part)", "Finds the position of a substring."),
          fn("typeof", "typeof(value)", "Returns the storage class."),
          fn("hex", "hex(value)", "Formats bytes as hexadecimal."),
          fn("json_extract", "json_extract(value, path, …)", "Reads JSON at a path."),
          fn("json_each", "json_each(value)", "Lists the children of a JSON value."),
          fn("last_insert_rowid", "last_insert_rowid()", "Returns the last inserted rowid."),
          fn("changes", "changes()", "Counts rows changed by the last write."),
          fn("sqlite_version", "sqlite_version()", "Returns the SQLite version.")));

  private Functions() {}

  /** Functions available on {@code provider}, or the standard subset when null. */
  public static List<Function> of(Provider provider) {
    if (provider == null) {
      return COMMON;
    }
    return switch (provider) {
      case POSTGRESQL -> POSTGRESQL;
      case SQLITE -> SQLITE;
      case H2 -> H2;
      case MYSQL, MARIADB -> MYSQL_FAMILY;
      default -> COMMON;
    };
  }

  /**
   * Positional parameter names for a known built-in function on {@code provider}, or empty for
   * unknown, variadic, or special-syntax functions.
   */
  public static List<String> parameterNames(Provider provider, String name) {
    for (var fn : of(provider)) {
      if (fn.name().equalsIgnoreCase(name)) {
        return parseParameters(fn.signature());
      }
    }
    return List.of();
  }

  private static List<String> parseParameters(String signature) {
    int open = signature.indexOf('(');
    int close = signature.indexOf(')', open + 1);
    if (open < 0 || close <= open + 1) {
      return List.of();
    }
    var inside = signature.substring(open + 1, close);
    if (inside.contains("…")
        || inside.contains("|")
        || inside.contains(" AS ")
        || inside.contains(" FROM ")) {
      return List.of();
    }
    var cleaned = inside.replace("[", "").replace("]", "");
    var parts = cleaned.split(",");
    var names = new ArrayList<String>(parts.length);
    for (var part : parts) {
      var trimmed = part.trim();
      if (!PARAM_NAME.matcher(trimmed).matches()) {
        return List.of();
      }
      names.add(trimmed);
    }
    return List.copyOf(names);
  }

  private static Function fn(String name, String signature, String summary) {
    return new Function(name, signature, summary);
  }

  private static List<Function> concat(List<Function> a, List<Function> b) {
    var all = new ArrayList<Function>(a.size() + b.size());
    all.addAll(a);
    all.addAll(b);
    return List.copyOf(all);
  }
}
