package io.github.patelanuj7.keyvaluestore.wal;

import static java.nio.charset.StandardCharsets.US_ASCII;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Optional;
import java.util.zip.CRC32C;

/**
 * The fixed-size header at the start of every WAL segment file.
 *
 * <pre>
 * | magic "SKVWAL01" (8) | version int32 | startSeq int64 | crc32c int32 over the previous 20 |
 * </pre>
 *
 * @param startSeq the sequence number of the first record this segment holds (or will hold)
 */
public record WalSegmentHeader(long startSeq) {

  /** Encoded size in bytes. */
  public static final int BYTES = 8 + 4 + 8 + 4;

  /** Current format version. */
  public static final int VERSION = 1;

  private static final byte[] MAGIC = "SKVWAL01".getBytes(US_ASCII);

  public ByteBuffer encode() {
    ByteBuffer buf = ByteBuffer.allocate(BYTES);
    buf.put(MAGIC).putInt(VERSION).putLong(startSeq);
    CRC32C crc = new CRC32C();
    crc.update(buf.array(), 0, BYTES - 4);
    buf.putInt((int) crc.getValue());
    return buf.flip();
  }

  /**
   * Decodes a header from the first {@link #BYTES} bytes of {@code buf}.
   *
   * @return the header, or empty if the magic, version or checksum is wrong
   */
  public static Optional<WalSegmentHeader> decode(ByteBuffer buf) {
    if (buf.limit() < BYTES) {
      return Optional.empty();
    }
    byte[] magic = new byte[MAGIC.length];
    buf.get(0, magic);
    CRC32C crc = new CRC32C();
    crc.update(buf.slice(0, BYTES - 4));
    if (!Arrays.equals(magic, MAGIC)
        || buf.getInt(8) != VERSION
        || (int) crc.getValue() != buf.getInt(BYTES - 4)) {
      return Optional.empty();
    }
    return Optional.of(new WalSegmentHeader(buf.getLong(12)));
  }
}
