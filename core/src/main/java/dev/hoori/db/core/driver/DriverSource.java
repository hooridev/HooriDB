package dev.hoori.db.core.driver;

import static dev.hoori.db.core.driver.DriverException.Failure.CANCELLED;
import static dev.hoori.db.core.driver.DriverException.Failure.CHECKSUM_MISMATCH;
import static dev.hoori.db.core.driver.DriverException.Failure.INVALID_RESPONSE;
import static dev.hoori.db.core.driver.DriverException.Failure.NOT_FOUND;
import static dev.hoori.db.core.driver.DriverException.Failure.NO_CHECKSUM;
import static dev.hoori.db.core.driver.DriverException.Failure.NO_NETWORK;
import static dev.hoori.db.core.driver.DriverException.Failure.TOO_LARGE;
import static dev.hoori.db.core.driver.DriverException.Failure.UNAVAILABLE;
import static dev.hoori.db.core.driver.DriverException.checkCancelled;
import static dev.hoori.db.core.driver.DriverException.storage;

import dev.hoori.db.core.driver.DriverStore.Progress;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.ProtocolException;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.NoSuchFileException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;

/** Reads driver metadata, selects the available parts and verifies each download. */
final class DriverSource {
  private static final int MAX_METADATA_SIZE = 4 << 20;
  private static final int MAX_CHECKSUM_SIZE = 1024;
  private static final Pattern WHITESPACE = Pattern.compile("\\s");

  private final Repository repository;
  private final long maxSize;

  DriverSource(Repository repository, long maxSize) {
    this.repository = repository;
    this.maxSize = maxSize;
  }

  List<String> versions(Driver driver) throws DriverException {
    var path = driver.base() + "maven-metadata.xml";
    return parse(path, fetch(path, MAX_METADATA_SIZE)).stream()
        .filter(Maven::isVersion)
        .filter(driver::takes)
        .distinct()
        .sorted(Maven.NEWEST_FIRST)
        .toList();
  }

  /** When the repository got the version, or empty when it does not say. */
  Optional<Instant> published(Driver driver, String version) throws DriverException {
    var path = driver.file(version);
    checkCancelled(path);
    return remote(path, () -> repository.published(path));
  }

  /**
   * The size of the version's files in bytes, or -1 when the repository does not say; nothing is
   * downloaded. Each file is opened and closed again before its content is read, which over HTTPS
   * costs one request whose body is cut off after the headers.
   */
  long size(Driver driver, String version) throws DriverException {
    long total = 0;
    for (var artifact : driver.artifacts()) {
      var path = driver.file(artifact.artifact(), version);
      try {
        total = addLength(total, path);
      } catch (DriverException e) {
        if (e.failure() != NOT_FOUND || !artifact.optional()) {
          throw e;
        }
      }
    }
    return total;
  }

  // The version's files to download, without the optional parts that the repository does not have.
  List<Wanted> wanted(Driver driver, String version) throws DriverException {
    var wanted = new ArrayList<Wanted>();
    for (var artifact : driver.artifacts()) {
      var expected = expected(driver, artifact, version);
      if (expected != null) {
        wanted.add(expected);
      }
    }
    return wanted;
  }

  // The combined length is unknown if any individual length is unknown.
  long lengths(List<Wanted> wanted) throws DriverException {
    long total = 0;
    for (var file : wanted) {
      total = addLength(total, file.path());
    }
    return total;
  }

  // Even when a previous part had no length, check the remaining files before copying any.
  private long addLength(long total, String path) throws DriverException {
    try (var response = open(path)) {
      var length = response.length();
      if (length > maxSize) {
        throw new DriverException(TOO_LARGE, path);
      }
      return length < 0 || total < 0 ? -1 : total + length;
    } catch (IOException e) {
      throw network(path, e);
    }
  }

  Repository.Response open(String path) throws DriverException {
    checkCancelled(path);
    return remote(path, () -> repository.open(path));
  }

  // A file to download: where it is, its name in the version's folder, and its checksum.
  record Wanted(String path, String name, String expected, boolean bySha256) {
    void verify(String actual) throws DriverException {
      if (!expected.equals(actual)) {
        throw new DriverException(CHECKSUM_MISMATCH, path);
      }
    }
  }

  // The checksum the repository publishes beside the file, fetched over HTTPS as well. It shows
  // that a download is not damaged or cut short, but not that the repository serves a good file:
  // one that serves a bad file can serve a checksum to match. The waiting period before a release
  // is recommended is the answer to a bad release, not this. Null for an optional part that the
  // repository does not have.
  private Wanted expected(Driver driver, Driver.Part artifact, String version)
      throws DriverException {
    var path = driver.file(artifact.artifact(), version);
    var name = Driver.jarName(artifact.artifact(), version);
    var wanted = checksummed(path, name);
    if (artifact.optional() || wanted == null) {
      // A repository can publish a checksum without the corresponding file, and vice versa.
      try {
        remote(path, () -> repository.published(path));
      } catch (DriverException e) {
        if (e.failure() == NOT_FOUND && artifact.optional()) {
          return null;
        }
        throw e;
      }
    }
    if (wanted == null) {
      throw new DriverException(NO_CHECKSUM, path);
    }
    return wanted;
  }

  // The file with the checksum published beside it, of SHA-256 or else of SHA-1; null where the
  // repository has neither.
  private Wanted checksummed(String path, String name) throws DriverException {
    var sha256 = checksumIfFound(path + ".sha256", 64);
    if (sha256 != null) {
      return new Wanted(path, name, sha256, true);
    }
    var sha1 = checksumIfFound(path + ".sha1", 40);
    return sha1 == null ? null : new Wanted(path, name, sha1, false);
  }

  private String checksumIfFound(String path, int length) throws DriverException {
    try {
      return checksum(path, length);
    } catch (DriverException e) {
      if (e.failure() != NOT_FOUND) {
        throw e;
      }
      return null;
    }
  }

  // Verify the published checksum and return the SHA-256 digest for the local record.
  String copyJar(Wanted file, Repository.Response response, OutputStream out, Progress progress)
      throws DriverException {
    var sha256 = digest("SHA-256");
    if (file.bySha256()) {
      copy(file.path(), response, out, maxSize, progress, sha256);
      var recorded = HexFormat.of().formatHex(sha256.digest());
      file.verify(recorded);
      return recorded;
    }
    var sha1 = digest("SHA-1");
    copy(file.path(), response, out, maxSize, progress, sha256, sha1);
    file.verify(HexFormat.of().formatHex(sha1.digest()));
    return HexFormat.of().formatHex(sha256.digest());
  }

  private String checksum(String path, int length) throws DriverException {
    var text = new String(fetch(path, MAX_CHECKSUM_SIZE), StandardCharsets.US_ASCII).strip();
    // The file holds the hexadecimal digest, sometimes followed by the file's name.
    var blank = WHITESPACE.matcher(text);
    var digest = (blank.find() ? text.substring(0, blank.start()) : text).toLowerCase(Locale.ROOT);
    if (digest.length() != length || !digest.chars().allMatch(HexFormat::isHexDigit)) {
      throw new DriverException(INVALID_RESPONSE, path);
    }
    return digest;
  }

  private byte[] fetch(String path, int limit) throws DriverException {
    var out = new ByteArrayOutputStream();
    try (var response = open(path)) {
      copy(path, response, out, limit, Progress.NONE);
    } catch (IOException e) {
      throw network(path, e);
    }
    return out.toByteArray();
  }

  private void copy(
      String path,
      Repository.Response response,
      OutputStream out,
      long limit,
      Progress progress,
      MessageDigest... digests)
      throws DriverException {
    if (response.length() > limit) {
      throw new DriverException(TOO_LARGE, path);
    }
    var buffer = new byte[64 * 1024];
    long done = 0;
    while (true) {
      checkCancelled(path);
      int n;
      try {
        n = response.body().read(buffer);
      } catch (IOException e) {
        throw broken(path, e);
      }
      if (n < 0) {
        return;
      }
      done += n;
      if (done > limit) {
        throw new DriverException(TOO_LARGE, path);
      }
      for (var digest : digests) {
        digest.update(buffer, 0, n);
      }
      try {
        out.write(buffer, 0, n);
      } catch (IOException e) {
        throw storage(e);
      }
      progress.update(done, response.length());
    }
  }

  private interface Call<T> {
    T run() throws IOException, InterruptedException;
  }

  private static <T> T remote(String path, Call<T> call) throws DriverException {
    try {
      return call.run();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new DriverException(CANCELLED, path, e);
    } catch (NoSuchFileException e) {
      throw new DriverException(NOT_FOUND, path, e);
    } catch (IOException e) {
      throw network(path, e);
    }
  }

  private static DriverException network(String path, IOException e) {
    if (Thread.currentThread().isInterrupted()) {
      return new DriverException(CANCELLED, path, e);
    }
    if (e instanceof ProtocolException) {
      return new DriverException(INVALID_RESPONSE, path, e);
    }
    boolean answeredBadly = e instanceof Refused
        || e instanceof HttpTimeoutException && !(e instanceof HttpConnectTimeoutException);
    return new DriverException(answeredBadly ? UNAVAILABLE : NO_NETWORK, path, e);
  }

  // Once the repository has answered, a response that breaks off is its failure, not the network's
  // absence.
  private static DriverException broken(String path, IOException e) {
    if (Thread.currentThread().isInterrupted()) {
      return new DriverException(CANCELLED, path, e);
    }
    return new DriverException(
        e instanceof ProtocolException ? INVALID_RESPONSE : UNAVAILABLE, path, e);
  }

  private static List<String> parse(String path, byte[] xml) throws DriverException {
    try {
      var factory = DocumentBuilderFactory.newInstance();
      factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
      // Metadata has no DTD; one that brings any, or entities from elsewhere, is refused.
      factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
      factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
      factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
      factory.setXIncludeAware(false);
      factory.setExpandEntityReferences(false);
      var builder = factory.newDocumentBuilder();
      // Its default handler prints errors to the console as well as throwing them.
      builder.setErrorHandler(new DefaultHandler());
      var nodes = builder.parse(new ByteArrayInputStream(xml)).getElementsByTagName("version");
      var versions = new ArrayList<String>();
      for (int i = 0; i < nodes.getLength(); i++) {
        var node = nodes.item(i);
        if (node.getParentNode().getNodeName().equals("versions")) {
          versions.add(node.getTextContent().strip());
        }
      }
      return versions;
    } catch (ParserConfigurationException e) {
      throw new IllegalStateException(e);
    } catch (SAXException | IOException e) {
      throw new DriverException(INVALID_RESPONSE, path, e);
    }
  }

  static MessageDigest digest(String algorithm) {
    try {
      return MessageDigest.getInstance(algorithm);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
