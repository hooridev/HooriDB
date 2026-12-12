package dev.hoori.db.core.types;

import dev.hoori.db.core.data.H2Rows;
import dev.hoori.db.core.types.ValueType.Basic;

/** Type declarations based on H2's DATA_TYPE_SQL. */
public final class H2Types extends TypesDialect {
  @Override
  public ValueType type(String type) {
    var name = H2Rows.base(type);
    return switch (H2Rows.kind(name)) {
      case INTEGER -> name.equals("BIGINT") ? Basic.BIG_INTEGER : Basic.INTEGER;
      case DECIMAL ->
        switch (name) {
          case "REAL", "DOUBLE PRECISION" -> Basic.FLOAT;
          default -> Basic.DECIMAL;
        };
      case BOOLEAN -> Basic.BOOLEAN;
      case DATE -> Basic.DATE;
      case TIME -> Basic.TIME;
      case DATE_TIME, DATE_TIME_ZONED -> Basic.TIMESTAMP;
      case BINARY -> Basic.BINARY;
      case JSON -> Basic.JSON;
      case TEXT -> Basic.TEXT;
      case OTHER ->
        switch (name) {
          case "UUID", "ENUM" -> Basic.TEXT;
          case String array
          when array.equals("ARRAY") && type.contains(" ARRAY") ->
            new ValueType.ArrayOf(type(type.substring(0, type.lastIndexOf(" ARRAY"))));
          default -> new ValueType.Unknown(type);
        };
    };
  }
}
