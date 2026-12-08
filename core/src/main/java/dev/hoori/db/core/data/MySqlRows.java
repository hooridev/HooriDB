package dev.hoori.db.core.data;

import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;

/** How MySQL's tables and results are read, with MySQL Connector/J. */
public final class MySqlRows extends MySqlFamilyRows {

  public MySqlRows() {
    // Nothing to set up.
  }

  @Override
  String tabularExplain() {
    return "EXPLAIN FORMAT=TRADITIONAL ";
  }

  // Of a statement's result, MySQL Connector/J's getString() writes a time in its own way, and
  // its getBytes() gives the server's text.
  @Override
  Rows.Text raw() {
    return MySqlRows::ascii;
  }

  @Override
  Rows.Text dateTime() {
    return MySqlRows::ascii;
  }

  // A moment with its offset, which MySQL reads as the moment also in an hour that the session's
  // zone repeats, where it takes FROM_UNIXTIME()'s time for either of two.
  @Override
  String copiedLiteral(Object value) {
    return value instanceof OffsetDateTime ? literal(value) : super.copiedLiteral(value);
  }

  @Override
  boolean bitLikeTinyint() {
    return true;
  }

  private static String ascii(ResultSet rows, int index) throws SQLException {
    var bytes = rows.getBytes(index);
    return bytes == null ? null : new String(bytes, StandardCharsets.US_ASCII);
  }
}
