package io.github.patelanuj7.keyvaluestore.store;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.patelanuj7.keyvaluestore.io.FileIO;
import io.github.patelanuj7.keyvaluestore.io.SimulatedFileSystem;
import java.io.Closeable;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.SplittableRandom;
import java.util.concurrent.CompletionException;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;

/**
 * Power-loss testing on a {@link SimulatedFileSystem}: random writes, snapshots and compactions,
 * with a simulated power failure at a random file-system operation (including in the middle of
 * recovery), checked against a model of acknowledged writes after every restart.
 *
 * <p>Unlike {@code kill -9}, a simulated power loss also throws away data that reached the OS but
 * was never fsynced, and directory entries whose directory was never fsynced. The two control tests
 * show that this catches bugs the crash harness cannot: removing the directory fsyncs, or running
 * with {@code fsync=never}, both lose acknowledged writes here.
 */
class PowerLossTest {

  private static final Path DIR = Path.of("sim", "store").toAbsolutePath();
  private static final int SEEDS = 400;
  private static final int CRASHES_PER_SEED = 6;
  private static final int KEYS = 20;

  @Test
  void noAcknowledgedWriteIsLostWithFsyncAlways() {
    Stats stats = new Stats();
    assertThat(runSeeds(FsyncMode.ALWAYS, UnaryOperator.identity(), stats)).isEmpty();
    stats.assertCoverage();
  }

  @Test
  void noAcknowledgedWriteIsLostWithGroupCommit() {
    Stats stats = new Stats();
    assertThat(runSeeds(FsyncMode.BATCH, UnaryOperator.identity(), stats)).isEmpty();
    stats.assertCoverage();
  }

  /** Control: proves the simulation catches a missing directory fsync. */
  @Test
  void detectsLostWritesWhenDirectoryFsyncsAreMissing() {
    assertThat(runSeeds(FsyncMode.ALWAYS, WithoutDirectoryFsync::new, new Stats())).isNotEmpty();
  }

  /** Control: fsync=never survives kill -9 (the page cache does) but not a power loss. */
  @Test
  void detectsLostWritesWithFsyncNever() {
    assertThat(runSeeds(FsyncMode.NEVER, UnaryOperator.identity(), new Stats())).isNotEmpty();
  }

  /** What a run exercised, so that a passing run is known not to be vacuous. */
  private static final class Stats {
    long ackedWrites;
    long powerLosses;
    long powerLossesDuringRecovery;
    long powerLossesDuringSnapshot;
    long recoveriesFromSnapshot;
    long tornTailsTruncated;
    int seedsWithViolations;

    void assertCoverage() {
      assertThat(powerLosses).isGreaterThanOrEqualTo((long) SEEDS * CRASHES_PER_SEED);
      assertThat(powerLossesDuringRecovery).isPositive();
      assertThat(powerLossesDuringSnapshot).isPositive();
      assertThat(recoveriesFromSnapshot).isPositive();
      assertThat(tornTailsTruncated).isPositive();
    }

    @Override
    public String toString() {
      return ("%d acked writes, %d power losses (%d during recovery, %d during a snapshot or"
              + " compaction), %d recoveries from a snapshot, %d torn tails truncated,"
              + " %d seeds with violations")
          .formatted(
              ackedWrites,
              powerLosses,
              powerLossesDuringRecovery,
              powerLossesDuringSnapshot,
              recoveriesFromSnapshot,
              tornTailsTruncated,
              seedsWithViolations);
    }
  }

  /** Runs every seed and returns the violations found, one line each. */
  private static List<String> runSeeds(FsyncMode mode, UnaryOperator<FileIO> wrap, Stats stats) {
    List<String> violations = new ArrayList<>();
    for (long seed = 0; seed < SEEDS; seed++) {
      List<String> found;
      try {
        found = runSeed(seed, mode, wrap, stats);
      } catch (CorruptLogException e) {
        found = List.of("seed %d: recovery refused the data: %s".formatted(seed, e.getMessage()));
      }
      if (!found.isEmpty()) {
        stats.seedsWithViolations++;
      }
      violations.addAll(found);
    }
    System.out.printf(
        "PowerLossTest fsync=%s%s: %d seeds: %s%n",
        mode,
        wrap.apply(FileIO.real()) instanceof WithoutDirectoryFsync
            ? " without directory fsync"
            : "",
        SEEDS,
        stats);
    if (!violations.isEmpty()) {
      System.out.println("  first violation: " + violations.getFirst());
    }
    return violations;
  }

  /** The last acknowledged value of each key, plus at most one write in flight at the crash. */
  private static final class Model {
    final Map<String, String> acked = new HashMap<>();
    String inFlightKey;
    Optional<String> inFlightValue; // empty = a delete

    void check(long seed, int round, DurableKvStore store, List<String> violations) {
      for (int k = 0; k < KEYS; k++) {
        String key = "k" + k;
        Optional<String> actual = store.get(key).map(v -> new String(v, UTF_8));
        Optional<String> expected = Optional.ofNullable(acked.get(key));
        boolean ok =
            actual.equals(expected) || (key.equals(inFlightKey) && actual.equals(inFlightValue));
        if (!ok) {
          violations.add(
              "seed %d, restart %d: %s is %s, expected %s%s"
                  .formatted(
                      seed,
                      round,
                      key,
                      actual.orElse("<absent>"),
                      expected.orElse("<absent>"),
                      key.equals(inFlightKey)
                          ? " or in-flight " + inFlightValue.orElse("<absent>")
                          : ""));
        }
        // Whatever recovery chose is now the state of record.
        actual.ifPresentOrElse(v -> acked.put(key, v), () -> acked.remove(key));
      }
      inFlightKey = null;
    }
  }

  private static List<String> runSeed(
      long seed, FsyncMode mode, UnaryOperator<FileIO> wrap, Stats stats) {
    SimulatedFileSystem fs = new SimulatedFileSystem(seed, true);
    SplittableRandom random = new SplittableRandom(seed);
    Model model = new Model();
    List<String> violations = new ArrayList<>();
    int counter = 0;
    for (int round = 0; round < CRASHES_PER_SEED; round++) {
      FileIO io = wrap.apply(fs.process());
      StoreOptions options =
          StoreOptions.builder()
              .fsyncMode(mode)
              .walSegmentBytes(1024)
              .snapshotThresholdBytes(0) // snapshots only where the test asks, for determinism
              .fileIO(io)
              .build();
      boolean crashDuringRecovery = round > 0 && random.nextInt(5) == 0;
      if (crashDuringRecovery) {
        fs.crashAtMutation(1 + random.nextInt(3));
      }
      DurableKvStore store;
      try {
        store = DurableKvStore.open(DIR, options);
      } catch (StorageException e) {
        assertThat(crashDuringRecovery).as("open failed without a crash: %s", e).isTrue();
        stats.powerLosses++;
        stats.powerLossesDuringRecovery++;
        continue; // power failed during recovery; the next round recovers again
      }
      model.check(seed, round, store, violations);
      if (!violations.isEmpty()) {
        return violations;
      }
      if (store.recoveryReport().snapshotLastSeq() > 0) {
        stats.recoveriesFromSnapshot++;
      }
      if (store.recoveryReport().bytesTruncated() > 0) {
        stats.tornTailsTruncated++;
      }

      fs.crashAtMutation(1 + random.nextInt(400));
      int crashesBefore = fs.crashes();
      while (fs.crashes() == crashesBefore) {
        int dice = random.nextInt(100);
        String key = "k" + random.nextInt(KEYS);
        try {
          if (dice < 5) {
            store.snapshot().join();
          } else if (dice < 25) {
            model.inFlightKey = key;
            model.inFlightValue = Optional.empty();
            store.delete(key);
            model.acked.remove(key);
            model.inFlightKey = null;
          } else {
            String value = "v" + counter++;
            model.inFlightKey = key;
            model.inFlightValue = Optional.of(value);
            store.set(key, value.getBytes(UTF_8));
            model.acked.put(key, value);
            stats.ackedWrites++;
            model.inFlightKey = null;
          }
        } catch (StorageException | CompletionException e) {
          stats.powerLosses++;
          if (e instanceof CompletionException) {
            stats.powerLossesDuringSnapshot++;
          }
          // A failed write must not have become visible (no phantom reads).
          Optional<String> visible = store.get(key).map(v -> new String(v, UTF_8));
          if (model.inFlightKey != null
              && !visible.equals(Optional.ofNullable(model.acked.get(key)))) {
            violations.add(
                "seed %d: failed write to %s is visible before restart".formatted(seed, key));
            return violations;
          }
          break;
        }
      }
      // The power is out. Every file operation of the old store now fails, like a dead process;
      // closing it only stops its threads.
      try {
        store.close();
      } catch (RuntimeException expected) {
        // its WAL cannot be closed cleanly any more
      }
    }
    FileIO io = wrap.apply(fs.process());
    try (DurableKvStore store =
        DurableKvStore.open(DIR, StoreOptions.builder().fsyncMode(mode).fileIO(io).build())) {
      model.check(seed, CRASHES_PER_SEED, store, violations);
    }
    return violations;
  }

  /** A deliberately broken {@link FileIO} that skips every directory fsync. */
  private record WithoutDirectoryFsync(FileIO delegate) implements FileIO {
    @Override
    public FileChannel open(Path file, OpenOption... options) throws IOException {
      return delegate.open(file, options);
    }

    @Override
    public List<Path> list(Path dir) throws IOException {
      return delegate.list(dir);
    }

    @Override
    public long size(Path file) throws IOException {
      return delegate.size(file);
    }

    @Override
    public boolean isDirectory(Path dir) {
      return delegate.isDirectory(dir);
    }

    @Override
    public void createDirectories(Path dir) throws IOException {
      delegate.createDirectories(dir);
    }

    @Override
    public void delete(Path file) throws IOException {
      delegate.delete(file);
    }

    @Override
    public void atomicMove(Path source, Path target) throws IOException {
      delegate.atomicMove(source, target);
    }

    @Override
    public void fsyncDirectory(Path dir) {
      // the bug under test
    }

    @Override
    public Closeable lockDirectory(Path dir) {
      return delegate.lockDirectory(dir);
    }
  }
}
