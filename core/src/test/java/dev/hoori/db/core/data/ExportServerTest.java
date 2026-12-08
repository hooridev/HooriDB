package dev.hoori.db.core.data;

import static dev.hoori.db.core.data.RowsServerTest.columns;
import static dev.hoori.db.core.data.RowsServerTest.execute;
import static dev.hoori.db.core.data.RowsServerTest.open;
import static dev.hoori.db.core.data.RowsServerTest.qualified;
import static dev.hoori.db.core.data.RowsServerTest.table;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.connection.Provider;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** Copy as SQL INSERT's statements run on each server and give back the rows they copied. */
class ExportServerTest {

  // In a session of a zone of its own, as a copy is pasted anywhere, also the two moments that
  // are 02:30 in Berlin as the clocks go back.
  @ParameterizedTest
  @MethodSource("dev.hoori.db.core.TestServer#sql")
  void momentsAreReadBackAsTheSameMoments(Provider provider) throws Exception {
    var pg = provider == Provider.POSTGRESQL;
    var name = "export_moment_" + UUID.randomUUID().toString().substring(0, 8);
    var created = qualified(provider, name);
    var fold = OffsetDateTime.of(2024, 10, 27, 0, 30, 0, 0, ZoneOffset.UTC);
    var moments = List.of(
        OffsetDateTime.of(2026, 1, 15, 11, 30, 0, 123_456_000, ZoneOffset.ofHours(1)),
        fold,
        fold.plusHours(1));
    try (var connection = open(provider)) {
      try {
        execute(
            connection,
            pg ? "SET TIME ZONE 'Europe/Berlin'" : "SET SESSION time_zone = 'Europe/Berlin'");
      } catch (SQLException _) {
        assumeTrue(false, "The server has no named time zones");
      }
      execute(
          connection,
          "CREATE TABLE " + created + " (id integer PRIMARY KEY, m "
              + (pg ? "timestamptz" : "TIMESTAMP(6) NULL") + ")");
      try {
        List<List<Object>> rows = List.of(
            List.of(1L, moments.get(0)), List.of(2L, moments.get(1)), List.of(3L, moments.get(2)));
        execute(
            connection,
            Export.sqlInserts(created, provider, List.of("id", "m"), rows, String::valueOf)
                .split("\n"));
        var table = table(provider, name, Table.Kind.TABLE);
        var read = Rows.read(
                connection, provider, table, columns(connection, provider, table), 0, 3)
            .rows()
            .stream()
            .map(row -> ((OffsetDateTime) row.get(1)).toInstant())
            .toList();
        assertEquals(moments.stream().map(OffsetDateTime::toInstant).toList(), read);
      } finally {
        execute(connection, "DROP TABLE " + created);
      }
    }
  }
}
