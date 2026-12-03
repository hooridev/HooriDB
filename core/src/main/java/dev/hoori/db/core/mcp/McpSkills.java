package dev.hoori.db.core.mcp;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.node.ObjectNode;

/**
 * Static MCP skill catalog served from core's class path under the {@value #EXTENSION} extension on
 * MCP revision {@value McpProtocol#VERSION_2026_07_28}. Sizes and SHA-256 digests are computed from
 * the raw resource bytes at load time, and {@code SKILL.md}'s YAML frontmatter is parsed directly
 * from the served text so listing metadata and content stay identical.
 */
final class McpSkills {

  static final String EXTENSION = "io.modelcontextprotocol/skills";
  static final String SKILL_NAME = "hooridb";
  private static final String SKILL_FILE = "SKILL.md";
  static final String SKILL_URI = "skill://" + SKILL_NAME + "/" + SKILL_FILE;

  private static final String URI_PREFIX = "skill://" + SKILL_NAME + "/";
  private static final String RESOURCE_ROOT = "skills/" + SKILL_NAME + "/";
  private static final String MIME_MARKDOWN = "text/markdown";
  private static final String FRONTMATTER_DELIMITER = "---";
  private static final String KEY_NAME = "name";
  private static final String KEY_DESCRIPTION = "description";
  private static final String FIELD_URI = "uri";
  private static final String FIELD_MIME_TYPE = "mimeType";
  private static final String FIELD_SIZE = "size";
  private static final String FIELD_DIGEST = "digest";
  private static final String FIELD_TEXT = "text";
  private static final String FIELD_FRONTMATTER = "frontmatter";
  private static final String FIELD_RESOURCES = "resources";

  private static final HexFormat HEX = HexFormat.of();

  private record Spec(String relativePath, String fileName, String description) {}

  private static final List<Spec> SUPPORTING_FILES = List.of(
      new Spec(
          "references/postgresql.md",
          "postgresql.md",
          "PostgreSQL rules and dialect notes for HooriDB's MCP tools."),
      new Spec(
          "references/mariadb-mysql.md",
          "mariadb-mysql.md",
          "MariaDB and MySQL rules, implicit commits, and dialect notes for HooriDB's MCP tools."),
      new Spec(
          "references/mongodb.md",
          "mongodb.md",
          "MongoDB shell subset (without JavaScript), BSON constructors, and refusal rules in"
              + " HooriDB."));

  private static final McpSkills INSTANCE = load();

  /** One file in a skill manifest, with exact raw byte length and SHA-256 digest. */
  record ResourceFile(
      String uri,
      String name,
      String description,
      String mimeType,
      String text,
      int size,
      String digest) {}

  /** One skill entry as returned by {@code skills/list} and {@code skills/get}. */
  record Entry(String uri, Map<String, String> frontmatter, List<ResourceFile> files) {}

  private final List<Entry> entries;
  private final Map<String, Entry> entriesByUri;
  private final List<ResourceFile> allFiles;
  private final Map<String, ResourceFile> filesByUri;

  private McpSkills(Entry skill) {
    this.entries = List.of(skill);
    this.entriesByUri = Map.of(skill.uri(), skill);
    this.allFiles = List.copyOf(skill.files());
    var map = new LinkedHashMap<String, ResourceFile>();
    for (var file : allFiles) {
      map.put(file.uri(), file);
    }
    this.filesByUri = Collections.unmodifiableMap(map);
  }

  static McpSkills catalog() {
    return INSTANCE;
  }

  List<Entry> skills() {
    return entries;
  }

  Entry skill(String uri) {
    return entriesByUri.get(uri);
  }

  List<ResourceFile> resources() {
    return allFiles;
  }

  ResourceFile resource(String uri) {
    return filesByUri.get(uri);
  }

  static ObjectNode skillNode(Entry entry) {
    var node = McpProtocol.newObject();
    node.put(FIELD_URI, entry.uri());
    var fm = node.putObject(FIELD_FRONTMATTER);
    for (var pair : entry.frontmatter().entrySet()) {
      fm.put(pair.getKey(), pair.getValue());
    }
    var resources = node.putArray(FIELD_RESOURCES);
    for (var file : entry.files()) {
      resources
          .addObject()
          .put(FIELD_URI, file.uri())
          .put(FIELD_DIGEST, file.digest())
          .put(FIELD_SIZE, file.size());
    }
    return node;
  }

  static ObjectNode resourceNode(ResourceFile file) {
    return McpProtocol.newObject()
        .put(FIELD_URI, file.uri())
        .put(KEY_NAME, file.name())
        .put(KEY_DESCRIPTION, file.description())
        .put(FIELD_MIME_TYPE, file.mimeType())
        .put(FIELD_SIZE, file.size());
  }

  static ObjectNode resourceContentNode(ResourceFile file) {
    return McpProtocol.newObject()
        .put(FIELD_URI, file.uri())
        .put(FIELD_MIME_TYPE, file.mimeType())
        .put(FIELD_TEXT, file.text());
  }

  private static McpSkills load() {
    var skillBytes = readResource(SKILL_FILE);
    var skillText = decodeUtf8(skillBytes, SKILL_FILE);
    var frontmatter = parseFrontmatter(skillText);
    var name = frontmatter.get(KEY_NAME);
    var description = frontmatter.get(KEY_DESCRIPTION);
    if (!SKILL_NAME.equals(name) || description == null || description.isBlank()) {
      throw new IllegalStateException("SKILL.md frontmatter must declare name '" + SKILL_NAME
          + "' and a non-blank description");
    }
    var files = new ArrayList<ResourceFile>();
    files.add(new ResourceFile(
        SKILL_URI,
        name,
        description,
        MIME_MARKDOWN,
        skillText,
        skillBytes.length,
        sha256(skillBytes)));
    for (var spec : SUPPORTING_FILES) {
      var bytes = readResource(spec.relativePath());
      var text = decodeUtf8(bytes, spec.relativePath());
      files.add(new ResourceFile(
          URI_PREFIX + spec.relativePath(),
          spec.fileName(),
          spec.description(),
          MIME_MARKDOWN,
          text,
          bytes.length,
          sha256(bytes)));
    }
    return new McpSkills(new Entry(SKILL_URI, frontmatter, List.copyOf(files)));
  }

  private static byte[] readResource(String relativePath) {
    var fullPath = RESOURCE_ROOT + relativePath;
    try (var in = McpSkills.class.getResourceAsStream(fullPath)) {
      if (in == null) {
        throw new IllegalStateException("Missing bundled MCP skill resource: " + fullPath);
      }
      return in.readAllBytes();
    } catch (IOException e) {
      throw new IllegalStateException("Failed to read bundled MCP skill resource: " + fullPath, e);
    }
  }

  private static String decodeUtf8(byte[] bytes, String path) {
    try {
      return StandardCharsets.UTF_8
          .newDecoder()
          .onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT)
          .decode(ByteBuffer.wrap(bytes))
          .toString();
    } catch (CharacterCodingException e) {
      throw new IllegalStateException("Bundled MCP skill resource is not valid UTF-8: " + path, e);
    }
  }

  private static String sha256(byte[] bytes) {
    try {
      var digest = MessageDigest.getInstance("SHA-256").digest(bytes);
      return "sha256:" + HEX.formatHex(digest);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable", e);
    }
  }

  /**
   * Parses single-line {@code key: value} YAML frontmatter delimited by {@code ---} lines at the
   * start of {@code SKILL.md}.
   */
  static Map<String, String> parseFrontmatter(String markdown) {
    var lines = markdown.split("\r?\n", -1);
    if (lines.length < 3 || !FRONTMATTER_DELIMITER.equals(lines[0])) {
      throw new IllegalStateException("SKILL.md must start with YAML frontmatter delimited by ---");
    }
    var fields = new LinkedHashMap<String, String>();
    for (int i = 1; i < lines.length; i++) {
      var line = lines[i];
      if (FRONTMATTER_DELIMITER.equals(line)) {
        return Collections.unmodifiableMap(fields);
      }
      parseFrontmatterLine(line, fields);
    }
    throw new IllegalStateException("Unterminated YAML frontmatter in SKILL.md");
  }

  private static void parseFrontmatterLine(String line, Map<String, String> fields) {
    if (line.isBlank()) {
      return;
    }
    int colon = line.indexOf(':');
    if (colon <= 0) {
      throw new IllegalStateException("Unsupported YAML frontmatter line: " + line);
    }
    var key = line.substring(0, colon).strip();
    var value = unquoteYamlScalar(line.substring(colon + 1).strip());
    if (key.isEmpty() || fields.put(key, value) != null) {
      throw new IllegalStateException("Invalid or duplicate YAML frontmatter key: " + key);
    }
  }

  private static String unquoteYamlScalar(String raw) {
    if (raw.length() >= 2
        && ((raw.startsWith("\"") && raw.endsWith("\""))
            || (raw.startsWith("'") && raw.endsWith("'")))) {
      return raw.substring(1, raw.length() - 1);
    }
    return raw;
  }
}
