package io.github.patelanuj7.keyvaluestore.store;

import java.util.Locale;

/** When the WAL forces appended records to stable storage. */
public enum FsyncMode {

  /** Every write is fsynced on its own before it is acknowledged. */
  ALWAYS,

  /**
   * Group commit: concurrent writes are queued, and a single committer thread writes them as a
   * batch with <em>one</em> fsync, then acknowledges them all. Gives the same guarantees as {@link
   * #ALWAYS} (nothing is acknowledged or visible before it is durable) with far fewer fsyncs under
   * concurrent load. A lone writer gains nothing and pays one thread hand-off.
   */
  BATCH,

  /**
   * Writes are never fsynced while the store runs (only on close). An acknowledged write survives a
   * process crash, because the OS page cache does, but <b>not</b> a power loss or kernel crash. For
   * benchmarking the cost of fsync only.
   */
  NEVER;

  /** Parses {@code always}, {@code batch} or {@code never}, case-insensitively. */
  public static FsyncMode parse(String text) {
    try {
      return valueOf(text.toUpperCase(Locale.ROOT));
    } catch (IllegalArgumentException e) {
      throw new IllegalArgumentException(
          "unknown fsync mode '" + text + "' (use always|batch|never)", e);
    }
  }
}
