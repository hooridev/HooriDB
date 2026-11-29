package dev.hoori.db.core.sql;

import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;
import java.util.function.ToIntFunction;

/** The order of completions: what fits what was typed best comes first. */
public final class Ranking {

  /** The priority of what ranks before every other match, such as a join from a foreign key. */
  public static final int FIRST = 3;

  private Ranking() {}

  /**
   * The candidates whose names match what was typed, whatever the case, all of them for nothing
   * typed: first those of priority {@link #FIRST}, then prefix matches, then by priority (highest
   * first, such as the columns of the statement's tables), preferring word-boundary / acronym
   * matches ({@code cid} → {@code customer_id}, {@code oi} → {@code order_items}) over mid-word
   * substrings; among equals by name, whatever the case, then as written.
   */
  public static <T> List<T> rank(
      Collection<T> candidates, Function<T, String> name, ToIntFunction<T> priority, String typed) {
    var lower = typed.toLowerCase(Locale.ROOT);
    return candidates.stream()
        .filter(c -> lower.isEmpty() || matches(name.apply(c), lower))
        .sorted(Comparator.comparing((T c) -> priority.applyAsInt(c) < FIRST)
            .thenComparing(c -> !startsWith(name.apply(c), lower))
            .thenComparing(Comparator.comparingInt(priority).reversed())
            .thenComparing(c -> !boundaryMatch(name.apply(c), lower))
            .thenComparing(name, String.CASE_INSENSITIVE_ORDER)
            .thenComparing(name))
        .toList();
  }

  private static boolean startsWith(String candidate, String lowerTyped) {
    return candidate.regionMatches(true, 0, lowerTyped, 0, lowerTyped.length());
  }

  private static boolean matches(String candidate, String lowerTyped) {
    return candidate.toLowerCase(Locale.ROOT).contains(lowerTyped)
        || boundaryMatch(candidate, lowerTyped);
  }

  /**
   * Whether {@code lowerTyped} matches {@code candidate} at word boundaries (CamelHumps /
   * snake_case initials): every matched character either continues right after the previous match
   * or lands at a word boundary (index 0, after {@code _}/{@code -}/{@code .}/space, or at an
   * uppercase letter after a lowercase letter).
   */
  static boolean boundaryMatch(String candidate, String lowerTyped) {
    if (lowerTyped.isEmpty()) {
      return true;
    }
    int n = candidate.length();
    int m = lowerTyped.length();
    if (m > n) {
      return false;
    }
    return matchBoundary(candidate, lowerTyped, 0, 0, false, new java.util.BitSet());
  }

  // failed: the states (ci, ti) after a match that are known not to lead to one, so that a name of
  // many like word starts is not tried in every order again.
  private static boolean matchBoundary(
      String candidate,
      String lowerTyped,
      int ci,
      int ti,
      boolean contiguous,
      java.util.BitSet failed) {
    if (ti == lowerTyped.length()) {
      return true;
    }
    int state = ci * (lowerTyped.length() + 1) + ti;
    if (contiguous && failed.get(state)) {
      return false;
    }
    char want = lowerTyped.charAt(ti);
    int n = candidate.length();
    // Contiguous continuation from the previously matched character.
    if (contiguous
        && ci < n
        && Character.toLowerCase(candidate.charAt(ci)) == want
        && matchBoundary(candidate, lowerTyped, ci + 1, ti + 1, true, failed)) {
      return true;
    }
    // Jump to the next word boundary matching want.
    for (int i = ci; i < n; i++) {
      if (isWordStart(candidate, i)
          && Character.toLowerCase(candidate.charAt(i)) == want
          && matchBoundary(candidate, lowerTyped, i + 1, ti + 1, true, failed)) {
        return true;
      }
    }
    if (contiguous) {
      failed.set(state);
    }
    return false;
  }

  private static boolean isWordStart(String s, int i) {
    if (i == 0) {
      return true;
    }
    char prev = s.charAt(i - 1);
    char curr = s.charAt(i);
    if (prev == '_' || prev == '-' || prev == '.' || prev == ' ') {
      return curr != '_' && curr != '-' && curr != '.' && curr != ' ';
    }
    return Character.isLowerCase(prev) && Character.isUpperCase(curr);
  }
}
