package dev.hoori.db.core.connection;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.hoori.db.core.types.TypeScript;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TypeOptionsStoreTest {

  @TempDir
  Path dir;

  @Test
  void optionsAreKeptPerConnection() throws Exception {
    var store = new TypeOptionsStore(dir);
    assertEquals(Map.of(), store.load());
    var one = UUID.randomUUID();
    var other = UUID.randomUUID();
    var options = new TypeScript.Options(
        TypeScript.Form.TYPE,
        false,
        TypeScript.Nullable.OPTIONAL,
        TypeScript.BigIntegers.BIGINT,
        TypeScript.Decimals.NUMBER,
        TypeScript.Moments.DATE,
        TypeScript.ObjectIds.OBJECT_ID);
    store.save(Map.of(one, options, other, TypeScript.Options.DEFAULT));
    assertEquals(Map.of(one, options, other, TypeScript.Options.DEFAULT), store.load());
    var text = Files.readString(dir.resolve(TypeOptionsStore.FILE));
    assertTrue(text.contains("\"bigIntegers\""), text);
    assertTrue(text.contains("\"bigint\""), text);
    assertTrue(text.contains("\"objectIds\"") && text.contains("\"object_id\""), text);
  }

  @Test
  void whatIsNotUnderstoodIsTheDefaultsOrDropped() throws Exception {
    var id = UUID.randomUUID();
    Files.writeString(
        dir.resolve(TypeOptionsStore.FILE), """
        {"version": 1, "connections": [
          {"connection": "%s", "typescript": {"form": "class", "export": "no", "moments": "date"}},
          {"connection": "not an id", "typescript": {}},
          {"typescript": {}},
          42
        ]}
        """.formatted(id), StandardCharsets.UTF_8);
    assertEquals(
        Map.of(id, TypeScript.Options.DEFAULT.withMoments(TypeScript.Moments.DATE)),
        new TypeOptionsStore(dir).load());
    Files.writeString(dir.resolve(TypeOptionsStore.FILE), "{", StandardCharsets.UTF_8);
    assertEquals(Map.of(), new TypeOptionsStore(dir).load());
  }
}
