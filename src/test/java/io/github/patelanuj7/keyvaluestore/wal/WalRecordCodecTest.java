package io.github.patelanuj7.keyvaluestore.wal;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.patelanuj7.keyvaluestore.store.KeyValueLimits;
import java.nio.ByteBuffer;
import java.util.Random;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.constraints.LongRange;
import org.junit.jupiter.api.Test;

class WalRecordCodecTest {

  @Test
  void roundTripsSet() {
    assertRoundTrip(WalRecord.set(1, "k", "hello".getBytes(UTF_8)));
  }

  @Test
  void roundTripsDelete() {
    assertRoundTrip(WalRecord.delete(Long.MAX_VALUE, "gone"));
  }

  @Test
  void roundTripsEmptyValue() {
    assertRoundTrip(WalRecord.set(7, "empty", new byte[0]));
  }

  @Test
  void roundTripsMaximumKeyAndDefaultMaximumValue() {
    byte[] value = new byte[KeyValueLimits.DEFAULT_MAX_VALUE_BYTES];
    new Random(1).nextBytes(value);
    assertRoundTrip(WalRecord.set(2, "é".repeat(128), value));
  }

  @Test
  void roundTripsHardMaximumValue() {
    assertRoundTrip(WalRecord.set(3, "big", new byte[KeyValueLimits.HARD_MAX_VALUE_BYTES]));
  }

  @Test
  void layoutMatchesDocumentedFormat() {
    ByteBuffer buf = WalRecordCodec.encode(WalRecord.set(5, "ab", new byte[] {9}));
    assertThat(buf.remaining()).isEqualTo(8 + 17 + 2 + 1);
    assertThat(buf.getInt(0)).as("length = bytes after crc").isEqualTo(17 + 2 + 1);
    assertThat(buf.getLong(8)).as("seq").isEqualTo(5);
    assertThat(buf.get(16)).as("type").isEqualTo((byte) 1);
    assertThat(buf.getInt(17)).as("keyLen").isEqualTo(2);
    assertThat(new String(buf.array(), 21, 2, UTF_8)).as("key").isEqualTo("ab");
    assertThat(buf.getInt(23)).as("valLen").isEqualTo(1);
    assertThat(buf.get(27)).as("value").isEqualTo((byte) 9);
  }

  @Test
  void everyStrictPrefixIsIncomplete() {
    ByteBuffer full = WalRecordCodec.encode(WalRecord.set(1, "key", "value".getBytes(UTF_8)));
    for (int len = 0; len < full.remaining(); len++) {
      ByteBuffer prefix = full.duplicate().limit(len);
      assertThat(WalRecordCodec.decode(prefix, 0))
          .as("prefix of %d bytes", len)
          .isInstanceOf(WalRecordCodec.Incomplete.class);
    }
  }

  @Test
  void everySingleBitFlipIsDetected() {
    ByteBuffer original = WalRecordCodec.encode(WalRecord.set(1, "key", "value".getBytes(UTF_8)));
    for (int i = 0; i < original.remaining(); i++) {
      for (int bit = 0; bit < 8; bit++) {
        ByteBuffer copy = ByteBuffer.allocate(original.remaining()).put(original.duplicate());
        copy.flip();
        copy.put(i, (byte) (copy.get(i) ^ (1 << bit)));
        assertThat(WalRecordCodec.decode(copy, 0))
            .as("flip byte %d bit %d", i, bit)
            .isNotInstanceOf(WalRecordCodec.Valid.class);
      }
    }
  }

  @Test
  void zeroesAreInvalidNotIncomplete() {
    assertThat(WalRecordCodec.decode(ByteBuffer.allocate(64), 0))
        .isInstanceOf(WalRecordCodec.Invalid.class);
  }

  @Test
  void decodesAtAnOffsetWithoutMovingPosition() {
    ByteBuffer a = WalRecordCodec.encode(WalRecord.set(1, "a", new byte[] {1}));
    ByteBuffer b = WalRecordCodec.encode(WalRecord.delete(2, "b"));
    ByteBuffer both = ByteBuffer.allocate(a.remaining() + b.remaining());
    int bOffset = a.remaining();
    both.put(a).put(b).flip();
    var result = (WalRecordCodec.Valid) WalRecordCodec.decode(both, bOffset);
    assertThat(result.record()).isEqualTo(WalRecord.delete(2, "b"));
    assertThat(both.position()).isZero();
  }

  @Provide
  Arbitrary<String> keys() {
    return Arbitraries.strings()
        .withCharRange('!', '~')
        .withChars('é', 'ß', '中')
        .ofMinLength(1)
        .ofMaxLength(80);
  }

  @Property(tries = 300)
  void roundTripsArbitraryRecords(
      @ForAll @LongRange(min = 1) long seq,
      @ForAll("keys") String key,
      @ForAll byte[] value,
      @ForAll boolean delete) {
    assertRoundTrip(delete ? WalRecord.delete(seq, key) : WalRecord.set(seq, key, value));
  }

  private static void assertRoundTrip(WalRecord record) {
    ByteBuffer buf = WalRecordCodec.encode(record);
    assertThat(buf.remaining()).isEqualTo(WalRecordCodec.encodedSize(record));
    var result = WalRecordCodec.decode(buf, 0);
    assertThat(result).isInstanceOf(WalRecordCodec.Valid.class);
    var valid = (WalRecordCodec.Valid) result;
    assertThat(valid.record()).isEqualTo(record);
    assertThat(valid.size()).isEqualTo(buf.remaining());
  }
}
