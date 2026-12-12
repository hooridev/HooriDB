package dev.hoori.db.core.data;

import dev.hoori.db.core.query.QueryException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.OffsetTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

/** Converts text to typed values. Filters require a match and imports allow server conversions. */
final class InputValues {
  private InputValues() {}

  private static final DateTimeFormatter ANY_OFFSET_TIME = new DateTimeFormatterBuilder()
      .append(DateTimeFormatter.ISO_LOCAL_TIME)
      .parseLenient()
      .appendOffset("+HH:MM:ss", "Z")
      .toFormatter(Locale.ROOT)
      .withResolverStyle(ResolverStyle.STRICT);
  private static final DateTimeFormatter ANY_OFFSET_DATE_TIME = new DateTimeFormatterBuilder()
      .append(DateTimeFormatter.ISO_LOCAL_DATE)
      .appendLiteral('T')
      .append(ANY_OFFSET_TIME)
      .toFormatter(Locale.ROOT)
      .withResolverStyle(ResolverStyle.STRICT);
  private static final Pattern FILTER_INTEGER = Pattern.compile("[+-]?\\d+");
  private static final Pattern FILTER_DECIMAL =
      Pattern.compile("[+-]?(?:\\d+(?:\\.\\d*)?|\\.\\d+)(?:[eE][+-]?\\d+)?");

  private static final DateTimeFormatter LOCAL = new DateTimeFormatterBuilder()
      .append(DateTimeFormatter.ISO_LOCAL_DATE)
      .optionalStart()
      .appendLiteral('T')
      .optionalEnd()
      .optionalStart()
      .appendLiteral(' ')
      .optionalEnd()
      .append(DateTimeFormatter.ISO_LOCAL_TIME)
      .toFormatter(Locale.ROOT)
      .withResolverStyle(ResolverStyle.STRICT);
  private static final DateTimeFormatter MOMENT = new DateTimeFormatterBuilder()
      .append(LOCAL)
      .parseLenient()
      .appendOffset("+HH:MM:ss", "Z")
      .toFormatter(Locale.ROOT)
      .withResolverStyle(ResolverStyle.STRICT);

  static Object forFilter(Field field, String raw, ZoneId zone) throws QueryException {
    var name = field.name();
    return switch (field.kind()) {
      case TEXT -> raw;
      case INTEGER -> {
        var s = raw.strip();
        if (!FILTER_INTEGER.matcher(s).matches()) {
          throw refused(name, "expects a whole number: " + raw);
        }
        yield new BigInteger(s);
      }
      case DECIMAL -> {
        var s = raw.strip();
        if (s.length() > 100 || !FILTER_DECIMAL.matcher(s).matches()) {
          throw refused(name, "expects a decimal number: " + raw);
        }
        try {
          var decimal = new BigDecimal(s);
          if (Math.abs(decimal.scale()) > 1000) {
            throw refused(name, "number exponent is too large: " + raw);
          }
          yield decimal;
        } catch (NumberFormatException _) {
          throw refused(name, "expects a decimal number: " + raw);
        }
      }
      case BOOLEAN -> parseBoolean(name, raw);
      case DATE -> {
        try {
          yield LocalDate.parse(raw.strip());
        } catch (DateTimeParseException _) {
          throw refused(name, "expects a date (YYYY-MM-DD): " + raw);
        }
      }
      case TIME -> parseFilterTime(name, raw);
      case DATE_TIME -> parseFilterDateTime(name, raw);
      case DATE_TIME_ZONED -> parseMoment(name, raw, zone);
      case BINARY, JSON, OTHER -> throw refused(name, "cannot be filtered");
    };
  }

  private static Object parseFilterTime(String name, String raw) throws QueryException {
    var s = raw.strip();
    try {
      return LocalTime.parse(s);
    } catch (DateTimeParseException _) {
      // A time with a UTC offset has a different Java type.
    }
    try {
      return OffsetTime.parse(s, ANY_OFFSET_TIME);
    } catch (DateTimeParseException _) {
      throw refused(name, "expects a time (HH:MM:SS): " + raw);
    }
  }

  private static LocalDateTime parseFilterDateTime(String name, String raw) throws QueryException {
    var s = raw.strip();
    try {
      return LocalDateTime.parse(s.replace(' ', 'T'));
    } catch (DateTimeParseException _) {
      // A date on its own means midnight.
    }
    try {
      return LocalDate.parse(s).atStartOfDay();
    } catch (DateTimeParseException _) {
      throw refused(name, "expects a date and time without an offset: " + raw);
    }
  }

  private static Optional<Boolean> booleanValue(String raw) {
    return switch (raw.strip().toLowerCase(Locale.ROOT)) {
      case "true", "t", "1", "yes", "y", "on" -> Optional.of(true);
      case "false", "f", "0", "no", "n", "off" -> Optional.of(false);
      default -> Optional.empty();
    };
  }

  static Boolean parseBoolean(String name, String raw) throws QueryException {
    return booleanValue(raw).orElseThrow(() -> refused(name, "expects true or false: " + raw));
  }

  static OffsetDateTime parseMoment(String name, String raw, ZoneId zone) throws QueryException {
    var s = raw.strip();
    var iso = s.replace(' ', 'T');
    try {
      return OffsetDateTime.parse(iso, ANY_OFFSET_DATE_TIME).withOffsetSameInstant(ZoneOffset.UTC);
    } catch (DateTimeParseException _) {
      // Try without offset, in the user's zone.
    }
    try {
      var local = LocalDateTime.parse(iso);
      if (zone.getRules().getValidOffsets(local).size() != 1) {
        throw refused("Time on " + name + " is skipped or repeated in " + zone.getId()
            + "; add an offset such as +01:00");
      }
      return local.atZone(zone).toOffsetDateTime().withOffsetSameInstant(ZoneOffset.UTC);
    } catch (DateTimeParseException _) {
      // Try date-only at start of day in the user's zone.
    }
    try {
      return LocalDate.parse(s)
          .atStartOfDay(zone)
          .toOffsetDateTime()
          .withOffsetSameInstant(ZoneOffset.UTC);
    } catch (DateTimeParseException _) {
      throw refused(name, "expects a date and time: " + raw);
    }
  }

  static QueryException refused(String detail) {
    return QueryException.of(QueryException.Failure.CLAUSE_REFUSED, detail);
  }

  static QueryException refused(String column, String detail) {
    return refused("Column " + column + " " + detail);
  }
  /** Keep unfamiliar file values as text for the server to convert or reject. */
  static Object fromFile(Kind kind, String text) {
    if (text == null) {
      return null;
    }
    try {
      return switch (kind) {
        case DATE_TIME_ZONED ->
          OffsetDateTime.parse(text.strip(), MOMENT).withOffsetSameInstant(ZoneOffset.UTC);
        case DATE_TIME -> LocalDateTime.parse(text.strip(), LOCAL);
        case BOOLEAN -> {
          var truth = booleanValue(text);
          yield truth.isPresent() ? truth.get() : text.strip();
        }
        case BINARY -> bytes(text.strip());
        case TEXT, INTEGER, DECIMAL, DATE, TIME, JSON, OTHER -> text;
      };
    } catch (DateTimeException | IllegalArgumentException _) {
      return text;
    }
  }

  private static Binary bytes(String text) {
    var hex = text.startsWith("\\x") || text.startsWith("0x") || text.startsWith("0X")
        ? text.substring(2)
        : text;
    var bytes = HexFormat.of().parseHex(hex);
    return new Binary(bytes, bytes.length);
  }
}
