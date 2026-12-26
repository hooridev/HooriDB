package dev.hoori.db.core.driver;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DriverPropertyInfo;
import java.sql.SQLFeatureNotSupportedException;
import java.util.Properties;
import java.util.logging.Logger;

/** Loaded from a test JAR, each version answers with its own manifest. */
public final class CatalogDriver implements java.sql.Driver, InvocationHandler {
  private static final String PREFIX = "jdbc:fake:";

  @Override
  public Connection connect(String url, Properties info) {
    var loader = getClass().getClassLoader();
    if (Thread.currentThread().getContextClassLoader() != loader) {
      throw new AssertionError("Wrong driver context");
    }
    if (!url.startsWith(PREFIX)) {
      return null;
    }
    return (Connection) Proxy.newProxyInstance(loader, new Class<?>[] {Connection.class}, this);
  }

  @Override
  public Object invoke(Object proxy, Method method, Object[] args) {
    return method.getName().equals("getCatalog")
        ? getClass().getPackage().getImplementationVersion()
        : null;
  }

  @Override
  public boolean acceptsURL(String url) {
    return url.startsWith(PREFIX);
  }

  @Override
  public DriverPropertyInfo[] getPropertyInfo(String url, Properties info) {
    return new DriverPropertyInfo[0];
  }

  @Override
  public int getMajorVersion() {
    return 1;
  }

  @Override
  public int getMinorVersion() {
    return 0;
  }

  @Override
  public boolean jdbcCompliant() {
    return false;
  }

  @Override
  public Logger getParentLogger() throws SQLFeatureNotSupportedException {
    throw new SQLFeatureNotSupportedException();
  }
}
