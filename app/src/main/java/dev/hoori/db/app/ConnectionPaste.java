package dev.hoori.db.app;

import dev.hoori.db.core.connection.ConnectionString;
import dev.hoori.db.core.connection.Provider;
import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.function.Supplier;

/** A recognized connection string, including the provider that parsed it. */
record ConnectionPaste(Provider provider, ConnectionString value) {
  /**
   * Match the inserted text even when the paste happened inside an existing host. A malformed
   * connection string must be rejected before the text reaches the host field.
   */
  static Optional<ConnectionPaste> parse(String before, String after, Supplier<String> clipboard) {
    var edit = inserted(before, after);
    if (edit == null) {
      return Optional.empty();
    }
    var read = clipboard.get();
    var clip = read == null ? "" : read.strip();
    var candidates = new LinkedHashSet<String>();
    // The text box can normalize spaces and control characters on paste.
    if (!clip.isEmpty() && squeezed(after).contains(squeezed(clip))) {
      candidates.add(clip);
    }
    candidates.add(edit.strip());
    candidates.add(after.strip());
    for (var candidate : candidates) {
      for (var provider : Provider.values()) {
        var parsed = provider.traits().connectionString(candidate);
        if (parsed.isPresent()) {
          return Optional.of(new ConnectionPaste(provider, parsed.get()));
        }
      }
    }
    return Optional.empty();
  }

  private static String squeezed(String text) {
    return text.replaceAll("[\\s\\p{Z}\\p{Cntrl}]", "");
  }

  /** What one edit put in where it was more than one character, as a paste does; else null. */
  private static String inserted(String before, String after) {
    int prefix = 0;
    int limit = Math.min(before.length(), after.length());
    while (prefix < limit && before.charAt(prefix) == after.charAt(prefix)) {
      prefix++;
    }
    int suffix = 0;
    while (suffix < limit - prefix
        && before.charAt(before.length() - 1 - suffix)
            == after.charAt(after.length() - 1 - suffix)) {
      suffix++;
    }
    return after.length() - prefix - suffix > 1
        ? after.substring(prefix, after.length() - suffix)
        : null;
  }

  String note() {
    if (value.unused().isEmpty() && value.otherHosts().isEmpty()) {
      return null;
    }
    if (value.otherHosts().isEmpty()) {
      return "Not used: " + String.join(", ", value.unused());
    }
    if (value.unused().isEmpty()) {
      return "Other hosts not used: " + String.join(", ", value.otherHosts());
    }
    return "Other hosts not used: "
        + String.join(", ", value.otherHosts())
        + ". Not used: "
        + String.join(", ", value.unused());
  }
}
