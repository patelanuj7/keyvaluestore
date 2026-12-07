package io.github.patelanuj7.keyvaluestore.store;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class InMemoryKvStoreTest {

  private final InMemoryKvStore store = new InMemoryKvStore();

  @Test
  void getOfMissingKeyIsEmpty() {
    assertThat(store.get("missing")).isEmpty();
  }

  @Test
  void setThenGetReturnsValue() {
    store.set("k", "v".getBytes(UTF_8));
    assertThat(store.get("k"))
        .hasValueSatisfying(v -> assertThat(v).isEqualTo("v".getBytes(UTF_8)));
  }

  @Test
  void setOverwritesPreviousValue() {
    store.set("k", "one".getBytes(UTF_8));
    store.set("k", "two".getBytes(UTF_8));
    assertThat(store.get("k"))
        .hasValueSatisfying(v -> assertThat(v).isEqualTo("two".getBytes(UTF_8)));
    assertThat(store.size()).isEqualTo(1);
  }

  @Test
  void emptyValueIsDistinctFromAbsent() {
    store.set("k", new byte[0]);
    assertThat(store.get("k")).hasValueSatisfying(v -> assertThat(v).isEmpty());
  }

  @Test
  void deleteReportsWhetherKeyExisted() {
    store.set("k", "v".getBytes(UTF_8));
    assertThat(store.delete("k")).isTrue();
    assertThat(store.delete("k")).isFalse();
    assertThat(store.get("k")).isEmpty();
  }

  @Test
  void storesACopyOfTheCallersArray() {
    byte[] value = {1, 2, 3};
    store.set("k", value);
    value[0] = 99;
    assertThat(store.get("k").orElseThrow()).containsExactly(1, 2, 3);
  }

  @Test
  void returnsACopySoCallersCannotMutateStoredValue() {
    store.set("k", new byte[] {1, 2, 3});
    store.get("k").orElseThrow()[0] = 99;
    assertThat(store.get("k").orElseThrow()).containsExactly(1, 2, 3);
  }

  @Test
  void validatesKeysAndValues() {
    InMemoryKvStore small = new InMemoryKvStore(new KeyValueLimits(2));
    assertThatThrownBy(() -> small.set("bad key", new byte[1]))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> small.set("k", new byte[3]))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> small.get("")).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> small.delete("a\nb")).isInstanceOf(IllegalArgumentException.class);
    assertThat(small.size()).isZero();
  }

  @Test
  void operationsAfterCloseFail() {
    store.close();
    store.close(); // idempotent
    assertThatThrownBy(() -> store.get("k")).isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> store.set("k", new byte[0])).isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> store.delete("k")).isInstanceOf(IllegalStateException.class);
  }
}
