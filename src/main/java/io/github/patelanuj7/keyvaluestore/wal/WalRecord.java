package io.github.patelanuj7.keyvaluestore.wal;

import java.util.Arrays;
import java.util.HexFormat;
import java.util.Objects;

/**
 * One logical write in the write-ahead log.
 *
 * @param seq the record's sequence number; strictly increasing by one across the whole log
 * @param type whether this is a {@code SET} or a {@code DELETE}
 * @param key the key written
 * @param value the value for a {@code SET}; always empty for a {@code DELETE}. Not copied: callers
 *     hand over ownership of the array.
 */
public record WalRecord(long seq, Type type, String key, byte[] value) {

  /** The kind of write, with its one-byte on-disk code. */
  public enum Type {
    SET((byte) 1),
    DELETE((byte) 2);

    private final byte code;

    Type(byte code) {
      this.code = code;
    }

    public byte code() {
      return code;
    }

    /** Returns the type for an on-disk code, or {@code null} if the code is unknown. */
    public static Type fromCode(byte code) {
      return switch (code) {
        case 1 -> SET;
        case 2 -> DELETE;
        default -> null;
      };
    }
  }

  private static final byte[] EMPTY = new byte[0];

  public WalRecord {
    Objects.requireNonNull(type, "type");
    Objects.requireNonNull(key, "key");
    Objects.requireNonNull(value, "value");
    if (seq < 1) {
      throw new IllegalArgumentException("seq must be >= 1: " + seq);
    }
    if (type == Type.DELETE && value.length != 0) {
      throw new IllegalArgumentException("DELETE records carry no value");
    }
  }

  public static WalRecord set(long seq, String key, byte[] value) {
    return new WalRecord(seq, Type.SET, key, value);
  }

  public static WalRecord delete(long seq, String key) {
    return new WalRecord(seq, Type.DELETE, key, EMPTY);
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof WalRecord r
        && seq == r.seq
        && type == r.type
        && key.equals(r.key)
        && Arrays.equals(value, r.value);
  }

  @Override
  public int hashCode() {
    return Objects.hash(seq, type, key, Arrays.hashCode(value));
  }

  @Override
  public String toString() {
    String shown =
        value.length <= 16
            ? HexFormat.of().formatHex(value)
            : HexFormat.of().formatHex(value, 0, 16) + "...";
    return "WalRecord[seq=%d, %s %s, %d bytes: %s]".formatted(seq, type, key, value.length, shown);
  }
}
