package io.github.patelanuj7.keyvaluestore.store;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetEncoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

/**
 * Size and character rules for keys and values.
 *
 * <p>Keys are 1 to {@value #MAX_KEY_BYTES} bytes when encoded as UTF-8 and may not contain
 * whitespace, control characters or unpaired surrogates. These rules keep keys safe to embed in the
 * line-based text protocol, where a space separates the key from the value.
 *
 * @param maxValueBytes the largest value accepted, in bytes
 */
public record KeyValueLimits(int maxValueBytes) {

  /** Maximum key length in UTF-8 bytes. */
  public static final int MAX_KEY_BYTES = 256;

  /**
   * Largest value size any store may be configured with: 16 MiB. The WAL decoder uses this bound to
   * reject implausible record lengths, so it must not depend on per-store configuration.
   */
  public static final int HARD_MAX_VALUE_BYTES = 16 * 1024 * 1024;

  /** Default maximum value size: 64 KiB. */
  public static final int DEFAULT_MAX_VALUE_BYTES = 64 * 1024;

  /** Limits with the default 64 KiB value size. */
  public static final KeyValueLimits DEFAULT = new KeyValueLimits(DEFAULT_MAX_VALUE_BYTES);

  public KeyValueLimits {
    if (maxValueBytes < 0 || maxValueBytes > HARD_MAX_VALUE_BYTES) {
      throw new IllegalArgumentException(
          "maxValueBytes must be between 0 and %d: %d"
              .formatted(HARD_MAX_VALUE_BYTES, maxValueBytes));
    }
  }

  /**
   * Validates a key and returns its UTF-8 encoding.
   *
   * @throws IllegalArgumentException if the key is empty, too long, or contains a forbidden
   *     character
   */
  public static byte[] validateKey(String key) {
    Objects.requireNonNull(key, "key");
    if (key.isEmpty()) {
      throw new IllegalArgumentException("key must not be empty");
    }
    for (int i = 0; i < key.length(); ) {
      int cp = key.codePointAt(i);
      if (Character.isWhitespace(cp) || Character.isSpaceChar(cp) || Character.isISOControl(cp)) {
        throw new IllegalArgumentException(
            "key contains whitespace or control character U+%04X".formatted(cp));
      }
      i += Character.charCount(cp);
    }
    byte[] encoded = encodeStrict(key);
    if (encoded.length > MAX_KEY_BYTES) {
      throw new IllegalArgumentException(
          "key is %d bytes, max is %d".formatted(encoded.length, MAX_KEY_BYTES));
    }
    return encoded;
  }

  /**
   * Validates a value's size.
   *
   * @throws IllegalArgumentException if the value is larger than {@link #maxValueBytes()}
   */
  public void validateValue(byte[] value) {
    Objects.requireNonNull(value, "value");
    if (value.length > maxValueBytes) {
      throw new IllegalArgumentException(
          "value is %d bytes, max is %d".formatted(value.length, maxValueBytes));
    }
  }

  private static byte[] encodeStrict(String key) {
    CharsetEncoder encoder =
        StandardCharsets.UTF_8
            .newEncoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT);
    try {
      ByteBuffer buf = encoder.encode(CharBuffer.wrap(key));
      byte[] out = new byte[buf.remaining()];
      buf.get(out);
      return out;
    } catch (CharacterCodingException e) {
      throw new IllegalArgumentException("key is not valid UTF-8 (unpaired surrogate)", e);
    }
  }
}
