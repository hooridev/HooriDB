package dev.hoori.db.core.nullability;

import dev.hoori.db.core.data.Rows;
import dev.hoori.db.core.definition.Sql;
import dev.hoori.db.core.query.QueryException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.StringJoiner;

/** The evidence collected as one table progresses from its catalog metadata to its remaining rows. */
final class TableCheck {
  // Each EXISTS may need a plan for every partition. A timeout also costs the entire batch.
  private static final int INDEX_BATCH_SIZE = 4;

  // Leave room for the rest of the projection on servers with a target-list limit.
  private static final int CHUNK_SIZE = 500;

  private final Sql sql;
  private final TableCandidate candidate;
  private final CheckOptions options;
  private final String qualified;
  private final Map<String, Verdict> verdicts = new HashMap<>();

  TableCheck(Sql sql, TableCandidate candidate, CheckOptions options) {
    this.sql = sql;
    this.candidate = candidate;
    this.options = options;
    this.qualified = Rows.qualified(sql.provider(), candidate.table());
  }

  TableOutcome run() throws QueryException {
    try {
      var open = checkIndexed(settleFromMetadata());
      if (options.probeLimit() > 0) {
        open = count(open, options.probeLimit());
      }
      count(open, 0);
      return outcome(Optional.empty());
    } catch (QueryException e) {
      if (Nullability.isTimeout(sql.provider(), e)) {
        settleRemaining(new Verdict.NotChecked(Verdict.NotChecked.Reason.TIMED_OUT, e.detail()));
        return outcome(Optional.of(timeoutMessage()));
      }
      if (NullabilityDialect.fatal(e)) {
        throw e;
      }
      settleRemaining(new Verdict.NotChecked(Verdict.NotChecked.Reason.FAILED, e.detail()));
      return outcome(Optional.of(e.detail()));
    }
  }

  private List<ColumnInfo> settleFromMetadata() {
    var open = new ArrayList<ColumnInfo>();
    for (var column : candidate.columns()) {
      if (column.blockedByForeignKey()) {
        verdicts.put(column.name(), new Verdict.BlockedByForeignKey());
      } else if (!options.ignoreStatistics()
          && !column.hasUsableIndex()
          && column.statsNulls().isPresent()) {
        // An index answers exactly and at once, where statistics may be stale.
        verdicts.put(
            column.name(),
            new Verdict.HasNulls(
                Verdict.HasNulls.Evidence.STATISTICS,
                OptionalLong.empty(),
                column.statsNulls().get().analyzedAt()));
      } else {
        open.add(column);
      }
    }
    return open;
  }

  private List<ColumnInfo> checkIndexed(List<ColumnInfo> open) throws QueryException {
    var indexed = new ArrayList<ColumnInfo>();
    var unindexed = new ArrayList<ColumnInfo>();
    for (var column : open) {
      if (column.hasUsableIndex()) {
        indexed.add(column);
      } else {
        unindexed.add(column);
      }
    }
    if (indexed.isEmpty()) {
      return unindexed;
    }
    var rows = query("SELECT EXISTS (SELECT 1 FROM " + qualified + ")", rs -> rs.getBoolean(1));
    if (rows.isEmpty() || !rows.getFirst()) {
      settleRemaining(new Verdict.EmptyTable());
      return List.of();
    }
    for (int start = 0; start < indexed.size(); start += INDEX_BATCH_SIZE) {
      checkIndexBatch(indexed.subList(start, Math.min(start + INDEX_BATCH_SIZE, indexed.size())));
    }
    return unindexed;
  }

  private void checkIndexBatch(List<ColumnInfo> batch) throws QueryException {
    var statement = new StringJoiner(", ", "SELECT ", "");
    for (var column : batch) {
      var name = sql.quote(column.name());
      statement.add("EXISTS (SELECT 1 FROM " + qualified + " WHERE " + name + " IS NULL)");
    }
    var rows = query(statement.toString(), rs -> {
      var found = new HashMap<String, Verdict>();
      for (int i = 0; i < batch.size(); i++) {
        found.put(batch.get(i).name(), indexVerdict(rs.getBoolean(i + 1)));
      }
      return found;
    });
    rows.forEach(verdicts::putAll);
  }

  private static Verdict indexVerdict(boolean hasNull) {
    return hasNull
        ? new Verdict.HasNulls(
            Verdict.HasNulls.Evidence.INDEX, OptionalLong.empty(), Optional.empty())
        : new Verdict.CouldBeNotNull(Verdict.CouldBeNotNull.Source.INDEX, OptionalLong.empty());
  }

  /** With a limit, return just the columns that still need a full count. Zero reads every row. */
  private List<ColumnInfo> count(List<ColumnInfo> open, int limit) throws QueryException {
    if (open.isEmpty()) {
      return open;
    }
    var remaining = new ArrayList<ColumnInfo>();
    for (int start = 0; start < open.size(); start += CHUNK_SIZE) {
      var chunk = open.subList(start, Math.min(start + CHUNK_SIZE, open.size()));
      var statement = limit == 0
          ? Nullability.scanQuery(sql.provider(), qualified, chunk)
          : Nullability.probeQuery(sql.provider(), qualified, chunk, limit);
      var counts = queryCounts(statement, chunk.size());
      if (counts[0] == 0) {
        settleRemaining(new Verdict.EmptyTable());
        return List.of();
      }
      collect(chunk, counts, limit == 0 || counts[0] < limit, remaining);
    }
    return remaining;
  }

  private void collect(
      List<ColumnInfo> chunk, long[] counts, boolean complete, List<ColumnInfo> remaining) {
    long total = counts[0];
    for (int i = 0; i < chunk.size(); i++) {
      long nulls = total - counts[i + 1];
      var column = chunk.get(i);
      if (complete) {
        verdicts.put(column.name(), scanVerdict(total, nulls));
      } else if (nulls > 0) {
        verdicts.put(
            column.name(),
            new Verdict.HasNulls(
                Verdict.HasNulls.Evidence.PROBE, OptionalLong.empty(), Optional.empty()));
      } else {
        remaining.add(column);
      }
    }
  }

  private <T> List<T> query(String statement, Sql.Row<T> row) throws QueryException {
    var dialect = sql.provider().dialect().nullability();
    return dialect.queryWithTimeout(sql, statement, options.timeout(), row);
  }

  private long[] queryCounts(String statement, int columnCount) throws QueryException {
    var rows = query(statement, rs -> {
      var values = new long[columnCount + 1];
      for (int i = 0; i <= columnCount; i++) {
        values[i] = rs.getLong(i + 1);
      }
      return values;
    });
    return rows.isEmpty() ? new long[columnCount + 1] : rows.getFirst();
  }

  private static Verdict scanVerdict(long total, long nulls) {
    return nulls == 0
        ? new Verdict.CouldBeNotNull(Verdict.CouldBeNotNull.Source.SCAN, OptionalLong.of(total))
        : new Verdict.HasNulls(
            Verdict.HasNulls.Evidence.SCAN, OptionalLong.of(nulls), Optional.empty());
  }

  private void settleRemaining(Verdict verdict) {
    for (var column : candidate.columns()) {
      verdicts.putIfAbsent(column.name(), verdict);
    }
  }

  private TableOutcome outcome(Optional<String> error) {
    var results = new ArrayList<TableOutcome.ColumnResult>(candidate.columns().size());
    for (var column : candidate.columns()) {
      var verdict = verdicts.getOrDefault(
          column.name(), new Verdict.NotChecked(Verdict.NotChecked.Reason.UNCHECKED, ""));
      results.add(new TableOutcome.ColumnResult(candidate.table(), column, verdict));
    }
    return new TableOutcome(candidate.table(), results, error);
  }

  private String timeoutMessage() {
    long seconds = options.timeout().toSeconds();
    return seconds > 0
        ? "Timed out after " + seconds + " s"
        : "Timed out after " + options.timeout().toMillis() + " ms";
  }
}
