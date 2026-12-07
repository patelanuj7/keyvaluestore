package io.github.patelanuj7.keyvaluestore.store;

import java.util.Locale;

/** When the WAL forces appended records to stable storage. */
public enum FsyncMode {

  /** Every write is fsynced before it is acknowledged. The only mode with the full guarantees. */
  ALWAYS,

  /**
   * Writes are never fsynced while the store runs (only on close). An acknowledged write survives a
   * process crash, because the OS page cache does, but <b>not</b> a power loss or kernel crash. For
   * benchmarking the cost of fsync only.
   */
  NEVER;

  /** Parses {@code always} or {@code never}, case-insensitively. */
  public static FsyncMode parse(String text) {
    try {
      return valueOf(text.toUpperCase(Locale.ROOT));
    } catch (IllegalArgumentException e) {
      throw new IllegalArgumentException("unknown fsync mode '" + text + "' (use always|never)", e);
    }
  }
}
