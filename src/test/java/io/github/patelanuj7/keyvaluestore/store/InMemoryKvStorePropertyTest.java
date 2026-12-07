package io.github.patelanuj7.keyvaluestore.store;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.ForAll;
import net.jqwik.api.From;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;

class InMemoryKvStorePropertyTest {

  @Provide
  Arbitrary<List<KvStoreModel.Op>> ops() {
    return KvStoreModel.opSequences();
  }

  @Property(tries = 500)
  void behavesLikeAHashMap(@ForAll @From("ops") List<KvStoreModel.Op> ops) {
    Map<String, byte[]> model = new HashMap<>();
    try (InMemoryKvStore store = new InMemoryKvStore()) {
      for (KvStoreModel.Op op : ops) {
        KvStoreModel.applyAndCheck(store, model, op);
      }
      KvStoreModel.assertSameContents(store, model);
    }
  }
}
