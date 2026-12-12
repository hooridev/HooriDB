package dev.hoori.db.core.types;

import dev.hoori.db.core.data.SqliteRows;

/** Declarations from the file's declared column types. */
public final class SqliteTypes extends TypesDialect {
  @Override
  public ValueType type(String type) {
    if (type.isEmpty() || type.equalsIgnoreCase("ANY")) return new ValueType.Unknown(type);
    return switch (SqliteRows.kind(type)) {
      case INTEGER -> ValueType.Basic.BIG_INTEGER;
      case DECIMAL -> ValueType.Basic.FLOAT;
      case BINARY -> ValueType.Basic.BINARY;
      default -> ValueType.Basic.TEXT;
    };
  }
}
