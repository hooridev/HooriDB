package dev.hoori.db.core.connection;

import dev.hoori.db.core.log.Logged;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.Serial;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Set;

/**
 * The statement log, of every connection, in {@value #FILE} in a folder beside the profiles: what
 * HooriDB sent, one entry a line, the oldest first, appended in batches. Past {@link #LIMIT} the
 * file becomes {@value #OLDER}, in place of the one before, and a new one begins; so at most twice
 * the limit is kept. Whether logging is on is kept in {@value #SETTINGS}. Every call blocks on the
 * disk, so none of them belongs on the app's thread; one runs at a time.
 *
 * <p>Each line is a JSON object in UTF-8 (JSON Lines). The files are readable and writable by their
 * owner alone where the file system has POSIX permissions, as a statement may hold what is not
 * the reader's business; a password in one is masked before it gets here. A line that cannot be
 * understood, as one cut short by a crash, is skipped.
 */
public final class StatementLogStore {

  public static final String FILE = "statement-log.jsonl";
  public static final String OLDER = "statement-log.1.jsonl";
  public static final String SETTINGS = "statement-log.json";

  /** The size a file grows to before it becomes the older one. */
  public static final long LIMIT = 8L << 20;

  private static final int VERSION = 1;

  private final Path folder;
  private final JsonFile logFile; // for its readers and its messages
  private final JsonFile settingsFile;

  public StatementLogStore(Path folder) {
    this.folder = folder;
    this.logFile = new JsonFile(folder, FILE, "statement log", LIMIT);
    this.settingsFile = new JsonFile(folder, SETTINGS, "statement log's settings", 1L << 20);
  }

  /**
   * Adds the entries at the end, the oldest first, beginning a new file first where the next of
   * them would take the file past {@link #LIMIT}. An entry that alone would is kept without its
   * text, as {@link #TOO_LONG}. A file that is there already is made its owner's alone first. Each
   * entry is encoded as it is written, so that at most a file's worth waits in memory.
   *
   * @throws Unwritten if not all of them could be written, with how many were, and a message as
   *     {@link WorkspaceStore#load} gives
   */
  public synchronized void append(List<Logged> entries) throws Unwritten {
    int written = 0;
    long total = 0;
    byte[] line = entries.isEmpty() ? null : StatementLogLines.encode(entries.getFirst());
    try {
      Files.createDirectories(folder);
      while (line != null) {
        var space = spaceFor(line.length);
        var chunk = new ByteArrayOutputStream();
        int next = written;
        do {
          chunk.writeBytes(line);
          next++;
          line = next < entries.size() ? StatementLogLines.encode(entries.get(next)) : null;
        } while (line != null && chunk.size() + line.length <= space.available());
        total += chunk.size();
        write(logFile.file, chunk.toByteArray(), space.cut());
        written = next;
      }
    } catch (IOException e) {
      throw new Unwritten(
          logFile.failed("save", e, total + (line == null ? 0 : line.length)), written);
    }
  }

  private record Space(long available, boolean cut) {}

  // A partial last line needs a separator. Account for it before deciding whether to rotate.
  private Space spaceFor(int length) throws IOException {
    var path = logFile.file;
    ownerOnly(path);
    long size = Files.exists(path) ? Files.size(path) : 0;
    boolean cut = size > 0 && cutShort(path);
    long available = LIMIT - size - (cut ? 1 : 0);
    if (size > 0 && length > available) {
      Files.move(path, folder.resolve(OLDER), StandardCopyOption.REPLACE_EXISTING);
      return new Space(LIMIT, false);
    }
    return new Space(available, cut);
  }

  /** The entries an {@link #append} wrote before it failed, the first ones of those it was given. */
  public static final class Unwritten extends IOException {
    @Serial
    private static final long serialVersionUID = 1L;

    private final int written;

    Unwritten(IOException failed, int written) {
      super(failed.getMessage(), failed.getCause());
      this.written = written;
    }

    /** How many of the entries were written, all of them whole. */
    public int written() {
      return written;
    }
  }

  /** What an entry's text becomes where it alone would take a file past the limit. */
  public static final String TOO_LONG = "/* Not kept: longer than the statement log keeps. */";

  // Makes the file, where it is there, its owner's alone: the permissions of a new one are given as
  // it is made, and one restored from elsewhere may be wider.
  private void ownerOnly(Path path) throws IOException {
    if (Files.exists(path)
        && folder.getFileSystem().supportedFileAttributeViews().contains("posix")) {
      Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"));
    }
  }

  // Appends the bytes to the file, owner-only, after a line break where a line was cut short.
  private void write(Path path, byte[] bytes, boolean cut) throws IOException {
    try (var channel = FileChannel.open(
        path,
        Set.of(StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND),
        JsonFile.ownerOnly(folder))) {
      if (cut) {
        channel.write(ByteBuffer.wrap(new byte[] {'\n'}));
      }
      var buffer = ByteBuffer.wrap(bytes);
      while (buffer.hasRemaining()) {
        channel.write(buffer);
      }
    }
  }

  // Whether the file's last line has no line break; not where there is no file or it is empty.
  private static boolean cutShort(Path path) throws IOException {
    try (var channel = FileChannel.open(path, StandardOpenOption.READ)) {
      long size = channel.size();
      if (size == 0) {
        return false;
      }
      var last = ByteBuffer.allocate(1);
      channel.read(last, size - 1);
      return last.get(0) != '\n';
    } catch (NoSuchFileException _) {
      return false;
    }
  }

  /**
   * The last entries, at most {@code most}, the oldest first by when they were sent: of the file,
   * and of the older one where the file has fewer.
   *
   * @throws IOException if they could not be read, with a message as {@link WorkspaceStore#load}
   *     gives
   */
  public synchronized List<Logged> recent(int most) throws IOException {
    var last = new ArrayList<Logged>();
    for (var name : List.of(FILE, OLDER)) {
      if (last.size() >= most) {
        break;
      }
      try {
        StatementLogLines.readBackwards(logFile, tail(folder.resolve(name)), last, most);
      } catch (NoSuchFileException _) {
        // The current file and its predecessor are both optional.
      } catch (IOException e) {
        throw logFile.failed("read", e, 0);
      }
    }
    // Written in batches as they ended, which may not be the order they were sent in.
    last.sort(Comparator.comparing(e -> e.sent().at()));
    return List.copyOf(last);
  }

  // The file's last LIMIT bytes, from a line's start: all of a file HooriDB wrote, and the end of
  // one that grew past it elsewhere.
  private static byte[] tail(Path path) throws IOException {
    try (var channel = FileChannel.open(path, StandardOpenOption.READ)) {
      long size = channel.size();
      long from = Math.max(0, size - LIMIT);
      var buffer = ByteBuffer.allocate((int) (size - from));
      while (buffer.hasRemaining() && channel.read(buffer, from + buffer.position()) >= 0) {
        // read on
      }
      var bytes = Arrays.copyOf(buffer.array(), buffer.position());
      if (from == 0) {
        return bytes;
      }
      int start = 0;
      while (start < bytes.length && bytes[start] != '\n') {
        start++;
      }
      return Arrays.copyOfRange(bytes, Math.min(bytes.length, start + 1), bytes.length);
    }
  }

  /** Deletes the log, both files. */
  public synchronized void clear() throws IOException {
    try {
      Files.deleteIfExists(folder.resolve(OLDER));
      Files.deleteIfExists(logFile.file);
    } catch (IOException e) {
      throw logFile.failed("delete", e, 0);
    }
  }

  /**
   * Whether logging is on: as last saved, and on where nothing was, or where the settings cannot be
   * understood.
   */
  public synchronized boolean enabled() throws IOException {
    try {
      var on = settingsFile.load(
          bytes -> settingsFile.bool(settingsFile.root(bytes, VERSION), "the file", "enabled"));
      return on == null || on;
    } catch (WorkspaceStore.UnreadableException _) {
      return true;
    }
  }

  /** Keeps whether logging is on. */
  public synchronized void enable(boolean on) throws IOException {
    var root = JsonFile.newRoot(VERSION).put("enabled", on);
    settingsFile.save(JsonFile.bytes(root), bytes -> settingsFile.root(bytes, VERSION));
  }
}
