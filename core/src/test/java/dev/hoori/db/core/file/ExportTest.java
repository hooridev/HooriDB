package dev.hoori.db.core.file;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import dev.hoori.db.core.catalog.Database;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.data.Field;
import dev.hoori.db.core.data.Kind;
import dev.hoori.db.core.data.Page;
import dev.hoori.db.core.query.QueryException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ExportTest {

  @TempDir
  Path dir;

  private static final List<Field> FIELDS = List.of(new Field("id", "integer", Kind.INTEGER));

  private List<Path> files() throws IOException {
    try (Stream<Path> files = Files.list(dir)) {
      return files.sorted().toList();
    }
  }

  @Test
  void previewsTheFileTextWithItsQuotingAndEncodingChecks() throws Exception {
    var sample = new Page(List.of(new Field("city", "text", Kind.TEXT)), List.of(List.of("東京;大阪")));
    var csv = Format.Delimited.CSV.withDelimiter(';');
    assertEquals(
        "city\r\n\"東京;大阪\"\r\n", Export.preview(csv.withEncoding(Encoding.UTF_16LE), sample));
    assertThrows(
        IOException.class, () -> Export.preview(csv.withEncoding(Encoding.ISO_8859_1), sample));
    assertEquals("{\"city\":\"東京;大阪\"}\n", Export.preview(Format.Json.LINES, sample));
  }

  @Test
  void replacesTheFileOnceItIsWhole() throws Exception {
    var file = dir.resolve("t.csv");
    Files.writeString(file, "old");
    var rows = Export.write(file, Format.Delimited.CSV, each -> {
      each.fields(FIELDS);
      each.row(List.of(1L));
      each.row(List.of(2L));
      return 2;
    });
    assertEquals(2, rows);
    assertEquals("id\r\n1\r\n2\r\n", Files.readString(file));
    assertEquals(List.of(file), files());
  }

  @Test
  void makesTheFileWithThePermissionsOfAnyNewFile() throws Exception {
    assumeTrue(dir.getFileSystem().supportedFileAttributeViews().contains("posix"));
    var made = Files.createFile(dir.resolve("made"));
    var file = dir.resolve("t.csv");
    Export.write(file, Format.Delimited.CSV, each -> {
      each.fields(FIELDS);
      return 0;
    });
    assertEquals(Files.getPosixFilePermissions(made), Files.getPosixFilePermissions(file));
  }

  @Test
  void aPrivateFileReplacedStaysPrivateAndTheRowsAreNeverReadableByOthers() throws Exception {
    assumeTrue(dir.getFileSystem().supportedFileAttributeViews().contains("posix"));
    var file = dir.resolve("t.csv");
    Files.writeString(file, "old");
    var owner = PosixFilePermissions.fromString("rw-------");
    Files.setPosixFilePermissions(file, owner);
    var staged = new ArrayList<Set<PosixFilePermission>>();
    Export.write(file, Format.Delimited.CSV, each -> {
      each.fields(FIELDS);
      each.row(List.of(1L));
      // The file of its own, which holds the rows while they are written.
      for (var other : files()) {
        if (!other.equals(file)) {
          staged.add(Files.getPosixFilePermissions(other));
        }
      }
      return 1;
    });
    assertEquals(List.of(owner), staged);
    assertEquals(owner, Files.getPosixFilePermissions(file));
    assertEquals("id\r\n1\r\n", Files.readString(file));
    // One that others may read stays so too.
    var shared = PosixFilePermissions.fromString("rw-r--r--");
    Files.setPosixFilePermissions(file, shared);
    Export.write(file, Format.Delimited.CSV, each -> {
      each.fields(FIELDS);
      return 0;
    });
    assertEquals(shared, Files.getPosixFilePermissions(file));
  }

  @Test
  void leavesTheFolderAsItWasWhereTheReadingFails() throws Exception {
    var file = dir.resolve("t.json");
    Files.writeString(file, "old");
    var failure = QueryException.of(QueryException.Failure.CANCELLED, "");
    var thrown = assertThrows(
        QueryException.class,
        () -> Export.write(file, Format.Json.ARRAY, e -> {
          e.fields(FIELDS);
          e.row(List.of(1L));
          throw failure;
        }));
    assertEquals(failure, thrown);
    assertEquals("old", Files.readString(file));
    assertEquals(List.of(file), files());
    assertThrows(
        IOException.class,
        () -> Export.write(dir.resolve("new.csv"), Format.Json.LINES, e -> {
          throw new IOException("disk full");
        }));
    assertEquals(List.of(file), files());
  }

  @Test
  void cleansUpTheCompleteExportWhenTheDestinationCannotBeReplaced() throws Exception {
    var folder = Files.createDirectory(dir.resolve("existing"));
    var original = Files.writeString(folder.resolve("notes"), "keep");
    assertThrows(
        IOException.class,
        () -> Export.write(folder, Format.Json.ARRAY, each -> {
          each.fields(FIELDS);
          each.row(List.of(1L));
          return 1;
        }));
    assertEquals("keep", Files.readString(original));
    assertEquals(List.of(folder), files());
  }

  @Test
  void namesFilesAsFileSystemsTakeThemOncePerFolder() {
    var db = new Database("db", false);
    var tables = Stream.of(
            "orders",
            "Orders",
            "a/b:c?",
            "con",
            "dots...",
            "orders",
            "a .",
            " . ",
            "NUL.backup",
            "lpt1 .old",
            "COM0.log",
            "console")
        .map(name -> new Table(db, name, Table.Kind.TABLE))
        .toList();
    assertEquals(
        List.of(
            "orders.csv",
            "Orders-2.csv",
            "a_b_c_.csv",
            "con_.csv",
            "dots.csv",
            "orders-3.csv",
            "a.csv",
            "_.csv",
            "NUL_.backup.csv",
            "lpt1_ .old.csv",
            "COM0_.log.csv",
            "console.csv"),
        Export.fileNames(tables, Format.Delimited.CSV));
  }
}
