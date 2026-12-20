package dev.hoori.db.core.driver;

import static dev.hoori.db.core.driver.DriverException.Failure.NOT_A_DRIVER;

import dev.hoori.db.core.document.DocumentDriver;
import java.io.IOException;
import java.net.MalformedURLException;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLClassLoader;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;

/**
 * Loads one version of a driver from its checked jars. Class loader ownership passes to
 * {@link LoadedDriver} only after construction succeeds.
 */
sealed class DriverLoader extends URLClassLoader {
  private static final String BRIDGES = "dev.hoori.db.core.document.mongo.";
  private static final String TLS_SOCKET_FACTORY = "dev.hoori.db.core.connect.TlsSocketFactory";
  private static final ClassLoader CORE = DriverLoader.class.getClassLoader();

  private DriverLoader(String name, URL[] urls) {
    super(name, urls, ClassLoader.getPlatformClassLoader());
  }

  @Override
  protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
    if (name.equals(TLS_SOCKET_FACTORY)) {
      var loaded = CORE.loadClass(name);
      if (resolve) {
        resolveClass(loaded);
      }
      return loaded;
    }
    return super.loadClass(name, resolve);
  }

  static LoadedDriver open(Driver driver, String version, List<URL> files) throws DriverException {
    var name = driver.artifact() + "-" + version;
    var urls = files.toArray(URL[]::new);
    var bridged = driver.driverClass().startsWith(BRIDGES);
    var loader = bridged ? new Bridging(name, urls) : new DriverLoader(name, urls);
    try {
      var type = Class.forName(driver.driverClass(), true, loader);
      var made = type.getDeclaredConstructor().newInstance();
      if (bridged && made instanceof DocumentDriver documents) {
        return new LoadedDriver(documents, loader);
      }
      return new LoadedDriver((java.sql.Driver) made, loader);
    } catch (ReflectiveOperationException | ClassCastException | LinkageError e) {
      try {
        loader.close();
      } catch (IOException suppressed) {
        e.addSuppressed(suppressed);
      }
      throw new DriverException(NOT_A_DRIVER, driver.driverClass(), e);
    }
  }

  // Bypass Java's jar cache. On Windows a cached file cannot be deleted after the loader closes.
  @Override
  public URL findResource(String name) {
    return uncached(super.findResource(name));
  }

  @Override
  public Enumeration<URL> findResources(String name) throws IOException {
    return Collections.enumeration(Collections.list(super.findResources(name)).stream()
        .map(DriverLoader::uncached)
        .toList());
  }

  // Also defines core's bridge from core's own file, so that it links against the driver's classes,
  // and lets it see core's other classes, the values it speaks in, from core's class loader. The
  // driver's own classes see nothing of core: none of them names it.
  private static final class Bridging extends DriverLoader {

    Bridging(String name, URL[] urls) {
      super(name, urls);
    }

    @Override
    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
      synchronized (getClassLoadingLock(name)) {
        var loaded = findLoadedClass(name);
        if (loaded == null) {
          if (name.startsWith(BRIDGES)) {
            loaded = bridge(name);
          } else if (name.startsWith("dev.hoori.db.core.")) {
            loaded = CORE.loadClass(name);
          } else {
            return super.loadClass(name, resolve);
          }
        }
        if (resolve) {
          resolveClass(loaded);
        }
        return loaded;
      }
    }

    private Class<?> bridge(String name) throws ClassNotFoundException {
      var file = name.replace('.', '/') + ".class";
      try (var in = CORE.getResourceAsStream(file)) {
        if (in == null) {
          throw new ClassNotFoundException(name);
        }
        var bytes = in.readAllBytes();
        return defineClass(name, bytes, 0, bytes.length, DriverLoader.class.getProtectionDomain());
      } catch (IOException e) {
        throw new ClassNotFoundException(name, e);
      }
    }
  }

  // Opens a URL as Java does, but without its cache of jar: files.
  private static final URLStreamHandler RESOURCE_HANDLER = new URLStreamHandler() {
    @Override
    protected URLConnection openConnection(URL url) throws IOException {
      URLConnection connection;
      try {
        connection = url.toURI().toURL().openConnection();
      } catch (URISyntaxException e) {
        throw new IOException(e);
      }
      connection.setUseCaches(false);
      return connection;
    }
  };

  private static URL uncached(URL url) {
    if (url == null) {
      return null;
    }
    try {
      return URL.of(url.toURI(), RESOURCE_HANDLER);
    } catch (URISyntaxException | MalformedURLException _) {
      return url; // read through the cache, as Java reads it
    }
  }
}
