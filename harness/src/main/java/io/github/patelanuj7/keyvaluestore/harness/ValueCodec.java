package io.github.patelanuj7.keyvaluestore.harness;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.util.HexFormat;
import java.util.Optional;
import java.util.zip.CRC32C;

/**
 * Encodes which operation wrote a value, so that any value read back can be traced to exactly one
 * write. A value is {@code <opId>:<checksum>}, where the op id is {@code i<iteration>c<client>n<n>}
 * and the checksum is a CRC32C of the key and the op id. A value for the wrong key, a truncated
 * value or a mangled one fails the checksum.
 */
final class ValueCodec {

  private ValueCodec() {}

  static String opId(int iteration, int client, long n) {
    return "i" + iteration + "c" + client + "n" + n;
  }

  static String encode(String key, String opId) {
    return opId + ":" + checksum(key, opId);
  }

  /** Returns the op id that wrote {@code value} to {@code key}, or empty if it is not genuine. */
  static Optional<String> decode(String key, String value) {
    int colon = value.lastIndexOf(':');
    if (colon <= 0) {
      return Optional.empty();
    }
    String opId = value.substring(0, colon);
    return value.substring(colon + 1).equals(checksum(key, opId))
        ? Optional.of(opId)
        : Optional.empty();
  }

  private static String checksum(String key, String opId) {
    CRC32C crc = new CRC32C();
    crc.update((key + "|" + opId).getBytes(UTF_8));
    return HexFormat.of().toHexDigits((int) crc.getValue());
  }
}
