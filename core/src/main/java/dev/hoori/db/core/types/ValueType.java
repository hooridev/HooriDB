package dev.hoori.db.core.types;

import java.util.List;
import java.util.Objects;

/**
 * What a column's values are, whatever the language that declares them: what a provider's {@link
 * TypesDialect} makes of the type its server names, and what a {@link Generator} writes in its own
 * language. A type the dialect does not know is {@link Unknown}, never a guess.
 */
public sealed interface ValueType {

  /** A type of values that every language has a word for. */
  enum Basic implements ValueType {
    /** An integer that a double holds exactly, as of 32 bits and fewer. */
    INTEGER,
    /** An integer of 64 bits, which a double does not hold exactly. */
    BIG_INTEGER,
    /** A floating-point number. */
    FLOAT,
    /** An exact decimal number, as {@code numeric} and {@code decimal}. */
    DECIMAL,
    /** Text, also what a server gives as its text alone, as a UUID or an interval. */
    TEXT,
    BOOLEAN,
    /** A day of the calendar, without a time. */
    DATE,
    /** A moment: a day with its time, with or without a time zone. */
    TIMESTAMP,
    /** A time of day, or a duration where the server keeps one as a time. */
    TIME,
    /** A value of JSON, whose structure the column does not say. */
    JSON,
    /** Bytes. */
    BINARY
  }

  /** An array of values of the element's type. */
  record ArrayOf(ValueType element) implements ValueType {
    public ArrayOf {
      Objects.requireNonNull(element, "element");
    }
  }

  /**
   * One of the values of an enumeration, in their order.
   *
   * @param name the enumeration's own name where it is a type of the server's, as PostgreSQL's,
   *     whose declaration a language may write once; empty for one of a column alone, as MySQL's
   */
  record OneOf(String name, List<String> values) implements ValueType {
    public OneOf {
      Objects.requireNonNull(name, "name");
      values = List.copyOf(values);
    }
  }

  /**
   * A type the dialect does not know, as the server names it.
   *
   * @param type the name of the type, with its modifiers
   */
  record Unknown(String type) implements ValueType {
    public Unknown {
      Objects.requireNonNull(type, "type");
    }
  }
}
