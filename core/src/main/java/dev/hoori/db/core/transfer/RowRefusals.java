package dev.hoori.db.core.transfer;

import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.data.Inserts;
import dev.hoori.db.core.query.QueryException;
import dev.hoori.db.core.sql.Secrets;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;

/** Counts refused rows per table and contributes to the copy's bounded list of skipped rows. */
final class RowRefusals {
  // Consecutive refusals that can indicate a problem with the target itself, such as a full disk.
  static final int LIMIT = 10;
  private static final int KEY_LIMIT = 100;
  private final Transfer.Copy copy;
  private final Selection selection;
  private final Provider provider;
  private final List<Report.Skipped> listed;
  private long read;
  private long skipped;
  private String lastKind;
  private long lastIndex = -1;
  private int consecutive;

  RowRefusals(
      Transfer.Copy copy, Selection selection, Provider provider, List<Report.Skipped> listed) {
    this.copy = copy;
    this.selection = selection;
    this.provider = provider;
    this.listed = listed;
  }

  long addBatch(List<List<Object>> rows, List<Target.Refused> refused) throws QueryException {
    // When the whole batch has to roll back, none of its rows count as skipped.
    for (var row : refused) {
      check(read + row.index(), row);
    }
    for (var row : refused) {
      if (listed.size() >= Inserts.LISTED) {
        break;
      }
      listed.add(new Report.Skipped(
          copy,
          read + row.index() + 1,
          key(rows.get(row.index())),
          Secrets.masked(row.message(), provider)));
    }
    read += rows.size();
    skipped += refused.size();
    return skipped;
  }

  private void check(long index, Target.Refused row) throws QueryException {
    consecutive = row.kind() != null && row.kind().equals(lastKind) && index == lastIndex + 1
        ? consecutive + 1
        : 1;
    lastKind = row.kind();
    lastIndex = index;
    if (lastKind != null && consecutive >= LIMIT) {
      throw QueryException.of(
          QueryException.Failure.OTHER,
          String.format(
              Locale.ROOT,
              "The target refused %,d rows one after another for the same reason, which is not"
                  + " theirs: %s",
              consecutive,
              Secrets.masked(row.message(), provider)));
    }
  }

  // The values of the row's key, as name = value, joined by commas; empty without a key.
  private String key(List<Object> row) {
    var parts = new ArrayList<String>();
    for (var column : selection.key()) {
      for (var i = 0; i < selection.columns().size(); i++) {
        if (selection.columns().get(i).name().equals(column.name())) {
          parts.add(column.name() + " = " + display(row.get(i)));
        }
      }
    }
    return String.join(", ", parts);
  }

  // A value of a key as a person reads it, a long one cut short.
  private static String display(Object value) {
    var text = switch (value) {
      case null -> "NULL";
      case byte[] bytes -> {
        int length = Math.min(bytes.length, (KEY_LIMIT - 2) / 2);
        yield "0x" + HexFormat.of().formatHex(bytes, 0, length)
            + (length < bytes.length ? "…" : "");
      }
      case BigDecimal number -> number.toPlainString();
      default -> value.toString();
    };
    return text.length() > KEY_LIMIT ? text.substring(0, KEY_LIMIT) + "…" : text;
  }
}
