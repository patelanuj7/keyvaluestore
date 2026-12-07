package io.github.patelanuj7.keyvaluestore.store;

import io.github.patelanuj7.keyvaluestore.testing.TestDirExtension;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.ForAll;
import net.jqwik.api.From;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.Tuple;

/**
 * Model-based test of the durable store: random operations interleaved with snapshots and clean
 * reopens, checked against a {@link HashMap} at every step. Small segments make rollover happen
 * constantly, and a small automatic snapshot threshold adds background snapshots on top of the
 * explicit ones.
 */
class DurableKvStorePropertyTest {

  private static final StoreOptions OPTIONS = StoreOptions.builder().walSegmentBytes(1024).build();

  private static final StoreOptions BATCH_OPTIONS =
      StoreOptions.builder().walSegmentBytes(1024).fsyncMode(FsyncMode.BATCH).build();

  /** Close the store and open it again from disk. */
  record Reopen() {}

  /** Take a snapshot and wait for it (and compaction) to finish. */
  record Snapshot() {}

  @Provide
  Arbitrary<List<Object>> steps() {
    Arbitrary<Object> op = KvStoreModel.ops().map(o -> o);
    Arbitrary<Object> reopen = Arbitraries.just(new Reopen());
    Arbitrary<Object> snapshot = Arbitraries.just(new Snapshot());
    return Arbitraries.frequencyOf(Tuple.of(20, op), Tuple.of(1, reopen), Tuple.of(2, snapshot))
        .list()
        .ofMaxSize(150);
  }

  @Property(tries = 60)
  void matchesAHashMapAcrossSnapshotsAndReopens(@ForAll @From("steps") List<Object> steps)
      throws Exception {
    check(steps, OPTIONS);
  }

  @Property(tries = 30)
  void groupCommitMatchesAHashMapAcrossSnapshotsAndReopens(
      @ForAll @From("steps") List<Object> steps) throws Exception {
    check(steps, BATCH_OPTIONS);
  }

  private static void check(List<Object> steps, StoreOptions options) throws Exception {
    Path dir = Files.createTempDirectory("kvprop-");
    Map<String, byte[]> model = new HashMap<>();
    DurableKvStore store = DurableKvStore.open(dir, options);
    try {
      for (Object step : steps) {
        if (step instanceof Snapshot) {
          store.snapshot().join();
          KvStoreModel.assertSameContents(store, model);
        } else if (step instanceof Reopen) {
          store.close();
          store = DurableKvStore.open(dir, options);
          KvStoreModel.assertSameContents(store, model);
        } else {
          KvStoreModel.applyAndCheck(store, model, (KvStoreModel.Op) step);
        }
      }
      store.close();
      store = DurableKvStore.open(dir, options);
      KvStoreModel.assertSameContents(store, model);
    } finally {
      store.close();
      TestDirExtension.deleteRecursively(dir);
    }
  }
}
