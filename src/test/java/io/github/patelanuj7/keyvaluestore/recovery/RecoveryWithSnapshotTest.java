package io.github.patelanuj7.keyvaluestore.recovery;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.patelanuj7.keyvaluestore.io.CrashPoints;
import io.github.patelanuj7.keyvaluestore.snapshot.SnapshotWriter;
import io.github.patelanuj7.keyvaluestore.snapshot.Snapshots;
import io.github.patelanuj7.keyvaluestore.store.CorruptLogException;
import io.github.patelanuj7.keyvaluestore.testing.TestDir;
import io.github.patelanuj7.keyvaluestore.testing.TestFiles;
import io.github.patelanuj7.keyvaluestore.wal.WalRecord;
import io.github.patelanuj7.keyvaluestore.wal.WalSegments;
import io.github.patelanuj7.keyvaluestore.wal.WalWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class RecoveryWithSnapshotTest {

  private static final int RECORDS = 40;

  @TestDir Path dir;
  private final List<WalRecord> log = new ArrayList<>();

  @BeforeEach
  void writeLog() throws Exception {
    try (WalWriter writer = WalWriter.open(dir, 300, null, 1, 0)) {
      for (int seq = 1; seq <= RECORDS; seq++) {
        WalRecord r =
            seq % 6 == 0
                ? WalRecord.delete(seq, "k" + (seq % 5))
                : WalRecord.set(seq, "k" + (seq % 5), ("v" + seq).getBytes(UTF_8));
        writer.append(r);
        log.add(r);
      }
    }
    assertThat(WalSegments.list(dir)).hasSizeGreaterThan(4);
  }

  @Test
  void snapshotPlusWalTailEqualsFullReplay() throws Exception {
    snapshotAt(17);
    Map<String, byte[]> recovered = new HashMap<>();

    RecoveryManager.Result result = RecoveryManager.recover(dir, recovered);

    assertSameState(recovered, stateAt(RECORDS));
    assertThat(result.lastSeq()).isEqualTo(RECORDS);
    assertThat(result.report().snapshotLastSeq()).isEqualTo(17);
    assertThat(result.report().recordsReplayed()).isEqualTo(RECORDS - 17);
  }

  @Test
  void segmentsCoveredBySnapshotAreNotRead() throws Exception {
    snapshotAt(30);
    // Damage the oldest segment. It is fully covered by the snapshot, so recovery never reads it.
    Path oldest = WalSegments.list(dir).get(0).path();
    TestFiles.flipBit(oldest, 40, 3);

    Map<String, byte[]> recovered = new HashMap<>();
    RecoveryManager.recover(dir, recovered);

    assertSameState(recovered, stateAt(RECORDS));
  }

  @Test
  void corruptNewestSnapshotFallsBackToTheOlderOne() throws Exception {
    snapshotAt(12);
    Path newest = snapshotAt(25);
    TestFiles.flipBit(newest, 30, 0);

    Map<String, byte[]> recovered = new HashMap<>();
    RecoveryManager.Result result = RecoveryManager.recover(dir, recovered);

    assertSameState(recovered, stateAt(RECORDS));
    assertThat(result.report().snapshotLastSeq()).isEqualTo(12);
    assertThat(result.report().corruptSnapshots()).isEqualTo(1);
    assertThat(newest).doesNotExist();
    assertThat(dir.resolve(Snapshots.corruptFileName(25))).exists();
  }

  @Test
  void leftoverSnapshotTmpIsDeletedAndIgnored() throws Exception {
    snapshotAt(10);
    Path tmp = dir.resolve(Snapshots.tmpFileName(35));
    Files.write(tmp, new byte[] {1, 2, 3});

    Map<String, byte[]> recovered = new HashMap<>();
    RecoveryManager.Result result = RecoveryManager.recover(dir, recovered);

    assertThat(tmp).doesNotExist();
    assertThat(result.report().snapshotLastSeq()).isEqualTo(10);
    assertSameState(recovered, stateAt(RECORDS));
  }

  @Test
  void walThatStartsAfterTheSnapshotIsAGap() throws Exception {
    snapshotAt(3);
    List<WalSegments.SegmentFile> segments = WalSegments.list(dir);
    Files.delete(segments.get(0).path()); // holds seq 4, which the snapshot does not cover

    assertThatThrownBy(() -> RecoveryManager.recover(dir, new HashMap<>()))
        .isInstanceOf(CorruptLogException.class)
        .hasMessageContaining("records are missing");
  }

  @Test
  void snapshotNewerThanTheWholeWalStartsANewSegment() throws Exception {
    // A snapshot can be newer than the WAL tail only if the tail was lost; recovery must still
    // continue the sequence after the snapshot rather than after the WAL.
    Map<String, byte[]> snapshotState = stateAt(RECORDS);
    snapshotState.put("extra", new byte[] {7});
    SnapshotWriter.write(dir, RECORDS + 5, snapshotState, CrashPoints.NONE);

    Map<String, byte[]> recovered = new HashMap<>();
    RecoveryManager.Result result = RecoveryManager.recover(dir, recovered);

    assertThat(result.lastSeq()).isEqualTo(RECORDS + 5);
    assertThat(result.newestSegment()).isNull();
    assertSameState(recovered, snapshotState);
  }

  private Path snapshotAt(int seq) throws Exception {
    return SnapshotWriter.write(dir, seq, stateAt(seq), CrashPoints.NONE).path();
  }

  private Map<String, byte[]> stateAt(int seq) {
    Map<String, byte[]> state = new HashMap<>();
    for (WalRecord r : log.subList(0, seq)) {
      switch (r.type()) {
        case SET -> state.put(r.key(), r.value());
        case DELETE -> state.remove(r.key());
      }
    }
    return state;
  }

  private static void assertSameState(Map<String, byte[]> actual, Map<String, byte[]> expected) {
    assertThat(actual).containsOnlyKeys(expected.keySet());
    expected.forEach((k, v) -> assertThat(actual.get(k)).as(k).isEqualTo(v));
  }
}
