package dev.hoori.db.core.mcp;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Set;

/**
 * The MCP server's 256-bit bearer token, kept in {@value #FILE_NAME} beside the workspace with
 * owner-only permissions. Every call that touches the disk blocks, so none of them belongs on the
 * app's thread.
 */
public final class TokenStore {

  public static final String FILE_NAME = "mcp-token";

  private static final int TOKEN_BYTES = 32; // 256 bits
  private static final int MIN_TOKEN_CHARS = 32;
  private static final int MAX_FILE_BYTES = 1024;
  private static final Set<PosixFilePermission> OWNER_ONLY =
      EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);
  private static final SecureRandom RANDOM = new SecureRandom();
  private static final HexFormat HEX = HexFormat.of();

  private final Path folder;
  private final Path file;

  public TokenStore(Path folder) {
    this.folder = Objects.requireNonNull(folder, "folder");
    this.file = folder.resolve(FILE_NAME);
  }

  /** Where the token file lives. */
  public Path file() {
    return file;
  }

  /**
   * Reads the token if the file exists, after verifying it is a regular owner-only file; returns
   * {@code null} when there is no file. Never includes the token in an exception message.
   */
  public synchronized String loadExisting() throws IOException {
    if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
      return null;
    }
    checkFile();
    return readToken();
  }

  /**
   * Reads and verifies the existing token, or creates a fresh 256-bit owner-only token file when
   * none exists yet.
   */
  public synchronized String loadOrCreate() throws IOException {
    var existing = loadExisting();
    return existing != null ? existing : regenerate();
  }

  /**
   * Generates a new 256-bit token and writes it atomically with owner-only permissions, after
   * deleting the file, so that a write that fails, as on a full disk, leaves no token to take back
   * into use at the next start.
   */
  public synchronized String regenerate() throws IOException {
    var bytes = new byte[TOKEN_BYTES];
    RANDOM.nextBytes(bytes);
    var token = HEX.formatHex(bytes);
    Files.deleteIfExists(file);
    writeAtomically(token);
    return token;
  }

  /**
   * Constant-time comparison of an expected token and a provided candidate. Returns {@code false}
   * when either is {@code null} or empty.
   */
  public static boolean matches(String expected, String provided) {
    if (expected == null || provided == null || expected.isEmpty() || provided.isEmpty()) {
      return false;
    }
    return MessageDigest.isEqual(sha256(expected), sha256(provided));
  }

  private static byte[] sha256(String value) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is required by the JDK", e);
    }
  }

  private void checkFile() throws IOException {
    if (Files.isSymbolicLink(file)) {
      throw new IOException("The MCP token file " + file + " must not be a symbolic link.");
    }
    if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
      throw new IOException("The MCP token path " + file + " is not a regular file.");
    }
    if (folder.getFileSystem().supportedFileAttributeViews().contains("posix")) {
      var perms = Files.getPosixFilePermissions(file, LinkOption.NOFOLLOW_LINKS);
      for (var perm : perms) {
        if (!OWNER_ONLY.contains(perm)) {
          throw new IOException("The MCP token file "
              + file
              + " is accessible to other users; restrict it to owner-only permissions or regenerate"
              + " the token.");
        }
      }
    }
  }

  private String readToken() throws IOException {
    long size;
    try {
      size = Files.size(file);
    } catch (NoSuchFileException _) {
      return null;
    }
    if (size > MAX_FILE_BYTES) {
      throw new IOException("The MCP token file " + file + " is unreadable; regenerate the token.");
    }
    var raw = Files.readString(file, StandardCharsets.UTF_8).strip();
    if (!isValidToken(raw)) {
      throw new IOException(
          "The MCP token file " + file + " does not hold a valid token; regenerate the token.");
    }
    return raw;
  }

  private static boolean isValidToken(String token) {
    if (token.length() < MIN_TOKEN_CHARS) {
      return false;
    }
    for (int i = 0; i < token.length(); i++) {
      char c = token.charAt(i);
      // Letters, digits and what needs no quoting in a shell's double quotes or in JSON.
      boolean plain = c < 0x80 && Character.isLetterOrDigit(c) || "-._~+/=".indexOf(c) >= 0;
      if (!plain) {
        return false;
      }
    }
    return true;
  }

  private void writeAtomically(String token) throws IOException {
    Files.createDirectories(folder);
    var temporary = Files.createTempFile(folder, FILE_NAME + ".", ".tmp", ownerOnly(folder));
    try {
      try (var channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
        var data = ByteBuffer.wrap((token + "\n").getBytes(StandardCharsets.UTF_8));
        while (data.hasRemaining()) {
          channel.write(data);
        }
        channel.force(true);
      }
      Files.move(
          temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } finally {
      Files.deleteIfExists(temporary);
    }
  }

  private static FileAttribute<?>[] ownerOnly(Path folder) {
    return folder.getFileSystem().supportedFileAttributeViews().contains("posix")
        ? new FileAttribute<?>[] {PosixFilePermissions.asFileAttribute(OWNER_ONLY)}
        : new FileAttribute<?>[0];
  }
}
