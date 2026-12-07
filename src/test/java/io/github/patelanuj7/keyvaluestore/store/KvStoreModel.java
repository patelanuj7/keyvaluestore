package io.github.patelanuj7.keyvaluestore.store;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.Tuple;

/**
 * Random operation sequences and a {@link HashMap} reference model, shared by the model-based
 * property tests of every {@link KvStore} implementation.
 */
public final class KvStoreModel {

  private KvStoreModel() {}

  /** One operation against the store. */
  public sealed interface Op permits Set, Get, Delete {}

  /** {@code SET key value}. */
  public record Set(String key, byte[] value) implements Op {
    @Override
    public String toString() {
      return "Set[" + key + "=" + Arrays.toString(value) + "]";
    }
  }

  /** {@code GET key}. */
  public record Get(String key) implements Op {}

  /** {@code DEL key}. */
  public record Delete(String key) implements Op {}

  /** A small key space, so that sequences hit the same keys repeatedly. */
  public static Arbitrary<String> keys() {
    return Arbitraries.of("a", "b", "c", "d", "key:1", "key:2", "ключ", "k".repeat(256));
  }

  public static Arbitrary<byte[]> values() {
    return Arbitraries.bytes().array(byte[].class).ofMaxSize(64);
  }

  public static Arbitrary<Op> ops() {
    return Arbitraries.frequencyOf(
        Tuple.of(5, Combinators.combine(keys(), values()).as(Set::new)),
        Tuple.of(3, keys().map(Get::new)),
        Tuple.of(2, keys().map(Delete::new)));
  }

  public static Arbitrary<List<Op>> opSequences() {
    return ops().list().ofMaxSize(200);
  }

  /** Applies {@code op} to both the store and the model and asserts they agree. */
  public static void applyAndCheck(KvStore store, Map<String, byte[]> model, Op op) {
    switch (op) {
      case Set s -> {
        store.set(s.key(), s.value());
        model.put(s.key(), s.value().clone());
      }
      case Get g -> {
        byte[] expected = model.get(g.key());
        if (expected == null) {
          assertThat(store.get(g.key())).as("get %s", g.key()).isEmpty();
        } else {
          assertThat(store.get(g.key()).orElseThrow()).as("get %s", g.key()).isEqualTo(expected);
        }
      }
      case Delete d ->
          assertThat(store.delete(d.key()))
              .as("delete %s", d.key())
              .isEqualTo(model.remove(d.key()) != null);
    }
  }

  /** Asserts that every key in the model, and no other key, is present with the same value. */
  public static void assertSameContents(KvStore store, Map<String, byte[]> model) {
    assertThat(store.size()).isEqualTo(model.size());
    for (Map.Entry<String, byte[]> e : model.entrySet()) {
      assertThat(store.get(e.getKey()).orElseThrow()).as(e.getKey()).isEqualTo(e.getValue());
    }
  }
}
