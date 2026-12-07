package io.github.patelanuj7.keyvaluestore.store;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.patelanuj7.keyvaluestore.testing.TestDir;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class GroupCommitStoreTest {

  private static final StoreOptions BATCH =
      StoreOptions.builder().fsyncMode(FsyncMode.BATCH).walSegmentBytes(64 * 1024).build();

  @TestDir Path dir;

  @Test
  void concurrentWritersShareFsyncsAndEveryAcknowledgedWriteSurvivesReopen() throws Exception {
    int threads = 16;
    int perThread = 300;
    Map<String, String> before;
    long syncs;
    long writes;
    try (DurableKvStore store = DurableKvStore.open(dir, BATCH)) {
      ExecutorService pool = Executors.newFixedThreadPool(threads);
      AtomicLong changed = new AtomicLong();
      List<Future<?>> futures = new ArrayList<>();
      for (int t = 0; t < threads; t++) {
        int id = t;
        futures.add(
            pool.submit(
                () -> {
                  SplittableRandom random = new SplittableRandom(id);
                  for (int i = 0; i < perThread; i++) {
                    // Overlapping keys, so batches mix sets and deletes of the same key.
                    String key = "k" + random.nextInt(50);
                    boolean didChange =
                        random.nextInt(4) == 0
                            ? store.delete(key)
                            : setAndTrue(store, key, (id + ":" + i).getBytes(UTF_8));
                    if (didChange) {
                      changed.incrementAndGet();
                    }
                  }
                }));
      }
      for (Future<?> f : futures) {
        f.get();
      }
      pool.shutdown();
      before = snapshotOf(store);
      syncs = store.walSyncs();
      writes = changed.get();
      // Every logged write got a seq, and deletes of missing keys were not logged.
      assertThat(store.lastSeq()).isEqualTo(writes);
    }
    assertThat(syncs).as("fsyncs for %d writes", writes).isLessThan(writes);

    try (DurableKvStore store = DurableKvStore.open(dir, BATCH)) {
      // The map was updated in exactly the order the WAL was written.
      assertThat(snapshotOf(store)).containsExactlyInAnyOrderEntriesOf(before);
      assertThat(store.lastSeq()).isEqualTo(writes);
    }
  }

  @Test
  void writesAfterCloseAreRejected() {
    DurableKvStore store = DurableKvStore.open(dir, BATCH);
    store.set("a", new byte[] {1});
    store.close();
    assertThatThrownBy(() -> store.set("b", new byte[] {2}))
        .isInstanceOf(IllegalStateException.class);
    try (DurableKvStore reopened = DurableKvStore.open(dir, BATCH)) {
      assertThat(reopened.get("a")).isPresent();
      assertThat(reopened.get("b")).isEmpty();
    }
  }

  private static boolean setAndTrue(DurableKvStore store, String key, byte[] value) {
    store.set(key, value);
    return true;
  }

  private static Map<String, String> snapshotOf(DurableKvStore store) {
    Map<String, String> out = new HashMap<>();
    for (int k = 0; k < 50; k++) {
      String key = "k" + k;
      store.get(key).ifPresent(v -> out.put(key, new String(v, UTF_8)));
    }
    return out;
  }
}
