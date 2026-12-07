package io.github.patelanuj7.keyvaluestore.wal;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.patelanuj7.keyvaluestore.store.CorruptLogException;
import io.github.patelanuj7.keyvaluestore.testing.TestDir;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class WalSegmentTest {

  @TestDir Path dir;

  @Test
  void headerRoundTripsAndRejectsDamage() {
    ByteBuffer buf = new WalSegmentHeader(42).encode();
    assertThat(WalSegmentHeader.decode(buf)).contains(new WalSegmentHeader(42));
    for (int i = 0; i < WalSegmentHeader.BYTES; i++) {
      ByteBuffer copy = ByteBuffer.allocate(WalSegmentHeader.BYTES).put(buf.duplicate()).flip();
      copy.put(i, (byte) (copy.get(i) ^ 0x10));
      assertThat(WalSegmentHeader.decode(copy)).as("damaged byte %d", i).isEmpty();
    }
  }

  @Test
  void segmentNamesSortNumerically() {
    assertThat(WalSegments.fileName(7)).isEqualTo("wal-00000000000000000007.log");
    assertThat(WalSegments.parseStartSeq("wal-00000000000000000007.log")).hasValue(7);
    assertThat(WalSegments.parseStartSeq("wal-7.log")).isEmpty();
    assertThat(WalSegments.parseStartSeq("snapshot-1.snap")).isEmpty();
  }

  @Test
  void writerAndReaderRoundTripRecordsAcrossSegments() throws Exception {
    List<WalRecord> written = new ArrayList<>();
    try (WalWriter writer = WalWriter.open(dir, 200, null, 1, 0)) {
      for (int seq = 1; seq <= 20; seq++) {
        WalRecord r =
            seq % 5 == 0
                ? WalRecord.delete(seq, "k" + seq)
                : WalRecord.set(seq, "k" + seq, ("v" + seq).getBytes(UTF_8));
        writer.append(r);
        written.add(r);
      }
    }

    List<WalSegments.SegmentFile> segments = WalSegments.list(dir);
    assertThat(segments).hasSizeGreaterThan(1);
    List<WalRecord> read = new ArrayList<>();
    long expectedStart = 1;
    for (WalSegments.SegmentFile segment : segments) {
      assertThat(segment.startSeq()).isEqualTo(expectedStart);
      WalSegmentReader.Scan scan = WalSegmentReader.scan(segment.path(), read::add);
      assertThat(scan.torn()).isFalse();
      assertThat(Files.size(segment.path())).isLessThanOrEqualTo(200);
      expectedStart = scan.lastSeq() + 1;
    }
    assertThat(read).isEqualTo(written);
    assertThat(WalSegments.listTemporary(dir)).isEmpty();
  }

  @Test
  void rollIsANoOpOnAnEmptySegment() throws Exception {
    try (WalWriter writer = WalWriter.open(dir, 1 << 20, null, 1, 0)) {
      writer.roll(1);
      writer.roll(1);
    }
    assertThat(WalSegments.list(dir)).hasSize(1);
  }

  @Test
  void reportsTornTailWithoutThrowing() throws Exception {
    Path segment = writeSegment(3);
    long size = Files.size(segment);
    Files.write(segment, new byte[] {0, 0, 0, 40, 1, 2}, java.nio.file.StandardOpenOption.APPEND);

    WalSegmentReader.Scan scan = WalSegmentReader.scan(segment, r -> {});
    assertThat(scan.torn()).isTrue();
    assertThat(scan.validLength()).isEqualTo(size);
    assertThat(scan.records()).isEqualTo(3);
    assertThat(scan.lastSeq()).isEqualTo(3);
  }

  @Test
  void badRecordFollowedByValidRecordIsCorruption() throws Exception {
    Path segment = writeSegment(3);
    byte[] bytes = Files.readAllBytes(segment);
    bytes[WalSegmentHeader.BYTES + 12] ^= 1; // inside the first record's body
    Files.write(segment, bytes);

    assertThatThrownBy(() -> WalSegmentReader.scan(segment, r -> {}))
        .isInstanceOf(CorruptLogException.class)
        .hasMessageContaining("followed by a valid record");
  }

  @Test
  void nonConsecutiveSeqIsCorruption() throws Exception {
    try (WalWriter writer = WalWriter.open(dir, 1 << 20, null, 1, 0)) {
      writer.append(WalRecord.set(1, "a", new byte[0]));
      writer.append(WalRecord.set(3, "b", new byte[0]));
    }
    Path segment = WalSegments.list(dir).get(0).path();
    assertThatThrownBy(() -> WalSegmentReader.scan(segment, r -> {}))
        .isInstanceOf(CorruptLogException.class)
        .hasMessageContaining("expected seq 2 but found 3");
  }

  private Path writeSegment(int records) throws Exception {
    try (WalWriter writer = WalWriter.open(dir, 1 << 20, null, 1, 0)) {
      for (int seq = 1; seq <= records; seq++) {
        writer.append(WalRecord.set(seq, "key" + seq, ("value" + seq).getBytes(UTF_8)));
      }
    }
    return WalSegments.list(dir).get(0).path();
  }
}
