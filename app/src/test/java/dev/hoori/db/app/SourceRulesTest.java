package dev.hoori.db.app;

import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.hoori.db.core.SourceRules;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

class SourceRulesTest {

  @Test
  void theAppKeepsTheRulesOfItsSources() {
    var problems = SourceRules.problems(Path.of(""));
    assertTrue(problems.isEmpty(), () -> String.join("\n", problems));
  }
}
