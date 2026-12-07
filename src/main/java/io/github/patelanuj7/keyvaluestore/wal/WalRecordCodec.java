package io.github.patelanuj7.keyvaluestore.wal;

import static java.nio.charset.StandardCharsets.UTF_8;

import io.github.patelanuj7.keyvaluestore.store.KeyValueLimits;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.util.zip.CRC32C;

/**
 * Binary encoding of a {@link WalRecord}. All integers are big-endian.
 *
 * <pre>
 * +-----------+-----------+---------+---------+-----------+-----+-----------+-------+
 * | length    | crc32c    | seq     | type    | keyLen    | key | valLen    | value |
 * | int32     | int32     | int64   | int8    | int32     |     | int32     |       |
 * +-----------+-----------+---------+---------+-----------+-----+-----------+-------+
 *              \__ covers everything from seq to the end of the record ___________/
 * length = number of bytes after the crc field (the "body")
 * type   = 1 (SET) or 2 (DELETE, valLen = 0)
 * </pre>
 *
 * <p>The length prefix lets a reader find the end of a record without parsing it, and tells it when
 * the file ends before the record does (a torn write). The CRC32C detects any corruption of the
 * body, including a body that was cut short or a length field that points to the wrong place.
 */
public final class WalRecordCodec {

  /** Bytes before the body: the length and CRC fields. */
  public static final int PREFIX_BYTES = 8;

  /** Body bytes excluding the key and value: seq, type, keyLen and valLen. */
  public static final int FIXED_BODY_BYTES = 8 + 1 + 4 + 4;

  /** Largest body any valid record can have. Larger length fields are rejected as corrupt. */
  public static final int MAX_BODY_BYTES =
      FIXED_BODY_BYTES + KeyValueLimits.MAX_KEY_BYTES + KeyValueLimits.HARD_MAX_VALUE_BYTES;

  private WalRecordCodec() {}

  /** Returns the number of bytes {@code record} occupies when encoded. */
  public static int encodedSize(WalRecord record) {
    return PREFIX_BYTES
        + FIXED_BODY_BYTES
        + record.key().getBytes(UTF_8).length
        + record.value().length;
  }

  /** Encodes {@code record} into a new buffer, positioned at 0 and ready to be written. */
  public static ByteBuffer encode(WalRecord record) {
    byte[] key = record.key().getBytes(UTF_8);
    byte[] value = record.value();
    int body = FIXED_BODY_BYTES + key.length + value.length;
    ByteBuffer buf = ByteBuffer.allocate(PREFIX_BYTES + body);
    buf.putInt(body);
    buf.putInt(0); // CRC placeholder, filled in below
    buf.putLong(record.seq());
    buf.put(record.type().code());
    buf.putInt(key.length);
    buf.put(key);
    buf.putInt(value.length);
    buf.put(value);
    CRC32C crc = new CRC32C();
    crc.update(buf.array(), PREFIX_BYTES, body);
    buf.putInt(4, (int) crc.getValue());
    return buf.flip();
  }

  /** The outcome of decoding at one offset. */
  public sealed interface Result {}

  /** A complete record whose checksum and structure are valid. */
  public record Valid(WalRecord record, int size) implements Result {}

  /** The data ends before the record does: a torn write, or the end of the log. */
  public record Incomplete(String reason) implements Result {}

  /** The bytes cannot be a record written by this codec. */
  public record Invalid(String reason) implements Result {}

  /**
   * Decodes the record that starts at absolute {@code offset} in {@code buf}. Only bytes between
   * {@code offset} and {@code buf.limit()} are considered. Does not change the buffer's position.
   */
  public static Result decode(ByteBuffer buf, int offset) {
    int available = buf.limit() - offset;
    if (available < PREFIX_BYTES) {
      return new Incomplete("only %d bytes left, need %d for length+crc".formatted(available, 8));
    }
    int body = buf.getInt(offset);
    if (body < FIXED_BODY_BYTES || body > MAX_BODY_BYTES) {
      return new Invalid("implausible record length " + body);
    }
    if (available < PREFIX_BYTES + body) {
      return new Incomplete(
          "record needs %d bytes, only %d left".formatted(PREFIX_BYTES + body, available));
    }
    int storedCrc = buf.getInt(offset + 4);
    CRC32C crc = new CRC32C();
    crc.update(buf.slice(offset + PREFIX_BYTES, body));
    if ((int) crc.getValue() != storedCrc) {
      return new Invalid("checksum mismatch");
    }
    return parseBody(buf.slice(offset + PREFIX_BYTES, body), body);
  }

  private static Result parseBody(ByteBuffer b, int body) {
    long seq = b.getLong();
    WalRecord.Type type = WalRecord.Type.fromCode(b.get());
    int keyLen = b.getInt();
    if (type == null) {
      return new Invalid("unknown record type");
    }
    if (seq < 1) {
      return new Invalid("non-positive seq " + seq);
    }
    if (keyLen < 1 || keyLen > KeyValueLimits.MAX_KEY_BYTES) {
      return new Invalid("bad key length " + keyLen);
    }
    if (FIXED_BODY_BYTES + keyLen > body) {
      return new Invalid("key overruns record");
    }
    byte[] keyBytes = new byte[keyLen];
    b.get(keyBytes);
    int valLen = b.getInt();
    if (valLen < 0 || FIXED_BODY_BYTES + keyLen + valLen != body) {
      return new Invalid("value length %d inconsistent with record length".formatted(valLen));
    }
    if (type == WalRecord.Type.DELETE && valLen != 0) {
      return new Invalid("DELETE record with a value");
    }
    byte[] value = new byte[valLen];
    b.get(value);
    String key;
    try {
      key =
          UTF_8
              .newDecoder()
              .onMalformedInput(CodingErrorAction.REPORT)
              .onUnmappableCharacter(CodingErrorAction.REPORT)
              .decode(ByteBuffer.wrap(keyBytes))
              .toString();
    } catch (CharacterCodingException e) {
      return new Invalid("key is not valid UTF-8");
    }
    return new Valid(new WalRecord(seq, type, key, value), PREFIX_BYTES + body);
  }
}
