package dev.hoori.db.core.connect;

import java.util.Arrays;
import java.util.Objects;

/**
 * Secrets used while opening one connection: the database password, optional SSH password or key
 * passphrase, and optional TLS client key passphrase. Callers own the arrays and should {@link
 * #wipe()} copies when done.
 */
public record Credentials(char[] password, char[] sshSecret, char[] tlsPassphrase) {

  public static final Credentials EMPTY = new Credentials(new char[0], new char[0], new char[0]);

  public Credentials {
    Objects.requireNonNull(password, "password");
    Objects.requireNonNull(sshSecret, "sshSecret");
    Objects.requireNonNull(tlsPassphrase, "tlsPassphrase");
  }

  /** Credentials with only a database password. */
  public static Credentials of(char[] password) {
    return new Credentials(password, new char[0], new char[0]);
  }

  /** Independent copies of all secret arrays. */
  public Credentials copy() {
    return new Credentials(password.clone(), sshSecret.clone(), tlsPassphrase.clone());
  }

  /** Overwrites all secret arrays with NUL characters. */
  public void wipe() {
    Arrays.fill(password, '\0');
    Arrays.fill(sshSecret, '\0');
    Arrays.fill(tlsPassphrase, '\0');
  }

  /** Whether any secret is non-empty and appears inside {@code text}. */
  public boolean appearsIn(String text) {
    return text != null
        && (contains(text, password) || contains(text, sshSecret) || contains(text, tlsPassphrase));
  }

  /** Checks whether {@code secret} appears in {@code text} without allocating a {@link String}. */
  public static boolean contains(String text, char[] secret) {
    if (text == null || secret.length == 0 || secret.length > text.length()) {
      return false;
    }
    for (int i = 0; i + secret.length <= text.length(); i++) {
      if (matchesAt(text, i, secret)) {
        return true;
      }
    }
    return false;
  }

  private static boolean matchesAt(String text, int offset, char[] secret) {
    for (int j = 0; j < secret.length; j++) {
      if (text.charAt(offset + j) != secret[j]) {
        return false;
      }
    }
    return true;
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof Credentials other
        && Arrays.equals(password, other.password)
        && Arrays.equals(sshSecret, other.sshSecret)
        && Arrays.equals(tlsPassphrase, other.tlsPassphrase);
  }

  @Override
  public int hashCode() {
    return Objects.hash(
        Arrays.hashCode(password), Arrays.hashCode(sshSecret), Arrays.hashCode(tlsPassphrase));
  }

  @Override
  public String toString() {
    return "Credentials[password="
        + (password.length > 0 ? "***" : "")
        + ", sshSecret="
        + (sshSecret.length > 0 ? "***" : "")
        + ", tlsPassphrase="
        + (tlsPassphrase.length > 0 ? "***" : "")
        + "]";
  }
}
