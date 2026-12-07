package io.github.patelanuj7.keyvaluestore.store;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

/**
 * Group commit: one thread drains a queue of pending writes and commits each batch with a single
 * fsync, so that N concurrent writers pay for one {@code force()} instead of N.
 *
 * <p>Writers block in {@link #submit} until their batch has been committed. The commit function
 * (the store's) writes every record, forces the WAL once, and only then applies the batch to the
 * map, so a write is never acknowledged or visible before it is durable. Batching needs no timer:
 * while one fsync is in progress, new writes pile up in the queue and form the next batch, so the
 * batch size adapts to the load by itself.
 */
final class GroupCommitter implements AutoCloseable {

  /** Upper bound on writes per fsync, to keep the latency of a single batch bounded. */
  static final int MAX_BATCH = 1024;

  private record Pending(DurableKvStore.Write write, CompletableFuture<Boolean> done) {}

  private static final Pending STOP = new Pending(null, null);

  private final BlockingQueue<Pending> queue = new LinkedBlockingQueue<>();
  private final Function<List<DurableKvStore.Write>, boolean[]> commit;
  private final Thread thread;
  private final Object submitLock = new Object();
  private final AtomicLong batches = new AtomicLong();
  private final AtomicLong writes = new AtomicLong();
  private boolean stopping;

  /**
   * @param commit commits a batch atomically with one fsync and returns each write's result; it
   *     must either commit the whole batch or throw
   */
  GroupCommitter(Function<List<DurableKvStore.Write>, boolean[]> commit) {
    this.commit = commit;
    this.thread = new Thread(this::run, "kv-group-commit");
    thread.setDaemon(true);
    thread.start();
  }

  /**
   * Queues {@code write} and waits until it is durable.
   *
   * @return the write's result (for a delete: whether the key existed)
   * @throws IllegalStateException if the committer is closed
   * @throws StorageException if the batch could not be made durable
   */
  boolean submit(DurableKvStore.Write write) {
    CompletableFuture<Boolean> done = new CompletableFuture<>();
    // The lock orders submissions before the STOP marker, so nothing is enqueued after it.
    synchronized (submitLock) {
      if (stopping) {
        throw new IllegalStateException("store is closed");
      }
      queue.add(new Pending(write, done));
    }
    try {
      return done.join();
    } catch (CompletionException e) {
      if (e.getCause() instanceof RuntimeException r) {
        throw r;
      }
      throw e;
    }
  }

  /** Batches committed so far (each with one fsync). */
  long batches() {
    return batches.get();
  }

  /** Writes committed so far. */
  long writes() {
    return writes.get();
  }

  /** Commits every write submitted before this call, then stops the committer thread. */
  @Override
  public void close() {
    synchronized (submitLock) {
      if (stopping) {
        return;
      }
      stopping = true;
      queue.add(STOP);
    }
    boolean interrupted = false;
    while (true) {
      try {
        thread.join();
        break;
      } catch (InterruptedException e) {
        interrupted = true;
      }
    }
    if (interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  private void run() {
    List<Pending> batch = new ArrayList<>();
    List<DurableKvStore.Write> batchWrites = new ArrayList<>();
    boolean stop = false;
    while (!stop) {
      batch.clear();
      batchWrites.clear();
      try {
        batch.add(queue.take());
      } catch (InterruptedException e) {
        continue; // only close() ends the loop, via STOP
      }
      queue.drainTo(batch, MAX_BATCH - 1);
      // STOP is always the last element ever enqueued.
      if (batch.getLast() == STOP) {
        batch.removeLast();
        stop = true;
      }
      if (batch.isEmpty()) {
        continue;
      }
      for (Pending p : batch) {
        batchWrites.add(p.write());
      }
      boolean[] results;
      try {
        results = commit.apply(batchWrites);
      } catch (RuntimeException | Error e) {
        for (Pending p : batch) {
          p.done().completeExceptionally(e);
        }
        continue;
      }
      batches.incrementAndGet();
      writes.addAndGet(batch.size());
      for (int i = 0; i < batch.size(); i++) {
        batch.get(i).done().complete(results[i]);
      }
    }
  }
}
