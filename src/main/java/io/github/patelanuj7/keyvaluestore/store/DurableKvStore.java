package io.github.patelanuj7.keyvaluestore.store;

import io.github.patelanuj7.keyvaluestore.io.DirectoryLock;
import io.github.patelanuj7.keyvaluestore.io.FileSync;
import io.github.patelanuj7.keyvaluestore.recovery.RecoveryManager;
import io.github.patelanuj7.keyvaluestore.recovery.RecoveryReport;
import io.github.patelanuj7.keyvaluestore.wal.WalRecord;
import io.github.patelanuj7.keyvaluestore.wal.WalWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * A {@link KvStore} whose writes survive a process crash, backed by a write-ahead log.
 *
 * <h2>Guarantees</h2>
 *
 * <ul>
 *   <li><b>Durability.</b> {@link #set} and {@link #delete} return only after their WAL record has
 *       been forced to stable storage. If they return normally, the write survives a crash of this
 *       process at any later moment.
 *   <li><b>No reads of non-durable data.</b> A write becomes visible to {@link #get} only after it
 *       is durable, so a reader can never observe a value that a crash would then take away.
 *   <li><b>Fail-stop on I/O errors.</b> If a WAL append fails, the store stops accepting writes
 *       until it is reopened. Retrying after a failed {@code fsync} is unsafe: Linux may already
 *       have dropped the dirty pages and marked them clean, so a second {@code fsync} can succeed
 *       without the data being on disk. Recovery from the log is the only trustworthy path.
 * </ul>
 *
 * <h2>Concurrency</h2>
 *
 * <p>One {@link ReentrantLock} serializes writers. Under the lock a writer assigns the next seq,
 * appends and fsyncs the record, applies it to the map, and releases the lock. Because the map is
 * updated only after the fsync, the second guarantee holds without readers taking any lock: {@link
 * #get} reads the {@link ConcurrentHashMap} directly. Holding the lock across the fsync limits
 * write throughput to one fsync per write; group commit (batching several writes per fsync) is the
 * planned fix.
 */
public final class DurableKvStore implements KvStore {

  private final Path dir;
  private final KeyValueLimits limits;
  private final DirectoryLock dirLock;
  private final ConcurrentHashMap<String, byte[]> map;
  private final ReentrantLock writeLock = new ReentrantLock();
  private final WalWriter wal;
  private final RecoveryReport recoveryReport;

  /** Seq of the last durable write. Written under {@link #writeLock}. */
  private volatile long lastSeq;

  private volatile boolean closed;
  private volatile Throwable failure;

  private DurableKvStore(
      Path dir,
      KeyValueLimits limits,
      DirectoryLock dirLock,
      ConcurrentHashMap<String, byte[]> map,
      WalWriter wal,
      RecoveryReport report) {
    this.dir = dir;
    this.limits = limits;
    this.dirLock = dirLock;
    this.map = map;
    this.wal = wal;
    this.recoveryReport = report;
    this.lastSeq = report.lastSeq();
  }

  /**
   * Opens the store in {@code dir}, creating the directory if needed and recovering any existing
   * state from the WAL.
   *
   * @throws CorruptLogException if the log is damaged somewhere a torn write cannot explain
   * @throws StorageException if the directory is in use or an I/O error occurs
   */
  public static DurableKvStore open(Path dir, StoreOptions options) {
    Objects.requireNonNull(options, "options");
    Path absolute = dir.toAbsolutePath();
    try {
      createDirectoryDurably(absolute);
    } catch (IOException e) {
      throw new StorageException("cannot create data directory " + absolute, e);
    }
    DirectoryLock lock = DirectoryLock.acquire(absolute);
    try {
      ConcurrentHashMap<String, byte[]> map = new ConcurrentHashMap<>();
      RecoveryManager.Result recovered =
          RecoveryManager.recover(absolute, record -> apply(map, record));
      WalWriter wal =
          WalWriter.open(
              absolute,
              options.walSegmentBytes(),
              recovered.newestSegment(),
              recovered.lastSeq() + 1,
              recovered.olderSegmentsBytes());
      return new DurableKvStore(absolute, options.limits(), lock, map, wal, recovered.report());
    } catch (IOException | RuntimeException e) {
      try {
        lock.close();
      } catch (IOException suppressed) {
        e.addSuppressed(suppressed);
      }
      if (e instanceof IOException io) {
        throw new StorageException("cannot open store in " + absolute, io);
      }
      throw (RuntimeException) e;
    }
  }

  @Override
  public Optional<byte[]> get(String key) {
    ensureOpen();
    KeyValueLimits.validateKey(key);
    byte[] value = map.get(key);
    return value == null ? Optional.empty() : Optional.of(value.clone());
  }

  /** {@inheritDoc} Returns only after the write is durable on disk. */
  @Override
  public void set(String key, byte[] value) {
    KeyValueLimits.validateKey(key);
    limits.validateValue(value);
    byte[] copy = value.clone();
    writeLock.lock();
    try {
      ensureWritable();
      long seq = lastSeq + 1;
      append(WalRecord.set(seq, key, copy));
      map.put(key, copy);
      lastSeq = seq;
    } finally {
      writeLock.unlock();
    }
  }

  /**
   * {@inheritDoc} Returns only after the delete is durable on disk. Deleting a key that does not
   * exist writes nothing to the log.
   */
  @Override
  public boolean delete(String key) {
    KeyValueLimits.validateKey(key);
    writeLock.lock();
    try {
      ensureWritable();
      // Writers are serialized, so the key's presence cannot change before we log the delete.
      if (!map.containsKey(key)) {
        return false;
      }
      long seq = lastSeq + 1;
      append(WalRecord.delete(seq, key));
      map.remove(key);
      lastSeq = seq;
      return true;
    } finally {
      writeLock.unlock();
    }
  }

  @Override
  public int size() {
    ensureOpen();
    return map.size();
  }

  /** Seq of the last durable write, or 0 if nothing has ever been written. */
  public long lastSeq() {
    return lastSeq;
  }

  /** Total size of the WAL segments on disk, in bytes. */
  public long walBytes() {
    writeLock.lock();
    try {
      return wal.totalBytes();
    } finally {
      writeLock.unlock();
    }
  }

  /** What recovery did when this store was opened. */
  public RecoveryReport recoveryReport() {
    return recoveryReport;
  }

  /** The data directory. */
  public Path directory() {
    return dir;
  }

  /** Closes the WAL (with a final fsync) and releases the directory lock. */
  @Override
  public void close() {
    writeLock.lock();
    try {
      if (closed) {
        return;
      }
      closed = true;
      try {
        wal.close();
      } finally {
        dirLock.close();
      }
    } catch (IOException e) {
      throw new StorageException("error closing store in " + dir, e);
    } finally {
      writeLock.unlock();
    }
  }

  private void append(WalRecord record) {
    try {
      wal.append(record);
    } catch (IOException | RuntimeException e) {
      failure = e;
      throw new StorageException(
          "WAL append failed; the store rejects writes until it is reopened", e);
    }
  }

  private static void apply(Map<String, byte[]> map, WalRecord record) {
    switch (record.type()) {
      case SET -> map.put(record.key(), record.value());
      case DELETE -> map.remove(record.key());
    }
  }

  private void ensureOpen() {
    if (closed) {
      throw new IllegalStateException("store is closed");
    }
  }

  private void ensureWritable() {
    ensureOpen();
    Throwable f = failure;
    if (f != null) {
      throw new StorageException("store failed earlier and rejects writes until reopened", f);
    }
  }

  private static void createDirectoryDurably(Path dir) throws IOException {
    if (Files.isDirectory(dir)) {
      return;
    }
    Files.createDirectories(dir);
    Path parent = dir.getParent();
    if (parent != null) {
      FileSync.fsyncDirectory(parent);
    }
  }
}
