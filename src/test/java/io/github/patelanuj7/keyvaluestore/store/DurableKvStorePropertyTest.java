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
 * Model-based test of the durable store: random operations interleaved with clean reopens, checked
 * against a {@link HashMap} at every step. Small segments make rollover happen constantly.
 */
class DurableKvStorePropertyTest {

  private static final StoreOptions OPTIONS = StoreOptions.builder().walSegmentBytes(1024).build();

  /** Close the store and open it again from disk. */
  record Reopen() {}

  @Provide
  Arbitrary<List<Object>> steps() {
    Arbitrary<Object> op = KvStoreModel.ops().map(o -> o);
    Arbitrary<Object> reopen = Arbitraries.just(new Reopen());
    return Arbitraries.frequencyOf(Tuple.of(20, op), Tuple.of(1, reopen)).list().ofMaxSize(150);
  }

  @Property(tries = 60)
  void matchesAHashMapAcrossReopens(@ForAll @From("steps") List<Object> steps) throws Exception {
    Path dir = Files.createTempDirectory("kvprop-");
    Map<String, byte[]> model = new HashMap<>();
    DurableKvStore store = DurableKvStore.open(dir, OPTIONS);
    try {
      for (Object step : steps) {
        if (step instanceof Reopen) {
          store.close();
          store = DurableKvStore.open(dir, OPTIONS);
          KvStoreModel.assertSameContents(store, model);
        } else {
          KvStoreModel.applyAndCheck(store, model, (KvStoreModel.Op) step);
        }
      }
      store.close();
      store = DurableKvStore.open(dir, OPTIONS);
      KvStoreModel.assertSameContents(store, model);
    } finally {
      store.close();
      TestDirExtension.deleteRecursively(dir);
    }
  }
}
