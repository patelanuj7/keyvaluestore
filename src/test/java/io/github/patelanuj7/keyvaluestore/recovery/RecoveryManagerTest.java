package io.github.patelanuj7.keyvaluestore.recovery;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.patelanuj7.keyvaluestore.store.CorruptLogException;
import io.github.patelanuj7.keyvaluestore.testing.TestDir;
import io.github.patelanuj7.keyvaluestore.wal.WalRecord;
import io.github.patelanuj7.keyvaluestore.wal.WalSegmentHeader;
import io.github.patelanuj7.keyvaluestore.wal.WalSegments;
import io.github.patelanuj7.keyvaluestore.wal.WalWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class RecoveryManagerTest {

  @TestDir Path dir;

  @Test
  void emptyDirectoryRecoversToNothing() throws Exception {
    RecoveryManager.Result result = RecoveryManager.recover(dir, new HashMap<>());
    assertThat(result.lastSeq()).isZero();
    assertThat(result.newestSegment()).isNull();
    assertThat(result.report().recordsReplayed()).isZero();
  }

  @Test
  void replaysAllSegmentsInOrder() throws Exception {
    List<WalRecord> written = write(30, 256);
    Map<String, byte[]> recovered = new HashMap<>();

    RecoveryManager.Result result = RecoveryManager.recover(dir, recovered);

    assertThat(recovered).containsOnlyKeys(expectedState(written).keySet());
    expectedState(written).forEach((k, v) -> assertThat(recovered.get(k)).isEqualTo(v));
    assertThat(result.report().recordsReplayed()).isEqualTo(30);
    assertThat(result.lastSeq()).isEqualTo(30);
    assertThat(result.report().segmentsReplayed()).isEqualTo(WalSegments.list(dir).size());
    assertThat(result.report().bytesTruncated()).isZero();
    assertThat(result.newestSegment().startSeq())
        .isEqualTo(WalSegments.list(dir).getLast().startSeq());
  }

  @Test
  void truncatesTornTailOfNewestSegment() throws Exception {
    write(5, 1 << 20);
    Path segment = WalSegments.list(dir).get(0).path();
    long goodLength = Files.size(segment);
    Files.write(segment, new byte[] {0, 0, 0, 30, 7, 7, 7}, StandardOpenOption.APPEND);

    RecoveryManager.Result result = RecoveryManager.recover(dir, new HashMap<>());

    assertThat(result.lastSeq()).isEqualTo(5);
    assertThat(result.report().bytesTruncated()).isEqualTo(7);
    assertThat(Files.size(segment)).isEqualTo(goodLength);
  }

  @Test
  void tornTailInOlderSegmentIsCorruption() throws Exception {
    write(30, 256);
    Path first = WalSegments.list(dir).get(0).path();
    Files.write(first, new byte[] {0, 0, 0, 30, 7}, StandardOpenOption.APPEND);

    assertThatThrownBy(() -> RecoveryManager.recover(dir, new HashMap<>()))
        .isInstanceOf(CorruptLogException.class)
        .hasMessageContaining("non-final segment");
  }

  @Test
  void missingMiddleSegmentIsDetectedAsAGap() throws Exception {
    write(30, 256);
    List<WalSegments.SegmentFile> segments = WalSegments.list(dir);
    assertThat(segments).hasSizeGreaterThanOrEqualTo(3);
    Files.delete(segments.get(1).path());

    assertThatThrownBy(() -> RecoveryManager.recover(dir, new HashMap<>()))
        .isInstanceOf(CorruptLogException.class)
        .hasMessageContaining("but the log so far ends at");
  }

  @Test
  void shortNewestSegmentIsDroppedButShortOlderSegmentIsCorruption() throws Exception {
    write(30, 256);
    List<WalSegments.SegmentFile> segments = WalSegments.list(dir);
    Path newest = segments.getLast().path();
    Files.write(newest, new byte[WalSegmentHeader.BYTES - 1]);

    RecoveryManager.Result result = RecoveryManager.recover(dir, new HashMap<>());
    assertThat(newest).doesNotExist();
    assertThat(result.lastSeq()).isEqualTo(segments.getLast().startSeq() - 1);

    Files.write(segments.get(0).path(), new byte[3]);
    assertThatThrownBy(() -> RecoveryManager.recover(dir, new HashMap<>()))
        .isInstanceOf(CorruptLogException.class);
  }

  @Test
  void deletesLeftoverTemporarySegments() throws Exception {
    write(3, 1 << 20);
    Path tmp = dir.resolve(WalSegments.fileName(4) + WalSegments.TMP_SUFFIX);
    Files.write(tmp, new byte[10]);

    RecoveryManager.Result result = RecoveryManager.recover(dir, new HashMap<>());

    assertThat(tmp).doesNotExist();
    assertThat(result.lastSeq()).isEqualTo(3);
  }

  private static Map<String, byte[]> expectedState(List<WalRecord> records) {
    Map<String, byte[]> state = new HashMap<>();
    records.forEach(r -> state.put(r.key(), r.value()));
    return state;
  }

  private List<WalRecord> write(int count, long segmentBytes) throws Exception {
    List<WalRecord> records = new ArrayList<>();
    try (WalWriter writer = WalWriter.open(dir, segmentBytes, null, 1, 0)) {
      for (int seq = 1; seq <= count; seq++) {
        WalRecord r = WalRecord.set(seq, "key" + (seq % 7), ("value-" + seq).getBytes(UTF_8));
        writer.append(r);
        records.add(r);
      }
    }
    return records;
  }
}
