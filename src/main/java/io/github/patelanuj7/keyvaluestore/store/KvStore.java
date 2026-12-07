package io.github.patelanuj7.keyvaluestore.store;

import java.util.Optional;

/**
 * A key-value store mapping UTF-8 string keys to byte-array values.
 *
 * <p>Keys must satisfy {@link KeyValueLimits#validateKey(String)}: 1 to 256 bytes of UTF-8 with no
 * whitespace or control characters. Values may be empty and are limited in size by the store's
 * {@link KeyValueLimits}. Implementations never retain or expose the caller's arrays: values are
 * copied on the way in and on the way out.
 *
 * <p>All implementations are safe for concurrent use by multiple threads. Durability guarantees
 * depend on the implementation and are documented there.
 */
public interface KvStore extends AutoCloseable {

  /**
   * Returns a copy of the value currently associated with {@code key}, or empty if there is none.
   *
   * @throws IllegalArgumentException if the key is invalid
   * @throws IllegalStateException if the store is closed
   */
  Optional<byte[]> get(String key);

  /**
   * Associates {@code value} with {@code key}, replacing any previous value.
   *
   * @throws IllegalArgumentException if the key or value is invalid
   * @throws IllegalStateException if the store is closed
   */
  void set(String key, byte[] value);

  /**
   * Removes the value for {@code key}.
   *
   * @return {@code true} if a value was present and removed, {@code false} if there was none
   * @throws IllegalArgumentException if the key is invalid
   * @throws IllegalStateException if the store is closed
   */
  boolean delete(String key);

  /** Returns the number of keys currently stored. */
  int size();

  /**
   * Closes the store and releases its resources. Further operations throw {@link
   * IllegalStateException}. Closing an already-closed store has no effect.
   */
  @Override
  void close();
}
