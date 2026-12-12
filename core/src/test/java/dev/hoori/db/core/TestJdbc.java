package dev.hoori.db.core;

import java.lang.reflect.Proxy;
import java.sql.SQLException;

/** Supplies the JDBC calls a test expects without implementing the whole driver interface. */
public final class TestJdbc {
  private TestJdbc() {}

  @FunctionalInterface
  public interface Answer {
    Object answer(String method, Object[] arguments) throws SQLException;
  }

  /** Answers by method name and arguments. An unanswered boolean defaults to false. */
  public static <T> T fake(Class<T> type, Answer answer) {
    return type.cast(Proxy.newProxyInstance(
        type.getClassLoader(), new Class<?>[] {type}, (_, method, arguments) -> {
          var result = answer.answer(method.getName(), arguments);
          return result == null && method.getReturnType() == boolean.class ? false : result;
        }));
  }
}
