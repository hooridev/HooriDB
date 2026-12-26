package dev.hoori.db.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SourceRulesTest {

  @Test
  void coreKeepsTheRulesOfItsSources() {
    var problems = SourceRules.problems(Path.of(""));
    assertTrue(problems.isEmpty(), () -> String.join("\n", problems));
  }

  @Test
  void aFindingFailsUntilTheBaselineListsItAndALineWhoseFindingIsGoneFailsToo(@TempDir Path dir)
      throws IOException {
    var module = dir.resolve("m");
    write(module.resolve("src/main/java/x/A.java"), """
        package x;

        class A {
          int pick(int a) {
            return a > 0 ? 1 : a < 0 ? -1 : 0;
          }

          // COLOUR and discoloured are left alone.
          void pickColour() {}

          void fail() {
            throw new RuntimeException("no");
          }

          Object open(java.sql.Connection c) throws Exception {
            return c.createStatement();
          }

          boolean sql(Object p) {
            return p == Provider.MYSQL;
          }
        }
        """);
    write(module.resolve("src/test/java/x/ATest.java"), """
        package x;

        class ATest {
          void waits() throws InterruptedException {
            Thread.sleep(10);
          }
        }
        """);
    var rules = new TreeSet<String>();
    SourceRules.findings(module).forEach(f -> rules.add(f.rule()));
    assertEquals(
        new TreeSet<>(
            List.of("S1186", "S112", "S2925", "S3358", "english", "journal", "providers")),
        rules);

    var ternary = "S3358 m/src/main/java/x/A.java#A.pick";
    write(module.resolve(SourceRules.BASELINE), ternary + "\n" + ternary + "\n");
    var problems = SourceRules.problems(module);
    assertEquals(7, problems.size(), () -> String.join("\n", problems));
    assertTrue(problems.getLast().endsWith("no longer found, delete the line [" + ternary + "]"));
  }

  private static void write(Path file, String text) throws IOException {
    Files.createDirectories(file.getParent());
    Files.writeString(file, text);
  }
}
