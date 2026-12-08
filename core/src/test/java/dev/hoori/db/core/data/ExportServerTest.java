package dev.hoori.db.core.data;

import static dev.hoori.db.core.data.RowsServerTest.columns;
import static dev.hoori.db.core.data.RowsServerTest.execute;
import static dev.hoori.db.core.data.RowsServerTest.open;
import static dev.hoori.db.core.data.RowsServerTest.qualified;
import static dev.hoori.db.core.data.RowsServerTest.table;
import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.connection.Provider;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** Copy as SQL INSERT's statements run on each server and give back the rows they copied. */
class ExportServerTest {

  // In a session of a zone other than UTC's and the moment's own, as a copy is pasted anywhere.
  @ParameterizedTest
  @MethodSource("dev.hoori.db.core.TestServer#sql")
  void aMomentIsReadBackAsTheSameMoment(Provider provider) throws Exception {
    var pg = provider == Provider.POSTGRESQL;
    var name = "export_moment_" + UUID.randomUUID().toString().substring(0, 8);
    var created = qualified(provider, name);
    var moment = OffsetDateTime.of(2026, 1, 15, 11, 30, 0, 123_456_000, ZoneOffset.ofHours(1));
    try (var connection = open(provider)) {
      execute(
          connection,
          pg
              ? "SET TIME ZONE INTERVAL '+05:00' HOUR TO MINUTE"
              : "SET SESSION time_zone = '+05:00'",
          "CREATE TABLE " + created + " (id integer PRIMARY KEY, m "
              + (pg ? "timestamptz" : "TIMESTAMP(6) NULL") + ")");
      try {
        execute(
            connection,
            Export.sqlInserts(
                created,
                provider,
                List.of("id", "m"),
                List.of(List.of(1L, moment)),
                String::valueOf));
        var table = table(provider, name, Table.Kind.TABLE);
        var read = Rows.read(
                connection, provider, table, columns(connection, provider, table), 0, 1)
            .rows()
            .getFirst()
            .get(1);
        assertEquals(moment.toInstant(), ((OffsetDateTime) read).toInstant());
      } finally {
        execute(connection, "DROP TABLE " + created);
      }
    }
  }
}
