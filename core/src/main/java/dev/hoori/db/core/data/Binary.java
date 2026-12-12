package dev.hoori.db.core.data;

import java.util.Arrays;
import java.util.HexFormat;

/**
 * Binary data, whole or, beyond {@link Rows#LIMIT} bytes, its start, with its full length in
 * bytes. It compares by its content.
 */
public record Binary(byte[] bytes, long length) {

  public Binary {
    bytes = bytes.clone();
  }

  /** A copy of the bytes that were read. */
  @Override
  public byte[] bytes() {
    return bytes.clone();
  }

  /** At most the first given number of bytes, retaining the original length. */
  public Binary prefix(int limit) {
    return bytes.length <= limit ? this : new Binary(Arrays.copyOf(bytes, limit), length);
  }

  /** Whether the data is longer than what was read. */
  public boolean cut() {
    return bytes.length < length;
  }

  @Override
  public boolean equals(Object other) {
    return other == this || other instanceof Binary binary && sameContent(binary);
  }

  // Both comparisons can use the private arrays directly. The public accessor copies them.
  private boolean sameContent(Binary other) {
    return length == other.length && Arrays.equals(bytes, other.bytes);
  }

  int compareBytes(Binary other) {
    return Arrays.compareUnsigned(bytes, other.bytes);
  }

  @Override
  public int hashCode() {
    return 31 * Arrays.hashCode(bytes) + Long.hashCode(length);
  }

  @Override
  public String toString() {
    return "Binary[" + HexFormat.of().formatHex(bytes) + (cut() ? "…" : "") + ", " + length + "]";
  }
}
