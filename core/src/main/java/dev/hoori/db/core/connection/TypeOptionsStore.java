package dev.hoori.db.core.connection;

import dev.hoori.db.core.types.TypeScript;
import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

/**
 * How each connection's tables are declared in TypeScript, kept in {@value #FILE} in a folder,
 * beside the workspace. Every call blocks on the disk, so none of them belongs on the app's thread.
 *
 * <p>The file is a JSON object in UTF-8 with a {@code version} and {@code connections}, an array
 * of objects of a {@code connection}'s id and its {@code typescript} options, each named in lower
 * case. An option that is missing or not understood is the default's, an entry without a valid id
 * is dropped, and any failure to read the file yields none.
 */
public final class TypeOptionsStore {

  public static final String FILE = "types.json";

  private static final int VERSION = 1;

  /** A larger file is refused unread, and a save of more refused. */
  static final long MAX_SIZE = 4L << 20;

  private static final String CONNECTIONS = "connections";
  private static final String CONNECTION = "connection";
  private static final String TYPESCRIPT = "typescript";
  private static final String FORM = "form";
  private static final String EXPORT = "export";
  private static final String NULLABLE = "nullable";
  private static final String BIG_INTEGERS = "bigIntegers";
  private static final String DECIMALS = "decimals";
  private static final String MOMENTS = "moments";
  private static final String OBJECT_IDS = "objectIds";

  private final JsonFile json;

  public TypeOptionsStore(Path folder) {
    this.json = new JsonFile(folder, FILE, "type options", MAX_SIZE);
  }

  /** The options by connection, or none where there is no file or it cannot be understood. */
  public Map<UUID, TypeScript.Options> load() {
    try {
      var bytes = json.load();
      return bytes == null ? Map.of() : parse(bytes);
    } catch (IOException _) {
      return Map.of();
    }
  }

  private Map<UUID, TypeScript.Options> parse(byte[] bytes)
      throws WorkspaceStore.UnreadableException {
    var root = json.root(bytes, VERSION);
    var options = new LinkedHashMap<UUID, TypeScript.Options>();
    var list = root.get(CONNECTIONS);
    if (list == null || !list.isArray()) {
      return Map.of();
    }
    for (var node : list) {
      var id = node.get(CONNECTION);
      var typescript = node.get(TYPESCRIPT);
      if (id == null || !id.isString() || typescript == null || !typescript.isObject()) {
        continue;
      }
      try {
        options.put(UUID.fromString(id.stringValue()), typescript(typescript));
      } catch (IllegalArgumentException _) {
        // Not an id: dropped.
      }
    }
    return Map.copyOf(options);
  }

  private static TypeScript.Options typescript(JsonNode node) {
    var fallback = TypeScript.Options.DEFAULT;
    var export = node.get(EXPORT);
    return new TypeScript.Options(
        constant(node, FORM, TypeScript.Form.class, fallback.form()),
        export != null && export.isBoolean() ? export.booleanValue() : fallback.export(),
        constant(node, NULLABLE, TypeScript.Nullable.class, fallback.nullable()),
        constant(node, BIG_INTEGERS, TypeScript.BigIntegers.class, fallback.bigIntegers()),
        constant(node, DECIMALS, TypeScript.Decimals.class, fallback.decimals()),
        constant(node, MOMENTS, TypeScript.Moments.class, fallback.moments()),
        constant(node, OBJECT_IDS, TypeScript.ObjectIds.class, fallback.objectIds()));
  }

  private static <E extends Enum<E>> E constant(
      JsonNode object, String field, Class<E> type, E fallback) {
    var node = object.get(field);
    if (node == null || !node.isString()) {
      return fallback;
    }
    for (var constant : type.getEnumConstants()) {
      if (name(constant).equals(node.stringValue())) {
        return constant;
      }
    }
    return fallback;
  }

  private static String name(Enum<?> constant) {
    return constant.name().toLowerCase(Locale.ROOT);
  }

  /**
   * Replaces the file with the options, as {@link WorkspaceStore#save} replaces its own.
   *
   * @throws IOException if it could not be written
   */
  public void save(Map<UUID, TypeScript.Options> options) throws IOException {
    Objects.requireNonNull(options, "options");
    var root = JsonFile.newRoot(VERSION);
    var list = root.putArray(CONNECTIONS);
    options.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry -> {
      var o = entry.getValue();
      list.addObject()
          .put(CONNECTION, entry.getKey().toString())
          .putObject(TYPESCRIPT)
          .put(FORM, name(o.form()))
          .put(EXPORT, o.export())
          .put(NULLABLE, name(o.nullable()))
          .put(BIG_INTEGERS, name(o.bigIntegers()))
          .put(DECIMALS, name(o.decimals()))
          .put(MOMENTS, name(o.moments()))
          .put(OBJECT_IDS, name(o.objectIds()));
    });
    var bytes = JsonFile.bytes(root);
    if (bytes.capacity() > MAX_SIZE) {
      throw new IOException(
          "Cannot save the type options: they are larger than " + (MAX_SIZE >> 20) + " MB.");
    }
    json.save(bytes, this::parse);
  }
}
