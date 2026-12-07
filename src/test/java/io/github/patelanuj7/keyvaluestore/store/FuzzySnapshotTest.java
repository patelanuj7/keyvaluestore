package io.github.patelanuj7.keyvaluestore.store;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.patelanuj7.keyvaluestore.io.SimulatedFileSystem;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.RepeatedTest;

/**
 * Snapshots copy the map while writers keep going, so a snapshot can contain writes newer than its
 * {@code lastSeq}. Recovery must still produce exactly the acknowledged state: this runs writers
 * and back-to-back snapshots concurrently, cuts the power, and compares.
 */
class FuzzySnapshotTest {

  private static final Path DIR = Path.of("sim", "fuzzy").toAbsolutePath();
  private static final int KEYS = 200;

  @RepeatedTest(5)
  void recoveryFromSnapshotsTakenUnderConcurrentWritesMatchesTheAckedState() throws Exception {
    SimulatedFileSystem fs = new SimulatedFileSystem(1, false);
    StoreOptions.Builder options =
        StoreOptions.builder()
            .fsyncMode(FsyncMode.BATCH)
            .walSegmentBytes(8 * 1024)
            .snapshotThresholdBytes(0);
    DurableKvStore store = DurableKvStore.open(DIR, options.fileIO(fs.process()).build());
    AtomicBoolean stop = new AtomicBoolean();
    ExecutorService pool = Executors.newFixedThreadPool(8);
    List<Future<?>> writers = new ArrayList<>();
    for (int t = 0; t < 8; t++) {
      int id = t;
      writers.add(
          pool.submit(
              () -> {
                SplittableRandom random = new SplittableRandom(id);
                for (int i = 0; !stop.get(); i++) {
                  String key = "k" + random.nextInt(KEYS);
                  if (random.nextInt(5) == 0) {
                    store.delete(key);
                  } else {
                    store.set(key, (id + ":" + i).getBytes(UTF_8));
                  }
                }
              }));
    }
    for (int s = 0; s < 20; s++) {
      store.snapshot().join();
    }
    stop.set(true);
    for (Future<?> w : writers) {
      w.get();
    }
    pool.shutdown();
    assertThat(store.snapshotsTaken()).isEqualTo(20);
    Map<String, String> acked = contents(store);

    fs.crash(); // every write above was acknowledged, so every one must survive
    try {
      store.close(); // stops its threads; its files are gone with the "process"
    } catch (StorageException expected) {
      // the WAL cannot be closed cleanly after a crash
    }
    try (DurableKvStore recovered =
        DurableKvStore.open(DIR, options.fileIO(fs.process()).build())) {
      assertThat(recovered.recoveryReport().snapshotLastSeq()).isPositive();
      assertThat(contents(recovered)).isEqualTo(acked);
    }
  }

  private static Map<String, String> contents(DurableKvStore store) {
    Map<String, String> out = new HashMap<>();
    for (int k = 0; k < KEYS; k++) {
      String key = "k" + k;
      store.get(key).ifPresent(v -> out.put(key, new String(v, UTF_8)));
    }
    return out;
  }
}
