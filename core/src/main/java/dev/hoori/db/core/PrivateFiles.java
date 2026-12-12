package dev.hoori.db.core;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;

/** File operations for application data that belongs to the current user. */
public final class PrivateFiles {
  private PrivateFiles() {}

  /** Owner read and write, applied at creation where the file system supports POSIX permissions. */
  public static final Set<PosixFilePermission> OWNER_ONLY =
      Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);

  /** Restricts an existing file before it is reused, including one restored from a backup. */
  public static void restrict(Path file) throws IOException {
    if (posix(file)) {
      Files.setPosixFilePermissions(file, OWNER_ONLY);
    }
  }

  /** Writes and flushes the bytes before replacing the file in one step. */
  public static void write(Path file, ByteBuffer bytes) throws IOException {
    replace(file, channel -> writeAll(channel, bytes));
  }

  /** Saves a copy without loading the entire source into memory. */
  public static void copy(Path source, Path target) throws IOException {
    replace(target, channel -> {
      try (var in = Files.newInputStream(source)) {
        in.transferTo(Channels.newOutputStream(channel));
      }
    });
  }

  /** Appends to an existing private file or creates one with the same permissions. */
  public static void append(Path file, ByteBuffer... blocks) throws IOException {
    try (var channel = FileChannel.open(
        file,
        Set.of(StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND),
        attributes(file))) {
      for (var bytes : blocks) {
        writeAll(channel, bytes);
      }
    }
  }

  private static void writeAll(FileChannel channel, ByteBuffer bytes) throws IOException {
    while (bytes.hasRemaining()) {
      channel.write(bytes);
    }
  }

  @FunctionalInterface
  private interface Content {
    void write(FileChannel channel) throws IOException;
  }

  private static void replace(Path file, Content content) throws IOException {
    try (var pending = AtomicFile.beside(file, attributes(file))) {
      try (var channel = FileChannel.open(pending.path(), StandardOpenOption.WRITE)) {
        content.write(channel);
        channel.force(true);
      }
      pending.replace();
    }
  }

  private static boolean posix(Path path) {
    return path.getFileSystem().supportedFileAttributeViews().contains("posix");
  }

  private static FileAttribute<?>[] attributes(Path file) {
    return posix(file)
        ? new FileAttribute<?>[] {PosixFilePermissions.asFileAttribute(OWNER_ONLY)}
        : new FileAttribute<?>[0];
  }
}
