package dev.hoori.db.core;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileAttribute;
import java.util.UUID;

/**
 * An unfinished file beside its destination. Close all writers and check for cancellation before
 * calling {@link #replace()}. Closing without replacing discards the unfinished file.
 */
public final class AtomicFile implements AutoCloseable {
  private final Path target;
  private final Path part;
  private boolean moved;

  private AtomicFile(Path target, Path part) {
    this.target = target;
    this.part = part;
  }

  /** Creates a temporary file on the same file system as its destination. */
  public static AtomicFile beside(Path target, FileAttribute<?>... attributes) throws IOException {
    var folder = target.toAbsolutePath().getParent();
    return new AtomicFile(target, Files.createTempFile(folder, ".hooridb-", ".part", attributes));
  }

  /** For data exports that need to remember the permissions a regular new file would receive. */
  public static AtomicFile withDefaultPermissions(Path target) throws IOException {
    var folder = target.toAbsolutePath().getParent();
    var part = folder.resolve(".hooridb-" + UUID.randomUUID() + ".part");
    return new AtomicFile(target, Files.createFile(part));
  }

  /** The file to write, never the destination. */
  public Path path() {
    return part;
  }

  /** Fails if the file system cannot replace the destination in one step. */
  public void replace() throws IOException {
    Files.move(part, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    moved = true;
  }

  @Override
  public void close() throws IOException {
    if (!moved) {
      Files.deleteIfExists(part);
    }
  }
}
