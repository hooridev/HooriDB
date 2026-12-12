package dev.hoori.db.core.driver;

import static dev.hoori.db.core.driver.DriverException.Failure.CANCELLED;
import static dev.hoori.db.core.driver.DriverException.Failure.CHECKSUM_MISMATCH;
import static dev.hoori.db.core.driver.DriverException.Failure.CLASS_PATH_IN_MANIFEST;
import static dev.hoori.db.core.driver.DriverException.Failure.NOT_A_DRIVER;
import static dev.hoori.db.core.driver.DriverException.Failure.NOT_DOWNLOADED;
import static dev.hoori.db.core.driver.DriverException.Failure.NOT_FOUND;
import static dev.hoori.db.core.driver.DriverException.Failure.NO_NETWORK;
import static dev.hoori.db.core.driver.DriverException.Failure.NO_SPACE;
import static dev.hoori.db.core.driver.DriverException.Failure.STORAGE;
import static dev.hoori.db.core.driver.DriverException.Failure.TOO_OLD;
import static dev.hoori.db.core.driver.DriverException.Failure.UNAVAILABLE;
import static dev.hoori.db.core.driver.DriverException.checkCancelled;
import static dev.hoori.db.core.driver.DriverException.storage;
import static dev.hoori.db.core.driver.DriverSource.digest;

import dev.hoori.db.core.driver.DriverSource.Wanted;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.MalformedURLException;
import java.net.URL;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.jar.Attributes;
import java.util.jar.JarFile;

/**
 * Drivers downloaded from a repository into a folder, with a sub-folder per artifact and version
 * such as {@code org.postgresql/postgresql/42.7.14/}, which holds the driver's file and those of its
 * {@link Driver.Part parts}. A version's folder is complete or absent: a download fills a temporary
 * folder and renames it into place, and a delete removes the driver's file first, so that a file
 * that cannot be deleted, as one that is open on Windows, leaves it whole. Each file has matched
 * the repository's checksum, which is recorded beside it and checked again before the file is
 * loaded. What is downloaded works without a network. Every method blocks; interrupting the thread
 * cancels it with {@link DriverException.Failure#CANCELLED} and leaves the thread interrupted,
 * except while a driver's own class initialization runs during {@link #load}, which cannot be
 * interrupted.
 */
public final class DriverStore {

  /** How long a release must have been published before it is recommended. */
  public static final Duration WAITING_PERIOD = Duration.ofDays(3);

  static final long MAX_DRIVER_SIZE = 64L << 20;
  // How many stable releases, newest first, are asked for their date before giving up.
  static final int MAX_CANDIDATES = 5;
  // What a version's folder is published under, by its path.
  private static final ConcurrentHashMap<Path, Object> PUBLISHING = new ConcurrentHashMap<>();

  /**
   * The version to use, and whether it was chosen from what is downloaded, without a network.
   *
   * @param version the version, or null where none of the newest few releases qualifies
   * @param choices what the repository offered, which named it or none; null when it was chosen
   *     offline
   */
  public record Recommended(String version, boolean offline, Choices choices) {}

  /**
   * The stable versions that can be chosen, newest first; the recommended one among them, or null
   * when none of the newest few qualifies; and when the versions newer than it were published, for
   * those the repository gives a date.
   */
  public record Choices(
      List<String> versions, String recommended, Map<String, Instant> published) {}

  /** How far a download is: bytes so far and in all, or -1 when that is not known. */
  @FunctionalInterface
  public interface Progress {
    Progress NONE = (_, _) -> {};

    void update(long done, long total);
  }

  /** The room left on the disk of a folder, in bytes; tests hand a store one of their own. */
  @FunctionalInterface
  interface Space {
    Space DISK = folder -> Files.getFileStore(folder).getUsableSpace();

    long usable(Path folder) throws IOException;
  }

  private final Path folder;
  private final DriverSource source;
  private final Space space;

  public DriverStore(Path folder, Repository repository) {
    this(folder, repository, MAX_DRIVER_SIZE, Space.DISK);
  }

  DriverStore(Path folder, Repository repository, long maxSize) {
    this(folder, repository, maxSize, Space.DISK);
  }

  DriverStore(Path folder, Repository repository, long maxSize, Space space) {
    this.folder = folder;
    this.source = new DriverSource(repository, maxSize);
    this.space = space;
  }

  /** The versions the repository has of the driver, newest first. */
  public List<String> versions(Driver driver) throws DriverException {
    return source.versions(driver);
  }

  /** When the repository got the version, or empty when it does not say. */
  public Optional<Instant> published(Driver driver, String version) throws DriverException {
    return source.published(driver, version);
  }

  /**
   * The size of the version's files in bytes, or -1 when the repository does not say; nothing is
   * downloaded. Each file is opened and closed again before its content is read, which over HTTPS
   * costs one request whose body is cut off after the headers.
   */
  public long size(Driver driver, String version) throws DriverException {
    taken(driver, version);
    return source.size(driver, version);
  }

  /**
   * Where the version's file is under the repository, such as {@code
   * org/postgresql/postgresql/42.7.14/postgresql-42.7.14.jar}, for showing to the user.
   */
  public String address(Driver driver, String version) {
    return driver.file(version);
  }

  /** {@link #recommended(Driver, Instant, Duration)} with the default waiting period. */
  public Recommended recommended(Driver driver, Instant now) throws DriverException {
    return recommended(driver, now, WAITING_PERIOD);
  }

  /**
   * The newest stable release that was published at least the waiting period before now. A bad
   * release is usually noticed and withdrawn within days, so a younger one is never recommended,
   * though it can still be downloaded by name. Only the newest few releases are asked for their
   * date; when none of them qualifies, the version is null, with the choices read. When the
   * repository cannot be reached or fails,
   * this is the newest stable version that is downloaded and matches its record, and {@link
   * DriverException.Failure#NO_NETWORK} or {@link DriverException.Failure#UNAVAILABLE} only when
   * there is none.
   */
  public Recommended recommended(Driver driver, Instant now, Duration waitingPeriod)
      throws DriverException {
    try {
      var choices = choices(driver, now, waitingPeriod);
      return new Recommended(choices.recommended(), false, choices);
    } catch (DriverException e) {
      if (e.failure() != NO_NETWORK && e.failure() != UNAVAILABLE) {
        throw e;
      }
      // A version on disk was either recommended when it was downloaded or chosen on purpose,
      // which is good enough offline, so its age is not checked again and no dates are kept.
      for (var version : downloaded(driver)) {
        if (Maven.isStable(version) && driver.takes(version) && complete(driver, version)) {
          return new Recommended(version, true, null);
        }
      }
      throw e;
    }
  }

  /** The versions to choose from, with the default waiting period; it needs the repository. */
  public Choices choices(Driver driver, Instant now) throws DriverException {
    return choices(driver, now, WAITING_PERIOD);
  }

  private Choices choices(Driver driver, Instant now, Duration waitingPeriod)
      throws DriverException {
    var latest = now.minus(waitingPeriod);
    // shortcut: pre-releases cannot be chosen; offer them when a user needs one.
    var versions = versions(driver).stream().filter(Maven::isStable).toList();
    var dates = new HashMap<String, Instant>();
    for (var version : versions.subList(0, Math.min(MAX_CANDIDATES, versions.size()))) {
      Optional<Instant> published;
      try {
        published = published(driver, version);
      } catch (DriverException e) {
        if (e.failure() == NOT_FOUND) {
          continue;
        }
        throw e;
      }
      // Without a date, a version cannot be shown to have waited.
      if (published.isPresent() && !published.get().isAfter(latest)) {
        return new Choices(versions, version, Map.copyOf(dates));
      }
      published.ifPresent(date -> dates.put(version, date));
    }
    return new Choices(versions, null, Map.copyOf(dates));
  }

  /**
   * Downloads the version into the folder, unless it is there already and matches its record. Its
   * files go into a temporary folder, which takes the version's name only once each file matched
   * its checksum. Two downloads of one version at once both succeed with one of their results.
   */
  public void download(Driver driver, String version, Progress progress) throws DriverException {
    taken(driver, version);
    var jar = jar(driver, version);
    var path = driver.file(version);
    checkCancelled(path);
    if (complete(driver, version)) {
      return;
    }
    var wanted = source.wanted(driver, version);
    var dir = jar.getParent();
    Path temporary = null;
    long needed = 1 << 20; // a megabyte, and the files' length once it is known
    try {
      Files.createDirectories(dir.getParent());
      // Its name starts with a dot, which no version does, so nothing lists or loads it.
      temporary = Files.createTempDirectory(dir.getParent(), "." + version + ".");
      // One file is read at a time, to its end, so that no response waits unread behind another.
      // Of several, each is opened once before to learn their length.
      long total = wanted.size() == 1 ? 0 : source.lengths(wanted);
      if (total > 0) {
        needed = total;
      }
      long before = 0;
      for (var file : wanted) {
        var response = source.open(file.path());
        try {
          long all = wanted.size() == 1 ? response.length() : total;
          if (all > 0) {
            needed = all;
          }
          before += transfer(file, response, temporary, progress, before, all);
        } finally {
          closeQuietly(response);
        }
      }
      checkCancelled(path);
      publish(temporary, dir, driver, version);
    } catch (IOException e) {
      throw full(dir, needed) ? new DriverException(NO_SPACE, path, e) : storage(e);
    } catch (DriverException e) {
      throw e.failure() == STORAGE && full(dir, needed)
          ? new DriverException(NO_SPACE, path, e)
          : e;
    } finally {
      deleteTree(temporary);
    }
  }

  // Copies the file into the folder, checks it against its checksum and manifest and writes its
  // record beside it; its size in bytes.
  private long transfer(
      Wanted file,
      Repository.Response response,
      Path folder,
      Progress progress,
      long start,
      long all)
      throws IOException, DriverException {
    var part = folder.resolve(file.name());
    Progress each = (done, _) -> progress.update(start + done, all);
    String recorded;
    try (var out = Files.newOutputStream(part)) {
      recorded = source.copyJar(file, response, out, each);
    }
    checkManifest(part, file.path());
    Files.writeString(recordOf(part), recorded, StandardCharsets.US_ASCII);
    return Files.size(part);
  }

  private static void closeQuietly(Repository.Response response) {
    try {
      response.close();
    } catch (IOException _) {
      // Read to its end or given up; nothing more comes of it.
    }
  }

  // Renaming a folder is atomic on Linux and Windows. Linux replaces an empty target and refuses
  // one with files; Windows refuses any target that exists. Either way a version that is there
  // and matches its record has been published by a concurrent download, and that one stands.
  private void publish(Path temporary, Path dir, Driver driver, String version)
      throws IOException, DriverException {
    // Within HooriDB one download at a time checks, discards and replaces a version, so that none
    // discards what another has just put there.
    synchronized (lock(dir)) {
      // A cancel while it waited for the lock leaves what is there.
      checkCancelled(driver.file(version));
      for (int attempt = 0; ; attempt++) {
        try {
          Files.move(temporary, dir, StandardCopyOption.ATOMIC_MOVE);
          return;
        } catch (IOException e) {
          if (complete(driver, version)) {
            return;
          }
          if (attempt > 0 || !Files.exists(dir)) {
            throw e;
          }
          // An earlier download that no longer matches its record, which this one replaces.
          checkCancelled(driver.file(version));
          discard(dir);
        }
      }
    }
  }

  /** The versions of the driver in the folder, newest first. */
  public List<String> downloaded(Driver driver) throws DriverException {
    var dir = folder.resolve(driver.group()).resolve(driver.artifact());
    checkCancelled(driver.base());
    if (!Files.isDirectory(dir)) {
      return List.of();
    }
    try (var entries = Files.list(dir)) {
      return entries
          .map(entry -> entry.getFileName().toString())
          .filter(Maven::isVersion)
          .filter(version -> present(driver, version))
          .sorted(Maven.NEWEST_FIRST)
          .toList();
    } catch (IOException e) {
      throw storage(e);
    } catch (UncheckedIOException e) {
      throw storage(e.getCause());
    }
  }

  /** The size in bytes of the version's downloaded files. */
  public long sizeOnDisk(Driver driver, String version) throws DriverException {
    var jar = jar(driver, version);
    checkCancelled(driver.file(version));
    try {
      long size = Files.size(jar);
      for (var part : driver.parts()) {
        var file = jar(driver, part.artifact(), version);
        if (Files.isRegularFile(file)) {
          size += Files.size(file);
        }
      }
      return size;
    } catch (NoSuchFileException e) {
      throw new DriverException(NOT_DOWNLOADED, driver.file(version), e);
    } catch (IOException e) {
      throw storage(e);
    }
  }

  /**
   * Deletes the version from the folder; a download in progress is not disturbed. It fails only
   * while nothing has changed, with {@link DriverException.Failure#STORAGE}: the version stays as
   * it was, downloaded and usable, as a loaded one does on Windows, whose file is open. Once its
   * file is gone the version is gone, and what is left of its folder is removed as far as it can
   * be.
   */
  public void delete(Driver driver, String version) throws DriverException {
    var jar = jar(driver, version);
    checkCancelled(driver.file(version));
    // Under the lock a download publishes by, so that what one publishes meanwhile stays.
    synchronized (lock(jar.getParent())) {
      try {
        Files.deleteIfExists(jar);
      } catch (IOException e) {
        throw storage(e);
      }
      // Without its file a folder is not a version, which no one lists or loads, and a download
      // of the version replaces it.
      try {
        discard(jar.getParent());
      } catch (IOException _) {
        // The record beside the file stays, in a folder that holds no version.
      }
    }
  }

  private static Object lock(Path dir) {
    return PUBLISHING.computeIfAbsent(dir.toAbsolutePath().normalize(), _ -> new Object());
  }

  /** Loads the downloaded version in a class loader of its own. */
  public LoadedDriver load(Driver driver, String version) throws DriverException {
    taken(driver, version);
    var jar = jar(driver, version);
    var path = driver.file(version);
    checkCancelled(path);
    // shortcut: a folder that cannot be read is reported as not downloaded, as if it were absent;
    // tell the two apart if users meet unreadable data folders.
    if (!Files.isRegularFile(jar)) {
      throw new DriverException(NOT_DOWNLOADED, path);
    }
    var urls = checkedUrls(driver, version);
    checkCancelled(path);
    // shortcut: the files are hashed and then opened again by the class loader, so a file replaced
    // in between loads unchecked; load from a snapshot in memory if that ever matters, though it
    // does not against whoever can write the data folder, who can replace the record or the app.
    return DriverLoader.open(driver, version, urls);
  }

  // The version's files, each checked against damage and accidental change since the download:
  // whoever can write the files can write their records as well.
  private List<URL> checkedUrls(Driver driver, String version) throws DriverException {
    var urls = new ArrayList<URL>();
    for (var artifact : driver.artifacts()) {
      var file = jar(driver, artifact.artifact(), version);
      var at = driver.file(artifact.artifact(), version);
      if (absent(artifact, file)) {
        continue;
      }
      if (!matchesRecord(file)) {
        throw new DriverException(
            Files.isRegularFile(file) ? CHECKSUM_MISMATCH : NOT_DOWNLOADED, at);
      }
      checkManifest(file, at);
      try {
        urls.add(file.toUri().toURL());
      } catch (MalformedURLException e) {
        throw new IllegalStateException(e);
      }
    }
    return urls;
  }

  private Path jar(Driver driver, String version) {
    return jar(driver, driver.artifact(), version);
  }

  // shortcut: two versions that differ only in letter case share a folder on a case-insensitive
  // file system; no driver publishes such versions, so they are not told apart.
  private Path jar(Driver driver, String artifact, String version) {
    var name = Driver.jarName(artifact, version);
    return folder
        .resolve(driver.group())
        .resolve(driver.artifact())
        .resolve(version)
        .resolve(name);
  }

  // Whether the version's files are there and match their records, an optional part where it is.
  private boolean complete(Driver driver, String version) throws DriverException {
    for (var artifact : driver.artifacts()) {
      var file = jar(driver, artifact.artifact(), version);
      if (absent(artifact, file)) {
        continue;
      }
      if (!matchesRecord(file)) {
        return false;
      }
    }
    return true;
  }

  // Whether each file of the version is there, as a listing tells, which reads none of them: an
  // optional part may be absent, never had.
  private boolean present(Driver driver, String version) {
    for (var artifact : driver.artifacts()) {
      var file = jar(driver, artifact.artifact(), version);
      if (!Files.isRegularFile(file) && !absent(artifact, file)) {
        return false;
      }
    }
    return true;
  }

  // An optional part that the version never had: neither its file nor its record is there. One of
  // them alone is a download damaged since.
  private static boolean absent(Driver.Part artifact, Path file) {
    return artifact.optional() && !Files.exists(file) && !Files.exists(recordOf(file));
  }

  private static Path recordOf(Path jar) {
    return jar.resolveSibling(jar.getFileName() + ".sha256");
  }

  // Also a version a profile chose before HooriDB needed a newer one.
  private static void taken(Driver driver, String version) throws DriverException {
    if (!driver.takes(version)) {
      throw new DriverException(
          TOO_OLD, driver.file(version) + " is older than " + driver.oldest());
    }
  }

  private static boolean matchesRecord(Path jar) throws DriverException {
    if (!Files.isRegularFile(jar)) {
      return false;
    }
    try {
      var recorded = Files.readString(recordOf(jar), StandardCharsets.US_ASCII).strip();
      var sha256 = digest("SHA-256");
      try (var in = Files.newInputStream(jar)) {
        var buffer = new byte[64 * 1024];
        for (int n; (n = in.read(buffer)) >= 0; ) {
          checkCancelled(jar.getFileName().toString());
          sha256.update(buffer, 0, n);
        }
      }
      return recorded.equals(HexFormat.of().formatHex(sha256.digest()));
    } catch (NoSuchFileException | CharacterCodingException _) {
      return false; // a record that is not one, which a download replaces
    } catch (IOException e) {
      throw storage(e);
    }
  }

  // The class loader would also load whatever the manifest's Class-Path names, none of it checked.
  private static void checkManifest(Path jar, String path) throws DriverException {
    try (var file = new JarFile(jar.toFile(), false)) {
      var manifest = file.getManifest();
      var classPath = manifest == null
          ? null
          : manifest.getMainAttributes().getValue(Attributes.Name.CLASS_PATH);
      if (classPath != null && !classPath.isBlank()) {
        throw new DriverException(CLASS_PATH_IN_MANIFEST, path);
      }
    } catch (IOException e) {
      if (Thread.currentThread().isInterrupted()) {
        throw new DriverException(CANCELLED, path, e);
      }
      throw new DriverException(NOT_A_DRIVER, "Not a JAR: " + path, e);
    }
  }

  // Java does not say why a write failed, so a disk with less room than the file is taken as why.
  private boolean full(Path dir, long needed) {
    var existing = dir.toAbsolutePath();
    while (existing != null && !Files.exists(existing)) {
      existing = existing.getParent();
    }
    try {
      return existing != null && space.usable(existing) < needed;
    } catch (IOException _) {
      return false;
    }
  }

  // Renames the folder away first, so that no one finds it half deleted.
  private static void discard(Path dir) throws IOException {
    var trash = dir.resolveSibling("." + dir.getFileName() + "." + UUID.randomUUID() + ".deleted");
    try {
      Files.move(dir, trash, StandardCopyOption.ATOMIC_MOVE);
    } catch (NoSuchFileException _) {
      return;
    }
    deleteTree(trash);
  }

  private static void deleteTree(Path dir) {
    if (dir == null) {
      return;
    }
    try (var paths = Files.walk(dir)) {
      for (var path : paths.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    } catch (IOException | UncheckedIOException _) {
      // What is left keeps a name that starts with a dot and is never listed or loaded.
    }
  }
}
