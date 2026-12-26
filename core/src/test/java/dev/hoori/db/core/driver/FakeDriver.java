package dev.hoori.db.core.driver;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassTransform;
import java.lang.constant.ClassDesc;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

/** Builds test JARs for the isolated driver loader. */
public final class FakeDriver {

  static final Driver DRIVER = new Driver("dev.hoori.fake", "fake-jdbc", "fake.jdbc.FakeDriver");

  private FakeDriver() {}

  /** A driver whose connections answer {@code getCatalog()} with the version. */
  static byte[] jar(String version) throws IOException {
    return jar(DRIVER, CatalogDriver.class, version);
  }

  /**
   * Packages an already compiled test driver under the name the loader expects. Only the class
   * declaration changes, so the template must use only JDK types and never name itself.
   */
  public static byte[] jar(Driver driver, Class<? extends java.sql.Driver> template, String version)
      throws IOException {
    var name = driver.driverClass();
    // A reused constructor stack map can still name the original class as the type of this.
    var format = ClassFile.of(
        ClassFile.ConstantPoolSharingOption.NEW_POOL,
        ClassFile.StackMapsOption.GENERATE_STACK_MAPS);
    var manifest = new Manifest();
    manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
    manifest.getMainAttributes().put(Attributes.Name.IMPLEMENTATION_VERSION, version);
    var bytes = new ByteArrayOutputStream();
    try (var in = template.getResourceAsStream(template.getSimpleName() + ".class");
        var jar = new JarOutputStream(bytes, manifest)) {
      var model = format.parse(Objects.requireNonNull(in, template.getName()).readAllBytes());
      jar.putNextEntry(new JarEntry(name.replace('.', '/') + ".class"));
      jar.write(format.transformClass(model, ClassDesc.of(name), ClassTransform.ACCEPT_ALL));
      jar.closeEntry();
    }
    return bytes.toByteArray();
  }

  /** A JAR with one text file, whose manifest names the class path, if there is one. */
  static byte[] plain(String classPath) {
    var manifest = new Manifest();
    manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
    if (classPath != null) {
      manifest.getMainAttributes().put(Attributes.Name.CLASS_PATH, classPath);
    }
    var bytes = new ByteArrayOutputStream();
    try (var jar = new JarOutputStream(bytes, manifest)) {
      jar.putNextEntry(new JarEntry("hello.txt"));
      jar.write("hello".getBytes(StandardCharsets.UTF_8));
      jar.closeEntry();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return bytes.toByteArray();
  }
}
