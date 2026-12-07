package io.github.patelanuj7.keyvaluestore.store;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.patelanuj7.keyvaluestore.snapshot.SnapshotInfo;
import io.github.patelanuj7.keyvaluestore.snapshot.Snapshots;
import io.github.patelanuj7.keyvaluestore.testing.TestDir;
import io.github.patelanuj7.keyvaluestore.wal.WalSegments;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class DurableKvStoreSnapshotTest {

  private static final StoreOptions SMALL_SEGMENTS =
      StoreOptions.builder().walSegmentBytes(1024).snapshotThresholdBytes(0).build();

  @TestDir Path dir;

  @Test
  void reopenAfterSnapshotLoadsItAndReplaysOnlyTheTail() {
    try (DurableKvStore store = DurableKvStore.open(dir, SMALL_SEGMENTS)) {
      for (int i = 0; i < 200; i++) {
        store.set("k" + (i % 40), ("v" + i).getBytes(UTF_8));
      }
      SnapshotInfo info = store.snapshot().join();
      assertThat(info.lastSeq()).isEqualTo(200);
      assertThat(info.entries()).isEqualTo(40);
      for (int i = 200; i < 210; i++) {
        store.set("k" + (i % 40), ("v" + i).getBytes(UTF_8));
      }
      store.delete("k0");
    }
    try (DurableKvStore store = DurableKvStore.open(dir, SMALL_SEGMENTS)) {
      assertThat(store.recoveryReport().snapshotLastSeq()).isEqualTo(200);
      assertThat(store.recoveryReport().recordsReplayed()).isEqualTo(11);
      assertThat(store.lastSeq()).isEqualTo(211);
      assertThat(store.size()).isEqualTo(39);
      assertThat(store.get("k0")).isEmpty();
      assertThat(store.get("k1").orElseThrow()).isEqualTo("v201".getBytes(UTF_8));
      assertThat(store.get("k39").orElseThrow()).isEqualTo("v199".getBytes(UTF_8));
    }
  }

  @Test
  void compactionDeletesCoveredSegmentsAndOldSnapshots() throws Exception {
    try (DurableKvStore store = DurableKvStore.open(dir, SMALL_SEGMENTS)) {
      long[] snapshotSeqs = new long[4];
      for (int round = 0; round < 4; round++) {
        for (int i = 0; i < 100; i++) {
          store.set("k" + (i % 10), ("r" + round + "v" + i).getBytes(UTF_8));
        }
        snapshotSeqs[round] = store.snapshot().join().lastSeq();
      }

      assertThat(Snapshots.listNewestFirst(dir))
          .extracting(Snapshots.SnapshotFile::lastSeq)
          .containsExactly(snapshotSeqs[3], snapshotSeqs[2]);
      // Only the WAL after the older retained snapshot is kept, so the fallback still works.
      List<WalSegments.SegmentFile> segments = WalSegments.list(dir);
      assertThat(segments.get(0).startSeq()).isEqualTo(snapshotSeqs[2] + 1);
      long onDisk = 0;
      for (WalSegments.SegmentFile s : segments) {
        onDisk += java.nio.file.Files.size(s.path());
      }
      assertThat(store.walBytes()).isEqualTo(onDisk);
    }
    try (DurableKvStore store = DurableKvStore.open(dir, SMALL_SEGMENTS)) {
      assertThat(store.size()).isEqualTo(10);
      assertThat(store.get("k9").orElseThrow()).isEqualTo("r3v99".getBytes(UTF_8));
    }
  }

  @Test
  void firstSnapshotKeepsTheWholeWalForFallback() throws Exception {
    try (DurableKvStore store = DurableKvStore.open(dir, SMALL_SEGMENTS)) {
      for (int i = 0; i < 100; i++) {
        store.set("k" + i, new byte[20]);
      }
      store.snapshot().join();
    }
    assertThat(WalSegments.list(dir).get(0).startSeq()).isEqualTo(1);
  }

  @Test
  void walGrowthTriggersAutomaticSnapshots() throws Exception {
    StoreOptions auto =
        StoreOptions.builder().walSegmentBytes(4096).snapshotThresholdBytes(8192).build();
    try (DurableKvStore store = DurableKvStore.open(dir, auto)) {
      for (int i = 0; i < 2_000; i++) {
        store.set("k" + (i % 100), new byte[32]);
      }
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
      while (store.snapshotsTaken() < 2 && System.nanoTime() < deadline) {
        Thread.sleep(10);
      }
      assertThat(store.snapshotsTaken()).isGreaterThanOrEqualTo(2);
      assertThat(Snapshots.listNewestFirst(dir)).hasSizeLessThanOrEqualTo(2);
    }
  }

  @Test
  void writesDuringSnapshotsAreAllRecovered() throws Exception {
    StoreOptions auto =
        StoreOptions.builder().walSegmentBytes(2048).snapshotThresholdBytes(4096).build();
    Map<String, byte[]> acknowledged = new ConcurrentHashMap<>();
    try (DurableKvStore store = DurableKvStore.open(dir, auto)) {
      int threads = 4;
      CountDownLatch done = new CountDownLatch(threads);
      List<Throwable> errors = new ArrayList<>();
      for (int t = 0; t < threads; t++) {
        int id = t;
        Thread.ofPlatform()
            .start(
                () -> {
                  try {
                    for (int i = 0; i < 400; i++) {
                      String key = "t" + id + ":" + (i % 25);
                      byte[] value = ("t" + id + "i" + i).getBytes(UTF_8);
                      store.set(key, value);
                      acknowledged.put(key, value);
                      if (i % 50 == 0) {
                        store.snapshot();
                      }
                    }
                  } catch (Throwable e) {
                    synchronized (errors) {
                      errors.add(e);
                    }
                  } finally {
                    done.countDown();
                  }
                });
      }
      assertThat(done.await(60, TimeUnit.SECONDS)).isTrue();
      assertThat(errors).isEmpty();
      assertThat(store.snapshotsTaken()).isGreaterThan(0);
    }
    try (DurableKvStore store = DurableKvStore.open(dir, auto)) {
      KvStoreModel.assertSameContents(store, acknowledged);
    }
  }

  @Test
  void snapshotAfterCloseFails() {
    DurableKvStore store = DurableKvStore.open(dir, SMALL_SEGMENTS);
    store.close();
    assertThatThrownBy(store::snapshot).isInstanceOf(IllegalStateException.class);
  }
}
