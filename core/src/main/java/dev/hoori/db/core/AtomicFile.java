package dev.hoori.db.core;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * An unfinished file beside its destination. Close all writers and check for cancellation before
 * calling {@link #replace()}. Closing without replacing discards the unfinished file.
 */
public final class AtomicFile implements AutoCloseable {
  private final Path target;
  private final Path part;
  private final Optional<Set<PosixFilePermission>> createdMode;
  private boolean moved;

  private AtomicFile(Path target, Path part, Optional<Set<PosixFilePermission>> createdMode) {
    this.target = target;
    this.part = part;
    this.createdMode = createdMode;
  }

  /** Creates a temporary file on the same file system as its destination. */
  public static AtomicFile beside(Path target, FileAttribute<?>... attributes) throws IOException {
    var folder = target.toAbsolutePath().getParent();
    return new AtomicFile(
        target, Files.createTempFile(folder, ".hooridb-", ".part", attributes), Optional.empty());
  }

  /**
   * Stages a user file. On POSIX, keep the contents private while writing and publish with
   * the destination's permissions or the mode a new file receives in this directory.
   */
  public static AtomicFile withDefaultPermissions(Path target) throws IOException {
    var folder = target.toAbsolutePath().getParent();
    var part = Files.createFile(folder.resolve(".hooridb-" + UUID.randomUUID() + ".part"));
    try {
      if (!part.getFileSystem().supportedFileAttributeViews().contains("posix")) {
        return new AtomicFile(target, part, Optional.empty());
      }
      var mode = Files.getPosixFilePermissions(part);
      Files.setPosixFilePermissions(part, PosixFilePermissions.fromString("rw-------"));
      return new AtomicFile(target, part, Optional.of(mode));
    } catch (IOException | RuntimeException error) {
      Files.deleteIfExists(part);
      throw error;
    }
  }

  /** The file to write, never the destination. */
  public Path path() {
    return part;
  }

  /** Fails if the file system cannot replace the destination in one step. */
  public void replace() throws IOException {
    if (createdMode.isPresent()) {
      Files.setPosixFilePermissions(part, destinationMode(createdMode.get()));
    }
    Files.move(part, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    moved = true;
  }

  private Set<PosixFilePermission> destinationMode(Set<PosixFilePermission> fallback)
      throws IOException {
    try {
      return Files.getPosixFilePermissions(target);
    } catch (NoSuchFileException _) {
      return fallback;
    }
  }

  @Override
  public void close() throws IOException {
    if (!moved) {
      Files.deleteIfExists(part);
    }
  }
}
