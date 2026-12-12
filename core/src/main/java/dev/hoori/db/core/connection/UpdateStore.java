package dev.hoori.db.core.connection;

import com.rethinkj.updater.Version;
import dev.hoori.db.core.update.Changes;
import dev.hoori.db.core.update.Channel;
import java.io.IOException;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Locale;
import tools.jackson.databind.JsonNode;

/**
 * What updates keep, in {@value #FILE} in a folder, beside the profiles. Every call blocks on the
 * disk, so none of them belongs on the app's thread.
 *
 * <p>The file is a JSON object in UTF-8 with a {@code version}, and where there is one each: the
 * {@code channel} ({@code "stable"} or {@code "nightly"}), the version {@code skipped}, and the
 * {@code attempt} as an object of {@code version}, {@code file} and {@code sha256}, and where known
 * {@code published}, a moment, and {@code changes}, an object of its {@code highlights}, an array
 * of text, and of the {@code count} of changes and of {@code contributors}.
 */
public final class UpdateStore {

  public static final String FILE = "updates.json";

  private static final int VERSION = 1;
  private static final long MAX_SIZE = 1L << 20;

  // The names of the file's fields, and of where a value is, in messages.
  private static final String CHANNEL = "channel";
  private static final String SKIPPED = "skipped";
  private static final String ATTEMPT = "attempt";
  private static final String PUBLISHED = "published";
  private static final String CHANGES = "changes";
  private static final String HIGHLIGHTS = "highlights";
  private static final String COUNT = "count";
  private static final String CONTRIBUTORS = "contributors";
  private static final String THE_FILE = "the file";
  private static final String THE_ATTEMPT = "the attempt";
  private static final String THE_CHANGES = "the attempt's changes";

  private final JsonFile json;

  public UpdateStore(Path folder) {
    this.json = new JsonFile(folder, FILE, "update settings", MAX_SIZE);
  }

  /**
   * What was saved, or {@link StoredUpdates#NONE} when there is no file or it cannot be
   * understood; the next save replaces such a file, and keeps it as {@link JsonFile#setAside}.
   *
   * @throws IOException if it could not be read, with a message as {@link WorkspaceStore#load} gives
   */
  public StoredUpdates load() throws IOException {
    try {
      return json.load(this::parse).orElse(StoredUpdates.NONE);
    } catch (WorkspaceStore.UnreadableException _) {
      return StoredUpdates.NONE;
    }
  }

  private StoredUpdates parse(byte[] bytes) throws WorkspaceStore.UnreadableException {
    var root = json.root(bytes, VERSION);
    var channel = root.has(CHANNEL) ? readChannel(root) : null;
    var skipped = root.has(SKIPPED) ? readVersion(root, THE_FILE, SKIPPED) : null;
    var attempt = root.has(ATTEMPT) ? readAttempt(root.get(ATTEMPT)) : null;
    return new StoredUpdates(channel, skipped, attempt);
  }

  private Channel readChannel(JsonNode root) throws WorkspaceStore.UnreadableException {
    return switch (json.text(root, THE_FILE, CHANNEL)) {
      case "stable" -> Channel.STABLE;
      case "nightly" -> Channel.NIGHTLY;
      default -> throw json.unreadable("its \"channel\" is neither stable nor nightly");
    };
  }

  private StoredUpdates.Attempt readAttempt(JsonNode node)
      throws WorkspaceStore.UnreadableException {
    if (!node.isObject()) {
      throw json.unreadable("its \"attempt\" is not a JSON object");
    }
    Path path;
    try {
      path = Path.of(json.text(node, THE_ATTEMPT, "file"));
    } catch (InvalidPathException _) {
      throw json.unreadable("in the attempt, \"file\" is not a path");
    }
    return new StoredUpdates.Attempt(
        readVersion(node, THE_ATTEMPT, "version"),
        path,
        json.text(node, THE_ATTEMPT, "sha256"),
        node.has(PUBLISHED) ? json.time(node, THE_ATTEMPT, PUBLISHED) : null,
        node.has(CHANGES) ? readChanges(json.object(node, THE_ATTEMPT, CHANGES)) : null);
  }

  private Changes readChanges(JsonNode node) throws WorkspaceStore.UnreadableException {
    var highlights = new ArrayList<String>();
    for (var highlight : json.array(node, THE_CHANGES, HIGHLIGHTS)) {
      if (!highlight.isString()) {
        throw json.unreadable("in " + THE_CHANGES + ", a highlight is not text");
      }
      highlights.add(highlight.stringValue());
    }
    return new Changes(
        highlights,
        json.integer(node, THE_CHANGES, COUNT),
        json.integer(node, THE_CHANGES, CONTRIBUTORS));
  }

  private Version readVersion(JsonNode node, String where, String field)
      throws WorkspaceStore.UnreadableException {
    try {
      return Version.parse(json.text(node, where, field));
    } catch (IllegalArgumentException _) {
      throw json.unreadable("in " + where + ", \"" + field + "\" is not a version");
    }
  }

  /**
   * Replaces the file, as {@link WorkspaceStore#save} replaces its own.
   *
   * @throws IOException if it could not be written
   */
  public void save(StoredUpdates updates) throws IOException {
    var root = JsonFile.newRoot(VERSION);
    if (updates.channel() != null) {
      root.put(CHANNEL, updates.channel().name().toLowerCase(Locale.ROOT));
    }
    if (updates.skipped() != null) {
      root.put(SKIPPED, updates.skipped().toString());
    }
    if (updates.attempt() != null) {
      var attempt = updates.attempt();
      var node = root.putObject(ATTEMPT)
          .put("version", attempt.version().toString())
          .put("file", attempt.file().toString())
          .put("sha256", attempt.sha256());
      if (attempt.published() != null) {
        node.put(PUBLISHED, attempt.published().toString());
      }
      var changes = attempt.changes();
      if (changes != null) {
        var written = node.putObject(CHANGES);
        changes.highlights().forEach(written.putArray(HIGHLIGHTS)::add);
        written.put(COUNT, changes.count()).put(CONTRIBUTORS, changes.contributors());
      }
    }
    json.save(JsonFile.bytes(root), this::parse);
  }
}
