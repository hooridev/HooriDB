package dev.hoori.db.core.driver;

import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.FilterInputStream;
import java.io.IOException;
import java.net.ConnectException;
import java.net.ProtocolException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/** A repository in a folder of a test, which counts what is asked of it. */
public final class FolderRepository implements Repository {

  final Path root;
  final List<String> opened = new CopyOnWriteArrayList<>();
  final List<String> asked = new CopyOnWriteArrayList<>();
  final Set<String> unknownLengths = new HashSet<>();
  final Set<String> malformed = new HashSet<>();
  final Set<String> breakingOff = new HashSet<>(); // answered, then cut off after half the body
  boolean offline;
  boolean refusing; // answers every request with a server error
  // Runs once a file is read and before it is returned, as a server between two packets.
  Consumer<String> served = path -> {};

  public FolderRepository(Path root) {
    this.root = root;
  }

  @Override
  public Response open(String path) throws IOException {
    if (offline) {
      throw new ConnectException("offline");
    }
    if (refusing) {
      throw new Refused("The repository answered 503 for " + path);
    }
    if (malformed.contains(path)) {
      throw new ProtocolException("malformed");
    }
    opened.add(path);
    var bytes = Files.readAllBytes(root.resolve(path));
    served.accept(path);
    if (breakingOff.contains(path)) {
      var half = new ByteArrayInputStream(bytes, 0, bytes.length / 2);
      return new Response(
          new FilterInputStream(half) {
            @Override
            public int read(byte[] b, int off, int len) throws IOException {
              int n = super.read(b, off, len);
              if (n < 0) {
                throw new EOFException("cut off");
              }
              return n;
            }
          },
          bytes.length);
    }
    return new Response(
        new ByteArrayInputStream(bytes), unknownLengths.contains(path) ? -1 : bytes.length);
  }

  @Override
  public Optional<Instant> published(String path) throws IOException {
    if (offline) {
      throw new ConnectException("offline");
    }
    if (refusing) {
      throw new Refused("The repository answered 503 for " + path);
    }
    asked.add(path);
    return Optional.of(Files.getLastModifiedTime(root.resolve(path)).toInstant());
  }

  public enum Sum {
    SHA256,
    SHA1,
    NONE
  }

  /** Puts a version of the driver into the repository, with a checksum beside it. */
  public Path publish(Driver driver, String version, byte[] jar, Sum sum, Instant published)
      throws Exception {
    var dir = root.resolve(driver.group().replace('.', '/'))
        .resolve(driver.artifact())
        .resolve(version);
    Files.createDirectories(dir);
    var file = dir.resolve(driver.artifact() + "-" + version + ".jar");
    Files.write(file, jar);
    Files.setLastModifiedTime(file, FileTime.from(published));
    switch (sum) {
      case SHA256 ->
        Files.writeString(dir.resolve(file.getFileName() + ".sha256"), hex("SHA-256", jar));
      case SHA1 ->
        Files.writeString(
            dir.resolve(file.getFileName() + ".sha1"),
            hex("SHA-1", jar) + "  " + file.getFileName());
      case NONE -> {
        // No checksum beside the file.
      }
    }
    var metadata = dir.getParent().resolve("maven-metadata.xml");
    var versions = new TreeSet<String>(Maven.NEWEST_FIRST);
    if (Files.exists(metadata)) {
      var text = Files.readString(metadata);
      for (var part : text.split("<version>")) {
        if (part.contains("</version>")) {
          versions.add(part.substring(0, part.indexOf("</version>")));
        }
      }
    }
    versions.add(version);
    var xml = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<metadata><groupId>")
        .append(driver.group())
        .append("</groupId><artifactId>")
        .append(driver.artifact())
        .append("</artifactId><versioning><versions>");
    versions.reversed().forEach(v -> xml.append("<version>").append(v).append("</version>"));
    xml.append("</versions></versioning></metadata>");
    Files.writeString(metadata, xml, StandardCharsets.UTF_8);
    return file;
  }

  static String hex(String algorithm, byte[] bytes) throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance(algorithm).digest(bytes));
  }
}
