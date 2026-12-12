package dev.hoori.db.app;

import com.rethinkj.ui.kit.DataGrid;
import com.rethinkj.ui.kit.DataGrid.CellIcon;
import com.rethinkj.ui.kit.DataGrid.DataType;
import com.rethinkj.ui.kit.Format;
import com.rethinkj.ui.kit.Icon;
import com.rethinkj.ui.kit.Symbol;
import com.rethinkj.ui.kit.Theme;
import dev.hoori.db.core.catalog.Column;
import dev.hoori.db.core.connection.Settings;
import dev.hoori.db.core.data.Binary;
import dev.hoori.db.core.data.Cut;
import dev.hoori.db.core.data.Field;
import dev.hoori.db.core.data.Kind;
import dev.hoori.db.core.data.Missing;
import dev.hoori.db.core.data.Rows;
import java.math.BigDecimal;
import java.math.BigInteger;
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
import java.time.temporal.ChronoField;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Objects;
import java.util.function.IntFunction;

/**
 * How the values of a table show in its grid: as a database writes them, not as a locale would.
 * Numbers without grouping and with all their digits, dates and times in ISO 8601's form with their
 * seconds, a moment in the computer's time zone with the offset it has there at that moment, or as
 * the server gave it where Settings asks for database time, NULL as the grid's muted NULL, and a
 * field a document does not have as an empty cell.
 */
final class Cells {

  /** How many bytes of binary data a cell shows, in hex. */
  static final int PREVIEW = 8;

  // The kit's Format writes a time without its seconds where they are 0, which no database does;
  // the fraction as far as it has digits, as PostgreSQL writes it.
  private static final DateTimeFormatter TIME = new DateTimeFormatterBuilder()
      .appendPattern("HH:mm:ss")
      .appendFraction(ChronoField.NANO_OF_SECOND, 0, 9, true)
      .toFormatter();
  private static final DateTimeFormatter OFFSET = new DateTimeFormatterBuilder()
      .append(TIME)
      .appendOffset("+HH:mm:ss", "+00")
      .toFormatter();
  private static final DateTimeFormatter DATE_TIME = new DateTimeFormatterBuilder()
      .append(DateTimeFormatter.ISO_LOCAL_DATE)
      .appendLiteral(' ')
      .append(TIME)
      .toFormatter();
  private static final DateTimeFormatter DATE_TIME_OFFSET = new DateTimeFormatterBuilder()
      .append(DATE_TIME)
      .appendOffset("+HH:mm:ss", "+00")
      .toFormatter();
  // A moment as the grid's editor takes it back: the offset with its minutes (rethinkj/ui#510).
  private static final DateTimeFormatter DATE_TIME_FULL_OFFSET = new DateTimeFormatterBuilder()
      .append(DATE_TIME)
      .appendOffset("+HH:MM:ss", "+00:00")
      .toFormatter();
  private static final DateTimeFormatter ANY_OFFSET_TIME = new DateTimeFormatterBuilder()
      .append(DateTimeFormatter.ISO_LOCAL_TIME)
      .parseLenient()
      .appendOffset("+HH:MM:ss", "Z")
      .toFormatter(Locale.ROOT)
      .withResolverStyle(ResolverStyle.STRICT);
  private static final Format<OffsetDateTime> OFFSET_DATE_TIME =
      Format.offsetDateTime(0, Format.Offset.SHORT);
  private static final BigInteger MIN_LONG = BigInteger.valueOf(Long.MIN_VALUE);
  private static final BigInteger MAX_LONG = BigInteger.valueOf(Long.MAX_VALUE);

  private Cells() {}

  /**
   * How moments show and copy: in the zone, or, in database time, as the server gave them, with the
   * offset it wrote; the tooltip of a moment's cell shows the other form.
   */
  record Moments(ZoneId zone, boolean served) {

    /** As the state's settings ask. */
    static Moments of(State s) {
      return new Moments(s.zone, s.settings.momentTime() == Settings.MomentTime.DATABASE);
    }

    /** A moment as its cell shows it. */
    String text(OffsetDateTime moment) {
      return DATE_TIME_OFFSET.format(served ? moment : moment.atZoneSameInstant(zone));
    }

    /** A moment in the form its cell does not show; null for any other value. */
    String other(Object value) {
      if (!(value instanceof OffsetDateTime moment)) {
        return null;
      }
      return served
          ? "In " + zone.getId() + ": " + DATE_TIME_OFFSET.format(moment.atZoneSameInstant(zone))
          : "As the server gave it: " + DATE_TIME_OFFSET.format(moment);
    }
  }

  /**
   * The moments a grid shows now; its find, which does not notice that cells show otherwise at the
   * same rows, searches again where they showed otherwise before.
   */
  static Moments refreshed(DataGrid.Find find, Moments before, Moments now) {
    if (before != null && !before.equals(now)) {
      find.refresh();
    }
    return now;
  }

  /** What copying a NULL cell puts on the clipboard. */
  static String nullText(Settings.CopyNull copyNull) {
    return switch (copyNull) {
      case EMPTY -> "";
      case NULL -> "NULL";
      case BACKSLASH_N -> "\\N";
    };
  }

  /** The grid's kind of column for core's kind of values. */
  static DataType type(Kind kind) {
    return switch (kind) {
      case TEXT -> DataType.TEXT;
      case INTEGER -> DataType.INTEGER;
      case DECIMAL -> DataType.DECIMAL;
      case BOOLEAN -> DataType.BOOLEAN;
      case DATE -> DataType.DATE;
      case TIME -> DataType.TIME;
      case DATE_TIME, DATE_TIME_ZONED -> DataType.DATE_TIME;
      case BINARY -> DataType.BINARY;
      case JSON -> DataType.JSON;
      case OTHER -> DataType.OTHER;
    };
  }

  /** A column's first width, in rows' heights, by what its values usually take. */
  static float width(Kind kind) {
    return switch (kind) {
      case BOOLEAN -> 4;
      case INTEGER, DATE, TIME -> 5;
      case DECIMAL -> 6;
      case DATE_TIME, DATE_TIME_ZONED, BINARY -> 9;
      case TEXT, JSON, OTHER -> 10;
    };
  }

  private record Header(String name, String type, Kind kind, boolean key) {}

  /**
   * A grid column for a table column, initializing its width from the kind when not yet set by the
   * user.
   */
  static DataGrid.Column column(
      Column column,
      Kind kind,
      float[] widths,
      int index,
      IntFunction<Object> valueAt,
      Moments moments) {
    return column(
        new Header(column.name(), column.type(), kind, column.keyPosition() > 0),
        widths,
        index,
        valueAt,
        moments);
  }

  /**
   * A grid column for a query field, initializing its width from the kind when not yet set by the
   * user.
   */
  static DataGrid.Column column(
      Field field, float[] widths, int index, IntFunction<Object> valueAt, Moments moments) {
    return column(
        new Header(field.name(), field.type(), field.kind(), false),
        widths,
        index,
        valueAt,
        moments);
  }

  private static DataGrid.Column column(
      Header header, float[] widths, int index, IntFunction<Object> valueAt, Moments moments) {
    Theme t = Theme.CURRENT.get();
    var kind = header.kind();
    var type = kind == null ? DataType.OTHER : type(kind);
    if (widths[index] < 0 && kind != null) {
      widths[index] = width(kind) * t.size().control();
    }
    float w = widths[index] < 0 ? width(Kind.DECIMAL) * t.size().control() : widths[index];
    var column = new DataGrid.Column(
            header.name(), w, type, row -> cell(valueAt.apply(row), moments))
        .typeName(header.type())
        .sortable(false);
    if (header.key()) {
      column = column.icon(Symbol.KEY, Icon.Variant.WARNING);
    }
    if (kind == Kind.TEXT || kind == Kind.JSON || kind == Kind.OTHER) {
      column = column.cellIcon(row -> icon(valueAt.apply(row)));
    }
    if (kind == Kind.DATE_TIME_ZONED) {
      column = column.cellTooltip(row -> moments.other(valueAt.apply(row)));
    }
    return column;
  }

  /**
   * The text a grid cell shows: at most {@link Rows#LIMIT} code points of a string, so that
   * drawing and fitting columns stay fast while {@link #text} keeps the whole value.
   */
  static String cell(Object value, Moments moments) {
    return value instanceof String s ? preview(s) : text(value, moments);
  }

  /** Whether a cell's string value is shortened for display by {@link #cell}. */
  static boolean shortened(String text) {
    return text != null
        && text.length() > Rows.LIMIT
        && (text.length() > 2 * Rows.LIMIT || text.codePointCount(0, text.length()) > Rows.LIMIT);
  }

  /** A moment, as an edit of it is staged: in the zone, with an offset the grid's editor takes. */
  static String moment(OffsetDateTime value, ZoneId zone) {
    return DATE_TIME_FULL_OFFSET.format(value.atZoneSameInstant(zone));
  }

  /**
   * The text a valid edit is staged as: the original's where it parses to the original value, so
   * that the grid and core agree that nothing changed; a moment in the zone with its offset, also in
   * database time, as the server gave no text of it, and so that a later change of the zone does
   * not move it; else as typed.
   */
  static String staged(
      Field field, Object value, Object original, String text, Cells.Moments moments) {
    if (Objects.equals(value, original)) {
      return Cells.cell(value, moments);
    }
    return field.kind() == Kind.DATE_TIME_ZONED && value instanceof OffsetDateTime moment
        ? Cells.moment(moment, moments.zone())
        : text;
  }

  /** What {@link #parse} made of a cell's edited text: a core value, or an error message. */
  record Parsed(Object value, String error) {
    boolean valid() {
      return error == null;
    }

    static Parsed of(Object value) {
      return new Parsed(value, null);
    }

    static Parsed error(String message) {
      return new Parsed(null, message);
    }
  }

  /**
   * Parses a cell's edited text back into the Java type core expects for {@code field}'s kind, or
   * returns a user-facing error message. {@code text == null} stands for SQL NULL.
   */
  static Parsed parse(Field field, Column column, String text, Object original, ZoneId zone) {
    if (text == null) {
      return column.nullable() ? Parsed.of(null) : Parsed.error(Format.REQUIRED);
    }
    return switch (field.kind()) {
      case TEXT, JSON, OTHER -> Parsed.of(text);
      case INTEGER -> parseInteger(column, text);
      case DECIMAL -> parseDecimal(text, original);
      case BOOLEAN -> {
        var parsed = Format.BOOLEAN.parse(text);
        yield parsed.valid() ? Parsed.of(parsed.value()) : Parsed.error(parsed.error());
      }
      case DATE -> {
        var parsed = Format.DATE.parse(text);
        yield parsed.valid() ? Parsed.of(parsed.value()) : Parsed.error(parsed.error());
      }
      case TIME -> parseTime(text);
      case DATE_TIME -> {
        var parsed = Format.DATE_TIME.parse(text);
        yield parsed.valid()
            ? Parsed.of(parsed.value())
            : Parsed.error(
                "Expected a date and time without an offset, such as 2026-11-13 14:30:00");
      }
      case DATE_TIME_ZONED -> asRead(parseDateTimeZoned(text, zone), original);
      case BINARY -> Parsed.error("Binary values cannot be edited inline");
    };
  }

  private static Parsed parseInteger(Column column, String text) {
    var parsed = Format.BIG_INTEGER.parse(text);
    if (!parsed.valid()) {
      return Parsed.error(parsed.error());
    }
    var n = parsed.value();
    var type = column.type().toLowerCase(Locale.ROOT);
    boolean unsignedBigint = type.startsWith("bigint") && type.contains("unsigned");
    if (!unsignedBigint && n.compareTo(MIN_LONG) >= 0 && n.compareTo(MAX_LONG) <= 0) {
      return Parsed.of(n.longValueExact());
    }
    return Parsed.of(n);
  }

  private static Parsed parseDecimal(String text, Object original) {
    var parsed = Format.DECIMAL.parse(text);
    if (!parsed.valid()) {
      return Parsed.error(parsed.error());
    }
    var decimal = parsed.value();
    if (original instanceof Float) {
      float f = decimal.floatValue();
      if (Float.isFinite(f)) {
        return Parsed.of(f);
      }
    } else if (original instanceof Double) {
      double d = decimal.doubleValue();
      if (Double.isFinite(d)) {
        return Parsed.of(d);
      }
    }
    return Parsed.of(decimal);
  }

  private static Parsed parseTime(String text) {
    var local = Format.TIME.parse(text);
    if (local.valid()) {
      return Parsed.of(local.value());
    }
    try {
      return Parsed.of(OffsetTime.parse(text.strip(), ANY_OFFSET_TIME));
    } catch (DateTimeParseException _) {
      return Parsed.error(local.error());
    }
  }

  // The moment as it was read where the edit names it again, in whatever offset the server wrote
  // it, so that the grid and core agree that nothing changed.
  private static Parsed asRead(Parsed parsed, Object original) {
    return parsed.value() instanceof OffsetDateTime moment
            && original instanceof OffsetDateTime read
            && moment.isEqual(read)
        ? Parsed.of(read)
        : parsed;
  }

  private static Parsed parseDateTimeZoned(String text, ZoneId zone) {
    var offset = OFFSET_DATE_TIME.parse(text);
    if (offset.valid()) {
      return Parsed.of(offset.value().withOffsetSameInstant(ZoneOffset.UTC));
    }
    var local = Format.DATE_TIME.parse(text);
    if (local.valid()) {
      // A time the zone skips or repeats names no one moment.
      if (zone.getRules().getValidOffsets(local.value()).size() != 1) {
        return Parsed.error("This time is skipped or repeated in " + zone.getId()
            + "; add an offset such as" + " +01:00");
      }
      return Parsed.of(
          local.value().atZone(zone).toOffsetDateTime().withOffsetSameInstant(ZoneOffset.UTC));
    }
    return Parsed.error(offset.error());
  }

  // shortcut: the grid shapes a cell's whole text (rethinkj/ui#414); drop this once it bounds it.
  private static String preview(String text) {
    if (!shortened(text)) {
      return text;
    }
    return text.substring(0, text.offsetByCodePoints(0, Rows.LIMIT));
  }

  /**
   * The text of a value as core read it, or null for NULL and empty for a field a document does not
   * have; a moment as {@code moments} says. A value that its
   * kind's type could not hold came as the server's own text, which shows as it is.
   */
  static String text(Object value, Moments moments) {
    return switch (value) {
      case null -> null;
      case Missing.FIELD -> "";
      case String s -> s;
      case Cut c -> c.start();
      case Long n -> n.toString();
      case BigInteger n -> n.toString();
      case BigDecimal n -> Format.DECIMAL.text(n);
      case Double n -> floating(n, Double.toString(n));
      case Float n -> floating(n, Float.toString(n));
      case Boolean b -> Format.BOOLEAN.text(b);
      case LocalDate d -> Format.DATE.text(d);
      case LocalTime t -> TIME.format(t);
      case OffsetTime t -> OFFSET.format(t);
      case LocalDateTime d -> DATE_TIME.format(d);
      case OffsetDateTime d -> moments.text(d);
      case Binary b -> binary(b);
      default -> value.toString();
    };
  }

  /** The icon of a value that is cut short, which says how long it is; null for any other. */
  static CellIcon icon(Object value) {
    if (!(value instanceof Cut c)) {
      return null;
    }
    var of = c.length().isPresent() ? " of " + Format.BYTES.text(c.length().getAsLong()) : "";
    return CellIcon.before(Symbol.MORE_HORIZONTAL, Icon.Variant.WARNING)
        .tooltip("Cut short: the first " + Rows.LIMIT + " characters" + of);
  }

  /** The start in hex, and the size. */
  private static String binary(Binary b) {
    var bytes = b.bytes();
    int shown = Math.min(bytes.length, PREVIEW);
    return "0x" + HexFormat.of().formatHex(bytes, 0, shown) + (b.length() > shown ? "…" : "") + " ("
        + Format.BYTES.text(b.length()) + ")";
  }

  /**
   * A floating point number with the digits that tell it apart, as {@code toString} finds them,
   * written as PostgreSQL does: plain from 0.0001 to below 10^15, else with an exponent, {@code
   * 1e+20}.
   */
  private static String floating(double value, String shortest) {
    if (Double.isNaN(value)) {
      return "NaN";
    }
    if (Double.isInfinite(value)) {
      return value > 0 ? "Infinity" : "-Infinity";
    }
    var decimal = new BigDecimal(shortest).stripTrailingZeros();
    int exponent = decimal.precision() - decimal.scale() - 1;
    if (decimal.signum() == 0) {
      return Double.compare(value, 0.0) < 0 ? "-0" : "0";
    }
    if (exponent >= -4 && exponent < 15) {
      return decimal.toPlainString();
    }
    var digits = decimal.unscaledValue().abs().toString();
    return (decimal.signum() < 0 ? "-" : "")
        + digits.charAt(0)
        + (digits.length() > 1 ? "." + digits.substring(1) : "")
        + (exponent < 0 ? "e-" : "e+")
        + (Math.abs(exponent) < 10 ? "0" : "")
        + Math.abs(exponent);
  }
}
