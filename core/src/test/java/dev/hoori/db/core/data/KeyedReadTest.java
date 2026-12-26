package dev.hoori.db.core.data;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.hoori.db.core.catalog.Column;
import dev.hoori.db.core.catalog.Database;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.query.QueryException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.OffsetDateTime;
import java.time.OffsetTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The order in which a keyed read gives keys, which a merge pairs them by. */
class KeyedReadTest {

  // As UTF-8's bytes go, where String.compareTo puts a character beyond U+FFFF before U+E000.
  @Test
  void textsGoByTheirCodePoints() {
    var texts = new ArrayList<>(List.of("😀", "", "é", "a", "B", "", "ab", "_"));
    texts.sort(KeyedRead::compare);
    assertEquals(List.of("", "B", "_", "a", "ab", "é", "", "😀"), texts);
  }

  @Test
  void numbersGoByTheirValueWhateverTheirType() {
    assertTrue(KeyedRead.compare(Long.MIN_VALUE, Long.MAX_VALUE) < 0);
    assertTrue(KeyedRead.compare(Long.MAX_VALUE, Long.MAX_VALUE - 1) > 0);
    assertEquals(0, KeyedRead.compare(new BigDecimal("1.0"), new BigDecimal("1.00")));
    assertEquals(0, KeyedRead.compare(1L, new BigDecimal("1.000")));
    assertEquals(0, KeyedRead.compare(0.5f, new BigDecimal("0.5")));
    assertTrue(KeyedRead.compare(new BigInteger("18446744073709551615"), Long.MAX_VALUE) > 0);
    assertTrue(KeyedRead.compare(-1L, 0.5) < 0);
    // NaN above all, as PostgreSQL orders it, and infinities beyond every number.
    assertTrue(KeyedRead.compare(Double.NaN, Double.POSITIVE_INFINITY) > 0);
    assertTrue(KeyedRead.compare(Double.POSITIVE_INFINITY, new BigDecimal("1e300")) > 0);
    assertTrue(KeyedRead.compare(Double.NEGATIVE_INFINITY, Long.MIN_VALUE) < 0);
    assertEquals(0, KeyedRead.compare(Double.NaN, Double.NaN));
    assertEquals(0, KeyedRead.compare(Double.POSITIVE_INFINITY, Float.POSITIVE_INFINITY));
    // A decimal beyond what a double holds is still finite, as PostgreSQL's numeric has both.
    assertTrue(KeyedRead.compare(new BigDecimal("1e400"), Double.POSITIVE_INFINITY) < 0);
    assertTrue(KeyedRead.compare(Double.POSITIVE_INFINITY, new BigDecimal("1e400")) > 0);
    assertTrue(KeyedRead.compare(new BigDecimal("-1e400"), Double.NEGATIVE_INFINITY) > 0);
    assertTrue(KeyedRead.compare(new BigDecimal("1e400"), new BigDecimal("1e401")) < 0);
  }

  // At the same time in UTC, the greater offset first, as PostgreSQL orders time with time zone.
  @Test
  void timesWithAnOffsetGoByTheirTimeInUtcThenTheGreaterOffsetFirst() {
    var times = new ArrayList<>(List.of(
        OffsetTime.parse("10:00Z"),
        OffsetTime.parse("11:00+01:00"),
        OffsetTime.parse("09:30Z"),
        OffsetTime.parse("12:00+02:00")));
    times.sort(KeyedRead::compare);
    assertEquals(
        List.of(
            OffsetTime.parse("09:30Z"),
            OffsetTime.parse("12:00+02:00"),
            OffsetTime.parse("11:00+01:00"),
            OffsetTime.parse("10:00Z")),
        times);
    assertEquals(
        0, KeyedRead.compare(OffsetTime.parse("11:00+01:00"), OffsetTime.parse("11:00+01:00")));
  }

  @Test
  void binaryDataGoesByItsBytesUnsigned() {
    var low = new Binary(new byte[] {0x01}, 1);
    var high = new Binary(new byte[] {(byte) 0xff}, 1);
    var longer = new Binary(new byte[] {0x01, 0x00}, 2);
    assertTrue(KeyedRead.compare(low, high) < 0);
    assertTrue(KeyedRead.compare(low, longer) < 0);
  }

  @Test
  void momentsGoByTheirInstant() {
    var at = OffsetDateTime.of(2024, 1, 2, 3, 4, 5, 0, ZoneOffset.UTC);
    assertEquals(0, KeyedRead.compare(at, at.withOffsetSameInstant(ZoneOffset.UTC)));
    // Whatever offset each server wrote it in.
    var written = at.withOffsetSameInstant(ZoneOffset.ofHours(5));
    assertEquals(0, KeyedRead.compare(at, written));
    assertTrue(dev.hoori.db.core.sync.Merge.same(at, written));
    assertTrue(KeyedRead.compare(written, at.plusNanos(1)) < 0);
    assertTrue(KeyedRead.compare(at, at.plusNanos(1)) < 0);
    assertTrue(KeyedRead.compare(false, true) < 0);
  }

  // A value of another type than its kind's, such as a zero date as the server writes it, still
  // has a place, which need not be the server's: a merge finds that out.
  @Test
  void valuesOfOtherTypesHaveAPlaceOfTheirOwn() {
    var date = java.time.LocalDate.of(2024, 1, 1);
    int by = KeyedRead.compare("0000-00-00", date);
    assertEquals(-Integer.signum(by), Integer.signum(KeyedRead.compare(date, "0000-00-00")));
    assertNotEquals(0, by);
  }

  // A condition is checked as a page's WHERE is, before the connection is used at all.
  @Test
  void aConditionThatWouldRunMoreIsRefusedUnsent() {
    var table = new Table(new Database("shop", false), "orders", Table.Kind.TABLE);
    var columns = List.of(new Column(table, "id", "integer", false, 1));
    for (var provider : List.of(Provider.POSTGRESQL, Provider.MYSQL, Provider.MARIADB)) {
      var refused = assertThrows(
          QueryException.class,
          () -> KeyedRead.of(
              null, provider, table, columns, List.of(0), "id = 1; DELETE FROM orders", true));
      assertEquals(QueryException.Failure.CLAUSE_REFUSED, refused.failure());
    }
  }
}
