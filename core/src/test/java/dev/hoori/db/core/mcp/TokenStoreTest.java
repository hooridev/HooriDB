package dev.hoori.db.core.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TokenStoreTest {

  @TempDir
  Path folder;

  @Test
  void createsOwnerOnly256BitTokenAndLoadsItAgain() throws IOException {
    var store = new TokenStore(folder);
    assertNull(store.loadExisting());

    var created = store.loadOrCreate();
    assertEquals(64, created.length(), "256-bit hex token");
    assertTrue(created.matches("[0-9a-f]{64}"), created);
    assertEquals(created, store.loadOrCreate());
    assertEquals(created, store.loadExisting());

    if (folder.getFileSystem().supportedFileAttributeViews().contains("posix")) {
      assertEquals(
          "rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(store.file())));
    }
  }

  @Test
  void regenerateReplacesTokenAndFixesPermissions() throws IOException {
    var store = new TokenStore(folder);
    var first = store.loadOrCreate();
    var second = store.regenerate();
    assertNotEquals(first, second);
    assertEquals(second, store.loadExisting());
    assertTrue(TokenStore.matches(second, second));
    assertFalse(TokenStore.matches(second, first));
    assertFalse(TokenStore.matches(second, null));
    assertFalse(TokenStore.matches(null, second));
    assertFalse(TokenStore.matches("", ""));
  }

  @Test
  void refusesFileReadableByOthersOnPosix() throws IOException {
    assumeTrue(folder.getFileSystem().supportedFileAttributeViews().contains("posix"));
    var store = new TokenStore(folder);
    var token = store.loadOrCreate();
    Files.setPosixFilePermissions(store.file(), PosixFilePermissions.fromString("rw-r--r--"));

    var error = assertThrows(IOException.class, store::loadOrCreate);
    assertTrue(error.getMessage().contains("other users"), error.getMessage());
    assertFalse(error.getMessage().contains(token), "never leak token in error");

    // Regenerating atomically replaces with owner-only permissions.
    var fresh = store.regenerate();
    assertNotEquals(token, fresh);
    assertEquals(
        "rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(store.file())));
  }

  @Test
  void refusesSymbolicLink() throws IOException {
    assumeTrue(folder.getFileSystem().supportedFileAttributeViews().contains("posix"));
    var target = Files.writeString(folder.resolve("other"), "a".repeat(64));
    var store = new TokenStore(folder);
    Files.createSymbolicLink(store.file(), target);

    var error = assertThrows(IOException.class, store::loadOrCreate);
    assertTrue(error.getMessage().contains("symbolic link"), error.getMessage());
  }

  @Test
  void refusesCorruptedTokenWithoutEchoingContents() throws IOException {
    var store = new TokenStore(folder);
    var bad = "super-secret-short";
    Files.writeString(store.file(), bad);
    if (folder.getFileSystem().supportedFileAttributeViews().contains("posix")) {
      Files.setPosixFilePermissions(store.file(), PosixFilePermissions.fromString("rw-------"));
    }

    var error = assertThrows(IOException.class, store::loadOrCreate);
    assertFalse(error.getMessage().contains(bad), error.getMessage());
  }
}
