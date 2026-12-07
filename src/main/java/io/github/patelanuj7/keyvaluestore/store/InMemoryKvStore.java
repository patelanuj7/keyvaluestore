package io.github.patelanuj7.keyvaluestore.store;

import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A non-durable {@link KvStore} backed by a {@link ConcurrentHashMap}.
 *
 * <p>Every operation is linearizable per key: it takes effect atomically at a single point between
 * its invocation and its return. Nothing survives {@link #close()} or a process exit. This class is
 * the building block that the durable store layers a write-ahead log on top of.
 */
public final class InMemoryKvStore implements KvStore {

  private final ConcurrentHashMap<String, byte[]> map = new ConcurrentHashMap<>();
  private final KeyValueLimits limits;
  private volatile boolean closed;

  /** Creates an empty store with {@link KeyValueLimits#DEFAULT} limits. */
  public InMemoryKvStore() {
    this(KeyValueLimits.DEFAULT);
  }

  /** Creates an empty store with the given limits. */
  public InMemoryKvStore(KeyValueLimits limits) {
    this.limits = Objects.requireNonNull(limits, "limits");
  }

  @Override
  public Optional<byte[]> get(String key) {
    ensureOpen();
    KeyValueLimits.validateKey(key);
    byte[] value = map.get(key);
    return value == null ? Optional.empty() : Optional.of(value.clone());
  }

  @Override
  public void set(String key, byte[] value) {
    ensureOpen();
    KeyValueLimits.validateKey(key);
    limits.validateValue(value);
    map.put(key, Arrays.copyOf(value, value.length));
  }

  @Override
  public boolean delete(String key) {
    ensureOpen();
    KeyValueLimits.validateKey(key);
    return map.remove(key) != null;
  }

  @Override
  public int size() {
    ensureOpen();
    return map.size();
  }

  @Override
  public void close() {
    closed = true;
    map.clear();
  }

  private void ensureOpen() {
    if (closed) {
      throw new IllegalStateException("store is closed");
    }
  }
}
