package io.github.patelanuj7.keyvaluestore.store;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import io.github.patelanuj7.keyvaluestore.io.CrashPoints;
import io.github.patelanuj7.keyvaluestore.testing.TestDir;
import java.io.IOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.FieldSource;

/**
 * Simulates a crash at every named point inside snapshotting, compaction and WAL segment creation.
 * The store is abandoned at the crash, reopened from disk, and must hold every acknowledged write.
 */
class CrashPointTest {

  static final java.util.List<String> POINTS = CrashPoints.ALL;

  @TestDir Path dir;

  /** Thrown at the chosen crash point. */
  static final class SimulatedCrash extends IOException {
    private static final long serialVersionUID = 1L;

    SimulatedCrash(String point) {
      super("simulated crash at " + point);
    }
  }

  @ParameterizedTest
  @FieldSource("POINTS")
  void recoversEveryAcknowledgedWriteAfterACrashAt(String point) throws Exception {
    AtomicBoolean armed = new AtomicBoolean(false);
    AtomicBoolean fired = new AtomicBoolean(false);
    CrashPoints crash =
        name -> {
          if (name.equals(point) && armed.get() && fired.compareAndSet(false, true)) {
            throw new SimulatedCrash(point);
          }
        };
    StoreOptions options =
        StoreOptions.builder()
            .walSegmentBytes(1024)
            .snapshotThresholdBytes(0)
            .crashPoints(crash)
            .build();
    Map<String, byte[]> acknowledged = new HashMap<>();

    DurableKvStore store = DurableKvStore.open(dir, options);
    // Three snapshots first, so that the next one has old snapshots and segments to delete.
    for (int round = 0; round < 3; round++) {
      writeRound(store, acknowledged, round);
      store.snapshot().join();
    }
    writeRound(store, acknowledged, 3);

    armed.set(true);
    Throwable thrown = catchThrowable(() -> store.snapshot().join());
    if (!fired.get()) {
      // Segment creation is only reached when a write rolls the WAL; keep writing until it does.
      for (int i = 0; i < 200 && !fired.get(); i++) {
        thrown = catchThrowable(() -> store.set("roll", new byte[64]));
        if (thrown == null) {
          acknowledged.put("roll", new byte[64]);
        }
      }
    }
    assertThat(fired).as("crash point %s was reached", point).isTrue();
    assertThat(thrown).hasRootCauseInstanceOf(SimulatedCrash.class);
    store.close(); // releases the lock; everything written so far is already in the files

    try (DurableKvStore reopened = DurableKvStore.open(dir, StoreOptions.defaults())) {
      KvStoreModel.assertSameContents(reopened, acknowledged);
      // And the recovered store keeps working, including taking a snapshot.
      reopened.set("after", "crash".getBytes(UTF_8));
      reopened.snapshot().join();
    }
    try (DurableKvStore reopened = DurableKvStore.open(dir, StoreOptions.defaults())) {
      acknowledged.put("after", "crash".getBytes(UTF_8));
      KvStoreModel.assertSameContents(reopened, acknowledged);
    }
  }

  private static void writeRound(DurableKvStore store, Map<String, byte[]> acked, int round) {
    for (int i = 0; i < 60; i++) {
      String key = "k" + (i % 15);
      if (i % 9 == 8 && acked.containsKey(key)) {
        store.delete(key);
        acked.remove(key);
      } else {
        byte[] value = ("round" + round + "-" + i).getBytes(UTF_8);
        store.set(key, value);
        acked.put(key, value);
      }
    }
  }
}
