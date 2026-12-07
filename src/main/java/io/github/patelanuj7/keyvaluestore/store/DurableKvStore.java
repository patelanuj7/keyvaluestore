package io.github.patelanuj7.keyvaluestore.store;

import io.github.patelanuj7.keyvaluestore.io.CrashPoints;
import io.github.patelanuj7.keyvaluestore.io.FileIO;
import io.github.patelanuj7.keyvaluestore.recovery.RecoveryManager;
import io.github.patelanuj7.keyvaluestore.recovery.RecoveryReport;
import io.github.patelanuj7.keyvaluestore.snapshot.Compactor;
import io.github.patelanuj7.keyvaluestore.snapshot.SnapshotInfo;
import io.github.patelanuj7.keyvaluestore.snapshot.SnapshotWriter;
import io.github.patelanuj7.keyvaluestore.wal.WalRecord;
import io.github.patelanuj7.keyvaluestore.wal.WalWriter;
import java.io.Closeable;
import java.io.IOException;
import java.lang.System.Logger.Level;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/**
 * A {@link KvStore} whose writes survive a process crash, backed by a write-ahead log and periodic
 * snapshots.
 *
 * <h2>Guarantees</h2>
 *
 * <ul>
 *   <li><b>Durability.</b> {@link #set} and {@link #delete} return only after their WAL record has
 *       been forced to stable storage. If they return normally, the write survives a crash of this
 *       process at any later moment, including during a snapshot or compaction.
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
 * <p>Every write goes through one commit path that runs under a {@link ReentrantLock}: assign the
 * next seqs, write the records, fsync the WAL <em>once</em>, apply the records to the map, release
 * the lock. Because the map is updated only after the fsync, the second guarantee holds without
 * readers taking any lock: {@link #get} reads the {@link ConcurrentHashMap} directly.
 *
 * <p>With {@link FsyncMode#ALWAYS} each writer runs that path itself for its single write, so
 * throughput is capped at one fsync per write. With {@link FsyncMode#BATCH} writers hand their
 * write to a {@link GroupCommitter} thread, which commits everything that queued up during the
 * previous fsync as one batch, and wake up when their batch is durable.
 *
 * <h2>Snapshots</h2>
 *
 * <p>Snapshots run one at a time on a background thread, either when the WAL has grown by {@link
 * StoreOptions#snapshotThresholdBytes()} since the last one or when {@link #snapshot()} is called.
 * Under the writer lock the snapshot thread only rolls the WAL to a new segment at {@code lastSeq},
 * which takes constant time. It then copies the map <em>without</em> the lock, while writers carry
 * on, so the copy is "fuzzy": it may include some writes after {@code lastSeq}. Recovery replays
 * every WAL record after {@code lastSeq} on top of it, and because each record sets or deletes a
 * key's whole value, re-applying one the copy already contains changes nothing. Writing the file
 * and compacting also happen off the lock.
 */
public final class DurableKvStore implements KvStore {

  private static final System.Logger LOG = System.getLogger(DurableKvStore.class.getName());

  private final Path dir;
  private final StoreOptions options;
  private final CrashPoints crashPoints;
  private final FileIO io;
  private final Closeable dirLock;
  private final ConcurrentHashMap<String, byte[]> map;
  private final ReentrantLock writeLock = new ReentrantLock();
  private final WalWriter wal;
  private final RecoveryReport recoveryReport;
  private final ExecutorService snapshotExecutor;
  private final AtomicBoolean autoSnapshotQueued = new AtomicBoolean();
  private final AtomicBoolean closing = new AtomicBoolean();
  private final AtomicLong snapshotsTaken = new AtomicLong();
  private final AtomicLong walSyncs = new AtomicLong();

  /** The group-commit thread in {@link FsyncMode#BATCH}, {@code null} otherwise. */
  private final GroupCommitter committer;

  /** Seq of the last durable write. Written under {@link #writeLock}. */
  private volatile long lastSeq;

  /** Last seq covered by the newest snapshot on disk, or 0. */
  private volatile long lastSnapshotSeq;

  /** WAL bytes appended since the last snapshot's roll. Guarded by {@link #writeLock}. */
  private long walBytesSinceSnapshot;

  private volatile boolean closed;
  private volatile Throwable failure;

  private DurableKvStore(
      Path dir,
      StoreOptions options,
      Closeable dirLock,
      ConcurrentHashMap<String, byte[]> map,
      WalWriter wal,
      RecoveryManager.Result recovered) {
    this.dir = dir;
    this.options = options;
    this.crashPoints = options.crashPoints();
    this.io = options.fileIO();
    this.dirLock = dirLock;
    this.map = map;
    this.wal = wal;
    this.recoveryReport = recovered.report();
    this.lastSeq = recovered.lastSeq();
    this.lastSnapshotSeq = recovered.report().snapshotLastSeq();
    this.walBytesSinceSnapshot = recovered.walBytesSinceSnapshot();
    this.snapshotExecutor =
        Executors.newSingleThreadExecutor(
            r -> {
              Thread t = new Thread(r, "kv-snapshot");
              t.setDaemon(true);
              return t;
            });
    this.committer =
        options.fsyncMode() == FsyncMode.BATCH ? new GroupCommitter(this::commit) : null;
  }

  /** A write waiting to be committed. */
  sealed interface Write {
    String key();
  }

  /** Sets {@code key} to {@code value}; the value must not be mutated afterwards. */
  record Put(String key, byte[] value) implements Write {}

  /** Deletes {@code key} if it exists. */
  record Remove(String key) implements Write {}

  /**
   * Opens the store in {@code dir}, creating the directory if needed and recovering any existing
   * state from the newest valid snapshot and the WAL.
   *
   * @throws CorruptLogException if on-disk data is damaged in a way a crash cannot explain
   * @throws StorageException if the directory is in use or an I/O error occurs
   */
  public static DurableKvStore open(Path dir, StoreOptions options) {
    Objects.requireNonNull(options, "options");
    Path absolute = dir.toAbsolutePath();
    FileIO io = options.fileIO();
    try {
      createDirectoryDurably(io, absolute);
    } catch (IOException e) {
      throw new StorageException("cannot create data directory " + absolute, e);
    }
    Closeable lock = io.lockDirectory(absolute);
    try {
      ConcurrentHashMap<String, byte[]> map = new ConcurrentHashMap<>();
      RecoveryManager.Result recovered = RecoveryManager.recover(io, absolute, map);
      WalWriter wal =
          WalWriter.open(
              io,
              absolute,
              options.walSegmentBytes(),
              recovered.newestSegment(),
              recovered.lastSeq() + 1,
              recovered.olderSegmentsBytes(),
              options.crashPoints());
      if (options.unsafeBufferedWal()) {
        wal.enableUnsafeBuffering();
        LOG.log(
            Level.WARNING,
            "UNSAFE BUFFERED WAL: writes are acknowledged before they reach the file and WILL be"
                + " lost on a crash. This mode exists only to test the crash harness.");
      }
      LOG.log(Level.INFO, "{0}: {1}", absolute, recovered.report());
      if (options.fsyncMode() == FsyncMode.NEVER) {
        LOG.log(
            Level.WARNING, "fsync mode is NEVER: acknowledged writes can be lost on power failure");
      }
      return new DurableKvStore(absolute, options, lock, map, wal, recovered);
    } catch (IOException | RuntimeException e) {
      try {
        lock.close();
      } catch (IOException suppressed) {
        e.addSuppressed(suppressed);
      }
      if (e instanceof IOException ioe) {
        throw new StorageException("cannot open store in " + absolute, ioe);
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

  /**
   * {@inheritDoc} Returns only after the write is durable on disk (with {@link FsyncMode#ALWAYS} or
   * {@link FsyncMode#BATCH}).
   */
  @Override
  public void set(String key, byte[] value) {
    KeyValueLimits.validateKey(key);
    options.limits().validateValue(value);
    submit(new Put(key, value.clone()));
  }

  /**
   * {@inheritDoc} Returns only after the delete is durable on disk (with {@link FsyncMode#ALWAYS}
   * or {@link FsyncMode#BATCH}). Deleting a key that does not exist writes nothing to the log.
   */
  @Override
  public boolean delete(String key) {
    KeyValueLimits.validateKey(key);
    return submit(new Remove(key));
  }

  private boolean submit(Write write) {
    ensureWritable();
    if (committer != null) {
      return committer.submit(write);
    }
    return commit(List.of(write))[0];
  }

  /**
   * Commits {@code writes} in order as one atomic unit: logs them, forces the WAL once, and only
   * then applies them to the map. Either every write in the batch is acknowledged or, if the WAL
   * fails, none is and the store fails.
   *
   * @return for each write, {@code true} if it changed the store (a delete of a missing key does
   *     not, and is not logged)
   */
  private boolean[] commit(List<Write> writes) {
    boolean[] results = new boolean[writes.size()];
    writeLock.lock();
    try {
      ensureWritable();
      // The batch's own effects, so that "SET k; DEL k" in one batch sees k as present.
      Map<String, Boolean> present = new HashMap<>();
      List<WalRecord> records = new ArrayList<>(writes.size());
      long seq = lastSeq;
      for (int i = 0; i < writes.size(); i++) {
        Write write = writes.get(i);
        switch (write) {
          case Put put -> {
            records.add(WalRecord.set(++seq, put.key(), put.value()));
            present.put(put.key(), true);
            results[i] = true;
          }
          case Remove remove -> {
            // Writers are serialized, so presence cannot change before the delete is logged.
            if (present.getOrDefault(remove.key(), map.containsKey(remove.key()))) {
              records.add(WalRecord.delete(++seq, remove.key()));
              present.put(remove.key(), false);
              results[i] = true;
            }
          }
        }
      }
      if (records.isEmpty()) {
        return results;
      }
      long bytes = 0;
      try {
        for (WalRecord record : records) {
          bytes += wal.write(record);
        }
        if (options.fsyncMode() != FsyncMode.NEVER) {
          wal.sync();
          walSyncs.incrementAndGet();
        }
      } catch (IOException | RuntimeException e) {
        throw fail("WAL append failed", e);
      }
      // Durable: now make the batch visible, in seq order.
      for (WalRecord record : records) {
        switch (record.type()) {
          case SET -> map.put(record.key(), record.value());
          case DELETE -> map.remove(record.key());
        }
      }
      lastSeq = seq;
      maybeScheduleSnapshot(bytes);
      return results;
    } finally {
      writeLock.unlock();
    }
  }

  @Override
  public int size() {
    ensureOpen();
    return map.size();
  }

  /**
   * Takes a snapshot of every write acknowledged before this call, then compacts the WAL. Runs on
   * the snapshot thread after any snapshot already in progress.
   *
   * @return a future that completes once the snapshot is durable and compaction has finished
   */
  public CompletableFuture<SnapshotInfo> snapshot() {
    ensureOpen();
    try {
      return CompletableFuture.supplyAsync(this::takeSnapshot, snapshotExecutor);
    } catch (RejectedExecutionException e) {
      return CompletableFuture.failedFuture(new IllegalStateException("store is closed", e));
    }
  }

  /** Seq of the last durable write, or 0 if nothing has ever been written. */
  public long lastSeq() {
    return lastSeq;
  }

  /** Last seq covered by the newest snapshot, or 0 if there is none. */
  public long lastSnapshotSeq() {
    return lastSnapshotSeq;
  }

  /** WAL fsyncs done for writes since this store was opened; with group commit, one per batch. */
  public long walSyncs() {
    return walSyncs.get();
  }

  /** Snapshots written since this store was opened. */
  public long snapshotsTaken() {
    return snapshotsTaken.get();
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

  /**
   * Stops accepting operations, waits for a running snapshot to finish, closes the WAL (with a
   * final fsync) and releases the directory lock.
   */
  @Override
  public void close() {
    if (!closing.compareAndSet(false, true)) {
      return;
    }
    if (committer != null) {
      committer.close(); // commits writes that were already queued
    }
    closed = true;
    snapshotExecutor.shutdown();
    try {
      if (!snapshotExecutor.awaitTermination(1, TimeUnit.MINUTES)) {
        LOG.log(Level.WARNING, "snapshot still running after 1 minute; closing anyway");
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    writeLock.lock();
    try {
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

  /** Called under the writer lock: schedules a snapshot if the WAL has grown enough. */
  private void maybeScheduleSnapshot(long bytesAppended) {
    walBytesSinceSnapshot += bytesAppended;
    long threshold = options.snapshotThresholdBytes();
    if (threshold > 0
        && walBytesSinceSnapshot >= threshold
        && autoSnapshotQueued.compareAndSet(false, true)) {
      try {
        snapshotExecutor.execute(this::runAutomaticSnapshot);
      } catch (RejectedExecutionException e) {
        autoSnapshotQueued.set(false); // closing
      }
    }
  }

  private void runAutomaticSnapshot() {
    try {
      takeSnapshot();
    } catch (RuntimeException e) {
      LOG.log(Level.WARNING, "automatic snapshot failed; the WAL is intact and keeps growing", e);
    } finally {
      autoSnapshotQueued.set(false);
    }
  }

  /** Runs on the snapshot thread. */
  private SnapshotInfo takeSnapshot() {
    Map<String, byte[]> copy;
    long seq;
    writeLock.lock();
    try {
      ensureWritable();
      seq = lastSeq;
      try {
        // Rolling first makes the snapshot boundary a segment boundary, so every older segment
        // becomes deletable as a whole once the snapshot is safe.
        wal.roll(seq + 1);
      } catch (IOException e) {
        throw fail("WAL roll failed", e);
      }
      crashPoints.hit(CrashPoints.SNAPSHOT_AFTER_WAL_ROLL);
      walBytesSinceSnapshot = 0;
    } catch (IOException e) {
      throw new StorageException("snapshot interrupted", e);
    } finally {
      writeLock.unlock();
    }
    // A fuzzy copy, taken while writers continue: each key holds its value as of seq or of some
    // later write. That is enough, because recovery replays every record after seq on top of it,
    // and a record overwrites (or deletes) its key's whole value, so replaying a write the copy
    // already contains is harmless. Every value in the map is already durable in the WAL, so the
    // records that fix the copy up are always there. Values are never mutated after insertion,
    // so a shallow copy is safe.
    copy = new HashMap<>(map);

    try {
      SnapshotInfo info = SnapshotWriter.write(io, dir, seq, copy, crashPoints);
      lastSnapshotSeq = seq;
      snapshotsTaken.incrementAndGet();
      Compactor.Result compacted = Compactor.compact(io, dir, crashPoints);
      writeLock.lock();
      try {
        wal.forgetDeletedBytes(compacted.walBytesDeleted());
      } finally {
        writeLock.unlock();
      }
      LOG.log(
          Level.DEBUG,
          "snapshot at seq {0}: {1} entries, {2} bytes; deleted {3} segments, {4} snapshots",
          seq,
          info.entries(),
          info.bytes(),
          compacted.segmentsDeleted(),
          compacted.snapshotsDeleted());
      return info;
    } catch (IOException e) {
      throw new StorageException("snapshot at seq " + seq + " failed", e);
    }
  }

  private StorageException fail(String what, Throwable cause) {
    failure = cause;
    return new StorageException(what + "; the store rejects writes until it is reopened", cause);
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

  private static void createDirectoryDurably(FileIO io, Path dir) throws IOException {
    if (io.isDirectory(dir)) {
      return;
    }
    io.createDirectories(dir);
    Path parent = dir.getParent();
    if (parent != null) {
      io.fsyncDirectory(parent);
    }
  }
}
