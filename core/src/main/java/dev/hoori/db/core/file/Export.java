package dev.hoori.db.core.file;

import dev.hoori.db.core.AtomicFile;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.data.Page;
import dev.hoori.db.core.data.Rows;
import dev.hoori.db.core.query.QueryException;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Rows written to a file in a format, as they are read: into a file of its own beside the one
 * asked for, which takes the place of that one only once it is whole, so that a failure or a cancel
 * leaves the folder as it was. A new file gets the permissions the system gives a new file there,
 * not those of a temporary one, and one that replaces a file gets that file's, so that a private
 * file stays private; where the file system has POSIX permissions, the file of its own is
 * readable by its owner alone while the rows go into it.
 */
public final class Export {

  // What file systems refuse in a name, Windows' among them, and the names of its devices.
  private static final Pattern REFUSED = Pattern.compile("[\\x00-\\x1F<>:\"/\\\\|?*]");
  private static final Pattern DEVICE =
      Pattern.compile("(?i)con|prn|aux|nul|(?:com|lpt)[0-9\u00b9\u00b2\u00b3]");

  private Export() {}

  /**
   * The text a sample of whole values would write, without the encoding's byte order mark.
   * Uses the same writer and character checks as a file, without opening one.
   *
   * @throws IllegalArgumentException if the sample contains a partial value
   * @throws IOException if a value cannot be written in the format
   */
  public static String preview(Format format, Page sample) throws IOException {
    var out = new ByteArrayOutputStream();
    var writer = RowWriter.of(format, out);
    writer.fields(sample.fields());
    for (var row : sample.rows()) {
      writer.row(row);
    }
    writer.finish();
    var encoding = format instanceof Format.Delimited d ? d.encoding() : Encoding.UTF_8;
    var text = out.toString(encoding.charset());
    return encoding.marked() && !text.isEmpty() ? text.substring(1) : text;
  }

  /** What reads the rows, as {@link Rows#each} with its columns: the number of rows. */
  @FunctionalInterface
  public interface Reading {
    long read(Rows.Each each) throws QueryException, IOException;
  }

  /**
   * Writes what the reading gives to the file in the format, replacing a file of that name once
   * it is whole: the number of rows.
   *
   * <p>The call blocks; an interrupt of the calling thread cancels the reading, as {@link
   * Rows#each} says, and the file asked for stays as it was.
   *
   * @throws IOException where the file could not be written or put in its place, or a value
   *     cannot be written in the encoding
   * @throws QueryException as the reading failed
   */
  public static long write(Path file, Format format, Reading reading)
      throws IOException, QueryException {
    try (var pending = AtomicFile.withDefaultPermissions(file)) {
      var part = pending.path();
      long rows;
      try (var out = new BufferedOutputStream(
          Files.newOutputStream(part, StandardOpenOption.WRITE), 64 * 1024)) {
        var writer = RowWriter.of(format, out);
        rows = reading.read(writer);
        writer.finish();
      }
      replace(pending, file);
      return rows;
    }
  }

  private static void replace(AtomicFile pending, Path file) throws IOException {
    try {
      pending.replace();
    } catch (AtomicMoveNotSupportedException e) {
      var refused = new FileSystemException(
          file.toString(),
          null,
          "its file system cannot put a file in the place of another in one step");
      refused.initCause(e);
      throw refused;
    }
  }

  /**
   * The names of the tables' files in one folder, in their order: each table's name with the
   * format's extension, what a file system refuses in a name replaced by {@code _}, and a number
   * after a name that an earlier one has already, in any case, as two tables whose names differ in
   * case alone would on Windows.
   */
  public static List<String> fileNames(List<Table> tables, Format format) {
    var taken = new HashSet<String>();
    var names = new ArrayList<String>();
    for (var table : tables) {
      var base = base(table.name());
      var name = base;
      for (var n = 2; !taken.add(name.toLowerCase(Locale.ROOT)); n++) {
        name = base + "-" + n;
      }
      names.add(name + "." + format.extension());
    }
    return names;
  }

  // Windows drops the dots and spaces a name ends with, and takes a name whose part before its
  // first dot is a device's for the device, as NUL.backup.csv for NUL.
  private static String base(String name) {
    var base = REFUSED.matcher(name).replaceAll("_");
    var end = base.length();
    while (end > 0
        && (base.charAt(end - 1) == '.' || Character.isWhitespace(base.charAt(end - 1)))) {
      end--;
    }
    base = base.substring(0, end).strip();
    if (base.isEmpty()) {
      return "_";
    }
    var dot = base.indexOf('.');
    var stem = (dot < 0 ? base : base.substring(0, dot)).stripTrailing();
    return DEVICE.matcher(stem).matches() ? stem + "_" + base.substring(stem.length()) : base;
  }
}
